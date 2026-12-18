package com.nuvio.tv.data.remote.supabase

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.network.SyncBackendConfig
import com.nuvio.tv.core.network.SyncBackendSupabaseProvider
import com.nuvio.tv.data.local.MemberCatalogStorage
import com.nuvio.tv.domain.model.UserProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.storage.storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.days

private const val MemberAvatarBucket = "membership-profile-avatars"
private const val MemberAvatarTag = "MemberAvatars"
private const val AvatarCatalogRefreshIntervalMs = 15 * 60_000L

private const val MemberAvatarDirName = "member_profile_avatars"

/**
 * Maps each avatar id to the cached file name with the highest asset version
 * (`<id>-v<version>.<ext>`). Pure, so the choice is tested without a disk.
 */
internal fun latestMemberAvatarFileNames(names: Collection<String>): Map<String, String> {
    val best = HashMap<String, Pair<Int, String>>()
    for (name in names) {
        if (name.startsWith('.')) continue
        val marker = name.lastIndexOf("-v")
        if (marker <= 0) continue
        val id = name.substring(0, marker)
        val version = name.substring(marker + 2).substringBefore('.').toIntOrNull() ?: Int.MIN_VALUE
        val current = best[id]
        if (current == null || version > current.first) best[id] = version to name
    }
    return best.mapValues { it.value.second }
}

internal fun isAvatarCatalogRefreshDue(lastRefreshAtMs: Long, nowMs: Long): Boolean {
    return lastRefreshAtMs <= 0L ||
        nowMs < lastRefreshAtMs ||
        nowMs - lastRefreshAtMs >= AvatarCatalogRefreshIntervalMs
}

@Serializable
private data class StoredAvatarCatalogPayload(
    val standardItems: List<SupabaseAvatarCatalogItem> = emptyList(),
    val memberItems: List<SupabaseMemberAvatarCatalogItem> = emptyList(),
    val standardLoaded: Boolean = false,
    val memberLoaded: Boolean = false
)

data class AvatarCatalogItem(
    val id: String,
    val displayName: String,
    val imageUrl: String,
    val category: String,
    val sortOrder: Int,
    val bgColor: String? = null,
    val memberOnly: Boolean = false
)

/**
 * Upstream's repository (stored catalog, 15-min refresh throttle, member catalog) with one fork patch
 * (08-03, 601c27cb9): the Postgrest client and the avatar base URL resolve live through
 * [SyncBackendSupabaseProvider] instead of upstream's @Singleton [ServerConfiguration] snapshot.
 *
 * Why: the fork has no upstream "server configuration" backend. The base URL differs per selected
 * backend and [com.nuvio.tv.core.network.SyncBackendDefaults] derives it from that backend's Supabase
 * URL; reading the ServerConfiguration snapshot yields an empty base, so avatarImageUrl() returned a
 * bare storage_path that Coil cannot load (no preset avatar ever rendered). Resolving live also keeps
 * SyncBackendSwitchService.invalidateCache() sufficient after a backend switch.
 *
 * The member (supporter) catalog is kept INERT per the keep-cosmetics-inert decision: callers pass
 * hasMemberAccess = false, so its RPC and storage download never run on the self-hosted backend.
 */
