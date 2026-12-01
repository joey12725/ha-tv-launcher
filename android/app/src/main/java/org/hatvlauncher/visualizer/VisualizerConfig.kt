package org.hatvlauncher.visualizer

import org.hatvlauncher.config.Config
import org.hatvlauncher.config.strings

/**
 * `visualizer` object in the launcher config. Every field is optional.
 * With no `visualizer` object the feature is off; with one, missing `enabled` means on.
 */
data class VisualizerConfig(
    val enabled: Boolean,
    val hubUrl: String?,
    val room: String,
    val mediaPlayer: String?,
    val menuHideSeconds: Int,
    val showStats: Boolean,
    /** Minutes with no music before the full-screen visualizer hands over to the screensaver; 0 = never. */
    val screensaverAfterMinutes: Int,
    /** When music starts again, the screensaver the visualizer handed over to brings it back. */
    val returnOnMusic: Boolean,
    /** HA media_players whose playing counts as music; null = every Music Assistant player. */
    val musicPlayers: List<String>?,
    /** Players left out of the Music Assistant discovery (trailing `*` = prefix). */
    val ignorePlayers: List<String>,
    /**
     * Whose music brings the visualizer back: only players named for this room ("room", default),
     * or any player in the house ("house"). Ignored when [musicPlayers] is set.
     */
    val musicScope: String,
    /** Words that put a player in this room; default: the room id with spaces, e.g. "living room". */
    val roomWords: List<String>,
) {
    companion object {
        fun read(config: Config): VisualizerConfig {
            val o = config.raw.optJSONObject("visualizer")
            val room = o?.optString("room")?.ifBlank { null } ?: config.room
            val hide = o?.optInt("menuHideSeconds", 10) ?: 10
            return VisualizerConfig(
                enabled = o?.optBoolean("enabled", true) ?: false,
                hubUrl = o?.optString("hubUrl")?.let { httpUrl(it) },
                room = room,
                mediaPlayer = o?.optString("mediaPlayer")?.ifBlank { null },
                menuHideSeconds = if (hide > 0) hide else 10,
                showStats = o?.optBoolean("showStats", false) ?: false,
                screensaverAfterMinutes = (o?.optInt("screensaverAfterMinutes", 15) ?: 15).coerceAtLeast(0),
                returnOnMusic = o?.optBoolean("returnOnMusic", true) ?: true,
                musicPlayers = o?.optJSONArray("musicPlayers")?.strings()?.ifEmpty { null },
                ignorePlayers = o?.optJSONArray("ignorePlayers")?.strings() ?: DEFAULT_IGNORED_PLAYERS,
                musicScope = if (o?.optString("musicScope").equals("house", true)) "house" else "room",
                roomWords = o?.optJSONArray("roomWords")?.strings()?.ifEmpty { null } ?: defaultRoomWords(room),
            )
        }
    }
}
