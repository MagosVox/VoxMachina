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

// Kept in its own file, apart from HereticalSessionFactory.kt, so the JVM
// class ResolvePassthroughSourceKt is directly addressable by PenitentGate8ReconnectTest.
// Zero engine.* or audio.* imports (charter.H1 hermeticity). android.media.* is
// platform (allowed): AudioFormat.ENCODING_* are compile-time-inlined int constants, so the
// COMMIT-confirm seam below is JVM-testable without instrumentation.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat

/**
 * Result of [resolvePassthroughSource].
 *
 * @property byteSource the integer [HereticalAudioSource] on confirmed swap; null on disconfirm
 *   or when [openInteger] threw.
 * @property useFloatArm true when the session must route to the float arm (passthrough not
 *   confirmed, or integer open failed after COMMIT confirm).
 * @property floatWasClosed true when [resolvePassthroughSource] invoked [closeFloat] (i.e.
 *   integer open succeeded and the float chain was released).
 */
internal data class PassthroughSwapResult(
    val byteSource: HereticalAudioSource?,
    val useFloatArm: Boolean,
    val floatWasClosed: Boolean,
)

/**
 * Extract the COMMIT open-then-swap decision into a pure, JVM-testable seam.
 *
 * ## Contract
 *
 * 1. If [passthroughConfirmed] is false → returns immediately with
 *    `(byteSource=null, useFloatArm=false, floatWasClosed=false)`. [closeFloat] is NOT called.
 *
 * 2. If [passthroughConfirmed] is true:
 *    - Calls [openInteger]. On success:
 *      a. Calls [closeFloat] (exactly once) to release the float source chain.
 *      b. Returns `(byteSource=<integer source>, useFloatArm=false, floatWasClosed=true)`.
 *    - If [openInteger] throws:
 *      a. [closeFloat] is NOT called — the float source remains alive.
 *      b. Returns `(byteSource=null, useFloatArm=true, floatWasClosed=false)`.
 *
 * ## Close semantics
 *
 * [closeFloat] encapsulates the EXACT two-close sequence from [HereticalSessionFactory.createForPenitent]:
 * ```kotlin
 * try { sourceResult.audioSource.close() } catch (_: Throwable) {}
 * try { sourceResult.resamplerInnerChain?.close() } catch (_: Throwable) {}
 * ```
 * The function itself does NOT swallow exceptions from [closeFloat] — that is the caller's
 * responsibility (the production call site wraps both closes in `try/catch`).
 *
 * ## Invariants
 *
 * - [closeFloat] is called AT MOST once (only on the integer-open-success path).
 * - [openInteger]'s return value is never closed by this function; the caller owns the
 *   returned [byteSource].
 * - The float source is never touched on any failure path — it remains valid for the
 *   float fallback arm if [byteSource] is null and [passthroughConfirmed] was true.
 *
 * This function contains no Log, no Android imports, and no coroutine state — it is
 * a pure decision function and is JVM-testable without instrumentation.
 */
internal fun resolvePassthroughSource(
    passthroughConfirmed: Boolean,
    floatSource: HereticalAudioSource,
    openInteger: () -> HereticalAudioSource,
    closeFloat: () -> Unit = { floatSource.close() },
): PassthroughSwapResult {
    if (!passthroughConfirmed) {
        return PassthroughSwapResult(
            byteSource      = null,
            useFloatArm     = false,
            floatWasClosed  = false,
        )
    }

    val intByteSource: HereticalAudioSource? = try {
        openInteger()
    } catch (_: Exception) {
        // openInteger threw — float source is still alive; disconfirm to float arm.
        return PassthroughSwapResult(
            byteSource      = null,
            useFloatArm     = true,
            floatWasClosed  = false,
        )
    }

    // Integer open succeeded — close the float chain and return the integer source.
    closeFloat()
    return PassthroughSwapResult(
        byteSource      = intByteSource,
        useFloatArm     = false,
        floatWasClosed  = true,
    )
}

