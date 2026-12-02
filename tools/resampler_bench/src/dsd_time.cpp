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

// resampler_bench DSD cost driver for the Sovereign Decimator. A SIBLING of rs_time.cpp, which is left
// untouched; the protocol is the Furnace's, restated by cost.py and re-used here function for function (measure(), warm_spin(), pin()):
// ONE process, ONE pinned core, three units timed interleaved over the SAME random bit stream, no Python in any loop:
//   ENG  the production MultiStageDsdDecimator (the JNI's class, the float32 face), DSD_REFILL_BYTES chunks (the production refill);
//   VHQ  libsoxr VHQ at the pinned commit (peer_build.py, static, WITH_CR64S=OFF: the scalar engine), decimating the +-1 float32 stream
//        directly (soxr_quality_spec(SOXR_VHQ, 0), SOXR_FLOAT32_I both ways, one soxr_process per chunk of 32768 input samples = the
//        same 4096 bytes). The bits -> float expansion is done UNTIMED (a pool), which favours VHQ and is declared;
//   FFM  FFmpeg n7.1 ff_dsd2pcm_translate (/8) per 4096-byte chunk, then, above ratio 8, libsoxr VHQ (/ (R/8)) on the 4096 floats, as FFmpeg's
//        players run it. The FFmpeg object exists in this bench driver and nowhere else.
// CHANNELS (--channels N, default 1): ENG is driven as production drives it, ONE planar N-channel MultiStageDsdDecimator(R, N, 0) call per refill of
// N x DSD_REFILL_BYTES bytes (channel c at offset c x DSD_REFILL_BYTES); its ns is reported PER OUTPUT SAMPLE PER CHANNEL (total time / frames / N).
// VHQ and FFM stay one mono run: N independent mono runs cost N x the mono figure, so the peer's per-channel figure IS the mono figure (declared).
// Per rate, ROUNDS rounds, in each round ENG, VHQ, FFM once each (fixed order); the statistic is the RATIO OF MEDIANS (cost.py).
// THE OUTPUT RULE is the Furnace's, one function for all three: warmed alike (>= 16 chunks and the first output, untimed, then drained), input
// fed until at least OUT_TARGET samples are delivered in the timed region, the queued output drained INSIDE the region and COUNTED; creation and
// the peer's first call timed apart. A memory-streaming warm-up spin runs once per rate before its first timed run.
//   dsd_time <rates.txt> <rounds> <out_samples> <core> [--channels N]   rates.txt: one line per rate, "<ratio> <fout_hz>"; out_samples = frames
// CANDIDATE: `--cand <plan>` replaces the production core in the ENG slot by the plan's cascade (dsd_candidates.cpp), its SHIPPING
// float32 face (a cast of the double result of the same hot loop), every other line of the protocol unchanged.
//   dsd_time lut <groups> <rounds> <outputs> <core>           the KERNEL FLOOR: ns per byte-LUT lookup of a direct FIR window of <groups>
//                                                             groups (int64 table[groups][256]), the window sliding one byte per output
//   --no-ffm                                                  skip the FFmpeg yardstick (the device leg: FFmpeg is not built for arm64 as a measured unit); the "FFM" object is then omitted
//   dsd_time latency <rates.txt> <runs> <core> [--channels N]  per rate, RUNS runs of (microseconds): construction of a production handle (the table bake);
//                                                             COLD = construction + feeding DSD_REFILL_BYTES chunks until the first output frame AFTER the leading trim
//                                                             is delivered; RESET = reset() alone, and reset() + the same feed on a used handle (the seek path). The caches
//                                                             are evicted (an 8 MiB write sweep) before each run. Chunk granularity is the production refill.
// output: one JSON object per line, then "DONE".
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include "dsd_decimator.h"
#include "dsd_refill.h"
#include "dsd_candidates.h"
extern "C" {
#include "soxr.h"
#ifndef DSD_TIME_NO_FFM
#include "dsd.h"
#endif
}
#ifdef _WIN32
#include <windows.h>
static int pin(int core) { return SetThreadAffinityMask(GetCurrentThread(), (DWORD_PTR)1 << core) ? 0 : 1; }
#else
#include <sched.h>
static int pin(int core) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(core, &set);
    return sched_setaffinity(0, sizeof(set), &set);
}
#endif
using clk = std::chrono::steady_clock;
static const int WARMUP_MIN = 16, WARM_SPIN_MS = 300;
static const size_t CHUNK_BYTES = DSD_REFILL_BYTES, POOL_BYTES = 1 << 19;   // the production refill per channel (dsd_refill.h); a pool, cycled
static const char* g_plan = nullptr;
static int g_pattern = 0;                         // --pattern random (0, default) | idle (1: every byte 0x69, the DSD transport idle): the SAME bytes feed ENG, VHQ and FFM
#ifdef DSD_TIME_NO_FFM                            // the device build (-DDSD_TIME_NO_FFM): FFmpeg's dsd.c is not linked and the FFM slot is compiled out
static bool g_noFfm = true;
#else
static bool g_noFfm = false;
#endif
static int g_channels = 1;                        // --channels N: the width of ENG's planar call (the peers are mono, declared)

