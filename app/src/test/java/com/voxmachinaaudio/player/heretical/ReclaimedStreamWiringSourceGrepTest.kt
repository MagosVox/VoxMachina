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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Reclaimed Stream — whole-rite wiring witness.
 *
 * **Source-structural test, by necessity (Law XIV).** The seams under proof live in native C++
 * (`aaudio_sink.cpp` — the AAudio error callback, the watchdog thread, and the SPSC producer loop),
 * across the JNI bridge, and in JNI-coupled Kotlin sessions that construct real `AAudioStream` /
 * `android.media.AudioTrack` handles. None can be driven in pure JVM. Precedent for the source-grep
 * witness: [ReleasedTrackTeardownSourceGrepTest] and
 * [com.voxmachinaaudio.player.data.StilledVigilG1WiringSourceGrepTest].
 *
 * **Honest scope:** this witnesses the *wiring discipline* — that the deadlock-break, the reconnect
 * trigger, the bounded joins, and the AudioTrack recovery are present in the assembled source. It
 * does NOT and cannot witness runtime behaviour on a device (an actual disconnect+resume, the real
 * `sem_post` wake, AudioFlinger track reclamation). A green run here is "the rite is wired," not
 * "the wedge is healed in CI" — that is the Regent's field re-test.
 *
 * Every assertion is RED against the pre-rite source (no wakeProducer on the error/trip paths, a
 * worker CAS that aborted the reconnect, unbounded pacing joins, no DEAD_OBJECT recovery).
 */
class ReclaimedStreamWiringSourceGrepTest {

    // ══ GATE A — native: break the deadlock (aaudio_sink.cpp / aaudio_sink.h) ═════════════════