/**
 * Result of [resolveArmZeroByteGeometry].
 *
 * @property shouldAbort true when the Arm-0 byte-geometry assertion fired (the session must abort
 *   to AudioTrack rather than write torn frames).
 * @property byteSourceClosed true when [closeByteSource] was invoked (only on abort).
 * @property innerChainClosed true when [closeInnerChain] was invoked (only on abort).
 */
internal data class ArmZeroByteGeometryResult(
    val shouldAbort: Boolean,
    val byteSourceClosed: Boolean,
    val innerChainClosed: Boolean,
)

/**
 * Bytes-per-sample for an AAudio format constant — the SINGLE Kotlin source of truth, living in
 * this hermetic native-free file (NOT on [HereticalAAudioSink], whose `<clinit>` loads the native
 * library and would crash JVM unit tests). Both `HereticalAAudioSink.open()` (deriving
 * `RealizedFormat.bytesPerFrame`) and `HereticalAAudioStreamingSession.swapSink` (reconnect
 * geometry revalidation) call this, so the two cannot drift
 * (split-brain guard). MUST stay consistent with the native `bytesPerSampleForFormat` in
 * `aaudio_sink.h` — that native↔Kotlin agreement is witnessed separately. I24_PACKED = 3 (3-byte
 * LE), I32 = 4, FLOAT = 4, I16 = 2. The `AAUDIO_FORMAT_PCM_*` values are `const val` (compile-time
 * inlined), so referencing them here does NOT trigger HereticalAAudioSink's native-loading clinit.
 */
internal fun bytesPerSampleForAAudioFormat(aaudioFormat: Int): Int = when (aaudioFormat) {
    HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16        -> 2
    HereticalAAudioSink.AAUDIO_FORMAT_PCM_I24_PACKED -> 3
    else                                             -> 4  // FLOAT or I32 (both 4 bytes/sample)
}

/**
 * Realized AAudio encodings that are untouched-passthrough-eligible integer formats.
 * S16 (2 B/sample), S24_PACKED (3 B), S32 (4 B) — float is excluded (the packer would dither).
 * Single source of truth: the COMMIT confirm seam AND the factory disconfirm-modifier logic both
 * read this set, so "is the realized format integer?" is decided in exactly one place.
 */
internal val PENITENT_INTEGER_ENCODINGS: Set<Int> = setOf(
    AudioFormat.ENCODING_PCM_16BIT,
    AudioFormat.ENCODING_PCM_32BIT,
    AudioFormat.ENCODING_PCM_24BIT_PACKED,
)

/**
 * Inputs to the COMMIT passthrough-confirm gate — all known at COMMIT (post-HAL-open,
 * post-buildAudioSource). Grouped so the gate is a pure function over witnessed values.
 *
 * @property selectorPassthrough `tryAAudio.passthrough` — the SELECTING-time tentative flag.
 * @property decoderLabel `sourceResult.decoderLabel` — carried for logging; the gate now uses
 *   [isIntegerEligibleDecoder] as the authoritative codec condition.
 * @property isIntegerEligibleDecoder true when the decoder produces integer-native PCM bytes
 *   suitable for untouched passthrough. For libFLAC this is always true. For the FFmpeg path
 *   this is [FfmpegNativeBridge.isIntegerEligible] queried at open time and stored in
 *   [AudioSourceResult]. For MediaCodec and DSD this is false. This boolean — not a label
 *   string — is the COMMIT gate's authoritative codec condition (avoids fragile string-matching
 *   for the FFmpeg-integer case).
 * @property decodedChannelCount decoded source channels (stereo-only this phase).
 * @property decodedSampleRateHz the REAL decoded source rate (not the SELECTING estimate).
 * @property sourceBytesPerSample the decoder's own per-sample stride (NOT bitDepth/8 — a 20-bit
 *   FLAC packs 3 bytes though 20/8=2; only the decoder's stride makes the bpf identity true).
 * @property realizedSampleRateHz the HAL's realized rate.
 * @property realizedEncoding the HAL's realized `AudioFormat.ENCODING_*`.
 * @property realizedBytesPerFrame the HAL's realized bytes-per-frame.
 * @property rgActive true when ReplayGain is active for the current track (RG enabled AND the
 *   track carries a non-unity RG scalar). Integer passthrough is a
 *   fidelity lie when RG is active — the float gain stage is the only place RG can be applied;
 *   bypassing it silently drops the RG scalar. COMMIT must disconfirm when [rgActive] is true.
 *   Passed from [RgComputed.active] at the COMMIT call site (commitRg.active), which is the
 *   track's own decoded RG, not the stale SELECTING-time value.
 */
