package com.edureminder.quicktube.core.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Runs one "Video → MP3" conversion in the foreground, so it carries on with the screen locked or the app in the
 * background: a progress notification shows the percentage and a Cancel action. The finished file goes into
 * Music/QuickTube and a "Saved" notification offers to open it.
 */
class VideoToMp3Service : Service(), KoinComponent {
    private val converter: LocalAudioConverter by inject()
    private val controller: VideoToMp3Controller by inject()
    private var job: Job? = null
    private var lastPercent = -1
    private var timedOut = false

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CH_PROGRESS, "Converting to MP3", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "Video conversions", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val uri = intent?.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        val format = runCatching { AudioFormatOption.valueOf(intent?.getStringExtra(EXTRA_FORMAT).orEmpty()) }
            .getOrDefault(AudioFormatOption.MP3_192)
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Audio" }

        // Every start may come from startForegroundService(): go foreground before doing anything else, exactly like
        // DownloadService does. Stopping first would make Android kill the app ("did not then call startForeground").
        val inForeground = runCatching {
            ServiceCompat.startForeground(
                this, ID_PROGRESS, notification(title, -1f, format),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        }.isSuccess
        if (!inForeground) {
            // Android 12+ refuses foreground starts from the background; the screen reports this instead.
            controller.update(VideoToMp3State.Failed("Couldn't run the conversion in the background"))
            stopEverything()
            return START_NOT_STICKY
        }
        if (action == ACTION_CANCEL) {
            Log.i(TAG, "Conversion cancelled")
            job?.cancel()
            controller.update(VideoToMp3State.Idle)
            stopEverything()
            return START_NOT_STICKY
        }
        if (uri == null) {
            stopEverything()
            return START_NOT_STICKY
        }
        if (job != null) {
            // A start raced the previous conversion's cancel. If a conversion is genuinely still running (should not
            // happen through the controller), leave it alone; otherwise report the race and stop this extra start.
            if (controller.state.value is VideoToMp3State.Running) return START_NOT_STICKY
            controller.update(VideoToMp3State.Failed("Still finishing the previous conversion. Try again in a moment"))
            stopEverything()
            return START_NOT_STICKY
        }
        timedOut = false
        lastPercent = -1
        controller.update(VideoToMp3State.Running(title, -1f))
        job = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val info = converter.describe(uri)
                val saved = converter.convert(info, format) { progress ->
                    // Both the notification and the tool screen follow the conversion.
                    controller.update(VideoToMp3State.Running(title, progress))
                    updateProgress(title, format, progress)
                }
                controller.update(VideoToMp3State.Saved(saved))
                notifySaved(saved)
            } catch (e: CancellationException) {
                // A timeout already reported a failure: don't erase its message with a silent Idle.
                if (!timedOut) controller.update(VideoToMp3State.Idle)
            } catch (e: Exception) {
                val message = (e as? ConversionException)?.message ?: "The conversion failed"
                controller.update(VideoToMp3State.Failed(message))
                notifyFailed(message)
            } finally {
                job = null
                stopEverything()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+: the data-sync foreground window ran out; report it and stop cleanly instead of being killed. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        job?.cancel()
        controller.update(VideoToMp3State.Failed("The conversion stopped (Android's background time limit)"))
        stopEverything()
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }

    private fun updateProgress(title: String, format: AudioFormatOption, progress: Float) {
        if (progress >= 0f) {
            val percent = (progress * 100).toInt()
            if (percent == lastPercent) return
            lastPercent = percent
        }
        runCatching { NotificationManagerCompat.from(this).notify(ID_PROGRESS, notification(title, progress, format)) }
    }

    private fun notification(title: String, progress: Float, format: AudioFormatOption): Notification {
        val label = format.runningLabel
        val builder = NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .addAction(0, "Cancel", PendingIntent.getService(this, 1, cancelIntent(this), PendingIntent.FLAG_IMMUTABLE))
        if (progress in 0f..1f) {
            val percent = (progress * 100).toInt()
            builder.setContentTitle("$label · $percent%")
            builder.setProgress(100, percent, false)
        } else {
            builder.setContentTitle(label)
            builder.setProgress(0, 0, true)
        }
        builder.setContentText(title)
        return builder.build()
    }

    private fun notifySaved(saved: SavedAudio) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Audio saved")
            .setContentText(saved.name)
            .setAutoCancel(true)
            .setContentIntent(openAudio(saved))
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(ID_DONE, n) }
    }

    private fun notifyFailed(message: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Conversion failed")
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(ID_DONE, n) }
    }

    private fun canPost(): Boolean = Build.VERSION.SDK_INT < 33 || NotificationManagerCompat.from(this).areNotificationsEnabled()

    private fun openApp(): PendingIntent {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: Intent()
        return PendingIntent.getActivity(this, 2, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Tapping "Audio saved" opens the file (Android 10+; older versions open the app, file:// can't be shared). */
    private fun openAudio(saved: SavedAudio): PendingIntent {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Intent.ACTION_VIEW).setDataAndType(saved.uri, saved.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: Intent()
        }
        return PendingIntent.getActivity(this, 3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun stopEverything() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(ID_PROGRESS) }
        stopSelf()
    }

    companion object {
        internal const val ACTION_CANCEL = "cancel"
        internal const val ACTION_START = "start"
        internal const val EXTRA_URI = "uri"
        internal const val EXTRA_FORMAT = "format"
        internal const val EXTRA_TITLE = "title"
        // Negative ids: download notifications use (task id % Int.MAX_VALUE) + 1000, so these can never collide.
        internal const val ID_PROGRESS = -43
        internal const val ID_DONE = -1043
        internal const val CH_PROGRESS = "conversions"
        internal const val CH_DONE = "conversions_done"
        private const val TAG = "VideoToMp3Service"

        internal fun startIntent(context: Context, uri: Uri, format: AudioFormatOption, title: String): Intent =
            Intent(context, VideoToMp3Service::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_URI, uri.toString())
                .putExtra(EXTRA_FORMAT, format.name)
                .putExtra(EXTRA_TITLE, title)

        internal fun cancelIntent(context: Context): Intent =
            Intent(context, VideoToMp3Service::class.java).setAction(ACTION_CANCEL)
    }
}