@Singleton
class AvatarRepository @Inject constructor(
    private val supabaseProvider: SyncBackendSupabaseProvider,
    private val memberCatalogStorage: MemberCatalogStorage,
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storedCatalog = loadStoredCatalog()
    private var standardMetadata = storedCatalog?.standardItems.orEmpty()
    private var memberMetadata = storedCatalog?.memberItems.orEmpty()
    private var standardCatalogLoaded = storedCatalog?.standardLoaded == true
    private var memberCatalogLoaded = storedCatalog?.memberLoaded == true
    private var cachedStandardCatalog = if (standardCatalogLoaded) {
        standardMetadata.map(::toStandardCatalogItem)
    } else {
        null
    }
    private var cachedMemberCatalog = if (memberCatalogLoaded) {
        memberMetadata.mapNotNull(::loadCachedMemberAvatar)
    } else {
        null
    }
    private var standardRefreshJob: Job? = null
    private var memberRefreshJob: Job? = null
    private var lastStandardRefreshAtMs = 0L
    private var lastMemberRefreshAtMs = 0L

    // Avatar id -> newest cached member avatar file. Built off the main thread: lookups run
    // during composition and must never list the cache folder there (TUVORA-ANDROID-TV-1A).
    @Volatile
    private var cachedMemberAvatarFiles: Map<String, File> = emptyMap()

    init {
        scope.launch { rebuildCachedMemberAvatarIndex() }
    }

    suspend fun getAvatarCatalog(hasMemberAccess: Boolean = false): List<AvatarCatalogItem> {
        val hadStandardCache = cachedStandardCatalog != null
        val standardCatalog = getStandardAvatarCatalog()
        if (hadStandardCache) refreshStandardCatalogInBackground()
        if (!hasMemberAccess) return standardCatalog
        val hadMemberCache = cachedMemberCatalog != null
        val memberCatalog = getMemberAvatarCatalog()
        if (hadMemberCache) refreshMemberCatalogInBackground()
        return standardCatalog + memberCatalog
    }

    private suspend fun getStandardAvatarCatalog(): List<AvatarCatalogItem> {
        cachedStandardCatalog?.let { return it }
        return fetchStandardAvatarCatalog()
    }

    // 12-10 ANR study: the catalog decode, mapping and stored-payload encode ran on the caller's thread (Home on Main).
    private suspend fun fetchStandardAvatarCatalog(): List<AvatarCatalogItem> = withContext(Dispatchers.IO) {
        val queriedBackend = supabaseProvider.selectedBackend
        val response = supabaseProvider.postgrest.rpc("get_avatar_catalog")
        val remote = response.decodeList<SupabaseAvatarCatalogItem>()
        standardMetadata = remote
        standardCatalogLoaded = true
        val catalog = remote.map { toStandardCatalogItem(it, queriedBackend) }
        cachedStandardCatalog = catalog
        lastStandardRefreshAtMs = SystemClock.elapsedRealtime()
        saveStoredCatalog()
        catalog
    }

    private suspend fun getMemberAvatarCatalog(): List<AvatarCatalogItem> {
        cachedMemberCatalog?.let { return it }
        return fetchMemberAvatarCatalog()
    }

    private suspend fun fetchMemberAvatarCatalog(): List<AvatarCatalogItem> = withContext(Dispatchers.IO) {
        val remote = try {
            supabaseProvider.postgrest.rpc("get_member_profile_avatar_catalog")
                .decodeList<SupabaseMemberAvatarCatalogItem>()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(MemberAvatarTag, "Unable to load supporter avatar catalog", error)
            return@withContext emptyList()
        }
        memberMetadata = remote
        memberCatalogLoaded = true
        lastMemberRefreshAtMs = SystemClock.elapsedRealtime()
        saveStoredCatalog()
        val downloadSemaphore = Semaphore(6)
        val catalog = coroutineScope {
            remote.map { item ->
                async {
                    downloadSemaphore.withPermit {
                        try {
                            toMemberCatalogItem(item, cacheMemberAvatar(item))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Log.w(MemberAvatarTag, "Unable to load supporter avatar ${item.id}", error)
                            toMemberCatalogFallbackItem(item)
                        }
                    }
                }
            }.awaitAll()
        }
        cachedMemberCatalog = catalog
        catalog
    }

    suspend fun shareableImageUrl(profile: UserProfile): String? {
        val storageUrl = "${supabaseProvider.selectedBackend.normalizedSupabaseUrl}/storage/v1/object/"
        profile.avatarUrl?.takeIf { it.isNotBlank() }?.let { url ->
            return url.takeIf { it.startsWith(storageUrl) }
        }
        val avatarId = profile.avatarId ?: return null
        val standard = standardMetadata.firstOrNull { it.id == avatarId }
        if (standard != null) {
            return avatarImageUrl(standard.storagePath).takeIf { it.startsWith(storageUrl) }
        }
        val avatar = memberMetadata.firstOrNull { it.id == avatarId } ?: return null
        val sanitizedPath = avatar.storagePath.trim().trimStart('/')
        return try {
            supabaseProvider.client.storage[MemberAvatarBucket].createSignedUrl(sanitizedPath, 1.days)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(MemberAvatarTag, "Unable to share supporter avatar ${avatar.id}", error)
            null
        }
    }

    fun getAvatarImageUrl(avatarId: String, catalog: List<AvatarCatalogItem>): String? {
        return catalog.find { it.id == avatarId }?.imageUrl
            ?: latestCachedMemberAvatar(avatarId)?.toFileUriString()
            ?: memberMetadata.firstOrNull { it.id == avatarId }?.let { toMemberCatalogFallbackItem(it).imageUrl }
    }

    fun invalidateCache() {
        standardRefreshJob?.cancel()
        standardRefreshJob = null
        memberRefreshJob?.cancel()
        memberRefreshJob = null
        cachedStandardCatalog = null
        cachedMemberCatalog = null
        standardMetadata = emptyList()
        memberMetadata = emptyList()
        standardCatalogLoaded = false
        memberCatalogLoaded = false
        lastStandardRefreshAtMs = 0L
        lastMemberRefreshAtMs = 0L
    }

    private fun refreshStandardCatalogInBackground() {
        if (standardRefreshJob?.isActive == true) return
        if (!isAvatarCatalogRefreshDue(lastStandardRefreshAtMs, SystemClock.elapsedRealtime())) return
        standardRefreshJob = scope.launch {
            try {
                fetchStandardAvatarCatalog()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(MemberAvatarTag, "Unable to refresh avatar catalog", error)
            }
        }
    }

    private fun refreshMemberCatalogInBackground() {
        if (memberRefreshJob?.isActive == true) return
        if (!isAvatarCatalogRefreshDue(lastMemberRefreshAtMs, SystemClock.elapsedRealtime())) return
        memberRefreshJob = scope.launch {
            try {
                fetchMemberAvatarCatalog()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(MemberAvatarTag, "Unable to refresh supporter avatar catalog", error)
            }
        }
    }

    private fun loadStoredCatalog(): StoredAvatarCatalogPayload? {
        val payload = memberCatalogStorage.loadAvatarCatalogPayload().orEmpty().trim()
        if (payload.isEmpty()) return null
        return runCatching {
            json.decodeFromString<StoredAvatarCatalogPayload>(payload)
        }.getOrNull()
    }

    private fun saveStoredCatalog() {
        memberCatalogStorage.saveAvatarCatalogPayload(
            json.encodeToString(
                StoredAvatarCatalogPayload(
                    standardItems = standardMetadata,
                    memberItems = memberMetadata,
                    standardLoaded = standardCatalogLoaded,
                    memberLoaded = memberCatalogLoaded
                )
            )
        )
    }

    private fun toStandardCatalogItem(
        item: SupabaseAvatarCatalogItem,
        backend: SyncBackendConfig = supabaseProvider.selectedBackend
    ): AvatarCatalogItem =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = avatarImageUrl(item.storagePath, backend),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor
        )

    private fun loadCachedMemberAvatar(item: SupabaseMemberAvatarCatalogItem): AvatarCatalogItem {
        val imageFile = memberAvatarFile(item).takeIf { it.isFile && it.length() > 0L }
        return if (imageFile != null) {
            toMemberCatalogItem(item, imageFile)
        } else {
            toMemberCatalogFallbackItem(item)
        }
    }

    private fun toMemberCatalogFallbackItem(item: SupabaseMemberAvatarCatalogItem): AvatarCatalogItem =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = avatarImageUrl(item.storagePath.trim().trimStart('/')),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor,
            memberOnly = true
        )

    private fun toMemberCatalogItem(item: SupabaseMemberAvatarCatalogItem, imageFile: File) =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = imageFile.toFileUriString(),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor,
            memberOnly = true
        )

    private fun avatarImageUrl(
        storagePath: String,
        backend: SyncBackendConfig = supabaseProvider.selectedBackend
    ): String {
        if (storagePath.startsWith("http://") || storagePath.startsWith("https://")) return storagePath
        // Fork patch (see class doc): selected backend's derived base, not the ServerConfiguration snapshot.
        return backend.avatarStorageUrl(storagePath)
    }

    private suspend fun cacheMemberAvatar(item: SupabaseMemberAvatarCatalogItem): File = withContext(Dispatchers.IO) {
        val imageFile = memberAvatarFile(item)
        if (imageFile.isFile && imageFile.length() > 0L) return@withContext imageFile

        val sanitizedPath = item.storagePath.trim().trimStart('/')
        val directory = imageFile.parentFile ?: return@withContext imageFile
        directory.mkdirs()
        val imageBytes = supabaseProvider.client.storage[MemberAvatarBucket].downloadAuthenticated(sanitizedPath)
        val temporaryFile = directory.resolve(".${imageFile.name}.tmp")
        temporaryFile.writeBytes(imageBytes)
        if (!temporaryFile.renameTo(imageFile)) {
            temporaryFile.copyTo(imageFile, overwrite = true)
            temporaryFile.delete()
        }
        rebuildCachedMemberAvatarIndex()
        imageFile
    }

    private fun memberAvatarFile(item: SupabaseMemberAvatarCatalogItem): File {
        val extension = item.storagePath.substringAfterLast('.', "img")
        .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
        ?: "img"
        return context.cacheDir.resolve("$MemberAvatarDirName/${item.id}-v${item.assetVersion}.$extension")
    }

    private fun latestCachedMemberAvatar(avatarId: String): File? = cachedMemberAvatarFiles[avatarId]

    private fun rebuildCachedMemberAvatarIndex() {
        val files = context.cacheDir.resolve(MemberAvatarDirName).listFiles()
            ?.filter { file -> file.isFile && file.length() > 0L }
            .orEmpty()
            .associateBy { it.name }
        cachedMemberAvatarFiles = latestMemberAvatarFileNames(files.keys).mapValues { files.getValue(it.value) }
    }

    private fun File.toFileUriString(): String {
        val uri = toURI().toString()
        return if (uri.startsWith("file:/") && !uri.startsWith("file:///")) {
            uri.replaceFirst("file:/", "file:///")
        } else {
            uri
        }
    }
}
