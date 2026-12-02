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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-6 (I-DSP-MIRROR-RECONCILED) structural attestation for the DSP processor
 * adoption path in [SessionCreationDispatcher].
 *
 * ## What the test pins
 *
 * Before P1-6, `buildFloat` wrote `activeEqProcessor = eqProc`,
 * `activeConvolverProcessor = convolverProc`, `activeCrossfeedProcessor = crossfeedProc`,
 * and `activeAuditoryCompProcessor = auditoryCompProc` directly — outside the
 * respective hot-swap locks in [com.voxmachinaaudio.player.engine.dsp.DspChainManager].
 * A concurrent hot-swap (settings flow on Main/Default) could race and leave the
 * Manager-side field inconsistent with the session-side field.
 *
 * The fix: processors are passed to `adoptSession` and mirrored via
 * `DspChainManager.adoptSessionProcessors`, which acquires each per-processor lock
 * before writing (I-DSP-MIRROR-RECONCILED).
 *
 * ## Structural invariants pinned
 *
 *  1. The bare assignment `activeEqProcessor = eqProc` (outside the lock) does NOT
 *     appear in `buildFloat`.
 *  2. The bare assignments for convolver, crossfeed, and auditoryComp are similarly absent
 *     from `buildFloat`.
 *  3. `adoptSessionProcessors` is called from `adoptSession` body.
 *  4. `adoptSession` in the float-session call site passes `eqProc`, `convolverProc`,
 *     `crossfeedProc`, and `auditoryCompProc` as named arguments.
 *
 * ## Why structural
 *
 * [SessionCreationDispatcher] requires `android.content.Context`, `android.hardware.usb.UsbManager`,
 * and a dozen Android-framework-backed collaborators. Constructing it in a JVM unit test
 * is infeasible without Robolectric. The structural scan verifies the absence of the
 * lock-violating pattern and the presence of the corrective call, both of which are
 * observable at the source level.
 */
class SessionCreationDispatcherDspMirrorTest {

    private fun loadSource(): String {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }
            ?: error("SessionCreationDispatcher.kt not found; cwd=${File(".").absolutePath}")
        return src.readText()
    }

    /** Extract the body of `buildFloat` (the float-session build function). */
    private fun extractFloatBody(src: String): String {
        val funMarker = "fun buildFloat("
        val funStart = src.indexOf(funMarker)
        check(funStart >= 0) { "buildFloat not found" }
        val braceStart = src.indexOf('{', funStart)
        check(braceStart >= 0) { "Opening brace not found after buildFloat" }
        var depth = 0
        var i = braceStart
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(braceStart, i + 1) }
            }
            i++
        }
        error("Unbalanced braces in buildFloat")
    }

    @Test
    fun `buildFloat does not contain bare activeEqProcessor assignment outside lock`() {
        val body = extractFloatBody(loadSource())
        // The bare assignment pattern: `activeEqProcessor = eqProc` (not inside adoptSessionProcessors).
        // After P1-6, this line must not appear in the function body.
        assertFalse(
            "Found 'activeEqProcessor = eqProc' in buildFloat — " +
                "this bare write races with concurrent EQ hot-swaps. " +
                "Processor must be passed to adoptSession and mirrored under eqHotSwapLock " +
                "via DspChainManager.adoptSessionProcessors (I-DSP-MIRROR-RECONCILED P1-6).",
            "activeEqProcessor\\s*=\\s*eqProc".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `buildFloat does not contain bare activeConvolverProcessor assignment outside lock`() {
        val body = extractFloatBody(loadSource())
        assertFalse(
            "Found 'activeConvolverProcessor = convolverProc' in buildFloat — " +
                "this bare write races with concurrent convolver hot-swaps. " +
                "Must be mirrored under convolverHotSwapLock via adoptSessionProcessors (I-DSP-MIRROR-RECONCILED P1-6).",
            "activeConvolverProcessor\\s*=\\s*convolverProc".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `buildFloat does not contain bare activeCrossfeedProcessor assignment outside lock`() {
        val body = extractFloatBody(loadSource())
        assertFalse(
            "Found 'activeCrossfeedProcessor = crossfeedProc' in buildFloat — " +
                "this bare write races with concurrent crossfeed hot-swaps. " +
                "Must be mirrored under crossfeedHotSwapLock via adoptSessionProcessors (I-DSP-MIRROR-RECONCILED P1-6).",
            "activeCrossfeedProcessor\\s*=\\s*crossfeedProc".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `buildFloat does not contain bare activeAuditoryCompProcessor assignment outside lock`() {
        val body = extractFloatBody(loadSource())
        assertFalse(
            "Found 'activeAuditoryCompProcessor = auditoryCompProc' in buildFloat — " +
                "this bare write races with concurrent auditoryComp hot-swaps. " +
                "Must be mirrored under auditoryCompHotSwapLock via adoptSessionProcessors (I-DSP-MIRROR-RECONCILED P1-6).",
            "activeAuditoryCompProcessor\\s*=\\s*auditoryCompProc".toRegex().containsMatchIn(body),
        )
    }

    @Test
    fun `adoptSession body calls adoptSessionProcessors`() {
        val src = loadSource()
        val adoptStart = src.indexOf("private fun adoptSession(")
        check(adoptStart >= 0) { "adoptSession not found in source" }
        val braceStart = src.indexOf('{', adoptStart)
        check(braceStart >= 0) { "Opening brace not found after adoptSession" }
        var depth = 0
        var i = braceStart
        val adoptBody = run {
            while (i < src.length) {
                when (src[i]) {
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) return@run src.substring(braceStart, i + 1) }
                }
                i++
            }
            error("Unbalanced braces in adoptSession")
        }
        assertTrue(
            "adoptSession body must call dspChainManager.adoptSessionProcessors(...) to mirror " +
                "DSP processors under their hot-swap locks after setActiveSession " +
                "(I-DSP-MIRROR-RECONCILED P1-6).",
            "adoptSessionProcessors".toRegex().containsMatchIn(adoptBody),
        )
    }

    @Test
    fun `float-session adoptSession call site passes eqProc convolverProc crossfeedProc auditoryCompProc`() {
        val src = loadSource()
        // Since the Rite of the Single Lifecycle the ONE adoptSession call site is the
        // installer (installBuild section 3); it forwards the build's four processors.
        val installStart = src.indexOf("private fun installBuild(")
        check(installStart >= 0) { "installBuild not found in source" }
        val floatAdoptPattern = (
            "adoptSession\\s*\\([\\s\\S]*?" +
                "eqProc\\s*=\\s*build\\.processors\\.eq[\\s\\S]*?" +
                "convolverProc\\s*=\\s*build\\.processors\\.convolver[\\s\\S]*?" +
                "crossfeedProc\\s*=\\s*build\\.processors\\.crossfeed[\\s\\S]*?" +
                "auditoryCompProc\\s*=\\s*build\\.processors\\.auditoryComp"
            ).toRegex()
        assertTrue(
            "The installer's adoptSession call must pass the build's eq, convolver, crossfeed, " +
                "and auditoryComp processors as named arguments — these are forwarded to " +
                "adoptSessionProcessors under the respective hot-swap locks (I-DSP-MIRROR-RECONCILED P1-6).",
            floatAdoptPattern.containsMatchIn(src.substring(installStart)),
        )
    }
}
