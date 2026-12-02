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

// Sink selection: the format-decision table.
// Zero engine.* or audio.* imports (charter.H1 hermeticity).
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection

/**
 * Pure decision function: given policy, route, source format, and DSP state, selects the
 * sink kind the factory should attempt to construct.
 *
 * ## Purity contract
 *
 * [SinkSelector] is a pure `object` — no I/O, no coroutines, no side effects. This purity
 * makes the selector unit-testable in isolation and free of race conditions.
 *
 * ## Decision logic
 *
 * Implements the format-decision table verbatim:
 * - `HERETICAL` always → [SinkDecision.UseAudioTrack] (Resigned posture; no AAudio petition).
 * - BT / UsbShared routes → [SinkDecision.UseAudioTrack] (HAL architecture forbids EXCLUSIVE).
 * - All other eligible routes → [SinkDecision.TryAAudio]; runtime open is authoritative (there is no
 *     pre-play capability probe; COMMIT is the only fidelity gate).
 * - Integer preferred when DSP off (2-word badge cohort); float fallback.
 *
 * ## Fourth-corner impossibility assertion
 *
 * The combination `(readFloat=false, writeFloat=true)` is impossible by construction (an
 * integer source can only reach a float sink by widening at decode, which forces `readFloat=true`).
 * The selector never produces this combination; a defensive `check(!(!readFloat && writeFloat))`
 * at pacing-loop initialization enforces this invariant permanently.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1 hermeticity).
 */
internal object SinkSelector {

    // AAudio format constants (matching AAudio.h — used in AAudioRequest.encoding).
    // NOT AudioFormat.ENCODING_* constants (which have different numeric values).
    internal const val AAUDIO_FORMAT_UNSPECIFIED  = 0  // let HAL reveal its native format
    // NDK aaudio.h truth: AAUDIO_FORMAT_PCM_I16 = 1, AAUDIO_FORMAT_PCM_FLOAT = 2.
    internal const val AAUDIO_FORMAT_PCM_I16      = 1
    internal const val AAUDIO_FORMAT_PCM_FLOAT    = 2
    // I24_PACKED and I32 are API 31+ constants. Their integer values match AAudio.h.
    // Used both for post-realization comparison (computeReconnectTransformation) AND as
    // concrete REQUEST values: the native format-equality gate
    // is vacuous on UNSPECIFIED (a 24-bit source realized as I16 would falsely "pass"), so the
    // integer-passthrough petition carries the source's concrete format (see
    // [concreteRequestFormatFor]). The API-31 guard for these two constants is enforced there.
    internal const val AAUDIO_FORMAT_PCM_I24_PACKED = 3
    internal const val AAUDIO_FORMAT_PCM_I32        = 4

    // ── Wired headphone sentinels ────────────────────────────────────
    //
    // TYPE_WIRED_HEADPHONES (4) and TYPE_WIRED_HEADSET (3) are the two physical wired types.
    // These sentinel values identify the canonical wired-route identity anchor; both physical
    // types normalize to WIRED_DEVICE_TYPE_SENTINEL. Consumed by WiredResolverTest
    // to verify sentinel contract invariants.
    //
    // AudioDeviceInfo.TYPE_WIRED_HEADPHONES = 4 (SDK constant; symbolic usage preferred).
    // AudioDeviceInfo.TYPE_WIRED_HEADSET    = 3 (SDK constant).
    internal const val WIRED_DEVICE_TYPE_SENTINEL: Int = 4  // AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    internal const val WIRED_DEVICE_ID_SENTINEL: Int = -3   // stable negative wired sentinel (never a real id)

