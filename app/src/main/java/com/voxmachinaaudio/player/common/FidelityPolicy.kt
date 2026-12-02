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

package com.voxmachinaaudio.player.common

/**
 * Fidelity policy governing transport regime selection — and the output-route toggle.
 *
 * The four USB-engine values (`WIDE`, `SOURCE_MATCHING`, `BIT_PERFECT`, `MODULATED_DSD`) select
 * the **standard route** (the USB bit-perfect engine + their respective fidelity treatment). The
 * wayward pair (`HERETICAL`, `PENITENT`) selects the **android route**
 * (`HereticalPipeline` — AudioTrack/speaker/BT/shared-USB). `PlaybackService.applyFidelityPolicy`
 * forks on the wayward pair; the engine never receives
 * `HERETICAL` or `PENITENT` (enforced by `PlaybackEngine.setFidelityPolicy`'s boundary guard).
 *
 * Controls how the engine ranks admitted candidates and which transforms are permitted between
 * source and wire format for the four USB values. Policy declares intent; admission filters;
 * ranking selects; regime emerges.
 *
 * Charter Laws:
 * - I.2 (Policy precedes runtime): policy settled before streaming begins.
 * - B1 (Admission explicit): outcome is admitted / requires transformation / rejected.
 * - B3 (Policy output carries truth): selection result carries enough truth to act.
 * - VI.1 (No silent fallback): zero candidates → explicit rejection, never degradation.
 *
 * WIDE: One output format (the listener's chosen rate and bit depth, or Auto = the scan baseline
 *   rate at the highest witnessed depth), held for every track. Every source is conformed to it, DSD
 *   included: a DSD track is converted to PCM at the pair and never carried native or as DoP; the DSD
 *   transport overrides do not act under Wide (see [honoursDsdTransportOverride]). The channel shape is part of
 *   the format: stereo (mono sources are fanned out; 3.0 and 5.1 are mixed down with a fixed gain that never clips,
 *   other layouts refused typed), or mono on a DAC with no stereo alternate (every source folded). A DSD track on a
 *   DAC with no PCM output is refused typed. Allows resampling, bit depth conversion, channel mapping,
 *   headroom attenuation, and zero-padding.
 *
 * SOURCE_MATCHING (the default, when no policy is stored or the stored value is unreadable): Per-track proximity to
 *   source format; the only policy that honours the DSD transport overrides.
 *   Penalizes but permits transforms. Directional preference:
 *   upward (lossless zero-pad) over downward (lossy truncation).
 *
 * BIT_PERFECT: Strict-fidelity policy: no DSP, no resampling, no dither, no arithmetic
 *   alteration of audible bits. Sample values reach the DAC byte-identical to the source.
 *
 *   Admits five structural transport classes per WL-FC1 / WL-FC1b / WL-FC2:
 *    - **CLASS 1** Tight-pack: DAC subslotSize == sourceBitDepth/8, bitResolution == sourceBitDepth.
 *    - **CLASS 2** 24-in-32 — Case A (WL-FC1): sourceBitDepth==24, subslotSize==4,
 *      descriptor bitResolution==24, payloadFormat==S24_IN_32. MSB-justified per UAC2 §2.3.1.7.1.
 *    - **CLASS 3** 24-in-32 CWR — Case B (WL-FC1b): sourceBitDepth==24, subslotSize==4,
 *      descriptor bitResolution==32 (container-width-reporting DAC). StreamSpec.bitResolution=24.
 *      TransportRegime.descriptorBitDepth retains 32 for diag honesty.
 *    - **CLASS 4** 16-in-24 — Case C (WL-FC2): sourceBitDepth==16, subslotSize==3,
 *      descriptor bitResolution==24. Wire: [0x00, lo, hi]. StreamSpec.bitResolution=16.
 *      TransportRegime.descriptorBitDepth retains 24. UAC2 §2.3.1.7.1.
 *    - **CLASS 5** 16-in-4-byte-subslot — Case D (WL-FC2): sourceBitDepth==16, subslotSize==4,
 *      descriptor bitResolution∈{24,32} (agnostic). Wire: [0x00, 0x00, lo, hi]. StreamSpec.bitResolution=16.
 *      TransportRegime.descriptorBitDepth retains declared value. UAC2 §2.3.1.7.1.
 *
 *   All five cases satisfy the two-property test: (1) sample-value preservation — audible bits
 *   reach the DAC byte-identical to source; (2) format-class preservation — PCM source → PCM wire
 *   → PCM DAC, no class crossing. 8-in-N is deferred. Class-crossing transports (e.g. DoP) are
 *   NOT admitted under this policy.
 *
 *   See: RegimeClassifier.kt (predicate + construction-site override + AdmissionCase enum);
 *   MonoToStereoPcmSource for the Mono Dupe BP-permissive precedent.
 *
 *   Lossless determination is two-witness — container MIME and FFmpeg demuxer codec name.
 *   Either witness yielding LOSSLESS suffices; codec-priority resolves disagreement (the
 *   demuxer reads the container header more specifically than the MIME label). UNCOMPRESSED-MIME
 *   containers (WAV, AIFF) with probed-but-unrecognized codec names return UNKNOWN — refusing
 *   rather than trusting the container label when the demuxer cannot confirm the codec.
 *   No audio sample is decoded to identify
 *   the codec. **Four residual classes** remain inadmissible-truth or admissible-falsehood
 *   under this scheme: (1) MQA-FLAC (in-stream watermark), (2) transcoded-from-MP3 FLAC
 *   (provenance), (3) WavPack hybrid mode (in-stream `WV_HYBRID_FLAG`), (4) LOSSLESS-MIME
 *   with unknown codec (symmetric trust on the LOSSLESS side — a corrupt FLAC
 *   with garbled codec metadata is admitted via MIME fallback). Governing laws: `charter.B1`
 *   (admission explicit), `charter.B2` (reasons named), `charter.B3` (policy carries truth).
 *
 * MODULATED_DSD: The listener's creed of modulation. The Engine
 *   modulates PCM to native DSD in the float domain and delivers it to the DAC's native DSD
 *   alternate setting; it never alters the bits it does not itself modulate, and it makes no
 *   claim about how the result sounds. Its posture is stricter than `BIT_PERFECT` in one
 *   respect and like it in two: software volume is refused (`BIT_PERFECT` permits it - its sole
 *   heresy; see [refusesSoftwareVolume]), while the processor chain (EQ / convolver /
 *   crossfeed / auditory-comp) is refused and a duckable transient focus loss ignored, as under
 *   `BIT_PERFECT` without DVC (see [refusesProcessorChain]); a non-duckable transient loss (a call, an
 *   alarm) and a permanent loss pause. A DSD file under the creed is
 *   carried native or refused typed — never DoP, never decimated. The creed is selectable only
 *   where the attached DAC carries a witnessed native DSD alternate at a rate the modulator
 *   produces (the service refuses it otherwise). The enum NAME is persisted verbatim by `PlaybackStateStore` and is FROZEN.
 *
 *   UI availability: LIT in Settings.
 *   The Sacred Paths picker's creed row is the ONE production write path of this value (its selection
 *   reaches `PlaybackService.applyFidelityPolicy`, which consults the Engine's typed admission first);
 *   a stored creed is restored only by name, through the same writer, once a DAC with a witnessed
 *   native DSD alternate is attached (`CreedWitnessTrigger`). The engine receives this value as one
 *   of the four admitted by `PlaybackEngine.setFidelityPolicy`.
 *
 * HERETICAL: Output-route toggle. Selects the android route (`HereticalPipeline`) instead
 *   of the standard USB engine route. The four USB values (`WIDE`, `SOURCE_MATCHING`,
 *   `BIT_PERFECT`, `MODULATED_DSD`) select the standard engine route and govern its fidelity
 *   treatment;
 *   `HERETICAL` forks at the service (`PlaybackService.applyFidelityPolicy`)
 *   *before* the engine is invoked. The engine therefore never receives `HERETICAL` —
 *   enforced by `PlaybackEngine.setFidelityPolicy`'s positive-allowlist
 *   `require(policy in setOf(WIDE, SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD))` guard.
 *   The engine's `fidelityPolicy: StateFlow<FidelityPolicy>` is effectively 4-valued.
 *
 * PENITENT: Second wayward-family posture. Petitions AAudio for EXCLUSIVE MMAP NOIRQ
 *   access on eligible outputs and confesses the verdict honestly — granted or denied.
 *   On eligible outputs (speaker / wired, never BT / shared-USB), attempts to establish
 *   an exclusive path past the AudioFlinger mixer; falls back to AudioTrack (Resigned-
 *   equivalent) when the petition is denied, disclosing the reason via the badge.
 *
 *   Like `HERETICAL`, `PENITENT` forks at the service before the engine is invoked —
 *   both wayward-family policies fork at `PlaybackService.applyFidelityPolicy`,
 *   never reaching the USB engine. The
 *   `PlaybackEngine.setFidelityPolicy` positive-allowlist guard above is the permanent
 *   backstop for both wayward values.
 *
 *   NOT a bit-perfect claim by construction (three independent reasons,
 *   each independently sufficient; `PENITENT · GRANTED` names transport posture only).
 *
 * NOTE: `common/` is intentionally small and frozen-ish; each addition requires an explicit, recorded review decision.
 */
