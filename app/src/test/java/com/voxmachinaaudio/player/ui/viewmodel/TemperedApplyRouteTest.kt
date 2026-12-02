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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.engine.dsp.BlockedReason
import com.voxmachinaaudio.player.engine.dsp.DefaultStagePolicies
import com.voxmachinaaudio.player.engine.dsp.DspApplySessionConditions
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Basshead's Benediction G2b: the tempered stage's Apply Now routes (execution doc §5.3b).
 *
 * TA1: not dirty → no-op; the heretical path → HERETICAL_REBUILD (G4, item 6); a refusing policy → no stage to apply; a DSD source (DSD transport, or
 * a decimated DSD file on a PCM wire) → DSD_REGIME_REBUILD; a PCM session → the orchestrator's 100 ms rewind, under
 * EQ's policy.
 * TA2: a slider release on a DSD track re-decides its demotion through the rebuild (returning to 0 restores native
 * DSD); on PCM it is heard after a short rewind with the 10 ms fade.
 * TA3: §5.3b (Apply Now; native DSD: "Apply goes through DSD_REGIME_REBUILD").
 */
class TemperedApplyRouteTest {

    private fun session(dsdTransport: Boolean = false, bitPerfect: Boolean = false, active: Boolean = true) =
        DspApplySessionConditions(sessionActive = active, isReservoirStrategy = true, isBitPerfect = bitPerfect, isDsdTransport = dsdTransport)

    @Test
    fun `routes`() {
        assertEquals(ApplyTemperedRoute.NOT_DIRTY_NOOP, chooseApplyTemperedRoute(session(), dirty = false, sourceIsDsd = true, heretical = false))
        // G4 (item 6): the heretical lane is a settled rebuild at the position (its stage is built at create), whatever the source and the session's state.
        assertEquals(ApplyTemperedRoute.HERETICAL_REBUILD, chooseApplyTemperedRoute(session(), dirty = true, sourceIsDsd = false, heretical = true))
        assertEquals(ApplyTemperedRoute.HERETICAL_REBUILD, chooseApplyTemperedRoute(session(active = false), dirty = true, sourceIsDsd = true, heretical = true))
        assertEquals(ApplyTemperedRoute.NOT_DIRTY_NOOP, chooseApplyTemperedRoute(session(), dirty = false, sourceIsDsd = false, heretical = true))
        assertEquals(ApplyTemperedRoute.NO_STAGE_NOOP, chooseApplyTemperedRoute(session(bitPerfect = true), true, sourceIsDsd = true, heretical = false))
        assertEquals(ApplyTemperedRoute.DSD_REGIME_REBUILD, chooseApplyTemperedRoute(session(dsdTransport = true), true, sourceIsDsd = true, heretical = false))
        assertEquals(ApplyTemperedRoute.DSD_REGIME_REBUILD, chooseApplyTemperedRoute(session(), true, sourceIsDsd = true, heretical = false))
        assertEquals(ApplyTemperedRoute.ORCHESTRATOR_APPLY, chooseApplyTemperedRoute(session(), true, sourceIsDsd = false, heretical = false))
        assertEquals(ApplyTemperedRoute.ORCHESTRATOR_APPLY, chooseApplyTemperedRoute(session(active = false), true, sourceIsDsd = true, heretical = false))
    }

    @Test
    fun `the stage takes EQ's policy`() {
        assertEquals(DefaultStagePolicies[DspApplyStage.EQ]!!.rewindMs, DefaultStagePolicies[DspApplyStage.TEMPERED]!!.rewindMs)
        assertEquals(100L, DefaultStagePolicies[DspApplyStage.TEMPERED]!!.rewindMs)
        assertEquals(DefaultStagePolicies[DspApplyStage.EQ]!!.displayMode, DefaultStagePolicies[DspApplyStage.TEMPERED]!!.displayMode)
        // G5 (build list 3): EQ's enforced reasons MINUS the non-reservoir transport (INLINE is struck) and no visibility timeout.
        assertEquals(DefaultStagePolicies[DspApplyStage.EQ]!!.enforcedReasons - BlockedReason.NON_RESERVOIR_TRANSPORT, DefaultStagePolicies[DspApplyStage.TEMPERED]!!.enforcedReasons)
        assertEquals(null, DefaultStagePolicies[DspApplyStage.TEMPERED]!!.visibilityTimeoutMs)
    }
}
