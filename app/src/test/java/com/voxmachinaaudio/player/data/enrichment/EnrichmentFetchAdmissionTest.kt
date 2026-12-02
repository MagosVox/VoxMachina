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
 * [EnrichmentFetchAdmission] — INV-10, Rite of the Attested Identity, Gate 3
 * ("Network drip"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G3, §7 INV-10.
 */
class EnrichmentFetchAdmissionTest {

    @Test
    fun `fetch is NOT admitted when egress consent is false — default-DENY`() {
        assertFalse(EnrichmentFetchAdmission.isFetchAdmitted(egressConsentEnabled = false))
    }

    @Test
    fun `fetch IS admitted when egress consent is true`() {
        assertTrue(EnrichmentFetchAdmission.isFetchAdmitted(egressConsentEnabled = true))
    }
}