enum class FidelityPolicy {
    WIDE,
    SOURCE_MATCHING,
    BIT_PERFECT,
    MODULATED_DSD,
    HERETICAL,
    PENITENT,
}

/**
 * The creed's listener-facing NAME ([FidelityPolicy.MODULATED_DSD]) - the ONE place the words are spelled.
 * Every picker line, lockout line, error phrase
 * (`ErrorCode.MODULATED_POLICY_PHRASE`), status-strip / Now Playing badge (`.uppercase()`), Signal Path
 * label and Sanctum label composes from it, so a renaming is ONE edit; a source pin
 * (`ModulatedDsdCopyTest`) fails any second literal spelling. The name is FROZEN;
 * "DSD Modulated" is its badge text.
 */
const val MODULATED_DSD_DISPLAY_NAME: String = "DSD Modulated"

/**
 * Returns `true` for both wayward-family policies — `HERETICAL` and `PENITENT`.
 *
 * Both policies fork at `PlaybackService.applyFidelityPolicy` before the USB engine is
 * invoked. Use this predicate at all fork-discriminator
 * sites in `PlaybackService` instead of direct equality comparisons, so that future wayward-
 * family additions do not silently miss the fork. The predicate is the load-bearing surface
 * tested by [FidelityPolicyHereticalPredicateTest].
 *
 * Returns `false` for the four USB-engine values: `WIDE`, `SOURCE_MATCHING`, `BIT_PERFECT`,
 * `MODULATED_DSD`.
 */
