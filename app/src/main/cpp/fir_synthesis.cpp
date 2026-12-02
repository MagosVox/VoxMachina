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
 * FIR synthesis path.
 *
 * Implements synthesize_graphic_fir(), compute_fir_peak_db(),
 * is_band_table_flat(), and compute_fir_tap_count().
 *
 * Algorithm: FIR by frequency-sampling, matching EqualizerAPO's rendering
 * behavior (the de-facto reference renderer for AutoEQ profiles).
 *
 * Min-phase conversion: real-cepstrum / Hilbert method.
 * Citation: Oppenheim & Schafer, Discrete-Time Signal Processing, §13.5.
 *
 * Float64, deterministic: the whole synthesis is computed in double on the resampler cascade's own parts,
 * resampler_fft::RealFft (linked unedited) and resampler_trig (every sin / cos / log / exp; no platform libm transcendental, the
 * same bits on every IEEE-754 platform), compiled -ffp-contract=off -fno-fast-math.
 *
 * Reverse pointer: the resampler cascade's minimum-phase modes run resampler_minphase.cpp, the
 * CANONICAL deterministic cepstral transform (double precision on resampler_fft::RealFft + resampler_trig, no platform libm, byte-pinned
 * with -ffp-contract=off). THIS transform runs on the same FFT and the same trig, but is deliberately NOT rebased onto
 * resampler_minphase: its magnitude floor is the absolute 1e-6 numerical guard (-120 dBFS), where the canonical floor is read from the
 * stage's own stopband energy, and rebasing would change the taps. Declared: tools/resampler_twin_map.json row D15. A change to the
 * method here is diffed against resampler_minphase.cpp and either ported or re-declared.
 *
 * Interpolation rule: linear in dB on log-frequency axis.
 * Citation: EqualizerAPO Configuration Reference (sourceforge.net/p/equalizerapo).
 *
 * Runtime convolution: the synthesized IR is fed into
 * a dedicated ConvolverState (Sacred Imprint partitioned overlap-save,
 * convolver.h) instantiated *inside* the EQ stage's native engine. Not
 * shared with the DspStage.CONVOLVER stage instance.
 *
 * FFT layout contract (resampler_fft.h, RealFft):
 *   forward(x, re, im):  x[0..N) -> re[0..N/2], im[0..N/2] (split re/im; bin 0 and bin N/2 have im == 0), unnormalised.
 *   inverse(re, im, x):  consumes the same half spectrum, writes N real samples, with the 1/N normalisation already applied.
 *
 * Memory strategy:
 *   All temporaries are heap-allocated (new[]/delete[]) to avoid large
 *   stack frames on the calling thread. The function is not called from the
 *   audio hot-path (synthesis fires on configure, not on process).
 */

#include "fir_synthesis.h"

#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "fir_synthesis.cpp is byte-pinned: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only); the guard macros do not detect -funsafe-math-optimizations alone, so the CMake option line (-fno-fast-math) is the fence for that flag"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "convolver.h"
#include "resampler_fft.h"
#include "resampler_trig.h"

// kMaxFirTapCount (fir_synthesis.h) must equal kConvolverMaxIrTaps (convolver.h).
// A future ceiling raise that touches one without the other fails here.
static_assert(kMaxFirTapCount == kConvolverMaxIrTaps,
              "kMaxFirTapCount must equal kConvolverMaxIrTaps — raise both together");

#include <cmath>
#include <cstring>
#include <algorithm>
#include <limits>
#include <new>

#ifdef ANDROID
#include <android/log.h>
#define FIR_TAG "FirSynth"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  FIR_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, FIR_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) ((void)0)
#define LOGE(...) ((void)0)
#endif

using voxmachina::resampler_fft::RealFft;
namespace trig = voxmachina::resampler_trig;

