package com.nuvio.tv.data.mediaserver

import android.util.Log
import com.nuvio.tv.core.profile.ProfileScopedCredentialStore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.random.Random

data class ServersUiState(
    val connections: List<ServerConnection> = emptyList(),
    val failures: Map<String, ServerFailure> = emptyMap(),
    val revision: Int = 0,
    val loadingLibraries: Set<String> = emptySet(),
    /** The profile [connections] belong to; null before the first load and after a sign-out. */
    val profileId: Int? = null
) {
    val enabledConnections: List<ServerConnection>
        get() = connections.filter { it.availableOnDevice }
}

class ServerRepository(
    private val persistence: ServerPersistence,
    val providers: List<ServerProvider>,
    private val scope: CoroutineScope,
    initialProfileId: Int = 1,
    private val trust: ServerTrust? = null
) : ProfileScopedCredentialStore {
    internal var managedSessionRefresher: (suspend (Int, Boolean) -> Unit)? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val mutableState = MutableStateFlow(ServersUiState())
    val uiState: StateFlow<ServersUiState> = mutableState.asStateFlow()
    private val mutableManagedNotice = MutableStateFlow<ManagedBridgeNotice?>(null)
    /** Why the managed add-on connection is not usable right now; null when fine or absent. */
    val managedNotice: StateFlow<ManagedBridgeNotice?> = mutableManagedNotice.asStateFlow()
    internal fun setManagedNotice(value: ManagedBridgeNotice?) { mutableManagedNotice.value = value }

    @Volatile
    private var activeProfileId = initialProfileId

    @Volatile
    private var loadedProfileId: Int? = null

    @Volatile
    private var generation = 0L
    private var tokens = emptyMap<String, String>()
    private var pendingPush = false
    private var syncedKeys: Set<String>? = null
    private var libraryRefreshPending = false
    private var localVersion = 0L
    private val mutableLocalChanges = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    private val renewals = ConcurrentHashMap<String, Mutex>()
    val localChanges: SharedFlow<Int> = mutableLocalChanges.asSharedFlow()

    fun onDeviceSourcesChanged() {
        synchronized(lock) {
            generation += 1
            libraryLoadEpoch += 1
            mutableState.update { it.copy(revision = it.revision + 1) }
        }
    }
    fun ensureLoaded() {
        synchronized(lock) {
            val profileId = activeProfileId
            if (loadedProfileId != profileId) load(profileId)
        }
    }

    fun selectProfile(profileId: Int) {
        activeProfileId = profileId
        ensureLoaded()
    }

    fun profileDeviceId(clientId: String): String {
        val profileId = loadedProfileId ?: activeProfileId
        return if (profileId == 1) clientId else "$clientId-p$profileId"
    }

    fun connection(connectionId: String): ServerConnection? {
        ensureLoaded()
        return mutableState.value.connections.firstOrNull { it.id == connectionId }
    }

    /** [connectionId] as [profileId] stores it, or null while another profile's connections are loaded. */
    fun connection(connectionId: String, profileId: Int): ServerConnection? {
        ensureLoaded()
        val state = mutableState.value
        if (state.profileId != profileId) return null
        return state.connections.firstOrNull { it.id == connectionId }
    }

    fun enabledConnections(): List<ServerConnection> {
        ensureLoaded()
        return mutableState.value.enabledConnections
    }

    fun provider(connection: ServerConnection): ServerProvider? = providers.firstOrNull { it.id == connection.providerId }

    fun sourceLabel(connection: ServerConnection): String =
        "${provider(connection)?.displayName ?: connection.providerId} · ${connection.name}"

    fun session(connectionId: String): ServerSession? {
        val connection = connection(connectionId)?.takeIf { it.availableOnDevice } ?: return null
        val token = synchronized(lock) { tokens[connection.credentialRef] } ?: return null
        return ServerSession(connection, token)
    }

    suspend fun <T> call(
        connectionId: String,
        block: suspend (ServerProvider, ServerSession) -> T
    ): T = callWithProfile(connectionId, block).second

    suspend fun <T> callWithProfile(
        connectionId: String,
        block: suspend (ServerProvider, ServerSession) -> T
    ): Pair<Int, T> {
        ensureLoaded()
        connection(connectionId)?.takeIf { it.managedBridgeId != null && it.availableOnDevice &&
            (it.managedExpiresAtMs < System.currentTimeMillis() + 15 * 60_000 ||
                synchronized(lock) { tokens[it.credentialRef].isNullOrBlank() } || mutableState.value.failures[it.id] == ServerFailure.AUTH_REQUIRED) }?.let {
            managedSessionRefresher?.invoke(activeProfileId, mutableState.value.failures[it.id] == ServerFailure.AUTH_REQUIRED)
        }
        val connection = connection(connectionId) ?: throw ServerException(ServerFailure.NOT_FOUND)
        // Upstream: the profile the call was made for; a profile switch mid-call drops the result.
        val callProfileId = loadedProfileId ?: activeProfileId
        if (!connection.availableOnDevice) throw ServerException(ServerFailure.UNREACHABLE)
        val session = session(connectionId) ?: throw ServerException(ServerFailure.AUTH_REQUIRED)
        val provider = provider(session.connection) ?: throw ServerException(ServerFailure.UNSUPPORTED)
        val startedScope = libraryLoadEpoch
        fun isCurrent() = startedScope == libraryLoadEpoch &&
            mutableState.value.connections.firstOrNull { it.id == connectionId } == connection
        return try {
            val result = com.nuvio.tv.core.sources.DeviceSources.guarded("media_server","${connection.providerId}|${connection.remoteServerId}|${connection.remoteUserId}") {
                val current = if (provider.renewalDue(session)) renewedAhead(provider, session) else session
                try {
                    block(provider, current)
                } catch (error: ServerException) {
                    if (error.failure != ServerFailure.AUTH_REQUIRED) throw error
                    val renewed = renewed(provider, current, error) ?: throw error
                    block(provider, renewed)
                }
            }
            if (!isCurrent() || loadedProfileId != callProfileId) throw CancellationException("Server scope changed")
            setFailure(connectionId, null, startedScope, connection)
            callProfileId to result
        } catch (error: ServerException) {
            if (isCurrent() &&
                (error.failure == ServerFailure.AUTH_REQUIRED || error.failure == ServerFailure.UNREACHABLE ||
                    error.failure == ServerFailure.CERTIFICATE_UNTRUSTED || error.failure == ServerFailure.CERTIFICATE_CHANGED)
            ) {
                setFailure(connectionId, error.failure, startedScope, connection)
            }
            throw error
        }
    }

    /**
     * For a play already running: renews like [call], but carries on when the server list changes, uses [started]
     * when its connection is gone, and leaves the connection's failure state alone.
     */
    suspend fun <T> callForPlayback(
        started: ServerSession,
        block: suspend (ServerProvider, ServerSession) -> T
    ): T {
        val session = session(started.connection.id) ?: started
        val provider = provider(session.connection) ?: throw ServerException(ServerFailure.UNSUPPORTED)
        val current = if (provider.renewalDue(session)) renewedAhead(provider, session) else session
        return try {
            block(provider, current)
        } catch (error: ServerException) {
            if (error.failure != ServerFailure.AUTH_REQUIRED) throw error
            val renewed = renewed(provider, current, error) ?: throw error
            block(provider, renewed)
        }
    }

    /** Renews ahead of time; the current token is kept when the server can't be asked right now. */
    private suspend fun renewedAhead(provider: ServerProvider, session: ServerSession): ServerSession = try {
        renewed(provider, session, failure = null) ?: session
    } catch (error: ServerException) {
        if (error.failure == ServerFailure.AUTH_REQUIRED) throw error
        session
    }

    /** One renewal at a time per connection: a call that waited gets the token the first one saved. */
    private suspend fun renewed(provider: ServerProvider, session: ServerSession, failure: ServerException?): ServerSession? {
        val connectionId = session.connection.id
        return renewals.getOrPut(connectionId) { Mutex() }.withLock {
            val latest = session(connectionId) ?: return@withLock null
            if (latest.token != session.token) return@withLock latest
            val profileId = loadedProfileId ?: return@withLock null
            val token = provider.renewToken(latest, failure) ?: return@withLock null
            if (!replaceToken(profileId, latest.connection, latest.token, token)) return@withLock null
            ServerSession(latest.connection, token)
        }
    }

    /** Saves [token] only while [profileId] is loaded and the connection still holds [previous]. */
    private fun replaceToken(profileId: Int, connection: ServerConnection, previous: String, token: String): Boolean {
        val updated = synchronized(lock) {
            if (loadedProfileId != profileId || tokens[connection.credentialRef] != previous) return false
            (tokens + (connection.credentialRef to token)).also { tokens = it }
        }
        val changesAccount = syncsSignIn(connection) && provider(connection)?.renewalChangesAccount(previous, token) != false
        if (changesAccount) {
            pendingPush = true
            localVersion++
        }
        persist(mutableState.value.connections, updated)
        if (changesAccount) mutableLocalChanges.tryEmit(profileId)
        return true
    }

    suspend fun connect(provider: ServerProvider, address: String, username: String, password: String): ServerConnection =
        connect(provider) { provider.signIn(address, username, password) }

    /** Saves the connection [signIn] returns, for servers that sign in some other way than with a password. */
    suspend fun connect(provider: ServerProvider, signIn: suspend () -> ServerSignIn): ServerConnection = userSave {
        ensureLoaded()
        val startedGeneration = generation
        val profileId = loadedProfileId ?: activeProfileId
        storeSignIn(provider, signIn(), startedGeneration, profileId)
    }

    /** Stores a sign-in made elsewhere (Quick Connect): the token it carries is this device's own. */
    suspend fun connect(provider: ServerProvider, signIn: ServerSignIn): ServerConnection = userSave {
        ensureLoaded()
        storeSignIn(provider, signIn, generation, loadedProfileId ?: activeProfileId)
    }

    /**
     * A person pressed connect: first-visit summary bookkeeping (`first_leave`). A failure is reported as `other`, never
     * by its message. The managed (bridge) sign-in does not go through here: nobody pressed anything.
     */
    private suspend fun <T> userSave(block: suspend () -> T): T {
        com.nuvio.tv.core.telemetry.FirstRun.saveTried()
        try {
            return block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            com.nuvio.tv.core.telemetry.FirstRun.saveFailed(com.nuvio.tv.core.telemetry.FirstRunVocab.SAVE_ERROR_OTHER)
            throw error
        }
    }

    suspend fun reconnectManaged() { managedSessionRefresher?.invoke(activeProfileId, true) }

    suspend fun connectManaged(signIn: ServerSignIn, bridgeId: String, expiresAtMs: Long, revision: Long): ServerConnection {
        ensureLoaded()
        return storeSignIn(checkNotNull(providers.firstOrNull { it.id == "jellyfin" }), signIn, generation,
            loadedProfileId ?: activeProfileId, bridgeId, expiresAtMs, revision)
    }

    fun forgetManaged(exceptId: String? = null) {
        ensureLoaded()
        val removed = mutableState.value.connections.filter { it.managedBridgeId != null && it.managedBridgeId != exceptId }
        if (removed.isEmpty()) return
        val refs = removed.map { it.credentialRef }.toSet()
        save(mutableState.value.connections - removed.toSet(), synchronized(lock) { tokens.filterKeys { it !in refs } }, local = false)
    }

    private suspend fun storeSignIn(
        provider: ServerProvider,
        signIn: ServerSignIn,
        startedGeneration: Long,
        profileId: Int,
        managedBridgeId: String? = null,
        managedExpiresAtMs: Long = 0,
        managedRevision: Long = 0
    ): ServerConnection {
        val existing = mutableState.value.connections.firstOrNull {
            it.providerId == provider.id &&
                it.remoteServerId == signIn.serverId &&
                it.remoteUserId == signIn.userId
        }
        val draft = ServerConnection(
            id = existing?.id ?: newId("c"),
            providerId = provider.id,
            name = signIn.serverName,
            address = signIn.address,
            remoteServerId = signIn.serverId,
            remoteUserId = signIn.userId,
            userName = signIn.userName,
            credentialRef = newId("k"),
            libraries = existing?.libraries.orEmpty(),
            enabled = if (managedBridgeId != null) existing?.enabled ?: true else true,
            managedBridgeId = managedBridgeId,
            managedExpiresAtMs = managedExpiresAtMs,
            managedRevision = managedRevision,
            useCatalogMetadata = existing?.useCatalogMetadata ?: false,
            importWatchState = existing?.importWatchState ?: false
        )
        val libraries = provider.libraries(ServerSession(draft, signIn.token))
        if (startedGeneration != generation || profileId != loadedProfileId) {
            throw CancellationException("Server scope changed")
        }
        val connection = draft.copy(libraries = mergeLibraries(existing?.libraries.orEmpty(), libraries))
        store(connection, signIn.token, replacedCredential = existing?.credentialRef, local = managedBridgeId == null)
        if (existing == null) com.nuvio.tv.core.telemetry.FirstRun.sourceAdded(
            com.nuvio.tv.core.telemetry.FirstRunVocab.KIND_MEDIA_SERVER,
            if (managedBridgeId == null) com.nuvio.tv.core.telemetry.FirstRunVocab.VIA_MANUAL else com.nuvio.tv.core.telemetry.FirstRunVocab.VIA_UNKNOWN,
        )
        return connection
    }

    internal fun store(connection: ServerConnection, token: String, replacedCredential: String? = null, local: Boolean = true) {
        ensureLoaded()
        val updatedTokens = synchronized(lock) {
            (tokens - listOfNotNull(replacedCredential)) + (connection.credentialRef to token)
        }
        save(
            mutableState.value.connections.filterNot { it.id == connection.id } + connection,
            updatedTokens, local = local
        )
        setFailure(connection.id, null)
    }

    suspend fun refreshLibraries(connectionId: String) {
        ensureLoaded()
        val epoch = libraryLoadEpoch
        val libraries = call(connectionId) { provider, session -> provider.libraries(session) }
        updateConnection(connectionId, expectedEpoch = epoch) { it.copy(libraries = mergeLibraries(it.libraries, libraries)) }
    }

    fun setLibrarySelected(connectionId: String, libraryId: String, selected: Boolean) {
        updateConnection(connectionId) { connection ->
            connection.copy(
                libraries = connection.libraries.map {
                    if (it.id == libraryId) it.copy(selected = selected) else it
                }
            )
        }
    }

    fun setCatalogMetadata(connectionId: String, enabled: Boolean) {
        updateConnection(connectionId) { it.copy(useCatalogMetadata = enabled) }
    }

    fun setImportWatchState(connectionId: String, enabled: Boolean) {
        updateConnection(connectionId) { it.copy(importWatchState = enabled) }
    }

    fun setEnabled(connectionId: String, enabled: Boolean) {
        updateConnection(connectionId) { it.copy(enabled = enabled) }
    }

    fun remove(connectionId: String) {
        val connection = connection(connectionId) ?: return
        val session = session(connectionId)
        save(
            mutableState.value.connections.filterNot { it.id == connectionId },
            synchronized(lock) { tokens - connection.credentialRef }
        )
        setFailure(connectionId, null)
        if (session != null) {
            scope.launch {
                withContext(NonCancellable) {
                    withTimeoutOrNull(5_000L) {
                        runCatching { provider(connection)?.signOut(session) }
                    }
                }
            }
        }
    }

    fun syncSnapshot(profileId: Int): ServerSyncSnapshot? {
        ensureLoaded()
        if (loadedProfileId != profileId) return null
        val currentTokens = synchronized(lock) { tokens }
        return ServerSyncSnapshot(
            profileId = profileId,
            version = localVersion,
            // Tokenless servers (arrived from another device, not yet signed in here) stay in the set, or the
            // next push would delete them for every device. A token never leaves the device (toSyncPayload
            // blanks it), so the account copy below only decides which servers are offered at all: one whose
            // copy is too long for the backend stays on this device.
            servers = mutableState.value.connections.filter { it.managedBridgeId == null && syncsSignIn(it) }.mapNotNull { connection ->
                val token = currentTokens[connection.credentialRef]
                if (token.isNullOrBlank()) {
                    connection.toSynced("")
                } else {
                    (provider(connection)?.tokenForAccount(token) ?: token)
                        .takeIf { it.length <= MAX_ACCOUNT_TOKEN_LENGTH }
                        ?.let(connection::toSynced)
                }
            },
            pendingPush = pendingPush,
            syncedKeys = syncedKeys
        )
    }

    fun applySync(snapshot: ServerSyncSnapshot, servers: List<SyncedServer>, keys: Set<String>): Boolean {
        if (loadedProfileId != snapshot.profileId || localVersion != snapshot.version) return false
        val current = mutableState.value.connections
        val currentByKey = current.associateBy { serverKey(it.providerId, it.remoteServerId, it.remoteUserId) }
        val currentTokens = synchronized(lock) { tokens }
        val usedIds = mutableSetOf<String>()
        val updatedTokens = mutableMapOf<String, String>()
        val connections = servers.map { server ->
            val local = currentByKey[server.key]
            val credentialRef = local?.credentialRef ?: newId("k")
            val id = local?.id ?: server.id.takeUnless { id -> current.any { it.id == id } || id in usedIds } ?: newId("c")
            usedIds += id
            val localToken = local?.let { currentTokens[credentialRef] }
            val token = localToken?.takeIf { provider(local)?.keepsLocalToken(it, server.token) == true }
                ?: server.token.ifBlank { localToken.orEmpty() }
            if (token.isNotBlank()) {
                updatedTokens[credentialRef] = token
                if (local != null && currentTokens[credentialRef] != token) setFailure(local.id, null)
            } else {
                // No token on this device: the existing "Sign in again" state, not a silent failure.
                setFailure(id, ServerFailure.AUTH_REQUIRED)
            }
            server.toConnection(id, credentialRef)
        }
        val offered = snapshot.servers.mapTo(mutableSetOf()) { it.key }
        // Kept as they are: managed bridge connections, sign-ins that never sync (Plex, Silo), and anything
        // added on this device after the snapshot was taken.
        val deviceOnly = current.filter {
            it.id !in usedIds &&
                (it.managedBridgeId != null || !syncsSignIn(it) ||
                    serverKey(it.providerId, it.remoteServerId, it.remoteUserId) !in offered)
        }
        deviceOnly.forEach { connection ->
            currentTokens[connection.credentialRef]?.let { updatedTokens[connection.credentialRef] = it }
        }
        val kept = connections.toMutableList()
        deviceOnly.forEach { connection -> kept.add(current.indexOf(connection).coerceAtMost(kept.size), connection) }
        (current.map { it.id } - usedIds - deviceOnly.map { it.id }.toSet()).forEach { setFailure(it, null) }
        pendingPush = false
        syncedKeys = keys
        // First-run funnel: a pull that brings the first media server onto a device with none is `sync`.
        if (current.isEmpty() && connections.isNotEmpty()) com.nuvio.tv.core.telemetry.FirstRun.sourceAdded(
            com.nuvio.tv.core.telemetry.FirstRunVocab.KIND_MEDIA_SERVER, com.nuvio.tv.core.telemetry.FirstRunVocab.VIA_SYNC,
        )
        if (kept == current && updatedTokens == currentTokens) {
            persist(current, currentTokens)
        } else {
            save(kept, updatedTokens, local = false)
        }
        return true
    }

    private fun syncsSignIn(connection: ServerConnection): Boolean = provider(connection)?.syncsSignIn != false

    fun markPushed(snapshot: ServerSyncSnapshot) {
        if (loadedProfileId != snapshot.profileId) return
        syncedKeys = snapshot.servers.mapTo(mutableSetOf()) { it.key }
        if (localVersion == snapshot.version) pendingPush = false
        persist(mutableState.value.connections, synchronized(lock) { tokens })
    }

    override fun removeProfile(profileId: Int) {
        runCatching { persistence.write(profileId, null) }
            .onFailure { Log.w(TAG, "Unable to remove server connections", it) }
        if (loadedProfileId == profileId) load(profileId)
    }

    override fun swapProfiles(a: Int, b: Int) {
        // Credentials are keyed by profile id: exchange the two stored blobs ("make this my main profile").
        runCatching {
            val first = persistence.read(a)
            val second = persistence.read(b)
            persistence.write(a, second)
            persistence.write(b, first)
        }.onFailure { Log.w(TAG, "Unable to swap server connections", it) }
        if (loadedProfileId == a || loadedProfileId == b) load(loadedProfileId ?: return)
    }

    /** The user accepted the fingerprint shown for [error]: pin it for that exact host:port (this device only). */
    fun trustCertificate(error: ServerCertificateException) {
        trust?.pin(error.authority, error.fingerprint)
        mutableState.update { state -> state.copy(failures = state.failures.filterValues { it != ServerFailure.CERTIFICATE_UNTRUSTED && it != ServerFailure.CERTIFICATE_CHANGED }) }
    }

    override fun clearAllProfiles() {
        synchronized(lock) {
            libraryLoadEpoch++
            trust?.clearAll()
            generation++
            synchronized(lock) { tokens = emptyMap() }
            loadedProfileId = null
            pendingPush = false
            syncedKeys = null
            runCatching { persistence.clear() }.onFailure { Log.w(TAG, "Unable to clear server storage", it) }
            mutableState.value = ServersUiState(revision = mutableState.value.revision + 1)
        }
    }

    @Volatile
    private var libraryLoadEpoch = 0L

    internal suspend fun awaitLibraries(connectionId: String) {
        val epoch = libraryLoadEpoch
        val waiting = connectionId in uiState.value.loadingLibraries
        val state = if (waiting) uiState.first { connectionId !in it.loadingLibraries } else uiState.value
        if (epoch != libraryLoadEpoch) throw CancellationException("Server scope changed")
        val failure = state.failures[connectionId]
        if (failure != null && (waiting || state.connections.firstOrNull { it.id == connectionId }?.libraries.isNullOrEmpty() ||
                failure == ServerFailure.AUTH_REQUIRED || failure == ServerFailure.CERTIFICATE_CHANGED || failure == ServerFailure.CERTIFICATE_UNTRUSTED)) {
            throw ServerException(failure)
        }
    }

    private fun load(profileId: Int) {
        synchronized(lock) {
            libraryLoadEpoch++
            generation++
            val stored = readStored(profileId)
            synchronized(lock) { tokens = stored.tokens }
            pendingPush = stored.pendingPush
            syncedKeys = stored.syncedKeys?.toSet()
            libraryRefreshPending = stored.libraryRefreshPending
            loadedProfileId = profileId
            mutableState.value = ServersUiState(
                connections = stored.connections,
                loadingLibraries = stored.connections.filter {
                    val hasToken = !stored.tokens[it.credentialRef].isNullOrBlank()
                    (libraryRefreshPending && it.availableOnDevice && hasToken) ||
                        ServerLibraryBootstrapPolicy.needsRefresh(it, hasToken)
                }.mapTo(mutableSetOf()) { it.id },
                // A server that has no token on this device (synced from another one) is a sign-in, not a mystery.
                failures = stored.connections
                    .filter { stored.tokens[it.credentialRef].isNullOrBlank() }
                    .associate { it.id to ServerFailure.AUTH_REQUIRED },
                revision = mutableState.value.revision + 1,
                // The connections and the profile they belong to change in one assignment.
                profileId = profileId
            )
            if (mutableState.value.loadingLibraries.isNotEmpty()) scheduleLibraryRefresh(profileId)
        }
    }

    /**
     * Servers imported from the old fork stack have no libraries yet: fetch them once (the sign-in screen does this for a
     * new server). One pass per load, never a loop; a server that cannot be reached keeps "Refresh libraries".
     */
    private fun scheduleLibraryRefresh(profileId: Int) {
        val epoch = libraryLoadEpoch
        val ids = mutableState.value.loadingLibraries.toList()
        scope.launch {
            ids.forEach { id ->
                if (epoch != libraryLoadEpoch) return@launch
                try {
                    refreshLibraries(id)
                } catch (error: CancellationException) {
                    if (!isActive) throw error
                } catch (error: Exception) {
                    setFailure(id, error.serverFailure(), expectedEpoch = epoch)
                } finally {
                    mutableState.update { state ->
                        if (epoch == libraryLoadEpoch) state.copy(loadingLibraries = state.loadingLibraries - id) else state
                    }
                }
            }
            synchronized(lock) {
                if (loadedProfileId == profileId && epoch == libraryLoadEpoch) {
                    libraryRefreshPending = false
                    persist(mutableState.value.connections, tokens)
                }
            }
        }
    }

    private fun updateConnection(connectionId: String, expectedEpoch: Long? = null, transform: (ServerConnection) -> ServerConnection) {
        synchronized(lock) {
            ensureLoaded()
            if (expectedEpoch != null && expectedEpoch != libraryLoadEpoch) return
            val connections = mutableState.value.connections.map { if (it.id == connectionId) transform(it) else it }
            save(connections, synchronized(lock) { tokens })
        }
    }

    private fun save(connections: List<ServerConnection>, updatedTokens: Map<String, String>, local: Boolean = true) {
        synchronized(lock) {
            val profileId = loadedProfileId ?: return
            val retained = updatedTokens.filterKeys { ref -> connections.any { it.credentialRef == ref } }
            if (local) {
                pendingPush = true
                localVersion++
            }
            persist(connections, retained)
            synchronized(lock) { tokens = retained }
            generation++
            mutableState.update { it.copy(connections = connections, revision = it.revision + 1) }
            if (local) mutableLocalChanges.tryEmit(profileId)
        }
    }

    private fun persist(connections: List<ServerConnection>, currentTokens: Map<String, String>) {
        val profileId = loadedProfileId ?: return
        val stored = StoredServers(connections, currentTokens, pendingPush, syncedKeys?.toList(), libraryRefreshPending)
        runCatching {
            persistence.write(profileId, json.encodeToString(StoredServers.serializer(), stored))
        }.onFailure { Log.w(TAG, "Unable to save server connections", it) }
    }

    private fun setFailure(
        connectionId: String,
        failure: ServerFailure?,
        expectedEpoch: Long? = null,
        expectedConnection: ServerConnection? = null
    ) {
        mutableState.update { state ->
            if (expectedEpoch != null && expectedEpoch != libraryLoadEpoch) return@update state
            if (expectedConnection != null && state.connections.firstOrNull { it.id == connectionId } != expectedConnection) return@update state
            if (state.failures[connectionId] == failure) return@update state
            val failures = if (failure == null) state.failures - connectionId else state.failures + (connectionId to failure)
            state.copy(failures = failures)
        }
    }

    private fun readStored(profileId: Int): StoredServers =
        runCatching {
            persistence.read(profileId)?.let { json.decodeFromString(StoredServers.serializer(), it) }
        }.getOrNull() ?: StoredServers()

    private fun mergeLibraries(previous: List<ServerLibrary>, current: List<ServerLibrary>): List<ServerLibrary> {
        val selection = previous.associate { it.id to it.selected }
        return current.map { library -> library.copy(selected = selection[library.id] ?: true) }
    }

    private fun newId(prefix: String): String =
        prefix + (0 until 15).joinToString("") { Random.nextInt(16).toString(16) }

    private companion object {
        const val TAG = "ServerRepository"
        const val MAX_ACCOUNT_TOKEN_LENGTH = 1024
    }
}
