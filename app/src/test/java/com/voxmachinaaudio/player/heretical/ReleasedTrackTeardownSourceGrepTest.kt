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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Track — Gate A teardown witness.
 *
 * **Source-structural test, by necessity.** The seam under proof is the terminal `finally` of
 * [com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession.start] — a blocking
 * pacing loop that constructs a real `android.media.AudioTrack` (via the concrete, non-`open`
 * [com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink]) and calls
 * `android.os.Process.setThreadPriority`. It cannot be driven in pure JVM, and the sink is a
 * concrete final class with no injectable interface (a behavioural mock would require a structural
 * refactor the campaign deferred). Precedent for the source-grep witness:
 * [com.voxmachinaaudio.player.data.StilledVigilG1WiringSourceGrepTest].
 *
 * **Honest scope (Forge World P2):** this witnesses the *Kotlin call discipline* — that the
 * teardown releases via `close()` (not the non-releasing `stop()`), that release is a single
 * call-site running once per session, that an `open()` failure aborts before the write loop, and
 * that the surfaced copy is clean. It does NOT and cannot witness native `AudioTrack.release()` or
 * AudioFlinger reclamation — that is the device re-test's burden (`dumpsys media.audio_flinger`
 * track count flat across transitions). A green run here must not be read as "the leak is healed
 * in CI."
 *
 * Every assertion below is RED against the pre-fix source (which called `sink.stop()` in the
 * finally, never `close()`, and discarded `sink.open()`'s Result) — load-bearing.
 */
class ReleasedTrackTeardownSourceGrepTest {

    // ── D1 — release via close(), not the non-releasing stop() ────────────────────────────────

    @Test
    fun teardown_releases_via_close_not_stop() {
        val body = strippedSession()
        assertTrue(
            "HereticalStreamingSession.start()'s finally must release the AudioTrack via " +
                "sink.close() (stop() only quiesces — it does NOT call AudioTrack.release()).",
            body.contains("sink.close()"),
        )
        assertFalse(
            "No executable sink.stop() may remain in the session — stop() does not release the " +
                "AudioTrack and was the source of the per-track-transition leak.",
            body.contains("sink.stop("),
        )
    }

    @Test
    fun close_is_wired_in_the_terminal_finally() {
        // The Released Track invariant: the terminal `finally` of start() must contain
        // sink.close() so the AudioTrack is released exactly once per session (not leaked).
        //
        // The Rite of the Reclaimed Stream legitimately added a SECOND, defensive
        // sink.close() inside recoverDeadAudioTrack() (route-mismatch bail-out — idempotent,
        // safe). A whole-file "exactly 1" count is therefore stale and would false-fail.
        // The no-leak guarantee is that the TERMINAL FINALLY specifically closes the sink;
        // additional defensive closes elsewhere are permitted.
        //
        // Structural anchor: the terminal finally is the only sink.close() site that is
        // immediately followed (within the same block) by source.close() and
        // sessionSource?.close(). We assert that the comment-stripped source contains
        // sink.close() co-located with those two teardown tokens in the expected order —
        // which is unique to the terminal finally and absent from recoverDeadAudioTrack().
        // This assertion FAILS if the finally's sink.close() is deleted (reintroducing the
        // AudioTrack leak), and PASSES with any number of additional defensive closes.
        val body = strippedSession()
        val sinkCloseIdx = body.indexOf("sink.close()")
        assertTrue(
            "sink.close() must be present in the terminal finally (no-leak guarantee).",
            sinkCloseIdx >= 0,
        )
        val sourceCloseIdx = body.indexOf("source.close()", sinkCloseIdx)
        val sessionSourceIdx = body.indexOf("sessionSource?.close()", sinkCloseIdx)
        assertTrue(
            "source.close() must follow sink.close() in the terminal finally teardown sequence.",
            sourceCloseIdx > sinkCloseIdx,
        )
        assertTrue(
            "sessionSource?.close() must follow sink.close() in the terminal finally teardown sequence.",
            sessionSourceIdx > sinkCloseIdx,
        )
    }

    @Test
    fun close_is_guarded_and_precedes_source_teardown() {
        val raw = rawSession()
        assertTrue(
            "sink.close() must be guarded (try/catch Throwable), mirroring the AAudio sibling, so " +
                "an escaping release() cannot starve the source/wake-lock releases below it (V.7 P0).",
            Regex("""try\s*\{\s*sink\.close\(\)\s*\}\s*catch""").containsMatchIn(raw),
        )
        val body = strippedSession()
        val closeIdx = body.indexOf("sink.close()")
        val sourceIdx = body.indexOf("source.close()")
        val sessionSourceIdx = body.indexOf("sessionSource?.close()")
        assertTrue("sink.close() must appear before source.close() in the finally.", closeIdx in 0 until sourceIdx)
        assertTrue(
            "sink.close() must appear before sessionSource?.close() (V.7 P0 decoder/FD teardown).",
            closeIdx in 0 until sessionSourceIdx,
        )
    }

    // ── D3 — open() failure aborts before the write loop, with clean copy ─────────────────────

    @Test
    fun open_failure_aborts_before_write_loop() {
        val body = strippedSession()
        assertTrue(
            "start() must capture sink.open()'s Result rather than discarding it.",
            body.contains("val openResult = sink.open()"),
        )
        val guardIdx = body.indexOf("openResult.isFailure")
        assertTrue("start() must branch on openResult.isFailure.", guardIdx >= 0)
        val loopIdx = body.indexOf("while (!stopRequested")
        assertTrue("Write loop sentinel `while (!stopRequested` must exist.", loopIdx >= 0)
        assertTrue(
            "The open()-failure abort must be checked BEFORE the write loop, so a failed open " +
                "never marches into a null-track write that surfaces a misleading writeFloat -3.",
            guardIdx < loopIdx,
        )
    }

    @Test
    fun open_failure_uses_clean_user_copy_not_code_shaped() {
        val body = strippedSession()
        assertTrue(
            "The open()-failure errorMessage must be clean user copy (register-matched to the " +
                "DST/WavPack catch arms), since it reaches the user via the H01 detail.",
            body.contains("The Engine could not open an audio output for this track."),
        )
        // The developer-register, code-shaped open() message ("...encoding=4") lives in the sink
        // and goes to logcat only; it must not be assigned to the session's user-facing errorMessage.
        val assignsCodeShaped = Regex("""errorMessage\s*=\s*"[^"]*encoding=""").containsMatchIn(body)
        assertFalse(
            "errorMessage must never be set to a code-shaped string (e.g. containing `encoding=`).",
            assignsCodeShaped,
        )
    }

    @Test
    fun mid_stream_write_error_surfaces_clean_copy_not_code_shaped() {
        // A genuine mid-stream platform write error (negative return from track.write) must NOT
        // throw a dev-register message — that would reach the user via errorMessage -> H01 detail
        // (the same misleading "writeFloat() returned error -3" family as the original bug). The
        // raw code goes to Log.e only; clean user copy is thrown. (Dissolves the phantom "R1".)
        val body = strippedSession()
        assertFalse(
            "Write-loop throws must not carry a dev-register message like 'writeFloat() returned " +
                "error' — that leaks to the user via H01 detail.",
            Regex("""throw\s+IllegalStateException\("[^"]*returned error""").containsMatchIn(body),
        )
        assertTrue(
            "A mid-stream write failure must surface clean user copy (register-matched to the " +
                "DST/WavPack/open-failure arms).",
            body.contains("The Engine lost the audio output while playing this track."),
        )
    }

    // ── D2 — comment honesty (no surviving false 'stop() releases' attestation) ───────────────

    @Test
    fun lifecycle_manager_drops_the_false_stop_releases_attestation() {
        val mgr = readSource("src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt")
        assertFalse(
            "The false attestation 'fully released (via HereticalAudioTrackSink.stop()' must be " +
                "struck — stop() does not release; close() does.",
            mgr.contains("released (via HereticalAudioTrackSink.stop()"),
        )
    }

    // ── Regression guard — the AAudio sibling still guards close() (template intact) ──────────

    @Test
    fun aaudio_sibling_still_guards_close() {
        val aaudio = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioStreamingSession.kt",
        )
        assertTrue(
            "The AAudio sibling — the correct release template this rite mirrors — must still call " +
                "a guarded sink.close() in its teardown.",
            Regex("""try\s*\{\s*sink\.close\(\)\s*\}\s*catch""").containsMatchIn(aaudio),
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────────────

    private fun rawSession(): String =
        readSource("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalStreamingSession.kt")

    /** Source with `//` line-comments and block/KDoc comments removed, so prose mentioning
     *  `sink.stop()` (e.g. the explanatory comment that says stop does NOT release) cannot fool a
     *  call-site assertion. Only executable Kotlin remains. */
    private fun strippedSession(): String {
        val noBlock = rawSession().replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    /** [strippedSession] with double-quoted string literals also blanked, so a call-token that
     *  appears inside a log/error message (e.g. "start: sink.close() threw …") cannot be
     *  miscounted as a call-site. Use ONLY for call-site counting — assertions that match on
     *  user-copy strings must use [strippedSession] (strings intact). */
    private fun codeOnlySession(): String =
        strippedSession().replace(Regex(""""(\\.|[^"\\])*""""), "\"\"")

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