struct Run { double ns = 0; double aux_ms = 0; long out = 0; long drained = 0; };

// THE FURNACE'S OUTPUT RULE (rs_time.cpp measure()), one body for every unit
template <class Call, class Drain>
static Run measure(const char* who, long outTarget, long maxChunks, Call call, Drain drain) {
    auto drainAll = [&]() { long t = 0; for (long k; (k = drain()) > 0;) t += k; return t; };
    Run r;
    long c = 0, warmOut = 0;
    for (; c < WARMUP_MIN || warmOut == 0; ++c) {
        if (c >= maxChunks) { std::fprintf(stderr, "%s: no output in the warm-up after %ld chunks\n", who, c); std::exit(6); }
        warmOut += call(c);
    }
    drainAll();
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
    return r;
}

static void warm_spin(int ms) {                 // rs_time.cpp warm_spin(): 16 MB strided stream, ramps the core and the memory side
    constexpr size_t kWords = (size_t)1 << 21;
    static std::vector<double> big(kWords, 1.0);
    const auto t = clk::now();
    double acc = 0;
    size_t k = 0;
    while (std::chrono::duration<double, std::milli>(clk::now() - t).count() < ms)
        for (int i = 0; i < 4096; ++i) { acc += big[k]; k = (k + 4099) & (kWords - 1); }
    volatile double sink = acc;
    (void)sink;
}

static soxr_t make_soxr(double fi, double fo) {
    soxr_error_t err = nullptr;
    soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
    soxr_quality_spec_t q = soxr_quality_spec(SOXR_VHQ, 0);
    soxr_t s = soxr_create(fi, fo, 1, &err, &io, &q, nullptr);
    if (err || !s) { std::fprintf(stderr, "soxr_create: %s\n", err ? err : "null"); std::exit(8); }
    return s;
}

// a soxr stage fed n float32 samples per call; returns the samples delivered
struct SoxrStage {
    soxr_t s;
    double ratio;
    std::vector<float> y;
    SoxrStage(double fi, double fo) : s(make_soxr(fi, fo)), ratio(fo / fi), y(4096) {}
    ~SoxrStage() { soxr_delete(s); }
    long feed(const float* in, size_t n, double* firstMs) {
        const size_t req = (size_t)soxr_delay(s) + (size_t)((double)n * ratio) + 1;
        if (y.size() < req + 16) y.resize(req * 2 + 16);
        size_t odone = 0;
        const bool first = firstMs && *firstMs < 0;
        const auto f0 = first ? clk::now() : clk::time_point{};
        soxr_error_t e = soxr_process(s, in, n, nullptr, y.data(), y.size(), &odone);
        if (first) *firstMs = std::chrono::duration<double, std::milli>(clk::now() - f0).count();
        if (e) { std::fprintf(stderr, "soxr_process: %s\n", e); std::exit(9); }
        return (long)odone;
    }
    long drain(const float* in) {                // a non-null input of length 0: output only, NOT a flush
        size_t odone = 0;
        soxr_error_t e = soxr_process(s, in, 0, nullptr, y.data(), y.size(), &odone);
        if (e) { std::fprintf(stderr, "soxr_process (drain): %s\n", e); std::exit(9); }
        return (long)odone;
    }
};

