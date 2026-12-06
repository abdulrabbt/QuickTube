package com.edureminder.quicktube.core.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.edureminder.quicktube.core.analytics.Analytics
import com.edureminder.quicktube.core.analytics.Events
import com.edureminder.quicktube.core.common.Permissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** What the local "Video → MP3" tool makes: a real MP3, or the video's own audio track copied as-is. */
enum class AudioFormatOption(val label: String, val hint: String, val kbps: Int) {
    MP3_128("MP3 · 128K", "Smallest file", 128),
    MP3_192("MP3 · 192K", "Recommended", 192),
    MP3_320("MP3 · 320K", "Best quality", 320),
    ORIGINAL("Original audio", "M4A/WebM · no re-encode", 0);

    /** The finished file's approximate size in bytes; 0 when the length or bitrate is unknown. */
    fun estimateBytes(durationSec: Long): Long =
        if (kbps > 0 && durationSec > 0) durationSec * kbps * 1000L / 8 else 0L

    /** What the tool and its notification say while this option runs. */
    val runningLabel: String get() = if (kbps > 0) "Converting to MP3" else "Saving the original audio"
}

/** A video the user picked: shown on the tool screen before converting. */
data class VideoInfo(val uri: Uri, val name: String, val sizeBytes: Long, val durationSec: Long, val artist: String?)

/** The finished audio file, as saved into Music/QuickTube. */
data class SavedAudio(val uri: Uri, val name: String, val mime: String)

/** The conversion failed for a reason worth showing the user as-is. */
class ConversionException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A file name that is safe for MediaStore/public Music on every Android version the app supports. */
internal fun safeAudioFileName(title: String): String {
    val cleaned = title.trim().replace(Regex("""[\\/:*?"<>|]"""), " ").replace(Regex("""\s+"""), " ")
        .trim().trimEnd('.').take(120)
    return cleaned.ifBlank { "Audio" }
}

/** Coarse duration buckets for analytics: never a length, a file name or any metadata. */
internal fun secondsBucket(seconds: Long): String = when {
    seconds <= 0 -> "unknown"
    seconds < 60 -> "short"
    seconds < 600 -> "medium"
    else -> "long"
}

/**
 * Turns a phone video into audio with the app's own encoder (jump3r = LAME in Java, no FFmpeg needed) or copies its
 * original audio track when [AudioFormatOption.ORIGINAL] is chosen. The result is saved into Music/QuickTube through
 * MediaStore (Android 10+) or the public Music folder (older versions, after the storage permission was granted).
 *
 * Long conversions report progress through [onProgress]: 0..1, or -1 once when the length isn't known. Cancelling the
 * calling coroutine stops encoding/copying at the next loop tick and removes the partial file.
 */
class LocalAudioConverter(private val context: Context, private val analytics: Analytics) {

