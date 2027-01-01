package com.zhuo.c1cam.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureFallbackCoordinatorTest {

    private class FakePayload {
        var closeCount = 0
        fun close() {
            closeCount += 1
        }
    }

    @Test
    fun jpegArrivesFirstThenRawSucceedsClosesBufferedJpegExactlyOnce() {
        val jpeg = FakePayload()
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        assertFalse(coordinator.onFallbackArrived(jpeg))
        assertEquals(0, jpeg.closeCount)

        coordinator.onPrimarySucceeded()
        assertEquals(1, jpeg.closeCount)
        assertFalse(coordinator.isAwaitingFallback())
    }

    @Test
    fun rawSucceedsFirstThenJpegArrivesClosesJpegImmediately() {
        val jpeg = FakePayload()
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        coordinator.onPrimarySucceeded()
        assertFalse(coordinator.onFallbackArrived(jpeg))
        assertEquals(1, jpeg.closeCount)
    }

    @Test
    fun jpegArrivesFirstThenRawFailsReturnsBufferedJpegToCallerWithoutClosing() {
        val jpeg = FakePayload()
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        assertFalse(coordinator.onFallbackArrived(jpeg))
        val handed = coordinator.onPrimaryFailed()
        assertSame(jpeg, handed)
        assertEquals(0, jpeg.closeCount)
        assertFalse(coordinator.isAwaitingFallback())
        // Subsequent cancel must not close caller-owned payload
        coordinator.cancel()
        assertEquals(0, jpeg.closeCount)
    }

    @Test
    fun rawFailsFirstThenJpegArrivesRunsFallbackImmediately() {
        val jpeg = FakePayload()
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        assertNull(coordinator.onPrimaryFailed())
        assertTrue(coordinator.isAwaitingFallback())

        assertTrue(coordinator.onFallbackArrived(jpeg))
        assertEquals(0, jpeg.closeCount)
        assertFalse(coordinator.isAwaitingFallback())
    }

    @Test
    fun rawFailsAndJpegNeverArrivesCancelClearsAwaitingFlag() {
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        assertNull(coordinator.onPrimaryFailed())
        assertTrue(coordinator.isAwaitingFallback())

        coordinator.cancel()
        assertFalse(coordinator.isAwaitingFallback())
    }

    @Test
    fun cancelClosesHeldJpegAndRejectsLateJpeg() {
        val held = FakePayload()
        val late = FakePayload()
        val coordinator = CaptureFallbackCoordinator<FakePayload> { it.close() }

        assertFalse(coordinator.onFallbackArrived(held))
        coordinator.cancel()
        assertEquals(1, held.closeCount)

        assertFalse(coordinator.onFallbackArrived(late))
        assertEquals(1, late.closeCount)
    }
}
