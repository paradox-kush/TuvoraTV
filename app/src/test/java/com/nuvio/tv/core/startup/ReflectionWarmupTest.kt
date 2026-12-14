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

    @Test
    fun theWarmUpReadsTheQualifiedNameViewModelProviderUsesForItsKey() {
        ReflectionWarmup.warm()
        assertEquals(
            "qualifiedName is touched (KClassImpl.qualifiedName -> RuntimeTypeMapper / JavaToKotlinClassMap)",
            "com.nuvio.tv.core.startup.ReflectionWarmup",
            ReflectionWarmup.warmedName,
        )
    }

    @Test
    fun theWarmUpThreadRaisesItsPriorityBeforeWarming() {
        val steps = mutableListOf<String>()
        ReflectionWarmup.task(raisePriority = { steps += "priority" }).run()
        assertEquals("priority is raised first, so Main never waits on a normal-priority lock holder", listOf("priority"), steps)
        assertNotNull("and the warm-up still ran", ReflectionWarmup.warmedName)
    }

    @Test
    fun aFailingPriorityChangeDoesNotStopTheWarmUpOrEscapeTheThread() {
        ReflectionWarmup.task(raisePriority = { throw SecurityException("denied") }).run()
        assertEquals("warm-up ran anyway", ReflectionWarmup::class, ReflectionWarmup.warmed)
    }
}
