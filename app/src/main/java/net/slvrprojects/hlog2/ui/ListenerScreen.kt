package net.slvrprojects.hlog2.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.audio.CallsignValidator
import net.slvrprojects.hlog2.core.CaptureCore
import net.slvrprojects.hlog2.core.LocalSampleServer
import net.slvrprojects.hlog2.core.SampleStore
import net.slvrprojects.hlog2.core.ServerUpload
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ListenerScreen(viewModel: CaptureViewModel) {
    val context = LocalContext.current
    val state by viewModel.ui.collectAsStateWithLifecycle()
    val samples by viewModel.samples.collectAsStateWithLifecycle()
    val uploads by viewModel.uploads.collectAsStateWithLifecycle()
    val exportStatus by viewModel.exportStatus.collectAsStateWithLifecycle()
    var permissionDenied by remember { mutableStateOf(false) }
    var localExportPermissionDenied by remember { mutableStateOf(false) }
    var recorderCallsign by remember { mutableStateOf(state.recorderCallsign) }
    val coroutineScope = rememberCoroutineScope()
    var infoClickCount by remember { mutableIntStateOf(0) }
    var pendingInfoOpen by remember { mutableStateOf<Job?>(null) }
    var secretAudioPlaying by remember { mutableStateOf(false) }
    val secretAudioPlayer = remember(context) {
        SecretAudioPlayer(context) { playing -> secretAudioPlaying = playing }
    }

    BackHandler(enabled = secretAudioPlaying) {
        secretAudioPlayer.release()
    }

    DisposableEffect(secretAudioPlayer) {
        onDispose {
            pendingInfoOpen?.cancel()
            secretAudioPlayer.release()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is CaptureUiEvent.UploadFinished -> Toast.makeText(
                    context,
                    uploadMessage(context, event.result),
                    Toast.LENGTH_LONG,
                ).show()

                is CaptureUiEvent.UploadSummary -> {
                    var message = context.getString(
                        R.string.upload_summary,
                        event.added,
                        event.duplicates,
                        event.failed,
                    )
                    if (event.failed > 0 && event.lastError != null) {
                        message += " — " + ServerUpload.errorMessage(context, event.lastError)
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }

                is CaptureUiEvent.UploadCancelled -> Toast.makeText(
                    context,
                    context.getString(R.string.upload_cancelled),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            permissionDenied = false
            viewModel.start()
        } else {
            permissionDenied = true
        }
    }

    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            localExportPermissionDenied = false
            viewModel.startPcExport()
        } else {
            localExportPermissionDenied = true
        }
    }

    fun startCapture() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.start()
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

    fun startPcExport() {
        // Android 17+ blocks local network access (including accepting incoming
        // connections) unless this runtime permission is granted.
        if (Build.VERSION.SDK_INT >= 37) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_LOCAL_NETWORK,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                return
            }
        }
        localExportPermissionDenied = false
        viewModel.startPcExport()
    }

    fun shareAll() {
        viewModel.exportAll { result ->
            if (result != null) {
                shareFile(
                    context,
                    result,
                    mimeType = "application/zip",
                    title = context.getString(R.string.listener_share_all_title),
                )
            }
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
                    pendingInfoOpen?.cancel()
                    infoClickCount += 1
                    if (infoClickCount >= SECRET_INFO_CLICKS) {
                        infoClickCount = 0
                        secretAudioPlayer.play()
                    } else {
                        pendingInfoOpen = coroutineScope.launch {
                            delay(INFO_OPEN_DELAY_MS)
                            infoClickCount = 0
                            context.startActivity(Intent(context, InfoActivity::class.java))
                        }
                    }
                },
            )
        }

        item {
            RecorderCallsignCard(
                callsign = recorderCallsign,
                onChange = { raw ->
                    val limited = raw.uppercase()
                        .filter { ch ->
                            ch in 'A'..'Z' || ch in '0'..'9' || ch == '/'
                        }
                        .take(CallsignValidator.MAX_CALLSIGN_LENGTH)
                    recorderCallsign = limited
                    val normalized = CallsignValidator.normalizeCallsign(limited)
                    viewModel.setRecorderCallsign(normalized.orEmpty())
                },
            )
        }

        item {
            AboutCard()
        }

        item {
            DataGoalCard()
        }

        if (state.memoVisible) {
            item {
                MemoCard(onDismiss = viewModel::hideMemo)
            }
        }

        item {
            LevelCard(state)
        }

        item {
            ControlCard(
                state = state,
                onToggle = {
                    if (state.running) viewModel.stop() else startCapture()
                },
            )
        }

        if (permissionDenied || state.error != null) {
            item {
                MessageCard(
                    text = if (permissionDenied) {
                        stringResource(R.string.permission_rationale)
                    } else {
                        state.error.orEmpty()
                    },
                    onDismiss = {
                        permissionDenied = false
                        viewModel.clearError()
                    },
                )
            }
        }

        item {
            SamplesHeader(
                count = samples.size,
                uploadableCount = samples.count { !it.uploaded },
                uploading = uploads.isNotEmpty(),
                onUploadAll = viewModel::uploadAll,
                onShareAll = ::shareAll,
                onRefresh = viewModel::refreshSamples,
            )
        }

        item {
            PcExportCard(
                status = exportStatus,
                permissionDenied = localExportPermissionDenied,
                onStart = ::startPcExport,
                onStop = viewModel::stopPcExport,
                onRefresh = viewModel::refreshPcExportAddress,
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
                    uploading = sample.wav.name in uploads,
                    uploadProgress = uploads[sample.wav.name],
                    onUpload = { viewModel.uploadSample(sample) },
                    onCancelUpload = { viewModel.cancelUpload(sample.wav.name) },
                    onShare = { shareFile(context, sample.wav) },
                    onCopyName = { copySampleName(context, sample.wav.name) },
                    onDelete = { viewModel.deleteSample(sample) },
                )
            }
        }
    }
}

