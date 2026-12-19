package org.evensteven.phone.remote

import android.view.KeyEvent
import android.view.View
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.text.AnnotatedString

/**
 * Live Compose semantics executor for remote-control actions (#489 W3).
 *
 * Dispatches the SAME semantics actions a finger/accessibility click
 * invokes: `OnClick` for tap (Switch/toggleable nodes expose OnClick in
 * Compose, so toggles go through the same path), and `SetText` for text
 * entry. There is deliberately NO backdoor into ViewModels, coordinators
 * or SIP engines — if a finger cannot do it through semantics/key events,
 * the API cannot either. KEY actions go through the normal Android key
 * pipeline ([View.dispatchKeyEvent]) to the focused view/activity.
 *
 * Must be called on the main thread (semantics tree + key dispatch).
 * Public Compose 1.7 surface only (verified against the 1.7.5 jar:
 * `SemanticsActions.OnClick` is `AccessibilityAction<() -> Boolean>`,
 * `SetText` is `AccessibilityAction<(AnnotatedString) -> Boolean>`).
 */
object RemoteControlSemanticsExecutor {

    enum class TapOutcome { PERFORMED, NOT_FOUND, NOT_CLICKABLE, ACTION_RETURNED_FALSE }

    enum class TextOutcome { PERFORMED, NOT_FOUND, NOT_EDITABLE, ACTION_RETURNED_FALSE }

    /** KEY allowlist: wire name -> Android keycode. Anything else is refused. */
    val KEY_ALLOWLIST: Map<String, Int> = mapOf(
        "back" to KeyEvent.KEYCODE_BACK,
        "enter" to KeyEvent.KEYCODE_ENTER,
        "del" to KeyEvent.KEYCODE_DEL,
        "dpad_up" to KeyEvent.KEYCODE_DPAD_UP,
        "dpad_down" to KeyEvent.KEYCODE_DPAD_DOWN,
        "dpad_left" to KeyEvent.KEYCODE_DPAD_LEFT,
        "dpad_right" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "dpad_center" to KeyEvent.KEYCODE_DPAD_CENTER,
        "escape" to KeyEvent.KEYCODE_ESCAPE,
        "tab" to KeyEvent.KEYCODE_TAB,
    )

    fun dispatchTap(root: SemanticsNode, ref: String, windowRef: String = ""): TapOutcome {
        val node = root.findByTestTagOrId(ref, windowRef) ?: return TapOutcome.NOT_FOUND
        val onClick = node.config.cfgOrNull(SemanticsActions.OnClick)?.action
            ?: return TapOutcome.NOT_CLICKABLE
        return if (onClick()) {
            TapOutcome.PERFORMED
        } else {
            TapOutcome.ACTION_RETURNED_FALSE
        }
    }

    fun dispatchSetText(
        root: SemanticsNode,
        ref: String,
        text: String,
        windowRef: String = "",
    ): TextOutcome {
        val node = root.findByTestTagOrId(ref, windowRef) ?: return TextOutcome.NOT_FOUND
        if (!node.isEditable()) return TextOutcome.NOT_EDITABLE
        val setText = node.config.cfgOrNull(SemanticsActions.SetText)?.action
            ?: return TextOutcome.NOT_EDITABLE
        return if (setText(AnnotatedString(text))) {
            TextOutcome.PERFORMED
        } else {
            TextOutcome.ACTION_RETURNED_FALSE
        }
    }

    /** Sends DOWN+UP for an allowlisted key to [view]'s key pipeline; true if anything handled it. */
    fun dispatchKey(view: View, key: String): Boolean {
        val keyCode = KEY_ALLOWLIST[key] ?: return false
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // Activities and dialogs on the predictive-back path ignore a synthetic
            // BACK KeyEvent; a real back reaches this dispatcher.
            val owner = view.findViewTreeOnBackPressedDispatcherOwner()
            if (owner != null) {
                owner.onBackPressedDispatcher.onBackPressed()
                return true
            }
        }
        // The root view, not the Compose view: only the root hands keys to its window.
        val root = view.rootView
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        val downHandled = root.dispatchKeyEvent(down)
        val upHandled = root.dispatchKeyEvent(up)
        return downHandled || upHandled
    }

    private fun SemanticsNode.isEditable(): Boolean =
        config.cfgOrNull(SemanticsActions.SetText) != null ||
            config.cfgOrNull(SemanticsProperties.EditableText) != null
}

private fun <T> SemanticsConfiguration.cfgOrNull(key: SemanticsPropertyKey<T>): T? =
    try {
        this[key]
    } catch (e: Exception) {
        null
    }

/**
 * Bounded pre-order search for a live semantics node by testTag, falling
 * back to the adapter's path-ref nodeId (`parentRef/role[index]`, role
 * lowercased or "node") so untagged-but-seen nodes stay addressable.
 * Mirrors the seen DTO caps (4096 nodes visited, depth 64).
 */
fun SemanticsNode.findByTestTagOrId(ref: String, windowRef: String = ""): SemanticsNode? {
    var visited = 0
    val byTag = findBounded { node ->
        node.config.cfgOrNull(SemanticsProperties.TestTag) == ref
    }
    if (byTag != null) return byTag
    if (visited > 0) {
        // fall through to path-ref walk below (separate bounded pass)
    }
    return findByPathRef(ref, windowRef)
}

private fun SemanticsNode.findBounded(predicate: (SemanticsNode) -> Boolean): SemanticsNode? {
    val stack = ArrayDeque<Pair<SemanticsNode, Int>>()
    stack.addLast(this to 0)
    var visited = 0
    while (stack.isNotEmpty()) {
        val (node, depth) = stack.removeLast()
        visited++
        if (visited > MAX_NODES) return null
        if (predicate(node)) return node
        if (depth < MAX_DEPTH) {
            for (child in node.children.asReversed()) {
                stack.addLast(child to depth + 1)
            }
        }
    }
    return null
}

private fun SemanticsNode.findByPathRef(ref: String, windowRef: String): SemanticsNode? {
    fun roleOf(node: SemanticsNode): String =
        node.config.cfgOrNull(SemanticsProperties.Role)?.toString()?.lowercase() ?: "node"

    fun pathRefOf(node: SemanticsNode, parentRef: String, index: Int): String {
        val tag = node.config.cfgOrNull(SemanticsProperties.TestTag)
        if (tag is String && tag.isNotBlank()) return tag
        return buildString {
            if (parentRef.isNotEmpty()) append(parentRef).append('/')
            append(roleOf(node)).append('[').append(index).append(']')
        }
    }

    data class Entry(val node: SemanticsNode, val parentRef: String, val index: Int, val depth: Int)

    val stack = ArrayDeque<Entry>()
    stack.addLast(Entry(this, windowRef, 0, 0))
    var visited = 0
    while (stack.isNotEmpty()) {
        val (node, parentRef, index, depth) = stack.removeLast()
        val nodeRef = pathRefOf(node, parentRef, index)
        visited++
        if (visited > MAX_NODES) return null
        if (nodeRef == ref) return node
        if (depth < MAX_DEPTH) {
            val children = node.children
            for (i in children.indices.reversed()) {
                stack.addLast(Entry(children[i], nodeRef, i, depth + 1))
            }
        }
    }
    return null
}

private const val MAX_NODES = 4096
private const val MAX_DEPTH = 64
