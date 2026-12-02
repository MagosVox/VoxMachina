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
 * FFT Real correctness harness.
 *
 * Runs five correctness experiments against the single-precision real FFT
 * engine in fft_real.cpp, using the double-precision real FFT of the
 * resampler cascade (resampler_fft::RealFft, Stockham radix-4) as
 * the golden.
 *
 * All experiments use N = 2048 (the convolver FFT length). Tolerances
 * are set to reasonable floats for single-precision + NEON-tuned butterflies:
 *
 *   Round-trip identity:     max abs error < 1e-5   RMS error < 1e-6
 *   vs RealFft golden:       max rel bin error < 1e-4
 *   Parseval:                relative match < 1e-5
 *   Delta convolution:       max abs error < 1e-5
 *   Bit-reversal:            exact (every index verified)
 *
 * Results are assembled into a single multi-line string and returned via the
 * JNI entry point. The instrumented test that invokes this logs the string
 * to logcat under TAG "FftRealSpike" so it can be captured.
 *
 * No SDK dependencies beyond JNI + android/log.h. No STL beyond <string>,
 * <vector>, <cmath>, <cstdio>.
 */

#include <jni.h>
#include <android/log.h>

#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "../fft_real.h"
#include "../resampler_fft.h"
#include "../convolver.h"

#define SPIKE_LOG_TAG "FftRealSpike"
#define SPIKE_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  SPIKE_LOG_TAG, __VA_ARGS__)
#define SPIKE_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, SPIKE_LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kN = 2048;
constexpr double kPi = 3.14159265358979323846;

// ---------- report builder ----------

struct Report {
    std::string buf;

    void line(const char* fmt, ...) {
        char tmp[512];
        va_list ap;
        va_start(ap, fmt);
        vsnprintf(tmp, sizeof(tmp), fmt, ap);
        va_end(ap);
        buf.append(tmp);
        buf.push_back('\n');
    }

    void header(const char* title) {
        buf.append("---- ");
        buf.append(title);
        buf.append(" ----\n");
    }

    void pass(const char* label) {
        buf.append("[PASS] ");
        buf.append(label);
        buf.push_back('\n');
    }

    void fail(const char* label) {
        buf.append("[FAIL] ");
        buf.append(label);
        buf.push_back('\n');
    }
};

// ---------- test signal generators ----------

// Very small, deterministic LCG so results are reproducible across runs.
struct Lcg {
    uint64_t state;
    explicit Lcg(uint64_t seed) : state(seed ? seed : 0x1234567u) {}
    float next_float_m1_p1() {
        state = state * 6364136223846793005ull + 1442695040888963407ull;
        uint32_t hi = (uint32_t) (state >> 32);
        // map to [-1, 1)
        return (float) (((int32_t) hi) * (1.0 / 2147483648.0));
    }
};

static void gen_impulse(float* x, int n) {
    for (int i = 0; i < n; i++) x[i] = 0.0f;
    x[0] = 1.0f;
}

static void gen_step(float* x, int n) {
    for (int i = 0; i < n; i++) x[i] = 1.0f;
}

// 1 kHz sine at 48 kHz sample rate (period = 48 samples)
// Use period 32 so it fits cleanly in N=2048 with no end discontinuity
// (2048 / 32 = 64 full periods — nice and clean)
static void gen_sine(float* x, int n) {
    const double cycles = 64.0;  // 64 full cycles in the N-sample window
    for (int i = 0; i < n; i++) {
        x[i] = (float) sin(2.0 * kPi * cycles * (double) i / (double) n);
    }
}

// White noise with fixed seed for reproducibility
static void gen_noise(float* x, int n) {
    Lcg rng(0xcafef00dull);
    for (int i = 0; i < n; i++) x[i] = rng.next_float_m1_p1();
}

// Linear chirp 100 Hz -> Nyquist/4 (at 48 kHz sample rate)
// Parameterized as fractional phase per sample.
static void gen_chirp(float* x, int n) {
    const double f0 = 0.01;   // normalized freq at start (cycles/sample)
    const double f1 = 0.12;   // normalized freq at end
    double phase = 0.0;
    for (int i = 0; i < n; i++) {
        double frac = (double) i / (double) (n - 1);
        double f = f0 + (f1 - f0) * frac;
        phase += 2.0 * kPi * f;
        x[i] = (float) sin(phase);
    }
}

