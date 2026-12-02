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

// resampler_bench cost driver: ONE process, both legs. The Engine (the production resampler through the JNI's create:
// the cascade, all four modes (two linear-phase, two minimum-phase)) and the peer (libsoxr VHQ through its C
// API, linked statically, exactly python-soxr's ResampleStream call shape: soxr_quality_spec(SOXR_VHQ, 0), SOXR_FLOAT32_I both
// ways, runtime spec NULL, one soxr_process per 1024-frame chunk, output capacity soxr_delay + n * ratio + 1) are timed on the same
// pinned core, interleaved, over the same uniform-noise stream. No Python is in the loop on either side.
//
// The protocol (cost.py): per pair, ROUNDS interleaved rounds; in each round every requested Engine mode runs once and the
// peer runs once after each of them (so the peer yields modes x rounds figures, the Engine rounds per mode); mono float32, 1024-
// frame chunks. The Engine's create (coefficient build) and the peer's first call (libsoxr's lazy filter build) are timed apart
// and excluded. The statistic (median of the runs; ratio = Engine / peer) is taken by the Python side from the raw runs printed here.
//
// THE OUTPUT RULE. Both sides go through ONE function,
// measure(), so the rule is the same by construction:
//   1. WARM-UP, alike: chunks are fed, untimed, until at least WARMUP_MIN (16) chunks have been fed AND the side has delivered
//      output (its first block completed: the latency, the cold first transform and the first touch are all outside the region);
//      then the side's deliverable output is DRAINED, untimed, so nothing computed before the region is counted inside it.
//   2. TIMED REGION: chunks are fed until at least OUT_TARGET samples have been delivered; then the side's deliverable output is
//      DRAINED INSIDE the region and COUNTED AS PRODUCED (Engine: process() with no input, which only empties the output ring;
//      peer: soxr_process() with a non-null input of length 0, which is not a flush). The figure divides the region's time by
//      every sample the region computed, delivered or queued.
// Why the drain and not ">= 4 stage-0 blocks": stopping at the first chunk whose DELIVERED total reached the target would let a
// stage-0 block completed late in the region leave its burst queued in the ring -- paid for, not counted (8000 -> 705600 E3: two
// blocks of ~573,800 samples computed, 568,517 counted, a bias of 2.02). Counting the drain makes counted == computed, which removes
// that bias exactly, where ">= 4 blocks" only bounds it at (k + 1) / k. Any residue (input copied into a partly filled block at
// either edge) is a copy, not arithmetic, and falls on both sides alike.
//
// THE PAIR'S WARM-UP SPIN, MEMORY-SIDE: before a
// pair's first timed run, warm_spin() streams a 16 MB buffer with a cache-line-defeating stride for WARM_SPIN_MS (300 ms), untimed.
// A compute-only spin ramps the core (2.84 GHz throughout) but leaves the memory side (LLCC / DDR, governed apart) cold,
// and the same binary spreads +-25-35 % between invocations (16000 -> 32000 E0: 10.5-20.3 ns); streamed, the runs
// sit within a few per cent. It runs once per pair, before the interleaved rounds, identical for both sides; the round order is
// FIXED (Engine first, then the peer), so the Engine's first run is always the one nearest the spin.
//
// usage: rs_time <pairs.txt> <rounds> <out_samples> <core> <modes>      modes: a string of digits, e.g. 0123 or 03
// output: one JSON object per pair per line (no pretty-printing), then the line "DONE".
#include "resampler_cascade.h"
extern "C" {
#include "soxr.h"
}
namespace rc = voxmachina::resampler_cascade;
// The Engine exactly as the JNI creates it: rc::Resampler::create(src, tgt, channels, mode, &status) (production, float ring), all four modes.
struct Rs {
    rc::Resampler* c = nullptr;
    bool open(int src, int tgt, int ch, int mode) { rc::Status st; c = rc::Resampler::create(src, tgt, ch, mode, &st); return c != nullptr; }
    int process(const float* in, int n, float* out, int maxOut) { return c->process(in, n, out, maxOut); }
    void close() { delete c; c = nullptr; }
};
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <string>
#include <vector>
#ifdef _WIN32
#include <windows.h>
static int pin(int core) { return SetThreadAffinityMask(GetCurrentThread(), (DWORD_PTR)1 << core) ? 0 : 1; }
static long freq_khz(int) { return 0; }                       // no cpufreq node on the host
#else
#include <sched.h>
static int pin(int core) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(core, &set);
    return sched_setaffinity(0, sizeof(set), &set);
}
static long freq_khz(int core) {                              // the pinned core's current frequency, kHz; -1 if unreadable
    char path[128];
    std::snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", core);
    FILE* f = std::fopen(path, "r");
    if (!f) return -1;
    long v = -1;
    if (std::fscanf(f, "%ld", &v) != 1) v = -1;
    std::fclose(f);
    return v;
}
#endif
using clk = std::chrono::steady_clock;
static const int CHUNK = 1024, WARMUP_MIN = 16;

