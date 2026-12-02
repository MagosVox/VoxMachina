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

// The production stage's arithmetic, mirrored in C++ so that it can be timed against the C++ peers on equal terms, plus the
// double-double reference of tier 1's ideal shelf. A MIRROR of the algorithm (Kotlin TemperedProcessor / SubOctaveSynthesiser /
// PunchFollower; the bench's render.py), not the Kotlin code: coefficient sets for tiers 2 and 3 are designed by scipy in
// peer_bench.py and passed in a text file. Production dd arithmetic (app/src/main/cpp/dd_math.h) is included read-only.
//
//   ours shelf_ref   <fs> <fcHz> <gainDb> <in.f32> <out_stem>           writes <stem>.hi / <stem>.lo (float64, interleaved stereo)
//   ours shelf_ours  <fs> <fcHz> <gainDb> <in.f32> <out.f32> <reps>     production tier 1: double state, float in, float out
//   ours synth_ours  <fs> <coef.txt> <in.f64> <out.f64> <reps>          tier 2's term at sigma = 1: src -> all-pass pair -> phase halving -> post
//   ours shaper_ours <fs> <fcHz> <gainDb> <k> <coef.txt> <in.f32> <out.f32> <reps>   tier 1 + tier 3 (follower on the channel mean)
// All files interleaved stereo. coef.txt: "<nSrc> <nPost>\n" then (nSrc + nPost) rows "b0 b1 b2 a1 a2" (shaper: band sections then
// anti-alias sections, nSrc = band count, nPost = anti-alias count; synth: src sections, then the post-filter sections, then the two
// all-pass biquads (branch I, branch Q), so the header's nPost counts the post-filter's sections PLUS those two).
// reps > 0 prints "ns_per_frame_channel=<best>".
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include "dd_math.h"

using namespace voxmachina::dd_math;

static const double kPiD = 3.14159265358979323846;

static std::vector<float> readF32(const char* p) {
    std::FILE* f = std::fopen(p, "rb");
    if (!f) { std::fprintf(stderr, "cannot open %s\n", p); std::exit(2); }
    std::fseek(f, 0, SEEK_END); long b = std::ftell(f); std::fseek(f, 0, SEEK_SET);
    std::vector<float> v((size_t)b / 4);
    if (std::fread(v.data(), 4, v.size(), f) != v.size()) std::exit(2);
    std::fclose(f); return v;
}
static std::vector<double> readF64(const char* p) {
    std::FILE* f = std::fopen(p, "rb");
    if (!f) { std::fprintf(stderr, "cannot open %s\n", p); std::exit(2); }
    std::fseek(f, 0, SEEK_END); long b = std::ftell(f); std::fseek(f, 0, SEEK_SET);
    std::vector<double> v((size_t)b / 8);
    if (std::fread(v.data(), 8, v.size(), f) != v.size()) std::exit(2);
    std::fclose(f); return v;
}
template <typename T> static void writeRaw(const char* p, const std::vector<T>& v) {
    std::FILE* f = std::fopen(p, "wb"); std::fwrite(v.data(), sizeof(T), v.size(), f); std::fclose(f);
}

struct Sec { double b0, b1, b2, a1, a2; };
static std::vector<Sec> readCoef(const char* p, int* n1, int* n2) {
    std::FILE* f = std::fopen(p, "r");
    if (!f) { std::fprintf(stderr, "cannot open %s\n", p); std::exit(2); }
    if (std::fscanf(f, "%d %d", n1, n2) != 2) std::exit(2);
    std::vector<Sec> s((size_t)(*n1 + *n2));
    for (auto& x : s) if (std::fscanf(f, "%lf %lf %lf %lf %lf", &x.b0, &x.b1, &x.b2, &x.a1, &x.a2) != 5) std::exit(2);
    std::fclose(f); return s;
}

// Direct form II transposed cascade, double, one channel.
struct Cascade {
    std::vector<Sec> s; std::vector<double> z1, z2;
    void init(const Sec* b, int n) { s.assign(b, b + n); z1.assign((size_t)n, 0.0); z2.assign((size_t)n, 0.0); }
    inline double run(double x) {
        for (size_t i = 0; i < s.size(); ++i) {
            const double y = s[i].b0 * x + z1[i];
            z1[i] = s[i].b1 * x - s[i].a1 * y + z2[i];
            z2[i] = s[i].b2 * x - s[i].a2 * y;
            x = y;
        }
        return x;
    }
};

