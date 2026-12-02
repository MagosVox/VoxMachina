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
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Rite of the Empty Vigil — Gate G1 structural witness (Logis [P0], Scrutator [P2]).
 *
 * ## Why source-level and not behavioral
 *
 * [HereticalQueueWorker] is not JVM-constructible in a unit test (it requires
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory],
 * [HereticalLifecycleManager], and real Android paths), and [HereticalPipeline.play]
 * dispatches its event handler on `Dispatchers.IO` inside a service-scoped coroutine.
 * The full behavioral path — empty-queue policy flip → `SessionEmpty` → controller
 * resets to Idle → no H02 surfaced — is a **carried device-only witness**, consistent
 * with the Gate B carried-obligation pattern in
 * [HereticalQueueWorkerEndOfQueueGateBTest].
 *
 * This structural witness guards the two regression-critical properties the Veritas
 * panel and the Forge World review singled out, at the source level:
 *
 *  1. **The derivation point emits the benign event.** The `uri == null` branch in
 *     [HereticalQueueWorker.startTrack] must emit `SessionEmpty`, NOT `SessionRejected`
 *     — reverting it re-introduces the spurious H02 banner on an empty player screen.
 *
 *  2. **The play() reset arm covers SessionEmpty (INV-EV1 — the silent-strand hazard).**
 *     The `onEvent` lambda in [HereticalPipeline.play] has an `else -> Unit` arm, so the
 *     compiler will NOT force `SessionEmpty` into the reset case. If a future edit drops
 *     `SessionEmpty` from that arm, the controller silently strands in `Preparing` on an
 *     empty flip with no compile error. This witness fails loudly if that grouping is lost.
 *
 *  3. **The service arm surfaces no error.** The `SessionEmpty` arm in
 *     [com.voxmachinaaudio.player.service.PlaybackService] `onPipelineEvent` must not
 *     emit to `_hereticalErrorFlow` (INV-EV2) while retaining the idle-notification refresh.
 */
@RunWith(JUnit4::class)
class HereticalEmptyVigilGateTest {

    private fun readMainSource(relPathUnderJava: String): String {
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/$relPathUnderJava"
        var dir: java.io.File? = cwd
        while (dir != null) {
            val candidates = listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$relPathUnderJava not found from CWD=$cwd")
    }

    private fun workerSource() =
        readMainSource("com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt")

    private fun pipelineSource() =
        readMainSource("com/voxmachinaaudio/player/heretical/HereticalPipeline.kt")

    private fun serviceSource() =
        readMainSource("com/voxmachinaaudio/player/service/PlaybackService.kt")

    /** Extract the balanced `{ ... }` block that starts at the first `{` at or after [fromIndex]. */
    private fun balancedBlockFrom(source: String, fromIndex: Int): String {
        val open = source.indexOf('{', fromIndex)
        assertTrue("expected an opening brace at/after index $fromIndex", open >= 0)
        var depth = 0
        var pos = open
        while (pos < source.length) {
            when (source[pos]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return source.substring(open, pos + 1) }
            }
            pos++
        }
        throw IllegalStateException("unbalanced block from index $fromIndex")
    }

    // ---- Property 1: derivation point emits SessionEmpty, not SessionRejected ----

    @Test
    fun `empty-queue branch emits SessionEmpty and not SessionRejected`() {
        val src = workerSource()
        val guardIdx = src.indexOf("if (uri == null)")
        assertTrue("startTrack must guard the empty-queue case with `if (uri == null)`", guardIdx >= 0)
        val branch = balancedBlockFrom(src, guardIdx)
        assertTrue(
            "INV: the empty-queue branch must emit HereticalPipelineEvent.SessionEmpty — " +
                "reverting to SessionRejected re-introduces the spurious H02 banner (Rite of the Empty Vigil).",
            branch.contains("HereticalPipelineEvent.SessionEmpty"),
        )
        assertFalse(
            "INV: the empty-queue branch must NOT emit SessionRejected — an empty queue is not a rejection.",
            branch.contains("SessionRejected"),
        )
    }

    // ---- Property 2: play() reset arm covers SessionEmpty (INV-EV1 silent-strand guard) ----

    @Test
    fun `play onEvent reset arm groups SessionEmpty with SessionRejected before resetToIdle`() {
        val src = pipelineSource()
        // Bound the search to play()'s onEvent lambda: the region from `onEvent = {` up to the
        // trailing `handlePipelineEvent(event)` forward call inside that same lambda.
        val onEventIdx = src.indexOf("onEvent = { event ->")
        assertTrue("play() must wrap startTrack's onEvent lambda", onEventIdx >= 0)
        val lambda = balancedBlockFrom(src, onEventIdx)

        val emptyIdx = lambda.indexOf("is HereticalPipelineEvent.SessionEmpty")
        val resetIdx = lambda.indexOf("controller.resetToIdle()")
        assertTrue(
            "INV-EV1: play()'s onEvent lambda must match `is HereticalPipelineEvent.SessionEmpty` — " +
                "without it, SessionEmpty falls into `else -> Unit` and the controller strands in Preparing.",
            emptyIdx >= 0,
        )
        assertTrue("play()'s onEvent lambda must call controller.resetToIdle()", resetIdx >= 0)
        assertTrue(
            "INV-EV1: SessionEmpty must appear in the reset arm (grouped with SessionRejected, " +
                "immediately preceding the resetToIdle() call), not in a later non-resetting arm.",
            emptyIdx < resetIdx,
        )
        assertTrue(
            "INV-EV1: SessionEmpty must be grouped with SessionRejected in the shared reset arm.",
            lambda.contains("is HereticalPipelineEvent.SessionRejected,"),
        )
    }

    // ---- Property 3: service arm surfaces no H02 (INV-EV2), retains idle-notification refresh ----

    @Test
    fun `PlaybackService SessionEmpty arm emits no heretical error and refreshes idle notification`() {
        val src = serviceSource()
        val armIdx = src.indexOf("is HereticalPipelineEvent.SessionEmpty ->")
        assertTrue(
            "PlaybackService.onPipelineEvent must handle SessionEmpty explicitly (compiler-forced, no `else`).",
            armIdx >= 0,
        )
        val arm = balancedBlockFrom(src, armIdx)
        assertFalse(
            "INV-EV2: the SessionEmpty arm must NOT emit to _hereticalErrorFlow — no H02 on an empty flip.",
            arm.contains("_hereticalErrorFlow"),
        )
        assertTrue(
            "The SessionEmpty arm must retain the idle-notification refresh (Forge World [P1] parity).",
            arm.contains("buildIdleNotification()"),
        )
    }

    // ---- Property 4: the typed event exists as a payload-free object ----

    @Test
    fun `SessionEmpty is a payload-free object in the sealed hierarchy`() {
        val src = readMainSource("com/voxmachinaaudio/player/heretical/HereticalPipelineEvent.kt")
        assertTrue(
            "SessionEmpty must be declared as `object` (no payload) extending HereticalPipelineEvent.",
            src.contains("object SessionEmpty : HereticalPipelineEvent()"),
        )
    }
}
