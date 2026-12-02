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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for the Penitent normalization-exclusion
 * mechanism — Rite of the Unbidden Level, Gate 4. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §7 ("Penitent → EXCLUDED,
 * de-instantiated — as its ReplayGain controls already are"), §8 (Heretical
 * Hard Seal ruling: "seeding is arm-agnostic, exactly as RG today. Document,
 * don't build.").
 *
 * **Why a source-text test, not a Compose test.** [SettingsScreen] has no
 * screenshot/Compose-rule harness in the framework-free unit tier this campaign's
 * gates run against (the project's screenshot tests live in a separate
 * `screenshotTestDebug` source set this rite is expressly forbidden from
 * touching). This mirrors the established structural-assertion pattern
 * ([com.voxmachinaaudio.player.data.MediaAnnalistExtractTagsOnlyTest]'s
 * own "Structural source-text assertions" axis) — pinning the SHAPE of the
 * gating logic in `SettingsScreen.kt`'s own source so a future edit that
 * silently reintroduces RG/LN controls under Penitent turns this test red.
 *
 * ## What this proves
 *
 * The mechanism the campaign's §7/§8 rulings rely on is NOT new gating this
 * gate builds — it is the EXISTING structure:
 *  - The DVC section (home of the DVC-side `RgSink` toggle) is gated
 *    `if (!currentPolicy.isHeretical())` — hidden for BOTH Heretical AND
 *    Penitent (since [com.voxmachinaaudio.player.common.isHeretical]
 *    covers both wayward-family values).
 *  - The HVC section (home of the HVC-side `RgSink` toggle) carries the
 *    identical `!currentPolicy.isHeretical()` gate.
 *  - A THIRD, separate `ReplayGainSection` exists, gated strictly
 *    `if (currentPolicy == FidelityPolicy.HERETICAL)` (not `isHeretical()`)
 *    — this is what actually admits RG on Heretical while Penitent gets
 *    neither this section nor the DVC/HVC ones. This is the "existing sink
 *    gates" / "arm-agnostic seeding" mechanism campaign §8's Heretical Hard
 *    Seal ruling refers to, and the same shape [NormalizationSource] inherits
 *    when G5 wires an LN toggle: whichever surface hosts it will need the
 *    identical `== FidelityPolicy.HERETICAL` (not `isHeretical()`) gate to
 *    admit Heretical while excluding Penitent, mirroring RG exactly.
 *
 * This gate did not modify [SettingsScreen]'s gating logic at all (no G4
 * call site changes the UI) — this test exists to lock the PRE-EXISTING
 * shape as load-bearing precedent for G5, and to catch an incidental
 * regression to any of these three gates during unrelated future edits.
 *
 * **Scope disclosure (Veritas [P2] fixup): Penitent exclusion is a
 * UI-SURFACE gate only — there is no engine-level enforcement, for either
 * ReplayGain or Loudness Normalization.** [com.voxmachinaaudio.player.engine.gain.GainController]
 * and [com.voxmachinaaudio.player.engine.gain.NormalizationSource] carry
 * no `FidelityPolicy` awareness whatsoever — RG's own historical shape never
 * built one either (Penitent simply never surfaces a control to flip
 * `RgSink`/`NormalizationSource` away from their inert defaults, so the
 * engine-side selector is never driven to anything but its steady no-op
 * state under Penitent in practice). This test does NOT claim, and no G4
 * call site adds, an engine-level Penitent guard on
 * [com.voxmachinaaudio.player.engine.gain.NormalizationSource] — if a
 * future caller ever drove [com.voxmachinaaudio.player.engine.gain.GainController.setNormalizationSource]
 * or `setRgSink` directly (bypassing the Settings UI, e.g. from a test or a
 * future diagnostic surface) while a Penitent session were active, nothing
 * in the engine itself would refuse that write — exactly as today's shipped
 * RG behavior already works, and exactly as unclaimed by this test suite.
 * The UI-surface gate is a deliberate, campaign-ratified inheritance
 * (§7/§8), not an oversight this file is documenting around.
 *
 * **Twin Naves Gate 6, Phase 1 repoint (F6 decomposition):** the DVC/HVC
 * render-gates moved verbatim into `ui/screens/settings/SettingsOutputSection.kt`
 * ([DvcSection]/[HvcSection] and the `SettingsOutputSection` composable's own
 * `if (hvcPresent && !currentPolicy.isHeretical())` call site); the strict
 * `HERETICAL` gate, the "No ReplayGain subsection" comment, and the PENITENT
 * block all moved verbatim into `ui/screens/settings/SettingsPlaybackSection.kt`
 * (PolicyOption rows + route pickers live in PLAYBACK, not OUTPUT). Each scan
 * is repointed to its pattern's new home — no assertion's guarded pattern was
 * loosened, weakened, or removed.
 */
