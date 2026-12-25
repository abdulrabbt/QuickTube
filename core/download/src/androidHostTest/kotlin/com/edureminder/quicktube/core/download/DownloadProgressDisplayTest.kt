package com.edureminder.quicktube.core.download

import com.edureminder.quicktube.core.database.DownloadEntity
import com.edureminder.quicktube.core.model.ContentType
import com.edureminder.quicktube.core.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadProgressDisplayTest {
    @Test
    fun runningDownloadShowsBytesAndPercent() {
        val display = downloadProgressDisplay(listOf(download(totalBytes = 1024, downloadedBytes = 256)))

        assertEquals("Song", display.title)
        assertEquals("256 B / 1.0 KB", display.text)
        assertEquals(25, display.percent)
        assertFalse(display.indeterminate)
    }

    @Test
    fun mergingMp3IsIndeterminateUntilTheEncoderReportsProgress() {
        val task = download(
            status = DownloadStatus.MERGING, totalBytes = 1000, downloadedBytes = 1000,
            filePath = "/storage/emulated/0/Download/QuickTube/Song(MP3 192K).mp3",
        )

        val starting = downloadProgressDisplay(listOf(task))
        assertEquals("Converting to MP3…", starting.text)
        assertTrue(starting.indeterminate)

        val converting = downloadProgressDisplay(listOf(task), conversionPercent = 42)
        assertEquals("Converting to MP3… 42%", converting.text)
        assertEquals(42, converting.percent)
        assertFalse(converting.indeterminate)
    }

    @Test
    fun mergingVideoIsIndeterminateInsteadOfStuckAtFull() {
        val task = download(status = DownloadStatus.MERGING, totalBytes = 1024, downloadedBytes = 1024)

        val display = downloadProgressDisplay(listOf(task))

        assertEquals("Processing video…", display.text)
        assertTrue(display.indeterminate)
    }

    @Test
    fun conversionPercentOnlyAppliesToAMergingMp3() {
        val running = download(totalBytes = 1024, downloadedBytes = 512)
        val runningDisplay = downloadProgressDisplay(listOf(running), conversionPercent = 90)
        assertEquals(50, runningDisplay.percent)
        assertEquals("512 B / 1.0 KB", runningDisplay.text)
        assertFalse(runningDisplay.indeterminate)

        val mergingVideo = download(status = DownloadStatus.MERGING, totalBytes = 1024, downloadedBytes = 1024)
        val mergingDisplay = downloadProgressDisplay(listOf(mergingVideo), conversionPercent = 90)
        assertTrue(mergingDisplay.indeterminate)
        assertEquals("Processing video…", mergingDisplay.text)
    }

    @Test
    fun unknownSizeIsIndeterminate() {
        val display = downloadProgressDisplay(listOf(download(totalBytes = -1, downloadedBytes = 0)))

        assertEquals("0 B / --", display.text)
        assertEquals(0, display.percent)
        assertTrue(display.indeterminate)
    }

    @Test
    fun severalDownloadsShareOneNotification() {
        val display = downloadProgressDisplay(
            listOf(
                download(id = 1, totalBytes = 1000, downloadedBytes = 100),
                download(id = 2, totalBytes = 1000, downloadedBytes = 300),
            ),
        )

        assertEquals("Downloading 2 files", display.title)
        assertEquals(20, display.percent)
        assertEquals("400 B / 2.0 KB", display.text)
        assertFalse(display.indeterminate)
    }

    @Test
    fun noRunningDownloadsIsPreparing() {
        val display = downloadProgressDisplay(emptyList())

        assertEquals("Preparing downloads", display.title)
        assertEquals("0 B / --", display.text)
        assertTrue(display.indeterminate)
    }

    private fun download(
        id: Long = 1,
        title: String = "Song",
        status: DownloadStatus = DownloadStatus.RUNNING,
        totalBytes: Long = 1024,
        downloadedBytes: Long = 0,
        filePath: String = "/storage/emulated/0/Download/QuickTube/Song(720p).mp4",
    ) = DownloadEntity(
        id = id, title = title, pageUrl = null, sourceHost = null, thumbnail = null, url = "https://example.com/video",
        audioUrl = null, filePath = filePath, mimeType = "video/mp4", type = ContentType.VIDEO, quality = "720p",
        totalBytes = totalBytes, downloadedBytes = downloadedBytes, audioTotalBytes = -1, audioDownloadedBytes = 0,
        status = status, error = null, durationSec = 0, createdAt = id, completedAt = 0, inVault = false,
        deletedAt = 0, lastPlayedPositionMs = 0,
    )
}
