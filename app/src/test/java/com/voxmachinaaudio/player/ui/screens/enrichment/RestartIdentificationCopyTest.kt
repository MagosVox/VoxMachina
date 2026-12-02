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

package com.voxmachinaaudio.player.ui.screens.enrichment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restart Identification explanatory copy — Rite of the Steadfast Courtesy,
 * Gate C, sub-item C3 (SC-INV-8). `memory/proposed/
 * campaign_rite_of_the_steadfast_courtesy.md` Gate C, C3.
 *
 * **Regent ruling: copy expansion only** — no status-signal/stall-detection
 * redesign. Asserts the expanded per-spoke explanatory line
 * ([EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION] /
 * [DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION]) names its cost
 * (already-reviewed songs return to the queue) and carries no network-jargon
 * leak — the same forbidden-substring sweep idiom
 * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy]'s
 * sibling copy pools already use for their own vocabulary-boundary tests.
 *
 * **Gate C Veritas fixup [Linguistica P1/P2]** — the cold "fingerprint" verb
 * applied to the listener's own songs was retired from the AcoustID spoke's
 * opening (matches this file's own [EnrichmentReviewCopy]
 * `FINGERPRINT_SCOPE_ENTRY_ROW_TITLE` precedent), and the shared suffix's
 * doubled "review ... review" was reworded to "return to the queue" on both
 * spokes.
 */
class RestartIdentificationCopyTest {

    /** Case-insensitive network-jargon substrings the campaign's own C3 fix
     *  forbids in this copy surface ("no jargon leak (no 'pass', '429',
     *  'Retry-After', 'host')"). */
    private val forbiddenJargon = listOf("pass", "429", "retry-after", "host")

    @Test
    fun `AcoustID explanation names the cost — reviewed songs return to the queue`() {
        val body = EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        assertTrue(
            "must name that already-reviewed songs return to the queue",
            body.contains("return to the queue"),
        )
        assertTrue(
            "must name that past match results are cleared",
            body.contains("cleared"),
        )
    }

    @Test
    fun `Discogs explanation names the cost — reviewed songs return to the queue`() {
        val body = DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        assertTrue(
            "must name that already-reviewed songs return to the queue",
            body.contains("return to the queue"),
        )
        assertTrue(
            "must name that past match results are cleared",
            body.contains("cleared"),
        )
    }

    @Test
    fun `AcoustID explanation names what a restart does and when to use it`() {
        val body = EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        // Gate C Veritas fixup [Linguistica P1] — "fingerprint" retired as a
        // verb applied to the listener's own songs; asserts the replacement
        // "acoustic signature" framing instead of locking in the retired verb.
        assertTrue("must name what a restart re-runs", body.contains("acoustic signature"))
        assertFalse(
            "must not resurrect the retired 'fingerprint' verb",
            body.contains("fingerprints"),
        )
        assertTrue(
            "must name a listener's reason to use it — correcting tags or wrong results",
            body.contains("correcting") || body.contains("prove wrong"),
        )
    }

    @Test
    fun `Discogs explanation names what a restart does and when to use it`() {
        val body = DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        assertTrue("must name what a restart re-runs", body.contains("re-matches"))
        assertTrue(
            "must name a listener's reason to use it — correcting tags or wrong results",
            body.contains("correcting") || body.contains("prove wrong"),
        )
    }

    @Test
    fun `AcoustID explanation contains no forbidden network-jargon substrings`() {
        val body = EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        for (jargon in forbiddenJargon) {
            assertFalse("must not leak network jargon term '$jargon'", body.contains(jargon))
        }
    }

    @Test
    fun `Discogs explanation contains no forbidden network-jargon substrings`() {
        val body = DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase()
        for (jargon in forbiddenJargon) {
            assertFalse("must not leak network jargon term '$jargon'", body.contains(jargon))
        }
    }

    @Test
    fun `both spokes carry parallel copy — same what-when-cost shape, distinct only in the source-specific verb`() {
        // "Parallel copy" per SC-INV-8 — not IDENTICAL (each names its own
        // leg's re-run verb: acoustic-signature lookup vs Discogs match), but
        // the surrounding "anew — worthwhile after correcting tags, or should a
        // match prove wrong... return to the queue... cleared" scaffold is
        // shared verbatim across both spokes.
        val shared = " anew — worthwhile after correcting tags, or should a match prove wrong. " +
            "songs you have already reviewed return to the queue, and their prior matches " +
            "are cleared."
        assertTrue(
            EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase().endsWith(shared),
        )
        assertTrue(
            DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION.lowercase().endsWith(shared),
        )
    }
}
