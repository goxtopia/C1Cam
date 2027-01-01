package com.zhuo.c1cam.processing

/**
 * Decoupled luminance-only (Y-channel) texture retention from the pure 4-in-1 linear RAW floor.
 *
 * Adds back a pure neutral achromatic luminance residual `deltaY = Y(floor_wb) - Y(denoised_wb)`
 * in white-balanced linear space with gentle deep-shadow read-noise tapering, preserving 100% of
 * Lyra v3 Hybrid-DiT's chroma denoising (0% color noise leakage, 0% hue shift) while restoring
 * crisp micro-texture and natural film-like monochrome grain.
 */
enum class LyraLumaRetention(
    val storageValue: String,
    val displayName: String,
    val choiceLabel: String,
    val retentionWeight: Float
) {
    OFF_0(
        storageValue = "off_0",
        displayName = "0%",
        choiceLabel = "0% · Clean (Full Hybrid-DiT)",
        retentionWeight = 0.0f
    ),
    SUBTLE_15(
        storageValue = "subtle_15",
        displayName = "15%",
        choiceLabel = "15% · Subtle optical texture",
        retentionWeight = 0.15f
    ),
    NATURAL_30(
        storageValue = "natural_30",
        displayName = "30%",
        choiceLabel = "30% · Natural micro-grain",
        retentionWeight = 0.30f
    ),
    FILM_50(
        storageValue = "film_50",
        displayName = "50%",
        choiceLabel = "50% · Monochrome film grain",
        retentionWeight = 0.50f
    );

    companion object {
        val DEFAULT: LyraLumaRetention = OFF_0

        fun fromStorageValue(value: String?): LyraLumaRetention {
            return entries.firstOrNull { it.storageValue == value } ?: DEFAULT
        }
    }
}
