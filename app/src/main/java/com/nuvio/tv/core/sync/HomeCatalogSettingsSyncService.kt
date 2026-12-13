package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.home.HomeSectionsConfig
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.supabase.SupabaseHomeCatalogSettingsBlob
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HomeCatalogSettingsSyncService"
private const val HOME_CATALOG_SHARED_SYNC_PLATFORM = "home_catalog_shared"
private const val PAYLOAD_SAMPLE_LIMIT = 5
private const val HIDE_UNRELEASED_CONTENT_KEY = "hide_unreleased_content"
private const val HOME_SECTIONS_KEY = "home_sections"

@Serializable
data class SyncCatalogItem(
    @SerialName("addon_id") val addonId: String,
    val type: String,
    @SerialName("catalog_id") val catalogId: String,
    val enabled: Boolean = true,
    val order: Int = 0,
    @SerialName("custom_title") val customTitle: String = "",
    @SerialName("is_collection") val isCollection: Boolean = false,
    @SerialName("collection_id") val collectionId: String = "",
)

@Serializable
data class SyncHomeCatalogPayload(
    @SerialName("hide_unreleased_content") val hideUnreleasedContent: Boolean = false,
    val items: List<SyncCatalogItem> = emptyList(),
    /**
     * Order and visibility of Home's own sections (hero, Continue Watching, Recent Channels, ...), shared by every
     * device. Null means this device has nothing to say about it: the key is then left out of a push so another
     * device's choice is never overwritten with "nothing".
     */
    @SerialName("home_sections") val homeSections: HomeSectionsConfig? = null,
)

private data class HomeCatalogSyncScope(
    val userId: String,
    val profileId: Int
)

private data class CachedSharedSettings(
    val scope: HomeCatalogSyncScope,
    val settingsJson: JsonObject
)

internal fun mergeHomeCatalogSettingsJson(
    remoteJson: JsonObject?,
    localJson: JsonObject
): JsonObject = buildJsonObject {
    remoteJson?.forEach { (key, value) -> put(key, value) }
    localJson.forEach { (key, value) ->
        // A device that has never customised Home sections exports null; that must not wipe a stored choice.
        if (key == HOME_SECTIONS_KEY && value is JsonNull) return@forEach
        put(key, value)
    }
    // Rows are merged, not replaced: see carryForwardStoredHomeCatalogItems.
    if (remoteJson != null && localJson.containsKey("items")) {
        put("items", carryForwardStoredHomeCatalogItems(remoteJson["items"], localJson["items"]))
    }
}

