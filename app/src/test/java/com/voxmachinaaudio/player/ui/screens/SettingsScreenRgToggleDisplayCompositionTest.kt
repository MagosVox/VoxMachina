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
 * Structural (source-text) pin for the RG-toggle display-composition cure —
 * Rite of the Unbidden Level, Remediation Wave 1 [P1-2] (CLAVE VERDICTS (4)).
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §8, §13 G4 carried.
 *
 * **The defect this closes.** Both covenant-path RG toggle read sites
 * (`dvcRgEnabled` in `DvcSection`, `hvcRgEnabled` in `HvcSection`) displayed
 * their toggle as ON purely from `rgSink`'s own value — never consulting
 * `normalizationSource`. Under LOUDNESS, a listener could see the RG toggle
 * still showing ON (stale from before the flip) while Settings/Charta and
 * the actual applied gain both claim LOUDNESS is active — the `[P1-2]
 * display-incoherence` the clave named, making
 * [com.voxmachinaaudio.player.ui.viewmodel.SettingsViewModel.normalizationSource]'s
 * own documented contract ("`rgSink != DISABLED && normalizationSource ==
 * REPLAYGAIN`, not `rgSink != DISABLED` alone") FALSE in the actual read
 * site. The same trap existed a third time on the Heretical-placement RG
 * toggle (reads the raw `replayGainEnabled` flag with no selector
 * composition at all).
 *
 * **Why a source-text test, not a Compose test** — mirrors
 * [SettingsScreenPenitentNormalizationExclusionTest]'s own documented
 * rationale exactly: no screenshot/Compose-rule harness exists in this
 * framework-free unit tier, and `screenshotTestDebug` is expressly
 * off-limits to this remediation wave.
 *
 * All three assertions collapse whitespace (including newlines) to single
 * spaces before comparison — robust to reformatting/line-wrap churn while
 * still requiring both conjuncts (`rgSink`/`replayGainEnabled` AND
 * `normalizationSource == REPLAYGAIN`) to appear together, in the same
 * boolean expression, for the SAME variable.
 *
 * **Twin Naves Gate 6, Phase 1 repoint (F6 decomposition):** `hvcRgEnabled`
 * ([HvcSection]) and `dvcRgEnabled` ([DvcSection]) moved verbatim into
 * `ui/screens/settings/SettingsOutputSection.kt`; the Heretical-placement
 * `ReplayGainSection` call moved verbatim into
 * `ui/screens/settings/SettingsPlaybackSection.kt` (the Heretical route
 * picker's RG subsection lives in the FIDELITY PATHS section, not OUTPUT). Each
 * scan is repointed to its pattern's new home — no assertion's guarded
 * pattern was loosened, weakened, or removed.
 */
class SettingsScreenRgToggleDisplayCompositionTest {

    private val normalizedOutputSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/settings/SettingsOutputSection.kt")
        assertTrue(
            "SettingsOutputSection.kt not found at expected relative path " +
                "(test working directory is module root) — HvcSection/DvcSection " +
                "moved here under Twin Naves Gate 6, Phase 1 (F6 decomposition)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    private val normalizedPlaybackSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/settings/SettingsPlaybackSection.kt")
        assertTrue(
            "SettingsPlaybackSection.kt not found at expected relative path " +
                "(test working directory is module root) — the Heretical-placement " +
                "ReplayGainSection call moved here under Twin Naves Gate 6, Phase 1 " +
                "(F6 decomposition)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `HVC RG toggle composes rgSink HARDWARE AND normalizationSource REPLAYGAIN — not rgSink alone`() {
        val expected = "val hvcRgEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE && " +
            "normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN"
        assertTrue(
            "HvcSection's hvcRgEnabled must compose BOTH rgSink==HARDWARE AND " +
                "normalizationSource==REPLAYGAIN — a regression back to rgSink alone " +
                "reintroduces the display-incoherence trap",
            normalizedOutputSource.contains(expected),
        )
    }

    @Test
    fun `DVC RG toggle composes rgSink DIGITAL AND normalizationSource REPLAYGAIN — not rgSink alone`() {
        val expected = "val dvcRgEnabled = rgSink == com.voxmachinaaudio.player.engine.gain.RgSink.DIGITAL && " +
            "normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN"
        assertTrue(
            "DvcSection's dvcRgEnabled must compose BOTH rgSink==DIGITAL AND " +
                "normalizationSource==REPLAYGAIN — a regression back to rgSink alone " +
                "reintroduces the display-incoherence trap",
            normalizedOutputSource.contains(expected),
        )
    }

    @Test
    fun `the Heretical RG toggle composes replayGainEnabled AND normalizationSource REPLAYGAIN`() {
        val expected = "enabled = replayGainEnabled && " +
            "normalizationSource == com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN,"
        assertTrue(
            "The Heretical-placement ReplayGainSection's enabled param must compose " +
                "replayGainEnabled AND normalizationSource==REPLAYGAIN — a regression " +
                "back to replayGainEnabled alone reintroduces the same display-incoherence " +
                "trap on the heretical arm",
            normalizedPlaybackSource.contains(expected),
        )
    }
}
