package org.sight.app.glasses

enum class CameraSourceKind { PHONE, GLASSES }

/** Synchronous preconditions checked before a glasses session is requested. */
enum class GlassesReadiness { UNSUPPORTED_OS, BLUETOOTH_PERMISSION_REQUIRED, READY }

/** App-level view of the DAT stream; mapped from the adapter's MetaSourceState. */
enum class GlassesStreamState { CONNECTING, STREAMING, STALLED, PAUSED, NO_DEVICE, DISCONNECTED, NOT_REGISTERED, NO_CAMERA_PERMISSION, FAILED }

/** [message] must be spoken: the person using SIGHT may not be able to see the screen. */
data class SourceDecision(val active: CameraSourceKind, val switched: Boolean, val message: String?)

/**
 * Decides which camera feeds the shared detector and SightEngine. Glasses are used only when the
 * person asked for them and they actually deliver frames; every other outcome falls back to the
 * phone camera with a spoken reason. There is no hidden retry loop: after a fallback the person
 * asks again ("use glasses") to retry.
 */
class CameraSourcePolicy(
    /** Backstop only: the source reports STALLED after 4 s of waiting for frames. */
    private val stallAfterMs: Long = 20_000,
    private val connectTimeoutMs: Long = 15_000,
) {
    init { require(stallAfterMs > 0 && connectTimeoutMs > 0) }

    var active = CameraSourceKind.PHONE; private set
    var preferGlasses = false; private set
    private var streamed = false
    private var connectingSinceMs: Long? = null
    private var lastFrameAtMs: Long? = null

    fun setPreference(prefer: Boolean) { preferGlasses = prefer }

    /** Called whenever the camera starts, or when the person switches source while it runs. */
    fun onCameraStart(readiness: GlassesReadiness, calibrated: Boolean, nowMs: Long): SourceDecision {
        reset()
        if (!preferGlasses) return keep(CameraSourceKind.PHONE, null)
        val reason = when (readiness) {
            GlassesReadiness.UNSUPPORTED_OS -> "Glasses need Android 12 or newer."
            GlassesReadiness.BLUETOOTH_PERMISSION_REQUIRED -> "Nearby devices permission is needed. Open Settings, then Connect glasses."
            GlassesReadiness.READY -> null
        }
        if (reason != null) return keep(CameraSourceKind.PHONE, "$reason Using phone camera.")
        connectingSinceMs = nowMs
        this.calibrated = calibrated
        return keep(CameraSourceKind.GLASSES, "Connecting to glasses camera.")
    }

    private var calibrated = false

    /** [errorCode] is the DAT error name, when one was reported, used to give a specific spoken reason. */
    fun onGlassesState(state: GlassesStreamState, nowMs: Long, errorCode: String? = null): SourceDecision {
        if (active != CameraSourceKind.GLASSES) return keep(active, null)
        return when (state) {
            GlassesStreamState.CONNECTING -> keep(CameraSourceKind.GLASSES, null)
            GlassesStreamState.STREAMING -> onFrame(nowMs)
            GlassesStreamState.STALLED -> fallback("Glasses camera stopped sending images.")
            GlassesStreamState.PAUSED -> fallback("Glasses camera paused, for example because the glasses were taken off or folded.")
            GlassesStreamState.NO_DEVICE -> fallback("No glasses are connected.")
            GlassesStreamState.DISCONNECTED -> fallback("Glasses disconnected.")
            GlassesStreamState.NOT_REGISTERED -> fallback(if (streamed) "SIGHT is no longer registered with Meta AI."
                else "SIGHT is not registered with Meta AI. Open Settings, then Connect glasses.")
            GlassesStreamState.NO_CAMERA_PERMISSION -> fallback(if (streamed) "Glasses camera permission was turned off."
                else "Glasses camera permission is needed. Open Settings, then Connect glasses.")
            GlassesStreamState.FAILED -> fallback(failureReason(errorCode))
        }
    }

    /** Every delivered glasses packet, whether or not the scheduler runs inference on it. */
    fun onFrame(nowMs: Long): SourceDecision {
        if (active != CameraSourceKind.GLASSES) return keep(active, null)
        lastFrameAtMs = nowMs
        if (streamed) return keep(CameraSourceKind.GLASSES, null)
        streamed = true; connectingSinceMs = null
        return keep(CameraSourceKind.GLASSES, "Glasses camera connected. Descriptions now use the glasses view." +
            if (calibrated) "" else " Left and right for the glasses view are not yet calibrated.")
    }

    fun onTick(nowMs: Long): SourceDecision {
        if (active != CameraSourceKind.GLASSES) return keep(active, null)
        connectingSinceMs?.let { if (nowMs - it >= connectTimeoutMs) return fallback("Glasses camera did not start.") }
        lastFrameAtMs?.let { if (nowMs - it >= stallAfterMs) return fallback("Glasses camera stopped responding.") }
        return keep(CameraSourceKind.GLASSES, null)
    }

    /** The person explicitly chose the phone camera. */
    fun usePhone(): SourceDecision {
        preferGlasses = false
        val was = active
        reset()
        return SourceDecision(CameraSourceKind.PHONE, was != CameraSourceKind.PHONE, "Using phone camera.")
    }

    fun onCameraStop() = reset()

    private fun failureReason(code: String?) = when (code) {
        "THERMAL_CRITICAL", "THERMAL_EMERGENCY" -> "The glasses are too hot and stopped the camera."
        "BATTERY_CRITICAL", "PEAK_POWER_SHUTDOWN" -> "The glasses battery is too low for the camera."
        "DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED", "INSUFFICIENT_SDK_VERSION" -> "The glasses software needs an update in the Meta AI app."
        else -> "Glasses camera stopped working."
    }

    private fun reset() { active = CameraSourceKind.PHONE; streamed = false; connectingSinceMs = null; lastFrameAtMs = null }

    private fun keep(kind: CameraSourceKind, message: String?): SourceDecision {
        val switched = kind != active
        active = kind
        return SourceDecision(kind, switched, message)
    }

    private fun fallback(reason: String): SourceDecision {
        reset()
        return SourceDecision(CameraSourceKind.PHONE, true, "$reason Switched to phone camera. Say use glasses to try again.")
    }
}
