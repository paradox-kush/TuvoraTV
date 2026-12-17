package com.nuvio.tv.core.sync

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account's device row has one writer on TV: the fork's [SyncDeviceReporter] (`report_device`),
 * driven by [StartupSyncService] on every FullAccount emission (cold start and sign-in) and on every
 * resume, throttled by [DeviceReportPolicy] (tested in DeviceReportPolicyTest).
 *
 * Upstream's `DeviceSessionRegistration` (`register_current_device`) stays in the tree to keep
 * upstream merges cheap, but must never be wired: on our backend that RPC only forwards to
 * `report_device`, so wiring it wrote the same row twice per launch. Hilt constructs the singleton
 * (and its auth-state collector) only when something injects it, so "no reference" means "never runs".
 */
class SingleDeviceWriterArchitectureTest {
    private val mainRoot = File(projectRoot(), "app/src/main/java")

    @Test
    fun `upstream DeviceSessionRegistration is not wired into the app`() {
        val usage = Regex(
            """import\s+com\.nuvio\.tv\.core\.auth\.DeviceSessionRegistration\b""" +
                """|:\s*DeviceSessionRegistration\b""" +
                """|\bDeviceSessionRegistration\s*\("""
        )
        val offenders = kotlinSources()
            .filterNot { it.name == "DeviceSessionRegistration.kt" }
            .filter { file -> codeOnly(file.readText()).let(usage::containsMatchIn) }
            .map { it.relativeTo(mainRoot).path }

        assertTrue(
            "DeviceSessionRegistration must not be injected or constructed; SyncDeviceReporter is " +
                "the single device writer. Found in: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `register_current_device is only named by the unwired upstream class`() {
        val offenders = kotlinSources()
            .filterNot { it.name == "DeviceSessionRegistration.kt" }
            .filter { codeOnly(it.readText()).contains("\"register_current_device\"") }
            .map { it.relativeTo(mainRoot).path }

        assertTrue("Unexpected register_current_device callers: $offenders", offenders.isEmpty())
    }

    @Test
    fun `fork reporter runs on FullAccount and on resume and resets on sign-out`() {
        val source = codeOnly(
            File(mainRoot, "com/nuvio/tv/core/sync/StartupSyncService.kt").readText()
        )
        val fullAccount = source.substringAfter("is AuthState.FullAccount -> {")
            .substringBefore("is AuthState.SignedOut ->")
        val signedOut = source.substringAfter("is AuthState.SignedOut -> {")
            .substringBefore("is AuthState.Loading ->")

        assertTrue(
            "StartupSyncService must report the device when the account becomes FullAccount",
            fullAccount.contains("syncDeviceReporter.reportIfDue()"),
        )
        val foreground = source.substringAfter("fun requestForegroundSync() {")
            .substringBefore("fun requestNavigationSync(")
        assertTrue(
            "requestForegroundSync must re-report the device (last_seen for a TV left in memory)",
            foreground.contains("syncDeviceReporter.reportIfDue()"),
        )
        val activity = codeOnly(File(mainRoot, "com/nuvio/tv/MainActivity.kt").readText())
        val onResume = activity
            .substringAfter("override fun onResume() {")
            .substringBefore("override fun ")
        // Upstream (sync 21) defers the first resume's sync until the first frame is drawn (or 3 s);
        // both paths go through runForegroundResumeSync().
        val resumeSync = activity
            .substringAfter("private fun runForegroundResumeSync() {")
            .substringBefore("\n    }")
        assertTrue(
            "MainActivity.onResume must call StartupSyncService.requestForegroundSync() (off Main via startupSync)",
            onResume.contains("runForegroundResumeSync()") &&
                resumeSync.contains("startupSync { requestForegroundSync() }"),
        )
        assertTrue(
            "StartupSyncService must reset the reporter on sign-out so the next sign-in reports again",
            signedOut.contains("syncDeviceReporter.clearAccountState()"),
        )
    }

    private fun kotlinSources(): List<File> =
        mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Drops line comments so a comment explaining the decision doesn't count as a reference. */
    private fun codeOnly(text: String): String =
        text.lineSequence().map { line -> line.substringBefore("//") }.joinToString("\n")

    private fun projectRoot(): File {
        val userDirectory = requireNotNull(System.getProperty("user.dir"))
        return generateSequence(File(userDirectory).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV project root")
    }
}
