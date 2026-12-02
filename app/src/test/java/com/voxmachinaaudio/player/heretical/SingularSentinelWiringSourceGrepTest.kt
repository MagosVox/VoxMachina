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

package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Singular Sentinel — reap-and-rearm wiring witness.
 *
 * **Source-structural test, by necessity (Law XIV).** The crash and its fix live in native C++
 * (`aaudio_sink.cpp` — `AAudioSink::start()` re-entry on resume-from-pause, and the watchdog
 * thread loop) across the JNI bridge. None can be driven in pure JVM (a real `std::terminate`,
 * a real `pthread` join, a live AAudio stream). Precedent for the source-grep witness:
 * [ReclaimedStreamWiringSourceGrepTest]. The watchdog FSM itself is host-tested directly in
 * `aaudio_sink_tests.cpp` (the `WatchdogFSM, Sentinel_*` cases) — this complements that with the
 * wiring discipline the FSM tests cannot see.
 *
 * **Honest scope:** witnesses that the reap-and-rearm is PRESENT and correctly shaped (retire flag
 * distinct from closing_, join before re-arm, offered-counter reset, both closing_ race guards, the
 * watchdog loop honoring the retire flag). It does
 * NOT witness runtime behaviour on a device (an actual pause→resume, the real join latency) — that
 * is the Regent's field re-test.
 *
 * Every assertion is RED against the pre-rite source (a bare `watchdogThread_ = std::thread(...)`
 * move-assign with no reap, no retire flag, no offered reset).
 */
class SingularSentinelWiringSourceGrepTest {

    // ══ Header — the retire signal, distinct from closing_ ════════════════════════════════════

    @Test
    fun header_declares_watchdogRetire_atomic() {
        val h = stripC(readSource("src/main/cpp/aaudio_sink.h"))
        assertTrue(
            "aaudio_sink.h MUST declare std::atomic<bool> watchdogRetire_ — the reap signal that " +
                "retires the prior watchdog on a resume re-start WITHOUT corrupting teardown state " +
                "(it must be distinct from closing_).",
            Regex("""std::atomic<bool>\s+watchdogRetire_""").containsMatchIn(h),
        )
    }

    // ══ start() — reap-and-rearm: race-guard, join-before-rearm, offered reset ════════════════

    @Test
    fun start_reaps_the_prior_watchdog_before_rearming() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val body = sliceFn(cpp, "AAudioSink::start")
        assertTrue(
            "start() MUST set watchdogRetire_ true to retire the prior watchdog before joining it.",
            Regex("""watchdogRetire_\.store\(true""").containsMatchIn(body),
        )
        assertTrue(
            "start() MUST join the prior watchdog (making the move-assign target non-joinable so the " +
                "assignment never calls std::terminate()).",
            Regex("""watchdogThread_\.join\(\)""").containsMatchIn(body),
        )
        assertTrue(
            "start() MUST clear watchdogRetire_ false after the join so the fresh watchdog runs.",
            Regex("""watchdogRetire_\.store\(false""").containsMatchIn(body),
        )
        // Ordering: retire(true) → join → retire(false) → spawn. The join must sit between the two
        // stores, and the (re)spawn after them.
        val idxTrue  = Regex("""watchdogRetire_\.store\(true""").find(body)!!.range.first
        val idxJoin  = Regex("""watchdogThread_\.join\(\)""").find(body)!!.range.first
        val idxFalse = Regex("""watchdogRetire_\.store\(false""").find(body)!!.range.first
        val idxSpawn = Regex("""watchdogThread_\s*=\s*std::thread""").find(body)!!.range.first
        assertTrue("Retire(true) must precede the join.", idxTrue < idxJoin)
        assertTrue("The join must precede retire(false).", idxJoin < idxFalse)
        assertTrue("The (re)spawn must follow the reap.", idxFalse < idxSpawn)
    }

    @Test
    fun start_resets_the_offered_counter_in_the_reap() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val body = sliceFn(cpp, "AAudioSink::start")
        assertTrue(
            "start() MUST reset framesOfferedToRing_ to 0 before re-arming — the counter is cumulative-" +
                "since-construction and an un-reset value makes a fresh Startup watchdog false-trip a " +
                "healthy resume (offered>>burst*8 in the warm-start window).",
            Regex("""framesOfferedToRing_\.store\(0""").containsMatchIn(body),
        )
        // The reset must land AFTER the join (no concurrent reader) and BEFORE the respawn.
        val idxReset = Regex("""framesOfferedToRing_\.store\(0""").find(body)!!.range.first
        val idxSpawn = Regex("""watchdogThread_\s*=\s*std::thread""").find(body)!!.range.first
        assertTrue("The offered reset must precede the (re)spawn.", idxReset < idxSpawn)
    }

    @Test
    fun start_guards_the_reap_against_a_concurrent_close() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val body = sliceFn(cpp, "AAudioSink::start")
        // Two closing_ guards: one before the reap, one after the (possibly blocking) join — so
        // close() and the pacing thread never both join() the same std::thread (UB), and no fresh
        // watchdog is spawned into a dying sink.
        val guards = Regex("""closing_\.load\(std::memory_order_acquire\)""").findAll(body).count()
        assertTrue(
            "start() MUST guard the reap with at least two closing_ checks (pre-reap + post-join) to " +
                "discharge the retire/close double-join race. Found $guards.",
            guards >= 2,
        )
    }

    // ══ runWatchdog — the loop honors the retire flag, exiting WITHOUT tripping ════════════════

    @Test
    fun watchdog_loop_honors_the_retire_flag() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val wd = sliceFn(cpp, "AAudioSink::runWatchdog")
        assertTrue(
            "runWatchdog's poll loop MUST exit on watchdogRetire_ (in addition to closing_) so a " +
                "resume re-start can retire it; the retire path falls through to watchdog_exit WITHOUT " +
                "setting the trip atomics (a clean handover, not a stall).",
            Regex("""watchdogRetire_\.load""").containsMatchIn(wd),
        )
    }

    // ── Helpers (mirrored from ReclaimedStreamWiringSourceGrepTest) ───────────────────────────

    private fun stripC(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun sliceFn(stripped: String, signature: String): String {
        val start = stripped.indexOf(signature)
        if (start < 0) return ""
        val open = stripped.indexOf('{', start)
        if (open < 0) return ""
        var depth = 0
        var i = open
        while (i < stripped.length) {
            when (stripped[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return stripped.substring(start, i + 1) }
            }
            i++
        }
        return stripped.substring(start)
    }

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
