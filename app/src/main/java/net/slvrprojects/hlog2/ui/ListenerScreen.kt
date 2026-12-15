package net.slvrprojects.hlog2.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.core.SampleStore
import net.slvrprojects.hlog2.core.RecognitionCore
import net.slvrprojects.hlog2.core.ServerUpload
import net.slvrprojects.hlog2.service.CaptureService
import net.slvrprojects.hlog2.service.RecognitionService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ListenerScreen() {
    val context = LocalContext.current
    val state by CaptureCore.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var samples by remember { mutableStateOf<List<SampleStore.SampleInfo>>(emptyList()) }
    var permissionDenied by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(state.samplesVersion) {
        samples = withContext(Dispatchers.IO) { CaptureCore.listSamples() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            permissionDenied = false
            CaptureService.start(context)
        } else {
            permissionDenied = true
        }
    }

    fun startCapture() {
        if (RecognitionCore.ui.value.running) {
            Log.d("Hlog2", "ListenerScreen: остановка распознавания перед началом записи")
            RecognitionService.stop(context)
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            CaptureService.start(context)
        } else {
            val permissions = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    fun shareAll() {
        scope.launch {
            val target = File(context.cacheDir, "hlog2_samples_${System.currentTimeMillis()}.zip")
            val result = withContext(Dispatchers.IO) { CaptureCore.exportAllSamples(target) }
            if (result == null) {
                samples = withContext(Dispatchers.IO) { CaptureCore.listSamples() }
            } else {
                shareFile(context, result, mimeType = "application/zip", title = "Отправить все семплы")
            }
        }
    }

    fun uploadMessage(result: ServerUpload.Result): String = when {
        !result.ok -> context.getString(R.string.upload_error, result.error.orEmpty())
        result.imported > 0 -> context.getString(R.string.upload_ok, result.clips)
        result.duplicates > 0 -> context.getString(R.string.upload_duplicate)
        else -> context.getString(R.string.upload_done)
    }

    fun uploadSample(sample: SampleStore.SampleInfo) {
        val name = sample.wav.name
        if (name in uploading) return
        Log.d("Hlog2", "upload sample start: $name")
        uploading = uploading + name
        scope.launch {
            val result = withContext(Dispatchers.IO) { ServerUpload.upload(sample.wav) }
            uploading = uploading - name
            Log.d(
                "Hlog2",
                "upload sample done: $name ok=${result.ok} imported=${result.imported} " +
                    "duplicates=${result.duplicates} clips=${result.clips} error=${result.error}",
            )
            Toast.makeText(context, uploadMessage(result), Toast.LENGTH_LONG).show()
        }
    }

    fun uploadAll() {
        val items = samples
        if (items.isEmpty() || uploading.isNotEmpty()) return
        scope.launch {
            var added = 0
            var duplicates = 0
            var failed = 0
            var lastError = ""
            for (sample in items) {
                val name = sample.wav.name
                if (name in uploading) continue
                Log.d("Hlog2", "upload all start: $name")
                uploading = uploading + name
                val result = withContext(Dispatchers.IO) { ServerUpload.upload(sample.wav) }
                uploading = uploading - name
                if (result.ok) {
                    if (result.imported > 0) added++ else if (result.duplicates > 0) duplicates++
                } else {
                    failed++
                    lastError = result.error.orEmpty()
                    Log.e("Hlog2", "upload all failed: $name ${result.error}")
                }
            }
            var message = context.getString(R.string.upload_summary, added, duplicates, failed)
            if (failed > 0 && lastError.isNotBlank()) message += " — $lastError"
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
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
                Header(
                    state = state,
                    onInfo = {
                        context.startActivity(Intent(context, InfoActivity::class.java))
                    },
                )
            }

            if (state.memoVisible) {
                item {
                    MemoCard(onDismiss = { CaptureCore.hideMemo() })
                }
            }

            item {
                LevelCard(state)
            }

            item {
                ControlCard(
                    state = state,
                    onToggle = {
                        Log.d("Hlog2", "MainActivity: нажата кнопка записи, running=${state.running}")
                        if (state.running) CaptureService.stop(context) else startCapture()
                    },
                )
            }

            if (permissionDenied || state.error != null) {
                item {
                    MessageCard(
                        text = if (permissionDenied) stringResource(R.string.permission_rationale) else state.error.orEmpty(),
                        onDismiss = {
                            permissionDenied = false
                            CaptureCore.clearError()
                        },
                    )
                }
            }

            item {
                SamplesHeader(
                    count = samples.size,
                    uploading = uploading.isNotEmpty(),
                    onUploadAll = ::uploadAll,
                    onShareAll = ::shareAll,
                    onRefresh = {
                        scope.launch {
                            samples = withContext(Dispatchers.IO) { CaptureCore.listSamples() }
                        }
                    },
                )
            }

            if (samples.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.label_no_samples),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(samples, key = { it.wav.absolutePath }) { sample ->
                    SampleRow(
                        info = sample,
                        uploading = sample.wav.name in uploading,
                        onUpload = { uploadSample(sample) },
                        onShare = { shareFile(context, sample.wav) },
                        onEmail = { emailFile(context, sample.wav) },
                        onDelete = { CaptureCore.deleteSample(sample) },
                    )
                }
            }
    }
}

@Composable
private fun Header(state: CaptureCore.UiState, onInfo: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Hlog2",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onInfo) {
                Icon(
                    painter = painterResource(R.drawable.ic_info),
                    contentDescription = stringResource(R.string.action_info),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(
                        if (state.running) Color(0xFF6FD3A0) else Color(0xFF6B7076),
                    ),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (state.running) {
                    "${stringResource(R.string.status_running)} • ${formatElapsed(state.elapsedMs)}"
                } else {
                    stringResource(R.string.status_stopped)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (state.running && state.source.isNotEmpty()) {
            Text(
                text = "Источник: ${state.source}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LevelCard(state: CaptureCore.UiState) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.label_level),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${state.levelDb.toInt()} дБ",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(Modifier.height(10.dp))
            LevelBar(state.levelDb, state.peakDb, state.noiseFloorDb)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${stringResource(R.string.label_noise)}: ${state.noiseFloorDb.toInt()} дБ",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${stringResource(R.string.label_bursts)}: ${state.burstCount}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.running) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${stringResource(R.string.label_parts)}: ${state.savedParts}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MemoCard(onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.memo_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            MemoLine(stringResource(R.string.memo_line_distance))
            MemoLine(stringResource(R.string.memo_line_volume))
            MemoLine(stringResource(R.string.memo_line_mic))
            Spacer(Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.memo_dismiss))
                }
            }
        }
    }
}

