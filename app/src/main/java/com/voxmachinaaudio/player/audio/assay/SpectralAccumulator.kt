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

package com.voxmachinaaudio.player.audio.assay

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max

/**
 * Streaming windowed-FFT spectral accumulator — feeds [AssayResult]'s
 * Tier-2 effective-bandwidth / spectral-edge / noise-floor fields.
 *
 * **EI1/EI9 preservation.** This accumulator does **not** buffer the whole
 * track and run one unthrottled post-pass. It is fed the *same* interleaved
 * chunks [AssayMetricsAccumulator] already receives inside
 * [AssayDecodeDriver]'s throttled decode loop (bounded ~80ms slices +
 * a yield between slices — see [AssayDecodeDriver] KDoc). Each call to
 * [accumulate] drains **at most [maxWindowsPerAccumulateCall] FFT windows**,
 * even if more are pending. [maxWindowsPerAccumulateCall] is computed **once
 * at construction, scaled to [sampleRateHz]** — not a fixed constant — so a
 * normal ~80ms slice always drains fully regardless of sample rate (a fixed
 * cap sized for 44.1kHz would under-drain a 384kHz slice, which completes
 * ~15 windows' worth of hops in the same ~80ms:
 * a fixed cap of 4 left the ring backlog growing monotonically across
 * a hi-res track, deferring the whole track's FFT work to [finish]'s drain).
 * The cap still bounds a single call that is handed an unusually large
 * burst of samples (many slices' worth at once) — draining all of them
 * back-to-back in one un-yielded burst would erode the throttle
 * discipline's per-slice cost bound independent of how small a *normal*
 * slice is. Surplus windows beyond a pathological single-call burst stay in
 * the internal ring buffer (already a cross-call structure) and drain on
 * the *next* [accumulate] call — total windows processed over the life of
 * the stream is unchanged; only the burst shape per call is bounded. No
 * separate unthrottled pass is added; the (now rate-scaled) FFT cost rides
 * inside the existing throttle discipline slice-by-slice.
 *
 * **Windowing.** Overlapping Hann windows (50% overlap, i.e. hop = N/2) —
 * standard practice for spectral analysis: reduces spectral leakage
 * (Hann taper) while overlap keeps energy that straddles a window boundary
 * from being under-counted (a rectangular non-overlapped window can miss a
 * transient that falls near a boundary).
 *
 * **Accumulation across the whole track.** Per-bin magnitude is accumulated
 * as a running **maximum** (not average) across every window — the
 * effective-bandwidth/spectral-edge claim is existential-per-bin
 * ("this frequency has energy above the floor somewhere in the track"),
 * consistent with the doctrinal spine's presence/absence rule (EI3 lineage):
 * presence is provable from one witnessed instance; a bin the whole track
 * never exceeds the floor supports the absence conclusion only once every
 * window has been folded in (i.e. only after the caller calls [finish] on
 * the completed stream).
 *
 * Left channel only for spectral analysis when stereo (matches the
 * time-domain accumulator's stereo-only special casing elsewhere in this
 * package) — averaging L+R would risk phase cancellation masking real
 * high-frequency content; taking the max across channels would double the
 * per-window FFT cost for no doctrinal gain (a spectral-edge claim about
 * "the file" is satisfied by the more energetic/representative channel;
 * true per-channel divergence is a channel-balance question the Assay does
 * not currently claim to answer). Mono sources use channel 0 directly.
 */
