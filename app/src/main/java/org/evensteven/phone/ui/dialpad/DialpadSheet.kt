package org.evensteven.phone.ui.dialpad

import android.media.AudioManager
import android.media.ToneGenerator
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evensteven.phone.remote.RegisterRemoteControlHost
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.ui.isolateLtr

/**
 * Dialpad sheet wiring layer.
 *
 * All dialling state transitions live in [DialpadState] (`DialpadInput`, T9 matching),
 * all phone-vs-SIP decisions live in `DialpadDecision.kt` (`decide*` → [DialAction]),
 * and all rendering lives in `DialpadKeypad.kt` / `DialpadLineSelector.kt` /
 * `DialpadCallButtons.kt` / `DialpadStatusBanners.kt`. This file only owns Compose
 * state holders, focus/keyboard effects, DTMF tone playback, and executing the
 * decided [DialAction] against the caller-provided callbacks.
 *
 * The public signature is unchanged for other teams. [initialNumber] is seed-only:
 * it pre-fills the field verbatim and never places a call by itself.
 */
// #489 catalog id for the dialed-number field (keyboard and T9 branches
// render it exclusively — one runtime instance at a time).
private const val TAG_DIALPAD_NUMBER_FIELD = "dialpad_number_textfield"
private const val TAG_DIALPAD_NUMBER_DISPLAY = "dialpad_number_display"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DialpadSheet(
    initialNumber: String = "",
    lines: AvailableLinesSnapshot,
    selectedLineId: CallLineId?,
    forceEmergencyViaSim: Boolean,
    listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
    callButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
    skin: DialpadSkin = DialpadSkin.MATERIAL_PILLS,
    emergencyDetector: EmergencyNumberDetector,
    contacts: List<DeviceContact>,
    onSelectLine: (CallLineId) -> Unit,
    onCall: (number: String, lineId: CallLineId?, displayName: String, withVideo: Boolean) -> Unit,
    onAskLine: (
        number: String,
        displayName: String,
        filterKind: LineTransportKind?,
        withVideo: Boolean
    ) -> Unit = { _, _, _, _ -> },
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var number by rememberSaveable(initialNumber) { mutableStateOf(DialpadInput.seeded(initialNumber)) }
    var keyboardMode by rememberSaveable { mutableStateOf(false) }
    var showLineMenu by remember { mutableStateOf(false) }
    var lineMenuSipOnly by remember { mutableStateOf(false) }
    var sessionPickedLine by remember { mutableStateOf(false) }
    val view = LocalView.current
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val numberScrollState = rememberScrollState()

    // Keep soft keyboard strictly hidden in numeric keypad mode; only show it when user toggles ABC keyboard mode
    LaunchedEffect(keyboardMode) {
        if (keyboardMode) {
            focusRequester.requestFocus()
            keyboardController?.show()
        } else {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    LaunchedEffect(number) {
        if (!keyboardMode) {
            numberScrollState.scrollTo(numberScrollState.maxValue)
        }
    }

    val toneGen = remember {
        runCatching { ToneGenerator(AudioManager.STREAM_DTMF, 65) }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { toneGen?.release() } }
    }

    // --- Pure derived state (DialpadDecision.kt / DialpadState.kt) ---
    val resolved = resolveDialpadLines(lines, selectedLineId)
    val isEmergencyNumber = dialpadIsEmergency(number, emergencyDetector)
    val isEmergencyForced = isEmergencyNumber && forceEmergencyViaSim
    val isSipLikeInput = remember(number) { SipTarget.looksLikeSipTarget(number) }
    val selectLineLabel = stringResource(R.string.select_line)
    val currentLineLabel = resolved.selectedSim?.effectiveLabel
        ?: resolved.selectedSip?.effectiveLabel
        ?: selectLineLabel
    val selectorKind = dialpadSelectorKind(resolved)
    val selectorContentDescription = if (selectorKind == DialpadSelectorKind.NO_VALID_LINE) {
        selectLineLabel
    } else {
        "$selectLineLabel: ${isolateLtr(currentLineLabel)}"
    }
    val resolvedPreviewToShow = dialpadResolvedPreviewToShow(
        number = number,
        callButtonMode = callButtonMode,
        selectedSip = resolved.selectedSip,
        enabledSips = lines.enabledSips,
        isSipLikeInput = isSipLikeInput,
        isEmergencyForced = isEmergencyForced
    )
    // Fast T9 / digits suggestion using pre-indexed fields (zero allocations per contact).
    // Only numeric queries participate; SIP addresses/names are not T9 input.
    val quickMatches = remember(number, contacts) { quickContactMatches(number, contacts) }

    fun currentActionInput() = DialpadActionInput(
        rawNumber = number,
        lines = lines,
        resolved = resolved,
        callButtonMode = callButtonMode,
        isSipLikeInput = isSipLikeInput,
        isEmergencyNumber = isEmergencyNumber,
        forceEmergencyViaSim = forceEmergencyViaSim,
        listTapBehavior = listTapBehavior,
        sessionPickedLine = sessionPickedLine,
        quickMatches = quickMatches
    )

    fun execute(action: DialAction) {
        when (action) {
            is DialAction.PlaceCall ->
                onCall(action.number, action.lineId, action.displayName, action.withVideo)
            is DialAction.AskLine ->
                onAskLine(action.number, action.displayName, action.filterKind, action.withVideo)
            is DialAction.OpenLineMenu -> {
                lineMenuSipOnly = action.sipOnly
                showLineMenu = true
            }
            DialAction.None -> Unit
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            keyboardController?.hide()
            onDismiss()
        },
        sheetState = sheetState,
        scrimColor = if (skin == DialpadSkin.MINIMAL_FLAT) {
            Color.Black.copy(alpha = 0.20f)
        } else {
            Color.Black.copy(alpha = 0.36f)
        },
        containerColor = when (skin) {
            DialpadSkin.OUTLINE_OLED -> MaterialTheme.colorScheme.background
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // bg-tests (#489 A): the sheet lives in its own window; register
            // its host on top of MainActivity's so seen/act can reach dialpad
            // nodes while backgrounded. Unregisters on sheet dispose.
            RegisterRemoteControlHost(
                activityName = "org.evensteven.phone.ui.MainActivity",
                activeTab = { "dialer" },
                openDialogs = { listOf("dialpad_sheet") },
            )
            // Unified SIM + SIP line-selector pill (selects a line; never dials).
            Box {
                DialpadLineSelectorPill(
                    kind = selectorKind,
                    label = currentLineLabel,
                    selectorContentDescription = selectorContentDescription,
                    selectedSipRegistrationState = resolved.selectedSip?.registrationState,
                    onClick = {
                        lineMenuSipOnly = false
                        showLineMenu = true
                    }
                )
                DialpadLineMenu(
                    expanded = showLineMenu,
                    sipOnly = lineMenuSipOnly,
                    lines = lines,
                    onDismissRequest = {
                        showLineMenu = false
                        lineMenuSipOnly = false
                    },
                    onSelectLine = { pickedLineId ->
                        sessionPickedLine = true
                        onSelectLine(pickedLineId)
                        showLineMenu = false
                        lineMenuSipOnly = false
                    }
                )
            }

            if (showDialpadEmergencyOverride(isEmergencyNumber, forceEmergencyViaSim, resolved.selectedSip)) {
                Spacer(Modifier.height(8.dp))
                DialpadEmergencyOverrideBanner()
            }

            val singleButtonState = dialpadSingleButtonState(
                rawNumber = number,
                resolved = resolved,
                callButtonMode = callButtonMode,
                isSipLikeInput = isSipLikeInput,
                isEmergencyNumber = isEmergencyNumber,
                forceEmergencyViaSim = forceEmergencyViaSim,
                listTapBehavior = listTapBehavior,
                sessionPickedLine = sessionPickedLine
            )

            if (singleButtonState.sipNeedsLine) {
                Spacer(Modifier.height(8.dp))
                DialpadSipNeedsLineBanner(
                    actionContentDescription =
                        "$selectLineLabel: ${isolateLtr(stringResource(R.string.sip_uri_needs_sip_line))}",
                    onClick = {
                        lineMenuSipOnly = true
                        showLineMenu = true
                    }
                )
            }

            // Compact T9 suggestion strip
            if (!keyboardMode && quickMatches.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                DialpadQuickMatchSuggestions(
                    quickMatches = quickMatches,
                    onPick = { contact -> number = contact.number }
                )
            }

            Spacer(Modifier.height(10.dp))

            // Number display & 3x4 T9 Keypad forced LTR so phone digits and 1-2-3 never reverse in RTL locales
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Balancing spacer keeps dialed digits centered
                    if (number.isNotEmpty()) {
                        Spacer(Modifier.width(44.dp))
                    }
                    if (keyboardMode) {
                        BasicTextField(
                            value = number,
                            onValueChange = { number = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.displaySmall.copy(
                                fontSize = if (number.length > 12) 22.sp else 28.sp,
                                fontWeight = FontWeight.Normal,
                                textDirection = TextDirection.Ltr,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Email,
                                imeAction = ImeAction.Go,
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = { execute(decideKeyboardGoCall(currentActionInput())) }
                            ),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (number.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.enter_number_or_sip),
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                fontSize = 20.sp,
                                                fontWeight = FontWeight.Normal,
                                                // Localized hint text itself: follow its own
                                                // first-strong direction, unlike the digits (#9).
                                                textDirection = TextDirection.Content
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        innerTextField()
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(focusRequester)
                                .testTag(TAG_DIALPAD_NUMBER_FIELD)
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(numberScrollState),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = number.ifEmpty { stringResource(R.string.enter_number_or_sip) },
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontSize = when {
                                        number.isEmpty() -> 20.sp
                                        number.length > 16 -> 24.sp
                                        number.length > 12 -> 28.sp
                                        else -> 32.sp
                                    },
                                    fontWeight = FontWeight.Normal,
                                    // Typed digits stay LTR-pinned; the empty
                                    // localized hint follows its own direction.
                                    textDirection = if (number.isEmpty()) {
                                        TextDirection.Content
                                    } else {
                                        TextDirection.Ltr
                                    }
                                ),
                                color = if (number.isEmpty()) {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                // T9 display is a Text, not the editable field:
                                // catalog id dialpad_number_display (#505 defect 3).
                                modifier = Modifier.testTag(TAG_DIALPAD_NUMBER_DISPLAY)
                            )
                        }
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable { keyboardMode = DialpadInput.toggleKeyboardMode(keyboardMode) }
                            .testTag("dialpad_keyboard_mode_toggle")
                            // After clickable: merges the Icon's contentDescription
                            // into this clickable node instead of leaving it unlabeled (#8).
                            .semantics(mergeDescendants = true) {}
                    ) {
                        Icon(
                            imageVector = if (keyboardMode) Icons.Rounded.Dialpad else Icons.Rounded.Keyboard,
                            contentDescription = stringResource(
                                if (keyboardMode) R.string.dialpad_keypad_open
                                else R.string.dialpad_keyboard_open
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    if (number.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        number = DialpadInput.backspace(number)
                                    },
                                    onLongClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        number = ""
                                    }
                                )
                                .testTag("dialpad_backspace")
                                // Same merge fix as the toggle above (#8): the
                                // backspace Icon CD must label this clickable node.
                                .semantics(mergeDescendants = true) {}
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Backspace,
                                contentDescription = stringResource(R.string.backspace),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                resolvedPreviewToShow?.let { preview ->
                    Text(
                        text = stringResource(R.string.resolved_target_hint, isolateLtr(preview.uri)),
                        style = MaterialTheme.typography.labelMedium.copy(
                            textDirection = TextDirection.Ltr
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(4.dp))
                }

                if (!keyboardMode) {
                    Spacer(Modifier.height(10.dp))
                    DialpadKeypadRows(
                        skin = skin,
                        onKeyTap = { key ->
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            runCatching { toneGen?.startTone(dialToneConstant(key.tone), 90) }
                            number = DialpadInput.appendDigit(number, key.digit)
                        },
                        onKeyLongPress = { key ->
                            if (longPressDialOutput(key.digit) != null) {
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                number = DialpadInput.appendLongPress(number, key.digit)
                            }
                        }
                    )
                }
            }

            Spacer(Modifier.height(18.dp))

            if (callButtonMode == DialpadCallButtonMode.SIM_AND_SIP) {
                DialpadDualCallButtons(
                    state = dialpadDualCallButtonState(
                        rawNumber = number,
                        lines = lines,
                        isSipLikeInput = isSipLikeInput,
                        isEmergencyNumber = isEmergencyNumber,
                        forceEmergencyViaSim = forceEmergencyViaSim
                    ),
                    simButtonLabel = dialpadSimButtonLabel(
                        lines = lines,
                        selectedSim = resolved.selectedSim,
                        listTapBehavior = listTapBehavior,
                        isEmergencyForced = isEmergencyForced
                    ),
                    onSimClick = { execute(decideDualSimCall(currentActionInput())) },
                    onSipAudioClick = { execute(decideDualSipCall(currentActionInput(), withVideo = false)) },
                    onSipVideoClick = { execute(decideDualSipCall(currentActionInput(), withVideo = true)) }
                )
            } else if (singleButtonState.showSipAudioVideoButtons) {
                // An explicitly selected SIP account gets dedicated Audio and Video call buttons
                DialpadSipAudioVideoButtons(
                    skin = skin,
                    enabled = number.isNotBlank(),
                    onAudioClick = { execute(decideSelectedSipCall(currentActionInput(), withVideo = false)) },
                    onVideoClick = { execute(decideSelectedSipCall(currentActionInput(), withVideo = true)) }
                )
            } else if (skin == DialpadSkin.MINIMAL_FLAT || skin == DialpadSkin.CLASSIC_CIRCLES) {
                // Clean floating circular Call button (OxygenOS / Classic look)
                DialpadSingleCircularCallButton(
                    buttonState = singleButtonState,
                    enabled = number.isNotBlank(),
                    onClick = { execute(decideSingleCall(currentActionInput())) }
                )
            } else {
                DialpadSinglePillCallButton(
                    buttonState = singleButtonState,
                    currentLineLabel = currentLineLabel,
                    selectedSimPresent = resolved.selectedSim != null,
                    selectedSipPresent = resolved.selectedSip != null,
                    enabled = number.isNotBlank(),
                    onClick = { execute(decideSingleCall(currentActionInput())) }
                )
            }
        }
    }
}