class SettingsScreenPenitentNormalizationExclusionTest {

    private val outputSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/settings/SettingsOutputSection.kt")
        assertTrue(
            "SettingsOutputSection.kt not found at expected relative path " +
                "(test working directory is module root) — DvcSection/HvcSection " +
                "moved here under Twin Naves Gate 6, Phase 1 (F6 decomposition)",
            file.exists(),
        )
        file.readText()
    }

    private val playbackSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/settings/SettingsPlaybackSection.kt")
        assertTrue(
            "SettingsPlaybackSection.kt not found at expected relative path " +
                "(test working directory is module root) — the HERETICAL/PENITENT " +
                "policy blocks moved here under Twin Naves Gate 6, Phase 1 (F6 decomposition)",
            file.exists(),
        )
        file.readText()
    }

    @Test
    fun `DVC section is gated on isHeretical — hidden for both Heretical and Penitent`() {
        assertTrue(
            "DvcSection's CollapsibleSection call must remain gated on !currentPolicy.isHeretical()",
            outputSource.contains("if (!currentPolicy.isHeretical()) CollapsibleSection("),
        )
    }

    @Test
    fun `HVC section is gated on isHeretical — hidden for both Heretical and Penitent`() {
        assertTrue(
            "HvcSection's render call must remain gated on hvcPresent && !currentPolicy.isHeretical()",
            outputSource.contains("if (hvcPresent && !currentPolicy.isHeretical()) {"),
        )
    }

    @Test
    fun `a dedicated ReplayGainSection is gated strictly on HERETICAL — not the two-way isHeretical predicate`() {
        // The load-bearing distinction: this gate must NOT use isHeretical()
        // (which would also admit Penitent) — it uses strict equality against
        // FidelityPolicy.HERETICAL alone.
        assertTrue(
            "The Heretical-only ReplayGainSection must be gated by strict equality " +
                "to FidelityPolicy.HERETICAL, admitting Heretical but excluding Penitent",
            playbackSource.contains("if (currentPolicy == FidelityPolicy.HERETICAL) {"),
        )
    }

    @Test
    fun `the Penitent policy block does not itself construct a ReplayGainSection`() {
        // Extract the PENITENT `if` block body (from its `if` to the next
        // top-level `PolicyOption(` / comment marking a new policy block) and
        // assert ReplayGainSection never appears inside it.
        val penitentBlockStart = playbackSource.indexOf("if (currentPolicy == FidelityPolicy.PENITENT) {")
        assertTrue("PENITENT block marker must exist in source", penitentBlockStart >= 0)

        // The PENITENT block is immediately followed (per the file's current
        // structure) by the HereticalThresholdLuxRule / transition-copy block
        // before any subsequent PolicyOption — bound the search window to a
        // generous but finite slice rather than parsing full brace-nesting
        // (a plain-text slice is adequate for a substring-absence assertion).
        val windowEnd = (penitentBlockStart + 2000).coerceAtMost(playbackSource.length)
        val penitentWindow = playbackSource.substring(penitentBlockStart, windowEnd)

        assertFalse(
            "ReplayGainSection must not be constructed inside the PENITENT block",
            penitentWindow.contains("ReplayGainSection("),
        )
    }
}
