package com.nuvio.tv.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.nuvio.tv.ui.screens.player.VodStockLoadControlPolicy

class VodStockLoadControlPolicyTest {
    private val mb = 1024L * 1024L

    /** What the player gets through the PlayerMemoryBudget port for this tier and heap. */
    private fun planFor(tier: MemoryTier, maxHeapBytes: Long) =
        VodStockLoadControlPolicy.plan(tier == MemoryTier.LOW, exoTargetBufferBytesFor(tier, maxHeapBytes))

    // ─── exoTargetBufferBytesFor (restored from the 11-04 deletion) ───

    @Test
    fun `low tier keeps the 40MB floor regardless of heap`() {
        assertEquals("LOW is flat 40MB", (40 * mb).toInt(), exoTargetBufferBytesFor(MemoryTier.LOW, 1024 * mb))
    }

    @Test
    fun `mid and high tiers budget a quarter of heap clamped 40 to 100 MB`() {
        assertEquals("MID 192", (48 * mb).toInt(), exoTargetBufferBytesFor(MemoryTier.MID, 192 * mb))
        assertEquals("HIGH 256", (64 * mb).toInt(), exoTargetBufferBytesFor(MemoryTier.HIGH, 256 * mb))
        assertEquals("floor", (40 * mb).toInt(), exoTargetBufferBytesFor(MemoryTier.MID, 128 * mb))
        assertEquals("ceiling", (100 * mb).toInt(), exoTargetBufferBytesFor(MemoryTier.HIGH, 512 * mb))
    }

    @Test
    fun `a 192MB memory class box without the low-ram flag gets the LOW buffer`() {
        val tier = MemoryTierPolicy.androidTier(isLowRamDevice = false, memoryClassMb = 192)
        assertEquals(MemoryTier.LOW, tier)
        assertEquals((40 * mb).toInt(), exoTargetBufferBytesFor(tier, 512 * mb))
    }

    // ─── B319 regression: the stock VOD plan never reaches media3's 137.5 MB default ───

    @Test
    fun `small heaps never get media3 default target and always carry a byte target`() {
        for (tier in MemoryTier.values()) {
            for (heapMb in listOf(128L, 192L, 256L)) {
                val plan = planFor(tier, heapMb * mb)
                assertTrue("$tier/$heapMb target set", plan.targetBufferBytes > 0)
                assertTrue(
                    "$tier/$heapMb target ${plan.targetBufferBytes} must stay under heap/2",
                    plan.targetBufferBytes < heapMb * mb / 2
                )
                assertTrue(
                    "$tier/$heapMb below media3 default",
                    plan.targetBufferBytes < VodStockLoadControlPolicy.MEDIA3_DEFAULT_TARGET_BYTES
                )
            }
        }
        assertEquals(
            "192MB MID heap",
            (48 * mb).toInt(),
            planFor(MemoryTier.MID, 192 * mb).targetBufferBytes
        )
        assertEquals(
            "128MB MID heap",
            (40 * mb).toInt(),
            planFor(MemoryTier.MID, 128 * mb).targetBufferBytes
        )
    }

    @Test
    fun `byte target is only a ceiling while time is not prioritised`() {
        val plan = planFor(MemoryTier.MID, 192 * mb)
        assertFalse("prioritizeTimeOverSizeThresholds must be false", plan.prioritizeTimeOverSizeThresholds)
    }

    @Test
    fun `low tier caps max buffer at 45s and others 70s`() {
        assertEquals(45_000, planFor(MemoryTier.LOW, 192 * mb).maxBufferMs)
        assertEquals(70_000, planFor(MemoryTier.MID, 256 * mb).maxBufferMs)
        assertEquals(70_000, planFor(MemoryTier.HIGH, 512 * mb).maxBufferMs)
    }

    @Test
    fun `durations satisfy DefaultLoadControl invariants on every tier`() {
        for (tier in MemoryTier.values()) {
            val p = planFor(tier, 192 * mb)
            assertTrue("$tier max >= min", p.maxBufferMs >= p.minBufferMs)
            assertTrue("$tier min >= playback", p.minBufferMs >= p.bufferForPlaybackMs)
            assertTrue("$tier min >= rebuffer", p.minBufferMs >= p.bufferForPlaybackAfterRebufferMs)
        }
    }

    @Test
    fun `keeps upstream 1_5s back buffer retained from keyframe`() {
        val p = planFor(MemoryTier.MID, 256 * mb)
        assertEquals(1_500, p.backBufferMs)
        assertTrue(p.retainBackBufferFromKeyframe)
    }

    @Test
    fun `heap-only fallback is heap over 4 clamped 40 to 100 MB`() {
        assertEquals((40 * mb).toInt(), VodStockLoadControlPolicy.fallbackTargetBytes(128 * mb))
        assertEquals((48 * mb).toInt(), VodStockLoadControlPolicy.fallbackTargetBytes(192 * mb))
        assertEquals((100 * mb).toInt(), VodStockLoadControlPolicy.fallbackTargetBytes(1024 * mb))
    }

    // ─── Buffer engine: heap buffers keep a real ceiling ───

    @Test
    fun `buffer engine on the heap clamps a 500MB budget to the heap target and drops time priority`() {
        val heapTarget = exoTargetBufferBytesFor(MemoryTier.MID, 192 * mb)
        val plan = VodStockLoadControlPolicy.bufferEnginePlan(500 * mb, buffersAreNative = false, heapTargetBytes = heapTarget)
        assertTrue("ceiling ${plan.budgetBytes} within heap target $heapTarget", plan.budgetBytes <= heapTarget)
        assertTrue("ceiling under half the 192MB heap", plan.budgetBytes < 192 * mb / 2)
        assertFalse("time must not push past the ceiling on the heap", plan.prioritizeTimeOverSizeThresholds)
    }

    @Test
    fun `buffer engine on the heap never raises a smaller user budget`() {
        val plan = VodStockLoadControlPolicy.bufferEnginePlan(30 * mb, buffersAreNative = false, heapTargetBytes = (48 * mb).toInt())
        assertEquals("smaller budget kept", 30 * mb, plan.budgetBytes)
        assertFalse(plan.prioritizeTimeOverSizeThresholds)
    }

    @Test
    fun `buffer engine on native bytes is unchanged`() {
        val plan = VodStockLoadControlPolicy.bufferEnginePlan(500 * mb, buffersAreNative = true, heapTargetBytes = (48 * mb).toInt())
        assertEquals("budget untouched", 500 * mb, plan.budgetBytes)
        assertTrue("time stays prioritised", plan.prioritizeTimeOverSizeThresholds)
    }

    @Test
    fun `heap ceiling holds for every tier and heap size`() {
        for (tier in MemoryTier.values()) {
            for (heapMb in listOf(128L, 192L, 256L, 512L)) {
                val target = exoTargetBufferBytesFor(tier, heapMb * mb)
                val plan = VodStockLoadControlPolicy.bufferEnginePlan(1024 * mb, false, target)
                assertTrue("$tier/$heapMb ceiling", plan.budgetBytes <= target)
                assertFalse("$tier/$heapMb time priority", plan.prioritizeTimeOverSizeThresholds)
            }
        }
    }
}