    /**
     * Select the sink kind for the current session.
     *
     * @param policy Active fidelity policy. Only [FidelityPolicy.isHeretical] policies are
     *   expected here. `HERETICAL` always yields [SinkDecision.UseAudioTrack] (Resigned).
     *   `PENITENT` attempts [SinkDecision.TryAAudio] on eligible routes; runtime open is
     *   authoritative (there is no pre-play capability probe).
     * @param route The user-selected heretical route.
     * @param format Source format for the current track.
     * @param dspActive True when at least one DSP processor is structurally engaged.
     * @param rgActive True when ReplayGain is active (enabled + track has RG metadata).
     *   An active RG gain stage applies a non-unity scalar in the float domain, disqualifying
     *   integer passthrough (passthrough requires the gain stage to be identity).
     * @param gainOffsetLinear The current RG linear scalar. 1.0f = identity / RG disabled.
     *   Used alongside [rgActive] to confirm unity-gain eligibility for passthrough.
     * @return [SinkDecision].
     */
    fun decide(
        policy: FidelityPolicy,
        route: HereticalRouteSelection,
        format: SourceFormat,
        dspActive: Boolean,
        rgActive: Boolean = false,
        gainOffsetLinear: Float = 1.0f,
    ): SinkDecision {
        // HERETICAL always → AudioTrack (Resigned posture). No AAudio petition.
        if (policy == FidelityPolicy.HERETICAL) {
            return UseAudioTrack(audioTrackFormat(format))
        }

        // Only PENITENT continues past this gate.
        // Structurally ineligible routes: BT and UsbShared. HAL architecture forbids EXCLUSIVE.
        // WiredHeadset is NOT ineligible — it proceeds to the TryAAudio path.
        if (route is HereticalRouteSelection.Bt || route is HereticalRouteSelection.UsbShared) {
            return UseAudioTrack(audioTrackFormat(format))
        }

        // All eligible routes attempt TryAAudio; there is no pre-play capability probe,
        // the runtime open is the authoritative fidelity gate.

        // Determine whether the source is integer (i16 / i24) or float.
        val isFloatSource = format.isFloat

        // ── format-decision table ────────────────────────────────────────────────────
        //
        // Integer-preference rule: when DSP is off, prefer integer-EXCLUSIVE — the 2-word badge
        // `PENITENT · GRANTED` cohort. Float fallback when only float-EXCLUSIVE is available.
        //
        // Row mapping:
        //
        // | Source     | DSP | Request  | readFloat | writeFloat | Badge       |
        // |------------|-----|----------|-----------|------------|-------------|
        // | i16/i24    | no  | integer  | false     | false      | GRANTED     |
        // | i16/i24    | yes | float    | true      | true       | GRANTED·DSP |
        // | float      | no  | float    | true      | true       | GRANTED     |
        // | float      | yes | float    | true      | true       | GRANTED·DSP |

        // ── Passthrough eligibility (integer, stereo, any integer rate/depth, unity gain, DSP off) ──
        //
        // The SELECTING-time gate admits any integer rate and any integer bit depth (16/24/32).
        // Rate-match and depth-match
        // are confirmed at COMMIT time against the HAL-realized parameters — the COMMIT strict
        // equality gate is the authoritative fidelity check. Pre-claiming passthrough at SELECTING
        // for hi-res sources (e.g. 96k/24-bit) is correct because the COMMIT gate will disconfirm
        // if the HAL does not match.
        //
        // Conditions that remain load-bearing:
        //   !isFloatSource   — source must be integer (no float re-quantization)
        //   !dspActive       — DSP compels float-domain; passthrough is only possible without DSP
        //   !rgActive        — an active RG gain scalar touches the bits in float domain
        //   unityGain        — any non-identity gain touches bits
        //   channelCount==2  — stereo only; mono needs duplication (field-demand-gated)
        //   bitDepth > 0     — zero bitDepth is a float-source sentinel; integer must be positive
        //
        // NOTE: sourceIsFlac is deliberately NOT checked here. The AUTHORITATIVE codec gate is at
        // COMMIT via sourceResult.isIntegerEligibleDecoder (true for libFLAC, or for an
        // FFmpeg integer-eligible codec settled by FfmpegNativeBridge.isIntegerEligible at open),
        // NOT a decoderLabel string match. Decoder eligibility is only known after buildAudioSource
        // runs. This flag is TENTATIVE; the factory must NOT claim passthrough until the COMMIT-
        // confirm strict-equality AND the isIntegerEligibleDecoder gates both pass.
        val unityGain = gainOffsetLinear == 1.0f
        val passthroughEligible =
            !isFloatSource &&
            !dspActive &&
            !rgActive &&
            unityGain &&
            format.bitDepth > 0 &&
            format.channelCount == 2

        // ── Case 1: integer source, DSP off ─────────────────────────────────────────────────
        //
        // Prefer integer-EXCLUSIVE: readFloat=false, writeFloat=false → 2-word badge.
        //
        // Request the source's CONCRETE format, NOT
        // AAUDIO_FORMAT_UNSPECIFIED. The native format-equality gate (realizedFormat != requested
        // → miss) is vacuous against UNSPECIFIED — a 24-bit source realized as I16 would falsely
        // "pass". Carrying the concrete format (I16 / I24_PACKED / I32 per source depth, with the
        // API-31 guard for the wide integer formats — see [concreteRequestFormatFor]) gives the
        // gate a true value to compare. A >16-bit integer source on API < 31 falls back to FLOAT
        // (lossless float carriage; the claim tier reads the request encoding to claim it honestly).
        //
        // Rate: request the source rate. The HAL may not support it (e.g. a 44.1k source
        // on a 48k-only HAL) — in that case COMMIT disconfirms on rate divergence and the
        // session falls to the float path with a RESAMPLE modifier.
        //
        // passthroughEligible=true marks this as tentatively confirmed for passthrough;
        // the factory's COMMIT-time gate performs strict equality verification.
        if (!isFloatSource && !dspActive) {
            val sourceTransformation = sourceTransformation(
                format,
                targetBitDepth = format.bitDepth,
                targetRateHz = format.sampleRateHz,
                passthrough = passthroughEligible,
            )
            return TryAAudio(
                request = AAudioRequest(format.sampleRateHz, concreteRequestFormatFor(format.bitDepth)),
                readFloat = false,
                writeFloat = false,
                narrowingPlan = null,
                expectedTransformation = sourceTransformation,
                passthrough = passthroughEligible,
            )
        }

        // ── Case 2: integer source, DSP active ──────────────────────────────────────────────
        //
        // DSP compels float-domain. Request float-EXCLUSIVE at source rate.
        if (!isFloatSource && dspActive) {
            return TryAAudio(
                request = AAudioRequest(format.sampleRateHz, AAUDIO_FORMAT_PCM_FLOAT),
                readFloat = true,
                writeFloat = true,
                narrowingPlan = null,
                expectedTransformation = Transformation.DspProcessing,
            )
        }

        // ── Case 3: float source, DSP off ───────────────────────────────────────────────────
        //
        // Float source → float-EXCLUSIVE: no conversion on happy path. Request source rate.
        // The Engine applies NO default headroom on this arm — a same-rate
        // float passthrough is genuinely untouched (transformation==null, 2-word PENITENT · GRANTED)
        // (no resample/repack/DSP — conform disclosed separately), matching the integer passthrough.
        // Level is the phone's domain on the penitent path.
        if (isFloatSource && !dspActive) {
            val transformation = floatSourceTransformation(format, targetRateHz = format.sampleRateHz)
            return TryAAudio(
                request = AAudioRequest(format.sampleRateHz, AAUDIO_FORMAT_PCM_FLOAT),
                readFloat = true,
                writeFloat = true,
                narrowingPlan = null,
                expectedTransformation = transformation,
            )
        }

        // ── Case 4: float source, DSP active ────────────────────────────────────────────────
        //
        // Float source + DSP → float-EXCLUSIVE at source rate.
        if (isFloatSource && dspActive) {
            return TryAAudio(
                request = AAudioRequest(format.sampleRateHz, AAUDIO_FORMAT_PCM_FLOAT),
                readFloat = true,
                writeFloat = true,
                narrowingPlan = null,
                expectedTransformation = Transformation.DspProcessing,
            )
        }

        // Unreachable — all (isFloatSource × dspActive) combinations exhausted above.
        return UseAudioTrack(audioTrackFormat(format))
    }

