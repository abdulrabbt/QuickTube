package com.edureminder.quicktube.feature.tools

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.edureminder.quicktube.core.common.Format
import com.edureminder.quicktube.core.common.Permissions
import com.edureminder.quicktube.core.designsystem.PillButton
import com.edureminder.quicktube.core.designsystem.QtCard
import com.edureminder.quicktube.core.designsystem.QtTopBar
import com.edureminder.quicktube.core.designsystem.icon.QtIcons
import com.edureminder.quicktube.core.designsystem.pressable
import com.edureminder.quicktube.core.download.AudioFormatOption
import com.edureminder.quicktube.core.download.SavedAudio
import com.edureminder.quicktube.core.download.VideoInfo
import com.edureminder.quicktube.core.download.VideoToMp3State
import com.edureminder.quicktube.core.ui.Toaster
import com.edureminder.quicktube.core.ui.readableWidth
import com.edureminder.quicktube.core.ui.rememberStorageAccess
import com.edureminder.quicktube.core.ui.rememberToaster
import com.edureminder.quicktube.core.ui.show
import org.koin.compose.viewmodel.koinViewModel

/**
 * "Video → MP3": pick any video on the phone, choose an MP3 bitrate (or keep the original audio track), and save
 * the result into Music/QuickTube. The conversion runs in a foreground service, so it continues with the screen
 * locked or the app in the background.
 */
