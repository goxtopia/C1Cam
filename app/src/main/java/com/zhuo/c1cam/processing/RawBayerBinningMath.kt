package com.zhuo.c1cam.processing

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin, JVM-testable linear RAW 4-in-1 Bayer unpacking, Camera2 physics noise-map
 * encoding, tiled residual blending, and Adobe DNG-spec colorimetry (WB + ForwardMatrix/ColorMatrix
 * + highlight roll-off + sRGB OETF).
 *
 * Matches the Lyra v3 Hybrid-DiT (`528×528` static NPU) contract:
 * - Input: `rggb_sigma` float32 `[1, 5, H2, W2]` = `[R, G_r, G_b, B, sigma_norm]`, where RGGB is
 *   black-subtracted & white-normalized (unclipped, pre-WB) and `sigma_norm = clamp(ln(1 + 100*sigma)/3, 0, 1.5)`.
 * - Output: `binning_rgb_linear` float32 `[1, 3, H2, W2]` in pre-WB linear camera RGB.
 */
object RawBayerBinningMath {

    data class SensorNoiseProfile(
        /** Shot-noise slope S in Camera2 `SENSOR_NOISE_PROFILE` (`var = S * luma + O`). */
        val s: Float,
        /** Read-noise variance offset O in Camera2 `SENSOR_NOISE_PROFILE`. */
        val o: Float
    )

    enum class BayerCfaPattern(val camera2Code: Int) {
        RGGB(0),
        GRBG(1),
        GBRG(2),
        BGGR(3);

        companion object {
            fun fromCamera2Code(code: Int?): BayerCfaPattern? =
                entries.firstOrNull { it.camera2Code == code }
        }
    }

    data class PackedRggbFrame(
        val width: Int,
        val height: Int,
        /** CHW layout `[4, height, width]` in canonical `[R, G_r, G_b, B]` order. */
        val chw: FloatArray
    )

    data class TileSpec(
        val x0: Int,
        val y0: Int,
        val width: Int,
        val height: Int
    )

    data class BayerCropWindow(
        val x0: Int,
        val y0: Int,
        val width: Int,
        val height: Int
    )

