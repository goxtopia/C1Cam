package com.zhuo.c1cam.processing

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.camera.core.ImageProxy
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections

/**
 * On-device ONNX Runtime inference engine for ConvNeXt-Lyra v2 4-in-1 linear RAW binning.
 *
 * Uses a static `[1, 4, 384, 384]` ONNX graph with a 3-tier execution provider chain:
 * 1. **Qualcomm Hexagon HTP NPU (QNN EP, FP16 + persistent context cache)**
 * 2. **XNNPACK SIMD CPU EP**
 * 3. **Pure ORT CPU EP**
 *
 * Any runtime error or non-finite output on QNN HTP automatically degrades to XNNPACK/CPU
 * without losing the RAW binning shot.
 */
internal class LyraRawBinningEngine(private val context: Context) {

    enum class Backend(val shortLabel: String, val pathTag: String) {
        QNN_HTP_NPU("NPU", "npu"),
        CPU_XNNPACK("XNNPACK", "xnnpack"),
        CPU("CPU", "cpu"),
        FLOOR_ONLY("Floor", "floor")
    }

    data class RawDevelopmentResult(
        val bitmap: Bitmap,
        val packedWidth: Int,
        val packedHeight: Int,
        val tileCount: Int,
        val backend: Backend,
        val unpackMs: Long,
        val inferenceMs: Long,
        val developMs: Long
    )

    private data class LoadedSession(
        val session: OrtSession,
        val backend: Backend
    )

    private val sessionLock = Any()
    @Volatile
    private var loadedSession: LoadedSession? = null
    @Volatile
    private var qnnDisabledForProcess = false

    /**
     * Pre-initializes (and compiles/caches the QNN HTP context on first run) on a background
     * worker thread so the first shutter press has minimal latency.
     */
    fun warmUp() {
        runCatching {
            getOrCreateSession()
        }.onFailure { error ->
            Log.w(TAG, "Lyra warm-up failed (will retry on capture): ${error.message}", error)
        }
    }

    fun unpackAndDevelop(
        captureId: Long,
        rawImage: ImageProxy,
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult,
        strength: LyraBinningStrength,
        closeRawAfterUnpack: () -> Unit = {}
    ): RawDevelopmentResult {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val cfaCode = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val cfa = RawBayerBinningMath.BayerCfaPattern.fromCamera2Code(cfaCode)
            ?: error("Unsupported non-Bayer CFA pattern: $cfaCode")
        require(rawImage.planes.isNotEmpty()) { "RAW_SENSOR image has no planes" }

        val blackLevelCfa = extractBlackLevelCfa(characteristics, captureResult)
        val whiteLevel = extractWhiteLevel(characteristics, captureResult)
        val zoomRatio = extractIspZoomRatio(characteristics, captureResult)

        val fullW2 = rawImage.width / 2
        val fullH2 = rawImage.height / 2
        val cropWindow = RawBayerBinningMath.computeZoomCropWindow(fullW2, fullH2, zoomRatio)

        val plane = rawImage.planes[0]
        val packed = try {
            RawBayerBinningMath.packBayer16ToCanonicalRggb(
                rawBuffer = plane.buffer,
                imageWidth = rawImage.width,
                imageHeight = rawImage.height,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                cfa = cfa,
                blackLevelCfa = blackLevelCfa,
                whiteLevel = whiteLevel,
                crop = cropWindow
            )
        } finally {
            closeRawAfterUnpack()
        }
        val tUnpacked = SystemClock.elapsedRealtimeNanos()

        val wbGains = extractWbGains(captureResult)
        val ccm = extractCameraWbToLinearSrgbMatrix(characteristics, captureResult, wbGains)
        val postRawGain = extractPostRawGain(captureResult)

        val floorRgb = RawBayerBinningMath.computeFloorRgbChw(packed)
        val tileCount: Int
        val backendUsed: Backend
        val linearRgb: FloatArray = if (strength.blendWeight <= 0f) {
            tileCount = 0
            backendUsed = Backend.FLOOR_ONLY
            floorRgb
        } else {
            val (predRgb, count, backend) = runTiledInferenceWithFallback(packed)
            tileCount = count
            backendUsed = backend
            RawBayerBinningMath.blendResidualWithFloor(floorRgb, predRgb, strength.blendWeight)
        }
        val tInferred = SystemClock.elapsedRealtimeNanos()

        val pixels = RawBayerBinningMath.developLinearRgbChwToArgbPixels(
            rgbChw = linearRgb,
            width = packed.width,
            height = packed.height,
            wbGains = wbGains,
            ccm = ccm,
            postRawGain = postRawGain
        )
        val bitmap = Bitmap.createBitmap(packed.width, packed.height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, packed.width, 0, 0, packed.width, packed.height)
        val tDeveloped = SystemClock.elapsedRealtimeNanos()

        val unpackMs = (tUnpacked - t0) / 1_000_000L
        val inferenceMs = (tInferred - tUnpacked) / 1_000_000L
        val developMs = (tDeveloped - tInferred) / 1_000_000L
        Log.i(
            TAG,
            "capture=$captureId backend=${backendUsed.shortLabel} cfa=$cfa " +
                "packed=${packed.width}x${packed.height} zoom=${"%.2f".format(zoomRatio)} " +
                "strength=${strength.storageValue} tiles=$tileCount " +
                "unpackMs=$unpackMs inferMs=$inferenceMs developMs=$developMs " +
                "wb=[${"%.2f".format(wbGains[0])},${"%.2f".format(wbGains[1])},${"%.2f".format(wbGains[2])}] " +
                "postRawGain=${"%.2f".format(postRawGain)}"
        )

        return RawDevelopmentResult(
            bitmap = bitmap,
            packedWidth = packed.width,
            packedHeight = packed.height,
            tileCount = tileCount,
            backend = backendUsed,
            unpackMs = unpackMs,
            inferenceMs = inferenceMs,
            developMs = developMs
        )
    }

