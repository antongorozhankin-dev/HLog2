package net.slvrprojects.hlog2.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.core.CallsignLog
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.service.CaptureService
import net.slvrprojects.hlog2.service.RecognitionService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "Hlog2"

@Composable
fun RecognitionScreen() {
    val context = LocalContext.current
    val state by RecognitionCore.ui.collectAsStateWithLifecycle()
    var permissionDenied by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val audioGranted = result[Manifest.permission.RECORD_AUDIO] == true
        Log.d(TAG, "RecognitionScreen: результат запроса разрешений audio=$audioGranted result=$result")
        if (audioGranted) {
            permissionDenied = false
            Log.d(TAG, "RecognitionScreen: разрешение получено, запускаю сервис")
            RecognitionService.start(context)
        } else {
            permissionDenied = true
            Log.d(TAG, "RecognitionScreen: разрешение на микрофон не выдано")
        }
    }

    fun startRecognition() {
        Log.d(TAG, "RecognitionScreen: нажата кнопка Старт")
        if (CaptureCore.ui.value.running) {
            Log.d(TAG, "RecognitionScreen: остановка записи семплов перед распознаванием")
            CaptureService.stop(context)
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            Log.d(TAG, "RecognitionScreen: разрешение уже есть, запускаю сервис")
            RecognitionService.start(context)
        } else {
            Log.d(TAG, "RecognitionScreen: запрашиваю разрешения")
            val permissions = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
            item {
                RecognitionHeader(
                    running = state.running,
                    onInfo = {
                        context.startActivity(Intent(context, InfoActivity::class.java))
                    },
                )
            }

            item {
                RecognitionStatusCard(state)
            }

            item {
                RecognitionControlCard(
                    running = state.running,
                    onToggle = {
                        if (state.running) {
                            Log.d(TAG, "RecognitionScreen: нажата кнопка Стоп")
                            RecognitionService.stop(context)
                        } else {
                            startRecognition()
                        }
                    },
                )
            }

            if (permissionDenied || state.error != null) {
                item {
                    RecognitionMessageCard(
                        text = if (permissionDenied) {
                            stringResource(R.string.recognition_permission_rationale)
                        } else {
                            state.error.orEmpty()
                        },
                        onDismiss = {
                            permissionDenied = false
                            RecognitionCore.clearError()
                        },
                    )
                }
            }

            item {
                RecognitionCounterCard(count = state.detections.size)
            }

            item {
                Text(
                    text = stringResource(R.string.recognition_list_title) +
                        ": ${state.detections.size}",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            if (state.detections.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.recognition_no_callsigns),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(state.detections.asReversed(), key = { "${it.utcMs}_${it.callsign}" }) { entry ->
                    RecognitionEntryRow(entry)
                }
            }
    }
}

@Composable
private fun RecognitionHeader(running: Boolean, onInfo: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.recognition_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (running) Color(0xFF6FD3A0) else Color(0xFF6B7076)),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (running) {
                        stringResource(R.string.recognition_status_running)
                    } else {
                        stringResource(R.string.status_stopped)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onInfo) {
            Icon(
                painter = painterResource(R.drawable.ic_info),
                contentDescription = stringResource(R.string.action_info),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RecognitionStatusCard(state: RecognitionCore.UiState) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (state.running) {
                        "${stringResource(R.string.recognition_status_running)} • " +
                            formatElapsed(state.elapsedMs)
                    } else {
                        stringResource(R.string.status_stopped)
                    },
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${state.levelDb.toInt()} дБ",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = when {
                    state.modelError != null -> stringResource(
                        R.string.label_model_error,
                        state.modelError,
                    )
                    state.modelLoading -> stringResource(R.string.label_model_loading)
                    state.modelReady -> stringResource(R.string.label_model_ready)
                    else -> stringResource(R.string.label_model_idle)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (state.modelError != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${stringResource(R.string.label_noise)}: ${state.noiseFloorDb.toInt()} дБ" +
                    " • ${stringResource(R.string.recognition_label_segments)}: ${state.segmentsProcessed}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.source.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.recognition_source, state.source),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RecognitionControlCard(running: Boolean, onToggle: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Button(
                onClick = onToggle,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (running) stringResource(R.string.action_stop)
                    else stringResource(R.string.action_start),
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.recognition_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RecognitionCounterCard(count: Int) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.recognition_counter_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.recognition_counter_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun RecognitionEntryRow(entry: CallsignLog.Entry) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${formatUtcTime(entry.utcMs)} UTC",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = entry.callsign,
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = String.format(Locale.US, "%.0f%%", entry.confidence * 100f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    }
}

@Composable
private fun RecognitionMessageCard(text: String, onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2326))) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFFFD7D7),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) { Text("ОК") }
        }
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    return String.format(
        Locale.US,
        "%02d:%02d:%02d",
        totalSeconds / 3600,
        (totalSeconds % 3600) / 60,
        totalSeconds % 60,
    )
}

private fun formatUtcTime(utcMs: Long): String =
    SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(utcMs))
