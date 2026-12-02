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

package com.voxmachinaaudio.player.data.loudness.scan

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [EngineSessionLivenessWitness] — Rite of the Unbidden Level, Gate 5.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §13 G5, G4
 * CARRIED (c), Warmaster ruling (iii).
 *
 * Proves the single-derivation-point contract: [EngineSessionLivenessWitness.current]
 * always reads the LIVE value of whatever [kotlinx.coroutines.flow.StateFlow]
 * was attached — never a snapshot copy — and degrades to the correct
 * degenerate `false` once detached, mirroring
 * [com.voxmachinaaudio.player.widget.LesserWitnessController.instance]'s
 * own set/clear discipline (class KDoc).
 */
class EngineSessionLivenessWitnessTest {

    @After
    fun tearDown() {
        // Defensive — this object is a process-wide singleton; leaving a
        // stale attachment from one test would poison the next.
        EngineSessionLivenessWitness.detach()
    }

    @Test
    fun `current is false before any attach — the correct degenerate value`() {
        assertEquals(false, EngineSessionLivenessWitness.current)
    }

    @Test
    fun `current mirrors the attached StateFlow live, not a snapshot`() {
        val flow = MutableStateFlow(false)
        EngineSessionLivenessWitness.attach(flow)

        assertEquals(false, EngineSessionLivenessWitness.current)

        // The engine's OWN flow flips — no re-attach call, proving `current`
        // reads the live reference rather than a value copied at attach time.
        flow.value = true
        assertEquals(true, EngineSessionLivenessWitness.current)

        flow.value = false
        assertEquals(false, EngineSessionLivenessWitness.current)
    }

    @Test
    fun `detach reverts to the degenerate false even if the underlying flow is still true`() {
        val flow = MutableStateFlow(true)
        EngineSessionLivenessWitness.attach(flow)
        assertEquals(true, EngineSessionLivenessWitness.current)

        EngineSessionLivenessWitness.detach()

        assertEquals(
            "a detached witness must read false regardless of the OLD flow's last value — " +
                "no service is alive to own that state anymore",
            false,
            EngineSessionLivenessWitness.current,
        )
    }

    @Test
    fun `re-attach after detach picks up the new flow`() {
        val firstFlow = MutableStateFlow(true)
        EngineSessionLivenessWitness.attach(firstFlow)
        EngineSessionLivenessWitness.detach()

        val secondFlow = MutableStateFlow(false)
        EngineSessionLivenessWitness.attach(secondFlow)
        assertEquals(false, EngineSessionLivenessWitness.current)

        secondFlow.value = true
        assertEquals(true, EngineSessionLivenessWitness.current)

        // The stale first flow flipping must have zero effect post-reattach.
        firstFlow.value = false
        assertEquals(true, EngineSessionLivenessWitness.current)
    }
}
