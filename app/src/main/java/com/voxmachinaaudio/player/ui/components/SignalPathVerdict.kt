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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture

/**
 * Confidence tier for a [PathProperty] — ordinal, strongest to weakest.
 *
 * - [WITNESSED]  — an API-34 hardware getter corroborated the finding (the one near-direct
 *   post-handoff read available on Android). `getHardwareSampleRate/Format/ChannelCount` vs
 *   realized values constitute framework-conversion witnesses. CONFIRMED in the taxonomy.
 * - [INFERRED]   — derived from framework architecture logic that is structurally certain
 *   (e.g. >192 kHz is structurally excluded from AudioFlinger's mixer). HIGH in the taxonomy.
 * - [PROBABLE]   — consistent with indirect signals but unconfirmed (e.g. small-burst alone,
 *   rate mismatch → resampling probable). MODERATE in the taxonomy.
 * - [UNVERIFIED] — insufficient evidence; pre-API-34 negatives always ceiling here (a negative
 *   cannot be proven without the hardware getter). LOW in the taxonomy.
 *
 * ## Taxonomy law
 * - [WITNESSED] requires an API-34 hardware getter.
 * - Every pre-34 negative ("not detected") is capped at [UNVERIFIED] — the word "absence"
 *   is forbidden (bit-perfect-misread risk).
 * - `getBufferCapacity/SizeInFrames` are **NOT** path witnesses (app-tunable); they are
 *   excluded from the confidence model.
 * - Format and channel hardware getters (`getHardwareFormat`, `getHardwareChannelCount`) are
 *   witnesses on par with `getHardwareSampleRate` — bit-depth truncation and down-mix matter
 *   as much as resampling. The `frameworkConversion` field in [HereticalDiagnosticsSnapshot]
 *   aggregates all three getters' divergence into a single `0/1/2` signal.
 */
enum class Confidence {
    WITNESSED,
    INFERRED,
    PROBABLE,
    UNVERIFIED;

    /**
     * Cap this confidence at [ceiling] — returns the **weaker** of the two (never stronger
     * than [ceiling]).
     *
     * Used by the taxonomy backstop in [deriveSignalPathVerdict]: when no API-34 hardware getter
     * is available, every property is passed through `cappedTo(INFERRED)` so no ladder arm — present
     * or future — can surface [WITNESSED] without a hardware witness.
     *
     * The ordinal is the strength order (0 = strongest); higher ordinal = weaker. The weaker of two
     * is therefore the one with the **higher** ordinal.
     */
    fun cappedTo(ceiling: Confidence): Confidence =
        if (this.ordinal >= ceiling.ordinal) this else ceiling
}

/**
 * A single graded property in the signal path assessment.
 *
 * @param claim      The human-readable value / finding (user-facing).
 * @param confidence The confidence tier — how strongly the evidence supports [claim].
 * @param evidence   Internal evidence list (for the ⓘ dialog and for tests to assert).
 */
data class PathProperty(
    val claim: String,
    val confidence: Confidence,
    val evidence: List<String>,
)

/**
 * Typed result of [deriveSignalPathVerdict] — one graded property per axis,
 * plus the rolled-up verdict headline and its confidence.
 *
 * The verdict headline carries the *finding only* (altered / not altered / unknown) — no rate,
 * no mechanism, no transport name. That is the **headline principle**:
 * > "No other fact rides the headline — no rate qualifier, no mechanism, no transport name."
 */
data class SignalPathVerdict(
    /** Sharing mode axis (EXCLUSIVE / SHARED — the platform's grant). */
    val sharing: PathProperty,
    /**
     * Transport / data-path axis — inferred from burst period.
     *
     * The >192 kHz dominator is hoisted here so Transport and Mixer
     * never contradict on the DSD→352.8k case.
     */
    val transport: PathProperty,
    /**
     * Mixer axis — the least directly observable; inferred from multiple signals.
     *
     * The resampling sub-signal is NOT rendered in the [PathProperty.claim] (the raw rates are
     * stripped from the row claim); it drives the verdict bucket only and is
     * disclosed to the user via the static Mixer ⓘ dialog body.
     */
    val mixer: PathProperty,
    /**
     * Verdict headline — one of: `"No alteration indicated"` / `"Altered by the system"` /
     * `"Path undetermined"`. Derived from the mixer bucket + resampling sub-signal.
     */
    val verdictHeadline: String,
    /** Confidence of the verdict headline — propagated from the mixer [PathProperty]. */
    val verdictConfidence: Confidence,
)


