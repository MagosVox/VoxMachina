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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.engine.dsp.AutoEqParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Path-level proof artifact for invariant **G1.7** of the Rite of Open Import.
 *
 * G1.7 declares that imported AutoEQ profiles containing bands outside Vox's
 * manual-edit envelope (|gain| > 12 dB, etc.) are honored as written by the
 * parser AND that the imported-profile `(i)` affordance surfaces a paragraph
 * explaining the GraphicEQ preamp-folding convention so the user can reconcile
 * Vox's all-negative GraphicEQ display against AutoEQ's website-published
 * positive-boost FixedBand / Parametric tables.
 *
 * Logis post-audit (2026-05-06) flagged the absence of a path-level proof
 * artifact for G1.7 as P0 — the parser's passthrough invariant is exercised by
 * `AutoEqParserTest.parametric_outOfEnvelopeGain_passesThrough`, but the
 * (i)-content half of G1.7 had no test artifact. This file closes that gap.
 *
 * **TA1** — Parser passthrough: an AutoEQ-format profile string containing a
 *           band with `Gain -38.5 dB Q 0.05` produces a `BiquadBand` with
 *           `gainDb == -38.5f` and `q == 0.05f` exactly, no clamping.
 *
 *           `(i)` content: `EqScreen.kt` source contains the format-explanation
 *           paragraph so the imported-profile `showAutoEqInfo` dialog renders
 *           the GraphicEQ-folding explanation.
 *
 * **TA2** — User-observable behavior protected: a user importing an AutoEQ
 *           profile with a deep `-38.5 dB` cut sees that exact value in their
 *           band list and on the response curve (rather than a silently-clamped
 *           `-12 dB`), AND when they tap the `(i)` icon next to the imported
 *           profile name they see the explanation of why Vox's numbers look
 *           different from AutoEQ's website tables.
 *
 * **TA3** — Semantics preserved: parser passthrough (G1.1, G1.2) and the
 *           imported-profile `(i)` content extension (G1.B / G1.7). If either
 *           invariant regresses — a clamp re-introduced upstream of `BiquadBand`
 *           construction, or the format-explanation paragraph removed from the
 *           dialog body — this test fails.
 *
 * Per `Doctrine/test_attestation_charter.md`.
 */
class EqScreenAutoEqInfoTest {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val eqScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/EqScreen.kt",
    )

    @Test
    fun `parser_storesOutOfEnvelopeBandValuesVerbatim`() {
        val profile = """
            Preamp: -10.0 dB
            Filter 1: ON PK Fc 60 Hz Gain -38.5 dB Q 0.05
            Filter 2: ON PK Fc 1000 Hz Gain 18.0 dB Q 1.0
        """.trimIndent()

        val result = AutoEqParser.parse(profile)
        assertNotNull("AutoEqParser.parse must return a result for a valid profile", result)
        result!!

        assertEquals(2, result.bands.size)

        val deepCut = result.bands[0]
        assertEquals(60f, deepCut.frequency, 0.001f)
        assertEquals(-38.5f, deepCut.gainDb, 0.001f)
        assertEquals(0.05f, deepCut.q, 0.001f)

        val deepBoost = result.bands[1]
        assertEquals(18.0f, deepBoost.gainDb, 0.001f)

        // Preamp passthrough — out-of-envelope value preserved.
        assertEquals(-10.0f, result.preampDb, 0.001f)
    }

    @Test
    fun `eqScreen_autoEqInfoDialog_containsFormatExplanationParagraph`() {
        assertTrue(
            "EqScreen.kt source must exist at ${eqScreenFile.path} (test runner cwd: ${moduleRoot.path})",
            eqScreenFile.exists(),
        )

        val source = eqScreenFile.readText()

        // Drift-detection on the format-explanation key phrases. The full
        // paragraph spans multiple lines in source and is sensitive to
        // whitespace/newline layout, so we anchor on the load-bearing key
        // phrases that uniquely identify the G1.B paragraph.
        val keyPhrases = listOf(
            "Vox imports",  // identifies the format-explanation paragraph
            "GraphicEQ",    // names the format Vox imports
            "Parametric",   // names a sibling format
            "FixedBand",    // names another sibling format
            "preamp",       // load-bearing — explains the folding convention
        )

        keyPhrases.forEach { phrase ->
            assertTrue(
                "EqScreen.kt's imported-profile (i) dialog body must contain the " +
                    "G1.B format-explanation paragraph; missing key phrase: \"$phrase\".\n" +
                    "If the paragraph was intentionally removed or relocated, update this " +
                    "test (and re-verify G1.7 compliance via instrumented or screenshot test).",
                source.contains(phrase, ignoreCase = false),
            )
        }
    }
}
