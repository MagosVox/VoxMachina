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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.PayloadFormat

/**
 * Immutable, comparable format-level identity of the transport path.
 *
 * Two regimes are equal iff all fields match — this IS the regime
 * identity comparison used by TransitionFeasibility.
 *
 * Does not carry endpoint addresses or packet math — that is
 * StreamSpec / TransportConfig territory. It carries no interface number or endpoint address
 * either: two alternate settings on different
 * interfaces that agree on every regime field compare equal, so a transition between them is a
 * continuation, not a cut — declared residue, not reachable while ranking is deterministic over
 * one candidate set.
 *
 * Charter Laws:
 * - E2 (Transport is not policy): regime is a fact, not a preference.
 * - E3 (Open-time truth logged): alt, bitResolution, subslot, payloadFormat traced to descriptor.
 * - D1 (Fields named for meaning): each field names what it carries, not where it came from.
 * - R1 (Same regime → continuous): TransitionFeasibility compares regime equality.
 * - R2 (TransitionFeasibility): SAME_RENDER_REGIME vs REGIME_BREAK computed from this identity.
 *
 * Session immutability: complete, immutable wire-format description held for
 * an entire session. Never reconfigures mid-stream.
 *
 * Known limitation: does not include syncType.
 * If a device had two alts with identical format but different sync types
 * (e.g., one ASYNC, one ADAPTIVE), the feasibility comparison would not
 * distinguish them. No such device exists in the current fleet. Revisit if
 * encountered. Adding syncType here would change the regime identity contract.
 */
data class TransportRegime(
    val alternateSetting: Int,
    val sampleRateHz: Int,
    val channelCount: Int,
    val bitResolution: Int,
    val subslotSize: Int,
    val payloadFormat: PayloadFormat,
    /** Descriptor-reported bit depth before any correction.
     *
     *  For spec-compliant DACs and tight-pack transports this is always == [bitResolution].
     *  WL-FC1b (container-width-reporting / 24-on-32-bit-DAC handling) is the first correction mechanism that
     *  exercises the divergence: `descriptorBitDepth` retains the descriptor's literal value
     *  (e.g. 32 for a container-width-reporting DAC) while `bitResolution` carries the
     *  effective representation (e.g. 24 for a 24-bit source on that alt). WL-FC2 (Case C, Case D) is the second instantiation of this divergence: `descriptorBitDepth` retains
     *  the descriptor's declared value (24 or 32) while `bitResolution` carries the effective
     *  16-bit source depth. The diagnostic surface may present both values for transparency
     *  per diag.Dev1. */
    val descriptorBitDepth: Int,
    /** Which Faithful Container family admission predicate fired for this regime, or
     *  [AdmissionCase.NATIVE] when the regime was produced outside that family (WIDE /
     *  SOURCE_MATCHING admission-native, DSD-RAW, DoP, etc.).
     *
     *  Non-null on every [TransportRegime] (WL-FC2: explicit [AdmissionCase.NATIVE] sentinel rather than nullable field). This allows
     *  exhaustive `when` matching at all consumer sites without null-handling boilerplate. Consumer sites must be revisited when [AdmissionCase] gains a case.
     *
     *  Populated by [RegimeClassifier] at every construction site. The diagnostic surface
     *  ([DiagAltManifest]) reads this field to render the `[TP]/[BP A-D]/[—]` case tag and
     *  decide whether to show the EFFECTIVE override block. */
    val realizedCase: AdmissionCase,
    /** Where the bytes on this wire come from: a file's own bytes, or the Engine's modulation of PCM.
     *
     *  Provenance in regime identity, like [realizedCase] and [descriptorBitDepth]. A native-DSD file and
     *  a modulated PCM track select the SAME alt at the SAME packed rate with the SAME RAW_DATA format, so
     *  without this field the two compare equal and a modulated track would be drain-swapped into a
     *  native-DSD session whose truth reads BIT_PERFECT and whose Sealed Witness attests it (a breach: modulated bytes attested as a file's). With it, a DSD-file <-> modulated-PCM boundary is a
     *  REGIME_BREAK (`PrewarmController.computeFeasibility` is data-class equality) and takes the existing
     *  cold-start path (a transport cycle) at the coordinator, at the T14 check and in the transition UI
     *  at once. Defaulted [TransportSourceKind.FILE_BYTES] so every existing construction site is
     *  unchanged; only the modulated-PCM regime sets [TransportSourceKind.MODULATED_PCM]. */
    val sourceKind: TransportSourceKind = TransportSourceKind.FILE_BYTES,
)

/**
 * Provenance of a transport regime's bytes (see [TransportRegime.sourceKind]).
 */
enum class TransportSourceKind {
    /** The wire carries a file's own bytes (or a deterministic repack of them): every regime but the modulated one. */
    FILE_BYTES,

    /** The wire carries the Engine's delta-sigma modulation of a PCM source (the MODULATED_DSD policy). */
    MODULATED_PCM,
}