    // ── Private helpers ──────────────────────────────────────────────────────────────────────

    /** Fallback AudioTrack format for UseAudioTrack decisions. */
    private fun audioTrackFormat(format: SourceFormat): HereticalAudioFormat =
        HereticalAudioFormat(
            sampleRateHz = format.sampleRateHz,
            encoding = AudioFormat.ENCODING_PCM_FLOAT,
            bufferSizeBytes = HereticalAudioTrackSink.computeBufferSizeBytes(
                format.sampleRateHz,
                AudioFormat.ENCODING_PCM_FLOAT,
            ),
        )

    /**
     * Expected transformation for an integer source on the integer-EXCLUSIVE path.
     *
     * Null ONLY when this is a confirmed passthrough (the COMMIT-confirm will verify) OR when
     * both rate and depth match (2-word badge on the float path that happens to hit i16 HAL).
     *
     * ## Truth-correction
     *
     * Returning `null` for `rateMatch && !depthMatch` would be a LIE on the float path:
     * when `passthrough=false` and depth diverges, the float pipeline requantizes with TPDF
     * dither — bits ARE changed. The correct transformation is [Transformation.Repack.NarrowAtSink].
     *
     * When `passthrough=true` (TENTATIVE) the caller expects no transformation — the COMMIT
     * gate will either confirm (null stays correct) or disconfirm and install an honest modifier.
     *
     * @param passthrough True when [passthroughEligible] was set in [decide]. Null transformation
     *   is only returned on this path (or rate+depth match).
     */
    private fun sourceTransformation(
        format: SourceFormat,
        targetBitDepth: Int,
        targetRateHz: Int,
        passthrough: Boolean = false,
    ): Transformation? {
        val rateMatch   = format.sampleRateHz == targetRateHz
        val depthMatch  = !format.isFloat && format.bitDepth == targetBitDepth
        return when {
            rateMatch && depthMatch -> null  // 2-word badge — no transformation (resample/repack/DSP; float or integer path; conform disclosed separately)
            !rateMatch && depthMatch -> Transformation.Resample(format.sampleRateHz, targetRateHz)
            rateMatch && !depthMatch -> {
                // TRUTH-CORRECTION: on the float path (passthrough=false) a depth divergence means
                // the float pipeline requantizes with TPDF dither → bits changed → honest modifier.
                // On the passthrough path (passthrough=true, tentative) we expect null; the COMMIT
                // gate disconfirms if depth diverges and installs the honest modifier at that point.
                if (passthrough) null
                else Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = targetBitDepth)
            }
            else -> Transformation.Resample(format.sampleRateHz, targetRateHz)
        }
    }

    /**
     * Expected transformation for an integer source widened to float at decode.
     */
    private fun widenAtDecodeTransformation(format: SourceFormat, targetRateHz: Int): Transformation {
        val repack = Transformation.Repack.WidenAtDecode(format.bitDepth)
        return if (format.sampleRateHz != targetRateHz) {
            Transformation.ResampleAndRepack(
                Transformation.Resample(format.sampleRateHz, targetRateHz), repack
            )
        } else repack
    }

    /**
     * Expected transformation for a float source.
     *
     * Null when source rate already matches the target — a same-rate float passthrough is genuinely
     * untouched (2-word `PENITENT · GRANTED`; no resample/repack/DSP — channel
     * conform, when present, is disclosed separately). There is no default
     * −2 dB headroom on this arm, so there is no Engine transformation to witness;
     * level is the phone's domain. A rate divergence still carries [Transformation.Resample].
     */
    private fun floatSourceTransformation(format: SourceFormat, targetRateHz: Int): Transformation? =
        if (format.sampleRateHz != targetRateHz) {
            Transformation.Resample(format.sampleRateHz, targetRateHz)
        } else null

    /**
     * Map an integer source's concrete bit depth to the AAudio request format the petition should
     * carry.
     *
     * WHY concrete, not [AAUDIO_FORMAT_UNSPECIFIED]: the native open's format-equality gate
     * (`realizedFormat_ != requestedFormat_` → miss) is VACUOUS against UNSPECIFIED — a 24-bit
     * source realized by the HAL as I16 would falsely "pass" the format half of the witness. The
     * petition must therefore request the source's real format so the gate has a true value to
     * compare against.
     *
     * Depth → format:
     *   16            → I16        (API 21+; always available)
     *   17..24        → I24_PACKED (API 31+; matches libFLAC S24_3LE / native bytesPerSampleForFormat = 3)
     *   25..32        → I32        (API 31+; S32_LE)
     *
     * API-31 guard: [AudioFormat.ENCODING_PCM_24BIT_PACKED] / `ENCODING_PCM_32BIT` and the
     * matching AAudio constants are API 31+. On API < 31 no integer AAudio format wider than I16
     * is available, so a >16-bit integer source FALLS BACK to FLOAT. Float carries ≤24-bit
     * integer content losslessly, so the bits are preserved — but this is a FLOAT CARRIAGE, not a
     * native-integer grant. The claim tier must treat a float-carriage grant honestly (no
     * "native integer" badge); the request encoding itself (FLOAT vs an integer constant) records
     * the distinction for the COMMIT-time posture derivation.
     *
     * Only called on the integer-passthrough path (DSP off, integer source); float sources and
     * DSP-active sessions request FLOAT directly (Cases 2–4).
     */
    private fun concreteRequestFormatFor(bitDepth: Int): Int {
        val api31OrHigher = android.os.Build.VERSION.SDK_INT >= 31
        return when {
            bitDepth <= 16 -> AAUDIO_FORMAT_PCM_I16
            bitDepth <= 24 -> if (api31OrHigher) AAUDIO_FORMAT_PCM_I24_PACKED else AAUDIO_FORMAT_PCM_FLOAT
            else           -> if (api31OrHigher) AAUDIO_FORMAT_PCM_I32        else AAUDIO_FORMAT_PCM_FLOAT
        }
    }

    /**
     * Derive the [Transformation] to embed in a
     * [HereticalPosture.PenitentGranted] emission after a successful AAudio reconnect.
     *
     * Mirrors the modifier-precedence rule (DSP > RESAMPLE > REPACK) at the reconnect
     * seam — the first-open code path already computes transformation via [decide]'s
     * `expectedTransformation`; the reconnect worker calls this to produce an equivalent value
     * for the post-reconnect posture emission.
     *
     * @param requestedAaudioFormat The AAudio format constant from the prior session's open
     *   request: [AAUDIO_FORMAT_PCM_I16] (1), [AAUDIO_FORMAT_PCM_FLOAT] (2), or
     *   [AAUDIO_FORMAT_UNSPECIFIED] (0) on the integer-passthrough path.
     *   The reconnect worker does not call `getSampleRate()` on the new sink before emitting
     *   posture, so the realized rate is unknown here. The transformation is an estimate when
     *   the HAL realizes at a different rate — reading the realized rate post-reconnect to amend
     *   the badge is not done here.
     * @param sourceFormat The track's source format (used for rate / depth derivation).
     * @param dspActive True when DSP is structurally engaged for this session.
     * @return The [Transformation] that accurately describes the Engine's work, or null when
     *   no [Transformation] occurs (the passthrough 2-word badge; conform disclosed
     *   separately). BOTH the integer passthrough AND a
     *   float-source/float-sink/DSP-off reconnect return null — the latter is genuinely
     *   untouched (no resample/repack/DSP; the default −2 dB headroom was removed; level is the phone's).
     */
    internal fun computeReconnectTransformation(
        requestedAaudioFormat: Int,
        sourceFormat: SourceFormat,
        dspActive: Boolean,
    ): Transformation? {
        // DSP takes priority over all other modifiers.
        if (dspActive) return Transformation.DspProcessing

        val isFloat = requestedAaudioFormat == AAUDIO_FORMAT_PCM_FLOAT
        val isUnspecifiedOrInteger = requestedAaudioFormat == AAUDIO_FORMAT_UNSPECIFIED ||
            requestedAaudioFormat == AAUDIO_FORMAT_PCM_I16 ||
            requestedAaudioFormat == AAUDIO_FORMAT_PCM_I24_PACKED ||
            requestedAaudioFormat == AAUDIO_FORMAT_PCM_I32
        val sourceIsFloat = sourceFormat.isFloat

        // Rate handling: the reconnect worker reconnects to the SAME session parameters and does
        // NOT know the realized rate of the fresh sink, so the reconnect posture estimate carries
        // NO resample component. The request IS the source rate, so no resample is
        // ever expected at this estimate. Actual rate-divergence labelling on reconnect requires
        // the realized rate, which is not known here. The branch is therefore depth-only.
        return if (isFloat) {
            // Float realized format: source→float pipeline.
            if (!sourceIsFloat) {
                Transformation.Repack.WidenAtDecode(sourceFormat.bitDepth)
            } else {
                // Float source, float sink, DSP off: no default headroom
                // runs, so this is a genuine untouched passthrough → null (no transformation
                // (resample/repack/DSP); conform disclosed separately).
                null
            }
        } else if (isUnspecifiedOrInteger) {
            // Integer realized format (or UNSPECIFIED request meaning integer was requested).
            // Derive NarrowAtSink from real source/target depths rather than
            // hardcoded 32→16. The reconnect worker does not know the realized integer depth;
            // use 16 as the target estimate (the most common integer EXCLUSIVE depth).
            if (sourceIsFloat) {
                // Float source → integer sink: narrow at sink (REPACK).
                // PRECISION CARRY: targetBits=16 is the dominant i16 case; on a
                // 24/32-bit integer HAL the REPACK *word* is correct but this number is imprecise on
                // the reconnect path (the worker does not re-read the realized depth). Bounded: this
                // is the FLOAT-source narrow only — the integer-passthrough reconnect returns null
                // below, and swapSink's bpf revalidation forces a divergent-geometry reconnect to
                // DENIED rather than a wrong GRANTED. The realized format is not witnessed on reconnect.
                Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16)
            } else {
                null  // Integer source at integer sink — passthrough or depth-matched.
            }
        } else {
            // Unknown format — conservative: report no transformation.
            null
        }
    }
}

