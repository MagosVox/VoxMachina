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

// resampler_bench DSD quality driver. It drives the PRODUCTION Sovereign Decimator (dsd_decimator.cpp, unforked: the
// DOUBLE face, MultiStageDsdDecimator exactly as the JNI creates it) and the PRODUCTION DSD modulator (the 1-bit vector source),
// and, as the FFM yardstick, FFmpeg's ff_dsd2pcm_translate (n7.1, libavcodec/dsd.c compiled by peer_build.py with the shim headers; the object
// exists in this bench driver and nowhere else). Mono throughout; the byte layout is the production one (MSB first).
//
//   mod  <srcHz> <dsdHz> <freqHz> <amp> <srcFrames> <out.dsd>   tone -> 1-bit bytes (the DSD modulator)
//   eng  <ratio> <in.dsd> <out.f64>                              the Sovereign Decimator, DSD_REFILL_BYTES chunks (the production refill)
//   ffm  <in.dsd> <out.f64>                                      FFmpeg dsd2pcm, /8 (float32 out, widened to f64 on disk)
//   imp  eng|ffm <ratio> <out.f64>                               the unit's equivalent INPUT-RATE impulse response, by single-bit flips
//
// ONE FACE: `eng` and `imp eng` both reach the decimator through runEng() below, and nothing else in this file calls it for ENG. The core has a
// double face (processDouble, the loop the float32 face casts), and runEng() drives it: quality is read on the double output.
//   cand <plan> <in.dsd> <out.f64>                              a CANDIDATE shape (dsd_candidates.cpp, a plan file), its DOUBLE face,
//                                                                DSD_REFILL_BYTES chunks (never the production core)
//   imp  cand <ratio> <out.f64> <plan>                           the candidate's equivalent input-rate impulse response
//   cand-info <plan> [channels]                                  the candidate's delay, memory, work counts (one JSON line)
//   d10  <ratio> <bytes> [chunk]                                 witness: whole frames the core emits for `bytes` input bytes; the bytes that
//                                                                do not leave in a frame are CARRIED and leave through flush(); `chunk`
//                                                                feeds the stream in calls of that many bytes (default: one call)
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <string>
#include <vector>
#include "dsd_decimator.h"
#include "dsd_refill.h"
#include "dsd_modulator.h"
#include "dsd_candidates.h"
extern "C" {
#include "dsd.h"
}
using namespace voxmachina;

static std::vector<uint8_t> readAll(const char* p) {
    FILE* f = fopen(p, "rb");
    std::vector<uint8_t> v;
    if (!f) { perror(p); exit(2); }
    uint8_t buf[1 << 16];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, f)) > 0) v.insert(v.end(), buf, buf + n);
    fclose(f);
    return v;
}
static void writeD(const char* p, const std::vector<double>& v) {
    FILE* f = fopen(p, "wb");
    if (!f) { perror(p); exit(2); }
    fwrite(v.data(), sizeof(double), v.size(), f);
    fclose(f);
}