private const val SECRET_INFO_CLICKS = 10
private const val INFO_OPEN_DELAY_MS = 650L
private val SECRET_AUDIO_FILES = listOf("1.mp4", "2.mp4")

private class SecretAudioPlayer(
    private val context: Context,
    private val onPlayingChanged: (Boolean) -> Unit = {},
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var player: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun play() {
        release()
        acquireWakeLock()
        val mediaPlayer = MediaPlayer()
        try {
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            context.assets.openFd(SECRET_AUDIO_FILES.random()).use { descriptor ->
                mediaPlayer.setDataSource(
                    descriptor.fileDescriptor,
                    descriptor.startOffset,
                    descriptor.length,
                )
            }
            mediaPlayer.setOnCompletionListener { completed ->
                if (player === completed) {
                    player = null
                    releaseWakeLock()
                    onPlayingChanged(false)
                }
                completed.releaseQuietly()
            }
            mediaPlayer.setOnErrorListener { failed, _, _ ->
                if (player === failed) {
                    player = null
                    releaseWakeLock()
                    onPlayingChanged(false)
                }
                failed.releaseQuietly()
                true
            }
            mediaPlayer.prepare()
            mediaPlayer.start()
            player = mediaPlayer
            onPlayingChanged(true)
        } catch (_: Throwable) {
            releaseWakeLock()
            mediaPlayer.releaseQuietly()
        }
    }

    fun release() {
        val current = player
        player = null
        if (current != null) {
            try {
                if (current.isPlaying) current.stop()
            } catch (_: Throwable) {
            }
            current.releaseQuietly()
        }
        releaseWakeLock()
        onPlayingChanged(false)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = powerManager
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "hlog2:secretAudio")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> if (lock.isHeld) lock.release() }
        wakeLock = null
    }

    private fun MediaPlayer.releaseQuietly() {
        try {
            release()
        } catch (_: Throwable) {
        }
    }
}

private fun copySampleName(context: Context, name: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(
        ClipData.newPlainText(context.getString(R.string.app_name), name),
    )
    Toast.makeText(context, R.string.sample_name_copied, Toast.LENGTH_SHORT).show()
}

private fun uploadMessage(context: Context, result: ServerUpload.Result): String = when {
    !result.ok -> context.getString(
        R.string.upload_error,
        result.error?.let { ServerUpload.errorMessage(context, it) }.orEmpty(),
    )

    result.imported > 0 -> context.getString(R.string.upload_ok, result.clips)
    result.duplicates > 0 -> context.getString(R.string.upload_duplicate)
    else -> context.getString(R.string.upload_done)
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
                text = stringResource(R.string.label_source, state.source),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RecorderCallsignCard(
    callsign: String,
    onChange: (String) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.recorder_callsign_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = callsign,
                onValueChange = onChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.recorder_callsign_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                ),
            )
            Spacer(Modifier.height(6.dp))
            if (callsign.isNotBlank() && !CallsignValidator.isValidCallsign(callsign)) {
                Text(
                    text = stringResource(R.string.recorder_callsign_invalid),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(4.dp))
            }
            Text(
                text = stringResource(R.string.recorder_callsign_hint),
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
                    text = stringResource(R.string.label_db, state.levelDb.toInt()),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(Modifier.height(10.dp))
            LevelBar(state.levelDb, state.peakDb, state.noiseFloorDb)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${stringResource(R.string.label_noise)}: " +
                        stringResource(R.string.label_db, state.noiseFloorDb.toInt()),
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
private fun AboutCard() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.samples_about_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            MemoLine(stringResource(R.string.samples_about_record))
            MemoLine(stringResource(R.string.samples_about_local))
            MemoLine(stringResource(R.string.samples_about_upload))
            Spacer(Modifier.height(6.dp))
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
                    text = stringResource(R.string.samples_about_privacy),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun DataGoalCard() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.samples_goal_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.samples_goal_text),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) }
        }
    }
}

