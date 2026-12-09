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

import com.voxmachinaaudio.player.audio.HvcWitnessSource
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot

/**
 * Immutable description of the USB audio device as observed by the scanner.
 *
 * Scanner truth only — no inferred or assumed values without labeling.
 * Fallback values are explicitly labeled via [clockRangeQuerySucceeded].
 *
 * Sub-charter Law Dev1, Dev2, Dev3.
 */
data class DeviceDiagnostics(
    /** USB vendor ID from UsbDevice.vendorId. */
    val vendorId: Int,

    /** USB product ID from UsbDevice.productId. */
    val productId: Int,

    /** Device display name from UsbDevice. */
    val deviceName: String,

    /**
     * Audio spec version from AC header descriptor.
     * 0x0100 = UAC1, 0x0200 = UAC2.
     */
    val audioSpecVersion: Int,

    /** Number of alternate settings discovered. */
    val altSettingCount: Int,

    /** Chosen alternate setting number. */
    val chosenAltSetting: Int,

    /** The opened alt's declared bit resolution from its descriptor; null when not supplied. Never the effective depth. */
    val chosenBitResolution: Int? = null,

    /** Chosen profile endpoint address. */
    val endpointAddress: Int,

    /** Chosen profile feedback endpoint address. 0 if none. */
    val feedbackEndpointAddress: Int,

    /** Feedback endpoint wMaxPacketSize from descriptor (0 = not available). */
    val feedbackMaxPacketSize: Int = 0,

    /** IN endpoint address of the capture stream the chosen profile's answering source names; 0 when it carries none. */
    val captureEndpointAddress: Int = 0,

    /** Sync type of chosen endpoint. */
    val syncType: SyncType,

    /**
     * Whether GET_RANGE control transfer succeeded.
     * False means [discoveredSampleRates] is a fallback assumption —
     * not device-reported truth. Law Dev2 requires this distinction
     * to be visible to all consumers.
     */
    val clockRangeQuerySucceeded: Boolean,

    /** Whether SET_CUR control transfer succeeded. */
    val setCurSucceeded: Boolean,

    /**
     * Sample rates as discovered.
     * Source declared by [clockRangeQuerySucceeded].
     * True: device-reported. False: fallback assumed.
     */
    val discoveredSampleRates: Set<Int>,

    /**
     * Scanner log lines from this scan.
     * Returned with the scan result — not stored globally.
     * Closes Wound 4. Sub-charter Law Dev1.
     */
    val scanLog: List<String>,

    /**
     * Quirk profile applied for this device.
     * DEFAULT profile if device not in registry.
     * Never null — a safe default always exists.
     */
    val quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,

    /**
     * Whether the quirk profile came from the registry
     * or is the conservative default.
     * False means the engine is operating on conservative assumptions.
     */
    val quirksFromRegistry: Boolean = false,

    /** Regime selection outcome. Static tier — settled at session open. Law T1. */
    val regimeSelection: RegimeSelectionSnapshot? = null,

    /** Inferred USB speed class. See [UsbSpeedClass]. Not authoritative. */
    val usbSpeedClass: UsbSpeedClass? = null,
    /** True if speed class is inferred, not authoritative bus speed. */
    val usbSpeedClassInferred: Boolean = true,

    /**
     * DAC capability bundle (DSD transport profile + descriptor profiles).
     * Populated at USB-attach + permission grant; null until scanning
     * completes. Used by power-user UI like the DSD
     * transport overrides — dropdowns read [DacCapabilities.dsdProfile]
     * for DoP-capable rates and [DacCapabilities.descriptorProfiles] for
     * the speculative PCM admission probe.
     */
    val dacCapabilities: DacCapabilities? = null,

    /**
     * Number of alts where a bSynchAddress override was successfully applied.
     * UAC1 only — zero on UAC2 devices and devices without bSynchAddress declared.
     * Nonzero indicates spec-explicit feedback binding was used in preference
     * to the attribute-heuristic fallback.
     */
    val synchOverrideApplied: Int = 0,

    /**
     * Number of alts where bSynchAddress was declared but the target feedback
     * endpoint was not found in enumerated IN ISO endpoints.
     * Nonzero on a UAC1 async device is a canary for malformed descriptors.
     */
    val synchOverrideRejected: Int = 0,

    /**
     * Clock topology path resolved at scan time for the chosen alt.
     * NOT_UAC2 for UAC1 devices.
     */
    val clockResolutionPath: com.voxmachinaaudio.player.audio.ClockResolutionPath =
        com.voxmachinaaudio.player.audio.ClockResolutionPath.NOT_UAC2,

    /**
     * Hardware Volume Control capability classification for this device.
     *
     * Null when no device is attached or the scan did not reach HVC classification.
     * Consumers display only when non-null; null renders as "—" in the DEVICE FEATURES
     * DiagSection and as the null token in the exporter.
     *
     * Consumer: DEVICE FEATURES DiagSection (AdvancedDiagnosticsScreen, diag.E1).
     * Additive field — all existing [DeviceDiagnostics] construction sites compile unchanged.
     */
    val hvcCapability: HvcCapability? = null,

    /**
     * Validated dB range of the HVC Feature Unit Volume Control.
     *
     * Null when [hvcCapability] is null, non-usable, or the witness-incomplete fallback arm
     * found no stored range for this identity. **Steady state:**
     * non-null for a usable-witnessed DAC in the common case — live on a
     * completed witness, remembered on the fallback arm (see [hvcWitnessSource]). Renders
     * "—" in the UI when null — never fabricated.
     *
     * Consumer: DEVICE FEATURES DiagSection (AdvancedDiagnosticsScreen, diag.E1).
     * Additive field — all existing [DeviceDiagnostics] construction sites compile unchanged.
     */
    val hvcVolumeRange: HvcVolumeRange? = null,

    /**
     * Witness-source disclosure for [hvcCapability] / [hvcVolumeRange].
     * [HvcWitnessSource.LIVE] when this attach's HVC interrogation
     * completed; [HvcWitnessSource.MEMORY_FALLBACK] when it did not and the values shown are
     * remembered from a prior attach. Consumer: DEVICE FEATURES DiagSection discloses the
     * fallback state — remembered values are never presented as this attach's own
     * (NEVER-hide-truth doctrine).
     *
     * Additive field — all existing [DeviceDiagnostics] construction sites compile unchanged.
     */
    val hvcWitnessSource: HvcWitnessSource = HvcWitnessSource.LIVE,

    /**
     * Feature Unit witnesses from the independent FU-enumeration walk.
     *
     * One entry per FU descriptor on the active configuration's first AC interface,
     * in descriptor order. Empty when no device is attached, no FU descriptors exist,
     * or the scan failed before the enumeration pass ran.
     *
     * Consumer: DEVICE FEATURES DiagSection (AdvancedDiagnosticsScreen, diag.E1).
     * Additive field — all existing [DeviceDiagnostics] construction sites compile unchanged.
     */
    val featureUnitWitnesses: List<FeatureUnitWitness> = emptyList(),

    /**
     * Alternate-setting numbers carried by more than one OUT audio-streaming interface among the
     * scanned profiles, ascending; empty when every alt number is unique to one interface. Two
     * interfaces sharing an alt number is the shape in which an alt-number-only lookup can name
     * the wrong interface. Static tier (`diag.T1`): set at scan and at each session start, cleared only on DAC
     * detach, so this row, [boundInterfaceNumber], [boundAlternateSetting], [boundEndpointAddress],
     * [boundEndpointSamplingFreqControl] and [boundTerminalType] outlive the session and are in a
     * dossier exported after teardown. Dossier only.
     */
    val duplicateAltNumbers: List<Int> = emptyList(),

    /** Interface number of the profile the connection scan selected, replaced by the opened profile at each session start; null when no device is attached or the scan yielded no profile. Static tier (see [duplicateAltNumbers]). */
    val boundInterfaceNumber: Int? = null,

    /** Alternate setting of the profile the connection scan selected, replaced by the opened profile at each session start; null when no device is attached or the scan yielded no profile. */
    val boundAlternateSetting: Int? = null,

    /** Data endpoint address of the profile the connection scan selected, replaced by the opened profile at each session start; null when no device is attached or the scan yielded no profile. */
    val boundEndpointAddress: Int? = null,

    /** Sampling Frequency Control (`bmAttributes` D0) of the profile the connection scan selected, replaced by the opened profile at each session start; null when no device is attached or the scan yielded no profile. */
    val boundEndpointSamplingFreqControl: Boolean? = null,

    /**
     * Output Terminal `wTerminalType` of the profile the connection scan selected, replaced by the
     * opened profile at each session start
     * ([com.voxmachinaaudio.player.audio.DescriptorProfile.terminalType]); null when no device
     * is attached or the scan yielded no profile, and when the bound alt's terminal type cannot be stated.
     */
    val boundTerminalType: Int? = null,
)

/**
 * The alternate-setting numbers shared by more than one interface among [profiles], ascending
 * (the value of [DeviceDiagnostics.duplicateAltNumbers]). Pure; extracted so the census is
 * testable without a connection manager.
 */
internal fun duplicateAltNumbersOf(profiles: List<com.voxmachinaaudio.player.audio.DescriptorProfile>): List<Int> =
    profiles
        .groupBy { it.alternateSetting }
        .filterValues { sameAlt -> sameAlt.map { it.interfaceNumber }.distinct().size > 1 }
        .keys
        .sorted()
