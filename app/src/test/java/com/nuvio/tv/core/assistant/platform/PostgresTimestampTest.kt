package com.nuvio.tv.core.assistant.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PostgresTimestampTest {
    private val expected = 1_796_551_200_123L // 2026-12-06T10:00:00.123Z

    @Test
    fun `PostgREST ISO with a full offset`() {
        assertEquals("PostgREST form", expected, parsePostgresTimestamp("2026-12-06T10:00:00.123+00:00"))
        assertEquals("Z form", expected, parsePostgresTimestamp("2026-12-06T10:00:00.123Z"))
    }

    @Test
    fun `psql text with a short offset`() {
        assertEquals("space and +00", expected, parsePostgresTimestamp("2026-12-06 10:00:00.123+00"))
        assertEquals("another zone", expected, parsePostgresTimestamp("2026-12-06 11:00:00.123+01"))
    }

    @Test
    fun `anything else is null not a crash`() {
        assertNull("garbage", parsePostgresTimestamp("soon"))
    }
}