    private data class TiledInferenceOutput(
        val rgbChw: FloatArray,
        val tileCount: Int,
        val backend: Backend
    )

    private fun runTiledInferenceWithFallback(
        packed: RawBayerBinningMath.PackedRggbFrame
    ): TiledInferenceOutput {
        val loaded = getOrCreateSession()
        return try {
            runTiledInferenceOnSession(packed, loaded)
        } catch (error: Throwable) {
            if (loaded.backend == Backend.QNN_HTP_NPU) {
                Log.w(TAG, "QNN HTP runtime execution failed; degrading to CPU EP", error)
                invalidateQnnAndDisable()
                val cpuSession = getOrCreateSession()
                runTiledInferenceOnSession(packed, cpuSession)
            } else {
                throw error
            }
        }
    }

    private fun runTiledInferenceOnSession(
        packed: RawBayerBinningMath.PackedRggbFrame,
        loaded: LoadedSession
    ): TiledInferenceOutput {
        val env = OrtEnvironment.getEnvironment()
        val tiles = RawBayerBinningMath.buildTilePlan(
            width = packed.width,
            height = packed.height,
            tileSize = STATIC_TILE_SIZE,
            overlap = RawBayerBinningMath.DEFAULT_TILE_OVERLAP
        )

        if (tiles.size == 1) {
            val tile = tiles[0]
            val paddedIn = RawBayerBinningMath.extractPaddedTileChw(
                packed,
                tile,
                STATIC_TILE_SIZE,
                STATIC_TILE_SIZE
            )
            val paddedOut = runStaticTile(env, loaded.session, paddedIn)
            verifyFiniteOutput(paddedOut)
            val cropped = RawBayerBinningMath.cropTileRgbChw(
                paddedOut,
                STATIC_TILE_SIZE,
                STATIC_TILE_SIZE,
                tile.width,
                tile.height
            )
            return TiledInferenceOutput(cropped, 1, loaded.backend)
        }

        val pixelCount = packed.width * packed.height
        val accumChw = FloatArray(3 * pixelCount)
        val weightMap = FloatArray(pixelCount)

        for ((index, tile) in tiles.withIndex()) {
            val paddedIn = RawBayerBinningMath.extractPaddedTileChw(
                packed,
                tile,
                STATIC_TILE_SIZE,
                STATIC_TILE_SIZE
            )
            val paddedOut = runStaticTile(env, loaded.session, paddedIn)
            if (index == 0) {
                verifyFiniteOutput(paddedOut)
            }
            val croppedOut = RawBayerBinningMath.cropTileRgbChw(
                paddedOut,
                STATIC_TILE_SIZE,
                STATIC_TILE_SIZE,
                tile.width,
                tile.height
            )
            RawBayerBinningMath.accumulateWeightedTile(
                accumChw = accumChw,
                weightMap = weightMap,
                frameWidth = packed.width,
                frameHeight = packed.height,
                tile = tile,
                tileRgbChw = croppedOut,
                overlap = RawBayerBinningMath.DEFAULT_TILE_OVERLAP
            )
        }
        RawBayerBinningMath.normalizeAccumulatedRgbInPlace(accumChw, weightMap, pixelCount)
        return TiledInferenceOutput(accumChw, tiles.size, loaded.backend)
    }

