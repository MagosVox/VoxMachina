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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for `SettingsViewModel.setRgSink`'s persistence
 * wiring — Rite of the Steadfast Sink.
 *
 * **Why a source-text test, not a behavioral one** — same rationale the sibling
 * seams use ([com.voxmachinaaudio.player.MainActivityHereticalLnSiblingFlipWiringTest],
 * `QuietSurfaceViewModelWiringTest`): `SettingsViewModel`'s persistence store is
 * constructed inside `bindService` from a live `Context` with no injection seam,
 * so every existing `SettingsViewModelTest`/`GainControllerSettingsFacadeTest`
 * exercises `setRgSink` through a hand-rolled facade double that bypasses the
 * real method body. The store round-trip itself is proven behaviorally in
 * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStoreTest];
 * what remains untestable behaviorally — and is pinned here — is that the real
 * `setRgSink` override actually issues the persist, and that both composed
 * toggle entry points route their sink write through that single chokepoint.
 *
 * **The defect this closes.** Before the rite, `setRgSink` wrote only the
 * in-memory engine field; the sink was forgotten on every process restart. The
 * persist call added here is the write half of the cure — INV-2. A gate-close
 * audit (Logis/Scrutator) graded the ABSENCE of this exact test P0/P1.
 */
class SettingsViewModelRgSinkPersistWiringTest {

    private val normalizedSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/SettingsViewModel.kt")
        assertTrue(
            "SettingsViewModel.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `setRgSink persists the sink through the loudness-acquisition preference store`() {
        val marker = "override fun setRgSink(sink: RgSink) {"
        val start = normalizedSource.indexOf(marker)
        assertTrue("setRgSink override not found", start >= 0)
        // Bound the method body at its closing brace so the assert
        // is scoped to setRgSink, not any later method.
        var depth = 0
        var end = normalizedSource.indexOf('{', start)
        while (end < normalizedSource.length) {
            when (normalizedSource[end]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) break }
            }
            end++
        }
        assertTrue("could not bound the setRgSink body", end > start && end < normalizedSource.length)
        val body = normalizedSource.substring(start, end)
        assertTrue(
            "setRgSink MUST persist via loudnessAcquisitionPreferenceStore?.setRgSink(sink) — " +
                "without it the sink is forgotten on every process restart (the rite's whole defect)",
            body.contains("loudnessAcquisitionPreferenceStore?.setRgSink(sink)"),
        )
    }

    @Test
    fun `both composed toggle entry points route their sink write through the single setRgSink chokepoint`() {
        // INV-2: setReplayGainToggle and setLoudnessNormalizationToggle each apply
        // decision.rgSink via setRgSink, so the one persist call above covers every
        // production sink flip. If either stopped routing through setRgSink, its
        // flips would silently stop persisting.
        assertTrue(
            "setReplayGainToggle must apply decision.rgSink via setRgSink",
            normalizedSource.contains("decision.rgSink?.let { setRgSink(it) }"),
        )
        // Both toggles use the identical `decision.rgSink?.let { setRgSink(it) }`
        // form; assert it appears at least twice (once per composed toggle).
        val occurrences = normalizedSource.split("decision.rgSink?.let { setRgSink(it) }").size - 1
        assertTrue(
            "both setReplayGainToggle AND setLoudnessNormalizationToggle must route through setRgSink " +
                "(expected >= 2 routing sites, found $occurrences)",
            occurrences >= 2,
        )
    }
}
