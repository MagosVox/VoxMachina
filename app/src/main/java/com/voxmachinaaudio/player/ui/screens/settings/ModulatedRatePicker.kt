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

package com.voxmachinaaudio.player.ui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor
import com.voxmachinaaudio.player.engine.regime.modulatedDacAdmissibleRates
import com.voxmachinaaudio.player.engine.regime.modulatedPickerEffectiveRate
import com.voxmachinaaudio.player.engine.regime.modulatedRateConfession
import com.voxmachinaaudio.player.ui.components.DsdRateDropdown
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/**
 * What the creed's picker needs from the Engine, as ONE published value:
 * the listener's STORED target rate (null = unset), the Engine-held step-down CAP (null = none) and the
 * witnessed DAC DSD profile (null = no DAC witnessed). The first two are the published
 * `PlaybackDiagnostics.modulatedStoredRate` / `modulatedRateCap`; the profile is the published
 * `device?.dacCapabilities?.dsdProfile`. The picker derives everything it shows from these three through
 * the Engine's own derivation, never from a copy.
 */
internal data class ModulatedRateInputs(
    val stored: DsdRate? = null,
    val cap: DsdRate? = null,
    val dsdProfile: DsdCapabilityScanner.DacDsdProfile? = null,
) {
    companion object {
        /** No Engine bound / no DAC witnessed: the creed's row greys, the dropdown is empty. */
        val Absent = ModulatedRateInputs()
    }
}

/**
 * Everything the creed's block displays, derived by pure functions from [ModulatedRateInputs]:
 * the entries (the DAC's native modulator targets - what it cannot take is HIDDEN),
 * (the EFFECTIVE rate of the one derivation, source-less), the confession line and the row's refusal.
 */
internal data class ModulatedPickerModel(
    val refusal: FidelityPolicyRefusal?,
    val entries: List<DsdRate>,
    val effective: DsdRate?,
    val confession: String?,
    /** The row's secondary text under grey (plain), or null when the row is enabled. */
    val greyedReason: String?,
)

internal fun modulatedPickerModel(inputs: ModulatedRateInputs): ModulatedPickerModel {
    val refusal = fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, inputs.dsdProfile)
    return ModulatedPickerModel(
        refusal = refusal,
        entries = modulatedDacAdmissibleRates(inputs.dsdProfile),
        effective = modulatedPickerEffectiveRate(inputs.stored, inputs.cap, inputs.dsdProfile),
        confession = ModulatedDsdCopy.confessionLine(
            modulatedRateConfession(inputs.stored, inputs.cap, inputs.dsdProfile),
        ),
        greyedReason = when {
            refusal == null -> null
            inputs.dsdProfile == null -> ModulatedDsdCopy.GREYED_NO_DAC
            // Refused for want of READ rates, not for want of native DSD: the copy says what is true.
            refusal == FidelityPolicyRefusal.DAC_RATES_UNREAD -> ModulatedDsdCopy.GREYED_RATES_UNREAD
            inputs.dsdProfile.advertisesOnlyUnsendableNativeDsd -> ModulatedDsdCopy.GREYED_NO_NATIVE_DSD_UNSENDABLE
            inputs.dsdProfile.nativeDsdRates.isEmpty() -> ModulatedDsdCopy.GREYED_NO_NATIVE_DSD
            else -> ModulatedDsdCopy.GREYED_NO_MODULATOR_RATE
        },
    )
}

/**
 * The creed's block in The Sacred Paths list: a
 * `registry.M1.1` body divider that separates the creed from the sacred three, then the creed's
 * [PolicyOption] row (greyed with its plain reason unless a witnessed DAC carries native DSD at a rate the modulator produces), then - only
 * while the creed is the current policy - the rate sub-block (the HERETICAL sub-block precedent: a
 * `Column` indented under the radio glyph). The next-track caption and the `registry.M1.2` threshold
 * follow the block in [SettingsPlaybackSection]; this block places neither.
 *
 * The selection click is the creed's ONE production write path (`onPolicyChanged` ->
 * `PlaybackService.applyFidelityPolicy`, which consults the Engine's typed admission first). The rate
 * selection is the SELECTION door (`onRateSelected` -> `PlaybackService.selectModulatedTargetDsdRate`).
 */
@Composable
internal fun ModulatedDsdPolicyBlock(
    currentPolicy: FidelityPolicy,
    policyChangeEnabled: Boolean,
    onPolicyChanged: (FidelityPolicy) -> Unit,
    inputs: ModulatedRateInputs,
    onRateSelected: ((DsdRate) -> Unit)?,
) {
    val voxDims = LocalVoxDimensions.current
    val model = modulatedPickerModel(inputs)

    // registry.M1.1: Spacer(spacerSm) above and below the body divider.
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    LuxBodyDivider()
    Spacer(modifier = Modifier.height(voxDims.spacerSm))

    PolicyOption(
        name = ModulatedDsdCopy.NAME,
        // The description stays visible; a greyed row states WHY in a plain line of its own, drawn at normal
        // secondary contrast (not under the row's disabled alpha) - a readout beside a control.
        description = ModulatedDsdCopy.DESCRIPTION,
        selected = currentPolicy == FidelityPolicy.MODULATED_DSD,
        onClick = { onPolicyChanged(FidelityPolicy.MODULATED_DSD) },
        enabled = policyChangeEnabled && model.refusal == null,
        disabledReason = model.greyedReason,
    )

    if (currentPolicy == FidelityPolicy.MODULATED_DSD) {
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Column(modifier = Modifier.padding(start = PolicyOptionTextIndent)) {
            ModulatedRateSubBlock(model = model, onRateSelected = onRateSelected)
        }
        // Breathing room before the next-track caption that closes the four USB-engine policies.
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
    }
}

/** The target-rate dropdown and its confession line (all PLAIN: readouts beside a control). */
@Composable
internal fun ModulatedRateSubBlock(
    model: ModulatedPickerModel,
    onRateSelected: ((DsdRate) -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The label may take at most the width the dropdown leaves and wraps rather than pushing the
        // dropdown out of the pane (L1: a declared overflow strategy at the narrowest class); fill = false
        // keeps the dropdown adjacent to the label wherever the label fits on one line.
        Text(
            ModulatedDsdCopy.RATE_LABEL,
            style = MaterialTheme.typography.bodyMedium,
            color = SoftWhite,
            modifier = Modifier.weight(1f, fill = false),
        )
        DsdRateDropdown(
            items = model.entries,
            selected = model.effective,
            enabled = onRateSelected != null && model.entries.isNotEmpty(),
            onItemSelected = { rate -> onRateSelected?.invoke(rate) },
        )
    }
    model.confession?.let { line ->
        Text(
            line,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite,
        )
    }
}