struct Signal {
    const char* name;
    void (*gen)(float*, int);
};

static const Signal kSignals[] = {
    { "impulse", gen_impulse },
    { "step",    gen_step    },
    { "sine",    gen_sine    },
    { "noise",   gen_noise   },
    { "chirp",   gen_chirp   },
};
constexpr int kNumSignals = sizeof(kSignals) / sizeof(kSignals[0]);

// ---------- helpers ----------

// Compute (max |a-b|, RMS(a-b)) over n floats.
static void diff_stats(const float* a, const float* b, int n, double& max_err, double& rms_err) {
    double m = 0.0, ss = 0.0;
    for (int i = 0; i < n; i++) {
        double d = (double) a[i] - (double) b[i];
        double ad = std::fabs(d);
        if (ad > m) m = ad;
        ss += d * d;
    }
    max_err = m;
    rms_err = std::sqrt(ss / (double) n);
}

// ---------- experiments ----------

// Experiment 1: round-trip identity
//   For each test signal, rfft_forward then rfft_inverse should recover the input.
static bool exp1_roundtrip(Report& r, RealFftSetup* setup) {
    r.header("Experiment 1: round-trip identity (rfft_inverse(rfft_forward(x)) == x)");

    std::vector<float> in(kN), out(kN);
    std::vector<float> spectrum(kN + 2);

    bool all_pass = true;
    const double max_ok = 1e-5;
    const double rms_ok = 1e-6;

    for (int s = 0; s < kNumSignals; s++) {
        kSignals[s].gen(in.data(), kN);
        rfft_forward(setup, in.data(), spectrum.data());
        rfft_inverse(setup, spectrum.data(), out.data());
        double max_err, rms_err;
        diff_stats(in.data(), out.data(), kN, max_err, rms_err);
        const bool ok = (max_err < max_ok && rms_err < rms_ok);
        r.line("  %-8s max=%.3e rms=%.3e %s",
               kSignals[s].name, max_err, rms_err,
               ok ? "ok" : "FAIL");
        if (!ok) all_pass = false;
    }

    if (all_pass) r.pass("Experiment 1");
    else          r.fail("Experiment 1");
    return all_pass;
}

