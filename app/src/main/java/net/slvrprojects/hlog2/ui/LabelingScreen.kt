package net.slvrprojects.hlog2.ui

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.slvrprojects.hlog2.R
import net.slvrprojects.hlog2.core.LabelerApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

/** Noto Sans Mono has a slashed zero, so 0 and O are easy to distinguish. */
private val LabelCallsignFont = FontFamily(
    Font(R.font.noto_sans_mono_regular, FontWeight.Normal),
    Font(R.font.noto_sans_mono_bold, FontWeight.Bold),
)

@Composable
fun LabelingScreen(viewModel: LabelingViewModel) {
    val context = LocalContext.current
    val state by viewModel.ui.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(viewModel, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.pause()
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
            LabelingHeader(
                onInfo = { context.startActivity(Intent(context, InfoActivity::class.java)) },
            )
        }

        item {
            LabelingAboutCard()
        }

        item {
            LabelingCountsCard(
                counts = state.counts,
                loading = state.loading || state.submitting,
                onRefresh = viewModel::refresh,
            )
        }

        state.error?.let { error ->
            item {
                LabelingMessageCard(
                    text = error,
                    onDismiss = viewModel::clearError,
                )
            }
        }

        item {
            val clip = state.clip
            when {
                state.loading -> LoadingCard()
                clip != null -> ClipCard(
                    clip = clip,
                    state = state,
                    onInputChange = viewModel::onInputChange,
                    onLanguage = viewModel::setLanguage,
                    onPlay = viewModel::playPause,
                    onReplay = viewModel::replay,
                    onSeek = viewModel::seekTo,
                    onSave = { viewModel.save("labeled") },
                    onNoise = { viewModel.save("noise") },
                    onSkip = { viewModel.save("skip") },
                )
                state.done -> DoneCard()
                else -> Unit
            }
        }

        item {
            RecentCard(
                recent = state.recent,
                submitting = state.submitting || state.loading,
                onOpen = viewModel::openClip,
            )
        }
    }
}

@Composable
private fun LabelingHeader(onInfo: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.labeling_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = stringResource(R.string.labeling_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
private fun LabelingAboutCard() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.labeling_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.samples_goal_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.samples_goal_text),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LabelingCountsCard(
    counts: LabelerApi.Counts?,
    loading: Boolean,
    onRefresh: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.labeling_progress_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRefresh, enabled = !loading) {
                    Text(stringResource(R.string.action_refresh))
                }
            }
            if (counts != null) {
                val fraction = if (counts.total > 0) {
                    counts.processed.toFloat() / counts.total.toFloat()
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                val pct = if (counts.total > 0) {
                    (counts.processed * 100 / counts.total)
                } else {
                    0
                }
                Text(
                    text = stringResource(
                        R.string.labeling_counts,
                        counts.labeled,
                        durationLabel(counts.labeledDurationMs),
                        counts.noise,
                        counts.skip,
                        counts.remaining,
                        counts.total,
                        pct,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ClipCard(
    clip: LabelerApi.Clip,
    state: LabelingUiState,
    onInputChange: (String) -> Unit,
    onLanguage: (String) -> Unit,
    onPlay: () -> Unit,
    onReplay: () -> Unit,
    onSeek: (Long) -> Unit,
    onSave: () -> Unit,
    onNoise: () -> Unit,
    onSkip: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.labeling_clip_title, clip.id),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (state.relabeling) {
                    Text(
                        text = stringResource(R.string.labeling_relabel),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(
                    R.string.labeling_clip_meta,
                    formatUtc(clip.clipStartUtcMs),
                    clip.durationMs / 1000.0,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (clip.recorderCallsign.isNotBlank()) {
                Text(
                    text = stringResource(R.string.labeling_clip_recorder, clip.recorderCallsign),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (clip.deviceModel.isNotBlank()) {
                Text(
                    text = stringResource(R.string.labeling_clip_device, clip.deviceModel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (state.relabeling) {
                Spacer(Modifier.height(6.dp))
                val existing = when (clip.status) {
                    "labeled" -> stringResource(
                        R.string.labeling_existing_labeled,
                        clip.callsign,
                    )
                    "noise" -> stringResource(R.string.labeling_existing_noise)
                    else -> stringResource(R.string.labeling_existing_skip)
                }
                Text(
                    text = existing,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Spacer(Modifier.height(10.dp))
            Waveform(clip.waveform)

            val durationMs = if (state.durationMs > 0L) state.durationMs else clip.durationMs
            var seekFraction by remember(clip.id) { mutableStateOf(0f) }
            var seeking by remember(clip.id) { mutableStateOf(false) }
            LaunchedEffect(state.positionMs, durationMs, seeking) {
                if (!seeking && durationMs > 0L) {
                    seekFraction = (state.positionMs.toFloat() / durationMs.toFloat())
                        .coerceIn(0f, 1f)
                }
            }
            Spacer(Modifier.height(4.dp))
            Slider(
                value = seekFraction,
                onValueChange = { value ->
                    seeking = true
                    seekFraction = value
                },
                onValueChangeFinished = {
                    val target = (seekFraction * durationMs).toLong()
                    onSeek(target)
                    if (durationMs > 0L) {
                        seekFraction = (target.toFloat() / durationMs.toFloat())
                            .coerceIn(0f, 1f)
                    }
                    seeking = false
                },
                enabled = state.audioReady && !state.submitting && durationMs > 0L,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                val shownPosition = if (seeking) {
                    (seekFraction * durationMs).toLong()
                } else {
                    state.positionMs
                }
                Text(
                    text = "${formatPlaybackTime(shownPosition)} / ${formatPlaybackTime(durationMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onPlay,
                    enabled = state.audioReady && !state.submitting,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        if (state.playing) {
                            stringResource(R.string.labeling_pause)
                        } else {
                            stringResource(R.string.labeling_play)
                        },
                    )
                }
                OutlinedButton(
                    onClick = onReplay,
                    enabled = state.audioReady && !state.submitting,
                ) {
                    Text(stringResource(R.string.labeling_replay))
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = state.input,
                onValueChange = onInputChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.labeling_callsign_label)) },
                placeholder = {
                    Text(
                        text = stringResource(R.string.labeling_callsign_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                enabled = !state.submitting,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                ),
                textStyle = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = LabelCallsignFont,
                    fontWeight = FontWeight.Bold,
                ),
            )

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.labeling_language),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                LanguageButton(
                    code = "ru",
                    selected = state.language == "ru",
                    enabled = !state.submitting,
                    onClick = { onLanguage("ru") },
                )
                Spacer(Modifier.width(8.dp))
                LanguageButton(
                    code = "en",
                    selected = state.language == "en",
                    enabled = !state.submitting,
                    onClick = { onLanguage("en") },
                )
            }

            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onSave,
                enabled = !state.submitting && state.audioReady,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (state.submitting) {
                        stringResource(R.string.labeling_saving)
                    } else {
                        stringResource(R.string.labeling_save)
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onNoise,
                    enabled = !state.submitting && state.audioReady,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.labeling_noise_button))
                }
                TextButton(
                    onClick = onSkip,
                    enabled = !state.submitting && state.audioReady,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.labeling_skip_button))
                }
            }
        }
    }
}

@Composable
private fun LanguageButton(
    code: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val padding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
    if (selected) {
        Button(onClick = onClick, enabled = enabled, contentPadding = padding) {
            Text(code.uppercase(Locale.ROOT))
        }
    } else {
        OutlinedButton(onClick = onClick, enabled = enabled, contentPadding = padding) {
            Text(code.uppercase(Locale.ROOT))
        }
    }
}

@Composable
private fun Waveform(peaks: List<Float>) {
    val color = MaterialTheme.colorScheme.secondary
    val background = MaterialTheme.colorScheme.surfaceVariant
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp),
    ) {
        drawRect(color = background)
        if (peaks.isEmpty()) return@Canvas
        val step = size.width / peaks.size.toFloat()
        val half = size.height / 2f
        val barWidth = max(step * 0.72f, 1f)
        for (index in peaks.indices) {
            val peak = max(peaks[index], 0.015f).coerceAtMost(1f)
            val barHeight = peak * size.height * 0.96f
            drawRect(
                color = color,
                topLeft = Offset(index * step, half - barHeight / 2f),
                size = Size(barWidth, barHeight),
            )
        }
    }
}

