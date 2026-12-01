package org.hatvlauncher.media

import org.hatvlauncher.media.VideoWatchdog.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoWatchdogTest {
    @Test fun audioNeverTriggers() {
        assertEquals(Step.Wait, VideoWatchdog.decide(hasVideo = false, renderedFrames = 0, playingMsWithoutFrame = 60_000, attempt = 0))
    }

    @Test fun framesMeanHealthy() {
        assertEquals(Step.Wait, VideoWatchdog.decide(true, 1, 60_000, 0))
        assertEquals(Step.Wait, VideoWatchdog.decide(true, 500, 60_000, 2))
    }

    @Test fun waitsUntilFiveSecondsOfPlayback() {
        assertEquals(Step.Wait, VideoWatchdog.decide(true, 0, 0, 0))
        assertEquals(Step.Wait, VideoWatchdog.decide(true, 0, 4_999, 0))
        assertEquals(Step.RebuildSurface, VideoWatchdog.decide(true, 0, 5_000, 0))
    }

    @Test fun laddersSurfaceThenSoftwareThenFail() {
        assertEquals(Step.RebuildSurface, VideoWatchdog.decide(true, 0, 6_000, 0))
        assertEquals(Step.Wait, VideoWatchdog.decide(true, 0, 3_000, 1))
        assertEquals(Step.SoftwareDecoder, VideoWatchdog.decide(true, 0, 5_000, 1))
        assertEquals(Step.Fail, VideoWatchdog.decide(true, 0, 5_000, 2))
        assertEquals(Step.Fail, VideoWatchdog.decide(true, 0, 5_000, 7))
    }

    @Test fun softwareDecoderNames() {
        assertTrue(VideoWatchdog.isSoftwareDecoder("c2.android.avc.decoder", false))
        assertTrue(VideoWatchdog.isSoftwareDecoder("OMX.google.h264.decoder", false))
        assertTrue(VideoWatchdog.isSoftwareDecoder("c2.vendor.whatever", true))
        assertFalse(VideoWatchdog.isSoftwareDecoder("OMX.MTK.VIDEO.DECODER.AVC", false))
        assertFalse(VideoWatchdog.isSoftwareDecoder("OMX.MS.HEVC.Decoder", false))
    }

    @Test fun preferSoftwareIsStable() {
        val list = listOf("OMX.MTK.VIDEO.DECODER.AVC", "c2.mtk.avc.decoder", "OMX.google.h264.decoder", "c2.android.avc.decoder")
        assertEquals(
            listOf("OMX.google.h264.decoder", "c2.android.avc.decoder", "OMX.MTK.VIDEO.DECODER.AVC", "c2.mtk.avc.decoder"),
            VideoWatchdog.preferSoftware(list, { it }, { false }),
        )
    }
}
