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


package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin for the network track tap: a tap on a very large list maps its requests off the main
 * thread, and only the latest tap starts playback (an earlier one still mapping is cancelled first,
 * and the other queue starts cancel it too). The start itself needs a bound playback service, which
 * a JVM test cannot stand up, so the structure is pinned in the comment-stripped source.
 */
class NetworkTrackTapSourcePinTest {

    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
            if (f.exists()) return f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            dir = dir.parentFile
        }
        error("PlaybackViewModel.kt not found")
    }

    private fun body(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val open = src.indexOf(") {", start).let { if (it >= 0) it + 2 else src.indexOf('{', start) }
        var depth = 0
        var i = open
        while (i < src.length) {
            if (src[i] == '{') depth++
            if (src[i] == '}') { depth--; if (depth == 0) return src.substring(open, i + 1) }
            i++
        }
        error("unbalanced")
    }

    @Test
    fun `a tap copies the list on the calling thread, cancels the previous tap, maps on the default dispatcher, starts, then reports started`() {
        val tap = body(source(), "fun onNetworkTrackTap(")
        val copy = tap.indexOf("ArrayList(allTracks)")
        val cancel = tap.indexOf("cancelPendingNetworkTap()")
        val launch = tap.indexOf("networkTapJob = viewModelScope.launch")
        val map = tap.indexOf("withContext(kotlinx.coroutines.Dispatchers.Default)")
        val start = tap.indexOf("startQueuePlaybackResolved(")
        val started = tap.indexOf("onStarted()")
        assertTrue("copy, cancel, launch, map, start, report: $copy $cancel $launch $map $start $started",
            copy in 0 until cancel && cancel < launch && launch < map && map < start && start < started)
        assertEquals("the mapping is the only work moved off the main thread", 1, Regex("withContext\\(").findAll(tap).count())
    }

    @Test
    fun `every other playback command cancels a pending tap so a slow tap cannot start last`() {
        val src = source()
        for (signature in listOf(
            "fun startQueuePlayback(", "fun startBitPerfectPlayback(", "fun play()", "fun pause()",
            "fun skipNext(", "fun skipPrevious(", "fun stopPlayback(", "fun jumpToQueueIndex(",
        )) {
            assertTrue("$signature must cancel the pending tap", body(src, signature).contains("cancelPendingNetworkTap()"))
        }
        assertTrue(body(src, "private fun cancelPendingNetworkTap(").contains("networkTapJob?.cancel()"))
    }

    @Test
    fun `a tap starts at the position it is given, never at the first track equal to the tapped one`() {
        val tap = body(source(), "fun onNetworkTrackTap(")
        assertTrue("the start position is a parameter", Regex("""fun onNetworkTrackTap\([^)]*startIndex: Int""").containsMatchIn(source()))
        assertTrue("no search of the list by equality", !tap.contains("indexOf("))
        val start = tap.substring(tap.indexOf("startQueuePlaybackResolved("))
        assertTrue("the queue starts at the given position: $start", start.startsWith("startQueuePlaybackResolved(requests, startIndex"))
    }
}
