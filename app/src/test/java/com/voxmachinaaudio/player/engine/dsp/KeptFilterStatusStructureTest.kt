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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Kept Filter, G2 (L6 / L7): source-structural witness of the sites that cannot run on the JVM.
 *
 * Why structural: the pipeline status counts and the "Peak ... @ ... Hz" frequency are computed inside DspChainManager.publishEqDiagnostics
 * (private, needs a live native processor and the diagnostics publisher) and SessionCreationDispatcher's assembly body; the curve's draw-loop band
 * filter and EqDialogs' level-reduction peak are inside Composables. None is reachable as a pure function (established tier: DspChainManagerEqSnapshotStructureTest).
 * This does NOT prove behaviour; the behaviour of the predicate they call is proven in KeptFilterEngineTest / KeptFilterHereticalTest.
 *
 * TA1: each site routes activity through altersSignal() and the peak through ignoresGain, and no longer uses the gain-only filter.
 * TA2: the status sites (DspChainManager, SessionCreationDispatcher) count activeBands via altersSignal() (so an HP-only config is ACTIVE and counted)
 *      and take peakBand from !it.type.ignoresGain bands only, each bound to its own line by checkStatusSite's anchored patterns.
 * TA3: lock L6 / L7 (section 7d "G2 lock as built").
 */
class KeptFilterStatusStructureTest {

    private fun load(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("$rel not found")
    }

    private val base = "app/src/main/java/com/voxmachinaaudio/player/"
    private val gainOnly = Regex("""it\.enabled\s*&&\s*it\.gainDb\s*!=\s*0f""")

    private fun checkStatusSite(name: String, src: String) {
        assertFalse("$name still filters active bands by gain alone", gainOnly.containsMatchIn(src))
        assertTrue("$name: activeBands must use altersSignal()", Regex("""activeBands\s*=\s*[\w.]+\.bands\.filter\s*\{\s*it\.altersSignal\(\)\s*\}""").containsMatchIn(src))
        assertTrue("$name: peakBand must come from gain-bearing bands", Regex("""peakBand\s*=\s*activeBands\.filter\s*\{\s*!it\.type\.ignoresGain\s*\}""").containsMatchIn(src))
    }

    @Test
    fun `DspChainManager status counts and peak frequency use the predicate`() =
        checkStatusSite("DspChainManager", load(base + "engine/dsp/DspChainManager.kt"))

    @Test
    fun `SessionCreationDispatcher status counts and peak frequency use the predicate`() =
        checkStatusSite("SessionCreationDispatcher", load(base + "engine/session/SessionCreationDispatcher.kt"))

    @Test
    fun `curve draw loop filters parametric bands by the predicate`() {
        val src = load(base + "ui/screens/eq/FrequencyResponseCurve.kt")
        assertFalse(gainOnly.containsMatchIn(src))
        assertFalse("curve still skips bands by gain alone", Regex("""!band\.enabled\s*\|\|\s*band\.gainDb\s*==\s*0f""").containsMatchIn(src))
        // Two distinct sites, each bound by its own anchor: the draw-loop precompute and the computeYBounds skip.
        val drawSite = src.lines().filter { Regex("""bands\.filter\s*\{\s*it\.altersSignal\(\)\s*\}""").containsMatchIn(it) }
        assertTrue("curve draw-loop filter must be bands.filter { it.altersSignal() } (found ${drawSite.size})", drawSite.isNotEmpty())
        val yBoundsSite = src.lines().filter { Regex("""if\s*\(\s*!band\.altersSignal\(\)\s*\)\s*continue""").containsMatchIn(it) }
        assertTrue("curve computeYBounds must skip bands by if (!band.altersSignal()) continue (found ${yBoundsSite.size})", yBoundsSite.isNotEmpty())
    }

    @Test
    fun `EqDialogs level reduction peak skips cut bands`() {
        val src = load(base + "ui/screens/eq/EqDialogs.kt")
        val line = src.lines().firstOrNull { it.contains("val peakGainDb") }
        assertTrue("EqDialogs: no 'val peakGainDb' line found", line != null)
        assertTrue("EqDialogs peak line must skip ignoresGain bands: $line", line!!.contains("!it.type.ignoresGain"))
    }
}