/**
 * AudioFlinger's compile-time maximum sample rate for mixing (AOSP AudioPolicyManager.h).
 *
 * **Behavioral / symbol-unverified**: this is an AOSP compile-time default, not a public
 * Android API guarantee. OEMs may recompile with a different value. The symbol is
 * `MAX_MIXER_SAMPLING_RATE` in `AudioPolicyManager.h`. When the realized rate exceeds
 * this threshold, AudioFlinger selects a DIRECT output endpoint (no mixing, no resampling,
 * no format conversion) because the mixer cannot service that rate — the stream is structurally
 * excluded from the mixer path. This is the one pre-API-34 case where a HIGH-confidence
 * "unmixed" claim is defensible.
 *
 * Citation: AOSP `frameworks/av/services/audiopolicy/managerdefault/AudioPolicyManager.h`
 * (`#define MAX_MIXER_SAMPLING_RATE 192000`); the `samplingRate <= MAX_MIXER_SAMPLING_RATE`
 * mixer-eligibility guard causes a direct-output selection — or an open-failure — above 192 kHz.
 * DIRECT output endpoint: "no mixing, no resampling, no format conversion" per AOSP docs.
 */
private const val MAX_MIXER_SAMPLING_RATE = 192_000

/**
 * Assumed device fast-path burst period (ms) used ONLY when the real device fast-path period is
 * unavailable (`PROPERTY_OUTPUT_FRAMES_PER_BUFFER` / `PROPERTY_OUTPUT_SAMPLE_RATE` not reported).
 *
 * The small/large burst split is **device-relative** : a burst within
 * ~2× the device's own fast-path period is "small/fast". When the device period is unknown we fall
 * back to assuming ~5 ms (→ a 10 ms split via the ×2 ceiling), matching AOSP's fast-mixer 2–5 ms /
 * normal-mixer ≥20 ms regimes.
 */
private const val SMALL_BURST_FALLBACK_MS = 5.0


// Verdict headline constants: locked copy, never reword.
private const val VERDICT_NO_ALTERATION = "No alteration indicated"
private const val VERDICT_ALTERED       = "Altered by the system"
private const val VERDICT_UNDETERMINED  = "Path undetermined"

