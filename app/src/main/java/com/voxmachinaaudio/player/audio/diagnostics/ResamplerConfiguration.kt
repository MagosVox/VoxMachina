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

import android.util.Log
import com.voxmachinaaudio.player.audio.NativeResamplerBridge
import com.voxmachinaaudio.player.audio.ResamplerDescription
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import java.util.concurrent.ConcurrentHashMap

/** One stage of the running cascade, as the native layer built it (kinds: 0 halfband up, 1 halfband down, 2 poly, 3 dft lowpass, 4 dft x2, 5 dft xN: the post-dft x2^k stage). */
data class ResamplerStageInfo(
    val kind: Int,
    val p: Int,
    val q: Int,
    val rateInHz: Int,
    val rateOutHz: Int,
    val taps: Int,
    val block: Int,
    val tapsPerPhase: Int,
    /** The stage's cutoff as designed (fraction of its Nyquist), 0 when the stage has none. */
    val cut: Double,
    /** The Kaiser beta of the stage's window, 0 when none. */
    val beta: Double,
    /** The stage's delay in its own input samples. */
    val delayInSamples: Double,
    /** The stage's engine: 0 symmetric halfband, 1 dense polyphase, 2 overlap-save FFT, 3 pure decimator. */
    val engine: Int = 0,
)

/**
 * Immutable configuration of the active resampler.
 * Null in PlaybackDiagnostics if no resampling is required.
 *
 * Carried in the static snapshot tier. Every figure is DERIVED from the built resampler's description
 * ([ResamplerConfiguration.of]); no literal of the retired kernel survives. [filterMode] is the mode that RUNS, not the
 * one the listener has selected (the two differ only after a refused offer, and the published state names the
 * divergence: see the ViewModel's `resamplerModeDivergence`).
 *
 * [tapCount] is the sum of the stages' taps (the only scalar a surface reads); everything else is in [stages].
 */
