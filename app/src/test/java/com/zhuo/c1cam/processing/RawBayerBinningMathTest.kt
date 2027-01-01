package com.zhuo.c1cam.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

class RawBayerBinningMathTest {

    private fun makeBayerBuffer(
        width: Int,
        height: Int,
        rowStrideBytes: Int,
        pixelValueAt: (x: Int, y: Int) -> Int
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(height * rowStrideBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) {
            val rowOff = y * rowStrideBytes
            for (x in 0 until width) {
                val v = pixelValueAt(x, y) and 0xFFFF
                buf.put(rowOff + x * 2, (v and 0xFF).toByte())
                buf.put(rowOff + x * 2 + 1, ((v ushr 8) and 0xFF).toByte())
            }
        }
        return buf
    }

    @Test
    fun packBayerUnpacksAllFourCfaPatternsWithStrideAndPerChannelBlackLevels() {
        val whiteLevel = 1024f
        val targetR = 0.75f
        val targetGr = 0.50f
        val targetGb = 0.25f
        val targetB = 0.125f

        val canonicalBlack = floatArrayOf(64f, 60f, 68f, 62f) // [R, Gr, Gb, B]

        for (cfa in RawBayerBinningMath.BayerCfaPattern.entries) {
            // Map canonical values into 2x2 CFA cell [(0,0), (1,0), (0,1), (1,1)]
            val cellBlack = FloatArray(4)
            val cellRaw = IntArray(4)
            fun encode(norm: Float, bl: Float): Int =
                (bl + norm * (whiteLevel - bl)).roundToInt()

            val rRaw = encode(targetR, canonicalBlack[0])
            val grRaw = encode(targetGr, canonicalBlack[1])
            val gbRaw = encode(targetGb, canonicalBlack[2])
            val bRaw = encode(targetB, canonicalBlack[3])

            when (cfa) {
                RawBayerBinningMath.BayerCfaPattern.RGGB -> {
                    cellRaw[0] = rRaw; cellRaw[1] = grRaw; cellRaw[2] = gbRaw; cellRaw[3] = bRaw
                    cellBlack[0] = canonicalBlack[0]; cellBlack[1] = canonicalBlack[1]
                    cellBlack[2] = canonicalBlack[2]; cellBlack[3] = canonicalBlack[3]
                }
                RawBayerBinningMath.BayerCfaPattern.GRBG -> {
                    cellRaw[0] = grRaw; cellRaw[1] = rRaw; cellRaw[2] = bRaw; cellRaw[3] = gbRaw
                    cellBlack[0] = canonicalBlack[1]; cellBlack[1] = canonicalBlack[0]
                    cellBlack[2] = canonicalBlack[3]; cellBlack[3] = canonicalBlack[2]
                }
                RawBayerBinningMath.BayerCfaPattern.GBRG -> {
                    cellRaw[0] = gbRaw; cellRaw[1] = bRaw; cellRaw[2] = rRaw; cellBlack[3] = canonicalBlack[1]
                    cellRaw[3] = grRaw
                    cellBlack[0] = canonicalBlack[2]; cellBlack[1] = canonicalBlack[3]
                    cellBlack[2] = canonicalBlack[0]
                }
                RawBayerBinningMath.BayerCfaPattern.BGGR -> {
                    cellRaw[0] = bRaw; cellRaw[1] = gbRaw; cellRaw[2] = grRaw; cellRaw[3] = rRaw
                    cellBlack[0] = canonicalBlack[3]; cellBlack[1] = canonicalBlack[2]
                    cellBlack[2] = canonicalBlack[1]; cellBlack[3] = canonicalBlack[0]
                }
            }

            // 8x6 Bayer with extra 16-byte stride padding
            val w = 8
            val h = 6
            val stride = w * 2 + 16
            val buf = makeBayerBuffer(w, h, stride) { x, y ->
                cellRaw[(y and 1) * 2 + (x and 1)]
            }

            val packed = RawBayerBinningMath.packBayer16ToCanonicalRggb(
                rawBuffer = buf,
                imageWidth = w,
                imageHeight = h,
                rowStride = stride,
                pixelStride = 2,
                cfa = cfa,
                blackLevelCfa = cellBlack,
                whiteLevel = whiteLevel
            )
            assertEquals(4, packed.width)
            assertEquals(3, packed.height)
            val plane = packed.width * packed.height
            for (i in 0 until plane) {
                assertEquals("CFA $cfa R", targetR, packed.chw[i], 2e-3f)
                assertEquals("CFA $cfa Gr", targetGr, packed.chw[plane + i], 2e-3f)
                assertEquals("CFA $cfa Gb", targetGb, packed.chw[2 * plane + i], 2e-3f)
                assertEquals("CFA $cfa B", targetB, packed.chw[3 * plane + i], 2e-3f)
            }
        }
    }