@Singleton
class HomeCatalogSettingsSyncService @Inject constructor(
    private val postgrestLazy: dagger.Lazy<Postgrest>,
    private val authManager: AuthManager,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val profileManager: ProfileManager,
    private val addonRepository: AddonRepository,
    private val collectionsDataStore: CollectionsDataStore,
    private val syncClientIdentity: SyncClientIdentity
) {
    // Lazy: resolving Postgrest builds the Supabase client; injection may run on Main (TV-E).
    private val postgrest: Postgrest get() = postgrestLazy.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    var isSyncingFromRemote: Boolean = false

    private var pushJob: Job? = null
    @Volatile
    private var cachedSharedSettings: CachedSharedSettings? = null

    private suspend fun <T> withJwtRefreshRetry(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            if (!authManager.refreshSessionIfJwtExpired(e)) throw e
            block()
        }
    }

    suspend fun pushToRemote(reason: String = "unspecified"): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val profileId = profileManager.activeProfileId.value
            val syncScope = currentScope(profileId)
                ?: return@withContext Result.success(Unit)
            val payload = loadLocalPayload()
            Log.d(TAG, "Push start profile=$profileId reason=$reason ${payload.summary()}")
            pushPayload(syncScope, payload)

            Log.d(TAG, "Push success profile=$profileId reason=$reason")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Push failed reason=$reason", e)
            Result.failure(e)
        }
    }

    suspend fun pullFromRemote(): Result<Boolean> = withContext(Dispatchers.IO) {
        // Without a usable session sync_pull_home_catalog_settings goes out as `anon` and comes back
        // 42501. Same 42501 class as the sync_pull_* leaves the backend measured; gate it at entry so
        // callers stay on their existing "keep local" path. Matches the push gate in triggerPush().
        if (!authManager.canSync) {
            return@withContext Result.failure(SyncNotAuthenticatedException())
        }
        try {
            val profileId = profileManager.activeProfileId.value
            val syncScope = currentScope(profileId)
                ?: return@withContext Result.success(false)
            val localState = layoutPreferenceDataStore.getHomeCatalogSettingsState()
            Log.d(TAG, "Pull start profile=$profileId ${localState.summary()}")

            if (localState.disabledKeys.any(::hasLegacyHomeCatalogDisabledKeyFormat)) {
                val localPayload = loadLocalPayload()
                if (localPayload.items.isNotEmpty()) {
                    isSyncingFromRemote = true
                    try {
                        layoutPreferenceDataStore.applyCatalogSettingsFromRemote(localPayload)
                    } finally {
                        isSyncingFromRemote = false
                    }
                    Log.i(TAG, "Migrated legacy local keys profile=$profileId ${localPayload.summary()} (no startup push)")
                    return@withContext Result.success(true)
                }
            }

            val localPayload = loadLocalPayload()
            val remoteBlob = fetchRemoteBlob(profileId)
            if (currentScope(profileId) != syncScope) {
                return@withContext Result.success(false)
            }
            cachedSharedSettings = CachedSharedSettings(
                scope = syncScope,
                settingsJson = remoteBlob?.settingsJson ?: buildJsonObject { }
            )
            if (remoteBlob == null) {
                Log.d(TAG, "No remote row profile=$profileId; preserving local (startup is pull-only)")
                return@withContext Result.success(false)
            }

            val remotePayload = decodePayloadPreservingLocalDefaults(remoteBlob.settingsJson, localPayload)
            if (remotePayload == null) {
                Log.w(TAG, "Pull parse failure profile=$profileId")
                return@withContext Result.success(false)
            }
            Log.d(TAG, "Pull remote payload profile=$profileId ${remotePayload.summary()}")

            // Home sections ride the same blob but are independent of the catalog rows, so they apply even when
            // the remote has no rows yet.
            remotePayload.homeSections?.let { sections ->
                isSyncingFromRemote = true
                try {
                    layoutPreferenceDataStore.applyHomeSectionsFromRemote(sections)
                } finally {
                    isSyncingFromRemote = false
                }
            }

            if (remotePayload.items.isEmpty()) {
                Log.d(TAG, "Remote payload empty profile=$profileId; preserving local (startup is pull-only)")
                return@withContext Result.success(false)
            }

            isSyncingFromRemote = true
            try {
                layoutPreferenceDataStore.applyCatalogSettingsFromRemote(remotePayload)
            } finally {
                isSyncingFromRemote = false
            }

            Log.d(TAG, "Pull apply success profile=$profileId ${remotePayload.summary()}")
            Result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pull home catalog settings", e)
            Result.failure(e)
        }
    }

    fun triggerPush() {
        if (isSyncingFromRemote) return
        if (!authManager.canSync) return
        pushJob?.cancel()
        pushJob = scope.launch {
            delay(500)
            pushToRemote(reason = "triggerPush")
        }
    }

    private suspend fun loadLocalPayload(): SyncHomeCatalogPayload {
        val addons = addonRepository.getInstalledAddons().first().enabledAddons()
        val collections = collectionsDataStore.getCurrentCollections()
        return layoutPreferenceDataStore.exportCatalogSettingsToSyncPayload(addons, collections)
    }

    private suspend fun pushPayload(syncScope: HomeCatalogSyncScope, payload: SyncHomeCatalogPayload) {
        val jsonElement = mergedSharedPayloadJson(syncScope, payload)

        val params = buildJsonObject {
            put("p_profile_id", syncScope.profileId)
            put("p_settings_json", jsonElement)
            put("p_platform", HOME_CATALOG_SHARED_SYNC_PLATFORM)
            putSyncOriginClientId(syncClientIdentity)
        }

        withJwtRefreshRetry {
            postgrest.rpc("sync_push_home_catalog_settings", params)
        }
        cachedSharedSettings = CachedSharedSettings(scope = syncScope, settingsJson = jsonElement)
    }

    private suspend fun fetchRemoteBlob(profileId: Int): SupabaseHomeCatalogSettingsBlob? {
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", HOME_CATALOG_SHARED_SYNC_PLATFORM)
        }
        val response = withJwtRefreshRetry {
            postgrest.rpc("sync_pull_home_catalog_settings", params)
        }
        return response.decodeList<SupabaseHomeCatalogSettingsBlob>().firstOrNull()
    }

    private fun decodePayloadPreservingLocalDefaults(
        settingsJson: JsonObject,
        localPayload: SyncHomeCatalogPayload
    ): SyncHomeCatalogPayload? = runCatching {
        val decoded = decodeTolerantOfHomeSections(settingsJson)
        decoded.copy(
            hideUnreleasedContent = if (settingsJson.containsKey(HIDE_UNRELEASED_CONTENT_KEY)) {
                decoded.hideUnreleasedContent
            } else {
                localPayload.hideUnreleasedContent
            }
        )
    }.getOrNull()

    /** A home_sections value this build cannot read must not take the catalog rows down with it. */
    private fun decodeTolerantOfHomeSections(settingsJson: JsonObject): SyncHomeCatalogPayload =
        runCatching { json.decodeFromJsonElement(SyncHomeCatalogPayload.serializer(), settingsJson) }
            .getOrElse {
                val withoutSections = JsonObject(settingsJson.filterKeys { it != HOME_SECTIONS_KEY })
                json.decodeFromJsonElement(SyncHomeCatalogPayload.serializer(), withoutSections)
            }

    private fun mergedSharedPayloadJson(
        syncScope: HomeCatalogSyncScope,
        payload: SyncHomeCatalogPayload
    ): JsonObject {
        val localJson = json.encodeToJsonElement(SyncHomeCatalogPayload.serializer(), payload).jsonObject
        val remoteJson = cachedSharedSettings
            ?.takeIf { cached -> cached.scope == syncScope }
            ?.settingsJson
        return mergeHomeCatalogSettingsJson(remoteJson, localJson)
    }

    private fun currentScope(profileId: Int): HomeCatalogSyncScope? {
        val state = authManager.authState.value as? AuthState.FullAccount ?: return null
        if (profileManager.activeProfileId.value != profileId) return null
        return HomeCatalogSyncScope(userId = state.userId, profileId = profileId)
    }

}

private fun LocalHomeCatalogSettingsState.summary(): String {
    val orderSample = orderKeys.take(PAYLOAD_SAMPLE_LIMIT)
    val disabledSample = disabledKeys.take(PAYLOAD_SAMPLE_LIMIT)
    val titleSample = customTitles.keys.take(PAYLOAD_SAMPLE_LIMIT)
    return "localState(order=${orderKeys.size}, disabled=${disabledKeys.size}, titles=${customTitles.size}, orderSample=$orderSample, disabledSample=$disabledSample, titleSample=$titleSample)"
}

private fun SyncHomeCatalogPayload.summary(): String {
    val disabledCount = items.count { !it.enabled }
    val collectionCount = items.count { it.isCollection }
    val sample = items.take(PAYLOAD_SAMPLE_LIMIT).joinToString(separator = " | ") { item ->
        if (item.isCollection) {
            "collection:${item.collectionId},enabled=${item.enabled},order=${item.order}"
        } else {
            "catalog:${item.addonId}/${item.type}/${item.catalogId},enabled=${item.enabled},order=${item.order}"
        }
    }
    return "payload(items=${items.size}, disabled=$disabledCount, collections=$collectionCount, hideUnreleased=$hideUnreleasedContent, sample=[$sample])"
}
