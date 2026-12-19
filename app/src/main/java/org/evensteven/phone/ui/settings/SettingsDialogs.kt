package org.evensteven.phone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.R
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.UnifiedPushProtocol

// ---------- SIM rename ----------

@Composable
internal fun SimRenameDialog(
    sim: SimLineDescriptor,
    onRenameSim: (CallLineId.Sim, String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(sim.id) { mutableStateOf(sim.customName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sim_rename_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = sim.systemLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.sim_rename_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                onRenameSim(sim.id, text)
                onDismiss()
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (sim.customName.isNotBlank()) {
                    TextButton(onClick = {
                        onRenameSim(sim.id, "")
                        onDismiss()
                    }) {
                        Text(stringResource(R.string.reset))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    )
}

// ---------- Strict emergency disable confirmation ----------

@Composable
internal fun EmergencyDisableDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text(stringResource(R.string.emergency_disable_warning_title)) },
        text = { Text(stringResource(R.string.emergency_disable_warning_body)) },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                onClick = onConfirm
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

// ---------- Embedded Tailscale configuration ----------

@Composable
internal fun EmbeddedTailscaleConfigDialog(
    initialHostname: String,
    initialAuthKey: String,
    initialControlUrl: String,
    isRunning: Boolean,
    onSave: (hostname: String, authKey: String, controlUrl: String) -> Unit,
    onLogout: () -> Unit,
    onDismiss: () -> Unit
) {
    var hostname by remember { mutableStateOf(initialHostname) }
    var authKey by remember { mutableStateOf(initialAuthKey) }
    var controlUrl by remember { mutableStateOf(initialControlUrl) }
    var showKey by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ts_embedded_config_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = hostname,
                    onValueChange = { hostname = it },
                    label = { Text(stringResource(R.string.ts_embedded_hostname_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = authKey,
                    onValueChange = { authKey = it },
                    label = { Text(stringResource(R.string.ts_embedded_auth_key_hint)) },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = stringResource(if (showKey) R.string.hide_password else R.string.show_password)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = controlUrl,
                    onValueChange = { controlUrl = it },
                    label = { Text(stringResource(R.string.ts_embedded_control_url_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(hostname, authKey, controlUrl)
                onDismiss()
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row {
                if (isRunning) {
                    TextButton(onClick = {
                        onLogout()
                        onDismiss()
                    }) {
                        Text(
                            stringResource(R.string.ts_embedded_logout),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    )
}

// ---------- UnifiedPush / Direct ntfy configuration ----------

/** Immutable result of the push-config dialog; the sheet owns all repository writes. */
internal data class PushConfigSave(
    val mode: PushMode,
    val selectedDistributor: String,
    val ntfyServer: String,
    val ntfyTopic: String,
    val ntfyToken: String,
    val rfc8599Enabled: Boolean,
    val webPushEncrypted: Boolean
)

@Composable
internal fun PushConfigDialog(
    initialMode: PushMode,
    initialDistributorPackage: String,
    initialUnifiedEndpoint: String,
    initialNtfyServerUrl: String,
    initialNtfyTopic: String,
    initialNtfyToken: String,
    initialRfc8599Enabled: Boolean,
    initialWebPushEncrypted: Boolean,
    shareableEndpointProvider: (mode: PushMode, previewEndpoint: String, webPush: Boolean) -> String,
    onSave: (PushConfigSave) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val distributors = remember { UnifiedPushProtocol.discoverDistributors(context) }
    var mode by remember { mutableStateOf(initialMode) }
    var selectedDistributor by remember {
        mutableStateOf(
            initialDistributorPackage.ifBlank {
                distributors.firstOrNull()?.packageName.orEmpty()
            }
        )
    }
    var ntfyServer by remember { mutableStateOf(initialNtfyServerUrl.ifBlank { "https://ntfy.sh" }) }
    var ntfyTopic by remember {
        mutableStateOf(
            initialNtfyTopic.ifBlank { PushConfigHelper.generateRandomTopic() }
        )
    }
    var ntfyToken by remember { mutableStateOf(initialNtfyToken) }
    var showNtfyToken by remember { mutableStateOf(false) }
    var rfc8599 by remember { mutableStateOf(initialRfc8599Enabled) }
    var webPush by remember { mutableStateOf(initialWebPushEncrypted) }

    val previewEndpoint = pushPreviewEndpoint(mode, initialUnifiedEndpoint, ntfyServer, ntfyTopic)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.push_config_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.push_config_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mode == PushMode.UNIFIED_PUSH,
                        onClick = { mode = PushMode.UNIFIED_PUSH },
                        label = { Text(stringResource(R.string.push_mode_unified)) }
                    )
                    FilterChip(
                        selected = mode == PushMode.DIRECT_NTFY,
                        onClick = { mode = PushMode.DIRECT_NTFY },
                        label = { Text(stringResource(R.string.push_mode_direct_ntfy)) }
                    )
                }

                if (mode == PushMode.UNIFIED_PUSH) {
                    Text(
                        text = stringResource(R.string.push_distributor_label),
                        style = MaterialTheme.typography.labelMedium
                    )
                    if (distributors.isEmpty()) {
                        Text(
                            text = stringResource(R.string.push_no_distributors),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            distributors.forEach { dist ->
                                FilterChip(
                                    selected = selectedDistributor == dist.packageName,
                                    onClick = { selectedDistributor = dist.packageName },
                                    label = { Text(dist.label, maxLines = 1) }
                                )
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = ntfyServer,
                        onValueChange = { ntfyServer = it },
                        label = { Text(stringResource(R.string.push_ntfy_server_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = ntfyTopic,
                        onValueChange = { ntfyTopic = PushConfigHelper.sanitizeNtfyTopic(it) },
                        label = { Text(stringResource(R.string.push_ntfy_topic_hint)) },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = { ntfyTopic = PushConfigHelper.generateRandomTopic() }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.generate_topic_button))
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = ntfyToken,
                        onValueChange = { ntfyToken = it },
                        label = { Text(stringResource(R.string.push_ntfy_token_hint)) },
                        singleLine = true,
                        visualTransformation = if (showNtfyToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showNtfyToken = !showNtfyToken }) {
                                Icon(
                                    imageVector = if (showNtfyToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = stringResource(if (showNtfyToken) R.string.hide_password else R.string.show_password)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (previewEndpoint.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = previewEndpoint,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    textDirection = TextDirection.Ltr
                                ),
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                            )
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val shared = shareableEndpointProvider(mode, previewEndpoint, webPush)
                                    cm.setPrimaryClip(ClipData.newPlainText("Push Endpoint", shared))
                                    Toast.makeText(context, R.string.push_endpoint_copied, Toast.LENGTH_SHORT).show()
                                    EvenStevenEvents.text(
                                        kind = "toast",
                                        text = context.getString(R.string.push_endpoint_copied)
                                    )
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.push_copy_endpoint), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                SettingsSwitchRow(
                    title = stringResource(R.string.push_rfc8599_title),
                    subtitle = stringResource(R.string.push_rfc8599_subtitle),
                    checked = rfc8599,
                    onCheckedChange = { rfc8599 = it }
                )

                if (mode == PushMode.UNIFIED_PUSH) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.push_webpush_title),
                        subtitle = stringResource(R.string.push_webpush_subtitle),
                        checked = webPush,
                        onCheckedChange = { webPush = it }
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    PushConfigSave(
                        mode = mode,
                        selectedDistributor = selectedDistributor,
                        ntfyServer = ntfyServer,
                        ntfyTopic = ntfyTopic,
                        ntfyToken = ntfyToken,
                        rfc8599Enabled = rfc8599,
                        webPushEncrypted = webPush
                    )
                )
                onDismiss()
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

// ---------- FAQ ----------

@Composable
internal fun FaqDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.faq_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SettingsFaqEntry(R.string.faq_q1, R.string.faq_a1)
                SettingsFaqEntry(R.string.faq_q2, R.string.faq_a2)
                SettingsFaqEntry(R.string.faq_q3, R.string.faq_a3)
                SettingsFaqEntry(R.string.faq_q4, R.string.faq_a4)
                SettingsFaqEntry(R.string.faq_q5, R.string.faq_a5)
                SettingsFaqEntry(R.string.faq_q6, R.string.faq_a6)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

// ---------- Privacy notice ----------

/** Public source of truth for the privacy policy (owner decision 2026-12-18). */
private const val PRIVACY_POLICY_URL = "https://www.aitokenfurnace.com/projects/evensteven/privacy/"

/**
 * In-app privacy notice. The body is an English-source raw asset
 * (`res/raw/privacy_notice.txt`, copied verbatim from
 * `docs/PRIVACY-NOTICE-DRAFT.md` and mirroring the public policy at
 * [PRIVACY_POLICY_URL]); the Open button opens that public page in the
 * browser. Localized copies of the body are deferred; the dialog
 * title/row label reuse the existing [R.string.privacy_policy] translation.
 */
@Composable
internal fun PrivacyNoticeDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val noticeText = remember(context) {
        context.resources.openRawResource(R.raw.privacy_notice)
            .bufferedReader()
            .use { it.readText() }
            .trimEnd()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.privacy_policy)) },
        text = {
            Text(
                text = noticeText,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.verticalScroll(rememberScrollState())
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val opened = runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                        true
                    }.getOrDefault(false)
                    if (!opened) {
                        Toast.makeText(context, R.string.privacy_unavailable, Toast.LENGTH_SHORT).show()
                        EvenStevenEvents.text(
                            kind = "toast",
                            text = context.getString(R.string.privacy_unavailable)
                        )
                    }
                }
            ) {
                Text(stringResource(R.string.tailscale_open))
            }
        }
    )
}

// ---------- SIP log panel (subscribes to flows only when composed/expanded) ----------

@Composable
internal fun SipLogPanel(
    sipLogsFlow: StateFlow<List<String>>,
    sipLoggingEnabledFlow: StateFlow<Boolean>,
    onSetSipLoggingEnabled: (Boolean) -> Unit,
    onClearSipLogs: () -> Unit
) {
    val context = LocalContext.current
    val sipLogs by sipLogsFlow.collectAsState()
    val loggingEnabled by sipLoggingEnabledFlow.collectAsState()
    val lines = remember(sipLogs) { if (sipLogs.isEmpty()) listOf("—") else sipLogs.asReversed() }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Hoisted: stringResource is @Composable and cannot run
                    // inside the (non-inline) Modifier.semantics lambda.
                    val sipLogTitle = stringResource(R.string.sip_log_toggle)
                    Text(
                        text = sipLogTitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = loggingEnabled,
                        onCheckedChange = onSetSipLoggingEnabled,
                        modifier = Modifier.semantics {
                            contentDescription = sipLogTitle
                        }
                    )
                }
                if (sipLogs.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = onClearSipLogs,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.sip_log_clear), style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = {
                                val header = "EvenSteven ${org.evensteven.phone.BuildConfig.VERSION_NAME} (API ${Build.VERSION.SDK_INT})"
                                val payload = (listOf(header) + sipLogs).joinToString("\n")
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("EvenSteven SIP Log", payload))
                                Toast.makeText(context, R.string.sip_log_copied, Toast.LENGTH_SHORT).show()
                                EvenStevenEvents.text(
                                    kind = "toast",
                                    text = context.getString(R.string.sip_log_copied)
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.sip_log_copy), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            lines.forEach { logLine ->
                Text(
                    text = logLine,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
