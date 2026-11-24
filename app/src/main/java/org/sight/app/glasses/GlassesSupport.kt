package org.sight.app.glasses

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * The only gate between the API 26+ app and Meta DAT classes. Callers must check [osSupported]
 * before constructing [GlassesConnection] or [GlassesCameraSource], so DAT is never loaded on
 * Android 11 or older (the manifest overrides the libraries' higher minSdk).
 */
object GlassesSupport {
    const val MIN_API = 31
    val osSupported: Boolean get() = Build.VERSION.SDK_INT >= MIN_API

    fun bluetoothGranted(context: Context): Boolean = osSupported &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun readiness(context: Context): GlassesReadiness = when {
        !osSupported -> GlassesReadiness.UNSUPPORTED_OS
        !bluetoothGranted(context) -> GlassesReadiness.BLUETOOTH_PERMISSION_REQUIRED
        else -> GlassesReadiness.READY
    }

    /** Debug instrumentation only: marks frames as Mock Device Kit output. Ignored in release builds. */
    @Volatile internal var simulatedForTest = false
}
