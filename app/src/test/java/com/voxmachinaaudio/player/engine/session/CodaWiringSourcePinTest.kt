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

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coda of the Even Interval: source-text pins for the two production seams that no JVM rig can drive
 * ([SessionCreationDispatcher] and [com.voxmachinaaudio.player.engine.PlaybackEngine] need Android/USB
 * collaborators; the established tier is [SingleLifecycleSourceGrepTest]). The behaviour behind each seam is proven
 * by `SeekRoutingTest`, `SessionLifecycleManagerInstallersTest` and `CodaSeekProductionPathRigTest`; these pins
 * hold the WIRING that reaches them. Every regex runs on comment-blanked code ([ShapedBitSources.code]), so prose
 * can neither satisfy nor trip a pin. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class CodaWiringSourcePinTest {

    private fun code(rel: String): String = ShapedBitSources.code(ShapedBitSources.source(rel).replace("\r\n", "\n"))

    /** Balanced block starting at the `{` at [opening]; quoted text and inline `//` comments cannot add braces. */
    private fun block(source: String, opening: Int): String {
        assertTrue("opening brace must exist", opening >= 0 && source[opening] == '{')
        var depth = 0
        var quote: Char? = null
        var i = opening
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                if (c == '\\') { i += 2; continue }
                if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '/' && source.getOrNull(i + 1) == '/') {
                i = source.indexOf('\n', i).takeIf { it >= 0 } ?: source.length
                continue
            } else if (c == '{') depth++
            else if (c == '}' && --depth == 0) return source.substring(opening, i + 1)
            i++
        }
        error("unclosed production source block")
    }

    /**
     * TA1 (what tested): In comment-blanked `SessionCreationDispatcher.kt`, the float/DsdPcm-pair session's seek
     *   binder (`val seekBinder: (PacedStreamingSession) -> Unit = { ... }`) contains EXACTLY ONE
     *   `SeekRouting.seek(` call carrying its seven named arguments bound to their sources
     *   (`resampler = sessionResampler`, `activeFloat = getActiveSessionPipeline()`,
     *   `activeDsdPcm = getActiveDsdPcmPipeline()`, `capturedDsdPcm = capturedDsdPcmPipeline`,
     *   `capturedSourceRateHz = capturedSourceRateHz`, `outputRateHz = capturedOutputRateHz`,
     *   `trackRelativeOutputFrames = trackRelative`), contains no `requestSeek(` on any pipeline, and the old
     *   float-pipeline-first rate read is absent from the file.
     * TA2 (user-observable): A seek after a DSD64 to DSD256 change, or across DSD and PCM tracks, lands where the
     *   listener pointed on the pipeline that is playing, because the shipped binder hands the live pointers and the
     *   resampler to the one tested decision.
     * TA3 (semantics): Campaign I-C1, I-C2 "Seek routing" and I-C4 (the binder calls the production function).
     *   Declared: a text pin, the binder closure being unreachable without Android collaborators; a swapped
     *   argument binding (for example the decimator passed as the float pipeline) turns it red.
     */
    @Test
    fun `the seek binder makes one SeekRouting seek call with its seven named bindings`() {
        val src = code("engine/session/SessionCreationDispatcher.kt")
        val start = src.indexOf("val seekBinder: (PacedStreamingSession) -> Unit = {")
        assertTrue("the float-pair seek binder must exist", start >= 0)
        val binder = block(src, src.indexOf('{', src.indexOf("=", start + "val seekBinder".length)))

        assertEquals("exactly one SeekRouting.seek call in the binder", 1, Regex("""SeekRouting\.seek\(""").findAll(binder).count())
        val bindings = listOf(
            """resampler\s*=\s*sessionResampler\s*,""",
            """activeFloat\s*=\s*getActiveSessionPipeline\(\)\s*,""",
            """activeDsdPcm\s*=\s*getActiveDsdPcmPipeline\(\)\s*,""",
            """capturedDsdPcm\s*=\s*capturedDsdPcmPipeline\s*,""",
            """capturedSourceRateHz\s*=\s*capturedSourceRateHz\s*,""",
            """outputRateHz\s*=\s*capturedOutputRateHz\s*,""",
            """trackRelativeOutputFrames\s*=\s*trackRelative\s*,""",
        )
        val call = binder.substring(binder.indexOf("SeekRouting.seek("))
        for (b in bindings) assertTrue("binding missing in the SeekRouting.seek call: $b", Regex(b).containsMatchIn(call))
        // The seven bindings appear in the call itself, before its closing parenthesis.
        val callEnd = call.indexOf(")\n", call.indexOf("trackRelativeOutputFrames"))
        assertTrue("the call closes after its last binding", callEnd > call.indexOf("trackRelativeOutputFrames"))
        assertEquals(
            "the call carries exactly seven named arguments",
            7, Regex("""(?m)^\s*\w+\s*=\s*[\w()]+\s*,\s*$""").findAll(call.substring(0, callEnd)).count(),
        )

        assertFalse("the binder must not seek a pipeline itself", Regex("""requestSeek\(""").containsMatchIn(binder))
        assertFalse(
            "the old float-pipeline-first rate read must not return",
            Regex("""getActiveSessionPipeline\(\)\?\.format\?\.sampleRateHz\s*\?:\s*capturedSourceRateHz""").containsMatchIn(src),
        )
    }

    /**
     * TA1 (what tested): In comment-blanked `PlaybackEngine.kt`, the bridge's `setActiveSessionPipeline` and
     *   `setActiveDsdPcmPipeline` lambdas are `{ sessionLifecycleManager.installFloatPipeline(it) }` and
     *   `{ sessionLifecycleManager.installDsdPcmPipeline(it) }`.
     * TA2 (user-observable): The cross-domain pointer retire reaches the shipped engine, not only the rig: after a
     *   DSD to FLAC (or reverse) gapless change, seeks reach the playing pipeline.
     * TA3 (semantics): Campaign I-C2 and Scope (PlaybackEngine re-points QEB's existing lambdas). Declared: a text pin.
     */
    @Test
    fun `the engine points the bridge's pipeline setters at the installers`() {
        val src = code("engine/PlaybackEngine.kt")
        assertTrue(Regex("""setActiveSessionPipeline\s*=\s*\{\s*sessionLifecycleManager\.installFloatPipeline\(it\)\s*\}""").containsMatchIn(src))
        assertTrue(Regex("""setActiveDsdPcmPipeline\s*=\s*\{\s*sessionLifecycleManager\.installDsdPcmPipeline\(it\)\s*\}""").containsMatchIn(src))
    }
}
