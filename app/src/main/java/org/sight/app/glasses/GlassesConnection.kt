package org.sight.app.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionError
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.WearablesError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Registration and permission state for the optional glasses camera. Only constructed when
 * [GlassesSupport.osSupported]. All user-facing outcomes are reported through [announce]
 * so they are spoken, never only shown.
 */
@RequiresApi(31)
class GlassesConnection(context: Context, private val scope: CoroutineScope, private val announce: (String) -> Unit) {
    private val appContext = context.applicationContext
    var registration by mutableStateOf("Not checked"); private set
    var registered by mutableStateOf(false); private set
    var deviceCount by mutableStateOf(0); private set
    var cameraPermission by mutableStateOf("Not checked"); private set
    var initializationError by mutableStateOf<String?>(null); private set
    private var watchers: List<Job> = emptyList()
    private var connectPending = false
    /** Set by the Activity: launches Wearables.RequestPermissionContract for Permission.CAMERA. */
    var requestCameraPermission: (() -> Unit)? = null

    fun initialize(): Boolean {
        if (watchers.isNotEmpty()) return initializationError == null
        val result = Wearables.initialize(appContext)
        if (result.isFailure && result.errorOrNull() != WearablesError.ALREADY_INITIALIZED) {
            initializationError = result.errorOrNull()?.description ?: "Meta glasses support could not start."
            return false
        }
        initializationError = null
        watchers = listOf(
            scope.launch { Wearables.registrationState.collect { onRegistration(it) } },
            scope.launch { Wearables.devices.collect { deviceCount = it.size } },
            scope.launch { Wearables.registrationErrorStream.collect { announce("Meta AI registration failed: ${it.description}") ; connectPending = false } },
        )
        return true
    }

    private fun onRegistration(state: RegistrationState) {
        val was = registered
        registered = state == RegistrationState.REGISTERED
        registration = when (state) {
            RegistrationState.REGISTERED -> "Registered with Meta AI"
            RegistrationState.REGISTERING -> "Registering in Meta AI"
            RegistrationState.UNREGISTERING -> "Removing registration"
            RegistrationState.AVAILABLE -> "Not registered"
            RegistrationState.UNAVAILABLE -> "Meta AI app unavailable"
        }
        if (registered && !was) {
            announce("SIGHT is registered with Meta AI.")
            if (connectPending) requestCameraPermission?.invoke()
        }
        if (!registered && was) announce("SIGHT is no longer registered with Meta AI.")
        if (state == RegistrationState.UNAVAILABLE && connectPending) {
            connectPending = false
            announce("The Meta AI app is not available on this phone. Install it and pair your glasses first.")
        }
    }

    /** One tap: register through Meta AI if needed, then request glasses camera permission. */
    fun connect(activity: Activity) {
        if (!initialize()) { announce(initializationError!!); return }
        connectPending = true
        if (registered) requestCameraPermission?.invoke()
        else { announce("Opening Meta AI to register SIGHT. Approve the request, then return to SIGHT."); Wearables.startRegistration(activity) }
    }

    fun disconnect(activity: Activity) {
        if (!initialize()) { announce(initializationError!!); return }
        connectPending = false
        announce("Opening Meta AI to remove SIGHT's glasses registration.")
        Wearables.startUnregistration(activity)
    }

    /** Result of Wearables.RequestPermissionContract. Denial is never treated as success. */
    fun onCameraPermissionResult(granted: Boolean, detail: String?) {
        connectPending = false
        cameraPermission = if (granted) "Granted" else "Not granted"
        announce(if (granted) "Glasses camera permission granted. Start the camera to use your glasses."
            else "Glasses camera permission was not granted${detail?.let { ": $it" } ?: ""}. SIGHT will use the phone camera.")
    }

    suspend fun refreshCameraPermission() {
        if (!initialize()) return
        val result = Wearables.checkPermissionStatus(Permission.CAMERA)
        cameraPermission = when {
            result.isFailure -> when (result.errorOrNull()) {
                PermissionError.NO_DEVICE, PermissionError.NO_DEVICE_WITH_CONNECTION -> "No glasses connected"
                else -> result.errorOrNull()?.description ?: "Unknown"
            }
            result.getOrNull() == PermissionStatus.Granted -> "Granted"
            else -> "Not granted"
        }
    }

    /** Registration callbacks started by the Meta AI app. Returns true when DAT handled the intent. */
    fun handleIntent(intent: Intent?, activity: Activity): Boolean {
        if (intent == null || !initialize()) return false
        val handled = Wearables.handleIntent(intent) { request -> request.continueRegistration(activity) }
        return handled.getOrNull() == true
    }
}
