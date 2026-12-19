package org.evensteven.phone.remote

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import org.evensteven.phone.EvenStevenApp
import org.evensteven.remotecontrol.RemoteControlActionPlanner
import org.evensteven.remotecontrol.RemoteControlActionPlan
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.evensteven.remotecontrol.RemoteControlAuditOutcome
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.SeenScreenSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The currently-foreground Compose host registered for remote-control
 * capture/dispatch (#489 W2/W3). Activities register one host for their
 * composition lifetime; the newest registration wins, and closing an
 * older registration never unregisters a newer host.
 */
class RemoteControlHost(
    val activityName: String,
    val activeTab: () -> String?,
    val openDialogs: () -> List<String>,
    val semanticsRoot: () -> SemanticsNode?,
    val keyView: () -> View?,
    /** Dialogs, sheets and popups of this activity, topmost first. Each is its own window. */
    val overlayWindows: () -> List<RemoteControlWindow> = { emptyList() },
    /** False while the activity is stopped behind another one. */
    val isVisible: () -> Boolean = { true },
)

/** One extra window with its own Compose root; [ref] prefixes the path refs of untagged nodes. */
class RemoteControlWindow(
    val ref: String,
    val root: SemanticsNode,
    val keyView: View,
)

/** Outcome of [RemoteControlRegistry.execute] (main-thread entry points). */
sealed class RemoteControlExecution {
    data class SeenCaptured(val snapshot: SeenScreenSnapshot) : RemoteControlExecution()
    data class TapPerformed(val nodeId: String) : RemoteControlExecution()
    data class TextPerformed(val nodeId: String) : RemoteControlExecution()
    data class KeyPerformed(val key: String) : RemoteControlExecution()
    data class DtmfPerformed(val nodeId: String, val digit: Char) : RemoteControlExecution()

    /** Plan or executor refused; [reason] is stable wire vocabulary. */
    data class Rejected(val reason: String) : RemoteControlExecution() {
        fun auditOutcome(): RemoteControlAuditOutcome =
            if (reason == RemoteControlActionPlan.Reason.EMERGENCY_NUMBER.name) {
                RemoteControlAuditOutcome.REJECTED_EMERGENCY
            } else {
                RemoteControlAuditOutcome.REJECTED_MALFORMED
            }
    }

    /** No host registered, semantics root unavailable, or main-thread hop timed out. */
    data object Unavailable : RemoteControlExecution()
}

/**
 * Process-wide registry decoupling the transport (W1/W5, any thread)
 * from the foreground Compose host (#489 MVP): `seen` capture and
 * `act` dispatch are offered here as typed entries the loopback/tsnet
 * servers call, with main-thread hops built in.
 *
 * Threading contract: [captureSeen] / [execute] run on the main thread
 * (semantics tree reads + KeyEvent dispatch). Transport threads must
 * use [captureSeenOnMain] / [executeOnMain], which hop to the main
 * looper and wait up to a timeout; a timeout is reported as
 * [RemoteControlExecution.Unavailable] / null, never a partial action.
 *
 * [sessionActive] is owned by the transport/indicator lanes (W1/W4):
 * they set it while a signed session is being served; `seen` snapshots
 * stamp it into `remoteControlActive`.
 */
object RemoteControlRegistry {

    @Volatile
    var sessionActive: Boolean = false

    // Registration stack: activities register a base host, screens with
    // richer dialog state register on top; closing the top registration
    // re-exposes the host below instead of dropping to none.
    private val hostStack = ArrayDeque<RemoteControlHost>()

    fun interface Registration {
        fun close()
    }

    fun register(candidate: RemoteControlHost): Registration {
        synchronized(hostStack) { hostStack.addLast(candidate) }
        return Registration {
            synchronized(hostStack) { hostStack.remove(candidate) }
        }
    }

    fun currentHost(): RemoteControlHost? =
        synchronized(hostStack) { hostStack.toList() }.let { hosts ->
            hosts.lastOrNull { it.isVisible() } ?: hosts.lastOrNull()
        }

    /** Every registered host whose window is currently visible, topmost last.
     * Used for dialog aggregation (base hosts under a screen host). */
    private fun visibleHosts(): List<RemoteControlHost> =
        synchronized(hostStack) {
            val hosts = hostStack.toList()
            hosts.filter { it.isVisible() }.ifEmpty { listOfNotNull(hosts.lastOrNull()) }
        }

    // ---- main-thread entry points ----

    fun captureSeen(): SeenScreenSnapshot? {
        val current = currentHost() ?: return null
        val hostRoot = current.semanticsRoot()?.toSeenNode() ?: return null
        // Overlays come first so that tag lookup meets the topmost window first,
        // the same order as the dispatch below.
        val overlays = current.overlayWindows().map { it.root.toSeenNode(it.ref) }
        val root = hostRoot.copy(children = overlays + hostRoot.children)
        val app = try {
            EvenStevenApp.instance
        } catch (e: UninitializedPropertyAccessException) {
            return null
        }
        val settings = app.settingsRepository.current
        return SeenScreenSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            activityName = current.activityName,
            activeTab = runCatching { current.activeTab() }.getOrNull(),
            // Aggregate across visible hosts: a base host under a screen
            // host (e.g. InCallActivity consent under PixelInCallScreen)
            // must still report its dialogs (#505 defect 2).
            openDialogs = visibleHosts().flatMap { h ->
                runCatching { h.openDialogs() }.getOrDefault(emptyList())
            }.distinct(),
            remoteControlActive = sessionActive,
            callState = SeenStateMapper.callState(app.callCoordinator.callState.value),
            accounts = SeenStateMapper.accounts(
                accounts = app.sipAccountRepository.accounts.value,
                statuses = app.callCoordinator.accountStatuses.value,
            ),
            root = root,
            lines = SeenStateMapper.lines(
                snapshot = app.callCoordinator.availableLines.value,
                selectedLineId = settings.selectedLineId,
            ),
            selectedLineId = SeenStateMapper.selectedLineKey(settings.selectedLineId),
            pathProfile = SeenStateMapper.pathProfile(
                settings = settings,
                embeddedTailscaleState =
                    app.embeddedTailscaleManager.status.value.state.name,
            ),
            sipEngineChoice = settings.sipEngineChoiceRaw,
        )
    }

    fun execute(request: RemoteControlActionRequest): RemoteControlExecution {
        if (request.kind == RemoteControlActionKind.SEEN) {
            val snapshot = captureSeen() ?: return RemoteControlExecution.Unavailable
            return RemoteControlExecution.SeenCaptured(snapshot)
        }
        val current = currentHost() ?: return RemoteControlExecution.Unavailable
        val snapshot = captureSeen() ?: return RemoteControlExecution.Unavailable
        val hostRoot = current.semanticsRoot() ?: return RemoteControlExecution.Unavailable
        val overlays = current.overlayWindows()
        val roots = overlays.map { it.root to it.ref } + (hostRoot to "")
        // SAFETY GATE layer 2 activation (#489 P5, arch-core PR #539):
        // mark the whole dispatch remote-originated so placeCall refuses
        // emergency dials reached through stored-number row taps (the
        // planner cannot see the row's number). Touch dispatch never
        // enters here, so manual emergency dialing is unchanged.
        // RemoteControlDispatchContext.kt is vendored verbatim from
        // #539 (same path/content — dedupe at merge).
        return RemoteControlDispatchContext.withRemoteDispatch {
            dispatchPlanned(current, snapshot, roots, overlays, request)
        }
    }

    private fun dispatchPlanned(
        current: RemoteControlHost,
        snapshot: SeenScreenSnapshot,
        roots: List<Pair<SemanticsNode, String>>,
        overlays: List<RemoteControlWindow>,
        request: RemoteControlActionRequest,
    ): RemoteControlExecution {
        return when (val plan = RemoteControlActionPlanner.plan(snapshot, request)) {
            is RemoteControlActionPlan.Seen ->
                RemoteControlExecution.SeenCaptured(snapshot)
            is RemoteControlActionPlan.Rejected ->
                RemoteControlExecution.Rejected(plan.reason.name)
            is RemoteControlActionPlan.Tap ->
                when (dispatchTap(roots, plan.nodeId)) {
                    RemoteControlSemanticsExecutor.TapOutcome.PERFORMED ->
                        RemoteControlExecution.TapPerformed(plan.nodeId)
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_CLICKABLE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                }
            is RemoteControlActionPlan.SetText ->
                when (
                    dispatchSetText(
                        roots,
                        plan.nodeId,
                        plan.text,
                    )
                ) {
                    RemoteControlSemanticsExecutor.TextOutcome.PERFORMED ->
                        RemoteControlExecution.TextPerformed(plan.nodeId)
                    RemoteControlSemanticsExecutor.TextOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TextOutcome.NOT_EDITABLE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE.name,
                        )
                    RemoteControlSemanticsExecutor.TextOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE.name,
                        )
                }
            is RemoteControlActionPlan.KeyPress -> {
                // Where a hardware key would go: the focused window, else the topmost.
                val keyViews = overlays.map { it.keyView } + listOfNotNull(current.keyView())
                val view = keyViews.firstOrNull { it.hasWindowFocus() }
                    ?: keyViews.firstOrNull()
                    ?: return RemoteControlExecution.Unavailable
                if (RemoteControlSemanticsExecutor.dispatchKey(view, plan.key)) {
                    RemoteControlExecution.KeyPerformed(plan.key)
                } else {
                    // Nothing on screen took the key; do not report success.
                    RemoteControlExecution.Rejected(
                        RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                    )
                }
            }
            is RemoteControlActionPlan.Dtmf ->
                when (dispatchTap(roots, plan.nodeId)) {
                    RemoteControlSemanticsExecutor.TapOutcome.PERFORMED ->
                        RemoteControlExecution.DtmfPerformed(plan.nodeId, plan.digit)
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_FOUND.name,
                        )
                    RemoteControlSemanticsExecutor.TapOutcome.NOT_CLICKABLE,
                    RemoteControlSemanticsExecutor.TapOutcome.ACTION_RETURNED_FALSE ->
                        RemoteControlExecution.Rejected(
                            RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE.name,
                        )
                }
        }
    }

    private fun dispatchTap(
        roots: List<Pair<SemanticsNode, String>>,
        ref: String,
    ): RemoteControlSemanticsExecutor.TapOutcome = roots
        .firstNotNullOfOrNull { (root, prefix) ->
            RemoteControlSemanticsExecutor.dispatchTap(root, ref, prefix)
                .takeIf { it != RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND }
        } ?: RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND

    private fun dispatchSetText(
        roots: List<Pair<SemanticsNode, String>>,
        ref: String,
        text: String,
    ): RemoteControlSemanticsExecutor.TextOutcome = roots
        .firstNotNullOfOrNull { (root, prefix) ->
            RemoteControlSemanticsExecutor.dispatchSetText(root, ref, text, prefix)
                .takeIf { it != RemoteControlSemanticsExecutor.TextOutcome.NOT_FOUND }
        } ?: RemoteControlSemanticsExecutor.TextOutcome.NOT_FOUND

    // ---- any-thread entry points (main-looper hop) ----

    fun captureSeenOnMain(timeoutMs: Long = 2_000L): SeenScreenSnapshot? {
        if (Looper.myLooper() == Looper.getMainLooper()) return captureSeen()
        return hopToMain(timeoutMs) { captureSeen() }
    }

    fun executeOnMain(
        request: RemoteControlActionRequest,
        timeoutMs: Long = 2_000L,
    ): RemoteControlExecution {
        if (Looper.myLooper() == Looper.getMainLooper()) return execute(request)
        return hopToMain(timeoutMs) { execute(request) }
            ?: RemoteControlExecution.Unavailable
    }

    private fun <T> hopToMain(timeoutMs: Long, block: () -> T): T? {
        val result = AtomicReference<T?>()
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                result.set(block())
            } catch (e: Exception) {
                result.set(null)
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result.get()
    }
}

