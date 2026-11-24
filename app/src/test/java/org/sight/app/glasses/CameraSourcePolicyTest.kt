package org.sight.app.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraSourcePolicyTest {
    private fun preferring() = CameraSourcePolicy(stallAfterMs = 4_000, connectTimeoutMs = 15_000).also { it.setPreference(true) }
    private fun streaming(): CameraSourcePolicy = preferring().also {
        it.onCameraStart(GlassesReadiness.READY, calibrated = false, nowMs = 0)
        it.onFrame(1_000)
    }

    @Test fun phoneIsUsedSilentlyWhenGlassesAreNotPreferred() {
        val decision = CameraSourcePolicy().onCameraStart(GlassesReadiness.READY, false, 0)
        assertEquals(CameraSourceKind.PHONE, decision.active)
        assertNull(decision.message)
    }

    @Test fun preferredGlassesStartWithSpokenConnectingStatus() {
        val decision = preferring().onCameraStart(GlassesReadiness.READY, false, 0)
        assertEquals(CameraSourceKind.GLASSES, decision.active)
        assertEquals("Connecting to glasses camera.", decision.message)
    }

    @Test fun unsupportedAndroidAndMissingBluetoothPermissionFallBackWithAReason() {
        val old = preferring().onCameraStart(GlassesReadiness.UNSUPPORTED_OS, false, 0)
        assertEquals(CameraSourceKind.PHONE, old.active)
        assertTrue(old.message!!.contains("Android 12") && old.message!!.contains("phone camera"))
        val bluetooth = preferring().onCameraStart(GlassesReadiness.BLUETOOTH_PERMISSION_REQUIRED, false, 0)
        assertEquals(CameraSourceKind.PHONE, bluetooth.active)
        assertTrue(bluetooth.message!!.contains("Nearby devices"))
    }

    @Test fun firstFrameAnnouncesConnectionOnceAndWarnsAboutUncalibratedDirections() {
        val policy = preferring()
        policy.onCameraStart(GlassesReadiness.READY, calibrated = false, nowMs = 0)
        val first = policy.onFrame(500)
        assertEquals(CameraSourceKind.GLASSES, first.active)
        assertTrue(first.message!!.startsWith("Glasses camera connected."))
        assertTrue(first.message!!.contains("not yet calibrated"))
        assertNull(policy.onFrame(600).message)
        assertNull(policy.onGlassesState(GlassesStreamState.STREAMING, 700).message)
    }

    @Test fun calibratedSourceOmitsTheDirectionWarning() {
        val policy = preferring()
        policy.onCameraStart(GlassesReadiness.READY, calibrated = true, nowMs = 0)
        assertFalse(policy.onFrame(10).message!!.contains("calibrated"))
    }

    @Test fun everyTerminalGlassesStateFallsBackToPhoneWithSpeech() {
        GlassesStreamState.entries.filter { it != GlassesStreamState.CONNECTING && it != GlassesStreamState.STREAMING }.forEach { state ->
            val decision = streaming().onGlassesState(state, 2_000)
            assertEquals("$state", CameraSourceKind.PHONE, decision.active)
            assertTrue("$state", decision.switched)
            assertTrue("$state: ${decision.message}", decision.message!!.contains("Switched to phone camera"))
        }
    }

    @Test fun glassesErrorCodesGiveSpecificSpokenReasons() {
        assertTrue(streaming().onGlassesState(GlassesStreamState.FAILED, 2_000, "THERMAL_CRITICAL").message!!.startsWith("The glasses are too hot"))
        assertTrue(streaming().onGlassesState(GlassesStreamState.FAILED, 2_000, "BATTERY_CRITICAL").message!!.startsWith("The glasses battery is too low"))
        assertTrue(streaming().onGlassesState(GlassesStreamState.FAILED, 2_000, "DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED").message!!.contains("needs an update"))
        assertTrue(streaming().onGlassesState(GlassesStreamState.FAILED, 2_000, "UNEXPECTED_ERROR").message!!.startsWith("Glasses camera stopped working."))
    }

    @Test fun disconnectAfterStreamingSaysDisconnected() {
        val decision = streaming().onGlassesState(GlassesStreamState.DISCONNECTED, 2_000)
        assertTrue(decision.message!!.startsWith("Glasses disconnected."))
    }

    @Test fun registrationAndPermissionMessagesDistinguishNeverGrantedFromRevoked() {
        val never = preferring().also { it.onCameraStart(GlassesReadiness.READY, false, 0) }
            .onGlassesState(GlassesStreamState.NOT_REGISTERED, 100)
        assertTrue(never.message!!.contains("is not registered"))
        val revoked = streaming().onGlassesState(GlassesStreamState.NO_CAMERA_PERMISSION, 2_000)
        assertTrue(revoked.message!!.contains("was turned off"))
    }

    @Test fun stalledStateFromTheSourceFallsBackWithSpeech() {
        val stalled = streaming().onGlassesState(GlassesStreamState.STALLED, 6_000)
        assertEquals(CameraSourceKind.PHONE, stalled.active)
        assertTrue(stalled.message!!.startsWith("Glasses camera stopped sending images."))
    }

    @Test fun watchdogFallsBackWhenNoPacketArrivesWithinTheBackstopWindowOnly() {
        val policy = streaming() // last frame at 1_000, backstop 4_000 in this fixture
        assertNull(policy.onTick(4_999).message)
        assertEquals(CameraSourceKind.GLASSES, policy.active)
        val stalled = policy.onTick(5_000)
        assertEquals(CameraSourceKind.PHONE, stalled.active)
        assertTrue(stalled.message!!.startsWith("Glasses camera stopped responding."))
    }

    @Test fun defaultBackstopToleratesSlowInference() {
        val policy = CameraSourcePolicy().also { it.setPreference(true); it.onCameraStart(GlassesReadiness.READY, false, 0); it.onFrame(1_000) }
        assertEquals(CameraSourceKind.GLASSES, policy.onTick(15_000).active)
        assertEquals(CameraSourceKind.PHONE, policy.onTick(21_000).active)
    }

    @Test fun glassesThatNeverDeliverAFrameTimeOut() {
        val policy = preferring().also { it.onCameraStart(GlassesReadiness.READY, false, 0) }
        assertEquals(CameraSourceKind.GLASSES, policy.onTick(14_999).active)
        val timedOut = policy.onTick(15_000)
        assertEquals(CameraSourceKind.PHONE, timedOut.active)
        assertTrue(timedOut.message!!.startsWith("Glasses camera did not start."))
    }

    @Test fun afterFallbackLateGlassesEventsAreIgnoredAndNoAutomaticRetryHappens() {
        val policy = streaming()
        policy.onGlassesState(GlassesStreamState.DISCONNECTED, 2_000)
        val late = policy.onFrame(2_100)
        assertEquals(CameraSourceKind.PHONE, late.active)
        assertNull(late.message)
        assertNull(policy.onTick(60_000).message)
        assertTrue("Preference is kept so the person can retry", policy.preferGlasses)
        val retry = policy.onCameraStart(GlassesReadiness.READY, false, 61_000)
        assertEquals(CameraSourceKind.GLASSES, retry.active)
    }

    @Test fun choosingThePhoneClearsThePreferenceAndSwitches() {
        val policy = streaming()
        val decision = policy.usePhone()
        assertEquals(CameraSourceKind.PHONE, decision.active)
        assertTrue(decision.switched)
        assertNotNull(decision.message)
        assertFalse(policy.preferGlasses)
        assertEquals(CameraSourceKind.PHONE, policy.onCameraStart(GlassesReadiness.READY, false, 0).active)
    }

    @Test fun stoppingTheCameraResetsToPhone() {
        val policy = streaming()
        policy.onCameraStop()
        assertEquals(CameraSourceKind.PHONE, policy.active)
        assertNull(policy.onTick(100_000).message)
    }
}
