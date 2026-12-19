package org.evensteven.phone.remote

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.state.ToggleableState
import org.evensteven.remotecontrol.SeenBounds
import org.evensteven.remotecontrol.SeenNode

/**
 * Compose semantics tree -> canonical seen DTO (`:feature-api`
 * `SeenScreenJsonModel`, issue #489 slice A/B integration) for the
 * remote-control seen export. Thin extraction: stable refs are the
 * node's testTag when present, otherwise a path ref
 * (`parent/role[index]`) that stays addressable but visibly unstable
 * until slice A tagging completes (scripts/check_test_tags.py guards
 * the regression direction).
 *
 * Public Compose 1.7 surface only (`config`/`children`/`boundsInRoot`;
 * `unmergedConfig` is internal in 1.7 — verified via javap). On an
 * unmerged-tree walk each node's `config` is its own configuration.
 * Production capture (live `state.get` over the API transport) lands
 * with slice B; exercised today by instrumentation tests.
 */
fun SemanticsNode.toSeenNode(windowRef: String = ""): SeenNode =
    toSeenNode(parentRef = windowRef, index = 0)

private fun SemanticsNode.toSeenNode(parentRef: String, index: Int): SeenNode {
    val config = this.config
    val tag = config.orNull(SemanticsProperties.TestTag)?.takeIf { it.isNotBlank() }
    val role = config.orNull(SemanticsProperties.Role)?.toString()?.lowercase()
    val nodeId = tag ?: buildString {
        if (parentRef.isNotEmpty()) append(parentRef).append('/')
        append(role ?: "node").append('[').append(index).append(']')
    }
    val bounds = boundsInRoot
    return SeenNode(
        nodeId = nodeId,
        testTag = tag,
        role = role,
        text = config.orNull(SemanticsProperties.Text)
            ?.joinToString(separator = "") { it.text }
            ?.takeIf { it.isNotEmpty() },
        contentDescription = config.orNull(SemanticsProperties.ContentDescription)
            ?.firstOrNull(),
        value = config.orNull(SemanticsProperties.EditableText)?.text?.toString(),
        stateDescription = config.orNull(SemanticsProperties.StateDescription),
        focused = config.orNull(SemanticsProperties.Focused) == true,
        enabled = config.orNull(SemanticsProperties.Disabled) == null,
        clickable = config.orNull(SemanticsActions.OnClick) != null,
        editable = config.orNull(SemanticsActions.SetText) != null ||
            config.orNull(SemanticsProperties.EditableText) != null,
        checked = when (config.orNull(SemanticsProperties.ToggleableState)) {
            ToggleableState.On -> true
            ToggleableState.Off -> false
            else -> null
        },
        selected = config.orNull(SemanticsProperties.Selected),
        bounds = SeenBounds(
            left = bounds.left.toInt(),
            top = bounds.top.toInt(),
            right = bounds.right.toInt(),
            bottom = bounds.bottom.toInt(),
        ),
        children = children.mapIndexed { childIndex, child ->
            child.toSeenNode(nodeId, childIndex)
        },
    )
}

/** SemanticsConfiguration operator-get throws when a key is absent (Compose 1.7). */
private fun <T> SemanticsConfiguration.orNull(key: SemanticsPropertyKey<T>): T? =
    try {
        this[key]
    } catch (e: Exception) {
        null
    }