static constexpr double kPi   = 3.14159265358979323846;
static constexpr double kMagFloor = 1e-6;    // −120 dBFS numerical guard (a double literal)
/** ln 10 (hex-float, exact double): 10^x is trig::exp(x * kLn10); log10(y) is trig::log(y) / kLn10. */
static constexpr double kLn10 = 0x1.26bb1bbb55516p+1;

// ---------------------------------------------------------------------------
// Blackman window coefficient
// w[n] = 0.42 − 0.5·cos(2πn/(N−1)) + 0.08·cos(4πn/(N−1))
// Standard Blackman (not Blackman-Harris); consistent with EqualizerAPO.
// Peak at n=(N-1)/2 ≈ 1.0; zeros at n=0 and n=N-1.
// ---------------------------------------------------------------------------
static inline double blackman_coeff(int n, int N) {
    if (N <= 1) return 1.0;
    double arg = 2.0 * kPi * n / (N - 1);
    return 0.42 - 0.5 * trig::cos(arg) + 0.08 * trig::cos(2.0 * arg);
}

// ---------------------------------------------------------------------------
// fftshift_inplace — circular shift by N/2 samples.
//
// Swaps the first N/2 elements with the second N/2 elements in-place.
// Effect on the zero-phase IR produced by RealFft::inverse:
//   Before shift: main lobe (peak energy) sits at n=0 (DFT convention).
//   After  shift: main lobe sits at n=N/2 (center of the buffer).
//
// This is the standard "fftshift" operation from NumPy/MATLAB, applied to a
// 1-D real buffer whose length is a power of 2 (guaranteed by compute_fir_tap_count).
// For power-of-2 N, N/2 is exact and no remainder handling is needed.
//
// See also: synthesize_graphic_fir Step 6 comment block for usage rationale.
// ---------------------------------------------------------------------------
static void fftshift_inplace(double* buf, size_t N) {
    const size_t half = N / 2;
    for (size_t i = 0; i < half; ++i) {
        double tmp     = buf[i];
        buf[i]         = buf[i + half];
        buf[i + half]  = tmp;
    }
}

size_t compute_fir_tap_count(int sample_rate_hz) {
    if (sample_rate_hz <= 0) return 4096;
    if (sample_rate_hz <= 60000)  return 4096;   // 44.1 / 48 kHz
    if (sample_rate_hz <= 120000) return 8192;   // 88.2 / 96 kHz
    if (sample_rate_hz <= 240000) return 16384;  // 176.4 / 192 kHz
    if (sample_rate_hz <= 480000) return 32768;  // 352.8 / 384 kHz
    return kMaxFirTapCount;                       // 705.6 / 768 kHz  (== kConvolverMaxIrTaps)
}

// ---------------------------------------------------------------------------
// is_band_table_flat
// ---------------------------------------------------------------------------
bool is_band_table_flat(const BiquadBandRaw* bands, size_t band_count) {
    if (!bands || band_count == 0) return true;
    // Float epsilon: 1e-4 dB is inaudible and absorbs any float round-trip
    // loss from Kotlin → JNI → native. Tighter than any perceptual threshold
    // yet looser than float representation error for zero.
    static constexpr float kGainEps = 1e-4f;
    for (size_t i = 0; i < band_count; ++i) {
        if (bands[i].enabled && std::fabsf(bands[i].gain_db) > kGainEps) {
            return false;
        }
    }
    return true;
}

