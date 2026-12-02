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

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Rite of the Basshead's Coda G3, the diagnostics export's Tempered line.
 *
 * TA1 (what tested): [DiagnosticsTextExporter.temperedDisplaySummary] on a Tempered display with `upperGain = 0.48` contains `upperLiftDb=20*log10(1.48)`; with the term withheld (`upperGain = 0.0`)
 *   it contains `upperLiftDb=0.0` (the zero is named, never silent); an Identity display carries no upperLiftDb; null stays null. The figure is the lift in dB, `20*log10(1 + g)` of the resolution's `upperGain` (0.0 where withheld), never the gain itself.
 * TA2 (user-observable): a report a listener sends states how strongly the upper band was raised on the heard track, or that no raise was applied, so a support reading never has to infer it from the loudness figures.
 * TA3 (semantics): diag.X1 "Silence Is Data"; the campaign's L7 (the surfaces state the term; displayed = applied).
 */
class DiagnosticsTemperedUpperExportTest {

    private val exporter = DiagnosticsTextExporter(
        ExportEnvironment(versionName = "9.9.9", versionCode = 999, buildType = "test", androidRelease = "TestOS", androidSdkInt = 99, brand = "Forge", model = "TestModel"),
        Clock.fixed(Instant.parse("2026-04-30T12:00:00Z"), ZoneOffset.UTC),
    )

    private fun tempered(g: Double) = TemperedResolution.Tempered(
        liftDb = 3.5, shelfGain = 0.5, boundLinear = 1.0, headroomLinear = 1.0, netLevelDb = -0.5, reachesTarget = true, tiers = setOf(TemperedTier.LIFT), upperGain = g,
    )

    @Test
    fun `the Tempered summary carries the upper lift, and names the zero when the term is withheld`() {
        val on = exporter.temperedDisplaySummary(TemperedDisplay(tempered(0.48), 7, songId = 42L))!!
        assertTrue(on, on.contains("upperLiftDb=${20.0 * kotlin.math.log10(1.48)}") && on.contains("liftDb=3.5") && on.contains("notch=7 song=42"))
        val off = exporter.temperedDisplaySummary(TemperedDisplay(tempered(0.0), 7, songId = 42L))!!
        assertTrue(off, off.contains("upperLiftDb=0.0"))
        val identity = exporter.temperedDisplaySummary(TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), 5))!!
        assertFalse(identity, identity.contains("upperLiftDb"))
        assertTrue(exporter.temperedDisplaySummary(null) == null)
    }
}