    /** Reads the picked file's name, size, length and artist (when the file has them). */
    suspend fun describe(uri: Uri): VideoInfo = withContext(Dispatchers.IO) {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Video"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { display ->
                            name = display.substringBeforeLast('.').trim().ifBlank { display }
                        }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
        }
        var durationMs = 0L
        var artist: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            // Not an audio/video file, or a provider that can't hand it over: the conversion will say so.
        } finally {
            runCatching { retriever.release() }
        }
        VideoInfo(uri = uri, name = name, sizeBytes = size, durationSec = durationMs / 1000, artist = artist)
    }

    /**
     * Converts [info]'s video and saves the audio into Music/QuickTube. [onProgress] receives 0..1 (or -1 once when
     * unknown). Throws [ConversionException] with a message ready for the UI.
     */
    suspend fun convert(info: VideoInfo, format: AudioFormatOption, onProgress: (Float) -> Unit): SavedAudio {
        analytics.event(
            Events.LOCAL_AUDIO_CONVERT_STARTED,
            mapOf("format" to if (format.kbps > 0) "mp3" else "original", "bitrate" to format.kbps),
        )
        val title = safeAudioFileName(info.name)
        var temp: File? = null
        try {
            checkFreeSpace(info, format)
            val tempFile: File
            val ext: String
            val mime: String
            if (format.kbps > 0) {
                tempFile = File.createTempFile("quicktube-convert-", ".mp3", context.cacheDir)
                temp = tempFile
                // The metadata length is the fallback for files whose audio track doesn't declare its duration.
                withContext(Dispatchers.IO) {
                    Mp3Encoder.encode(
                        context, info.uri, tempFile, format.kbps, durationMs = info.durationSec * 1000, onProgress = onProgress,
                    )
                }
                // A title (and artist, when the video has one) so players and car stereos show something useful.
                runCatching { AudioTags.write(tempFile, AudioTags.fromTitle(title, info.artist, cover = null)) }
                ext = "mp3"
                mime = "audio/mpeg"
            } else {
                tempFile = File.createTempFile("quicktube-convert-", ".tmp", context.cacheDir)
                temp = tempFile
                val copied = withContext(Dispatchers.IO) {
                    copyAudioTrack(info.uri, tempFile, durationMs = info.durationSec * 1000, onProgress = onProgress)
                }
                ext = copied.first
                mime = copied.second
            }
            val saved = save(tempFile, title, ext, mime)
            analytics.event(
                Events.LOCAL_AUDIO_CONVERT_COMPLETED,
                mapOf("format" to ext, "bitrate" to format.kbps, "seconds" to secondsBucket(info.durationSec)),
            )
            return saved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = when (e) {
                is ConversionException -> e.message.orEmpty()
                is NoAudioTrackException -> "This video has no sound"
                is UnsupportedAudioException -> "This video's sound format can't be converted on this phone"
                is NotEnoughSpaceException -> "Not enough free space on this phone"
                is SecurityException, is UnsupportedOperationException -> "This file can't be read. Pick the video again"
                else -> "The conversion failed. Try another video"
            }
            analytics.event(
                Events.LOCAL_AUDIO_CONVERT_FAILED,
                mapOf("format" to if (format.kbps > 0) "mp3" else "original", "bitrate" to format.kbps, "reason" to reasonOf(e)),
            )
            throw ConversionException(message, e)
        } finally {
            temp?.delete()
        }
    }

    /**
     * Long videos write hundreds of MB through `cacheDir`: fail early instead of after filling the phone. The copy
     * path only needs headroom, since its output is just the audio track (usually 1–5% of the video).
     */
    private fun checkFreeSpace(info: VideoInfo, format: AudioFormatOption) {
        val needed = format.estimateBytes(info.durationSec)
        if (context.cacheDir.usableSpace < needed + MIN_FREE_MARGIN) throw NotEnoughSpaceException()
    }

    // ---- the "original audio" path: copy the audio track, no re-encode ----

    private suspend fun copyAudioTrack(uri: Uri, output: File, durationMs: Long, onProgress: (Float) -> Unit): Pair<String, String> {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var lastPercent = -1
        try {
            extractor.setDataSource(context, uri, null)
            val track = firstAudioTrack(extractor) ?: throw NoAudioTrackException()
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val container: Int
            val ext: String
            val outMime: String
            when (mime) {
                MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_AMR_NB, MediaFormat.MIMETYPE_AUDIO_AMR_WB -> {
                    container = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4; ext = "m4a"; outMime = "audio/mp4"
                }
                MediaFormat.MIMETYPE_AUDIO_OPUS, MediaFormat.MIMETYPE_AUDIO_VORBIS -> {
                    container = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM; ext = "webm"; outMime = "audio/webm"
                }
                else -> throw UnsupportedAudioException()
            }
            val m = MediaMuxer(output.path, container).also { muxer = it }
            val trackIndex = m.addTrack(format)
            m.start()
            val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).takeIf { it > 0 } ?: DEFAULT_SAMPLE_BUFFER
            } else {
                DEFAULT_SAMPLE_BUFFER
            }
            val buffer = ByteBuffer.allocateDirect(capacity)
            val sample = MediaCodec.BufferInfo()
            if (durationMs <= 0) onProgress(-1f)
            while (true) {
                // Unlike the encoder loop, a mux copy has no suspension point of its own: check Cancel every sample.
                currentCoroutineContext().ensureActive()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                sample.set(0, size, extractor.sampleTime, flags)
                m.writeSampleData(trackIndex, buffer, sample)
                if (durationMs > 0) {
                    val percent = (extractor.sampleTime / 1000 * 100 / durationMs).coerceIn(0, 100).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        currentCoroutineContext().ensureActive()
                        onProgress(percent / 100f)
                    }
                }
                extractor.advance()
            }
            m.stop()
            currentCoroutineContext().ensureActive()
            onProgress(1f)
            return ext to outMime
        } catch (e: CancellationException) {
            // CancellationException is an IllegalStateException on the JVM: never turn Cancel into "unsupported".
            throw e
        } catch (e: IllegalStateException) {
            // The platform muxer refused this track (e.g. a codec it can't store).
            throw UnsupportedAudioException()
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
    }

    private fun firstAudioTrack(extractor: MediaExtractor): Int? = (0 until extractor.trackCount).firstOrNull {
        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
    }

    // ---- saving into Music/QuickTube ----

    private suspend fun save(temp: File, title: String, ext: String, mime: String): SavedAudio = withContext(Dispatchers.IO) {
        val fileName = "$title.$ext"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/QuickTube")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw ConversionException("Couldn't save the audio file")
            try {
                resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
                    ?: throw ConversionException("Couldn't save the audio file")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            // MediaStore may append " (1)" when a file with this name already exists: report the real name.
            SavedAudio(uri, savedName(uri) ?: fileName, mime)
        } else {
            if (!Permissions.granted(context, Permissions.storageWrite)) {
                throw ConversionException("Storage permission is needed to save the audio")
            }
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "QuickTube").apply { mkdirs() }
            var dest = File(dir, fileName)
            var n = 1
            while (dest.exists()) dest = File(dir, "$title (${n++}).$ext")
            temp.copyTo(dest, overwrite = false)
            SavedAudio(Uri.fromFile(dest), dest.name, mime)
        }
    }

    private fun savedName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun reasonOf(e: Throwable): String = when (e) {
        is NoAudioTrackException -> "no_audio"
        is UnsupportedAudioException -> "unsupported_audio"
        is NotEnoughSpaceException -> "no_space"
        is SecurityException, is UnsupportedOperationException -> "unreadable"
        is IOException -> "io"
        else -> "other"
    }

    private class UnsupportedAudioException : IOException("This video's sound format can't be converted on this phone")

    private class NotEnoughSpaceException : IOException("Not enough free space on this phone")

    private companion object {
        /** A little room on top of the estimate, so the phone doesn't end up with zero free space. */
        const val MIN_FREE_MARGIN = 32L * 1024 * 1024

        /** When a track doesn't declare its largest sample; "Fast" AAC/Opus frames are far below this. */
        const val DEFAULT_SAMPLE_BUFFER = 256 * 1024
    }
}
