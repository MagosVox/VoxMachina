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

import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Resumed Print, three cures, Veritas round (Juris P2-b): the readout's "applying" signal reads the same pair as G5,
 * the notch on the shown resolution and the notch the session's DSD payload regime was decided at, each against the live notch.
 *
 * The pure derivation ([deriveBenedictionReadout]) is run directly. The view model's projection that feeds it lives inside
 * `PlaybackViewModel.bindService` (a concrete Android service binding no JVM test drives), so its per-tick sampling of the
 * decided notch is source-pinned below, and said so.
 */
class BenedictionRegimeNotchReadoutTest {

    private val lifted = TemperedResolution.Tempered(
        liftDb = 3.2, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = -0.6,
        reachesTarget = true, tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )

    private fun applying(displayNotch: Int, live: Int, regime: Int?, dsd: Boolean = true) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(lifted, displayNotch), liveNotch = live, sourceIsDsd = dsd,
            policyRefuses = false, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN,
            sessionRegimeNotch = regime,
        ),
    ).applying

    /**
     * TA1 (what tested): on a DSD source with the shown notch equal to the live notch 5: applying when the decided regime notch
     *   differs (0, the double toggle's restart pending); not applying when it is null or equal (5). A PCM source is never
     *   applying on the regime notch. A run of ticks where only the decided notch changes (display and live unchanged) derives
     *   true, then false.
     * TA2 (user-observable): through the restart a BassPrint double toggle costs, the readout shows "Taking effect" until the
     *   restart lands, where before it read settled while the regime was still the old one.
     * TA3 (semantics): campaign "Veritas cure round", "The readout's applying signal reads the same pair" (Juris P2-b), and the
     *   ruled "Retry on its own" text (applying held until the apply lands).
     */
    @Test
    fun `applying reads the decided regime notch beside the shown one`() {
        assertTrue("decided 0 under live 5, display current", applying(displayNotch = 5, live = 5, regime = 0))
        assertFalse("decided null", applying(displayNotch = 5, live = 5, regime = null))
        assertFalse("decided equal", applying(displayNotch = 5, live = 5, regime = 5))
        assertFalse("a PCM source never shows it", applying(displayNotch = 5, live = 5, regime = 0, dsd = false))
        assertTrue("the display compare still stands", applying(displayNotch = 7, live = 5, regime = 5))
        assertEquals("ticks: only the decided notch changes", listOf(true, false),
            listOf(0, 5).map { applying(displayNotch = 5, live = 5, regime = it) })
    }

    /**
     * TA1 (what tested): source pin on `PlaybackViewModel.kt` (comments stripped): the readout's diagnostics map samples
     *   `eng.sessionTemperedRegimeNotch` into its per-tick `BenedictionPacingSample` beside the display, the DSD flag and the returned
     *   level, BEFORE `.distinctUntilChanged()` (so a changed decided notch is a distinct sample and re-derives), and the inputs read
     *   it as `sessionRegimeNotch = pacing?.sessionRegimeNotch`. Pinned, not run: the projection lives in `bindService`.
     * TA2 (user-observable): the readout above follows the session it describes, tick by tick.
     * TA3 (semantics): campaign "Veritas cure round" (Juris P2-b).
     */
    @Test
    fun `source pin - the readout projection samples the decided notch on the tick`() {
        val src = code("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        val sample = ".map { d -> d.pacing?.let { BenedictionPacingSample(it.temperedDisplay, it.temperedSourceIsDsd, " +
            "it.loudnessReturnedDb ?: 0f, eng.sessionTemperedRegimeNotch) } }"
        val at = src.indexOf(sample)
        assertTrue("the sample reads the decided notch", at >= 0)
        assertEquals("exactly once", at, src.lastIndexOf(sample))
        assertTrue("and is distinct-filtered after it",
            src.substring(at + sample.length).trimStart().startsWith(".distinctUntilChanged(),"))
        assertTrue("the inputs carry it", src.indexOf("sessionRegimeNotch = pacing?.sessionRegimeNotch,", at) > at)
    }

    private fun code(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (f.exists()) {
                return f.readText().replace("\r\n", "\n").lineSequence()
                    .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }
}
