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
 * Single-precision real FFT engine for the convolver.
 *
 * Layered implementation (inside-out):
 *
 *   1. Low-level radix-2 DIT complex FFT (cfft_inplace)
 *        - Works on length-M complex arrays in interleaved real/imag layout.
 *        - Bit-reversal permutation, log2(M) butterfly stages.
 *        - Scalar clarity-first implementation; NEON kernels at stages s >= 2
 *          for butterflies where the contiguous group size is a multiple of 4.
 *
 *   2. Real FFT via Sorensen half-length complex FFT (rfft_forward / rfft_inverse)
 *        - For a real input x[n] of length N, pack even/odd samples as the
 *          real/imag parts of a half-length complex array g[k] = x[2k] + i x[2k+1].
 *        - Run a length-(N/2) complex FFT on g to get G[k].
 *        - Apply the real-FFT extraction step to recover the N/2+1 bins of X
 *          using the standard even/odd DFT identity (Sorensen 1987).
 *        - Inverse mirror: collapse N/2+1 bins into a length-(N/2) complex
 *          input, run inverse complex FFT, unpack into N real samples, /N.
 *
 *   3. Frequency-domain element-wise complex multiply-accumulate
 *        - Trivial pointwise loop across N/2+1 bins; easy SIMD candidate.
 *
 * Twiddle tables and bit-reversal indices are precomputed in double precision
 * at setup time and stored as float32.
 *
 * Correctness is validated by spikes/fft_real_spike.cpp against the golden
 * reference resampler_fft::RealFft (double precision).
 */

#include "fft_real.h"

#include <cmath>
#include <cstdlib>
#include <cstring>
#include <new>
#include <android/log.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define RFFT_USE_NEON 1
#else
#define RFFT_USE_NEON 0
#endif

#define RFFT_LOG_TAG "FftReal"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  RFFT_LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, RFFT_LOG_TAG, __VA_ARGS__)

static constexpr double kPi = 3.14159265358979323846;

// ============================================================================
// Setup struct
// ============================================================================

/**
 * RealFftSetup holds all precomputed tables for a single transform length n.
 *
 *   n             — real transform length (power of 2, >= 32)
 *   m = n / 2     — length of the internal complex FFT
 *
 *   bitrev[m]     — bit-reversal permutation indices for the length-m complex
 *                   FFT (uint16_t since m is bounded by 32768 for any practical
 *                   audio FFT; N=65536 → m=32768 fits in uint16_t).
 *
 *   twiddles[m]   — complex twiddles for the length-m DIT butterflies, stored
 *                   as pairs of float32 (real, imag). Layout:
 *                     stage s=1 (len=2): 1 twiddle     at twiddles[0..1]
 *                     stage s=2 (len=4): 2 twiddles    at twiddles[2..5]
 *                     stage s=3 (len=8): 4 twiddles    at twiddles[6..13]
 *                     ...
 *                     stage s=log2(m) (len=m): m/2 twiddles
 *                   Total floats used: 2 * (1 + 2 + 4 + ... + m/2) = 2*(m-1),
 *                   so we allocate twiddles[2*m] for headroom and clean alloc.
 *
 *   rfft_tw[n]    — extraction twiddles A_k for the real-FFT pack/unpack step.
 *                   A_k = 0.5 * (1 - sin(2πk/n)) - i * 0.5 * cos(2πk/n)
 *                   for k in [0, m). Stored as (real, imag) float pairs, so
 *                   2*m = n floats total. B_k and the conjugates are derived
 *                   from A_k in the hot path (no extra trig).
 */
struct RealFftSetup {
    int n;                // real transform length
    int m;                // n / 2, length of internal complex FFT
    int log2_m;           // log2(m)

    uint16_t* bitrev;     // [m]          bit-reversal indices
    float* twiddles;      // [2*m]        butterfly twiddles (real, imag interleaved)
    float* rfft_tw;       // [n]          real-FFT extraction twiddles A_k, k in [0, m)
    float* scratch;       // [2*m]        scratch buffer for internal cfft input
};

