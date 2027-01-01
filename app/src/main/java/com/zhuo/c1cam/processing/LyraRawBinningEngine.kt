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
import android.util.Log
import androidx.camera.core.ImageProxy
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections

/**
 * On-device ONNX Runtime inference engine for ConvNeXt-Lyra v2 4-in-1 linear RAW binning.
 *
 * Extracts Camera2 DNG colorimetry (black/white levels, WB neutral point, ForwardMatrix /
 * ColorTransform, post-RAW sensitivity boost), runs seamless tiled ONNX inference on the
 * packed `[4, H/2, W/2]` linear Bayer sensor tensor, blends with the pure 4-in-1 floor by
 * user-selected strength, and develops an honest linear-sRGB -> sRGB `ARGB_8888` Bitmap.
 */
internal class LyraRawBinningEngine(private val context: Context) {

    data class RawDevelopmentResult(
        val bitmap: Bitmap,
        val packedWidth: Int,
        val packedHeight: Int,
        val tileCount: Int,
        val unpackMs: Long,
        val inferenceMs: Long,
        val developMs: Long
    )

    private val sessionLock = Any()
    @Volatile
    private var ortSession: OrtSession? = null

    /**
     * Unpacks `rawImage` (caller should close `rawImage` right after this step if desired;
     * this method unpacks synchronously and does NOT close `rawImage`), runs ConvNeXt-Lyra v2
     * tiled inference, and develops an sRGB `ARGB_8888` Bitmap.
     */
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
        val linearRgb: FloatArray = if (strength.blendWeight <= 0f) {
            tileCount = 0
            floorRgb
        } else {
            val (predRgb, count) = runTiledInference(packed)
            tileCount = count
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
            "capture=$captureId cfa=$cfa packed=${packed.width}x${packed.height} " +
                "zoom=${"%.2f".format(zoomRatio)} strength=${strength.storageValue} " +
                "tiles=$tileCount unpackMs=$unpackMs inferMs=$inferenceMs developMs=$developMs " +
                "wb=[${"%.2f".format(wbGains[0])},${"%.2f".format(wbGains[1])},${"%.2f".format(wbGains[2])}] " +
                "postRawGain=${"%.2f".format(postRawGain)}"
        )

        return RawDevelopmentResult(
            bitmap = bitmap,
            packedWidth = packed.width,
            packedHeight = packed.height,
            tileCount = tileCount,
            unpackMs = unpackMs,
            inferenceMs = inferenceMs,
            developMs = developMs
        )
    }

    private fun runTiledInference(packed: RawBayerBinningMath.PackedRggbFrame): Pair<FloatArray, Int> {
        val session = getOrCreateSession()
        val env = OrtEnvironment.getEnvironment()
        val tiles = RawBayerBinningMath.buildTilePlan(
            width = packed.width,
            height = packed.height,
            tileSize = RawBayerBinningMath.DEFAULT_TILE_SIZE,
            overlap = RawBayerBinningMath.DEFAULT_TILE_OVERLAP
        )

        // Single-tile fast path (no accumulation buffers needed)
        if (tiles.size == 1) {
            val tile = tiles[0]
            val out = runSingleTile(env, session, packed.chw, tile.width, tile.height)
            return out to 1
        }

        val pixelCount = packed.width * packed.height
        val accumChw = FloatArray(3 * pixelCount)
        val weightMap = FloatArray(pixelCount)

        for (tile in tiles) {
            val tileInput = RawBayerBinningMath.extractTileChw(packed, tile)
            val tileOutput = runSingleTile(env, session, tileInput, tile.width, tile.height)
            RawBayerBinningMath.accumulateWeightedTile(
                accumChw = accumChw,
                weightMap = weightMap,
                frameWidth = packed.width,
                frameHeight = packed.height,
                tile = tile,
                tileRgbChw = tileOutput,
                overlap = RawBayerBinningMath.DEFAULT_TILE_OVERLAP
            )
        }
        RawBayerBinningMath.normalizeAccumulatedRgbInPlace(accumChw, weightMap, pixelCount)
        return accumChw to tiles.size
    }

    private fun runSingleTile(
        env: OrtEnvironment,
        session: OrtSession,
        chwInput: FloatArray,
        width: Int,
        height: Int
    ): FloatArray {
        val shape = longArrayOf(1L, 4L, height.toLong(), width.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(chwInput), shape).use { inputTensor ->
            session.run(Collections.singletonMap(INPUT_NAME, inputTensor)).use { results ->
                val outTensor = (results.get(OUTPUT_NAME).orElse(null) ?: results[0]) as OnnxTensor
                val fb = outTensor.floatBuffer
                val output = FloatArray(fb.remaining())
                fb.get(output)
                return output
            }
        }
    }

    private fun getOrCreateSession(): OrtSession {
        ortSession?.let { return it }
        synchronized(sessionLock) {
            ortSession?.let { return it }
            val modelFile = ensureModelExtracted()
            val env = OrtEnvironment.getEnvironment()
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                runCatching {
                    addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
            }
            val started = SystemClock.elapsedRealtimeNanos()
            val created = try {
                env.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
            Log.i(
                TAG,
                "Loaded $MODEL_FILENAME (threads=$threads) in ${(SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L} ms"
            )
            ortSession = created
            return created
        }
    }

    private fun ensureModelExtracted(): File {
        val dir = File(context.cacheDir, "models").apply { if (!exists()) mkdirs() }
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
        return target
    }

    fun close() {
        synchronized(sessionLock) {
            runCatching { ortSession?.close() }
            ortSession = null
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
        private const val MODEL_FILENAME = "convnext_lyra_binning_v2.onnx"
        private const val MODEL_ASSET_PATH = "models/$MODEL_FILENAME"
        private const val EXPECTED_MODEL_BYTES = 9_448_704L
        private const val INPUT_NAME = "rggb_linear"
        private const val OUTPUT_NAME = "binning_rgb_linear"
    }
}
