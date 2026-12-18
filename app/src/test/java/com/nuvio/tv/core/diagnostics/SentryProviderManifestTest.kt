package com.nuvio.tv.core.diagnostics

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TUVORA-ANDROID-TV-10: Background ANR inside io.sentry.android.core.SentryPerformanceProvider.onCreate. The provider is
 * merged from sentry-android-core and runs before Application.onCreate in every process start; it only serves
 * performance tracing / app-start profiling, which SentryInitializer keeps off. The main manifest must remove it.
 *
 * Red on the old code: the manifest had no tools:node="remove" entry for the provider.
 */
class SentryProviderManifestTest {

    @Test
    fun sentryPerformanceProviderIsRemovedFromTheMergedManifest() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val provider = Regex("""<provider\b[^>]*>""").findAll(manifest)
            .map { it.value }
            .firstOrNull { "io.sentry.android.core.SentryPerformanceProvider" in it }
        assertTrue("SentryPerformanceProvider entry missing from the main manifest", provider != null)
        assertTrue("SentryPerformanceProvider must carry tools:node=\"remove\"", "tools:node=\"remove\"" in provider!!)
    }
}