// ============================================================================
// Init-time helpers
// ============================================================================

static bool is_power_of_two(int n) {
    return n > 0 && (n & (n - 1)) == 0;
}

static int ilog2(int n) {
    int k = 0;
    while ((1 << k) < n) k++;
    return k;
}

// ============================================================================
// Low-level: radix-2 DIT complex FFT, in-place
// ============================================================================

#if RFFT_USE_NEON
/**
 * NEON butterfly kernel for stages with half >= 4 (i.e. len >= 8).
 *
 * Processes 4 butterflies per iteration using the vld2q_f32 deinterleave
 * trick: a block of 4 consecutive complex values (8 floats) is loaded as
 * two float32x4_t vectors holding the real and imaginary lanes separately.
 * Complex multiply and butterfly add/sub then collapse to plain real-lane
 * FMAs with no shuffles in the hot path.
 *
 * Only invoked when half is a multiple of 4. For radix-2 FFT, half is
 * always a power of 2, so half >= 4 implies half is divisible by 4.
 */
static inline void cfft_butterfly_neon(
        float* data, const float* tw_stage, int m, int len, bool inverse) {
    const int half = len >> 1;
    for (int i = 0; i < m; i += len) {
        for (int j = 0; j < half; j += 4) {
            // Load 4 u complex values (8 floats), deinterleaved:
            //   u.val[0] = [u0.re, u1.re, u2.re, u3.re]
            //   u.val[1] = [u0.im, u1.im, u2.im, u3.im]
            float32x4x2_t u = vld2q_f32(&data[2 * (i + j)]);
            float32x4x2_t v = vld2q_f32(&data[2 * (i + j + half)]);

            // 4 twiddles, deinterleaved. For inverse, conjugate by negating
            // the imag lane once per load (not per butterfly).
            float32x4x2_t w = vld2q_f32(&tw_stage[2 * j]);
            float32x4_t w_re = w.val[0];
            float32x4_t w_im = inverse ? vnegq_f32(w.val[1]) : w.val[1];

            // Complex multiply: t = w * v
            //   t_re = w_re * v_re - w_im * v_im
            //   t_im = w_re * v_im + w_im * v_re
            float32x4_t t_re = vmulq_f32(w_re, v.val[0]);
            t_re = vmlsq_f32(t_re, w_im, v.val[1]);
            float32x4_t t_im = vmulq_f32(w_re, v.val[1]);
            t_im = vmlaq_f32(t_im, w_im, v.val[0]);

            // Butterfly: new_u = u + t, new_v = u - t
            float32x4x2_t new_u;
            new_u.val[0] = vaddq_f32(u.val[0], t_re);
            new_u.val[1] = vaddq_f32(u.val[1], t_im);
            float32x4x2_t new_v;
            new_v.val[0] = vsubq_f32(u.val[0], t_re);
            new_v.val[1] = vsubq_f32(u.val[1], t_im);

            vst2q_f32(&data[2 * (i + j)],        new_u);
            vst2q_f32(&data[2 * (i + j + half)], new_v);
        }
    }
}
#endif  // RFFT_USE_NEON

/**
 * Scalar butterfly kernel, used for stages with half < 4 (stages 1 and 2
 * in a radix-2 FFT, where there aren't enough contiguous butterflies to
 * fill a 4-wide SIMD register) and as the fallback when NEON is unavailable.
 */