struct Pools {
    std::vector<uint8_t> bytes;
    std::vector<float> pm1;                      // the same bits as +-1 float32 (untimed expansion)
    Pools() : bytes(POOL_BYTES), pm1(POOL_BYTES * 8) {
        uint32_t s = 2463534242u;
        for (auto& v : bytes) { s ^= s << 13; s ^= s >> 17; s ^= s << 5; v = g_pattern ? (uint8_t)0x69 : (uint8_t)s; }
        for (size_t i = 0; i < bytes.size(); ++i)
            for (int b = 0; b < 8; ++b) pm1[i * 8 + b] = ((bytes[i] >> (7 - b)) & 1) ? 1.0f : -1.0f;
    }
    const uint8_t* chunk(long c) const { return bytes.data() + (size_t)(c % (long)(POOL_BYTES / CHUNK_BYTES)) * CHUNK_BYTES; }
    const float* chunkPm1(long c) const { return pm1.data() + (size_t)(c % (long)(POOL_BYTES / CHUNK_BYTES)) * CHUNK_BYTES * 8; }
    // ENG's planar call: g_channels consecutive refills of the pool are the channels' blocks (channel k at offset k x CHUNK_BYTES)
    const uint8_t* planar(long c) const { return bytes.data() + (size_t)(c % (long)(POOL_BYTES / (CHUNK_BYTES * g_channels))) * CHUNK_BYTES * g_channels; }
};

static Run run_eng(int R, int fo, long outTarget, const Pools& P) {
    const size_t frames = CHUNK_BYTES / (size_t)(R / 8) + 8;
    std::vector<float> y(frames * (size_t)g_channels);                 // interleaved frames, as production's pcmBuffer
    volatile float sink = 0;
    double createMs = 0;
    Run r;
    if (g_plan) {
        voxmachina::cand::Plan plan;
        std::string err;
        if (!voxmachina::cand::loadPlan(g_plan, plan, err) || plan.ratio != R) { std::fprintf(stderr, "plan %s: %s (ratio %d)\n", g_plan, err.c_str(), R); std::exit(2); }
        const auto c0 = clk::now();
        voxmachina::cand::Cascade d(plan, g_channels);
        createMs = std::chrono::duration<double, std::milli>(clk::now() - c0).count();
        auto call = [&](long c) -> long {
            const int k = d.process(P.planar(c), CHUNK_BYTES * (size_t)g_channels, y.data(), (int)frames);
            sink = sink + y[0];
            return k;
        };
        auto drain = [&]() -> long { return 0; };
        r = measure("ENG", outTarget, 1 << 20, call, drain);
    } else {
        const auto c0 = clk::now();
        voxmachina::MultiStageDsdDecimator d(voxmachina::MultiStageDsdDecimator::ForRates{}, R * fo, fo, g_channels);   // the rate-pair constructor
        if (!d.valid()) { std::fprintf(stderr, "ENG: %d -> %d Hz refused (reason %d)\n", R * fo, fo, (int)d.refusal()); std::exit(2); }
        createMs = std::chrono::duration<double, std::milli>(clk::now() - c0).count();
        auto call = [&](long c) -> long {
            const int k = d.process(P.planar(c), CHUNK_BYTES * (size_t)g_channels, y.data(), (int)frames);
            sink = sink + y[0];
            return k;
        };
        auto drain = [&]() -> long { return 0; };      // the core has no output ring: everything it computed was delivered
        r = measure("ENG", outTarget, 1 << 20, call, drain);
    }
    r.aux_ms = createMs;
    r.ns /= (double)g_channels;                    // per output sample PER CHANNEL: the time of a planar call serves g_channels samples per frame
    return r;
}

