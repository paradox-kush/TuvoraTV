package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadAction
import com.nuvio.tv.core.downloads.api.DownloadActionsPolicy as A
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadNames
import com.nuvio.tv.core.downloads.api.DownloadQueuePolicy as Q
import com.nuvio.tv.core.downloads.api.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadQueueAndActionsPolicyTest {
    private fun item(id: String, at: Long, status: DownloadStatus = DownloadStatus.QUEUED, group: String? = null, notBefore: Long = 0) = DownloadItem(
        id = id, contentType = "movie", contentId = "tt$id", videoId = "tt$id", title = id, streamName = "s", providerName = "p",
        sourceUrl = "https://x/$id.mp4", connectionGroup = group, volumeId = "internal", fileName = "$id.mp4", status = status,
        notBeforeMs = notBefore, createdAtMs = at, updatedAtMs = at,
    )

    @Test
    fun `oldest first, two at a time`() {
        val items = listOf(item("c", 3), item("a", 1), item("b", 2))
        assertEquals("start", listOf("a", "b"), Q.plan(items, emptySet(), 100).start)
    }

    @Test
    fun `a running download keeps its slot and the next waits`() {
        val items = listOf(item("a", 1, DownloadStatus.DOWNLOADING), item("b", 2), item("c", 3))
        assertEquals("one free slot", listOf("b"), Q.plan(items, setOf("a"), 100).start)
    }

    @Test
    fun `one download per provider connection`() {
        val items = listOf(item("a", 1, group = "line1"), item("b", 2, group = "line1"), item("c", 3))
        assertEquals("b waits for line1", listOf("a", "c"), Q.plan(items, emptySet(), 100).start)
    }

    @Test
    fun `a paused or removed download that is running is stopped`() {
        val items = listOf(item("a", 1, DownloadStatus.PAUSED))
        val plan = Q.plan(items, setOf("a", "gone"), 100)
        assertEquals("stop", listOf("a", "gone"), plan.stop)
        assertEquals("nothing to start", emptyList<String>(), plan.start)
    }

    @Test
    fun `a download in back-off waits and sets the wake time`() {
        val plan = Q.plan(listOf(item("a", 1, notBefore = 500), item("b", 2, notBefore = 300)), emptySet(), 100)
        assertEquals("none yet", emptyList<String>(), plan.start)
        assertEquals("wake", 300L, plan.nextWakeMs)
    }

    @Test
    fun `idle when nothing is wanted`() {
        assertEquals("idle", true, Q.idle(listOf(item("a", 1, DownloadStatus.COMPLETED), item("b", 2, DownloadStatus.FAILED))))
        assertEquals("busy", false, Q.idle(listOf(item("a", 1))))
    }

    @Test
    fun `sheet actions follow the status and never start on a destructive one`() {
        assertEquals("downloading", listOf(DownloadAction.PAUSE, DownloadAction.CANCEL), A.actionsFor(DownloadStatus.DOWNLOADING, true))
        assertEquals("paused", listOf(DownloadAction.RESUME, DownloadAction.CANCEL), A.actionsFor(DownloadStatus.PAUSED, true))
        assertEquals("failed", listOf(DownloadAction.RETRY, DownloadAction.DELETE), A.actionsFor(DownloadStatus.FAILED, true))
        assertEquals("done", listOf(DownloadAction.PLAY, DownloadAction.DELETE), A.actionsFor(DownloadStatus.COMPLETED, true))
        assertEquals("drive gone", listOf(DownloadAction.DELETE), A.actionsFor(DownloadStatus.COMPLETED, false))
        assertEquals("first focus", null, A.focusFirst(listOf(DownloadAction.DELETE)))
        assertEquals("first focus play", DownloadAction.PLAY, A.focusFirst(listOf(DownloadAction.PLAY, DownloadAction.DELETE)))
    }

    @Test
    fun `sidebar entry appears once there is a download`() {
        assertEquals("none", false, A.showInSidebar(0))
        assertEquals("some", true, A.showInSidebar(1))
    }

    @Test
    fun `names and keys follow Mobile`() {
        assertEquals("episode key", "tt1|1|2", DownloadNames.logicalKey(" tt1 ", 1, 2))
        assertEquals("movie key", "tt1|movie", DownloadNames.logicalKey("tt1", null, null))
        assertEquals("episode file", "Show S01E02 Pilot_7.mkv", DownloadNames.fileName("Show", 1, 2, "Pilot", "s", "https://x/a.mkv?t=1", "7"))
        assertEquals("unsafe chars", "A_B_7.mp4", DownloadNames.fileName("A/B", null, null, null, "s", "https://x/a", "7"))
        assertEquals("script path is not an extension", "mp4", DownloadNames.extension("http://portal/play/movie.php?token=1"))
    }
}

