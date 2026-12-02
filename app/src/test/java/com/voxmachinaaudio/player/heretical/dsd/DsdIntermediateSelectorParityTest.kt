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

package com.voxmachinaaudio.player.heretical.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdRate as EngineDsdRate
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4, T8 lock (the Secundus residue): the heretical lane's copy of the DSD intermediate-rate selector
 * ([HereticalSessionFactory.selectDsdIntermediateRateHz]) equals the engine's ([RegimeClassifier.selectDsdIntermediateRateHz]) at EVERY DSD rate, because the stage's
 * row is keyed by the scan's rate (`scanSampleRateHz`), which the engine's selector chose, and the lane's decimator must land on the same rate.
 *
 * TA1: the two enums' entry sets are equal BY NAME (a rate added on one side only fails here, not silently at a rate nobody iterated), their bit rates agree by name,
 *   and for each name the two selectors return one rate.
 * TA2: a listener's BassPrint on a DSD file sounds the same on either lane, because the stage is resolved at the rate the scan measured.
 * TA3: execution doc 5.5a item 3(ii) / T8.
 */
class DsdIntermediateSelectorParityTest {

    @Test
    fun `the two DsdRate enums carry the same entries by name and bit rate`() {
        val engine = EngineDsdRate.entries.associate { it.name to it.bitRateHz }
        val lane = DsdRate.entries.associate { it.name to it.bitRateHz }
        assertEquals("a DSD rate exists on one side only", engine.keys, lane.keys)
        for ((name, hz) in engine) assertEquals("bit rate of $name", hz, lane.getValue(name))
        assertTrue("the table is not empty", engine.size >= 6)
    }

    @Test
    fun `the heretical selector equals the engine selector at every DsdRate`() {
        for (rate in DsdRate.entries) {
            val engineRate = EngineDsdRate.valueOf(rate.name)
            assertEquals("selectDsdIntermediateRateHz(${rate.name})", RegimeClassifier.selectDsdIntermediateRateHz(engineRate), HereticalSessionFactory.selectDsdIntermediateRateHz(rate))
        }
    }
}
