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

package com.voxmachinaaudio.player.network.trust

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Locked-copy pin for [TlsTrustCopy] — Native Tongues G2 Gate C wave 2c,
 * deliverable 5. VERBATIM strings pinned so an editorial pass cannot drift
 * silently; forbidden-substring sweeps per the house Linguistica idiom
 * (never the openssl `-fingerprint` cross-check phrasing; never
 * alarm/compromise vocabulary on the benign Docker cert-regen trigger).
 */
class TlsTrustCopyTest {

    // Locked copy re-pinned DELIBERATELY — Cure Wave W-C1b items 4+6
    // (Linguistica P1/P2): terminology unified on "fingerprint" (the
    // trust-changed card line previously said "signature"), and the
    // first-contact promise restated truthfully (a pin verifies identity on
    // future connections; "on every connection from now on" was an
    // overclaim). Copy + lock changed together in the same wave, per the
    // locked-copy discipline.
    @Test
    fun `FIRST_CONTACT_EXPLANATION is pinned verbatim`() {
        assertEquals(
            "This server's identity could not be confirmed by a public certificate authority — " +
                "common for a self-hosted server. The fingerprint below identifies the certificate " +
                "the server presented; if you have access to the server, its own admin console or " +
                "logs can confirm this same value. Trusting it here teaches the Engine to verify " +
                "that future connections reach this exact server.",
            TlsTrustCopy.FIRST_CONTACT_EXPLANATION,
        )
    }

    @Test
    fun `TRUST_CHANGED_CARD_LINE is pinned verbatim`() {
        assertEquals(
            "This server's certificate fingerprint has changed. Often just the server restarting with a " +
                "freshly generated certificate. Tap to re-confirm.",
            TlsTrustCopy.TRUST_CHANGED_CARD_LINE,
        )
    }

    @Test
    fun `TRUST_CHANGED_EXPLANATION is pinned verbatim`() {
        assertEquals(
            "Here is the server's new fingerprint. This usually happens after a routine restart of a " +
                "self-hosted server without a saved certificate — the same benign event that produces a " +
                "new self-signed certificate every time. If you have access to the server, its own admin " +
                "console can confirm this matches. Re-confirming teaches the Engine to recognize this " +
                "certificate going forward.",
            TlsTrustCopy.TRUST_CHANGED_EXPLANATION,
        )
    }

    @Test
    fun `TRUST_CHANGED_NOW_SYSTEM_TRUSTED is pinned verbatim`() {
        assertEquals(
            "This server's certificate is now issued by a publicly trusted authority — the Engine " +
                "confirmed it automatically. Nothing else to do.",
            TlsTrustCopy.TRUST_CHANGED_NOW_SYSTEM_TRUSTED,
        )
    }

    @Test
    fun `TRUST_CHANGED_OPS_FAILURE is pinned verbatim`() {
        assertEquals(
            "The server could not be reached to confirm its certificate. Check that it is reachable and try again.",
            TlsTrustCopy.TRUST_CHANGED_OPS_FAILURE,
        )
    }

    // -- Forbidden-substring sweeps (Linguistica idiom) --------------------

    private val allCopy = listOf(
        TlsTrustCopy.FIRST_CONTACT_EXPLANATION,
        TlsTrustCopy.TRUST_CHANGED_CARD_LINE,
        TlsTrustCopy.TRUST_CHANGED_EXPLANATION,
        TlsTrustCopy.TRUST_CHANGED_NOW_SYSTEM_TRUSTED,
        TlsTrustCopy.TRUST_CHANGED_OPS_FAILURE,
    )

    @Test
    fun `never the openssl -fingerprint cross-check phrasing`() {
        allCopy.forEach { copy ->
            assertFalse("must never mention openssl: [$copy]", copy.contains("openssl", ignoreCase = true))
            assertFalse("must never say '-fingerprint': [$copy]", copy.contains("-fingerprint"))
        }
    }

    @Test
    fun `fingerprint is the one term for the pinned value — never signature`() {
        // Cure Wave W-C1b item 4: FIRST_CONTACT and TRUST_CHANGED copy must
        // speak one consistent vocabulary for the SPKI digest.
        allCopy.forEach { copy ->
            assertFalse("must never say 'signature': [$copy]", copy.contains("signature", ignoreCase = true))
        }
    }

    @Test
    fun `never alarm or compromise vocabulary on the benign Docker cert-regen case`() {
        val alarming = listOf("attack", "compromised", "unsafe", "hacked", "breach")
        listOf(TlsTrustCopy.TRUST_CHANGED_CARD_LINE, TlsTrustCopy.TRUST_CHANGED_EXPLANATION).forEach { copy ->
            alarming.forEach { word ->
                assertFalse("must never say '$word': [$copy]", copy.contains(word, ignoreCase = true))
            }
        }
    }
}
