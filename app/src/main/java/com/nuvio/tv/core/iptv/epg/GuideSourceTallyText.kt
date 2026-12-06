package com.nuvio.tv.core.iptv.epg

import com.nuvio.tv.core.iptv.EpgSourceLadder

/**
 * F2 (design QA 2026-12-04) — the playlist screen's sentence about where the guide came from for the
 * channels opened this session. It used to read "Guide sources this session — none 12.", a debug
 * tally the user cannot parse. Same counts, in words. STORE and PROVIDER are both the provider's own
 * guide (one by a cheaper route), so they read as one figure. UNAVAILABLE is a failed request, not a
 * coverage fact, so it is named as "couldn't be checked", never as "no guide".
 * Null when nothing was opened yet (nothing honest to say). Pure; hand-port of NuvioMobile's commonMain GuideSourceTallyText (same words).
 */
internal object GuideSourceTallyText {

    fun line(t: EpgSourceLadder.Tally): String? {
        if (t.total == 0) return null
        val fromProvider = t.provider + t.store
        val parts = buildList {
            if (fromProvider > 0) add("$fromProvider from your provider's guide")
            if (t.mirror > 0) add("${t.mirror} from the backup guide")
            if (t.manual > 0) add("${t.manual} from a guide you picked")
            if (t.none > 0) add("${t.none} ${if (t.none == 1) "has" else "have"} no guide yet")
            if (t.unavailable > 0) add("${t.unavailable} couldn't be checked because the provider didn't answer")
        }
        return "Channels you opened this session: " + parts.joinToString(" · ") + "."
    }
}
