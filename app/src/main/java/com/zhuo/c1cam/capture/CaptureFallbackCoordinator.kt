package com.zhuo.c1cam.capture

/**
 * Coordinates the primary RAW-binning path and the hardware JPEG fallback payload for a single
 * `OUTPUT_FORMAT_RAW_JPEG` capture when Lyra RAW Binning is enabled.
 *
 * Guarantees for every ordering of RAW success/failure and JPEG arrival:
 * - At most one path produces the final bitmap output.
 * - Any held fallback payload is closed exactly once if discarded or cancelled.
 */
internal class CaptureFallbackCoordinator<T>(
    private val closeFallback: (T) -> Unit
) {
    private enum class PrimaryState { PENDING, SUCCEEDED, FAILED }

    private var primaryState: PrimaryState = PrimaryState.PENDING
    private var pendingFallback: T? = null
    private var fallbackConsumed = false
    private var cancelled = false

    /**
     * Called when the hardware JPEG fallback buffer arrives from CameraX.
     * Returns `true` if the caller should immediately process this payload as fallback
     * (because the RAW path already failed). Returns `false` if this coordinator took
     * ownership of it (or closed it because RAW already succeeded / was cancelled).
     */
    @Synchronized
    fun onFallbackArrived(payload: T): Boolean {
        if (cancelled || primaryState == PrimaryState.SUCCEEDED || fallbackConsumed) {
            closeFallback(payload)
            return false
        }
        if (primaryState == PrimaryState.FAILED) {
            fallbackConsumed = true
            return true
        }
        pendingFallback?.let { closeFallback(it) }
        pendingFallback = payload
        return false
    }

    /** Called once the primary Lyra RAW path succeeds; closes any buffered fallback payload. */
    @Synchronized
    fun onPrimarySucceeded() {
        primaryState = PrimaryState.SUCCEEDED
        val held = pendingFallback
        pendingFallback = null
        if (held != null) {
            closeFallback(held)
        }
    }

    /**
     * Called if the primary Lyra RAW path fails (or RAW never arrives).
     * Returns the buffered fallback payload if it already arrived so the caller can process it,
     * or `null` if the fallback payload has not arrived yet (it will run when it arrives)
     * or if the capture was cancelled.
     */
    @Synchronized
    fun onPrimaryFailed(): T? {
        if (cancelled || primaryState != PrimaryState.PENDING) return null
        primaryState = PrimaryState.FAILED
        val held = pendingFallback
        pendingFallback = null
        if (held != null) {
            fallbackConsumed = true
        }
        return held
    }

    /** True when the primary path has failed and is still waiting for the fallback payload. */
    @Synchronized
    fun isAwaitingFallback(): Boolean =
        !cancelled && primaryState == PrimaryState.FAILED && !fallbackConsumed

    /** Releases any held fallback payload without invoking fallback processing. */
    @Synchronized
    fun cancel() {
        cancelled = true
        val held = pendingFallback
        pendingFallback = null
        if (held != null) {
            closeFallback(held)
        }
    }
}
