package uk.org.openseizuredetector.presentation

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.ToggleChipDefaults
import kotlinx.coroutines.delay
import uk.org.openseizuredetector.presentation.theme.OpenSeizureDetectorWatchTheme
import uk.org.openseizuredetector.service.AlarmStates
import uk.org.openseizuredetector.service.SensorDataService
import uk.org.openseizuredetector.service.WatchUiState
import java.util.Locale

@Composable
fun OsdApp(service: SensorDataService?) {
    OpenSeizureDetectorWatchTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colors.background)
        ) {
            if (service == null) {
                Text(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.Center),
                    textAlign = TextAlign.Center,
                    text = "Starting…"
                )
            } else {
                val state by service.uiState.collectAsState()
                OsdScreen(
                    state = state,
                    onPause = service::requestPauseAlarms,
                    onCancelPause = service::cancelPause,
                    onDismiss = service::dismissAlarm,
                    onVibrateOnLinkLossChange = service::setVibrateOnLinkLoss,
                )
            }
            TimeText()
        }
    }
}

@Composable
private fun OsdScreen(
    state: WatchUiState,
    onPause: (Long) -> Unit,
    onCancelPause: () -> Unit,
    onDismiss: () -> Unit,
    onVibrateOnLinkLossChange: (Boolean) -> Unit,
) {
    // Ticking clock so the pause countdown updates once a second. Elapsed realtime, like
    // the service's deadlines, so a wall-clock step does not move the countdowns.
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state.pausedUntilElapsedMs) {
        while (state.pausedUntilElapsedMs > SystemClock.elapsedRealtime()) {
            now = SystemClock.elapsedRealtime()
            delay(1000)
        }
        now = SystemClock.elapsedRealtime()
    }
    // ... and the "NO PHONE m:ss" link-loss duration
    LaunchedEffect(state.phoneConnected, state.lastAlarmStateAtElapsedMs) {
        while (!state.phoneConnected) {
            now = SystemClock.elapsedRealtime()
            delay(1000)
        }
        now = SystemClock.elapsedRealtime()
    }
    val paused = state.pausedUntilElapsedMs > now

    ScalingLazyColumn(modifier = Modifier.fillMaxSize()) {
        item { StatusBanner(state, now) }

        item {
            Text(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colors.onBackground,
                text = buildString {
                    append("♥ ")
                    append(if (state.heartRate > 0) "${state.heartRate} bpm" else "--")
                    append("   🔋 ")
                    append(if (state.batteryPc >= 0) "${state.batteryPc}%" else "--")
                }
            )
        }

        item { LatencyText(state) }

        if (state.alarmState in AlarmStates.ALARMING || state.alarmState == AlarmStates.WARNING) {
            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    colors = ChipDefaults.primaryChipColors(
                        backgroundColor = Color(0xFFC62828),
                        contentColor = Color.White,
                    ),
                    label = {
                        Text(
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                            fontWeight = FontWeight.Bold,
                            text = "DISMISS\nFALSE ALARM"
                        )
                    },
                    onClick = onDismiss,
                )
            }
        }

        if (!state.audibleAlarmEnabled || state.vibrateOnlyAlerts || !state.audibleWarningEnabled) {
            item {
                Text(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    textAlign = TextAlign.Center,
                    color = Color(0xFFFFA000),
                    text = alertSettingsStatus(state)
                )
            }
        }

        item {
            Chip(
                modifier = Modifier.fillMaxWidth(),
                colors = ChipDefaults.secondaryChipColors(),
                label = {
                    Text(
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                        text = if (paused) {
                            // "watch only": the phone has not confirmed the mute, so it may
                            // still alarm (e.g. a phone app without watch-mute support)
                            val scope = if (state.pauseIsWatchOnly) " (watch only)" else ""
                            "Paused ${formatCountdown(state.pausedUntilElapsedMs - now)}$scope\nTap to resume"
                        } else {
                            "Mute alarms 10m"
                        }
                    )
                },
                onClick = if (paused) onCancelPause else {
                    { onPause(SensorDataService.PAUSE_10_MIN_SECONDS) }
                },
            )
        }

        if (!paused) {
            item {
                Chip(
                    modifier = Modifier.fillMaxWidth(),
                    colors = ChipDefaults.secondaryChipColors(),
                    label = {
                        Text(
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                            text = "Mute alarms 30m"
                        )
                    },
                    onClick = { onPause(SensorDataService.PAUSE_30_MIN_SECONDS) },
                )
            }
        }

        item {
            ToggleChip(
                modifier = Modifier.fillMaxWidth(),
                checked = state.vibrateOnLinkLoss,
                onCheckedChange = onVibrateOnLinkLossChange,
                colors = ToggleChipDefaults.toggleChipColors(),
                label = { Text("Vibrate if link lost") },
                toggleControl = { Switch(checked = state.vibrateOnLinkLoss) },
            )
        }
    }
}

