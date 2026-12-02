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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import kotlin.math.ceil

/**
 * Resamples an impulse response from one sample rate to another at IR load
 * time. Pure init-time use — never called from the audio thread.
 *
 * The interface exists so [ConvolverIrLoader] can be unit-tested with a
 * fake implementation that doesn't require the native resampler library.
 * Production binds to [NativeIrResampleDispatcher] which delegates to the
 * native resampler cascade, in its minimum-phase mode, via [NativeResamplerBridge].
 */
internal interface IrResampleDispatcher {

    /**
     * Resample [samples] from [sourceRate] to [targetRate].
     *
     * @param samples Interleaved float32 input. Length must be
     *   `inputFrames * channels`.
     * @param channels 1 (mono) or 2 (stereo).
     * @param sourceRate Input sample rate. Must be > 0.
     * @param targetRate Output sample rate. Must be > 0. May equal
     *   [sourceRate], in which case the implementation should return a
     *   trivial copy (or even the same array — callers must not assume
     *   identity-vs-copy semantics).
     * @return Interleaved float32 output, length `outputFrames * channels`,
     *   or null on resampler failure (allocation, native error, etc). It may be
     *   the LEADING portion of the whole-IR resample only: at least
     *   min([ceiling] of the target rate, whole yield) frames, those frames exactly
     *   the whole-IR resample's (the loader keeps no more than the ceiling).
     *   A resampled kernel is scaled by source/target, so its tap sum (its in-band
     *   gain) is the file's; the equal-rate copy is never scaled.
     */
    fun resample(
        samples: FloatArray,
        channels: Int,
        sourceRate: Int,
        targetRate: Int,
    ): FloatArray?
}

/**
 * Production [IrResampleDispatcher] backed by the native
 * resampler cascade in [ResamplerFilterMode.MINIMUM_PHASE] mode (every stage
 * minimum phase, no leading trim).
 *
 * **Why MINIMUM_PHASE for IRs:** linear-phase resamplers (Mathematical,
 * Brickwall) introduce pre-ringing on transients, which is exactly the
 * worst-case input for an impulse response — IRs almost always have a
 * sharp leading transient. In minimum phase no energy precedes the onset
 * above 1e-12 of the peak (measured: ResamplerI9TimeAlignment); the ringing
 * follows the transient instead. Apodizing has the same minimum-phase
 * property with a relaxed passband edge.
 *
 * **Resampler usage pattern (one-shot, init-time):**
 * 1. Describe the conversion and take the leading input frames whose output
 *    reaches the room's [ceiling] at the target rate ([irInputCapFrames]; the
 *    whole IR when it is shorter). The loader keeps no more than the ceiling
 *    frames, so a long IR at an extreme ratio is never refused for its size.
 * 2. Create a fresh resampler handle for the rate pair.
 * 3. Call `nativeProcess` with those frames in one call, into room sized for
 *    their whole yield ([irOutputRoomFrames]); the cascade refuses input it has
 *    no room to emit for and counts it in droppedFrames, so the room is the
 *    contract, not an estimate.
 * 4. Call `nativeFlush` to drain the tail.
 * 5. Scale the result by source/target: the resampler preserves a signal's level, an IR is a kernel,
 *    and the scale returns its tap sum to the file's.
 * 6. Destroy the handle (in the `finally`, after the scale).
 *
 * Audio thread is uninvolved. Single-shot, allocates and frees a handle per
 * call. IR loads are rare so per-call setup overhead is
 * irrelevant.
 */
internal class NativeIrResampleDispatcher : IrResampleDispatcher {

    init {
        NativeResamplerBridge.ensureLoaded()
    }