// ---------------------------------------------------------------------------
// compute_fir_peak_db
//
// FFT taps → magnitude spectrum → max → 20 log10 of the max, all in double.
// Measurement is on the final deployed IR (after min-phase conversion) so
// auto-attenuation sees the actual worst-case gain the convolver will render.
// ---------------------------------------------------------------------------
double compute_fir_peak_db(const double* taps, size_t tap_count) {
    if (!taps || tap_count < 32) return 0.0;

    // tap_count must be a power of 2 in RealFft's range (>= RealFft::kMinSize). compute_fir_tap_count always returns such a
    // length (4096 .. 65536); callers always pass valid lengths. Guard defensively.
    if ((tap_count & (tap_count - 1u)) != 0) return 0.0;
    if (tap_count > static_cast<size_t>(voxmachina::resampler_fft::kMaxSize) || !RealFft::validSize(static_cast<int>(tap_count))) return 0.0;

    // Half spectrum: tap_count/2 + 1 bins, split re/im.
    const size_t bins = tap_count / 2 + 1;
    RealFft* fft = nullptr;
    double* re = nullptr;
    double* im = nullptr;
    try {
        fft = new RealFft(static_cast<int>(tap_count));
        re = new double[bins];
        im = new double[bins];
    } catch (const std::bad_alloc&) {
        delete fft;
        delete[] re;
        return 0.0;
    }

    fft->forward(taps, re, im);

    double peak_linear = 0.0;
    // DC (im == 0) and Nyquist (im == 0) are bins 0 and tap_count/2.
    for (size_t k = 0; k < bins; ++k) {
        const double mag = std::sqrt(re[k] * re[k] + im[k] * im[k]);
        if (mag > peak_linear) peak_linear = mag;
    }

    delete[] im;
    delete[] re;
    delete fft;

    if (peak_linear < kMagFloor) return -120.0;
    return 20.0 * (trig::log(peak_linear) / kLn10);
}

// ---------------------------------------------------------------------------
// compute_kernel_peak_gain_db
//
// A room kernel's peak gain: per channel, zero-pad to max(1024, nextpow2(8 * frames)), take max|H| over the half spectrum in double
// (the same RealFft and magnitude rule as compute_fir_peak_db), then 20 log10 of the maximum over channels. The peak's frequency is the
// lowest bin, over the channels, whose magnitude is within a relative 1e-9 of that maximum, as a fraction k/n of the rate (a strict
// ">" would keep an arbitrary bin on a flat spectrum under FFT rounding). Cold path (room creation).
// ---------------------------------------------------------------------------
static constexpr double kPeakBinRelTol = 1e-9;

template <typename Sample>
static bool kernel_peak_gain_db_impl(const Sample* taps, size_t frames, int channels, double* out_db, double* out_fraction) {
    if (!taps || !out_db || !out_fraction || frames == 0 || (channels != 1 && channels != 2)) return false;
    // 8x padding: size_t arithmetic cannot wrap for any frames that can pass the range test below.
    if (frames > static_cast<size_t>(voxmachina::resampler_fft::kMaxSize) / 8u) return false;
    size_t n = static_cast<size_t>(voxmachina::resampler_fft::kMinSize);
    while (n < frames * 8u) n <<= 1;
    if (n > static_cast<size_t>(voxmachina::resampler_fft::kMaxSize) || !RealFft::validSize(static_cast<int>(n))) return false;

    const size_t ch = static_cast<size_t>(channels);
    for (size_t i = 0; i < frames * ch; ++i) {
        if (!std::isfinite(static_cast<double>(taps[i]))) return false;
    }

    const size_t bins = n / 2 + 1;
    RealFft* fft = nullptr;
    double* buf = nullptr;
    double* re = nullptr;
    double* im = nullptr;
    double* mags = nullptr;  // [ch * bins]: every channel's half-spectrum magnitudes, kept for the lowest-bin scan
    double peak_linear = 0.0;
    try {
        fft = new RealFft(static_cast<int>(n));
        buf = new double[n];
        re = new double[bins];
        im = new double[bins];
        mags = new double[ch * bins];
        for (size_t c = 0; c < ch; ++c) {
            for (size_t i = 0; i < frames; ++i) buf[i] = static_cast<double>(taps[i * ch + c]);
            std::memset(buf + frames, 0, (n - frames) * sizeof(double));
            fft->forward(buf, re, im);
            for (size_t k = 0; k < bins; ++k) {
                const double mag = std::sqrt(re[k] * re[k] + im[k] * im[k]);
                mags[c * bins + k] = mag;
                if (mag > peak_linear) peak_linear = mag;
            }
        }
    } catch (const std::bad_alloc&) {
        delete[] mags;
        delete[] im;
        delete[] re;
        delete[] buf;
        delete fft;
        return false;
    }
    delete[] im;
    delete[] re;
    delete[] buf;
    delete fft;

    double fraction = std::numeric_limits<double>::quiet_NaN();  // an all-zero kernel has no peak frequency
    if (peak_linear > 0.0) {
        const double threshold = peak_linear * (1.0 - kPeakBinRelTol);
        size_t lowest = bins;
        for (size_t c = 0; c < ch; ++c) {
            for (size_t k = 0; k < lowest; ++k) {
                if (mags[c * bins + k] >= threshold) { lowest = k; break; }
            }
        }
        fraction = static_cast<double>(lowest) / static_cast<double>(n);
    }
    delete[] mags;

    *out_db = (peak_linear > 0.0) ? 20.0 * (trig::log(peak_linear) / kLn10) : -INFINITY;
    *out_fraction = fraction;
    return true;
}