internal data class PassthroughConfirmInputs(
    val selectorPassthrough: Boolean,
    val decoderLabel: String?,
    /**
     * True when the decoder produces integer-native PCM bytes for untouched passthrough.
     * libFLAC: always true. FFmpeg: [FfmpegNativeBridge.isIntegerEligible] at open time.
     * MediaCodec, DSD: false. This is the authoritative codec gate condition.
     */
    val isIntegerEligibleDecoder: Boolean,
    val decodedChannelCount: Int,
    val decodedSampleRateHz: Int,
    val sourceBytesPerSample: Int,
    val realizedSampleRateHz: Int,
    val realizedEncoding: Int,
    val realizedBytesPerFrame: Int,
    /**
     * True when ReplayGain is active for this track (enabled + non-unity scalar).
     * Passthrough is disconfirmed when RG is active because integer
     * passthrough bypasses the float gain stage — the only place RG can be applied. Default
     * false is safe (no RG = passthrough allowed when all other conditions hold).
     */
    val rgActive: Boolean = false,
)

/**
 * Result of [confirmPenitentPassthrough]: the verdict plus the two derived quantities the factory
 * also needs downstream (the disconfirm-modifier branch + the Arm-0 byte-geometry assertion).
 */
internal data class PassthroughConfirmResult(
    val confirmed: Boolean,
    val sourceBpf: Int,
    val realizedIsIntegerFormat: Boolean,
)

/**
 * The COMMIT passthrough-confirm gate — the single locus where a wrong answer is a SILENT
 * FIDELITY LIE. Confirmed iff ALL hold simultaneously (strict equality only,
 * never `>=` or "close enough"):
 *
 *  1. the selector pre-qualified this session (`selectorPassthrough`),
 *  2. the decoder is integer-eligible (`isIntegerEligibleDecoder`).
 *     For libFLAC this is always true. For the FFmpeg path this is the result of
 *     [FfmpegNativeBridge.isIntegerEligible] queried at open time. This is the authoritative
 *     codec condition — NOT a string comparison against `"libFLAC"`.
 *  3. the decoded source is stereo,
 *  4. the HAL realized the decoded source rate (no resample),
 *  5. the HAL realized an integer format ([PENITENT_INTEGER_ENCODINGS]),
 *  6. `realizedBytesPerFrame == decodedChannels × sourceBytesPerSample` — a TRUE byte-geometry
 *     identity (this single condition simultaneously witnesses depth-match AND stride-match,
 *     stronger than comparing bit depths).
 *  7. ReplayGain is NOT active (`!rgActive`). Integer passthrough
 *     bypasses the float gain stage — the ONLY place the RG scalar is applied. Passing integer
 *     bytes directly to the HAL when RG is active silently drops the gain (fidelity lie).
 *     The float arm must handle the session instead so [HereticalGainStage] applies the scalar.
 *     [PassthroughConfirmInputs.rgActive] is sourced from [RgComputed.active] at COMMIT time —
 *     the track's own decoded RG, not the stale SELECTING-time cache value.
 *
 * Pure function; extracted from `HereticalSessionFactory.createForPenitent` so the COMMIT matrix
 * is exercised by tests against the REAL gate (no re-modelled predicate).
 */