data class ResamplerConfiguration(
    val mode: ResampleMode,
    val sourceRateHz: Int,
    val targetRateHz: Int,
    /** The RUNNING Iron Furnace filter mode name. "MATHEMATICAL", "BRICKWALL", etc. */
    val filterMode: String = "MATHEMATICAL",
    /** The built cascade's stages in signal order; empty when the description is unavailable. */
    val stages: List<ResamplerStageInfo> = emptyList(),
    /** Group delay of the cascade in SOURCE frames (0 when the description is unavailable). */
    val groupDelaySourceFrames: Double = 0.0,
    /** Block latency of the cascade in SOURCE frames. */
    val blockLatencySourceFrames: Double = 0.0,
    /** Group delay in milliseconds at the source rate. */
    val groupDelayMs: Double = 0.0,
    /** Block latency in milliseconds at the source rate. */
    val blockLatencyMs: Double = 0.0,
    /** The exact ratio target/source in lowest terms, P/Q (0/0 when unavailable). */
    val ratioP: Int = 0,
    val ratioQ: Int = 0,
    /** True when the numbers above came from the native description; false when it was unavailable (host, unknown layout). */
    val described: Boolean = false,
    /** The most memory create holds at any instant (describe v3), bytes; 0 when unavailable. */
    val peakBuildBytes: Long = 0L,
    /** The channel count the description was made for (describe v3). */
    val channels: Int = 0,
    /** The cascade's FIR span in SOURCE frames (describe v3): the warm-replay window; in minimum phase the group delay is 0 and this is not. */
    val spanSourceFrames: Double = 0.0,
    /**
     * The measured passband ripple (dB), the -3 dB point (Hz) and the phase deviation (degrees) of the running pair and mode, from the
     * description; NaN where the pair was not measured. Declared, never claimed beyond what was measured.
     */
    val passbandRippleDb: Double = Double.NaN,
    val minus3dBHz: Double = Double.NaN,
    val phaseDeviationDeg: Double = Double.NaN,
) {
    /** The sum of the stages' taps (0 when the description is unavailable). */
    val tapCount: Int get() = stages.sumOf { it.taps }

    companion object {
        private const val TAG = "ResamplerConfiguration"
        private const val CACHE_LIMIT = 64

        private data class Key(val src: Int, val tgt: Int, val mode: Int, val channels: Int)

        // The description of a conversion never changes: cached by (source, target, mode, channels). The read is
        // sub-millisecond but also runs on the pacing thread (the filter-mode callback); the cache makes that a lookup.
        private val cache = ConcurrentHashMap<Key, ResamplerDescription>()

        /**
         * NOTE: the cache key has no describe identity, so an injected [describe] for an already-cached
         * (source, target, mode, channels) is ignored; tests must use distinct pairs.
         *
         * The handle-less description of one conversion, cached. Null when the native layer is unavailable (a JVM
         * host) or answers in an unknown layout. [describe] is asked as (source, target, nativeMode, channels).
         */
        internal fun described(
            src: Int, tgt: Int, nativeMode: Int, channels: Int,
            describe: (Int, Int, Int, Int) -> ResamplerDescription? = ::nativeDescribe,
        ): ResamplerDescription? {
            val key = Key(src, tgt, nativeMode, channels)
            cache[key]?.let { return it }
            val fresh = try {
                describe(src, tgt, nativeMode, channels)
            } catch (e: LinkageError) {
                Log.d(TAG, "describe unavailable: ${e.javaClass.simpleName}")
                null
            } ?: return null
            if (cache.size >= CACHE_LIMIT) cache.clear()
            cache[key] = fresh
            return fresh
        }

        /** Default describe: the bridge's v3 read at the REAL channel count (the peak-build refusal is exact per channels). */
        private fun nativeDescribe(src: Int, tgt: Int, mode: Int, channels: Int): ResamplerDescription? =
            NativeResamplerBridge.describe(src, tgt, mode, channels)

        /**
         * The ONE builder of the configuration (replacing the three literal builders): every field derived from the
         * description of [plan]'s conversion under [plan]'s filter mode at [channels] channels. With no description the
         * configuration still carries the true rates and mode, with `described = false` and zeroed figures.
         */
        internal fun of(
            plan: ResamplePlan,
            channels: Int,
            describe: (Int, Int, Int, Int) -> ResamplerDescription? = ::nativeDescribe,
        ): ResamplerConfiguration {
            val d = described(plan.sourceRateHz, plan.targetRateHz, plan.filterMode.nativeValue, channels, describe)
            // No description, or a refused one (status 2): described = false and no stages are carried here. The native refusal of an ordinary
            // ceiling (finish(kMemoryCeiling)) returns real stages and as-computed figures; only beyondAnyCeiling (an FFT beyond kMaxSize, or
            // an unrepresentable size) empties the stages and writes 4.0e18. Neither is shown as a built cascade.
            if (d == null || d.status != 0) {
                return ResamplerConfiguration(
                    mode = plan.mode, sourceRateHz = plan.sourceRateHz, targetRateHz = plan.targetRateHz,
                    filterMode = plan.filterMode.name,
                )
            }
            val stages = d.stages.map {
                ResamplerStageInfo(
                    kind = it.kind, p = it.p, q = it.q, rateInHz = it.rateIn, rateOutHz = it.rateOut, taps = it.taps,
                    block = it.block, tapsPerPhase = it.tapsPerPhase, cut = it.cut, beta = it.beta,
                    delayInSamples = it.delayIn, engine = it.engine,
                )
            }
            val msPerSourceFrame = 1000.0 / plan.sourceRateHz
            return ResamplerConfiguration(
                mode = plan.mode,
                sourceRateHz = plan.sourceRateHz,
                targetRateHz = plan.targetRateHz,
                filterMode = plan.filterMode.name,
                stages = stages,
                groupDelaySourceFrames = d.groupDelaySourceFrames,
                blockLatencySourceFrames = d.blockLatencySourceFrames,
                groupDelayMs = d.groupDelaySourceFrames * msPerSourceFrame,
                blockLatencyMs = d.blockLatencySourceFrames * msPerSourceFrame,
                ratioP = d.ratioP,
                ratioQ = d.ratioQ,
                described = true,  // status 0 only reaches here
                peakBuildBytes = d.peakBuildBytes,
                channels = d.channels,
                spanSourceFrames = d.spanSourceFrames,
                passbandRippleDb = d.passbandRippleDb,
                minus3dBHz = d.minus3dBHz,
                phaseDeviationDeg = d.phaseDeviationDeg,
            )
        }
    }
}