static Run run_vhq(int R, int fo, long outTarget, const Pools& P) {
    SoxrStage s((double)R * fo, (double)fo);
    volatile float sink = 0;
    double firstMs = -1;
    auto call = [&](long c) -> long {
        const long k = s.feed(P.chunkPm1(c), CHUNK_BYTES * 8, &firstMs);
        sink = sink + s.y[0];
        return k;
    };
    auto drain = [&]() -> long { const long k = s.drain(P.pm1.data()); sink = sink + s.y[0]; return k; };
    Run r = measure("VHQ", outTarget, 1 << 20, call, drain);
    r.aux_ms = firstMs;
    return r;
}

#ifndef DSD_TIME_NO_FFM
static Run run_ffm(int R, int fo, long outTarget, const Pools& P) {
    ff_init_dsd_data();
    DSDContext ctx;
    memset(ctx.buf, 0x69, sizeof ctx.buf);
    ctx.pos = 0;
    std::vector<float> f(CHUNK_BYTES);
    SoxrStage* s = R > 8 ? new SoxrStage((double)R * fo / 8.0, (double)fo) : nullptr;
    volatile float sink = 0;
    double firstMs = -1;
    auto call = [&](long c) -> long {
        ff_dsd2pcm_translate(&ctx, CHUNK_BYTES, 0, P.chunk(c), 1, f.data(), 1);
        sink = sink + f[0];
        if (!s) return (long)CHUNK_BYTES;
        const long k = s->feed(f.data(), CHUNK_BYTES, &firstMs);
        sink = sink + s->y[0];
        return k;
    };
    auto drain = [&]() -> long { if (!s) return 0; const long k = s->drain(f.data()); sink = sink + s->y[0]; return k; };
    Run r = measure("FFM", outTarget, 1 << 20, call, drain);
    r.aux_ms = firstMs;
    delete s;
    return r;
}
#endif

static void put_runs(const char* key, const std::vector<Run>& v, bool aux) {
    std::printf("\"%s\":[", key);
    for (size_t i = 0; i < v.size(); ++i) std::printf("%s%.4f", i ? "," : "", aux ? v[i].aux_ms : v[i].ns);
    std::printf("]");
}
static void put_counts(const char* key, const std::vector<Run>& v) {
    std::printf("\"%s\":[", key);
    for (size_t i = 0; i < v.size(); ++i) std::printf("%s%ld", i ? "," : "", v[i].out);
    std::printf("]");
}

// the kernel floor: a direct FIR of `groups` byte groups, int64 table[groups][256], one output per byte of stream (window slides one byte)
static void lut_floor(int groups, int rounds, long outputs, const Pools& P) {
    std::vector<int64_t> tab((size_t)groups * 256);
    uint64_t s = 88172645463325252ull;
    for (auto& v : tab) { s ^= s << 13; s ^= s >> 7; s ^= s << 17; v = (int64_t)(s >> 20) - (1ll << 42); }
    std::vector<double> ns;
    volatile int64_t sink = 0;
    const size_t span = POOL_BYTES - (size_t)groups;
    for (int r = 0; r < rounds; ++r) {
        int64_t acc = 0;
        const auto t0 = clk::now();
        for (long o = 0; o < outputs; ++o) {
            const uint8_t* w = P.bytes.data() + ((size_t)o % span);
            int64_t sum = 0;
            for (int g = 0; g < groups; ++g) sum += tab[(size_t)g * 256 + w[g]];
            acc += sum;
        }
        const auto t1 = clk::now();
        sink = sink + acc;
        ns.push_back(std::chrono::duration<double, std::nano>(t1 - t0).count() / ((double)outputs * groups));
    }
    std::printf("{\"groups\":%d,\"outputs\":%ld,\"ns_per_lookup_runs\":[", groups, outputs);
    for (size_t i = 0; i < ns.size(); ++i) std::printf("%s%.5f", i ? "," : "", ns[i]);
    std::printf("]}\n");
}

