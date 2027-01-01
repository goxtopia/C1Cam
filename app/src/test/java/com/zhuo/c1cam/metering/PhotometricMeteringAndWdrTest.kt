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
        assertTrue("Dim flat scene should keep gentle bias (> -0.45 EV), got $dimBias", dimBias > -0.45f)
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
    fun wdrV21KeepsHighlightsRestrainedPreservesNegativeUserEvMoodAndIsMonotonic() {
        for ((userEv, bias) in listOf(0f to -0.70f, 0f to -1.25f, -0.75f to -0.70f, -0.75f to -1.25f)) {
            val params = AlgorithmicToneParameterEstimator.estimate(null, bias, iso = 100, userEv = userEv)
            var previous = 0f
            for (i in 1..1000) {
                val y = i / 1000f
                val l = LocalToneMapping.logLuma(y)
                val out = y * 2f.pow(LocalToneMapping.gainStops(l, l, l, params))
                assertTrue("Non-monotonic at userEv=$userEv bias=$bias y=$y", out >= previous - 1e-6f)
                assertTrue(out.isFinite())
                previous = out
            }
            // Pure white stays cleanly controlled in (0.80, 0.90) linear without over-brightening.
            assertTrue("Expected controlled white ceiling in (0.80, 0.95), got $previous", previous > 0.80f && previous < 0.95f)

            // Highlights (base >= 0.35 linear) must NEVER be brightened above their captured value.
            val skyLog = LocalToneMapping.logLuma(0.35f)
            assertTrue(
                "Highlights must never get positive gain",
                LocalToneMapping.gainStops(skyLog, skyLog, skyLog, params) <= 0.001f
            )

            // Black material in bright surroundings remains protected.
            val darkLog = LocalToneMapping.logLuma(0.025f)
            assertEquals(
                0f,
                LocalToneMapping.gainStops(darkLog, darkLog, LocalToneMapping.logLuma(0.50f), params),
                0.001f
            )
        }

        // Negative user EV (-0.75 EV) must preserve the darker mood instead of auto-brightening back up.
        val neutralParams = AlgorithmicToneParameterEstimator.estimate(null, -1.10f, iso = 100, userEv = 0f)
        val moodyParams = AlgorithmicToneParameterEstimator.estimate(null, -1.10f, iso = 100, userEv = -0.75f)
        assertEquals(0f, moodyParams.exposureRecoveryEv, 0.001f)
        assertTrue(
            "Negative user EV must restrain shadow lift (${moodyParams.shadowLiftStops} < ${neutralParams.shadowLiftStops})",
            moodyParams.shadowLiftStops < neutralParams.shadowLiftStops - 0.2f
        )

        // Near-black sensor noise floor stays clean (raised black gate).
        val noiseFloorLog = LocalToneMapping.logLuma(0.0015f)
        assertEquals(0f, LocalToneMapping.gainStops(noiseFloorLog, noiseFloorLog, noiseFloorLog, moodyParams), 0.01f)
    }

    @Test
    fun wdrSoftwareAeNeverPushesPositiveIntoClippedBacklitHighlights() {
        val w = 80
        val h = 60
        // 40% bright window (clipped sky/sun) + 60% very dark interior wall.
        val frame = ByteArray(w * h) { i -> if (i % w >= w * 60 / 100) 252.toByte() else 18.toByte() }
        val metrics = SceneExposureAnalyzer.analyzeLumaBytes(frame, w, h, mode = XpanMeteringMode.CENTER_WEIGHTED, sampleStep = 1)
        val decision = AlgorithmicExposurePolicy.evaluate(
            metrics,
            ExposureContext(
                mode = XpanMeteringMode.CENTER_WEIGHTED,
                userEv = -0.75f,
                wdrEnabled = true,
                isXpanMode = true,
                previousCorrectionEv = 0f,
                previousWdrBiasEv = -0.7f
            )
        )
        assertTrue("WDR AE guardrail must not push exposure positive when window is clipping", decision.softwareCorrectionEv <= 0f)
    }

    @Test
    fun isoAwareToneEstimatorModeratesShadowLiftAtHighIso() {
        val lowIso = AlgorithmicToneParameterEstimator.estimate(null, -0.70f, iso = 100, userEv = 0f)
        val highIso = AlgorithmicToneParameterEstimator.estimate(null, -0.70f, iso = 6400, userEv = 0f)

        assertTrue("High ISO must cap shadow lift below low ISO", highIso.shadowLiftStops < lowIso.shadowLiftStops - 0.35f)
        assertTrue("High ISO should apply stronger shadow chroma moderation", highIso.shadowChromaModeration > lowIso.shadowChromaModeration)
    }

    @Test
    fun pluggableAiRegistryAllowsSwappingModelsCleanly() {
        CameraAlgorithmRegistry.exposurePolicy = ExposurePolicy { _, _ ->
            ExposureDecision(softwareCorrectionEv = 0.5f, wdrHighlightBiasEv = -0.9f, shouldApply = true)
        }
        CameraAlgorithmRegistry.toneParameterEstimator = ToneParameterEstimator { _, _, _, _ ->
            ToneMappingParams(exposureRecoveryEv = 0.25f, shadowLiftStops = 0.9f)
        }

        val decision = CameraAlgorithmRegistry.exposurePolicy.evaluate(
            SceneExposureMetrics.empty(),
            ExposureContext(XpanMeteringMode.AVERAGE, 0f, true, true)
        )
        val params = CameraAlgorithmRegistry.toneParameterEstimator.estimate(null, -0.9f, 200, 0f)

        assertEquals(0.5f, decision.softwareCorrectionEv, 0.0001f)
        assertEquals(-0.9f, decision.wdrHighlightBiasEv, 0.0001f)
        assertEquals(0.25f, params.exposureRecoveryEv, 0.0001f)
        assertEquals(0.9f, params.shadowLiftStops, 0.0001f)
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
