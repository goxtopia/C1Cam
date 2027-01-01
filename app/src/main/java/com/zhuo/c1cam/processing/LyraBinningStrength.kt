package com.zhuo.c1cam.processing

/**
 * Residual blend strength for Lyra v3 Hybrid-DiT 4-in-1 linear RAW binning:
 * `out = floor + strength * (pred - floor)`.
 */
enum class LyraBinningStrength(
    val storageValue: String,
    val displayName: String,
    val choiceLabel: String,
    val blendWeight: Float
) {
    CLEAN_100(
        storageValue = "clean_100",
        displayName = "100%",
        choiceLabel = "100% · Clean (Full Lyra v3 Hybrid-DiT)",
        blendWeight = 1.0f
    ),
    NATURAL_80(
        storageValue = "natural_80",
        displayName = "80%",
        choiceLabel = "80% · Natural micro-grain",
        blendWeight = 0.80f
    ),
    SUBTLE_60(
        storageValue = "subtle_60",
        displayName = "60%",
        choiceLabel = "60% · Subtle denoise",
        blendWeight = 0.60f
    ),
    PURE_FLOOR_0(
        storageValue = "pure_floor_0",
        displayName = "0% Floor",
        choiceLabel = "0% · Pure 4-in-1 linear floor (No AI)",
        blendWeight = 0.0f
    );

    companion object {
        val DEFAULT: LyraBinningStrength = CLEAN_100

        fun fromStorageValue(value: String?): LyraBinningStrength {
            return entries.firstOrNull { it.storageValue == value } ?: DEFAULT
        }
    }
}
