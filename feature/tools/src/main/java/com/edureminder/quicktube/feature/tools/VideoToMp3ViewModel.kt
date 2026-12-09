package com.edureminder.quicktube.feature.tools

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.edureminder.quicktube.core.download.AudioFormatOption
import com.edureminder.quicktube.core.download.LocalAudioConverter
import com.edureminder.quicktube.core.download.VideoInfo
import com.edureminder.quicktube.core.download.VideoToMp3Controller
import com.edureminder.quicktube.core.download.VideoToMp3State
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VideoToMp3Ui(
    val video: VideoInfo? = null,
    val format: AudioFormatOption = AudioFormatOption.MP3_192,
    /** True while the picked file's details are read. */
    val loading: Boolean = false,
    val state: VideoToMp3State = VideoToMp3State.Idle,
    val pickError: String? = null,
) {
    val running: Boolean get() = state is VideoToMp3State.Running
}

/** The local "Video → MP3" tool: pick a video, choose the format, convert in the background. */
class VideoToMp3ViewModel(
    private val converter: LocalAudioConverter,
    private val controller: VideoToMp3Controller,
) : ViewModel() {
    private val _ui = MutableStateFlow(VideoToMp3Ui())
    val ui: StateFlow<VideoToMp3Ui> = _ui

    init {
        viewModelScope.launch {
            controller.state.collect { state -> _ui.update { it.copy(state = state) } }
        }
    }

    fun select(uri: Uri) {
        _ui.update { it.copy(loading = true, pickError = null) }
        viewModelScope.launch {
            val info = runCatching { converter.describe(uri) }.getOrNull()
            _ui.update {
                it.copy(
                    loading = false,
                    video = info,
                    pickError = if (info == null) "That file couldn't be read. Pick another video" else null,
                )
            }
        }
    }

    fun chooseFormat(format: AudioFormatOption) {
        if (_ui.value.running) return
        _ui.update { it.copy(format = format) }
    }

    fun convert() {
        val video = _ui.value.video ?: return
        if (_ui.value.running) return
        controller.start(video.uri, _ui.value.format, video.name)
    }

    fun cancel() = controller.cancel()

    /** Back to an empty picker, after a finished or failed conversion. */
    fun reset() {
        controller.reset()
        _ui.update { it.copy(video = null, pickError = null) }
    }

    override fun onCleared() {
        // Backing out of the screen dismisses a finished or failed conversion: opening the tool again
        // must start at the picker, not at the old "Saved" card. A conversion still running in the
        // background is kept — controller.reset() is a no-op then, so its progress (and final result)
        // still shows when the screen is opened again.
        controller.reset()
    }
}
