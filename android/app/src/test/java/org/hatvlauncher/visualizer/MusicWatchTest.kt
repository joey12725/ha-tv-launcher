package org.hatvlauncher.visualizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicWatchTest {
    @Test
    fun onlyMusicAssistantPlayersThatAreNotIgnoredCount() {
        assertTrue(isMusicPlayer("media_player.living_room_tv", "player", DEFAULT_IGNORED_PLAYERS))
        assertTrue(isMusicPlayer("media_player.home_group", "group", DEFAULT_IGNORED_PLAYERS))
        assertFalse(isMusicPlayer("media_player.fire_tv_10_0_0_69", null, DEFAULT_IGNORED_PLAYERS))
        assertFalse(isMusicPlayer("media_player.visualizer_living_room", "player", DEFAULT_IGNORED_PLAYERS))
        assertFalse(isMusicPlayer("sensor.living_room_tv", "player", DEFAULT_IGNORED_PLAYERS))
        assertEquals("select.visualizer_living_room_source", roomSourceEntity("living-room"))
    }

    @Test
    fun musicSourceNarrowsTheFollowedPlayers() {
        val players = listOf("media_player.a", "media_player.b")
        val states = mapOf("media_player.a" to "idle", "media_player.b" to "playing")
        val names = mapOf("media_player.a" to "Living Room TV", "media_player.b" to "Bedroom Speaker")
        assertEquals(states, followedPlayerStates(states, names, players, "Auto"))
        assertEquals(states, followedPlayerStates(states, names, players, null))
        assertEquals(mapOf("media_player.a" to "idle"), followedPlayerStates(states, names, players, "living room tv"))
        // A source HA doesn't know any more behaves like Auto.
        assertEquals(states, followedPlayerStates(states, names, players, "Gone Speaker"))
    }

    @Test
    fun autoOnlyCountsThisRoomsPlayers() {
        val players = listOf("media_player.lr", "media_player.bed", "media_player.yard", "media_player.house")
        val names = mapOf(
            "media_player.lr" to "Living Room Speaker", "media_player.bed" to "Bedroom Speaker",
            "media_player.yard" to "Patio (Cast)", "media_player.house" to "Home group",
        )
        val states = players.associateWith { "idle" } + ("media_player.bed" to "playing")
        val living = followedPlayerStates(states, names, players, "Auto", defaultRoomWords("living_room"))
        assertEquals(setOf("media_player.lr"), living.keys)
        // The bedroom speaker starting does not wake the living room.
        val before = followedPlayerStates(players.associateWith { "idle" }, names, players, "Auto", defaultRoomWords("living_room"))
        assertFalse(musicStarted(before, living))
        assertEquals(setOf("media_player.yard"), followedPlayerStates(states, names, players, null, defaultRoomWords("patio")).keys)
        assertEquals(setOf("media_player.bed"), followedPlayerStates(states, names, players, "Auto", defaultRoomWords("bedroom")).keys)
        // A Music source naming another room's speaker is followed on purpose.
        assertEquals(setOf("media_player.bed"), followedPlayerStates(states, names, players, "Bedroom Speaker", defaultRoomWords("living_room")).keys)
        // House scope: every player.
        assertEquals(players.toSet(), followedPlayerStates(states, names, players, "Auto", null).keys)
    }

    @Test
    fun onlyAKnownPlayerGoingToPlayingIsAStart() {
        val idle = mapOf("media_player.a" to "idle", "media_player.b" to "paused")
        assertTrue(musicStarted(idle, idle + ("media_player.a" to "playing")))
        assertTrue(musicStarted(idle, idle + ("media_player.b" to "playing")))
        assertFalse(musicStarted(idle, idle))
        // First seen already playing (HA reconnect / first snapshot) is not a start.
        assertFalse(musicStarted(emptyMap(), mapOf("media_player.a" to "playing")))
        // Still playing is not a new start.
        val playing = mapOf("media_player.a" to "playing")
        assertFalse(musicStarted(playing, playing))
    }
}