class DownloadsScreenPolicyTest {
    private fun item(id: String, at: Long, status: DownloadStatus) = DownloadItem(
        id = id, contentType = "series", contentId = "tt1", videoId = "tt1:1:$id", title = "Show", season = 1, episode = id.length,
        episodeTitle = "Pilot", streamName = "s", providerName = "p", sourceUrl = "https://x/a.mp4", volumeId = "internal",
        fileName = "$id.mp4", status = status, createdAtMs = at, updatedAtMs = at,
    )

    @Test
    fun `the wait ends at the deadline with Retry`() {
        val P = com.nuvio.tv.core.downloads.api.DownloadsScreenPolicy
        assertEquals("loading", P.View.LOADING, P.view(false, 0, P.LOAD_DEADLINE_MS - 1))
        assertEquals("timed out", P.View.TIMED_OUT, P.view(false, 0, P.LOAD_DEADLINE_MS))
        assertEquals("ready", P.View.READY, P.view(true, 0, 0))
    }

    @Test
    fun `active above downloaded, newest first, failures stay active`() {
        val P = com.nuvio.tv.core.downloads.api.DownloadsScreenPolicy
        val s = P.sections(listOf(item("a", 1, DownloadStatus.COMPLETED), item("b", 2, DownloadStatus.FAILED), item("c", 3, DownloadStatus.DOWNLOADING)))
        assertEquals("sections", listOf(P.Section.ACTIVE, P.Section.DOWNLOADED), s.map { it.first })
        assertEquals("active order", listOf("c", "b"), s[0].second.map { it.id })
        assertEquals("empty sections dropped", 1, P.sections(listOf(item("a", 1, DownloadStatus.COMPLETED))).size)
    }

    @Test
    fun `bulk action and removal focus`() {
        val P = com.nuvio.tv.core.downloads.api.DownloadsScreenPolicy
        assertEquals("pause all", DownloadAction.PAUSE, P.bulkAction(listOf(item("a", 1, DownloadStatus.QUEUED), item("b", 1, DownloadStatus.PAUSED))))
        assertEquals("resume all", DownloadAction.RESUME, P.bulkAction(listOf(item("b", 1, DownloadStatus.PAUSED))))
        assertEquals("none", null, P.bulkAction(listOf(item("b", 1, DownloadStatus.COMPLETED))))
        assertEquals("next", "c", P.afterRemoval(listOf("a", "b", "c"), "b", listOf("a", "c")))
        assertEquals("last goes up", "b", P.afterRemoval(listOf("a", "b", "c"), "c", listOf("a", "b")))
        assertEquals("nothing left", null, P.afterRemoval(listOf("a"), "a", emptyList()))
    }

    @Test
    fun `sizes and episode line`() {
        val F = com.nuvio.tv.core.downloads.api.DownloadFormat
        assertEquals("gb", "1.5 GB", F.size(1_610_612_736L))
        assertEquals("mb", "700 MB", F.size(734_003_200L))
        assertEquals("episode", "S01E01 Pilot", F.episodeLine(item("a", 1, DownloadStatus.QUEUED)))
    }
}
