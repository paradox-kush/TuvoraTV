package com.nuvio.tv.core.foreground

import com.nuvio.tv.core.foreground.ForegroundServiceGate.ServiceFacts
import com.nuvio.tv.core.foreground.ForegroundServiceGate.StartMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The foreground-service contract per flavor. A service started with startForegroundService that then cannot call
 * startForeground (SecurityException for a missing FOREGROUND_SERVICE or, on 34+, a missing type permission — thrown
 * by AOSP before it clears the foreground-required flag) gets the app killed ~10 s later. So:
 *  - every foreground start goes through [ForegroundServiceGate], which starts a service in the foreground only when
 *    it is declared in this build and every permission its type needs is granted;
 *  - in every flavor, each foreground type a service declares keeps its permission;
 *  - Play records in the background as dataSync (a download, Play policy), never mediaPlayback.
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

    @Test
    fun aServiceThisBuildRemovedIsNeverStartedInTheForeground() {
        // playstore removes ExternalPlaybackKeepAliveService: FOREGROUND_SERVICE alone must not let it through.
        assertEquals(
            "removed or disabled service",
            StartMode.PLAIN,
            ForegroundServiceGate.startMode(34, permissionGranted = true, wantsForeground = true, service = ServiceFacts.NOT_DECLARED),
        )
        assertEquals(
            "before 28 too",
            StartMode.PLAIN,
            ForegroundServiceGate.startMode(27, permissionGranted = true, wantsForeground = true, service = ServiceFacts.NOT_DECLARED),
        )
    }

    @Test
    fun onAndroid14AndLaterATypedServiceNeedsItsTypePermission() {
        val mediaPlaybackWithoutItsPermission = ServiceFacts(declared = true, foregroundTypes = MEDIA_PLAYBACK_BIT, typePermissionsGranted = false)
        assertEquals(
            "API 34, mediaPlayback permission missing",
            StartMode.PLAIN,
            ForegroundServiceGate.startMode(34, permissionGranted = true, wantsForeground = true, service = mediaPlaybackWithoutItsPermission),
        )
        assertEquals(
            "API 33 has no type permissions",
            StartMode.FOREGROUND,
            ForegroundServiceGate.startMode(33, permissionGranted = true, wantsForeground = true, service = mediaPlaybackWithoutItsPermission),
        )
        val dataSync = ServiceFacts(declared = true, foregroundTypes = DATA_SYNC_BIT, typePermissionsGranted = true)
        assertEquals(
            "API 35, dataSync with its permission",
            StartMode.FOREGROUND,
            ForegroundServiceGate.startMode(35, permissionGranted = true, wantsForeground = true, service = dataSync),
        )
    }

    @Test
    fun theTypePermissionsAreTheOnesAndroidChecks() {
        assertEquals("dataSync", listOf("android.permission.FOREGROUND_SERVICE_DATA_SYNC"), ForegroundServiceGate.typePermissions(DATA_SYNC_BIT))
        assertEquals("mediaPlayback", listOf("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"), ForegroundServiceGate.typePermissions(MEDIA_PLAYBACK_BIT))
        assertEquals(
            "both",
            setOf("android.permission.FOREGROUND_SERVICE_DATA_SYNC", "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"),
            ForegroundServiceGate.typePermissions(DATA_SYNC_BIT or MEDIA_PLAYBACK_BIT).toSet(),
        )
        assertEquals("no type", emptyList<String>(), ForegroundServiceGate.typePermissions(0))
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

    /** Every flavor that has its own manifest (playstore, full). */
    private fun flavors(): List<String> = srcDir.listFiles().orEmpty()
        .filter { it.isDirectory && it.name !in nonFlavorDirs && File(it, "AndroidManifest.xml").isFile }
        .map { it.name }
        .sorted()

    /** Permissions the merged manifest of [flavor] keeps (null = main alone). */
    private fun effectivePermissions(flavor: String?): Set<String> {
        val main = manifestPermissions(File(srcDir, "main/AndroidManifest.xml")).map { it.first }.toMutableSet()
        if (flavor == null) return main
        for ((name, node) in manifestPermissions(File(srcDir, "$flavor/AndroidManifest.xml"))) {
            if (node == "remove") main -= name else main += name
        }
        return main
    }

    private data class ServiceDecl(val name: String, val types: String?, val node: String?)

    private fun manifestServices(file: File): List<ServiceDecl> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("service")
        return (0 until nodes.length).map { i ->
            val e = nodes.item(i) as Element
            ServiceDecl(
                name = e.getAttributeNS(ANDROID_NS, "name"),
                types = e.getAttributeNS(ANDROID_NS, "foregroundServiceType").ifEmpty { null },
                node = e.getAttributeNS(TOOLS_NS, "node").ifEmpty { null },
            )
        }
    }

    /** Service name -> its foreground types in the merged manifest of [flavor] (null = main alone); removed services are absent. */
    private fun effectiveServiceTypes(flavor: String?): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        for (s in manifestServices(File(srcDir, "main/AndroidManifest.xml"))) out[s.name] = typesOf(s.types)
        if (flavor == null) return out
        for (s in manifestServices(File(srcDir, "$flavor/AndroidManifest.xml"))) {
            when {
                s.node == "remove" -> out.remove(s.name)
                s.types != null -> out[s.name] = typesOf(s.types)
                s.name !in out -> out[s.name] = emptySet()
            }
        }
        return out
    }

    private fun typesOf(attr: String?): Set<String> = attr?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    @Test
    fun noFlavorStripsForegroundServiceSoRecordingsRunInTheBackgroundOnPlay() {
        // Play used to strip it: a recording then could not run with the screen off and showed "couldn't start".
        assertEquals("flavors that strip FOREGROUND_SERVICE", emptyList<String>(), flavorsWithoutForegroundService())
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
    fun everyForegroundTypeAServiceDeclaresKeepsItsPermissionInEveryFlavor() {
        for (flavor in listOf<String?>(null) + flavors()) {
            val label = flavor ?: "main"
            val permissions = effectivePermissions(flavor)
            val missing = mutableListOf<String>()
            for ((service, types) in effectiveServiceTypes(flavor)) {
                if (types.isEmpty()) continue
                if (FOREGROUND_SERVICE !in permissions) missing += "$service: $FOREGROUND_SERVICE"
                for (type in types) {
                    val needed = TYPE_PERMISSION[type] ?: error("$label $service: unknown foreground type $type (add it to TYPE_PERMISSION)")
                    if (needed.isNotEmpty() && needed !in permissions) missing += "$service ($type): $needed"
                }
            }
            assertEquals("$label: foreground types without their permission (startForeground would throw on 34+)", emptyList<String>(), missing)
        }
    }

    @Test
    fun playRecordsAsDataSyncWithItsPermissionAndNoMediaPlayback() {
        val types = effectiveServiceTypes("playstore")
        assertEquals("playstore RecordingService type", setOf("dataSync"), types[RECORDING_SERVICE])
        val permissions = effectivePermissions("playstore")
        assertTrue("playstore keeps FOREGROUND_SERVICE", FOREGROUND_SERVICE in permissions)
        assertTrue("playstore keeps FOREGROUND_SERVICE_DATA_SYNC", "${FOREGROUND_SERVICE}_DATA_SYNC" in permissions)
        assertFalse("playstore drops FOREGROUND_SERVICE_MEDIA_PLAYBACK", "${FOREGROUND_SERVICE}_MEDIA_PLAYBACK" in permissions)
        assertEquals(
            "no service runs as mediaPlayback on Play",
            emptyList<String>(),
            types.filterValues { "mediaPlayback" in it }.keys.toList(),
        )
        assertFalse("the keep-alive service is removed on Play", EXTERNAL_KEEP_ALIVE in types)
    }

    @Test
    fun theFullBuildKeepsItsMediaPlaybackRecorder() {
        // Owner decision for the sideloaded build; Play overrides it (above).
        assertEquals("full RecordingService type", setOf("mediaPlayback"), effectiveServiceTypes("full")[RECORDING_SERVICE])
    }

    @Test
    fun recordingServicePassesTheDeclaredTypeNeverAHardCodedOne() {
        val code = File(srcDir, "main/java/com/nuvio/tv/core/recordings/internal/RecordingService.kt").readText()
        assertFalse(
            "a hard-coded type mismatches one flavor's manifest and throws on 34+",
            Regex("""FOREGROUND_SERVICE_TYPE_(MEDIA_PLAYBACK|DATA_SYNC)""").containsMatchIn(code),
        )
    }

    @Test
    fun noForegroundStartBypassesTheGate() {
        val roots = (listOf("main") + flavors()).map { File(srcDir, "$it/java") }.filter { it.isDirectory }
        val sources = roots.flatMap { root -> root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList() }
        assertTrue("sources found", sources.isNotEmpty())

        val offenders = mutableListOf<String>()
        for (file in sources) {
            if (file.name == "ForegroundServiceGate.kt") continue
            val code = file.readLines().withIndex().filterNot { (_, line) ->
                val t = line.trimStart()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            val text = file.readText()
            val gated = text.contains("ForegroundServiceGate.canWorkerEnterForeground") || text.contains("ForegroundServiceGate.canEnterForeground")
            for ((index, line) in code) {
                val where = "${file.relativeTo(srcDir)}:${index + 1}"
                if (START_FOREGROUND_SERVICE.containsMatchIn(line)) offenders += "$where startForegroundService outside ForegroundServiceGate"
                if (SET_FOREGROUND.containsMatchIn(line) && !gated) offenders += "$where WorkManager setForeground without ForegroundServiceGate"
            }
        }
        assertEquals("foreground starts that skip the gate", emptyList<String>(), offenders)
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val TOOLS_NS = "http://schemas.android.com/tools"
        const val FOREGROUND_SERVICE = "android.permission.FOREGROUND_SERVICE"
        const val DATA_SYNC_BIT = 1 // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        const val MEDIA_PLAYBACK_BIT = 2 // ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        const val RECORDING_SERVICE = ".core.recordings.internal.RecordingService"
        const val EXTERNAL_KEEP_ALIVE = ".core.player.ExternalPlaybackKeepAliveService"

        /** Manifest type name -> the permission API 34 requires ("" = none). */
        val TYPE_PERMISSION = mapOf(
            "dataSync" to "${FOREGROUND_SERVICE}_DATA_SYNC",
            "mediaPlayback" to "${FOREGROUND_SERVICE}_MEDIA_PLAYBACK",
            "connectedDevice" to "${FOREGROUND_SERVICE}_CONNECTED_DEVICE",
            "location" to "${FOREGROUND_SERVICE}_LOCATION",
            "microphone" to "${FOREGROUND_SERVICE}_MICROPHONE",
            "camera" to "${FOREGROUND_SERVICE}_CAMERA",
            "mediaProjection" to "${FOREGROUND_SERVICE}_MEDIA_PROJECTION",
            "mediaProcessing" to "${FOREGROUND_SERVICE}_MEDIA_PROCESSING",
            "remoteMessaging" to "${FOREGROUND_SERVICE}_REMOTE_MESSAGING",
            "specialUse" to "${FOREGROUND_SERVICE}_SPECIAL_USE",
            "shortService" to "",
        )
        val START_FOREGROUND_SERVICE = Regex("""\bstartForegroundService\s*\(""")
        val SET_FOREGROUND = Regex("""\bsetForeground(Async)?\s*\(""")
    }
}
