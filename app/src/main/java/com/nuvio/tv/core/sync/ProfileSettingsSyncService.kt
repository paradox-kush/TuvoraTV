package com.nuvio.tv.core.sync

import android.os.SystemClock
import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.AmbientModeDataStore
import com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
import com.nuvio.tv.data.local.ExperienceModeDataStore
import com.nuvio.tv.data.local.PluginDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.remote.supabase.SupabaseProfileSetupCopyResult
import com.nuvio.tv.data.remote.supabase.SupabaseProfileSettingsBlob
import com.nuvio.tv.domain.model.DiscoverLocation
import com.nuvio.tv.domain.repository.MetaRepository
import io.github.jan.supabase.postgrest.Postgrest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ProfileSettingsSyncService"
private const val SETTINGS_PUSH_DEBOUNCE_MS = 1500L
private const val FOREGROUND_PULL_DELAY_MS = 2500L
private const val FOREGROUND_PULL_MIN_INTERVAL_MS = 60_000L
private const val SETTINGS_SYNC_PLATFORM = "tv"
/** B03 (D4): per-profile DataStore holding the last-synced settings blob (merge base). */
private const val SETTINGS_BASE_FEATURE = "settings_sync_base"
private const val PLAYER_SETTINGS_FEATURE = "player_settings"

private val catalogKeysExcludedFromProfileSettingsBlob = setOf(
    "home_catalog_order_keys",
    "disabled_home_catalog_keys",
    "custom_catalog_titles",
    // Travels in the shared home_catalog blob (as `home_sections`), never in the per-platform settings blob.
    "home_sections_json"
)

private val localOnlyLayoutProfileSettingsKeys = setOf(
    "last_non_off_discover_location",
    // What this TV shows on its own home screen is a decision about this room, not the account.
    "tv_home_publish_enabled",
    "tv_home_include_next_up"
)

private val localOnlyPlayerProfileSettingsKeys = setOf(
    "player_preference",
    "internal_player_engine",
    "auto_switch_internal_player_on_error",
    "use_libass",
    "libass_render_type",
    "decoder_priority",
    "downmix_enabled",
    "audio_output_channels",
    "maintain_original_audio_on_downmix",
    "downmix_lfe_level",
    "downmix_normalization_enabled",
    "tunneling_enabled",
    "force_optical_passthrough",
    "audio_amplification_db",
    "center_mix_level_db",
    "night_mode",
    "persist_audio_amplification",
    "remember_audio_delay_per_device",
    "experimental_dv5_to_dv81_enabled",
    "experimental_dv7_to_dv81_preserve_mapping_enabled",
    "dv7_handling_mode",
    "map_dv7_to_hevc",
    "dv7_libdovi_mode_override",
    "strip_hdr10plus_sei",
    "chapter_title_enabled",
    "mpv_hardware_decode_mode",
    "frame_rate_matching",
    "frame_rate_matching_mode",
    "resolution_matching_enabled",
    "external_player_forward_subtitles",
    "external_player_send_skip_segments",
    "vod_cache_enabled",
    "vod_cache_size_mode",
    "vod_cache_size_mb",
    "use_parallel_connections",
    "buffer_engine_enabled",
    "parallel_network_enabled",
    "allow_large_target_buffer",
    "buffer_budget_managed",
    "parallel_connection_count",
    "parallel_chunk_size_mb",
    "parallel_chunk_size_kb",
    "enable_http2",
    "last_playback_diagnostics_json",
    "enable_buffer_logs",
    "resize_mode",
    "min_buffer_ms",
    "max_buffer_ms",
    "buffer_for_playback_ms",
    "buffer_for_playback_after_rebuffer_ms",
    "target_buffer_size_mb",
    "back_buffer_duration_ms",
    "retain_back_buffer_from_keyframe",
    "migration_load_control_defaults_aligned_done",
    "migration_load_control_defaults_retuned_done",
    "migration_load_control_min_buffer_retuned_done",
    "migration_vod_cache_split_done",
    "migration_back_buffer_duration_bumped_done",
    "migration_max_buffer_bumped_done",
    "migration_target_buffer_size_bumped_done",
    "migration_after_rebuffer_lowered_done",
    "migration_back_buffer_duration_reduced_done",
    "migration_target_buffer_size_reduced_done",
    "migration_allow_large_target_buffer_off_done",
    "migration_buffer_budget_managed_exo_done",
    "migration_vod_cache_back_buffer_zeroed_done",
    "nuvio_performance_mode_enabled",
    // F37/F47 (2026-10-04): device-local until the owner decides whether player preferences sync
    // (mobile/desktop keep them out of their sync payload too).
    "remember_player_preferences",
    "subtitle_side_margin_percent",
    // F13: buffer/network choices are device-local like the VOD buffer keys above.
    "live_buffer_seconds",
    // Fork (B316): follows this box's own HDMI behaviour, so it must not reach another device.
    "live_frame_rate_mode"
)