internal fun confirmPenitentPassthrough(i: PassthroughConfirmInputs): PassthroughConfirmResult {
    val sourceBpf = i.decodedChannelCount * i.sourceBytesPerSample
    val realizedIsIntegerFormat = i.realizedEncoding in PENITENT_INTEGER_ENCODINGS
    val confirmed = i.selectorPassthrough &&
        i.isIntegerEligibleDecoder &&
        i.decodedChannelCount == 2 &&
        i.realizedSampleRateHz == i.decodedSampleRateHz &&
        realizedIsIntegerFormat &&
        i.realizedBytesPerFrame == sourceBpf &&
        !i.rgActive  // RG-active track must NOT take the integer path
    return PassthroughConfirmResult(
        confirmed                = confirmed,
        sourceBpf                = sourceBpf,
        realizedIsIntegerFormat  = realizedIsIntegerFormat,
    )
}

/**
 * Arm-0 byte-geometry assertion + its source cleanup, extracted as a JVM-testable seam.
 *
 * ## Why this exists
 *
 * Arm 0 (`readFloat=false, writeFloat=false`) writes raw bytes sized by the HAL's reported
 * bytes-per-frame ([realizedBpf]). The integer source packs stereo S16_LE = 4 bytes/frame. If the
 * HAL realizes a different bpf, the pacing loop would write misaligned (torn) frames to the DAC.
 *
 * In practice this assertion can ONLY fire on **Case B Arm 0** (non-passthrough integer: the
 * SinkSelector chose Arm 0 directly, `tryAAudio.passthrough=false`). The confirmed-passthrough arm
 * (Case A) cannot reach here with a divergent bpf — the COMMIT passthrough gate already proved
 * `realizedBpf == sourceBpf`. So this is a defense-in-depth assertion guarding the Case B
 * Arm-0 byte source, NOT the passthrough byte source.
 *
 * ## Contract
 *
 * - `shouldAbort = isArmZero && byteSourcePresent && realizedBpf != expectedBpf`.
 * - On NO abort → returns `(false, false, false)`; neither close lambda is invoked.
 * - On abort → runs the **two-close** cleanup (matching the established abort-site pattern in
 *   [HereticalSessionFactory.createForPenitent]: close the outer byte-source chain AND the
 *   resampler inner chain) and returns `(true, true, true)`. Each close is wrapped so a throwing
 *   close does not abort the cleanup of the other handle.
 *
 * The caller still owns the AAudio sink close, wake-lock release, and the [PenitentDecision.Aborted]
 * return — those touch Android objects and stay at the call site. This seam owns exactly the SOURCE
 * cleanup.
 */
internal fun resolveArmZeroByteGeometry(
    isArmZero: Boolean,
    byteSourcePresent: Boolean,
    realizedBpf: Int,
    expectedBpf: Int,
    closeByteSource: () -> Unit,
    closeInnerChain: () -> Unit,
): ArmZeroByteGeometryResult {
    val shouldAbort = isArmZero && byteSourcePresent && realizedBpf != expectedBpf
    if (!shouldAbort) {
        return ArmZeroByteGeometryResult(
            shouldAbort      = false,
            byteSourceClosed = false,
            innerChainClosed = false,
        )
    }
    // Two-close: outer byte-source chain THEN resampler inner chain (the established pattern at the
    // other abort sites in createForPenitent — lines closing sourceResult.audioSource AND
    // sourceResult.resamplerInnerChain). Each close is independently guarded.
    try { closeByteSource() } catch (_: Throwable) {}
    try { closeInnerChain() } catch (_: Throwable) {}
    return ArmZeroByteGeometryResult(
        shouldAbort      = true,
        byteSourceClosed = true,
        innerChainClosed = true,
    )
}

