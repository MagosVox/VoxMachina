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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The words a browse that stopped short of the server's total shows, naming the items, are written
 * once ([BROWSE_STOPPED_ITEMS_CAUSE]) and used by name by the Jellyfin and Plex sources, so the two
 * lanes cannot drift into two sentences. (The sentences that name playlists, albums or entries
 * instead of items are other sentences.)
 */
class BrowseStoppedCauseSourceGrepTest {

    private fun mainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/java/com/voxmachinaaudio/player/network")
            if (candidate.exists()) return candidate
            val inApp = File(dir, "src/main/java/com/voxmachinaaudio/player/network")
            if (inApp.exists()) return inApp
            dir = dir.parentFile
        }
        error("main source root not found")
    }

    private fun code(file: File): String =
        file.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")

    @Test
    fun `the sentence is written once in the network tree`() {
        val sentence = "This browse stopped before the server finished; the items gathered so far are shown."
        val holders = mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" && code(it).contains(sentence) }.map { it.name }.toList()
        assertEquals(listOf("BrowsePageResult.kt"), holders)
        assertEquals(sentence, BROWSE_STOPPED_ITEMS_CAUSE)
    }

    @Test
    fun `Jellyfin and Plex end a stopped sweep with the shared constant, and write no sentence of their own for it`() {
        for (lane in listOf("jellyfin/JellyfinLibrarySource.kt", "plex/PlexLibrarySource.kt")) {
            val text = code(File(mainRoot(), lane))
            assertTrue("$lane emits the shared constant", Regex("""cause\s*=\s*BROWSE_STOPPED_ITEMS_CAUSE|partialOrError\([^)]*BROWSE_STOPPED_ITEMS_CAUSE""").containsMatchIn(text))
            assertTrue("$lane carries no copy of the sentence", !text.contains("finished; the items gathered so far are shown"))
        }
    }

    @Test
    fun `the same-items sentence is written once in the network tree, under library, and the lanes use it by name`() {
        val sentence = "The server sent the same items twice; the items gathered so far are shown."
        val holders = mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" && code(it).contains(sentence) }.toList()
        assertEquals("one holder: ${holders.map { it.name }}", 1, holders.size)
        assertTrue("held in the shared library package: ${holders.single().path}", holders.single().invariantSeparatorsPath.contains("/network/library/"))
        for (lane in listOf("jellyfin/JellyfinLibrarySource.kt", "plex/PlexLibrarySource.kt")) {
            val text = code(File(mainRoot(), lane))
            assertTrue("$lane names the shared constant", Regex("""BROWSE_SAME_ITEMS_CAUSE""").containsMatchIn(text))
            assertTrue("$lane defines no constant of its own for it", !Regex("""const\s+val\s+BROWSE_SAME_ITEMS_CAUSE""").containsMatchIn(text))
            assertTrue("$lane carries no copy of the sentence", !text.contains("sent the same items twice"))
        }
    }
}
