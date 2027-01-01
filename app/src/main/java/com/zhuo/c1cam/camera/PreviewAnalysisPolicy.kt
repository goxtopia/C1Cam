package com.zhuo.c1cam.camera

import com.zhuo.c1cam.settings.PreviewDisplayMode
import com.zhuo.c1cam.xpan.XpanMeteringMode
import com.zhuo.c1cam.xpan.XpanMode

data class PreviewAnalysisPolicy(
    val useHighestAvailableResolution: Boolean,
    val analysisWidth: Int,
    val analysisHeight: Int,
    val processEveryNthFrame: Int
) {
    fun shouldProcessFrame(frameIndex: Long): Boolean {
        if (processEveryNthFrame <= 0) return false
        return frameIndex % processEveryNthFrame == 0L
    }

    companion object {
        private const val CAMERA_ANALYSIS_WIDTH = 1280
        private const val CAMERA_ANALYSIS_HEIGHT = 720

        fun forMode(
            mode: PreviewDisplayMode,
            isXpanMode: Boolean = false,
            wdrEnabled: Boolean = false,
            meteringMode: XpanMeteringMode = XpanMeteringMode.CENTER_WEIGHTED
        ): PreviewAnalysisPolicy {
            if (isXpanMode) {
                return PreviewAnalysisPolicy(
                    useHighestAvailableResolution = false,
                    analysisWidth = XpanMode.ANALYSIS_WIDTH,
                    analysisHeight = XpanMode.ANALYSIS_HEIGHT,
                    processEveryNthFrame = 2
                )
            }
            return when (mode) {
                PreviewDisplayMode.CAMERA -> when {
                    wdrEnabled -> PreviewAnalysisPolicy(
                        useHighestAvailableResolution = false,
                        analysisWidth = CAMERA_ANALYSIS_WIDTH,
                        analysisHeight = CAMERA_ANALYSIS_HEIGHT,
                        processEveryNthFrame = 1
                    )
                    meteringMode == XpanMeteringMode.HIGHLIGHT_WEIGHTED -> PreviewAnalysisPolicy(
                        useHighestAvailableResolution = false,
                        analysisWidth = XpanMode.ANALYSIS_WIDTH,
                        analysisHeight = XpanMode.ANALYSIS_HEIGHT,
                        processEveryNthFrame = 2
                    )
                    else -> PreviewAnalysisPolicy(
                        useHighestAvailableResolution = false,
                        analysisWidth = CAMERA_ANALYSIS_WIDTH,
                        analysisHeight = CAMERA_ANALYSIS_HEIGHT,
                        processEveryNthFrame = 0
                    )
                }
                PreviewDisplayMode.RECTIFIED -> PreviewAnalysisPolicy(
                    useHighestAvailableResolution = false,
                    analysisWidth = CAMERA_ANALYSIS_WIDTH,
                    analysisHeight = CAMERA_ANALYSIS_HEIGHT,
                    processEveryNthFrame = 1
                )
            }
        }
    }
}