/**
 * Pure per-iteration result of the Arm-0 partial-frame carry computation ([computeCarryStep]).
 *
 * @property frameAligned whole-frame byte count to write to the sink this iteration.
 * @property newCarryLen trailing non-frame-aligned byte count to stash for the next iteration.
 */
internal data class CarryStep(
    val frameAligned: Int,
    val newCarryLen: Int,
)

/**
 * Compute the Arm-0 partial-frame carry split for ONE pacing-loop iteration.
 *
 * Given the carry bytes prepended from the previous iteration ([carryLen]) and the bytes just
 * read fresh ([freshRead]), returns the whole-frame byte count to write and the trailing
 * remainder to carry forward. This prevents sample DRIFT when a decoder read returns a byte count
 * that is not a multiple of [bytesPerFrame] — plausible for 6-byte I24_PACKED frames at EOF/seek
 * seams. The pacing loop's two `System.arraycopy` moves (stash remainder, prepend next iteration)
 * are driven entirely by these two numbers; this is the pure arithmetic, extracted so the carry
 * is exercised by tests against the REAL function.
 *
 * Negative/zero [freshRead] (EOF, or a read returning nothing while carry is non-empty) is treated
 * as zero fresh bytes — the carry alone determines whether a whole frame can be emitted.
 */
internal fun computeCarryStep(carryLen: Int, freshRead: Int, bytesPerFrame: Int): CarryStep {
    val fresh = if (freshRead > 0) freshRead else 0
    val fullBytes = carryLen + fresh
    val remainder = fullBytes % bytesPerFrame
    return CarryStep(frameAligned = fullBytes - remainder, newCarryLen = remainder)
}

/**
 * Single source of truth: `AudioFormat.ENCODING_*` → [HereticalPcmSpec] for the Arm-2 narrowing
 * path (float source packed to integer sink).
 *
 * ## Why this helper exists
 *
 * Case C in [HereticalSessionFactory.createForPenitent] and Case B both derive the [HereticalPcmSpec] here
 * from `realizedFormat.encoding`; the [SinkSelector]'s hardcoded S16_LE hint, carried in
 * `tryAAudio.narrowingPlan`, is only a SELECTING hint. When the HAL realizes
 * an integer depth other than I16 under an `AAUDIO_FORMAT_UNSPECIFIED` request (e.g. I24_PACKED or
 * I32), a packer fed the S16 hint emits 4 bpf while the HAL expects 6 or 8 bpf, causing
 * `byteCount = packed.frameCount × realizedBpf` in the pacing loop to over-read the packed
 * buffer and write torn frames.
 *
 * Both Case B and Case C route through this ONE pure function. The [SinkSelector]'s
 * S16_LE values become **SELECTING hints** — a correct hint for the common (I16) path, but
 * authoritative only until COMMIT re-derives the spec here from the realized format.
 *
 * ## Mapping
 *
 * - `ENCODING_PCM_32BIT`        → [HereticalPcmSpec.S32_LE]  (4 bytes/sample)
 * - `ENCODING_PCM_24BIT_PACKED` → [HereticalPcmSpec.S24_3LE] (3 bytes/sample — packed, NOT S24In32)
 * - anything else (incl. I16)   → [HereticalPcmSpec.S16_LE]  (2 bytes/sample)
 *
 * S24In32 is excluded: no Android HAL reports `ENCODING_PCM_24BIT_PACKED` and means the
 * MSB-in-32 container; I24_PACKED is the literal AAudio `ENCODING_PCM_24BIT_PACKED` constant
 * (3-byte packed). S24In32 is not reachable from a realized `ENCODING_*` value.
 *
 * Float is not a valid [realizedEncoding] for this function (the caller calls it only inside
 * [PENITENT_INTEGER_ENCODINGS] checks); if passed float or any unknown encoding it falls through
 * to S16_LE — the safe conservative default for the common i16 case and for any non-integer or
 * unknown realized encoding (an impossible path in production for float).
 *
 * Pure function — no Log, no Android side effects, JVM-testable. Tests call this
 * directly (no re-modelled predicate).
 */
