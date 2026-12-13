package com.nuvio.tv.core.iptv.overlay

import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TV twin of NuvioMobile's IptvOverlayRepository: holds the active profile's overlay snapshot the guide
 * read-layer applies, exposes the D-pad hide/pin intents, and syncs (pull the website's edits, push this
 * device's) through the shared overlay RPCs. Everything is keyed on canon-v1 identity, so ids match.
 */
@Singleton
class IptvOverlayRepository @Inject constructor(
    private val db: IptvOverlayDb,
    private val postgrestLazy: dagger.Lazy<Postgrest>,
    private val profileManager: ProfileManager,
    private val authManager: AuthManager,
) {
    // Lazy: resolving Postgrest builds the Supabase client; injection may run on Main (TV-E).
    private val postgrest: Postgrest get() = postgrestLazy.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Where the overlay SQL runs. [IptvOverlayDb] is synchronous (`@Synchronized`, framework SQLite), so any
     * caller that can be on Main must hop here first (B302: SQL on the main thread). Overridable for tests.
     */
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _uiState = MutableStateFlow(OverlaySnapshot())
    val uiState: StateFlow<OverlaySnapshot> = _uiState.asStateFlow()

    private fun profile() = profileManager.activeProfileId.value
    private fun now() = System.currentTimeMillis()

    // The personalization overlay is an OPTIONAL layer: if its DB read, sync, or apply fails, the guide
    // must still render (unfiltered) — never crash. Every fire-and-forget op runs through here so a
    // throw can't reach the scope's uncaught handler and kill the app (that was the v1.6.0 crash: an
    // unguarded ensureLoaded()/db.snapshot() closed the app the moment the user opened IPTV).
    private fun launchSafely(what: String, block: suspend () -> Unit) =
        scope.launch { runCatching { block() }.onFailure { Log.w("IptvOverlay", "overlay $what failed: ${it.message}", it) } }

    fun ensureLoaded() = launchSafely("ensureLoaded") { _uiState.value = db.snapshot(profile()) }

    /** The active profile's overlay read straight from the DB (not whatever the guide last loaded). */
    suspend fun freshSnapshot(): OverlaySnapshot =
        kotlinx.coroutines.withContext(Dispatchers.IO) { db.snapshot(profile()) }

    fun setChannelHidden(entityId: String, playlistId: String?, hidden: Boolean) {
        val p = profile()
        val cur = _uiState.value.channels[entityId] ?: ChannelOverlay()
        launchSafely("setChannelHidden") {
            db.setChannel(p, entityId, playlistId, cur.copy(hidden = hidden), now())
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    /** F02: hide/unhide a provider category from the TV itself; pushed like a website edit. */
    fun setCategoryHidden(playlistId: String, contentType: String, categoryKey: String, hidden: Boolean) {
        val p = profile()
        val cur = _uiState.value.categories[categoryKey] ?: CategoryOverlay()
        launchSafely("setCategoryHidden") {
            db.setCategory(p, playlistId, contentType, categoryKey, cur.copy(hidden = hidden), now())
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    fun setChannelPinned(entityId: String, playlistId: String?, pinned: Boolean) {
        val p = profile()
        val cur = _uiState.value.channels[entityId] ?: ChannelOverlay()
        launchSafely("setChannelPinned") {
            db.setChannel(p, entityId, playlistId, cur.copy(pinned = pinned), now())
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    /** "Pin all": [targets] as (entity id, playlist id), one local write pass and ONE sync push for the whole batch. */
    fun setChannelsPinned(targets: List<Pair<String, String?>>, pinned: Boolean) {
        if (targets.isEmpty()) return
        val p = profile()
        val current = _uiState.value.channels
        launchSafely("setChannelsPinned") {
            val t = now()
            targets.forEach { (entityId, playlistId) ->
                db.setChannel(p, entityId, playlistId, (current[entityId] ?: ChannelOverlay()).copy(pinned = pinned), t)
            }
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    // ---- F14: manual guide-channel picks --------------------------------------------------------

    private val _epgOverrideChanges = kotlinx.coroutines.flow.MutableSharedFlow<Set<String>>(extraBufferCapacity = 8)

    /** Playlist ids whose picks changed (here or pulled); the guide ingest re-checks those. */
    val epgOverrideChanges: kotlinx.coroutines.flow.SharedFlow<Set<String>> = _epgOverrideChanges

    /** The active profile's picks for a playlist: entity id -> guide channel id. */
    // Legit fallback (DS lane T1 triage): the three reads below are local picks; none means the guide uses its automatic match.
    suspend fun epgOverridesFor(playlistId: String): Map<String, String> =
        kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { db.epgOverrides(profile(), playlistId) }.getOrDefault(emptyMap()) }

    /** Every profile's picked guide ids for a playlist (the ingest keeps their programmes). */
    suspend fun epgOverrideGuideIds(playlistId: String): Set<String> =
        kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { db.epgOverrideGuideIds(playlistId) }.getOrDefault(emptySet()) }

    /** Every profile's picks for a playlist as (entity id, guide channel id) - the ingest sizes their history. */
    suspend fun epgOverrideEntries(playlistId: String): List<Pair<String, String>> =
        kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { db.epgOverrideEntries(playlistId) }.getOrDefault(emptyList()) }

    /** Pick ([guideId] non-null) or clear the guide channel for one channel; synced like hide/pin. */
    fun setEpgOverride(entityId: String, playlistId: String, guideId: String?, guideName: String?) {
        val p = profile()
        launchSafely("setEpgOverride") {
            db.setEpgOverride(p, entityId, playlistId, guideId, guideName, now())
            _epgOverrideChanges.tryEmit(setOf(playlistId))
            push(p)
        }
    }

    /**
     * F03: explicit positions for some channels — a group's pinned channels in a new order
     * ([com.nuvio.tv.core.iptv.PinnedChannelOrder]) — as one edit, pushed like a website edit.
     */
    fun setChannelPositions(playlistId: String?, positions: List<Pair<String, Int>>) {
        if (positions.isEmpty()) return
        val p = profile()
        val current = _uiState.value.channels
        launchSafely("setChannelPositions") {
            val t = now()
            positions.forEach { (entityId, position) ->
                db.setChannel(p, entityId, playlistId, (current[entityId] ?: ChannelOverlay()).copy(position = position), t)
            }
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    // ---- F32 / F3 list preferences ----------------------------------------------------------------

    /** The profile's Live TV sort modes + quick filters; written locally, then pushed like any edit. */
    fun setListPrefs(prefs: LiveListPrefs) {
        if (_uiState.value.listPrefs == prefs) return
        val p = profile()
        _uiState.value = _uiState.value.copy(listPrefs = prefs) // the guide re-sorts at once, before the DB write lands
        launchSafely("setListPrefs") {
            db.setListPrefs(p, ChannelOrderPolicy.LIVE_SCOPE, prefs, now())
            _uiState.value = db.snapshot(p)
            push(p)
        }
    }

    fun setChannelSort(mode: ChannelSortMode) = setListPrefs(_uiState.value.listPrefs.copy(channelSort = mode))

    fun setCategorySort(mode: ChannelSortMode) = setListPrefs(_uiState.value.listPrefs.copy(categorySort = mode))

    fun toggleQuickFilter(filter: ChannelQuickFilter) {
        val cur = _uiState.value.listPrefs
        setListPrefs(cur.copy(filters = if (filter in cur.filters) cur.filters - filter else cur.filters + filter))
    }

    fun clearQuickFilters() = setListPrefs(_uiState.value.listPrefs.copy(filters = emptySet()))

    /** After a playlist is removed, drop its channel/category overlay (twin of Mobile's onPlaylistRemoved). */
    suspend fun onPlaylistRemoved(playlistId: String) {
        val p = profile()
        kotlinx.coroutines.withContext(Dispatchers.IO) { db.purgePlaylist(p, playlistId) }
        _uiState.value = kotlinx.coroutines.withContext(Dispatchers.IO) { db.snapshot(p) }
    }

    @Serializable
    private data class DeltaRow(
        @SerialName("event_id") val eventId: Long,
        val operation: String,
        val kind: String,
        val okey: String,
        @SerialName("playlist_id") val playlistId: String? = null,
        val value: JsonObject = JsonObject(emptyMap()),
        @SerialName("updated_at") val updatedAt: Long = 0,
    )

    private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.content?.let { it == "true" } ?: false
    private fun JsonObject.intOrNull(k: String) = (this[k] as? JsonPrimitive)?.content?.toIntOrNull()
    private fun JsonObject.strOrNull(k: String) = (this[k] as? JsonPrimitive)?.let { if (it.isString) it.content else null }

    /** Pull one profile's overlay edits from the server and apply them. Called from the sync loop / guide open. */
    suspend fun pullForProfile(profileId: Int): Boolean = withContext(ioDispatcher) {
        // B302: callers (Realtime participant, guide open) are not guaranteed to be off Main, and every db.* below is SQL.
        // No cloud sync for a signed-out/anon user (or a lapsed session): every sync_* RPC would run as
        // `anon` and come back 42501, burning a request per guide-open. The local overlay still applies
        // (ensureLoaded/db.snapshot are ungated). Gate matches every other sync service — see AuthManager.canSync.
        if (!authManager.canSync) return@withContext false
        var since = db.getCursor(profileId)
        var changed = false
        val epgPlaylists = HashSet<String>()
        while (true) {
            val rows = postgrest.rpc(
                "sync_pull_iptv_overlay_delta",
                buildJsonObject { put("p_profile_id", profileId); put("p_since_event_id", since); put("p_limit", 500) },
            ).decodeList<DeltaRow>()
            if (rows.isEmpty()) break
            for (r in rows) {
                since = maxOf(since, r.eventId)
                val deleted = r.operation == "delete"
                val v = r.value
                when (r.kind) {
                    "channel" -> db.setChannel(profileId, r.okey, r.playlistId, ChannelOverlay(v.bool("hidden"), v.bool("pinned"), v.intOrNull("position"), v.strOrNull("rename")), r.updatedAt, deletedOverride = deleted)
                    "category" -> db.setCategory(profileId, r.playlistId ?: continue, v.strOrNull("content_type") ?: "live", r.okey, CategoryOverlay(v.bool("hidden"), v.bool("pinned"), v.intOrNull("position"), v.strOrNull("rename")), r.updatedAt, deletedOverride = deleted)
                    "group" -> db.applyRemoteGroup(profileId, r.okey, r.playlistId, v.strOrNull("content_type") ?: "live", v.strOrNull("name") ?: "", v.intOrNull("position") ?: 0, r.updatedAt, deleted)
                    "member" -> r.okey.split("|", limit = 2).takeIf { it.size == 2 }?.let { db.applyRemoteMember(profileId, it[0], it[1], v.intOrNull("position") ?: 0, r.updatedAt, deleted) }
                    // F32/F3: the Live TV sort modes + quick filters chosen on another device.
                    ChannelOrderPolicy.SORT_KIND -> db.applyRemoteListPrefs(profileId, r.okey, r.value.toString(), r.updatedAt, deleted)
                    // F14 (lane G): a manual guide-channel pick made on another device / the web.
                    IptvOverlayDb.EPG_KIND -> {
                        db.applyRemoteEpg(profileId, r.okey, r.playlistId, v.strOrNull("guide_id"), v.strOrNull("guide_name"), r.updatedAt, deleted)
                        r.playlistId?.let { epgPlaylists.add(it) }
                    }
                }
                changed = true
            }
            db.setCursor(profileId, since)
            if (rows.size < 500) break
        }
        if (changed && profileId == profile()) _uiState.value = db.snapshot(profileId)
        if (epgPlaylists.isNotEmpty() && profileId == profile()) _epgOverrideChanges.tryEmit(epgPlaylists)
        changed
    }

    fun pull() { scope.launch { runCatching { pullForProfile(profile()) } } }

    private fun push(profileId: Int) {
        if (!authManager.canSync) return   // signed-out/anon: keep the edit local, don't 42501 the server
        scope.launch {
            runCatching {
                val rows = db.channelRowsForPush(profileId)
                // Collapse any duplicate (kind, okey) so the batch can't trip sync_push_iptv_overlay's
                // ON CONFLICT(kind, okey) and abort the whole push with 21000. Keeps the freshest edit.
                val upserts = IptvOverlayPushDedupPolicy.dedupe(rows.filter { !it.deleted })
                val deletes = rows.filter { it.deleted }
                if (upserts.isNotEmpty()) {
                    postgrest.rpc("sync_push_iptv_overlay", buildJsonObject {
                        put("p_profile_id", profileId)
                        put("p_items", buildJsonArray {
                            upserts.forEach { row ->
                                add(buildJsonObject {
                                    put("kind", row.kind); put("okey", row.okey)
                                    if (row.playlistId != null) put("playlist_id", row.playlistId)
                                    put("value", json.parseToJsonElement(row.valueJson)); put("updated_at", row.updatedAt)
                                })
                            }
                        })
                    })
                    // Acked: drop the dirty flag so the next push sends only the NEXT edit, not everything.
                    db.markChannelsPushed(profileId, upserts)
                }
                if (deletes.isNotEmpty()) {
                    postgrest.rpc("sync_delete_iptv_overlay", buildJsonObject {
                        put("p_profile_id", profileId)
                        put("p_keys", buildJsonArray { deletes.forEach { add(buildJsonObject { put("kind", it.kind); put("okey", it.okey) }) } })
                    })
                    db.markChannelsPushed(profileId, deletes)
                }
            }
        }
    }
}