static std::vector<float> make_pool(long inFrames) {
    std::vector<float> in((size_t)inFrames);
    std::mt19937 g(1);
    std::uniform_real_distribution<float> u(-0.5f, 0.5f);
    for (auto& v : in) v = u(g);
    return in;
}

// out: samples counted in the region (delivered + drained); drained: the part of out the closing drain delivered;
// in: input frames fed in the region; warm: chunks fed in the warm-up
struct Run { double ns = 0; double aux_ms = 0; long out = 0; long in = 0; long drained = 0; long warm = 0; };

// THE OUTPUT RULE (see the header), one body for both sides. call(c) feeds chunk c and returns the samples it delivered;
// drain() returns the samples one input-less call delivered (0 when nothing is left). aux_ms is left to the caller.
template <class Call, class Drain>
static Run measure(const char* who, long outTarget, long maxChunks, Call call, Drain drain, long& fed) {
    auto drainAll = [&]() { long t = 0; for (long k; (k = drain()) > 0;) t += k; return t; };
    Run r;
    long c = 0, warmOut = 0;
    for (; c < WARMUP_MIN || warmOut == 0; ++c) {
        if (c >= maxChunks) { std::fprintf(stderr, "%s: no output in the warm-up after %ld chunks\n", who, c); std::exit(6); }
        warmOut += call(c);
    }
    drainAll();
    r.warm = c;
    fed = 0;
    long produced = 0;
    const long c0 = c;
    const auto t0 = clk::now();
    for (; produced < outTarget; ++c) {
        if (c - c0 >= maxChunks) { std::fprintf(stderr, "%s: no output after %ld chunks\n", who, c - c0); std::exit(6); }
        produced += call(c);
    }
    r.drained = drainAll();
    produced += r.drained;
    const auto t1 = clk::now();
    r.ns = std::chrono::duration<double, std::nano>(t1 - t0).count() / (double)produced;
    r.out = produced;
    r.in = fed;
    return r;
}

