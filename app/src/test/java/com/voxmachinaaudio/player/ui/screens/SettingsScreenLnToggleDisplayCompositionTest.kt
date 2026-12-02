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

package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for the Loudness Normalization toggle's
 * sink-aware display composition — Rite of the Legible Gain, Gate A
 * (`memory/proposed/campaign_rite_of_the_legible_gain.md` §A3.6, §5).
 * Mirrors [SettingsScreenRgToggleDisplayCompositionTest]'s own documented
 * house pattern exactly, for the LN toggle's `hvcLnEnabled`/`dvcLnEnabled`
 * predicates.
 *
 * **The defect this closes.** Before Gate A, both covenant-path LN toggle
 * read sites displayed their toggle as ON purely from
 * `normalizationSource == LOUDNESS` — never consulting `rgSink`. A listener
 * with LOUDNESS active on DIGITAL would see the HVC-section LN toggle ALSO
 * light up ON, even though LOUDNESS was not riding HARDWARE at all — the
 * same `[P1-2] display-incoherence` class the RG-toggle cure (Unbidden
 * Level) already closed for RG's own toggles, now closed for LN's.
 *
 * **Why a source-text test, not a Compose test** — mirrors
 * [SettingsScreenRgToggleDisplayCompositionTest]'s own documented rationale:
 * no screenshot/Compose-rule harness exists in this framework-free unit
 * tier, and `screenshotTestDebug` is expressly off-limits to this campaign.
 *
 * Both assertions collapse whitespace (including newlines) to single spaces
 * before comparison — robust to reformatting/line-wrap churn while still
 * requiring both conjuncts (`rgSink` AND `normalizationSource == LOUDNESS`)
 * to appear together, in the same boolean expression, for the SAME variable.
 *
 * **Twin Naves Gate 6, Phase 1 repoint (F6 decomposition):** [HvcSection] and
 * [DvcSection] — and therefore every pattern this file pins — moved verbatim
 * from the `SettingsScreen.kt` monolith into
 * `ui/screens/settings/SettingsOutputSection.kt`. The scan target is repointed
 * to that file; no assertion's guarded pattern was loosened, weakened, or
 * removed — each still requires the identical BOTH-conjuncts boolean
 * expression, byte-for-byte.
 */
class SettingsScreenLnToggleDisplayCompositionTest {

    private val normalizedSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/settings/SettingsOutputSection.kt")
        assertTrue(
            "SettingsOutputSection.kt not found at expected relative path " +
                "(test working directory is module root) — HvcSection/DvcSection " +
                "moved here under Twin Naves Gate 6, Phase 1 (F6 decomposition)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `HVC LN toggle composes rgSink HARDWARE AND normalizationSource LOUDNESS — not normalizationSource alone`() {
        val expected = "val hvcLnEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE && " +
            "normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS"
        assertTrue(
            "HvcSection's hvcLnEnabled must compose BOTH rgSink==HARDWARE AND " +
                "normalizationSource==LOUDNESS — a regression back to normalizationSource " +
                "alone reintroduces the display-incoherence trap (lighting on the wrong sink)",
            normalizedSource.contains(expected),
        )
    }

    @Test
    fun `DVC LN toggle composes rgSink DIGITAL AND normalizationSource LOUDNESS — not normalizationSource alone`() {
        val expected = "val dvcLnEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL && " +
            "normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.LOUDNESS"
        assertTrue(
            "DvcSection's dvcLnEnabled must compose BOTH rgSink==DIGITAL AND " +
                "normalizationSource==LOUDNESS — a regression back to normalizationSource " +
                "alone reintroduces the display-incoherence trap (lighting on the wrong sink)",
            normalizedSource.contains(expected),
        )
    }

    @Test
    fun `HVC section wires the LN toggle's checked state to hvcLnEnabled, not the raw normalizationSource predicate`() {
        assertTrue(
            "LoudnessNormalizationSection's enabled param in HvcSection must read hvcLnEnabled",
            normalizedSource.contains("enabled = hvcLnEnabled,"),
        )
    }

    @Test
    fun `DVC section wires the LN toggle's checked state to dvcLnEnabled, not the raw normalizationSource predicate`() {
        assertTrue(
            "LoudnessNormalizationSection's enabled param in DvcSection must read dvcLnEnabled",
            normalizedSource.contains("enabled = dvcLnEnabled,"),
        )
    }
}