    private fun verifyFiniteOutput(output: FloatArray) {
        val step = (output.size / 64).coerceAtLeast(1)
        var i = 0
        while (i < output.size) {
            if (!output[i].isFinite()) {
                error("Non-finite model output at index $i (${output[i]})")
            }
            i += step
        }
    }

    private fun runStaticTile(
        env: OrtEnvironment,
        session: OrtSession,
        chwInput384: FloatArray
    ): FloatArray {
        val shape = longArrayOf(1L, 4L, STATIC_TILE_SIZE.toLong(), STATIC_TILE_SIZE.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(chwInput384), shape).use { inputTensor ->
            session.run(Collections.singletonMap(INPUT_NAME, inputTensor)).use { results ->
                val outTensor = (results.get(OUTPUT_NAME).orElse(null) ?: results[0]) as OnnxTensor
                val fb = outTensor.floatBuffer
                val output = FloatArray(fb.remaining())
                fb.get(output)
                return output
            }
        }
    }

    private fun getOrCreateSession(): LoadedSession {
        loadedSession?.let { return it }
        synchronized(sessionLock) {
            loadedSession?.let { return it }
            val modelFile = ensureModelExtracted()
            val env = OrtEnvironment.getEnvironment()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

            // Tier 1: Qualcomm Hexagon HTP NPU (QNN EP FP16)
            if (!qnnDisabledForProcess) {
                tryCreateQnnHtpSession(env, modelFile)?.let { qnnLoaded ->
                    loadedSession = qnnLoaded
                    return qnnLoaded
                }
            }

            // Tier 2: XNNPACK SIMD CPU EP
            tryCreateXnnpackSession(env, modelFile, threads)?.let { xnnLoaded ->
                loadedSession = xnnLoaded
                return xnnLoaded
            }

            // Tier 3: Pure ORT CPU EP (guaranteed fallback)
            val cpuLoaded = createPureCpuSession(env, modelFile, threads)
            loadedSession = cpuLoaded
            return cpuLoaded
        }
    }

    private fun tryCreateQnnHtpSession(env: OrtEnvironment, modelFile: File): LoadedSession? {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val htpSo = File(nativeLibDir, "libQnnHtp.so")
        if (!htpSo.exists()) {
            Log.i(TAG, "libQnnHtp.so not found in $nativeLibDir; skipping QNN HTP NPU")
            return null
        }
        configureAdspLibraryPath(nativeLibDir)

        val ctxFile = qnnContextCacheFile()
        // Fast path: load pre-compiled HTP context binary wrapper if present
        if (ctxFile.exists() && ctxFile.length() > 1024L) {
            val started = SystemClock.elapsedRealtimeNanos()
            val cached = runCatching {
                val options = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(2)
                    setInterOpNumThreads(1)
                    addQnn(
                        linkedMapOf(
                            "backend_path" to htpSo.absolutePath,
                            "htp_performance_mode" to "burst"
                        )
                    )
                }
                try {
                    env.createSession(ctxFile.absolutePath, options)
                } finally {
                    options.close()
                }
            }
            cached.getOrNull()?.let { session ->
                Log.i(
                    TAG,
                    "Loaded cached QNN HTP NPU context in ${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L} ms"
                )
                return LoadedSession(session, Backend.QNN_HTP_NPU)
            }
            Log.w(TAG, "Cached QNN context invalid; deleting and recompiling", cached.exceptionOrNull())
            ctxFile.delete()
        }

