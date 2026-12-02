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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Settled Title — Veritas/Logis I4 proof artifact.
 *
 * [isVinylDetailedTier] gates the expensive detailed Canvas composition (5 orbit bands,
 * dust motes, axis hairlines, bloom glints) against the cheap two-band thumbnail tier.
 * The gate is dp-based (density-independent) and INCLUSIVE at the 64dp boundary, so the
 * tier a given caller renders is the same on every device density — the fix for the
 * raw-px density cliff that put 40dp library thumbnails into the detailed tier on the
 * LG G8 (3.5x) while sparing the S24 (2.6x). JVM-pure coverage of every real caller size.
 */
class VinylGroovePlaceholderTierTest {

    @Test
    fun `list thumbnail callers render the cheap thumbnail tier`() {
        assertFalse(isVinylDetailedTier(40.dp)) // SongItem / GhostSongItem
        assertFalse(isVinylDetailedTier(44.dp)) // AuguryCard
        assertFalse(isVinylDetailedTier(48.dp)) // LibraryScreen Artists tab
        assertFalse(isVinylDetailedTier(56.dp)) // Albums tab / ArtistDetail small art / QueueRail Compact
    }

    @Test
    fun `just below the inclusive boundary stays cheap`() {
        assertFalse(isVinylDetailedTier(63.dp))
    }

    @Test
    fun `queue and hero art render the detailed tier`() {
        assertTrue(isVinylDetailedTier(64.dp))  // QueueRail Regular — exactly on the inclusive boundary
        assertTrue(isVinylDetailedTier(72.dp))  // QueueRail Large
        assertTrue(isVinylDetailedTier(300.dp)) // NowPlaying / Album / Artist hero art
    }
}
