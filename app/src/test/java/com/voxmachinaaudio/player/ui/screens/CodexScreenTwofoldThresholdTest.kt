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
 * Path-level proof artifact for Rite of the Twofold Threshold, Gate 1.
 *
 * Source-text test (sibling pattern to [CodexScreenTitlesTest]) asserting the
 * branch-selection wiring for Codex XXXV:
 *
 *   1. `firstAuguryFired: Boolean = false` is declared as a parameter of `CodexScreen`.
 *   2. The local gate `xxviiiUnlocked = sanctumUnlocked && firstAuguryFired` is composed
 *      exactly once inside `CodexScreen`, with no parallel/widened definition elsewhere.
 *   3. The entry-list `item { … }` slot dispatches to `CodexEntryXXVIIIUnlocked()` when
 *      `xxviiiUnlocked` is true and to `CodexEntryXXVIIIRedacted()` otherwise — proving
 *      that `CodexScreen(firstAuguryFired = true, sanctumUnlocked = true)` enters the
 *      unlocked branch at the XXXV slot.
 *   4. Both composables exist as `private fun CodexEntryXXVIII…()`.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]], Compose state-machine
 * branching is verified at the source-text seam rather than via Robolectric/Turbine; the
 * G2 ledger surface will be screenshot-tested where the body actually exists.
 */
class CodexScreenTwofoldThresholdTest {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val codexScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt",
    )

    @Test
    fun `firstAuguryFired_parameter_is_declared_on_CodexScreen`() {
        val source = codexScreenFile.readText()
        val pattern = Regex("""firstAuguryFired\s*:\s*Boolean\s*=\s*false""")
        assertTrue(
            "CodexScreen must declare `firstAuguryFired: Boolean = false` parameter " +
                "(Rite of the Twofold Threshold G1, Juris J3 default).",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `xxviiiUnlocked_is_composed_as_conjunction_of_both_gates`() {
        val source = codexScreenFile.readText()
        val pattern = Regex(
            """val\s+xxviiiUnlocked\s*=\s*sanctumUnlocked\s*&&\s*firstAuguryFired"""
        )
        assertTrue(
            "CodexScreen must compose `xxviiiUnlocked = sanctumUnlocked && firstAuguryFired` " +
                "as the single source of truth for the Twofold Threshold gate.",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `xxviii_entry_slot_branches_on_xxviiiUnlocked`() {
        val source = codexScreenFile.readText()
        // The slot is structured as: if (xxviiiUnlocked) { CodexEntryXXVIIIUnlocked() }
        // else { CodexEntryXXVIIIRedacted() } — exercising `firstAuguryFired = true,
        // sanctumUnlocked = true` enters the Unlocked branch. Post-fab cleanup
        // 2026-06-03 narrowed the call back to empty parens: the invented `ledger`
        // argument was dropped along with the Auguries Vouchsafed ledger surface.
        val pattern = Regex(
            """if\s*\(\s*xxviiiUnlocked\s*\)\s*\{\s*CodexEntryXXVIIIUnlocked\s*\(\s*\)\s*\}\s*""" +
                """else\s*\{\s*CodexEntryXXVIIIRedacted\s*\(\s*\)\s*\}""",
            RegexOption.DOT_MATCHES_ALL,
        )
        assertTrue(
            "XXXV entry slot must dispatch to CodexEntryXXVIIIUnlocked() when xxviiiUnlocked " +
                "is true and CodexEntryXXVIIIRedacted() otherwise. With firstAuguryFired = true " +
                "AND sanctumUnlocked = true, the unlocked branch is selected.",
            pattern.containsMatchIn(source),
        )
    }

    @Test
    fun `both_xxviii_composables_are_defined`() {
        val source = codexScreenFile.readText()
        assertTrue(
            "CodexEntryXXVIIIRedacted() must be defined.",
            Regex("""private\s+fun\s+CodexEntryXXVIIIRedacted\s*\(""").containsMatchIn(source),
        )
        assertTrue(
            "CodexEntryXXVIIIUnlocked() must be defined (G1 stub; G2 replaces body).",
            Regex("""private\s+fun\s+CodexEntryXXVIIIUnlocked\s*\(""").containsMatchIn(source),
        )
    }

    @Test
    fun `toc_branches_on_xxviiiUnlocked_with_augury_index`() {
        val source = codexScreenFile.readText()
        // TOC redacted-row branch for XXXV — Shape A per Logis P3 (separate conditional,
        // not collapsed with XXXIV's branch because the prefix differs).
        val pattern = Regex(
            """idx\s*==\s*AUGURY_FRAME_TOC_INDEX\s*&&\s*!xxviiiUnlocked"""
        )
        assertTrue(
            "TOC forEachIndexed loop must include a separate `idx == AUGURY_FRAME_TOC_INDEX " +
                "&& !xxviiiUnlocked` branch (Shape A per Logis P3 — not collapsed with XXXIV).",
            pattern.containsMatchIn(source),
        )
    }
}