        // Compile ONNX -> QNN HTP FP16 context (cached on disk for future app launches)
        val started = SystemClock.elapsedRealtimeNanos()
        val compiled = runCatching {
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
                addConfigEntry("ep.context_enable", "1")
                addConfigEntry("ep.context_file_path", ctxFile.absolutePath)
                addQnn(
                    linkedMapOf(
                        "backend_path" to htpSo.absolutePath,
                        "htp_performance_mode" to "burst",
                        "enable_htp_fp16_precision" to "1",
                        "htp_graph_finalization_optimization_mode" to "2"
                    )
                )
            }
            try {
                env.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
        }
        return compiled.fold(
            onSuccess = { session ->
                Log.i(
                    TAG,
                    "Compiled QNN HTP NPU (FP16) session in ${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L} ms " +
                        "(cacheBytes=${ctxFile.length()})"
                )
                LoadedSession(session, Backend.QNN_HTP_NPU)
            },
            onFailure = { error ->
                ctxFile.delete()
                Log.w(TAG, "QNN HTP NPU unavailable on this device (${error.message}); falling back to CPU EP")
                null
            }
        )
    }

    private fun tryCreateXnnpackSession(
        env: OrtEnvironment,
        modelFile: File,
        threads: Int
    ): LoadedSession? {
        val started = SystemClock.elapsedRealtimeNanos()
        val created = runCatching {
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }
            try {
                env.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
        }
        return created.fold(
            onSuccess = { session ->
                Log.i(
                    TAG,
                    "Loaded XNNPACK CPU session (threads=$threads) in ${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L} ms"
                )
                LoadedSession(session, Backend.CPU_XNNPACK)
            },
            onFailure = { error ->
                Log.w(TAG, "XNNPACK EP failed (${error.message}); falling back to pure CPU EP")
                null
            }
        )
    }

    private fun createPureCpuSession(
        env: OrtEnvironment,
        modelFile: File,
        threads: Int
    ): LoadedSession {
        val started = SystemClock.elapsedRealtimeNanos()
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        val session = try {
            env.createSession(modelFile.absolutePath, options)
        } finally {
            options.close()
        }
        Log.i(
            TAG,
            "Loaded pure ORT CPU session (threads=$threads) in ${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L} ms"
        )
        return LoadedSession(session, Backend.CPU)
    }

    private fun configureAdspLibraryPath(nativeLibDir: String) {
        runCatching {
            val existing = Os.getenv("ADSP_LIBRARY_PATH").orEmpty()
            val adspPath = buildString {
                append(nativeLibDir)
                append(";/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp")
                if (existing.isNotBlank() && !existing.contains(nativeLibDir)) {
                    append(';')
                    append(existing)
                }
            }
            Os.setenv("ADSP_LIBRARY_PATH", adspPath, true)
            Os.setenv("LD_LIBRARY_PATH", nativeLibDir, false)
        }.onFailure { error ->
            Log.w(TAG, "Could not set ADSP_LIBRARY_PATH: ${error.message}")
        }
    }

    private fun invalidateQnnAndDisable() {
        synchronized(sessionLock) {
            qnnDisabledForProcess = true
            runCatching { loadedSession?.session?.close() }
            loadedSession = null
            runCatching { qnnContextCacheFile().delete() }
        }
    }

    private fun modelsCacheDir(): File =
        File(context.cacheDir, "models").apply { if (!exists()) mkdirs() }

    private fun qnnContextCacheFile(): File =
        File(modelsCacheDir(), QNN_CONTEXT_CACHE_FILENAME)

    private fun ensureModelExtracted(): File {
        val dir = modelsCacheDir()
        val target = File(dir, MODEL_FILENAME)
        if (target.exists() && target.length() == EXPECTED_MODEL_BYTES) {
            return target
        }
        val tmp = File(dir, "$MODEL_FILENAME.tmp")
        context.assets.open(MODEL_ASSET_PATH).use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        // Invalidate stale QNN cache whenever the underlying ONNX asset changes
        qnnContextCacheFile().delete()
        return target
    }

    fun close() {
        synchronized(sessionLock) {
            runCatching { loadedSession?.session?.close() }
            loadedSession = null
        }
    }

    private fun extractBlackLevelCfa(
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult
    ): FloatArray {
        val dynamic = captureResult.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        if (dynamic != null && dynamic.size >= 4) {
            return floatArrayOf(dynamic[0], dynamic[1], dynamic[2], dynamic[3])
        }
        val pattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (pattern != null) {
            return floatArrayOf(
                pattern.getOffsetForIndex(0, 0).toFloat(),
                pattern.getOffsetForIndex(1, 0).toFloat(),
                pattern.getOffsetForIndex(0, 1).toFloat(),
                pattern.getOffsetForIndex(1, 1).toFloat()
            )
        }
        return floatArrayOf(64f, 64f, 64f, 64f)
    }

    private fun extractWhiteLevel(
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult
    ): Float {
        val dynamic = captureResult.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
        if (dynamic != null && dynamic > 0) return dynamic.toFloat()
        val staticLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
        if (staticLevel != null && staticLevel > 0) return staticLevel.toFloat()
        return 1023f
    }

    private fun extractPostRawGain(captureResult: CaptureResult): Float {
        val boostPercent = captureResult.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        return (boostPercent.coerceIn(100, 3200)) / 100f
    }

    private fun extractIspZoomRatio(
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult
    ): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ratio = captureResult.get(CaptureResult.CONTROL_ZOOM_RATIO)
            if (ratio != null && ratio.isFinite() && ratio > 1.005f) {
                return ratio
            }
        }
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val crop = captureResult.get(CaptureResult.SCALER_CROP_REGION)
        if (active != null && crop != null && crop.width() > 0 && crop.width() < active.width()) {
            val ratio = active.width().toFloat() / crop.width().toFloat()
            if (ratio.isFinite() && ratio > 1.005f) return ratio
        }
        return 1f
    }

    private fun extractNeutralPoint(captureResult: CaptureResult): FloatArray? {
        val neutral = captureResult.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT) ?: return null
        if (neutral.size < 3) return null
        val r = neutral[0].toFloat()
        val g = neutral[1].toFloat()
        val b = neutral[2].toFloat()
        return if (r.isFinite() && g.isFinite() && b.isFinite() && r > 0f && g > 0f && b > 0f) {
            floatArrayOf(r, g, b)
        } else null
    }

    private fun extractWbGains(captureResult: CaptureResult): FloatArray {
        val neutral = extractNeutralPoint(captureResult)
        if (neutral != null) {
            return RawBayerBinningMath.computeWbGainsFromNeutralPoint(neutral)
        }
        val gains = captureResult.get(CaptureResult.COLOR_CORRECTION_GAINS)
        if (gains != null) {
            val g = 0.5f * (gains.greenEven + gains.greenOdd)
            return RawBayerBinningMath.normalizeWbGains(floatArrayOf(gains.red, g, gains.blue))
        }
        return floatArrayOf(1f, 1f, 1f)
    }

    private fun extractCameraWbToLinearSrgbMatrix(
        characteristics: CameraCharacteristics,
        captureResult: CaptureResult,
        wbGains: FloatArray
    ): FloatArray {
        val fm1 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.let(::transformToRowMajor)
        val fm2 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.let(::transformToRowMajor)
        val cm1 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let(::transformToRowMajor)
        val cm2 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let(::transformToRowMajor)
        val cc1 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.let(::transformToRowMajor)
        val cc2 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.let(::transformToRowMajor)
        val ill1 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
        val ill2 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.let { it.toInt() and 0xFF }
        val neutral = extractNeutralPoint(captureResult)
        val fallbackCct = captureResult.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let(::transformToRowMajor)

        return RawBayerBinningMath.computeDngCameraWbToLinearSrgbMatrix(
            forwardMatrix1 = fm1,
            forwardMatrix2 = fm2,
            colorTransform1 = cm1,
            colorTransform2 = cm2,
            calibrationTransform1 = cc1,
            calibrationTransform2 = cc2,
            illuminant1 = ill1,
            illuminant2 = ill2,
            neutralPoint = neutral,
            wbGains = wbGains,
            fallbackColorCorrectionTransform = fallbackCct
        )
    }

    private fun transformToRowMajor(transform: ColorSpaceTransform): FloatArray {
        val out = FloatArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                val rational = transform.getElement(col, row)
                out[row * 3 + col] = if (rational.denominator != 0) rational.toFloat() else 0f
            }
        }
        return out
    }

    companion object {
        private const val TAG = "LyraRawBinning"
        private const val STATIC_TILE_SIZE = RawBayerBinningMath.DEFAULT_TILE_SIZE
        private const val MODEL_FILENAME = "convnext_lyra_binning_v2_384.onnx"
        private const val MODEL_ASSET_PATH = "models/$MODEL_FILENAME"
        private const val EXPECTED_MODEL_BYTES = 9_444_124L
        private const val QNN_CONTEXT_CACHE_FILENAME = "convnext_lyra_v2_384_qnn_htp_ctx_v1.onnx"
        private const val INPUT_NAME = "rggb_linear"
        private const val OUTPUT_NAME = "binning_rgb_linear"
    }
}
