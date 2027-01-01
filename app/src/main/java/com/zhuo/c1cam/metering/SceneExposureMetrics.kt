package com.zhuo.c1cam.metering

import com.zhuo.c1cam.processing.LocalToneMapping
import com.zhuo.c1cam.xpan.XpanMeteringFrame
import com.zhuo.c1cam.xpan.XpanMeteringMode
import java.nio.ByteBuffer
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Full-range photometric summary of a live frame.
 *
 * All luminance statistics are computed in linear light from full-range [0, 255] Y samples,
 * avoiding the ~2.2x gamma error and [16, 235] clipping of video-range luma averaging.
 * The 8x6 [spatialGrid] also serves as a compact input descriptor for future neural AE
 * or scene-understanding models.
 */
data class SceneExposureMetrics(
    val histogram64: FloatArray,
    val spatialGrid: FloatArray,
    val gridCols: Int = GRID_COLS,
    val gridRows: Int = GRID_ROWS,
    val meteredLinearLuma: Float,
    val meteredDisplayLuma: Float,
    val sceneKeyLinear: Float,
    val p05Linear: Float,
    val p50Linear: Float,
    val p95Linear: Float,
    val p98Linear: Float,
    val p99Linear: Float,
    val highlightClipFraction: Float,
    val nearHighlightFraction: Float,
    val shadowCrushFraction: Float,
    val dynamicRangeStops: Float,
    val sampledPixels: Int
) {
    companion object {
        const val GRID_COLS = 8
        const val GRID_ROWS = 6
        const val HISTOGRAM_BINS = 64

        fun empty(defaultDisplayLuma: Float = 0.42f): SceneExposureMetrics {
            val defaultLinear = LocalToneMapping.linear(defaultDisplayLuma)
            return SceneExposureMetrics(
                histogram64 = FloatArray(HISTOGRAM_BINS),
                spatialGrid = FloatArray(GRID_COLS * GRID_ROWS) { defaultLinear },
                meteredLinearLuma = defaultLinear,
                meteredDisplayLuma = defaultDisplayLuma,
                sceneKeyLinear = defaultLinear,
                p05Linear = defaultLinear,
                p50Linear = defaultLinear,
                p95Linear = defaultLinear,
                p98Linear = defaultLinear,
                p99Linear = defaultLinear,
                highlightClipFraction = 0f,
                nearHighlightFraction = 0f,
                shadowCrushFraction = 0f,
                dynamicRangeStops = 0f,
                sampledPixels = 0
            )
        }
    }
}

object SceneExposureAnalyzer {
    private const val FLOOR_LINEAR = 1f / 4096f
    private const val HIGHLIGHT_CLIP_BYTE = 248
    private const val NEAR_HIGHLIGHT_BYTE = 235
    private const val SHADOW_CRUSH_BYTE = 10

    private val LINEAR_LUT = FloatArray(256) { byteVal ->
        LocalToneMapping.linear(byteVal / 255f)
    }

    private val LOG2_LINEAR_LUT = FloatArray(256) { byteVal ->
        log2(LINEAR_LUT[byteVal].coerceAtLeast(FLOOR_LINEAR))
    }

    fun analyzeLumaBytes(
        bytes: ByteArray,
        imageWidth: Int,
        imageHeight: Int,
        frame: XpanMeteringFrame = XpanMeteringFrame(0, 0, imageWidth, imageHeight),
        mode: XpanMeteringMode = XpanMeteringMode.CENTER_WEIGHTED,
        weightProvider: MeteringWeightProvider = AlgorithmicMeteringWeightProvider,
        previousMetrics: SceneExposureMetrics? = null,
        sampleStep: Int = 4
    ): SceneExposureMetrics {
        return analyzeLumaPlane(
            buffer = ByteBuffer.wrap(bytes),
            bufferLimit = bytes.size,
            rowStride = imageWidth,
            pixelStride = 1,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            frame = frame,
            mode = mode,
            weightProvider = weightProvider,
            previousMetrics = previousMetrics,
            sampleStep = sampleStep
        )
    }