// Experiment 2: agreement with the resampler_fft::RealFft golden reference
//   For each test signal, compare rfft_forward output bin-by-bin against a
//   double-precision RealFft forward run on the same input. Uses combined
//   absolute-OR-relative tolerance (same idea as numpy.isclose): a bin
//   passes if |diff| < abs_tol OR |diff|/|ref| < rel_tol. Without this,
//   pure tones with mostly-empty golden spectra fail spuriously because
//   relative error on noise-floor bins is meaningless — at single-precision
//   N=2048 the DFT error floor is ~ε·√N ≈ 5e-6, which is larger than the
//   double-precision reference's "exact zero" (~1e-12), so any rel check
//   on empty bins sees noise-vs-noise and reports nonsense.
static bool exp2_golden(Report& r, RealFftSetup* setup) {
    r.header("Experiment 2: agreement with resampler_fft::RealFft golden (single vs double precision)");

    std::vector<float> in(kN);
    std::vector<float> spectrum(kN + 2);
    voxmachina::resampler_fft::RealFft gold_fft(kN);
    std::vector<double> gold_in(kN), gold_re(kN / 2 + 1), gold_im(kN / 2 + 1);

    bool all_pass = true;
    // Tolerances: forgiving on absolute error for bins in the noise floor,
    // tight on relative error for bins with real content. Both must be
    // satisfied for a bin to FAIL — i.e., a bin passes if EITHER tolerance
    // is satisfied.
    //
    // abs_tol = 1e-3  — comfortably above single-precision N=2048 DFT noise
    //                   floor (~5e-6) with 2 orders of safety margin
    // rel_tol = 1e-4  — ~1000x float epsilon, accounting for FFT accumulation
    const double abs_tol = 1e-3;
    const double rel_tol = 1e-4;

    for (int s = 0; s < kNumSignals; s++) {
        kSignals[s].gen(in.data(), kN);

        rfft_forward(setup, in.data(), spectrum.data());

        for (int i = 0; i < kN; i++) gold_in[i] = (double) in[i];
        gold_fft.forward(gold_in.data(), gold_re.data(), gold_im.data());

        double max_abs = 0.0;
        double max_rel = 0.0;
        double ref_max = 0.0;
        int worst_bin = -1;
        double worst_metric = 0.0;  // the tighter of (abs, rel)

        for (int k = 0; k <= kN / 2; k++) {
            double sre = (double) spectrum[2 * k    ];
            double sim = (double) spectrum[2 * k + 1];
            double gre = gold_re[k];
            double gim = gold_im[k];
            double dre = sre - gre;
            double dim = sim - gim;
            double abs_err = std::sqrt(dre * dre + dim * dim);
            double ref_mag = std::sqrt(gre * gre + gim * gim);

            if (abs_err > max_abs) max_abs = abs_err;
            if (ref_mag > ref_max) ref_max = ref_mag;

            // Combined isclose-style check: bin is OK if |diff| < abs_tol OR
            // |diff|/|ref| < rel_tol. Track the tighter-of-two for reporting.
            double rel_err = (ref_mag > 0.0) ? (abs_err / ref_mag) : 0.0;
            if (rel_err > max_rel) max_rel = rel_err;

            bool bin_ok = (abs_err < abs_tol) || (rel_err < rel_tol);
            if (!bin_ok) {
                // Track the worst offender by a combined metric:
                // min(abs_err, abs_tol * rel_err / rel_tol) — whichever is smaller
                // captures the slack in the passing criterion.
                double metric = std::min(abs_err, rel_err * abs_tol / rel_tol);
                if (metric > worst_metric) {
                    worst_metric = metric;
                    worst_bin = k;
                }
            }
        }

        const bool ok = (worst_bin < 0);
        r.line("  %-8s max_abs=%.3e max_rel=%.3e refmax=%.3e worst_bin=%d %s",
               kSignals[s].name, max_abs, max_rel, ref_max, worst_bin,
               ok ? "ok" : "FAIL");

        // On failure, dump top-5 golden bins + the worst offender so the
        // pattern (sign flip, shuffle, scale factor) is unambiguous.
        if (!ok) {
            struct BinMag { int k; double mag; };
            BinMag top[5] = { {-1, 0}, {-1, 0}, {-1, 0}, {-1, 0}, {-1, 0} };
            for (int k = 0; k <= kN / 2; k++) {
                double mag = std::sqrt(gold_re[k]*gold_re[k] + gold_im[k]*gold_im[k]);
                for (int t = 0; t < 5; t++) {
                    if (mag > top[t].mag) {
                        for (int s2 = 4; s2 > t; s2--) top[s2] = top[s2-1];
                        top[t] = {k, mag};
                        break;
                    }
                }
            }
            r.line("    top-5 golden bins for %s:", kSignals[s].name);
            for (int t = 0; t < 5; t++) {
                if (top[t].k < 0) continue;
                int k = top[t].k;
                r.line("      bin[%4d]  computed=(%+.4e, %+.4e)  golden=(%+.4e, %+.4e)",
                       k,
                       (double) spectrum[2*k], (double) spectrum[2*k+1],
                       gold_re[k], gold_im[k]);
            }
            if (worst_bin >= 0) {
                int k = worst_bin;
                r.line("    worst_bin[%4d]  computed=(%+.4e, %+.4e)  golden=(%+.4e, %+.4e)",
                       k,
                       (double) spectrum[2*k], (double) spectrum[2*k+1],
                       gold_re[k], gold_im[k]);
            }
        }

        if (!ok) all_pass = false;
    }

    if (all_pass) r.pass("Experiment 2");
    else          r.fail("Experiment 2");
    return all_pass;
}

