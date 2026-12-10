package com.nuvio.tv.data.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.AddonStreams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class StreamSearchRequestKey(
    val profileId: Int,
    val type: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    val sourceConfiguration: String,
    val searchMode: String = "",
    val priorityBingeGroup: String = ""
)

/**
 * Keeps a small set of source searches alive independently of UI collectors.
 * Completed results are memory-only and short-lived because addon URLs may expire.
 */
internal class StreamSearchSessionCache(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMs: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val completedTtlMs: Long = DEFAULT_COMPLETED_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val interruptedResult: () -> NetworkResult.Error = { NetworkResult.Error("Source search interrupted. Try again.") },
    /**
     * Fork (item 12): may this finished result be kept and handed to a later observer? Wired to
     * [StreamSearchCachePolicy.mayCacheResult]: a result holding an IPTV, single-use or media-server stream
     * is never retained, never shared and never peeked.
     */
    private val mayRetain: (List<AddonStreams>) -> Boolean = { true }
) {
    private data class Snapshot(
        val result: NetworkResult<List<AddonStreams>>,
        val version: Long,
        val isComplete: Boolean
    )

    private class Session(
        val state: MutableStateFlow<Snapshot>
    ) {
        lateinit var job: Job
        @Volatile var invalidated: Boolean = false
        var completedAtMs: Long? = null
        var lastSuccessfulResult: NetworkResult.Success<List<AddonStreams>>? = null
    }

    private val mutex = Mutex()
    private val sessions = LinkedHashMap<StreamSearchRequestKey, Session>(16, 0.75f, true)

    fun observe(
        key: StreamSearchRequestKey,
        forceRefresh: Boolean,
        producer: () -> Flow<NetworkResult<List<AddonStreams>>>
    ): Flow<NetworkResult<List<AddonStreams>>> = observe(key, forceRefresh, shareInFlight = true, producer = producer)

    /**
     * [shareInFlight] false (fork, item 12): the search can reach an own source (IPTV / media-server match
     * lanes), so it never joins a search still running for another observer; only a finished, policy-clean
     * result is reused.
     */
    fun observe(
        key: StreamSearchRequestKey,
        forceRefresh: Boolean,
        shareInFlight: Boolean,
        producer: () -> Flow<NetworkResult<List<AddonStreams>>>
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        val session = acquireSession(key, forceRefresh, producer, shareInFlight)
        var emittedVersion = -1L
        emitAll(
            session.state.transformWhile { snapshot ->
                if (snapshot.version != emittedVersion) {
                    emittedVersion = snapshot.version
                    emit(snapshot.result)
                }
                !snapshot.isComplete
            }
        )
    }

    /**
     * Streams already held for this episode, without starting a search.
     * The addon, plugin, and debrid setup must match. A different search mode for the
     * same preferred plugin is still visible. When the caller names a plugin priority,
     * another plugin's cache is not returned. When the caller does not, a single
     * cached priority is used; several competing priorities are left unresolved.
     */
    suspend fun peek(key: StreamSearchRequestKey): List<AddonStreams>? = mutex.withLock {
        removeExpiredLocked()
        val matches = sessions.filterKeys { it.matchesCachedRequest(key) }
        if (matches.isEmpty()) return@withLock null
        val samePriority = matches.filterKeys { it.priorityBingeGroup == key.priorityBingeGroup }
        val candidates = when {
            samePriority.isNotEmpty() -> samePriority
            key.priorityBingeGroup.isNotEmpty() -> return@withLock null
            matches.keys.map { it.priorityBingeGroup }.distinct().size == 1 -> matches
            else -> return@withLock null
        }
        val ordered = candidates.entries.sortedWith(
            compareByDescending<Map.Entry<StreamSearchRequestKey, Session>> { it.key == key }
                .thenByDescending { it.key.searchMode.isEmpty() }
        )
        ordered.firstNotNullOfOrNull { retainableData(it.value)?.takeIf { streams -> streams.isNotEmpty() } }
            ?: ordered.firstNotNullOfOrNull { retainableData(it.value) }
    }

    private suspend fun acquireSession(
        key: StreamSearchRequestKey,
        forceRefresh: Boolean,
        producer: () -> Flow<NetworkResult<List<AddonStreams>>>,
        shareInFlight: Boolean
    ): Session {
        var created: Session? = null
        val selected = mutex.withLock {
            removeExpiredLocked()
            removeObsoleteSessionsLocked(key)

            if (forceRefresh) {
                sessions.remove(key)?.cancelAndComplete()
            } else {
                sessions[key]?.let { existing ->
                    if (isShareable(existing, shareInFlight)) return@withLock existing
                    // Detached, not cancelled: its own observer still gets its answer, nobody else does.
                    sessions.remove(key)
                }
            }

            createSession(key, producer).also { session ->
                sessions[key] = session
                trimToSizeLocked()
                created = session
            }
        }
        withContext(NonCancellable) {
            created?.job?.start()
        }
        return selected
    }

    private fun createSession(
        key: StreamSearchRequestKey,
        producer: () -> Flow<NetworkResult<List<AddonStreams>>>
    ): Session {
        val session = Session(
            MutableStateFlow(
                Snapshot(
                    result = NetworkResult.Loading,
                    version = 0L,
                    isComplete = false
                )
            )
        )
        session.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                producer().collect { result ->
                    if (result is NetworkResult.Success && result.data.isNotEmpty()) {
                        session.lastSuccessfulResult = result
                    }
                    session.state.update { current ->
                        Snapshot(
                            result = result,
                            version = current.version + 1,
                            isComplete = false
                        )
                    }
                }
            } catch (error: CancellationException) {
                if (!session.invalidated) session.state.update { current ->
                    Snapshot(interruptedResult(), current.version + 1, isComplete = false)
                }
                throw error
            } catch (error: Throwable) {
                session.state.update { current ->
                    Snapshot(
                        result = NetworkResult.Error(error.message ?: "Failed to fetch streams"),
                        version = current.version + 1,
                        isComplete = false
                    )
                }
            } finally {
                withContext(NonCancellable) { completeSession(key, session) }
            }
        }
        return session
    }

    private suspend fun completeSession(key: StreamSearchRequestKey, session: Session) {
        mutex.withLock {
            if (session.invalidated) return@withLock
            val lastSuccess = session.lastSuccessfulResult
            val endsInSuccess = session.state.value.result is NetworkResult.Success
            // Only a result with something to play may be put back over a final failure: lanes that answered
            // with no links (F38) would otherwise show the failure as "no links".
            val restorable = lastSuccess?.takeIf { success -> success.data.any { it.streams.isNotEmpty() } }
            // Retire a failed/cancelled entry before observers see completion and can ask again.
            // Fork (item 12): an own-source / single-use / media-server result is never kept for reuse.
            val finalData = (restorable ?: lastSuccess)?.data
            val retainable = finalData != null && mayRetain(finalData)
            if (sessions[key] === session) {
                if ((restorable != null || (endsInSuccess && lastSuccess != null)) && retainable) session.completedAtMs = nowMs()
                else sessions.remove(key)
            }
            session.state.update { current ->
                if (restorable != null && current.result !is NetworkResult.Success) {
                    Snapshot(restorable, current.version + 1, isComplete = true)
                } else current.copy(isComplete = true)
            }
        }
    }

    private fun removeObsoleteSessionsLocked(requestedKey: StreamSearchRequestKey) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val (existingKey, session) = iterator.next()
            val belongsToAnotherProfile = existingKey.profileId != requestedKey.profileId
            // Search mode and the preferred plugin are different sessions for the same
            // episode, not a new addon setup. Replacing one must not abort the other.
            val sourceConfigurationChanged = existingKey.matchesMediaRequest(requestedKey) &&
                existingKey.sourceConfiguration != requestedKey.sourceConfiguration
            if (belongsToAnotherProfile || sourceConfigurationChanged) {
                iterator.remove()
                session.cancelAndComplete()
            }
        }
    }

    private fun removeExpiredLocked() {
        val now = nowMs()
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val session = iterator.next().value
            val completedAt = session.completedAtMs ?: continue
            if (now - completedAt >= completedTtlMs) {
                iterator.remove()
                session.cancelAndComplete()
            }
        }
    }

    private fun trimToSizeLocked() {
        while (sessions.size > maxEntries) {
            val iterator = sessions.entries.iterator()
            if (!iterator.hasNext()) return
            val session = iterator.next().value
            iterator.remove()
            session.cancelAndComplete()
        }
    }

    private fun Session.cancelAndComplete() {
        invalidated = true
        state.update { current -> current.copy(isComplete = true) }
        job.cancel()
    }

    /** A finished session is in the map only if it passed [mayRetain]; a running one is checked as it stands. */
    private fun isShareable(session: Session, shareInFlight: Boolean): Boolean {
        if (session.completedAtMs != null) return true
        if (!shareInFlight) return false
        return snapshotData(session)?.let(mayRetain) != false
    }

    private fun retainableData(session: Session): List<AddonStreams>? =
        snapshotData(session)?.takeIf(mayRetain)

    private fun snapshotData(session: Session): List<AddonStreams>? =
        (session.state.value.result as? NetworkResult.Success)?.data
            ?: session.lastSuccessfulResult?.data

    private fun StreamSearchRequestKey.matchesMediaRequest(other: StreamSearchRequestKey): Boolean =
        profileId == other.profileId &&
            type == other.type &&
            videoId == other.videoId &&
            season == other.season &&
            episode == other.episode

    private fun StreamSearchRequestKey.matchesCachedRequest(other: StreamSearchRequestKey): Boolean =
        matchesMediaRequest(other) && sourceConfiguration == other.sourceConfiguration

    private companion object {
        const val DEFAULT_COMPLETED_TTL_MS = 15 * 60 * 1_000L
        const val DEFAULT_MAX_ENTRIES = 12
    }
}