@Composable
fun VideoToMp3Screen(onBack: () -> Unit) {
    val vm = koinViewModel<VideoToMp3ViewModel>()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val toast = rememberToaster()
    val storage = rememberStorageAccess()

    // Any video provider (gallery, files, downloads): no storage permission needed on Android 10+.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.select(uri)
        }
    }
    // The progress notification needs POST_NOTIFICATIONS on Android 13+; the conversion runs either way.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.convert() }

    fun startConversion() {
        // Android 9 and older save by file path and need the storage permission first; Android 10+ uses MediaStore.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !storage.granted()) {
            storage.request { granted ->
                if (granted) startConversion() else toast.show("Storage permission is needed to save the audio", true)
            }
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !Permissions.granted(context, Permissions.notifications)) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        vm.convert()
    }

    Scaffold(topBar = { QtTopBar("Video to MP3", onBack) }) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).readableWidth(720.dp).padding(16.dp),
        ) {
            when (val state = ui.state) {
                is VideoToMp3State.Running -> RunningCard(state, format = ui.format, onCancel = vm::cancel)
                is VideoToMp3State.Saved -> SavedCard(
                    audio = state.audio,
                    onOpen = { openAudio(context, state.audio, toast) },
                    onAnother = vm::reset,
                )
                is VideoToMp3State.Failed -> FailedCard(state.message, onAnother = vm::reset)
                VideoToMp3State.Idle -> {
                    val video = ui.video
                    val chooseVideo = { picker.launch(arrayOf("video/*")) }
                    when {
                        // Nothing picked yet: one simple hero + one button. No quality list before a video exists.
                        ui.loading -> LoadingCard()
                        video == null -> {
                            HeroCard()
                            Spacer(Modifier.height(20.dp))
                            PillButton("Choose a video", chooseVideo, Modifier.fillMaxWidth(), icon = QtIcons.Folder)
                            ui.pickError?.let { message ->
                                Text(
                                    message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                                )
                            }
                            Spacer(Modifier.height(22.dp))
                            Text(
                                "MP3 · 128K / 192K / 320K", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "Saved to Music/QuickTube · no internet needed", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            )
                        }
                        // Video chosen: the same screen turns into the conversion step.
                        else -> {
                            SectionLabel("Video")
                            SelectedVideoCard(video, onPick = chooseVideo)
                            ui.pickError?.let { message ->
                                Text(
                                    message, color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            SectionLabel("Quality")
                            QtCard {
                                AudioFormatOption.entries.forEachIndexed { index, option ->
                                    QualityRow(
                                        option = option,
                                        selected = ui.format == option,
                                        // Each row's own estimate: length × that row's bitrate.
                                        estimate = option.estimateBytes(video.durationSec),
                                        onClick = { vm.chooseFormat(option) },
                                    )
                                    if (index != AudioFormatOption.entries.lastIndex) HLine()
                                }
                            }
                            Spacer(Modifier.height(20.dp))
                            PillButton(
                                text = if (ui.format.kbps > 0) "Convert to MP3" else "Save the original audio",
                                onClick = ::startConversion,
                                modifier = Modifier.fillMaxWidth(),
                                icon = QtIcons.AudioFile,
                            )
                            Text(
                                "The video stays as it is. The audio is saved to Music/QuickTube and the conversion " +
                                    "keeps running while the phone is locked.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Empty state: one big icon + explanation. The conversion options only appear after a video is picked. */
@Composable
private fun HeroCard() {
    Column(Modifier.fillMaxWidth().padding(top = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(88.dp).clip(RoundedCornerShape(26.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(QtIcons.AudioFile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
        }
        Text(
            "Turn a video into MP3", style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(top = 22.dp),
        )
        Text(
            "Pick a video from your phone. Its sound is saved as an MP3 — nothing else changes.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, start = 16.dp, end = 16.dp),
        )
    }
}

/** Shown while the picked file's details are read. */
@Composable
private fun LoadingCard() {
    QtCard {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text("Reading the video…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp))
        }
    }
}

/** The chosen video, with a way to change it. */
@Composable
private fun SelectedVideoCard(info: VideoInfo, onPick: () -> Unit) {
    QtCard {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(52.dp).clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(QtIcons.Movie, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
            }
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(info.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = listOfNotNull(
                    info.durationSec.takeIf { it > 0 }?.let { Format.duration(it) },
                    info.sizeBytes.takeIf { it > 0 }?.let { Format.bytes(it) },
                ).joinToString("  ·  ")
                if (meta.isNotEmpty()) Text(
                    meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            Text(
                "Change", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(RoundedCornerShape(50)).pressable(haptic = true, onClick = onPick)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun QualityRow(option: AudioFormatOption, selected: Boolean, estimate: Long, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent
    Row(
        Modifier.fillMaxWidth().background(bg).pressable(scaleDown = 0.99f, haptic = true, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (option.kbps > 0) QtIcons.AudioFile else QtIcons.MusicNote, null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                option.label, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
            Text(
                if (option.kbps > 0 && estimate > 0) "${option.hint} · about ${Format.bytes(estimate)}" else option.hint,
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        // Radio mark, like the download sheet's format list.
        Box(
            Modifier.size(20.dp).clip(CircleShape)
                .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                .then(if (selected) Modifier else Modifier.border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(QtIcons.Check, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun RunningCard(state: VideoToMp3State.Running, format: AudioFormatOption, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(QtIcons.AudioFile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
        }
        Text(format.runningLabel, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text(
            state.title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp, start = 16.dp, end = 16.dp),
        )
        Spacer(Modifier.height(24.dp))
        if (state.progress in 0f..1f) {
            // Material3 1.4 draws a small "stop indicator" dot in the accent colour at the end of the track at every
            // progress value, which reads as a stray green mark before the bar is done. Turn it off: the bar should
            // only be green where it has actually progressed, and fully green at 100%.
            LinearProgressIndicator(
                progress = { state.progress }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                drawStopIndicator = {},
            )
            Text(
                "${(state.progress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp),
            )
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape))
            Text(
                "Preparing…", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp),
            )
        }
        Text(
            "You can lock the phone — the conversion continues in the background.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 18.dp),
        )
        PillButton("Cancel", onCancel, Modifier.fillMaxWidth().padding(top = 20.dp), icon = QtIcons.Close, secondary = true)
    }
}

@Composable
private fun SavedCard(audio: SavedAudio, onOpen: () -> Unit, onAnother: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(QtIcons.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
        }
        Text("Saved to Music/QuickTube", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text(
            audio.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp, start = 16.dp, end = 16.dp),
        )
        Row(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("Open file", onOpen, Modifier.weight(1f), icon = QtIcons.OpenInNew)
            PillButton("Convert another", onAnother, Modifier.weight(1.4f), secondary = true, icon = QtIcons.Sync)
        }
    }
}

@Composable
private fun FailedCard(message: String, onAnother: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(QtIcons.Info, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(32.dp))
        }
        Text("Couldn't convert this video", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text(
            message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp, start = 20.dp, end = 20.dp),
        )
        PillButton("Choose another video", onAnother, Modifier.fillMaxWidth().padding(top = 24.dp), icon = QtIcons.Folder)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
    )
}

/** Hairline between quality rows (QtCard has no divider of its own). */
@Composable
private fun HLine() {
    Spacer(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
}

/** Opens the saved audio with whatever music player the phone has. */
private fun openAudio(context: Context, audio: SavedAudio, toast: Toaster) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(audio.uri, audio.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { toast.show("No app can open this file", true) }
}