static inline void cfft_butterfly_scalar(
        float* data, const float* tw_stage, int m, int len, bool inverse) {
    const int half = len >> 1;
    for (int i = 0; i < m; i += len) {
        for (int j = 0; j < half; j++) {
            float wRe = tw_stage[2*j    ];
            float wIm = tw_stage[2*j + 1];
            if (inverse) wIm = -wIm;

            const int u = i + j;
            const int v = i + j + half;

            float uRe = data[2*u    ];
            float uIm = data[2*u + 1];
            float vRe = data[2*v    ];
            float vIm = data[2*v + 1];

            // t = w * data[v]
            float tRe = wRe * vRe - wIm * vIm;
            float tIm = wRe * vIm + wIm * vRe;

            // data[v] = data[u] - t
            data[2*v    ] = uRe - tRe;
            data[2*v + 1] = uIm - tIm;

            // data[u] = data[u] + t
            data[2*u    ] = uRe + tRe;
            data[2*u + 1] = uIm + tIm;
        }
    }
}

/**
 * Single-precision in-place radix-2 Cooley-Tukey DIT complex FFT.
 *
 * Layout: data[2*k + 0] = real, data[2*k + 1] = imag, for k in [0, m).
 * Bit-reversal permutation applied first, then log2(m) butterfly stages.
 *
 * Twiddles are precomputed in setup->twiddles, one group per stage.
 * Butterfly dispatch: NEON kernel for stages where half >= 4 (stages 3+
 * at m=1024 that's 8 of 10 stages and ~99% of the butterfly work), scalar
 * fallback for stages 1 and 2 and for non-NEON builds.
 *
 * @param setup   fft setup (provides bitrev + twiddles)
 * @param data    length-m complex array, interleaved real/imag (2*m floats)
 * @param inverse false = forward, true = inverse (conjugated twiddles)
 */
static void cfft_inplace(const RealFftSetup* setup, float* data, bool inverse) {
    const int m = setup->m;
    const uint16_t* br = setup->bitrev;
    const float* tw_all = setup->twiddles;

    // Bit-reversal permutation (scalar; happens once per transform, cheap)
    for (int i = 0; i < m; i++) {
        int j = br[i];
        if (i < j) {
            float re_i = data[2*i    ];
            float im_i = data[2*i + 1];
            data[2*i    ] = data[2*j    ];
            data[2*i + 1] = data[2*j + 1];
            data[2*j    ] = re_i;
            data[2*j + 1] = im_i;
        }
    }

    // Butterfly stages. len = 2, 4, 8, ..., m.
    // Stage s has (len/2) unique twiddles; all stages together use m-1 twiddles.
    int tw_offset = 0;  // into setup->twiddles
    for (int len = 2; len <= m; len <<= 1) {
        const int half = len >> 1;
        const float* tw_stage = tw_all + 2 * tw_offset;
        tw_offset += half;

#if RFFT_USE_NEON
        if (half >= 4) {
            cfft_butterfly_neon(data, tw_stage, m, len, inverse);
            continue;
        }
#endif
        cfft_butterfly_scalar(data, tw_stage, m, len, inverse);
    }
}

// ============================================================================
// Setup create / destroy
// ============================================================================

