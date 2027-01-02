package com.zhuo.c1cam.camera

import android.annotation.SuppressLint
import com.zhuo.c1cam.capture.CaptureFallbackCoordinator
import com.zhuo.c1cam.capture.CaptureRequestQueue
import com.zhuo.c1cam.capture.CaptureInFlightLimiter
import com.zhuo.c1cam.capture.CaptureOutputCompletion
import com.zhuo.c1cam.capture.FrameResultStore
import com.zhuo.c1cam.capture.RawImageWriter
import com.zhuo.c1cam.capture.CaptureMetadata
import com.zhuo.c1cam.capture.CaptureProcessingStage
import com.zhuo.c1cam.capture.CaptureProcessingStatus
import com.zhuo.c1cam.capture.CaptureProcessingTracker
import com.zhuo.c1cam.metering.CameraAlgorithmRegistry
import com.zhuo.c1cam.metering.ExposureContext
import com.zhuo.c1cam.metering.SceneExposureAnalyzer
import com.zhuo.c1cam.metering.SceneExposureMetrics
import com.zhuo.c1cam.processing.LutUtils
import com.zhuo.c1cam.processing.LocalToneMapping
import com.zhuo.c1cam.processing.LivePreviewGlView
import com.zhuo.c1cam.processing.GlRectificationUtils
import com.zhuo.c1cam.processing.ImageProcessor
import com.zhuo.c1cam.processing.Lut3D
import com.zhuo.c1cam.processing.ToneMappingParams
import com.zhuo.c1cam.settings.AppSettings
import com.zhuo.c1cam.settings.PreviewDisplayMode
import com.zhuo.c1cam.ui.OverlayView
import com.zhuo.c1cam.xpan.NormalizedMeteringRegion
import com.zhuo.c1cam.xpan.XpanFrameLayoutModel
import com.zhuo.c1cam.xpan.XpanMeteringFrame
import com.zhuo.c1cam.xpan.XpanMeteringMode
import com.zhuo.c1cam.xpan.XpanMeteringRegionModel
import com.zhuo.c1cam.xpan.XpanMode
import com.zhuo.c1cam.xpan.XpanSoftwareMeteringModel
import com.zhuo.c1cam.xpan.XpanTelemetry
import android.graphics.ImageFormat
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private const val TAP_TO_FOCUS_DURATION_SECONDS = 15L
private const val TAP_TO_FOCUS_POINT_SIZE = 0.2f

