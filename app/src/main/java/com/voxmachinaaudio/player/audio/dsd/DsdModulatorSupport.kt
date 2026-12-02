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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.Status

/**
 * Pure-Kotlin mirror of the native modulator's admission predicate
 * (`DsdModulator::Supports`, `app/src/main/cpp/dsd_modulator.{h,cpp}` and
 * `DsdInterpolationPlan::Inspect`, `dsd_oversampler.{h,cpp}`).
 *
 * WHY A MIRROR. [com.voxmachinaaudio.player.engine.regime.RegimeClassifier] is pure Kotlin and
 * must be JVM-testable; calling [DsdModulatorBridge.supports] from it would load the native
 * library in every classifier test (and in the process of every classify call). The rule is tiny
 * arithmetic, so it is restated here and PINNED against the native source by two legs:
 *  (a) `DsdModulatorSupportCensusTest` (JVM) reads the native header, the oversampler source and the
 *      generated tables and fails if any constant this mirror hardcodes drifts;
 *  (b) `DsdModulatorSupportParityTest` (androidTest - needs the library) sweeps the whole
 *      source x target x channels grid and compares [DsdModulatorBridge.supports] with [supports].
 *
 * THE RULE, in the native classification order (the order is part of the contract - it decides
 * which [Status] a doubly-wrong triple reports):
 *  1. channels outside 1..[MAX_CHANNELS] -> [Status.UNSUPPORTED_CHANNEL_COUNT];
 *  2. target not one of the five bit rates DSD64/128/256/512/1024 -> [Status.UNSUPPORTED_TARGET_RATE];
 *  3. source not 44 100 x 2^i or 48 000 x 2^i for i in [MIN_POW]..[MAX_POW], or not reachable to the
 *     target by the optional exact 147/80 stage plus at most [HALFBAND_STAGES] halfband x2 stages
 *     -> [Status.UNSUPPORTED_SOURCE_RATE];
 *  4. target < [MIN_OVERSAMPLING_RATIO] x source -> [Status.OSR_BELOW_MINIMUM];
 *  5. otherwise [Status.OK].
 * Rates cross the JNI boundary as unsigned 32-bit values, so a negative [Int] is a huge unsigned
 * rate and is refused as the native unit refuses it (never admitted).
 */
object DsdModulatorSupport {

    /** Largest channel count the unit models (the Engine downmixes beyond stereo). Native `kMaxChannels`. */
    const val MAX_CHANNELS = 2

    /** Minimum target/source ratio. Native `DsdModulator::kMinOversamplingRatio`. */
    const val MIN_OVERSAMPLING_RATIO = 8

    /** The 44.1 kHz source family base. Native `kBase44`. */
    const val BASE_44 = 44_100

    /** The 48 kHz source family base. Native `kBase48`. */
    const val BASE_48 = 48_000

    /** Lowest power of two applied to a family base (native `kMinPow`): source = base x 2^i. */
    const val MIN_POW = -2

    /** Highest power of two applied to a family base (native `kMaxPow`). */
    const val MAX_POW = 4

    /** Number of halfband x2 stages the plan can chain (native `dsdtables::kHalfbandStages`). */
    const val HALFBAND_STAGES = 12

    /** Exact rational front end of the 48 kHz family (native `dsdtables::kRationalP` / `kRationalQ`). */
    const val RATIONAL_P = 147
    const val RATIONAL_Q = 80

    /** The five target bit rates the unit has loop designs for (native `dsdtables::kLoops`). */
    val TARGET_BIT_RATES_HZ: List<Long> = listOf(2_822_400L, 5_644_800L, 11_289_600L, 22_579_200L, 45_158_400L)

    /** The [DsdRate]s the unit can modulate to, in ascending order. */
    val TARGET_RATES: List<DsdRate> = listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024)

    /** Which source family a rate belongs to. */
    enum class Family { HZ_44100, HZ_48000 }

    /** Native `ClassifySource`: the family of [sourceRateHz], or null when it is in neither. */
    fun sourceFamily(sourceRateHz: Int): Family? {
        if (sourceRateHz <= 0) return null
        for (base in intArrayOf(BASE_44, BASE_48)) {
            for (i in MIN_POW..MAX_POW) {
                val rate: Long
                if (i >= 0) {
                    rate = base.toLong() shl i
                } else {
                    val div = 1 shl -i
                    if (base % div != 0) continue
                    rate = (base / div).toLong()
                }
                if (rate == sourceRateHz.toLong()) return if (base == BASE_48) Family.HZ_48000 else Family.HZ_44100
            }
        }
        return null
    }

    /**
     * Native `DsdInterpolationPlan::Inspect` reachability: whether the chain (optional 147/80
     * front end for the 48 kHz family, then up to [HALFBAND_STAGES] x2 stages) lands exactly on the target.
     */
    fun planReaches(sourceRateHz: Int, targetRateHz: Int): Boolean {
        val family = sourceFamily(sourceRateHz) ?: return false
        var stageInputHz: Long = sourceRateHz.toLong()
        if (family == Family.HZ_48000) {
            val scaled = stageInputHz * RATIONAL_P
            if (scaled % RATIONAL_Q != 0L) return false
            stageInputHz = scaled / RATIONAL_Q
        }
        var m = 0
        while (stageInputHz < targetRateHz.toLong() && m < HALFBAND_STAGES) {
            stageInputHz = stageInputHz shl 1
            m++
        }
        return stageInputHz == targetRateHz.toLong()
    }

    /**
     * The typed verdict the native unit would give for this triple: [Status.OK], or why not.
     * The target is a bit rate in Hz (e.g. 2 822 400 for DSD64).
     */
    fun supports(sourceRateHz: Int, targetRateHz: Int, channels: Int): Status {
        if (channels < 1 || channels > MAX_CHANNELS) return Status.UNSUPPORTED_CHANNEL_COUNT
        if (targetRateHz <= 0 || targetRateHz.toLong() !in TARGET_BIT_RATES_HZ) return Status.UNSUPPORTED_TARGET_RATE
        if (!planReaches(sourceRateHz, targetRateHz)) return Status.UNSUPPORTED_SOURCE_RATE
        if (targetRateHz.toLong() < MIN_OVERSAMPLING_RATIO.toLong() * sourceRateHz.toLong()) return Status.OSR_BELOW_MINIMUM
        return Status.OK
    }

    /** [supports] for a typed [DsdRate] target. Rates above [DsdRate.DSD1024] are not modulator targets. */
    fun supports(sourceRateHz: Int, target: DsdRate, channels: Int): Status {
        val targetHz = target.bitRateHz
        if (targetHz > Int.MAX_VALUE) return Status.UNSUPPORTED_TARGET_RATE
        return supports(sourceRateHz, targetHz.toInt(), channels)
    }
}
