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

import java.util.Locale

/**
 * What the convolver kept of an IR file, stated: the cut is stated, never silent; the
 * cap is the room's rate-aware [ceiling].
 *
 * Both durations are on the kept kernel's rate base, [finalRateHz][irKeptRoom]: kept = taps / finalRate, file = the file's yield
 * in frames at that rate / finalRate. A cut is `taps < yield`, two integers, so the two figures differ by at least one sample
 * period at the session rate, and the label's precision rise always finds a digit that tells them apart ("X of X kept" cannot
 * print). The file figure is therefore the file's duration to within one sample period at the session rate (the yield is
 * ceil(frames * P / Q), not frames * P / Q), not exactly fileFrames / originalRate.
 *
 * @property cut True iff the kept kernel is shorter than the file's full yield at the session rate.
 * @property keptSeconds The kept kernel's duration: taps / finalRateHz.
 * @property fileSeconds The file's duration at the session rate: its yield in frames / finalRateHz.
 */
internal data class IrKeptRoom(
    val cut: Boolean,
    val keptSeconds: Double,
    val fileSeconds: Double,
) {
    /** Kept duration in milliseconds, for the export. */
    val keptMs: Double get() = keptSeconds * 1000.0

    /** File duration in milliseconds, for the export. */
    val fileMs: Double get() = fileSeconds * 1000.0

    /**
     * The two durations in one unit, kept first: "683 ms of 1250 ms", or "12.3 s of 20.0 s" from 10 s up (the unit is chosen
     * by the file's duration, so the pair shares it). Whole milliseconds, tenths of a second; when the two would print equal
     * (a cut of a frame or two), the precision rises until they differ, so a stated cut never reads "1365 ms of 1365 ms".
     */
    fun keptOfFileLabel(): String {
        val inMs = fileSeconds < 10.0
        val scale = if (inMs) 1000.0 else 1.0
        val unit = if (inMs) "ms" else "s"
        var decimals = if (inMs) 0 else 1
        var kept = formatFixed(keptSeconds * scale, decimals)
        var file = formatFixed(fileSeconds * scale, decimals)
        while (kept == file && decimals < MAX_DECIMALS) {
            decimals++
            kept = formatFixed(keptSeconds * scale, decimals)
            file = formatFixed(fileSeconds * scale, decimals)
        }
        return "$kept $unit of $file $unit"
    }

    private companion object {
        const val MAX_DECIMALS = 6
    }
}

/**
 * Whether the kept kernel is shorter than the IR file at the session rate, and the two durations for the words.
 *
 * The cut is [taps] < the file's full yield at [finalRateHz]. The yield is [irYieldFrames], the resampler's own exact
 * ceil(frames * P / Q) over the reduced rate pair (the cascade's total is exact, so there is no tolerance); at equal rates
 * P = Q = 1 and the yield is [fileFrames] itself. The three places the kernel is cut each leave [taps] below that yield:
 * the loader's `copyOf` to the room's [ceiling] at the session rate (equal-rate and resampled), the dispatcher's leading-portion
 * resample (it feeds only the frames whose output reaches that ceiling, and the loader keeps the ceiling), and
 * `DspChainManager.reresampleIrIfNeeded`'s `copyOf`. The ceiling moves with the rate (min(131,072, floor(65,536 * 768,000 / rate))),
 * so no figure here depends on it: the cut is read from [taps] against the yield alone.
 *
 * @param fileFrames The file's per-channel frame count (`rawSamples.size / channels`).
 * @param originalRateHz The file's sample rate.
 * @param taps The kept per-channel kernel length.
 * @param finalRateHz The rate the kept kernel plays at.
 * @return Null when any figure is not positive (nothing to state).
 */
internal fun irKeptRoom(fileFrames: Int, originalRateHz: Int, taps: Int, finalRateHz: Int): IrKeptRoom? {
    if (fileFrames <= 0 || originalRateHz <= 0 || taps <= 0 || finalRateHz <= 0) return null
    val yield = irYieldFrames(fileFrames, originalRateHz, finalRateHz)
    return IrKeptRoom(
        cut = taps.toLong() < yield,
        keptSeconds = taps.toDouble() / finalRateHz,
        fileSeconds = yield.toDouble() / finalRateHz,
    )
}

/** A fixed-decimal figure in [Locale.ROOT]: one decimal point for every surface that states a room figure in a sentence of its own. */
internal fun formatFixed(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)

/** The most bytes of an impulse response file the convolver reads (16 MiB): the load bounds its read at this, and the refusal sentence names it. */
internal const val MAX_IR_FILE_BYTES: Int = 16 * 1024 * 1024

/** [irKeptRoom] over a loaded IR. */
internal fun ConvolverIr.keptRoom(): IrKeptRoom? =
    irKeptRoom(rawSamples.size / channels, originalRateHz, taps, finalRateHz)
