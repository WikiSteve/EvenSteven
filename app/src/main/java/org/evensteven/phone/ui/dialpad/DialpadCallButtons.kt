package org.evensteven.phone.ui.dialpad

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.ui.isolateLtr

// #489 catalog ids shared by the mutually exclusive circle/pill skin
// branches below (one runtime instance at a time).
private const val TAG_DIALPAD_SIP_AUDIO_BUTTON = "dialpad_sip_audio_button"
private const val TAG_DIALPAD_SIP_VIDEO_BUTTON = "dialpad_sip_video_button"

private val DialpadSimGreen = Color(0xFF1E8E3E)
private val DialpadEmergencyRed = Color(0xFFD93025)

/**
 * Dual explicit "Call via SIM" / SIP Audio / SIP Video row (strict transport separation).
 *
 * Accessibility: the SIM button's spoken label always names the call action and transport
 * ("Call via SIM: <line>"), never a bare line name that could be mistaken for the
 * line-selector pill (which announces "Select line: <line>").
 */
@Composable
internal fun DialpadDualCallButtons(
    state: DualCallButtonState,
    simButtonLabel: DialpadSimButtonLabel,
    onSimClick: () -> Unit,
    onSipAudioClick: () -> Unit,
    onSipVideoClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isEmergencyForced = simButtonLabel is DialpadSimButtonLabel.EmergencyCall
    val simVisibleLabel = when (simButtonLabel) {
        is DialpadSimButtonLabel.Specific -> simButtonLabel.label
        DialpadSimButtonLabel.GenericCallViaSim -> stringResource(R.string.call_via_sim)
        DialpadSimButtonLabel.EmergencyCall -> stringResource(R.string.call)
    }
    val simAccessibilityLabel = when (simButtonLabel) {
        is DialpadSimButtonLabel.Specific ->
            "${stringResource(R.string.call_via_sim)}: ${isolateLtr(simButtonLabel.label)}"
        DialpadSimButtonLabel.GenericCallViaSim -> simVisibleLabel
        DialpadSimButtonLabel.EmergencyCall -> simVisibleLabel
    }
    val sipTransportLabel = stringResource(R.string.call_via_sip)

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Button(
            onClick = onSimClick,
            enabled = state.canCallSim,
            shape = RoundedCornerShape(28.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isEmergencyForced) DialpadEmergencyRed else DialpadSimGreen,
                contentColor = Color.White
            ),
            modifier = Modifier
                .semantics(mergeDescendants = true) { contentDescription = simAccessibilityLabel }
                .weight(1f)
                .height(56.dp)
                .testTag("dialpad_dual_sim_call_button")
        ) {
            Icon(
                imageVector = Icons.Rounded.SimCard,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = simVisibleLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { }
            )
        }

        SipCallActionButton(
            label = stringResource(R.string.audio),
            accessibilityLabel = "$sipTransportLabel: ${isolateLtr(stringResource(R.string.audio))}",
            icon = Icons.Rounded.Call,
            enabled = state.canCallSip,
            onClick = onSipAudioClick,
            modifier = Modifier
                .weight(1f)
                .height(56.dp)
                .testTag("dialpad_dual_sip_audio_button")
        )

        SipCallActionButton(
            label = stringResource(R.string.video),
            accessibilityLabel = "$sipTransportLabel: ${isolateLtr(stringResource(R.string.video))}",
            icon = Icons.Rounded.Videocam,
            enabled = state.canCallSip,
            onClick = onSipVideoClick,
            modifier = Modifier
                .weight(1f)
                .height(56.dp)
                .testTag("dialpad_dual_sip_video_button")
        )
    }
}

/**
 * Dedicated Audio/Video actions for an explicitly selected SIP line.
 * Skin determines presentation only (circles vs pills) — decisions are the caller's.
 */
@Composable
internal fun DialpadSipAudioVideoButtons(
    skin: DialpadSkin,
    enabled: Boolean,
    onAudioClick: () -> Unit,
    onVideoClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sipTransportLabel = stringResource(R.string.call_via_sip)
    val audioLabel = stringResource(R.string.audio)
    val videoLabel = stringResource(R.string.video)
    if (skin == DialpadSkin.MINIMAL_FLAT || skin == DialpadSkin.CLASSIC_CIRCLES) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            modifier = modifier
        ) {
            SipCircleActionButton(
                icon = Icons.Rounded.Call,
                contentDescription = "$sipTransportLabel: ${isolateLtr(audioLabel)}",
                enabled = enabled,
                onClick = onAudioClick,
                testTag = TAG_DIALPAD_SIP_AUDIO_BUTTON
            )
            SipCircleActionButton(
                icon = Icons.Rounded.Videocam,
                contentDescription = "$sipTransportLabel: ${isolateLtr(videoLabel)}",
                enabled = enabled,
                onClick = onVideoClick,
                testTag = TAG_DIALPAD_SIP_VIDEO_BUTTON
            )
        }
    } else {
        Row(
            modifier = modifier.fillMaxWidth(0.92f),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SipCallActionButton(
                label = audioLabel,
                accessibilityLabel = "$sipTransportLabel: ${isolateLtr(audioLabel)}",
                icon = Icons.Rounded.Call,
                enabled = enabled,
                onClick = onAudioClick,
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .testTag(TAG_DIALPAD_SIP_AUDIO_BUTTON)
            )
            SipCallActionButton(
                label = videoLabel,
                accessibilityLabel = "$sipTransportLabel: ${isolateLtr(videoLabel)}",
                icon = Icons.Rounded.Videocam,
                enabled = enabled,
                onClick = onVideoClick,
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .testTag(TAG_DIALPAD_SIP_VIDEO_BUTTON)
            )
        }
    }
}