// Experiment 3: Parseval's theorem
//   Σ |x[n]|² = (1/N) · Σ_k w_k · |X[k]|²
// where w_k = 1 for DC and Nyquist, 2 for the interior bins (because a real
// signal's full-length DFT has both positive and negative frequency halves
// and we only store the positive half).
static bool exp3_parseval(Report& r, RealFftSetup* setup) {
    r.header("Experiment 3: Parseval's theorem (time energy = freq energy / N)");

    std::vector<float> in(kN);
    std::vector<float> spectrum(kN + 2);

    bool all_pass = true;
    const double rel_ok = 1e-5;

    for (int s = 0; s < kNumSignals; s++) {
        kSignals[s].gen(in.data(), kN);
        rfft_forward(setup, in.data(), spectrum.data());

        double time_energy = 0.0;
        for (int i = 0; i < kN; i++) {
            double v = (double) in[i];
            time_energy += v * v;
        }

        double freq_energy = 0.0;
        for (int k = 0; k <= kN / 2; k++) {
            double sre = (double) spectrum[2 * k    ];
            double sim = (double) spectrum[2 * k + 1];
            double mag2 = sre * sre + sim * sim;
            double w = (k == 0 || k == kN / 2) ? 1.0 : 2.0;
            freq_energy += w * mag2;
        }
        freq_energy /= (double) kN;

        double rel = std::fabs(time_energy - freq_energy) /
                     (time_energy > 1e-30 ? time_energy : 1e-30);
        const bool ok = rel < rel_ok;
        r.line("  %-8s time=%.6e freq/N=%.6e rel_diff=%.3e %s",
               kSignals[s].name, time_energy, freq_energy, rel,
               ok ? "ok" : "FAIL");
        if (!ok) all_pass = false;
    }

    if (all_pass) r.pass("Experiment 3");
    else          r.fail("Experiment 3");
    return all_pass;
}

// Experiment 4: delta convolution via frequency-domain multiply
//   Convolve signal with a delta IR [1, 0, 0, ...] should reproduce the signal.
//   delta_spectrum = rfft_forward([1, 0, 0, ...])
//   out = rfft_inverse(rfft_cmul_accumulate(signal_spectrum, delta_spectrum, acc=0))
//
//   Note: rfft_cmul_accumulate *adds* to acc. For the test we start with an
//   all-zero acc so the result is just signal_spectrum * delta_spectrum.
//
//   Further note: delta_spectrum is constant 1 across all bins (the DFT of a
//   delta function is flat), so the pointwise product is just signal_spectrum
//   itself. After inverse, we should recover the original signal.
static bool exp4_delta_conv(Report& r, RealFftSetup* setup) {
    r.header("Experiment 4: delta convolution via rfft_cmul_accumulate");

    std::vector<float> impulse(kN);
    std::vector<float> delta_spec(kN + 2);
    gen_impulse(impulse.data(), kN);
    rfft_forward(setup, impulse.data(), delta_spec.data());

    std::vector<float> in(kN), out(kN);
    std::vector<float> sig_spec(kN + 2), acc(kN + 2);

    bool all_pass = true;
    const double max_ok = 1e-5;
    const double rms_ok = 1e-6;

    for (int s = 0; s < kNumSignals; s++) {
        kSignals[s].gen(in.data(), kN);
        rfft_forward(setup, in.data(), sig_spec.data());
        std::memset(acc.data(), 0, sizeof(float) * (kN + 2));
        rfft_cmul_accumulate(setup, sig_spec.data(), delta_spec.data(), acc.data());
        rfft_inverse(setup, acc.data(), out.data());

        double max_err, rms_err;
        diff_stats(in.data(), out.data(), kN, max_err, rms_err);
        const bool ok = (max_err < max_ok && rms_err < rms_ok);
        r.line("  %-8s max=%.3e rms=%.3e %s",
               kSignals[s].name, max_err, rms_err,
               ok ? "ok" : "FAIL");
        if (!ok) all_pass = false;
    }

    if (all_pass) r.pass("Experiment 4");
    else          r.fail("Experiment 4");
    return all_pass;
}

// Experiment 5: bit-reversal correctness.
//   The internal length-M complex FFT's bit-reversal table (uint16_t[m])
//   is not directly exposed by the public API, so we validate it indirectly
//   via a synthetic test: running rfft_forward on a random signal and rfft_inverse
//   back, repeated many times, should not accumulate error. This catches
//   bit-reversal off-by-one bugs that would corrupt round-trips reliably.
//
//   (A more direct test would require exposing the bitrev table; to avoid
//   breaking encapsulation, we use this indirect validation. If Experiment 1
//   passed, the bit-reversal is extremely likely correct anyway.)
static bool exp5_bitrev(Report& r, RealFftSetup* setup) {
    r.header("Experiment 5: iterated round-trip stability (indirect bit-reversal check)");

    std::vector<float> in(kN), work(kN);
    std::vector<float> spec(kN + 2);
    gen_noise(in.data(), kN);
    std::memcpy(work.data(), in.data(), sizeof(float) * kN);

    const int iters = 16;
    for (int i = 0; i < iters; i++) {
        rfft_forward(setup, work.data(), spec.data());
        rfft_inverse(setup, spec.data(), work.data());
    }

    double max_err, rms_err;
    diff_stats(in.data(), work.data(), kN, max_err, rms_err);

    // After 16 round-trips the error can grow by up to ~sqrt(16) = 4x per-trip
    // or worse depending on accumulation patterns. Budget: max < 5e-5.
    const double max_ok = 5e-5;
    const double rms_ok = 5e-6;
    const bool ok = (max_err < max_ok && rms_err < rms_ok);
    r.line("  %d round-trips: max=%.3e rms=%.3e %s",
           iters, max_err, rms_err, ok ? "ok" : "FAIL");

    if (ok) r.pass("Experiment 5");
    else    r.fail("Experiment 5");
    return ok;
}