/**
 * Pure derivation function — produces a [SignalPathVerdict] from the post-handoff indirect
 * signals available to the Engine.
 *
 * ## Design
 * Each property is assessed by an **independent, dominator-first `when`-ladder**:
 * categorical dominators override rather than contribute to a weighted sum. The >192 kHz dominator
 * is hoisted into BOTH the Transport and Mixer ladders so they cannot contradict each other at
 * the 352.8 kHz field case. The Mixer ladder places the API-34
 * `frameworkConversion == 2` (witnessed conversion) dominator FIRST so a hardware-confirmed
 * conversion is never suppressed by the >192 kHz arm.
 *
 * ## Inputs
 * - [posture]             — [HereticalPosture.PenitentGranted] or [HereticalPosture.PenitentNative]
 *                           (the two penitent tiers). Never raw `aaudioSharingMode` — the
 *                           posture-type design is retained for safety (it takes
 *                           `HereticalPosture`). The SHARED==0/inert-0 collision that first
 *                           motivated it is gone post-Truthful-Tier (SHARED=1, inert sentinel=-1).
 * - [framesPerBurst]      — frames per burst of the AAudio stream.
 * - [realizedRateHz]      — realized AAudio sample rate in Hz.
 * - [frameworkConversion] — API-34 framework-conversion signal: 0=unknown/pre-34, 1=matched
 *                           (no format/rate/channel conversion at framework→HAL boundary),
 *                           2=diverged (framework IS converting — a witnessed-negative).
 * - [apiLevel]            — `Build.VERSION.SDK_INT` at the call site.
 * - [deviceFastPathFrames] — device low-latency burst period in frames
 *                            (`AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER`, parsed to Int).
 *                            0 or negative = unknown → falls back to [SMALL_BURST_FALLBACK_MS].
 *                            **Used** to make the small/large burst split device-relative.
 * - [deviceLowLatencyRateHz] — device low-latency output rate in Hz
 *                              (`AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE`, parsed to Int).
 *                              0 or negative = unknown. Used for the device-relative burst split
 *                              and the resampling sub-signal.
 *
 * ## Confidence taxonomy enforcement
 * The taxonomy is enforced two ways:
 * - **Inline guards** at each [Confidence.WITNESSED] arm (all gate on `apiLevel >= 34` AND a
 *   hardware getter signal, `frameworkConversion` 1 or 2).
 * - **A structural backstop** (`taxonomyCapped`): after the ladders run, if no API-34 hardware
 *   getter is available, every property is passed through [Confidence.cappedTo] `(INFERRED)`, so no
 *   present-or-future arm can surface [Confidence.WITNESSED] without a hardware witness. Pre-34
 *   negatives therefore ceiling at [Confidence.UNVERIFIED]; large-burst-alone at [Confidence.PROBABLE].
 */