bool compute_kernel_peak_gain_db(const float* taps, size_t frames, int channels, double* out_db, double* out_fraction) {
    return kernel_peak_gain_db_impl(taps, frames, channels, out_db, out_fraction);
}

bool compute_kernel_peak_gain_db(const double* taps, size_t frames, int channels, double* out_db, double* out_fraction) {
    return kernel_peak_gain_db_impl(taps, frames, channels, out_db, out_fraction);
}

bool compute_kernel_peak_gain_db(const float* taps, size_t frames, int channels, double* out_db) {
    double fraction = 0.0;
    return kernel_peak_gain_db_impl(taps, frames, channels, out_db, &fraction);
}

bool compute_kernel_peak_gain_db(const double* taps, size_t frames, int channels, double* out_db) {
    double fraction = 0.0;
    return kernel_peak_gain_db_impl(taps, frames, channels, out_db, &fraction);
}

// ---------------------------------------------------------------------------
// Internal helpers for synthesize_graphic_fir
// ---------------------------------------------------------------------------

/**
 * Collect and sort the enabled band entries into parallel freq/dB arrays.
 * Returns the count of enabled bands placed into out_freq / out_db.
 * Arrays are sorted ascending by frequency (simple insertion sort; at most
 * FIR_SYNTH_MAX_BANDS elements).
 */
static size_t collect_enabled_bands(
    const BiquadBandRaw* bands, size_t band_count,
    double* out_freq, double* out_db)
{
    size_t count = 0;
    size_t limit = (band_count < FIR_SYNTH_MAX_BANDS)
                 ? band_count : FIR_SYNTH_MAX_BANDS;
    for (size_t i = 0; i < limit; ++i) {
        if (bands[i].enabled) {
            out_freq[count] = static_cast<double>(bands[i].frequency);   // widened once, at the door
            out_db[count]   = static_cast<double>(bands[i].gain_db);
            ++count;
        }
    }

    // Insertion sort by frequency (ascending).
    for (size_t i = 1; i < count; ++i) {
        double kf = out_freq[i];
        double kg = out_db[i];
        size_t j = i;
        while (j > 0 && out_freq[j - 1] > kf) {
            out_freq[j] = out_freq[j - 1];
            out_db[j]   = out_db[j - 1];
            --j;
        }
        out_freq[j] = kf;
        out_db[j]   = kg;
    }
    return count;
}

/**
 * Evaluate the interpolated gain (dB) at a given frequency (Hz) using
 * the sorted band table.
 *
 * Interpolation: linear in dB on a log-frequency axis (matching EqualizerAPO).
 * Extension: flat at the boundary band's gain outside the table's frequency
 * range (NOT 0 dB — flat at the outermost band value).
 *
 * @param freq_hz   Query frequency (must be > 0).
 * @param band_freq Sorted ascending band frequencies (enabled bands only).
 * @param band_db   Corresponding gain values in dB.
 * @param count     Number of entries in band_freq / band_db.
 */