internal class SpectralAccumulator(
    private val channelCount: Int,
    private val sampleRateHz: Int,
    /** FFT window length, must be a power of 2. 4096 at typical 44.1-48kHz
     *  rates gives ~10-11 Hz bin resolution — enough to resolve a brick-wall
     *  edge without excessive per-window cost. Scaled up for higher sample
     *  rates by the caller if desired; default suits the accumulator's needs. */
    private val windowSize: Int = DEFAULT_WINDOW_SIZE,
) {
    init {
        require(channelCount >= 1) { "channelCount must be >= 1" }
        require(sampleRateHz > 0) { "sampleRateHz must be > 0" }
        require(windowSize >= 32 && (windowSize and (windowSize - 1)) == 0) {
            "windowSize must be a power of 2 >= 32, was $windowSize"
        }
    }

    private val fft = KotlinRealFft(windowSize)
    private val hopSize = windowSize / 2

    /**
     * Per-[accumulate] drain cap, scaled to [sampleRateHz] so a *normal*
     * throttled slice ([AssayDecodeDriver]'s ~80ms) always drains fully —
     * steady-state ring backlog stays ~0 at every rate — while a single call
     * handed a pathologically large burst (many slices' worth of samples at
     * once) still has its FFT work spread across calls rather than drained
     * in one un-yielded burst.
     *
     * Formula: `ceil(sliceFrames / hopSize)`, `sliceFrames = sampleRateHz *
     * SLICE_MS_APPROX / 1000` — mirrors [AssayDecodeDriver]'s actual slice
     * sizing (`SLICE_MS = 80`) so the cap matches production, not a guess.
     * A `+1` margin absorbs normal slice-to-slice jitter (a slice landing a
     * few frames over the nominal 80ms, or a partial window carried from the
     * previous call) so a normal slice never leaves a persistent backlog.
     *
     * At 44.1kHz: sliceFrames=3528, hopSize=2048 → ceil(3528/2048)+1 = 3.
     * At 192kHz: sliceFrames=15360, hopSize=2048 → ceil(15360/2048)+1 = 9.
     * At 384kHz: sliceFrames=30720, hopSize=2048 → ceil(30720/2048)+1 = 16.
     * (A fixed cap of 4 could not drain
     * a hi-res slice, so the ring backlog grew every slice across the whole
     * track instead of staying flat.)
     */
    private val maxWindowsPerAccumulateCall: Int = run {
        val sliceFrames = sampleRateHz.toLong() * SLICE_MS_APPROX / 1000L
        val windowsPerSlice = (sliceFrames + hopSize - 1) / hopSize // ceil
        max(1, (windowsPerSlice + 1).toInt()) // +1 margin against jitter
    }

    // Precomputed Hann window coefficients.
    private val hann = DoubleArray(windowSize) { i ->
        0.5 - 0.5 * cos(2.0 * PI * i / (windowSize - 1))
    }

    // Ring accumulation buffer — holds not-yet-windowed samples (channel-0
    // only, downmixed-free single-channel stream per the class KDoc).
    //
    // Primitive DoubleArray-backed circular buffer, NOT an
    // ArrayDeque<Double> — the boxed-Double deque was autoboxing every
    // single sample (~15-30k boxed Doubles per slice at hi-res sample
    // rates), pure GC-pressure churn with no correctness benefit. Initial
    // capacity is windowSize + hopSize: large enough to hold a full window
    // plus one extra hop's worth of surplus samples carried over when a
    // single accumulate() call completes more windows than the per-call cap
    // (maxWindowsPerAccumulateCall) allows draining immediately. Grows
    // (doubling) only if that bound is ever exceeded in practice — not
    // expected given the cap discipline (which is now itself scaled to
    // sampleRateHz so a normal slice always fully drains), but correctness
    // over a capacity assumption if a future caller feeds unusually large
    // chunks.
    private var ring = DoubleArray(windowSize + hopSize)
    private var ringHead = 0 // index of the oldest buffered sample
    private var ringSize = 0 // number of buffered samples currently held

    private fun ringPush(sample: Double) {
        if (ringSize == ring.size) growRing()
        val tail = (ringHead + ringSize) % ring.size
        ring[tail] = sample
        ringSize++
    }

    private fun growRing() {
        val newRing = DoubleArray(ring.size * 2)
        for (i in 0 until ringSize) newRing[i] = ring[(ringHead + i) % ring.size]
        ring = newRing
        ringHead = 0
    }

    private fun ringGet(index: Int): Double = ring[(ringHead + index) % ring.size]

    private fun ringDropFirst(count: Int) {
        ringHead = (ringHead + count) % ring.size
        ringSize -= count
    }

    // Reused per-window scratch — hoisted out of the per-window path so the
    // (now-capped) burst of FFT windows drained in one accumulate() call
    // does not allocate a fresh windowed-sample array per window.
    private val windowedScratch = DoubleArray(windowSize)
    private val powerScratch = DoubleArray(windowSize / 2 + 1)

    // Running max POWER (re²+im², linear) per bin (bins 0..windowSize/2).
    // Power, not magnitude: the per-window sqrt is deferred out of the hot
    // loop entirely and folded into finish()'s single dB conversion. Since
    // max(√a,√b)=√max(a,b), the max of powers preserves identical ordering,
    // so the measurement is byte-equivalent while ~n/2 sqrts per window are
    // eliminated across thousands of windows (see KotlinRealFft.powerSpectrumInto).
    private val maxPower = DoubleArray(windowSize / 2 + 1)
    private var anyWindowProcessed = false

    /** Windows drained by the most recent [accumulate] call — exposed
     *  `internal` purely so [SpectralAccumulatorTest] can directly assert
     *  the per-call drain cap holds ([maxWindowsPerAccumulateCall]) and that
     *  the ring backlog ([ringSizeForTest]) stays bounded across a hi-res
     *  slice sequence, rather than only inferring it indirectly from
     *  downstream correctness. Not read by any production caller. */
    internal var lastAccumulateWindowsDrained: Int = 0
        private set

    /** Current ring backlog (buffered-but-not-yet-windowed sample count) —
     *  exposed `internal` purely as a [SpectralAccumulatorTest] hook so the
     *  hi-res steady-state backlog-bound regression test can assert the
     *  backlog stays flat across many slices rather than growing
     *  monotonically. Not read by any production caller. */
    internal val ringSizeForTest: Int
        get() = ringSize

    /**
     * Fold one interleaved-float chunk into the spectral accumulator. Safe
     * to call repeatedly with successive chunks — internally buffers only
     * the (small, sub-window-length) remainder that hasn't yet formed a
     * complete window, plus any surplus windows this call didn't have
     * budget to drain (see [maxWindowsPerAccumulateCall]).
     */
    fun accumulate(interleaved: FloatArray, frameCount: Int) {
        if (frameCount <= 0) return
        val ch = channelCount
        for (frame in 0 until frameCount) {
            ringPush(interleaved[frame * ch].toDouble())
        }

        // Drain complete, hop-spaced windows — capped at
        // maxWindowsPerAccumulateCall per call (scaled to sampleRateHz at
        // construction) so a normal slice drains fully at every sample
        // rate, while a pathologically large single-call burst still can't
        // dump an un-yielded pile of FFT windows in one call. Any windows
        // beyond the cap stay buffered in the ring (which already carries
        // samples across calls) and drain on the next accumulate() call —
        // total windows processed over the stream's life is unchanged, only
        // the per-call burst shape is bounded.
        lastAccumulateWindowsDrained = drainWindows(maxWindows = maxWindowsPerAccumulateCall)
    }

    /** Drains at most [maxWindows] complete, hop-spaced windows from the
     *  ring into [maxMagnitude]. Returns the number actually drained. */
    private fun drainWindows(maxWindows: Int): Int {
        var drained = 0
        while (ringSize >= windowSize && drained < maxWindows) {
            for (i in 0 until windowSize) {
                windowedScratch[i] = ringGet(i) * hann[i]
            }
            fft.powerSpectrumInto(windowedScratch, powerScratch)
            for (k in powerScratch.indices) {
                if (powerScratch[k] > maxPower[k]) maxPower[k] = powerScratch[k]
            }
            anyWindowProcessed = true
            drained++

            // Advance by hop, dropping the consumed-and-passed samples.
            ringDropFirst(hopSize)
        }
        return drained
    }

    /**
     * Finalize into bandwidth/edge/noise-floor measurements. Call only
     * after the full decoded stream has been folded in (universal
     * "no energy above X" claims are only honest over the complete stream —
     * EI3/EI6 lineage).
     *
     * @param floorDbfs The absolute dBFS floor below which a bin is treated
     *   as "no energy" (named constant, see
     *   [SPECTRAL_FLOOR_DBFS]). Passed explicitly rather than hardcoded so
     *   tests can probe boundary behavior without recompiling the constant.
     */
    fun finish(floorDbfs: Double = SPECTRAL_FLOOR_DBFS): Result {
        // Drain any windows still sitting in the ring, uncapped — the
        // per-accumulate() cap (maxWindowsPerAccumulateCall) only bounds the
        // per-slice burst during the throttled decode loop; it relies on a
        // *subsequent* accumulate() call to drain carried-over surplus. The
        // stream's final slice has no such follow-up call, so without this
        // drain here, any windows still queued behind the cap at
        // end-of-stream would be silently dropped from the "no energy above
        // X" universal claim (EI3/EI6 lineage — an incomplete-stream
        // measurement is not honest).
        //
        // TRUE BOUND: because the
        // cap is now scaled to sampleRateHz (ceil(sliceFrames / hopSize) + 1
        // margin — see maxWindowsPerAccumulateCall), a normal per-slice
        // accumulate() call drains everything that slice generated, so the
        // ring's steady-state backlog stays ~0 across the whole track at
        // every sample rate. This drain therefore handles only the *last*
        // slice's residual (at most ~one slice's worth of windows) — NOT a
        // whole-track backlog. A fixed cap of 4 would be wrong here: a hi-res
        // slice (e.g. 384kHz, ~15 windows/slice) could never fully drain under it, so
        // the backlog would grow every slice across the entire track and an uncapped
        // drain would absorb the whole track's deferred FFT work in one
        // end-of-stream burst (~33,000 windows on a 4-minute 384kHz track). Here it is a one-time small
        // tail-drain, not a track-sized deferred burst. finish() remains a
        // one-time end-of-stream call, not a per-slice throttle point, so
        // draining the (genuinely small) remainder uncapped here does
        // not reopen EI9.
        drainWindows(maxWindows = Int.MAX_VALUE)

        if (!anyWindowProcessed) {
            return Result(effectiveBandwidthHz = null, spectralEdgeHz = null, noiseFloorDbfs = null)
        }

        // Normalize: a full-scale sinusoid windowed by Hann and summed via
        // FFT yields a peak bin magnitude of windowSize/4 (coherent gain of
        // the Hann window is 0.5, and this radix-2 FFT is unnormalized so a
        // length-N transform of a length-N signal has forward gain N). We now
        // accumulate POWER (magnitude²), so normalize against the reference
        // *power* (ref²) and convert with 10·log10 — arithmetically identical
        // to 20·log10(magnitude/ref), with the per-window sqrt eliminated
        val fullScaleBinMagnitude = windowSize / 4.0
        val ref = max(fullScaleBinMagnitude, MIN_REF_MAGNITUDE)
        val refPower = ref * ref

        // power (linear) → dBFS, clamped to the same −240 dB floor the prior
        // magnitude path used (MIN_POWER_FOR_DB == MIN_LINEAR_FOR_DB²).
        fun powerToDbfs(power: Double): Double =
            10.0 * log10(max(power / refPower, MIN_POWER_FOR_DB))

        var topBinAboveFloor = -1
        for (k in maxPower.indices) {
            if (powerToDbfs(maxPower[k]) > floorDbfs) topBinAboveFloor = k
        }

        val binHz = sampleRateHz.toDouble() / windowSize
        val edgeHz = if (topBinAboveFloor >= 0) topBinAboveFloor * binHz else null

        // Noise floor: mean dBFS of the bins that never exceeded the
        // spectral floor (the "quiet" bins) — a simple, honest floor
        // estimate. If every bin exceeded the floor (full-band, loud
        // content), fall back to the mean of the bottom decile of bins by
        // power, which still characterizes "the quietest part of the
        // spectrum" without claiming a specific silent region exists.
        val quietBinDbs = maxPower.indices
            .map { k -> powerToDbfs(maxPower[k]) }
            .filter { it <= floorDbfs }
        val noiseFloor = if (quietBinDbs.isNotEmpty()) {
            quietBinDbs.average()
        } else {
            val sorted = maxPower.map { p -> powerToDbfs(p) }.sorted()
            val decileCount = max(1, sorted.size / 10)
            sorted.take(decileCount).average()
        }

        return Result(
            effectiveBandwidthHz = edgeHz,
            spectralEdgeHz = edgeHz,
            noiseFloorDbfs = noiseFloor,
        )
    }

    /** Bandwidth/edge/noise-floor triple. Bandwidth and edge are currently
     *  the same measurement (top frequency with energy above the floor);
     *  kept as separate named fields because the data table
     *  lists them as separate data with distinct row copy — a future gate
     *  may refine edge to also carry sharpness (rolloff slope) distinctly
     *  from the bandwidth cutoff itself. Not built here (out of the
     *  named scope: "spectral edge + sharpness" sharpness figure is left
     *  for a future extension; the frequency measurement is what EI7 gates). */
    data class Result(
        val effectiveBandwidthHz: Double?,
        val spectralEdgeHz: Double?,
        val noiseFloorDbfs: Double?,
    )

    companion object {
        const val DEFAULT_WINDOW_SIZE = 4096

        /**
         * Empty-band floor: **-130 dBFS**.
         *
         * **EI6 open-validation note (load-bearing — do not
         * remove without understanding why):** this value is
         * RULED but EI6 "cannot fully close until -130 is validated on real
         * hi-res material" — a genuine 24-bit master's noise floor must sit
         * below -130 dBFS, or this floor would false-flag real content as
         * band-limited. This is a code-level marker of that open validation
         * step, not a substitute for it. The floor value must always be
         * surfaced to the eventual (i) dialog copy, never hidden
         * behind an opaque "no energy above X" claim.
         */
        const val SPECTRAL_FLOOR_DBFS = -130.0

        /**
         * Approximate throttled-slice size, in milliseconds of audio, used
         * only to *size* [maxWindowsPerAccumulateCall] at construction —
         * mirrors [AssayDecodeDriver]'s actual `SLICE_MS = 80` production
         * constant so the per-instance cap matches the real slice sizing
         * driving [accumulate] calls, not a guess. Not itself a throttle
         * point (the actual throttle timing lives in [AssayDecodeDriver]);
         * this is a sizing input only. Kept as a small approximate constant
         * rather than threading the driver's literal value through the
         * constructor — [SpectralAccumulator] has no other dependency on
         * [AssayDecodeDriver] and doesn't need one; the two are kept in
         * sync by convention (both are production constants
         * documented against each other) and by the hi-res backlog-bound
         * regression test in [SpectralAccumulatorTest], which would fail if
         * the two drifted far enough apart to matter.
         */
        const val SLICE_MS_APPROX = 80L

        private const val MIN_LINEAR_FOR_DB = 1.0e-12
        private const val MIN_REF_MAGNITUDE = 1.0e-9

        /** Power-domain equivalent of [MIN_LINEAR_FOR_DB]: the running-max
         *  accumulator now holds power (magnitude²), so the dB clamp floor is
         *  squared too — `10·log10(1e-24) == 20·log10(1e-12) == −240 dB`, the
         *  same floor the prior magnitude path used. */
        private const val MIN_POWER_FOR_DB = MIN_LINEAR_FOR_DB * MIN_LINEAR_FOR_DB
    }
}
