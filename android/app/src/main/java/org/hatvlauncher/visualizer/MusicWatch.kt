package org.hatvlauncher.visualizer

/**
 * "Did music just start?" for the screensaver, read from Home Assistant's Music Assistant players.
 * The hub only follows Music Assistant for rooms a TV is watching, so once the visualizer has
 * handed over to the screensaver this is the only place that still sees music start.
 */

/** Hub-owned and test players that play without anyone listening. Trailing `*` is a prefix match. */
val DEFAULT_IGNORED_PLAYERS = listOf("media_player.visualizer_*")

/** A Music Assistant player (HA sets `mass_player_type` on every one) that isn't ignored. */
fun isMusicPlayer(entityId: String, massPlayerType: String?, ignore: List<String>): Boolean {
    if (!entityId.startsWith("media_player.") || massPlayerType.isNullOrBlank()) return false
    return ignore.none { p -> if (p.endsWith("*")) entityId.startsWith(p.dropLast(1)) else entityId == p }
}

/** The room's "Music source" select on the hub's HA device. */
fun roomSourceEntity(room: String): String = "select.visualizer_${room.replace('-', '_')}_source"

/** Words that put a Music Assistant player in a room: the room id with spaces ("living_room" -> "living room"). */
fun defaultRoomWords(room: String): List<String> = listOf(room.replace('-', '_').lowercase().replace('_', ' '))

/**
 * States of the players that count as "music started" for this room. With the Music source on
 * Auto: only the room's own players (display name contains one of [roomWords]); [roomWords] null
 * means every player in the house. A Music source naming one player: only that player.
 */
fun followedPlayerStates(
    states: Map<String, String>,
    names: Map<String, String>,
    players: List<String>,
    source: String?,
    roomWords: List<String>? = null,
): Map<String, String> {
    val pick = source?.takeIf { it.isNotBlank() && !it.equals("auto", true) && it != "unknown" && it != "unavailable" }
    val named = pick?.let { p -> players.filter { names[it].equals(p, true) || it == p } }.orEmpty()
    // Auto, or a named source HA no longer knows: this room's players (or the house's).
    val chosen = named.ifEmpty {
        if (roomWords == null) players
        else players.filter { id -> val n = names[id].orEmpty().lowercase(); roomWords.any { w -> n.contains(w.lowercase()) } }
    }
    return chosen.mapNotNull { id -> states[id]?.let { id to it } }.toMap()
}

/**
 * True when a player that was known and not playing is now playing. A player first seen already
 * playing (HA just reconnected, the subscription's first snapshot) does not count, so music that
 * was already going when the visualizer gave up can't bounce it straight back.
 */
fun musicStarted(before: Map<String, String>, now: Map<String, String>): Boolean =
    now.any { (id, state) -> state == "playing" && before[id].let { it != null && it != "playing" } }