RealFftSetup* rfft_setup_create(int n) {
    if (!is_power_of_two(n) || n < 32) {
        LOGE("rfft_setup_create: invalid n=%d (must be power of 2, >= 32)", n);
        return nullptr;
    }

    const int m = n / 2;
    if (m > 32768) {
        // Limit bitrev to uint16_t range
        LOGE("rfft_setup_create: n=%d too large (m > 32768)", n);
        return nullptr;
    }
    const int log2_m = ilog2(m);

    auto* setup = new (std::nothrow) RealFftSetup;
    if (!setup) return nullptr;
    setup->n = n;
    setup->m = m;
    setup->log2_m = log2_m;
    setup->bitrev   = nullptr;
    setup->twiddles = nullptr;
    setup->rfft_tw  = nullptr;
    setup->scratch  = nullptr;

    setup->bitrev   = new (std::nothrow) uint16_t[m];
    setup->twiddles = new (std::nothrow) float[2 * m];
    setup->rfft_tw  = new (std::nothrow) float[n];             // m = n/2 complex values
    setup->scratch  = new (std::nothrow) float[2 * m];

    if (!setup->bitrev || !setup->twiddles || !setup->rfft_tw || !setup->scratch) {
        rfft_setup_destroy(setup);
        return nullptr;
    }

    // ---- bit-reversal table for length m ----
    // Standard mirror algorithm: bitrev[i] = reverse of the low log2_m bits of i.
    for (int i = 0; i < m; i++) {
        unsigned int r = 0;
        unsigned int v = (unsigned int) i;
        for (int b = 0; b < log2_m; b++) {
            r = (r << 1) | (v & 1u);
            v >>= 1;
        }
        setup->bitrev[i] = (uint16_t) r;
    }

    // ---- butterfly twiddles ----
    // For stage with len in {2, 4, ..., m} we need len/2 twiddles:
    //     w_j = exp(-2*pi*i * j / len),  j in [0, len/2)
    // Forward-only; the inverse path conjugates on the fly in cfft_inplace.
    // All math in double precision, stored as float32.
    {
        int off = 0;  // float-pair index (into logical twiddle sequence)
        for (int len = 2; len <= m; len <<= 1) {
            const int half = len >> 1;
            const double ang_base = -2.0 * kPi / (double) len;
            for (int j = 0; j < half; j++) {
                double a = ang_base * (double) j;
                setup->twiddles[2 * (off + j)    ] = (float) cos(a);
                setup->twiddles[2 * (off + j) + 1] = (float) sin(a);
            }
            off += half;
        }
        // sanity: total twiddles used should be m - 1
        // (1 + 2 + 4 + ... + m/2 = m - 1)
    }

    // ---- real-FFT extraction twiddles (Sorensen half-length method) ----
    // A_k = 0.5 * (1 - i * e^{-2πi k/n}) = 0.5*(1 - sin(θ)) - 0.5i*cos(θ)
    // where θ = 2πk/n. B_k = 1 - Re(A_k) - i*Im(A_k), derived in the hot path.
    // Table covers k in [0, m) so the extraction loop never needs trig.
    for (int k = 0; k < m; k++) {
        double theta = 2.0 * kPi * (double) k / (double) n;
        setup->rfft_tw[2*k    ] = (float) (0.5 * (1.0 - sin(theta)));
        setup->rfft_tw[2*k + 1] = (float) (-0.5 * cos(theta));
    }

    LOGI("rfft_setup_create: n=%d m=%d log2_m=%d bytes=~%d",
         n, m, log2_m,
         (int)(m * sizeof(uint16_t)
               + 2 * m * sizeof(float)      // twiddles
               + n * sizeof(float)          // rfft_tw
               + 2 * m * sizeof(float)));   // scratch

    return setup;
}

void rfft_setup_destroy(RealFftSetup* setup) {
    if (!setup) return;
    delete[] setup->bitrev;
    delete[] setup->twiddles;
    delete[] setup->rfft_tw;
    delete[] setup->scratch;
    delete setup;
}

int rfft_setup_n(const RealFftSetup* setup) {
    return setup ? setup->n : 0;
}

// ============================================================================
// rfft_forward / rfft_inverse — the Sorensen half-length trick
// ============================================================================

/**
 * Forward real FFT via Sorensen half-length method.
 *
 *   Step 1: Pack N real samples into M=N/2 complex samples g[k] = (x[2k], x[2k+1]).
 *   Step 2: Run length-M complex forward FFT in place on g → G.
 *   Step 3: Extract N/2+1 real-signal bins X via
 *             X[k] = G[k] * A_k + conj(G[M - k]) * B_k   for k in [1, M-1]
 *             X[0]   = Re(G[0]) + Im(G[0])    (DC, imag = 0)
 *             X[N/2] = Re(G[0]) - Im(G[0])    (Nyquist, imag = 0)
 *           where the special case k = 0 is handled by the G[M] term wrapping
 *           around to G[0], which the DC/Nyquist formulas above derive from.
 *           B_k = (1 - Re(A_k)) + i*(-Im(A_k)); derived in-loop from A_k.
 */
