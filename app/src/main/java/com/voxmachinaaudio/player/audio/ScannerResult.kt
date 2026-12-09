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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange

/**
 * Source of the [ScannerResult.hvcCapability] / [ScannerResult.hvcVolumeRange] verdict for
 * this attach — the witness-source disclosure surface.
 *
 * The Engine classifies HVC on EVERY attach (witness-first); this only distinguishes whether
 * that attempt completed on the wire or fell back to [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore]
 * memory because the interrogation itself did not complete (transport-level failure — never
 * because the wire's answer was merely degenerate; a completed witness of degeneracy is still
 * [LIVE]).
 */
enum class HvcWitnessSource {
    /** This attach's interrogation completed — the verdict is authoritative for this attach. */
    LIVE,

    /**
     * This attach's interrogation did not complete (claim failure / transport failure); the
     * verdict + range are the last-known-good values remembered from a prior attach. Never
     * presented as the product of this attach's interrogation.
     */
    MEMORY_FALLBACK,
}

/**
 * Result of a single [DescriptorScanner.scan] call.
 *
 * Replaces the process-global _scanLog.
 * Log lines are returned with the result — not stored globally.
 * Closes Wound 4. Sub-charter Law Dev1.
 */
data class ScannerResult(
    /** Discovered descriptor profiles. Empty if scan found nothing. */
    val profiles: List<DescriptorProfile>,

    /**
     * Log lines produced during this scan.
     * Scoped to this scan only — no cross-scan contamination.
     * Carried into DeviceDiagnostics.scanLog.
     */
    val logLines: List<String>,

    /** Error message if scan failed catastrophically. Null on success. */
    val error: String? = null,

    /**
     * Quirk profile resolved for this device.
     * DEFAULT if device not in registry.
     * Never null — a safe default always exists.
     */
    val quirkProfile: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,

    /**
     * Whether the resolved profile came from the registry
     * or is the conservative default.
     * False means the engine is operating on conservative assumptions.
     */
    val quirksFromRegistry: Boolean = false,

    /**
     * Audio class specification version from AC HEADER descriptor.
     * Device-level truth, not per-alt truth.
     * 0x0100 = UAC1, 0x0200 = UAC2, 0x0300 = UAC3.
     * Default 0 = not parsed (scan failed before AC HEADER).
     */
    val audioSpecVersion: Int = 0,

    /**
     * Whether GET_RANGE (clock sample rate query) succeeded during scan.
     * True = device returned valid rate data. False = fallback rates used.
     * Per-scan truth — reflects the first alt's query result (all alts
     * share the same clock source on all known devices).
     */
    val clockRangeQuerySucceeded: Boolean = false,

    /**
     * Number of alts where a bSynchAddress override was successfully applied.
     * UAC1 only. Zero on UAC2 devices and devices without bSynchAddress declared.
     *
     * NOTE: mutable (`var`) because [DescriptorScanner] uses a throwaway [ScannerResult]
     * instance as an accumulator during [DescriptorScanner.assemble]. The final published
     * instance is constructed from the accumulated values and never subsequently mutated.
     * Do not rely on mutation after construction.
     */
    var synchOverrideApplied: Int = 0,

    /**
     * Number of alts where bSynchAddress was declared but the target feedback
     * endpoint was not found in the enumerated IN ISO endpoints.
     * Nonzero on a UAC1 async device means the bSynchAddress target was not found in the same alt.
     *
     * NOTE: mutable (`var`) because [DescriptorScanner] uses a throwaway [ScannerResult]
     * instance as an accumulator during [DescriptorScanner.assemble]. The final published
     * instance is constructed from the accumulated values and never subsequently mutated.
     * Do not rely on mutation after construction.
     */
    var synchOverrideRejected: Int = 0,

    /**
     * Hardware Volume Control capability classification for the attached DAC.
     *
     * **Witness-first:** [HvcClassifier] classifies
     * on EVERY attach — never load-first. Null when:
     * - Classification was not performed (e.g. scan called without a UsbDeviceConnection, or
     *   the device attach lifecycle has not yet invoked [HvcClassifier]).
     * - The scan failed before HVC classification could run.
     *
     * When the live interrogation does not complete (transport-level failure —
     * [com.voxmachinaaudio.player.audio.hvc.HvcClassifier.witnessIncomplete]), this field
     * falls back to [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore.loadCapability]
     * memory instead — see [hvcWitnessSource]. Consumers (routing, dialog) treat null
     * the same as [HvcCapability.HVC_ABSENT].
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val hvcCapability: HvcCapability? = null,

    /**
     * Feature Unit entity ID of the HVC FU.
     *
     * Null in the following cases:
     * - Classification yielded a non-usable capability ([HvcCapability.HVC_DEGENERATE] /
     *   [HvcCapability.HVC_ABSENT]) — no valid FU id to carry.
     * - Legacy bare-name cache entries written before the schema extension decode with
     *   `fuId = null` (forward-compat).
     * - Live classify path returned null `resolvedFuId` (no FU found on playback OT reverse path).
     *
     * **Witness-completed arm:** populated from
     * [com.voxmachinaaudio.player.audio.hvc.HvcClassifier.resolvedFuId] after
     * [com.voxmachinaaudio.player.audio.hvc.HvcClassifier.classify] returns a usable verdict.
     * **Witness-incomplete arm (fallback-only duty):** populated from
     * [com.voxmachinaaudio.player.audio.hvc.HvcQuirkEntry.fuId] when the stored entry is
     * usable — see [hvcWitnessSource].
     *
     * Callers treat null as "skip SET_CUR" via the [com.voxmachinaaudio.player.service.PlaybackService]
     * null-guard — the same dispatch outcome as HVC_ABSENT, but for different reasons.
     *
     * Required by the transport for SET_CUR wIndex construction: `(fuId << 8) | acInterfaceNumber`.
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val hvcFuId: Int? = null,

    /**
     * Audio Control interface number for the HVC FU's AC interface.
     *
     * Populated alongside [hvcFuId] whenever [hvcCapability] is usable, on both the
     * witness-completed and witness-incomplete-fallback arms — descriptor parse (which
     * supplies this value) always runs every scan, independent of the HVC witness outcome.
     *
     * Null when [hvcCapability] is null, [HvcCapability.HVC_ABSENT], or
     * [HvcCapability.HVC_DEGENERATE] — no AC interface number is meaningful without a usable FU.
     *
     * Required by the transport for SET_CUR wIndex and claim/release bracket.
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val hvcAcInterfaceNumber: Int? = null,

    /**
     * Validated dB range of the HVC Feature Unit Volume Control: usable minimum, maximum,
     * and step resolution (wRES). Read from UAC1 GET_MIN/GET_MAX/GET_RES or UAC2 GET RANGE
     * during [com.voxmachinaaudio.player.audio.hvc.HvcClassifier.validateVolumeRange] and
     * persisted here so that the SET_CUR dispatch path can clamp the listener-side dB
     * target into the DAC's actual range and snap to the wRES grid before encoding.
     *
     * Null when:
     * - HVC classification was not performed.
     * - Classification yielded a non-usable capability (HVC_DEGENERATE / HVC_ABSENT).
     * - Witness-incomplete arm ran and no [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore]
     *   range entry existed for this identity (first-ever attach that also failed to complete).
     *
     * **Steady state:** for a usable-witnessed DAC
     * this is non-null in steady state — live on a completed witness (persisted via
     * [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore.writeRange] on every completed
     * usable witness), remembered via
     * [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore.loadRange] on the witness-incomplete
     * fallback arm. The doctrinal `(-60f, 0f)` dispatch clamp is defensive-only code for the
     * genuinely-never-witnessed corner, not the fielded steady state.
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val hvcVolumeRange: HvcVolumeRange? = null,

    /**
     * Witness-source disclosure for [hvcCapability] / [hvcVolumeRange] on this attach
     * [HvcWitnessSource.LIVE] when this attach's
     * interrogation completed (including a completed witness of degeneracy);
     * [HvcWitnessSource.MEMORY_FALLBACK] when the interrogation did not complete and the
     * values shown are remembered from a prior attach. Consumers (Adv Diags) disclose the
     * fallback state rather than presenting a remembered value as this attach's own —
     * NEVER-hide-truth doctrine applied to the fallback arm.
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val hvcWitnessSource: HvcWitnessSource = HvcWitnessSource.LIVE,

    /**
     * Raw bcdDevice value from the USB device descriptor (bytes 12-13, little-endian).
     *
     * Carried so that downstream consumers — notably [com.voxmachinaaudio.player.service.PlaybackService]
     * — can identify the attached DAC by the same `(VID, PID, bcdDevice)` triple that
     * [com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore] uses to key per-DAC
     * capability and per-DAC volume entries. [android.hardware.usb.UsbDevice] does not
     * expose bcdDevice on the public SDK, so the descriptor-derived value read inside
     * [com.voxmachinaaudio.player.audio.DescriptorScanner.scan] is propagated here.
     *
     * Defaults to 0 when the raw descriptor was too short to parse (defensive
     * fallback, theoretical only — Android does not enumerate devices with fewer
     * than 14 descriptor bytes).
     */
    val bcdDevice: Int = 0,

    /**
     * Feature Unit witnesses produced by the independent FU-enumeration walk in
     * [com.voxmachinaaudio.player.audio.DescriptorScanner.enumerateFuWitnesses].
     *
     * One [FeatureUnitWitness] per FU descriptor on the active configuration's first
     * AC interface, in descriptor order. Empty when no FU descriptors are found, or when
     * the scan failed before the enumeration pass ran.
     *
     * Consumer: the DEVICE FEATURES DiagSection in AdvancedDiagnosticsScreen and the
     * [com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter]
     * [DEVICE FEATURES] text section (diag.E1).
     *
     * Additive field — all existing [ScannerResult] construction sites compile unchanged.
     */
    val featureUnitWitnesses: List<FeatureUnitWitness> = emptyList(),
)