    override fun resample(
        samples: FloatArray,
        channels: Int,
        sourceRate: Int,
        targetRate: Int,
    ): FloatArray? {
        require(channels in 1..2) { "channels must be 1 or 2: $channels" }
        require(sourceRate > 0 && targetRate > 0) {
            "rates must be positive: $sourceRate -> $targetRate"
        }
        require(samples.size % channels == 0) {
            "samples.size=${samples.size} not divisible by channels=$channels"
        }

        if (sourceRate == targetRate) return samples.copyOf()

        val inputFrames = samples.size / channels
        val mode = ResamplerFilterMode.MINIMUM_PHASE.nativeValue
        // The cap's two figures are the cascade's own (describe v3). A description that is not ok is one create refuses
        // too (one predicate); an ABSENT description (a Kotlin/.so layout mismatch, which create alone would not refuse)
        // is refused here as well: no cap can be computed without it.
        val description = NativeResamplerBridge.describe(sourceRate, targetRate, mode, channels)
        if (description == null || description.status != 0) return null
        // A non-finite figure bounds nothing: the description is refused, never read as 0.
        if (!description.spanSourceFrames.isFinite() || !description.blockLatencySourceFrames.isFinite()) {
            android.util.Log.w(
                "IrResampleDispatcher",
                "IR resample $sourceRate -> $targetRate Hz refused: the description's span " +
                    "(${description.spanSourceFrames}) or block latency (${description.blockLatencySourceFrames}) " +
                    "is not finite",
            )
            return null
        }
        // Only the leading frames whose output reaches the room's ceiling are fed (the whole IR when it is shorter): output
        // frames [0, ceiling) are those of the whole-IR call, and the loader keeps no more, so no IR is refused for its size.
        val fedFrames = minOf(
            inputFrames.toLong(),
            irInputCapFrames(
                sourceRate, targetRate,
                description.spanSourceFrames, description.blockLatencySourceFrames,
                ceiling(targetRate),
            ),
        ).toInt()
        // Room for the fed frames in one call: their exact yield ceil(frames * P / Q) (the cascade's total is exact, I2;
        // minimum phase trims nothing, so no look-ahead term) plus IR_RING_SLACK_FRAMES, the 16,384-frame FLOOR of the
        // cascade's per-pair ring slack (resampler_cascade.h). The room covers the whole yield; input whose output finds
        // no room is refused and counted in droppedFrames.
        val outputFramesEstimate = irOutputRoomFrames(fedFrames, sourceRate, targetRate)
        val output = FloatArray(outputFramesEstimate * channels)

        val handle = NativeResamplerBridge.nativeCreate(sourceRate, targetRate, channels, mode)
        if (handle == 0L) return null

        try {
            val processed = NativeResamplerBridge.nativeProcess(
                handle,
                samples, fedFrames,
                output, outputFramesEstimate,
            )
            // Drain the tail into the remaining buffer space.
            val flushScratch = FloatArray((outputFramesEstimate - processed) * channels)
            val flushed = if (flushScratch.isNotEmpty()) {
                NativeResamplerBridge.nativeFlush(
                    handle,
                    flushScratch, outputFramesEstimate - processed,
                )
            } else {
                0
            }
            // Concatenate processed + flushed into a tightly-sized result.
            val totalFrames = processed + flushed
            if (totalFrames <= 0) return null
            val result = FloatArray(totalFrames * channels)
            System.arraycopy(output, 0, result, 0, processed * channels)
            if (flushed > 0) {
                System.arraycopy(
                    flushScratch, 0,
                    result, processed * channels,
                    flushed * channels,
                )
            }
            // Convention: a resampled kernel is scaled by source/target, so its tap sum (its in-band gain) is the file's.
            // The resampler preserves a signal's level, so a kernel's tap sum rises by target/source; this scale returns it to the file's.
            val scale = sourceRate.toFloat() / targetRate
            for (i in result.indices) result[i] *= scale
            return result
        } finally {
            NativeResamplerBridge.nativeDestroy(handle)
        }
    }
}

/** The FLOOR of the cascade's per-pair ring slack, in frames (resampler_cascade.h: the slack is a formula of the pair; this is its minimum). */
private const val IR_RING_SLACK_FRAMES = 16_384L

/**
 * Output room for one call of [inputFrames] frames: the exact yield ceil(inputFrames * P / Q) (minimum phase has no
 * leading trim, so the output is exactly that) plus the cascade's ring slack. [irReducedRatio] is the one P/Q reduction.
 */
internal fun irOutputRoomFrames(inputFrames: Int, sourceRate: Int, targetRate: Int): Int =
    (irYieldFrames(inputFrames, sourceRate, targetRate) + IR_RING_SLACK_FRAMES).toInt()

