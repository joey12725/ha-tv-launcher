package org.hatvlauncher.screensaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMediaTest {
    @Test
    fun recognisesImagesAndVideos() {
        assertTrue(LocalMedia.isVideo("clip.MP4"))
        assertTrue(LocalMedia.isVideo("https://example.com/loop.webm?sig=1"))
        assertFalse(LocalMedia.isVideo("photo.jpg"))
        assertTrue(LocalMedia.isMedia("photo.HEIC"))
        assertFalse(LocalMedia.isMedia("notes.txt"))
    }

    @Test
    fun assetUrlsBecomeSomethingCoilAndExoPlayerOpen() {
        assertEquals("file:///android_asset/demo/coast.jpg", LocalMedia.playableUrl("asset://demo/coast.jpg", video = false))
        assertEquals("asset:///demo/loop.mp4", LocalMedia.playableUrl("asset://demo/loop.mp4", video = true))
        assertEquals("https://example.com/a.jpg", LocalMedia.playableUrl("https://example.com/a.jpg", video = false))
    }
}
