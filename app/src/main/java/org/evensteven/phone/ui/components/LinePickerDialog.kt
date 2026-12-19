package org.evensteven.phone.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.ui.isolateLtr

/**
 * Pure display state of the line picker for one transport filter: exactly the
 * lines that may be shown, and the empty-state message (if any). The composable
 * consumes this so the filtering/empty-state decisions are JVM-testable.
 *
 * Only lines already present in [AvailableLinesSnapshot] can appear; that
 * snapshot is built from qualified SIM inventory (positive subscription
 * evidence) and SIP accounts, so a generic managed calling account never
 * reaches the picker. Disabled SIP accounts are never offered.
 */
internal data class LinePickerContent(
    val visibleSims: List<SimLineDescriptor>,
    val enabledSips: List<SipLineDescriptor>,
    @StringRes val emptyMessageRes: Int?
)

internal fun linePickerContent(
    lines: AvailableLinesSnapshot,
    filterKind: LineTransportKind? = null
): LinePickerContent {
    val visibleSims = if (filterKind == LineTransportKind.SIP) emptyList() else lines.sims
    val enabledSips = if (filterKind == LineTransportKind.SIM) emptyList() else lines.enabledSips
    val emptyMessageRes = when {
        // A SIP address was dialed but there is no SIP account to place it on,
        // even when SIM cards are available.
        filterKind == LineTransportKind.SIP && enabledSips.isEmpty() -> R.string.sip_uri_needs_sip_line
        visibleSims.isEmpty() && enabledSips.isEmpty() -> R.string.no_lines_available
        else -> null
    }
    return LinePickerContent(visibleSims, enabledSips, emptyMessageRes)
}

@Composable
fun LinePickerDialog(
    targetDisplay: String,
    lines: AvailableLinesSnapshot,
    filterKind: LineTransportKind? = null,
    onSelectLine: (CallLineId) -> Unit,
    onDismiss: () -> Unit
) {
    val content = linePickerContent(lines, filterKind)
    val visibleSims = content.visibleSims
    val enabledSips = content.enabledSips
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.choose_line_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    // Isolate: the (LTR) number/URI must not swap with the
                    // localized sentence's trailing punctuation in RTL (#9).
                    text = stringResource(R.string.choose_line_for_number, isolateLtr(targetDisplay)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val emptyMessageRes = content.emptyMessageRes
                if (emptyMessageRes != null) {
                    Text(
                        text = stringResource(emptyMessageRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                }

                if (visibleSims.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.section_sim_cards),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    visibleSims.forEach { sim ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onSelectLine(sim.id) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.SimCard,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sim.effectiveLabel,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val sub = listOfNotNull(
                                        sim.systemLabel.takeIf { it != sim.effectiveLabel && it.isNotBlank() },
                                        sim.phoneNumber.takeIf { it.isNotBlank() }?.let { isolateLtr(it) }
                                    ).joinToString(" • ")
                                    if (sub.isNotBlank()) {
                                        Text(
                                            text = sub,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (enabledSips.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.section_sip_accounts),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    enabledSips.forEach { sip ->
                        val statusColor = when (sip.registrationState) {
                            RegistrationState.REGISTERED -> Color(0xFF34A853)
                            RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                            RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                            RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onSelectLine(sip.id) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.AlternateEmail,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sip.effectiveLabel,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${isolateLtr("${sip.username}@${sip.domain}")} • ${stringResource(sip.registrationState.labelRes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(statusColor)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/**
 * Pure display model of the strict-route error dialog: the fixed title and
 * dismiss action plus the coordinator-formatted message, exactly as shown.
 * The RouteError → message mapping itself lives in
 * UnifiedCallCoordinator.formatRouteError (Android Context bound).
 */
internal data class StrictRouteErrorDisplay(
    @StringRes val titleRes: Int,
    val message: String,
    @StringRes val confirmRes: Int
)

internal fun strictRouteErrorDisplay(message: String): StrictRouteErrorDisplay =
    StrictRouteErrorDisplay(
        titleRes = R.string.route_error_title,
        message = message,
        confirmRes = R.string.close
    )

@Composable
fun StrictRouteErrorDialog(
    message: String,
    onDismiss: () -> Unit
) {
    val display = strictRouteErrorDisplay(message)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text(stringResource(display.titleRes)) },
        text = { Text(display.message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(display.confirmRes))
            }
        }
    )
}

/**
 * #595: display model for a refused mid-call video upgrade. Unlike a strict
 * routing block nothing was blocked: the audio call is still up, only the
 * video direction could not be negotiated. The message carries the engine's
 * reason (SIP code/phrase or native detail).
 */
internal data class VideoUpgradeErrorDisplay(
    @StringRes val titleRes: Int,
    val message: String,
    @StringRes val confirmRes: Int
)

internal fun videoUpgradeErrorDisplay(message: String): VideoUpgradeErrorDisplay =
    VideoUpgradeErrorDisplay(
        titleRes = R.string.sip_video_upgrade_failed,
        message = message,
        confirmRes = R.string.close
    )

@Composable
fun VideoUpgradeErrorDialog(
    message: String,
    onDismiss: () -> Unit
) {
    val display = videoUpgradeErrorDisplay(message)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Rounded.VideocamOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text(stringResource(display.titleRes)) },
        text = { Text(display.message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(display.confirmRes))
            }
        }
    )
}