void rfft_forward(const RealFftSetup* setup, const float* in, float* out) {
    const int n = setup->n;
    const int m = setup->m;
    float* g = setup->scratch;

    // Step 1: pack N real samples as M complex (pair-wise reinterpret + memcpy)
    std::memcpy(g, in, sizeof(float) * 2 * m);

    // Step 2: length-M forward complex FFT in place
    cfft_inplace(setup, g, /*inverse=*/false);

    // Step 3: DC and Nyquist
    {
        float g0r = g[0];
        float g0i = g[1];
        out[0]     = g0r + g0i;   // X[0] real
        out[1]     = 0.0f;        // X[0] imag
        out[n    ] = g0r - g0i;   // X[N/2] real
        out[n + 1] = 0.0f;        // X[N/2] imag
    }

    // Step 3 (cont): general bins k = 1 .. M-1 using the full A_k table
    const float* A = setup->rfft_tw;
    for (int k = 1; k < m; k++) {
        float Gk_r  = g[2*k        ];
        float Gk_i  = g[2*k     + 1];
        float GmkR  = g[2*(m - k)    ];
        float GmkI  = g[2*(m - k) + 1];

        float Ar = A[2*k    ];
        float Ai = A[2*k + 1];
        float Br = 1.0f - Ar;
        float Bi = -Ai;

        // conj(G[M-k])
        float GmkI_c = -GmkI;

        // p1 = G[k] * A_k
        float p1_r = Gk_r * Ar - Gk_i * Ai;
        float p1_i = Gk_r * Ai + Gk_i * Ar;

        // p2 = conj(G[M-k]) * B_k
        float p2_r = GmkR * Br - GmkI_c * Bi;
        float p2_i = GmkR * Bi + GmkI_c * Br;

        out[2*k    ] = p1_r + p2_r;
        out[2*k + 1] = p1_i + p2_i;
    }
}

/**
 * Inverse real FFT (with 1/N normalization folded in).
 *
 * Inverse of the Sorensen forward: running each step backwards.
 *
 *   Step 1: Collapse N/2+1 canonical bins X into length-M complex G via
 *             G[k] = X[k] * conj(A_k) + conj(X[M - k]) * conj(B_k)   for k in [1, M-1]
 *           and
 *             Re(G[0]) = 0.5 * (X[0] + X[N/2])
 *             Im(G[0]) = 0.5 * (X[0] - X[N/2])
 *   Step 2: Run length-M inverse complex FFT in place on G (no normalization
 *           inside cfft_inplace).
 *   Step 3: Unpack M complex samples as N real samples with a single 1/N scale
 *           that folds cfft's skipped 1/M together with the Sorensen 1/2 factor.
 */
