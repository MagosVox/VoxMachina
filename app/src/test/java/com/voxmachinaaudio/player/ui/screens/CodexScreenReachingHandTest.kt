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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Path-level proof artifact for Rite of the Reaching Hand, Gate G5.
 *
 * Source-text test (sibling pattern to [CodexScreenTwofoldThresholdTest] and
 * [CodexScreenTwofoldThresholdGate2Test]) asserting the branch-selection wiring and
 * body content for Codex XXXVI — "On the Hand That Reaches Still."
 *
 * **TA1** — The `reliquariumUnlocked: Boolean = false` parameter is declared on `CodexScreen`.
 * The entry-slot `item { }` block dispatches to `CodexEntryXXXUnlocked()` when
 * `reachingHandUnlocked` is true and `CodexEntryXXXRedacted()` otherwise. Both composables
 * and `CodexBodyXXXAcolyteFrame` exist as private functions.
 *
 * **TA2** — The Table of Contents redaction branch for XXXVI is wired: the
 * `REACHING_HAND_TOC_INDEX && !reliquariumUnlocked` branch with `prefix = "XXXVI. + + "` is
 * present, so the locked TOC row renders the binary-cadence flip rather than the plain title.
 *
 * **TA3** — Appendix A and Appendix D load-bearing phrases are present verbatim in the
 * source, per [[feedback-wholesale-rewrite-marker-discipline]]: no silent edits to prose.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]], Compose state-machine
 * branching is verified at the source-text seam rather than via Robolectric / Turbine.
 *
 * Rite of the Reaching Hand, Gate G5.
 */
class CodexScreenReachingHandTest {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val codexScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt",
    )

    private val source: String get() = codexScreenFile.readText()

    // ── TA1: parameter declaration ────────────────────────────────────────────────────────

    @Test
    fun `reliquariumUnlocked_parameter_is_declared_on_CodexScreen`() {
        val pattern = Regex("""reliquariumUnlocked\s*:\s*Boolean\s*=\s*false""")
        assertTrue(
            "CodexScreen must declare `reliquariumUnlocked: Boolean = false` parameter " +
                "(Rite of the Reaching Hand G5, default-false prevents screenshot-test compile-break).",
            pattern.containsMatchIn(source),
        )
    }

    // ── TA1: entry-slot branch ────────────────────────────────────────────────────────────

    @Test
    fun `xxx_entry_slot_branches_on_reachingHandUnlocked`() {
        val pattern = Regex(
            """if\s*\(\s*reachingHandUnlocked\s*\)\s*\{\s*CodexEntryXXXUnlocked\s*\(\s*\)\s*\}\s*""" +
                """else\s*\{\s*CodexEntryXXXRedacted\s*\(\s*\)\s*\}""",
            RegexOption.DOT_MATCHES_ALL,
        )
        assertTrue(
            "XXXVI entry slot must dispatch to CodexEntryXXXUnlocked() when reachingHandUnlocked " +
                "is true and CodexEntryXXXRedacted() otherwise " +
                "(Rite of the Reaching Hand G5).",
            pattern.containsMatchIn(source),
        )
    }

    // ── TA1: composable existence ─────────────────────────────────────────────────────────

    @Test
    fun `both_xxx_composables_and_body_frame_are_defined`() {
        assertTrue(
            "CodexEntryXXXRedacted() must be defined as a private composable.",
            Regex("""private\s+fun\s+CodexEntryXXXRedacted\s*\(""").containsMatchIn(source),
        )
        assertTrue(
            "CodexEntryXXXUnlocked() must be defined as a private composable.",
            Regex("""private\s+fun\s+CodexEntryXXXUnlocked\s*\(""").containsMatchIn(source),
        )
        assertTrue(
            "CodexBodyXXXAcolyteFrame() must be defined as a private composable.",
            Regex("""private\s+fun\s+CodexBodyXXXAcolyteFrame\s*\(""").containsMatchIn(source),
        )
    }

    // ── TA2: ToC redaction branch ─────────────────────────────────────────────────────────

    @Test
    fun `toc_branches_on_reliquariumUnlocked_with_reaching_hand_index`() {
        val pattern = Regex("""idx\s*==\s*REACHING_HAND_TOC_INDEX\s*&&\s*!reliquariumUnlocked""")
        assertTrue(
            "TOC forEachIndexed loop must include " +
                "`idx == REACHING_HAND_TOC_INDEX && !reliquariumUnlocked` branch " +
                "(Rite of the Reaching Hand G5 — separate conditional, not collapsed with XXXVI).",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `toc_xxx_redaction_uses_xxx_prefix`() {
        assertTrue(
            "XXXVI TOC redaction branch must use prefix = \"XXXVI. + + \" " +
                "(binary-cadence flip matching XXXIV/XXXV shape; Rightful Places A2 renumber).",
            source.contains("""prefix = "XXXVI. + + """"),
        )
    }

    // ── TA3: Appendix A load-bearing phrases ─────────────────────────────────────────────

    @Test
    fun `appendixA_load_bearing_phrases_present_verbatim`() {
        val loadBearing = listOf(
            "was intimately familiar with loss",
            "the pain ",
            " the reaching",
            "fleeting apparitions of ",
            "her",
            " face",
            "Memoriae Sacrae.",
            "There are six chambers. Six.",
            "the same hand reaching",
            "a memorial to loss",
            "the smallest unit of memory",
        )
        loadBearing.forEach { phrase ->
            assertTrue(
                "Acolyte frame missing Appendix A load-bearing phrase: \"$phrase\" " +
                    "(Rite of the Reaching Hand G5 verbatim discipline).",
                source.contains(phrase),
            )
        }
    }

    // ── TA3: Appendix D hint phrases ──────────────────────────────────────────────────────

    @Test
    fun `appendixD_hint_phrases_present_verbatim`() {
        val hintPhrases = listOf(
            "Twelve points hold the seal.",
            "The first is for the hand that finds them.",
            "The second, for the hand that joins them.",
        )
        hintPhrases.forEach { phrase ->
            assertTrue(
                "Redacted entry missing Appendix D hint phrase: \"$phrase\" " +
                    "(Rite of the Reaching Hand G5 verbatim discipline).",
                source.contains(phrase),
            )
        }
    }
}