internal fun narrowingSpecFor(realizedEncoding: Int): HereticalPcmSpec = when (realizedEncoding) {
    AudioFormat.ENCODING_PCM_32BIT          -> HereticalPcmSpec.S32_LE
    AudioFormat.ENCODING_PCM_24BIT_PACKED   -> HereticalPcmSpec.S24_3LE
    else                                     -> HereticalPcmSpec.S16_LE
}

/**
 * Result of [resolveArmTwoByteGeometry].
 *
 * @property shouldAbort true when the Arm-2 byte-geometry assertion fired (packer bpf diverges
 *   from the realized HAL bpf — session must abort to AudioTrack rather than write torn frames).
 * @property floatSourceClosed true when [closeFloatSource] was invoked (only on abort).
 * @property innerChainClosed true when [closeInnerChain] was invoked (only on abort).
 */
internal data class ArmTwoByteGeometryResult(
    val shouldAbort: Boolean,
    val floatSourceClosed: Boolean,
    val innerChainClosed: Boolean,
)

/**
 * Arm-2 byte-geometry witness — the realized-Arm-2 analogue of [resolveArmZeroByteGeometry].
 *
 * ## Why this exists
 *
 * Arm 2 (`readFloat=true, writeFloat=false`) reads float frames, quantizes them via
 * [HereticalPcmPacker] using [narrowingPlan], and writes `packed.frameCount × bytesPerFrame`
 * bytes to the AAudio sink (where `bytesPerFrame = realizedBpf` from the HAL). If the packer's
 * chosen [HereticalPcmSpec] does not match the realized integer depth, the byte count is wrong
 * and the pacing loop writes torn frames — identical damage to the unguarded Arm-0 case.
 *
 * The [resolveArmZeroByteGeometry] guard protects Arm 0 only. This function extends the same
 * discipline to Arm 2.
 *
 * ## What is checked
 *
 * `packerBpf = narrowingPlan.targetSpec.bytesPerFrame()` (stereo, 2 × bytesPerSample).
 * The assertion: `packerBpf == realizedBpf`. This is the exact Arm-2 concordance the pacing
 * loop assumes when computing `byteCount = packed.frameCount × bytesPerFrame`.
 *
 * When [narrowingSpecFor] is used, this can only misfire if the HAL realizes an integer
 * depth that maps to a different [HereticalPcmSpec] than the one the factory selected (i.e.
 * a HAL firmware inconsistency between `ENCODING_*` and the actual bpf). Still possible in
 * theory — honest-deny is the correct response.
 *
 * ## Contract
 *
 * - `shouldAbort = isArmTwo && realizedBpf != packerBpf`.
 * - On NO abort → returns `(false, false, false)`; neither close lambda is invoked.
 * - On abort → runs the **two-close** cleanup (matching the Arm-0 pattern in
 *   [resolveArmZeroByteGeometry]: close the outer float-source chain AND the resampler
 *   inner chain) then returns `(true, true, true)`. Each close is independently guarded.
 *
 * ## Leak note (Arm-2 abort before session construction)
 *
 * Arm-2 abort happens BEFORE session construction (the session's `sessionSource`/
 * `resamplerInnerChain` field never exists on abort). The caller must close
 * [resamplerInnerChain] here (via [closeInnerChain]) — the session cannot do it.
 * This mirrors the Arm-0 abort exactly (two-close at the
 * abort site, not deferred to the session).
 *
 * The caller retains ownership of the AAudio sink close, wake-lock release, and the
 * [PenitentDecision.Aborted] return — those touch Android objects and stay at the call site.
 *
 * Pure function — no Log, no Android side effects, JVM-testable.
 *
 * @param isArmTwo true when the effective session arm is Arm 2 (`readFloat=true, writeFloat=false`).
 * @param packerBpf the packer's bytes-per-frame: `narrowingPlan.targetSpec.bytesPerFrame()`.
 *   Pass 0 (or any value) when [isArmTwo] is false — the assertion is not evaluated.
 * @param realizedBpf the HAL's reported bytes-per-frame from [RealizedFormat.bytesPerFrame].
 * @param closeFloatSource lambda closing the outer float-source chain (the top of [commitChain]).
 * @param closeInnerChain lambda closing the resampler inner chain ([sourceResult.resamplerInnerChain]).
 */
