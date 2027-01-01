package com.zhuo.c1cam.metering

import com.zhuo.c1cam.processing.LocalToneMapping
import com.zhuo.c1cam.processing.ToneMappingParams
import com.zhuo.c1cam.xpan.XpanMeteringMode
import com.zhuo.c1cam.xpan.XpanSoftwareMeteringModel
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Spatial metering importance hook.
 * Default implementation uses geometric/photometric weighting; future neural models
 * (e.g. face/subject saliency or semantic scene meters) can plug in here without
 * modifying CameraManager or the preview analyzer.
 */
fun interface MeteringWeightProvider {
    fun weightFor(
        mode: XpanMeteringMode,
        normalizedX: Float,
        normalizedY: Float,
        previousMetrics: SceneExposureMetrics?
    ): Float
}

object AlgorithmicMeteringWeightProvider : MeteringWeightProvider {
    override fun weightFor(
        mode: XpanMeteringMode,
        normalizedX: Float,
        normalizedY: Float,
        previousMetrics: SceneExposureMetrics?
    ): Float = XpanSoftwareMeteringModel.sampleWeight(mode, normalizedX, normalizedY)
}

data class ExposureContext(
    val mode: XpanMeteringMode,
    val userEv: Float,
    val wdrEnabled: Boolean,
    val isXpanMode: Boolean,
    val adaptiveHighlightProtection: Boolean = true,
    val previousCorrectionEv: Float = 0f,
    val previousWdrBiasEv: Float = if (wdrEnabled) LocalToneMapping.HIGHLIGHT_BIAS_EV else 0f,
    val iso: Int? = null,
    val exposureTimeNs: Long? = null
)

data class ExposureDecision(
    val softwareCorrectionEv: Float,
    val wdrHighlightBiasEv: Float,
    val shouldApply: Boolean
) {
    fun totalExposureEv(userEv: Float): Float = userEv + softwareCorrectionEv + wdrHighlightBiasEv
}

/**
 * Exposure decision hook.
 * Default implementation is [AlgorithmicExposurePolicy]; future neural AE / scene-classifier
 * models can implement this interface and register via [CameraAlgorithmRegistry].
 */
fun interface ExposurePolicy {
    fun evaluate(metrics: SceneExposureMetrics, context: ExposureContext): ExposureDecision
}

/**
 * Tone-mapping parameter estimation hook.
 * Default implementation is [AlgorithmicToneParameterEstimator]; future HDRNet / neural
 * tone-curve / neural-LUT predictors can implement this interface.
 */
fun interface ToneParameterEstimator {
    fun estimate(
        metrics: SceneExposureMetrics?,
        appliedWdrBiasEv: Float,
        iso: Int?
    ): ToneMappingParams
}

object AlgorithmicExposurePolicy : ExposurePolicy {
    const val BASE_TARGET_DISPLAY_LUMA = 0.42f
    private val BASE_TARGET_LINEAR = LocalToneMapping.linear(BASE_TARGET_DISPLAY_LUMA)

    const val MIN_ADAPTIVE_WDR_BIAS_EV = -1.35f
    const val MAX_ADAPTIVE_WDR_BIAS_EV = -0.20f

    private const val MIN_LINEAR_LUMA = 0.004f
    private const val SOFTWARE_RESPONSE = 0.38f
    private const val SOFTWARE_MAX_STEP_EV = 0.65f
    private const val SOFTWARE_MAX_CORRECTION_EV = 2.5f
    private const val DEAD_BAND_EV = 0.08f
    private const val MIN_UPDATE_EV = 0.04f
    private const val BIAS_SMOOTH_ALPHA = 0.25f

