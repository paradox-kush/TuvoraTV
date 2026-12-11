package com.nuvio.tv.core.iptv

/**
 * UX360 / DR-64: a playlist is one login, so adding one whose login is already saved must never replace the saved
 * playlist silently. The pure check the add path runs BEFORE saving; the UI then asks (Open it / Update it / Cancel).
 * Twin of NuvioMobile / NuvioDesktop `PlaylistDuplicatePolicy`.
 *
 * "Same login" is the playlist key ([PlaylistKey]): Xtream = server origin + username, Stalker = portal origin + MAC,
 * M3U link = the normalised link. Origins are case-folded with the default port dropped and MACs upper-cased, so
 * `HTTP://Portal.Example:80/c/` + `aa:bb:..` and `http://portal.example` + `AA:BB:..` are the same login. An M3U FILE
 * gets a new id on every add and never collides.
 */
object PlaylistDuplicatePolicy {

    /** The saved playlist the candidate would collide with, or null when the add is new. */
    fun find(candidateId: String?, accounts: List<XtreamAccount>): XtreamAccount? {
        val id = candidateId?.takeIf { it.isNotBlank() } ?: return null
        if (id.startsWith(M3U_FILE_PREFIX)) return null
        return accounts.firstOrNull { saved ->
            saved.sourceType != XtreamAccount.SOURCE_FILE && (saved.id == id || keyOf(saved) == id)
        }
    }

    /** The key an account's own fields give, for legacy rows whose stored id was minted differently. */
    internal fun keyOf(account: XtreamAccount): String? = when (account.sourceType) {
        XtreamAccount.SOURCE_STALKER -> PlaylistKey.stalker(account.portalUrl.ifBlank { account.baseUrl }, account.macAddress)
        XtreamAccount.SOURCE_URL -> PlaylistKey.m3uUrl(account.baseUrl)
        XtreamAccount.SOURCE_FILE -> null
        else -> PlaylistKey.xtream(account.baseUrl, account.username)
    }

    /** The name the dialog shows: the playlist's own name, or "Playlist N" (its position) when it has none worth showing. */
    fun displayName(existing: XtreamAccount, accounts: List<XtreamAccount>): String =
        PlaylistDisplayPolicy.labelOrNull(existing.name)
            ?: "Playlist ${accounts.indexOfFirst { it.id == existing.id }.coerceAtLeast(0) + 1}"

    /** Which body sentence applies (the dialog copy differs by playlist type). */
    enum class Kind { STALKER, XTREAM, M3U }

    fun kindOf(existing: XtreamAccount): Kind = when (existing.sourceType) {
        XtreamAccount.SOURCE_STALKER -> Kind.STALKER
        XtreamAccount.SOURCE_URL -> Kind.M3U
        else -> Kind.XTREAM
    }

    /** "Update it" keeps the saved name unless the form's Name field was filled in. */
    fun nameAfterUpdate(typedName: String?, existing: XtreamAccount): String =
        typedName?.trim()?.takeIf { it.isNotEmpty() } ?: existing.name

    private const val M3U_FILE_PREFIX = "m3u_file|"
}
