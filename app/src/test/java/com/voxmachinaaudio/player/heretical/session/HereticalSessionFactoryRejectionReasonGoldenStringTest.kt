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

package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden-string tests for [HereticalSessionFactory.RejectionReason.displayMessage] —
 * the three WavPack-DSD multichannel refusal reasons.
 *
 * Rite of the Named Ceiling G7, late-audit Kotlin fixup, Fix C [P2]. Magos Linguistica
 * found NO test pinning either string. That gap is not theoretical: one of these two
 * exact strings was already found FLATLY FALSE once, at the G6 gate close — the prior
 * [HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED] text claimed
 * "supports stereo files only" after the ceiling had already been lifted to
 * [WavpackDsdNativeBridge.MAX_CHANNELS] (6) channels, and had to be rewritten. Nothing
 * guards against the next drift — these tests are that guard.
 *
 * **Fabricator Primus final fixup (Fix 2, [P2]):** this file previously imported the
 * SOVEREIGN [com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge] to
 * assert a HERETICAL display string against it — a mirror-boundary crossing that
 * `HereticalSegregationTest` cannot catch (it only scans `app/src/main`, not
 * `app/src/test`). The heretical mirror has its own `MAX_CHANNELS` constant at
 * [WavpackDsdNativeBridge]; if the two ceilings ever diverge, asserting against the
 * wrong one would pass falsely. Now imports the heretical constant.
 *
 * [multichannelWvdsdUnsupported_interpolatesMaxChannels_notHardcodedNumber] is the
 * sharper of the three: it asserts the string tracks
 * [WavpackDsdNativeBridge.MAX_CHANNELS] by interpolation rather than embedding a
 * hardcoded digit, so a future ceiling change cannot silently re-introduce the same
 * false-claim defect the G6 rewrite fixed.
 */
class HereticalSessionFactoryRejectionReasonGoldenStringTest {

    @Test
    fun multichannelWvdsdUnsupported_pinnedText() {
        assertEquals(
            "This WavPack-DSD file declares more channels than the Engine can " +
                "decode. WavPack-DSD decoding supports up to " +
                "${WavpackDsdNativeBridge.MAX_CHANNELS} channels.",
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED.displayMessage,
        )
    }

    /**
     * The string must derive its channel count from [WavpackDsdNativeBridge
     * .MAX_CHANNELS] — never a bare digit — so a future ceiling change (the exact
     * defect class the G6 gate close caught: "supports stereo files only" surviving
     * the ceiling being lifted from 2 to 6) cannot silently re-drift the claim false.
     */
    @Test
    fun multichannelWvdsdUnsupported_interpolatesMaxChannels_notHardcodedNumber() {
        val text = HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED.displayMessage
        assertTrue(
            "must name the CURRENT ceiling (${WavpackDsdNativeBridge.MAX_CHANNELS})",
            text.contains("up to ${WavpackDsdNativeBridge.MAX_CHANNELS} channels"),
        )
        // Guard against the specific historical false claim (Charter A1/B2 fixup at G6):
        // this text must never again claim a stereo-only ceiling.
        assertTrue(
            "must not resurrect the flatly-false 'stereo files only' claim struck at G6",
            !text.contains("stereo files only", ignoreCase = true),
        )
    }

    @Test
    fun multichannelWvdsdLayoutUnverifiable_pinnedText() {
        assertEquals(
            "This WavPack-DSD file's channel layout could not be verified — the " +
                "declared channel count does not match what the Engine's decoder " +
                "determines once the file is opened. The Engine will not play it " +
                "under an assumed layout.",
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE.displayMessage,
        )
    }

    /**
     * G7 late-audit Kotlin fixup, Fix 1. The third reason — split out of what used to
     * be folded into MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE's text via a boolean —
     * covering the native open()-time layout refusal where no channel count is ever
     * compared. Must NOT claim a count comparison ("does not match") — that claim is
     * exactly the false-mechanism defect this reason exists to close.
     */
    @Test
    fun multichannelWvdsdLayoutUnnameable_pinnedText() {
        assertEquals(
            "This WavPack-DSD file's speaker layout could not be named by the " +
                "Engine's decoder when the file was opened. The Engine will not " +
                "play it under an assumed layout.",
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE.displayMessage,
        )
    }

    @Test
    fun multichannelWvdsdLayoutUnnameable_doesNotClaimACountComparison() {
        val text = HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE.displayMessage
        assertTrue(
            "this cause never compares a probe count against a native count — the " +
                "text must not claim a mismatch/does-not-match comparison happened",
            !text.contains("does not match", ignoreCase = true) &&
                !text.contains("channel count", ignoreCase = true),
        )
    }

    /**
     * The three reasons must never share text — each names a distinct cause
     * (ceiling-exceeded / layout-could-not-be-named / layout-could-not-be-verified)
     * per the G6 audit ruling and the G7 late-audit fixup that split them further; a
     * future edit collapsing any two back to one string would silently un-fix that
     * defect.
     */
    @Test
    fun theThreeReasons_neverShareDisplayText() {
        val texts = setOf(
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED.displayMessage,
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE.displayMessage,
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE.displayMessage,
        )
        assertEquals("all three display strings must be pairwise distinct", 3, texts.size)
    }

    /**
     * Rite of the Witnessed Channel Order — Gate 2 (Δ2 PARALLEL ruling). This DSDIFF
     * cause must NOT borrow WavPack's "unnameable" vocabulary — the file DID name an
     * order, the Engine just does not recognize it. Distinct firing mechanism (pure
     * Kotlin table lookup, not native-ABI) from all three WVDSD causes above.
     */
    @Test
    fun multichannelDsdiffLayoutDeclaredNoncanonical_pinnedText() {
        assertEquals(
            "This DSDIFF file declares a speaker channel order the Engine does not " +
                "recognize as a canonical layout. The Engine will not play it under an " +
                "assumed (WAVEX) order.",
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_DSDIFF_LAYOUT_DECLARED_NONCANONICAL
                .displayMessage,
        )
    }

    @Test
    fun multichannelDsdiffLayoutDeclaredNoncanonical_doesNotClaimUnnameable() {
        val text = HereticalSessionFactory.RejectionReason
            .MULTICHANNEL_DSDIFF_LAYOUT_DECLARED_NONCANONICAL.displayMessage
        assertTrue(
            "a DSDIFF file that DECLARES an order has been named — this text must not " +
                "claim the layout could not be named at all (that is the WavPack " +
                "LAYOUT_UNNAMEABLE claim, a different mechanism, charter §I.1)",
            !text.contains("could not be named", ignoreCase = true),
        )
    }

    @Test
    fun allFourMultichannelReasons_pairwiseDistinctText() {
        val texts = setOf(
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_UNSUPPORTED.displayMessage,
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE.displayMessage,
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE.displayMessage,
            HereticalSessionFactory.RejectionReason.MULTICHANNEL_DSDIFF_LAYOUT_DECLARED_NONCANONICAL
                .displayMessage,
        )
        assertEquals("all four multichannel refusal strings must be pairwise distinct", 4, texts.size)
    }
}