@Composable
private fun LatencyText(state: WatchUiState) {
    val latencyMs = state.lastAlarmLatencyMs
    val ageMs = state.lastAlarmStateAgeMs
    val color = when {
        latencyMs >= 120_000 || ageMs >= 120_000 -> Color(0xFFC62828)
        latencyMs >= 30_000 || ageMs >= 30_000 -> Color(0xFFFFA000)
        else -> MaterialTheme.colors.onBackground
    }
    Text(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        textAlign = TextAlign.Center,
        color = color,
        text = buildString {
            append("Delay ")
            append(formatDuration(latencyMs))
            append("   Age ")
            append(formatDuration(ageMs))
        }
    )
}

@Composable
private fun StatusBanner(state: WatchUiState, now: Long) {
    val isFault = state.phoneConnected &&
            (state.alarmState == AlarmStates.FAULT || state.alarmState == AlarmStates.NETFAULT)
    val (color, label) = when {
        !state.phoneConnected -> Color(0xFF616161) to noPhoneLabel(state, now)
        state.alarmState in AlarmStates.ALARMING -> Color(0xFFC62828) to stateLabel(state)
        state.alarmState == AlarmStates.WARNING -> Color(0xFFFFA000) to stateLabel(state)
        state.alarmState == AlarmStates.MUTE -> Color(0xFF1565C0) to stateLabel(state)
        state.alarmState == AlarmStates.OK -> Color(0xFF2E7D32) to stateLabel(state)
        state.alarmState == AlarmStates.FAULT ||
                state.alarmState == AlarmStates.NETFAULT -> Color(0xFFEF6C00) to faultLabel(state)
        else -> Color(0xFF616161) to "WAITING…"
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(color)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            text = label,
            // The phone's fault phrase is unbounded: state name plus one ellipsised line
            maxLines = if (isFault) 2 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun stateLabel(state: WatchUiState): String =
    state.alarmPhrase.ifBlank { AlarmStates.name(state.alarmState) }

/** "NO PHONE" plus the time since the last message from the phone, if there was one. */
private fun noPhoneLabel(state: WatchUiState, now: Long): String =
    if (state.lastAlarmStateAtElapsedMs > 0) {
        "NO PHONE ${formatCountdown(now - state.lastAlarmStateAtElapsedMs)}"
    } else {
        "NO PHONE"
    }

/** FAULT / NET FAULT, with the phone's alarm_phrase underneath when it says more. */
private fun faultLabel(state: WatchUiState): String {
    val name = AlarmStates.name(state.alarmState)
    val phrase = state.alarmPhrase.trim()
    return if (phrase.isEmpty() || phrase.equals(name, ignoreCase = true)) name else "$name\n$phrase"
}

private fun alertSettingsStatus(state: WatchUiState): String = buildList {
    if (!state.audibleAlarmEnabled) {
        add("Alarm alerts disabled")
    } else if (state.vibrateOnlyAlerts) {
        add("Alerts: vibrate only")
    }
    if (!state.audibleWarningEnabled) add("Warning alerts disabled")
}.joinToString("\n")

private fun formatCountdown(millis: Long): String {
    val totalSec = (millis / 1000).coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d", totalSec / 60, totalSec % 60)
}

private fun formatDuration(millis: Long): String {
    if (millis < 0) return "--"
    if (millis < 1000) return "${millis}ms"
    val totalSec = (millis / 1000).coerceAtLeast(0)
    return if (totalSec < 60) {
        "${totalSec}s"
    } else {
        String.format(Locale.ROOT, "%d:%02d", totalSec / 60, totalSec % 60)
    }
}
