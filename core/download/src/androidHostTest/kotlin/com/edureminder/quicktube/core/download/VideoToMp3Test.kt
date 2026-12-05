package com.edureminder.quicktube.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoToMp3Test {
    @Test
    fun estimatesMp3SizeFromLengthAndBitrate() {
        // 10 minutes at 192 kbps: 600 s × 192 000 bit/s ÷ 8 = 14 400 000 bytes (about 13.7 MiB).
        assertEquals(14_400_000L, AudioFormatOption.MP3_192.estimateBytes(600))
        // 1 minute at 320 kbps: 60 s × 320 000 bit/s ÷ 8 = 2 400 000 bytes.
        assertEquals(2_400_000L, AudioFormatOption.MP3_320.estimateBytes(60))
    }

    @Test
    fun estimateIsZeroWhenLengthOrBitrateIsUnknown() {
        assertEquals(0L, AudioFormatOption.MP3_192.estimateBytes(0))
        assertEquals(0L, AudioFormatOption.MP3_192.estimateBytes(-1))
        // The "original audio" option copies the track: it has no bitrate-based estimate.
        assertEquals(0L, AudioFormatOption.ORIGINAL.estimateBytes(600))
    }

    @Test
    fun formatsCoverTheAdvertisedBitrates() {
        assertEquals(128, AudioFormatOption.MP3_128.kbps)
        assertEquals(192, AudioFormatOption.MP3_192.kbps)
        assertEquals(320, AudioFormatOption.MP3_320.kbps)
        assertEquals(0, AudioFormatOption.ORIGINAL.kbps)
        assertTrue(AudioFormatOption.MP3_192.runningLabel.contains("MP3"))
        assertTrue(AudioFormatOption.ORIGINAL.runningLabel.contains("original"))
    }

    @Test
    fun fileNamesAreSafeForTheMusicFolder() {
        assertEquals("My video", safeAudioFileName("My/video"))
        assertEquals("Audio", safeAudioFileName("   "))
        assertEquals("Song.mp3", safeAudioFileName("Song.mp3"))
        assertTrue(safeAudioFileName("x".repeat(500)).length <= 120)
    }

    @Test
    fun durationBucketsStayCoarse() {
        assertEquals("unknown", secondsBucket(0))
        assertEquals("short", secondsBucket(30))
        assertEquals("medium", secondsBucket(120))
        assertEquals("long", secondsBucket(3600))
    }
}
