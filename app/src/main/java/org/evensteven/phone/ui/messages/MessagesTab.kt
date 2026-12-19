package org.evensteven.phone.ui.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.labelRes

/**
 * Wiring layer for the Messages tab.
 *
 * This file retains the three public entry signatures used by MainActivity and
 * owns every repo/SDK/Android-platform dependency: it maps model objects to the
 * pure UI models (MessagesMapping), holds reducer-driven Compose state, resolves
 * string resources, and delegates all rendering to the sibling components
 * (MessagesThreadList / MessagesConversation / MessagesComposer /
 * MessagesNewMessageDialog), which take only pure UI models and callbacks.
 */

@Composable
fun MessagesTab(
    conversations: List<VoipConversation>,
    listState: LazyListState,
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    onOpenConversation: (VoipConversation) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onComposeNew: () -> Unit
) {
    val carrierLabel = stringResource(org.evensteven.phone.R.string.sim_badge)
    val items = remember(conversations, sipAccounts, sipStatuses, carrierLabel) {
        conversations.toThreadListItems(sipAccounts, sipStatuses, carrierLabel)
    }
    val hasEnabledSip = remember(sipAccounts) { hasEnabledSipAccount(sipAccounts) }

    ThreadList(
        items = items,
        listState = listState,
        hasEnabledSip = hasEnabledSip,
        onOpen = { index, _ ->
            conversations.getOrNull(index)?.let(onOpenConversation)
        },
        onDeleteConversation = onDeleteConversation,
        onComposeNew = onComposeNew
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageThreadSheet(
    conversation: VoipConversation,
    messages: List<VoipMessage>,
    account: SipAccount?,
    accountStatus: AccountStatus?,
    onSend: (accountId: String, target: String, body: String, displayName: String) -> VoipMessageSendResult,
    onCallPeer: (accountId: String, target: String, displayName: String) -> Unit,
    onDeleteMessage: (messageId: String) -> Unit,
    onDeleteThread: () -> Unit,
    onActiveThreadChanged: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val app = org.evensteven.phone.EvenStevenApp.instance
    val pictureRevision by app.providerMessages.pictureRevision.collectAsState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()

    // Carrier thread: no SIP registration; role + subscription are checked at send.
    val isCarrier = conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
    val online = isCarrier || isOnline(account, accountStatus)
    var threadState by remember(conversation.threadKey) {
        mutableStateOf(ThreadUiState(isOnline = online))
    }
    LaunchedEffect(online) {
        threadState = reduceThreadUiState(threadState, ThreadUiEvent.IsOnlineChanged(online))
    }
    // Render with the freshly computed availability (same value the effect stores).
    val effectiveState = threadState.copy(isOnline = online)

    val messageItems = remember(messages) { messages.toMessageItems() }

    DisposableEffect(conversation.threadKey) {
        onActiveThreadChanged(conversation.threadKey)
        onDispose { onActiveThreadChanged(null) }
    }

    LaunchedEffect(messageItems.size) {
        if (messageItems.isNotEmpty()) {
            listState.animateScrollToItem(messageItems.lastIndex)
            kotlinx.coroutines.delay(500) // pictures load after the first layout
            listState.scrollToItem(messageItems.lastIndex, Int.MAX_VALUE / 2)
        }
    }

    val regState = accountStatus?.state ?: RegistrationState.UNREGISTERED
    val offlineBanner = stringResource(
        R.string.route_err_sip_offline,
        account?.effectiveLabel ?: "SIP",
        stringResource(regState.labelRes)
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp)
        ) {
            ThreadConversation(
                title = conversation.remoteDisplayName,
                headerSubtitle = threadHeaderSubtitle(
                    accountLabel = if (isCarrier) stringResource(R.string.sim_badge) else account?.effectiveLabel,
                    remoteAddress = conversation.remoteAddress
                ),
                registrationKind = regState.toRegistrationKind(),
                bannerText = if (online) null else offlineBanner,
                canCall = effectiveState.canCall && !isCarrier,
                items = messageItems,
                listState = listState,
                isOnline = online,
                onCall = {
                    onCallPeer(conversation.accountId, conversation.remoteAddress, conversation.remoteDisplayName)
                },
                onDeleteThread = onDeleteThread,
                onLongPressMessage = { item ->
                    threadState = reduceThreadUiState(
                        threadState,
                        ThreadUiEvent.MessageLongPressed(messageId = item.id, stableKey = item.stableKey)
                    )
                },
                onTapMessage = { item ->
                    if (item.id.startsWith("mms:") && item.id.endsWith(":pending")) {
                        Thread {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder.retryPictureDownload(context, item.id)
                        }.start()
                    } else if (app.providerMessages.pictures(item.id).any { !it.isReady }) {
                        app.providerMessages.retryPictures(item.id)
                    }
                },
                picturesOf = { item -> remember(pictureRevision, item.id) { app.providerMessages.pictures(item.id) } },
                onRetryMessage = retry@{ item ->
                    if (ProviderMessageService.isOutgoing(item.id)) {
                        app.providerMessages.retry(item.id)
                        return@retry
                    }
                    if (isCarrier) {
                        // The new attempt replaces the failed bubble.
                        if (!org.evensteven.phone.sms.CarrierSmsHistoryHolder.takeFailed(context, item.id)) return@retry
                    } else {
                        onDeleteMessage(item.id)
                    }
                    val res = onSend(
                        conversation.accountId,
                        conversation.remoteAddress,
                        item.body,
                        conversation.remoteDisplayName
                    )
                    threadState = reduceThreadUiState(
                        threadState,
                        ThreadUiEvent.SendOutcomeReceived(
                            outcome = res.toSendOutcome(),
                            clearDraftOnSuccess = false
                        )
                    )
                }
            )

            if (conversation.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS) {
                val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
                ) { picked ->
                    if (picked != null) {
                        val words = effectiveState.draftForSendOrNull().orEmpty()
                        val sub = conversation.accountId.removePrefix("carrier:").toIntOrNull() ?: -1
                        Thread {
                            val sent = org.evensteven.phone.sms.CarrierSmsHistoryHolder.sendPicture(
                                context, sub, conversation.remoteAddress, picked, words,
                            )
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                if (sent) {
                                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(""))
                                } else {
                                    val notSent = context.getString(R.string.messages_mms_picture_not_sent)
                                    Toast.makeText(context, notSent, Toast.LENGTH_SHORT).show()
                                    EvenStevenEvents.text(kind = "toast", text = notSent)
                                }
                            }
                        }.start()
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("messages_add_picture"),
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
            }

            if (conversation.transport != org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS &&
                app.providerMessages.isReady(conversation.accountId)
            ) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                val pick = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
                ) { picked ->
                    if (picked != null) {
                        val words = effectiveState.draftForSendOrNull().orEmpty()
                        scope.launch {
                            val picture = withContext(Dispatchers.IO) { readPictureForSending(context, picked) }
                            val res = app.callCoordinator.sendPictures(
                                conversation.accountId, conversation.remoteAddress, words,
                                conversation.remoteDisplayName, listOfNotNull(picture),
                            )
                            threadState = reduceThreadUiState(
                                threadState,
                                ThreadUiEvent.SendOutcomeReceived(outcome = res.toSendOutcome(), clearDraftOnSuccess = true),
                            )
                        }
                    }
                }
                androidx.compose.material3.TextButton(
                    onClick = {
                        pick.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("line_messages_add_picture"),
                ) { androidx.compose.material3.Text(stringResource(R.string.messages_mms_add_picture)) }
            }

            MessageComposer(
                state = effectiveState,
                onDraftChanged = { text ->
                    threadState = reduceThreadUiState(threadState, ThreadUiEvent.DraftChanged(text))
                },
                onSend = {
                    val text = effectiveState.draftForSendOrNull()
                    if (text != null) {
                        val res = onSend(
                            conversation.accountId,
                            conversation.remoteAddress,
                            text,
                            conversation.remoteDisplayName
                        )
                        threadState = reduceThreadUiState(
                            threadState,
                            ThreadUiEvent.SendOutcomeReceived(
                                outcome = res.toSendOutcome(),
                                clearDraftOnSuccess = true
                            )
                        )
                    }
                }
            )
        }
    }

    resolveActionMessage(messageItems, threadState)?.let { selected ->
        MessageActionDialog(
            item = selected,
            onCopy = { item ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("SIP Message", item.body))
                val copied = context.getString(R.string.messages_copied)
                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                EvenStevenEvents.text(kind = "toast", text = copied)
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            },
            onDelete = { item ->
                onDeleteMessage(item.id)
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            },
            onDismiss = {
                threadState = reduceThreadUiState(threadState, ThreadUiEvent.ActionDismissed)
            }
        )
    }
}