@Composable
private fun MemoLine(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "•",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LevelBar(levelDb: Float, peakDb: Float, noiseFloorDb: Float) {
    val background = MaterialTheme.colorScheme.surfaceVariant
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(20.dp)
            .clip(RoundedCornerShape(10.dp)),
    ) {
        drawRect(color = background)
        val range = 60f
        val levelFraction = ((levelDb + range) / range).coerceIn(0f, 1f)
        drawRect(
            color = levelColor(levelDb),
            size = Size(width = size.width * levelFraction, height = size.height),
        )
        val peakFraction = ((peakDb + range) / range).coerceIn(0f, 1f)
        drawLine(
            color = Color.White.copy(alpha = 0.55f),
            start = Offset(size.width * peakFraction, 0f),
            end = Offset(size.width * peakFraction, size.height),
            strokeWidth = 2f,
        )
        val floorFraction = ((noiseFloorDb + range) / range).coerceIn(0f, 1f)
        drawLine(
            color = Color(0xFF8FB3D9),
            start = Offset(size.width * floorFraction, 0f),
            end = Offset(size.width * floorFraction, size.height),
            strokeWidth = 2f,
        )
    }
}

@Composable
private fun ControlCard(
    state: CaptureCore.UiState,
    onToggle: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Button(
                onClick = onToggle,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (state.running) stringResource(R.string.action_stop)
                    else stringResource(R.string.action_start),
                )
            }

            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.record_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MessageCard(text: String, onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3A2326))) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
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

@Composable
private fun SamplesHeader(
    count: Int,
    uploading: Boolean,
    onUploadAll: () -> Unit,
    onShareAll: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${stringResource(R.string.label_samples)}: $count",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRefresh) { Text(stringResource(R.string.action_refresh)) }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(onClick = onUploadAll, enabled = count > 0 && !uploading) {
                Text(
                    stringResource(
                        if (uploading) R.string.upload_in_progress else R.string.action_upload_all,
                    ),
                )
            }
            TextButton(onClick = onShareAll, enabled = count > 0) {
                Text(stringResource(R.string.action_share_all))
            }
        }
    }
}

@Composable
private fun SampleRow(
    info: SampleStore.SampleInfo,
    uploading: Boolean,
    onUpload: () -> Unit,
    onShare: () -> Unit,
    onEmail: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${formatSampleTime(info.startUtcMs)} • ${formatSeconds(info.durationMs)}" +
                        " • ${kindLabel(info.kind)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "${info.wav.name} • ${formatSize(info.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onUpload, enabled = !uploading) {
                if (uploading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_upload),
                        contentDescription = stringResource(R.string.action_upload),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            IconButton(onClick = onShare) {
                Icon(
                    painter = painterResource(R.drawable.ic_share),
                    contentDescription = stringResource(R.string.action_share),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(onClick = onEmail) {
                Icon(
                    painter = painterResource(R.drawable.ic_email),
                    contentDescription = stringResource(R.string.action_email),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = stringResource(R.string.action_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    }
}

private fun kindLabel(kind: SampleStore.Kind): String = when (kind) {
    SampleStore.Kind.SESSION -> "запись"
    SampleStore.Kind.AUTO -> "авто"
    SampleStore.Kind.MANUAL -> "вручную"
}

private fun levelColor(db: Float): Color = when {
    db > -6f -> Color(0xFFE07A7A)
    db > -18f -> Color(0xFFE0C97A)
    else -> Color(0xFF6FD3A0)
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

private fun formatSampleTime(utcMs: Long): String =
    SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(utcMs))

private fun formatSeconds(ms: Long): String =
    String.format(Locale.US, "%.1f с", ms / 1000.0)

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.0f КБ", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0))
}