internal fun resolveArmTwoByteGeometry(
    isArmTwo: Boolean,
    packerBpf: Int,
    realizedBpf: Int,
    closeFloatSource: () -> Unit,
    closeInnerChain: () -> Unit,
): ArmTwoByteGeometryResult {
    val shouldAbort = isArmTwo && realizedBpf != packerBpf
    if (!shouldAbort) {
        return ArmTwoByteGeometryResult(
            shouldAbort       = false,
            floatSourceClosed = false,
            innerChainClosed  = false,
        )
    }
    // Two-close: outer float-source chain THEN resampler inner chain (mirrors the Arm-0 abort
    // pattern in resolveArmZeroByteGeometry). Each close is independently guarded.
    try { closeFloatSource() } catch (_: Throwable) {}
    try { closeInnerChain() } catch (_: Throwable) {}
    return ArmTwoByteGeometryResult(
        shouldAbort       = true,
        floatSourceClosed = true,
        innerChainClosed  = true,
    )
}

/**
 * Divergence-diagnostic predicate: true when the HAL realized a rate that differs from the
 * requested (resampler output) rate, and passthrough is not effective.
 *
 * This function is a **diagnostic predicate
 * only** — it gates no mutation. The resampler is born at the realized rate via
 * [HereticalSessionFactory.buildOutputChain], so no retarget is needed.
 * The predicate is retained for the divergence log at COMMIT (confirming Example-F detection)
 * and as the build-target-correctness witness exercised by [RealizedConcordResamplerTest].
 *
 * ## What it compares
 *
 * Compares the realized rate to the REQUESTED rate — the resampler's fixed `outputRateHz`,
 * which equals `tryAAudio.request.sampleRateHz` — NOT the decoded source rate. For a decimated
 * source like DSD the decoded source rate (e.g. 352.8 kHz) LEGITIMATELY differs from the final
 * requested/output rate (e.g. 48 kHz); the resampler is built to bridge exactly that. Comparing
 * against the decoded source rate would fire spuriously for DSD and offer
 * the realized rate as a new INPUT rate equal to `outputRateHz`, which would drive `reconfigure()` into
 * BYPASS mode and DESTROY the 352.8k→48k resampler — raw 352.8 kHz would then be read as 48 kHz, i.e.
 * white-noise static.
 *
 * The requested rate IS the resampler's `outputRateHz` — both are the SELECTING `format.sampleRateHz`
 * (`tryAAudio.request.sampleRateHz`), and the resampler is constructed with `outputRateHz = format.sampleRateHz`.
 * So this compares the realized rate against the resampler's OUTPUT TARGET: it fires only when the HAL
 * realized something other than what the resampler is configured to deliver (genuine Example-F divergence).
 *
 * Pure function — exercised directly by a unit test (no re-modelled predicate; the
 * factory COMMIT calls this for the divergence log).
 */
internal fun shouldRetargetResamplerAtCommit(
    realizedRateHz: Int,
    requestedRateHz: Int,
    effectivePassthrough: Boolean,
): Boolean = !effectivePassthrough && realizedRateHz != requestedRateHz

