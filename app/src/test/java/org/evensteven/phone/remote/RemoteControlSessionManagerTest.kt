package org.evensteven.phone.remote

import org.evensteven.remotecontrol.RemoteControlTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlSessionManagerTest {

    private class FakeScheduler : IdleScheduler {
        var pendingAction: (() -> Unit)? = null
        var pendingDelayMs: Long = -1
        var scheduleCount = 0

        override fun schedule(delayMs: Long, action: () -> Unit): IdleScheduler.Cancel {
            scheduleCount++
            pendingDelayMs = delayMs
            pendingAction = action
            return IdleScheduler.Cancel { pendingAction = null }
        }

        fun fire() {
            pendingAction?.invoke()
        }
    }

    @Test
    fun bannerHiddenBeforeAnySessionAndShownAfterOpen() {
        val scheduler = FakeScheduler()
        val manager = RemoteControlSessionManager(scheduler, clockMs = { 1_000L })

        assertFalse(manager.isBannerVisible)
        assertFalse(manager.state.value.indicatorRequired)

        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)

        assertTrue(manager.state.value.indicatorRequired)
        assertEquals(1, manager.state.value.activeSessionCount)
        assertTrue(manager.isBannerVisible)
        assertEquals(RemoteControlSessionManager.DEFAULT_IDLE_TIMEOUT_MS, scheduler.pendingDelayMs)
    }

    @Test
    fun tapToEndStopsSessionAndFiresStopCallbackOnce() {
        val scheduler = FakeScheduler()
        val manager = RemoteControlSessionManager(scheduler, clockMs = { 1_000L })
        var stopCalls = 0
        manager.onStopRequested = { stopCalls++ }

        manager.onSessionOpened(RemoteControlTransport.TSNET)
        manager.stopAll()
        manager.stopAll() // idempotent: no second callback

        assertEquals(1, stopCalls)
        assertFalse(manager.isBannerVisible)
        assertFalse(manager.state.value.isEnabled)
        assertEquals(0, manager.state.value.activeSessionCount)
    }

    @Test
    fun idleTimeoutExpiresSessionKeepsListener() {
        val scheduler = FakeScheduler()
        val manager = RemoteControlSessionManager(scheduler, clockMs = { 1_000L })
        var stopCalls = 0
        manager.onStopRequested = { stopCalls++ }

        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        assertTrue(manager.isBannerVisible)

        scheduler.fire() // simulate 5 min idle

        // Session ended (banner hides) but listener NOT stopped: the next
        // signed request reopens without a cold restart (overnight ruling).
        assertFalse(manager.isBannerVisible)
        assertEquals(0, stopCalls)

        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        assertTrue(manager.isBannerVisible)
        assertEquals(0, stopCalls)

        // Banner tap / kill still stops the listener exactly once.
        manager.stopAll()
        assertEquals(1, stopCalls)
    }

    @Test
    fun requestObservedReschedulesIdleTimer() {
        val scheduler = FakeScheduler()
        var now = 1_000L
        val manager = RemoteControlSessionManager(
            scheduler,
            clockMs = { now },
            idleTimeoutMs = 5_000L
        )
        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        val afterOpen = scheduler.scheduleCount

        now = 4_000L
        manager.onRequestObserved()

        assertEquals(afterOpen + 1, scheduler.scheduleCount)
        assertEquals(4_000L, manager.state.value.lastRequestMs)
    }

    @Test
    fun interleavedTransportsKeepBannerUntilLastSessionCloses() {
        val scheduler = FakeScheduler()
        val manager = RemoteControlSessionManager(scheduler, clockMs = { 1_000L })

        manager.onSessionOpened(RemoteControlTransport.ADB_LOOPBACK)
        manager.onSessionOpened(RemoteControlTransport.TSNET)
        manager.onSessionClosed(RemoteControlTransport.ADB_LOOPBACK)

        assertTrue(manager.isBannerVisible)
        assertEquals(1, manager.state.value.activeSessionCount)

        manager.onSessionClosed(RemoteControlTransport.TSNET)
        assertFalse(manager.isBannerVisible)
        // Feature stays enabled (indicatorRequired invariant) with no session.
        assertTrue(manager.state.value.indicatorRequired)
    }
}
