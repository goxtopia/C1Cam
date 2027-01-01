# C1Cam AI & Algorithm Plug-in Architecture

C1Cam stays **algorithm-first, deterministic, and zero-bloat** out of the box, while exposing clean, zero-dependency seams in `com.zhuo.c1cam.metering.CameraAlgorithmRegistry` so lightweight neural models (LiteRT / ONNX Runtime / Qualcomm QNN) can be dropped in later without touching `CameraManager`, CameraX plumbing, or OpenGL shaders.

## Available Plug-in Seams

| Seam | Interface | Default Algorithmic Impl | What a Future Model Replaces / Enhances |
|---|---|---|---|
| **Spatial Metering Weights** | `MeteringWeightProvider` | `AlgorithmicMeteringWeightProvider` | Face / subject / semantic saliency detector returning per-pixel or per-cell importance weights (e.g., expose for the person in backlit portraits). |
| **Exposure Policy (AE)** | `ExposurePolicy` | `AlgorithmicExposurePolicy` | Neural Auto-Exposure taking `SceneExposureMetrics` (64-bin histogram, `8×6` linear luminance grid, `p05/p50/p95/p98/p99`, DR stops, clip fractions) + `ExposureContext` (`iso`, `exposureTimeNs`, `userEv`) to output optimal `softwareCorrectionEv` and `wdrHighlightBiasEv`. |
| **Tone Mapping Parameters** | `ToneParameterEstimator` | `AlgorithmicToneParameterEstimator` | Neural tone-curve / HDRNet parameter predictor estimating `ToneMappingParams` (`exposureRecoveryEv`, `shadowLiftStops`, `highlightCompression`, `detailGain`, `shadowChromaModeration`) per scene, ISO & user EV. |
| **3D Color LUT** | `Lut3D` + `StillCaptureGlPipeline` | Built-in / imported `.cube` + `ToneMapLutFactory` | Image-adaptive 3D LUT generator (e.g., 17³ or 33³ neural LUT predicted on NPU from a low-res preview frame) uploaded directly into the existing `GL_TEXTURE_3D` sampler at 60 fps. |

## Example: Plugging In a Neural Exposure Policy

```kotlin
CameraAlgorithmRegistry.exposurePolicy = ExposurePolicy { metrics, context ->
    // Feed metrics.spatialGrid (8x6 linear luma) + metrics.histogram64 + metrics.dynamicRangeStops
    // into a tiny TFLite / ONNX / QNN regressor.
    val predictedOffsetEv = myNeuralAeModel.predictEvOffset(metrics.spatialGrid, metrics.histogram64)
    val fallback = AlgorithmicExposurePolicy.evaluate(metrics, context)
    fallback.copy(
        softwareCorrectionEv = (fallback.softwareCorrectionEv + predictedOffsetEv).coerceIn(-2.5f, 2.5f),
        shouldApply = true
    )
}
```

Call `CameraAlgorithmRegistry.resetToAlgorithmicDefaults()` at any time to revert cleanly to the pure algorithmic pipeline.
