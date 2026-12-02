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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-B (fixup ITEM 8 and ITEM 6) - the publisher's three modulator-voice
 * writers and their reset semantics: the creed's two engine-held rate facts and the last admission
 * witness survive a session reset; the watch's reading is session-scoped. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ModulatorVoicePublisherTest {

    /**
     * TA1 (what tested): `updateModulatedRates(DSD256, DSD128)` publishes stored DSD256 and cap DSD128;
     *   `updateModulatedRates(DSD256, null)` clears the cap and keeps the stored rate; a fresh publisher
     *   reads both as null (nothing published yet).
     * TA2 (user-observable): The dossier and G3's confession read the cap the Engine actually holds, and
     *   see it lifted when the Engine lifts it.
     * TA3 (semantics): The cap is published state, not only a field of the Engine (Gate 2-B ITEM 8).
     */
    @Test
    fun `the stored rate and the cap are published and cleared with the Engine's own state`() {
        val publisher = EngineDiagnosticsPublisher()
        assertNull(publisher.diagnostics.value.modulatedStoredRate)
        assertNull(publisher.diagnostics.value.modulatedRateCap)
        publisher.updateModulatedRates(DsdRate.DSD256, DsdRate.DSD128)
        assertEquals(DsdRate.DSD256, publisher.diagnostics.value.modulatedStoredRate)
        assertEquals(DsdRate.DSD128, publisher.diagnostics.value.modulatedRateCap)
        publisher.updateModulatedRates(DsdRate.DSD256, null)
        assertEquals(DsdRate.DSD256, publisher.diagnostics.value.modulatedStoredRate)
        assertNull(publisher.diagnostics.value.modulatedRateCap)
    }

    /**
     * TA1 (what tested): `updateModulatorWatch("COST_STARVATION", false, 31, 3_000_000_000, 0.86, 0.012)`
     *   publishes a reading with spanMs 3 000 (3 000 000 000 ns / 1 000 000), gated false, 31 samples, the
     *   two fractions and the session-cumulative loop-event totals (4 overloads, 17 clamped steps, 2 non-finite); a second write replaces the first; `resetSession()` clears the watch reading but
     *   leaves the stored rate, the cap and the admission witness exactly as published (engine-lifetime
     *   and last-launch state).
     * TA2 (user-observable): The next track's watch starts blank, while the rate the listener chose and
     *   the cap the Engine placed do not vanish at a track boundary.
     * TA3 (semantics): Session-scoped versus engine-lifetime partition of the typed voice's published
     *   state (`resetSession` KDoc).
     */
    @Test
    fun `the watch reading is session scoped and the rate facts and admission witness survive a reset`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.updateModulatedRates(DsdRate.DSD512, DsdRate.DSD256)
        val admission = ModulatorAdmissionDiagnostics("COST_STARVATION", 912L, false, 1.4)
        publisher.updateModulatorAdmission(admission)
        publisher.updateModulatorWatch("COST_STARVATION", false, 31, 3_000_000_000L, 0.86, 0.012, 4L, 17L, 2L)
        val watch = publisher.diagnostics.value.modulatorWatch!!
        assertEquals(3_000L, watch.spanMs)
        assertEquals(31, watch.samples)
        assertEquals(0.86, watch.busyFraction!!, 0.0)
        assertEquals(Triple(4L, 17L, 2L), Triple(watch.overloads, watch.clips, watch.nonFinite))
        publisher.updateModulatorWatch("HEALTHY", true, 0, 0L, null, null, 0L, 0L, 0L)
        assertEquals("HEALTHY", publisher.diagnostics.value.modulatorWatch!!.verdict)

        publisher.resetSession()
        assertNull(publisher.diagnostics.value.modulatorWatch)
        assertEquals(DsdRate.DSD512, publisher.diagnostics.value.modulatedStoredRate)
        assertEquals(DsdRate.DSD256, publisher.diagnostics.value.modulatedRateCap)
        assertEquals(admission, publisher.diagnostics.value.modulatorAdmission)
    }
}