    override fun evaluate(metrics: SceneExposureMetrics, context: ExposureContext): ExposureDecision {
        if (metrics.sampledPixels <= 0) {
            return ExposureDecision(
                softwareCorrectionEv = context.previousCorrectionEv,
                wdrHighlightBiasEv = if (context.wdrEnabled) context.previousWdrBiasEv else 0f,
                shouldApply = false
            )
        }

        // 1. Compute WDR highlight-protection bias (de-biased for closed-loop stability).
        val updatedWdrBias = if (!context.wdrEnabled) {
            0f
        } else if (!context.adaptiveHighlightProtection) {
            LocalToneMapping.HIGHLIGHT_BIAS_EV
        } else {
            computeAdaptiveWdrBias(metrics, context.previousWdrBiasEv)
        }

        val wdrBiasDelta = abs(updatedWdrBias - context.previousWdrBiasEv)
        val effectiveWdrBias = if (wdrBiasDelta >= MIN_UPDATE_EV || !context.wdrEnabled) {
            updatedWdrBias
        } else {
            context.previousWdrBiasEv
        }

        // 2. Software AE correction (linear-light EV error; runs in XPAN or Highlight-Weighted mode).
        val runSoftwareAe = context.isXpanMode ||
            context.mode == XpanMeteringMode.HIGHLIGHT_WEIGHTED
        if (!runSoftwareAe) {
            val shouldApply = context.wdrEnabled && abs(effectiveWdrBias - context.previousWdrBiasEv) >= MIN_UPDATE_EV
            return ExposureDecision(
                softwareCorrectionEv = 0f,
                wdrHighlightBiasEv = effectiveWdrBias,
                shouldApply = shouldApply
            )
        }

        // In linear light, shifting exposure by (userEv + wdrBias) scales target luminance by 2^(ev).
        val targetLinear = (BASE_TARGET_LINEAR * 2f.pow(context.userEv + effectiveWdrBias))
            .coerceIn(0.008f, 0.85f)
        val safeMeteredLinear = metrics.meteredLinearLuma.coerceAtLeast(MIN_LINEAR_LUMA)
        val midtoneErrorEv = log2(targetLinear / safeMeteredLinear)

        val rawErrorEv = when (context.mode) {
            XpanMeteringMode.HIGHLIGHT_WEIGHTED -> {
                // Expose to the right (ETTR): keep p98 just below highlight clipping ceiling
                // while preventing midtones from collapsing in extreme contrast.
                val highlightCeiling = (0.78f * 2f.pow((context.userEv * 0.5f).coerceIn(-1.2f, 0.4f)))
                    .coerceIn(0.25f, 0.90f)
                val safeP98 = metrics.p98Linear.coerceAtLeast(0.02f)
                var highlightErrorEv = log2(highlightCeiling / safeP98)
                if (metrics.highlightClipFraction > 0.01f) {
                    highlightErrorEv -= 0.30f * smoothstep(0.01f, 0.08f, metrics.highlightClipFraction)
                }
                val ettrUpper = midtoneErrorEv + 0.40f
                val shadowFloor = midtoneErrorEv - 2.0f
                min(ettrUpper, highlightErrorEv).coerceAtLeast(shadowFloor)
            }

            XpanMeteringMode.AVERAGE,
            XpanMeteringMode.CENTER_WEIGHTED,
            XpanMeteringMode.SPOT -> midtoneErrorEv
        }

        val clampedError = rawErrorEv.coerceIn(-SOFTWARE_MAX_STEP_EV, SOFTWARE_MAX_STEP_EV)
        val updatedCorrection = if (abs(clampedError) < DEAD_BAND_EV) {
            context.previousCorrectionEv
        } else {
            (context.previousCorrectionEv + clampedError * SOFTWARE_RESPONSE)
                .coerceIn(-SOFTWARE_MAX_CORRECTION_EV, SOFTWARE_MAX_CORRECTION_EV)
        }

        val correctionChanged = abs(updatedCorrection - context.previousCorrectionEv) >= MIN_UPDATE_EV
        val biasChanged = abs(effectiveWdrBias - context.previousWdrBiasEv) >= MIN_UPDATE_EV
        return ExposureDecision(
            softwareCorrectionEv = if (correctionChanged) updatedCorrection else context.previousCorrectionEv,
            wdrHighlightBiasEv = effectiveWdrBias,
            shouldApply = correctionChanged || biasChanged
        )
    }

