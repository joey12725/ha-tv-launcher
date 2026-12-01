package org.hatvlauncher.demo

import org.hatvlauncher.companion.CompanionClient
import org.hatvlauncher.plex.PlexClient

/**
 * Invented titles and artwork (android/app/src/main/assets/demo, drawn by tools/demo-art) shown when
 * the config has "demo": true and the matching service isn't set up. Nothing here is real media.
 */
object DemoData {
    fun continueWatching(): List<PlexClient.Item> = listOf(
        item("demo-1", "episode", "Harbor Lights", "Season 2 · Episode 4 · The Night Ferry", "harbor", .62f, 21),
        item("demo-2", "movie", "Copper Valley", "2024 · Movie", "valley", .35f, 74),
        item("demo-3", "episode", "The Long Orbit", "Season 1 · Episode 7 · Perihelion", "orbit", .18f, 38),
        item("demo-4", "episode", "Saltwater", "Season 3 · Episode 1 · Low Tide", "saltwater", .81f, 9),
        item("demo-5", "movie", "Paper Lanterns", "2022 · Movie", "lanterns", .5f, 52),
    )

    fun playlists(): List<CompanionClient.Playlist> = listOf(
        CompanionClient.Playlist("demo:playlist:1", "Sunday Morning", "file:///android_asset/demo/playlist-sunday.jpg", "Playlist"),
        CompanionClient.Playlist("demo:playlist:2", "Night Drive", "file:///android_asset/demo/playlist-night.jpg", "Playlist"),
        CompanionClient.Playlist("demo:playlist:3", "Focus", "file:///android_asset/demo/playlist-focus.jpg", "Playlist"),
    )

    /** What the assistant panel says in demo mode when no assistant is configured. */
    const val ASSISTANT_REPLY =
        "This is demo mode, so I'm not connected yet. Point \"assistant.url\" at your Hermes agent's API server " +
            "(for example http://hermes.local:8642/v1) and add its API_SERVER_KEY as \"apiKey\". Any other " +
            "OpenAI-compatible endpoint works too."

    private fun item(key: String, type: String, title: String, subtitle: String, art: String, progress: Float, left: Int) =
        PlexClient.Item(
            ratingKey = key, type = type, title = title, subtitle = subtitle,
            thumb = "asset://demo/$art.jpg", art = "asset://demo/$art.jpg", logo = null,
            progress = progress, remainingMin = left, showKey = null, seasonIndex = 1, episodeIndex = 1,
        )
}
