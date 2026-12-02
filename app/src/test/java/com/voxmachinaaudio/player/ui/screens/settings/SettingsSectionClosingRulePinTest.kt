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

package com.voxmachinaaudio.player.ui.screens.settings

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Rightful Places, R1 (A6): source pins for the Settings sections' closing rule. The sections are Compose
 * (the repo has no Compose JVM harness; plain JVM is the proof), so the rule is pinned as text. DECLARED LIMIT (TA3 for
 * every test here): a pin reads text; it proves the cited three statements end the cited functions, not how they draw.
 * The Regent's eye owns the look. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SettingsSectionClosingRulePinTest {

    /** The exact closing block, whitespace collapsed (the comparison collapses whitespace on both sides). */
    private val closingBlock = norm(
        """
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))
        Spacer(modifier = Modifier.height(voxDims.spacerMd))
        """,
    )

    private fun norm(text: String) = text.replace(Regex("\\s+"), " ").trim()

    /**
     * The body of the top-level composable [function] in [file], comment lines blanked, whitespace collapsed, with the
     * function's own closing brace removed: so `endsWith(closingBlock)` means the block is the LAST content.
     */
    private fun body(file: String, function: String): String {
        val src = ShapedBitSources.code(ShapedBitSources.source("ui/screens/settings/$file")).replace("\r\n", "\n")
        val start = src.indexOf("fun $function(")
        assertTrue("$function not found in $file", start >= 0)
        val end = src.indexOf("\n}", start)
        assertTrue("the end of $function was not found in $file", end > start)
        return norm(src.substring(start, end))
    }

    private val closed = listOf(
        "SettingsPlaybackSection.kt" to "SettingsPlaybackSection",
        "SettingsAdvancedToolsSection.kt" to "SettingsAdvancedToolsSection",
        "SettingsLibrarySection.kt" to "SettingsLibrarySection",
        "SettingsDisplaySection.kt" to "SettingsDisplaySection",
        "SettingsScrobblingSection.kt" to "SettingsScrobblingSection",
        "SettingsServersSection.kt" to "SettingsServersSection",
    )

    /**
     * TA1 (what tested): in each of `SettingsPlaybackSection`, `SettingsAdvancedToolsSection`, `SettingsLibrarySection`,
     *   `SettingsDisplaySection`, `SettingsScrobblingSection` (the wrapper) and `SettingsServersSection`, the function
     *   body, comment lines blanked and whitespace collapsed, ENDS with exactly the three statements
     *   `Spacer(modifier = Modifier.height(voxDims.spacerMd))`,
     *   `HorizontalDivider(color = DimWhite.copy(alpha = 0.2f))`, `Spacer(modifier = Modifier.height(voxDims.spacerMd))`,
     *   in that order, with nothing after them; and the block is not doubled (what precedes it does not itself end in
     *   the block). A section that loses its rule, reorders it, changes its alpha or spacers, or gains a trailing
     *   statement after it, fails.
     * TA2 (user-observable): Every Settings section above About (Fidelity Paths, Output via its Annex block, Library,
     *   Display, Scrobbling, Servers) is closed by the same hairline rule with the same gap on either side, on the phone
     *   column and in both tablet panes alike (the rule is section-owned, so neither layout adds or omits it).
     * TA3 (semantics): the Regent's 2026-11-09 ask ("there's a divider between fidelity policies, output and library. But
     *   not for those below. They should also get the same treatment"); Rightful Places R1, A7 (Scrobbling's rule sits
     *   in the wrapper, never in the directly tested `ScrobblingSectionSettings`), A8 (no registry entry; this is not
     *   `registry.M1.1`) and invariant I1. A source pin: it proves the statements and their place, not the drawing.
     */
    @Test
    fun `each section above About ends with the closing rule and nothing after it`() {
        for ((file, function) in closed) {
            val b = body(file, function)
            assertTrue("$function must end with the three-line closing rule", b.endsWith(closingBlock))
            val before = b.removeSuffix(closingBlock).trimEnd()
            assertFalse("$function must not double its closing rule", before.endsWith(closingBlock))
        }
    }

    /**
     * TA1 (what tested): `SettingsAboutSection` contains no `HorizontalDivider(` at all, and its body does not end with
     *   the closing block.
     * TA2 (user-observable): The last section, About, closes bare: no hairline hangs under the final section, where it
     *   would close nothing.
     * TA3 (semantics): the Regent's F3 ruling "Bare" (2026-11-09); Rightful Places invariant I1 (every group except the
     *   last). A source pin.
     */
    @Test
    fun `About closes bare`() {
        val b = body("SettingsAboutSection.kt", "SettingsAboutSection")
        assertFalse("About draws no rule", b.contains("HorizontalDivider("))
        assertFalse("About does not end with the closing block", b.endsWith(closingBlock))
    }

    /**
     * TA1 (what tested): the pin's own reader is sound: each of the seven bodies is found, non-trivial (over 100
     *   characters) and a strict slice of its file, so a silently empty slice cannot make the two pins above pass.
     * TA2 (user-observable): none directly; this keeps the pins above from passing vacuously on a moved or renamed
     *   section, which would let a listener's missing rule go unnoticed.
     * TA3 (semantics): the tool-honesty rule of `Doctrine/test_attestation_charter.md` (a pin must be able to fail).
     */
    @Test
    fun `the section readers find real bodies`() {
        for ((file, function) in closed + ("SettingsAboutSection.kt" to "SettingsAboutSection")) {
            val b = body(file, function)
            assertTrue("$function body is too small to be real", b.length > 100)
        }
    }
}