// 4K trailers depend on the device's RAM, so a choice made on one device must not reach another.
private val localOnlyTrailerProfileSettingsKeys = setOf(
    "trailer_allow_4k"
)

// Third-party provider credentials must never leave the device inside a synced profile-settings
// blob (privacy). Ported from upstream — the fork previously synced these keys in plaintext.
private val credentialProfileSettingsKeys = mapOf(
    "debrid_settings" to setOf(
        "torbox_api_key",
        "premiumize_api_key",
        "real_debrid_api_key"
    ),
    "mdblist_settings" to setOf("mdblist_api_key"),
    "animeskip_settings" to setOf("animeskip_client_id")
)

internal fun shouldExcludePreferenceFromProfileSettingsSync(feature: String, keyName: String): Boolean {
    return when {
        feature == "layout_settings" && keyName in catalogKeysExcludedFromProfileSettingsBlob -> true
        feature == "layout_settings" && keyName in localOnlyLayoutProfileSettingsKeys -> true
        feature == "layout_settings" && keyName == "search_discover_enabled" -> true
        feature == PLAYER_SETTINGS_FEATURE && keyName in localOnlyPlayerProfileSettingsKeys -> true
        feature == "trailer_settings" && keyName in localOnlyTrailerProfileSettingsKeys -> true
        feature == PluginDataStore.FEATURE && keyName != PluginDataStore.GROUP_STREAMS_BY_REPOSITORY -> true
        keyName in credentialProfileSettingsKeys[feature].orEmpty() -> true
        else -> false
    }
}

/**
 * Local keys a remote settings-blob import must carry over: the blob never contains them, and the import clears the
 * feature's DataStore before writing the remote values, so anything not listed here is erased (B82).
 */
internal fun profileSettingsKeysKeptOnImport(feature: String): Set<String> = when (feature) {
    "layout_settings" -> catalogKeysExcludedFromProfileSettingsBlob + localOnlyLayoutProfileSettingsKeys
    PLAYER_SETTINGS_FEATURE -> localOnlyPlayerProfileSettingsKeys
    "trailer_settings" -> localOnlyTrailerProfileSettingsKeys
    else -> credentialProfileSettingsKeys[feature].orEmpty()
}

