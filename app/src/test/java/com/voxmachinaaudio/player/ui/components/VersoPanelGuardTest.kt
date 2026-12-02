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

import com.voxmachinaaudio.player.data.db.VersoCarrier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [resolveVersoDisplayPath] — the single GV-6/GV-11 collapse point for
 * [VersoPanel]'s back-cover display. Rite of the Trued Obverse — Gate 2 (revives Rite
 * of the Graven Verso, Gate B).
 */
class VersoPanelGuardTest {

    @Test
    fun `null carrier resolves to absence`() {
        assertNull(resolveVersoDisplayPath(carrier = null, currentSongId = 1L))
    }

    @Test
    fun `null currentSongId resolves to absence even with a populated carrier`() {
        val carrier = VersoCarrier(id = 1L, embeddedArtPathBack = "/cache/art/1_back.jpg")
        assertNull(resolveVersoDisplayPath(carrier = carrier, currentSongId = null))
    }

    @Test
    fun `GV-11 — mismatched carrier id resolves to absence, never a stale-track render`() {
        val staleCarrier = VersoCarrier(id = 1L, embeddedArtPathBack = "/cache/art/1_back.jpg")
        assertNull(
            "a carrier still resolving the just-skipped track must never render beside the new track",
            resolveVersoDisplayPath(carrier = staleCarrier, currentSongId = 2L),
        )
    }

    @Test
    fun `matching id with a populated path resolves to that path`() {
        val carrier = VersoCarrier(id = 5L, embeddedArtPathBack = "/cache/art/5_back.jpg")
        assertEquals("/cache/art/5_back.jpg", resolveVersoDisplayPath(carrier = carrier, currentSongId = 5L))
    }

    @Test
    fun `GV-6 — null embeddedArtPathBack resolves to absence (never-embedded)`() {
        val carrier = VersoCarrier(id = 5L, embeddedArtPathBack = null)
        assertNull(resolveVersoDisplayPath(carrier = carrier, currentSongId = 5L))
    }

    @Test
    fun `GV-6 — blank embeddedArtPathBack resolves to absence (defense-in-depth)`() {
        val carrier = VersoCarrier(id = 5L, embeddedArtPathBack = "   ")
        assertNull(resolveVersoDisplayPath(carrier = carrier, currentSongId = 5L))
    }
}