void rfft_inverse(const RealFftSetup* setup, const float* in, float* out) {
    const int n = setup->n;
    const int m = setup->m;
    float* g = setup->scratch;

    // Step 1: DC / Nyquist combine back into G[0]
    {
        float X0r = in[0];
        float XNr = in[n];
        g[0] = 0.5f * (X0r + XNr);
        g[1] = 0.5f * (X0r - XNr);
    }

    // Step 1 (cont): general bins k = 1 .. M-1
    // G[k] = X[k] * conj(A_k) + conj(X[M-k]) * conj(B_k)
    //   conj(A_k) = (Ar, -Ai)
    //   conj(B_k) = (1 - Ar, Ai)    (since B_k = (1-Ar, -Ai), conj flips imag)
    const float* A = setup->rfft_tw;
    for (int k = 1; k < m; k++) {
        float Xk_r = in[2*k    ];
        float Xk_i = in[2*k + 1];
        float XmkR = in[2*(m - k)    ];
        float XmkI = in[2*(m - k) + 1];

        float Ar = A[2*k    ];
        float Ai = A[2*k + 1];

        // conj(A_k) components
        float AcR =  Ar;
        float AcI = -Ai;
        // conj(B_k) components
        float BcR = 1.0f - Ar;
        float BcI = Ai;

        // conj(X[M-k])
        float XmkI_c = -XmkI;

        // p1 = X[k] * conj(A_k)
        float p1_r = Xk_r * AcR - Xk_i * AcI;
        float p1_i = Xk_r * AcI + Xk_i * AcR;

        // p2 = conj(X[M-k]) * conj(B_k)
        float p2_r = XmkR * BcR - XmkI_c * BcI;
        float p2_i = XmkR * BcI + XmkI_c * BcR;

        g[2*k    ] = p1_r + p2_r;
        g[2*k + 1] = p1_i + p2_i;
    }

    // Step 2: inverse length-M complex FFT in place (no 1/M inside)
    cfft_inplace(setup, g, /*inverse=*/true);

    // Step 3: unpack M complex samples as N real samples with the 1/M scale.
    //
    // The Sorensen forward path builds X directly from the full-length-n DFT
    // identity (no scaling), and the inverse path recovers Y via the inverse
    // extraction formula (also no scaling). cfft_inplace(inverse=true) just
    // conjugates twiddles without dividing by M, so after the inverse FFT we
    // hold M * y_true. Dividing by M recovers y_true → unpack → x.
    //
    // Verified by hand-traced round-trip on x = [1,2,3,4], n = 4, m = 2.
    const float inv_m = 1.0f / (float) m;
    for (int k = 0; k < m; k++) {
        out[2*k    ] = g[2*k    ] * inv_m;
        out[2*k + 1] = g[2*k + 1] * inv_m;
    }
}

// ============================================================================
// Frequency-domain complex multiply-accumulate
// ============================================================================

/**
 * acc[bin] += a[bin] * b[bin]   for bin in [0, N/2]
 *
 * Canonical interleaved real/imag layout. N/2+1 complex bins = N+2 floats.
 * DC (bin 0) and Nyquist (bin N/2) both have imag = 0, so the multiply works
 * naturally on them.
 *
 * NEON: 4 complex multiply-accumulates per iteration via vld2q_f32
 * deinterleave. Scalar tail handles any leftover bins when bin_count is not
 * a multiple of 4 (which is always the case at N=2048: bin_count = 1025
 * → 256 vector iters + 1 scalar tail iter for the Nyquist bin).
 */
void rfft_cmul_accumulate(const RealFftSetup* setup,
                          const float* a,
                          const float* b,
                          float* acc) {
    const int n = setup->n;
    const int bin_count = (n / 2) + 1;  // N/2 + 1 complex bins

    int k = 0;

#if RFFT_USE_NEON
    for (; k + 4 <= bin_count; k += 4) {
        float32x4x2_t va   = vld2q_f32(&a[2 * k]);
        float32x4x2_t vb   = vld2q_f32(&b[2 * k]);
        float32x4x2_t vacc = vld2q_f32(&acc[2 * k]);

        // acc_re += a_re * b_re - a_im * b_im
        vacc.val[0] = vmlaq_f32(vacc.val[0], va.val[0], vb.val[0]);
        vacc.val[0] = vmlsq_f32(vacc.val[0], va.val[1], vb.val[1]);

        // acc_im += a_re * b_im + a_im * b_re
        vacc.val[1] = vmlaq_f32(vacc.val[1], va.val[0], vb.val[1]);
        vacc.val[1] = vmlaq_f32(vacc.val[1], va.val[1], vb.val[0]);

        vst2q_f32(&acc[2 * k], vacc);
    }
#endif

    // Scalar tail (also the full path when NEON is unavailable).
    for (; k < bin_count; k++) {
        float ar = a[2*k    ];
        float ai = a[2*k + 1];
        float br = b[2*k    ];
        float bi = b[2*k + 1];

        // (ar + i*ai) * (br + i*bi) = (ar*br - ai*bi) + i*(ar*bi + ai*br)
        float pr = ar * br - ai * bi;
        float pi = ar * bi + ai * br;

        acc[2*k    ] += pr;
        acc[2*k + 1] += pi;
    }
}
