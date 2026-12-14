package com.nuvio.tv.core.di

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.radar.alerts.SportsAlertChannels
import com.nuvio.tv.core.sync.AddonSyncService
import com.nuvio.tv.data.remote.supabase.SupabaseLibrarySyncRemoteDataSource
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.mockk.mockk
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sentry TUVORA-ANDROID-TV-E/-B: MainActivity.onCreate -> Hilt_MainActivity.inject on Main. Resolving a
 * Postgrest/Auth/Realtime/Storage/SupabaseClient binding builds the Supabase client (SyncBackendSupabaseProvider
 * .client, @Synchronized) or parks Main on Dagger's DoubleCheck lock while a worker builds it. So no Hilt-built class
 * takes those types directly: it takes dagger.Lazy<…> (or SyncBackendSupabaseProvider) and resolves at first use.
 */
class SupabaseLazyInjectionTest {

    @Test
    fun `no injected constructor takes a Supabase client or plugin directly`() {
        val offenders = sourceRoots()
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { root to it } }
            .flatMap { (root, file) ->
                val text = codeOnly(file.readText())
                injectedConstructorParams(text)
                    .filter { params -> EAGER_SUPABASE_PARAM.containsMatchIn(params) }
                    .map { file.relativeTo(root).path }
            }

        assertTrue(
            "Take dagger.Lazy<Postgrest|Auth|Realtime|Storage|SupabaseClient> (resolved inside the suspend/IO method), " +
                "not the type itself: injecting it on Main builds the Supabase client there. Found in: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `MainActivity graph sync classes do not resolve Supabase while being constructed`() {
        val postgrestGets = AtomicInteger()
        val realtimeGets = AtomicInteger()
        val postgrest = dagger.Lazy<Postgrest> { postgrestGets.incrementAndGet(); mockk(relaxed = true) }
        val realtime = dagger.Lazy<Realtime> { realtimeGets.incrementAndGet(); mockk(relaxed = true) }
        val authManager = mockk<AuthManager>(relaxed = true)

        // MainActivity.addonRepository -> AddonSyncService; libraryRepository -> the library remote source;
        // sportsAlertController -> SportsAlertChannels.
        AddonSyncService(postgrest, authManager, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        SupabaseLibrarySyncRemoteDataSource(authManager, postgrest, mockk(relaxed = true))
        SportsAlertChannels(realtime)

        assertEquals("Postgrest resolved during construction", 0, postgrestGets.get())
        assertEquals("Realtime resolved during construction", 0, realtimeGets.get())
    }

    /** Parameter lists of `@Inject constructor(...)`, matched by paren depth (defaults and annotations nest). */
    private fun injectedConstructorParams(text: String): List<String> {
        val result = mutableListOf<String>()
        var from = 0
        while (true) {
            val at = INJECT_CONSTRUCTOR.find(text, from) ?: break
            val open = at.range.last
            var depth = 0
            var close = -1
            for (i in open until text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) { close = i; break }
                }
            }
            if (close < 0) break
            result += text.substring(open + 1, close)
            from = close
        }
        return result
    }

    private fun sourceRoots(): List<File> {
        val src = File(projectRoot(), "app/src")
        return listOf("main", "full", "playstore", "debug")
            .map { File(src, "$it/java") }
            .filter { it.isDirectory }
    }

    private fun codeOnly(text: String): String =
        text.lineSequence().map { line -> line.substringBefore("//") }.joinToString("\n")

    private fun projectRoot(): File {
        val userDirectory = requireNotNull(System.getProperty("user.dir"))
        return generateSequence(File(userDirectory).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV project root")
    }

    private companion object {
        val INJECT_CONSTRUCTOR = Regex("""@Inject\s+constructor\s*\(""")

        /** `name: Postgrest` (optionally fully qualified); `Lazy<Postgrest>` has no colon before the type. */
        val EAGER_SUPABASE_PARAM = Regex(
            """:\s*(io\.github\.jan\.supabase\.[\w.]*\.)?(Postgrest|Auth|Realtime|Storage|SupabaseClient)\s*[,)=]|""" +
                """:\s*(io\.github\.jan\.supabase\.[\w.]*\.)?(Postgrest|Auth|Realtime|Storage|SupabaseClient)\s*$""",
            RegexOption.MULTILINE,
        )
    }
}
