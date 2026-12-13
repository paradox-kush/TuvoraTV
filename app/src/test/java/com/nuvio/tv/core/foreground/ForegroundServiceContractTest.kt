package com.nuvio.tv.core.foreground

import com.nuvio.tv.core.foreground.ForegroundServiceGate.StartMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The foreground-service contract per flavor. The playstore manifest strips FOREGROUND_SERVICE; a service started
 * there with startForegroundService cannot call startForeground (SecurityException, thrown by AOSP before it clears
 * the foreground-required flag), so Android kills the app ~10 s later. Every foreground start therefore goes through
 * [ForegroundServiceGate], which falls back to a plain start when the permission is missing.
 */
class ForegroundServiceContractTest {

    // ---- the pure decision -------------------------------------------------------------------------------------

    @Test
    fun withoutThePermissionOnPieAndLaterAForegroundStartBecomesAPlainOne() {
        assertEquals("API 34, no permission", StartMode.PLAIN, ForegroundServiceGate.startMode(34, permissionGranted = false, wantsForeground = true))
        assertEquals("API 28, no permission", StartMode.PLAIN, ForegroundServiceGate.startMode(28, permissionGranted = false, wantsForeground = true))
        assertFalse("cannot enter the foreground", ForegroundServiceGate.canEnterForeground(34, permissionGranted = false))
    }

    @Test
    fun withThePermissionAForegroundStartStaysForeground() {
        assertEquals("API 34, granted", StartMode.FOREGROUND, ForegroundServiceGate.startMode(34, permissionGranted = true, wantsForeground = true))
        assertTrue(ForegroundServiceGate.canEnterForeground(34, permissionGranted = true))
    }

    @Test
    fun beforePieThePermissionDoesNotExistAndBeforeOreoThereIsNoForegroundStart() {
        assertEquals("API 27 needs no permission", StartMode.FOREGROUND, ForegroundServiceGate.startMode(27, permissionGranted = false, wantsForeground = true))
        assertEquals("API 25 has no startForegroundService", StartMode.PLAIN, ForegroundServiceGate.startMode(25, permissionGranted = true, wantsForeground = true))
    }

    @Test
    fun aPlainRequestIsAlwaysPlain() {
        assertEquals(StartMode.PLAIN, ForegroundServiceGate.startMode(34, permissionGranted = true, wantsForeground = false))
    }

    // ---- manifests and sources ---------------------------------------------------------------------------------

    private val srcDir: File = run {
        val cwd = File(requireNotNull(System.getProperty("user.dir")))
        listOf(File(cwd, "src"), File(cwd, "app/src")).firstOrNull { File(it, "main/AndroidManifest.xml").isFile }
            ?: error("app/src not found from ${cwd.absolutePath}")
    }

    private val nonFlavorDirs = setOf("main", "debug", "release", "test", "androidTest", "testFull", "testPlaystore")

    private fun manifestPermissions(file: File): List<Pair<String, String?>> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("uses-permission")
        return (0 until nodes.length).map { i ->
            val e = nodes.item(i) as Element
            e.getAttributeNS(ANDROID_NS, "name") to e.getAttributeNS(TOOLS_NS, "node").ifEmpty { null }
        }
    }

    /** Flavors whose manifest removes FOREGROUND_SERVICE that main declares. */
    private fun flavorsWithoutForegroundService(): List<String> {
        val main = manifestPermissions(File(srcDir, "main/AndroidManifest.xml")).map { it.first }
        if (FOREGROUND_SERVICE !in main) return emptyList()
        return srcDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name !in nonFlavorDirs && File(it, "AndroidManifest.xml").isFile }
            .filter { dir ->
                manifestPermissions(File(dir, "AndroidManifest.xml")).any { (name, node) -> name == FOREGROUND_SERVICE && node == "remove" }
            }
            .map { it.name }
    }

    @Test
    fun theStoreFlavorIsTheOneWithoutForegroundServices() {
        // Pins the premise of the checks below; update together with the playstore manifest.
        assertEquals("flavors that strip FOREGROUND_SERVICE", listOf("playstore"), flavorsWithoutForegroundService())
    }

    @Test
    fun aFlavorWithoutForegroundServiceAlsoDropsEveryForegroundServiceTypePermission() {
        val mainTyped = manifestPermissions(File(srcDir, "main/AndroidManifest.xml")).map { it.first }
            .filter { it.startsWith("${FOREGROUND_SERVICE}_") }
        for (flavor in flavorsWithoutForegroundService()) {
            val removed = manifestPermissions(File(srcDir, "$flavor/AndroidManifest.xml"))
                .filter { it.second == "remove" }.map { it.first }.toSet()
            assertEquals("$flavor keeps typed foreground-service permissions without the base one", emptyList<String>(), mainTyped.filter { it !in removed })
        }
    }

    @Test
    fun noForegroundStartBypassesTheGateInAFlavorWithoutForegroundService() {
        val flavors = flavorsWithoutForegroundService()
        if (flavors.isEmpty()) return
        val roots = (listOf("main") + flavors).map { File(srcDir, "$it/java") }.filter { it.isDirectory }
        val sources = roots.flatMap { root -> root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
        assertTrue("sources found", sources.isNotEmpty())

        val offenders = mutableListOf<String>()
        for (file in sources) {
            if (file.name == "ForegroundServiceGate.kt") continue
            val code = file.readLines().withIndex().filterNot { (_, line) ->
                val t = line.trimStart()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            val gated = file.readText().contains("ForegroundServiceGate.canEnterForeground")
            for ((index, line) in code) {
                val where = "${file.relativeTo(srcDir)}:${index + 1}"
                if (START_FOREGROUND_SERVICE.containsMatchIn(line)) offenders += "$where startForegroundService outside ForegroundServiceGate"
                if (SET_FOREGROUND.containsMatchIn(line) && !gated) offenders += "$where WorkManager setForeground without ForegroundServiceGate.canEnterForeground"
            }
        }
        assertEquals("foreground starts that crash where FOREGROUND_SERVICE is stripped ($flavors)", emptyList<String>(), offenders)
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val TOOLS_NS = "http://schemas.android.com/tools"
        const val FOREGROUND_SERVICE = "android.permission.FOREGROUND_SERVICE"
        val START_FOREGROUND_SERVICE = Regex("""\bstartForegroundService\s*\(""")
        val SET_FOREGROUND = Regex("""\bsetForeground(Async)?\s*\(""")
    }
}