@Composable
private fun LoadingCard() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = stringResource(R.string.labeling_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DoneCard() {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.labeling_done),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun RecentCard(
    recent: List<LabelerApi.RecentItem>,
    submitting: Boolean,
    onOpen: (Int) -> Unit,
) {
    var openId by remember { mutableStateOf("") }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text = stringResource(R.string.labeling_recent_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.labeling_recent_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = openId,
                    onValueChange = { value ->
                        openId = value.filter { it.isDigit() }.take(9)
                    },
                    modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.labeling_open_id_label)) },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                    ),
                )
                TextButton(
                    onClick = {
                        val id = openId.toIntOrNull()
                        if (id != null && id > 0) {
                            openId = ""
                            onOpen(id)
                        }
                    },
                    enabled = !submitting && openId.toIntOrNull() != null,
                ) {
                    Text(stringResource(R.string.labeling_open_button))
                }
            }
            if (recent.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
            }
            if (recent.isEmpty()) {
                Text(
                    text = stringResource(R.string.labeling_recent_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                recent.forEach { item ->
                    val text = when (item.status) {
                        "labeled" -> item.callsign.ifBlank { "—" }
                        "noise" -> stringResource(R.string.labeling_recent_noise)
                        else -> stringResource(R.string.labeling_recent_skip)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !submitting) { onOpen(item.id) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "#${item.id}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LabelingMessageCard(text: String, onDismiss: () -> Unit) {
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
private fun durationLabel(ms: Long): String {
    val safe = max(0L, ms)
    val totalMinutes = (safe / 60000.0).roundToInt()
    if (totalMinutes < 1) {
        val seconds = (safe / 1000.0).roundToInt()
        return stringResource(R.string.labeling_duration_seconds, seconds)
    }
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) {
        stringResource(R.string.labeling_duration_hours, hours, minutes)
    } else {
        stringResource(R.string.labeling_duration_minutes, totalMinutes)
    }
}

private fun formatUtc(ms: Long): String {
    if (ms <= 0L) return "—"
    val format = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())
    format.timeZone = TimeZone.getTimeZone("UTC")
    return format.format(Date(ms)) + " UTC"
}

private fun formatPlaybackTime(ms: Long): String {
    val totalSeconds = max(0L, ms) / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}