// construction and first-frame latency of the production core, microseconds
static void evict_caches() {
    static std::vector<uint8_t> junk(8u << 20, 1);
    for (size_t i = 0; i < junk.size(); i += 64) junk[i] = (uint8_t)(junk[i] + 1);
    volatile uint8_t sink = junk[junk.size() / 2];
    (void)sink;
}
static double us_since(clk::time_point t0) { return std::chrono::duration<double, std::micro>(clk::now() - t0).count(); }

// feed refills until the cumulative frames exceed `trim` (the first frame after the leading trim has then been delivered); -> calls made
static int feed_to_first(voxmachina::MultiStageDsdDecimator& d, int trim, const Pools& P, std::vector<float>& y, size_t frames) {
    long got = 0;
    int calls = 0;
    for (long c = 0; got <= trim; ++c, ++calls) {
        if (calls > (1 << 20)) { std::fprintf(stderr, "latency: no output after %d calls\n", calls); std::exit(6); }
        const int k = d.process(P.planar(c), CHUNK_BYTES * (size_t)g_channels, y.data(), (int)frames);
        if (k < 0) { std::fprintf(stderr, "latency: process refused (%d)\n", k); std::exit(6); }
        got += k;
    }
    return calls;
}

static void put_vec(const char* key, const std::vector<double>& v) {
    std::printf("\"%s\":[", key);
    for (size_t i = 0; i < v.size(); ++i) std::printf("%s%.2f", i ? "," : "", v[i]);
    std::printf("]");
}

static void latency_rate(int R, int fo, int runs, const Pools& P) {
    using D = voxmachina::MultiStageDsdDecimator;
    const size_t frames = CHUNK_BYTES / (size_t)(R / 8) + 8;
    std::vector<float> y(frames * (size_t)g_channels);
    std::vector<double> ctor, cold, rst, rstFirst;
    int trim = 0, calls = 0;
    size_t tableBytes = 0;
    for (int i = 0; i < runs; ++i) {
        evict_caches();
        const auto t0 = clk::now();
        D d(D::ForRates{}, R * fo, fo, g_channels);
        const double c = us_since(t0);
        if (!d.valid()) { std::fprintf(stderr, "latency: %d -> %d refused (%d)\n", R * fo, fo, (int)d.refusal()); std::exit(2); }
        trim = d.leadingTrimFrames();
        tableBytes = d.tableBytes();
        calls = feed_to_first(d, trim, P, y, frames);
        cold.push_back(us_since(t0));
        ctor.push_back(c);
        // the seek path on the same (now used) handle: dirty it, evict, time reset() and reset() + feed
        for (long k = 0; k < 4; ++k) d.process(P.planar(k), CHUNK_BYTES * (size_t)g_channels, y.data(), (int)frames);
        evict_caches();
        const auto t1 = clk::now();
        d.reset();
        rst.push_back(us_since(t1));
        feed_to_first(d, trim, P, y, frames);
        rstFirst.push_back(us_since(t1));
    }
    std::printf("{\"ratio\":%d,\"fo\":%d,\"channels\":%d,\"runs\":%d,\"leading_trim_frames\":%d,\"calls_to_first\":%d,\"table_bytes\":%zu,", R, fo, g_channels, runs, trim, calls, tableBytes);
    put_vec("construct_us", ctor); std::printf(",");
    put_vec("cold_first_frame_us", cold); std::printf(",");
    put_vec("reset_us", rst); std::printf(",");
    put_vec("reset_first_frame_us", rstFirst);
    std::printf("}\n");
    std::fflush(stdout);
}

