package com.nuvio.tv.core.startup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/** TV-E: kotlin-reflect's first-use initialisation must happen on a worker, once, not on Main in Hilt injection. */
class ReflectionWarmupTest {

    @Test
    fun theWarmUpIsHandedToItsOwnRunnerOnceAndResolvesAKClass() {
        val handed = mutableListOf<Runnable>()
        val first = ReflectionWarmup.start { handed += it }
        val second = ReflectionWarmup.start { handed += it }
        // Another test in this JVM may have started it already; either way it is never started twice.
        assertFalse("a second start never runs it again", second)
        assertEquals("at most one hand-off", if (first) 1 else 0, handed.size)
        handed.forEach { it.run() }
        assertNotNull("the lookup resolved a KClass", ReflectionWarmup.warm())
        assertEquals(ReflectionWarmup::class, ReflectionWarmup.warmed)
    }
}
