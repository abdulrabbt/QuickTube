package com.edureminder.quicktube.core.download

import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the local "Video → MP3" tool is doing; the screen follows it. */
sealed interface VideoToMp3State {
    data object Idle : VideoToMp3State
    /** [progress] is 0..1, or -1 while the length is unknown. */
    data class Running(val title: String, val progress: Float) : VideoToMp3State
    data class Saved(val audio: SavedAudio) : VideoToMp3State
    data class Failed(val message: String) : VideoToMp3State
}

/**
 * Starts and cancels the conversion service and carries its state to the screen. One conversion runs at a time; it
 * keeps going while the phone is locked (see [VideoToMp3Service]).
 */
class VideoToMp3Controller(private val context: Context) {
    private val _state = MutableStateFlow<VideoToMp3State>(VideoToMp3State.Idle)
    val state: StateFlow<VideoToMp3State> = _state

    fun start(uri: Uri, output: AudioFormatOption, title: String) {
        if (_state.value is VideoToMp3State.Running) return
        _state.value = VideoToMp3State.Running(title, -1f)
        runCatching { ContextCompat.startForegroundService(context, VideoToMp3Service.startIntent(context, uri, output, title)) }
            .onFailure { _state.value = VideoToMp3State.Failed("Couldn't start the conversion") }
    }

    fun cancel() {
        runCatching { context.startService(VideoToMp3Service.cancelIntent(context)) }
    }

    /** Back to the picker, after a result was shown or an error dismissed. */
    fun reset() {
        if (_state.value is VideoToMp3State.Running) return
        _state.value = VideoToMp3State.Idle
    }

    internal fun update(state: VideoToMp3State) {
        _state.value = state
    }
}
