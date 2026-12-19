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
 * Source pins for the shell's network-browse wiring, which a JVM test cannot run: a successful
 * login edit ends the open browse of that server; the browse route shows the waiting header until
 * the saved view choice is read; and a track tap opens Now Playing only after the start.
 */
class MainActivityNetworkBrowseWiringSourcePinTest {

    private val src: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
            if (f.exists()) return@lazy f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            dir = dir.parentFile
        }
        error("MainActivity.kt not found")
    }

    @Test
    fun `a login edit pops the browse entry of that server and clears the held navigation`() {
        val start = src.indexOf("onServerLoginEdited = { serverId ->")
        assertTrue("handler not found", start >= 0)
        val handler = src.substring(start, minOf(src.length, start + 1200))
        assertTrue(handler, handler.contains("""arguments?.getString("serverId") == serverId"""))
        val pop = handler.indexOf("popBackStack(Screen.ContentDirectoryBrowse.route, inclusive = true)")
        val clear = handler.indexOf("playbackVm.clearNetworkNavigation()")
        assertTrue(handler, pop in 0 until clear)
    }

    @Test
    fun `only the Subsonic login edit reports to the shell, called directly`() {
        assertEquals(1, Regex("""\.afterEdit\(serverId\)""").findAll(src).count())
        val call = src.indexOf(").afterEdit(serverId)")
        assertTrue(src.substring(maxOf(0, call - 400), call).contains("ServerEnrollmentFacade.editCredentials("))
        assertTrue(src.contains("is com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome.Success"))
        assertTrue("the shell is told directly, not through a launched coroutine", !src.contains("launch { onServerLoginEdited"))
    }

    @Test
    fun `the browse route waits on the restored view choice and shows the waiting header meanwhile`() {
        val cond = src.indexOf("val waitsForView = !networkViewRestored &&")
        assertTrue(cond >= 0)
        assertTrue(
            "only a lane that offers views waits",
            src.substring(cond, cond + 250).contains("browseViews()?.value?.isNotEmpty() == true"),
        )
        val gate = src.indexOf("if (waitsForView)")
        assertTrue(gate >= 0)
        val window = src.substring(gate, minOf(src.length, gate + 700))
        assertTrue(window, window.contains("ContentDirectoryBrowseWaiting("))
        assertTrue(window, window.contains("return@composable"))
    }

    @Test
    fun `a track tap opens Now Playing from the started callback, not right after the call`() {
        assertTrue(src.contains("playbackVm.onNetworkTrackTap(track, allTracks, startIndex, scopeLabel) { onShowNowPlaying() }"))
        assertTrue(!Regex("""onNetworkTrackTap\(track, allTracks, startIndex, scopeLabel\)\s*\n\s*onShowNowPlaying\(\)""").containsMatchIn(src))
    }
}
