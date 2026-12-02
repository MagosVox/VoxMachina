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
 * Structural (source-text) pin for the acquisition-toggle consent gate —
 * Rite of the Unbidden Level, Remediation Wave 1 [P1] cure (CLAVE VERDICTS,
 * "Library Management acquisition toggle bypasses consent — INV-19").
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.7, §9.1, §13 G5.
 *
 * **Relocated 2026-08-06 (UI/UX reorganization).** The acquisition toggle and
 * its consent gate moved out of [LibraryManagementScreen] into the dedicated
 * [LoudnessManagementScreen]; this test moved with the code it pins. The
 * MainActivity wiring it also pins now lives in `LoudnessManagementRoute`
 * (formerly `LibraryManagementRoute`), but the pinned literals are unchanged.
 *
 * **The defect this closes.** [MainActivity]'s acquisition-toggle wiring
 * routed `enabled` straight to `viewModel.setAcquisitionEnabled(enabled)`
 * with NO consent check — INV-19's own law ("acquisition is opt-in") was
 * enforced on the Settings LN surface (via
 * [SettingsScreen]'s `LoudnessNormalizationSection` consent dialog) but
 * bypassable entirely from the second screen that can flip the identical
 * underlying `acquisitionEnabled` DataStore preference. The cure:
 * [LoudnessManagementScreen] gates its acquisition toggle's FIRST-ever enable
 * behind the SAME consent dialog shape `LoudnessNormalizationSection` already
 * uses, reusing the SAME `consentAcknowledged`/`acceptLoudnessConsent` state —
 * one consent flag, two enable surfaces.
 *
 * **Why a source-text test, not a Compose test** — mirrors
 * [SettingsScreenPenitentNormalizationExclusionTest]'s own documented
 * rationale exactly: no screenshot/Compose-rule harness exists in this
 * framework-free unit tier, and `screenshotTestDebug` is expressly
 * off-limits to this remediation wave.
 */
class LoudnessManagementScreenAcquisitionConsentGateTest {

    private val normalizedScreenSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/ui/screens/LoudnessManagementScreen.kt")
        assertTrue(
            "LoudnessManagementScreen.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    private val normalizedMainActivitySource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue(
            "MainActivity.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the acquisition toggle onCheckedChange gates the first-ever enable on consentAcknowledged`() {
        assertTrue(
            "AcquisitionEnableToggle's onCheckedChange must check " +
                "'newValue and not consentAcknowledged' before showing the dialog " +
                "— a regression to a raw pass-through reintroduces the INV-19 bypass",
            normalizedScreenSource.contains("if (newValue && !consentAcknowledged) { showAcquisitionConsentDialog = true }"),
        )
    }

    @Test
    fun `the consent dialog Accept action calls onConsentAccept before enabling acquisition`() {
        assertTrue(
            "the dialog's confirm action must call onConsentAccept() (persists consent) " +
                "before onAcquisitionEnabledChanged(true) — mirrors " +
                "LoudnessNormalizationSection's onConsentAccept-then-onToggle ordering",
            normalizedScreenSource.contains(
                "showAcquisitionConsentDialog = false onConsentAccept() onAcquisitionEnabledChanged(true)",
            ),
        )
    }

    @Test
    fun `disabling acquisition never shows the consent dialog — only the enable direction is gated`() {
        // The gate is `newValue && !consentAcknowledged` — newValue=false
        // (disabling) short-circuits the && before consentAcknowledged is
        // even consulted, so disabling always falls through to the direct
        // onAcquisitionEnabledChanged(false) call. This test pins that the
        // gate condition itself (not a separate disabling-specific branch)
        // is what a future edit must preserve.
        assertTrue(
            "the gate must be a single && condition on newValue, not a separate " +
                "unconditional dialog show — disabling (newValue=false) must never trigger it",
            normalizedScreenSource.contains("if (newValue && !consentAcknowledged)"),
        )
    }

    @Test
    fun `MainActivity wires consentAcknowledged and onConsentAccept from the SAME state the Settings LN path uses`() {
        assertTrue(
            "LoudnessManagementScreen's consentAcknowledged must read viewModel.lnConsentAcknowledged " +
                "— the SAME flag SettingsScreen's LN consent dialog already reads, never a second " +
                "derivation of consent state",
            normalizedMainActivitySource.contains("consentAcknowledged = viewModel.lnConsentAcknowledged.collectAsStateWithLifecycle().value,"),
        )
        assertTrue(
            "LoudnessManagementScreen's onConsentAccept must call viewModel.acceptLoudnessConsent() " +
                "— the SAME accept action the Settings LN path already calls",
            normalizedMainActivitySource.contains("onConsentAccept = { viewModel.acceptLoudnessConsent() },"),
        )
    }
}