@Singleton
class ProfileSettingsSyncService @Inject constructor(
    private val authManager: AuthManager,
    private val postgrestLazy: dagger.Lazy<Postgrest>,
    private val profileManager: ProfileManager,
    private val profileDataStoreFactory: ProfileDataStoreFactory,
    private val syncClientIdentity: SyncClientIdentity,
    private val mediaServerSyncService: MediaServerSyncService,
    private val tmdbSettingsDataStore: TmdbSettingsDataStore,
    private val metaRepository: MetaRepository,
    private val cwEnrichmentCache: ContinueWatchingEnrichmentCache
) {
    // Lazy: resolving Postgrest builds the Supabase client; injection may run on Main (TV-E).
    private val postgrest: Postgrest get() = postgrestLazy.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    @Volatile
    private var applyingRemoteBlob: Boolean = false

    @Volatile
    private var skipNextPushSignature: String? = null
    private var foregroundPullJob: Job? = null
    private var lastForegroundPullAtMs: Long = 0L

    private val syncedFeatures = listOf(
        "theme_settings",
        "layout_settings",
        ExperienceModeDataStore.FEATURE,
        PLAYER_SETTINGS_FEATURE,
        StreamBadgeSettingsDataStore.FEATURE,
        PluginDataStore.FEATURE,
        "trailer_settings",
        "tmdb_settings",
        "mdblist_settings",
        "trakt_settings",
        "debrid_settings",
        "animeskip_settings",
        "track_preference",
        AmbientModeDataStore.FEATURE
    )

    init {
        observeLocalSettingsChangesAndSync()
    }

    private suspend fun <T> withJwtRefreshRetry(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            if (!authManager.refreshSessionIfJwtExpired(e)) throw e
            block()
        }
    }

    suspend fun pushCurrentProfileToRemote(): Result<Unit> =
        pushProfileSettingsToRemote(profileManager.activeProfileId.value)

    private suspend fun pushProfileSettingsToRemote(profileId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            try {
                // B03 (D4): merge with the server's blob field by field before pushing, so a website edit
                // to a key this TV did not touch survives (a stale whole-blob push used to revert it).
                var blob = exportSettingsBlob(profileId)
                val base = loadBase(profileId)
                if (base != null) {
                    val remote = runCatching { pullProfileFromRemote(profileId) }.getOrNull()
                    val merged = remote?.let { SettingsBlobMerge.merge(base, blob, it) as? JsonObject }
                    // B325: the dismissed Next Up set is one leaf to the generic merge; merge what is in it.
                    val mergedFeatures = merged?.get("features")?.jsonObject?.let { features ->
                        val baseFeatures = base["features"] as? JsonObject
                        val remoteFeatures = remote?.get("features") as? JsonObject
                        val localFeatures = blob["features"] as? JsonObject
                        if (baseFeatures != null && remoteFeatures != null && localFeatures != null) {
                            ContinueWatchingSettingsMerge.mergeForPush(baseFeatures, localFeatures, remoteFeatures, features)
                        } else features
                    }
                    if (merged != null && mergedFeatures != null && mergedFeatures != blob["features"]) {
                        applySettingsBlob(profileId, mergedFeatures, buildSettingsSignature(mergedFeatures))
                        blob = exportSettingsBlob(profileId)
                    }
                }
                pushProfileToRemote(profileId, blob)
                saveBase(profileId, blob)
                Log.d(TAG, "Pushed profile settings blob for profile $profileId")
                Result.success(Unit)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to push profile settings blob", e)
                Result.failure(e)
            }
        }
    }

    suspend fun pullCurrentProfileFromRemote(): Result<Boolean> = withContext(Dispatchers.IO) {
        // Without a usable session sync_pull_profile_settings_blob goes out as `anon` and comes back
        // 42501. Gate at entry (before taking the mutex) so the callers (requestForegroundPull is
        // already gated, but StartupSyncService/AccountViewModel/realtime call this directly) stay on
        // their existing "keep local" path.
        if (!authManager.canSync) {
            return@withContext Result.failure(SyncNotAuthenticatedException())
        }
        syncMutex.withLock {
            try {
                val profileId = profileManager.activeProfileId.value
                val inheritedPluginSettingsApplied = pullInheritedPluginSettings(profileId)
                val blob = pullProfileFromRemote(profileId)
                lastForegroundPullAtMs = SystemClock.elapsedRealtime()
                if (blob == null) {
                    Log.d(TAG, "No remote profile settings blob for profile $profileId; keeping local settings")
                    return@withLock Result.success(inheritedPluginSettingsApplied)
                }

                val featuresJson = blob["features"]?.jsonObject
                    ?: return@withLock Result.success(inheritedPluginSettingsApplied)
                val remoteSignature = buildSettingsSignature(featuresJson)
                val localSignature = buildSettingsSignature(profileId)
                if (remoteSignature == localSignature) {
                    Log.d(TAG, "Remote profile settings already match local for profile $profileId")
                    saveBase(profileId, exportSettingsBlob(profileId))
                    return@withLock Result.success(inheritedPluginSettingsApplied)
                }

                // B325: a Next Up dismissal made here and not pushed yet must survive a pull carrying the older blob.
                val localBlob = exportSettingsBlob(profileId)
                val base = loadBase(profileId)
                val localFeatures = localBlob["features"]?.jsonObject
                val adoptedFeatures = if (localFeatures != null) {
                    ContinueWatchingSettingsMerge.holdLocalDismissals(
                        base = base?.get("features") as? JsonObject,
                        local = localFeatures,
                        remote = featuresJson,
                    )
                } else featuresJson
                val heldLocalEdits = localFeatures != null && ContinueWatchingSettingsMerge.hasUnpushedDismissals(
                    base = base?.get("features") as? JsonObject,
                    local = localFeatures,
                    remote = featuresJson,
                )
                applySettingsBlob(profileId, adoptedFeatures, buildSettingsSignature(adoptedFeatures))
                // While edits are held the base stays the server's blob, so the push below still sees them as edits.
                saveBase(profileId, if (heldLocalEdits) blob else exportSettingsBlob(profileId))
                if (heldLocalEdits) {
                    scope.launch { pushProfileSettingsToRemote(profileId) }
                }
                Log.d(TAG, "Applied remote profile settings blob for profile $profileId")
                Result.success(true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pull profile settings blob", e)
                Result.failure(e)
            }
        }
    }

    suspend fun copyProfileSetup(
        sourceProfileId: Int,
        targetProfileId: Int,
        copyProviderCredentials: Boolean = false
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                try {
                    require(sourceProfileId != targetProfileId)
                    require(profileManager.profiles.value.any { it.id == sourceProfileId })
                    require(profileManager.profiles.value.any { it.id == targetProfileId })

                    val targetFeatures = if (authManager.isAuthenticated) {
                        val sourceBlob = if (sourceProfileId == profileManager.activeProfileId.value) {
                            exportSettingsBlob(sourceProfileId).also { blob ->
                                pushProfileToRemote(sourceProfileId, blob)
                            }
                        } else {
                            pullProfileFromRemote(sourceProfileId)
                                ?: exportSettingsBlob(sourceProfileId).also { blob ->
                                    pushProfileToRemote(sourceProfileId, blob)
                                }
                        }
                        require(sourceBlob["features"] is JsonObject)

                        val params = buildJsonObject {
                            put("p_source_profile_id", sourceProfileId)
                            put("p_target_profile_id", targetProfileId)
                            put("p_copy_tv", true)
                            put("p_copy_mobile", false)
                            put("p_copy_desktop", false)
                            put("p_copy_provider_credentials", copyProviderCredentials)
                            put("p_replace_provider_credentials", false)
                            putSyncOriginClientId(syncClientIdentity)
                        }
                        val response = withJwtRefreshRetry {
                            postgrest.rpc("sync_copy_profile_setup", params)
                        }
                        val copyResult = response.decodeList<SupabaseProfileSetupCopyResult>().firstOrNull()
                            ?: error("Profile settings copy returned no result")
                        check(copyResult.sourceProfileId == sourceProfileId)
                        check(copyResult.targetProfileId == targetProfileId)
                        check(copyResult.tvStatus == "copied" || copyResult.tvStatus == "unchanged")
                        if (copyProviderCredentials) {
                            check(
                                copyResult.providerCredentialsStatus in setOf(
                                    "copied",
                                    "copied_partial",
                                    "kept_existing",
                                    "unchanged",
                                    "source_missing"
                                )
                            )
                        }
                        pullProfileFromRemote(targetProfileId)
                            ?.get("features")
                            ?.jsonObject
                            ?: error("Copied TV settings are unavailable")
                    } else {
                        exportSettingsBlob(sourceProfileId)["features"]?.jsonObject
                            ?: error("Source TV settings are unavailable")
                    }

                    applySettingsBlob(
                        profileId = targetProfileId,
                        featuresJson = targetFeatures,
                        signature = buildSettingsSignature(targetFeatures)
                    )
                    if (copyProviderCredentials) {
                        // Fork: provider API keys never sync through the backend (privacy decision;
                        // they are excluded from the synced settings blob). Copy them on-device only.
                        copyProviderCredentialsLocally(sourceProfileId, targetProfileId)
                    }
                    Log.d(TAG, "Copied profile setup from $sourceProfileId to $targetProfileId")
                    Result.success(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to copy profile setup from $sourceProfileId to $targetProfileId", e)
                    Result.failure(e)
                }
            }
        }

    fun requestForegroundPull(force: Boolean = false) {
        // Provider-credential foreground pull is intentionally not wired (credential sync stays OFF).
        mediaServerSyncService.requestForegroundPull(force)
        if (!authManager.canSync) return

        val now = SystemClock.elapsedRealtime()
        if (!force && foregroundPullJob?.isActive == true) return
        if (!force && now - lastForegroundPullAtMs < FOREGROUND_PULL_MIN_INTERVAL_MS) return

        foregroundPullJob = scope.launch {
            if (!force) {
                delay(FOREGROUND_PULL_DELAY_MS)
            }
            if (!authManager.canSync) return@launch

            lastForegroundPullAtMs = SystemClock.elapsedRealtime()
            pullCurrentProfileFromRemote()
        }
    }

    /** Keyed by account: another account signing in on this TV starts without a base. */
    private fun baseKey() = (authManager.authState.value as? com.nuvio.tv.domain.model.AuthState.FullAccount)
        ?.userId?.let { androidx.datastore.preferences.core.stringPreferencesKey("blob_$it") }

    /** B03 (D4): the blob as this TV last synced it — the merge base of [SettingsBlobMerge]. */
    private suspend fun loadBase(profileId: Int): JsonObject? {
        val key = baseKey() ?: return null
        return profileDataStoreFactory.get(profileId, SETTINGS_BASE_FEATURE).data.first()[key]
            ?.let { runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    }

    private suspend fun saveBase(profileId: Int, blob: JsonObject) {
        val key = baseKey() ?: return
        profileDataStoreFactory.get(profileId, SETTINGS_BASE_FEATURE).edit { it[key] = blob.toString() }
    }

    private suspend fun pushProfileToRemote(
        profileId: Int,
        settingsJson: JsonObject? = null
    ) {
        val resolvedSettingsJson = settingsJson ?: exportSettingsBlob(profileId)
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_settings_json", resolvedSettingsJson)
            put("p_platform", SETTINGS_SYNC_PLATFORM)
            putSyncOriginClientId(syncClientIdentity)
        }
        withJwtRefreshRetry {
            postgrest.rpc("sync_push_profile_settings_blob", params)
        }
    }

    private suspend fun pullProfileFromRemote(profileId: Int): JsonObject? {
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", SETTINGS_SYNC_PLATFORM)
        }
        val response = withJwtRefreshRetry {
            postgrest.rpc("sync_pull_profile_settings_blob", params)
        }
        return response.decodeList<SupabaseProfileSettingsBlob>().firstOrNull()?.settingsJson
    }

    private suspend fun applySettingsBlob(
        profileId: Int,
        featuresJson: JsonObject,
        signature: String
    ) {
        val isActiveProfile = profileManager.activeProfileId.value == profileId
        importSettingsBlob(profileId, featuresJson)
        if (isActiveProfile) {
            skipNextPushSignature = signature
        }
    }

    private suspend fun pullInheritedPluginSettings(profileId: Int): Boolean {
        val profile = profileManager.profiles.value.firstOrNull { it.id == profileId }
        if (profileId == 1 || profile?.usesPrimaryPlugins != true) return false
        val features = pullProfileFromRemote(1)?.get("features") as? JsonObject ?: return false
        val pluginSettings = features[PluginDataStore.FEATURE] as? JsonObject ?: return false
        return importPluginSettings(1, pluginSettings)
    }

    private suspend fun importPluginSettings(profileId: Int, featureJson: JsonObject): Boolean {
        val keyName = PluginDataStore.GROUP_STREAMS_BY_REPOSITORY
        val encoded = featureJson[keyName] as? JsonObject ?: return false
        if ((encoded["type"] as? JsonPrimitive)?.contentOrNull != "boolean") return false
        val enabled = (encoded["value"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
            ?: return false
        var changed = false
        profileDataStoreFactory.get(profileId, PluginDataStore.FEATURE).edit { prefs ->
            val key = booleanPreferencesKey(keyName)
            changed = prefs[key] != enabled
            prefs[key] = enabled
        }
        return changed
    }

    private suspend fun copyProviderCredentialsLocally(sourceProfileId: Int, targetProfileId: Int) {
        credentialProfileSettingsKeys.forEach { (feature, keyNames) ->
            val sourcePreferences = profileDataStoreFactory.get(sourceProfileId, feature).data.first()
            profileDataStoreFactory.get(targetProfileId, feature).edit { targetPreferences ->
                keyNames.forEach { keyName ->
                    val key = stringPreferencesKey(keyName)
                    val sourceValue = sourcePreferences[key]?.trim().orEmpty()
                    val targetValue = targetPreferences[key]?.trim().orEmpty()
                    if (sourceValue.isNotEmpty() && targetValue.isEmpty()) {
                        targetPreferences[key] = sourceValue
                    }
                }
            }
        }
    }

    private suspend fun exportSettingsBlob(profileId: Int): JsonObject {
        val features = buildJsonObject {
            syncedFeatures.forEach { feature ->
                val prefs = profileDataStoreFactory.get(profileId, feature).data.first()
                val serialized = buildJsonObject {
                    prefs.asMap().forEach { (key, rawValue) ->
                        if (shouldExcludePreferenceFromProfileSettingsSync(feature, key.name)) return@forEach
                        val encoded = encodePreferenceValue(rawValue) ?: return@forEach
                        put(key.name, encoded)
                    }
                }
                put(feature, serialized)
            }
        }

        return buildJsonObject {
            put("version", 1)
            put("features", features)
        }
    }

    private suspend fun importSettingsBlob(profileId: Int, featuresJson: JsonObject) {
        applyingRemoteBlob = true
        try {
            syncedFeatures.forEach { feature ->
                val featureJson = featuresJson[feature]?.jsonObject ?: return@forEach
                if (feature == PluginDataStore.FEATURE) {
                    importPluginSettings(profileId, featureJson)
                    return@forEach
                }
                profileDataStoreFactory.get(profileId, feature).edit { mutablePrefs ->
                    val preservedEntries = captureLocalOnlyPreferenceEntries(feature, mutablePrefs)
                    val priorDiscoverLocation = if (feature == "layout_settings") {
                        mutablePrefs[stringPreferencesKey("discover_location")]
                    } else null
                    val priorLastNonOff = if (feature == "layout_settings") {
                        mutablePrefs[stringPreferencesKey("last_non_off_discover_location")]?.let {
                            runCatching { DiscoverLocation.valueOf(it) }.getOrNull()
                        }?.takeIf { it != DiscoverLocation.OFF }
                    } else null

                    mutablePrefs.clear()
                    val hasWellFormedNewDiscoverKey = feature == "layout_settings" &&
                        extractDiscoverLocationString(featureJson) != null
                    featureJson.forEach { (keyName, encodedValue) ->
                        if (shouldExcludePreferenceFromProfileSettingsSync(feature, keyName)) {
                            if (feature != "layout_settings" || keyName != "search_discover_enabled") return@forEach
                            if (!hasWellFormedNewDiscoverKey) {
                                val legacy = (encodedValue as? JsonObject)
                                    ?.get("value")?.jsonPrimitive?.contentOrNull
                                    ?.toBooleanStrictOrNull()
                                if (legacy != null) {
                                    val translated = DiscoverLocation.fromLegacySearchDiscoverEnabled(legacy)
                                    val priorLocation = priorDiscoverLocation?.let {
                                        runCatching { DiscoverLocation.valueOf(it) }.getOrNull()
                                    }
                                    val priorIsValidNonOff = priorLocation != null && priorLocation != DiscoverLocation.OFF
                                    when {
                                        translated == DiscoverLocation.OFF ->
                                            mutablePrefs[stringPreferencesKey("discover_location")] = translated.name
                                        priorIsValidNonOff -> {}
                                        priorLastNonOff != null ->
                                            mutablePrefs[stringPreferencesKey("discover_location")] = priorLastNonOff.name
                                        else ->
                                            mutablePrefs[stringPreferencesKey("discover_location")] = translated.name
                                    }
                                }
                            }
                            return@forEach
                        }
                        if (feature == "layout_settings" && keyName == "discover_location" && !hasWellFormedNewDiscoverKey) return@forEach
                        applyEncodedPreference(mutablePrefs, keyName, encodedValue)
                    }

                    restorePreferenceEntries(mutablePrefs, preservedEntries)
                    if (feature == "layout_settings" && priorDiscoverLocation != null) {
                        val discoverKey = stringPreferencesKey("discover_location")
                        if (mutablePrefs[discoverKey] == null) {
                            mutablePrefs[discoverKey] = priorDiscoverLocation
                        }
                    }
                    if (feature == "layout_settings") {
                        val finalDiscover = mutablePrefs[stringPreferencesKey("discover_location")]?.let {
                            runCatching { DiscoverLocation.valueOf(it) }.getOrNull()
                        }
                        if (finalDiscover != null && finalDiscover != DiscoverLocation.OFF) {
                            mutablePrefs[stringPreferencesKey("last_non_off_discover_location")] =
                                finalDiscover.name
                        }
                    }
                }
            }
        } finally {
            applyingRemoteBlob = false
        }
    }

    private fun observeLocalSettingsChangesAndSync() {
        scope.launch {
            profileManager.activeProfileId
                .flatMapLatest { profileId ->
                    val featureFlows = syncedFeatures.map { feature ->
                        profileDataStoreFactory.get(profileId, feature).data
                            .map { prefs ->
                                "$feature={${buildFeatureSignature(prefs, feature)}}"
                            }
                    }
                    combine(featureFlows) { signatures ->
                        profileId to signatures.joinToString(separator = "||")
                    }
                        .distinctUntilChanged()
                        // The first value is the profile's stored state, not a local edit. On a
                        // profile switch it can be older than the cloud copy that is about to be
                        // pulled, so pushing it would overwrite newer settings.
                        .drop(1)
                }
                .debounce(SETTINGS_PUSH_DEBOUNCE_MS)
                .collect { (profileId, signature) ->
                    if (!authManager.canSync) return@collect
                    if (applyingRemoteBlob) return@collect
                    if (profileDataStoreFactory.corruptedFileNames.isNotEmpty()) {
                        Log.w(TAG, "DataStore corruption detected (${profileDataStoreFactory.corruptedFileNames}) — pulling from remote instead of pushing")
                        profileDataStoreFactory.corruptedFileNames.clear()
                        pullCurrentProfileFromRemote()
                        return@collect
                    }
                    if (signature == skipNextPushSignature) {
                        skipNextPushSignature = null
                        return@collect
                    }
                    // A change debounced across a profile switch still belongs to the profile it was made on.
                    pushProfileSettingsToRemote(profileId)
                }
        }
    }

    private suspend fun buildSettingsSignature(profileId: Int): String {
        val signatures = ArrayList<String>(syncedFeatures.size)
        syncedFeatures.forEach { feature ->
            val prefs = profileDataStoreFactory.get(profileId, feature).data.first()
            signatures += "$feature={${buildFeatureSignature(prefs, feature)}}"
        }
        return signatures.joinToString(separator = "||")
    }

    private fun extractDiscoverLocationString(featureJson: JsonObject): String? {
        val encoded = featureJson["discover_location"] as? JsonObject ?: return null
        val type = encoded["type"]?.jsonPrimitive?.contentOrNull
        if (type != "string") return null
        return encoded["value"]?.jsonPrimitive?.contentOrNull
    }

    private fun normalizeLayoutSettingsForSignature(featureJson: JsonObject): JsonObject {
        val hasLegacy = "search_discover_enabled" in featureJson
        val hasNewKey = "discover_location" in featureJson
        val hasLocalOnly = featureJson.keys.any { it in localOnlyLayoutProfileSettingsKeys }
        if (!hasLegacy && !hasNewKey && !hasLocalOnly) return featureJson
        val newDiscoverString = extractDiscoverLocationString(featureJson)
        if (!hasLegacy && newDiscoverString != null && !hasLocalOnly) return featureJson
        return buildJsonObject {
            featureJson.forEach { (keyName, encodedValue) ->
                when {
                    keyName == "search_discover_enabled" -> return@forEach
                    keyName == "discover_location" && newDiscoverString == null -> return@forEach
                    keyName in localOnlyLayoutProfileSettingsKeys -> return@forEach
                    else -> put(keyName, encodedValue)
                }
            }
            if (newDiscoverString == null && hasLegacy) {
                val legacy = (featureJson["search_discover_enabled"] as? JsonObject)
                    ?.get("value")?.jsonPrimitive?.contentOrNull
                    ?.toBooleanStrictOrNull()
                if (legacy != null) {
                    put(
                        "discover_location",
                        buildJsonObject {
                            put("type", "string")
                            put(
                                "value",
                                DiscoverLocation.fromLegacySearchDiscoverEnabled(legacy).name
                            )
                        }
                    )
                }
            }
        }
    }

    private fun buildSettingsSignature(featuresJson: JsonObject): String {
        return syncedFeatures.joinToString(separator = "||") { feature ->
            val featureJson = featuresJson[feature]?.jsonObject ?: JsonObject(emptyMap())
            val normalized = if (feature == "layout_settings") {
                normalizeLayoutSettingsForSignature(featureJson)
            } else {
                featureJson
            }
            "$feature={${buildFeatureSignature(normalized, feature)}}"
        }
    }

    private fun buildFeatureSignature(prefs: Preferences, feature: String = ""): String {
        return prefs.asMap()
            .entries
            .mapNotNull { (key, rawValue) ->
                if (shouldExcludePreferenceFromProfileSettingsSync(feature, key.name)) return@mapNotNull null
                encodePreferenceValue(rawValue)?.let { encoded ->
                    key.name to encoded.toString()
                }
            }
            .sortedBy { it.first }
            .joinToString(separator = "|") { (key, value) -> "$key=$value" }
    }

    private fun buildFeatureSignature(featureJson: JsonObject, feature: String = ""): String {
        return featureJson.entries
            .filterNot { (key, _) -> shouldExcludePreferenceFromProfileSettingsSync(feature, key) }
            .sortedBy { it.key }
            .joinToString(separator = "|") { (key, value) -> "$key=$value" }
    }

    private fun captureLocalOnlyPreferenceEntries(
        feature: String,
        mutablePrefs: MutablePreferences
    ): Map<Preferences.Key<*>, Any> {
        val keyNames = profileSettingsKeysKeptOnImport(feature)
        if (keyNames.isEmpty()) return emptyMap()
        val entries = mutableMapOf<Preferences.Key<*>, Any>()
        keyNames.forEach { keyName ->
            val stringKey = stringPreferencesKey(keyName)
            runCatching { mutablePrefs[stringKey] }.getOrNull()?.let { entries[stringKey] = it }
            val booleanKey = booleanPreferencesKey(keyName)
            runCatching { mutablePrefs[booleanKey] }.getOrNull()?.let { entries[booleanKey] = it }
            val intKey = intPreferencesKey(keyName)
            runCatching { mutablePrefs[intKey] }.getOrNull()?.let { entries[intKey] = it }
            val longKey = longPreferencesKey(keyName)
            runCatching { mutablePrefs[longKey] }.getOrNull()?.let { entries[longKey] = it }
            val floatKey = floatPreferencesKey(keyName)
            runCatching { mutablePrefs[floatKey] }.getOrNull()?.let { entries[floatKey] = it }
            val doubleKey = doublePreferencesKey(keyName)
            runCatching { mutablePrefs[doubleKey] }.getOrNull()?.let { entries[doubleKey] = it }
            val stringSetKey = stringSetPreferencesKey(keyName)
            runCatching { mutablePrefs[stringSetKey] }.getOrNull()?.let { entries[stringSetKey] = it }
        }
        return entries
    }

    @Suppress("UNCHECKED_CAST")
    private fun restorePreferenceEntries(
        mutablePrefs: MutablePreferences,
        entries: Map<Preferences.Key<*>, Any>
    ) {
        entries.forEach { (key, value) ->
            when (value) {
                is String -> mutablePrefs[key as Preferences.Key<String>] = value
                is Boolean -> mutablePrefs[key as Preferences.Key<Boolean>] = value
                is Int -> mutablePrefs[key as Preferences.Key<Int>] = value
                is Long -> mutablePrefs[key as Preferences.Key<Long>] = value
                is Float -> mutablePrefs[key as Preferences.Key<Float>] = value
                is Double -> mutablePrefs[key as Preferences.Key<Double>] = value
                is Set<*> -> {
                    if (value.all { it is String }) {
                        mutablePrefs[key as Preferences.Key<Set<String>>] = value as Set<String>
                    }
                }
            }
        }
    }

    private fun encodePreferenceValue(rawValue: Any?): JsonObject? {
        return when (rawValue) {
            is String -> buildJsonObject {
                put("type", "string")
                put("value", rawValue)
            }
            is Boolean -> buildJsonObject {
                put("type", "boolean")
                put("value", rawValue)
            }
            is Int -> buildJsonObject {
                put("type", "int")
                put("value", rawValue)
            }
            is Long -> buildJsonObject {
                put("type", "long")
                put("value", rawValue)
            }
            is Float -> buildJsonObject {
                put("type", "float")
                put("value", rawValue)
            }
            is Double -> buildJsonObject {
                put("type", "double")
                put("value", rawValue)
            }
            is Set<*> -> {
                val allStrings = rawValue.all { it is String }
                if (!allStrings) return null
                buildJsonObject {
                    put("type", "string_set")
                    val values = rawValue.map { it as String }.sorted()
                    put("value", JsonArray(values.map { JsonPrimitive(it) }))
                }
            }
            else -> null
        }
    }

    private fun applyEncodedPreference(
        mutablePrefs: androidx.datastore.preferences.core.MutablePreferences,
        keyName: String,
        encodedValue: JsonElement
    ) {
        val obj = encodedValue as? JsonObject ?: return
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return
        val value = obj["value"] ?: JsonNull

        when (type) {
            "string" -> {
                val parsed = value.jsonPrimitive.contentOrNull ?: return
                mutablePrefs[stringPreferencesKey(keyName)] = parsed
            }
            "boolean" -> {
                val parsed = value.jsonPrimitive.contentOrNull?.toBooleanStrictOrNull() ?: return
                mutablePrefs[booleanPreferencesKey(keyName)] = parsed
            }
            "int" -> {
                val parsed = value.jsonPrimitive.intOrNull ?: return
                mutablePrefs[intPreferencesKey(keyName)] = parsed
            }
            "long" -> {
                val parsed = value.jsonPrimitive.longOrNull ?: return
                mutablePrefs[longPreferencesKey(keyName)] = parsed
            }
            "float" -> {
                val parsed = value.jsonPrimitive.floatOrNull ?: return
                mutablePrefs[floatPreferencesKey(keyName)] = parsed
            }
            "double" -> {
                val parsed = value.jsonPrimitive.doubleOrNull ?: return
                mutablePrefs[doublePreferencesKey(keyName)] = parsed
            }
            "string_set" -> {
                val parsed = value.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
                mutablePrefs[stringSetPreferencesKey(keyName)] = parsed
            }
        }
    }
}