static double interpolate_gain_db(
    double freq_hz,
    const double* band_freq, const double* band_db, size_t count)
{
    // Guard: below the lowest band → flat extension at the lowest band's gain.
    if (freq_hz <= band_freq[0]) return band_db[0];
    // Guard: above the highest band → flat extension at the highest band's gain.
    if (freq_hz >= band_freq[count - 1]) return band_db[count - 1];

    // Binary search for the interval [band_freq[lo], band_freq[lo+1]] that
    // brackets freq_hz.
    size_t lo = 0;
    size_t hi = count - 1;
    while (hi - lo > 1) {
        size_t mid = (lo + hi) / 2;
        if (band_freq[mid] <= freq_hz) lo = mid;
        else                           hi = mid;
    }

    double f0 = band_freq[lo];
    double f1 = band_freq[lo + 1];
    double g0 = band_db[lo];
    double g1 = band_db[lo + 1];

    // Linear interpolation in log-frequency space.
    // t = (log(freq_hz) - log(f0)) / (log(f1) - log(f0))
    //   = log(freq_hz / f0) / log(f1 / f0)
    // Guard against degenerate f1 == f0 (duplicate bands at same frequency).
    if (f1 <= f0) return g0;

    // A band at exactly 0 Hz coexisting with
    // a higher-frequency band would otherwise drive a log of zero (-inf), producing
    // NaN via inf/inf in the t calculation. The single-DC-band case is already covered by
    // the flat-extension early return above; this guard catches the multi-band case where
    // the lowest band is at 0 Hz and the query frequency lies between it and the next band.
    // Clamp f0 floor to a sub-bin frequency well below any meaningful audio content.
    constexpr double kFreqFloor = 1e-3;  // 1 mHz — below any audio band
    double f0_safe = std::fmax(f0, kFreqFloor);

    double log_f0     = trig::log(f0_safe);
    double log_f1     = trig::log(f1);
    double log_fq     = trig::log(std::fmax(freq_hz, kFreqFloor));
    double t          = (log_fq - log_f0) / (log_f1 - log_f0);   // formed in double from the same quantities

    // Clamp t for numerical safety
    t = std::fmax(0.0, std::fmin(1.0, t));
    return g0 + t * (g1 - g0);
}

