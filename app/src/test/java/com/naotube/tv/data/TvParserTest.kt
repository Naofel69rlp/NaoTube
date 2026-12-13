/*
 * NaoTube — client YouTube pour Android TV
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.naotube.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real answers of YouTube's TV interface, saved by ci/tv-api-dump.sh. */
class TvParserTest {

    private fun load(name: String): JSONObject =
        JSONObject(javaClass.getResource("/tv/$name.json")!!.readText())

    @Test
    fun channelPage() {
        val page = TvParser.page(load("channel"))
        println("channel: ${page.shelves.size} rows: " + page.shelves.joinToString { "${it.title} (${it.videos.size}v/${it.channels.size}c/${it.playlists.size}p)" })
        assertTrue(page.shelves.size >= 8)
        val videos = page.shelves.flatMap { it.videos }
        assertTrue(videos.size > 50)
        videos.forEach { v ->
            assertEquals(11, v.id.length)
            assertTrue(v.title.isNotBlank())
            assertTrue(v.url.endsWith(v.id))
        }
        val first = page.shelves.first().videos.first()
        println("first video: $first")
        assertTrue(first.durationSec > 0)
        assertTrue(first.channelName.isNotBlank())
        assertTrue(first.channelUrl.startsWith("https://www.youtube.com/"))
        assertTrue(page.shelves.any { it.channels.isNotEmpty() })
        assertTrue(page.shelves.any { it.playlists.isNotEmpty() })
        assertTrue(page.shelves.any { it.continuation != null })
        assertTrue(videos.any { it.isShort })
        page.shelves.flatMap { it.channels }.forEach { assertTrue(it.url.contains("/channel/UC")) }
    }

    @Test
    fun musicPage() {
        val page = TvParser.page(load("music"))
        val playlists = page.shelves.flatMap { it.playlists }
        println("music: ${playlists.size} playlists, first ${playlists.firstOrNull()}")
        assertTrue(playlists.size >= 10)
        playlists.forEach { assertTrue(it.browseId.startsWith("VL")) }
    }

    @Test
    fun signedOutPages() {
        val subs = TvParser.page(load("subscriptions"))
        assertTrue(subs.needsSignIn)
        assertTrue(subs.shelves.isEmpty())
        assertNotNull(TvParser.page(load("home")))
    }
}