// ── Aliases for brevity in SinkSelector body ─────────────────────────────────────────────────

private typealias TryAAudio  = SinkDecision.TryAAudio
private typealias UseAudioTrack = SinkDecision.UseAudioTrack

// ── Supporting types ─────────────────────────────────────────────────────────────────────────

/**
 * Discriminated result of [SinkSelector.decide].
 */
internal sealed interface SinkDecision {

    /**
     * Attempt to open an AAudio EXCLUSIVE + LOW_LATENCY stream per the supplied [request].
     *
     * The factory runs the two-phase commit state machine:
     * SELECTING → AAUDIO_TENTATIVE_OPEN → (EXCLUSIVE confirmed?) → AAUDIO_TENTATIVE_STARTED
     * → (STARTED confirmed?) → COMMIT → PLAYING_AAUDIO_GRANTED.
     *
     * On SHARED downgrade or any open failure, the factory falls through to
     * [HereticalAudioTrackSink] and emits [com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture.PenitentDenied].
     *
     * @param request The AAudio stream parameters to request (sample rate, encoding).
     * @param readFloat True when the pacing loop reads float frames from the source.
     *   Forced true when DSP is active (float-domain processing required) or when the
     *   source is integer but the realized HAL format is float (widen at decode).
     * @param writeFloat True when the pacing loop writes float frames to the sink.
     *   False when the pacing loop writes packed integer bytes (third pacing-loop arm:
     *   `readFloat=true, writeFloat=false` with a [NarrowingPlan]).
     * @param narrowingPlan Non-null iff `readFloat=true AND writeFloat=false` — describes
     *   the packer step between `source.readFloat` and `sink.writeBytes`.
     * @param expectedTransformation Pre-realization estimate of the transformation; COMMIT
     *   may amend if the realized rate/format diverges from the request.
     * @param passthrough TENTATIVE passthrough annotation. True when [SinkSelector.decide]
     *   determined this session is a candidate for untouched integer passthrough.
     *   **This flag is NOT confirmed until the factory's COMMIT-time gate** performs strict
     *   equality on the realized rate, integer format, and bpf. The factory consumes this
     *   flag entirely at COMMIT; it must NOT enter [HereticalAAudioStreamingSession].
     *   Default false — all non-passthrough paths leave this unset.
     */
    data class TryAAudio(
        val request: AAudioRequest,
        val readFloat: Boolean,
        val writeFloat: Boolean,
        val narrowingPlan: NarrowingPlan?,
        val expectedTransformation: Transformation?,
        val passthrough: Boolean = false,
    ) : SinkDecision