// ButterworthDesign.lowPass(1, fc, fs) (AssayFilters.kt) and the stage's recursion (TemperedProcessor.frameState).
struct LP1 {
    double b0, b1, a1;
    void design(double fc, int fs) {
        const double fs2 = 2.0 * fs, wc = fs2 * std::tan(kPiD * fc / fs);
        const double zr = (fs2 - wc) / (fs2 + wc);  // bilinear of the real pole -wc
        const double g = (1.0 - zr) / 2.0;
        b0 = g; b1 = g; a1 = -zr;
    }
};

template <typename F> static double timeBest(int reps, size_t perRep, F&& f) {
    double best = 1e30;
    for (int r = 0; r < reps; ++r) {
        auto t0 = std::chrono::steady_clock::now(); f();
        auto t1 = std::chrono::steady_clock::now();
        best = std::min(best, std::chrono::duration<double, std::nano>(t1 - t0).count() / (double)perRep);
    }
    return best;
}

// tan(w) = sin w / cos w, w = pi fc / fs, in dd; cos w = 1 - vers w.
static DD ddTan(double fc, int fs) {
    DD w = ddDiv(ddMulD(kPi, fc), ddOf((double)fs));
    DD s, v; ddSinVers(w, &s, &v);
    return ddDiv(s, ddSub(ddOf(1.0), v));
}

