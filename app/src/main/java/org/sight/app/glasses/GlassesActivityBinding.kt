package org.sight.app.glasses

import android.Manifest
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import org.sight.app.BuildConfig

/**
 * Activity-owned glasses controls: Android Bluetooth permission, Meta AI registration, and the DAT
 * camera permission through Wearables.RequestPermissionContract. Must be constructed in onCreate.
 */
@RequiresApi(31)
class GlassesActivityBinding(private val activity: ComponentActivity, private val announce: (String) -> Unit) {
    val connection = GlassesConnection(activity, activity.lifecycleScope, announce)

    private val bluetooth = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { announce("Nearby devices permission granted."); connection.connect(activity) }
        else announce("Nearby devices permission was declined. Glasses cannot connect, so SIGHT will use the phone camera.")
    }
    private val cameraPermission = activity.registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        connection.onCameraPermissionResult(result.getOrNull() == PermissionStatus.Granted, result.errorOrNull()?.description)
    }

    init { connection.requestCameraPermission = { cameraPermission.launch(Permission.CAMERA) } }

    /** Bluetooth permission, then registration in Meta AI if needed, then glasses camera permission. */
    fun connect() {
        if (!GlassesSupport.bluetoothGranted(activity)) {
            announce("SIGHT needs the nearby devices permission to reach your glasses.")
            bluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else connection.connect(activity)
    }

    fun disconnect() {
        if (!GlassesSupport.bluetoothGranted(activity)) { announce("SIGHT has no glasses connection to remove."); return }
        connection.disconnect(activity)
    }

    suspend fun refresh() {
        if (GlassesSupport.bluetoothGranted(activity) && connection.initialize()) connection.refreshCameraPermission()
    }

    /** Only intents that carry a DAT registration callback initialize the SDK. */
    fun handleIntent(intent: Intent?): Boolean {
        val isCallback = intent != null && (intent.hasExtra("com.meta.wearable.dat.extra.MWA_INITIATED_DAT_ACTION") ||
            intent.data?.toString()?.startsWith(BuildConfig.META_CALLBACK_URI) == true)
        return isCallback && connection.handleIntent(intent, activity)
    }
}
