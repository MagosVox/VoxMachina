/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */


package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pins for what a JVM test cannot observe in the browse screen and the shell: that every
 * Play and Shuffle handler hands the tracks it was shown, or a shuffled copy of them, to
 * `onPlayTracks` with the container's queue label, that a row tap carries the same label, and
 * that the shell passes the label on to the queue start.
 */
class ContentDirectoryBrowsePlayRowSourcePinTest {

    private fun stripped(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relative")
            if (f.exists()) return f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")
            dir = dir.parentFile
        }
        error("$relative not found")
    }

    private val screen: String by lazy { squash(stripped("ui/screens/ContentDirectoryBrowseScreen.kt")) }
    private val shell: String by lazy { squash(stripped("MainActivity.kt")) }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    @Test
    fun `every Play All click passes the shown tracks, first one leading, and the label`() {
        val calls = Regex("""onPlayTracks\(displayTracks\.first\(\), displayTracks, queueLabel\)""").findAll(screen).count()
        assertEquals("the Tracks and album row and the artist page", 2, calls)
    }

    @Test
    fun `every Shuffle All click shuffles a copy of the shown tracks and passes it with the label`() {
        val shuffles = Regex("""val shuffled = displayTracks\.shuffled\(\) onPlayTracks\(shuffled\.first\(\), shuffled, queueLabel\)""").findAll(screen).count()
        assertEquals("both Shuffle All controls", 2, shuffles)
        assertTrue("no other shuffle of the shown list", Regex("""displayTracks\.shuffled\(\)""").findAll(screen).count() == 2)
    }

    @Test
    fun `Play folder and Shuffle folder pass the folder's queue with the label`() {
        assertTrue(screen.contains("onPlayTracks(queue.first(), queue, queueLabel)"))
    }

    @Test
    fun `a row tap passes the shown list, its own index and the label`() {
        assertTrue(screen.contains("onNetworkTrackTap(track, displayTracks, index, queueLabel)"))
    }

    @Test
    fun `the label is the container's name on album, artist, folder and playlist pages, and none elsewhere`() {
        assertTrue(screen.contains("val queueLabel: String? = networkQueueLabel(source, containerStack, rowKind)"))
    }

    @Test
    fun `the label rule names the container on album, artist, folder and playlist pages only`() {
        val raw = stripped("ui/screens/NetworkPlayRow.kt")
        val start = squash(raw).indexOf("val (containerId, title) = containerStack.last()")
        val rule = squash(raw).substring(start, minOf(squash(raw).length, start + 420))
        assertTrue(rule, rule.contains("rowKind == PlayRowKind.ALBUM_PAGE || rowKind == PlayRowKind.ARTIST_PAGE -> title"))
        assertTrue(rule, rule.contains("source.isFolderListing(containerId) && containerStack.size > 1 -> title"))
        assertTrue(rule, rule.contains("isPlaylistPage -> title"))
        assertTrue(rule, rule.contains("else -> null"))
    }

    @Test
    fun `the shell hands the label to the queue start for row taps and for Play and Shuffle`() {
        assertTrue(shell.contains("playbackVm.onNetworkTrackTap(track, allTracks, startIndex, scopeLabel) { onShowNowPlaying() }"))
        assertTrue(shell.contains("onPlayTracks = { track, allTracks, scopeLabel -> playbackVm.onNetworkTrackTap(track, allTracks, 0, scopeLabel) { } }"))
    }
}
