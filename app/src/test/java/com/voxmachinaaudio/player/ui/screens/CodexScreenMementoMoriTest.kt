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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Path-level proof artifact for the Rite of the Memento Mori, Codex XXXVII (G2 reveal +
 * G3 render). Two halves:
 *
 *  1. **Source-text seam** (sibling pattern to [CodexScreenTwofoldThresholdTest]) — the
 *     reveal-gate wiring: `firstLossGraduated` parameter, the
 *     `mementoMoriUnlocked = sanctumUnlocked && firstLossGraduated` conjunction as the
 *     single source of truth, the entry-slot branch dispatch, both composables' existence,
 *     and the TOC redaction branch. Compose state-machine branching is verified at the
 *     source-text seam rather than via Robolectric/Turbine, per the sibling precedent.
 *
 *  2. **Behavioral** — the [buildMementoLossLine] Open-Hand template across all four
 *     field-presence combinations (Appendix B). This is the regression guard the G3
 *     Veritas (Logis P0 / Scrutator P2) required: the clause-drop was corrected to be
 *     INDEPENDENT per sub-clause, and a future edit that reintroduced the all-or-nothing
 *     drop, or a doubled/missing period, would break here.
 */
class CodexScreenMementoMoriTest {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val codexScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt",
    )

    // ── Source-text seam ──────────────────────────────────────────────────────

    @Test
    fun `firstLossGraduated_parameter_is_declared_on_CodexScreen`() {
        val source = codexScreenFile.readText()
        val pattern = Regex("""firstLossGraduated\s*:\s*Boolean\s*=\s*false""")
        assertTrue(
            "CodexScreen must declare `firstLossGraduated: Boolean = false` parameter " +
                "(Rite of the Memento Mori G2).",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `mementoMoriUnlocked_is_composed_as_conjunction_of_both_gates`() {
        val source = codexScreenFile.readText()
        val pattern = Regex(
            """val\s+mementoMoriUnlocked\s*=\s*sanctumUnlocked\s*&&\s*firstLossGraduated"""
        )
        assertTrue(
            "CodexScreen must compose `mementoMoriUnlocked = sanctumUnlocked && " +
                "firstLossGraduated` as the single source of truth for the Twofold-Threshold " +
                "reveal gate — XXXVII cannot reveal pre-Sanctum even if a loss has graduated.",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `xxxii_entry_slot_branches_on_mementoMoriUnlocked`() {
        val source = codexScreenFile.readText()
        // if (mementoMoriUnlocked) { CodexEntryXXXIIUnlocked(losses = mementoLosses) }
        // else { CodexEntryXXXIIRedacted() } — with firstLossGraduated = true AND
        // sanctumUnlocked = true, the unlocked branch is selected and the losses flow in.
        val pattern = Regex(
            """if\s*\(\s*mementoMoriUnlocked\s*\)\s*\{\s*""" +
                """CodexEntryXXXIIUnlocked\s*\(\s*losses\s*=\s*mementoLosses\s*\)\s*\}\s*""" +
                """else\s*\{\s*CodexEntryXXXIIRedacted\s*\(\s*\)\s*\}""",
            RegexOption.DOT_MATCHES_ALL,
        )
        assertTrue(
            "XXXVII entry slot must dispatch to CodexEntryXXXIIUnlocked(losses = mementoLosses) " +
                "when mementoMoriUnlocked is true and CodexEntryXXXIIRedacted() otherwise.",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `both_xxxii_composables_are_defined`() {
        val source = codexScreenFile.readText()
        assertTrue(
            "CodexEntryXXXIIRedacted() must be defined (veil only, no hint — Gate 2 doctrine).",
            Regex("""private\s+fun\s+CodexEntryXXXIIRedacted\s*\(""").containsMatchIn(source),
        )
        assertTrue(
            "CodexEntryXXXIIUnlocked(losses) must be defined (verbatim narrative + loss scroll).",
            Regex("""private\s+fun\s+CodexEntryXXXIIUnlocked\s*\(""").containsMatchIn(source),
        )
    }

    @Test
    fun `toc_branches_on_mementoMoriUnlocked_with_memento_index`() {
        val source = codexScreenFile.readText()
        val pattern = Regex(
            """idx\s*==\s*MEMENTO_MORI_TOC_INDEX\s*&&\s*!mementoMoriUnlocked"""
        )
        assertTrue(
            "TOC forEachIndexed loop must include a separate `idx == MEMENTO_MORI_TOC_INDEX " +
                "&& !mementoMoriUnlocked` redaction branch.",
            pattern.containsMatchIn(source),
        )
    }

    // ── Behavioral: the Open-Hand row template (Appendix B) ───────────────────

    @Test
    fun `row_full_form_both_fields_present`() {
        assertEquals(
            "'Nocturnes, Op. 9' — Frédéric Chopin. " +
                "Held by the Engine since March 3, 2025. Lost on September 19, 2026.",
            buildMementoLossLine(
                title = "Nocturnes, Op. 9",
                artist = "Frédéric Chopin",
                heldOn = "March 3, 2025",
                lostOn = "September 19, 2026",
            ),
        )
    }

    @Test
    fun `row_drops_held_clause_only_when_heldOn_absent_but_artist_kept`() {
        // Open Hand: a known artist is KEPT even when the first-held stamp is missing.
        assertEquals(
            "'Nocturnes, Op. 9' — Frédéric Chopin. Lost on September 19, 2026.",
            buildMementoLossLine(
                title = "Nocturnes, Op. 9",
                artist = "Frédéric Chopin",
                heldOn = null,
                lostOn = "September 19, 2026",
            ),
        )
    }

    @Test
    fun `row_drops_artist_clause_only_when_artist_absent_but_held_kept`() {
        // Open Hand: the held-since clause is KEPT even when the artist is unknown —
        // the two drops are INDEPENDENT (the bug that was cured was an all-or-nothing drop).
        assertEquals(
            "'Unknown Track'. Held by the Engine since March 3, 2025. Lost on September 19, 2026.",
            buildMementoLossLine(
                title = "Unknown Track",
                artist = null,
                heldOn = "March 3, 2025",
                lostOn = "September 19, 2026",
            ),
        )
    }

    @Test
    fun `row_minimal_form_both_optional_fields_absent`() {
        assertEquals(
            "'Unknown Track'. Lost on September 19, 2026.",
            buildMementoLossLine(
                title = "Unknown Track",
                artist = null,
                heldOn = null,
                lostOn = "September 19, 2026",
            ),
        )
    }
}
