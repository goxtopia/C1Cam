package com.zhuo.c1cam.processing

import android.util.Log

/**
 * Thin JNI bridge to `liblyra_qnn.so` (16 KB page-aligned C++17 wrapper over Qualcomm QNN
 * `libQnnHtp.so` + `libQnnSystem.so`) for executing offline-compiled QAIRT 2.53 Lossless FP16
 * Lyra v4 Dual-Stream Hexagon HTP context binaries on a shared HTP device/backend session.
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
    external fun nativeCreateDual(
        htpSoPath: String,
        systemSoPath: String,
        globalBinaryPath: String,
        tileBinaryPath: String
    ): Long

    @JvmStatic
    external fun nativeSetBurst(handle: Long, enable: Boolean)

    @JvmStatic
    external fun nativeRunGlobal(
        handle: Long,
        globalInChw: FloatArray,
        outCtxChw: FloatArray,
        outCond: FloatArray
    ): Boolean

    @JvmStatic
    external fun nativeRunTileDual(
        handle: Long,
        tileInChw: FloatArray,
        ctxCropChw: FloatArray,
        globalCond: FloatArray,
        outputRgbChw: FloatArray
    ): Boolean

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}
