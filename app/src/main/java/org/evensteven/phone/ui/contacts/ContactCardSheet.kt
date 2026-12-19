package org.evensteven.phone.ui.contacts

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Message
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.ui.CallHistoryIndicator
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.model.labelRes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactCardSheet(
    contact: DeviceContact,
    lines: AvailableLinesSnapshot,
    recentHistory: List<UnifiedCallRecord>,
    onCallDefault: () -> Unit,
    onCallViaLine: (CallLineId) -> Unit,
    onOpenInDialpad: () -> Unit,
    onAddToFavorites: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val dateFormat = remember { SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault()) }

    // Pure presentation state: history lookup, line options and edit mode are
    // derived without Android/Compose (see ContactCardPresentation). Platform
    // effects (intents, clipboard, photo IO, toasts) stay below at this boundary.
    val uiState = remember(contact, lines, recentHistory) {
        ContactCardPresentation.from(contact, lines, recentHistory)
    }
    val editAction = remember(contact) { ContactActionMapping.editAction(contact) }

    val photoBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = contact.photoUri) {
        value = withContext(Dispatchers.IO) {
            if (!uiState.hasPhotoUri) null else contact.photoUri?.let { uriStr ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.asImageBitmap()
                    }
                }.getOrNull()
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Avatar
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(88.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val bmp = photoBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Text(
                            text = uiState.initialChar,
                            // Typography token (a11y fixed-font-size rule):
                            // bodyLarge.copy preserves the previous 36.sp
                            // glyph size and Medium weight exactly.
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontSize = 36.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Text(
                text = uiState.displayName,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(4.dp))

            Text(
                text = uiState.displayNumber,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(10.dp))

            val isEdit = uiState.editMode == ContactEditMode.EDIT_EXISTING
            FilledTonalButton(
                onClick = {
                    val intent = when (val action = editAction) {
                        is ContactEditAction.EditExisting -> {
                            val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, action.contactId)
                            Intent(Intent.ACTION_EDIT).apply {
                                setDataAndType(uri, ContactsContract.Contacts.CONTENT_ITEM_TYPE)
                                putExtra("finishActivityOnSaveCompleted", true)
                            }
                        }
                        is ContactEditAction.AddNew -> {
                            Intent(ContactsContract.Intents.Insert.ACTION).apply {
                                type = ContactsContract.RawContacts.CONTENT_TYPE
                                putExtra(ContactsContract.Intents.Insert.PHONE, action.phone)
                                action.name?.let { putExtra(ContactsContract.Intents.Insert.NAME, it) }
                                putExtra("finishActivityOnSaveCompleted", true)
                            }
                        }
                    }
                    runCatching { context.startActivity(intent) }
                }
            ) {
                Icon(
                    imageVector = if (isEdit) Icons.Rounded.Edit else Icons.Rounded.PersonAdd,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (isEdit) R.string.contact_action_edit else R.string.contact_action_add
                    )
                )
            }

            Spacer(Modifier.height(16.dp))

            // Quick Action Row: Call / SMS / Dialpad / Copy / Favorite
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ContactActionCircle(
                    icon = Icons.Rounded.Call,
                    label = stringResource(R.string.call),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    onClick = onCallDefault
                )
                ContactActionCircle(
                    icon = Icons.AutoMirrored.Rounded.Message,
                    label = stringResource(R.string.contact_action_sms),
                    onClick = {
                        runCatching {
                            val sms = ContactActionMapping.smsAction(contact)
                            val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(sms.number)}"))
                            context.startActivity(smsIntent)
                        }
                    }
                )
                ContactActionCircle(
                    icon = Icons.Rounded.Dialpad,
                    label = stringResource(R.string.dialpad_desc),
                    onClick = onOpenInDialpad
                )
                ContactActionCircle(
                    icon = Icons.Rounded.ContentCopy,
                    label = stringResource(R.string.contact_action_copy),
                    onClick = {
                        val copy = ContactActionMapping.copyAction(contact)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText(copy.label, copy.number))
                        val copied = context.getString(R.string.contact_number_copied)
                        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                        EvenStevenEvents.text(kind = "toast", text = copied)
                    }
                )
                ContactActionCircle(
                    icon = Icons.Rounded.StarBorder,
                    label = stringResource(R.string.tab_favorites),
                    onClick = {
                        onAddToFavorites()
                        val added = context.getString(R.string.add_to_favorites)
                        Toast.makeText(context, added, Toast.LENGTH_SHORT).show()
                        EvenStevenEvents.text(kind = "toast", text = added)
                    }
                )
            }

            // Direct Call via Specific Line (SIM / SIP)
            if (uiState.showLineSection) {
                Spacer(Modifier.height(20.dp))
                HorizontalDivider()
                Spacer(Modifier.height(14.dp))

                Text(
                    text = stringResource(R.string.contact_call_via_section),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.lineOptions.filter { it.kind == ContactLineKind.SIM }.forEach { sim ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onCallViaLine(sim.lineId) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.SimCard,
                                    contentDescription = null,
                                    tint = Color(0xFF1E8E3E),
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sim.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    sim.subtitle?.let { phoneNumber ->
                                        Text(
                                            text = phoneNumber,
                                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Icon(
                                    Icons.Rounded.Call,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    uiState.lineOptions.filter { it.kind == ContactLineKind.SIP }.forEach { sip ->
                        val dotColor = when (sip.registrationState) {
                            RegistrationState.REGISTERED -> Color(0xFF34A853)
                            RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                            RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                            RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                            null -> MaterialTheme.colorScheme.outline
                        }
                        val registrationLabel = sip.registrationState?.let { stringResource(it.labelRes) }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onCallViaLine(sip.lineId) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.AlternateEmail,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = sip.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (registrationLabel != null) "${sip.sipAddress.orEmpty()} • $registrationLabel" else sip.sipAddress.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Spacer(Modifier.width(10.dp))
                                Icon(
                                    Icons.Rounded.Call,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Recent calls with this contact
            if (uiState.history.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.tab_recents),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                uiState.history.forEach { entry ->
                    val rec = entry.record
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CallHistoryIndicator(rec.direction, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${rec.lineLabel} • ${dateFormat.format(Date(rec.timestampMs))}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (entry.showDuration) {
                            Text(
                                text = "${rec.durationSec}s",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContactActionCircle(
    icon: ImageVector,
    label: String,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(62.dp)
    ) {
        Surface(
            shape = CircleShape,
            color = containerColor,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = label, tint = contentColor, modifier = Modifier.size(22.dp))
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