// ---------------------------------------------------------------------------
// synthesize_graphic_fir
// ---------------------------------------------------------------------------
void synthesize_graphic_fir(
    const BiquadBandRaw* bands, size_t band_count,
    int sample_rate_hz,
    double* out_taps, size_t* out_tap_count)
{
    const size_t N = compute_fir_tap_count(sample_rate_hz);
    *out_tap_count = N;

    // ---- Invalid sample rate ----
    // Defense in depth: an invalid sample rate (zero or negative) would otherwise
    // produce a degenerate bin-frequency grid (bin_hz <= 0), causing every f_k to
    // collapse and the synthesis to produce flat-at-boundary garbage. Production
    // callers pass real session rates, but a defensive identity
    // impulse here protects the convolver from receiving garbage taps.
    if (sample_rate_hz <= 0) {
        std::memset(out_taps, 0, N * sizeof(double));
        out_taps[0] = 1.0;
        return;
    }

    // ---- Edge case: zero enabled bands → identity impulse ----
    // Most direct path per the spec: out_taps[0] = 1.0, all others 0.0.
    if (is_band_table_flat(bands, band_count)) {
        std::memset(out_taps, 0, N * sizeof(double));
        out_taps[0] = 1.0;
        return;
    }

    // ---- Collect enabled bands ----
    double band_freq[FIR_SYNTH_MAX_BANDS];
    double band_db_arr[FIR_SYNTH_MAX_BANDS];
    size_t n_bands = collect_enabled_bands(bands, band_count, band_freq, band_db_arr);

    // After is_band_table_flat returned false, n_bands >= 1 with non-zero gain.
    // But n_bands could be 0 if all bands are disabled (all disabled → flat → handled above).
    // If somehow n_bands == 0 here, fall back to identity.
    if (n_bands == 0) {
        std::memset(out_taps, 0, N * sizeof(double));
        out_taps[0] = 1.0;
        return;
    }

    // ---- FFT setup (one RealFft for the whole synthesis) ----
    RealFft* fft = nullptr;
    try {
        fft = new RealFft(static_cast<int>(N));
    } catch (const std::bad_alloc&) {
        fft = nullptr;
    }
    if (!fft) {
        // Allocation failure — produce identity impulse as safe fallback.
        LOGE("synthesize_graphic_fir: RealFft(%zu) failed", N);
        std::memset(out_taps, 0, N * sizeof(double));
        out_taps[0] = 1.0;
        return;
    }

    // Temporary buffers — all heap-allocated to keep stack usage bounded.
    // bins = N/2 + 1 (half spectrum, split re/im: RealFft layout)
    const size_t bins = N / 2 + 1;

    double* time_buf = new (std::nothrow) double[N];     // real time-domain
    double* freq_re  = new (std::nothrow) double[bins];  // complex spectrum, real parts
    double* freq_im  = new (std::nothrow) double[bins];  // ... imaginary parts
    double* cep_buf  = new (std::nothrow) double[N];     // real cepstrum buffer
    double* cep_re   = new (std::nothrow) double[bins];  // spectrum of windowed cepstrum
    double* cep_im   = new (std::nothrow) double[bins];

    if (!time_buf || !freq_re || !freq_im || !cep_buf || !cep_re || !cep_im) {
        LOGE("synthesize_graphic_fir: allocation failure");
        delete[] time_buf;
        delete[] freq_re;
        delete[] freq_im;
        delete[] cep_buf;
        delete[] cep_re;
        delete[] cep_im;
        delete fft;
        std::memset(out_taps, 0, N * sizeof(double));
        out_taps[0] = 1.0;
        return;
    }

    // =========================================================================
    // Step 1–4: Build the magnitude spectrum on the FFT bin grid.
    //
    // Bin k (0 ≤ k ≤ N/2) corresponds to frequency:
    //   f_k = k * sample_rate_hz / N
    //
    // For each bin we compute the interpolated dB gain, apply the magnitude
    // floor, then convert dB → linear. This becomes the magnitude for the
    // desired symmetric (zero-phase) frequency response.
    //
    // We build a real symmetric spectrum in the RealFft split layout so that
    // inverse() produces a real, zero-phase (linear-phase) impulse response.
    // The N/2+1 unique bins are written; inverse() handles the conjugate
    // symmetry internally (it never sees the negative-frequency bins).
    // =========================================================================

    const double bin_hz = (double)sample_rate_hz / (double)N;

    for (size_t k = 0; k <= N / 2; ++k) {
        double f_k = (double)k * bin_hz;

        double gain_db_k;
        if (f_k <= 0.0) {
            // DC bin: extend flat at the lowest band's gain.
            gain_db_k = band_db_arr[0];
        } else {
            gain_db_k = interpolate_gain_db(f_k, band_freq, band_db_arr, n_bands);
        }

        // dB → linear magnitude with floor applied (numerical guard): 10^(dB/20) is exp((dB/20) * ln 10).
        double gain_linear = trig::exp(gain_db_k / 20.0 * kLn10);
        gain_linear = std::fmax(gain_linear, kMagFloor);

        // Write as real-only spectrum (zero imaginary → zero-phase / linear-phase).
        freq_re[k] = gain_linear;
        freq_im[k] = 0.0;
    }

    // =========================================================================
    // Step 5: Real iFFT → zero-phase impulse response in time_buf.
    //
    // RealFft::inverse consumes the half spectrum, writes N real samples,
    // 1/N normalization already applied.
    // =========================================================================
    fft->inverse(freq_re, freq_im, time_buf);

    // =========================================================================
    // Step 6: fftshift + Blackman window + fftshift back.
    //
    // CORRECTNESS NOTE:
    //
    //   Problem: the inverse transform produces a zero-phase IR whose peak energy lives at
    //   n=0 (standard DFT circular-convolution convention). The standard Blackman
    //   window has its PEAK at n=(N-1)/2 and ZEROS at n=0 and n=N-1. Applying
    //   Blackman directly to the zero-phase IR therefore:
    //     • zeros the DC tap (n=0), which carries ~87% of the IR's total energy
    //       for a typical gain profile,
    //     • multiplies the tails (n=1..N/4) by small Blackman values (0..0.34),
    //     • multiplies the low-energy region near n=N/2 by ~1.0 where there is
    //       little signal to preserve.
    //   The net result is a massively distorted IR: significant low-frequency gain
    //   error and near-noise-floor output magnitude for typical AutoEQ profiles.
    //   Severity: significant audible distortion, not just a subtle loss.
    //
    //   Fix: fftshift before Blackman, fftshift back after Blackman.
    //     Step 6a: fftshift(time_buf, N) — moves peak from n=0 to n=N/2.
    //     Step 6b: Apply Blackman. Now blackman_coeff(N/2, N) ≈ 1.0 and the main
    //              lobe is correctly preserved; tails are tapered to zero.
    //     Step 6c: fftshift(time_buf, N) — moves peak back from n=N/2 to n=0.
    //
    //   The Kotlin normative reference (FirSynthesisReferenceTest.kt,
    //   synthesizeGraphicFirReference) implements this same fftshift-protected
    //   algorithm at steps 6–7. Both paths produce equivalent magnitude
    //   responses within float tolerance.
    //
    //   The early-return identity paths (flat table, zero/negative sample_rate)
    //   bypass this entire region.
    // =========================================================================

    // Step 6a: fftshift — move IR main lobe from n=0 to n=N/2.
    fftshift_inplace(time_buf, N);

    // Step 6b: Blackman window. Main lobe is now at n=N/2 where window ≈ 1.0.
    for (size_t n = 0; n < N; ++n) {
        time_buf[n] *= blackman_coeff((int)n, (int)N);   // double window; the per-tap trig is resampler_trig
    }

    // Step 6c: fftshift back — restore main lobe to n=0 for subsequent FFT step.
    fftshift_inplace(time_buf, N);

    // =========================================================================
    // Step 7: Minimum-phase conversion via real cepstrum / Hilbert method.
    // (Oppenheim & Schafer, Discrete-Time Signal Processing, §13.5)
    //
    //   X[k]     = FFT(h_windowed[n])
    //   c[n]     = IFFT(log(max(|X[k]|, 1e-6)))      // real cepstrum
    //   w[n]     = causal lifter:
    //                1   at n = 0
    //                2   for 0 < n < N/2
    //                0   for n > N/2
    //                1   at n = N/2
    //   H_min[k] = exp(FFT(w[n] * c[n]))
    //   h_min[n] = IFFT(H_min[k])                    // real part = min-phase IR
    //
    // Implementation notes:
    //   - forward / inverse operate on real sequences and produce /
    //     consume the half-spectrum split layout. The cepstrum sequence c[n]
    //     is real (we only need its magnitude spectrum from the windowed h),
    //     so we can use the real FFT throughout.
    //   - For the complex exponential step (exp(FFT(...))), the FFT of the
    //     windowed cepstrum produces a complex spectrum H_min[k]. We compute
    //     exp of each complex bin as:
    //       exp(re + i*im) = exp(re) * (cos(im) + i*sin(im))
    //   - Taking IFFT of H_min[k] yields a complex sequence; the imaginary part
    //     should be near-zero (numerical noise from the real-cepstrum assumption).
    //     We extract only the real part (out_taps).
    //
    // Step 7a: X[k] = FFT(h_windowed)
    // =========================================================================
    fft->forward(time_buf, freq_re, freq_im);
    // freq_re / freq_im now hold X[k] (N/2+1 complex bins).

    // Step 7b: c[n] = IFFT(log(max(|X[k]|, 1e-6)))
    // Build the log-magnitude spectrum in cep_re / cep_im, then iFFT into cep_buf.
    for (size_t k = 0; k <= N / 2; ++k) {
        double re  = freq_re[k];
        double im  = freq_im[k];
        double mag = std::sqrt(re * re + im * im);
        mag = std::fmax(mag, kMagFloor);
        double log_mag = trig::log(mag);  // natural log; IFFT gives real cepstrum
        // Write as real-only (imaginary = 0): this makes the IFFT output real.
        cep_re[k] = log_mag;
        cep_im[k] = 0.0;
    }
    fft->inverse(cep_re, cep_im, cep_buf);
    // cep_buf[n] now holds c[n], the real cepstrum of h_windowed.

    // Step 7c: Apply causal lifter w[n] to cep_buf in-place.
    //   w[0]   = 1  (keep DC)
    //   w[1..N/2-1] = 2  (double the causal half)
    //   w[N/2] = 1  (Nyquist — keep once, not doubled)
    //   w[N/2+1..N-1] = 0  (zero the anti-causal half)
    //
    // The lifter weight of 2 on the causal half (1..N/2-1) is what maps
    // the symmetric linear-phase IR into a causal (minimum-phase) system
    // by folding the negative-time energy onto positive time.
    cep_buf[0] *= 1.0;  // n=0: unchanged
    for (size_t n = 1; n < N / 2; ++n) {
        cep_buf[n] *= 2.0;
    }
    // n = N/2: keep once (multiply by 1 = no-op)
    for (size_t n = N / 2 + 1; n < N; ++n) {
        cep_buf[n] = 0.0;
    }

    // Step 7d: H_min[k] = exp(FFT(w[n] * c[n]))
    // FFT the windowed cepstrum → cep_re / cep_im (complex log-magnitude + phase).
    // Then exp() each complex bin to get H_min[k].
    fft->forward(cep_buf, cep_re, cep_im);
    // bin k holds the complex log-spectrum = log_re + i*log_im
    // exp(log_re + i*log_im) = exp(log_re) * (cos(log_im) + i*sin(log_im))
    //
    // Clamp log_re to a finite-exp range
    // to defend against pathological inputs where the windowed-cepstrum FFT could produce
    // coherent large-magnitude real parts (e.g., adversarial all-floor cepstrum at large N
    // could in principle reach N * 27.6 on the floor boundary, yielding exp() overflow to
    // IEEE infinity). 50 Nepers ≈ +434 dB — physically nonsensical but finite (and inside resampler_trig::exp's domain).
    // Real-world AutoEQ profiles produce moderate values; the clamp is defense in depth.
    constexpr double kLogReMaxNepers = 50.0;
    for (size_t k = 0; k <= N / 2; ++k) {
        double log_re = std::fmin(cep_re[k], kLogReMaxNepers);
        double log_im = cep_im[k];
        double mag_k  = trig::exp(log_re);
        double s_k, c_k;
        trig::sincos(log_im, &s_k, &c_k);
        cep_re[k] = mag_k * c_k;
        cep_im[k] = mag_k * s_k;
    }

    // Step 7e: h_min[n] = real(IFFT(H_min[k]))
    // inverse() writes N real samples; the real-FFT convention discards the
    // imaginary part (which is numerical noise under the real-cepstrum assumption).
    fft->inverse(cep_re, cep_im, out_taps);
    // out_taps now holds the minimum-phase impulse response, N samples.

    // =========================================================================
    // Cleanup
    // =========================================================================
    delete[] cep_im;
    delete[] cep_re;
    delete[] cep_buf;
    delete[] freq_im;
    delete[] freq_re;
    delete[] time_buf;
    delete fft;
}
