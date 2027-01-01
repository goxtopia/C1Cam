package com.zhuo.c1cam.processing

import android.graphics.Bitmap
import kotlin.math.*

/**
 * Scene-adaptive parameters for single-frame local tone mapping.
 * Can be produced either by [com.zhuo.c1cam.metering.AlgorithmicToneParameterEstimator]
 * or by a future neural parameter / tone-curve model plugged into
 * [com.zhuo.c1cam.metering.CameraAlgorithmRegistry].
 */
data class ToneMappingParams(
    val exposureRecoveryEv: Float = DEFAULT_EXPOSURE_RECOVERY_EV,
    val shadowLiftStops: Float = DEFAULT_SHADOW_LIFT_STOPS,
    val whiteCeiling: Float = DEFAULT_WHITE_CEILING,
    val shoulderKnee: Float = DEFAULT_SHOULDER_KNEE,
    val ambientGuardStrength: Float = 1f,
    val detailGain: Float = 1f,
    val shadowChromaModeration: Float = DEFAULT_SHADOW_CHROMA_MODERATION
) {
    companion object {
        const val DEFAULT_EXPOSURE_RECOVERY_EV = 0.65f
        const val DEFAULT_SHADOW_LIFT_STOPS = 1.55f
        const val DEFAULT_WHITE_CEILING = 0.965f
        const val DEFAULT_SHOULDER_KNEE = 0.28f
        const val DEFAULT_SHADOW_CHROMA_MODERATION = 0.08f

        val DEFAULT = ToneMappingParams()
    }
}

/** Single-frame, log-luminance base/detail mapping with photographic highlight shoulder. RAW data is never modified. */
object LocalToneMapping {
    const val HIGHLIGHT_BIAS_EV = -0.7f
    const val GUIDE_SIZE = 256
    private const val FLOOR = 1f / 4096f
    private const val SOFT_CLIP_KNEE = 0.92f
    private const val SOFT_CLIP_HEADROOM = 1f - SOFT_CLIP_KNEE

    fun linear(v: Float): Float = if (v <= .04045f) v / 12.92f else ((v + .055f) / 1.055f).pow(2.4f)
    fun encoded(v: Float): Float = if (v <= .0031308f) 12.92f * v else 1.055f * v.coerceAtLeast(0f).pow(1f / 2.4f) - .055f
    fun logLuma(v: Float): Float = log2(v.coerceAtLeast(FLOOR))