@Composable
private fun SamplesHeader(
    count: Int,
    uploadableCount: Int,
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
        if (count > 0) {
            Text(
                text = if (uploadableCount > 0) {
                    stringResource(R.string.samples_not_uploaded_count, uploadableCount)
                } else {
                    stringResource(R.string.samples_all_uploaded)
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (uploadableCount > 0) Color(0xFFE0C97A) else Color(0xFF6FD3A0),
                fontWeight = FontWeight.SemiBold,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(onClick = onUploadAll, enabled = uploadableCount > 0 && !uploading) {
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
private fun PcExportCard(
    status: LocalSampleServer.Status,
    permissionDenied: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.pc_export_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.pc_export_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (!status.running) {
                Button(onClick = onStart) {
                    Text(stringResource(R.string.pc_export_start))
                }
                if (permissionDenied) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.pc_export_permission_denied),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (!status.error.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.pc_export_error, status.error.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.pc_export_running),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                if (status.urls.isEmpty()) {
                    Text(
                        text = stringResource(R.string.pc_export_no_address),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            status.urls.forEach { url ->
                                Text(
                                    text = url,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (status.urls.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                val clipboard = context.getSystemService(
                                    Context.CLIPBOARD_SERVICE,
                                ) as ClipboardManager
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText(
                                        context.getString(R.string.app_name),
                                        status.urls.first(),
                                    ),
                                )
                                Toast.makeText(
                                    context,
                                    R.string.pc_export_copied,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        ) {
                            Text(stringResource(R.string.pc_export_copy))
                        }
                    } else {
                        TextButton(onClick = onRefresh) {
                            Text(stringResource(R.string.pc_export_refresh))
                        }
                    }
                    TextButton(onClick = onStop) {
                        Text(stringResource(R.string.pc_export_stop))
                    }
                }
                Text(
                    text = stringResource(R.string.pc_export_keep_open),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SampleRow(
    info: SampleStore.SampleInfo,
    uploading: Boolean,
    uploadProgress: Float?,
    onUpload: () -> Unit,
    onCancelUpload: () -> Unit,
    onShare: () -> Unit,
    onCopyName: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                val recorder = info.recorderCallsign
                Text(
                    text = "${formatSampleTime(info.startUtcMs)} • " +
                        "${stringResource(R.string.format_seconds, info.durationMs / 1000.0)} • " +
                        "${stringResource(kindLabelRes(info.kind))} • " +
                        stringResource(R.string.sample_language, info.language.uppercase(Locale.ROOT)) +
                        if (recorder.isNotEmpty()) {
                            " • " + stringResource(R.string.sample_recorder, recorder)
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${info.wav.name} • ${formatSize(context, info.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onCopyName,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_copy),
                            contentDescription = stringResource(R.string.action_copy_sample_name),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (info.uploaded) R.string.sample_uploaded
                        else R.string.sample_not_uploaded,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (info.uploaded) Color(0xFF6FD3A0) else Color(0xFFE0C97A),
                    fontWeight = FontWeight.SemiBold,
                )
            }
            IconButton(
                onClick = if (uploading) onCancelUpload else onUpload,
                enabled = if (uploading) true else true,
            ) {
                if (uploading) {
                    Icon(
                        painter = painterResource(R.drawable.ic_stop),
                        contentDescription = stringResource(R.string.action_cancel_upload),
                        tint = MaterialTheme.colorScheme.error,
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
            IconButton(onClick = onDelete) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = stringResource(R.string.action_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (uploading) {
            LinearProgressIndicator(
                progress = { (uploadProgress ?: 0f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    }
}

private fun kindLabelRes(kind: SampleStore.Kind): Int = when (kind) {
    SampleStore.Kind.SESSION -> R.string.kind_session
    SampleStore.Kind.AUTO -> R.string.kind_auto
    SampleStore.Kind.MANUAL -> R.string.kind_manual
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