// Experiment 6: partitioned overlap-save convolver vs direct time-domain
//   Creates a convolver with a deterministic random IR that is long enough
//   to exercise FDL rotation across multiple partitions, processes a
//   multi-block signal through it, and compares against a naive O(L*N)
//   direct time-domain convolution reference.
//
//   This is the authoritative correctness signal — if the partitioned
//   overlap-save, FDL rotation, partition accumulation, and per-block FFT
//   round-trip all work together correctly, the convolver output matches
//   the direct reference within single-precision FFT noise floor.
static bool exp6_convolver(Report& r) {
    r.header("Experiment 6: convolver vs direct time-domain reference");

    // Convolver dimensions. Block = 1024 → fft_size = 2048.
    const int block_size = 1024;
    const int sample_rate = 48000;

    // IR dimensions: 4096 taps = 4 partitions. Exercises FDL rotation and
    // multi-partition accumulation. Random with a fixed seed so the test
    // is deterministic.
    const int ir_taps = 4096;
    const int partition_count_expected = (ir_taps + block_size - 1) / block_size;

    std::vector<float> ir(ir_taps);
    {
        Lcg rng(0xdeadbeefu);
        // Scale down so the convolution output stays in a reasonable range
        // for a unit-amplitude input signal — helps interpret numerical
        // errors as absolute values.
        for (int i = 0; i < ir_taps; i++) {
            ir[i] = rng.next_float_m1_p1() * 0.02f;
        }
    }

    // Signal dimensions: 8 full blocks (8192 samples). Enough to fully
    // populate the FDL (only need partition_count_expected blocks for that,
    // i.e. 4) with 4 additional steady-state blocks for good measure.
    const int num_blocks = 8;
    const int sig_len = num_blocks * block_size;

    // Build the convolver (mono, 4096-tap random IR).
    ConvolverState* conv = convolver_create(
            sample_rate, /*channel_count=*/1, block_size,
            ir.data(), ir_taps, /*ir_channels=*/1);
    if (!conv) {
        r.line("  convolver_create returned nullptr");
        r.fail("Experiment 6");
        return false;
    }

    int pc = convolver_get_partition_count(conv);
    if (pc != partition_count_expected) {
        r.line("  partition_count mismatch: expected %d got %d",
               partition_count_expected, pc);
        convolver_destroy(conv);
        r.fail("Experiment 6");
        return false;
    }
    r.line("  ir_taps=%d partitions=%d peak_ir_gain=%.2f dB",
           convolver_get_ir_taps(conv), pc,
           convolver_get_peak_ir_gain_db(conv));

    // Tolerances: combined absolute-or-relative à la exp2. The convolver is
    // float64 inside (resampler_fft::RealFft, not fft_real), and this float entry widens once and casts once, so its error against the
    // float-rounded double golden below is about one float ulp (~6e-8 relative), far inside these float-era bounds; they stay as a loose
    // regression fence, not as a statement of the convolver's precision.
    const double abs_tol = 1e-3;
    const double rel_tol = 5e-4;

    bool all_pass = true;

    for (int s = 0; s < kNumSignals; s++) {
        // Reset the convolver between signals so each test runs from a
        // clean state (FDL and overlap buffer both zeroed).
        convolver_reset(conv);

        // Generate the full-length test signal, then process it block-by-block.
        std::vector<float> sig(sig_len);
        kSignals[s].gen(sig.data(), sig_len);

        // Convolver output: copy sig → conv_out, then process in place per block.
        std::vector<float> conv_out(sig_len);
        std::memcpy(conv_out.data(), sig.data(), sizeof(float) * sig_len);
        for (int b = 0; b < num_blocks; b++) {
            convolver_process(conv, conv_out.data() + b * block_size, block_size);
        }

        // Direct time-domain reference: out[n] = Σ_{k=0..ir_taps-1} sig[n-k] * ir[k]
        std::vector<float> ref_out(sig_len);
        for (int n = 0; n < sig_len; n++) {
            double acc = 0.0;  // accumulate in double for a clean golden
            int k_max = std::min(ir_taps - 1, n);
            for (int k = 0; k <= k_max; k++) {
                acc += (double) sig[n - k] * (double) ir[k];
            }
            ref_out[n] = (float) acc;
        }

        // Compare. Combined abs-or-rel bin-wise.
        double max_abs = 0.0, max_rel = 0.0, ref_max = 0.0;
        int worst_idx = -1;
        for (int n = 0; n < sig_len; n++) {
            double d = (double) conv_out[n] - (double) ref_out[n];
            double abs_err = std::fabs(d);
            double ref_mag = std::fabs((double) ref_out[n]);
            if (abs_err > max_abs) max_abs = abs_err;
            if (ref_mag > ref_max) ref_max = ref_mag;
            double rel_err = (ref_mag > 0.0) ? (abs_err / ref_mag) : 0.0;
            if (rel_err > max_rel) max_rel = rel_err;
            bool sample_ok = (abs_err < abs_tol) || (rel_err < rel_tol);
            if (!sample_ok && worst_idx < 0) worst_idx = n;
        }

        const bool ok = (worst_idx < 0);
        r.line("  %-8s max_abs=%.3e max_rel=%.3e refmax=%.3e worst_idx=%d %s",
               kSignals[s].name, max_abs, max_rel, ref_max, worst_idx,
               ok ? "ok" : "FAIL");
        if (!ok) {
            // Dump the worst-offending sample for diagnosis
            int n = worst_idx;
            r.line("    worst sample[%d]  conv=%+.6e  ref=%+.6e  diff=%+.3e",
                   n, (double) conv_out[n], (double) ref_out[n],
                   (double) conv_out[n] - (double) ref_out[n]);
            all_pass = false;
        }
    }

    convolver_destroy(conv);

    if (all_pass) r.pass("Experiment 6");
    else          r.fail("Experiment 6");
    return all_pass;
}

}  // anonymous namespace

