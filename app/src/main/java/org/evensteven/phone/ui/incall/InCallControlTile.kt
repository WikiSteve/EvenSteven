package org.evensteven.phone.ui.incall

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.diagnostics.InCallEventSites

/**
 * Equal-width control tile. Tiles share the row via weight(1f) instead of a fixed width, so
 * 4 tiles never overflow on 360–393dp screens (fixed 78dp tiles needed 392dp and got pushed
 * out of alignment). Label has a fixed single-line height so icons stay on one baseline.
 *
 * [stateDescription] (already-resolved string, e.g. "On"/"Off") is announced by TalkBack
 * after the tile's label for toggle tiles whose on/off state color/icon alone cannot
 * convey (#8 slice 4). Null (default) leaves the semantics shape exactly as before.
 */
@Composable
internal fun RowScope.PixelControlTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    stateDescription: String? = null,
    // Issue #489 slice A: stable remote-control ref for the seen export.
    testTag: String? = null,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.weight(1f)
    ) {
        Surface(
            shape = CircleShape,
            color = when {
                !enabled -> MaterialTheme.colorScheme.surfaceContainer
                active -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier
                .size(58.dp)
                .clip(CircleShape)
                .clickable(
                    enabled = enabled,
                    onClick = {
                        // Issue #489: exactly one press event per physical press,
                        // emitted here for every control tile. Call sites must not
                        // emit again for the same press. After-state is null: the
                        // following call_state event carries the transition.
                        InCallEventSites.pressTile(
                            dispatcher = EvenStevenEvents.dispatcher,
                            tag = testTag,
                            active = active,
                            enabled = enabled,
                            stateDescription = stateDescription,
                        )
                        onClick()
                    }
                )
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                // After clickable (slices 1-3 pattern): merges the icon's label
                // CD into the clickable node and attaches the on/off state.
                // Conditional so null-state tiles keep their exact old shape.
                .then(
                    if (stateDescription != null) {
                        Modifier.semantics(mergeDescendants = true) {
                            stateDescription?.let { this.stateDescription = it }
                        }
                    } else {
                        Modifier
                    }
                )
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        active -> MaterialTheme.colorScheme.surface
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.size(26.dp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