fun deriveSignalPathVerdict(
    posture: HereticalPosture,
    framesPerBurst: Int,
    realizedRateHz: Int,
    frameworkConversion: Int,
    apiLevel: Int,
    deviceFastPathFrames: Int,
    deviceLowLatencyRateHz: Int,
): SignalPathVerdict {

    val isExclusive = posture is HereticalPosture.PenitentGranted
    val isShared    = posture is HereticalPosture.PenitentNative
    val isHighRate  = realizedRateHz > MAX_MIXER_SAMPLING_RATE
    val isApi34Plus = apiLevel >= 34

    // Burst period in ms — the nearest indirect transport signal.
    val burstPeriodMs: Double = if (framesPerBurst > 0 && realizedRateHz > 0) {
        framesPerBurst.toDouble() * 1000.0 / realizedRateHz.toDouble()
    } else {
        Double.MAX_VALUE // unknown burst → treat as large
    }

    // Device-relative small/large burst split. A burst within ~2× the
    // device's own fast-path period is fast-path; a 20 ms burst against a 2–5 ms device period is
    // clearly large. Falls back to an assumed period (→ ~10 ms split) when the device props are unknown.
    val deviceFastPathMs: Double = if (deviceFastPathFrames > 0 && deviceLowLatencyRateHz > 0) {
        deviceFastPathFrames.toDouble() * 1000.0 / deviceLowLatencyRateHz.toDouble()
    } else {
        SMALL_BURST_FALLBACK_MS
    }
    val smallBurstCeilingMs = deviceFastPathMs * 2.0
    val isSmallBurst = burstPeriodMs <= smallBurstCeilingMs

    // Resampling sub-signal: realized rate differs from device low-latency rate.
    // "NEVER mixer-present, NEVER HIGH from rate alone". Drives the verdict
    // bucket only; NOT rendered in any row claim (raw rates are stripped from the claim).
    val deviceRateKnown = deviceLowLatencyRateHz > 0
    val resamplingProbable = deviceRateKnown && realizedRateHz != deviceLowLatencyRateHz

    val sharingProperty: PathProperty = when {
        isExclusive -> PathProperty(
            claim      = "Exclusive",
            confidence = Confidence.INFERRED,
            evidence   = listOf(
                "Platform granted EXCLUSIVE sharing mode",
                "The legacy audio backend cannot grant EXCLUSIVE (no MMAP FD available)",
                "The grant is meaningful; bypass at transport layer is inferred but not directly witnessed",
            ),
        )
        isShared -> PathProperty(
            claim      = "Shared (mixer in path)",
            confidence = Confidence.INFERRED,
            evidence   = listOf(
                "Platform granted SHARED sharing mode",
                "SHARED stream enters the shared mixer path — mixer is structurally in the chain",
            ),
        )
        else -> PathProperty(
            claim      = "Unknown",
            confidence = Confidence.UNVERIFIED,
            evidence   = listOf("Posture not a recognized penitent tier"),
        )
    }

    // ── Transport property ──────────────────────────────────────────────────────
    // Derived from burst period. The >192 kHz dominator is hoisted here first so that
    // at 352.8k the Transport does not contradict the Mixer ("buffered" vs "framework-direct").
    val transportProperty: PathProperty = when {
        isHighRate -> PathProperty(
            claim      = "Framework-direct (>192 kHz)",
            confidence = Confidence.INFERRED,
            evidence   = listOf(
                "Realized rate $realizedRateHz Hz exceeds MAX_MIXER_SAMPLING_RATE ($MAX_MIXER_SAMPLING_RATE Hz)",
                "AudioFlinger cannot mix or resample above this threshold — DIRECT output endpoint selected",
                "Burst period ${"%,.1f".format(burstPeriodMs)} ms is the DIRECT deep-buffer cadence, not the normal mixer period",
                "AOSP behavioral: symbol MAX_MIXER_SAMPLING_RATE in AudioPolicyManager.h",
            ),
        )
        isSmallBurst -> PathProperty(
            claim      = "Fast path (small burst)",
            confidence = Confidence.PROBABLE,
            evidence   = listOf(
                "Burst period ${"%,.1f".format(burstPeriodMs)} ms ≤ ${"%,.1f".format(smallBurstCeilingMs)} ms (device-relative threshold)",
                "Consistent with fast-mixer period (~2–5 ms) or direct-MMAP path",
                "Cannot distinguish MMAP-NOIRQ from FastMixer from burst alone",
            ),
        )
        framesPerBurst > 0 -> PathProperty(
            claim      = "Buffered (large burst)",
            confidence = Confidence.PROBABLE,
            evidence   = listOf(
                "Burst period ${"%,.1f".format(burstPeriodMs)} ms > ${"%,.1f".format(smallBurstCeilingMs)} ms (device-relative threshold)",
                "Consistent with deep-buffer direct endpoint OR normal mixer at ≤192 kHz",
                "The two are not distinguishable from burst alone at or below $MAX_MIXER_SAMPLING_RATE Hz",
            ),
        )
        else -> PathProperty(
            claim      = "Unknown (burst not reported)",
            confidence = Confidence.UNVERIFIED,
            evidence   = listOf("framesPerBurst = 0 — no burst period available"),
        )
    }

    // Dominator-first ladder. The resampling sub-signal is NOT folded into the claim: it drives the verdict
    // bucket and is disclosed via the static Mixer ⓘ body only.
    val mixerProperty: PathProperty = when {
        // Dominator 1 — API-34 hardware getter: framework conversion confirmed (witnessed-negative).
        // Placed FIRST so a hardware-confirmed conversion wins even above 192 kHz (a HAL/firmware SRC
        // can convert below framework visibility while the framework routes direct).
        isApi34Plus && frameworkConversion == 2 -> PathProperty(
            claim      = "Framework/HAL conversion confirmed",
            confidence = Confidence.WITNESSED,
            evidence   = listOf(
                "API-34 hardware getter: format/rate/channel diverges from realized stream",
                "Framework or HAL IS converting — conversion in path",
                "This is a witnessed-negative: conversion confirmed, not inferred",
            ),
        )

        // Dominator 2 — >192 kHz AND API-34 getter confirms no conversion → strongest "unmixed".
        isHighRate && isApi34Plus && frameworkConversion == 1 -> PathProperty(
            claim      = "Not mixer-resampled (no conversion — HW corroborated)",
            confidence = Confidence.WITNESSED,
            evidence   = listOf(
                "Rate $realizedRateHz Hz structurally excluded from AudioFlinger mixer (>$MAX_MIXER_SAMPLING_RATE Hz)",
                "API-34 hardware getter: no format/rate/channel conversion at framework→HAL boundary (fwConv=1)",
                "Both the architectural exclusion and the hardware getter agree: no mixing, no resampling",
            ),
        )

        // Dominator 3 — >192 kHz, no/unknown getter: structurally excluded from the mixer.
        isHighRate -> PathProperty(
            claim      = "Not mixer-resampled (framework-direct)",
            confidence = Confidence.INFERRED,
            evidence   = listOf(
                "Rate $realizedRateHz Hz structurally excluded from AudioFlinger mixer (>$MAX_MIXER_SAMPLING_RATE Hz)",
                "DIRECT output endpoint: no mixing, no resampling, no format conversion (AOSP)",
                "Pre-API-34 or fwConv unknown: HAL conversion below framework visibility is possible",
                "AOSP behavioral: MAX_MIXER_SAMPLING_RATE in AudioPolicyManager.h",
            ),
        )

        // Dominator 4 — API-34 getter: no conversion at the framework boundary (non-high-rate).
        // Does NOT prove absence of mixing past that point.
        isApi34Plus && frameworkConversion == 1 -> PathProperty(
            claim      = "No conversion at framework boundary (HW)",
            confidence = Confidence.WITNESSED,
            evidence   = listOf(
                "API-34 hardware getter: rate/format/channels match at framework→HAL boundary",
                "No framework conversion at this boundary — the HW report is the witness",
                "Whether the mixer still processes the stream past that point is not visible from here",
            ),
        )

        // SHARED stream with large burst — mixer is structurally in the path.
        // Large-burst-alone at ≤192 kHz → PROBABLE.
        isShared && !isSmallBurst -> PathProperty(
            claim      = "In path (shared stream, buffered)",
            confidence = Confidence.PROBABLE,
            evidence   = buildList {
                add("SHARED stream — mixer is structurally in the signal chain")
                add("Burst period ${"%,.1f".format(burstPeriodMs)} ms > ${"%,.1f".format(smallBurstCeilingMs)} ms")
                if (resamplingProbable) add("Rate mismatch with device low-latency output: resampling probable")
            },
        )

        // EXCLUSIVE + small burst + native rate — best pre-34 "not detected" case.
        isExclusive && isSmallBurst && !resamplingProbable -> PathProperty(
            claim      = "Presence unwitnessed — pre-API-34",
            confidence = Confidence.UNVERIFIED,
            evidence   = listOf(
                "EXCLUSIVE mode + small burst (${"%,.1f".format(burstPeriodMs)} ms) + native rate — evidence does not point toward the mixer",
                "'Presence unwitnessed' is not an absence claim: the Engine cannot prove the mixer absent on pre-API-34",
                "API-34 hardware getter unavailable (apiLevel=$apiLevel or fwConv=0)",
                "Per §10 taxonomy: pre-34 negatives are capped at UNVERIFIED",
            ),
        )

        // EXCLUSIVE + small burst + non-native rate — likely resampled despite exclusive.
        // Claim stays "Presence unwitnessed" (no Hz); resamplingProbable drives the verdict.
        isExclusive && isSmallBurst && resamplingProbable -> PathProperty(
            claim      = "Presence unwitnessed — pre-API-34",
            confidence = Confidence.UNVERIFIED,
            evidence   = listOf(
                "EXCLUSIVE mode + small burst but rate mismatch → resampling probable",
                "Resampling does not prove mixer presence; a direct endpoint can resample independently",
                "Cannot prove mixer presence or absence (pre-API-34); the rate mismatch leaves the verdict undetermined",
            ),
        )

        // Conflicting signals (EXCLUSIVE + large burst at ≤192 kHz, pre-34) — tension preserved.
        isExclusive && !isSmallBurst -> PathProperty(
            claim      = "Indeterminate (exclusive grant, large burst, ≤192 kHz)",
            confidence = Confidence.UNVERIFIED,
            evidence   = buildList {
                add("EXCLUSIVE grant (suggests bypass at transport) but large burst (${"%,.1f".format(burstPeriodMs)} ms)")
                add("At ≤$MAX_MIXER_SAMPLING_RATE Hz a large burst equally fits a DIRECT deep-buffer endpoint OR normal mixer")
                add("The signals conflict — the tension is preserved, not resolved")
                if (resamplingProbable) add("Rate mismatch: resampling probable, further complicating the picture")
            },
        )

        // SHARED + small burst — mixer in path by sharing (some firmware SRC-bypass paths).
        isShared -> PathProperty(
            claim      = "In path (shared stream)",
            confidence = Confidence.INFERRED,
            evidence   = buildList {
                add("SHARED stream — mixer is structurally in the signal chain")
                add("Small burst (${"%,.1f".format(burstPeriodMs)} ms) — may indicate firmware SRC-bypass path")
                if (resamplingProbable) add("Rate mismatch: resampling probable")
            },
        )

        // Fallback — indeterminate.
        else -> PathProperty(
            claim      = "Indeterminate",
            confidence = Confidence.UNVERIFIED,
            evidence   = listOf("Insufficient signals to determine mixer status"),
        )
    }

    // WITNESSED requires an API-34 hardware getter. When none is available, cap every property to
    // no stronger than INFERRED — a structural guarantee so no present-or-future ladder arm can
    // regress the taxonomy by surfacing WITNESSED without a hardware witness.
    val hwWitnessAvailable = isApi34Plus && (frameworkConversion == 1 || frameworkConversion == 2)
    fun PathProperty.taxonomyCapped(): PathProperty =
        if (hwWitnessAvailable) this
        else copy(confidence = confidence.cappedTo(Confidence.INFERRED))

    val sharingFinal   = sharingProperty.taxonomyCapped()
    val transportFinal = transportProperty.taxonomyCapped()
    val mixerFinal     = mixerProperty.taxonomyCapped()

    // ── Verdict headline ────────────────────────────────────────────────────────
    // Rolls up the Mixer property + resampling sub-signal to one of three buckets.
    // The headline carries the verdict ONLY — altered / not altered / unknown.
    val (headline, headlineConfidence) = when {
        // Altered — confirmed conversion, or mixer structurally in the path (SHARED).
        mixerFinal.claim.startsWith("Framework/HAL conversion confirmed") ||
        mixerFinal.claim.startsWith("In path") ->
            VERDICT_ALTERED to mixerFinal.confidence

        // Indeterminate mixer → undetermined.
        mixerFinal.claim.startsWith("Indeterminate") ->
            VERDICT_UNDETERMINED to mixerFinal.confidence

        // Probable resampling with no positive mixer-in-path AND no structural/HW "not resampled"
        // finding — an alteration signal we cannot confirm → undetermined.
        // The >192 kHz / HW "Not mixer-resampled" and "No conversion" findings OVERRIDE the
        // rate-mismatch heuristic, so they stay in the no-alteration bucket below.
        resamplingProbable &&
            !mixerFinal.claim.startsWith("Not mixer-resampled") &&
            !mixerFinal.claim.startsWith("No conversion at framework") ->
            VERDICT_UNDETERMINED to mixerFinal.confidence

        // No alteration — HW says no conversion, structurally not mixed, or unwitnessed-but-clean.
        mixerFinal.claim.startsWith("Not mixer-resampled") ||
        mixerFinal.claim.startsWith("No conversion at framework") ||
        mixerFinal.claim.startsWith("Presence unwitnessed") ->
            VERDICT_NO_ALTERATION to mixerFinal.confidence

        else -> VERDICT_UNDETERMINED to mixerFinal.confidence
    }

    return SignalPathVerdict(
        sharing           = sharingFinal,
        transport         = transportFinal,
        mixer             = mixerFinal,
        verdictHeadline   = headline,
        verdictConfidence = headlineConfidence,
    )
}
