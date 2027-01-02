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

    @Test
    fun lyraV3SigmaNormEncodingAndPhysicsAndBlindMapsWorkCleanly() {
        // Monotonic log spacing matching Python encode_sigma_norm exactly
        assertEquals(0f, RawBayerBinningMath.encodeSigmaNorm(0f), 1e-6f)
        assertEquals(0f, RawBayerBinningMath.encodeSigmaNorm(-0.1f), 1e-6f)
        val iso50 = RawBayerBinningMath.encodeSigmaNorm(0.0005f)
        val iso3200 = RawBayerBinningMath.encodeSigmaNorm(0.018f)
        val iso25600 = RawBayerBinningMath.encodeSigmaNorm(0.15f)
        assertTrue("ISO 50 ~0.016, got $iso50", iso50 in 0.014f..0.019f)
        assertTrue("ISO 3200 ~0.343, got $iso3200", iso3200 in 0.33f..0.36f)
        assertTrue("ISO 25600 ~0.924, got $iso25600", iso25600 in 0.90f..0.95f)
        assertEquals(1.5f, RawBayerBinningMath.encodeSigmaNorm(50f), 1e-6f)

        // Synthetic 64x48 Bayer frame with dark left half + bright right half + Gr/Gb noise
        val w = 64
        val h = 48
        val n = w * h
        val chw = FloatArray(4 * n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val base = if (x < w / 2) 0.01f else 0.50f
                val delta = if ((x + y) % 2 == 0) 0.015f else -0.015f
                chw[i] = base
                chw[n + i] = base + delta
                chw[2 * n + i] = base - delta
                chw[3 * n + i] = base
            }
        }
        val frame = RawBayerBinningMath.PackedRggbFrame(w, h, chw)

        // 1. Physics NoiseProfile with non-zero (S, O) -> bright half has strictly higher sigma_norm
        val physMap = RawBayerBinningMath.computeSigmaNormMap(
            frame,
            RawBayerBinningMath.SensorNoiseProfile(s = 0.01f, o = 1e-4f)
        )
        assertEquals(n, physMap.size)
        val darkCenter = physMap[(h / 2) * w + (w / 4)]
        val brightCenter = physMap[(h / 2) * w + (3 * w / 4)]
        assertTrue("Bright shot noise ($brightCenter) should exceed dark ($darkCenter)", brightCenter > darkCenter)

        // 2. Samsung Fold 6 case: S > 0, O == 0 -> dark shadow still protected by read-noise floor > 0
        val fold6Map = RawBayerBinningMath.computeSigmaNormMap(
            frame,
            RawBayerBinningMath.SensorNoiseProfile(s = 9.744e-3f, o = 0f)
        )
        val darkFold6 = fold6Map[(h / 2) * w + (w / 4)]
        assertTrue("Dark shadow under O=0 should remain > 0.15, got $darkFold6", darkFold6 > 0.15f)

        // 3. Blind Bayer fallback (noiseProfile == null) -> recovers noise std accurately
        val blindMap = RawBayerBinningMath.computeSigmaNormMap(frame, null)
        assertTrue("Blind Bayer sigma_norm should be positive", blindMap[(h / 2) * w + (w / 2)] > 0.25f)

        // 4. 5-channel padded tile extraction matches RGGB + sigma_norm exactly
        val tile = RawBayerBinningMath.TileSpec(0, 0, w, h)
        val padded5 = RawBayerBinningMath.extractPaddedTile5Chw(frame, physMap, tile, 528, 528)
        assertEquals(5 * 528 * 528, padded5.size)
        val sigPlaneOffset = 4 * 528 * 528
        assertEquals(physMap[0], padded5[sigPlaneOffset], 1e-6f)
        assertEquals(physMap[w - 1], padded5[sigPlaneOffset + 527], 1e-6f)
    }

    @Test
    fun lumaDetailRetentionRestoresYWithoutLeakingChromaNoise() {
        // 2 pixels: pixel 0 is bright midtone with heavy chroma+luma noise in floor;
        // pixel 1 is pitch-black shadow with read-noise spike in floor.
        val wb = floatArrayOf(2.0f, 1.0f, 1.6f)
        val denoised = floatArrayOf(
            0.20f, 0.001f, // R pre-WB -> WB [0.40, 0.002]
            0.35f, 0.002f, // G pre-WB -> WB [0.35, 0.002]
            0.15f, 0.001f  // B pre-WB -> WB [0.24, 0.0016]
        )
        val floor = floatArrayOf(
            0.30f, 0.015f, // heavy R chroma + luma spike
            0.40f, 0.010f,
            0.10f, 0.025f  // heavy B chroma spike
        )

        // 0% -> exact identity
        val r0 = RawBayerBinningMath.blendLumaDetailWithFloor(floor, denoised, wb, 0f)
        for (i in denoised.indices) assertEquals(denoised[i], r0[i], 1e-6f)

        // 30% -> chroma differences (R_wb - G_wb) and (B_wb - G_wb) remain 100% invariant (0% chroma leak!)
        val r30 = RawBayerBinningMath.blendLumaDetailWithFloor(floor, denoised, wb, 0.30f)
        for (p in 0 until 2) {
            val dRgBefore = denoised[p] * wb[0] - denoised[2 + p] * wb[1]
            val dBgBefore = denoised[4 + p] * wb[2] - denoised[2 + p] * wb[1]
            val dRgAfter = r30[p] * wb[0] - r30[2 + p] * wb[1]
            val dBgAfter = r30[4 + p] * wb[2] - r30[2 + p] * wb[1]
            assertEquals("Zero R-G chroma leakage", dRgBefore, dRgAfter, 1e-5f)
            assertEquals("Zero B-G chroma leakage", dBgBefore, dBgAfter, 1e-5f)
        }

        // Midtone pixel 0 recovers luma smoothly toward floor, while pitch-black pixel 1 is softly tapered!
        val yD0 = 0.2126f * denoised[0] * wb[0] + 0.7152f * denoised[2] * wb[1] + 0.0722f * denoised[4] * wb[2]
        val yF0 = 0.2126f * floor[0] * wb[0] + 0.7152f * floor[2] * wb[1] + 0.0722f * floor[4] * wb[2]
        val yOut0 = 0.2126f * r30[0] * wb[0] + 0.7152f * r30[2] * wb[1] + 0.0722f * r30[4] * wb[2]
        val fracMid = (yOut0 - yD0) / (yF0 - yD0)
        assertTrue("Midtone should retain ~29% luma, got $fracMid", fracMid in 0.27f..0.31f)

        val yD1 = 0.2126f * denoised[1] * wb[0] + 0.7152f * denoised[3] * wb[1] + 0.0722f * denoised[5] * wb[2]
        val yF1 = 0.2126f * floor[1] * wb[0] + 0.7152f * floor[3] * wb[1] + 0.0722f * floor[5] * wb[2]
        val yOut1 = 0.2126f * r30[1] * wb[0] + 0.7152f * r30[3] * wb[1] + 0.0722f * r30[5] * wb[2]
        val fracDark = (yOut1 - yD1) / (yF1 - yD1)
        assertTrue("Pitch-black shadow should softly taper (<0.10), got $fracDark", fracDark in 0.01f..0.10f)

        for (ret in LyraLumaRetention.entries) {
            assertEquals(ret, LyraLumaRetention.fromStorageValue(ret.storageValue))
        }
        assertEquals(LyraLumaRetention.DEFAULT, LyraLumaRetention.fromStorageValue("bad"))
    }

    @Test
    fun selfCalibratedSigmaMapGuardsInflatedHalAndTileAnchorRemovesBlueDrift() {
        // 1. Inflated HAL noise profile (e.g. Fold 6 50MP->12MP Tetra-binning reporting 3x variance):
        // True Gr/Gb noise std is ~0.010, but HAL claims S=0.05 (phys_sig ~0.071 at luma=0.10).
        val w = 48
        val h = 48
        val n = w * h
        val chw = FloatArray(4 * n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val d = if ((x + y) % 2 == 0) 0.006f else -0.006f // |Gr-Gb|/sqrt(2) = 0.0085 -> sigma ~0.0106
                chw[i] = 0.10f
                chw[n + i] = 0.10f + d
                chw[2 * n + i] = 0.10f - d
                chw[3 * n + i] = 0.04f
            }
        }
        val frame = RawBayerBinningMath.PackedRggbFrame(w, h, chw)
        val inflatedProfile = RawBayerBinningMath.SensorNoiseProfile(s = 0.05f, o = 1e-4f)
        val calMap = RawBayerBinningMath.computeSigmaNormMap(frame, inflatedProfile)
        val rawInflatedSig = RawBayerBinningMath.encodeSigmaNorm(kotlin.math.sqrt(0.05f * 0.10f + 1e-4f))
        val centerSig = calMap[(h / 2) * w + (w / 2)]
        assertTrue(
            "Self-calibrated sigma_norm ($centerSig) must shrink far below inflated HAL ($rawInflatedSig)",
            centerSig < rawInflatedSig * 0.60f && centerSig > 0.15f
        )

        // 2. Per-tile Zero-DC-Drift anchoring eliminates +0.012 blue drift while ignoring hot pixels
        val floor = RawBayerBinningMath.computeFloorRgbChw(frame)
        val tile = RawBayerBinningMath.TileSpec(8, 8, 32, 32)
        val tp = tile.width * tile.height
        val tilePred = FloatArray(3 * tp)
        for (y in 0 until tile.height) {
            for (x in 0 until tile.width) {
                val fi = (tile.y0 + y) * w + (tile.x0 + x)
                val ti = y * tile.width + x
                tilePred[ti] = floor[fi] - 0.002f              // R drift -0.002
                tilePred[tp + ti] = floor[n + fi] + 0.007f     // G drift +0.007
                tilePred[2 * tp + ti] = floor[2 * n + fi] + 0.012f // B drift +0.012 (Smurf blue!)
            }
        }
        // Inject a clipped specular highlight pixel in floor that should be excluded from mean anchoring
        floor[2 * n + (tile.y0 + 1) * w + (tile.x0 + 1)] = 0.98f
        tilePred[2 * tp + tile.width + 1] = 0.98f

        RawBayerBinningMath.anchorTileMeanToFloorInPlace(tilePred, floor, w, h, tile)

        // Every normal pixel in the tile now matches floor channel mean within 1e-5!
        val checkIdx = 16 * tile.width + 16
        val floorCheckIdx = (tile.y0 + 16) * w + (tile.x0 + 16)
        assertEquals(floor[floorCheckIdx], tilePred[checkIdx], 1e-5f)
        assertEquals(floor[n + floorCheckIdx], tilePred[tp + checkIdx], 1e-5f)
        assertEquals(floor[2 * n + floorCheckIdx], tilePred[2 * tp + checkIdx], 1e-5f)
    }

    @Test
    fun seamConsistentBilinearAlignmentEliminatesBacklitStepWithoutClipBias() {
        // 2x2 overlapping grid (1000x1000, tile=528 -> even overlap 56px) simulating backlit ceiling + clipped slit
        val w = 1000
        val h = 1000
        val plane = w * h
        val floor = FloatArray(3 * plane)
        val gt = FloatArray(3 * plane)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                // Right-bottom tile contains a clipped white sun slit at x in 700..750
                val isSlit = x in 700..750 && y >= 450
                val r = if (isSlit) 0.98f else 0.03f
                val g = if (isSlit) 0.98f else 0.025f
                val b = if (isSlit) 0.98f else 0.012f
                gt[i] = r; gt[plane + i] = g; gt[2 * plane + i] = b
                // Simulated one-sided white-clip negative noise on the slit (pred=0.98, floor occasionally dips to 0.84)
                val clipDip = if (isSlit && ((x + y) % 2 == 0)) -0.14f else 0f
                floor[i] = (r + clipDip).coerceAtMost(1f)
                floor[plane + i] = (g + clipDip).coerceAtMost(1f)
                floor[2 * plane + i] = (b + clipDip).coerceAtMost(1f)
            }
        }

        val tiles = RawBayerBinningMath.buildTilePlan(w, h, tileSize = 528, overlap = 20)
        assertEquals(4, tiles.size)
        // Verify even overlap distribution: starts = [0, 472] -> 56px overlap
        assertEquals(472, tiles[1].x0)

        // Inject opposing warm/cool tile drifts across the 4 tiles (top-left warm, top-right cool-blue!)
        val drifts = arrayOf(
            floatArrayOf(+0.0020f, +0.0005f, -0.0010f), // r0c0 warm
            floatArrayOf(-0.0015f, +0.0010f, +0.0040f), // r0c1 cool blue!
            floatArrayOf(+0.0005f, -0.0005f, +0.0020f), // r1c0
            floatArrayOf(-0.0010f, +0.0015f, +0.0050f)  // r1c1 cool blue + sun slit!
        )
        val tileRgbList = tiles.mapIndexed { idx, t ->
            val tp = t.width * t.height
            val buf = FloatArray(3 * tp)
            val d = drifts[idx]
            for (c in 0 until 3) {
                for (y in 0 until t.height) {
                    for (x in 0 until t.width) {
                        val fi = c * plane + (t.y0 + y) * w + (t.x0 + x)
                        buf[c * tp + y * t.width + x] = gt[fi] + d[c]
                    }
                }
            }
            buf
        }

        RawBayerBinningMath.alignTilesSeamConsistentBilinearInPlace(
            tiles = tiles,
            tileRgbList = tileRgbList,
            fullFloorChw = floor,
            frameWidth = w,
            frameHeight = h
        )

        // Check r0c0 vs r0c1 overlap seam (56px wide) on all 3 channels: was 0.0050 in B, now < 0.0002!
        val ov = tiles[0].width - tiles[1].x0
        val tp = tiles[0].width * tiles[0].height
        for (c in 0 until 3) {
            var diffSum = 0.0
            var cnt = 0
            for (y in 0 until tiles[0].height) {
                for (x in 0 until ov) {
                    val vL = tileRgbList[0][c * tp + y * tiles[0].width + (tiles[0].width - ov + x)]
                    val vR = tileRgbList[1][c * tp + y * tiles[1].width + x]
                    diffSum += abs(vL - vR).toDouble()
                    cnt++
                }
            }
            val meanSeamDiff = diffSum / cnt
            assertTrue("Channel $c seam diff should be < 0.0002, got $meanSeamDiff", meanSeamDiff < 0.0002)
        }

        // Verify r1c1 (containing the clipped slit!) was NOT biased downward by clipped slit noise
        val checkSlitNeighbor = 100 * tiles[3].width + 100 // dark non-slit corner of r1c1
        val gtIdx = (tiles[3].y0 + 100) * w + (tiles[3].x0 + 100)
        assertEquals(gt[2 * plane + gtIdx], tileRgbList[3][2 * tp + checkSlitNeighbor], 0.0005f)
    }

    @Test
    fun lyraV4Downsample128AndSpatialCtxSlicerMatchPyTorchAlignCornersFalse() {
        // 1. Verify downsampleFullFrame5ChwTo128 preserves exact linear ramps across all 5 channels
        val w = 256
        val h = 192
        val plane = w * h
        val chw = FloatArray(4 * plane)
        val sig = FloatArray(plane)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val u = (x + 0.5f) / w.toFloat()
                val v = (y + 0.5f) / h.toFloat()
                chw[i] = u
                chw[plane + i] = v
                chw[2 * plane + i] = 0.5f * (u + v)
                chw[3 * plane + i] = 1f - u
                sig[i] = 0.2f + 0.6f * v
            }
        }
        val thumb = RawBayerBinningMath.downsampleFullFrame5ChwTo128(
            RawBayerBinningMath.PackedRggbFrame(w, h, chw),
            sig
        )
        assertEquals(5 * 128 * 128, thumb.size)
        val tp = 128 * 128
        // Interior pixel (oy=64, ox=32) has exact align_corners=False normalized coords u=(32.5/128), v=(64.5/128)
        val ox = 32
        val oy = 64
        val uExp = (ox + 0.5f) / 128f
        val vExp = (oy + 0.5f) / 128f
        assertEquals(uExp, thumb[oy * 128 + ox], 1e-5f)
        assertEquals(vExp, thumb[tp + oy * 128 + ox], 1e-5f)
        assertEquals(0.2f + 0.6f * vExp, thumb[4 * tp + oy * 128 + ox], 1e-5f)

        // 2. Verify sliceGlobalCtxCropChw matches F.grid_sample(align_corners=False, padding_mode="border")
        val g = 16
        val gPlane = g * g
        val cDim = 4
        val globalCtx = FloatArray(cDim * gPlane)
        for (c in 0 until cDim) {
            for (y in 0 until g) {
                for (x in 0 until g) {
                    val u = (x + 0.5f) / g.toFloat()
                    val v = (y + 0.5f) / g.toFloat()
                    globalCtx[c * gPlane + y * g + x] = (c + 1) * 0.25f * u + 0.5f * v
                }
            }
        }
        val crop = RawBayerBinningMath.sliceGlobalCtxCropChw(
            globalCtxChw = globalCtx,
            x0Norm = 0.25f,
            y0Norm = 0.125f,
            x1Norm = 0.75f,
            y1Norm = 0.625f,
            channels = cDim,
            gridSize = g,
            outH = 66,
            outW = 66
        )
        assertEquals(cDim * 66 * 66, crop.size)
        // Check interior point (oy=33, ox=16) inside [0.25..0.75] x [0.125..0.625]
        val cx = 16
        val cy = 33
        val gxN = 0.25f + 0.5f * ((cx + 0.5f) / 66f)
        val gyN = 0.125f + 0.5f * ((cy + 0.5f) / 66f)
        for (c in 0 until cDim) {
            val expected = (c + 1) * 0.25f * gxN + 0.5f * gyN
            assertEquals(expected, crop[c * 66 * 66 + cy * 66 + cx], 1e-5f)
        }
        // Check overlapping tile boundary agreement: Tile A's right edge x == Tile B's left edge x!
        val cropA = RawBayerBinningMath.sliceGlobalCtxCropChw(globalCtx, 0f, 0f, 0.5f, 0.5f, cDim, g, 16, 16)
        val cropB = RawBayerBinningMath.sliceGlobalCtxCropChw(globalCtx, 0.25f, 0f, 0.75f, 0.5f, cDim, g, 16, 16)
        // Column 8 of cropA (u=8.5/16 -> x=0.5*8.5/16=0.265625) == Column 0 of cropB (x=0.25+0.5*0.5/16=0.265625)!
        for (c in 0 until cDim) {
            for (y in 0 until 16) {
                assertEquals(
                    cropA[c * 256 + y * 16 + 8],
                    cropB[c * 256 + y * 16 + 0],
                    1e-6f
                )
            }
        }
    }
}
