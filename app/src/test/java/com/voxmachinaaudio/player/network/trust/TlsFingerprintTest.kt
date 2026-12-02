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

import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TlsFingerprint] — Native Tongues G2, Gate A ("The Divided Trust"),
 * R-G2-3. `memory/proposed/campaign_rite_of_the_second_tongue.md` §2.5
 * R-G2-3.
 */
class TlsFingerprintTest {

    @Test
    fun `spkiSha256 renders 32 bytes as uppercase colon-separated hex`() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("host.example.com").build()

        val fingerprint = TlsFingerprint.spkiSha256(cert.certificate)

        // 32 bytes -> 64 hex chars + 31 separating colons.
        assertEquals(95, fingerprint.length)
        assertTrue(
            "must be uppercase colon-separated hex",
            Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){31}$").matches(fingerprint),
        )
    }

    @Test
    fun `spkiSha256 is deterministic for the SAME certificate`() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("host.example.com").build()

        val first = TlsFingerprint.spkiSha256(cert.certificate)
        val second = TlsFingerprint.spkiSha256(cert.certificate)

        assertEquals(first, second)
    }

    @Test
    fun `spkiSha256 differs across two independently-generated certificates`() {
        val certA = HeldCertificate.Builder().addSubjectAlternativeName("a.example.com").build()
        val certB = HeldCertificate.Builder().addSubjectAlternativeName("b.example.com").build()

        assertNotEquals(
            TlsFingerprint.spkiSha256(certA.certificate),
            TlsFingerprint.spkiSha256(certB.certificate),
        )
    }
}
