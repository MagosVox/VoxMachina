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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Law XIV path-level proof for the production predicate
 * [HvcPersistedVolumeResolver.resolvePersistedHvcDb], which is called from
 * [com.voxmachinaaudio.player.service.PlaybackService.dispatchOnProfilesReady]
 * to seed [com.voxmachinaaudio.player.engine.PlaybackEngine.seedHvcVolumeDb]
 * with the per-identity remembered dB on attach, or the legacy global fallback when
 * no v2 entry exists for this identity (I-FIRST-TIME-SEED-FROM-GLOBAL).
 *
 * The production predicate IS the tested predicate — no inline reimplementation
 * (I-RESOLVER-IN-PRODUCTION-PATH).
 *
 * Rite of the Remembered Sink — G1.
 */
class HvcPersistedVolumeResolverTest {

    @Test
    fun `entry with non-null volumeDb returns persisted value`() {
        val entry = HvcQuirkEntry(
            capability = HvcCapability.HVC_CAPABLE_MASTER,
            fuId = 5,
            volumeDb = -12.5f,
        )
        assertEquals(-12.5f, HvcPersistedVolumeResolver.resolvePersistedHvcDb(entry, -60f))
    }

    @Test
    fun `v1 entry with null volumeDb returns fallback`() {
        val entry = HvcQuirkEntry(
            capability = HvcCapability.HVC_CAPABLE_MASTER,
            fuId = 5,
            volumeDb = null,
        )
        assertEquals(-60f, HvcPersistedVolumeResolver.resolvePersistedHvcDb(entry, -60f))
    }

    @Test
    fun `null entry returns fallback`() {
        assertEquals(-60f, HvcPersistedVolumeResolver.resolvePersistedHvcDb(null, -60f))
    }
}
