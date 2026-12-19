package org.evensteven.phone.remote

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.remotecontrol.RemoteControlIndicatorEvent
import org.evensteven.remotecontrol.RemoteControlIndicatorReducer
import org.evensteven.remotecontrol.RemoteControlSessionIndicatorState
import org.evensteven.remotecontrol.RemoteControlTransport

/** Injectable one-shot timer so idle-timeout logic is JVM-unit-testable. */
fun interface IdleScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): Cancel

    fun interface Cancel {
        fun cancel()
    }
}

/** Default scheduler backed by the main-thread Handler. */
class HandlerIdleScheduler : IdleScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun schedule(delayMs: Long, action: () -> Unit): IdleScheduler.Cancel {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        return IdleScheduler.Cancel { handler.removeCallbacks(runnable) }
    }
}

/**
 * #489 W4 session lifecycle owner.
 *
 * Wraps the pure-JVM [RemoteControlIndicatorReducer] with side effects the
 * reducer deliberately lacks: an idle timer and a stop callback for the
 * transport layer (W1 loopback / W5 tailnet listener closes when the
 * session ends).
 *
 * Lifecycle mapping (MVP):
 * - First authenticated request on a transport: transport calls
 *   [onSessionOpened], which enables the feature (reducer `Enabled`) and
 *   opens the session. The REMOTE CONTROL banner shows while
 *   `indicatorRequired && activeSessionCount > 0`.
 * - Every accepted request: [onRequestObserved] refreshes the idle timer.
 * - Idle timeout (default [DEFAULT_IDLE_TIMEOUT_MS] = 5 min), banner tap,
 *   settings kill switch, or service stop: [stopAll] disables the feature
 *   and fires [onStopRequested] exactly once per active period so W1 can
 *   close its listener. Idempotent when already stopped.
 */
class RemoteControlSessionManager(
    private val scheduler: IdleScheduler = HandlerIdleScheduler(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    private val _state = MutableStateFlow(RemoteControlSessionIndicatorState.INITIAL)

    /** Observable indicator state; UI and `seen` export read this. */
    val state: StateFlow<RemoteControlSessionIndicatorState> = _state.asStateFlow()

    /** Set by the transport owner (W1/W5). Invoked once per stop transition. */
    @Volatile
    var onStopRequested: (() -> Unit)? = null

    private var idleCancel: IdleScheduler.Cancel? = null

    val isBannerVisible: Boolean
        get() = _state.value.indicatorRequired && _state.value.activeSessionCount > 0

    @Synchronized
    fun enable() {
        reduce(RemoteControlIndicatorEvent.Enabled)
    }

    @Synchronized
    fun onSessionOpened(transport: RemoteControlTransport) {
        if (!_state.value.isEnabled) {
            reduce(RemoteControlIndicatorEvent.Enabled)
        }
        reduce(RemoteControlIndicatorEvent.SessionOpened(transport))
        reduce(RemoteControlIndicatorEvent.RequestObserved(clockMs()))
        scheduleIdleTimer()
    }

    @Synchronized
    fun onSessionClosed(transport: RemoteControlTransport) {
        reduce(RemoteControlIndicatorEvent.SessionClosed(transport))
        if (_state.value.activeSessionCount == 0) {
            cancelIdleTimer()
        }
    }

    @Synchronized
    fun onRequestObserved() {
        if (!_state.value.isEnabled) return
        reduce(RemoteControlIndicatorEvent.RequestObserved(clockMs()))
        scheduleIdleTimer()
    }

    /**
     * Idle expiry (claude-s20 overnight ruling): ends the SESSION (banner
     * hides, seen stamps remoteControlActive=false) but keeps the
     * listener up while the enabled marker exists — hooks.isEnabled
     * reopens on the next signed request, so no cold restart is needed
     * after 5 idle minutes. Deliberately does NOT fire onStopRequested.
     */
    @Synchronized
    fun expireSession() {
        cancelIdleTimer()
        reduce(RemoteControlIndicatorEvent.Disabled)
    }

    /** Banner tap / settings kill switch: end session AND close listener. */
    @Synchronized
    fun stopAll() {
        val wasActive = _state.value.isEnabled || _state.value.activeSessionCount > 0
        cancelIdleTimer()
        reduce(RemoteControlIndicatorEvent.Disabled)
        if (wasActive) {
            onStopRequested?.invoke()
        }
    }

    private fun reduce(event: RemoteControlIndicatorEvent) {
        _state.value = RemoteControlIndicatorReducer.reduce(_state.value, event)
    }

    private fun scheduleIdleTimer() {
        cancelIdleTimer()
        idleCancel = scheduler.schedule(idleTimeoutMs) {
            expireSession()
        }
    }

    private fun cancelIdleTimer() {
        idleCancel?.cancel()
        idleCancel = null
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60 * 1_000L
    }
}
