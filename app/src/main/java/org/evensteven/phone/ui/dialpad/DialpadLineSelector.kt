package org.evensteven.phone.ui.dialpad

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.ui.isolateLtr

/**
 * Unified SIM + SIP line-selector pill.
 *
 * Accessibility contract: this control only ever *selects* a line — it never places a
 * call. It therefore exposes an explicit merged semantics label
 * ("Select line: <current line>" via [selectorContentDescription]) with [Role.Button],
 * so assistive tech can never confuse it with the actual call button, whose label is
 * "Call via <line>". Inner visuals carry no semantics of their own.
 */
@Composable
internal fun DialpadLineSelectorPill(
    kind: DialpadSelectorKind,
    label: String,
    selectorContentDescription: String,
    selectedSipRegistrationState: RegistrationState?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pillContainerColor = when (kind) {
        DialpadSelectorKind.NO_VALID_LINE -> MaterialTheme.colorScheme.errorContainer
        DialpadSelectorKind.SIM -> MaterialTheme.colorScheme.primaryContainer
        DialpadSelectorKind.SIP -> MaterialTheme.colorScheme.secondaryContainer
    }
    val pillContentColor = when (kind) {
        DialpadSelectorKind.NO_VALID_LINE -> MaterialTheme.colorScheme.onErrorContainer
        DialpadSelectorKind.SIM -> MaterialTheme.colorScheme.onPrimaryContainer
        DialpadSelectorKind.SIP -> MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        shape = CircleShape,
        color = pillContainerColor,
        modifier = modifier
            .clip(CircleShape)
            .clickable(role = Role.Button) { onClick() }
            .testTag("dialpad_line_selector")
            // Semantics AFTER clickable so descendants merge into the
            // clickable node itself; before clickable the CD landed on a
            // parent node and TalkBack focused the clickable node unlabeled (#8).
            .semantics(mergeDescendants = true) {
                contentDescription = selectorContentDescription
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (kind) {
                DialpadSelectorKind.SIM -> {
                    Icon(
                        Icons.Rounded.SimCard,
                        contentDescription = null,
                        modifier = Modifier
                            .size(16.dp)
                            .clearAndSetSemantics { },
                        tint = pillContentColor
                    )
                    Spacer(Modifier.width(6.dp))
                }
                DialpadSelectorKind.SIP -> {
                    val dotColor = when (selectedSipRegistrationState) {
                        RegistrationState.REGISTERED -> Color(0xFF34A853)
                        RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                        RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                        RegistrationState.UNREGISTERED,
                        null -> MaterialTheme.colorScheme.outline
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                            .clearAndSetSemantics { }
                    )
                    Spacer(Modifier.width(6.dp))
                }
                DialpadSelectorKind.NO_VALID_LINE -> Unit
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = pillContentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { }
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier
                    .size(18.dp)
                    .clearAndSetSemantics { },
                tint = pillContentColor
            )
        }
    }
}

/**
 * Dropdown of selectable lines. Section visibility (SIM section / divider / SIP section /
 * empty-state message) comes from the pure [dialpadLineMenuModel]; selecting a row is
 * reported via [onSelectLine] — the wiring layer owns session-picked bookkeeping.
 */
@Composable
internal fun DialpadLineMenu(
    expanded: Boolean,
    sipOnly: Boolean,
    lines: AvailableLinesSnapshot,
    onDismissRequest: () -> Unit,
    onSelectLine: (CallLineId) -> Unit
) {
    val model = dialpadLineMenuModel(sipOnly = sipOnly, lines = lines)
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest
    ) {
        if (model.showSimSection) {
            Text(
                text = stringResource(R.string.section_sim_cards),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
            lines.sims.forEachIndexed { simIndex, sim ->
                DropdownMenuItem(
                    modifier = Modifier.testTag(
                        if (simIndex == 0) {
                            "dialpad_line_menu_sim_item"
                        } else {
                            "dialpad_line_menu_sim_item_$simIndex"
                        },
                    ),
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.SimCard,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    text = {
                        Column {
                            Text(sim.effectiveLabel, fontWeight = FontWeight.Medium)
                            val sub = listOfNotNull(
                                sim.systemLabel.takeIf { it != sim.effectiveLabel && it.isNotBlank() },
                                sim.phoneNumber.takeIf { it.isNotBlank() }?.let { isolateLtr(it) }
                            ).joinToString(" • ")
                            if (sub.isNotBlank()) {
                                Text(
                                    sub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    onClick = { onSelectLine(sim.id) }
                )
            }
        }

        if (model.showDivider) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }

        if (model.showSipSection) {
            Text(
                text = stringResource(R.string.section_sip_accounts),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
            lines.enabledSips.forEachIndexed { sipIndex, sip ->
                val dotColor = when (sip.registrationState) {
                    RegistrationState.REGISTERED -> Color(0xFF34A853)
                    RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                    RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                    RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                }
                DropdownMenuItem(
                    modifier = Modifier.testTag(
                        if (sipIndex == 0) {
                            "dialpad_line_menu_sip_item"
                        } else {
                            "dialpad_line_menu_sip_item_$sipIndex"
                        },
                    ),
                    leadingIcon = {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                    },
                    text = {
                        Column {
                            Text(sip.effectiveLabel, fontWeight = FontWeight.Medium)
                            Text(
                                "${isolateLtr("${sip.username}@${sip.domain}")} • ${stringResource(sip.registrationState.labelRes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    onClick = { onSelectLine(sip.id) }
                )
            }
        }

        model.emptyMessage?.let { emptyMessage ->
            DropdownMenuItem(
                modifier = Modifier.testTag("dialpad_line_menu_empty_item"),
                text = {
                    Text(
                        stringResource(
                            when (emptyMessage) {
                                DialpadLineMenuEmptyMessage.SIP_URI_NEEDS_SIP_LINE ->
                                    R.string.sip_uri_needs_sip_line
                                DialpadLineMenuEmptyMessage.NO_LINES_AVAILABLE ->
                                    R.string.no_lines_available
                            }
                        )
                    )
                },
                onClick = onDismissRequest
            )
        }
    }
}