// the Engine: create timed apart (aux_ms); the production call shape (maxOut = n * ratio + 64, the rest queued in the ring)
static Run run_engine(int mode, int S, int R, long outTarget, const std::vector<float>& in) {
    const double ratio = (double)R / (double)S;
    const long inFrames = (long)in.size();
    const auto c0 = clk::now();
    Rs s;
    if (!s.open(S, R, 1, mode)) { std::fprintf(stderr, "create failed mode %d %d->%d\n", mode, S, R); std::exit(5); }
    const auto c1 = clk::now();
    std::vector<float> y((size_t)std::ceil((double)CHUNK * ratio) + 64);
    long fed = 0;
    volatile float sink = 0;
    const long poolChunks = (inFrames + CHUNK - 1) / CHUNK;
    auto call = [&](long c) -> long {
        const long pos = (c % poolChunks) * CHUNK;
        const int n = (int)std::min<long>(CHUNK, inFrames - pos);
        const int maxOut = (int)std::ceil((double)n * ratio) + 64;
        if ((size_t)maxOut > y.size()) y.resize((size_t)maxOut);
        const int k = s.process(in.data() + pos, n, y.data(), maxOut);
        fed += n;
        sink = sink + y[0];
        return (long)k;
    };
    auto drain = [&]() -> long {                                // no input: process() only empties the output ring
        const int k = s.process(in.data(), 0, y.data(), (int)y.size());
        sink = sink + y[0];
        return (long)k;
    };
    Run r = measure("engine", outTarget, poolChunks * 64 + 4096, call, drain, fed);
    if (s.c->droppedFrames() != 0) {
        std::fprintf(stderr, "engine: %lld input frames dropped mode %d %d->%d\n", (long long)s.c->droppedFrames(), mode, S, R);
        std::exit(10);
    }
    s.close();
    r.aux_ms = std::chrono::duration<double, std::milli>(c1 - c0).count();
    return r;
}

static soxr_t make_soxr(int S, int R) {
    soxr_error_t err = nullptr;
    soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
    soxr_quality_spec_t q = soxr_quality_spec(SOXR_VHQ, 0);
    soxr_t s = soxr_create((double)S, (double)R, 1, &err, &io, &q, nullptr);
    if (err || !s) { std::fprintf(stderr, "soxr_create: %s\n", err ? err : "null"); std::exit(8); }
    return s;
}

// the peer: its first call timed apart (aux_ms; libsoxr's lazy filter build), inside the same warm-up the Engine has
static Run run_peer(int S, int R, long outTarget, const std::vector<float>& in) {
    const double ratio = (double)R / (double)S;
    const long inFrames = (long)in.size();
    soxr_t s = make_soxr(S, R);
    const long poolChunks = (inFrames + CHUNK - 1) / CHUNK;
    std::vector<float> y(4096);
    volatile float sink = 0;
    long fed = 0;
    double firstMs = -1;
    auto call = [&](long c) -> long {
        const long pos = (c % poolChunks) * CHUNK;
        const size_t n = (size_t)std::min<long>(CHUNK, inFrames - pos);
        const size_t req = (size_t)soxr_delay(s) + (size_t)((double)n * ratio) + 1;
        if (y.size() < req + 16) y.resize(req * 2 + 16);
        size_t odone = 0;
        const bool first = firstMs < 0;
        const auto f0 = first ? clk::now() : clk::time_point{};
        soxr_error_t e = soxr_process(s, in.data() + pos, n, nullptr, y.data(), y.size(), &odone);
        if (first) firstMs = std::chrono::duration<double, std::milli>(clk::now() - f0).count();
        if (e) { std::fprintf(stderr, "soxr_process: %s\n", e); std::exit(9); }
        sink = sink + y[0];
        fed += (long)n;
        return (long)odone;
    };
    auto drain = [&]() -> long {                                // a non-null input of length 0: output only, NOT a flush
        size_t odone = 0;
        soxr_error_t e = soxr_process(s, in.data(), 0, nullptr, y.data(), y.size(), &odone);
        if (e) { std::fprintf(stderr, "soxr_process (drain): %s\n", e); std::exit(9); }
        sink = sink + y[0];
        return (long)odone;
    };
    Run r = measure("peer", outTarget, poolChunks * 64 + 4096, call, drain, fed);
    soxr_delete(s);
    r.aux_ms = firstMs;
    return r;
}

static const int WARM_SPIN_MS = 300;

// a memory-streaming spin (see the header): 2^21 doubles (16 MB, beyond the caches), read at a stride of 4099 doubles so every
// load is a new line, until ms have passed; ramps the core AND the memory side before a pair's first timed run
static void warm_spin(int ms) {
    constexpr size_t kWords = (size_t)1 << 21;
    static std::vector<double> big(kWords, 1.0);
    const auto t = clk::now();
    double acc = 0;
    size_t k = 0;
    while (std::chrono::duration<double, std::milli>(clk::now() - t).count() < ms)
        for (int i = 0; i < 4096; ++i) {
            acc += big[k];
            k = (k + 4099) & (kWords - 1);
        }
    volatile double sink = acc;
    (void)sink;
}