/**
 * Registers the enclosing activity's Compose host for remote-control
 * capture/dispatch for the composition lifetime (#489 W2/W3). The
 * semantics root is read lazily at capture time from the live
 * the AndroidComposeView (unmerged tree, matching the seen adapter);
 * [activeTab]/[openDialogs] lambdas are re-read through
 * [rememberUpdatedState] so activity state changes are seen without
 * re-registering.
 *
 * The semantics owner is reached reflectively: `AndroidComposeView`
 * is `@InternalComposeUiApi` in Compose 1.7 (verified by javap — the
 * getter is public bytecode but the Kotlin class is internal), and
 * there is no public `LocalSemanticsOwner` in 1.7. The reflective
 * `getSemanticsOwner` call falls back to null (capture unavailable)
 * on any mismatch instead of failing composition.
 */
@Composable
fun RegisterRemoteControlHost(
    activityName: String,
    activeTab: () -> String?,
    openDialogs: () -> List<String>,
) {
    val view = LocalView.current
    val tabState = rememberUpdatedState(activeTab)
    val dialogsState = rememberUpdatedState(openDialogs)
    DisposableEffect(view) {
        val host = RemoteControlHost(
            activityName = activityName,
            activeTab = { tabState.value() },
            openDialogs = { dialogsState.value() },
            semanticsRoot = { semanticsRootOf(view) },
            keyView = { view },
            overlayWindows = { overlayWindowsOf(view) },
            isVisible = { view.windowVisibility == View.VISIBLE },
        )
        val registration = RemoteControlRegistry.register(host)
        onDispose { registration.close() }
    }
}


