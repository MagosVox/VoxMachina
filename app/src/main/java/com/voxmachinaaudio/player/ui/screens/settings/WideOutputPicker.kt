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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.common.WideOutputTargetState
import com.voxmachinaaudio.player.engine.regime.dacOffersNoPcmOutput
import com.voxmachinaaudio.player.engine.regime.widePcmCapabilityWitnesses
import com.voxmachinaaudio.player.engine.regime.wideConsumedAxes
import com.voxmachinaaudio.player.engine.regime.wideOutputTargetIsAdmissible
import com.voxmachinaaudio.player.ui.screens.annex.AdmittedPairs
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatRateHz
import com.voxmachinaaudio.player.ui.screens.annex.enabledDepths
import com.voxmachinaaudio.player.ui.screens.annex.enabledRates
import com.voxmachinaaudio.player.ui.screens.annex.resolveDepthAfterRateChange
import com.voxmachinaaudio.player.ui.screens.annex.resolveRateAfterDepthChange
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions

/** Loaded intent stays keyed to its DAC, independently of the playing session's format. */
internal data class WideTargetInputs(
    val stored: WideOutputTargetState? = null,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val profiles: List<DescriptorProfile> = emptyList(),
    val quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
    /** Rates the DAC refused a provisional clock switch to on this connection (Wide resolves them Auto). */
    val refusedRatesHz: Set<Int> = emptySet(),
    val selectionMessage: String? = null,
    val selectionInFlight: Boolean = false,
) {
    val ready: Boolean get() = stored != null && vendorId == stored.vendorId && productId == stored.productId
}

/**
 * Admission first, then the shared pair/co-satisfiability machinery. The witnesses are the classifier's own
 * ([widePcmCapabilityWitnesses] keeps only the pairs the Wide wire carries), so the picker never offers a pair
 * the classifier would refuse the whole library for.
 */
internal fun widePickerAdmittedPairs(
    profiles: List<DescriptorProfile>,
    quirks: DeviceQuirkProfile,
    savedRateHz: Int? = null,
): AdmittedPairs {
    val pairs = widePcmCapabilityWitnesses(profiles, quirks, listOfNotNull(savedRateHz))
        .map { it.rateHz to it.profile.bitResolution }.distinct()
    return AdmittedPairs(pairs, pairs.map { it.first }.distinct().sorted(), pairs.map { it.second }.distinct().sorted())
}

/**
 * The PCM pair that plays: the saved choice, with a rate the connection refused read as Auto (as
 * [com.voxmachinaaudio.player.engine.regime.resolveWideOutputPair] does). Null = Auto.
 */
internal fun wideEffectivePcmPair(
    target: WideOutputTarget,
    refusedRatesHz: Set<Int>,
): Pair<Int?, Int?> =
    target.rateHz?.takeUnless { it in refusedRatesHz } to target.depthBits

/**
 * The "saved pair unavailable, tracks skipped" line decides for the pair as resolved: it is shown when
 * some saved axis is consumed ([wideConsumedAxes], the classifier's own statement) and the effective pair
 * (the saved choice, a refused rate read as Auto) is not jointly admissible. It does not decide per track:
 * with an Auto rate the pair is satisfiable in general, yet a track whose own rate the DAC cannot carry on a
 * witnessed alternate at the Wide depth is still refused at that track (E37).
 *
 * The [wideConsumedAxes] `.any` early-out is logically implied by the remaining conjunct (an equivalent
 * mutant): with no axis consumed the effective pair is Auto/Auto, which is always admissible.
 * It is kept deliberately as the binding to the classifier's shared statement, not as a behavioural branch.
 */
internal fun wideSavedPairSkipLineShown(
    target: WideOutputTarget,
    profiles: List<DescriptorProfile>,
    quirkProfile: DeviceQuirkProfile,
    refusedRatesHz: Set<Int>,
): Boolean {
    if (!wideConsumedAxes(target, refusedRatesHz).any) return false
    val (rate, depth) = wideEffectivePcmPair(target, refusedRatesHz)
    return !wideOutputTargetIsAdmissible(WideOutputTarget(rate, depth), profiles, quirkProfile)
}

