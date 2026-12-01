package org.hatvlauncher.media

/**
 * Decides what to do when a video plays (the clock runs) but no frame has reached the screen.
 *
 * Seen on a Fire TV Stick (Fire OS 6): right after the visualizer left, ExoPlayer counted
 * 0 → 228 s of a 1080p H.264 video while the screen stayed black. The audio clock keeps going
 * when the video decoder produces nothing, so "playing" alone proves nothing about the picture.
 *
 * Ladder, each step after [NO_FRAME_MS] of playback without a rendered frame:
 *  1. [Step.RebuildSurface]: release the player, new PlayerView/surface, resume at the same position.
 *  2. [Step.SoftwareDecoder]: the same, preferring software video decoders.
 *  3. [Step.Fail]: give up so Home Assistant sees media_state=error.
 */
object VideoWatchdog {
    const val NO_FRAME_MS = 5_000L
    const val MAX_ATTEMPTS = 2

    enum class Step { Wait, RebuildSurface, SoftwareDecoder, Fail }

    /**
     * @param hasVideo the current item has a video track
     * @param renderedFrames frames rendered by the current player (0 until the first frame)
     * @param playingMsWithoutFrame playback time (only while actually playing) since the current
     *        attempt started, with no frame rendered
     * @param attempt rebuilds already done for this item (0 = the original player)
     */
    fun decide(hasVideo: Boolean, renderedFrames: Int, playingMsWithoutFrame: Long, attempt: Int): Step = when {
        !hasVideo || renderedFrames > 0 -> Step.Wait
        playingMsWithoutFrame < NO_FRAME_MS -> Step.Wait
        attempt <= 0 -> Step.RebuildSurface
        attempt == 1 -> Step.SoftwareDecoder
        else -> Step.Fail
    }

    /** Software decoders first (c2.android.*, OMX.google.*, or anything the platform marks software-only). */
    fun isSoftwareDecoder(name: String, softwareOnly: Boolean): Boolean =
        softwareOnly || name.startsWith("c2.android.") || name.startsWith("OMX.google.")

    /** Stable reorder: software decoders first, otherwise the platform's order. */
    fun <T> preferSoftware(decoders: List<T>, name: (T) -> String, softwareOnly: (T) -> Boolean): List<T> =
        decoders.sortedBy { if (isSoftwareDecoder(name(it), softwareOnly(it))) 0 else 1 }
}
