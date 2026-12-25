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

// MIRROR: copied from engine/dsp/EqProcessor.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: NativeEqBridge import replaced with heretical.native.NativeEqBridge.
// HERETICAL DELTA: UsbIsoJniBridge reference removed — library loaded directly in NativeEqBridge.
package com.voxmachinaaudio.player.heretical.dsp

import com.voxmachinaaudio.player.heretical.native.NativeEqBridge
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.pow

/**
 * Heretical copy of engine/dsp/EqProcessor.kt — DSP logic byte-faithful. See the origin for
 * architecture rationale. Heretical deltas: no bit-perfect path; no engine hot-swap /
 * transport-cycle integration.
 *
 * Equalizer processor — graphic-mode FIR convolution, parametric-mode biquad cascade.
 * Mode-aware native engine; single handle with internal mode select.
 *
 * Production: delegates to native C++ engine (Crucible of Frequency) which hosts both
 * sub-engines:
 *   - GRAPHIC: minimum-phase FIR synthesized from the band table.
 *   - PARAMETRIC: biquad cascade in double precision (Audio EQ Cookbook, Direct Form II Transposed; vectorised for stereo).
 *
 * JVM tests: falls back to pure Kotlin biquad when native library is unavailable.
 * The Kotlin fallback covers PARAMETRIC mode only.
 *
 * Threading contract:
 * - [configure]: any thread (atomic snapshot publish)
 * - [process]: pacing thread only
 * - [resetState]: pacing thread only
 * - Diagnostic accessors: any thread (read-only)
 *
 * BIT_PERFECT exclusion: irrelevant for the heretical pipeline (no BIT_PERFECT path).
 *
 * Frame count preserved (charter.C2, arch.DSP.4) — processing is strictly in-place.
 */
