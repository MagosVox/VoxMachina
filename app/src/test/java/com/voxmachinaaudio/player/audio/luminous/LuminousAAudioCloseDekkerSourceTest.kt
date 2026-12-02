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

package com.voxmachinaaudio.player.audio.luminous

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Luminous Immersion G1 -- the AAudio sink's close-versus-publish protocol, pinned STRUCTURALLY.
 *
 * Why structural: `AAudioSink` cannot be built on the Windows host (it needs `eventfd`, `pthread_setname_np`, `semaphore.h`,
 * and the stream calls of `lumPublish` are compiled out of the host-test build), so a threaded host test of the counter would
 * test a copy of the protocol rather than the sink. What CAN be pinned from the source is the ORDER that makes the Dekker
 * pairing sound; a device run (the Regent's order) is what proves the race itself.
 *
 * Parsing: positions of named statements inside the bodies of `AAudioSink::lumPublish` and `AAudioSink::close`.
 */
class LuminousAAudioCloseDekkerSourceTest {

    private val src: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var found: File? = null
        while (dir != null && found == null) {
            for (rel in listOf("app/src/main/cpp/aaudio_sink.cpp", "src/main/cpp/aaudio_sink.cpp")) {
                val f = File(dir, rel)
                if (f.exists()) { found = f; break }
            }
            dir = dir.parentFile
        }
        (found ?: throw IllegalStateException("aaudio_sink.cpp not found")).readText()
    }

    private fun body(signature: String): String {
        val s = src.indexOf(signature)
        require(s >= 0) { "$signature not found" }
        val open = src.indexOf('{', s)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(open, i + 1) }
            }
            i++
        }
        error("unbalanced body of $signature")
    }

    private fun idx(text: String, needle: String): Int {
        val i = text.indexOf(needle)
        require(i >= 0) { "'$needle' not found" }
        return i
    }

    /**
     * TA1 (what tested): in `lumPublish`'s armed branch the in-publish counter is raised (`lumInPublish_.fetch_add`, seq_cst)
     *   BEFORE the `closing_` re-check (seq_cst), which precedes every stream call (`AAudioStream_getTimestamp`,
     *   `AAudioStream_getFramesRead`), which precede the counter's release (`fetch_sub`).
     * TA2 (user-observable): closing the audio stream while the waveform is being placed never crashes the app (no stream call on
     *   a closed stream).
     * TA3 (semantics): the Dekker pairing with close(): raise, re-check, touch; campaign section 4 (the taps' control threads
     *   never destabilise the transport path).
     */
    @Test
    fun lumPublish_raises_the_counter_then_rechecks_closing_then_touches_the_stream() {
        val b = body("void AAudioSink::lumPublish(bool force)")
        val add = idx(b, "lumInPublish_.fetch_add(1, std::memory_order_seq_cst)")
        val chk = idx(b, "closing_.load(std::memory_order_seq_cst)")
        val ts = idx(b, "AAudioStream_getTimestamp(")
        val rd = idx(b, "AAudioStream_getFramesRead(")
        val sub = idx(b, "lumInPublish_.fetch_sub(1")
        assertTrue("fetch_add must precede the closing_ re-check", add < chk)
        assertTrue("the closing_ re-check must precede every stream call", chk < ts && chk < rd)
        assertTrue("the counter is released after the stream calls", ts < sub && rd < sub)
    }

    /**
     * TA1 (what tested): in `close()` the `closing_` flag is set (seq_cst exchange) BEFORE the bounded wait on the in-publish
     *   counter (`lumInPublish_.load` seq_cst), which precedes `AAudioStream_close(stream_)`.
     * TA2 (user-observable): ending playback while the stage is reading never touches a freed audio stream.
     * TA3 (semantics): the other half of the Dekker pairing: set the flag, wait out any publisher that passed its re-check, then
     *   close. With the order in lumPublish, a publisher either sees closing_ and stands down or is waited for.
     */
    @Test
    fun close_sets_closing_then_waits_for_publishers_then_closes_the_stream() {
        val b = body("void AAudioSink::close()")
        val set = idx(b, "closing_.exchange(true, std::memory_order_seq_cst)")
        val wait = idx(b, "lumInPublish_.load(std::memory_order_seq_cst)")
        val close = idx(b, "AAudioStream_close(stream_)")
        assertTrue("closing_ must be set before waiting", set < wait)
        assertTrue("the wait must precede the stream close", wait < close)
    }

    /**
     * TA1 (what tested): `lumPublish` is gated on the lease: it returns before touching the stream unless `WantsTap()` (armed) or
     *   the pause/stop edge (`force && !playing`), and the stream is only read inside the `if (armed)` branch.
     * TA2 (user-observable): when the stage is not on screen, the audio stream is never asked for timestamps (no wasted work,
     *   no risk to the audio path).
     * TA3 (semantics): campaign L9 Power; section 5.1 Arm by lease.
     */
    @Test
    fun lumPublish_is_gated_on_the_lease_and_reads_the_stream_only_when_armed() {
        val b = body("void AAudioSink::lumPublish(bool force)")
        val gate = idx(b, "lumProducer_.WantsTap()")
        val ret = idx(b, "if (!armed && !(force && !playing)) return;")
        val armedBranch = idx(b, "if (armed) {")
        val ts = idx(b, "AAudioStream_getTimestamp(")
        assertTrue(gate < ret && ret < armedBranch && armedBranch < ts)
    }
}
