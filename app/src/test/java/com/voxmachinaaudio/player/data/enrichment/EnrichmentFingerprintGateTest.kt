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

package com.voxmachinaaudio.player.data.enrichment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * INV-14 named test — Rite of the Attested Identity, Gate 2 ("Fingerprint
 * tap, native"). `memory/proposed/campaign_rite_of_the_attested_identity.md`
 * §6 G2, §7 INV-14: "Named test: ZERO fingerprint-decode admission when the
 * toggle is off."
 *
 * Pure-function test — no DataStore, no coroutines, no Robolectric needed,
 * since [EnrichmentFingerprintGate] is a side-effect-free decision core
 * (class KDoc).
 */
class EnrichmentFingerprintGateTest {

    @Test
    fun `toggle off denies fingerprint-decode admission — INV-14`() {
        assertFalse(EnrichmentFingerprintGate.isFingerprintDecodeAdmitted(enrichmentEnabled = false))
    }

    @Test
    fun `toggle on admits fingerprint-decode`() {
        assertTrue(EnrichmentFingerprintGate.isFingerprintDecodeAdmitted(enrichmentEnabled = true))
    }
}