    @Test
    fun packBayerPreservesUnclippedNegativeNoiseAndSupportsZoomCrop() {
        val w = 16
        val h = 12
        val stride = w * 2
        // Below black level (50 < 64) on top-left; ramp elsewhere
        val buf = makeBayerBuffer(w, h, stride) { x, y ->
            if (x < 2 && y < 2) 50 else 64 + (x / 2) * 20 + (y / 2) * 100
        }
        val bl = floatArrayOf(64f, 64f, 64f, 64f)
        val full = RawBayerBinningMath.packBayer16ToCanonicalRggb(
            rawBuffer = buf,
            imageWidth = w,
            imageHeight = h,
            rowStride = stride,
            pixelStride = 2,
            cfa = RawBayerBinningMath.BayerCfaPattern.RGGB,
            blackLevelCfa = bl,
            whiteLevel = 1024f
        )
        assertTrue("Expected negative unclipped dark noise", full.chw[0] < 0f)

        val crop = RawBayerBinningMath.computeZoomCropWindow(w / 2, h / 2, zoomRatio = 2f)
        assertEquals(4, crop.width)
        assertEquals(3, crop.height)
        assertEquals(2, crop.x0)
        assertEquals(1, crop.y0)

        val cropped = RawBayerBinningMath.packBayer16ToCanonicalRggb(
            rawBuffer = buf,
            imageWidth = w,
            imageHeight = h,
            rowStride = stride,
            pixelStride = 2,
            cfa = RawBayerBinningMath.BayerCfaPattern.RGGB,
            blackLevelCfa = bl,
            whiteLevel = 1024f,
            crop = crop
        )
        assertEquals(4, cropped.width)
        assertEquals(3, cropped.height)
        // Center pixel (0,0) of crop corresponds to (crop.x0, crop.y0) in full
        val fullIdx = crop.y0 * full.width + crop.x0
        assertEquals(full.chw[fullIdx], cropped.chw[0], 1e-6f)
    }

    @Test
    fun floorAndResidualBlendingRespectStrengthBounds() {
        val frame = RawBayerBinningMath.PackedRggbFrame(
            width = 2,
            height = 1,
            chw = floatArrayOf(
                0.2f, 0.4f, // R
                0.3f, 0.5f, // Gr
                0.5f, 0.7f, // Gb -> G floor = [0.4, 0.6]
                0.1f, 0.8f  // B
            )
        )
        val floor = RawBayerBinningMath.computeFloorRgbChw(frame)
        assertEquals(0.2f, floor[0], 1e-6f)
        assertEquals(0.4f, floor[2], 1e-6f)
        assertEquals(0.6f, floor[3], 1e-6f)
        assertEquals(0.8f, floor[5], 1e-6f)

        val pred = FloatArray(floor.size) { i -> floor[i] + 0.1f }
        val b0 = RawBayerBinningMath.blendResidualWithFloor(floor, pred, 0f)
        val b80 = RawBayerBinningMath.blendResidualWithFloor(floor, pred, 0.8f)
        val b100 = RawBayerBinningMath.blendResidualWithFloor(floor, pred, 1f)

        for (i in floor.indices) {
            assertEquals(floor[i], b0[i], 1e-6f)
            assertEquals(floor[i] + 0.08f, b80[i], 1e-6f)
            assertEquals(pred[i], b100[i], 1e-6f)
        }
    }