// THE ONE FACE (see above). The production refill is DSD_REFILL_BYTES per channel (DsdToPcmSource pcmBuffer = 4096 * 8 / R frames); whole frames only
// per call, a sub-frame remainder of the stream is not fed (the driver does not model the carry; the d10 mode does).
// The core is built through the RATE-PAIR constructor (ForRates): --out-hz N names the output rate (dsd rate = ratio x N).
static int g_outHz = 0;
static std::vector<double> runEng(int ratio, const std::vector<uint8_t>& in) {
    if (g_outHz <= 0) { fprintf(stderr, "eng: --out-hz is required\n"); exit(2); }
    MultiStageDsdDecimator d(MultiStageDsdDecimator::ForRates{}, ratio * g_outHz, g_outHz, 1);
    if (!d.valid()) { fprintf(stderr, "eng: ratio %d at %d Hz refused (reason %d)\n", ratio, g_outHz, (int)d.refusal()); exit(2); }
    const size_t fb = (size_t)ratio / 8, chunk = DSD_REFILL_BYTES;
    std::vector<double> out(chunk / fb + 8), y;
    for (size_t pos = 0; pos + fb <= in.size(); pos += chunk) {
        size_t n = std::min(chunk, in.size() - pos);
        n -= n % fb;
        const int k = d.processDouble(in.data() + pos, n, out.data(), (int)out.size());
        y.insert(y.end(), out.begin(), out.begin() + k);
    }
    // The stream as production delivers it: the declared leading delay is discarded and the tail flushed, so the N input frames give N output
    // frames, the first aligned with the first source sample (to the declared residual). Without this the startup transient from the 0x55 seed sits in the
    // measured stream and the noise cells read a few thousandths of a dB off the input's own spectrum.
    {
        std::vector<double> tail((size_t)d.leadingTrimFrames() + 4);
        for (int k; (k = d.flush(tail.data(), (int)tail.size())) > 0;) y.insert(y.end(), tail.begin(), tail.begin() + k);
        const size_t trim = std::min((size_t)d.leadingTrimFrames(), y.size());
        y.erase(y.begin(), y.begin() + (long)trim);
    }
    return y;
}
// A CANDIDATE shape (bench only): the double face of the plan's cascade, chunked as the production refill.
static const char* g_plan = nullptr;
static std::vector<double> runCand(int ratio, const std::vector<uint8_t>& in) {
    voxmachina::cand::Plan plan;
    std::string err;
    if (!voxmachina::cand::loadPlan(g_plan, plan, err)) { fprintf(stderr, "plan %s: %s\n", g_plan, err.c_str()); exit(2); }
    if (plan.ratio != ratio) { fprintf(stderr, "plan ratio %d != %d\n", plan.ratio, ratio); exit(2); }
    voxmachina::cand::Cascade d(plan, 1);
    const size_t fb = (size_t)ratio / 8, chunk = DSD_REFILL_BYTES;
    std::vector<double> out(chunk / fb + 8), y;
    for (size_t pos = 0; pos + fb <= in.size(); pos += chunk) {
        size_t n = std::min(chunk, in.size() - pos);
        n -= n % fb;
        const int k = d.processDouble(in.data() + pos, n, out.data(), (int)out.size());
        y.insert(y.end(), out.begin(), out.begin() + k);
    }
    return y;
}
static std::vector<double> runFfm(const std::vector<uint8_t>& in) {
    static bool init = false;
    if (!init) { ff_init_dsd_data(); init = true; }
    DSDContext c;
    memset(c.buf, 0x69, sizeof c.buf);       // FFmpeg's own init byte (dsddec.c)
    c.pos = 0;
    std::vector<float> out(in.size());
    ff_dsd2pcm_translate(&c, in.size(), 0, in.data(), 1, out.data(), 1);
    return std::vector<double>(out.begin(), out.end());
}