    /**
     * De-biases measured p98 luminance back to nominal (0 EV WDR bias) exposure so the
     * adaptive highlight-protection target is invariant to its own feedback and cannot hunt.
     */
    internal fun computeAdaptiveWdrBias(
        metrics: SceneExposureMetrics,
        previousWdrBiasEv: Float
    ): Float {
        val currentBias = previousWdrBiasEv.coerceIn(MIN_ADAPTIVE_WDR_BIAS_EV, 0f)
        // Reconstruct nominal p98 luminance before the current WDR bias was applied.
        val nominalP98 = metrics.p98Linear * 2f.pow(-currentBias)

        // How many stops of highlight headroom would bring nominal p98 cleanly to ~0.68 linear?
        val headroomNeeded = if (nominalP98 > 0.68f) {
            log2(nominalP98 / 0.68f)
        } else {
            0f
        }

        val drFactor = smoothstep(3.0f, 7.5f, metrics.dynamicRangeStops)
        val brightFactor = smoothstep(0.32f, 0.90f, nominalP98)
        val clipNudge = if (metrics.highlightClipFraction > 0.012f) {
            0.35f * smoothstep(0.012f, 0.06f, metrics.highlightClipFraction)
        } else {
            0f
        }

        // Flat/dim scenes settle near -0.20 EV (high SNR); typical daylight near -0.65..-0.75 EV;
        // harsh backlit scenes deepen smoothly down to -1.35 EV.
        val targetBias = -(
            0.20f +
                0.42f * brightFactor * (0.45f + 0.55f * drFactor) +
                0.55f * headroomNeeded.coerceIn(0f, 1.3f) +
                clipNudge
            ).coerceIn(-MAX_ADAPTIVE_WDR_BIAS_EV, -MIN_ADAPTIVE_WDR_BIAS_EV)

        // Damped exponential smoothing prevents sudden exposure jumps when panning.
        val smoothed = currentBias + (targetBias - currentBias) * BIAS_SMOOTH_ALPHA
        return smoothed.coerceIn(MIN_ADAPTIVE_WDR_BIAS_EV, MAX_ADAPTIVE_WDR_BIAS_EV)
    }

    private fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

object AlgorithmicToneParameterEstimator : ToneParameterEstimator {
    override fun estimate(
        metrics: SceneExposureMetrics?,
        appliedWdrBiasEv: Float,
        iso: Int?
    ): ToneMappingParams {
        val recoveryEv = (-appliedWdrBiasEv).coerceIn(0f, 1.35f)

        // Reduce maximum shadow boost gently at high ISO so lifted dark areas do not turn
        // noisy or muddy, while keeping full ~1.75-stop local lift at clean base ISO.
        val isoFactor = when {
            iso == null -> 1f
            iso <= 400 -> 1f
            iso >= 6400 -> 0.58f
            else -> {
                val t = (log2(iso.toFloat()) - log2(400f)) / (log2(6400f) - log2(400f))
                1f - 0.42f * t.coerceIn(0f, 1f)
            }
        }

        // Slightly modulate shadow boost with measured scene DR so flat scenes stay crisp
        // and high-DR scenes open up smoothly.
        val drBoost = if (metrics != null && metrics.sampledPixels > 0) {
            val drT = ((metrics.dynamicRangeStops - 4.0f) / 4.5f).coerceIn(0f, 1f)
            0.90f + 0.22f * drT
        } else {
            1f
        }

        val shadowLift = (ToneMappingParams.DEFAULT_SHADOW_LIFT_STOPS * isoFactor * drBoost)
            .coerceIn(0.85f, 2.05f)

        // Slightly stronger shadow chroma moderation when ISO is high to avoid colored blotches.
        val chromaMod = if (iso != null && iso >= 1600) 0.16f else 0.08f

        return ToneMappingParams(
            exposureRecoveryEv = recoveryEv,
            shadowLiftStops = shadowLift,
            whiteCeiling = ToneMappingParams.DEFAULT_WHITE_CEILING,
            shoulderKnee = ToneMappingParams.DEFAULT_SHOULDER_KNEE,
            ambientGuardStrength = 1f,
            detailGain = 1f,
            shadowChromaModeration = chromaMod
        )
    }
}

/**
 * Central plug-in seam for swapping algorithmic metering/tone-mapping modules with
 * neural models (ONNX / LiteRT / QNN) in future versions without modifying camera plumbing.
 */
object CameraAlgorithmRegistry {
    @Volatile
    var meteringWeightProvider: MeteringWeightProvider = AlgorithmicMeteringWeightProvider

    @Volatile
    var exposurePolicy: ExposurePolicy = AlgorithmicExposurePolicy

    @Volatile
    var toneParameterEstimator: ToneParameterEstimator = AlgorithmicToneParameterEstimator

    fun resetToAlgorithmicDefaults() {
        meteringWeightProvider = AlgorithmicMeteringWeightProvider
        exposurePolicy = AlgorithmicExposurePolicy
        toneParameterEstimator = AlgorithmicToneParameterEstimator
    }
}