    /**
     * Use an AudioTrack sink directly (no EXCLUSIVE attempt).
     *
     * Returned by [SinkSelector] for:
     * - [com.voxmachinaaudio.player.common.FidelityPolicy.HERETICAL] (Resigned posture).
     * - BT / UsbShared routes (structurally ineligible for EXCLUSIVE).
     *
     * @param format The AudioTrack format parameters.
     */
    data class UseAudioTrack(val format: HereticalAudioFormat) : SinkDecision
}

/**
 * Parameters for an AAudio stream open attempt.
 *
 * @param sampleRateHz Requested sample rate in Hz. Requests the source rate rather than a
 *   hardcoded 48000. If the HAL realizes at a different rate, COMMIT reads the divergence and
 *   either confirms passthrough (rate matched) or builds the float output chain at the realized
 *   rate (rate diverged: resampler born at the realized rate via buildOutputChain, not retargeted).
 * @param encoding Requested AAudio format constant — the source's CONCRETE native format:
 *   `AAUDIO_FORMAT_PCM_I16`=1, `AAUDIO_FORMAT_PCM_FLOAT`=2,
 *   `AAUDIO_FORMAT_PCM_I24_PACKED`=3, or `AAUDIO_FORMAT_PCM_I32`=4. The petition requests the real
 *   format (NOT `AAUDIO_FORMAT_UNSPECIFIED`) so the realized-format equality gate is non-vacuous.
 *   NOT [android.media.AudioFormat] constants (which have different numeric values).
 */
