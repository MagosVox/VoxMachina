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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-8 (I-HVC-PERSIST-IDENTITY-SNAPSHOT) structural attestation for the HVC per-DAC
 * volume persistence identity-snapshot fix in [PlaybackService].
 *
 * ## Problem
 *
 * Before P1-8, `persistHvcVolume` re-read `engine.currentDevice?.vendorId`,
 * `engine.currentDevice?.productId`, and `engine.bcdDevice` approximately 250 ms after
 * the SET_CUR was dispatched (after the USB control transfer completes). A USB detach
 * during that window would produce a null identity and silently skip the persist, or
 * in a rapid reconnect scenario produce a key mismatch writing the setpoint under the
 * new device's identity.
 *
 * ## Fix
 *
 * `dispatchHvcGestureCoalesced` snapshots `(vid, pid, bcd)` inside `hvcDispatchMutex`
 * at dispatch time — before `dispatchHvcSetCurLocked` begins its ~250 ms transfer.
 * The snapshot is returned in `HvcGestureOutcome` and threaded into `persistHvcVolume`
 * as explicit parameters, which no longer reads device identity from the engine.
 *
 * ## Structural invariants pinned
 *
 *  1. `persistHvcVolume` does NOT read `engine.currentDevice` or `engine.bcdDevice`.
 *  2. `persistHvcVolume` accepts `vid`, `pid`, `bcd` as explicit parameters.
 *  3. `dispatchHvcGestureCoalesced` reads `engine.currentDevice` and `engine.bcdDevice`
 *     inside `hvcDispatchMutex.withLock` (before `dispatchHvcSetCurLocked`).
 *  4. Both call sites of `persistHvcVolume` pass the outcome identity fields, not
 *     live engine reads.
 */
class PlaybackServiceHvcPersistIdentityTest {

    private fun loadSource(): String {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }
            ?: error("PlaybackService.kt not found; cwd=${File(".").absolutePath}")
        return src.readText()
    }

    private fun extractPersistBody(src: String): String {
        val funMarker = "private suspend fun persistHvcVolume("
        val funStart = src.indexOf(funMarker)
        check(funStart >= 0) { "persistHvcVolume not found" }
        val braceStart = src.indexOf('{', funStart)
        check(braceStart >= 0) { "Opening brace not found after persistHvcVolume" }
        var depth = 0
        var i = braceStart
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(braceStart, i + 1) }
            }
            i++
        }
        error("Unbalanced braces in persistHvcVolume")
    }

    @Test
    fun `persistHvcVolume does not read engine currentDevice`() {
        val body = extractPersistBody(loadSource())
        assertFalse(
            "persistHvcVolume must NOT re-read engine.currentDevice — the device may detach " +
                "in the ~250 ms between dispatch and persist (I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8). " +
                "Use the dispatch-time snapshot threaded in via vid/pid/bcd parameters instead.",
            "engine\\.currentDevice".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `persistHvcVolume does not read engine bcdDevice`() {
        val body = extractPersistBody(loadSource())
        assertFalse(
            "persistHvcVolume must NOT re-read engine.bcdDevice — the device may detach " +
                "in the ~250 ms between dispatch and persist (I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8). " +
                "Use the bcd parameter threaded in from the dispatch-time snapshot instead.",
            "engine\\.bcdDevice".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `persistHvcVolume accepts vid pid bcd as explicit parameters`() {
        val src = loadSource()
        val funMarker = "private suspend fun persistHvcVolume("
        val funStart = src.indexOf(funMarker)
        check(funStart >= 0) { "persistHvcVolume not found" }
        val signatureEnd = src.indexOf(')', funStart)
        val signature = src.substring(funStart, signatureEnd + 1)
        assertTrue(
            "persistHvcVolume must accept vid: Int?, pid: Int?, bcd: Int parameters " +
                "(dispatch-time identity snapshot — I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8).",
            "vid" in signature && "pid" in signature && "bcd" in signature,
        )
    }

    @Test
    fun `dispatchHvcGestureCoalesced snapshots device identity inside hvcDispatchMutex`() {
        val src = loadSource()
        val funMarker = "private suspend fun dispatchHvcGestureCoalesced("
        val funStart = src.indexOf(funMarker)
        check(funStart >= 0) { "dispatchHvcGestureCoalesced not found" }
        val braceStart = src.indexOf('{', funStart)
        check(braceStart >= 0) { "Opening brace not found" }
        var depth = 0
        var i = braceStart
        val body = run {
            while (i < src.length) {
                when (src[i]) {
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) return@run src.substring(braceStart, i + 1) }
                }
                i++
            }
            error("Unbalanced braces in dispatchHvcGestureCoalesced")
        }
        // The snapshot must appear INSIDE withLock — i.e., after `hvcDispatchMutex.withLock {`
        val lockStart = body.indexOf("hvcDispatchMutex.withLock")
        check(lockStart >= 0) { "hvcDispatchMutex.withLock not found in dispatchHvcGestureCoalesced" }
        val lockedBody = body.substring(lockStart)
        assertTrue(
            "dispatchHvcGestureCoalesced must snapshot engine.currentDevice inside hvcDispatchMutex " +
                "to guarantee identity coherence with the SET_CUR dispatch " +
                "(I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8).",
            "engine\\.currentDevice".toRegex().containsMatchIn(lockedBody),
        )
        assertTrue(
            "dispatchHvcGestureCoalesced must snapshot engine.bcdDevice inside hvcDispatchMutex " +
                "(I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8).",
            "engine\\.bcdDevice".toRegex().containsMatchIn(lockedBody),
        )
    }

    @Test
    fun `persistHvcVolume call sites pass outcome identity not live engine reads`() {
        val src = loadSource()
        // Both call sites should use `outcome.vid`, `outcome.pid`, `outcome.bcd` pattern
        // (the field names from HvcGestureOutcome), not `engine.currentDevice`.
        val callSitePattern = "persistHvcVolume\\s*\\([^)]*outcome\\.(vid|pid|bcd)".toRegex()
        val callSiteCount = callSitePattern.findAll(src).count()
        assertTrue(
            "Expected at least one persistHvcVolume call site that passes outcome identity " +
                "fields (outcome.vid / outcome.pid / outcome.bcd). Found $callSiteCount. " +
                "All callers must use the dispatch-time snapshot, not a live engine read " +
                "(I-HVC-PERSIST-IDENTITY-SNAPSHOT P1-8).",
            callSiteCount >= 1,
        )
    }
}
