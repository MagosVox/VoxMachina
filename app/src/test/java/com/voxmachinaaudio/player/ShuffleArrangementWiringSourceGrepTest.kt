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

package com.voxmachinaaudio.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Which callers ask for a shuffle to be arranged. These sites live in the activity, the screens, the engine and the
 * service, which no JVM test constructs, so the source is read.
 */
class ShuffleArrangementWiringSourceGrepTest {

    private fun source(path: String): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/$path"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            listOf(File(dir, rel), File(dir, "app/$rel")).firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
        }
        error("not found: $rel")
    }

    private fun String.body(from: String, to: String): String {
        val start = indexOf(from)
        require(start >= 0) { "not found: $from" }
        val end = indexOf(to, start + from.length)
        require(end > start) { "not found after $from: $to" }
        return substring(start, end)
    }

    /**
     * TA1: in the activity, the start call that follows each of the eleven local `.shuffled()` lists passes
     *   `shuffled = true`; no other call does; no Bit-Perfect start does; the server browse screen never does.
     * TA2: every Shuffle All on local songs is arranged; an ordinary play, the Bit-Perfect playlist and a server
     *   shuffle never are.
     * TA3: queue.Q10: a queue start made by hand that is shuffled.
     */
    @Test
    fun `every local shuffle all says it is shuffled and no other start does`() {
        val activity = source("MainActivity.kt")
        val shuffles = Regex("""\.shuffled\(\)""").findAll(activity).toList()
        assertEquals("local Shuffle All sites", 11, shuffles.size)
        for (site in shuffles) {
            val line = activity.substring(0, site.range.first).count { it == '\n' } + 1
            val call = activity.substring(activity.indexOf("startQueuePlayback(", site.range.last))
                .substringBefore(')')
            assertTrue("the start after line $line: $call", "shuffled = true" in call)
        }
        assertEquals(11, Regex("""shuffled = true""").findAll(activity).count())
        for (call in Regex("""startBitPerfectPlayback\([^)]*\)""").findAll(activity)) {
            assertTrue(call.value, "shuffled" !in call.value)
        }
        assertTrue("shuffled = true" !in source("ui/screens/ContentDirectoryBrowseScreen.kt"))
    }

    /**
     * TA1: the engine's two restarts of the queue's own tracks pass `keepOrder = true`.
     * TA2: a DAC that reconnects does not reshuffle the queue.
     * TA3: queue.Q10: no restart of the queue's own tracks reorders the queue.
     */
    @Test
    fun `both restarts keep the order`() {
        val engine = source("engine/PlaybackEngine.kt")
        for ((from, to) in listOf("fun tryRecovery()" to "fun tryAutoPlay()", "fun tryAutoPlay()" to "\n    }\n")) {
            val body = engine.replace("\r\n", "\n").body(from, to)
            assertTrue(from, Regex("""startQueuePlayback\([^)]*keepOrder = true""").containsMatchIn(body))
        }
    }

    /**
     * TA1: each hand-off of a queue start passes the two flags on: view model to service, or to the engine before the
     *   service is bound; service to engine; engine to bridge.
     * TA2: a Shuffle All started from a screen reaches the arrangement, and a restart reaches it as a restart.
     * TA3: queue.Q10: asked by a queue start made by hand that is shuffled; a restart reorders nothing.
     */
    @Test
    fun `a start carries its flags down to the bridge`() {
        fun code(path: String) = source(path).replace("\r\n", "\n")
        val viewModel = code("ui/viewmodel/PlaybackViewModel.kt")
        for (handOff in listOf(
            "startQueuePlaybackResolved(tracks, startIndex, shuffled)",
            "svc.requestStartQueuePlayback(tracks, startIndex, shuffled)",
            "engine?.startQueuePlayback(tracks, startIndex, shuffled = shuffled)",
        )) assertTrue(handOff, handOff in viewModel)
        val service = code("service/PlaybackService.kt").body("fun requestStartQueuePlayback(", "\n    }\n")
        assertTrue(service, "engine.startQueuePlayback(tracks, startIndex, shuffled)" in service)
        val engine = code("engine/PlaybackEngine.kt").body("fun startQueuePlayback(", "\n    }\n")
        assertTrue(engine, "queueEventBridge.startQueuePlayback(tracks, startIndex, shuffled, keepOrder)" in engine)
    }

    /**
     * TA1: the service's resolver builds each song's ends from the grid's head period and then its tail period.
     * TA2: the end of one song is matched with the start of the next, not the other way round.
     * TA3: queue.Q10: head tempo against the tail of the track before.
     */
    @Test
    fun `the service maps the head to the head and the tail to the tail`() {
        val resolver = source("service/PlaybackService.kt").body("engine.tempoEndsResolver =", "engine.usbOwnsOutput =")
        assertTrue(resolver, Regex("""Ends\(\s*grid\.head\.periodSec,\s*grid\.tail\.periodSec,?\s*\)""").containsMatchIn(resolver))
    }

    /**
     * TA1: the service sets the engine's beat resolver, which drops a row that no longer describes its song, and an
     *   ownership predicate true for USB alone; the return to USB publishes the queue.
     * TA2: the arrangement happens on a real device, never under the Android mixer, and the button shows the true state
     *   after a return from it.
     * TA3: queue.Q10: USB pipeline owning the output.
     */
    @Test
    fun `the service wires the read, the owner and the publish on return`() {
        val service = source("service/PlaybackService.kt").replace("\r\n", "\n")
        assertTrue("engine.tempoEndsResolver =" in service)
        assertTrue(
            "a row that no longer describes its song gives no ends",
            "takeIf { row.describesAudioOfSong() }" in service.body("engine.tempoEndsResolver =", "engine.usbOwnsOutput ="),
        )
        assertTrue(Regex("""engine\.usbOwnsOutput = \{[^}]*(==|is)\s*OutputOwner\.Usb\s*\}""").containsMatchIn(service))
        assertTrue("publishQueueAfterReturn()" in service.body("fun flipHereticalToUsb(", "\n    }\n"))
    }
}