    @Test
    fun gateA_errorCallback_wakes_the_parked_producer() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val errBody = sliceFn(cpp, "AAudioSink::errorCallback")
        assertTrue(
            "errorCallback MUST call wakeProducer() — without it the parked pacing thread never " +
                "unblocks on disconnect and every command wedges on aaudioJob.join() (the field bug).",
            Regex("""wakeProducer\(\)""").containsMatchIn(errBody),
        )
    }

    @Test
    fun gateA_watchdogTrip_wakes_the_parked_producer() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        val wd = sliceFn(cpp, "AAudioSink::runWatchdog")
        assertTrue(
            "The watchdog Trip path MUST call wakeProducer() — a silent-MMAP trip strands the " +
                "pacing thread identically to a disconnect.",
            Regex("""wakeProducer\(\)""").containsMatchIn(wd),
        )
    }

    @Test
    fun gateA_producer_returns_Reconnecting_on_trip_in_both_write_paths() {
        val cpp = stripC(readSource("src/main/cpp/aaudio_sink.cpp"))
        for (fn in listOf("AAudioSink::writeFloat", "AAudioSink::writeBytes")) {
            val body = sliceFn(cpp, fn)
            assertTrue(
                "$fn MUST read the disconnect/watchdog trip atomics (A1) so the woken producer " +
                    "exits cleanly instead of re-parking on a dead-callback ring.",
                body.contains("reconnectInFlight_.load") && body.contains("watchdogTripped_.load"),
            )
            assertTrue(
                "$fn MUST return WriteResult::Reconnecting on the trip (A1) — the dormant rescue " +
                    "the header documents.",
                Regex("""return\s+WriteResult::Reconnecting""").containsMatchIn(body),
            )
        }
    }

    @Test
    fun gateA_header_no_longer_claims_native_never_emits_Reconnecting() {
        val h = stripC(readSource("src/main/cpp/aaudio_sink.h"))
        assertFalse(
            "After the A1 amendment, no stale attestation that the native producer NEVER emits " +
                "Reconnecting may survive (Law XVI). The enum + writeFloat/writeBytes notes were corrected.",
            Regex("""never\s+emitted\s+by\s+native""").containsMatchIn(h) ||
                Regex("""never\s+returns\s+Reconnecting""").containsMatchIn(h) ||
                Regex("""never\s+emitted\s+natively""").containsMatchIn(h),
        )
    }

    // ══ GATE B — Kotlin: fire the dormant reconnect (the [P0-2] CAS collision) ════════════════

    @Test
    fun gateB_worker_no_longer_CAS_collides_on_reconnectInFlight() {
        val worker = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalReconnectWorker.kt"))
        assertFalse(
            "runReconnect MUST NOT call sink.tryAcquireReconnect() — the errorCallback/watchdog " +
                "already CAS the same reconnectInFlight_ false→true, so the worker acquire would " +
                "ALWAYS fail and silently abort the reconnect ([P0-2]).",
            worker.contains("tryAcquireReconnect("),
        )
    }

    @Test
    fun gateB_dedup_chain_is_signal_layer_owned() {
        val session = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioStreamingSession.kt"))
        assertTrue(
            "signalReconnectOnce must guard a single trySend per cycle (reconnectSignalledOnce).",
            session.contains("reconnectSignalledOnce") && session.contains("signalReconnectOnce"),
        )
        assertTrue(
            "reconnectSignal must be a capacity-1 channel (the dedup backstop the worker CAS used to provide).",
            Regex("""reconnectSignal[^=]*=\s*Channel\(capacity\s*=\s*1\)""").containsMatchIn(session),
        )
    }

    // ══ GATE C — bounded join (defense-in-depth against any future strand) ════════════════════

    @Test
    fun gateC_pacing_join_timeout_constant_exists() {
        val mgr = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        assertTrue(
            "PACING_JOIN_TIMEOUT_MS must exist — the bound that prevents any producer-thread strand " +
                "from hanging every command under sessionMutex (the field wedge was an UNbounded join).",
            Regex("""PACING_JOIN_TIMEOUT_MS\s*=\s*\d""").containsMatchIn(mgr),
        )
    }

    @Test
    fun gateC_both_pacing_joins_are_bounded_in_stopActiveSession() {
        val mgr = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        val body = sliceFn(mgr, "fun stopActiveSession")
        assertTrue(
            "The AudioTrack pacing job MUST be bounded (boundedJoin(job, PACING_JOIN_TIMEOUT_MS)).",
            Regex("""boundedJoin\(job,\s*PACING_JOIN_TIMEOUT_MS\)""").containsMatchIn(body),
        )
        assertTrue(
            "The AAudio pacing job — the job that WEDGED — MUST be bounded " +
                "(boundedJoin(aaudioJob, PACING_JOIN_TIMEOUT_MS)).",
            Regex("""boundedJoin\(aaudioJob,\s*PACING_JOIN_TIMEOUT_MS\)""").containsMatchIn(body),
        )
        assertTrue(
            "On the AAudio join timeout the live sink MUST be force-closed (close() wakes the " +
                "stranded producer) so the re-join can complete.",
            body.contains("currentSink") && Regex("""\.close\(\)""").containsMatchIn(body),
        )
        // Scrutator-Primus [P2-1]: the force-close fallback RE-JOIN must itself be bounded —
        // a bare aaudioJob?.join() there would re-wedge under NonCancellable if close() threw
        // before its own wakeProducer().
        assertFalse(
            "No bare unbounded aaudioJob?.join() may remain in stopActiveSession — the force-close " +
                "fallback re-join must be bounded, or the defense-in-depth path can itself wedge.",
            Regex("""aaudioJob\?\.join\(\)""").containsMatchIn(body),
        )
        assertTrue(
            "The force-close re-join must use the bounded FORCE_CLOSE_REJOIN_TIMEOUT_MS.",
            body.contains("FORCE_CLOSE_REJOIN_TIMEOUT_MS"),
        )
    }

    // ══ GATE D — AudioTrack DEAD_OBJECT recovery (HereticalStreamingSession / sink / factory) ══

    @Test
    fun gateD_deadObject_branch_precedes_the_generic_negative_throw_in_both_arms() {
        val body = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt"))
        // Both write arms must check ERROR_DEAD_OBJECT (recoverable) BEFORE the generic `written < 0`
        // throw, so other negatives (e.g. -3 INVALID_OPERATION) still abort and only -6 recovers.
        val deadIdxs = Regex("""written\s*==\s*AudioTrack\.ERROR_DEAD_OBJECT""")
            .findAll(body).map { it.range.first }.toList()
        val negIdxs = Regex("""if\s*\(written\s*<\s*0\)""").findAll(body).map { it.range.first }.toList()
        assertTrue("Expected the DEAD_OBJECT branch in BOTH write arms (float + byte).", deadIdxs.size >= 2)
        assertTrue("Expected the generic `written < 0` throw in BOTH write arms.", negIdxs.size >= 2)
        // Each generic-negative guard must be preceded by a DEAD_OBJECT guard.
        for (neg in negIdxs) {
            assertTrue(
                "Every `written < 0` throw must be preceded by an `== ERROR_DEAD_OBJECT` recovery " +
                    "branch — otherwise a -6 would throw instead of recovering.",
                deadIdxs.any { it < neg },
            )
        }
    }

    @Test
    fun gateD_recovery_is_device_gated_bounded_and_resumes_at_chunk_boundary() {
        val body = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt"))
        val rec = sliceFn(body, "fun recoverDeadAudioTrack")
        assertTrue(
            "Recovery MUST consult the injected device-presence probe FIRST (device-gone → STOP, " +
                "never a silent re-route).",
            rec.contains("deviceStillPresentFn()"),
        )
        assertTrue(
            "Recovery MUST be bounded (DEAD_OBJECT_MAX_ATTEMPTS) so it cannot re-strand the pacing thread.",
            rec.contains("DEAD_OBJECT_MAX_ATTEMPTS"),
        )
        assertTrue(
            "Recovery MUST check stopRequested so teardown stays responsive.",
            rec.contains("stopRequested"),
        )
        assertTrue(
            "Recovery MUST rebuild via the no-Closed recreate path (recreateForRecovery).",
            rec.contains("recreateForRecovery"),
        )
        assertTrue(
            "Recovery MUST verify the rebuilt track landed on the intended endpoint (post-recreate route check).",
            rec.contains("preferredDeviceId") && rec.contains("routedDevice"),
        )
        // Chunk-boundary resume: the write arms reset offset to 0 and remaining to the full chunk.
        assertTrue(
            "On successful recovery the float arm MUST reset offsetInFloats=0 / remainingFloats=full chunk.",
            Regex("""offsetInFloats\s*=\s*0""").containsMatchIn(body) &&
                Regex("""remainingFloats\s*=\s*floatsRead\s*\*\s*2""").containsMatchIn(body),
        )
        assertTrue(
            "On successful recovery the byte arm MUST reset offsetInBytes=0 / remaining=full chunk.",
            Regex("""offsetInBytes\s*=\s*0""").containsMatchIn(body) &&
                Regex("""remaining\s*=\s*bytesRead""").containsMatchIn(body),
        )
    }

    @Test
    fun gateD_sink_recreate_in_place_does_not_emit_Closed() {
        val sink = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAudioTrackSink.kt"))
        val rec = sliceFn(sink, "fun recreateForRecovery")
        assertTrue("recreateForRecovery must exist (rebuild the track in place).", rec.isNotBlank())
        assertFalse(
            "recreateForRecovery MUST NOT emit HereticalPosture.Closed — a terminal-Closed blip " +
                "mid-recovery would jar the UI / could be mistaken for teardown.",
            rec.contains("HereticalPosture.Closed"),
        )
        assertTrue(
            "The sink must expose preferredDeviceId for the session's no-silent-re-route check.",
            sink.contains("val preferredDeviceId"),
        )
    }

    @Test
    fun gateD_factory_injects_the_real_device_presence_probe() {
        val factory = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "The factory MUST build a real deviceStillPresentFn (getDevices-backed) and inject it — " +
                "leaving the session on the default { true } would disable the device-gone guard in production.",
            factory.contains("deviceStillPresentFn") &&
                Regex("""getDevices\(AudioManager\.GET_DEVICES_OUTPUTS\)""").containsMatchIn(factory),
        )
        assertTrue(
            "The probe's indeterminate (catch) path MUST be the safe default = STOP (false).",
            Regex("""deviceStillPresentFn\s*=\s*deviceStillPresentFn""").containsMatchIn(factory),
        )
    }

    // ── Regression guard — the Wayward reconnect machinery is still wired (template intact) ────

    @Test
    fun regression_wayward_reconnect_survival_branches_intact() {
        val session = stripC(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioStreamingSession.kt"))
        assertTrue(
            "The pacing loop's WriteResult.Reconnecting survival branch (Wayward Rite) must remain — " +
                "A1 now FEEDS it; it must not have been disturbed.",
            session.contains("WriteResult.Reconnecting") && session.contains("signalReconnectOnce()"),
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────────────

    /** Strip C/C++/Kotlin block + line comments so prose mentioning a token (e.g. an explanatory
     *  comment that says "never emitted") cannot fool a structural assertion. Only code remains. */
    private fun stripC(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    /**
     * Best-effort slice of a single function/method body from comment-stripped source: from the
     * signature match to the next top-level signature of the same kind, or end-of-file. Used to
     * scope a token assertion to one function (e.g. wakeProducer() inside errorCallback, not anywhere).
     * Brace-balanced from the first `{` after the signature.
     */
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