int main(int argc, char** argv) {
    if (argc < 2) return 2;
    const std::string mode = argv[1];
    if (mode == "shelf_ref") {
        const int fs = std::atoi(argv[2]); const double fc = std::atof(argv[3]), g = std::atof(argv[4]);
        auto in = readF32(argv[5]);
        // The ideal shelf of the stage (y = x + a LP1(x)), a = 10^(G/20) - 1, LP1 the first-order Butterworth by bilinear, all in dd.
        const DD K = ddTan(fc, fs), one = ddOf(1.0);
        const DD den = ddAdd(one, K);
        const DD b = ddDiv(K, den);                 // b0 = b1 = K / (1 + K)
        const DD a1 = ddDiv(ddSub(K, one), den);    // a1 = (K - 1) / (1 + K)
        const DD a = ddSub(ddExp(ddDiv(ddMulD(kLn10, g), ddOf(20.0))), one);
        const size_t frames = in.size() / 2;
        std::vector<double> hi(in.size()), lo(in.size());
        for (int ch = 0; ch < 2; ++ch) {
            DD x1 = ddOf(0.0), y1 = ddOf(0.0);
            for (size_t n = 0; n < frames; ++n) {
                const DD x = ddOf((double)in[2 * n + ch]);
                const DD lp = ddSub(ddMul(b, ddAdd(x, x1)), ddMul(a1, y1));
                const DD y = ddAdd(x, ddMul(a, lp));
                x1 = x; y1 = lp;
                hi[2 * n + ch] = y.hi; lo[2 * n + ch] = y.lo;
            }
        }
        writeRaw((std::string(argv[6]) + ".hi").c_str(), hi);
        writeRaw((std::string(argv[6]) + ".lo").c_str(), lo);
        return 0;
    }
    if (mode == "shelf_ours") {
        const int fs = std::atoi(argv[2]); const double fc = std::atof(argv[3]), g = std::atof(argv[4]);
        auto in = readF32(argv[5]); const int reps = std::atoi(argv[7]);
        LP1 f; f.design(fc, fs);
        const double a = std::pow(10.0, g / 20.0) - 1.0;
        const size_t frames = in.size() / 2;
        std::vector<float> out(in.size());
        auto run = [&]() {
            double x1[2] = {0, 0}, y1[2] = {0, 0};
            for (size_t n = 0; n < frames; ++n)
                for (int c = 0; c < 2; ++c) {
                    const double x = (double)in[2 * n + c];
                    const double lp = f.b0 * x + f.b1 * x1[c] - f.a1 * y1[c];
                    x1[c] = x; y1[c] = lp;
                    out[2 * n + c] = (float)(x + a * lp);
                }
        };
        run(); writeRaw(argv[6], out);
        if (reps > 0) std::printf("ns_per_frame_channel=%.4f\n", timeBest(reps, frames * 2, run));
        return 0;
    }
    if (mode == "synth_ours") {
        int nS, nP; auto sec = readCoef(argv[3], &nS, &nP);
        auto in = readF64(argv[4]); const int reps = std::atoi(argv[6]);
        const size_t frames = in.size() / 2;
        std::vector<double> out(in.size());
        const int nPost = nP - 2;  // the file's trailing two rows are the all-pass branches
        auto run = [&]() {
            Cascade src[2], post[2], apI[2], apQ[2]; double sign[2] = {1, 1}; bool prevQNegative[2] = {false, false};
            for (int c = 0; c < 2; ++c) {
                src[c].init(sec.data(), nS); post[c].init(sec.data() + nS, nPost);
                apI[c].init(sec.data() + nS + nPost, 1); apQ[c].init(sec.data() + nS + nPost + 1, 1);
            }
            for (size_t n = 0; n < frames; ++n)
                for (int c = 0; c < 2; ++c) {
                    const double band = src[c].run(in[2 * n + c]);
                    const double i = apI[c].run(band), q = apQ[c].run(band);
                    const double a = std::sqrt(i * i + q * q);
                    const bool qNegative = q < 0.0;
                    if (i < 0.0 && qNegative != prevQNegative[c]) sign[c] = -sign[c];
                    prevQNegative[c] = qNegative;
                    out[2 * n + c] = post[c].run(sign[c] * std::sqrt(std::max(a * (a + i) * 0.5, 0.0)));  // PhaseHalvingDivider
                }
        };
        run(); writeRaw(argv[5], out);
        if (reps > 0) std::printf("ns_per_frame_channel=%.4f\n", timeBest(reps, frames * 2, run));
        return 0;
    }
    if (mode == "shaper_ours") {
        const int fs = std::atoi(argv[2]); const double fc = std::atof(argv[3]), g = std::atof(argv[4]), k = std::atof(argv[5]);
        int nB, nA; auto sec = readCoef(argv[6], &nB, &nA);
        auto in = readF32(argv[7]); const int reps = std::atoi(argv[9]);
        LP1 f; f.design(fc, fs);
        const double a = std::pow(10.0, g / 20.0) - 1.0;
        const int dec = std::max(1, (int)std::lround(fs / 4000.0));
        const double fsd = fs / (double)dec;
        auto coefOf = [&](double s) { return std::exp(-1.0 / (s * fsd)); };
        const double af = coefOf(0.001), rf = coefOf(0.020), as = coefOf(0.020), rs = coefOf(0.150), sm = coefOf(0.002);
        const double gate = std::pow(10.0, -30.0 / 20.0);
        const size_t frames = in.size() / 2;
        std::vector<float> out(in.size());
        auto run = [&]() {
            Cascade band, alias; band.init(sec.data(), nB); if (nA) alias.init(sec.data() + nB, nA);
            double x1[2] = {0, 0}, y1[2] = {0, 0};
            double fast = 0, slow = 0, smoothed = 0, prev = 0, cur = 0; bool seed = true; int phase = 0;
            for (size_t n = 0; n < frames; ++n) {
                const double xl = (double)in[2 * n], xr = (double)in[2 * n + 1];
                double v = band.run(0.5 * (xl + xr)); if (nA) v = alias.run(v);
                if (phase == 0) {
                    const double av = std::fabs(v);
                    const double cf = av > fast ? af : rf; fast = cf * fast + (1.0 - cf) * av;
                    if (seed) { slow = fast; seed = false; } else { const double cs = av > slow ? as : rs; slow = cs * slow + (1.0 - cs) * av; }
                    double d = 20.0 * std::log10(std::max(fast, 1e-9) / std::max(slow, 1e-4));
                    d = std::min(std::max(d, 0.0), 12.0); if (fast <= gate) d = 0.0;
                    smoothed = (1.0 - sm) * d + sm * smoothed; prev = cur; cur = smoothed;
                }
                const double dd = prev + (cur - prev) * ((double)phase / dec);
                phase = (phase + 1 == dec) ? 0 : phase + 1;
                const double coeff = a + k * dd;
                for (int c = 0; c < 2; ++c) {
                    const double x = c == 0 ? xl : xr;
                    const double lp = f.b0 * x + f.b1 * x1[c] - f.a1 * y1[c];
                    x1[c] = x; y1[c] = lp;
                    out[2 * n + c] = (float)(x + coeff * lp);
                }
            }
        };
        run(); writeRaw(argv[8], out);
        if (reps > 0) std::printf("ns_per_frame_channel=%.4f\n", timeBest(reps, frames * 2, run));
        return 0;
    }
    return 2;
}
