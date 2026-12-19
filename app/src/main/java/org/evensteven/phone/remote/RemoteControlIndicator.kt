package org.evensteven.phone.remote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.remotecontrol.RemoteControlSessionIndicatorState
import org.evensteven.remotecontrol.RemoteControlTransport

/**
 * #489 W4 non-dismissable REMOTE CONTROL banner.
 *
 * Visible only while a session is active (see
 * [RemoteControlSessionManager.isBannerVisible]). Tapping it ends the
 * session immediately (kill switch). The banner is in-layout (topBar),
 * not a system overlay window, so it needs no SYSTEM_ALERT_WINDOW
 * permission and is captured by the seen-export semantics tree.
 */
@Composable
fun RemoteControlIndicatorBanner(
    state: RemoteControlSessionIndicatorState,
    onTapToEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.indicatorRequired || state.activeSessionCount == 0) return

    val bannerCd = stringResource(R.string.remote_control_banner_cd)
    Surface(
        color = MaterialTheme.colorScheme.error,
        contentColor = MaterialTheme.colorScheme.onError,
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .testTag(REMOTE_CONTROL_INDICATOR_TAG)
            .semantics { contentDescription = bannerCd }
            .clickable { onTapToEnd() }
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.remote_control_banner),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(
                    R.string.remote_control_banner_subtitle,
                    transportLabel(state.activeTransports)
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.remote_control_banner_tap_to_end),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

private fun transportLabel(transports: Set<RemoteControlTransport>): String = when {
    transports.contains(RemoteControlTransport.TSNET) &&
        transports.contains(RemoteControlTransport.ADB_LOOPBACK) -> "ADB + tailnet"
    transports.contains(RemoteControlTransport.TSNET) -> "tailnet"
    transports.contains(RemoteControlTransport.ADB_LOOPBACK) -> "ADB (loopback)"
    else -> ""
}

const val REMOTE_CONTROL_INDICATOR_TAG = "remote_control_indicator"
