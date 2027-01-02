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
import java.util.Locale

/**
 * On-device inference engine for Lyra v4 Dual-Stream Global-DiT 4-in-1 linear RAW binning:
 * - **Stream 1 (`GlobalSceneDiT`, `128×128`)**: Full-frame 3-layer All-to-All 256-token DiT
 *   executed ONCE per photo (`~0.89 ms` on Snapdragon 8 Gen 3 HTP v75 FP16!) producing aligned
 *   spatial context `[1, 32, 16, 16]` + shared global condition `[1, 192, 1, 1]`.
 * - **Stream 2 (`LocalTileRefinerNet`, `528×528` static tiles)**: Strictly shift-invariant
 *   refiner with ZERO tile-global pooling and non-wrapping replicate Window-DiT, fed each tile's
 *   exact aligned `[1, 32, 66, 66]` spatial slice + shared `global_cond` — eliminating backlit
 *   tile seams and high-ISO dark-shadow blue drift at the architecture root.
 *
 * Uses a 3-tier execution chain:
 * 1. **Direct Native Qualcomm QAIRT 2.53 Lossless FP16 Hexagon HTP NPU** (`liblyra_qnn.so` ->
 *    shared `libQnnHtp.so` backend/device/burst across both contexts for `v75` 8 Gen 3,
 *    `v73` 8 Gen 2, `v79` 8 Elite).
 * 2. **ONNX Runtime XNNPACK SIMD CPU EP** (dual-session fallback on non-Snapdragon devices).
 * 3. **Pure ONNX Runtime CPU EP** (guaranteed ARM64 fallback).
 */
internal class LyraRawBinningEngine(private val context: Context) {

    enum class Backend(val shortLabel: String, val pathTag: String) {
        QNN_FP16_NPU("NPU", "npu_fp16"),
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

    private sealed class ActiveEngine {
        abstract val backend: Backend
        abstract fun close()

        class NativeQnn(
            val handle: Long,
            val archTag: String
        ) : ActiveEngine() {
            override val backend: Backend = Backend.QNN_FP16_NPU
            override fun close() {
                if (handle != 0L) LyraQnnNative.nativeDestroy(handle)
            }
        }

        class OrtCpu(
            val globalSession: OrtSession,
            val tileSession: OrtSession,
            override val backend: Backend
        ) : ActiveEngine() {
            override fun close() {
                runCatching { tileSession.close() }
                runCatching { globalSession.close() }
            }
        }
    }

    private data class QnnArchAssetPair(
        val archTag: String,
        val globalFilename: String,
        val globalExpectedBytes: Long,
        val tileFilename: String,
        val tileExpectedBytes: Long
    )

    private val engineLock = Any()
    @Volatile
    private var activeEngine: ActiveEngine? = null
    @Volatile
    private var qnnHardwareUnsupported: Boolean = false