    // Bradford-adapted CIE XYZ (D50) -> Linear sRGB (D65)
    private val XYZ_D50_TO_LINEAR_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f
    )

    private val BRADFORD_XYZ_TO_LMS = floatArrayOf(
        0.8951f, 0.2664f, -0.1614f,
        -0.7502f, 1.7135f, 0.0367f,
        0.0389f, -0.0685f, 1.0296f
    )

    private val BRADFORD_LMS_TO_XYZ = floatArrayOf(
        0.9869929f, -0.1470543f, 0.1599627f,
        0.4323053f, 0.5183603f, 0.0492912f,
        -0.0085287f, 0.0400428f, 0.9684867f
    )

    private val XYZ_D50_WHITE = floatArrayOf(0.96422f, 1.00000f, 0.82521f)

    private val IDENTITY_3X3 = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    private const val SRGB_LUT_SIZE = 4096
    private val LINEAR_TO_SRGB_LUT: IntArray = IntArray(SRGB_LUT_SIZE + 1) { index ->
        val linear = index.toFloat() / SRGB_LUT_SIZE.toFloat()
        val encoded = if (linear <= 0.0031308f) {
            12.92f * linear
        } else {
            1.055f * linear.pow(1f / 2.4f) - 0.055f
        }
        (encoded.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
    }

    /**
     * Maps Camera2 2×2 CFA black levels `[p00, p01, p10, p11]` (where `p00=(col=0,row=0)`,
     * `p01=(col=1,row=0)`, `p10=(col=0,row=1)`, `p11=(col=1,row=1)`) into canonical `[R, G_r, G_b, B]`.
     */
    fun mapCfaBlackLevelsToRggb(
        cfa: BayerCfaPattern,
        blackLevelCfa: FloatArray
    ): FloatArray {
        require(blackLevelCfa.size >= 4) { "blackLevelCfa must have at least 4 entries" }
        val p00 = blackLevelCfa[0]
        val p01 = blackLevelCfa[1]
        val p10 = blackLevelCfa[2]
        val p11 = blackLevelCfa[3]
        return when (cfa) {
            BayerCfaPattern.RGGB -> floatArrayOf(p00, p01, p10, p11)
            BayerCfaPattern.GRBG -> floatArrayOf(p01, p00, p11, p10)
            BayerCfaPattern.GBRG -> floatArrayOf(p10, p11, p00, p01)
            BayerCfaPattern.BGGR -> floatArrayOf(p11, p10, p01, p00)
        }
    }

    /**
     * Computes a centered 2×2-aligned Bayer-quad crop window for digital zoom ratios > 1
     * (e.g. XPAN focal lengths where Camera2 RAW remains uncropped full sensor).
     */
    fun computeZoomCropWindow(
        fullWidth2: Int,
        fullHeight2: Int,
        zoomRatio: Float
    ): BayerCropWindow {
        require(fullWidth2 > 0 && fullHeight2 > 0)
        if (!zoomRatio.isFinite() || zoomRatio <= 1.005f) {
            return BayerCropWindow(0, 0, fullWidth2, fullHeight2)
        }
        val cropW = (fullWidth2 / zoomRatio).roundToInt().coerceIn(1, fullWidth2)
        val cropH = (fullHeight2 / zoomRatio).roundToInt().coerceIn(1, fullHeight2)
        val x0 = ((fullWidth2 - cropW) / 2).coerceAtLeast(0)
        val y0 = ((fullHeight2 - cropH) / 2).coerceAtLeast(0)
        return BayerCropWindow(x0, y0, cropW, cropH)
    }

    /**
     * Unpacks a 16-bit unsigned little-endian Bayer `RAW_SENSOR` buffer into canonical
     * `[4, cropH2, cropW2]` CHW float32 `[R, G_r, G_b, B]`, unclipped pre-WB linear.
     */
    fun packBayer16ToCanonicalRggb(
        rawBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        cfa: BayerCfaPattern,
        blackLevelCfa: FloatArray,
        whiteLevel: Float,
        crop: BayerCropWindow = BayerCropWindow(0, 0, imageWidth / 2, imageHeight / 2)
    ): PackedRggbFrame {
        val fullW2 = imageWidth / 2
        val fullH2 = imageHeight / 2
        require(fullW2 > 0 && fullH2 > 0) { "Invalid Bayer dimensions ${imageWidth}x$imageHeight" }
        require(pixelStride >= 2) { "RAW_SENSOR pixelStride must be >= 2, got $pixelStride" }

        val x0 = crop.x0.coerceIn(0, fullW2 - 1)
        val y0 = crop.y0.coerceIn(0, fullH2 - 1)
        val outW = crop.width.coerceIn(1, fullW2 - x0)
        val outH = crop.height.coerceIn(1, fullH2 - y0)

        val bl = mapCfaBlackLevelsToRggb(cfa, blackLevelCfa)
        val invR = 1f / max(whiteLevel - bl[0], 1f)
        val invGr = 1f / max(whiteLevel - bl[1], 1f)
        val invGb = 1f / max(whiteLevel - bl[2], 1f)
        val invB = 1f / max(whiteLevel - bl[3], 1f)

        val blR = bl[0]
        val blGr = bl[1]
        val blGb = bl[2]
        val blB = bl[3]

        val planeSize = outW * outH
        val chw = FloatArray(4 * planeSize)
        val rOff = 0
        val grOff = planeSize
        val gbOff = 2 * planeSize
        val bOff = 3 * planeSize

        val dup = rawBuffer.duplicate()
        val limit = dup.limit()

        val rowBytes = ByteArray(rowStride)
        val rowBytesNext = ByteArray(rowStride)
        val minRowBytes = (x0 + outW) * 2 * pixelStride
        val useRowBulkRead = (dup.hasArray() || rowStride <= 65536) && rowStride >= minRowBytes

        for (y in 0 until outH) {
            val srcRow0 = (y0 + y) * 2
            val srcRow1 = srcRow0 + 1
            val byteRow0 = srcRow0 * rowStride
            val byteRow1 = srcRow1 * rowStride
            val outRowBase = y * outW

            if (useRowBulkRead && byteRow1 + minRowBytes <= limit) {
                val readLen = min(rowStride, limit - byteRow0)
                val readLen1 = min(rowStride, limit - byteRow1)
                dup.position(byteRow0)
                dup.get(rowBytes, 0, readLen)
                dup.position(byteRow1)
                dup.get(rowBytesNext, 0, readLen1)

                for (x in 0 until outW) {
                    val col0Byte = (x0 + x) * 2 * pixelStride
                    val col1Byte = col0Byte + pixelStride

                    val p00 = (rowBytes[col0Byte].toInt() and 0xFF) or
                        ((rowBytes[col0Byte + 1].toInt() and 0xFF) shl 8)
                    val p01 = (rowBytes[col1Byte].toInt() and 0xFF) or
                        ((rowBytes[col1Byte + 1].toInt() and 0xFF) shl 8)
                    val p10 = (rowBytesNext[col0Byte].toInt() and 0xFF) or
                        ((rowBytesNext[col0Byte + 1].toInt() and 0xFF) shl 8)
                    val p11 = (rowBytesNext[col1Byte].toInt() and 0xFF) or
                        ((rowBytesNext[col1Byte + 1].toInt() and 0xFF) shl 8)

                    val idx = outRowBase + x
                    assignCanonicalQuad(
                        chw, idx, rOff, grOff, gbOff, bOff, cfa,
                        p00, p01, p10, p11,
                        blR, blGr, blGb, blB,
                        invR, invGr, invGb, invB
                    )
                }
            } else {
                for (x in 0 until outW) {
                    val col0Byte = (x0 + x) * 2 * pixelStride
                    val col1Byte = col0Byte + pixelStride
                    val p00 = readU16Le(dup, byteRow0 + col0Byte, limit)
                    val p01 = readU16Le(dup, byteRow0 + col1Byte, limit)
                    val p10 = readU16Le(dup, byteRow1 + col0Byte, limit)
                    val p11 = readU16Le(dup, byteRow1 + col1Byte, limit)

                    val idx = outRowBase + x
                    assignCanonicalQuad(
                        chw, idx, rOff, grOff, gbOff, bOff, cfa,
                        p00, p01, p10, p11,
                        blR, blGr, blGb, blB,
                        invR, invGr, invGb, invB
                    )
                }
            }
        }
        return PackedRggbFrame(outW, outH, chw)
    }

    private fun readU16Le(buf: ByteBuffer, offset: Int, limit: Int): Int {
        if (offset < 0 || offset + 1 >= limit) return 0
        val lo = buf.get(offset).toInt() and 0xFF
        val hi = buf.get(offset + 1).toInt() and 0xFF
        return lo or (hi shl 8)
    }

    private fun assignCanonicalQuad(
        chw: FloatArray,
        idx: Int,
        rOff: Int,
        grOff: Int,
        gbOff: Int,
        bOff: Int,
        cfa: BayerCfaPattern,
        p00: Int,
        p01: Int,
        p10: Int,
        p11: Int,
        blR: Float,
        blGr: Float,
        blGb: Float,
        blB: Float,
        invR: Float,
        invGr: Float,
        invGb: Float,
        invB: Float
    ) {
        val r: Int
        val gr: Int
        val gb: Int
        val b: Int
        when (cfa) {
            BayerCfaPattern.RGGB -> {
                r = p00; gr = p01; gb = p10; b = p11
            }
            BayerCfaPattern.GRBG -> {
                gr = p00; r = p01; b = p10; gb = p11
            }
            BayerCfaPattern.GBRG -> {
                gb = p00; b = p01; r = p10; gr = p11
            }
            BayerCfaPattern.BGGR -> {
                b = p00; gb = p01; gr = p10; r = p11
            }
        }
        chw[rOff + idx] = (r - blR) * invR
        chw[grOff + idx] = (gr - blGr) * invGr
        chw[gbOff + idx] = (gb - blGb) * invGb
        chw[bOff + idx] = (b - blB) * invB
    }

    /** Computes exact algorithmic 4-in-1 floor RGB `[3, H, W]` = `[R, 0.5*(G_r + G_b), B]`. */
    fun computeFloorRgbChw(packed: PackedRggbFrame): FloatArray {
        val n = packed.width * packed.height
        val src = packed.chw
        val out = FloatArray(3 * n)
        System.arraycopy(src, 0, out, 0, n)
        val grBase = n
        val gbBase = 2 * n
        val bBase = 3 * n
        for (i in 0 until n) {
            out[n + i] = 0.5f * (src[grBase + i] + src[gbBase + i])
        }
        System.arraycopy(src, bBase, out, 2 * n, n)
        return out
    }

    /** Blends model prediction with algorithmic 4-in-1 floor: `floor + strength * (pred - floor)`. */
    fun blendResidualWithFloor(
        floorChw: FloatArray,
        predChw: FloatArray,
        strength: Float
    ): FloatArray {
        require(floorChw.size == predChw.size) { "floor/pred size mismatch" }
        val w = strength.coerceIn(0f, 1f)
        if (w <= 0f) return floorChw.copyOf()
        if (w >= 1f) return predChw.copyOf()
        val out = FloatArray(floorChw.size)
        for (i in floorChw.indices) {
            val f = floorChw[i]
            out[i] = f + w * (predChw[i] - f)
        }
        return out
    }

    /**
     * Decoupled Y-channel (luminance-only) texture & micro-grain retention from the pure 4-in-1
     * linear floor. Operates in white-balanced linear space so chroma differences `(R-G)` and `(B-G)`
     * remain bit-identically untouched (0% color noise leakage, 0% hue drift), with a gentle smooth
     * shadow taper `y / (y + 0.008)` that keeps pitch-black shadows free of harsh read-noise grit.
     */
    fun blendLumaDetailWithFloor(
        floorChw: FloatArray,
        denoisedChw: FloatArray,
        wbGains: FloatArray,
        lumaRetention: Float
    ): FloatArray {
        require(floorChw.size == denoisedChw.size && floorChw.size % 3 == 0) {
            "floor/denoised CHW RGB size mismatch"
        }
        val alpha = lumaRetention.coerceIn(0f, 1f)
        if (alpha <= 0f) return denoisedChw

        val gR = wbGains.getOrElse(0) { 1f }.coerceAtLeast(1e-4f)
        val gG = wbGains.getOrElse(1) { 1f }.coerceAtLeast(1e-4f)
        val gB = wbGains.getOrElse(2) { 1f }.coerceAtLeast(1e-4f)
        val invR = 1f / gR
        val invG = 1f / gG
        val invB = 1f / gB

        val n = floorChw.size / 3
        val gOff = n
        val bOff = 2 * n
        val out = FloatArray(floorChw.size)

        for (i in 0 until n) {
            val dR = denoisedChw[i]
            val dG = denoisedChw[gOff + i]
            val dB = denoisedChw[bOff + i]

            val yD = 0.2126f * (dR * gR) + 0.7152f * (dG * gG) + 0.0722f * (dB * gB)
            val yF = 0.2126f * (floorChw[i] * gR) +
                0.7152f * (floorChw[gOff + i] * gG) +
                0.0722f * (floorChw[bOff + i] * gB)

            val yPos = max(yD, 0f)
            val shadowTaper = yPos / (yPos + 0.008f)
            val deltaY = alpha * shadowTaper * (yF - yD)

            out[i] = dR + deltaY * invR
            out[gOff + i] = dG + deltaY * invG
            out[bOff + i] = dB + deltaY * invB
        }
        return out
    }

    /**
     * Builds an overlapping tile grid covering `[0, width) × [0, height)` completely.
     * Guarantees every interior seam overlaps by at least `overlap` pixels.
     */
    fun buildTilePlan(
        width: Int,
        height: Int,
        tileSize: Int = DEFAULT_TILE_SIZE,
        overlap: Int = DEFAULT_TILE_OVERLAP
    ): List<TileSpec> {
        require(width > 0 && height > 0)
        require(tileSize > overlap && overlap >= 0)
        val xs = buildAxisTileStarts(width, tileSize, overlap)
        val ys = buildAxisTileStarts(height, tileSize, overlap)
        val tiles = ArrayList<TileSpec>(xs.size * ys.size)
        for (y0 in ys) {
            val th = min(tileSize, height - y0)
            for (x0 in xs) {
                val tw = min(tileSize, width - x0)
                tiles.add(TileSpec(x0 = x0, y0 = y0, width = tw, height = th))
            }
        }
        return tiles
    }

    private fun buildAxisTileStarts(length: Int, tileSize: Int, overlap: Int): IntArray {
        if (length <= tileSize) return intArrayOf(0)
        val maxStep = tileSize - overlap
        val tileCount = ((length - tileSize + maxStep - 1) / maxStep) + 1
        if (tileCount <= 1) return intArrayOf(0)
        val span = (length - tileSize).toDouble()
        val denom = (tileCount - 1).toDouble()
        return IntArray(tileCount) { i ->
            (i * span / denom).roundToInt().coerceIn(0, length - tileSize)
        }
    }

    /** Extracts a `[4, tile.height, tile.width]` contiguous CHW tensor slice for ONNX inference. */
    fun extractTileChw(frame: PackedRggbFrame, tile: TileSpec): FloatArray {
        val srcW = frame.width
        val srcPlane = srcW * frame.height
        val dstW = tile.width
        val dstH = tile.height
        val dstPlane = dstW * dstH
        val out = FloatArray(4 * dstPlane)
        val src = frame.chw
        for (c in 0 until 4) {
            val srcC = c * srcPlane
            val dstC = c * dstPlane
            for (y in 0 until dstH) {
                val srcRow = srcC + (tile.y0 + y) * srcW + tile.x0
                val dstRow = dstC + y * dstW
                System.arraycopy(src, srcRow, out, dstRow, dstW)
            }
        }
        return out
    }

    /**
     * Extracts a tile into a fixed `[4, targetHeight, targetWidth]` buffer (for static-shape
     * NPU execution such as Qualcomm QNN HTP), edge-replicating if the tile is smaller than
     * the static model dimensions.
     */
    fun extractPaddedTileChw(
        frame: PackedRggbFrame,
        tile: TileSpec,
        targetWidth: Int = DEFAULT_TILE_SIZE,
        targetHeight: Int = DEFAULT_TILE_SIZE
    ): FloatArray {
        if (tile.width == targetWidth && tile.height == targetHeight) {
            return extractTileChw(frame, tile)
        }
        require(tile.width <= targetWidth && tile.height <= targetHeight) {
            "Tile ${tile.width}x${tile.height} exceeds static target ${targetWidth}x$targetHeight"
        }
        val srcW = frame.width
        val srcPlane = srcW * frame.height
        val dstPlane = targetWidth * targetHeight
        val out = FloatArray(4 * dstPlane)
        val src = frame.chw
        val maxLocalX = tile.width - 1
        val maxLocalY = tile.height - 1

        for (c in 0 until 4) {
            val srcC = c * srcPlane
            val dstC = c * dstPlane
            for (y in 0 until targetHeight) {
                val sy = tile.y0 + min(y, maxLocalY)
                val srcRowBase = srcC + sy * srcW + tile.x0
                val dstRowBase = dstC + y * targetWidth
                System.arraycopy(src, srcRowBase, out, dstRowBase, tile.width)
                if (tile.width < targetWidth) {
                    val edgeVal = src[srcRowBase + maxLocalX]
                    for (x in tile.width until targetWidth) {
                        out[dstRowBase + x] = edgeVal
                    }
                }
            }
        }
        return out
    }

    /**
     * Exact log-compressed noise-level encoding shared with Lyra v3 Hybrid-DiT training:
     * `clamp(ln(1 + 100 * max(sigmaLinear, 0)) / 3.0, 0.0, 1.5)`.
     */
    fun encodeSigmaNorm(sigmaLinear: Float): Float {
        if (!sigmaLinear.isFinite() || sigmaLinear <= 0f) return 0f
        return (ln(1.0 + 100.0 * sigmaLinear.toDouble()) / 3.0).toFloat().coerceIn(0f, 1.5f)
    }

    /**
     * Separable O(W*H) 2D box blur with clamp-to-edge boundaries.
     * Used for fast `5×5` noisy-luma smoothing and `17×17` blind noise estimation on CPU (~2-4 ms).
     */
    internal fun boxBlurSeparable(
        src: FloatArray,
        width: Int,
        height: Int,
        radius: Int
    ): FloatArray {
        val n = width * height
        if (radius <= 0 || n == 0) return src.copyOf()
        val kSize = 2 * radius + 1
        val invK = 1f / kSize.toFloat()
        val tmp = FloatArray(n)
        val dst = FloatArray(n)

        // Horizontal pass
        for (y in 0 until height) {
            val row = y * width
            var sum = src[row] * (radius + 1)
            for (k in 1..radius) {
                sum += src[row + min(k, width - 1)]
            }
            for (x in 0 until width) {
                tmp[row + x] = sum * invK
                val removeX = max(x - radius, 0)
                val addX = min(x + radius + 1, width - 1)
                sum += src[row + addX] - src[row + removeX]
            }
        }

        // Vertical pass
        for (x in 0 until width) {
            var sum = tmp[x] * (radius + 1)
            for (k in 1..radius) {
                sum += tmp[min(k, height - 1) * width + x]
            }
            for (y in 0 until height) {
                dst[y * width + x] = sum * invK
                val removeY = max(y - radius, 0)
                val addY = min(y + radius + 1, height - 1)
                sum += tmp[addY * width + x] - tmp[removeY * width + x]
            }
        }
        return dst
    }

    /**
     * Computes the per-pixel channel-5 `sigma_norm` map `[height * width]` for Lyra v3 Hybrid-DiT:
     * - When Camera2 `SENSOR_NOISE_PROFILE` (`S`, `O`) is available, computes heteroscedastic
     *   `sqrt(S * smooth_luma + O_eff)` matching the exact training contract. If a device HAL
     *   reports `O == 0` (observed on Samsung Galaxy Z Fold 6 DNGs), estimates a dark-shadow
     *   read-noise variance floor from `|G_r - G_b| / sqrt(2)`.
     * - On true Bayer frames (`|G_r - G_b| > 0`), empirically self-calibrates the HAL noise
     *   profile against measured pixel-level Bayer noise (`median(blind_true / phys_lin)` clamped
     *   to `[0.15, 1.10]` plus a per-pixel `1.35×` cap). This protects against HALs such as
     *   50MP->12MP Tetra-binned sensors that report pre-binning single-photosite `S` (~2.6×
     *   inflated variance), which otherwise pushes DiT `AdaLN-Zero` into hallucinating blue
     *   dark-tile color shifts at high ISO.
     * - When `noiseProfile == null`, falls back cleanly to blind `|G_r - G_b| / sqrt(2)` (or `3×3`
     *   spatial high-pass MAD if `G_r == G_b` on Linear DNGs) smoothed over `17×17` × `1.4826`.
     */
    fun computeSigmaNormMap(
        packed: PackedRggbFrame,
        noiseProfile: SensorNoiseProfile?
    ): FloatArray {
        val w = packed.width
        val h = packed.height
        val n = w * h
        val src = packed.chw
        val grBase = n
        val gbBase = 2 * n

        val gAvg = FloatArray(n)
        val gDiff = FloatArray(n)
        var diffSum = 0.0
        for (i in 0 until n) {
            val gr = src[grBase + i]
            val gb = src[gbBase + i]
            gAvg[i] = 0.5f * (gr + gb)
            val d = abs(gr - gb) * 0.70710678f
            gDiff[i] = d
            diffSum += d.toDouble()
        }
        val isLinearDng = (diffSum / max(n, 1)) < 1e-5

        val hasPhysics = noiseProfile != null &&
            noiseProfile.s.isFinite() && noiseProfile.o.isFinite() &&
            (noiseProfile.s > 1e-9f || noiseProfile.o > 1e-9f)

        if (hasPhysics) {
            val np = noiseProfile!!
            val s = np.s.coerceIn(0f, 0.25f)
            var o = np.o.coerceIn(0f, 0.05f)
            val smoothLuma = boxBlurSeparable(gAvg, w, h, radius = 2)

            // Guard HALs that report O == 0 (e.g. Fold 6): estimate dark-shadow read variance floor
            // from subsampled |Gr - Gb| / sqrt(2) on low-luma pixels.
            if (o < 1e-7f) {
                var darkDiffSum = 0.0
                var darkCount = 0
                val stride = max(1, n / 8192)
                var i = 0
                while (i < n) {
                    val l = smoothLuma[i]
                    if (l < 0.06f) {
                        darkDiffSum += gDiff[i].toDouble()
                        darkCount++
                    }
                    i += stride
                }
                if (darkCount >= 16) {
                    // Mean(|N(0, sigma)|) = sigma * sqrt(2 / pi) => sigma ~= 1.2533 * mean(|diff|)
                    val estSigma = (1.2533 * (darkDiffSum / darkCount)).toFloat().coerceIn(0f, 0.03f)
                    val darkVar = estSigma * estSigma
                    o = (darkVar * 0.5f).coerceIn(1e-7f, 1e-3f)
                } else {
                    o = 1e-6f
                }
            }

            if (!isLinearDng) {
                // Empirical Bayer noise map: unbiased Gaussian std = sqrt(pi / 2) * E[|Gr - Gb| / sqrt(2)]
                val blindSmoothed = boxBlurSeparable(gDiff, w, h, radius = 8)
                val stride = max(1, n / 4096)
                val ratios = FloatArray(min(n, 4096) + 4)
                var rCount = 0
                var idx = 0
                while (idx < n && rCount < ratios.size) {
                    val luma = smoothLuma[idx]
                    if (luma in -0.05f..0.85f) {
                        val phys = sqrt(max(s * luma.coerceAtLeast(0f) + o, 1e-8f))
                        if (phys > 1e-4f) {
                            ratios[rCount++] = (blindSmoothed[idx] * 1.2533f) / phys
                        }
                    }
                    idx += stride
                }
                val calScale = if (rCount >= 16) {
                    ratios.sort(0, rCount)
                    ratios[rCount / 2].coerceIn(0.15f, 1.10f)
                } else {
                    1f
                }

                val out = FloatArray(n)
                for (i in 0 until n) {
                    val luma = smoothLuma[i].coerceIn(0f, 1f)
                    val physCal = sqrt(max(s * luma + o, 1e-8f)) * calScale
                    val empCap = blindSmoothed[i] * 1.2533f * 1.35f
                    val sigmaLin = min(physCal, max(empCap, 1e-4f)).coerceIn(0f, 0.5f)
                    out[i] = encodeSigmaNorm(sigmaLin)
                }
                return out
            }

            val out = FloatArray(n)
            for (i in 0 until n) {
                val luma = smoothLuma[i].coerceIn(0f, 1f)
                val sigmaLin = sqrt(max(s * luma + o, 1e-8f)).coerceIn(0f, 0.5f)
                out[i] = encodeSigmaNorm(sigmaLin)
            }
            return out
        }

        // Blind fallback: exact match to PyTorch estimate_noise_map_torch()
        val rawSigma = if (isLinearDng) {
            val blur3 = boxBlurSeparable(gAvg, w, h, radius = 1)
            FloatArray(n) { i -> abs(gAvg[i] - blur3[i]) * 1.15f }
        } else {
            gDiff
        }
        val smoothed = boxBlurSeparable(rawSigma, w, h, radius = 8)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val sigmaLin = (smoothed[i] * 1.4826f).coerceIn(0f, 0.5f)
            out[i] = encodeSigmaNorm(sigmaLin)
        }
        return out
    }

    /**
     * Extracts a 5-channel `[5, targetHeight, targetWidth]` static tile `[R, G_r, G_b, B, sigma_norm]`
     * for Lyra v3 Hybrid-DiT NPU/CPU inference, edge-replicating if the tile is smaller than static size.
     * Pass a reusable `dstBuffer` (`5 * targetWidth * targetHeight`) to avoid per-tile GC churn.
     */
    fun extractPaddedTile5Chw(
        frame: PackedRggbFrame,
        sigmaNormMap: FloatArray,
        tile: TileSpec,
        targetWidth: Int = DEFAULT_TILE_SIZE,
        targetHeight: Int = DEFAULT_TILE_SIZE,
        dstBuffer: FloatArray? = null
    ): FloatArray {
        val srcW = frame.width
        val srcPlane = srcW * frame.height
        require(sigmaNormMap.size >= srcPlane) { "sigmaNormMap too small for ${frame.width}x${frame.height}" }
        require(tile.width <= targetWidth && tile.height <= targetHeight) {
            "Tile ${tile.width}x${tile.height} exceeds static target ${targetWidth}x$targetHeight"
        }
        val dstPlane = targetWidth * targetHeight
        val out = if (dstBuffer != null && dstBuffer.size == 5 * dstPlane) {
            dstBuffer
        } else {
            FloatArray(5 * dstPlane)
        }
        val src = frame.chw
        val exact = (tile.width == targetWidth && tile.height == targetHeight)
        val maxLocalX = tile.width - 1
        val maxLocalY = tile.height - 1

        // Channels 0..3: canonical [R, G_r, G_b, B]
        for (c in 0 until 4) {
            val srcC = c * srcPlane
            val dstC = c * dstPlane
            if (exact) {
                for (y in 0 until targetHeight) {
                    System.arraycopy(src, srcC + (tile.y0 + y) * srcW + tile.x0, out, dstC + y * targetWidth, targetWidth)
                }
            } else {
                for (y in 0 until targetHeight) {
                    val sy = tile.y0 + min(y, maxLocalY)
                    val srcRowBase = srcC + sy * srcW + tile.x0
                    val dstRowBase = dstC + y * targetWidth
                    System.arraycopy(src, srcRowBase, out, dstRowBase, tile.width)
                    if (tile.width < targetWidth) {
                        val edgeVal = src[srcRowBase + maxLocalX]
                        for (x in tile.width until targetWidth) out[dstRowBase + x] = edgeVal
                    }
                }
            }
        }

        // Channel 4: sigma_norm
        val sigDstBase = 4 * dstPlane
        if (exact) {
            for (y in 0 until targetHeight) {
                System.arraycopy(sigmaNormMap, (tile.y0 + y) * srcW + tile.x0, out, sigDstBase + y * targetWidth, targetWidth)
            }
        } else {
            for (y in 0 until targetHeight) {
                val sy = tile.y0 + min(y, maxLocalY)
                val srcRowBase = sy * srcW + tile.x0
                val dstRowBase = sigDstBase + y * targetWidth
                System.arraycopy(sigmaNormMap, srcRowBase, out, dstRowBase, tile.width)
                if (tile.width < targetWidth) {
                    val edgeVal = sigmaNormMap[srcRowBase + maxLocalX]
                    for (x in tile.width until targetWidth) out[dstRowBase + x] = edgeVal
                }
            }
        }
        return out
    }

    /** Crops a static `[3, paddedHeight, paddedWidth]` RGB tile back to `[3, outHeight, outWidth]`. */
    fun cropTileRgbChw(
        paddedRgbChw: FloatArray,
        paddedWidth: Int,
        paddedHeight: Int,
        outWidth: Int,
        outHeight: Int
    ): FloatArray {
        if (paddedWidth == outWidth && paddedHeight == outHeight) return paddedRgbChw
        val srcPlane = paddedWidth * paddedHeight
        val dstPlane = outWidth * outHeight
        val out = FloatArray(3 * dstPlane)
        for (c in 0 until 3) {
            val srcC = c * srcPlane
            val dstC = c * dstPlane
            for (y in 0 until outHeight) {
                System.arraycopy(
                    paddedRgbChw,
                    srcC + y * paddedWidth,
                    out,
                    dstC + y * outWidth,
                    outWidth
                )
            }
        }
        return out
    }

    /**
     * Smooth raised-cosine ramp along interior overlapping edges using explicit start/end overlap widths
     * so evenly distributed tile grids blend across their full actual overlap strip.
     */
    fun computeTileAxisWeights(
        length: Int,
        overlapStart: Int,
        overlapEnd: Int
    ): FloatArray {
        val weights = FloatArray(length) { 1f }
        if (length <= 1) return weights
        if (overlapStart > 0) {
            val ramp = min(overlapStart, length / 2).coerceAtLeast(1)
            for (i in 0 until ramp) {
                val t = (i + 0.5) / ramp.toDouble()
                weights[i] = (0.5 - 0.5 * cos(PI * t)).toFloat().coerceAtLeast(1e-4f)
            }
        }
        if (overlapEnd > 0) {
            val ramp = min(overlapEnd, length / 2).coerceAtLeast(1)
            for (i in 0 until ramp) {
                val t = (i + 0.5) / ramp.toDouble()
                val w = (0.5 - 0.5 * cos(PI * t)).toFloat().coerceAtLeast(1e-4f)
                val idx = length - 1 - i
                weights[idx] = min(weights[idx], w)
            }
        }
        return weights
    }

    /**
     * Smooth raised-cosine ramp along interior overlapping edges so tiled outputs blend
     * without seams while outer image boundaries stay at full weight `1.0`.
     */
    fun computeTileAxisWeights(
        length: Int,
        hasStartNeighbor: Boolean,
        hasEndNeighbor: Boolean,
        overlap: Int
    ): FloatArray = computeTileAxisWeights(
        length = length,
        overlapStart = if (hasStartNeighbor) overlap else 0,
        overlapEnd = if (hasEndNeighbor) overlap else 0
    )

    /**
     * Anchors a single tile's per-channel linear mean to the physically unbiased 4-in-1 Bayer floor
     * using an **unbiased denoised mask** (`pred < 0.70`, fallback `< 0.85`). Conditioning on the
     * denoised prediction rather than the noisy floor avoids one-sided truncation bias near clipped
     * highlights (such as backlit sun slits).
     */
    fun anchorTileMeanToFloorInPlace(
        tileRgbChw: FloatArray,
        fullFloorChw: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        tile: TileSpec
    ) {
        val tw = tile.width
        val th = tile.height
        val tilePlane = tw * th
        val framePlane = frameWidth * frameHeight
        require(tileRgbChw.size >= 3 * tilePlane) { "tileRgbChw too small for ${tw}x$th" }
        require(fullFloorChw.size >= 3 * framePlane) { "fullFloorChw too small for ${frameWidth}x$frameHeight" }

        for (c in 0 until 3) {
            val tileOff = c * tilePlane
            val frameOff = c * framePlane
            val meanFloorMinusPred = computeUnbiasedFloorMinusPredMean(
                tilePred = tileRgbChw,
                tileOff = tileOff,
                tw = tw,
                th = th,
                fullFloor = fullFloorChw,
                frameOff = frameOff,
                frameWidth = frameWidth,
                tileX0 = tile.x0,
                tileY0 = tile.y0
            )
            if (meanFloorMinusPred != null && abs(meanFloorMinusPred) > 1e-7f) {
                val end = tileOff + tilePlane
                for (i in tileOff until end) {
                    tileRgbChw[i] += meanFloorMinusPred
                }
            }
        }
    }

    private fun computeUnbiasedFloorMinusPredMean(
        tilePred: FloatArray,
        tileOff: Int,
        tw: Int,
        th: Int,
        fullFloor: FloatArray,
        frameOff: Int,
        frameWidth: Int,
        tileX0: Int,
        tileY0: Int
    ): Float? {
        for (thresh in floatArrayOf(0.70f, 0.85f)) {
            var sum = 0.0
            var count = 0
            for (y in 0 until th) {
                val fRow = frameOff + (tileY0 + y) * frameWidth + tileX0
                val tRow = tileOff + y * tw
                for (x in 0 until tw) {
                    val p = tilePred[tRow + x]
                    if (p < thresh) {
                        val diff = (fullFloor[fRow + x] - p).coerceIn(-0.12f, 0.12f)
                        sum += diff.toDouble()
                        count++
                    }
                }
            }
            if (count >= 64) {
                val mean = (sum / count).toFloat()
                return if (mean.isFinite()) mean else null
            }
        }
        return null
    }

    /**
     * Global seam-consistent 4-corner bilinear offset alignment across an overlapping tile grid.
     *
     * Solves a tiny `4*T × 4*T` (`48×48` for 12 tiles, `< 0.3 ms`) least-squares system per RGB
     * channel that simultaneously:
     * 1. Matches adjacent tiles smoothly across 3 segments of every horizontal and vertical overlap
     *    strip (`seamWeight`), eliminating visible warm/cool tile steps even on extreme backlit gray
     *    gradients where one tile contains a dark curtain or blazing sun slit.
     * 2. Anchors each tile's unbiased non-clipped mean (`pred < 0.70`) to the physical 4-in-1 floor
     *    (`floorWeight`), preventing ultra-high-ISO dark-tile blue drift.
     * 3. Keeps each tile's internal offset plane smoothly varying (`smoothWeight`) with zero noise
     *    leakage or patchiness.
     */
    fun alignTilesSeamConsistentBilinearInPlace(
        tiles: List<TileSpec>,
        tileRgbList: List<FloatArray>,
        fullFloorChw: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        seamWeight: Double = 50.0,
        floorWeight: Double = 1.0,
        smoothWeight: Double = 8.0
    ) {
        require(tiles.size == tileRgbList.size) { "tiles/tileRgbList size mismatch" }
        if (tiles.isEmpty()) return
        if (tiles.size == 1) {
            anchorTileMeanToFloorInPlace(tileRgbList[0], fullFloorChw, frameWidth, frameHeight, tiles[0])
            return
        }

        val xs = tiles.map { it.x0 }.distinct().sorted().toIntArray()
        val ys = tiles.map { it.y0 }.distinct().sorted().toIntArray()
        val rows = ys.size
        val cols = xs.size
        if (rows * cols != tiles.size) {
            for (i in tiles.indices) {
                anchorTileMeanToFloorInPlace(tileRgbList[i], fullFloorChw, frameWidth, frameHeight, tiles[i])
            }
            return
        }

        val gridIdx = IntArray(rows * cols) { -1 }
        for (i in tiles.indices) {
            val t = tiles[i]
            val ri = ys.indexOf(t.y0)
            val ci = xs.indexOf(t.x0)
            if (ri < 0 || ci < 0) return
            gridIdx[ri * cols + ci] = i
        }
        if (gridIdx.any { it < 0 }) return

        val nVars = rows * cols * 4
        val framePlane = frameWidth * frameHeight
        val aMat = DoubleArray(nVars * nVars)
        val bVec = DoubleArray(nVars)
        val idxTmp = IntArray(4)
        val coefTmp = DoubleArray(4)

        fun addEquation(count: Int, rhs: Double, weight: Double) {
            for (p in 0 until count) {
                val i1 = idxTmp[p]
                val c1 = coefTmp[p]
                bVec[i1] += weight * c1 * rhs
                val rowOff = i1 * nVars
                for (q in 0 until count) {
                    aMat[rowOff + idxTmp[q]] += weight * c1 * coefTmp[q]
                }
            }
        }

        for (ch in 0 until 3) {
            aMat.fill(0.0)
            bVec.fill(0.0)
            val frameOff = ch * framePlane

            // 1. Per-tile unbiased floor mean anchor + intra-tile smoothness
            for (ri in 0 until rows) {
                for (ci in 0 until cols) {
                    val tIdx = gridIdx[ri * cols + ci]
                    val tile = tiles[tIdx]
                    val tilePlane = tile.width * tile.height
                    val base = (ri * cols + ci) * 4
                    val meanDiff = computeUnbiasedFloorMinusPredMean(
                        tilePred = tileRgbList[tIdx],
                        tileOff = ch * tilePlane,
                        tw = tile.width,
                        th = tile.height,
                        fullFloor = fullFloorChw,
                        frameOff = frameOff,
                        frameWidth = frameWidth,
                        tileX0 = tile.x0,
                        tileY0 = tile.y0
                    )
                    if (meanDiff != null) {
                        idxTmp[0] = base; idxTmp[1] = base + 1; idxTmp[2] = base + 2; idxTmp[3] = base + 3
                        coefTmp[0] = 0.25; coefTmp[1] = 0.25; coefTmp[2] = 0.25; coefTmp[3] = 0.25
                        addEquation(4, meanDiff.toDouble(), floorWeight)
                    }
                    // Smoothness edges: (0,1), (2,3), (0,2), (1,3)
                    val pairs = intArrayOf(0, 1, 2, 3, 0, 2, 1, 3)
                    var k = 0
                    while (k < 8) {
                        idxTmp[0] = base + pairs[k]
                        idxTmp[1] = base + pairs[k + 1]
                        coefTmp[0] = 1.0
                        coefTmp[1] = -1.0
                        addEquation(2, 0.0, smoothWeight)
                        k += 2
                    }
                }
            }

            // 2. Horizontal neighbor overlaps (vertical seams, 3 vertical segments each)
            for (ri in 0 until rows) {
                for (ci in 0 until cols - 1) {
                    val idxL = gridIdx[ri * cols + ci]
                    val idxR = gridIdx[ri * cols + ci + 1]
                    val tL = tiles[idxL]
                    val tR = tiles[idxR]
                    val ov = (tL.x0 + tL.width) - tR.x0
                    val th = min(tL.height, tR.height)
                    if (ov <= 0 || th <= 0) continue

                    val pL = tileRgbList[idxL]
                    val pR = tileRgbList[idxR]
                    val offL = ch * (tL.width * tL.height)
                    val offR = ch * (tR.width * tR.height)
                    val xStartL = tL.width - ov
                    val bL = (ri * cols + ci) * 4
                    val bR = (ri * cols + ci + 1) * 4
                    val segH = max(1, th / 3)

                    for (s in 0 until 3) {
                        val ya = s * segH
                        val yb = if (s == 2) th else min(th, (s + 1) * segH)
                        if (yb <= ya) continue
                        var sum = 0.0
                        var cnt = 0
                        for (y in ya until yb) {
                            val rowL = offL + y * tL.width + xStartL
                            val rowR = offR + y * tR.width
                            for (x in 0 until ov) {
                                val vL = pL[rowL + x]
                                val vR = pR[rowR + x]
                                if (vL < 0.85f && vR < 0.85f) {
                                    sum += (vR - vL).coerceIn(-0.10f, 0.10f).toDouble()
                                    cnt++
                                }
                            }
                        }
                        if (cnt >= 32) {
                            val vc = (ya + yb) / (2.0 * th)
                            idxTmp[0] = bL + 1; coefTmp[0] = 1.0 - vc
                            idxTmp[1] = bL + 3; coefTmp[1] = vc
                            idxTmp[2] = bR + 0; coefTmp[2] = -(1.0 - vc)
                            idxTmp[3] = bR + 2; coefTmp[3] = -vc
                            addEquation(4, sum / cnt, seamWeight)
                        }
                    }
                }
            }

            // 3. Vertical neighbor overlaps (horizontal seams, 3 horizontal segments each)
            for (ri in 0 until rows - 1) {
                for (ci in 0 until cols) {
                    val idxT = gridIdx[ri * cols + ci]
                    val idxB = gridIdx[(ri + 1) * cols + ci]
                    val tT = tiles[idxT]
                    val tB = tiles[idxB]
                    val ov = (tT.y0 + tT.height) - tB.y0
                    val tw = min(tT.width, tB.width)
                    if (ov <= 0 || tw <= 0) continue

                    val pT = tileRgbList[idxT]
                    val pB = tileRgbList[idxB]
                    val offT = ch * (tT.width * tT.height)
                    val offB = ch * (tB.width * tB.height)
                    val yStartT = tT.height - ov
                    val bT = (ri * cols + ci) * 4
                    val bB = ((ri + 1) * cols + ci) * 4
                    val segW = max(1, tw / 3)

                    for (s in 0 until 3) {
                        val xa = s * segW
                        val xb = if (s == 2) tw else min(tw, (s + 1) * segW)
                        if (xb <= xa) continue
                        var sum = 0.0
                        var cnt = 0
                        for (y in 0 until ov) {
                            val rowT = offT + (yStartT + y) * tT.width
                            val rowB = offB + y * tB.width
                            for (x in xa until xb) {
                                val vT = pT[rowT + x]
                                val vB = pB[rowB + x]
                                if (vT < 0.85f && vB < 0.85f) {
                                    sum += (vB - vT).coerceIn(-0.10f, 0.10f).toDouble()
                                    cnt++
                                }
                            }
                        }
                        if (cnt >= 32) {
                            val uc = (xa + xb) / (2.0 * tw)
                            idxTmp[0] = bT + 2; coefTmp[0] = 1.0 - uc
                            idxTmp[1] = bT + 3; coefTmp[1] = uc
                            idxTmp[2] = bB + 0; coefTmp[2] = -(1.0 - uc)
                            idxTmp[3] = bB + 1; coefTmp[3] = -uc
                            addEquation(4, sum / cnt, seamWeight)
                        }
                    }
                }
            }

            // Tiny ridge for guaranteed numerical stability
            for (i in 0 until nVars) {
                aMat[i * nVars + i] += 1e-8
            }
            val sol = solveLinearSystem(aMat, bVec, nVars) ?: continue
            if (sol.any { !it.isFinite() || abs(it) > 0.15 }) continue

            // Apply smooth bilinear offset plane to every tile for this channel
            for (ri in 0 until rows) {
                for (ci in 0 until cols) {
                    val tIdx = gridIdx[ri * cols + ci]
                    val tile = tiles[tIdx]
                    val tw = tile.width
                    val th = tile.height
                    val base = (ri * cols + ci) * 4
                    val o00 = sol[base].toFloat()
                    val o10 = sol[base + 1].toFloat()
                    val o01 = sol[base + 2].toFloat()
                    val o11 = sol[base + 3].toFloat()
                    val buf = tileRgbList[tIdx]
                    val chOff = ch * (tw * th)
                    val invW = if (tw > 1) 1f / (tw - 1).toFloat() else 0f
                    val invH = if (th > 1) 1f / (th - 1).toFloat() else 0f
                    for (y in 0 until th) {
                        val v = y * invH
                        val leftVal = o00 + (o01 - o00) * v
                        val rightVal = o10 + (o11 - o10) * v
                        val slopeX = (rightVal - leftVal) * invW
                        val rowOff = chOff + y * tw
                        for (x in 0 until tw) {
                            buf[rowOff + x] += leftVal + slopeX * x
                        }
                    }
                }
            }
        }
    }

    private fun solveLinearSystem(a: DoubleArray, b: DoubleArray, n: Int): DoubleArray? {
        val m = a.copyOf()
        val rhs = b.copyOf()
        for (col in 0 until n) {
            var pivotRow = col
            var maxAbs = abs(m[col * n + col])
            for (row in col + 1 until n) {
                val v = abs(m[row * n + col])
                if (v > maxAbs) {
                    maxAbs = v
                    pivotRow = row
                }
            }
            if (!maxAbs.isFinite() || maxAbs < 1e-12) return null
            if (pivotRow != col) {
                val r1 = col * n
                val r2 = pivotRow * n
                for (k in col until n) {
                    val tmp = m[r1 + k]
                    m[r1 + k] = m[r2 + k]
                    m[r2 + k] = tmp
                }
                val tmpR = rhs[col]
                rhs[col] = rhs[pivotRow]
                rhs[pivotRow] = tmpR
            }
            val diag = m[col * n + col]
            val invDiag = 1.0 / diag
            val pivOff = col * n
            for (row in col + 1 until n) {
                val rowOff = row * n
                val factor = m[rowOff + col] * invDiag
                if (factor == 0.0) continue
                m[rowOff + col] = 0.0
                for (k in col + 1 until n) {
                    m[rowOff + k] -= factor * m[pivOff + k]
                }
                rhs[row] -= factor * rhs[col]
            }
        }
        val x = DoubleArray(n)
        for (row in n - 1 downTo 0) {
            val rowOff = row * n
            var sum = rhs[row]
            for (k in row + 1 until n) {
                sum -= m[rowOff + k] * x[k]
            }
            x[row] = sum / m[rowOff + row]
        }
        return x
    }

    /** Accumulates a `[3, tile.height, tile.width]` RGB tile with explicit per-side overlap widths. */
    fun accumulateWeightedTile(
        accumChw: FloatArray,
        weightMap: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        tile: TileSpec,
        tileRgbChw: FloatArray,
        overlapLeft: Int,
        overlapRight: Int,
        overlapTop: Int,
        overlapBottom: Int
    ) {
        val wx = computeTileAxisWeights(tile.width, overlapLeft, overlapRight)
        val wy = computeTileAxisWeights(tile.height, overlapTop, overlapBottom)
        val framePlane = frameWidth * frameHeight
        val tilePlane = tile.width * tile.height

        for (y in 0 until tile.height) {
            val weightY = wy[y]
            val dstRowBase = (tile.y0 + y) * frameWidth + tile.x0
            val srcRowBase = y * tile.width
            for (x in 0 until tile.width) {
                val w = weightY * wx[x]
                val dstIdx = dstRowBase + x
                val srcIdx = srcRowBase + x
                weightMap[dstIdx] += w
                accumChw[dstIdx] += w * tileRgbChw[srcIdx]
                accumChw[framePlane + dstIdx] += w * tileRgbChw[tilePlane + srcIdx]
                accumChw[2 * framePlane + dstIdx] += w * tileRgbChw[2 * tilePlane + srcIdx]
            }
        }
    }

    /** Accumulates a `[3, tile.height, tile.width]` RGB tile into the full-frame buffer. */
    fun accumulateWeightedTile(
        accumChw: FloatArray,
        weightMap: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        tile: TileSpec,
        tileRgbChw: FloatArray,
        overlap: Int
    ) {
        accumulateWeightedTile(
            accumChw = accumChw,
            weightMap = weightMap,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            tile = tile,
            tileRgbChw = tileRgbChw,
            overlapLeft = if (tile.x0 > 0) overlap else 0,
            overlapRight = if (tile.x0 + tile.width < frameWidth) overlap else 0,
            overlapTop = if (tile.y0 > 0) overlap else 0,
            overlapBottom = if (tile.y0 + tile.height < frameHeight) overlap else 0
        )
    }

    /** Divides accumulated weighted RGB channels by their per-pixel weight sum in-place. */
    fun normalizeAccumulatedRgbInPlace(
        accumChw: FloatArray,
        weightMap: FloatArray,
        pixelCount: Int
    ) {
        val plane1 = pixelCount
        val plane2 = 2 * pixelCount
        for (i in 0 until pixelCount) {
            val w = weightMap[i]
            if (w > 1e-6f) {
                val inv = 1f / w
                accumChw[i] *= inv
                accumChw[plane1 + i] *= inv
                accumChw[plane2 + i] *= inv
            }
        }
    }

    /**
     * Converts Camera2 `SENSOR_NEUTRAL_COLOR_POINT` `[nR, nG, nB]` to white-balance gains
     * normalized so `min(gR, gG, gB) == 1.0`. This ensures sensor saturation `(1,1,1)`
     * always maps to `(>=1, >=1, >=1)` and clips cleanly to neutral white without pink highlights.
     */
    fun computeWbGainsFromNeutralPoint(neutralRgb: FloatArray?): FloatArray {
        if (neutralRgb == null || neutralRgb.size < 3) return floatArrayOf(1f, 1f, 1f)
        val nR = neutralRgb[0]
        val nG = neutralRgb[1]
        val nB = neutralRgb[2]
        if (!nR.isFinite() || !nG.isFinite() || !nB.isFinite() || nR <= 1e-4f || nG <= 1e-4f || nB <= 1e-4f) {
            return floatArrayOf(1f, 1f, 1f)
        }
        val invR = 1f / nR
        val invG = 1f / nG
        val invB = 1f / nB
        val minInv = min(invR, min(invG, invB))
        return floatArrayOf(
            (invR / minInv).coerceIn(1f, 8f),
            (invG / minInv).coerceIn(1f, 8f),
            (invB / minInv).coerceIn(1f, 8f)
        )
    }

    /** Normalizes positive WB gains `[gR, gG, gB]` (e.g. from `COLOR_CORRECTION_GAINS`) so min gain is 1.0. */
    fun normalizeWbGains(gains: FloatArray?): FloatArray {
        if (gains == null || gains.size < 3) return floatArrayOf(1f, 1f, 1f)
        val r = gains[0]
        val g = gains[1]
        val b = gains[2]
        if (!r.isFinite() || !g.isFinite() || !b.isFinite() || r <= 1e-4f || g <= 1e-4f || b <= 1e-4f) {
            return floatArrayOf(1f, 1f, 1f)
        }
        val minVal = min(r, min(g, b))
        return floatArrayOf(
            (r / minVal).coerceIn(1f, 8f),
            (g / minVal).coerceIn(1f, 8f),
            (b / minVal).coerceIn(1f, 8f)
        )
    }

    /** Maps Camera2 `SENSOR_REFERENCE_ILLUMINANT*` constant to correlated color temperature (Kelvin). */
    fun illuminantCodeToKelvin(code: Int?): Float = when (code) {
        17, 3 -> 2856f   // STANDARD_A / TUNGSTEN
        24 -> 3200f      // ISO_STUDIO_TUNGSTEN
        15 -> 3500f      // WHITE_FLUORESCENT
        14, 2 -> 4150f   // COOL_WHITE_FLUORESCENT / FLUORESCENT
        18 -> 4874f      // STANDARD_B
        23, 13 -> 5003f  // D50 / DAY_WHITE_FLUORESCENT
        20, 1, 4, 9 -> 5503f // D55 / DAYLIGHT / FLASH / FINE_WEATHER
        12 -> 6400f      // DAYLIGHT_FLUORESCENT
        21, 10 -> 6504f  // D65 / CLOUDY_WEATHER
        19 -> 6774f      // STANDARD_C
        22, 11 -> 7504f  // D75 / SHADE
        else -> 6504f
    }

    /**
     * Computes a 3×3 row-normalized matrix mapping white-balanced linear camera RGB
     * directly to linear sRGB (D65), following the Adobe DNG 1.4 specification:
     * 1. Interpolates `ForwardMatrix1/2` (or `ColorTransform1/2`) in inverse-Kelvin (mireds)
     *    using scene CCT derived from `neutralPoint`.
     * 2. Converts CIE XYZ (D50) -> linear sRGB (D65) with Bradford chromatic adaptation.
     * 3. Falls back cleanly to `fallbackColorCorrectionTransform` or identity.
     * 4. Row-normalizes the final matrix so neutral white `(1,1,1)` maps strictly to `(1,1,1)`.
     */
    fun computeDngCameraWbToLinearSrgbMatrix(
        forwardMatrix1: FloatArray?,
        forwardMatrix2: FloatArray?,
        colorTransform1: FloatArray?,
        colorTransform2: FloatArray?,
        calibrationTransform1: FloatArray? = null,
        calibrationTransform2: FloatArray? = null,
        illuminant1: Int? = null,
        illuminant2: Int? = null,
        neutralPoint: FloatArray? = null,
        wbGains: FloatArray = floatArrayOf(1f, 1f, 1f),
        fallbackColorCorrectionTransform: FloatArray? = null
    ): FloatArray {
        val t1 = illuminantCodeToKelvin(illuminant1)
        val t2 = illuminantCodeToKelvin(illuminant2)
        val interpWeight2 = estimateIlluminantWeight2(
            colorTransform1 = colorTransform1,
            colorTransform2 = colorTransform2,
            t1 = t1,
            t2 = t2,
            neutralPoint = neutralPoint
        )

        val cc = interpolateOptionalMatrix(calibrationTransform1, calibrationTransform2, interpWeight2)
        val invCc = cc?.let { invert3x3(it) } ?: IDENTITY_3X3

        // Path 1: Adobe DNG ForwardMatrix (already maps balanced camera RGB -> CIE XYZ D50)
        val fm = interpolateOptionalMatrix(forwardMatrix1, forwardMatrix2, interpWeight2)
        if (fm != null && isSaneMatrix(fm)) {
            val camWbToRaw = floatArrayOf(
                1f / wbGains[0].coerceAtLeast(1e-4f), 0f, 0f,
                0f, 1f / wbGains[1].coerceAtLeast(1e-4f), 0f,
                0f, 0f, 1f / wbGains[2].coerceAtLeast(1e-4f)
            )
            val camWbToRef = multiply3x3(invCc, camWbToRaw)
            val refNeutral = if (neutralPoint != null && neutralPoint.size >= 3) {
                multiplyMatVec3(invCc, neutralPoint)
            } else {
                floatArrayOf(1f / wbGains[0], 1f / wbGains[1], 1f / wbGains[2])
            }
            val dDiag = floatArrayOf(
                1f / refNeutral[0].coerceAtLeast(1e-4f), 0f, 0f,
                0f, 1f / refNeutral[1].coerceAtLeast(1e-4f), 0f,
                0f, 0f, 1f / refNeutral[2].coerceAtLeast(1e-4f)
            )
            val fmBalanced = multiply3x3(fm, multiply3x3(dDiag, camWbToRef))
            val camWbToSrgb = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, fmBalanced)
            rowNormalize3x3(camWbToSrgb)?.let { return it }
        }

        // Path 2: Adobe DNG ColorMatrix (XYZ D50 -> Camera un-WB) + Bradford adaptation to D50
        val cm = interpolateOptionalMatrix(colorTransform1, colorTransform2, interpWeight2)
        if (cm != null && isSaneMatrix(cm)) {
            val xyzToCamera = multiply3x3(cc ?: IDENTITY_3X3, cm)
            val camRawToXyz = invert3x3(xyzToCamera)
            if (camRawToXyz != null) {
                val camWbToRaw = floatArrayOf(
                    1f / wbGains[0].coerceAtLeast(1e-4f), 0f, 0f,
                    0f, 1f / wbGains[1].coerceAtLeast(1e-4f), 0f,
                    0f, 0f, 1f / wbGains[2].coerceAtLeast(1e-4f)
                )
                val camWbToSceneXyz = multiply3x3(camRawToXyz, camWbToRaw)
                val sceneWhiteXyz = multiplyMatVec3(camWbToSceneXyz, floatArrayOf(1f, 1f, 1f))
                val bradfordToD50 = computeBradfordAdaptationToD50(sceneWhiteXyz)
                val camWbToXyzD50 = multiply3x3(bradfordToD50, camWbToSceneXyz)
                val camWbToSrgb = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, camWbToXyzD50)
                rowNormalize3x3(camWbToSrgb)?.let { return it }
            }
        }

        // Path 3: Active Camera2 per-frame COLOR_CORRECTION_TRANSFORM
        if (fallbackColorCorrectionTransform != null && isSaneMatrix(fallbackColorCorrectionTransform)) {
            rowNormalize3x3(fallbackColorCorrectionTransform)?.let { return it }
        }

        return IDENTITY_3X3.copyOf()
    }

    private fun computeBradfordAdaptationToD50(sceneWhiteXyz: FloatArray): FloatArray {
        val srcLms = multiplyMatVec3(BRADFORD_XYZ_TO_LMS, sceneWhiteXyz)
        val dstLms = multiplyMatVec3(BRADFORD_XYZ_TO_LMS, XYZ_D50_WHITE)
        for (i in 0 until 3) {
            if (!srcLms[i].isFinite() || srcLms[i] <= 1e-4f) return IDENTITY_3X3
        }
        val scale = floatArrayOf(
            dstLms[0] / srcLms[0], 0f, 0f,
            0f, dstLms[1] / srcLms[1], 0f,
            0f, 0f, dstLms[2] / srcLms[2]
        )
        return multiply3x3(BRADFORD_LMS_TO_XYZ, multiply3x3(scale, BRADFORD_XYZ_TO_LMS))
    }

    private fun estimateIlluminantWeight2(
        colorTransform1: FloatArray?,
        colorTransform2: FloatArray?,
        t1: Float,
        t2: Float,
        neutralPoint: FloatArray?
    ): Float {
        if (colorTransform1 == null || colorTransform2 == null) {
            return if (colorTransform2 != null) 1f else 0f
        }
        if (abs(t2 - t1) < 50f || neutralPoint == null || neutralPoint.size < 3) {
            return 0.5f
        }
        var weight2 = 0.5f
        for (iter in 0 until 2) {
            val cm = lerpMatrix(colorTransform1, colorTransform2, weight2)
            val camToXyz = invert3x3(cm) ?: return 0.5f
            val xyz = multiplyMatVec3(camToXyz, neutralPoint)
            val sum = xyz[0] + xyz[1] + xyz[2]
            if (!sum.isFinite() || sum <= 1e-5f) return 0.5f
            val x = xyz[0] / sum
            val y = xyz[1] / sum
            val denom = 0.1858f - y
            if (abs(denom) < 1e-4f) return 0.5f
            val n = (x - 0.3320f) / denom
            val cct = (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f)
                .coerceIn(2000f, 12000f)
            val invT = 1f / cct
            val invT1 = 1f / t1
            val invT2 = 1f / t2
            weight2 = ((invT - invT1) / (invT2 - invT1)).coerceIn(0f, 1f)
        }
        return weight2
    }

    private fun interpolateOptionalMatrix(m1: FloatArray?, m2: FloatArray?, weight2: Float): FloatArray? {
        return when {
            m1 != null && m2 != null -> lerpMatrix(m1, m2, weight2)
            m2 != null -> m2.copyOf()
            m1 != null -> m1.copyOf()
            else -> null
        }
    }

    private fun lerpMatrix(m1: FloatArray, m2: FloatArray, t: Float): FloatArray {
        val a = 1f - t
        return FloatArray(9) { i -> a * m1[i] + t * m2[i] }
    }

    private fun isSaneMatrix(m: FloatArray): Boolean {
        if (m.size < 9) return false
        for (i in 0 until 9) {
            if (!m[i].isFinite() || abs(m[i]) > 20f) return false
        }
        val det = determinant3x3(m)
        return det.isFinite() && abs(det) > 1e-4f
    }

    internal fun determinant3x3(m: FloatArray): Float {
        return m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
    }

    internal fun invert3x3(m: FloatArray): FloatArray? {
        val det = determinant3x3(m)
        if (!det.isFinite() || abs(det) < 1e-7f) return null
        val invDet = 1f / det
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * invDet,
            (m[2] * m[7] - m[1] * m[8]) * invDet,
            (m[1] * m[5] - m[2] * m[4]) * invDet,
            (m[5] * m[6] - m[3] * m[8]) * invDet,
            (m[0] * m[8] - m[2] * m[6]) * invDet,
            (m[2] * m[3] - m[0] * m[5]) * invDet,
            (m[3] * m[7] - m[4] * m[6]) * invDet,
            (m[1] * m[6] - m[0] * m[7]) * invDet,
            (m[0] * m[4] - m[1] * m[3]) * invDet
        )
    }

    internal fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            val r3 = r * 3
            val a0 = a[r3]
            val a1 = a[r3 + 1]
            val a2 = a[r3 + 2]
            out[r3] = a0 * b[0] + a1 * b[3] + a2 * b[6]
            out[r3 + 1] = a0 * b[1] + a1 * b[4] + a2 * b[7]
            out[r3 + 2] = a0 * b[2] + a1 * b[5] + a2 * b[8]
        }
        return out
    }

    private fun multiplyMatVec3(m: FloatArray, v: FloatArray): FloatArray {
        return floatArrayOf(
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
        )
    }

    internal fun rowNormalize3x3(m: FloatArray): FloatArray? {
        if (!isSaneMatrix(m)) return null
        val out = FloatArray(9)
        for (r in 0 until 3) {
            val r3 = r * 3
            val sum = m[r3] + m[r3 + 1] + m[r3 + 2]
            if (!sum.isFinite() || sum <= 0.1f) return null
            val inv = 1f / sum
            out[r3] = m[r3] * inv
            out[r3 + 1] = m[r3 + 1] * inv
            out[r3 + 2] = m[r3 + 2] * inv
        }
        return out
    }

    /**
     * Develops pre-WB linear camera RGB `[3, H, W]` into sRGB `ARGB_8888` pixels:
     * 1. Multiplies by WB gains × `postRawGain` and clips to `[0, 1]` BEFORE CCM
     *    (standard DNG highlight clip preventing pink/magenta highlights).
     * 2. Applies row-normalized 3×3 Camera-WB -> Linear-sRGB CCM.
     * 3. Encodes via exact sRGB OETF lookup table.
     */
    fun developLinearRgbChwToArgbPixels(
        rgbChw: FloatArray,
        width: Int,
        height: Int,
        wbGains: FloatArray,
        ccm: FloatArray,
        postRawGain: Float = 1f
    ): IntArray {
        val n = width * height
        require(rgbChw.size >= 3 * n) { "rgbChw too small for ${width}x$height" }
        val gR = wbGains[0] * postRawGain
        val gG = wbGains[1] * postRawGain
        val gB = wbGains[2] * postRawGain

        val m0 = ccm[0]; val m1 = ccm[1]; val m2 = ccm[2]
        val m3 = ccm[3]; val m4 = ccm[4]; val m5 = ccm[5]
        val m6 = ccm[6]; val m7 = ccm[7]; val m8 = ccm[8]

        val out = IntArray(n)
        val gOff = n
        val bOff = 2 * n
        val lutMax = SRGB_LUT_SIZE.toFloat()

        for (i in 0 until n) {
            val rW = (rgbChw[i] * gR).coerceIn(0f, 1f)
            val gW = (rgbChw[gOff + i] * gG).coerceIn(0f, 1f)
            val bW = (rgbChw[bOff + i] * gB).coerceIn(0f, 1f)

            val rS = (m0 * rW + m1 * gW + m2 * bW).coerceIn(0f, 1f)
            val gS = (m3 * rW + m4 * gW + m5 * bW).coerceIn(0f, 1f)
            val bS = (m6 * rW + m7 * gW + m8 * bW).coerceIn(0f, 1f)

            val r8 = LINEAR_TO_SRGB_LUT[(rS * lutMax + 0.5f).toInt()]
            val g8 = LINEAR_TO_SRGB_LUT[(gS * lutMax + 0.5f).toInt()]
            val b8 = LINEAR_TO_SRGB_LUT[(bS * lutMax + 0.5f).toInt()]

            out[i] = (0xFF shl 24) or (r8 shl 16) or (g8 shl 8) or b8
        }
        return out
    }

    /**
     * Bilinearly downsamples the full packed 5-channel `[R, G_r, G_b, B, sigma_norm]` frame to
     * `128×128` for Lyra v4 Stream 1 (`GlobalSceneDiT`), matching PyTorch
     * `F.interpolate(full_x5, size=(128, 128), mode="bilinear", align_corners=False)` bit-for-bit.
     */
    fun downsampleFullFrame5ChwTo128(
        packed: PackedRggbFrame,
        sigmaNormMap: FloatArray,
        dstBuffer: FloatArray? = null
    ): FloatArray {
        val srcW = packed.width
        val srcH = packed.height
        val srcPlane = srcW * srcH
        require(sigmaNormMap.size >= srcPlane) { "sigmaNormMap too small for ${srcW}x$srcH" }

        val outSize = GLOBAL_INPUT_SIZE
        val outPlane = outSize * outSize
        val total = 5 * outPlane
        val out = if (dstBuffer != null && dstBuffer.size == total) dstBuffer else FloatArray(total)

        val scaleY = srcH.toFloat() / outSize.toFloat()
        val scaleX = srcW.toFloat() / outSize.toFloat()
        val maxY = (srcH - 1).coerceAtLeast(0)
        val maxX = (srcW - 1).coerceAtLeast(0)

        val x0Arr = IntArray(outSize)
        val x1Arr = IntArray(outSize)
        val fxArr = FloatArray(outSize)
        for (ox in 0 until outSize) {
            val sx = ((ox + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxX.toFloat())
            val ix0 = sx.toInt()
            x0Arr[ox] = ix0
            x1Arr[ox] = (ix0 + 1).coerceAtMost(maxX)
            fxArr[ox] = sx - ix0
        }

        val y0Arr = IntArray(outSize)
        val y1Arr = IntArray(outSize)
        val fyArr = FloatArray(outSize)
        for (oy in 0 until outSize) {
            val sy = ((oy + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxY.toFloat())
            val iy0 = sy.toInt()
            y0Arr[oy] = iy0
            y1Arr[oy] = (iy0 + 1).coerceAtMost(maxY)
            fyArr[oy] = sy - iy0
        }

        val src = packed.chw
        for (c in 0 until 5) {
            val srcArr = if (c < 4) src else sigmaNormMap
            val srcBase = if (c < 4) c * srcPlane else 0
            val dstBase = c * outPlane
            for (oy in 0 until outSize) {
                val r0 = srcBase + y0Arr[oy] * srcW
                val r1 = srcBase + y1Arr[oy] * srcW
                val wy1 = fyArr[oy]
                val wy0 = 1f - wy1
                val dstRow = dstBase + oy * outSize
                for (ox in 0 until outSize) {
                    val ix0 = x0Arr[ox]
                    val ix1 = x1Arr[ox]
                    val wx1 = fxArr[ox]
                    val wx0 = 1f - wx1
                    val v00 = srcArr[r0 + ix0]
                    val v01 = srcArr[r0 + ix1]
                    val v10 = srcArr[r1 + ix0]
                    val v11 = srcArr[r1 + ix1]
                    out[dstRow + ox] = wy0 * (wx0 * v00 + wx1 * v01) + wy1 * (wx0 * v10 + wx1 * v11)
                }
            }
        }
        return out
    }

    /**
     * Bilinearly slices an aligned `[C_g, outH, outW]` (`[32, 66, 66]`) spatial context crop from
     * `GlobalSceneDiT`'s `[C_g, 16, 16]` feature grid for normalized box `[x0Norm, y0Norm, x1Norm, y1Norm]`,
     * matching PyTorch `slice_global_ctx_for_boxes` (`F.grid_sample(..., mode="bilinear",
     * padding_mode="border", align_corners=False)`) bit-for-bit.
     */
    fun sliceGlobalCtxCropChw(
        globalCtxChw: FloatArray,
        x0Norm: Float,
        y0Norm: Float,
        x1Norm: Float,
        y1Norm: Float,
        channels: Int = GLOBAL_CTX_CHANNELS,
        gridSize: Int = GLOBAL_GRID_SIZE,
        outH: Int = TILE_CTX_SIZE,
        outW: Int = TILE_CTX_SIZE,
        dstBuffer: FloatArray? = null
    ): FloatArray {
        val gPlane = gridSize * gridSize
        require(globalCtxChw.size >= channels * gPlane) {
            "globalCtxChw too small for ${channels}x${gridSize}x$gridSize"
        }
        val outPlane = outH * outW
        val total = channels * outPlane
        val out = if (dstBuffer != null && dstBuffer.size == total) dstBuffer else FloatArray(total)

        val gF = gridSize.toFloat()
        val maxG = (gridSize - 1).coerceAtLeast(0)
        val dx = x1Norm - x0Norm
        val dy = y1Norm - y0Norm

        val x0Arr = IntArray(outW)
        val x1Arr = IntArray(outW)
        val fxArr = FloatArray(outW)
        for (ox in 0 until outW) {
            val u = (ox + 0.5f) / outW.toFloat()
            val gxNorm = x0Norm + dx * u
            val sx = (gxNorm * gF - 0.5f).coerceIn(0f, maxG.toFloat())
            val ix0 = sx.toInt()
            x0Arr[ox] = ix0
            x1Arr[ox] = (ix0 + 1).coerceAtMost(maxG)
            fxArr[ox] = sx - ix0
        }

        val y0Arr = IntArray(outH)
        val y1Arr = IntArray(outH)
        val fyArr = FloatArray(outH)
        for (oy in 0 until outH) {
            val v = (oy + 0.5f) / outH.toFloat()
            val gyNorm = y0Norm + dy * v
            val sy = (gyNorm * gF - 0.5f).coerceIn(0f, maxG.toFloat())
            val iy0 = sy.toInt()
            y0Arr[oy] = iy0
            y1Arr[oy] = (iy0 + 1).coerceAtMost(maxG)
            fyArr[oy] = sy - iy0
        }

        for (c in 0 until channels) {
            val srcBase = c * gPlane
            val dstBase = c * outPlane
            for (oy in 0 until outH) {
                val r0 = srcBase + y0Arr[oy] * gridSize
                val r1 = srcBase + y1Arr[oy] * gridSize
                val wy1 = fyArr[oy]
                val wy0 = 1f - wy1
                val dstRow = dstBase + oy * outW
                for (ox in 0 until outW) {
                    val ix0 = x0Arr[ox]
                    val ix1 = x1Arr[ox]
                    val wx1 = fxArr[ox]
                    val wx0 = 1f - wx1
                    val v00 = globalCtxChw[r0 + ix0]
                    val v01 = globalCtxChw[r0 + ix1]
                    val v10 = globalCtxChw[r1 + ix0]
                    val v11 = globalCtxChw[r1 + ix1]
                    out[dstRow + ox] = wy0 * (wx0 * v00 + wx1 * v01) + wy1 * (wx0 * v10 + wx1 * v11)
                }
            }
        }
        return out
    }

    const val DEFAULT_TILE_SIZE = 528
    const val DEFAULT_TILE_OVERLAP = 20
    const val GLOBAL_INPUT_SIZE = 128
    const val GLOBAL_GRID_SIZE = 16
    const val GLOBAL_CTX_CHANNELS = 32
    const val GLOBAL_COND_CHANNELS = 192
    const val TILE_CTX_SIZE = DEFAULT_TILE_SIZE / 8 // 66
}
