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
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** What the local "Video → MP3" tool makes. */
enum class AudioFormatOption(val label: String, val hint: String, val kbps: Int) {
    MP3_128("MP3 · 128K", "Smallest file", 128),
    MP3_192("MP3 · 192K", "Recommended", 192),
    MP3_320("MP3 · 320K", "Best quality", 320),
    ORIGINAL("Original audio (M4A)", "Instant, no re-encode", 0),
}

/** A video the user picked: shown on the tool screen before converting. */
data class VideoInfo(val uri: Uri, val name: String, val sizeBytes: Long, val durationSec: Long, val artist: String?)

/** The finished audio file, as saved into Music/QuickTube. */
data class SavedAudio(val uri: Uri, val name: String, val mime: String)

/** The conversion failed for a reason worth showing the user as-is. */
class ConversionException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** "About this size" for an MP3 of [durationSec] at [kbps]; 0 when the length isn't known. */
internal fun audioEstimateBytes(durationSec: Long, kbps: Int): Long =
    if (durationSec > 0 && kbps > 0) durationSec * kbps * 1000L / 8 else 0L

/**
 * Turns a phone video into audio with the app's own encoder (jump3r = LAME in Java, no FFmpeg needed) or copies its
 * original audio track when [AudioFormatOption.ORIGINAL] is chosen. The result is saved into Music/QuickTube through
 * MediaStore (Android 10+) or the public Music folder (older versions, after the storage permission was granted).
 *
 * Long conversions report progress through [onProgress]: 0..1, or -1 once when the length isn't known.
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
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it.substringBeforeLast('.').ifBlank { it } }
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
     * Converts [uri] and saves it into Music/QuickTube. [onProgress] receives 0..1 (or -1 once when unknown).
     * Throws [ConversionException] with a message ready for the UI.
     */
    suspend fun convert(uri: Uri, output: AudioFormatOption, title: String, onProgress: (Float) -> Unit): SavedAudio {
        val format = if (output.kbps > 0) "mp3" else "m4a"
        analytics.event(Events.LOCAL_AUDIO_CONVERT_STARTED, mapOf("format" to format, "bitrate" to output.kbps))
        val safeTitle = safeFileName(title)
        var temp: File? = null
        try {
            val info = describe(uri)
            val tempFile: File
            val ext: String
            val mime: String
            if (output.kbps > 0) {
                tempFile = File.createTempFile("quicktube-convert-", ".mp3", context.cacheDir)
                temp = tempFile
                // The metadata length is the fallback for files whose audio track doesn't declare its duration.
                withContext(Dispatchers.IO) {
                    Mp3Encoder.encode(context, uri, tempFile, output.kbps, durationMs = info.durationSec * 1000, onProgress = onProgress)
                }
                // A title (and artist, when the video has one) so players and car stereos show something useful.
                runCatching { AudioTags.write(tempFile, AudioTags.fromTitle(safeTitle, info.artist, cover = null)) }
                ext = "mp3"
                mime = "audio/mpeg"
            } else {
                tempFile = File.createTempFile("quicktube-convert-", ".tmp", context.cacheDir)
                temp = tempFile
                val copied = withContext(Dispatchers.IO) { copyAudioTrack(uri, tempFile) }
                ext = copied.first
                mime = copied.second
            }
            val saved = save(tempFile, safeTitle, ext, mime)
            analytics.event(
                Events.LOCAL_AUDIO_CONVERT_COMPLETED,
                mapOf("format" to format, "bitrate" to output.kbps, "seconds" to secondsBucket(info.durationSec)),
            )
            return saved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = when {
                e is ConversionException -> e.message.orEmpty()
                e is NoAudioTrack -> e.message.orEmpty()
                e is UnsupportedAudio -> e.message.orEmpty()
                e is IOException && e.message?.contains("No audio track") == true -> "This video has no sound"
                e is SecurityException || e is UnsupportedOperationException -> "This file can't be read. Pick the video again"
                e is IOException && e.message?.contains("space", ignoreCase = true) == true -> "Not enough free space for the conversion"
                else -> "The conversion failed. Try another video"
            }
            analytics.event(
                Events.LOCAL_AUDIO_CONVERT_FAILED,
                mapOf("format" to format, "bitrate" to output.kbps, "reason" to reasonOf(e)),
            )
            throw ConversionException(message, e)
        } finally {
            temp?.delete()
        }
    }

    // ---- the "original audio" path: copy the audio track, no re-encode ----

    private fun copyAudioTrack(uri: Uri, output: File): Pair<String, String> {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: throw NoAudioTrack()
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
                else -> throw UnsupportedAudio()
            }
            val m = MediaMuxer(output.path, container).also { muxer = it }
            val trackIndex = m.addTrack(format)
            m.start()
            val capacity = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).takeIf { it > 0 } ?: (256 * 1024)
            val buffer = ByteBuffer.allocateDirect(capacity)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, extractor.sampleTime, flags)
                m.writeSampleData(trackIndex, buffer, info)
                extractor.advance()
            }
            m.stop()
            return ext to outMime
        } catch (e: IllegalStateException) {
            // The platform muxer refused this track (e.g. a codec it can't store).
            throw UnsupportedAudio()
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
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
            SavedAudio(uri, fileName, mime)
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

    private fun safeFileName(title: String): String {
        val cleaned = title.trim().replace(Regex("""[\\/:*?"<>|]"""), " ").replace(Regex("""\s+"""), " ").trim().trimEnd('.').take(120)
        return cleaned.ifBlank { "Audio" }
    }

    /** Coarse buckets only: analytics must never receive file names, paths or video metadata. */
    private fun secondsBucket(seconds: Long): String = when {
        seconds <= 0 -> "unknown"
        seconds < 60 -> "short"
        seconds < 600 -> "medium"
        else -> "long"
    }

    private fun reasonOf(e: Throwable): String = when {
        e is NoAudioTrack -> "no_audio"
        e is UnsupportedAudio -> "unsupported_audio"
        e is SecurityException -> "unreadable"
        e is ConversionException && e.message?.contains("space", ignoreCase = true) == true -> "no_space"
        e is IOException && e.message?.contains("No audio track") == true -> "no_audio"
        e is IOException -> "io"
        else -> "other"
    }

    private class NoAudioTrack : IOException("This video has no sound")

    private class UnsupportedAudio : IOException("This video's sound format can't be converted on this phone")
}
