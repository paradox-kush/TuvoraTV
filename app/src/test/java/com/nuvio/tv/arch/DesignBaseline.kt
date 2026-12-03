package com.nuvio.tv.arch

/**
 * Design-system ratchet baseline (DR-29, FORK-FIX-PLAN.md "The ratchet"): the fork's own uses of
 * raw Material components, frozen per file and category on cb7dd753c against upstream 47a35629b.
 * Key: "<repo path>|<category>"; value: the fork's occurrences beyond upstream's own count.
 *
 * It ONLY SHRINKS. [DesignArchitectureTest] fails when a count goes up AND when a file is below its
 * line here, so the lane that fixes a file lowers or deletes its line in the same commit.
 * Never add or raise a line to silence the rule: use upstream's component instead.
 */
object DesignBaseline {
    val counts: Map<String, Int> = mapOf(
        // T1
        "app/src/main/java/com/nuvio/tv/ui/screens/calendar/CalendarComponents.kt|IconButton" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/gamedetail/GameDetailScreen.kt|Toast" to 2,
        "app/src/main/java/com/nuvio/tv/ui/screens/iptv/IptvPairingScreen.kt|Spinner" to 2,
        "app/src/main/java/com/nuvio/tv/ui/screens/iptv/IptvSetupCodeScreen.kt|Spinner" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/iptv/XtreamLiveGuideScreen.kt|Spinner" to 2,
        "app/src/main/java/com/nuvio/tv/ui/screens/multiview/MultiviewChannelPicker.kt|Spinner" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/multiview/MultiviewTile.kt|Spinner" to 2,
        // T2
        "app/src/main/java/com/nuvio/tv/core/sources/DeviceSourceSettings.kt|AlertDialog" to 1,
        "app/src/main/java/com/nuvio/tv/core/sources/DeviceSourceSettings.kt|TextButton" to 11,
        "app/src/main/java/com/nuvio/tv/core/sources/DeviceSourceSettings.kt|Toggle" to 1,
        "app/src/main/java/com/nuvio/tv/ui/components/player/PlayerControlParts.kt|IconButton" to 1,
        "app/src/main/java/com/nuvio/tv/ui/components/player/VideoZoomDialog.kt|IconButton" to 1,
        "app/src/main/java/com/nuvio/tv/ui/navigation/NuvioNavHost.kt|Toast" to 2, // edit inside an upstream file
        "app/src/main/java/com/nuvio/tv/ui/screens/account/DebugSyncBackendSwitchCard.kt|Toggle" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/party/PartyMediaOpening.kt|Toast" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/player/clean/CleanLivePlayerScreen.kt|Spinner" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/settings/XtreamSettingsScreen.kt|Toast" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/stream/StreamScreen.kt|Toast" to 2, // edit inside an upstream file
    )
}
