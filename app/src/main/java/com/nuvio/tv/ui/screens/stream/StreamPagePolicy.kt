package com.nuvio.tv.ui.screens.stream

/** Paging of the stream list (upstream pages 100 at a time; pure so it tests without the VM). */
object StreamPagePolicy {
    const val PAGE_SIZE = 100

    /** How many of [fullSize] streams to show when [currentVisible] are shown now: never fewer, at least one page. */
    fun visibleEnd(currentVisible: Int, fullSize: Int): Int =
        maxOf(currentVisible, PAGE_SIZE).coerceAtMost(fullSize)

    /** New visible count after a load-more; equals [currentVisible] when everything is already shown. */
    fun nextEnd(currentVisible: Int, fullSize: Int): Int =
        if (currentVisible >= fullSize) currentVisible else (currentVisible + PAGE_SIZE).coerceAtMost(fullSize)
}