/**
 * Single call button for pill/outline skins. The visible label is the accessibility
 * label (merged by [Button]): a line picker state reads "Select line", a dial state
 * reads "Call via <line>" — never ambiguous with the selector pill.
 */
@Composable
internal fun DialpadSinglePillCallButton(
    buttonState: DialpadSingleButtonState,
    currentLineLabel: String,
    selectedSimPresent: Boolean,
    selectedSipPresent: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (containerColor, contentColor) = dialpadSingleButtonColors(buttonState)
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(28.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        modifier = modifier
            .fillMaxWidth(0.72f)
            .height(56.dp)
            .testTag("dialpad_single_pill_call_button")
    ) {
        Icon(
            imageVector = when {
                buttonState.flavor == DialpadSingleButtonFlavor.SIP_NEEDS_LINE -> Icons.Rounded.AlternateEmail
                buttonState.askOnDial -> Icons.Rounded.Call
                selectedSimPresent -> Icons.Rounded.SimCard
                selectedSipPresent -> Icons.Rounded.AlternateEmail
                else -> Icons.Rounded.Call
            },
            contentDescription = null,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = when (buttonState.flavor) {
                DialpadSingleButtonFlavor.SIP_NEEDS_LINE -> stringResource(R.string.select_line)
                DialpadSingleButtonFlavor.EMERGENCY -> stringResource(R.string.call)
                DialpadSingleButtonFlavor.ASK_LINE -> stringResource(R.string.call)
                DialpadSingleButtonFlavor.SIM_LINE,
                DialpadSingleButtonFlavor.SIP_LINE -> stringResource(R.string.call_via_line, isolateLtr(currentLineLabel))
                DialpadSingleButtonFlavor.NO_LINE -> stringResource(R.string.select_line)
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Circular single call button for flat/classic skins.
 *
 * Accessibility fix vs the original: when the tap opens the line picker
 * ([DialpadSingleButtonActionKind.OPEN_LINE_MENU]/OPEN_SIP_LINE_MENU) the button is
 * announced as "Select line", not "Call". When it dials or asks, it announces "Call".
 * The wiring layer passes `enabled = number.isNotBlank()` exactly as before (picker
 * states stay tappable so the picker can open); colours come from [buttonState].
 */
@Composable
internal fun DialpadSingleCircularCallButton(
    buttonState: DialpadSingleButtonState,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (containerColor, contentColor) = dialpadSingleButtonColors(buttonState)
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        ),
        modifier = modifier
            .size(62.dp)
            .testTag("dialpad_single_circular_call_button")
    ) {
        Icon(
            imageVector = if (buttonState.flavor == DialpadSingleButtonFlavor.SIP_NEEDS_LINE) {
                Icons.Rounded.AlternateEmail
            } else {
                Icons.Rounded.Call
            },
            contentDescription = when (buttonState.actionKind) {
                DialpadSingleButtonActionKind.OPEN_LINE_MENU,
                DialpadSingleButtonActionKind.OPEN_SIP_LINE_MENU -> stringResource(R.string.select_line)
                DialpadSingleButtonActionKind.PLACE_CALL,
                DialpadSingleButtonActionKind.ASK_LINE -> stringResource(R.string.call)
            },
            modifier = Modifier.size(28.dp)
        )
    }
}

/** Colour mapping preserved 1:1 from the original single-button logic. */
@Composable
private fun dialpadSingleButtonColors(
    buttonState: DialpadSingleButtonState
): Pair<Color, Color> {
    val containerColor = when (buttonState.flavor) {
        DialpadSingleButtonFlavor.SIP_NEEDS_LINE -> MaterialTheme.colorScheme.surfaceContainerHighest
        DialpadSingleButtonFlavor.EMERGENCY -> DialpadEmergencyRed
        DialpadSingleButtonFlavor.ASK_LINE -> DialpadSimGreen
        DialpadSingleButtonFlavor.SIM_LINE -> DialpadSimGreen
        DialpadSingleButtonFlavor.SIP_LINE -> MaterialTheme.colorScheme.primary
        DialpadSingleButtonFlavor.NO_LINE -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val contentColor = when {
        !buttonState.canPlace -> MaterialTheme.colorScheme.onSurfaceVariant
        buttonState.flavor == DialpadSingleButtonFlavor.EMERGENCY -> Color.White
        buttonState.flavor == DialpadSingleButtonFlavor.ASK_LINE -> Color.White
        buttonState.flavor == DialpadSingleButtonFlavor.SIM_LINE -> Color.White
        buttonState.flavor == DialpadSingleButtonFlavor.SIP_LINE -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    return containerColor to contentColor
}

/** Pill-shaped SIP call action (Audio / Video) used in the dialer's call button row. */
@Composable
internal fun SipCallActionButton(
    label: String,
    accessibilityLabel: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(28.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ),
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = accessibilityLabel
        }
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics { }
        )
    }
}

/** Circular SIP call action used by the minimal / classic dialer skins. */
@Composable
internal fun SipCircleActionButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String? = null
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ),
        modifier = Modifier
            .size(62.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(28.dp)
        )
    }
}