private fun semanticsRootOf(view: View): SemanticsNode? {
    val owner = runCatching {
        val method = view.javaClass.methods.firstOrNull { it.name == "getSemanticsOwner" }
            ?: return null
        method.invoke(view) as? SemanticsOwner
    }.getOrNull() ?: return null
    return owner.unmergedRootSemanticsNode
}

/**
 * Modal sheets, dialogs, menus and popups do not live in the activity's Compose
 * view; Android gives each its own window. Returns the visible ones that belong to
 * the same activity as [hostView], topmost first. Android 10+ (WindowInspector);
 * older versions see the activity window only.
 */
private fun overlayWindowsOf(hostView: View): List<RemoteControlWindow> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
    val activity = hostView.context.findActivity() ?: return emptyList()
    return WindowInspector.getGlobalWindowViews()
        .filter { window ->
            window !== hostView.rootView &&
                window.isAttachedToWindow &&
                window.windowVisibility == View.VISIBLE &&
                window.composeViews().any { it.context.findActivity() === activity }
        }
        .flatMapIndexed { index, window ->
            window.composeViews().mapIndexedNotNull { viewIndex, composeView ->
                semanticsRootOf(composeView)?.let { root ->
                    RemoteControlWindow("window[$index.$viewIndex]", root, composeView)
                }
            }
        }
        .asReversed()
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Outermost Compose roots below (or at) this view. */
private fun View.composeViews(): List<View> = when {
    this is RootForTest -> listOf(this)
    this is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).composeViews() }
    else -> emptyList()
}