/**
 * Why the Wide policy row is greyed, or null when it is not: a DAC whose every alternate
 * is DSD-only offers Wide no PCM output to hold ([dacOffersNoPcmOutput], the classifier's own statement). UNREAD
 * (empty) profiles never grey the row. The row only: the engine admission is not widened, and a stored or active Wide
 * meeting such a DAC refuses DSD typed (E38) and is not rewritten.
 */
internal fun widePolicyRowDisabledReason(profiles: List<DescriptorProfile>): String? =
    if (dacOffersNoPcmOutput(profiles)) "This DAC offers no PCM output, which Wide requires." else null

@Composable
internal fun WideOutputSubBlock(
    inputs: WideTargetInputs,
    policyChangeEnabled: Boolean,
    onTargetSelected: ((WideOutputTargetState) -> Unit)?,
    /**
     * Content drawn inside the sub-block after the two pickers and before the reason lines (the crossfade sliders).
     * Empty by default.
     */
    afterPickers: @Composable ColumnScope.() -> Unit = {},
) {
    val dims = LocalVoxDimensions.current
    val target = inputs.stored?.target ?: WideOutputTarget.AUTO
    val pairs = remember(inputs.profiles, inputs.quirkProfile, target.rateHz) {
        widePickerAdmittedPairs(inputs.profiles, inputs.quirkProfile, target.rateHz)
    }
    val enabled = inputs.ready && !inputs.selectionInFlight && policyChangeEnabled && onTargetSelected != null
    val latestInputs by rememberUpdatedState(inputs)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestSelection by rememberUpdatedState(onTargetSelected)
    var clearedAxis by remember(inputs.vendorId, inputs.productId) { mutableStateOf<Pair<WideOutputTarget, String>?>(null) }
    val rateChoices = enabledRates(pairs, target.depthBits).filterTo(mutableSetOf()) { rate ->
        wideOutputTargetIsAdmissible(WideOutputTarget(rate, target.depthBits), inputs.profiles, inputs.quirkProfile)
    }
    val depthChoices = enabledDepths(pairs, target.rateHz).filterTo(mutableSetOf()) { depth ->
        wideOutputTargetIsAdmissible(WideOutputTarget(target.rateHz, depth), inputs.profiles, inputs.quirkProfile)
    }

    fun select(rateAxis: Boolean, value: Int?) {
        val current = latestInputs
        // An open menu belongs to the witnessed DAC and capability set that opened it.
        if (!latestEnabled || current.vendorId != inputs.vendorId || current.productId != inputs.productId ||
            current.profiles !== inputs.profiles) return
        val state = current.stored ?: return
        val old = state.target
        val next = if (rateAxis) {
            WideOutputTarget(value, if (value == null) old.depthBits?.takeIf { it in pairs.advertisedDepths }
                else resolveDepthAfterRateChange(pairs, value, old.depthBits))
        } else {
            WideOutputTarget(if (value == null) old.rateHz?.takeIf { it in pairs.advertisedRates }
                else resolveRateAfterDepthChange(pairs, value, old.rateHz), value)
        }
        val clearedMessage = when {
            rateAxis && old.depthBits != null && next.depthBits == null -> "Bit depth returned to Auto to match the selected rate."
            !rateAxis && old.rateHz != null && next.rateHz == null -> "Sample rate returned to Auto to match the selected bit depth."
            else -> null
        }
        clearedAxis = clearedMessage?.let { next to it }
        latestSelection?.invoke(state.copy(target = next))
    }

    Spacer(Modifier.height(dims.spacerXs))
    Column(Modifier.padding(start = PolicyOptionTextIndent)) {
        // The two pickers side by side: equal-weight columns, each a header over its own picker.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(dims.spacerSm)) {
            WideOutputAxisRow(
                label = "Sample rate", values = pairs.advertisedRates, selected = target.rateHz,
                enabledValues = rateChoices, enabled = enabled,
                menuIdentity = Triple(inputs.vendorId, inputs.productId, System.identityHashCode(inputs.profiles)),
                format = ::annexFormatRateHz, onSelected = { select(true, it) },
                modifier = Modifier.weight(1f),
            )
            WideOutputAxisRow(
                label = "Bit depth", values = pairs.advertisedDepths, selected = target.depthBits,
                enabledValues = depthChoices, enabled = enabled,
                menuIdentity = Triple(inputs.vendorId, inputs.productId, System.identityHashCode(inputs.profiles)),
                format = { "$it-bit" }, onSelected = { select(false, it) },
                modifier = Modifier.weight(1f),
            )
        }
        afterPickers()
        val reason = when {
            inputs.vendorId == null -> "Connect a USB DAC to choose its output format."
            !inputs.ready -> "Waiting for this DAC's saved output choices."
            inputs.selectionInFlight -> "Saving output choices…"
            pairs.pairs.isEmpty() && inputs.profiles.isEmpty() -> "This DAC's output formats have not been read yet."
            pairs.pairs.isEmpty() -> "This DAC has no PCM output format the Engine can confirm."
            !policyChangeEnabled -> "Output choices are locked while the next track is being prepared."
            wideSavedPairSkipLineShown(target, inputs.profiles, inputs.quirkProfile, inputs.refusedRatesHz) ->
                "The rate and bit depth in force are unavailable together on this DAC, so tracks are skipped. Choose a supported pair or Auto."
            else -> null
        }
        reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = DimWhite) }
        Text("A change takes effect at the next track.",
            style = MaterialTheme.typography.bodySmall, color = DimWhite)
        if (enabled && (rateChoices.size < pairs.advertisedRates.size || depthChoices.size < pairs.advertisedDepths.size)) {
            Text("Some choices are unavailable with the selected rate or bit depth. Setting the other choice to Auto may reveal more options.",
                style = MaterialTheme.typography.bodySmall, color = DimWhite)
        }
        target.rateHz?.takeIf { it in inputs.refusedRatesHz }?.let { rate ->
            Text("${annexFormatRateHz(rate)} could not be confirmed on this connection, so the Engine plays at the Auto rate until the DAC is reconnected.",
                style = MaterialTheme.typography.bodySmall, color = DimWhite)
        }
        inputs.selectionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = DimWhite) }
        clearedAxis?.takeIf { it.first == target }?.let { Text(it.second, style = MaterialTheme.typography.bodySmall, color = DimWhite) }
    }
    Spacer(Modifier.height(dims.spacerXs))
}