class CameraManager(
    private val activity: AppCompatActivity,
    private val viewFinder: PreviewView,
    private val previewRectified: ImageView,
    private val overlay: OverlayView,
    private val appSettings: AppSettings,
    private val imageProcessor: ImageProcessor,
    private val lutProvider: () -> Lut3D?,
    private val savedImageRotationDegreesProvider: () -> Int,
    private val onPreviewSourceAspectRatioChanged: () -> Unit,
    private val onCameraTelemetryUpdated: (XpanTelemetry) -> Unit,
    private val onAfLockStateChanged: () -> Unit,
    private val onCaptureProcessingStatusChanged: (CaptureProcessingStatus) -> Unit
) {

    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var preview: Preview? = null
    private var camera: Camera? = null
    private var latestTapToFocusRequestId: Long = 0L
    private var latestAutoFocusDistanceDiopter: Float? = null
    private var pendingAfLockAfterFocus = false
    private var analysisFrameCounter: Long = 0L
    private var lastTelemetryDispatchElapsedMs = 0L
    private var lastSoftwareMeteringUpdateElapsedMs = 0L
    private var lastLoggedMeteringMode: XpanMeteringMode? = null
    private val exposureLock = Any()
    private var lastAppliedExposureCompensationIndex: Int? = null
    @Volatile
    private var xpanSoftwareMeteringCorrectionEv = 0f
    @Volatile
    private var activeWdrHighlightBiasEv = 0f
    @Volatile
    private var latestExposureMetrics: SceneExposureMetrics? = null
    @Volatile
    private var isPreviewUseCaseBound: Boolean = false
    private var boundSessionConfig: CameraSessionConfig? = null
    @Volatile
    private var latestPreviewSourceAspectRatio: Float = 3f / 4f
    @Volatile
    private var latestHistogram = FloatArray(64)
    @Volatile
    private var latestCaptureMetadata: CaptureMetadata? = null
    @Volatile
    private var latestStillCaptureMetadata: CaptureMetadata? = null
    private val stillMetadataByTimestamp = object : LinkedHashMap<Long, CaptureMetadata>(24, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CaptureMetadata>?): Boolean = size > 16
    }
    @Volatile
    private var targetRotation: Int = Surface.ROTATION_0
    val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureRequestQueue = CaptureRequestQueue(ContextCompat.getMainExecutor(activity))
    private val captureCallbackExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val rawSaveExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val rawImageWriter = RawImageWriter(activity)
    private val frameResults = FrameResultStore<TotalCaptureResult>(capacity = 32)
    private var rawCharacteristics: CameraCharacteristics? = null
    private var rawAnalysisPreview: LivePreviewGlView? = null
    private var rectifiedGlPreview: LivePreviewGlView? = null
    private var rawBitmapPreview: ImageView? = null
    private var gpuPreviewEnabled = (activity.getSystemService(android.content.Context.ACTIVITY_SERVICE)
        as android.app.ActivityManager).deviceConfigurationInfo.reqGlEsVersion >= 0x30000
    private val captureProcessingExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureSaveExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureInFlightLimiter = CaptureInFlightLimiter(MAX_CAPTURES_IN_FLIGHT)
    private val captureProcessingTracker = CaptureProcessingTracker()
    private val captureSequence = AtomicLong(0L)

    @OptIn(ExperimentalCamera2Interop::class)
    fun startCamera() {
        synchronized(exposureLock) {
            xpanSoftwareMeteringCorrectionEv = 0f
            activeWdrHighlightBiasEv = if (appSettings.isWdrMode) LocalToneMapping.HIGHLIGHT_BIAS_EV else 0f
            lastSoftwareMeteringUpdateElapsedMs = 0L
            lastAppliedExposureCompensationIndex = null
        }
        latestExposureMetrics = null
        boundSessionConfig = currentSessionConfig()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(activity)

        val cameraCaptureCallback = createAfStateCaptureCallback()

        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()

            val previewBuilder = Preview.Builder()
                .setTargetRotation(targetRotation)
            if (appSettings.isXpanMode) {
                previewBuilder.setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(XpanMode.PREVIEW_WIDTH, XpanMode.PREVIEW_HEIGHT),
                                FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                )
            }
            val previewUseCase = previewBuilder.build().also {
                it.setSurfaceProvider(viewFinder.surfaceProvider)
            }
            preview = previewUseCase

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            val cameraInfo = cameraSelector.filter(cameraProvider.availableCameraInfos).firstOrNull()
                ?: return@addListener showCaptureResult("No back camera available")
            val rawSupported = ImageCapture.getImageCaptureCapabilities(cameraInfo)
                .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
            val lyraBinningActive = appSettings.isLyraRawBinningActive
            val needsRaw = appSettings.imageOutputFormat.includesRaw || lyraBinningActive
            val useRaw = needsRaw && rawSupported
            rawCharacteristics = if (useRaw) {
                val manager = activity.getSystemService(android.content.Context.CAMERA_SERVICE)
                    as android.hardware.camera2.CameraManager
                manager.getCameraCharacteristics(Camera2CameraInfo.from(cameraInfo).cameraId)
            } else null
            if (needsRaw && !useRaw) {
                val reason = if (lyraBinningActive) {
                    "RAW unavailable; High ISO binning will use 2×2 algorithm"
                } else {
                    "RAW is not supported by this camera; saving JPG only"
                }
                showCaptureResult(reason)
            }
            if (useRaw && lyraBinningActive) {
                runCatching {
                    captureProcessingExecutor.execute { imageProcessor.warmUpLyraEngine() }
                }
            }
            val imageCaptureBuilder = ImageCapture.Builder()
                .setTargetRotation(targetRotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            if (useRaw) {
                imageCaptureBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                    .setJpegQuality(100)
            } else {
                imageCaptureBuilder.useYuvBuffer()
            }
            // Register once on ImageCapture (which is always bound) to avoid duplicate per-frame callbacks.
            Camera2Interop.Extender(imageCaptureBuilder)
                .setSessionCaptureCallback(cameraCaptureCallback)
            val imageCaptureUseCase = imageCaptureBuilder.build()
            imageCapture = imageCaptureUseCase

            val requestedAnalysisPolicy = PreviewAnalysisPolicy.forMode(
                appSettings.previewDisplayMode,
                appSettings.isXpanMode,
                appSettings.isWdrMode,
                appSettings.xpanMeteringMode
            )
            // RAW + JPEG + analysis is a guaranteed three-stream combination at preview
            // resolution. A fourth Preview stream is not guaranteed, even on RAW devices.
            val cameraWdrPreview = appSettings.isWdrMode &&
                (appSettings.isXpanMode || appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA)
            val useAnalysisPreview = (useRaw && requestedAnalysisPolicy.processEveryNthFrame > 0) || cameraWdrPreview
            val previewAnalysisPolicy = if (useAnalysisPreview) {
                requestedAnalysisPolicy.copy(useHighestAvailableResolution = false,
                    analysisWidth = if (appSettings.isXpanMode) XpanMode.PREVIEW_WIDTH else 1280,
                    analysisHeight = if (appSettings.isXpanMode) XpanMode.PREVIEW_HEIGHT else 720)
            } else requestedAnalysisPolicy
            val glPreview = configureGlPreview(
                cameraSurface = useAnalysisPreview && (appSettings.isXpanMode || appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA),
                rectified = !appSettings.isXpanMode && appSettings.previewDisplayMode == PreviewDisplayMode.RECTIFIED
            )
            val imageAnalysisUseCase = createImageAnalysis(previewAnalysisPolicy)
            imageAnalysis = imageAnalysisUseCase
            analysisFrameCounter = 0L

            imageAnalysisUseCase.setAnalyzer(cameraExecutor) { imageProxy ->
                var handedToDisplay = false
                try {
                    val frameIndex = ++analysisFrameCounter
                    updateLatestPreviewSourceAspectRatio(PreviewFrameAspectRatioModel.fromFrame(
                        imageProxy.width, imageProxy.height, imageProxy.imageInfo.rotationDegrees))
                    val analyzeFrame = previewAnalysisPolicy.shouldProcessFrame(frameIndex)
                    if (appSettings.isXpanMode) {
                        if (analyzeFrame) {
                            val metrics = analyzeSceneExposure(imageProxy, isXpan = true)
                            latestExposureMetrics = metrics
                            latestHistogram = metrics.histogram64
                            updateSoftwareExposure(metrics)
                            dispatchCameraTelemetry()
                        }
                        // Metering can run at a lower rate; the viewfinder displays every frame.
                        if (useAnalysisPreview && glPreview != null) {
                            val geometry = PreviewFrameGeometry.forXpan(imageProxy.width, imageProxy.height,
                                imageProxy.imageInfo.rotationDegrees, appSettings.xpanAspectRatio)
                            val params = currentToneMappingParams()
                            handedToDisplay = true
                            glPreview.submit(imageProxy, geometry, lutProvider(), appSettings.isWdrMode, params)
                        } else if (useAnalysisPreview && analyzeFrame) {
                            showBitmapPreviewFallback(imageProxy)
                        }
                        return@setAnalyzer
                    }
                    if (!analyzeFrame) return@setAnalyzer
                    // Analyze exposure every 2nd processed frame in Normal mode when WDR or ETTR metering is active.
                    if ((appSettings.isWdrMode || appSettings.xpanMeteringMode == XpanMeteringMode.HIGHLIGHT_WEIGHTED) &&
                        frameIndex % 2L == 0L
                    ) {
                        val metrics = analyzeSceneExposure(imageProxy, isXpan = false)
                        latestExposureMetrics = metrics
                        latestHistogram = metrics.histogram64
                        updateSoftwareExposure(metrics)
                        dispatchCameraTelemetry()
                    }
                    if (cameraWdrPreview || (useAnalysisPreview && appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA)) {
                        if (glPreview != null) {
                            val geometry = PreviewFrameGeometry.forCamera(imageProxy.width, imageProxy.height,
                                imageProxy.imageInfo.rotationDegrees)
                            val params = currentToneMappingParams()
                            handedToDisplay = true
                            glPreview.submit(imageProxy, geometry, null, appSettings.isWdrMode, params)
                        } else showBitmapPreviewFallback(imageProxy)
                        return@setAnalyzer
                    }
                    if (appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA) {
                        // Analysis-only pass (e.g., Normal mode Highlight-Weighted ETTR without WDR).
                        return@setAnalyzer
                    }
                    val points = overlay.getNormalizedPoints()
                    val viewW = viewFinder.width
                    val viewH = viewFinder.height
                    if (points.size != 4 || viewW <= 0 || viewH <= 0) return@setAnalyzer
                    val params = currentToneMappingParams()
                    if (glPreview == null) {
                        val bitmap = imageProcessor.processForPreview(imageProxy, points, viewW, viewH,
                            appSettings.targetAspectRatio, lutProvider(), appSettings.isCropModeOff,
                            appSettings.focalLength, appSettings.noCropAspectRatio, appSettings.isWdrMode, params)
                        activity.runOnUiThread {
                            if (appSettings.previewDisplayMode == PreviewDisplayMode.RECTIFIED) {
                                previewRectified.setImageBitmap(bitmap)
                            }
                        }
                        return@setAnalyzer
                    }
                    val geometry = StillCaptureGeometry.create(imageProxy.width, imageProxy.height,
                        imageProxy.imageInfo.rotationDegrees, points, viewW, viewH,
                        appSettings.targetAspectRatio, appSettings.isCropModeOff,
                        appSettings.focalLength, appSettings.noCropAspectRatio, 0)
                    handedToDisplay = true
                    checkNotNull(glPreview).submit(imageProxy, geometry, lutProvider(), appSettings.isWdrMode, params)
                } catch (error: Exception) {
                    Log.w("CameraManager", "Preview frame skipped", error)
                } finally {
                    if (!handedToDisplay) imageProxy.close()
                }
            }

            try {
                cameraProvider.unbindAll()

                val useCases = mutableListOf<androidx.camera.core.UseCase>(imageCaptureUseCase)
                isPreviewUseCaseBound = !useAnalysisPreview
                if (!useAnalysisPreview) useCases.add(previewUseCase)
                if (previewAnalysisPolicy.processEveryNthFrame > 0) useCases.add(imageAnalysisUseCase)
                camera = cameraProvider.bindToLifecycle(activity, cameraSelector, *useCases.toTypedArray())
                updatePreviewAspectRatioFromResolution()

                updateCameraSettings()
                applyFocusMode()
                setExposureCompensation(appSettings.evVal)
                if (appSettings.isAfLocked && latestAutoFocusDistanceDiopter == null) {
                    setAfLocked(true)
                }

            } catch (exc: Exception) {
                Log.e("CameraManager", "Use case binding failed", exc)
                imageCapture = null
                if (useRaw) {
                    // Some RAW cameras cannot combine RAW/JPEG with live analysis.
                    rawCharacteristics = null
                    configureGlPreview(
                        cameraSurface = useAnalysisPreview && (appSettings.isXpanMode || appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA),
                        rectified = !appSettings.isXpanMode && appSettings.previewDisplayMode == PreviewDisplayMode.RECTIFIED
                    )
                    val fallback = ImageCapture.Builder()
                        .useYuvBuffer()
                        .setTargetRotation(targetRotation)
                    Camera2Interop.Extender(fallback).setSessionCaptureCallback(cameraCaptureCallback)
                    val fallbackCapture = fallback.build()
                    try {
                        cameraProvider.unbindAll()
                        isPreviewUseCaseBound = !useAnalysisPreview
                        val fallbackUseCases = if (useAnalysisPreview) arrayOf(fallbackCapture, imageAnalysisUseCase)
                            else arrayOf(previewUseCase, fallbackCapture, imageAnalysisUseCase)
                        camera = cameraProvider.bindToLifecycle(activity, cameraSelector, *fallbackUseCases)
                        imageCapture = fallbackCapture
                        updateCameraSettings()
                        applyFocusMode()
                        setExposureCompensation(appSettings.evVal)
                        showCaptureResult("RAW unavailable with this preview configuration; saving JPG only")
                    } catch (fallbackError: Exception) {
                        Log.e("CameraManager", "JPG fallback binding failed", fallbackError)
                        showCaptureResult("Could not start camera")
                    }
                }
            }

        }, ContextCompat.getMainExecutor(activity))
    }

    fun updatePreviewAnalysisMode() {
        startCamera()
    }

    /**
     * Rebinds camera use cases only when the stream topology changed (mode, RAW, WDR,
     * preview display, or ETTR analysis), avoiding unnecessary viewfinder restarts when
     * changing LUT, JPEG quality, denoise, or UI settings.
     */
    fun rebindIfNeeded() {
        val desired = currentSessionConfig()
        if (camera == null || boundSessionConfig != desired) {
            startCamera()
        } else {
            synchronized(exposureLock) {
                if (!appSettings.isWdrMode) {
                    activeWdrHighlightBiasEv = 0f
                } else if (!appSettings.isAdaptiveWdrMeteringEnabled) {
                    activeWdrHighlightBiasEv = LocalToneMapping.HIGHLIGHT_BIAS_EV
                } else if (activeWdrHighlightBiasEv == 0f) {
                    activeWdrHighlightBiasEv = LocalToneMapping.HIGHLIGHT_BIAS_EV
                }
            }
            updateCameraSettings()
            applyFocusMode()
            setExposureCompensation(appSettings.evVal)
        }
    }

    private fun currentSessionConfig(): CameraSessionConfig = CameraSessionConfig(
        isXpanMode = appSettings.isXpanMode,
        needsRaw = appSettings.imageOutputFormat.includesRaw || appSettings.isLyraRawBinningActive,
        previewDisplayMode = appSettings.previewDisplayMode,
        isWdrMode = appSettings.isWdrMode,
        needsNormalAnalysis = !appSettings.isXpanMode &&
            appSettings.previewDisplayMode == PreviewDisplayMode.CAMERA &&
            !appSettings.isWdrMode &&
            appSettings.xpanMeteringMode == XpanMeteringMode.HIGHLIGHT_WEIGHTED
    )

    // CameraX has no public YUV still-output option. Preserve the existing direct YUV
    // GPU path with this narrowly scoped API use, verified against pinned CameraX 1.6.2.
    @SuppressLint("RestrictedApi")
    private fun ImageCapture.Builder.useYuvBuffer(): ImageCapture.Builder =
        setBufferFormat(ImageFormat.YUV_420_888)

    private fun configureGlPreview(cameraSurface: Boolean, rectified: Boolean): LivePreviewGlView? {
        if (cameraSurface && gpuPreviewEnabled && rawAnalysisPreview == null) {
            val parent = viewFinder.parent as ViewGroup
            rawAnalysisPreview = LivePreviewGlView(activity).also {
                setPreviewFailureHandler(it)
                parent.addView(it, parent.indexOfChild(viewFinder) + 1,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        if (rectified && gpuPreviewEnabled && rectifiedGlPreview == null) {
            val parent = previewRectified.parent as ViewGroup
            rectifiedGlPreview = LivePreviewGlView(activity).also { display ->
                setPreviewFailureHandler(display)
                parent.addView(display, parent.indexOfChild(previewRectified) + 1,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT))
                display.setOnTouchListener { _, event -> previewRectified.dispatchTouchEvent(event) }
            }
        }
        rawAnalysisPreview?.apply {
            setActive(cameraSurface && gpuPreviewEnabled)
            visibility = if (cameraSurface && gpuPreviewEnabled) View.VISIBLE else View.GONE
        }
        rectifiedGlPreview?.apply {
            setActive(rectified && gpuPreviewEnabled)
            visibility = if (rectified && gpuPreviewEnabled) View.VISIBLE else View.GONE
        }
        val bitmapFallback = cameraSurface && !gpuPreviewEnabled
        if (bitmapFallback && rawBitmapPreview == null) {
            val parent = viewFinder.parent as ViewGroup
            rawBitmapPreview = ImageView(activity).also {
                it.scaleType = ImageView.ScaleType.CENTER_CROP
                parent.addView(it, parent.indexOfChild(viewFinder) + 1,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        rawBitmapPreview?.apply {
            scaleType = if (appSettings.isXpanMode) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            visibility = if (bitmapFallback) View.VISIBLE else View.GONE
            if (!bitmapFallback) setImageDrawable(null)
        }
        if (rectified) previewRectified.visibility = if (gpuPreviewEnabled) View.INVISIBLE else View.VISIBLE
        return if (!gpuPreviewEnabled) null else if (cameraSurface) rawAnalysisPreview
            else if (rectified) rectifiedGlPreview else null
    }

    private fun setPreviewFailureHandler(display: LivePreviewGlView) {
        display.onRenderFailure = {
            activity.runOnUiThread {
                if (gpuPreviewEnabled && !activity.isDestroyed) {
                    gpuPreviewEnabled = false
                    startCamera()
                }
            }
        }
    }

    private fun showBitmapPreviewFallback(image: ImageProxy) {
        val decoded = image.toBitmap()
        val bitmap = if (appSettings.isWdrMode && !decoded.isMutable) decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() } else decoded
        if (appSettings.isWdrMode) LocalToneMapping.apply(bitmap, currentToneMappingParams())
        val lut = if (appSettings.isXpanMode) lutProvider() else null
        val graded = if (lut != null) LutUtils.applyLut(bitmap, lut).also {
            if (it !== bitmap) bitmap.recycle()
        } else bitmap
        val degrees = image.imageInfo.rotationDegrees
        val upright = if (degrees == 0) graded else Bitmap.createBitmap(graded, 0, 0,
            graded.width, graded.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
            .also { graded.recycle() }
        activity.runOnUiThread {
            rawBitmapPreview?.takeIf { it.visibility == View.VISIBLE }?.setImageBitmap(upright)
        }
    }

    fun getLatestPreviewSourceAspectRatio(): Float = latestPreviewSourceAspectRatio

    fun updateTargetRotation(rotation: Int) {
        targetRotation = rotation
        preview?.targetRotation = rotation
        imageCapture?.targetRotation = rotation
        imageAnalysis?.targetRotation = rotation
        updatePreviewAspectRatioFromResolution()
    }

    private fun updatePreviewAspectRatioFromResolution() {
        val info = preview?.resolutionInfo ?: return
        updateLatestPreviewSourceAspectRatio(PreviewFrameAspectRatioModel.fromFrame(
            info.resolution.width, info.resolution.height, info.rotationDegrees
        ))
    }

    private fun updateLatestPreviewSourceAspectRatio(aspectRatio: Float) {
        if (kotlin.math.abs(aspectRatio - latestPreviewSourceAspectRatio) < 0.001f) return
        latestPreviewSourceAspectRatio = aspectRatio
        activity.runOnUiThread(onPreviewSourceAspectRatioChanged)
    }

    fun takePhoto() {
        val capture = imageCapture ?: return
        if (!captureInFlightLimiter.tryAcquire()) {
            Toast.makeText(activity, "Still processing photos", Toast.LENGTH_SHORT).show()
            return
        }
        val captureId = captureSequence.incrementAndGet()
        publishCaptureProcessingStatus(captureProcessingTracker.enqueue(captureId))

        val viewW = viewFinder.width
        val viewH = viewFinder.height
        val points = overlay.getNormalizedPoints()
        val ratio = appSettings.targetAspectRatio
        val lut = lutProvider()
        val captureStartedAt = System.currentTimeMillis()
        val captureStartedElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val outputFormat = appSettings.imageOutputFormat
        val isHighIsoPixelBinningEnabled = appSettings.isHighIsoPixelBinningEnabled
        val highIsoPixelBinningMode = appSettings.highIsoPixelBinningMode
        val highIsoPixelBinningThreshold = appSettings.highIsoPixelBinningThreshold
        val lyraRawBinningSelected = appSettings.isLyraRawBinningActive
        val lyraRawBinningStrength = appSettings.lyraRawBinningStrength
        val lyraLumaRetention = appSettings.lyraLumaRetention
        val characteristics = rawCharacteristics
        val includeRaw = capture.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG && characteristics != null
        val saveDng = includeRaw && outputFormat.includesRaw
        val useLyraRaw = includeRaw && lyraRawBinningSelected
        val lyraUsedPrimary = AtomicBoolean(false)
        val lyraSkippedLowIso = AtomicBoolean(false)
        val lyraStatusBadge = AtomicReference<String?>(null)
        val lyraFallbackReason = AtomicReference<String?>(null)
        val completion = CaptureOutputCompletion(saveDng) { results ->
            captureInFlightLimiter.release()
            publishCaptureProcessingStatus(captureProcessingTracker.complete(captureId))
            val jpgSaved = results[CaptureOutputCompletion.Output.BITMAP] == true
            val rawSaved = results[CaptureOutputCompletion.Output.RAW] == true
            val usedLyra = lyraUsedPrimary.get()
            val skippedLowIso = lyraSkippedLowIso.get()
            val badge = lyraStatusBadge.get()
            val fbReason = lyraFallbackReason.get()?.let { ": $it" }.orEmpty()
            showCaptureResult(when {
                useLyraRaw && saveDng && jpgSaved && rawSaved ->
                    if (usedLyra) {
                        if (badge != null) "Lyra RAW ($badge) + DNG saved" else "Lyra RAW + DNG saved"
                    } else if (skippedLowIso) {
                        "JPG + DNG saved to Gallery"
                    } else {
                        "JPG + DNG saved (Lyra fallback$fbReason)"
                    }
                useLyraRaw && !saveDng && jpgSaved ->
                    if (usedLyra) {
                        if (badge != null) "Lyra RAW ($badge) saved" else "Lyra RAW Binning saved"
                    } else if (skippedLowIso) {
                        "Saved to Gallery"
                    } else {
                        "Saved to Gallery (Lyra fallback$fbReason)"
                    }
                useLyraRaw && saveDng && jpgSaved ->
                    if (usedLyra) "Lyra RAW saved; DNG failed" else "JPG saved; DNG failed"
                useLyraRaw && saveDng && rawSaved -> "DNG saved; photo failed"
                saveDng && jpgSaved && rawSaved -> "JPG + DNG saved to Gallery"
                saveDng && jpgSaved -> "JPG saved; DNG failed"
                saveDng && rawSaved -> "DNG saved; JPG failed"
                jpgSaved && outputFormat.includesRaw && !includeRaw -> "JPG saved (RAW unavailable)"
                jpgSaved -> "Saved to Gallery"
                else -> "Could not save photo"
            })
        }
        val jpegQuality = appSettings.jpegQuality
        val chromaDenoiseMode = appSettings.chromaDenoiseMode
        val wdrEnabled = appSettings.isWdrMode
        val isCropModeOff = XpanMode.effectiveCropModeOff(
            appSettings.isXpanMode,
            appSettings.isCropModeOff
        )
        val focalLength = appSettings.focalLength
        val processingFocalLength = XpanMode.effectiveProcessingFocalLength(
            appSettings.isXpanMode,
            focalLength
        )
        val noCropAspectRatio = XpanMode.effectiveNoCropAspectRatio(
            appSettings.isXpanMode,
            appSettings.noCropAspectRatio,
            appSettings.xpanAspectRatio
        )
        val exposureCompensationEv = camera?.cameraInfo?.exposureState?.let {
            it.exposureCompensationIndex * it.exposureCompensationStep.toFloat()
        } ?: appSettings.evVal
        val capturedWdrBiasEv = if (wdrEnabled) activeWdrHighlightBiasEv else 0f
        val capturedUserEv = appSettings.evVal
        val capturedExposureMetrics = latestExposureMetrics
        // Freeze orientation at shutter press; sensor changes during processing must not
        // alter the direction of the photo being saved.
        val savedImageRotationDegrees = savedImageRotationDegreesProvider()

        captureRequestQueue.enqueue { onImagesDelivered ->
            // CameraX RAW/JPEG requests must finish delivering both buffers before the
            // next hardware request, otherwise rapid shutters can lose a RAW callback.
            val delivery = CaptureOutputCompletion(includeRaw) { onImagesDelivered() }
            val fallbackCoordinator = if (useLyraRaw) {
                CaptureFallbackCoordinator<Pair<ImageProxy, CaptureMetadata?>> { (img, _) ->
                    img.close()
                }
            } else {
                null
            }
            try {
                capture.takePicture(
                captureCallbackExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onError(exc: ImageCaptureException) {
                        delivery.failPending()
                        if (fallbackCoordinator != null) {
                            val awaiting = fallbackCoordinator.isAwaitingFallback()
                            val heldFallback = fallbackCoordinator.onPrimaryFailed()
                            if (heldFallback != null &&
                                completion.start(CaptureOutputCompletion.Output.BITMAP)
                            ) {
                                completion.failPending()
                                try {
                                    captureProcessingExecutor.execute {
                                        processBitmap(heldFallback.first, heldFallback.second)
                                    }
                                } catch (error: RejectedExecutionException) {
                                    heldFallback.first.close()
                                    completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                                }
                            } else {
                                heldFallback?.first?.close()
                                fallbackCoordinator.cancel()
                                if (awaiting) {
                                    completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                                }
                                completion.failPending()
                            }
                        } else {
                            completion.failPending()
                        }
                        Log.e("CameraManager", "Photo capture failed: ${exc.message}", exc)
                    }

                    override fun onCaptureSuccess(image: ImageProxy) {
                        val output = if (image.format == ImageFormat.RAW_SENSOR) {
                            CaptureOutputCompletion.Output.RAW
                        } else CaptureOutputCompletion.Output.BITMAP

                        if (useLyraRaw) {
                            delivery.start(output)
                            delivery.finish(output, true)
                            if (output == CaptureOutputCompletion.Output.RAW) {
                                if (!completion.start(CaptureOutputCompletion.Output.BITMAP)) {
                                    image.close()
                                    return
                                }
                                val startedRawDng = if (saveDng) {
                                    completion.start(CaptureOutputCompletion.Output.RAW)
                                } else {
                                    false
                                }
                                val timestamp = image.imageInfo.timestamp
                                val resultFuture = frameResults.future(timestamp)
                                try {
                                    captureProcessingExecutor.execute {
                                        processLyraRaw(image, timestamp, resultFuture, startedRawDng)
                                    }
                                } catch (error: RejectedExecutionException) {
                                    frameResults.remove(timestamp)
                                    image.close()
                                    fallbackCoordinator?.cancel()
                                    if (startedRawDng) {
                                        completion.finish(CaptureOutputCompletion.Output.RAW, false)
                                    }
                                    completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                                }
                                return
                            }
                            val timestamp = image.imageInfo.timestamp
                            val matchedStillMetadata = synchronized(stillMetadataByTimestamp) {
                                stillMetadataByTimestamp.remove(timestamp)
                            }
                            val metadata = matchedStillMetadata ?: latestStillCaptureMetadata ?: latestCaptureMetadata
                            val runFallbackNow = fallbackCoordinator!!.onFallbackArrived(image to metadata)
                            if (runFallbackNow) {
                                try {
                                    captureProcessingExecutor.execute { processBitmap(image, metadata) }
                                } catch (error: RejectedExecutionException) {
                                    image.close()
                                    completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                                }
                            }
                            return
                        }

                        if (!completion.start(output)) {
                            image.close()
                            return
                        }
                        delivery.start(output)
                        delivery.finish(output, true)
                        if (output == CaptureOutputCompletion.Output.RAW) {
                            val timestamp = image.imageInfo.timestamp
                            val resultFuture = frameResults.future(timestamp)
                            try {
                                rawSaveExecutor.execute {
                                    val saved = try {
                                        rawImageWriter.save(captureId, image, checkNotNull(characteristics),
                                            resultFuture.get(5, TimeUnit.SECONDS), captureStartedAt,
                                            savedImageRotationDegrees)
                                    } catch (error: Exception) {
                                        Log.e("CameraManager", "DNG save failed", error)
                                        false
                                    } finally {
                                        frameResults.remove(timestamp)
                                        image.close()
                                    }
                                    completion.finish(output, saved)
                                }
                            } catch (error: RejectedExecutionException) {
                                frameResults.remove(timestamp)
                                image.close()
                                completion.finish(output, false)
                            }
                            return
                        }
                        // Keep callback dispatch free so RAW can start writing while JPG is on GPU.
                        val timestamp = image.imageInfo.timestamp
                        val matchedStillMetadata = synchronized(stillMetadataByTimestamp) {
                            stillMetadataByTimestamp.remove(timestamp)
                        }
                        val metadata = matchedStillMetadata ?: latestStillCaptureMetadata ?: latestCaptureMetadata
                        try {
                            captureProcessingExecutor.execute { processBitmap(image, metadata) }
                        } catch (error: RejectedExecutionException) {
                            image.close()
                            completion.finish(output, false)
                        }
                    }

                    private fun processLyraRaw(
                        rawImage: ImageProxy,
                        timestamp: Long,
                        resultFuture: java.util.concurrent.CompletableFuture<TotalCaptureResult>,
                        startedRawDng: Boolean
                    ) {
                        val rawClosed = AtomicBoolean(false)
                        fun closeRawOnce() {
                            if (rawClosed.compareAndSet(false, true)) {
                                rawImage.close()
                            }
                        }

                        var dngFinished = !startedRawDng
                        publishCaptureProcessingStatus(
                            captureProcessingTracker.update(
                                captureId,
                                CaptureProcessingStage.PROCESSING
                            )
                        )
                        try {
                            val captureResult = resultFuture.get(5, TimeUnit.SECONDS)
                            if (startedRawDng) {
                                val dngSaved = try {
                                    rawImageWriter.save(
                                        captureId,
                                        rawImage,
                                        checkNotNull(characteristics),
                                        captureResult,
                                        captureStartedAt,
                                        savedImageRotationDegrees
                                    )
                                } catch (error: Exception) {
                                    Log.e("CameraManager", "DNG save failed alongside Lyra RAW", error)
                                    false
                                }
                                dngFinished = true
                                completion.finish(CaptureOutputCompletion.Output.RAW, dngSaved)
                            }

                            val captureMetadata = buildCaptureMetadataFromResult(
                                result = captureResult,
                                capturedAtMillis = captureStartedAt,
                                equivalentFocalLengthMm = focalLength,
                                fallbackEv = exposureCompensationEv
                            )

                            // Gate Lyra RAW binning on the exact captured frame ISO (> threshold):
                            // low-ISO shots bypass NPU immediately and take the fast pure-algorithm JPEG path!
                            val shouldRunLyra = com.zhuo.c1cam.processing.HighIsoPixelBinning.shouldActivateLyraRaw(
                                enabled = isHighIsoPixelBinningEnabled,
                                mode = highIsoPixelBinningMode,
                                isoThreshold = highIsoPixelBinningThreshold,
                                captureIso = captureMetadata.iso
                            )
                            if (!shouldRunLyra) {
                                closeRawOnce()
                                lyraSkippedLowIso.set(true)
                                Log.i(
                                    CAPTURE_PERF_TAG,
                                    "capture=$captureId stage=lyra_bypass_low_iso " +
                                        "iso=${captureMetadata.iso} threshold=$highIsoPixelBinningThreshold"
                                )
                                val heldFallback = fallbackCoordinator!!.onPrimaryFailed()
                                if (heldFallback != null) {
                                    processBitmap(heldFallback.first, captureMetadata)
                                }
                                return
                            }

                            val toneMappingParams = if (wdrEnabled) {
                                CameraAlgorithmRegistry.toneParameterEstimator.estimate(
                                    metrics = capturedExposureMetrics,
                                    appliedWdrBiasEv = capturedWdrBiasEv,
                                    iso = captureMetadata.iso,
                                    userEv = capturedUserEv
                                )
                            } else {
                                ToneMappingParams.DEFAULT
                            }

                            val processedCapture = imageProcessor.processLyraRawBinningCapture(
                                captureId = captureId,
                                rawImageProxy = rawImage,
                                characteristics = checkNotNull(characteristics),
                                captureResult = captureResult,
                                strength = lyraRawBinningStrength,
                                lumaRetention = lyraLumaRetention,
                                normalizedViewPoints = points,
                                viewW = viewW,
                                viewH = viewH,
                                targetAspectRatio = ratio,
                                currentLut = lut,
                                isCropModeOff = isCropModeOff,
                                focalLength = processingFocalLength,
                                noCropAspectRatio = noCropAspectRatio,
                                outputFormat = outputFormat,
                                jpegQuality = jpegQuality,
                                captureMetadata = captureMetadata,
                                savedImageRotationDegrees = savedImageRotationDegrees,
                                wdrEnabled = wdrEnabled,
                                toneMappingParams = toneMappingParams,
                                closeRawAfterUnpack = ::closeRawOnce
                            )
                            lyraStatusBadge.set(processedCapture.statusBadge)
                            lyraUsedPrimary.set(true)
                            fallbackCoordinator!!.onPrimarySucceeded()

                            publishCaptureProcessingStatus(
                                captureProcessingTracker.update(
                                    captureId,
                                    CaptureProcessingStage.SAVING
                                )
                            )
                            try {
                                captureSaveExecutor.execute {
                                    val saved = try {
                                        imageProcessor.saveProcessedImage(processedCapture)
                                    } catch (error: Exception) {
                                        Log.e("CameraManager", "Lyra RAW photo save failed", error)
                                        false
                                    }
                                    completion.finish(CaptureOutputCompletion.Output.BITMAP, saved)
                                }
                            } catch (error: RejectedExecutionException) {
                                processedCapture.recycle()
                                completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                                Log.w("CameraManager", "Lyra RAW save rejected during shutdown", error)
                            }
                        } catch (error: Throwable) {
                            val shortReason = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                                .trim()
                                .take(44)
                            lyraFallbackReason.compareAndSet(null, shortReason)
                            Log.w("CameraManager", "Lyra RAW binning failed; falling back to JPEG", error)
                            if (!dngFinished) {
                                completion.finish(CaptureOutputCompletion.Output.RAW, false)
                            }
                            val heldFallback = fallbackCoordinator!!.onPrimaryFailed()
                            if (heldFallback != null) {
                                processBitmap(heldFallback.first, heldFallback.second)
                            }
                        } finally {
                            frameResults.remove(timestamp)
                            closeRawOnce()
                        }
                    }

                    private fun processBitmap(image: ImageProxy, metadata: CaptureMetadata?) {
                        publishCaptureProcessingStatus(
                            captureProcessingTracker.update(
                                captureId,
                                CaptureProcessingStage.PROCESSING
                            )
                        )
                        Log.i(
                            CAPTURE_PERF_TAG,
                            "capture=$captureId stage=image_received " +
                                "latencyMs=${elapsedMillis(captureStartedElapsedNanos)} " +
                                "size=${image.width}x${image.height} " +
                                "rotation=${image.imageInfo.rotationDegrees}"
                        )
                        val captureMetadata = metadata?.copy(
                            capturedAtMillis = captureStartedAt,
                            equivalentFocalLengthMm = focalLength
                        ) ?: CaptureMetadata(
                            capturedAtMillis = captureStartedAt,
                            iso = null,
                            exposureTimeNs = null,
                            aperture = null,
                            physicalFocalLengthMm = null,
                            equivalentFocalLengthMm = focalLength,
                            exposureCompensationEv = exposureCompensationEv,
                            isAutoWhiteBalance = null,
                            isFlashFired = null
                        )
                        val toneMappingParams = if (wdrEnabled) {
                            CameraAlgorithmRegistry.toneParameterEstimator.estimate(
                                metrics = capturedExposureMetrics,
                                appliedWdrBiasEv = capturedWdrBiasEv,
                                iso = captureMetadata.iso,
                                userEv = capturedUserEv
                            )
                        } else {
                            ToneMappingParams.DEFAULT
                        }

                        val effectiveAlgoBinningEnabled =
                            isHighIsoPixelBinningEnabled && !lyraSkippedLowIso.get()
                        val processedCapture = try {
                            imageProcessor.processCapturedImage(
                                captureId,
                                image,
                                points,
                                viewW,
                                viewH,
                                ratio,
                                lut,
                                chromaDenoiseMode,
                                effectiveAlgoBinningEnabled,
                                highIsoPixelBinningMode,
                                highIsoPixelBinningThreshold,
                                isCropModeOff,
                                processingFocalLength,
                                noCropAspectRatio,
                                outputFormat,
                                jpegQuality,
                                captureMetadata,
                                savedImageRotationDegrees,
                                wdrEnabled,
                                toneMappingParams
                            )
                        } catch (error: Exception) {
                            completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                            Log.e("CameraManager", "Photo processing failed", error)
                            return
                        }

                        publishCaptureProcessingStatus(
                            captureProcessingTracker.update(
                                captureId,
                                CaptureProcessingStage.SAVING
                            )
                        )
                        try {
                            captureSaveExecutor.execute {
                                val saved = try {
                                    imageProcessor.saveProcessedImage(processedCapture)
                                } catch (error: Exception) {
                                    Log.e("CameraManager", "Photo save failed", error)
                                    false
                                }
                                completion.finish(CaptureOutputCompletion.Output.BITMAP, saved)
                            }
                        } catch (error: RejectedExecutionException) {
                            processedCapture.recycle()
                            completion.finish(CaptureOutputCompletion.Output.BITMAP, false)
                            Log.w("CameraManager", "Photo save rejected during shutdown", error)
                        }
                    }
                }
            )
            } catch (error: RuntimeException) {
                fallbackCoordinator?.cancel()
                completion.failPending()
                delivery.failPending()
                Log.e("CameraManager", "Could not submit photo capture", error)
            }
        }
    }

    private fun buildCaptureMetadataFromResult(
        result: CaptureResult,
        capturedAtMillis: Long,
        equivalentFocalLengthMm: Int,
        fallbackEv: Float
    ): CaptureMetadata {
        val whiteBalanceMode = result.get(CaptureResult.CONTROL_AWB_MODE)
        val flashState = result.get(CaptureResult.FLASH_STATE)
        val ev = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)?.let { index ->
            camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat()?.let { index * it }
        } ?: fallbackEv
        return CaptureMetadata(
            capturedAtMillis = capturedAtMillis,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
            exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            aperture = result.get(CaptureResult.LENS_APERTURE),
            physicalFocalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
            equivalentFocalLengthMm = equivalentFocalLengthMm,
            exposureCompensationEv = ev,
            isAutoWhiteBalance = whiteBalanceMode?.let { it == CaptureResult.CONTROL_AWB_MODE_AUTO },
            isFlashFired = flashState?.let {
                it == CaptureResult.FLASH_STATE_FIRED || it == CaptureResult.FLASH_STATE_PARTIAL
            }
        )
    }

    private fun publishCaptureProcessingStatus(status: CaptureProcessingStatus) {
        activity.runOnUiThread {
            onCaptureProcessingStatusChanged(status)
        }
    }

    private fun showCaptureResult(message: String) {
        activity.runOnUiThread {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun createImageAnalysis(policy: PreviewAnalysisPolicy): ImageAnalysis {
        val resolutionStrategy = if (policy.useHighestAvailableResolution) {
            ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
        } else {
            ResolutionStrategy(
                Size(policy.analysisWidth, policy.analysisHeight),
                FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
            )
        }

        return ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(targetRotation)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(resolutionStrategy)
                    .build()
            )
            .build()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun updateCameraSettings() {
        applyCaptureRequestOptions()
        applyZoomRatio()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyCaptureRequestOptions() {
        val cam = camera ?: return
        val cameraControl = Camera2CameraControl.from(cam.cameraControl)
        cameraControl.setCaptureRequestOptions(buildCaptureRequestOptions(cam))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildCaptureRequestOptions(cam: Camera): CaptureRequestOptions {
        val optionsBuilder = CaptureRequestOptions.Builder()
        val cameraInfo = Camera2CameraInfo.from(cam.cameraInfo)

        // Scene modes take ownership of vendor 3A and conflict with CONTROL_AF_MODE_OFF
        // (manual focus / AF lock) on many HALs, causing a black preview screen.
        val allowSceneMode = appSettings.isSportsMode &&
            !appSettings.isXpanMode &&
            !appSettings.isAfLocked &&
            XpanMode.effectiveFocusMode(appSettings.isXpanMode, appSettings.focusMode) == FocusMode.AUTO
        if (allowSceneMode) {
            val availableSceneModes = cameraInfo.getCameraCharacteristic(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)

            if (availableSceneModes.contains(CaptureRequest.CONTROL_SCENE_MODE_ACTION)) {
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_ACTION)
            } else if (availableSceneModes.contains(CaptureRequest.CONTROL_SCENE_MODE_SPORTS)) {
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_SPORTS)
            } else {
                Log.w("CameraManager", "Sport/Action scene mode not supported on this device")
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
            }
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
        }

        if (appSettings.isNoiseReductionOff) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }

        if (appSettings.isEdgeModeOff) {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        } else {
            optionsBuilder.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }

        // Leave the vendor's normal camera response intact; WDR is now a local GPU pass.

        optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, appSettings.isAeLocked)
        if (appSettings.isXpanMode) {
            buildXpanAeRegions(cameraInfo)?.let { regions ->
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, regions)
            }
        }

        if (appSettings.isAfLocked) {
            latestAutoFocusDistanceDiopter?.let { diopter ->
                optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                optionsBuilder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopter)
            } ?: Log.w("CameraManager", "AF lock requested but no autofocus distance has been captured yet")
        } else if (XpanMode.effectiveFocusMode(
                appSettings.isXpanMode,
                appSettings.focusMode
            ) == FocusMode.MANUAL
        ) {
            val diopter = sliderValueToDiopter(appSettings.focusVal, cameraInfo)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            optionsBuilder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopter)
        }

        return optionsBuilder.build()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildXpanAeRegions(
        cameraInfo: Camera2CameraInfo
    ): Array<MeteringRectangle>? {
        val maxRegionCount = cameraInfo.getCameraCharacteristic(
            CameraCharacteristics.CONTROL_MAX_REGIONS_AE
        ) ?: 0
        val activeArray = cameraInfo.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE
        ) ?: return null
        val normalizedRegions = XpanMeteringRegionModel.regionsFor(
            appSettings.xpanMeteringMode,
            maxRegionCount
        )
        if (normalizedRegions.isEmpty()) {
            Log.w("CameraManager", "Custom AE metering regions are not supported on this device")
            return null
        }
        val meteringFrame = calculateXpanMeteringFrame(activeArray)

        return normalizedRegions.map { region ->
            MeteringRectangle(
                normalizedRegionToSensorRect(region, meteringFrame),
                region.weight.coerceIn(
                    MeteringRectangle.METERING_WEIGHT_MIN,
                    MeteringRectangle.METERING_WEIGHT_MAX
                )
            )
        }.toTypedArray()
    }

    private fun calculateXpanMeteringFrame(activeArray: Rect): Rect {
        val maxZoom = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
        val zoomRatio = (appSettings.focalLength / 24f).coerceIn(1f, maxZoom)
        val zoomWidth = (activeArray.width() / zoomRatio).roundToInt().coerceAtLeast(1)
        val zoomHeight = (activeArray.height() / zoomRatio).roundToInt().coerceAtLeast(1)
        val zoomLeft = activeArray.left + (activeArray.width() - zoomWidth) / 2
        val zoomTop = activeArray.top + (activeArray.height() - zoomHeight) / 2

        val zoomAspectRatio = zoomWidth.toFloat() / zoomHeight.toFloat()
        val frameAspectRatio = XpanFrameLayoutModel.effectiveFrameAspectRatio(
            appSettings.xpanAspectRatio,
            zoomAspectRatio
        )
        val frameWidth: Int
        val frameHeight: Int
        if (zoomAspectRatio > frameAspectRatio) {
            frameHeight = zoomHeight
            frameWidth = (frameHeight * frameAspectRatio).roundToInt()
        } else {
            frameWidth = zoomWidth
            frameHeight = (frameWidth / frameAspectRatio).roundToInt()
        }
        val frameLeft = zoomLeft + (zoomWidth - frameWidth) / 2
        val frameTop = zoomTop + (zoomHeight - frameHeight) / 2
        return Rect(
            frameLeft,
            frameTop,
            frameLeft + frameWidth,
            frameTop + frameHeight
        )
    }

    private fun normalizedRegionToSensorRect(
        region: NormalizedMeteringRegion,
        activeArray: Rect
    ): Rect {
        val left = (
            activeArray.left + activeArray.width() * region.left.coerceIn(0f, 1f)
            ).roundToInt().coerceIn(activeArray.left, activeArray.right - 1)
        val top = (
            activeArray.top + activeArray.height() * region.top.coerceIn(0f, 1f)
            ).roundToInt().coerceIn(activeArray.top, activeArray.bottom - 1)
        val right = (
            activeArray.left + activeArray.width() * region.right.coerceIn(0f, 1f)
            ).roundToInt().coerceIn(left + 1, activeArray.right)
        val bottom = (
            activeArray.top + activeArray.height() * region.bottom.coerceIn(0f, 1f)
            ).roundToInt().coerceIn(top + 1, activeArray.bottom)
        return Rect(left, top, right, bottom)
    }

    fun setExposureCompensation(evValue: Float) {
        synchronized(exposureLock) {
            val softwareCorrection = if (appSettings.isXpanMode ||
                appSettings.xpanMeteringMode == XpanMeteringMode.HIGHLIGHT_WEIGHTED
            ) {
                xpanSoftwareMeteringCorrectionEv
            } else {
                0f
            }
            val wdrBias = if (appSettings.isWdrMode) {
                if (activeWdrHighlightBiasEv == 0f) {
                    activeWdrHighlightBiasEv = LocalToneMapping.HIGHLIGHT_BIAS_EV
                }
                activeWdrHighlightBiasEv
            } else {
                0f
            }
            applyExposureCompensationEvLocked(evValue + softwareCorrection + wdrBias)
        }
    }

    private fun applyExposureCompensationEvLocked(totalEv: Float) {
        val cam = camera ?: return
        val exposureState = cam.cameraInfo.exposureState
        if (!exposureState.isExposureCompensationSupported) return

        val step = exposureState.exposureCompensationStep
        val range = exposureState.exposureCompensationRange

        val stepVal = step.toFloat()
        if (stepVal == 0f) return

        val index = (totalEv / stepVal).roundToInt()
        val clampedIndex = index.coerceIn(range.lower, range.upper)
        if (lastAppliedExposureCompensationIndex == clampedIndex) return

        lastAppliedExposureCompensationIndex = clampedIndex
        cam.cameraControl.setExposureCompensationIndex(clampedIndex)
    }

    fun setAeLocked(locked: Boolean) {
        appSettings.isAeLocked = locked
        applyCaptureRequestOptions()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setXpanMeteringMode(mode: XpanMeteringMode) {
        appSettings.xpanMeteringMode = mode
        // A new metering pattern needs a fresh AE convergence pass.
        appSettings.isAeLocked = false
        synchronized(exposureLock) {
            xpanSoftwareMeteringCorrectionEv = 0f
            lastSoftwareMeteringUpdateElapsedMs = 0L
            lastLoggedMeteringMode = null
            val wdrBias = if (appSettings.isWdrMode) {
                if (activeWdrHighlightBiasEv == 0f) {
                    activeWdrHighlightBiasEv = LocalToneMapping.HIGHLIGHT_BIAS_EV
                }
                activeWdrHighlightBiasEv
            } else {
                0f
            }
            applyExposureCompensationEvLocked(appSettings.evVal + wdrBias)
        }
        applyCaptureRequestOptions()
    }

    fun setAfLocked(locked: Boolean) {
        val cam = camera
        if (!locked) {
            pendingAfLockAfterFocus = false
            appSettings.isAfLocked = false
            applyFocusMode()
            return
        }

        if (XpanMode.effectiveFocusMode(
                appSettings.isXpanMode,
                appSettings.focusMode
            ) != FocusMode.AUTO
        ) {
            Log.w("CameraManager", "AF lock requires AUTO focus mode")
            appSettings.isAfLocked = false
            return
        }

        if (latestAutoFocusDistanceDiopter != null) {
            pendingAfLockAfterFocus = false
            appSettings.isAfLocked = true
            applyCaptureRequestOptions()
            return
        }

        if (cam == null) {
            Log.w("CameraManager", "AF lock requested before camera is ready")
            appSettings.isAfLocked = false
            return
        }

        pendingAfLockAfterFocus = true
        appSettings.isAfLocked = false
        val future = cam.cameraControl.startFocusAndMetering(
            FocusMeteringAction.Builder(
                createMeteringPoint(cam, viewFinder.width / 2f, viewFinder.height / 2f, TAP_TO_FOCUS_POINT_SIZE),
                FocusMeteringAction.FLAG_AF
            ).setAutoCancelDuration(TAP_TO_FOCUS_DURATION_SECONDS, TimeUnit.SECONDS).build()
        )
        future.addListener(
            {
                try {
                    val success = future.get().isFocusSuccessful
                    Log.d("CameraManager", "Center autofocus for AF lock completed, success=$success")
                    if (!success) {
                        pendingAfLockAfterFocus = false
                        activity.runOnUiThread { onAfLockStateChanged() }
                    }
                } catch (e: Exception) {
                    pendingAfLockAfterFocus = false
                    Log.w("CameraManager", "Center autofocus for AF lock failed", e)
                    activity.runOnUiThread { onAfLockStateChanged() }
                }
            },
            ContextCompat.getMainExecutor(activity)
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyFocusMode() {
        when (XpanMode.effectiveFocusMode(appSettings.isXpanMode, appSettings.focusMode)) {
            FocusMode.AUTO -> enableAutoFocus()
            FocusMode.MANUAL -> applyCaptureRequestOptions()
        }
    }

    fun focusOnPoint(x: Float, y: Float, onResult: ((Boolean) -> Unit)? = null) {
        val cam = camera ?: return
        if (appSettings.focusMode != FocusMode.AUTO) return

        val requestId = ++latestTapToFocusRequestId
        val afPoint = createMeteringPoint(cam, x, y, TAP_TO_FOCUS_POINT_SIZE)
        val aePoint = createMeteringPoint(cam, x, y, TAP_TO_FOCUS_POINT_SIZE * 1.5f)
        val action = FocusMeteringAction.Builder(
            afPoint,
            FocusMeteringAction.FLAG_AF
        )
            .addPoint(aePoint, FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(TAP_TO_FOCUS_DURATION_SECONDS, TimeUnit.SECONDS)
            .build()

        if (!cam.cameraInfo.isFocusMeteringSupported(action)) {
            Log.w("CameraManager", "Tap-to-focus is not supported on this device")
            onResult?.invoke(false)
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val cancelFuture = cam.cameraControl.cancelFocusAndMetering()
        cancelFuture.addListener(
            {
                if (requestId != latestTapToFocusRequestId) {
                    Log.d("CameraManager", "Ignoring outdated tap-to-focus request $requestId")
                    return@addListener
                }
                try {
                    cancelFuture.get()
                } catch (e: Exception) {
                    Log.d("CameraManager", "Previous focus/metering cancel finished with non-fatal exception", e)
                }
                startFocusMeteringAction(cam, action, requestId, onResult)
            },
            executor
        )
    }

    private fun startFocusMeteringAction(
        cam: Camera,
        action: FocusMeteringAction,
        requestId: Long,
        onResult: ((Boolean) -> Unit)?
    ) {
        if (requestId != latestTapToFocusRequestId) {
            Log.d("CameraManager", "Skipping start for outdated tap-to-focus request $requestId")
            return
        }

        val future = cam.cameraControl.startFocusAndMetering(action)
        future.addListener(
            {
                if (requestId != latestTapToFocusRequestId) {
                    Log.d("CameraManager", "Ignoring completion for outdated tap-to-focus request $requestId")
                    return@addListener
                }
                val success = try {
                    future.get().isFocusSuccessful.also {
                        Log.d("CameraManager", "Tap-to-focus completed, success=$it, requestId=$requestId")
                    }
                } catch (e: Exception) {
                    Log.w("CameraManager", "Tap-to-focus failed for requestId=$requestId", e)
                    false
                }
                activity.runOnUiThread {
                    if (requestId == latestTapToFocusRequestId) {
                        onResult?.invoke(success)
                    }
                }
            },
            ContextCompat.getMainExecutor(activity)
        )
    }

    /**
     * Maps view coordinates to sensor metering points even when Preview is unbound
     * (WDR or RAW+JPG live GL preview), accounting for FIT_CENTER letterboxing.
     */
    private fun createMeteringPoint(cam: Camera, viewX: Float, viewY: Float, size: Float): MeteringPoint {
        if (isPreviewUseCaseBound) {
            return viewFinder.meteringPointFactory.createPoint(viewX, viewY, size)
        }
        val display = viewFinder.display ?: return viewFinder.meteringPointFactory.createPoint(viewX, viewY, size)
        val viewW = viewFinder.width.toFloat().coerceAtLeast(1f)
        val viewH = viewFinder.height.toFloat().coerceAtLeast(1f)
        if (appSettings.isXpanMode) {
            return DisplayOrientedMeteringPointFactory(display, cam.cameraInfo, viewW, viewH)
                .createPoint(viewX.coerceIn(0f, viewW), viewY.coerceIn(0f, viewH), size)
        }
        val sourceRatio = latestPreviewSourceAspectRatio.takeIf { it > 0f } ?: (3f / 4f)
        val viewRatio = viewW / viewH
        val displayedW: Float
        val displayedH: Float
        val insetX: Float
        val insetY: Float
        if (viewRatio > sourceRatio) {
            displayedH = viewH
            displayedW = viewH * sourceRatio
            insetX = (viewW - displayedW) / 2f
            insetY = 0f
        } else {
            displayedW = viewW
            displayedH = viewW / sourceRatio
            insetX = 0f
            insetY = (viewH - displayedH) / 2f
        }
        val localX = (viewX - insetX).coerceIn(0f, displayedW)
        val localY = (viewY - insetY).coerceIn(0f, displayedH)
        return DisplayOrientedMeteringPointFactory(display, cam.cameraInfo, displayedW, displayedH)
            .createPoint(localX, localY, size)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun setFocusDistance(sliderValue: Float) {
        if (camera == null) return
        appSettings.focusVal = sliderValue
        // Apply the complete option set directly so AE lock, NR, and edge modes are never transiently wiped.
        applyCaptureRequestOptions()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun sliderValueToDiopter(sliderValue: Float, cameraInfo: Camera2CameraInfo): Float {
        val minDistance = cameraInfo.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val maxDiopter = if (minDistance > 2.0f) minDistance else 10.0f

        return if (sliderValue <= 0.5f) {
            sliderValue * 4.0f
        } else {
            val t = (sliderValue - 0.5f) * 2.0f
            2.0f + t * (maxDiopter - 2.0f)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun enableAutoFocus() {
        val cam = camera ?: return
        val cameraInfo = Camera2CameraInfo.from(cam.cameraInfo)
        val availableModes = cameraInfo.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val hasAutoFocusSupport = availableModes.any {
            it == CaptureRequest.CONTROL_AF_MODE_AUTO ||
                it == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                it == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO ||
                it == CaptureRequest.CONTROL_AF_MODE_MACRO
        }

        Log.d("CameraManager", "Available AF modes=${availableModes.joinToString()}")

        if (!hasAutoFocusSupport) {
            Log.w("CameraManager", "Auto focus not supported on this device, keeping manual focus")
            setFocusDistance(appSettings.focusVal)
            return
        }

        if (!appSettings.isAfLocked) {
            latestAutoFocusDistanceDiopter = null
        }

        // In AUTO mode, do not pin CONTROL_AF_MODE via Camera2 interop.
        // Let CameraX choose the default repeating AF mode, and let tap-to-focus
        // temporarily switch to CONTROL_AF_MODE_AUTO internally when needed.
        applyCaptureRequestOptions()
    }

    private fun createAfStateCaptureCallback(): CameraCaptureSession.CaptureCallback {
        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val whiteBalanceMode = result.get(CaptureResult.CONTROL_AWB_MODE)
                val flashState = result.get(CaptureResult.FLASH_STATE)
                val metadata = CaptureMetadata(
                    capturedAtMillis = System.currentTimeMillis(),
                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                    exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    aperture = result.get(CaptureResult.LENS_APERTURE),
                    physicalFocalLengthMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
                    equivalentFocalLengthMm = appSettings.focalLength,
                    exposureCompensationEv = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)?.let { index ->
                        camera?.cameraInfo?.exposureState?.exposureCompensationStep?.toFloat()?.let { index * it }
                    } ?: appSettings.evVal,
                    isAutoWhiteBalance = whiteBalanceMode?.let {
                        it == CaptureResult.CONTROL_AWB_MODE_AUTO
                    },
                    isFlashFired = flashState?.let {
                        it == CaptureResult.FLASH_STATE_FIRED ||
                        it == CaptureResult.FLASH_STATE_PARTIAL
                    }
                )
                latestCaptureMetadata = metadata
                dispatchCameraTelemetry()
                logAppliedXpanMeteringRequest(request)
                val captureIntent = request.get(CaptureRequest.CONTROL_CAPTURE_INTENT)
                if (captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE ||
                    captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_ZERO_SHUTTER_LAG ||
                    captureIntent == CaptureRequest.CONTROL_CAPTURE_INTENT_MANUAL
                ) {
                    latestStillCaptureMetadata = metadata
                    result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ts ->
                        synchronized(stillMetadataByTimestamp) {
                            stillMetadataByTimestamp[ts] = metadata
                        }
                        if (rawCharacteristics != null) {
                            frameResults.put(ts, result)
                        }
                    }
                }

                val lensDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                if (lensDistance != null && lensDistance > 0f) {
                    latestAutoFocusDistanceDiopter = lensDistance
                }

                if (!pendingAfLockAfterFocus || appSettings.isAfLocked) return

                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                ) {
                    val lockedDistance = latestAutoFocusDistanceDiopter
                    if (lockedDistance != null && lockedDistance > 0f) {
                        pendingAfLockAfterFocus = false
                        appSettings.isAfLocked = true
                        activity.runOnUiThread {
                            applyCaptureRequestOptions()
                            onAfLockStateChanged()
                        }
                    }
                }
            }
        }
    }

    fun setEquivalentFocalLength(focalLength: Int) {
        appSettings.focalLength = focalLength.coerceIn(24, 50)
        applyZoomRatio()
        if (appSettings.isXpanMode) {
            applyCaptureRequestOptions()
        }
    }

    private fun applyZoomRatio() {
        val cam = camera ?: return
        val desiredZoom = if (appSettings.isXpanMode) {
            appSettings.focalLength / 24f
        } else {
            1f
        }
        val maxZoom = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        cam.cameraControl.setZoomRatio(desiredZoom.coerceIn(1f, maxZoom))
    }

    private fun analyzeSceneExposure(image: ImageProxy, isXpan: Boolean): SceneExposureMetrics {
        val plane = image.planes.firstOrNull() ?: return SceneExposureMetrics.empty()
        val buffer = plane.buffer.duplicate()
        val frame = if (isXpan) {
            XpanSoftwareMeteringModel.frameFor(
                image.width,
                image.height,
                appSettings.xpanAspectRatio
            )
        } else {
            XpanMeteringFrame(0, 0, image.width, image.height)
        }
        return SceneExposureAnalyzer.analyzeLumaPlane(
            buffer = buffer,
            bufferLimit = buffer.limit(),
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            imageWidth = image.width,
            imageHeight = image.height,
            frame = frame,
            mode = appSettings.xpanMeteringMode,
            weightProvider = CameraAlgorithmRegistry.meteringWeightProvider,
            previousMetrics = latestExposureMetrics,
            sampleStep = 4
        )
    }

    private fun updateSoftwareExposure(metrics: SceneExposureMetrics) {
        if (appSettings.isAeLocked) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSoftwareMeteringUpdateElapsedMs < SOFTWARE_METERING_INTERVAL_MS) return
        lastSoftwareMeteringUpdateElapsedMs = now

        val meta = latestCaptureMetadata
        synchronized(exposureLock) {
            val context = ExposureContext(
                mode = appSettings.xpanMeteringMode,
                userEv = appSettings.evVal,
                wdrEnabled = appSettings.isWdrMode,
                isXpanMode = appSettings.isXpanMode,
                adaptiveHighlightProtection = appSettings.isAdaptiveWdrMeteringEnabled,
                previousCorrectionEv = xpanSoftwareMeteringCorrectionEv,
                previousWdrBiasEv = activeWdrHighlightBiasEv,
                iso = meta?.iso,
                exposureTimeNs = meta?.exposureTimeNs
            )
            val decision = CameraAlgorithmRegistry.exposurePolicy.evaluate(metrics, context)
            xpanSoftwareMeteringCorrectionEv = decision.softwareCorrectionEv
            activeWdrHighlightBiasEv = decision.wdrHighlightBiasEv
            if (decision.shouldApply) {
                applyExposureCompensationEvLocked(decision.totalExposureEv(appSettings.evVal))
            }
        }
    }

    private fun currentToneMappingParams(): ToneMappingParams {
        if (!appSettings.isWdrMode) return ToneMappingParams.DEFAULT
        return CameraAlgorithmRegistry.toneParameterEstimator.estimate(
            metrics = latestExposureMetrics,
            appliedWdrBiasEv = activeWdrHighlightBiasEv,
            iso = latestCaptureMetadata?.iso,
            userEv = appSettings.evVal
        )
    }

    private fun logAppliedXpanMeteringRequest(request: CaptureRequest) {
        if (!appSettings.isXpanMode ||
            lastLoggedMeteringMode == appSettings.xpanMeteringMode
        ) {
            return
        }
        lastLoggedMeteringMode = appSettings.xpanMeteringMode
        val regions = request.get(CaptureRequest.CONTROL_AE_REGIONS)
        val sceneMode = request.get(CaptureRequest.CONTROL_SCENE_MODE)
        Log.i(
            "CameraManager",
            "XPAN metering=${appSettings.xpanMeteringMode.storageValue}, " +
                "submittedRegions=${regions?.contentToString() ?: "none"}, " +
                "sceneMode=$sceneMode"
        )
    }

    private fun dispatchCameraTelemetry() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTelemetryDispatchElapsedMs < TELEMETRY_INTERVAL_MS) return
        lastTelemetryDispatchElapsedMs = now
        val metadata = latestCaptureMetadata
        val metrics = latestExposureMetrics
        val telemetry = XpanTelemetry(
            histogram = latestHistogram,
            iso = metadata?.iso,
            exposureTimeNs = metadata?.exposureTimeNs,
            highlightClipFraction = metrics?.highlightClipFraction ?: 0f,
            shadowCrushFraction = metrics?.shadowCrushFraction ?: 0f,
            dynamicRangeStops = metrics?.dynamicRangeStops ?: 0f,
            appliedEvBias = metadata?.exposureCompensationEv ?: appSettings.evVal,
            wdrHighlightBiasEv = if (appSettings.isWdrMode) activeWdrHighlightBiasEv else 0f
        )
        activity.runOnUiThread {
            onCameraTelemetryUpdated(telemetry)
        }
    }

    fun shutdown() {
        rawAnalysisPreview?.releaseGl()
        rectifiedGlPreview?.releaseGl()
        shutdownExecutor(cameraExecutor)
        shutdownExecutor(captureCallbackExecutor)
        shutdownExecutor(rawSaveExecutor)
        // Keep the save executor alive until all GPU work has had a chance to enqueue
        // its completed bitmap.
        shutdownExecutor(captureProcessingExecutor)
        shutdownExecutor(captureSaveExecutor)
        imageProcessor.shutdown()
        GlRectificationUtils.release()
    }

    private fun shutdownExecutor(executor: ExecutorService) {
        executor.shutdown()
        try {
            if (!executor.awaitTermination(EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow()
            }
        } catch (e: InterruptedException) {
            executor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    private fun elapsedMillis(startNanos: Long): String {
        return String.format(
            java.util.Locale.US,
            "%.2f",
            (SystemClock.elapsedRealtimeNanos() - startNanos) / 1_000_000.0
        )
    }

    companion object {
        private const val CAPTURE_PERF_TAG = "C1CapturePerf"
        private const val MAX_CAPTURES_IN_FLIGHT = 2
        private const val EXECUTOR_SHUTDOWN_TIMEOUT_SECONDS = 5L
        private const val TELEMETRY_INTERVAL_MS = 120L
        private const val SOFTWARE_METERING_INTERVAL_MS = 240L
    }
}

private data class CameraSessionConfig(
    val isXpanMode: Boolean,
    val needsRaw: Boolean,
    val previewDisplayMode: PreviewDisplayMode,
    val isWdrMode: Boolean,
    val needsNormalAnalysis: Boolean
)