    private fun smooth(a: Float, b: Float, v: Float): Float {
        val t = ((v - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Computes exposure-recovered local base gain in EV stops.
     *
     * Combines:
     * 1. Photographic exposure recovery + C1-continuous rational highlight shoulder so
     *    highlight-protected frames keep natural midtones and crisp whites (~0.965 linear)
     *    instead of looking dark or muddy-gray.
     * 2. Edge-aware shadow base compression guarded by ambient surround & relative-black
     *    contrast so black text/objects on bright backgrounds are never washed out.
     * 3. Unit detail gain (by default) so micro-contrast in the detail layer is preserved.
     */
    fun gainStops(
        pixelLog: Float,
        baseLog: Float,
        ambientLog: Float,
        params: ToneMappingParams = ToneMappingParams.DEFAULT
    ): Float {
        val blackGate = smooth(log2(.0006f), log2(.006f), pixelLog)
        val materialGuard = 1f - params.ambientGuardStrength * smooth(2.5f, 4.3f, ambientLog - baseLog)
        val darkEnvironment = 1f - smooth(log2(.12f), log2(.50f), ambientLog)

        val shadow = params.shadowLiftStops *
            (1f - smooth(log2(.01f), log2(.45f), baseLog)) *
            darkEnvironment

        val baseLin = 2f.pow(baseLog)
        val sceneWhite = 2f.pow(params.exposureRecoveryEv.coerceIn(0f, 2f))
        val recoveredLin = baseLin * sceneWhite
        val knee = params.shoulderKnee.coerceIn(0.10f, 0.70f)
        val ceiling = params.whiteCeiling.coerceIn(knee + 0.05f, 0.995f)
        val mappedLin = if (recoveredLin <= knee) {
            recoveredLin
        } else {
            val u = recoveredLin - knee
            val m = max(sceneWhite - knee, 1e-4f)
            val h = ceiling - knee
            val invHMax = max(0f, (1f / h) - (1f / m))
            knee + u / (1f + u * invHMax)
        }
        val recoveryShoulderStops = logLuma(mappedLin) - baseLog

        val positiveGain = max(0f, shadow + max(0f, recoveryShoulderStops)) * materialGuard
        val negativeGain = min(0f, recoveryShoulderStops)
        return (positiveGain + negativeGain) * blackGate
    }

    /** Keep XPAN's software AE from cancelling the physical highlight-protection bias. */
    fun meteringTarget(
        displayLuma: Float,
        enabled: Boolean,
        userEv: Float = 0f,
        highlightBiasEv: Float = HIGHLIGHT_BIAS_EV
    ): Float {
        val bias = userEv + if (enabled) highlightBiasEv else 0f
        return if (bias == 0f) displayLuma else
            encoded(linear(displayLuma) * 2f.pow(bias)).coerceIn(.03f, .97f)
    }

    /** Bounded-memory fallback chroma bilateral filter, applied after LTM, before LUT. */
    fun denoiseChroma(bitmap: Bitmap, mode: ChromaDenoiseMode) {
        if (mode == ChromaDenoiseMode.OFF) return
        val radius = when (mode) {
            ChromaDenoiseMode.LOW -> 1
            ChromaDenoiseMode.MEDIUM -> 2
            else -> 3
        }
        val strength = when (mode) {
            ChromaDenoiseMode.LOW -> .45f
            ChromaDenoiseMode.MEDIUM -> .72f
            else -> 1f
        }
        val sigma = when (mode) {
            ChromaDenoiseMode.LOW -> .04f
            ChromaDenoiseMode.MEDIUM -> .07f
            ChromaDenoiseMode.HIGH -> .10f
            ChromaDenoiseMode.VERY_HIGH, ChromaDenoiseMode.VERY_HIGH_LUMA -> .075f
            ChromaDenoiseMode.XHIGH_LUMA -> .055f
            else -> .10f
        }
        val darkThreshold = when (mode) {
            ChromaDenoiseMode.LOW -> .10f
            ChromaDenoiseMode.MEDIUM -> .16f
            ChromaDenoiseMode.HIGH -> .22f
            ChromaDenoiseMode.VERY_HIGH, ChromaDenoiseMode.VERY_HIGH_LUMA -> .30f
            ChromaDenoiseMode.XHIGH_LUMA -> .34f
            else -> .22f
        }
        val w = bitmap.width; val h = bitmap.height
        // Cache original rows before writing them, so later pixels never sample filtered data.
        val rows = Array(radius * 2 + 1) { IntArray(w) }
        val rowIds = IntArray(rows.size) { -1 }
        val output = IntArray(w)
        fun yy(c: Int) = (.299f * ((c ushr 16) and 255) + .587f * ((c ushr 8) and 255) + .114f * (c and 255)) / 255f
        for (y in 0 until h) {
            for (sy in max(0, y - radius)..min(h - 1, y + radius)) {
                val slot = sy % rows.size
                if (rowIds[slot] != sy) {
                    bitmap.getPixels(rows[slot], 0, w, 0, sy, w, 1); rowIds[slot] = sy
                }
            }
            val centerRow = rows[y % rows.size]
            for (x in 0 until w) {
                val center = centerRow[x]; val luma = yy(center)
                var u = 0f; var v = 0f; var total = 0f
                for (dy in -radius..radius) for (dx in -radius..radius) {
                    val c = rows[(y + dy).coerceIn(0, h - 1) % rows.size][(x + dx).coerceIn(0, w - 1)]
                    val l = yy(c); val d = l - luma
                    val weight = exp(-(dx * dx + dy * dy) / (2f * radius * radius) - d * d / (2f * sigma * sigma))
                    u += (((c and 255) / 255f - l) / 1.772f) * weight
                    v += ((((c ushr 16) and 255) / 255f - l) / 1.402f) * weight
                    total += weight
                }
                val cu = ((center and 255) / 255f - luma) / 1.772f
                val cv = (((center ushr 16) and 255) / 255f - luma) / 1.402f
                u = cu + (u / total - cu) * strength
                v = cv + (v / total - cv) * strength
                if (luma < darkThreshold && darkThreshold > 0f) {
                    val lumaRetention = (luma / darkThreshold).coerceIn(0f, 1f)
                    val chromaRetention = 1f + (lumaRetention - 1f) * strength
                    u *= chromaRetention
                    v *= chromaRetention
                }
                fun channel(f: Float) = (f * 255).roundToInt().coerceIn(0, 255)
                output[x] = (center and -0x1000000) or (channel(luma + 1.402f * v) shl 16) or
                    (channel(luma - .344136f * u - .714136f * v) shl 8) or channel(luma + 1.772f * u)
            }
            bitmap.setPixels(output, 0, w, 0, y, w, 1)
        }
    }

    // CPU fallback uses the exact same spatial scales, integer-texel base filter, and
    // tone-curve math as the GLES path. Work on a small illumination guide; retain
    // full-size pixels and details during reconstruction.
    fun apply(bitmap: Bitmap, params: ToneMappingParams = ToneMappingParams.DEFAULT) {
        val scale = min(1f, GUIDE_SIZE.toFloat() / max(bitmap.width, bitmap.height))
        val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
        val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        val linearTable = FloatArray(256) { linear(it / 255f) }
        fun luminance(c: Int) = .2126f * linearTable[(c ushr 16) and 255] +
            .7152f * linearTable[(c ushr 8) and 255] + .0722f * linearTable[c and 255]
        val logs = FloatArray(w * h) { logLuma(luminance(pixels[it])) }
        val bases = FloatArray(w * h)
        val ambient = FloatArray(w * h)
        val localStep = max(1f, min(w, h) * .035f / 3f)
        val ambientStep = max(1f, min(w, h) * .18f / 3f)
        for (y in 0 until h) for (x in 0 until w) {
            val center = logs[y * w + x]
            var sum = 0f; var weight = 0f; var surround = 0f; var surroundWeight = 0f
            for (dy in -3..3) for (dx in -3..3) {
                val spatial = exp(-(dx * dx + dy * dy) / 8f)
                val i = (y + dy * localStep).roundToInt().coerceIn(0, h - 1) * w +
                    (x + dx * localStep).roundToInt().coerceIn(0, w - 1)
                val delta = logs[i] - center
                val bw = spatial * exp(-delta * delta / (2f * .9f * .9f))
                sum += logs[i] * bw; weight += bw
                val j = (y + dy * ambientStep).roundToInt().coerceIn(0, h - 1) * w +
                    (x + dx * ambientStep).roundToInt().coerceIn(0, w - 1)
                surround += logs[j] * spatial; surroundWeight += spatial
            }
            bases[y * w + x] = sum / weight
            ambient[y * w + x] = surround / surroundWeight
        }
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val c = row[x]
                val linR = linearTable[(c ushr 16) and 255]
                val linG = linearTable[(c ushr 8) and 255]
                val linB = linearTable[c and 255]
                val luma = .2126f * linR + .7152f * linG + .0722f * linB
                val l = logLuma(luma)
                val gx = (x + .5f) * w / bitmap.width - .5f
                val gy = (y + .5f) * h / bitmap.height - .5f
                val ix = floor(gx).toInt(); val iy = floor(gy).toInt()
                val fx = gx - ix; val fy = gy - iy
                var base = 0f; var total = 0f; var surrounding = 0f
                for (dy in 0..1) for (dx in 0..1) {
                    val i = (iy + dy).coerceIn(0, h - 1) * w + (ix + dx).coerceIn(0, w - 1)
                    val bilinear = (if (dx == 0) 1f - fx else fx) * (if (dy == 0) 1f - fy else fy)
                    val delta = l - logs[i]
                    val wt = bilinear * (exp(-delta * delta / .98f) + .00001f)
                    base += bases[i] * wt; total += wt
                    surrounding += ambient[i] * bilinear
                }
                val baseVal = base / total
                val stops = gainStops(l, baseVal, surrounding, params)
                val detail = (l - baseVal) * params.detailGain
                val totalStops = (baseVal + stops + detail) - l
                val gain = 2f.pow(totalStops)
                var r = linR * gain
                var g = linG * gain
                var b = linB * gain

                // Subtle shadow chroma moderation on heavy deep-shadow lifts prevents noisy color casts.
                if (params.shadowChromaModeration > 0f && stops > 0.6f && baseVal < log2(0.08f)) {
                    val liftT = smooth(0.6f, 2.0f, stops) * (1f - smooth(log2(0.01f), log2(0.08f), baseVal))
                    val desat = (params.shadowChromaModeration * liftT).coerceIn(0f, 0.25f)
                    val mappedLuma = .2126f * r + .7152f * g + .0722f * b
                    r += (mappedLuma - r) * desat
                    g += (mappedLuma - g) * desat
                    b += (mappedLuma - b) * desat
                }

                // Hue-preserving C1 soft-knee roll-off near peak white (avoids hard channel-clip kinks).
                val peak = max(r, max(g, b))
                if (peak > SOFT_CLIP_KNEE) {
                    val excess = peak - SOFT_CLIP_KNEE
                    val softPeak = SOFT_CLIP_KNEE + SOFT_CLIP_HEADROOM * (excess / (excess + SOFT_CLIP_HEADROOM))
                    val scalePeak = softPeak / peak
                    r *= scalePeak; g *= scalePeak; b *= scalePeak
                }

                row[x] = (c and -0x1000000) or
                    ((encoded(r) * 255).roundToInt().coerceIn(0, 255) shl 16) or
                    ((encoded(g) * 255).roundToInt().coerceIn(0, 255) shl 8) or
                    (encoded(b) * 255).roundToInt().coerceIn(0, 255)
            }
            bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
        }
    }
}
