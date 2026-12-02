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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.heretical.dsd.DsdRate as HereticalDsdRate
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-A (the Architect's P2: "`kRates` mirrors the Kotlin ladder with no parity test"). The native
 * core refuses any (DSD rate, output rate) pair that is not a row of `kRates` in `dsd_decimator_plans.generated.h`. The production
 * callers pick the output rate with `selectDsdIntermediateRateHz`, in two lanes. If the ladder and the table disagree, the create is
 * refused at track start. This file ties the three together: table rows, engine ladder, heretical ladder.
 *
 * Host-only; the header is read as text from the source tree and the test skips LOUDLY when it is absent
 * ([ResamplerBridgeExportsTest][com.voxmachinaaudio.player.audio.ResamplerBridgeExportsTest] precedent).
 */
class DsdRateLadderParityTest {

    private fun ratesOrSkip(): List<DsdPlansHeader.Rate>? {
        val p = DsdPlansHeader.load()
        if (p == null) println("SKIPPED LOUDLY: dsd_decimator_plans.generated.h not on disk from ${System.getProperty("user.dir")}")
        return p?.rates
    }

    /** Rows whose output rate differs from what [select] chooses for the rate of the same name (empty = parity). */
    private fun mismatches(rows: List<DsdPlansHeader.Rate>, select: (String) -> Int): List<String> =
        rows.filter { select(it.name) != it.outHz }.map { "${it.name}: kRates=${it.outHz} ladder=${select(it.name)}" }

    // TA1: for DSD64..DSD2048 asserts, per `kRates` row: the row's dsdHz equals the engine DsdRate.bitRateHz of the same name, and RegimeClassifier.selectDsdIntermediateRateHz
    //      returns exactly the row's outHz; the six rows are the six DsdRate entries (no entry without a row, no row without an entry). POSITIVE CONTROL: a planted table with DSD256's outHz
    //      changed to 352800 is reported as a mismatch by the same comparison.
    // TA2: a ladder and a table that disagree make the native create refuse the pair, so every file of that DSD rate would fail to start (or fall to a fallback path) while its siblings play.
    // TA3: Rite of the Unfolded Descent I8 (lane parity: the heretical mirrors of the rate ladder and DsdRate are equal by test) and the Architect's G1 P2 (kRates <-> ladder).
    @Test
    fun `kRates equals the engine intermediate rate ladder on DSD64 through DSD2048`() {
        val rows = ratesOrSkip() ?: return
        val planted = rows.map { if (it.name == "DSD256") DsdPlansHeader.Rate(it.name, it.dsdHz, 352_800, it.ratio, it.delaySeconds) else it }
        assertTrue("the comparison must see a planted ladder disagreement",
            mismatches(planted) { RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.valueOf(it)) }.isNotEmpty())

        assertEquals(DsdRate.entries.map { it.name }, rows.map { it.name })
        for (row in rows) {
            val rate = DsdRate.valueOf(row.name)
            assertEquals("${row.name}: dsdHz", rate.bitRateHz, row.dsdHz.toLong())
        }
        val bad = mismatches(rows) { RegimeClassifier.selectDsdIntermediateRateHz(DsdRate.valueOf(it)) }
        assertTrue("engine ladder vs kRates: $bad", bad.isEmpty())
    }

    // TA1: the same comparison for the heretical lane: HereticalSessionFactory.selectDsdIntermediateRateHz over heretical.dsd.DsdRate of the same name equals each row's outHz, the heretical
    //      DsdRate bit rates equal the engine's, and the heretical entries are the same six names.
    // TA2: the heretical (bit-perfect-isolated) sessions would refuse the same files if its mirrored ladder drifted from the table.
    // TA3: I8 (lane parity), Wayward Rite complete-segregation (two lanes, one set; the MIRROR comment is documentation, this test is the enforcement).
    @Test
    fun `kRates equals the heretical intermediate rate ladder and its DsdRate mirror`() {
        val rows = ratesOrSkip() ?: return
        assertEquals(DsdRate.entries.map { it.name }, HereticalDsdRate.entries.map { it.name })
        assertEquals(DsdRate.entries.map { it.bitRateHz }, HereticalDsdRate.entries.map { it.bitRateHz })
        assertEquals(DsdRate.entries.map { it.multiplier }, HereticalDsdRate.entries.map { it.multiplier })
        val bad = mismatches(rows) { HereticalSessionFactory.selectDsdIntermediateRateHz(HereticalDsdRate.valueOf(it)) }
        assertTrue("heretical ladder vs kRates: $bad", bad.isEmpty())
        assertFalse(rows.isEmpty())
    }
}