/** The hard top of the room's tap ceiling (the native `kMaxRoomTaps`), reached at every session rate up to 384 kHz. */
internal const val ROOM_TAPS_TOP = 131_072

/**
 * The room convolver's tap ceiling at a session rate: min([ROOM_TAPS_TOP], floor(65,536 * 768,000 / rateHz)), in 64-bit
 * integer arithmetic, rounded down. The anchor is the cost of 65,536 taps at 768 kHz: rounding down means no admitted rate
 * costs more per chunk than that; the clamp holds a low rate at 131,072 instead of letting the ceiling run on. The ONE
 * ceiling function: every cut site in this lane reads it. [rateHz] must be positive.
 */
internal fun ceiling(rateHz: Int): Int {
    require(rateHz > 0) { "rateHz must be positive: $rateHz" }
    return minOf(ROOM_TAPS_TOP.toLong(), 65_536L * 768_000L / rateHz).toInt()
}

/** The exact yield ceil(inputFrames * P / Q) of [inputFrames] frames for the rate pair. */
internal fun irYieldFrames(inputFrames: Int, sourceRate: Int, targetRate: Int): Long {
    val (p, q) = irReducedRatio(sourceRate, targetRate)
    return (inputFrames.toLong() * p + q - 1) / q
}

/**
 * The leading input frames per channel a minimum-phase IR resample is fed so that its output frames [0, ceilingTaps) are
 * exactly the whole-IR call's: ceil(ceilingTaps * Q / P) + ceil([spanSourceFrames]) + ceil([blockLatencySourceFrames]),
 * the two figures in source frames from the cascade's description (describe v3 slots [14] and [5]). The caller feeds
 * min(this, the IR's frames).
 *
 * Why it suffices. Every minimum-phase stage is causal with no trim (delayIn 0): a polyphase stage's output k reads its
 * input up to index floor(k * q / p) and no later; an overlap-save stage computes each block's outputs from the block's
 * whole input window, so its output m reads input up to floor(m / p) + Bi - 1 (Bi its input frames per block). Chained
 * back from output ceilingTaps - 1, in source frames, the last input read is at most (ceilingTaps - 1) * Q / P plus the sum
 * over the overlap-save stages of (Bi - 1) * src / rateIn, which is below ceilingTaps * Q / P + [blockLatencySourceFrames]
 * (the sum of Bi * src / rateIn). Every input those outputs read is therefore an IR frame, never the flush's zero
 * padding, and the cap's own yield is at least ceilingTaps. The span term is margin: it bounds any leading trim (a
 * stage's delay never exceeds its span) and the rounding of the two doubles.
 *
 * Saturating: a figure past Long.MAX_VALUE (Kotlin's Double-to-Long conversion saturates there) or a sum past it
 * yields Long.MAX_VALUE, never a wrapped negative; NaN is likewise unbounded (the dispatcher refuses a non-finite
 * figure before it gets here). A negative figure counts as 0.
 */
internal fun irInputCapFrames(
    sourceRate: Int,
    targetRate: Int,
    spanSourceFrames: Double,
    blockLatencySourceFrames: Double,
    ceilingTaps: Int,
): Long {
    val (p, q) = irReducedRatio(sourceRate, targetRate)
    val outputSide = (ceilingTaps.toLong() * q + p - 1) / p
    return saturatingAdd(saturatingAdd(outputSide, ceilFrames(spanSourceFrames)), ceilFrames(blockLatencySourceFrames))
}

private fun ceilFrames(sourceFrames: Double): Long =
    if (sourceFrames.isNaN()) Long.MAX_VALUE else ceil(sourceFrames).toLong().coerceAtLeast(0L)

/** a + b for non-negative a and b, held at Long.MAX_VALUE instead of wrapping. */
private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

/** The rate pair reduced to P / Q = targetRate / sourceRate in lowest terms, as (P, Q). */
private fun irReducedRatio(sourceRate: Int, targetRate: Int): Pair<Long, Long> {
    var x = sourceRate
    var y = targetRate
    while (y != 0) { val t = x % y; x = y; y = t }
    return (targetRate / x).toLong() to (sourceRate / x).toLong()
}
