package com.nuvio.tv.data.repository

import com.nuvio.tv.core.diagnostics.LogRedaction
import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.core.addons.AddonLoadRetryPolicy
import com.nuvio.tv.core.build.AppFeaturePolicy
import com.nuvio.tv.core.streams.AddonSourcePolicy
import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.AddonDiscoveryState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.AddonSyncMerge
import com.nuvio.tv.core.sync.AddonSyncService
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * Scoped @Singleton on the class, not only on the @Binds in RepositoryModule. The binding scopes
 * the AddonRepository *interface*; anything injecting AddonRepositoryImpl directly would otherwise
 * get its own instance, with its own manifest cache, refresh clock and stateIn collector.
 */
@Singleton
class AddonRepositoryImpl(
    private val api: AddonApi,
    private val preferences: AddonPreferences,
    private val addonSyncService: AddonSyncService,
    private val authManager: AuthManager,
    private val context: Context,
    /**
     * The dispatcher backing syncScope, the manifest cache disk IO and installedAddonsFlow.
     * Injectable so tests can drive the flow and the background sweep on a test dispatcher
     * instead of racing real IO threads; production always gets Dispatchers.IO.
     */
    private val dispatcher: CoroutineDispatcher,
    /** Source of the refresh clock, injectable so the TTL policy can be tested without waiting. */
    private val clock: () -> Long,
    /** Revoked when an add-on is removed (null in tests that do not care). */
    private val trackingConsents: TrackingAddonConsents? = null,
    /** Optional disk-cache loader override for deterministic unit tests. */
    private val loadDiskManifests: (suspend () -> Map<String, Addon>?)? = null
) : AddonRepository {

    @Inject
    constructor(
        api: AddonApi,
        preferences: AddonPreferences,
        addonSyncService: AddonSyncService,
        authManager: AuthManager,
        @ApplicationContext context: Context,
        trackingConsents: TrackingAddonConsents
    ) : this(
        api = api,
        preferences = preferences,
        addonSyncService = addonSyncService,
        authManager = authManager,
        context = context,
        dispatcher = Dispatchers.IO,
        clock = System::currentTimeMillis,
        trackingConsents = trackingConsents
    )

    companion object {
        private const val TAG = "AddonRepository"
        private const val MANIFEST_CACHE_PREFS = "addon_manifest_cache"
        private const val MANIFEST_CACHE_KEY = "manifests_v2"
        private const val LEGACY_MANIFEST_CACHE_KEY = "manifests"
        private const val MANIFEST_SUFFIX = "/manifest.json"
        private const val MANIFEST_CACHE_TTL_MS = 6 * 60 * 60 * 1000L 
    }

    private val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
    private var syncJob: Job? = null
    var isSyncingFromRemote = false

    private fun canonicalizeUrl(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        // Separate path from query string so we can detect /manifest.json
        // even when the URL carries query parameters (e.g. configurable addons).
        val queryStart = trimmed.indexOf('?')
        val path = if (queryStart >= 0) trimmed.substring(0, queryStart) else trimmed
        val query = if (queryStart >= 0) trimmed.substring(queryStart) else ""
        val cleanPath = if (path.endsWith(MANIFEST_SUFFIX, ignoreCase = true)) {
            path.dropLast(MANIFEST_SUFFIX.length).trimEnd('/')
        } else {
            path.trimEnd('/')
        }
        return cleanPath + query
    }

    private fun normalizeUrl(url: String): String = canonicalizeUrl(url).lowercase()

    private fun triggerRemoteSync() {
        if (isSyncingFromRemote) {
            Log.d(TAG, "triggerRemoteSync: skipped (syncing from remote)")
            return
        }
        if (!authManager.canSync) {
            Log.d(TAG, "triggerRemoteSync: skipped (not authenticated, state=${authManager.authState.value})")
            return
        }
        Log.d(TAG, "triggerRemoteSync: scheduling push in 500ms")
        syncJob?.cancel()
        syncJob = syncScope.launch {
            delay(500)
            val result = addonSyncService.pushToRemote()
            Log.d(TAG, "triggerRemoteSync: push result=${result.isSuccess} ${result.exceptionOrNull()?.message ?: ""}")
        }
    }

    private val gson = Gson()
    private val manifestCache = mutableMapOf<String, Addon>()
    private val manifestCacheLock = Any()
    /**
     * TV-B (SHIELD ANR, Main in QueuedWork.processPendingWork on Activity stop): each manifest that landed called
     * `apply()` with the WHOLE cache, so a start-up sweep queued one full rewrite + fsync per add-on, and Android drains
     * that queue on Main when the Activity stops. Now: one synchronous `commit()` on [syncScope] (nothing is left in
     * QueuedWork), and a burst of landings folds into at most one further write of the latest snapshot.
     */
    // Declared before anything that can fetch during construction (installedAddonsFlow, init).
    private val manifestCacheWriter = com.nuvio.tv.core.util.CoalescingWriter(syncScope) {
        try {
            val snapshot = synchronized(manifestCacheLock) { manifestCache.toMap() }
            val prefs = context.getSharedPreferences(MANIFEST_CACHE_PREFS, Context.MODE_PRIVATE)
            prefs.edit().putString(MANIFEST_CACHE_KEY, gson.toJson(snapshot)).commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist manifest cache to disk", e)
        }
    }
    // Upstream: -1 until the disk cache has been read, so the first emission never fetches manifests
    // the disk cache already holds.
    private val manifestCacheRevision = MutableStateFlow(-1L)
    fun onDeviceSourcesChanged() { manifestCacheRevision.update { if (it < 0L) it else it + 1L } }
    private val _installedAddonsLoaded = MutableStateFlow(false)
    override val installedAddonsLoaded: StateFlow<Boolean> = _installedAddonsLoaded.asStateFlow()
    @Volatile
    private var lastManifestRefreshAttemptTime = 0L
    private var manifestRefreshJob: Job? = null
    private val manifestRefreshLock = Any()

    // Canonical manifest URLs whose last fetch failed / is running. A failed manifest used to stay a
    // catalog-less placeholder until the app restarted (Home showed only Continue Watching); these
    // drive the bounded retry in [AddonLoadRetryPolicy]. Declared before installedAddonsFlow, which
    // starts collecting (and fetching) during construction.
    private val failedManifestUrls = MutableStateFlow<Set<String>>(emptySet())
    private val inFlightManifestUrls = MutableStateFlow<Set<String>>(emptySet())
    /** True while the automatic ladder still owns the failures, so Home does not report them yet. */
    private val manifestRetryPending = MutableStateFlow(false)
    /** The ladder or a visit pass - one at a time, so retries never stack. */
    private var manifestRetryJob: Job? = null
    private val manifestRetryLock = Any()

    private val manifestRequestLock = kotlinx.coroutines.sync.Mutex()
    private val manifestRequests = mutableMapOf<String, kotlinx.coroutines.Deferred<NetworkResult<Addon>>>()


    init {
        syncScope.launch { loadManifestCacheFromDisk() }
    }

    private fun isCacheStale(): Boolean =
        clock() - lastManifestRefreshAttemptTime > MANIFEST_CACHE_TTL_MS

    /**
     * Scheduling is serialised so that the staleness check, the timestamp and the job assignment
     * happen as one step. Without the lock two recomputations can each observe a stale clock and
     * an inactive job before either launched coroutine runs, and both sweep - the timestamp alone
     * cannot prevent that, because it is written on the dispatcher rather than at the call site.
     *
     * The attempt is recorded here rather than after the fetches complete, so the record does not
     * depend on the sweep finishing or on fetchAddon staying exception-free. The cost is that a
     * cancelled sweep still counts as an attempt; nothing cancels this job or syncScope today, so
     * that only arises at process death, where the field dies with the process anyway.
     *
     * The policy this encodes is a minimum interval between refresh *starts*, not a guarantee of
     * freshness for a period after one completes. A sweep that outlived the TTL would therefore be
     * eligible to run again as soon as it finished. Do not "fix" that by moving the assignment to
     * completion: on an all-failed sweep that reinstates the bug this exists to prevent.
     */
    private fun scheduleManifestRefresh(urls: List<String>) {
        if (urls.isEmpty()) {
            // Nothing to attempt, so nothing is recorded - otherwise enabling an addon straight
            // afterwards inherits a full TTL window it never had.
            Log.d(TAG, "Background manifest refresh skipped: no enabled addons")
            return
        }
        synchronized(manifestRefreshLock) {
            if (manifestRefreshJob?.isActive == true) return
            // Re-checked under the lock: the caller tested this before we got here.
            if (!isCacheStale()) return
            lastManifestRefreshAttemptTime = clock()
            manifestRefreshJob = syncScope.launch {
                val refreshed = urls.map { url ->
                    async {
                        fetchAddon(url)
                    }
                }.awaitAll()
                // isCacheStale() is re-evaluated every time installedAddonsFlow's combine emits -
                // on any addon add, remove, rename, enable or disable, and on any manifest cache
                // mutation - so leaving the clock unset after a failed sweep makes each of those
                // schedule another full fetch of every addon, indefinitely, while offline or
                // while an addon is down. Manifests that are missing entirely are recovered by
                // the cache-miss path above, which does not consult this clock, so waiting out
                // the TTL here only delays refreshing manifests that are already cached and
                // usable.
                if (refreshed.any { it is NetworkResult.Success }) {
                    Log.d(TAG, "Background manifest refresh completed")
                } else {
                    Log.w(TAG, "Background manifest refresh failed for all ${urls.size} addon(s)")
                }
            }
        }
    }

    private fun readManifestCacheFromDisk(): Map<String, Addon>? {
        val prefs = context.getSharedPreferences(MANIFEST_CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(LEGACY_MANIFEST_CACHE_KEY)) {
            prefs.edit().remove(LEGACY_MANIFEST_CACHE_KEY).commit() // on [dispatcher]: nothing left for QueuedWork
        }
        val json = prefs.getString(MANIFEST_CACHE_KEY, null) ?: return null
        val type = object : TypeToken<Map<String, Addon>>() {}.type
        return gson.fromJson(json, type)
    }

    private suspend fun loadManifestCacheFromDisk() = kotlinx.coroutines.withContext(dispatcher) {
        try {
            val cached = (loadDiskManifests?.invoke() ?: readManifestCacheFromDisk() ?: return@withContext)
                .mapValues { (_, addon) ->
                    // A manifest persisted before the store gate (or by an older build) may still carry
                    // a stream resource; the disk cache is a parse point too.
                    AddonSourcePolicy.manifestForBuild(addon, AppFeaturePolicy.addonStreamSourcesEnabled)
                }
            synchronized(manifestCacheLock) {
                manifestCache.putAll(cached)
            }
            Log.d(TAG, "Loaded ${cached.size} cached manifests from disk")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load manifest cache from disk", e)
        } finally {
            manifestCacheRevision.update { if (it < 0L) 0L else it + 1L }
        }
    }

    private fun persistManifestCacheToDisk() = manifestCacheWriter.request()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val addonDiscoveryFlow: kotlinx.coroutines.flow.StateFlow<AddonDiscoveryState> =
        combine(
            preferences.installedAddonUrls,
            preferences.userSetNames,
            preferences.addonEnabledStates,
            manifestCacheRevision.filter { it >= 0L }
        ) { urls, names, enabledStates, _ -> Triple(urls, names, enabledStates) }
        .flatMapLatest { (urls, userNames, enabledStates) ->
            flow {
                if (urls.isEmpty()) {
                    emit(AddonDiscoveryState(initialized = true))
                    return@flow
                }

                val enabledByUrl = enabledStates.mapKeys { (url, _) -> canonicalizeUrl(url) }
                val cached = urls.mapNotNull { url ->
                    val canonical = canonicalizeUrl(url)
                    val enabled = enabledByUrl[canonical] ?: true
                    getCachedManifest(canonical)
                        ?.copy(enabled = enabled)
                        ?: if (!enabled) placeholderAddon(canonical, userNames, enabled) else null
                }
                val pending = urls.map(::canonicalizeUrl).filterTo(linkedSetOf()) {
                    (enabledByUrl[it] ?: true) && com.nuvio.tv.core.sources.DeviceSources.addonAllowed(it) && getCachedManifest(it) == null
                }
                emit(AddonDiscoveryState(
                    addons = applyDisplayNames(cached, userNames, enabledByUrl),
                    pendingUrls = pending,
                    initialized = true
                ))

                val hasCacheMiss = urls.any { url ->
                    val canonical = canonicalizeUrl(url)
                    (enabledByUrl[canonical] ?: true) && com.nuvio.tv.core.sources.DeviceSources.addonAllowed(canonical) && getCachedManifest(canonical) == null
                }
                if (hasCacheMiss) {
                    val fresh = coroutineScope {
                        urls.map { url ->
                            async {
                                val canonical = canonicalizeUrl(url)
                                val enabled = enabledByUrl[canonical] ?: true
                                if (!enabled || !com.nuvio.tv.core.sources.DeviceSources.addonAllowed(canonical)) {
                                    return@async getCachedManifest(canonical)
                                        ?.copy(enabled = enabled)
                                        ?: placeholderAddon(canonical, userNames, enabled = enabled)
                                }
                                // On failure fall back to a placeholder rather than null. Returning
                                // null drops the addon from the emitted list entirely, so an installed
                                // URL whose manifest has never been fetched successfully becomes
                                // invisible in the addon manager - and unremovable, because removal is
                                // driven by the listed row. The disabled branch above already does this.
                                // A placeholder carries no resources or catalogs, so it is not queried
                                // for streams and contributes no catalog rows until a real manifest
                                // arrives.
                                (getCachedManifest(canonical) ?: when (val result = fetchAddon(url)) {
                                    is NetworkResult.Success -> result.data
                                    else -> placeholderAddon(canonical, userNames, enabled)
                                }).copy(enabled = enabled)
                            }
                        }.awaitAll()
                    }

                    if (fresh != cached) {
                        emit(AddonDiscoveryState(
                            addons = applyDisplayNames(fresh, userNames, enabledByUrl),
                            failedUrls = pending.filterTo(linkedSetOf()) { getCachedManifest(it) == null },
                            initialized = true
                        ))
                    }
                    // Still a miss after fetching means a fetch failed: retry just those, on the ladder.
                    val stillMissing = urls.any { url ->
                        val canonical = canonicalizeUrl(url)
                        (enabledByUrl[canonical] ?: true) && com.nuvio.tv.core.sources.DeviceSources.addonAllowed(canonical) && getCachedManifest(canonical) == null
                    }
                    if (stillMissing) scheduleManifestRetryLadder()
                } else if (isCacheStale() && urls.isNotEmpty()) {
                    scheduleManifestRefresh(
                        urls.filter { url -> enabledByUrl[canonicalizeUrl(url)] ?: true }
                    )
                }
            }.flowOn(dispatcher)
        }
        .stateIn(syncScope, SharingStarted.Eagerly, AddonDiscoveryState())

    init {
        // Upstream installedAddonsLoaded: true once the cached set is usable (no enabled miss, or at
        // least one enabled add-on ready) or the fetch pass ended; never back to false. Read from the
        // StateFlow, so getInstalledAddons() already holds that list when the flag flips.
        syncScope.launch {
            addonDiscoveryFlow.first { state ->
                state.initialized && (state.pendingUrls.isEmpty() || state.addons.any { it.enabled })
            }
            _installedAddonsLoaded.value = true
        }
    }

    override fun getAddonDiscoveryState(): Flow<AddonDiscoveryState> = addonDiscoveryFlow
    override fun getInstalledAddons(): Flow<List<Addon>> = addonDiscoveryFlow.map { it.addons }.distinctUntilChanged()


    override suspend fun fetchAddon(baseUrl: String): NetworkResult<Addon> {
        val installation = kotlinx.coroutines.currentCoroutineContext()[com.nuvio.tv.core.sources.AddonInstallationRequest]
        val cleanBaseUrl = canonicalizeUrl(baseUrl)
        val request = manifestRequestLock.withLock {
            manifestRequests[cleanBaseUrl]?.let { return@withLock it }
            lateinit var work: kotlinx.coroutines.Deferred<NetworkResult<Addon>>
            work = syncScope.async(context = installation ?: kotlin.coroutines.EmptyCoroutineContext, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val queryStart = cleanBaseUrl.indexOf('?')
                val basePath = if (queryStart >= 0) cleanBaseUrl.substring(0, queryStart).trimEnd('/') else cleanBaseUrl
                val baseQuery = if (queryStart >= 0) cleanBaseUrl.substring(queryStart) else ""
                val manifestUrl = "$basePath/manifest.json$baseQuery"
                inFlightManifestUrls.update { it + cleanBaseUrl }
                try {
                    recordManifestOutcome(cleanBaseUrl, fetchManifest(cleanBaseUrl, manifestUrl))
                } finally {
                    inFlightManifestUrls.update { it - cleanBaseUrl }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        manifestRequestLock.withLock {
                            if (manifestRequests[cleanBaseUrl] === work) manifestRequests.remove(cleanBaseUrl)
                        }
                    }
                }
            }
            manifestRequests[cleanBaseUrl] = work
            work
        }
        request.start()
        // The catalog repository owns this shared work: cancelling one source picker only detaches it.
        return request.await()
    }

    private fun recordManifestOutcome(cleanBaseUrl: String, result: NetworkResult<Addon>): NetworkResult<Addon> {
        when (result) {
            is NetworkResult.Success -> failedManifestUrls.update { it - cleanBaseUrl }
            is NetworkResult.Error -> failedManifestUrls.update { it + cleanBaseUrl }
            NetworkResult.Loading -> Unit
        }
        return result
    }

    private suspend fun fetchManifest(cleanBaseUrl: String, manifestUrl: String): NetworkResult<Addon> {
        return when (val result = safeApiCall(context) { api.getManifest(manifestUrl) }) {
            is NetworkResult.Success -> {
                val addon = AddonSourcePolicy.manifestForBuild(
                    result.data.toDomain(cleanBaseUrl),
                    AppFeaturePolicy.addonStreamSourcesEnabled
                )
                if (putCachedManifestIfChanged(cleanBaseUrl, addon)) {
                    Log.d(TAG, "Updated addon manifest cache url=${LogRedaction.url(cleanBaseUrl)} version=${addon.version} configVersion=${addon.configVersion}")
                }
                NetworkResult.Success(addon)
            }
            is NetworkResult.Error -> {
                Log.w(TAG, "Failed to fetch addon manifest for url=${LogRedaction.url(manifestUrl)} code=${result.code} message=${LogRedaction.text(result.message)}")
                result
            }
            NetworkResult.Loading -> NetworkResult.Loading
        }
    }

    override fun unresolvedManifestFailures(): Flow<Set<String>> =
        combine(
            failedManifestUrls,
            manifestRetryPending,
            preferences.installedAddonUrls,
            preferences.addonEnabledStates,
            manifestCacheRevision
        ) { failed, retryPending, urls, enabledStates, _ ->
            if (retryPending || failed.isEmpty()) return@combine emptySet()
            val enabledByUrl = enabledStates.mapKeys { (url, _) -> canonicalizeUrl(url) }
            urls.map(::canonicalizeUrl)
                .filter { it in failed && (enabledByUrl[it] ?: true) && com.nuvio.tv.core.sources.DeviceSources.addonAllowed(it) && getCachedManifest(it) == null }
                .toSet()
        }.distinctUntilChanged()

    /** One pass over the failed manifests (Home resumed, or Retry); no request when none failed. */
    override fun retryFailedManifests() {
        synchronized(manifestRetryLock) {
            if (manifestRetryJob?.isActive == true) return
            if (failedManifestUrls.value.isEmpty()) return
            manifestRetryJob = syncScope.launch { retryFailedManifestsOnce() }
        }
    }

    private fun scheduleManifestRetryLadder() {
        synchronized(manifestRetryLock) {
            if (manifestRetryJob?.isActive == true) return
            manifestRetryPending.value = true
            manifestRetryJob = syncScope.launch {
                try {
                    val retries = AddonLoadRetryPolicy.runLadder { retryFailedManifestsOnce() }
                    Log.d(TAG, "Manifest retry ladder finished after $retries retr(y/ies)")
                } finally {
                    manifestRetryPending.value = false
                }
            }
        }
    }

    /** Fetches what is still failing once; true when something is still failing afterwards. */
    private suspend fun retryFailedManifestsOnce(): Boolean {
        val installed = preferences.installedAddonUrls.first().map(::canonicalizeUrl)
        val enabledByUrl = preferences.addonEnabledStates.first().mapKeys { (url, _) -> canonicalizeUrl(url) }
        val loaded = synchronized(manifestCacheLock) { manifestCache.keys.toSet() }
        val toRetry = AddonLoadRetryPolicy.manifestsToRetry(
            enabledUrls = installed.filter { enabledByUrl[it] ?: true },
            loadedUrls = loaded,
            failedUrls = failedManifestUrls.value,
            inFlightUrls = inFlightManifestUrls.value
        )
        if (toRetry.isEmpty()) return false
        Log.d(TAG, "Retrying ${toRetry.size} failed addon manifest(s)")
        coroutineScope { toRetry.map { url -> async { fetchAddon(url) } }.awaitAll() }
        return toRetry.any { getCachedManifest(it) == null }
    }

    override suspend fun addAddon(url: String) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.addAddon(cleanUrl)) return
        com.nuvio.tv.core.telemetry.FirstRun.sourceAdded(com.nuvio.tv.core.telemetry.FirstRunVocab.KIND_ADDON, com.nuvio.tv.core.telemetry.FirstRunVocab.VIA_MANUAL)
        triggerRemoteSync()
    }

    override suspend fun removeAddon(url: String) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.removeAddon(cleanUrl)) return
        trackingConsents?.revoke(cleanUrl)
        if (removeCachedManifest(cleanUrl)) {
            persistManifestCacheToDisk()
            bumpManifestCacheRevision()
        }
        triggerRemoteSync()
    }

    override suspend fun setAddonOrder(urls: List<String>) {
        if (!preferences.setAddonOrder(urls)) return
        triggerRemoteSync()
    }

    override suspend fun setAddonEnabled(url: String, enabled: Boolean) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.setAddonEnabled(cleanUrl, enabled)) return
        if (enabled && getCachedManifest(cleanUrl) == null) {
            fetchAddon(cleanUrl)
        }
        triggerRemoteSync()
    }

    suspend fun reconcileWithRemoteAddonUrls(
        remoteUrls: List<String>,
        removeMissingLocal: Boolean = true
    ) {
        val normalizedRemote = remoteUrls
            .map { canonicalizeUrl(it) }
            .filter { it.isNotBlank() }
            .distinctBy { normalizeUrl(it) }
        val remoteSet = normalizedRemote.map { normalizeUrl(it) }.toSet()

        val initialLocalUrls = preferences.installedAddonUrls.first()

        val localByNormalized = linkedMapOf<String, String>()
        initialLocalUrls.forEach { url ->
            localByNormalized.putIfAbsent(normalizeUrl(url), canonicalizeUrl(url))
        }

        val remoteOrdered = normalizedRemote.map { remote ->
            localByNormalized[normalizeUrl(remote)] ?: remote
        }

        val readsPrimaryAddons = preferences.readsPrimaryAddons()
        // Honor removal even when the server list is empty — deleting every addon on another
        // device must stick (parity with upstream 1854dfc3c). What the server has never seen is
        // different: an edit whose push was skipped (no session) or failed is merged up rather
        // than overwritten, which is what lost a user's whole addon set between desktop and TV.
        val merge = when {
            !removeMissingLocal -> null
            readsPrimaryAddons -> AddonSyncMerge.Outcome(urls = remoteOrdered, pushNeeded = false)
            else -> AddonSyncMerge.merge(
                local = initialLocalUrls.map { canonicalizeUrl(it) },
                remote = remoteOrdered,
                lastSynced = preferences.getSyncedAddonUrlsOrDefaults().map { canonicalizeUrl(it) },
                key = ::normalizeUrl,
            )
        }

        val finalList = merge?.urls ?: run {
            val extras = initialLocalUrls
                .map { canonicalizeUrl(it) }
                .filter { normalizeUrl(it) !in remoteSet }
            remoteOrdered + extras
        }
        val finalSet = finalList.map { normalizeUrl(it) }.toSet()

        val removedAny = initialLocalUrls
            .filter { normalizeUrl(it) !in finalSet }
            .map { canonicalizeUrl(it) }
            .fold(false) { removed, url -> removeCachedManifest(url) || removed }
        if (removedAny) {
            persistManifestCacheToDisk()
            bumpManifestCacheRevision()
        }

        val currentCanonical = initialLocalUrls.map { canonicalizeUrl(it) }
        if (finalList != currentCanonical) {
            preferences.setAddonOrder(finalList)
            // First-run funnel: a pull that brings a user add-on this device did not have (the factory two do not count).
            if (com.nuvio.tv.core.telemetry.FirstRunInstallSignals.userAddonUrls(
                    finalList.filter { f -> currentCanonical.none { normalizeUrl(it) == normalizeUrl(f) } },
                    com.nuvio.tv.data.local.AddonPreferences.DEFAULT_ADDON_URLS,
                ).isNotEmpty()
            ) com.nuvio.tv.core.telemetry.FirstRun.sourceAdded(com.nuvio.tv.core.telemetry.FirstRunVocab.KIND_ADDON, com.nuvio.tv.core.telemetry.FirstRunVocab.VIA_SYNC)
        }

        when {
            merge == null -> Unit
            merge.pushNeeded -> {
                // Direct push: triggerRemoteSync() is suppressed while the caller holds
                // isSyncingFromRemote. On failure the last-synced list stays as it was, so the
                // next pull merges these again instead of dropping them.
                Log.i(TAG, "reconcile: local addon changes never reached the server; merging them up")
                addonSyncService.pushToRemote()
            }
            !readsPrimaryAddons -> preferences.setSyncedAddonUrls(finalList)
        }
    }

    private fun placeholderAddon(
        url: String,
        userSetNames: Map<String, String>,
        enabled: Boolean
    ): Addon {
        val canonical = canonicalizeUrl(url)
        val displayName = (userSetNames[canonical] ?: userSetNames[url])?.takeIf { it.isNotBlank() }
            ?: canonical.substringBefore("?").substringAfterLast("/").ifBlank { canonical }
        return Addon(
            id = canonical,
            name = displayName,
            displayName = displayName,
            version = "",
            description = null,
            logo = null,
            baseUrl = canonical,
            catalogs = emptyList(),
            types = emptyList(),
            rawTypes = emptyList(),
            resources = emptyList(),
            enabled = enabled
        )
    }

    private fun applyDisplayNames(
        addons: List<Addon>,
        userSetNames: Map<String, String>,
        enabledStates: Map<String, Boolean>
    ): List<Addon> {
        val withUserNames = addons.map { addon ->
            val canonical = canonicalizeUrl(addon.baseUrl)
            val userSetName = userSetNames[canonical] ?: userSetNames[addon.baseUrl]
            val enabled = enabledStates[canonical] ?: addon.enabled
            if (!userSetName.isNullOrBlank() && userSetName != addon.name) {
                addon.copy(displayName = userSetName, enabled = enabled, devicePreferenceEpoch = com.nuvio.tv.core.sources.DeviceSources.epoch)
            } else {
                addon.copy(enabled = enabled, devicePreferenceEpoch = com.nuvio.tv.core.sources.DeviceSources.epoch)
            }
        }

        val unrenamed = withUserNames.filter { it.displayName == it.name }
        val nameCounts = mutableMapOf<String, Int>()
        for (addon in unrenamed) {
            nameCounts[addon.name] = (nameCounts[addon.name] ?: 0) + 1
        }

        val nameCounters = mutableMapOf<String, Int>()
        return withUserNames.map { addon ->
            if (addon.displayName != addon.name) {
                addon
            } else if ((nameCounts[addon.name] ?: 0) <= 1) {
                addon
            } else {
                val occurrence = (nameCounters[addon.name] ?: 0) + 1
                nameCounters[addon.name] = occurrence
                if (occurrence == 1) {
                    addon
                } else {
                    addon.copy(displayName = "${addon.name} ($occurrence)")
                }
            }
        }
    }

    private fun getCachedManifest(url: String): Addon? =
        synchronized(manifestCacheLock) { manifestCache[url] }

    private fun putCachedManifestIfChanged(url: String, addon: Addon): Boolean {
        val changed = synchronized(manifestCacheLock) {
            val existing = manifestCache[url]
            if (existing == null || hasManifestChanged(existing, addon)) {
                manifestCache[url] = addon
                true
            } else {
                false
            }
        }
        if (changed) {
            persistManifestCacheToDisk()
            bumpManifestCacheRevision()
        }
        return changed
    }

    private fun removeCachedManifest(url: String): Boolean =
        synchronized(manifestCacheLock) {
            manifestCache.remove(url) != null
        }

    private fun bumpManifestCacheRevision() {
        // scheduleManifestRefresh fetches every addon in parallel and each success can call
        // this through putCachedManifestIfChanged, so a plain read-modify-write can lose an
        // increment and with it one re-emission of installedAddonsFlow.
        manifestCacheRevision.update { if (it < 0L) it else it + 1L }
    }

    private fun hasManifestChanged(existing: Addon, incoming: Addon): Boolean =
        existing.id != incoming.id ||
            existing.name != incoming.name ||
            existing.version != incoming.version ||
            existing.description != incoming.description ||
            existing.logo != incoming.logo ||
            existing.background != incoming.background ||
            existing.baseUrl != incoming.baseUrl ||
            existing.catalogs != incoming.catalogs ||
            existing.types != incoming.types ||
            existing.rawTypes != incoming.rawTypes ||
            existing.resources != incoming.resources ||
            existing.idPrefixes != incoming.idPrefixes ||
            existing.behaviorHints != incoming.behaviorHints ||
            existing.stremioAddonsConfig != incoming.stremioAddonsConfig ||
            existing.manifestLanguage != incoming.manifestLanguage ||
            existing.configVersion != incoming.configVersion
}
