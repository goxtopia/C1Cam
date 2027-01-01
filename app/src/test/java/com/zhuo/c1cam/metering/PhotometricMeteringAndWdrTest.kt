package com.zhuo.c1cam.metering

import com.zhuo.c1cam.camera.PreviewAnalysisPolicy
import com.zhuo.c1cam.processing.LocalToneMapping
import com.zhuo.c1cam.processing.ToneMappingParams
import com.zhuo.c1cam.settings.PreviewDisplayMode
import com.zhuo.c1cam.xpan.XpanMeteringMode
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotometricMeteringAndWdrTest {

    @After
    fun restoreRegistry() {
        CameraAlgorithmRegistry.resetToAlgorithmicDefaults()
    }

    @Test
    fun fullRangeLumaAnalyzerPreservesDeepShadowsBrightHighlightsAndSpatialGrid() {
        val w = 64
        val h = 48
        val bytes = ByteArray(w * h) { index ->
            val x = index % w
            when {
                x < w / 4 -> 8.toByte()       // deep shadow (would clip to 0 in video range)
                x >= w * 3 / 4 -> 252.toByte() // clipped highlight
                else -> 120.toByte()
            }
        }

        val metrics = SceneExposureAnalyzer.analyzeLumaBytes(
            bytes = bytes,
            imageWidth = w,
            imageHeight = h,
            mode = XpanMeteringMode.AVERAGE,
            sampleStep = 1
        )

        assertEquals(0.25f, metrics.shadowCrushFraction, 0.01f)
        assertEquals(0.25f, metrics.highlightClipFraction, 0.01f)
        assertTrue("Expected full-range shadow > 0", metrics.p05Linear > 0.001f)
        assertTrue("Expected wide scene DR > 6 stops", metrics.dynamicRangeStops > 6f)
        assertEquals(SceneExposureMetrics.GRID_COLS * SceneExposureMetrics.GRID_ROWS, metrics.spatialGrid.size)
        // Left column must be much darker than right column in the 8x6 spatial descriptor.
        assertTrue(metrics.spatialGrid[0] < 0.01f)
        assertTrue(metrics.spatialGrid[SceneExposureMetrics.GRID_COLS - 1] > 0.90f)
    }

    @Test
    fun linearLightMeteringConvergesAccuratelyWithoutGammaUnderestimation() {
        // Scene exposed exactly 1.0 stop darker than target 0.42 sRGB middle gray.
        val targetLinear = LocalToneMapping.linear(AlgorithmicExposurePolicy.BASE_TARGET_DISPLAY_LUMA)
        var simulatedExposureOffsetEv = -1.0f
        var correctionEv = 0f

        repeat(16) {
            val currentLinear = (targetLinear * 2f.pow(simulatedExposureOffsetEv + correctionEv)).coerceIn(0f, 1f)
            val byteVal = (LocalToneMapping.encoded(currentLinear) * 255f).roundToInt().coerceIn(0, 255).toByte()
            val frame = ByteArray(64 * 48) { byteVal }
            val metrics = SceneExposureAnalyzer.analyzeLumaBytes(frame, 64, 48, mode = XpanMeteringMode.AVERAGE, sampleStep = 2)
            val decision = AlgorithmicExposurePolicy.evaluate(
                metrics,
                ExposureContext(
                    mode = XpanMeteringMode.AVERAGE,
                    userEv = 0f,
                    wdrEnabled = false,
                    isXpanMode = true,
                    previousCorrectionEv = correctionEv,
                    previousWdrBiasEv = 0f
                )
            )
            correctionEv = decision.softwareCorrectionEv
        }

        // Must converge tightly to +1.0 EV (within deadband), proving linear-light EV accuracy.
        assertEquals(1.0f, correctionEv, 0.12f)
    }

    @Test
    fun highlightWeightedEttrProtectsBrightSkyButIgnoresPinpointSpecularBulb() {
        val w = 80
        val h = 60

        // Case A: 15% clipped sky + 85% midtone street -> pull exposure down.
        val backlit = ByteArray(w * h) { i -> if (i < w * h * 15 / 100) 254.toByte() else 110.toByte() }
        val backlitMetrics = SceneExposureAnalyzer.analyzeLumaBytes(
            backlit, w, h, mode = XpanMeteringMode.HIGHLIGHT_WEIGHTED, sampleStep = 1
        )
        val backlitDecision = AlgorithmicExposurePolicy.evaluate(
            backlitMetrics,
            ExposureContext(
                mode = XpanMeteringMode.HIGHLIGHT_WEIGHTED,
                userEv = 0f,
                wdrEnabled = false,
                isXpanMode = true,
                previousCorrectionEv = 0f,
                previousWdrBiasEv = 0f
            )
        )
        assertTrue("ETTR must pull down on clipped sky", backlitDecision.softwareCorrectionEv < -0.1f)

        // Case B: Dark room with 0.5% pinpoint bright bulb -> p98 stays dark, must lift exposure!
        val pinpoint = ByteArray(w * h) { i -> if (i < (w * h) / 200) 255.toByte() else 58.toByte() }
        val pinpointMetrics = SceneExposureAnalyzer.analyzeLumaBytes(
            pinpoint, w, h, mode = XpanMeteringMode.HIGHLIGHT_WEIGHTED, sampleStep = 1
        )
        val pinpointDecision = AlgorithmicExposurePolicy.evaluate(
            pinpointMetrics,
            ExposureContext(
                mode = XpanMeteringMode.HIGHLIGHT_WEIGHTED,
                userEv = 0f,
                wdrEnabled = false,
                isXpanMode = true,
                previousCorrectionEv = 0f,
                previousWdrBiasEv = 0f
            )
        )
        assertTrue("Pinpoint bulb <1% must not crush dark room", pinpointDecision.softwareCorrectionEv > 0.1f)
    }

    @Test
    fun adaptiveWdrBiasScalesWithSceneDrAndConvergesWithoutOscillation() {
        val w = 64
        val h = 48

        // Low-DR dim indoor scene (nominal linear 0.08 across frame) -> gentle bias near -0.20 EV.
        var dimBias = LocalToneMapping.HIGHLIGHT_BIAS_EV
        val dimHistory = mutableListOf<Float>()
        repeat(20) {
            val capturedLin = (0.08f * 2f.pow(dimBias)).coerceIn(0f, 1f)
            val b = (LocalToneMapping.encoded(capturedLin) * 255f).roundToInt().coerceIn(0, 255).toByte()
            val metrics = SceneExposureAnalyzer.analyzeLumaBytes(ByteArray(w * h) { b }, w, h, sampleStep = 2)
            dimBias = AlgorithmicExposurePolicy.computeAdaptiveWdrBias(metrics, dimBias)
            dimHistory.add(dimBias)
        }
        assertTrue("Dim flat scene should keep gentle bias (> -0.35 EV), got $dimBias", dimBias > -0.35f)
        assertTrue("Dim bias must settle without hunting", abs(dimHistory.last() - dimHistory[dimHistory.size - 2]) < 0.01f)

        // Harsh backlit high-DR scene (25% bright sky at nominal linear 1.80, 75% shadow at 0.04).
        var backlitBias = LocalToneMapping.HIGHLIGHT_BIAS_EV
        val backlitHistory = mutableListOf<Float>()
        repeat(25) {
            val skyLin = (1.80f * 2f.pow(backlitBias)).coerceIn(0f, 1f)
            val streetLin = (0.04f * 2f.pow(backlitBias)).coerceIn(0f, 1f)
            val skyByte = (LocalToneMapping.encoded(skyLin) * 255f).roundToInt().coerceIn(0, 255).toByte()
            val streetByte = (LocalToneMapping.encoded(streetLin) * 255f).roundToInt().coerceIn(0, 255).toByte()
            val frame = ByteArray(w * h) { i -> if (i < w * h / 4) skyByte else streetByte }
            val metrics = SceneExposureAnalyzer.analyzeLumaBytes(frame, w, h, sampleStep = 2)
            backlitBias = AlgorithmicExposurePolicy.computeAdaptiveWdrBias(metrics, backlitBias)
            backlitHistory.add(backlitBias)
        }
        assertTrue("Harsh backlit scene should deepen highlight bias (< -0.95 EV), got $backlitBias", backlitBias < -0.95f)
        assertTrue("Backlit bias must settle cleanly without oscillation", abs(backlitHistory.last() - backlitHistory[backlitHistory.size - 2]) < 0.02f)
    }

    @Test
    fun wdrV2RecoversMidtonesPreservesCrispWhitesAndIsStrictlyMonotonic() {
        for (recovery in listOf(0f, 0.35f, 0.70f, 1.25f)) {
            val params = ToneMappingParams(exposureRecoveryEv = recovery)
            var previous = 0f
            for (i in 1..1000) {
                val y = i / 1000f
                val l = LocalToneMapping.logLuma(y)
                val out = y * 2f.pow(LocalToneMapping.gainStops(l, l, l, params))
                assertTrue("Non-monotonic at recovery=$recovery y=$y", out >= previous - 1e-6f)
                assertTrue(out.isFinite())
                previous = out
            }
            // Pure white 1.0 must land crisply near whiteCeiling (~0.965 linear), never muddy 0.81 gray.
            assertEquals(ToneMappingParams.DEFAULT_WHITE_CEILING, previous, 0.005f)

            // Black material in bright surroundings remains protected.
            val darkLog = LocalToneMapping.logLuma(0.025f)
            assertEquals(
                0f,
                LocalToneMapping.gainStops(darkLog, darkLog, LocalToneMapping.logLuma(0.50f), params),
                0.001f
            )
        }

        // Verify midtone & highlight recovery for a -0.7 EV protected daylight frame.
        val params = ToneMappingParams(exposureRecoveryEv = 0.70f)
        fun evalScene(sceneLinear: Float): Float {
            val captured = (sceneLinear * 2f.pow(-0.70f)).coerceIn(1f / 4096f, 1f)
            val l = LocalToneMapping.logLuma(captured)
            return captured * 2f.pow(LocalToneMapping.gainStops(l, l, l, params))
        }
        val midtoneOut = evalScene(0.50f)
        val skyOut = evalScene(0.95f)
        val brightCloudOut = evalScene(1.55f)
        assertTrue("Bright midtone 0.50 should stay near natural exposure (>0.44), got $midtoneOut", midtoneOut > 0.44f)
        assertTrue("Bright clouds (+0.63 EV above clip) must stay separated above 0.95 sky", brightCloudOut > skyOut + 0.12f)
        assertTrue("Bright clouds must stay cleanly below 1.0", brightCloudOut < 0.99f)
    }

    @Test
    fun isoAwareToneEstimatorModeratesShadowLiftAtHighIso() {
        val lowIso = AlgorithmicToneParameterEstimator.estimate(null, -0.70f, iso = 100)
        val highIso = AlgorithmicToneParameterEstimator.estimate(null, -0.70f, iso = 6400)

        assertEquals(0.70f, lowIso.exposureRecoveryEv, 0.001f)
        assertTrue("High ISO must cap shadow lift below low ISO", highIso.shadowLiftStops < lowIso.shadowLiftStops - 0.4f)
        assertTrue("High ISO should apply stronger shadow chroma moderation", highIso.shadowChromaModeration > lowIso.shadowChromaModeration)
    }

    @Test
    fun pluggableAiRegistryAllowsSwappingModelsCleanly() {
        CameraAlgorithmRegistry.exposurePolicy = ExposurePolicy { _, _ ->
            ExposureDecision(softwareCorrectionEv = 0.5f, wdrHighlightBiasEv = -0.9f, shouldApply = true)
        }
        CameraAlgorithmRegistry.toneParameterEstimator = ToneParameterEstimator { _, _, _ ->
            ToneMappingParams(exposureRecoveryEv = 0.9f, shadowLiftStops = 1.2f)
        }

        val decision = CameraAlgorithmRegistry.exposurePolicy.evaluate(
            SceneExposureMetrics.empty(),
            ExposureContext(XpanMeteringMode.AVERAGE, 0f, true, true)
        )
        val params = CameraAlgorithmRegistry.toneParameterEstimator.estimate(null, -0.9f, 200)

        assertEquals(0.5f, decision.softwareCorrectionEv, 0.0001f)
        assertEquals(-0.9f, decision.wdrHighlightBiasEv, 0.0001f)
        assertEquals(0.9f, params.exposureRecoveryEv, 0.0001f)
        assertEquals(1.2f, params.shadowLiftStops, 0.0001f)
    }

    @Test
    fun normalModeHighlightWeightedEnablesLowCostAnalysisWithoutChangingDefaultPolicy() {
        val defaultCamera = PreviewAnalysisPolicy.forMode(PreviewDisplayMode.CAMERA)
        assertFalse(defaultCamera.shouldProcessFrame(1))
        assertEquals(0, defaultCamera.processEveryNthFrame)

        val ettrCamera = PreviewAnalysisPolicy.forMode(
            mode = PreviewDisplayMode.CAMERA,
            isXpanMode = false,
            wdrEnabled = false,
            meteringMode = XpanMeteringMode.HIGHLIGHT_WEIGHTED
        )
        assertEquals(2, ettrCamera.processEveryNthFrame)
        assertFalse(ettrCamera.shouldProcessFrame(1))
        assertTrue(ettrCamera.shouldProcessFrame(2))
    }
}
