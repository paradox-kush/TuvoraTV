package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadFileUri
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadFileUriTest {
    @Test
    fun `plain path becomes a file uri unchanged`() {
        assertEquals("plain", "file:///data/files/downloads/Movie_1.mp4", DownloadFileUri.fromPath("/data/files/downloads/Movie_1.mp4"))
    }

    @Test
    fun `spaces hashes and non-ascii are percent-encoded`() {
        assertEquals(
            "encoded",
            "file:///x/Am%C3%A9lie%20%231%3F.mkv",
            DownloadFileUri.fromPath("/x/Amélie #1?.mkv"),
        )
    }

    @Test
    fun `an existing file uri is returned as is`() {
        assertEquals("passthrough", "file:///a%20b.mp4", DownloadFileUri.fromPath("file:///a%20b.mp4"))
    }
}
