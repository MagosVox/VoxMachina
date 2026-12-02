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

package com.voxmachinaaudio.player.persistence

import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gated Print: the gate's pure predicate and the effective notch it feeds (campaign §2 L1/L3, §5 "The predicate").
 *
 * Built API: `TemperedPreferenceStore.gateOpen(source, penitent)`; `TemperedPreferenceStore.effectiveNotch(enabled, notch, gateOpen)`.
 */
class TemperedGateTruthTest {

    private fun gateOpen(source: NormalizationSource, penitent: Boolean) = TemperedPreferenceStore.gateOpen(source, penitent)
    private fun effective(enabled: Boolean, notch: Int, open: Boolean) = TemperedPreferenceStore.effectiveNotch(enabled, notch, open)

    /**
     * TA1 (what tested): every NormalizationSource x Penitent/not: the gate is open exactly for LOUDNESS off Penitent; the
     *   measurement is not an input (the predicate takes only the source and the path).
     * TA2 (user-observable): BassPrint runs only while Loudness Normalization is the normalization in force, and never on Penitent,
     *   where ReplayGain is forced whatever the stored setting says.
     * TA3 (semantics): campaign lock L1 (the gate) and L3 (Penitent, F3a); "the source IN FORCE" (F1).
     */
    @Test
    fun `the gate is open only for LOUDNESS off Penitent`() {
        for (source in NormalizationSource.entries) for (penitent in listOf(false, true)) {
            assertEquals("$source penitent=$penitent", source == NormalizationSource.LOUDNESS && !penitent, gateOpen(source, penitent))
        }
        assertTrue(gateOpen(NormalizationSource.LOUDNESS, false))
        assertFalse(gateOpen(NormalizationSource.LOUDNESS, true))
        assertFalse("the default source", gateOpen(NormalizationSource.REPLAYGAIN, false))
        assertFalse(gateOpen(NormalizationSource.NONE, false))
    }

    /**
     * TA1 (what tested): the gate is open with Loudness Normalization on whatever the measurement: the predicate has no measurement
     *   input, so an unmeasured library opens it, and the effective notch at the open gate is the remembered notch.
     * TA2 (user-observable): a listener who turns Loudness Normalization on and has measured nothing yet finds BassPrint available,
     *   and each track is lifted once it has been measured (the readout's own "not yet measured" line speaks for the rest).
     * TA3 (semantics): the Regent's copy ruling 2026-11-15 (the measurement clause is description, not a condition); L1.
     */
    @Test
    fun `the gate is open with Loudness Normalization on and nothing measured`() {
        val predicate = TemperedPreferenceStore::class.java.declaredMethods + TemperedPreferenceStore.Companion::class.java.declaredMethods
        val gate = predicate.filter { it.name == "gateOpen" }
        assertTrue("the predicate exists", gate.isNotEmpty())
        for (m in gate) assertEquals("source and path only, no measurement input: ${m.name}${m.parameterTypes.toList()}", 2, m.parameterCount)
        assertTrue(gateOpen(NormalizationSource.LOUDNESS, false))
        assertEquals(7, effective(true, 7, gateOpen(NormalizationSource.LOUDNESS, false)))
    }

    /**
     * TA1 (what tested): effective notch over enabled/disabled x gate open/closed x notches 0, 1, 7, 10, 11, -3, 99: open and enabled
     *   hands the clamped notch (0 -> 1, 11 -> 10, -3 -> 1, 99 -> 10); disabled or gated hands 0; the open result equals the
     *   pre-gate two-value rule.
     * TA2 (user-observable): a gated BassPrint is exactly BassPrint off for the engine; an open one is the dial's position.
     * TA3 (semantics): campaign §5 ("`enabled AND gate ? notch : 0`"); I1; Benediction "the UI hands the engine `enabled ? notch : 0`".
     */
    @Test
    fun `the effective notch is the clamped notch only when enabled and the gate is open`() {
        for (enabled in listOf(false, true)) for (open in listOf(false, true)) for (n in listOf(0, 1, 7, 10, 11, -3, 99)) {
            val expected = if (enabled && open) TemperedPreferenceStore.clampNotch(n) else 0
            assertEquals("enabled=$enabled open=$open notch=$n", expected, effective(enabled, n, open))
        }
        assertEquals(7, effective(true, 7, true))
        assertEquals(0, effective(true, 7, false))
        assertEquals(10, effective(true, 99, true))
        assertEquals(0, effective(true, 99, false))
    }
}