@Composable
private fun WideOutputAxisRow(
    label: String,
    values: List<Int>,
    selected: Int?,
    enabledValues: Set<Int>,
    enabled: Boolean,
    menuIdentity: Any,
    format: (Int) -> String,
    onSelected: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dims = LocalVoxDimensions.current
    var expanded by remember(menuIdentity) { mutableStateOf(false) }
    LaunchedEffect(enabled, menuIdentity) { if (!enabled) expanded = false }
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = SoftWhite)
        Box {
            Row(
                Modifier.clickable(enabled = enabled) { expanded = true }
                    .minimumInteractiveComponentSize().padding(horizontal = dims.spacerSm, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(selected?.let(format) ?: "Auto", style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) WarmWhiteAccent else DimWhite)
                Icon(Icons.Filled.ArrowDropDown, contentDescription = "Choose $label",
                    tint = if (enabled) WarmWhiteAccent else DimWhite)
            }
            DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("Auto", color = SoftWhite) }, onClick = { expanded = false; onSelected(null) })
                values.forEach { value ->
                    DropdownMenuItem(
                        text = { Text(format(value), color = if (value in enabledValues) SoftWhite else DimWhite) },
                        enabled = enabled && value in enabledValues,
                        onClick = { expanded = false; onSelected(value) },
                    )
                }
            }
        }
    }
}