static void put_runs(const char* key, const std::vector<Run>& v, int which) {
    std::printf("\"%s\":[", key);
    for (size_t i = 0; i < v.size(); ++i) {
        const Run& r = v[i];
        if (which == 0) std::printf("%s%.4f", i ? "," : "", r.ns);
        else if (which == 1) std::printf("%s%.4f", i ? "," : "", r.aux_ms);
        else if (which == 2) std::printf("%s%ld", i ? "," : "", r.out);
        else if (which == 3) std::printf("%s%ld", i ? "," : "", r.in);
        else if (which == 4) std::printf("%s%ld", i ? "," : "", r.drained);
        else std::printf("%s%ld", i ? "," : "", r.warm);
    }
    std::printf("]");
}

int main(int argc, char** argv) {
    if (argc < 6) { std::fprintf(stderr, "usage: rs_time <pairs.txt> <rounds> <out_samples> <core> <modes>\n"); return 2; }
    FILE* pf = std::fopen(argv[1], "r");
    if (!pf) { std::fprintf(stderr, "cannot open %s\n", argv[1]); return 3; }
    const int rounds = std::atoi(argv[2]);
    const long outTarget = std::atol(argv[3]);
    const int core = std::atoi(argv[4]);
    const std::string modes = argv[5];
    if (core >= 0 && pin(core) != 0) { std::fprintf(stderr, "pin to core %d failed\n", core); return 7; }
    int S, R;
    while (std::fscanf(pf, "%d %d", &S, &R) == 2) {
        auto in = make_pool((long)std::ceil((double)outTarget / ((double)R / (double)S)) + 1);
        std::vector<std::vector<Run>> eng(modes.size());
        std::vector<Run> peer;
        warm_spin(WARM_SPIN_MS);
        const long fb = freq_khz(core);
        for (int r = 0; r < rounds; ++r)
            for (size_t m = 0; m < modes.size(); ++m) {
                eng[m].push_back(run_engine(modes[m] - '0', S, R, outTarget, in));
                peer.push_back(run_peer(S, R, outTarget, in));
            }
        const long fa = freq_khz(core);
        std::printf("{\"src\":%d,\"tgt\":%d,\"rounds\":%d,\"out_samples\":%ld,\"core\":%d,\"fkhz_before\":%ld,\"fkhz_after\":%ld,\"peer\":{", S, R, rounds, outTarget, core, fb, fa);
        put_runs("ns_runs", peer, 0); std::printf(",");
        put_runs("first_call_ms_runs", peer, 1); std::printf(",");
        put_runs("out_runs", peer, 2); std::printf(",");
        put_runs("in_runs", peer, 3); std::printf(",");
        put_runs("drained_runs", peer, 4); std::printf(",");
        put_runs("warm_chunks_runs", peer, 5);
        std::printf("},\"modes\":{");
        for (size_t m = 0; m < modes.size(); ++m) {
            std::printf("%s\"E%c\":{", m ? "," : "", modes[m]);
            put_runs("ns_runs", eng[m], 0); std::printf(",");
            put_runs("create_ms_runs", eng[m], 1); std::printf(",");
            put_runs("out_runs", eng[m], 2); std::printf(",");
            put_runs("in_runs", eng[m], 3); std::printf(",");
            put_runs("drained_runs", eng[m], 4); std::printf(",");
            put_runs("warm_chunks_runs", eng[m], 5);
            std::printf("}");
        }
        std::printf("}}\n");
        std::fflush(stdout);
    }
    std::fclose(pf);
    std::printf("DONE\n");
    return 0;
}