int main(int argc, char** argv) {
    {   // --out-hz N, anywhere: removed from argv before the positional parse
        int w = 1;
        for (int i = 1; i < argc; ++i) {
            if (std::string(argv[i]) == "--out-hz" && i + 1 < argc) { g_outHz = atoi(argv[++i]); continue; }
            argv[w++] = argv[i];
        }
        argc = w;
    }
    if (argc < 2) return 1;
    const std::string m = argv[1];
    if (m == "mod" && argc >= 8) {
        const uint32_t src = atoi(argv[2]), dsd = atoi(argv[3]);
        const double f = atof(argv[4]), A = atof(argv[5]);
        const size_t N = atoll(argv[6]);
        DsdModulator mod(src, dsd, 1);
        std::vector<float> x(N);
        for (size_t i = 0; i < N; ++i) x[i] = (float)(A * sin(2 * M_PI * f * i / src));
        const size_t room = 1 << 20;
        std::vector<uint8_t> buf(room), all;
        size_t done = 0;
        while (done < N) {
            auto r = mod.process(x.data() + done, N - done, buf.data(), room);
            done += r.framesConsumed;
            all.insert(all.end(), buf.begin(), buf.begin() + r.bytesPerChannel);
            if (r.framesConsumed == 0 && r.bytesPerChannel == 0) break;
        }
        FILE* o = fopen(argv[7], "wb");
        if (!o) { perror(argv[7]); return 2; }
        fwrite(all.data(), 1, all.size(), o);
        fclose(o);
        return 0;
    }
    if (m == "eng" && argc >= 5) { writeD(argv[4], runEng(atoi(argv[2]), readAll(argv[3]))); return 0; }
    if (m == "cand" && argc >= 5) { g_plan = argv[2]; voxmachina::cand::Plan p; std::string e; if (!voxmachina::cand::loadPlan(g_plan, p, e)) { fprintf(stderr, "%s\n", e.c_str()); return 2; }
        writeD(argv[4], runCand(p.ratio, readAll(argv[3]))); return 0; }
    if (m == "cand-info" && argc >= 3) {
        voxmachina::cand::Plan p; std::string e;
        if (!voxmachina::cand::loadPlan(argv[2], p, e)) { fprintf(stderr, "%s\n", e.c_str()); return 2; }
        const int chs = argc >= 4 ? atoi(argv[3]) : 1;
        voxmachina::cand::Cascade d(p, chs);
        const auto mem = d.memory(DSD_REFILL_BYTES);
        const auto w = d.work();
        printf("{\"describe\":\"%s\",\"ratio\":%d,\"channels\":%d,\"delay_bits\":%.3f,\"delay_frames\":%.4f,\"tables\":%zu,\"state_per_channel\":%zu,"
               "\"scratch\":%zu,\"lookups_per_frame\":%.3f,\"macs_per_frame\":%.3f}\n", d.describe().c_str(), d.ratio(), chs, d.delayBits(), d.delayFrames(),
               mem.tables, mem.statePerChannel, mem.scratch, w.lookups, w.macs);
        return 0;
    }
    if (m == "ffm" && argc >= 4) { writeD(argv[3], runFfm(readAll(argv[2]))); return 0; }
    if (m == "imp" && argc >= 5) {
        // Linear in the +/-1 sequence: flipping one bit at input index j changes the output by -2*h (bit 1 -> 0) at the output samples whose
        // window covers j. Background 0x55 (the decimator's own warm-start seed); flip the bit at every phase of one output period, all
        // output samples recorded. h is stored in (output start - input index) order (a constant offset and a time reversal, neither of
        // which moves a magnitude; a phase NON-LINEARITY is taken from a linear fit, so the reversal does not move that either).
        const std::string u = argv[2];
        const int R = atoi(argv[3]);
        if (u == "cand") { if (argc < 6) return 1; g_plan = argv[5]; }
        const int L = (u == "cand") ? (1 << 17) : (1 << 15);      // bytes: far longer than any window: the production cascade's longest equivalent response (DSD2048) spans ~26k bits; a candidate's can span 10^5
        std::vector<uint8_t> base(L, 0x55);
        auto run = [&](const std::vector<uint8_t>& b) { return u == "eng" ? runEng(R, b) : u == "cand" ? runCand(R, b) : runFfm(b); };
        const int D = (u == "eng" || u == "cand") ? R : 8;                       // decimation of the unit
        auto y0 = run(base);
        const int jc = (L / 2) * 8;                               // centre bit index
        std::vector<double> h(16384 * 8, 0.0);
        const int hc = (int)h.size() / 2;
        // `imp cand R out plan [p0 p1]`: only the input phases p0 .. p1-1 (a block of the bit-flip runs; blocks write disjoint entries, so their
        // outputs ADD to the whole response: the harness runs the blocks as parallel jobs)
        const int p0 = (u == "cand" && argc >= 8) ? atoi(argv[6]) : 0, p1 = (u == "cand" && argc >= 8) ? atoi(argv[7]) : D;
        for (int p = p0; p < p1; ++p) {
            const int j = jc + p;
            auto b = base;
            const int byte = j / 8, bit = 7 - (j % 8);
            const int was = (b[byte] >> bit) & 1;
            b[byte] ^= (1 << bit);
            auto y1 = run(b);
            const double s = was ? -2.0 : 2.0;
            for (size_t k = 0; k < y1.size(); ++k) {
                const double d = (y1[k] - y0[k]) / s;
                if (d == 0) continue;
                const long idx = hc + (long)k * D - j;
                if (idx >= 0 && idx < (long)h.size()) h[idx] = d;
            }
        }
        writeD(argv[4], h);
        return 0;
    }
    if (m == "d10" && argc >= 4) {
        const int R = atoi(argv[2]);
        const size_t bytes = (size_t)atoll(argv[3]);
        const size_t chunk = argc >= 5 ? (size_t)atoll(argv[4]) : bytes;
        const size_t fb = (size_t)R / 8;
        if (g_outHz <= 0) { fprintf(stderr, "d10: --out-hz is required\n"); return 2; }
        MultiStageDsdDecimator d(MultiStageDsdDecimator::ForRates{}, R * g_outHz, g_outHz, 1);
        if (!d.valid()) { fprintf(stderr, "d10: ratio %d at %d Hz refused (reason %d)\n", R, g_outHz, (int)d.refusal()); return 2; }
        std::vector<uint8_t> in(bytes, 0x55);
        std::vector<float> out(bytes / fb + 8);
        size_t frames = 0;
        for (size_t pos = 0; pos < bytes; pos += chunk) {
            const size_t n = std::min(chunk, bytes - pos);
            frames += (size_t)d.process(in.data() + pos, n, out.data(), (int)out.size());
        }
        // bytes that leave the core inside emitted frames: frames * fb; the rest (< one frame) are CARRIED, not dropped, and leave through flush()
        const size_t carried = bytes - frames * fb;
        size_t flushed = 0;
        std::vector<float> tail((size_t)d.leadingTrimFrames() + 8);
        for (int k; (k = d.flush(tail.data(), (int)tail.size())) > 0;) flushed += (size_t)k;
        printf("ratio=%d bytes=%zu chunk=%zu bytesPerFrame=%zu frames=%zu bytesEmitted=%zu bytesCarried=%zu bytesDropped=0 flushFrames=%zu owedFlushFrames=%d\n", R,
               bytes, chunk, fb, frames, frames * fb, carried, flushed, d.leadingTrimFrames() + (carried > 0 ? 1 : 0));
        return 0;
    }
    fprintf(stderr, "usage: dsd_probe mod|eng|ffm|imp|d10 ...\n");
    return 1;
}
