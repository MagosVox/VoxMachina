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

// resampler_bench: PROTOTYPE kernels for the Sovereign Decimator's candidate shapes (see dsd_candidates.h). BENCH ONLY.
#include "dsd_candidates.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <numeric>

namespace voxmachina::cand {

// ------------------------------------------------------------------------------------------------------------ plan file
bool loadPlan(const char* path, Plan& plan, std::string& err) {
    FILE* f = std::fopen(path, "r");
    if (!f) { err = std::string("cannot open ") + path; return false; }
    plan = Plan{};
    char word[64];
    while (std::fscanf(f, "%63s", word) == 1) {
        if (word[0] == '#') { int ch; while ((ch = std::fgetc(f)) != '\n' && ch != EOF) {} continue; }
        if (std::string(word) == "qlut") {
            if (std::fscanf(f, "%d", &plan.qLut) != 1) { err = "bad qlut"; std::fclose(f); return false; }
        } else if (std::string(word) == "qfir") {
            if (std::fscanf(f, "%d", &plan.qFir) != 1) { err = "bad qfir"; std::fclose(f); return false; }
        } else if (std::string(word) == "ratio") {
            if (std::fscanf(f, "%d", &plan.ratio) != 1) { err = "bad ratio"; std::fclose(f); return false; }
        } else if (std::string(word) == "stage") {
            char kind[16];
            int r = 0, n = 0;
            if (std::fscanf(f, "%15s %d %d", kind, &r, &n) != 3 || n <= 0 || r <= 0) { err = "bad stage header"; std::fclose(f); return false; }
            StagePlan s;
            s.lut = std::string(kind) == "lut";
            s.r = r;
            s.h.resize((size_t)n);
            for (int i = 0; i < n; ++i)
                if (std::fscanf(f, "%lf", &s.h[(size_t)i]) != 1) { err = "short coefficient list"; std::fclose(f); return false; }
            plan.stages.push_back(std::move(s));
        } else { err = std::string("unknown word ") + word; std::fclose(f); return false; }
    }
    std::fclose(f);
    long prod = 1;
    for (size_t i = 0; i < plan.stages.size(); ++i) {
        prod *= plan.stages[i].r;
        if (plan.stages[i].lut != (i == 0)) { err = "stage 1 must be lut and no other"; return false; }
    }
    if (plan.stages.empty() || prod != plan.ratio) { err = "stage ratios do not multiply to the total ratio"; return false; }
    return true;
}

// ------------------------------------------------------------------------------------------------------------ construction
Cascade::Cascade(const Plan& plan, int channels) : ratio_(plan.ratio), channels_(channels) {
    kQ = plan.qLut;
    // ---- stage 1: the byte-LUT tables. Two kernels, by the stage ratio r (the window end of output j is the bit (j+1) r):
    //   r a multiple of 8  one output per r/8 bytes; the window ends on a byte boundary, so ONE table set T[g][v], g the byte lag;
    //   r = 2 or 4         P = 8/r outputs per byte; the window ends at bit r(i+1) of byte q (i = 0 .. P-1), all P outputs read the SAME bytes
    //                      q, q-1, ..., so the tables are interleaved TT[g][v][i]: ONE byte load and ONE vector table load serve P outputs.
    const StagePlan& s1 = plan.stages[0];
    lut_.r = s1.r;
    lut_.n = (int)s1.h.size();
    lut_.p = (s1.r % 8 == 0) ? 1 : 8 / s1.r;
    if (s1.r % 8 != 0 && (s1.r != 2 && s1.r != 4)) std::abort();       // only the ratios the kernels exist for
    std::vector<int64_t> cq((size_t)lut_.n);                       // by LAG k (k = 0 the newest tap)
    double l1 = 0;
    for (int k = 0; k < lut_.n; ++k) {
        cq[(size_t)k] = std::llround(std::ldexp(s1.h[(size_t)(lut_.n - 1 - k)], kQ));
        l1 += std::fabs(s1.h[(size_t)(lut_.n - 1 - k)]);
    }
    if (std::ldexp(l1, kQ) > (double)(1LL << 62)) std::abort();   // the integer sums would overflow: a plan error
    // lag of bit b (0 = MSB, the oldest) of the byte g bytes back from the window's last byte, for output i: the window ends at bit E_i of that last byte
    //   p == 1 : E = 7 (the last bit of the last byte): k = 8 g + 7 - b
    //   p  > 1 : output i ends after bit (r (i+1) - 1) of byte q:  k = r (i+1) - 1 + 8 g - b
    auto lag = [&](int g, int i, int b) { return lut_.p == 1 ? 8 * g + 7 - b : s1.r * (i + 1) - 1 + 8 * g - b; };
    int G = 0;
    for (;; ++G) {
        bool any = false;
        for (int i = 0; i < lut_.p && !any; ++i)
            for (int b = 0; b < 8 && !any; ++b) { const int k = lag(G, i, b); any = (k >= 0 && k < lut_.n); }
        if (!any) break;
    }
    lut_.groups = G;
    lut_.hb = G;
    // the scalar table T[g][v] (p == 1) / the interleaved TT[g][v][i] (p > 1)
    std::vector<int64_t> t1((size_t)G * 256 * (size_t)lut_.p, 0);
    for (int g = 0; g < G; ++g)
        for (int v = 0; v < 256; ++v)
            for (int i = 0; i < lut_.p; ++i) {
                int64_t sum = 0;
                for (int b = 0; b < 8; ++b) {
                    const int k = lag(g, i, b);
                    if (k < 0 || k >= lut_.n) continue;
                    sum += ((v >> (7 - b)) & 1) ? cq[(size_t)k] : -cq[(size_t)k];
                }
                t1[((size_t)g * 256 + (size_t)v) * (size_t)lut_.p + (size_t)i] = sum;
            }
    std::vector<int64_t> content;
    if (lut_.p == 1 && plan.stages.size() >= 2) {
        // FOUR consecutive outputs (their windows end m = r/8 bytes apart) per table row: a byte x contributes to output i with the lag
        // (E0 + i m) - x, so row gi (lag of output 0 = gi - 3m) holds  T[lag + i m]  for i = 0..3  (0 outside 0 .. G-1): one byte load, one
        // 256-bit table load and one add serve four outputs.
        const int m = s1.r / 8;
        lut_.vec4 = true;
        lut_.rows = G + 3 * m;
        content.assign((size_t)lut_.rows * 256 * 4, 0);
        for (int gi = 0; gi < lut_.rows; ++gi)
            for (int v = 0; v < 256; ++v)
                for (int i = 0; i < 4; ++i) {
                    const int lagi = (gi - 3 * m) + i * m;
                    content[((size_t)gi * 256 + (size_t)v) * 4 + (size_t)i] = (lagi >= 0 && lagi < G) ? t1[(size_t)lagi * 256 + (size_t)v] : 0;
                }
    } else {
        content = std::move(t1);
    }
    lut_.tab.assign(content.size() + 8, 0);                      // + 64 bytes: room to round the start up to a cache line
    lut_.tabAligned = reinterpret_cast<const int64_t*>((reinterpret_cast<uintptr_t>(lut_.tab.data()) + 63) & ~uintptr_t(63));
    std::copy(content.begin(), content.end(), const_cast<int64_t*>(lut_.tabAligned));
    // ---- stages k > 1: multibit FIRs in double
    int bits = s1.r;
    bitsPer_.push_back(1);
    for (size_t i = 1; i < plan.stages.size(); ++i) {
        Fir f;
        f.r = plan.stages[i].r;
        f.n = (int)plan.stages[i].h.size();
        f.np = (f.n + 7) / 8 * 8;
        f.h.assign((size_t)f.np, 0.0);
        std::copy(plan.stages[i].h.begin(), plan.stages[i].h.end(), f.h.begin());
        for (auto& c : f.h) {                                             // the precision study: coefficients rounded to a fixed-point grid / float32
            if (plan.qFir > 0) c = std::ldexp(std::nearbyint(std::ldexp(c, plan.qFir)), -plan.qFir);
            else if (plan.qFir < 0) c = (double)(float)c;
        }
        fir_.push_back(std::move(f));
        bitsPer_.push_back(bits);
        bits *= plan.stages[i].r;
    }
    ch_.resize((size_t)channels);
    for (auto& c : ch_) c.buf.resize(fir_.size());
    reset();
}

void Cascade::reset() {
    for (auto& c : ch_) {
        c.hist.assign((size_t)lut_.hb, 0x55);                      // the seed the production core uses: Nyquist energy, rejected by stage 1
        for (size_t k = 0; k < fir_.size(); ++k) std::fill(c.buf[k].begin(), c.buf[k].end(), 0.0);
    }
}

// ------------------------------------------------------------------------------------------------------------ the multibit FIR kernel
#if defined(__clang__)
#define VOX_CONTRACT _Pragma("clang fp contract(fast)")
#else
#define VOX_CONTRACT
#endif
typedef double v4d __attribute__((vector_size(32), aligned(8), may_alias));
static inline v4d ld4(const double* p) { return *reinterpret_cast<const v4d*>(p); }
static inline double hsum(v4d a) { return (a[0] + a[1]) + (a[2] + a[3]); }

// nOut outputs of a direct-form FIR decimating by r: output m is the dot product of h (np taps, a multiple of 8) with x[(m+1) r - 1 ..]
// Four outputs at a time share each coefficient load; two tap-vectors per step keep eight independent accumulators in flight.
static void firRun(const double* h, int np, const double* x, int r, int nOut, double* out) {
    VOX_CONTRACT
    int m = 0;
    for (; m + 4 <= nOut; m += 4) {
        const double* x0 = x + (size_t)(m + 1) * (size_t)r - 1;
        const double* x1 = x0 + r;
        const double* x2 = x1 + r;
        const double* x3 = x2 + r;
        v4d a0 = {0, 0, 0, 0}, a1 = a0, a2 = a0, a3 = a0, b0 = a0, b1 = a0, b2 = a0, b3 = a0;
        for (int t = 0; t < np; t += 8) {
            const v4d ha = ld4(h + t), hb = ld4(h + t + 4);
            a0 = a0 + ha * ld4(x0 + t);  b0 = b0 + hb * ld4(x0 + t + 4);
            a1 = a1 + ha * ld4(x1 + t);  b1 = b1 + hb * ld4(x1 + t + 4);
            a2 = a2 + ha * ld4(x2 + t);  b2 = b2 + hb * ld4(x2 + t + 4);
            a3 = a3 + ha * ld4(x3 + t);  b3 = b3 + hb * ld4(x3 + t + 4);
        }
        out[m] = hsum(a0 + b0); out[m + 1] = hsum(a1 + b1); out[m + 2] = hsum(a2 + b2); out[m + 3] = hsum(a3 + b3);
    }
    for (; m < nOut; ++m) {
        const double* x0 = x + (size_t)(m + 1) * (size_t)r - 1;
        v4d a = {0, 0, 0, 0}, b = a;
        for (int t = 0; t < np; t += 8) {
            a = a + ld4(h + t) * ld4(x0 + t);
            b = b + ld4(h + t + 4) * ld4(x0 + t + 4);
        }
        out[m] = hsum(a + b);
    }
}

// ------------------------------------------------------------------------------------------------------------ one channel through the chain
void Cascade::runChannel(int c, const uint8_t* bytes, size_t nbytes, int frames, double* y) {
    Chan& ch = ch_[(size_t)c];
    const int hb = lut_.hb;
    // stage 1 input: [hb history bytes][nbytes new]
    if (work_.size() < (size_t)hb + nbytes) work_.resize((size_t)hb + nbytes);
    std::memcpy(work_.data(), ch.hist.data(), (size_t)hb);
    std::memcpy(work_.data() + hb, bytes, nbytes);
    const int n1 = (int)(nbytes * 8 / (size_t)lut_.r);                     // = nbytes * p for r < 8
    double* dst;
    if (fir_.empty()) dst = y;
    else {
        std::vector<double>& b = ch.buf[0];
        const size_t need = (size_t)(fir_[0].n - 1) + (size_t)n1 + 8;
        if (b.size() < need) b.resize(need, 0.0);
        dst = b.data() + (fir_[0].n - 1);
    }
    {
        const double scale = std::ldexp(1.0, -kQ);
        const int64_t* tab = lut_.tabAligned;
        const uint8_t* w = work_.data() + hb;
        const int G = lut_.groups;
        if (lut_.vec4) {                                                     // r a multiple of 8, a cascade: four outputs per table row
            typedef int64_t v4q __attribute__((vector_size(32), aligned(8), may_alias));
            const long m = lut_.r / 8;
            const int rows = lut_.rows;
            if (work_.size() < (size_t)hb + nbytes + 3 * (size_t)m) work_.resize((size_t)hb + nbytes + 3 * (size_t)m);   // a tail block reads past the chunk: zeros, outputs discarded
            std::memset(work_.data() + hb + nbytes, 0, 3 * (size_t)m);
            w = work_.data() + hb;
            for (int j0 = 0; j0 < n1; j0 += 4) {
                const uint8_t* p = w + (long)(j0 + 1) * m - 1 + 3 * m;       // the newest byte any of the four windows holds
                v4q a = {0, 0, 0, 0}, b = a;
                int gi = 0;
                for (; gi + 2 <= rows; gi += 2) {
                    a += *reinterpret_cast<const v4q*>(tab + ((size_t)gi * 256 + p[-gi]) * 4);
                    b += *reinterpret_cast<const v4q*>(tab + ((size_t)(gi + 1) * 256 + p[-gi - 1]) * 4);
                }
                if (gi < rows) a += *reinterpret_cast<const v4q*>(tab + ((size_t)gi * 256 + p[-gi]) * 4);
                a += b;
                const int k = std::min(4, n1 - j0);
                for (int i = 0; i < k; ++i) dst[j0 + i] = (double)a[i] * scale;
            }
        } else if (lut_.p == 1) {                                            // r a multiple of 8, one stage: one output per r/8 bytes
            const long step = lut_.r / 8;
            for (int j = 0; j < n1; ++j) {
                const uint8_t* p = w + (long)(j + 1) * step - 1;
                int64_t a0 = 0, a1 = 0, a2 = 0, a3 = 0;
                int g = 0;
                for (; g + 4 <= G; g += 4) {
                    a0 += tab[(size_t)g * 256 + p[-g]];
                    a1 += tab[(size_t)(g + 1) * 256 + p[-g - 1]];
                    a2 += tab[(size_t)(g + 2) * 256 + p[-g - 2]];
                    a3 += tab[(size_t)(g + 3) * 256 + p[-g - 3]];
                }
                for (; g < G; ++g) a0 += tab[(size_t)g * 256 + p[-g]];
                dst[j] = (double)((a0 + a1) + (a2 + a3)) * scale;
            }
        } else if (lut_.p == 2) {
            typedef int64_t v2q __attribute__((vector_size(16), aligned(8), may_alias));
            for (size_t q = 0; q < nbytes; ++q) {
                const uint8_t* p = w + q;
                v2q a = {0, 0}, b = a;
                int g = 0;
                for (; g + 2 <= G; g += 2) {
                    a += *reinterpret_cast<const v2q*>(tab + ((size_t)g * 256 + p[-g]) * 2);
                    b += *reinterpret_cast<const v2q*>(tab + ((size_t)(g + 1) * 256 + p[-g - 1]) * 2);
                }
                if (g < G) a += *reinterpret_cast<const v2q*>(tab + ((size_t)g * 256 + p[-g]) * 2);
                a += b;
                dst[q * 2] = (double)a[0] * scale;
                dst[q * 2 + 1] = (double)a[1] * scale;
            }
        } else {                                                              // p == 4 (r = 2 would be 4; r = 4 is p == 2); p == 4 only for r = 2
            typedef int64_t v4q __attribute__((vector_size(32), aligned(8), may_alias));
            for (size_t q = 0; q < nbytes; ++q) {
                const uint8_t* p = w + q;
                v4q a = {0, 0, 0, 0}, b = a;
                int g = 0;
                for (; g + 2 <= G; g += 2) {
                    a += *reinterpret_cast<const v4q*>(tab + ((size_t)g * 256 + p[-g]) * 4);
                    b += *reinterpret_cast<const v4q*>(tab + ((size_t)(g + 1) * 256 + p[-g - 1]) * 4);
                }
                if (g < G) a += *reinterpret_cast<const v4q*>(tab + ((size_t)g * 256 + p[-g]) * 4);
                a += b;
                for (int i = 0; i < 4; ++i) dst[q * 4 + (size_t)i] = (double)a[i] * scale;
            }
        }
        std::memcpy(ch.hist.data(), work_.data() + nbytes, (size_t)hb);
    }
    int nIn = n1;
    for (size_t k = 0; k < fir_.size(); ++k) {
        const Fir& f = fir_[k];
        std::vector<double>& b = ch.buf[k];
        const int nOut = nIn / f.r;
        double* out;
        if (k + 1 == fir_.size()) out = y;
        else {
            std::vector<double>& nb = ch.buf[k + 1];
            const size_t need = (size_t)(fir_[k + 1].n - 1) + (size_t)nOut + 8;
            if (nb.size() < need) nb.resize(need, 0.0);
            out = nb.data() + (fir_[k + 1].n - 1);
        }
        firRun(f.h.data(), f.np, b.data(), f.r, nOut, out);
        std::memmove(b.data(), b.data() + nIn, (size_t)(f.n - 1) * sizeof(double));      // the last N-1 inputs are the next call's history
        nIn = nOut;
    }
    (void)frames;
}

int Cascade::processDouble(const uint8_t* planar, size_t bytesTotal, double* out, int maxFrames) {
    const size_t perCh = bytesTotal / (size_t)channels_;
    const size_t fb = (size_t)ratio_ / 8;
    int frames = (int)(perCh / fb);
    if (frames > maxFrames) frames = maxFrames;
    if (frames <= 0) return 0;
    const size_t nbytes = (size_t)frames * fb;
    if (y_.size() < (size_t)frames) y_.resize((size_t)frames);
    for (int c = 0; c < channels_; ++c) {
        runChannel(c, planar + (size_t)c * perCh, nbytes, frames, y_.data());
        if (channels_ == 1) std::memcpy(out, y_.data(), (size_t)frames * sizeof(double));
        else for (int i = 0; i < frames; ++i) out[(size_t)i * (size_t)channels_ + (size_t)c] = y_[(size_t)i];
    }
    return frames;
}

int Cascade::process(const uint8_t* planar, size_t bytesTotal, float* out, int maxFrames) {
    if (yf_.size() < (size_t)maxFrames * (size_t)channels_) yf_.resize((size_t)maxFrames * (size_t)channels_);
    const int frames = processDouble(planar, bytesTotal, yf_.data(), maxFrames);
    const size_t n = (size_t)frames * (size_t)channels_;
    for (size_t i = 0; i < n; ++i) out[i] = (float)yf_[i];
    return frames;
}

// ------------------------------------------------------------------------------------------------------------ figures
double Cascade::delayBits() const {
    double d = ((double)lut_.n - 1.0) / 2.0;                      // stage 1: input samples are bits
    for (size_t k = 0; k < fir_.size(); ++k) d += ((double)fir_[k].n - 1.0) / 2.0 * (double)bitsPer_[k + 1];
    return d;
}
double Cascade::delayFrames() const { return delayBits() / (double)ratio_; }

Cascade::Memory Cascade::memory(size_t refillBytes) const {
    Memory m;
    m.tables = (lut_.tab.size() - 8) * sizeof(int64_t);
    for (const auto& f : fir_) m.tables += f.h.size() * sizeof(double);
    m.statePerChannel = (size_t)lut_.hb;
    for (const auto& f : fir_) m.statePerChannel += (size_t)(f.n - 1) * sizeof(double);
    const size_t frames = refillBytes / ((size_t)ratio_ / 8);
    m.scratch = (size_t)lut_.hb + refillBytes + frames * sizeof(double);
    size_t nIn = refillBytes * 8 / (size_t)lut_.r;
    for (const auto& f : fir_) { m.scratch += (nIn + 8) * sizeof(double); nIn /= (size_t)f.r; }
    return m;
}

Cascade::Work Cascade::work() const {
    Work w;
    double outsPerFrame = (double)ratio_ / (double)lut_.r;
    w.lookups = lut_.vec4 ? outsPerFrame * (double)lut_.rows / 4.0 : outsPerFrame * (double)lut_.groups / (double)lut_.p;   // one lookup serves the p (or 4) outputs of a row
    for (const auto& f : fir_) { outsPerFrame /= f.r; w.macs += outsPerFrame * f.n; }
    return w;
}

std::string Cascade::describe() const {
    char b[512];
    std::string s;
    std::snprintf(b, sizeof b, "lut r%d N%d (%d groups, %d out/lookup)", lut_.r, lut_.n, lut_.groups, lut_.p);
    s = b;
    for (const auto& f : fir_) { std::snprintf(b, sizeof b, " > fir r%d N%d", f.r, f.n); s += b; }
    return s;
}

}  // namespace voxmachina::cand
