package com.zhuo.c1cam.processing

import android.util.Log

/**
 * Thin JNI bridge to `liblyra_qnn.so` (16 KB page-aligned C++17 wrapper over Qualcomm QNN
 * `libQnnHtp.so` + `libQnnSystem.so`) for executing offline-compiled QAIRT 2.53 W8A16
 * Hexagon HTP context binaries directly on the NPU with zero ONNX Runtime overhead.
 */
internal object LyraQnnNative {

    private const val TAG = "LyraQnnNative"

    @Volatile
    private var libraryLoaded: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    fun ensureLoaded(): Boolean {
        if (loadAttempted) return libraryLoaded
        synchronized(this) {
            if (loadAttempted) return libraryLoaded
            loadAttempted = true
            libraryLoaded = try {
                System.loadLibrary("lyra_qnn")
                true
            } catch (error: Throwable) {
                Log.w(TAG, "Could not load liblyra_qnn.so: ${error.message}")
                false
            }
            return libraryLoaded
        }
    }

    @JvmStatic
    external fun nativeCreate(
        htpSoPath: String,
        systemSoPath: String,
        contextBinaryPath: String
    ): Long

    @JvmStatic
    external fun nativeSetBurst(handle: Long, enable: Boolean)

    @JvmStatic
    external fun nativeRunTile(
        handle: Long,
        inputChw: FloatArray,
        outputChw: FloatArray
    ): Boolean

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}