@Composable
fun NewSipMessageDialog(
    sipAccounts: List<SipAccount>,
    sipStatuses: Map<String, AccountStatus>,
    initialTarget: String = "",
    carrierOptions: List<AccountOptionUi> = emptyList(),
    onSend: (accountId: String, target: String, body: String) -> VoipMessageSendResult,
    onDismiss: () -> Unit
) {
    val defaultId = remember(sipAccounts, sipStatuses) { defaultAccountId(sipAccounts, sipStatuses) }

    var uiState by remember {
        mutableStateOf(initialNewMessageUiState(sipAccounts, sipStatuses, initialTarget))
    }
    // Original: target was remember(initialTarget) — reset on change, other fields kept.
    LaunchedEffect(initialTarget) {
        uiState = uiState.copy(target = initialTarget)
    }
    // Original: selected account was remember(defaultAccountId) — reset when the
    // default changes, target/body/error kept.
    LaunchedEffect(defaultId) {
        if (uiState.selectedAccountId != defaultId) {
            uiState = uiState.copy(
                selectedAccountId = defaultId,
                selectedRegistration = accountRegistrationKind(sipStatuses, defaultId)
            )
        }
    }

    // Registration resolved fresh each composition, as the original derived it.
    // Carrier (SIM) options have no SIP registration: the role gate at send
    // time is authoritative, so they present as REGISTERED for canSend.
    val effectiveState = uiState.copy(
        selectedRegistration = if (uiState.selectedAccountId.startsWith("carrier:")) {
            RegistrationKind.REGISTERED
        } else {
            accountRegistrationKind(sipStatuses, uiState.selectedAccountId)
        }
    )
    val accountOptions = remember(sipAccounts, sipStatuses, uiState.selectedAccountId, carrierOptions) {
        sipAccounts.toEnabledAccountOptions(sipStatuses, selectedAccountId = uiState.selectedAccountId) +
            carrierOptions.map { it.copy(isSelected = it.id == uiState.selectedAccountId) }
    }

    val selectedRegState = sipStatuses[effectiveState.selectedAccountId]?.state
        ?: RegistrationState.UNREGISTERED
    val selectedLabel = accountOptions.firstOrNull { it.id == effectiveState.selectedAccountId }?.label
        ?: "SIP"
    val offlineWarning = stringResource(
        R.string.route_err_sip_offline,
        selectedLabel,
        stringResource(selectedRegState.labelRes)
    )

    NewMessageDialogUi(
        state = effectiveState,
        accountOptions = accountOptions,
        offlineWarningText = if (effectiveState.showOfflineWarning) offlineWarning else null,
        onEvent = { event ->
            uiState = reduceNewMessageUiState(uiState, event)
        },
        onSendClick = {
            val payload = effectiveState.sendPayloadOrNull()
            if (payload != null) {
                when (val res = onSend(payload.accountId, payload.target, payload.body)) {
                    is VoipMessageSendResult.Dispatched -> onDismiss()
                    is VoipMessageSendResult.Failed ->
                        uiState = reduceNewMessageUiState(uiState, NewMessageUiEvent.SendFailed(res.reason))
                }
            }
        },
        onDismiss = onDismiss
    )
}
