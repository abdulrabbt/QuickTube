package com.edureminder.quicktube.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoToMp3Test {
    @Test
    fun estimatesMp3SizeFromLengthAndBitrate() {
        // 10 minutes at 192 kbps: 600 s × 192 000 bit/s ÷ 8 = 14 400 000 bytes (about 13.7 MiB).
        assertEquals(14_400_000L, audioEstimateBytes(600, 192))
        // 1 minute at 320 kbps: 60 s × 320 000 bit/s ÷ 8 = 2 400 000 bytes.
        assertEquals(2_400_000L, audioEstimateBytes(60, 320))
    }

    @Test
    fun estimateIsZeroWhenLengthOrBitrateIsUnknown() {
        assertEquals(0L, audioEstimateBytes(0, 192))
        assertEquals(0L, audioEstimateBytes(-1, 192))
        // The "original audio" option copies the track: it has no bitrate-based estimate.
        assertEquals(0L, audioEstimateBytes(600, 0))
    }

    @Test
    fun formatsCoverTheAdvertisedBitrates() {
        assertEquals(128, AudioFormatOption.MP3_128.kbps)
        assertEquals(192, AudioFormatOption.MP3_192.kbps)
        assertEquals(320, AudioFormatOption.MP3_320.kbps)
        assertEquals(0, AudioFormatOption.ORIGINAL.kbps)
        assertTrue(AudioFormatOption.MP3_192.hint.isNotBlank())
    }
}