class EqProcessor(
    val sampleRateHz: Int,
) {
    companion object {
        private const val MAX_BANDS = 31
        private const val CHANNEL_COUNT = 2
        private const val DENORMAL_THRESHOLD = 1e-20f

        /** True if native EQ library is loaded. False in JVM test environment. */
        private val nativeAvailable: Boolean = try {
            NativeEqBridge.nativeCreate(1, 1, 48000).also {
                NativeEqBridge.nativeDestroy(it)
            }
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private val nativeCallLock = Any()
    private val nativeHandle = AtomicLong(
        if (nativeAvailable) NativeEqBridge.nativeCreate(MAX_BANDS, CHANNEL_COUNT, sampleRateHz) else 0L
    )

    private val fallbackCoeffs = Array(MAX_BANDS) { BiquadCoefficients.UNITY }
    private val fallbackEnabled = BooleanArray(MAX_BANDS)
    private val fallbackW1 = Array(MAX_BANDS) { FloatArray(CHANNEL_COUNT) }
    private val fallbackW2 = Array(MAX_BANDS) { FloatArray(CHANNEL_COUNT) }
    private var fallbackBandCount = 0
    private var fallbackPreGainLinear = 1f
    private var fallbackPeakGainDb = 0f
    private var fallbackSmoothingRemaining = 0
    private var fallbackSmoothingBlockSize = 0
    private val fallbackCurrentCoeffs = Array(MAX_BANDS) { BiquadCoefficients.UNITY }
    @Volatile private var fallbackConfigGeneration = 0
    private var fallbackLastGeneration = -1

    @Volatile private var cachedPreampDb: Float = 0f
    @Volatile private var cachedHeadroomDb: Float = EqConfiguration.DEFAULT_HEADROOM_DB
    @Volatile private var cachedPeakGainDb: Float = 0f

    /**
     * Configure EQ bands and active engine mode.
     *
     * @param mode Engine mode. [EqMode.GRAPHIC] activates FIR convolution;
     *             [EqMode.PARAMETRIC] activates biquad cascade. Defaults to PARAMETRIC.
     */
    fun configure(
        bands: List<BiquadBand>,
        preampDb: Float = 0f,
        userHeadroomDb: Float = EqConfiguration.DEFAULT_HEADROOM_DB,
        mode: EqMode = EqMode.PARAMETRIC,
    ) {
        val count = bands.size.coerceAtMost(MAX_BANDS)
        cachedPreampDb = preampDb
        cachedHeadroomDb = userHeadroomDb

        if (nativeAvailable) {
            val frequencies = FloatArray(count) { bands[it].frequency }
            val gainsDb = FloatArray(count) { bands[it].gainDb }
            val qValues = FloatArray(count) { bands[it].q }
            val filterTypes = IntArray(count) { bands[it].type.ordinal }
            val enabled = BooleanArray(count) { bands[it].enabled }
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                NativeEqBridge.nativeConfigure(
                    handle, frequencies, gainsDb, qValues, filterTypes,
                    enabled, count, preampDb, userHeadroomDb, mode.ordinal,
                )
                cachedPeakGainDb = NativeEqBridge.nativePeakGainDb(handle)
            }
        } else {
            var peak = 0f
            for (i in 0 until count) {
                val band = bands[i]
                fallbackEnabled[i] = band.enabled
                fallbackCoeffs[i] = if (band.enabled) {
                    BiquadCoefficients.compute(band, sampleRateHz)
                } else BiquadCoefficients.UNITY
                // HP/LP ignore gain: their stored gain never enters the level reduction.
                if (band.enabled && !band.type.ignoresGain && band.gainDb > peak) peak = band.gainDb
            }
            for (i in count until MAX_BANDS) {
                fallbackEnabled[i] = false
                fallbackCoeffs[i] = BiquadCoefficients.UNITY
            }
            fallbackBandCount = count
            fallbackPeakGainDb = peak
            cachedPeakGainDb = peak
            val autoAtten = if (peak > 0f) -peak else 0f
            val combinedDb = preampDb + userHeadroomDb + autoAtten
            fallbackPreGainLinear = if (combinedDb != 0f) 10f.pow(combinedDb / 20f) else 1f
            fallbackConfigGeneration++
        }
    }

    fun process(buffer: FloatArray, sampleCount: Int) {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                NativeEqBridge.nativeProcess(handle, buffer, sampleCount)
            }
        } else {
            processFallback(buffer, sampleCount)
        }
    }

    fun isFlat(): Boolean {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return true
                return NativeEqBridge.nativeIsFlat(handle)
            }
        }
        for (i in 0 until fallbackBandCount) {
            if (fallbackEnabled[i] && fallbackCoeffs[i] != BiquadCoefficients.UNITY) return false
        }
        return true
    }

    /**
     * End-of-stream tail: the frames of graphic EQ still owed after the last input frame. The FIR delays the stream by
     * one native block (its output ring is pre-rolled with one block), and the FIR's last nonzero output sits taps - 1
     * frames after the last input, so the tail is block + taps - 1. Feeding this many zero frames through [process] plays
     * the FIR's ring-out whole. Both numbers are read from the native state at the moment of the read, never hard-coded.
     * 0 in parametric mode, with a flat graphic table, in the JVM fallback and after [destroy].
     */
    val tailFrames: Int
        get() {
            if (!nativeAvailable) return 0
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return 0
                val block = NativeEqBridge.nativeTailFrames(handle)
                return if (block == 0) 0 else block + NativeEqBridge.nativeFirTaps(handle) - 1
            }
        }

    /**
     * Frames the graphic FIR delays the stream by: its one block; 0 in parametric mode, with a flat table, in the JVM
     * fallback and after [destroy].
     */
    val delayFrames: Int
        get() {
            if (!nativeAvailable) return 0
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                return if (handle == 0L) 0 else NativeEqBridge.nativeTailFrames(handle)
            }
        }

    fun resetState() {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                NativeEqBridge.nativeResetState(handle)
            }
        } else {
            for (b in 0 until MAX_BANDS) {
                fallbackW1[b][0] = 0f; fallbackW1[b][1] = 0f
                fallbackW2[b][0] = 0f; fallbackW2[b][1] = 0f
                fallbackCurrentCoeffs[b] = BiquadCoefficients.UNITY
            }
            fallbackSmoothingRemaining = 0
            fallbackLastGeneration = -1
        }
    }

    fun destroy() {
        if (!nativeAvailable) return
        synchronized(nativeCallLock) {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                NativeEqBridge.nativeDestroy(handle)
            }
        }
    }


    fun preampDb(): Float = cachedPreampDb
    fun userHeadroomDb(): Float = cachedHeadroomDb
    fun peakGainDb(): Float = cachedPeakGainDb
    fun autoAttenuationDb(): Float = peakGainDb().let { if (it > 0f) -it else 0f }
    fun effectivePreGainDb(): Float = cachedPreampDb + cachedHeadroomDb + autoAttenuationDb()


    private fun processFallback(buffer: FloatArray, sampleCount: Int) {
        if (fallbackBandCount == 0) return
        val frames = sampleCount / CHANNEL_COUNT

        if (fallbackConfigGeneration != fallbackLastGeneration) {
            fallbackLastGeneration = fallbackConfigGeneration
            fallbackSmoothingBlockSize = frames
            fallbackSmoothingRemaining = frames
        }

        if (fallbackPreGainLinear != 1f) {
            for (i in 0 until sampleCount) buffer[i] *= fallbackPreGainLinear
        }

        for (band in 0 until fallbackBandCount) {
            if (!fallbackEnabled[band]) continue
            val smoothing = fallbackSmoothingRemaining > 0
            val c: BiquadCoefficients = if (smoothing) {
                val t = 1f - (fallbackSmoothingRemaining.toFloat() / fallbackSmoothingBlockSize)
                lerpCoeffs(fallbackCurrentCoeffs[band], fallbackCoeffs[band], t)
            } else {
                fallbackCurrentCoeffs[band] = fallbackCoeffs[band]
                fallbackCoeffs[band]
            }
            val bw1 = fallbackW1[band]
            val bw2 = fallbackW2[band]
            for (frame in 0 until frames) {
                for (ch in 0 until CHANNEL_COUNT) {
                    val idx = frame * CHANNEL_COUNT + ch
                    val x = buffer[idx]
                    val y = c.b0 * x + bw1[ch]
                    bw1[ch] = c.b1 * x - c.a1 * y + bw2[ch]
                    bw2[ch] = c.b2 * x - c.a2 * y
                    if (abs(bw1[ch]) < DENORMAL_THRESHOLD) bw1[ch] = 0f
                    if (abs(bw2[ch]) < DENORMAL_THRESHOLD) bw2[ch] = 0f
                    buffer[idx] = y
                }
            }
        }

        if (fallbackSmoothingRemaining > 0) {
            fallbackSmoothingRemaining -= frames
            if (fallbackSmoothingRemaining <= 0) {
                fallbackSmoothingRemaining = 0
                for (i in 0 until fallbackBandCount) {
                    fallbackCurrentCoeffs[i] = fallbackCoeffs[i]
                }
            }
        }
    }

    private fun lerpCoeffs(from: BiquadCoefficients, to: BiquadCoefficients, t: Float) =
        BiquadCoefficients(
            b0 = from.b0 + (to.b0 - from.b0) * t,
            b1 = from.b1 + (to.b1 - from.b1) * t,
            b2 = from.b2 + (to.b2 - from.b2) * t,
            a1 = from.a1 + (to.a1 - from.a1) * t,
            a2 = from.a2 + (to.a2 - from.a2) * t,
        )
}