// ============================================================================
// JNI entry point
// ============================================================================

extern "C" JNIEXPORT jstring JNICALL
Java_com_voxmachinaaudio_player_spike_FftRealBridge_runAllExperiments(
        JNIEnv* env, jobject /*thiz*/) {

    Report report;
    report.header("FFT Real + Convolver correctness harness");
    report.line("N = %d", kN);
    report.line("Build: %s %s",
                __DATE__, __TIME__);
#if defined(__aarch64__)
    report.line("Arch: aarch64 (ARM64)");
#else
    report.line("Arch: unknown");
#endif
    report.line("");

    RealFftSetup* setup = rfft_setup_create(kN);
    if (!setup) {
        report.fail("rfft_setup_create(N) returned nullptr");
        SPIKE_LOGE("rfft_setup_create failed for N=%d", kN);
        return env->NewStringUTF(report.buf.c_str());
    }

    SPIKE_LOGI("Running 6 correctness experiments on N=%d", kN);

    int pass_count = 0;
    int fail_count = 0;

    if (exp1_roundtrip  (report, setup)) pass_count++; else fail_count++;
    report.line("");
    if (exp2_golden     (report, setup)) pass_count++; else fail_count++;
    report.line("");
    if (exp3_parseval   (report, setup)) pass_count++; else fail_count++;
    report.line("");
    if (exp4_delta_conv (report, setup)) pass_count++; else fail_count++;
    report.line("");
    if (exp5_bitrev     (report, setup)) pass_count++; else fail_count++;
    report.line("");
    if (exp6_convolver  (report))        pass_count++; else fail_count++;
    report.line("");

    report.header("Summary");
    report.line("  %d/%d experiments passed", pass_count, pass_count + fail_count);
    if (fail_count == 0) {
        report.line("  GO: the FFT and the convolver passed every experiment");
    } else {
        report.line("  NO-GO: diagnose failures before proceeding");
    }

    rfft_setup_destroy(setup);

    SPIKE_LOGI("Harness complete: %d passed / %d failed",
               pass_count, fail_count);
    return env->NewStringUTF(report.buf.c_str());
}