    fun warmUp() {
        runCatching {
            getOrCreateEngine()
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
        lumaRetention: LyraLumaRetention = LyraLumaRetention.DEFAULT,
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
        val noiseProfile = extractSensorNoiseProfile(captureResult)

        val floorRgb = RawBayerBinningMath.computeFloorRgbChw(packed)
        val tileCount: Int
        val backendUsed: Backend
        val linearRgb: FloatArray = if (strength.blendWeight <= 0f) {
            tileCount = 0
            backendUsed = Backend.FLOOR_ONLY
            floorRgb
        } else {
            val sigmaNormMap = RawBayerBinningMath.computeSigmaNormMap(packed, noiseProfile)
            val (predRgb, count, backend) = runTiledInferenceWithRetry(packed, sigmaNormMap, floorRgb)
            tileCount = count
            backendUsed = backend
            val strengthBlended = RawBayerBinningMath.blendResidualWithFloor(
                floorRgb,
                predRgb,
                strength.blendWeight
            )
            RawBayerBinningMath.blendLumaDetailWithFloor(
                floorChw = floorRgb,
                denoisedChw = strengthBlended,
                wbGains = wbGains,
                lumaRetention = lumaRetention.retentionWeight
            )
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
        val npTag = if (noiseProfile != null) {
            String.format(Locale.US, "S=%.2e,O=%.2e", noiseProfile.s, noiseProfile.o)
        } else {
            "blind"
        }
        Log.i(
            TAG,
            "capture=$captureId arch=v4_dual_dit backend=${backendUsed.shortLabel} cfa=$cfa " +
                "packed=${packed.width}x${packed.height} zoom=${"%.2f".format(Locale.US, zoomRatio)} " +
                "strength=${strength.storageValue} lumaKeep=${lumaRetention.storageValue} " +
                "noiseProfile=$npTag tiles=$tileCount " +
                "unpackMs=$unpackMs inferMs=$inferenceMs developMs=$developMs " +
                "wb=[${"%.2f".format(Locale.US, wbGains[0])},${"%.2f".format(Locale.US, wbGains[1])},${"%.2f".format(Locale.US, wbGains[2])}] " +
                "postRawGain=${"%.2f".format(Locale.US, postRawGain)}"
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

    private fun runTiledInferenceWithRetry(
        packed: RawBayerBinningMath.PackedRggbFrame,
        sigmaNormMap: FloatArray,
        floorRgb: FloatArray
    ): TiledInferenceOutput {
        val engine = getOrCreateEngine()
        return try {
            runTiledInferenceOnEngine(packed, sigmaNormMap, floorRgb, engine)
        } catch (firstError: Throwable) {
            if (engine is ActiveEngine.NativeQnn) {
                // Transient DSP/FastRPC hiccup: recreate the QNN context ONCE before degrading
                // to CPU for this single capture (never permanently brick NPU for future shots).
                Log.w(TAG, "QNN HTP execution hiccup; retrying fresh QNN session once", firstError)
                resetActiveEngine()
                val retriedQnn = runCatching { tryCreateNativeQnnEngine() }.getOrNull()
                if (retriedQnn != null) {
                    synchronized(engineLock) {
                        activeEngine?.close()
                        activeEngine = retriedQnn
                    }
                    runCatching { return runTiledInferenceOnEngine(packed, sigmaNormMap, floorRgb, retriedQnn) }
                        .onFailure { Log.w(TAG, "QNN HTP retry failed; using CPU EP for this photo", it) }
                }
                val cpuFallback = createOrtCpuEngine()
                try {
                    runTiledInferenceOnEngine(packed, sigmaNormMap, floorRgb, cpuFallback)
                } finally {
                    cpuFallback.close()
                }
            } else {
                throw firstError
            }
        }
    }

    private fun runTiledInferenceOnEngine(
        packed: RawBayerBinningMath.PackedRggbFrame,
        sigmaNormMap: FloatArray,
        floorRgb: FloatArray,
        engine: ActiveEngine
    ): TiledInferenceOutput {
        val tiles = RawBayerBinningMath.buildTilePlan(
            width = packed.width,
            height = packed.height,
            tileSize = STATIC_TILE_SIZE,
            overlap = RawBayerBinningMath.DEFAULT_TILE_OVERLAP
        )

        val globalThumbBuf = RawBayerBinningMath.downsampleFullFrame5ChwTo128(packed, sigmaNormMap)
        val globalCtxBuf = FloatArray(GLOBAL_CTX_ELEMS)
        val globalCondBuf = FloatArray(GLOBAL_COND_ELEMS)
        val tileInBuf = FloatArray(INPUT_CHANNELS * STATIC_TILE_SIZE * STATIC_TILE_SIZE)
        val tileCtxBuf = FloatArray(TILE_CTX_ELEMS)
        val tileOutBuf = if (engine is ActiveEngine.NativeQnn) {
            FloatArray(3 * STATIC_TILE_SIZE * STATIC_TILE_SIZE)
        } else {
            null
        }

        if (engine is ActiveEngine.NativeQnn) {
            LyraQnnNative.nativeSetBurst(engine.handle, true)
        }
        try {
            // Stream 1: Run full-frame GlobalSceneDiT ONCE (~0.89 ms on 8 Gen 3 HTP FP16)
            runGlobalScene(engine, globalThumbBuf, globalCtxBuf, globalCondBuf)
            verifyFiniteSample(globalCtxBuf)
            verifyFiniteSample(globalCondBuf)

            val invFrameW = 1f / packed.width.toFloat().coerceAtLeast(1f)
            val invFrameH = 1f / packed.height.toFloat().coerceAtLeast(1f)

            if (tiles.size == 1) {
                val tile = tiles[0]
                val paddedIn = RawBayerBinningMath.extractPaddedTile5Chw(
                    packed,
                    sigmaNormMap,
                    tile,
                    STATIC_TILE_SIZE,
                    STATIC_TILE_SIZE,
                    dstBuffer = tileInBuf
                )
                val ctxCrop = RawBayerBinningMath.sliceGlobalCtxCropChw(
                    globalCtxChw = globalCtxBuf,
                    x0Norm = tile.x0 * invFrameW,
                    y0Norm = tile.y0 * invFrameH,
                    x1Norm = (tile.x0 + STATIC_TILE_SIZE) * invFrameW,
                    y1Norm = (tile.y0 + STATIC_TILE_SIZE) * invFrameH,
                    dstBuffer = tileCtxBuf
                )
                val paddedOut = runStaticTileDual(engine, paddedIn, ctxCrop, globalCondBuf, tileOutBuf)
                verifyFiniteSample(paddedOut)
                val cropped = RawBayerBinningMath.cropTileRgbChw(
                    paddedOut,
                    STATIC_TILE_SIZE,
                    STATIC_TILE_SIZE,
                    tile.width,
                    tile.height
                )
                RawBayerBinningMath.anchorTileMeanToFloorInPlace(
                    tileRgbChw = cropped,
                    fullFloorChw = floorRgb,
                    frameWidth = packed.width,
                    frameHeight = packed.height,
                    tile = tile
                )
                return TiledInferenceOutput(cropped, 1, engine.backend)
            }

            // Stream 2: Run all static 528x528 tiles reusing input + ctx + output buffers (zero per-tile GC churn)
            val tileRgbList = ArrayList<FloatArray>(tiles.size)
            for ((index, tile) in tiles.withIndex()) {
                val paddedIn = RawBayerBinningMath.extractPaddedTile5Chw(
                    packed,
                    sigmaNormMap,
                    tile,
                    STATIC_TILE_SIZE,
                    STATIC_TILE_SIZE,
                    dstBuffer = tileInBuf
                )
                val ctxCrop = RawBayerBinningMath.sliceGlobalCtxCropChw(
                    globalCtxChw = globalCtxBuf,
                    x0Norm = tile.x0 * invFrameW,
                    y0Norm = tile.y0 * invFrameH,
                    x1Norm = (tile.x0 + STATIC_TILE_SIZE) * invFrameW,
                    y1Norm = (tile.y0 + STATIC_TILE_SIZE) * invFrameH,
                    dstBuffer = tileCtxBuf
                )
                val paddedOut = runStaticTileDual(engine, paddedIn, ctxCrop, globalCondBuf, tileOutBuf)
                if (index == 0) {
                    verifyFiniteSample(paddedOut)
                }
                val croppedRaw = RawBayerBinningMath.cropTileRgbChw(
                    paddedOut,
                    STATIC_TILE_SIZE,
                    STATIC_TILE_SIZE,
                    tile.width,
                    tile.height
                )
                // Copy if cropTileRgbChw returned the reusable NPU output buffer directly
                val ownedTile = if (croppedRaw === tileOutBuf) croppedRaw.copyOf() else croppedRaw
                tileRgbList.add(ownedTile)
            }

            // 2. Solve global 4-corner bilinear seam-consistent offsets (< 0.5 ms) before stitching
            RawBayerBinningMath.alignTilesSeamConsistentBilinearInPlace(
                tiles = tiles,
                tileRgbList = tileRgbList,
                fullFloorChw = floorRgb,
                frameWidth = packed.width,
                frameHeight = packed.height
            )

            // 3. Raised-cosine blend across each tile's exact actual overlap widths
            val xs = tiles.map { it.x0 }.distinct().sorted().toIntArray()
            val ys = tiles.map { it.y0 }.distinct().sorted().toIntArray()
            val pixelCount = packed.width * packed.height
            val accumChw = FloatArray(3 * pixelCount)
            val weightMap = FloatArray(pixelCount)

            for (i in tiles.indices) {
                val tile = tiles[i]
                val ci = xs.indexOf(tile.x0)
                val ri = ys.indexOf(tile.y0)
                val ovL = if (ci > 0) (xs[ci - 1] + STATIC_TILE_SIZE - tile.x0).coerceAtLeast(0) else 0
                val ovR = if (ci in 0 until xs.size - 1) (tile.x0 + tile.width - xs[ci + 1]).coerceAtLeast(0) else 0
                val ovT = if (ri > 0) (ys[ri - 1] + STATIC_TILE_SIZE - tile.y0).coerceAtLeast(0) else 0
                val ovB = if (ri in 0 until ys.size - 1) (tile.y0 + tile.height - ys[ri + 1]).coerceAtLeast(0) else 0
                RawBayerBinningMath.accumulateWeightedTile(
                    accumChw = accumChw,
                    weightMap = weightMap,
                    frameWidth = packed.width,
                    frameHeight = packed.height,
                    tile = tile,
                    tileRgbChw = tileRgbList[i],
                    overlapLeft = ovL,
                    overlapRight = ovR,
                    overlapTop = ovT,
                    overlapBottom = ovB
                )
            }
            RawBayerBinningMath.normalizeAccumulatedRgbInPlace(accumChw, weightMap, pixelCount)
            return TiledInferenceOutput(accumChw, tiles.size, engine.backend)
        } finally {
            if (engine is ActiveEngine.NativeQnn) {
                LyraQnnNative.nativeSetBurst(engine.handle, false)
            }
        }
    }

    private fun runGlobalScene(
        engine: ActiveEngine,
        globalInChw128: FloatArray,
        outCtxChw: FloatArray,
        outCond: FloatArray
    ) {
        when (engine) {
            is ActiveEngine.NativeQnn -> {
                val ok = LyraQnnNative.nativeRunGlobal(engine.handle, globalInChw128, outCtxChw, outCond)
                if (!ok) error("Native QNN HTP GlobalSceneDiT execution failed (arch=${engine.archTag})")
            }
            is ActiveEngine.OrtCpu -> {
                val env = OrtEnvironment.getEnvironment()
                val shape = longArrayOf(
                    1L,
                    INPUT_CHANNELS.toLong(),
                    RawBayerBinningMath.GLOBAL_INPUT_SIZE.toLong(),
                    RawBayerBinningMath.GLOBAL_INPUT_SIZE.toLong()
                )
                OnnxTensor.createTensor(env, FloatBuffer.wrap(globalInChw128), shape).use { inTensor ->
                    engine.globalSession.run(Collections.singletonMap(GLOBAL_INPUT_NAME, inTensor)).use { results ->
                        val ctxTensor = (results.get(GLOBAL_CTX_OUTPUT_NAME).orElse(null) ?: results[0]) as OnnxTensor
                        val condTensor = (results.get(GLOBAL_COND_OUTPUT_NAME).orElse(null) ?: results[1]) as OnnxTensor
                        ctxTensor.floatBuffer.get(outCtxChw)
                        condTensor.floatBuffer.get(outCond)
                    }
                }
            }
        }
    }

    private fun runStaticTileDual(
        engine: ActiveEngine,
        chwInput528: FloatArray,
        ctxCropChw66: FloatArray,
        globalCond192: FloatArray,
        reusableQnnOutBuf: FloatArray?
    ): FloatArray {
        return when (engine) {
            is ActiveEngine.NativeQnn -> {
                val outBuf = reusableQnnOutBuf ?: FloatArray(3 * STATIC_TILE_SIZE * STATIC_TILE_SIZE)
                val ok = LyraQnnNative.nativeRunTileDual(
                    engine.handle,
                    chwInput528,
                    ctxCropChw66,
                    globalCond192,
                    outBuf
                )
                if (!ok) error("Native QNN HTP LocalTileRefinerNet execution failed (arch=${engine.archTag})")
                outBuf
            }
            is ActiveEngine.OrtCpu -> {
                val env = OrtEnvironment.getEnvironment()
                val imgShape = longArrayOf(1L, INPUT_CHANNELS.toLong(), STATIC_TILE_SIZE.toLong(), STATIC_TILE_SIZE.toLong())
                val ctxShape = longArrayOf(
                    1L,
                    RawBayerBinningMath.GLOBAL_CTX_CHANNELS.toLong(),
                    RawBayerBinningMath.TILE_CTX_SIZE.toLong(),
                    RawBayerBinningMath.TILE_CTX_SIZE.toLong()
                )
                val condShape = longArrayOf(1L, RawBayerBinningMath.GLOBAL_COND_CHANNELS.toLong(), 1L, 1L)
                OnnxTensor.createTensor(env, FloatBuffer.wrap(chwInput528), imgShape).use { imgTensor ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(ctxCropChw66), ctxShape).use { ctxTensor ->
                        OnnxTensor.createTensor(env, FloatBuffer.wrap(globalCond192), condShape).use { condTensor ->
                            val inputs = mapOf(
                                INPUT_NAME to imgTensor,
                                TILE_CTX_INPUT_NAME to ctxTensor,
                                GLOBAL_COND_OUTPUT_NAME to condTensor
                            )
                            engine.tileSession.run(inputs).use { results ->
                                val outTensor = (results.get(OUTPUT_NAME).orElse(null) ?: results[0]) as OnnxTensor
                                val fb = outTensor.floatBuffer
                                val output = FloatArray(fb.remaining())
                                fb.get(output)
                                output
                            }
                        }
                    }
                }
            }
        }
    }

    private fun verifyFiniteSample(output: FloatArray) {
        val step = (output.size / 64).coerceAtLeast(1)
        var i = 0
        while (i < output.size) {
            if (!output[i].isFinite()) {
                error("Non-finite model output at index $i (${output[i]})")
            }
            i += step
        }
    }

    private fun getOrCreateEngine(): ActiveEngine {
        activeEngine?.let { return it }
        synchronized(engineLock) {
            activeEngine?.let { return it }
            if (!qnnHardwareUnsupported) {
                tryCreateNativeQnnEngine()?.let { qnn ->
                    activeEngine = qnn
                    return qnn
                }
                qnnHardwareUnsupported = true
            }
            val cpu = createOrtCpuEngine()
            activeEngine = cpu
            return cpu
        }
    }

    private fun tryCreateNativeQnnEngine(): ActiveEngine.NativeQnn? {
        if (!LyraQnnNative.ensureLoaded()) return null
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val htpSo = File(nativeLibDir, "libQnnHtp.so")
        val sysSo = File(nativeLibDir, "libQnnSystem.so")
        if (!htpSo.exists() || !sysSo.exists()) {
            Log.i(TAG, "QNN native libraries missing in $nativeLibDir; skipping NPU")
            return null
        }
        configureAdspLibraryPath(nativeLibDir)

        for (candidate in prioritizedQnnArchAssets()) {
            val started = SystemClock.elapsedRealtimeNanos()
            val globalBin = runCatching {
                ensureAssetExtracted(candidate.globalFilename, candidate.globalExpectedBytes)
            }.getOrNull() ?: continue
            val tileBin = runCatching {
                ensureAssetExtracted(candidate.tileFilename, candidate.tileExpectedBytes)
            }.getOrNull() ?: continue

            val handle = LyraQnnNative.nativeCreateDual(
                htpSo.absolutePath,
                sysSo.absolutePath,
                globalBin.absolutePath,
                tileBin.absolutePath
            )
            if (handle != 0L) {
                val ms = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L
                Log.i(TAG, "Initialized QAIRT 2.53 Lyra v4 Dual-Stream FP16 HTP NPU (${candidate.archTag}) in ${ms} ms")
                return ActiveEngine.NativeQnn(handle, candidate.archTag)
            }
        }
        Log.i(TAG, "No matching QNN HTP DSP arch found for device; using CPU fallback")
        return null
    }

    private fun prioritizedQnnArchAssets(): List<QnnArchAssetPair> {
        val socHint = buildString {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                append(Build.SOC_MODEL)
                append(' ')
            }
            append(Build.BOARD)
            append(' ')
            append(Build.HARDWARE)
        }.uppercase(Locale.US)

        val preferredTag = when {
            socHint.contains("SM8750") || socHint.contains("SUN") || socHint.contains("PAKALA") -> "v79"
            socHint.contains("SM8550") || socHint.contains("KALAMA") -> "v73"
            else -> "v75" // SM8650 / pineapple (Galaxy Z Fold 6, Xperia 1 VI, 8 Gen 3)
        }
        val preferred = QNN_ARCH_ASSETS.firstOrNull { it.archTag == preferredTag }
        return if (preferred != null) {
            listOf(preferred) + QNN_ARCH_ASSETS.filter { it.archTag != preferredTag }
        } else {
            QNN_ARCH_ASSETS
        }
    }

    private fun createOrtCpuEngine(): ActiveEngine.OrtCpu {
        val globalFile = ensureAssetExtracted(CPU_GLOBAL_ONNX_FILENAME, CPU_GLOBAL_ONNX_EXPECTED_BYTES)
        val tileFile = ensureAssetExtracted(CPU_TILE_ONNX_FILENAME, CPU_TILE_ONNX_EXPECTED_BYTES)
        val env = OrtEnvironment.getEnvironment()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        // Try XNNPACK first
        val xnnStarted = SystemClock.elapsedRealtimeNanos()
        val xnnPair = runCatching {
            val options = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }
            var gSess: OrtSession? = null
            try {
                gSess = env.createSession(globalFile.absolutePath, options)
                val tSess = env.createSession(tileFile.absolutePath, options)
                gSess to tSess
            } catch (err: Throwable) {
                runCatching { gSess?.close() }
                throw err
            } finally {
                options.close()
            }
        }.getOrNull()
        if (xnnPair != null) {
            Log.i(
                TAG,
                "Loaded ORT XNNPACK Lyra v4 Dual-Stream CPU fallback (threads=$threads) in ${(SystemClock.elapsedRealtimeNanos() - xnnStarted) / 1_000_000L} ms"
            )
            return ActiveEngine.OrtCpu(xnnPair.first, xnnPair.second, Backend.CPU_XNNPACK)
        }

        // Guaranteed pure CPU EP
        val cpuStarted = SystemClock.elapsedRealtimeNanos()
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        var gSess: OrtSession? = null
        val tSess = try {
            gSess = env.createSession(globalFile.absolutePath, options)
            env.createSession(tileFile.absolutePath, options)
        } catch (err: Throwable) {
            runCatching { gSess?.close() }
            throw err
        } finally {
            options.close()
        }
        Log.i(
            TAG,
            "Loaded pure ORT Lyra v4 Dual-Stream CPU fallback (threads=$threads) in ${(SystemClock.elapsedRealtimeNanos() - cpuStarted) / 1_000_000L} ms"
        )
        return ActiveEngine.OrtCpu(gSess, tSess, Backend.CPU)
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

    private fun ensureAssetExtracted(filename: String, expectedBytes: Long): File {
        val dir = File(context.cacheDir, "models").apply { if (!exists()) mkdirs() }
        val target = File(dir, filename)
        if (target.exists() && target.length() == expectedBytes) {
            return target
        }
        val tmp = File(dir, "$filename.tmp")
        context.assets.open("models/$filename").use { input ->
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

    private fun resetActiveEngine() {
        synchronized(engineLock) {
            runCatching { activeEngine?.close() }
            activeEngine = null
        }
    }

    fun close() {
        resetActiveEngine()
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

    private fun extractSensorNoiseProfile(captureResult: CaptureResult): RawBayerBinningMath.SensorNoiseProfile? {
        val pairs = captureResult.get(CaptureResult.SENSOR_NOISE_PROFILE) ?: return null
        if (pairs.isEmpty()) return null
        var sumS = 0.0
        var sumO = 0.0
        var count = 0
        for (pair in pairs) {
            val s = pair?.first ?: continue
            val o = pair.second ?: continue
            if (s.isFinite() && o.isFinite() && s >= 0.0 && o >= 0.0) {
                sumS += s
                sumO += o
                count++
            }
        }
        if (count == 0) return null
        val avgS = (sumS / count).toFloat()
        val avgO = (sumO / count).toFloat()
        return if (avgS > 1e-9f || avgO > 1e-9f) {
            RawBayerBinningMath.SensorNoiseProfile(avgS, avgO)
        } else null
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
        private const val INPUT_CHANNELS = 5
        private const val GLOBAL_CTX_ELEMS =
            RawBayerBinningMath.GLOBAL_CTX_CHANNELS * RawBayerBinningMath.GLOBAL_GRID_SIZE * RawBayerBinningMath.GLOBAL_GRID_SIZE
        private const val GLOBAL_COND_ELEMS = RawBayerBinningMath.GLOBAL_COND_CHANNELS
        private const val TILE_CTX_ELEMS =
            RawBayerBinningMath.GLOBAL_CTX_CHANNELS * RawBayerBinningMath.TILE_CTX_SIZE * RawBayerBinningMath.TILE_CTX_SIZE

        private const val CPU_GLOBAL_ONNX_FILENAME = "lyra_v4_global_dit_128.onnx"
        private const val CPU_GLOBAL_ONNX_EXPECTED_BYTES = 3_522_668L
        private const val CPU_TILE_ONNX_FILENAME = "lyra_v4_tile_refiner_528_cpu.onnx"
        private const val CPU_TILE_ONNX_EXPECTED_BYTES = 12_285_255L

        private const val GLOBAL_INPUT_NAME = "global_rggb_sigma"
        private const val GLOBAL_CTX_OUTPUT_NAME = "global_ctx"
        private const val GLOBAL_COND_OUTPUT_NAME = "global_cond"
        private const val INPUT_NAME = "rggb_sigma"
        private const val TILE_CTX_INPUT_NAME = "global_ctx_crop"
        private const val OUTPUT_NAME = "binning_rgb_linear"

        private val QNN_ARCH_ASSETS = listOf(
            QnnArchAssetPair(
                archTag = "v75",
                globalFilename = "lyra_v4_global_128_fp16_v75.bin",
                globalExpectedBytes = 1_970_176L,
                tileFilename = "lyra_v4_tile_528_fp16_v75.bin",
                tileExpectedBytes = 20_893_696L
            ),
            QnnArchAssetPair(
                archTag = "v73",
                globalFilename = "lyra_v4_global_128_fp16_v73.bin",
                globalExpectedBytes = 1_970_176L,
                tileFilename = "lyra_v4_tile_528_fp16_v73.bin",
                tileExpectedBytes = 20_463_616L
            ),
            QnnArchAssetPair(
                archTag = "v79",
                globalFilename = "lyra_v4_global_128_fp16_v79.bin",
                globalExpectedBytes = 1_953_792L,
                tileFilename = "lyra_v4_tile_528_fp16_v79.bin",
                tileExpectedBytes = 21_258_240L
            )
        )
    }
}