int main(int argc, char** argv) {
    {   // --channels N, anywhere: removed from argv before the positional parse
        int w = 1;
        for (int i = 1; i < argc; ++i) {
            if (std::string(argv[i]) == "--channels" && i + 1 < argc) { g_channels = std::atoi(argv[++i]); continue; }
            if (std::string(argv[i]) == "--no-ffm") { g_noFfm = true; continue; }
            if (std::string(argv[i]) == "--cand" && i + 1 < argc) { g_plan = argv[++i]; continue; }
            if (std::string(argv[i]) == "--pattern" && i + 1 < argc) { const std::string v = argv[++i]; g_pattern = (v == "idle") ? 1 : 0; if (v != "idle" && v != "random") { std::fprintf(stderr, "--pattern random|idle\n"); return 2; } continue; }
            argv[w++] = argv[i];
        }
        argc = w;
        if (g_channels < 1 || g_channels > 8) { std::fprintf(stderr, "--channels must be 1..8\n"); return 2; }
    }
    if (argc >= 6 && std::string(argv[1]) == "lut") {
        if (std::atoi(argv[5]) >= 0 && pin(std::atoi(argv[5])) != 0) { std::fprintf(stderr, "pin failed\n"); return 7; }
        static Pools P;
        warm_spin(WARM_SPIN_MS);
        lut_floor(std::atoi(argv[2]), std::atoi(argv[3]), std::atol(argv[4]), P);
        std::printf("DONE\n");
        return 0;
    }
    if (argc >= 5 && std::string(argv[1]) == "latency") {
        FILE* lf = std::fopen(argv[2], "r");
        if (!lf) { std::fprintf(stderr, "cannot open %s\n", argv[2]); return 3; }
        const int runs = std::atoi(argv[3]);
        if (std::atoi(argv[4]) >= 0 && pin(std::atoi(argv[4])) != 0) { std::fprintf(stderr, "pin failed\n"); return 7; }
        static Pools LP;
        int R, fo;
        while (std::fscanf(lf, "%d %d", &R, &fo) == 2) { warm_spin(WARM_SPIN_MS); latency_rate(R, fo, runs, LP); }
        std::fclose(lf);
        std::printf("DONE\n");
        return 0;
    }
    if (argc < 5) { std::fprintf(stderr, "usage: dsd_time <rates.txt> <rounds> <out_samples> <core> [--channels N] [--no-ffm] [--cand PLAN] [--pattern random|idle] | lut <groups> <rounds> <outputs> <core> | latency <rates.txt> <runs> <core> [--channels N]\n"); return 2; }
    FILE* pf = std::fopen(argv[1], "r");
    if (!pf) { std::fprintf(stderr, "cannot open %s\n", argv[1]); return 3; }
    const int rounds = std::atoi(argv[2]);
    const long outTarget = std::atol(argv[3]);
    const int core = std::atoi(argv[4]);
    if (core >= 0 && pin(core) != 0) { std::fprintf(stderr, "pin to core %d failed\n", core); return 7; }
    static Pools P;
    int R, fo;
    while (std::fscanf(pf, "%d %d", &R, &fo) == 2) {
        std::vector<Run> eng, vhq, ffm;
        warm_spin(WARM_SPIN_MS);
        for (int r = 0; r < rounds; ++r) {
            eng.push_back(run_eng(R, fo, outTarget, P));
            vhq.push_back(run_vhq(R, fo, outTarget, P));
#ifndef DSD_TIME_NO_FFM
            if (!g_noFfm) ffm.push_back(run_ffm(R, fo, outTarget, P));
#endif
        }
        std::printf("{\"ratio\":%d,\"fo\":%d,\"rounds\":%d,\"out_samples\":%ld,\"core\":%d,\"channels\":%d,\"ENG\":{", R, fo, rounds, outTarget, core, g_channels);
        put_runs("ns_runs", eng, false); std::printf(","); put_runs("create_ms_runs", eng, true); std::printf(","); put_counts("out_runs", eng);
        std::printf("},\"VHQ\":{");
        put_runs("ns_runs", vhq, false); std::printf(","); put_runs("first_call_ms_runs", vhq, true); std::printf(","); put_counts("out_runs", vhq);
        std::printf("}");
        if (!g_noFfm) {
            std::printf(",\"FFM\":{");
            put_runs("ns_runs", ffm, false); std::printf(","); put_runs("first_call_ms_runs", ffm, true); std::printf(","); put_counts("out_runs", ffm);
            std::printf("}");
        }
        std::printf("}\n");
        std::fflush(stdout);
    }
    std::fclose(pf);
    std::printf("DONE\n");
    return 0;
}
