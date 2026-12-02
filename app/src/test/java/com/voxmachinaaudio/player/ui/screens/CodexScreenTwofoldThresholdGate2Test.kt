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
 * Path-level proof artifact for Rite of the Twofold Threshold, Gate 2 — post-fab
 * cleanup 2026-06-03 scope.
 *
 * Source-text test (sibling pattern to [CodexScreenTwofoldThresholdTest]) asserting
 * the acolyte-frame body landed verbatim per Appendix A and that the canonical
 * card-name constants are live-bound per Q6(a).
 *
 * **Post-fab cleanup 2026-06-03 (Regent ruling):** the *Auguries Vouchsafed* ledger
 * surface was invented scope and was removed from G2. The eight-mode catalog already
 * enumerates the modes; a second per-user ledger surface was not in the original ask.
 * The three ledger-tied assertions (`auguriesLedger` parameter, `AuguriesVouchsafedLedger`
 * composable existence, the *— auguries vouchsafed —* closing heading) were dropped
 * here; assertions about Appendix A load-bearing phrases, the eight-mode catalog
 * live-binding, and the three frozen prose exemplars survive — that body is unchanged.
 *
 * Per [[feedback-no-async-integration-tests-for-diagnostic-ui]] / [[feedback-no-self-audit-dispatch-external]],
 * the body content is verified at the source-text seam. Screenshot tests on the
 * assembled surface are out-of-scope for G2 (deferred to the Scrutator pass).
 */
class CodexScreenTwofoldThresholdGate2Test {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val codexScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt",
    )

    private val source: String get() = codexScreenFile.readText()

    @Test
    fun `acolyte_frame_includes_load_bearing_phrases_verbatim`() {
        // Appendix A load-bearing phrases — Veritas Juris G2 verbatim discipline.
        val loadBearing = listOf(
            "the throne is ",                      // "the throne is *kept*" — split across italic span
            "as he predicted",                     // active attribution (Regent ratification)
            "as you see around you",               // second-person dais gesture (Regent ruling)
            "had to stop, or had been stopped",    // broken-melody dual reading (Note 4)
            "the acolyte does not turn toward the sound", // declining-attention doctrine (Note 5)
            "Some auguries are not auguries",      // seal-thinning hook (Note 6)
            "That is the rule entire.",            // Q8 phrasing
            "and the gathering named for the hour.", // Q9 phrasing
        )
        loadBearing.forEach { phrase ->
            assertTrue(
                "Acolyte frame missing Appendix A load-bearing phrase: \"$phrase\"",
                source.contains(phrase),
            )
        }
    }

    @Test
    fun `eight_mode_catalog_is_live_bound_to_ceremonial_constants`() {
        // Q6(a) — the catalog references the constants, not raw string literals for the
        // seven named titles. Verify each of the seven constant references appears in
        // CodexScreen.kt (chunk_vibe has no constant — its slot is the editorial
        // circumlocution per Q9).
        val constants = listOf(
            "RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.THE_FATED_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.THE_FORGES_WAGER_TITLE",
            "RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE",
        )
        constants.forEach { ref ->
            assertTrue(
                "Eight-mode catalog must live-bind to $ref per Q6(a).",
                source.contains(ref),
            )
        }
    }

    @Test
    fun `three_prose_exemplars_are_frozen_quoted_prose`() {
        // Q6(b) — *The Fated. Lapsed Beloveds. The Forge's Wager.* in the naming-inversion
        // paragraph are rhetorical exemplars, NOT a registry projection. They render as
        // a single literal italic span.
        assertTrue(
            "Three prose exemplars must render as frozen prose (Q6b).",
            source.contains("The Fated. Lapsed Beloveds. The Forge's Wager."),
        )
    }
}
