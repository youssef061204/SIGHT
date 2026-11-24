package org.sight.app

import android.net.Uri
import android.os.Build
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.mockdevice.MockDeviceKit
import com.meta.wearable.dat.mockdevice.api.GlassesModel
import com.meta.wearable.dat.mockdevice.api.MockDeviceKitConfig
import com.meta.wearable.dat.mockdevice.api.MockGlasses
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.sight.app.glasses.CameraSourceKind
import org.sight.app.glasses.GlassesReadiness
import org.sight.app.glasses.GlassesStreamState
import org.sight.app.glasses.GlassesSupport
import java.io.File

/**
 * Official Meta Mock Device Kit through the APP path: MainActivity -> SightController ->
 * GlassesCameraSource -> shared MediaPipe detector -> SightEngine, then spoken fallback to the
 * real phone CameraX source. Simulated glasses only; this is not physical-glasses evidence.
 */
@RunWith(AndroidJUnit4::class)
class MetaGlassesAppPathTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val kit by lazy { MockDeviceKit.getInstance(context) }
    private var glasses: MockGlasses? = null

    @Before fun setUp() {
        assumeTrue("Meta DAT requires Android 12 (API 31)", Build.VERSION.SDK_INT >= 31)
        listOf("BLUETOOTH_CONNECT", "CAMERA").forEach { shell("pm grant ${context.packageName} android.permission.$it") }
        // A sleeping emulator stops the Activity and its camera sources mid-test.
        listOf("dumpsys battery set ac 1", "svc power stayon true", "input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard").forEach(::shell)
        GlassesSupport.simulatedForTest = true
        rule.waitForIdle()
        if (rule.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty()) rule.onNodeWithText("Continue").performClick()
    }

    @After fun tearDown() {
        if (Build.VERSION.SDK_INT < 31) return
        controller { it.usePhoneCamera(); it.pause(); it.glassesReadiness = { GlassesSupport.readiness(context) } }
        glasses?.let { runCatching { kit.unpairDevice(it) } }
        runCatching { kit.disable() }
        GlassesSupport.simulatedForTest = false
    }

    @Test fun simulatedGlassesFeedSharedDetectorThenFallBackToPhoneWithSpeech() = runBlocking {
        val mock = pairStreamingGlasses()
        controller { it.useGlasses() }
        startCamera()
        waitFor(70_000, "glasses streaming") { it.cameraSource == CameraSourceKind.GLASSES && it.glassesState == GlassesStreamState.STREAMING }
        val connectedAt = controller { it.sourceMessages() }
        assertTrue("Connection is spoken: $connectedAt", connectedAt.any { it.startsWith("Glasses camera connected.") })
        controller { it.command("which camera") }
        assertTrue(controller { it.sourceMessages().last() } == "Using the glasses camera.")
        // Explore (the default goal) tracks every detected category with the fast model.
        waitFor(60_000, "person detected from the simulated glasses feed") { c ->
            c.scene.entities.any { it.category == "person" && it.visible && it.evidence.sourceId.startsWith("meta-dat-mock/") }
        }
        val glassesEvidence = controller { c -> c.scene.entities.first { it.category == "person" && it.evidence.sourceId.startsWith("meta-dat-mock/") } }
        val glassesTiming = controller { it.timing!! }
        mock.powerOff()
        waitFor(30_000, "fallback to phone") { it.cameraSource == CameraSourceKind.PHONE }
        val fallback = controller { it.sourceMessages() }.last()
        assertTrue("Fallback is spoken: $fallback", fallback.contains("Switched to phone camera"))
        // The 10 s file feed can also end first; either way the reason must be a disconnect or stall, not a crash.
        assertTrue("Fallback reason: $fallback", fallback.startsWith("Glasses disconnected.") || fallback.startsWith("Glasses camera stopped sending images."))
        waitFor(60_000, "phone camera frames after fallback") { it.scene.liveEvidence?.sourceId?.startsWith("phone-camera/") == true }
        proof("meta-app-path-proof.json", JSONObject()
            .put("simulated", true).put("feed", "mock-coco-person-hevc.mp4 via official MDK file feed")
            .put("glassesSource", glassesEvidence.evidence.sourceId).put("personConfidence", glassesEvidence.confidence.toDouble())
            .put("glassesModel", glassesTiming.modelId).put("glassesFrameSize", "${glassesTiming.width}x${glassesTiming.height}")
            .put("glassesDetectionMs", glassesTiming.detectionMs).put("glassesConversionMs", glassesTiming.conversionMs)
            .put("fallbackMessage", fallback)
            .put("phoneSourceAfterFallback", controller { it.scene.liveEvidence?.sourceId })
            .put("spokenSourceMessages", JSONArray(controller { it.sourceMessages() })))
    }

    @Test fun choosingPhoneByVoiceSwitchesSourcesImmediately() = runBlocking {
        pairStreamingGlasses()
        controller { it.useGlasses() }
        startCamera()
        waitFor(70_000, "glasses streaming") { it.glassesState == GlassesStreamState.STREAMING }
        controller { it.command("use phone camera") }
        assertEquals(CameraSourceKind.PHONE, controller { it.cameraSource })
        assertEquals("Using phone camera.", controller { it.sourceMessages().last() })
        waitFor(60_000, "phone frames") { it.scene.liveEvidence?.sourceId?.startsWith("phone-camera/") == true }
        assertTrue(!controller { it.preferGlasses })
    }

    @Test fun unregisteredAppFallsBackWithSpokenReason() = runBlocking {
        kit.enable(MockDeviceKitConfig(false, true))
        expectFallback("is not registered with Meta AI")
    }

    @Test fun deniedGlassesCameraPermissionFallsBackWithSpokenReason() = runBlocking {
        kit.enable()
        withTimeout(10_000) { Wearables.registrationState.first { it == RegistrationState.REGISTERED } }
        glasses = kit.pairGlasses(GlassesModel.RAYBAN_META).getOrThrow().also { it.powerOn(); it.unfold(); it.don() }
        kit.permissions.set(Permission.CAMERA, PermissionStatus.Denied)
        withTimeout(20_000) { while (Wearables.checkPermissionStatus(Permission.CAMERA).getOrNull() != PermissionStatus.Denied) delay(100) }
        expectFallback("Glasses camera permission is needed")
    }

    @Test fun registeredWithoutGlassesFallsBackWithSpokenReason() = runBlocking {
        kit.enable()
        withTimeout(10_000) { Wearables.registrationState.first { it == RegistrationState.REGISTERED } }
        withTimeout(10_000) { Wearables.devices.first { it.isEmpty() } }
        expectFallback("No glasses are connected")
    }

    @Test fun missingNearbyDevicesPermissionKeepsPhoneAndSaysWhy() {
        controller { it.glassesReadiness = { GlassesReadiness.BLUETOOTH_PERMISSION_REQUIRED }; it.useGlasses() }
        startCamera()
        assertEquals(CameraSourceKind.PHONE, controller { it.cameraSource })
        assertTrue(controller { it.sourceMessages().last() }.contains("Nearby devices permission is needed"))
        waitFor(60_000, "phone frames") { it.scene.liveEvidence?.sourceId?.startsWith("phone-camera/") == true }
    }

    private suspend fun pairStreamingGlasses(): MockGlasses {
        kit.enable()
        withTimeout(10_000) { Wearables.registrationState.first { it == RegistrationState.REGISTERED } }
        kit.permissions.set(Permission.CAMERA, PermissionStatus.Granted)
        val mock = kit.pairGlasses(GlassesModel.RAYBAN_META).getOrThrow()
        val video = File(context.cacheDir, "mock-coco-person-hevc.mp4")
        instrumentation.context.assets.open("mock-coco-person-hevc.mp4").use { input -> video.outputStream().use { input.copyTo(it) } }
        mock.services.camera.setCameraFeed(Uri.fromFile(video))
        mock.powerOn(); mock.unfold(); mock.don()
        glasses = mock
        return mock
    }

    private fun expectFallback(reason: String) {
        controller { it.useGlasses() }
        startCamera()
        waitFor(40_000, "fallback: $reason") { c -> c.cameraSource == CameraSourceKind.PHONE && c.sourceMessages().any { it.contains(reason) } }
        val message = controller { it.sourceMessages().last { m -> m.contains(reason) } }
        assertTrue(message, message.contains("Switched to phone camera"))
        waitFor(60_000, "phone frames after fallback") { it.scene.liveEvidence?.sourceId?.startsWith("phone-camera/") == true }
    }

    private fun startCamera() { rule.onNodeWithText("Start camera").performScrollTo().performClick() }

    private fun <T> controller(read: (SightController) -> T): T {
        var value: Any? = null
        rule.activityRule.scenario.onActivity { value = read(ViewModelProvider(it)[SightSession::class.java].controller) }
        @Suppress("UNCHECKED_CAST") return value as T
    }

    /**
     * Polls controller state through rule.waitUntil, which also advances the Compose test clock so
     * camera hosts are composed. The semantics tree is not used: a live camera keeps Compose busy.
     */
    private fun waitFor(timeoutMs: Long, what: String, condition: (SightController) -> Boolean) {
        try { rule.waitUntil(timeoutMs) { controller(condition) } }
        catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Timed out waiting for $what. Spoken source messages: ${controller { it.sourceMessages() }}; " +
                "source=${controller { it.cameraSource }}, glasses=${controller { it.glassesState }}", timeout)
        }
    }

    private fun proof(name: String, json: JSONObject) {
        rule.activityRule.scenario.onActivity { File(it.cacheDir, name).writeText(json.toString(2)) }
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command)
            .use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
    }
}