    fun analyzeLumaPlane(
        buffer: ByteBuffer,
        bufferLimit: Int,
        rowStride: Int,
        pixelStride: Int,
        imageWidth: Int,
        imageHeight: Int,
        frame: XpanMeteringFrame,
        mode: XpanMeteringMode,
        weightProvider: MeteringWeightProvider = AlgorithmicMeteringWeightProvider,
        previousMetrics: SceneExposureMetrics? = null,
        sampleStep: Int = 4
    ): SceneExposureMetrics {
        if (imageWidth <= 0 || imageHeight <= 0 || frame.width <= 0 || frame.height <= 0) {
            return SceneExposureMetrics.empty()
        }

        val safeStep = sampleStep.coerceAtLeast(1)
        val bins256 = IntArray(256)
        val gridSum = FloatArray(SceneExposureMetrics.GRID_COLS * SceneExposureMetrics.GRID_ROWS)
        val gridCount = IntArray(gridSum.size)

        val left = frame.left.coerceIn(0, imageWidth - 1)
        val top = frame.top.coerceIn(0, imageHeight - 1)
        val right = frame.right.coerceIn(left + 1, imageWidth)
        val bottom = frame.bottom.coerceIn(top + 1, imageHeight)
        val frameW = (right - left).toFloat()
        val frameH = (bottom - top).toFloat()

        var sampledPixels = 0
        var highlightClipCount = 0
        var nearHighlightCount = 0
        var shadowCrushCount = 0
        var weightedLogSum = 0.0
        var meteringWeightSum = 0.0
        var totalLogSum = 0.0

        var y = top
        while (y < bottom) {
            val normalizedY = ((y - top) + 0.5f) / frameH
            val gridRow = (normalizedY * SceneExposureMetrics.GRID_ROWS)
                .toInt()
                .coerceIn(0, SceneExposureMetrics.GRID_ROWS - 1)
            val rowOffset = y * rowStride

            var x = left
            while (x < right) {
                val index = rowOffset + x * pixelStride
                if (index in 0 until bufferLimit) {
                    val lumaByte = buffer.get(index).toInt() and 0xFF
                    bins256[lumaByte] += 1
                    sampledPixels += 1

                    if (lumaByte >= HIGHLIGHT_CLIP_BYTE) highlightClipCount += 1
                    if (lumaByte >= NEAR_HIGHLIGHT_BYTE) nearHighlightCount += 1
                    if (lumaByte <= SHADOW_CRUSH_BYTE) shadowCrushCount += 1

                    val linear = LINEAR_LUT[lumaByte]
                    val logLinear = LOG2_LINEAR_LUT[lumaByte]
                    totalLogSum += logLinear

                    val normalizedX = ((x - left) + 0.5f) / frameW
                    val gridCol = (normalizedX * SceneExposureMetrics.GRID_COLS)
                        .toInt()
                        .coerceIn(0, SceneExposureMetrics.GRID_COLS - 1)
                    val cell = gridRow * SceneExposureMetrics.GRID_COLS + gridCol
                    gridSum[cell] += linear
                    gridCount[cell] += 1

                    val weight = weightProvider.weightFor(
                        mode = mode,
                        normalizedX = normalizedX,
                        normalizedY = normalizedY,
                        previousMetrics = previousMetrics
                    )
                    if (weight > 0f) {
                        weightedLogSum += logLinear * weight
                        meteringWeightSum += weight
                    }
                }
                x += safeStep
            }
            y += safeStep
        }

        if (sampledPixels == 0) {
            return SceneExposureMetrics.empty()
        }

        // Collapse 256-bin full-range histogram into 64 display bins with sqrt compression.
        val raw64 = IntArray(SceneExposureMetrics.HISTOGRAM_BINS)
        var peak64 = 1
        for (bin in 0 until SceneExposureMetrics.HISTOGRAM_BINS) {
            val base = bin * 4
            val count = bins256[base] + bins256[base + 1] + bins256[base + 2] + bins256[base + 3]
            raw64[bin] = count
            if (count > peak64) peak64 = count
        }
        val histogram64 = FloatArray(SceneExposureMetrics.HISTOGRAM_BINS) { index ->
            sqrt(raw64[index].toFloat() / peak64.toFloat())
        }

        val sceneKeyLinear = 2f.pow((totalLogSum / sampledPixels).toFloat()).coerceIn(FLOOR_LINEAR, 1f)
        val meteredLinear = if (meteringWeightSum > 0.0) {
            2f.pow((weightedLogSum / meteringWeightSum).toFloat()).coerceIn(FLOOR_LINEAR, 1f)
        } else {
            sceneKeyLinear
        }
        val meteredDisplay = LocalToneMapping.encoded(meteredLinear).coerceIn(0f, 1f)

        val spatialGrid = FloatArray(gridSum.size) { cell ->
            if (gridCount[cell] > 0) {
                (gridSum[cell] / gridCount[cell]).coerceIn(0f, 1f)
            } else {
                sceneKeyLinear
            }
        }

        val p05Linear = percentileLinear(bins256, sampledPixels, 0.05f)
        val p50Linear = percentileLinear(bins256, sampledPixels, 0.50f)
        val p95Linear = percentileLinear(bins256, sampledPixels, 0.95f)
        val p98Linear = percentileLinear(bins256, sampledPixels, 0.98f)
        val p99Linear = percentileLinear(bins256, sampledPixels, 0.99f)

        val drStops = (
            log2(p98Linear.coerceAtLeast(FLOOR_LINEAR)) -
                log2(p05Linear.coerceAtLeast(FLOOR_LINEAR))
            ).coerceIn(0f, 12f)

        return SceneExposureMetrics(
            histogram64 = histogram64,
            spatialGrid = spatialGrid,
            meteredLinearLuma = meteredLinear,
            meteredDisplayLuma = meteredDisplay,
            sceneKeyLinear = sceneKeyLinear,
            p05Linear = p05Linear,
            p50Linear = p50Linear,
            p95Linear = p95Linear,
            p98Linear = p98Linear,
            p99Linear = p99Linear,
            highlightClipFraction = highlightClipCount.toFloat() / sampledPixels.toFloat(),
            nearHighlightFraction = nearHighlightCount.toFloat() / sampledPixels.toFloat(),
            shadowCrushFraction = shadowCrushCount.toFloat() / sampledPixels.toFloat(),
            dynamicRangeStops = drStops,
            sampledPixels = sampledPixels
        )
    }

    private fun percentileLinear(bins256: IntArray, total: Int, fraction: Float): Float {
        val targetRank = (total * fraction).toInt().coerceIn(0, total - 1)
        var cumulative = 0
        for (byteVal in 0..255) {
            cumulative += bins256[byteVal]
            if (cumulative > targetRank) {
                return LINEAR_LUT[byteVal]
            }
        }
        return LINEAR_LUT[255]
    }
}
