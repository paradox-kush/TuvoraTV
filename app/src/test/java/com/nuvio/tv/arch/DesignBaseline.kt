package com.nuvio.tv.arch

/**
 * Design-system ratchet baseline (DR-29, FORK-FIX-PLAN.md "The ratchet"): the fork's own uses of
 * raw Material components, frozen per file and category on bb1c82ad2 against upstream 47a35629b.
 * Key: "<repo path>|<category>"; value: the fork's occurrences beyond upstream's own count.
 *
 * It ONLY SHRINKS. [DesignArchitectureTest] fails when a count goes up AND when a file is below its
 * line here, so the lane that fixes a file lowers or deletes its line in the same commit.
 * Never add or raise a line to silence the rule: use upstream's component instead.
 */
object DesignBaseline {
    val counts: Map<String, Int> = mapOf(
        // T2
        "app/src/main/java/com/nuvio/tv/ui/components/player/PlayerControlParts.kt|IconButton" to 1,
        "app/src/main/java/com/nuvio/tv/ui/screens/player/clean/CleanLivePlayerScreen.kt|Spinner" to 1,
    )
}
