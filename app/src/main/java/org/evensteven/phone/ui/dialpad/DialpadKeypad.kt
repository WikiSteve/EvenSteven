package org.evensteven.phone.ui.dialpad

import android.media.ToneGenerator
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.evensteven.phone.model.DialpadSkin

/**
 * Maps the pure [DialTone] spec to the Android DTMF tone constant.
 * The only place Android tone constants are touched; [DIAL_KEY_ROWS] stays pure JVM.
 */
internal fun dialToneConstant(tone: DialTone): Int = when (tone) {
    DialTone.DTMF_0 -> ToneGenerator.TONE_DTMF_0
    DialTone.DTMF_1 -> ToneGenerator.TONE_DTMF_1
    DialTone.DTMF_2 -> ToneGenerator.TONE_DTMF_2
    DialTone.DTMF_3 -> ToneGenerator.TONE_DTMF_3
    DialTone.DTMF_4 -> ToneGenerator.TONE_DTMF_4
    DialTone.DTMF_5 -> ToneGenerator.TONE_DTMF_5
    DialTone.DTMF_6 -> ToneGenerator.TONE_DTMF_6
    DialTone.DTMF_7 -> ToneGenerator.TONE_DTMF_7
    DialTone.DTMF_8 -> ToneGenerator.TONE_DTMF_8
    DialTone.DTMF_9 -> ToneGenerator.TONE_DTMF_9
    DialTone.DTMF_STAR -> ToneGenerator.TONE_DTMF_S
    DialTone.DTMF_POUND -> ToneGenerator.TONE_DTMF_P
}

/**
 * Responsive 3x4 keypad styled by the active [DialpadSkin].
 * Rendering only: key taps/long-presses are reported to the caller, DTMF tones are
 * started by the wiring layer via [dialToneConstant].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DialpadKeypadRows(
    skin: DialpadSkin,
    onKeyTap: (DialKeySpec) -> Unit,
    onKeyLongPress: (DialKeySpec) -> Unit,
    modifier: Modifier = Modifier
) {
    val rowSpacing = when (skin) {
        DialpadSkin.MINIMAL_FLAT -> 4.dp
        DialpadSkin.CLASSIC_CIRCLES -> 12.dp
        else -> 10.dp
    }
    Column(
        verticalArrangement = Arrangement.spacedBy(rowSpacing),
        modifier = modifier.fillMaxWidth()
    ) {
        DIAL_KEY_ROWS.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                row.forEach { key ->
                    DialpadKey(
                        key = key,
                        skin = skin,
                        onTap = { onKeyTap(key) },
                        onLongPress = { onKeyLongPress(key) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RowScope.DialpadKey(
    key: DialKeySpec,
    skin: DialpadSkin,
    onTap: () -> Unit,
    onLongPress: () -> Unit
) {
    when (skin) {
        DialpadSkin.MINIMAL_FLAT -> {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .combinedClickable(onClick = onTap, onLongClick = onLongPress)
                    .testTag(dialpadKeyTag(key.digit))
            ) {
                DialKeyLabel(
                    key = key,
                    digitStyle = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp),
                    lettersStyle = MaterialTheme.typography.labelSmall.copy(
                        letterSpacing = 1.1.sp,
                        fontSize = 9.sp
                    )
                )
            }
        }

        DialpadSkin.CLASSIC_CIRCLES -> {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.weight(1f)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .combinedClickable(onClick = onTap, onLongClick = onLongPress)
                    .testTag(dialpadKeyTag(key.digit))
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        DialKeyLabel(
                            key = key,
                            digitStyle = MaterialTheme.typography.headlineMedium,
                            lettersStyle = MaterialTheme.typography.labelSmall.copy(
                                letterSpacing = 1.0.sp,
                                fontSize = 9.sp
                            )
                        )
                    }
                }
            }
        }

        DialpadSkin.OUTLINE_OLED -> {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Transparent,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(58.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .combinedClickable(onClick = onTap, onLongClick = onLongPress)
                    .testTag(dialpadKeyTag(key.digit))
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    DialKeyLabel(
                        key = key,
                        digitStyle = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Medium
                        ),
                        lettersStyle = MaterialTheme.typography.labelSmall.copy(
                            letterSpacing = 1.2.sp,
                            fontSize = 10.sp
                        )
                    )
                }
            }
        }

        DialpadSkin.MATERIAL_PILLS -> {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .weight(1f)
                    .height(60.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .combinedClickable(onClick = onTap, onLongClick = onLongPress)
                    .testTag(dialpadKeyTag(key.digit))
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    DialKeyLabel(
                        key = key,
                        digitStyle = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Medium
                        ),
                        lettersStyle = MaterialTheme.typography.labelSmall.copy(
                            letterSpacing = 1.2.sp,
                            fontSize = 10.sp
                        )
                    )
                }
            }
        }
    }
}

/** #489 catalog dialpad key ids: dialpad_key_<digit|star|pound>. */
private fun dialpadKeyTag(digit: String): String = when (digit) {
    "*" -> "dialpad_key_star"
    "#" -> "dialpad_key_pound"
    else -> "dialpad_key_$digit"
}

@Composable
private fun DialKeyLabel(
    key: DialKeySpec,
    digitStyle: TextStyle,
    lettersStyle: TextStyle
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = key.digit,
            style = digitStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (key.letters.isNotEmpty()) {
            Text(
                text = key.letters,
                style = lettersStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
