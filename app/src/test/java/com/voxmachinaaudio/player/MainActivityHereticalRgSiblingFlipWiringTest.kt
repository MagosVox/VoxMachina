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

package com.voxmachinaaudio.player

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for the Heretical RG toggle's sibling-flip
 * write — Rite of the Unbidden Level, Remediation Wave 1 [P1-2] cure
 * (CLAVE VERDICTS (4)). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §8, §13 G4 carried.
 *
 * **The trap this closes.** `onReplayGainEnabledChanged`'s ONLY live production
 * consumer is the Heretical-placement RG toggle (`SettingsScreen`'s DVC legacy
 * fallback branch is dead in production — `onRgSinkChanged` is always
 * non-null from this call site). Prior to this cure, the callback wrote ONLY
 * `viewModel.setReplayGainEnabled(enabled)` — never touching
 * `SettingsViewModel.normalizationSource`. Once the display composition cure
 * ([com.voxmachinaaudio.player.ui.screens.SettingsScreenRgToggleDisplayCompositionTest])
 * landed (the Heretical RG toggle's `enabled` now reads
 * `replayGainEnabled && normalizationSource == REPLAYGAIN`), tapping this
 * toggle ON while LOUDNESS was the active source would have become a VISIBLE
 * no-op trap: `replayGainEnabled` flips to `true`, but the toggle would still
 * display OFF because `normalizationSource` never followed. The cure routes
 * the callback through [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideReplayGainToggle]
 * — the SAME decision core the DVC/HVC sink-based toggles already use — so
 * turning the Heretical RG toggle ON unconditionally claims
 * `normalizationSource = REPLAYGAIN` (the listener's explicit gesture wins,
 * per that object's own class KDoc law), while turning it OFF only clears the
 * source to NONE if RG was actually the one holding it (never clobbering an
 * independently-active LOUDNESS state a listener never touched via this
 * control).
 *
 * **Why a source-text test, not an instrumented/Robolectric Activity test** —
 * `MainActivity` is a very large `Activity` with no isolated unit-test seam
 * for this one composable-parameter lambda; the decision CORE itself
 * ([NormalizationSiblingFlip.decideReplayGainToggle]) is already exhaustively
 * covered by [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlipTest].
 * What remains untested by that suite is that THIS call site actually reuses
 * it (rather than a raw/bypassing write) — the same "wiring pinned
 * structurally, decision logic pinned functionally" split
 * [SettingsScreenPenitentNormalizationExclusionTest] and
 * [com.voxmachinaaudio.player.service.PlaybackServiceRgLambdaWiringTest]
 * already establish as house convention for exactly this constraint class.
 */
class MainActivityHereticalRgSiblingFlipWiringTest {

    private val normalizedSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue(
            "MainActivity.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `onReplayGainEnabledChanged routes through NormalizationSiblingFlip decideReplayGainToggle`() {
        assertTrue(
            "onReplayGainEnabledChanged must call NormalizationSiblingFlip.decideReplayGainToggle " +
                "— a raw viewModel.setReplayGainEnabled-only write reintroduces the " +
                "Heretical-arm sink-DISABLED-equivalent trap (toggle ON while LOUDNESS " +
                "remains the active source, with no way to reclaim REPLAYGAIN via this control)",
            normalizedSource.contains(
                "com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideReplayGainToggle(",
            ),
        )
    }

    @Test
    fun `the decideReplayGainToggle result's normalizationSource is actually written via setNormalizationSource`() {
        assertTrue(
            "the Decision's normalizationSource field must be applied via " +
                "settingsVm.setNormalizationSource — computing the decision without " +
                "writing it is the same as not calling it at all",
            normalizedSource.contains("decision.normalizationSource?.let { settingsVm.setNormalizationSource(it) }"),
        )
    }

    @Test
    fun `the legacy setReplayGainEnabled write is preserved alongside the sibling-flip — the flag itself still updates`() {
        assertTrue(
            "viewModel.setReplayGainEnabled(enabled) must still be called — the sibling-flip " +
                "cure is ADDITIVE, never a replacement for the raw flag write the " +
                "heretical computeRg seam's cachedRgEnabled mirror depends on",
            normalizedSource.contains("onReplayGainEnabledChanged = { enabled -> viewModel.setReplayGainEnabled(enabled)"),
        )
    }
}