    @Test
    fun tiledStitchReconstructsArbitraryNonDiv4FrameExactly() {
        val w = 803
        val h = 617
        val plane = w * h
        val chw = FloatArray(4 * plane)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                chw[idx] = (x.toFloat() / w) * 0.8f
                chw[plane + idx] = (y.toFloat() / h) * 0.7f
                chw[2 * plane + idx] = ((x + y).toFloat() / (w + h)) * 0.5f
                chw[3 * plane + idx] = 0.25f + 0.5f * ((x * 7 + y * 13) % 100) / 100f
            }
        }
        val packed = RawBayerBinningMath.PackedRggbFrame(w, h, chw)
        val expectedRgb = RawBayerBinningMath.computeFloorRgbChw(packed)

        val tiles = RawBayerBinningMath.buildTilePlan(w, h, tileSize = 528, overlap = 20)
        assertTrue("Expected multi-tile plan", tiles.size >= 4)

        // Verify both Fold 6 (2040x1530) and Xperia (2016x1512) fit in exactly 4x3 = 12 tiles
        assertEquals(12, RawBayerBinningMath.buildTilePlan(2040, 1530).size)
        assertEquals(12, RawBayerBinningMath.buildTilePlan(2016, 1512).size)

        val accum = FloatArray(3 * plane)
        val weights = FloatArray(plane)
        for (tile in tiles) {
            val tileIn = RawBayerBinningMath.extractTileChw(packed, tile)
            val tileFloor = RawBayerBinningMath.computeFloorRgbChw(
                RawBayerBinningMath.PackedRggbFrame(tile.width, tile.height, tileIn)
            )
            RawBayerBinningMath.accumulateWeightedTile(
                accumChw = accum,
                weightMap = weights,
                frameWidth = w,
                frameHeight = h,
                tile = tile,
                tileRgbChw = tileFloor,
                overlap = 20
            )
        }
        RawBayerBinningMath.normalizeAccumulatedRgbInPlace(accum, weights, plane)

        var maxErr = 0f
        for (i in expectedRgb.indices) {
            maxErr = maxOf(maxErr, abs(accum[i] - expectedRgb[i]))
        }
        assertTrue("Expected exact identity stitch (<1e-5), got $maxErr", maxErr < 1e-5f)
    }

    @Test
    fun dngForwardMatrixAndColorMatrixPreserveWhitePointWithoutMagentaClip() {
        // Realistic Sony/Pixel-like ForwardMatrix (Camera WB -> XYZ D50)
        // Column sums equal XYZ D50 white [0.96422, 1.00000, 0.82521]
        val fmD65 = floatArrayOf(
            0.43607f, 0.38506f, 0.14308f,
            0.22250f, 0.71688f, 0.06062f,
            0.01393f, 0.09710f, 0.71417f
        )
        val fmStdA = floatArrayOf(
            0.47000f, 0.35114f, 0.14308f,
            0.24000f, 0.69938f, 0.06062f,
            0.02000f, 0.09103f, 0.71417f
        )
        val neutralDaylight = floatArrayOf(0.50f, 1.00f, 0.625f)
        val wb = RawBayerBinningMath.computeWbGainsFromNeutralPoint(neutralDaylight)
        assertEquals(2.0f, wb[0], 1e-4f)
        assertEquals(1.0f, wb[1], 1e-4f)
        assertEquals(1.6f, wb[2], 1e-4f)

        val ccmFromFm = RawBayerBinningMath.computeDngCameraWbToLinearSrgbMatrix(
            forwardMatrix1 = fmStdA,
            forwardMatrix2 = fmD65,
            colorTransform1 = null,
            colorTransform2 = null,
            illuminant1 = 17, // STANDARD_A
            illuminant2 = 21, // D65
            neutralPoint = neutralDaylight,
            wbGains = wb
        )
        // Verify row sums == 1.0 (white point preservation)
        for (row in 0 until 3) {
            val sum = ccmFromFm[row * 3] + ccmFromFm[row * 3 + 1] + ccmFromFm[row * 3 + 2]
            assertEquals(1f, sum, 1e-4f)
        }

        // Verify Path 2 (ColorTransform only + Bradford adaptation under tungsten neutral)
        val cmStdA = floatArrayOf(
            1.65f, -0.45f, -0.15f,
            -0.35f, 1.30f, 0.08f,
            0.02f, -0.18f, 1.25f
        )
        val neutralTungsten = floatArrayOf(0.85f, 1.00f, 0.35f)
        val wbTungsten = RawBayerBinningMath.computeWbGainsFromNeutralPoint(neutralTungsten)
        val ccmFromCm = RawBayerBinningMath.computeDngCameraWbToLinearSrgbMatrix(
            forwardMatrix1 = null,
            forwardMatrix2 = null,
            colorTransform1 = cmStdA,
            colorTransform2 = cmStdA,
            illuminant1 = 17,
            illuminant2 = 21,
            neutralPoint = neutralTungsten,
            wbGains = wbTungsten
        )
        for (row in 0 until 3) {
            val sum = ccmFromCm[row * 3] + ccmFromCm[row * 3 + 1] + ccmFromCm[row * 3 + 2]
            assertEquals(1f, sum, 1e-4f)
        }

        // Verify saturated sensor pixel (1.0, 1.0, 1.0) under strong WB gains clips cleanly to pure white
        // and neutral gray pixel (0.25/gR, 0.25/gG, 0.25/gB) renders neutral gray with exact sRGB OETF
        val rgbChw = floatArrayOf(
            1.0f, 0.25f / wb[0], // R
            1.0f, 0.25f / wb[1], // G
            1.0f, 0.25f / wb[2]  // B
        )
        val pixels = RawBayerBinningMath.developLinearRgbChwToArgbPixels(
            rgbChw = rgbChw,
            width = 2,
            height = 1,
            wbGains = wb,
            ccm = ccmFromFm,
            postRawGain = 1f
        )
        val sat = pixels[0]
        assertEquals(255, (sat ushr 16) and 0xFF)
        assertEquals(255, (sat ushr 8) and 0xFF)
        assertEquals(255, sat and 0xFF)

        val gray = pixels[1]
        val expectedSrgb = ((1.055f * 0.25f.pow(1f / 2.4f) - 0.055f) * 255f).roundToInt()
        assertEquals(expectedSrgb, (gray ushr 16) and 0xFF)
        assertEquals(expectedSrgb, (gray ushr 8) and 0xFF)
        assertEquals(expectedSrgb, gray and 0xFF)
    }

    @Test
    fun paddedStaticTileRoundTripsSmallFramesWithoutDistortion() {
        val w = 123
        val h = 97
        val plane = w * h
        val chw = FloatArray(4 * plane) { idx -> (idx % 997) / 1000f }
        val packed = RawBayerBinningMath.PackedRggbFrame(w, h, chw)
        val tile = RawBayerBinningMath.TileSpec(0, 0, w, h)

        val padded = RawBayerBinningMath.extractPaddedTileChw(packed, tile, 528, 528)
        assertEquals(4 * 528 * 528, padded.size)
        // Edge replication fills right & bottom margins identically
        assertEquals(padded[w - 1], padded[527], 1e-6f)
        assertEquals(padded[(h - 1) * 528 + (w - 1)], padded[527 * 528 + 527], 1e-6f)

        val paddedFloor = RawBayerBinningMath.computeFloorRgbChw(
            RawBayerBinningMath.PackedRggbFrame(528, 528, padded)
        )
        val cropped = RawBayerBinningMath.cropTileRgbChw(paddedFloor, 528, 528, w, h)
        val expectedFloor = RawBayerBinningMath.computeFloorRgbChw(packed)
        assertEquals(expectedFloor.size, cropped.size)
        for (i in expectedFloor.indices) {
            assertEquals(expectedFloor[i], cropped[i], 1e-6f)
        }
    }

    @Test
    fun lyraBinningStrengthStorageRoundTrips() {
        for (strength in LyraBinningStrength.entries) {
            assertEquals(strength, LyraBinningStrength.fromStorageValue(strength.storageValue))
        }
        assertEquals(LyraBinningStrength.DEFAULT, LyraBinningStrength.fromStorageValue("unknown"))
        assertEquals(LyraBinningStrength.DEFAULT, LyraBinningStrength.fromStorageValue(null))
    }
}
