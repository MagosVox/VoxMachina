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

/**
 * The resampler-owned minimum-phase transform (the real cepstral method, double precision).
 *
 * Converts a FIR to the minimum-phase FIR of the SAME magnitude response: all the energy of the impulse response moves to the
 * start (no pre-ringing), the group delay becomes frequency dependent, nothing else changes. It is the one transform behind
 * MINIMUM_PHASE and APODIZING: the cascade (resampler_cascade.cpp) designs every stage as its linear-phase prototype and hands
 * the prototype here. A cascade of minimum-phase stages is minimum phase across rate changes.
 *
 * Method (Oppenheim & Schafer, DTSP section 13.5; the structure of fir_synthesis.cpp's EQ transform, on resampler_fft::RealFft + resampler_trig):
 *   1. x = h zero-padded to nfft; X = real FFT (bins 0 .. nfft/2);
 *   2. log |X| with a magnitude floor F, as a real half-spectrum; inverse real FFT -> the real cepstrum c. F is set from the stage's OWN
 *      stopband ENERGY. An absolute floor of 1e-10 would sit above the 250 dB
 *      designs and cap every stopband at -200 dB; a floor under the stopband fills its nulls, whose log singularities otherwise damage the
 *      cepstrum, but filling a null raises the band's ENERGY by about F^2 / RMS^2, and a stopband's RMS lies 37-50 dB under its peak, so a
 *      floor taken from the PEAK would fill the nulls above the band RMS and raise the aliased leak 11 dB in the audio
 *      band. F_hi: windows of width W = aliasWidth x nfft bins (the audio band's two-sided width 2 fa / Rp: what can fold into the audio band)
 *      slide, in steps of W / 8, over the stopband bins k >= ceil(stopEdge x nfft) of this very FFT; the reference of a window is
 *      sqrt(its mean |X_k|^2 + L^2), L = outNoise x |sum h| the Engine's own arithmetic noise at the cascade output (relative to full scale,
 *      mapped through the stage's DC gain), so a window is judged on top of the noise a reading can never see under; and
 *      F = floorBelowStopband x the lowest reference (floorBelowStopband = 10^(-M/20), M = 23 dB from eps, one Kaiser tap pair). Every
 *      operation is an add, a multiply, a divide or a correctly-rounded sqrt: no libm.
 *   3. fold: c[0], c[nfft/2] kept, c[1 .. nfft/2 - 1] doubled, c[nfft/2 + 1 ..] zeroed (the causal lifter);
 *   4. forward real FFT of the folded cepstrum -> log H_min = (a + i b) on bins 0 .. nfft/2;
 *   5. exp: |H_min| = exp(min(a, kMaxLogNepers)) (a 50-Neper clamp, +434 dB: defence in depth), phase = b through
 *      resampler_trig::sincos (the unwrapped phase stays below resampler_trig::kMaxArgument, 1e6 rad: it is bounded by
 *      about pi x the filter length, and a violation is a loud NaN, never a silent table);
 *   6. inverse real FFT -> the minimum-phase impulse response; the first h.size() samples are kept (the exact minimum-phase
 *      twin of a length-n FIR is itself length n: its zeros are the originals', reflected inside the unit circle) and scaled so
 *      the taps sum to the SAME total as h (the DC gain of the linear stage, exactly as built).
 * Every exponential and logarithm is resampler_trig's (no platform libm): the result is the same bits on every IEEE-754
 * platform by construction. Built with -ffp-contract=off -fno-fast-math.
 *
 * The FFT size is the CALLER's (the cascade's rule is in resampler_cascade.cpp, measured per stage kind): the cepstrum of a
 * log-magnitude with stopband nulls decays slowly (about 1/n), so too small an nfft aliases the cepstrum and the truncated
 * result leaks above the design stopband.
 */
#pragma once

#include <cstdint>
#include <vector>

namespace voxmachina::resampler_minphase {

/** The clamp on the real part of the exponent (Nepers): +434 dB. */
constexpr double kMaxLogNepers = 50.0;

/** Bytes the transform holds at its peak for an FFT of real size nfft, in addition to the caller's input and output vectors
 *  (the FFT object, the padded signal and the two half-spectra). 0 for an invalid size. */
uint64_t workBytes(int nfft);

/**
 * h (n >= 1 taps, n <= nfft, nfft a valid resampler_fft size) -> *out: the minimum-phase FIR of the same length and magnitude
 * response, its taps summing to h's sum. Returns false (and leaves *out unspecified) if the input is empty or too long for
 * nfft, h sums to zero, floorBelowStopband is not a positive finite number, stopEdge is not in (0, 0.5], aliasWidth is not in
 * (0, 0.5], outNoise is not a positive finite number, or any intermediate is not finite. Allocates (init-time only).
 * Two refusals are unreachable by construction: a stopband with no bins
 * (stopEdge <= 0.5 gives ceil(stopEdge x nfft) <= nfft / 2, so at least the Nyquist bin remains) and a reference that is not
 * finite or <= 0 (the reference is sqrt(mean + L^2) with L > 0 and the spectrum finite, both validated).
 * maxAbsPhase (optional): the largest |phase| (rad) fed to sincos, the figure the 1e6 rad domain of resampler_trig is checked against.
 * stopEdge: where the prototype's designed stopband starts, in cycles per sample of the prototype's rate (StageInfo::stopEdge).
 * aliasWidth: the window width in the same units, 2 fa / Rp (StageInfo::aliasWidth). outNoise: L_out relative to full scale
 * (StageInfo::outNoise). floorBelowStopband: 10^(-M / 20) (resampler_design::kMinPhaseFloorBelowStopband).
 * floorOut (optional): the floor used, relative to the spectrum's peak (a certificate's view of it).
 */
bool minimumPhase(const std::vector<double>& h, int nfft, std::vector<double>* out, double* maxAbsPhase, double stopEdge, double aliasWidth,
                  double floorBelowStopband, double outNoise, double* floorOut = nullptr);

}  // namespace voxmachina::resampler_minphase
