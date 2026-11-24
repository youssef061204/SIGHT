package org.sight.app.glasses

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.sight.app.AsyncTextReader
import org.sight.app.BuildConfig
import org.sight.app.MediaPipeDetector
import org.sight.app.StageTiming
import org.sight.app.VisualSource
import org.sight.core.*
import org.sight.meta.MetaDatCameraAdapter
import org.sight.meta.MetaFrameCalibration
import org.sight.meta.MetaSourceState
import org.sight.perception.DetectorProfile
import org.sight.perception.FramePixels
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Meta DAT camera frames -> the same shared MediaPipe detector, OCR reader and SightEngine path
 * as [org.sight.app.PhoneCameraSource]. Frame times are handset receipt times; the glasses capture
 * clock is not synchronized. Physical frame geometry uses a provisional, unvalidated calibration.
 */
@RequiresApi(31)
class GlassesCameraSource(
    context: Context,
    private val goal: () -> GoalType,
    private val thermal: () -> ThermalLevel,
    private val onObservation: (FrameObservation, StageTiming) -> Unit,
    private val onTiming: (StageTiming) -> Unit,
    private val onPacket: () -> Unit,
    private val onState: (GlassesStreamState, String?) -> Unit,
    private val onFailure: (String) -> Unit,
    private val requestedProfile: () -> DetectorProfile = { DetectorProfile.FAST },
    private val textReader: AsyncTextReader? = null,
    private val constrained: () -> Boolean = { false },
    private val perceptionSuspended: () -> Boolean = { false },
    private val simulated: Boolean = BuildConfig.DEBUG && GlassesSupport.simulatedForTest,
    firstFrameTimeoutMs: Long = 15_000,
) : VisualSource {
    override val sourceId = "${if (simulated) "meta-dat-mock" else "meta-dat-glasses"}/${sessions.incrementAndGet()}"
    val calibration: MetaFrameCalibration = if (simulated) MetaFrameCalibration.mockFixture()
        else MetaFrameCalibration(false, BuildConfig.META_GLASSES_ROTATION, BuildConfig.META_GLASSES_MIRRORED, BuildConfig.META_GLASSES_CALIBRATION)
    /** Only the generated MDK fixture has a verified geometry; no physical chart test has been recorded. */
    val calibrated: Boolean get() = simulated
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val adapter = MetaDatCameraAdapter(appContext, scope, simulated, firstFrameTimeoutMs)
    private val executor = Executors.newSingleThreadExecutor()
    private val worker = executor.asCoroutineDispatcher()
    private val active = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val packets = AtomicLong()
    private var detector: MediaPipeDetector? = null
    private val scheduler = AdaptiveScheduler()
    private var nextId = 0L
    private var analyzed = 0L
    private var skipped = 0L
    private var lastTimestamp = -1L
    private var geometryKey = ""
    private var geometryEpoch = 0L
    @Volatile private var requested = false

    fun start() {
        if (closed.get() || !active.compareAndSet(false, true)) return
        scope.launch {
            Log.i(TAG, "$sourceId: requesting DAT session (simulated=$simulated)")
            launch {
                adapter.status.collect { status ->
                    Log.i(TAG, "$sourceId: ${status.state} ${status.errorCode ?: ""} ${status.detail ?: ""}")
                    // The adapter starts STOPPED; only states after the request describe this session.
                    if (status.state != MetaSourceState.STOPPED || requested) map(status)?.let { if (active.get()) onState(it, status.errorCode) }
                }
            }
            try { adapter.start() } catch (error: Exception) {
                Log.w(TAG, "$sourceId: DAT start failed", error)
                if (active.get()) onState(GlassesStreamState.FAILED, null)
                return@launch
            }
            requested = true
            Log.i(TAG, "$sourceId: DAT start returned ${adapter.status.value.state}")
            adapter.status.value.let { status -> map(status)?.let { if (active.get()) onState(it, status.errorCode) } }
            withContext(worker) { loop() }
        }
    }

    private fun map(status: org.sight.meta.MetaSourceStatus): GlassesStreamState? =
        // Powering off or leaving range ends the session from the device side: that is a disconnect.
        if (status.state == MetaSourceState.FAILED && status.errorCode in DEVICE_ENDED) GlassesStreamState.DISCONNECTED
        else map(status.state)

    private fun map(state: MetaSourceState): GlassesStreamState? = when (state) {
        MetaSourceState.STARTING, MetaSourceState.WAITING_FOR_FRAMES -> GlassesStreamState.CONNECTING
        MetaSourceState.RAW_FRAMES_AVAILABLE -> GlassesStreamState.STREAMING
        MetaSourceState.PAUSED -> GlassesStreamState.PAUSED
        MetaSourceState.DEVICE_UNAVAILABLE -> GlassesStreamState.NO_DEVICE
        MetaSourceState.DISCONNECTED, MetaSourceState.STOPPED -> GlassesStreamState.DISCONNECTED
        MetaSourceState.REGISTRATION_REQUIRED -> GlassesStreamState.NOT_REGISTERED
        MetaSourceState.CAMERA_PERMISSION_REQUIRED -> GlassesStreamState.NO_CAMERA_PERMISSION
        MetaSourceState.FAILED -> GlassesStreamState.FAILED
    }

    private suspend fun loop() {
        var waitingSinceMs: Long? = null
        var stallReported = false
        while (active.get() && kotlin.coroutines.coroutineContext.isActive) {
            val packet = adapter.takeLatest()
            if (packet == null) {
                // Only time spent waiting counts: slow inference or model loading is not a stall.
                val now = SystemClock.elapsedRealtime()
                val since = waitingSinceMs ?: now.also { waitingSinceMs = it }
                if (packets.get() > 0 && !stallReported && now - since >= STALL_AFTER_MS) {
                    stallReported = true
                    Log.w(TAG, "$sourceId: no frame for ${now - since} ms while waiting")
                    withContext(Dispatchers.Main.immediate) { if (active.get()) onState(GlassesStreamState.STALLED, null) }
                }
                delay(15); continue
            }
            waitingSinceMs = null
            packets.incrementAndGet()
            withContext(Dispatchers.Main.immediate) { if (active.get()) onPacket() }
            if (perceptionSuspended()) { skipped++; continue }
            try { process(packet) }
            catch (_: OutOfMemoryError) { fail("Memory is low. Glasses visual assistance is paused.") }
            catch (error: LinkageError) { fail("Local inference is unavailable on this architecture: ${error.javaClass.simpleName}.") }
            catch (error: Exception) { fail("Glasses frame processing failed: ${error.javaClass.simpleName}.") }
        }
    }

    private suspend fun process(packet: org.sight.meta.MetaVideoPacket) {
        calibration.requireCompatible(packet)
        val receivedAt = packet.receivedElapsedNs / 1_000_000
        val actualThermal = thermal()
        val limited = constrained()
        val scheduleThermal = if (limited && actualThermal == ThermalLevel.NORMAL) ThermalLevel.WARM else actualThermal
        val plan = scheduler.plan(SystemClock.elapsedRealtime(), goal(), scheduleThermal)
        val runOcr = plan.runOcr && textReader?.inFlight == false
        if (!plan.runDetection && !runOcr) { skipped++; return }
        val geometry = "${packet.width}x${packet.height}:${calibration.rotationDegrees}:${calibration.mirrored}:${packet.streamGeneration}"
        if (geometryKey != geometry) { geometryKey = geometry; geometryEpoch++ }
        val profile = if (limited || actualThermal >= ThermalLevel.HOT) DetectorProfile.FAST else requestedProfile()
        var initialized = 0L
        if (plan.runDetection && detector?.profile != profile) {
            val began = SystemClock.elapsedRealtime()
            detector?.close(); detector = null
            detector = MediaPipeDetector(appContext, profile)
            initialized = SystemClock.elapsedRealtime() - began
        }
        val conversionStart = SystemClock.elapsedRealtime()
        val frame = FramePixels.i420(packet.bytes, packet.width, packet.height, calibration.rotationDegrees, calibration.mirrored)
        try {
            val quality = if (goal() == GoalType.READ) FramePixels.quality(frame) else null
            val conversionEnd = SystemClock.elapsedRealtime()
            val inferenceAt = maxOf(receivedAt, lastTimestamp + 1)
            lastTimestamp = inferenceAt
            val detections = if (plan.runDetection) detector!!.detect(frame, inferenceAt) else emptyList()
            val detectionEnd = SystemClock.elapsedRealtime()
            if (plan.runDetection) analyzed++
            val modelId = detector?.modelId ?: profile.modelId
            val evidence = Evidence(++nextId, receivedAt, sourceId, TimeBasis.RECEIPT, modelId, geometryEpoch)
            val sample = StageTiming(evidence.frameId, receivedAt, packet.presentationTimeUs * 1_000, conversionEnd - conversionStart,
                if (plan.runDetection) detectionEnd - conversionEnd else 0, 0, detectionEnd - receivedAt, analyzed, skipped,
                "glasses receipt (glasses capture clock not synchronized)", modelId, initialized, detectionEnd, null,
                packets.get(), packets.get(), frame.width, frame.height, calibration.rotationDegrees, geometryEpoch, quality)
            withContext(Dispatchers.Main.immediate) {
                if (active.get() && packet.streamGeneration == adapter.generation) {
                    if (plan.runDetection) onObservation(FrameObservation(evidence, detections), sample) else onTiming(sample)
                }
            }
            if (runOcr && quality != null && quality.usableForText) textReader?.submit(frame, evidence.copy(modelId = "mlkit-latin-16.0.1"))
        } finally { frame.recycle() }
    }

    private suspend fun fail(message: String) {
        if (active.getAndSet(false)) withContext(Dispatchers.Main.immediate + NonCancellable) { if (!closed.get()) onFailure(message) }
    }

    override fun stop() {
        if (!closed.compareAndSet(false, true)) return
        active.set(false)
        // Stop the SDK session on Main, then release the detector on its own thread.
        // A fresh scope: nothing else can cancel this cleanup.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try { adapter.stop() } finally {
                scope.cancel()
                executor.execute { detector?.close(); detector = null }
                executor.shutdown()
            }
        }
    }

    private companion object { const val TAG = "SightGlasses"; const val STALL_AFTER_MS = 4_000L; val DEVICE_ENDED = setOf("SESSION_ENDED_BY_DEVICE", "DEVICE_DISCONNECTED"); val sessions = AtomicLong() }
}