/**
 * Pure function for the
 * "passthrough blocked by gain only" COMMIT-time signal. Package-level so it is directly
 * JVM-testable without a live [HereticalSessionFactory] instance (no re-modelled
 * predicate; the factory calls THIS function; the test calls THIS function).
 *
 * Returns `true` when the session landed on the float arm SOLELY because [rgActive] is
 * `true` — i.e. every other passthrough-eligibility condition holds simultaneously:
 *
 *  1. The session was NOT confirmed as passthrough ([effectivePassthrough] is false — the
 *     conjunction below is the reason for disconfirm, not a structural one).
 *  2. [rgActive] is `true` — ReplayGain is active for this track (`commitRg.active`).
 *  3. DSP is not active ([dspActive] is false).
 *  4. The SinkSelector pre-qualified this session for passthrough ([selectorPassthrough]
 *     — `tryAAudio.passthrough`).
 *  5. The decoder is integer-eligible ([isIntegerEligibleDecoder] —
 *     `sourceResult.isIntegerEligibleDecoder`).
 *  6. The source is stereo ([decodedChannelCount] == 2).
 *  7. The HAL realized the decoded source rate ([realizedSampleRateHz] == [decodedSampleRateHz]).
 *  8. The HAL realized an integer format ([realizedIsIntegerFormat] — `confirm.realizedIsIntegerFormat`).
 *  9. Byte-geometry matched ([realizedBpf] == [sourceBpf] — `confirm.sourceBpf`).
 *
 * Condition 2 is the sole FAILING condition; conditions 1 + 3–9 all hold. When this flag is
 * `true` and the listener subsequently disables RG, [HereticalPipeline.refreshGain] will launch
 * a restore-rebuild back to the integer-passthrough arm.
 *
 * Returns `false` when [effectivePassthrough] is `true` (already on the integer arm — no
 * restore needed) or when the float arm is required for structural reasons independent of RG
 * (resampling, DSP active, mono source, codec ineligible, depth/format mismatch). In those
 * cases disabling RG would NOT restore passthrough — a rebuild would simply re-land on the
 * float arm at the cost of an audible gap.
 *
 * ## Relationship to [confirmPenitentPassthrough]
 *
 * [confirmPenitentPassthrough] is the COMMIT gate that returns `confirmed=true` only when ALL
 * conditions 4–9 hold AND `!rgActive`. This function's conditions 4–9 are the same structural
 * sub-expression — they jointly prove "every passthrough eligibility condition except RG holds."
 * Condition 3 (`!dspActive`) is an ADDITIONAL conservative guard present only here and NOT in
 * [confirmPenitentPassthrough]; it is redundant (DSP-active forces `selectorPassthrough=false`,
 * so condition 4 already excludes it) but stated explicitly for clarity.
 * They are stated separately here (using the post-[confirmPenitentPassthrough] derived values
 * `realizedIsIntegerFormat` and `sourceBpf` from [PassthroughConfirmResult]) to avoid
 * re-constructing a [PassthroughConfirmInputs] and re-invoking the gate a second time at the
 * call site. A comment cross-reference at the call site in [HereticalSessionFactory.createForPenitent]
 * keeps the two in lockstep for future editors.
 *
 * Pure function — no Log, no Android side effects, JVM-testable.
 * Covered by `FaithfulGainRebuildDecisionTest`.
 */
internal fun computePenitentPassthroughBlockedByGainOnly(
    effectivePassthrough: Boolean,
    rgActive: Boolean,
    dspActive: Boolean,
    selectorPassthrough: Boolean,
    isIntegerEligibleDecoder: Boolean,
    decodedChannelCount: Int,
    realizedSampleRateHz: Int,
    decodedSampleRateHz: Int,
    realizedIsIntegerFormat: Boolean,
    realizedBpf: Int,
    sourceBpf: Int,
): Boolean = !effectivePassthrough &&
    rgActive &&
    !dspActive &&
    selectorPassthrough &&
    isIntegerEligibleDecoder &&
    decodedChannelCount == 2 &&
    realizedSampleRateHz == decodedSampleRateHz &&
    realizedIsIntegerFormat &&
    realizedBpf == sourceBpf