internal data class AAudioRequest(
    val sampleRateHz: Int,
    val encoding: Int,
)

/**
 * Packing plan for the `readFloat=true, writeFloat=false` pacing-loop arm (third arm).
 *
 * Describes the [HereticalPcmPacker] step between `source.readFloat(floatBuf)` and
 * `sink.writeBytes(packedBuf)`. Installed at COMMIT when the realized HAL format is
 * integer and the pacing loop reads float (DSP active or source is integer-on-float-path).
 *
 * @param targetSpec Target integer format for packing.
 * @param ditherMode Dither mode for float → integer quantization. [HereticalDitherMode.TPDF]
 *   is the production default; truncation is foreclosed.
 */
internal data class NarrowingPlan(
    val targetSpec: HereticalPcmSpec,
    val ditherMode: HereticalDitherMode,
)

/**
 * Minimal source format descriptor for [SinkSelector.decide].
 *
 * @param sampleRateHz Source sample rate in Hz.
 * @param bitDepth Source bit depth (e.g. 16, 24). Zero for float sources.
 * @param isFloat True when the source produces 32-bit float (e.g. float-WAV, DSD-decimated).
 * @param channelCount Source channel count. Default 2 (stereo). Integer passthrough
 *   requires exactly 2; mono (1) is ineligible and routes to the float path unchanged.
 * @param sourceIsFlac Retained for API compatibility. No longer load-bearing in the
 *   SELECTING-time [SinkSelector.decide] passthrough eligibility gate: decoder identity is
 *   only known post-[buildAudioSource] (COMMIT time), so checking it at SELECTING would
 *   permanently dead-lock passthrough. The AUTHORITATIVE codec gate is at COMMIT inside
 *   [HereticalSessionFactory.createForPenitent] via [AudioSourceResult.decoderLabel] ==
 *   "libFLAC". Callers may still populate this field; it is silently ignored for passthrough
 *   eligibility. Default false.
 */
internal data class SourceFormat(
    val sampleRateHz: Int,
    val bitDepth: Int,
    val isFloat: Boolean,
    val channelCount: Int = 2,
    val sourceIsFlac: Boolean = false,
)