fun FidelityPolicy.isHeretical(): Boolean = this == FidelityPolicy.HERETICAL || this == FidelityPolicy.PENITENT

/**
 * Returns `true` when the policy's posture refuses the SOFTWARE VOLUME (digital volume control) -
 * today `MODULATED_DSD` alone.
 *
 * This is the creed's own posture: `BIT_PERFECT` permits software volume (it is that policy's
 * sole heresy) and so does not answer `true` here. Under a refusing posture the EFFECTIVE
 * software volume is off while the policy is current; the STORED preference is never written
 * and is restored on leaving (the `DsdTransportOverride`-under-`BIT_PERFECT` collapse is the
 * precedent: stored preserved, effective derived).
 *
 * Sibling of [isHeretical] and [refusesProcessorChain]. Readers whose meaning is proof, badge or
 * integer bypass keep deciding by name.
 */
fun FidelityPolicy.refusesSoftwareVolume(): Boolean = this == FidelityPolicy.MODULATED_DSD

/**
 * Returns `true` when the policy's posture refuses the PROCESSOR CHAIN - EQ, convolver,
 * crossfeed and auditory-comp: `BIT_PERFECT` and `MODULATED_DSD`.
 *
 * The chain refusal that `BIT_PERFECT` and the creed share. Under a refusing posture the
 * EFFECTIVE value of each processor is off while the policy is current; the STORED
 * configuration is never written and is restored on leaving. The structural float-domain
 * transforms of the creed (sibling-family resample, modulator headroom, stereo downmix) are not
 * processors and are not governed by this predicate.
 *
 * Sibling of [isHeretical] and [refusesSoftwareVolume].
 */
fun FidelityPolicy.refusesProcessorChain(): Boolean =
    this == FidelityPolicy.BIT_PERFECT || this == FidelityPolicy.MODULATED_DSD

/**
 * Returns `true` when the policy HONOURS the DSD transport override (the listener's per-DAC steer of how a
 * DSD source reaches the DAC) - `SOURCE_MATCHING` alone: its creed is that the listener steers the transport.
 *
 * Under every other posture the override is inert: `BIT_PERFECT` and `MODULATED_DSD` route a DSD file by their
 * own single-route rule, and `WIDE` conforms it to the Wide pair. The STORED override is never written and is
 * restored on leaving; the EFFECTIVE value is derived
 * ([com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride]).
 *
 * Sibling of [isHeretical], [refusesSoftwareVolume] and [refusesProcessorChain].
 */
fun FidelityPolicy.honoursDsdTransportOverride(): Boolean = this == FidelityPolicy.SOURCE_MATCHING

/**
 * True for the `MODULATED_DSD` creed, decided BY NAME (identity, not posture). The one predicate the
 * lockout COPY asks ("which policy is holding the chain?") so no copy site spells the literal.
 */
fun FidelityPolicy.isModulatedDsd(): Boolean = this == FidelityPolicy.MODULATED_DSD
