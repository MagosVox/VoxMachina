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

// The deterministic reader of the strict gate as a shared library for tools/resampler_bench/strict_reader.py (ctypes): the SAME source the gtest compiles
// (app/src/main/cpp/test/resampler_strict_reader.h), so a record struck through this library and a live reading in the gtest are one reader by construction.
// strict_reader.py keeps its own pure-numpy twin of the arithmetic and `paired.py reader-parity` proves the two bit-identical; this library is the fast path (the
// pure twin needs minutes per 2^19-point segment set). Its constants header (strict_reader_consts.h, the namespace the generated strict header also carries) is
// written by strict_reader.py at build time, so building it needs no record. Acceptance tooling only.
#include <cstdint>

#include "strict_reader_consts.h"
#include "resampler_strict_reader.h"

#if defined(_WIN32)
#define SR_EXPORT extern "C" __declspec(dllexport)
#else
#define SR_EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace rsr = voxmachina::resampler_strict_reader;

/** out[0, n) = amp * sin(2 pi ph + phase) at the exactly reduced phase of f at `rate` (strict_reader.det_sine) */
SR_EXPORT void sr_sine(double f, double amp, int64_t n, double rate, double phase, double* out) {
    const int64_t F = std::llround(f * 1000.0);
    const int64_t M = 1000 * std::llround(rate);
    for (int64_t i = 0; i < n; ++i) {
        const double ph = static_cast<double>((i * F) % M) / static_cast<double>(M);
        double s = 0.0, c = 0.0;
        rsr::SinCos(rsr::kTwoPi * ph + phase, &s, &c);
        out[i] = amp * s;
    }
}

/** pout[0, n/2] = the power spectrum of the Kaiser-windowed segment seg[0, n) (strict_reader.spectrum_det) */
SR_EXPORT void sr_spectrum(const double* seg, int64_t n, double* pout) {
    const std::vector<double> p = rsr::Spectrum(seg, static_cast<size_t>(n));
    for (size_t i = 0; i < p.size(); ++i) pout[i] = p[i];
}

/** sin and cos of theta by SinCos (the parity control's probe) */
SR_EXPORT void sr_sincos(double theta, double* s, double* c) { rsr::SinCos(theta, s, c); }

// ---- own-phase IDEAL and PH window (R1, R2): the parity probes of strict_reader.py's new functions (paired.py reader-parity)
/** sout / cout[0, n) = sin / cos of theta_i for the samples start .. start + n - 1 of the tone f at `rate` */
SR_EXPORT void sr_basis(double f, int64_t start, int64_t n, double rate, double phase, double* sout, double* cout) {
    std::vector<double> s, c;
    rsr::Basis(f, start, static_cast<size_t>(n), rate, phase, &s, &c);
    for (int64_t i = 0; i < n; ++i) { sout[i] = s[static_cast<size_t>(i)]; cout[i] = c[static_cast<size_t>(i)]; }
}

/** out[0, n) = a sin(theta) + b cos(theta) (rsr::SineAB) */
SR_EXPORT void sr_sine_ab(double f, double a, double b, int64_t start, int64_t n, double rate, double phase, double* out) {
    const std::vector<double> x = rsr::SineAB(f, a, b, start, static_cast<size_t>(n), rate, phase);
    for (int64_t i = 0; i < n; ++i) out[i] = x[static_cast<size_t>(i)];
}

/** ab[0] = a, ab[1] = b of the quadrature fit of y over n samples against (s, c) (rsr::FitQuad) */
SR_EXPORT void sr_fit(const double* y, const double* s, const double* c, int64_t n, double* ab) { rsr::FitQuad(y, s, c, static_cast<size_t>(n), &ab[0], &ab[1]); }

/** gout[0] = Re, gout[1] = Im of the own complex gain at f from the impulse response h[0, n) of an impulse at input frame pImp (rsr::ToneGain) */
SR_EXPORT void sr_gain(const double* h, int64_t n, int64_t S, int64_t R, double f, int64_t pImp, double* gout) {
    const std::vector<double> v(h, h + n);
    const rsr::ToneGainValue g = rsr::ToneGain(v, static_cast<int>(S), static_cast<int>(R), f, pImp);
    gout[0] = g.re;
    gout[1] = g.im;
}

SR_EXPORT int64_t sr_window(int64_t S, int64_t R) { return static_cast<int64_t>(rsr::PhWindowFrames(static_cast<int>(S), static_cast<int>(R))); }

SR_EXPORT int sr_adequate(const double* h, int64_t n) { return rsr::SupportAdequate(std::vector<double>(h, h + n)) ? 1 : 0; }
