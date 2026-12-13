package com.nuvio.tv.core.startup

import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KClass

/**
 * Pays kotlin-reflect's one-time initialisation on a background thread at process start, instead of on Main in
 * MainActivity's injection.
 *
 * TV-E (1.30.0, Android 14 box, start-up ANR): Main sat in `KClassImpl.<clinit>` / `SpecialJvmAnnotations` under
 * `Hilt_MainActivity.inject -> ActivityRetainedComponentManager.createComponent -> ViewModelProvider.get ->
 * JvmClassMappingKt.getKotlinClass`. lifecycle 2.8's `ViewModelProvider.get(Class)` converts the class to a KClass;
 * because kotlin-reflect is on the classpath (moshi-kotlin's KotlinJsonAdapterFactory, and jackson-module-kotlin in the
 * full flavor), `Reflection` uses kotlin-reflect's factory, and the first KClass of the process initialises it.
 * That is the first KClass Hilt asks for, on Main, while start-up workers saturate a weak CPU.
 *
 * Any KClass lookup initialises the same statics, so one lookup on a daemon thread early in `Application.onCreate`
 * (before Hilt injection) moves the cost off Main; if Main gets there first it waits only for the remainder (class
 * initialisation is run once, under the JVM's class-init lock). ViewModelProvider's default key then reads
 * `KClass.qualifiedName`, which reaches `KClassImpl.qualifiedName -> RuntimeTypeMapper / JavaToKotlinClassMap`
 * initialisation, so the warm-up reads it too.
 *
 * Priority: Main can block on a class-init lock this thread holds, so a normal-priority warm-up competing with the
 * start-up workers would be a priority inversion. The thread raises itself to THREAD_PRIORITY_FOREGROUND first.
 */
object ReflectionWarmup {
    private val started = AtomicBoolean(false)

    @Volatile
    var warmed: KClass<*>? = null
        private set

    @Volatile
    var warmedName: String? = null
        private set

    /** Starts the warm-up once per process; true for the call that started it. */
    fun start(
        runner: (Runnable) -> Unit = { r -> Thread(r, "startup-kotlin-reflect").apply { isDaemon = true }.start() },
    ): Boolean {
        if (!started.compareAndSet(false, true)) return false
        runner(task())
        return true
    }

    /** What the warm-up thread runs: raise its own priority, then warm. Neither step may throw out of the thread. */
    internal fun task(raisePriority: () -> Unit = ::raiseToForeground): Runnable = Runnable {
        runCatching(raisePriority)
        runCatching { warm() }
    }

    /**
     * The same calls ViewModelProvider.get makes: Class -> KClass through kotlin.jvm.internal.Reflection, then the
     * KClass's qualifiedName for the default key.
     */
    fun warm(): KClass<*> {
        val kClass = ReflectionWarmup::class.java.kotlin
        warmedName = kClass.qualifiedName
        warmed = kClass
        return kClass
    }

    private fun raiseToForeground() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
    }
}
