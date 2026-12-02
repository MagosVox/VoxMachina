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

// On-device DST decode bench.
//
// An NDK arm64 executable (target `vox_dst_bench`, option VOX_DST_BENCH; never in a
// production build). It drives the PRODUCTION file engine, DstFileEngine, on the
// bridge's call sequence: open() -> OpenFd(fd, 0) -> ReadEmissionCycle(out) until it
// returns short -> Close(). No decoding is re-implemented here. What production does
// that the bench omits:
//   - the per-handle registry lock taken around every native call (handle_registry.h Acquire);
//   - the JNI GetByteArrayElements / ReleaseByteArrayElements copy of each emission cycle;
//   - the Kotlin accumulate path, ~35 280 bytes per channel per producer call (many cycles per call);
//   - the producer thread's priority -18 (the bench runs at the shell's default priority);
//   - the ContentResolver / FUSE fd (the bench reads a plain fd, best from /data/local/tmp);
//   - production deletes and recreates the engine per open; the bench reopens the same
//     instance after Close(), harmless because OpenFd resets all walk state.
//
//   vox_dst_bench <file.dff> [--seconds S] [--crc-only]
//
// --crc-only  Decode the whole file once; print one FNV-1a-64 digest per channel over
//             the exact bytes the engine emits, the byte and frame counts, and the
//             status. A known-good build's output is the reference.
// bench mode  One engine decodes for S seconds (default 120), reopening the file at
//             its end. One timed step = one ReadEmissionCycle call (4096 bytes per
//             channel, the production read unit). Frame_Length must exceed 4096 (4704 at
//             DSD64; a file with less is refused), so a step decodes at most one DST
//             frame; the bench tracks the engine's leftover bytes to know which steps
//             decoded one, and the frame-time figures are taken over those steps only.
//             Warm-up (the first 30 s) is reported apart from the steady state. A
//             telemetry line (CPU frequencies, thermal zones, battery, current CPU) is
//             printed every 30 s, between steps. Every pass over the file is digested;
//             each later pass must equal the first, and the first is in the --crc-only
//             format, so a fast but wrong build cannot pass.
//
// Output is key=value lines on stdout. Nothing allocates or prints inside the timed call.

#include "dst_file_engine.h"

#include <fcntl.h>
#include <sched.h>
#include <unistd.h>

#include <cinttypes>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <vector>

namespace {

using voxmachina::dsd::dst::DstEngineError;
using voxmachina::dsd::dst::DstFileEngine;
using voxmachina::dsd::dst::kDstEmitBlockBytes;
using voxmachina::dsd::dst::kMaxChannels;

constexpr double kWarmupSeconds = 30.0;
constexpr double kWindowSeconds = 5.0;
constexpr double kTelemetrySeconds = 30.0;
// Frame-time histogram: 1 us buckets to 250 ms (1 MB per phase); the worst is also kept exactly.
constexpr std::size_t kHistBuckets = 250'000;
// Sliding-window ring: 2^18 steps. At DSD64 one step is 4096 B/ch = 11.6 ms of audio, so a
// full 5 s window fits up to ~600x real time (~300x at DSD128). Above that no window is
// recorded and worst_5s_rt_mult prints 0.
constexpr std::size_t kRingSize = 1u << 18;

constexpr uint64_t kFnvOffset = 0xcbf29ce484222325ull;
constexpr uint64_t kFnvPrime  = 0x100000001b3ull;

inline uint64_t Fnv1a(uint64_t h, const uint8_t* p, std::size_t n) noexcept {
    for (std::size_t i = 0; i < n; ++i) {
        h ^= p[i];
        h *= kFnvPrime;
    }
    return h;
}

inline int64_t NowNs() noexcept {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1'000'000'000 + ts.tv_nsec;
}

// One file pass's per-channel digests.
struct PassDigest {
    uint64_t ch[kMaxChannels];
    uint64_t bytes_per_channel;
    void Reset() noexcept {
        for (auto& h : ch) h = kFnvOffset;
        bytes_per_channel = 0;
    }
};

void PrintDigest(const PassDigest& d, int channels) {
    for (int c = 0; c < channels; ++c) {
        std::printf("ch%d_fnv1a64=%016" PRIx64 "\n", c, d.ch[c]);
    }
    std::printf("bytes_per_channel=%" PRIu64 "\n", d.bytes_per_channel);
}

// Opens `path` the production way. Returns kOk or the engine's code (FD closed by OpenFd).
DstEngineError OpenEngine(DstFileEngine& e, const char* path) {
    const int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return DstEngineError::kFdInvalid;
    return e.OpenFd(fd, 0);
}

// Per-phase statistics (warm-up / steady). All storage is sized before the timed loop.
struct Phase {
    std::vector<uint32_t> hist = std::vector<uint32_t>(kHistBuckets, 0);
    uint64_t frame_steps = 0;     // steps that decoded a DST frame
    uint64_t steps = 0;
    int64_t  worst_ns = 0;
    int64_t  decode_ns = 0;       // sum of timed ReadEmissionCycle calls
    int64_t  wall_ns = 0;         // phase wall span (includes reopen and telemetry)
    uint64_t bytes_per_channel = 0;
    double   worst_window_rt = 0.0;  // 0 = no full window observed
    // sliding-window ring of (timestamp, cumulative bytes per channel)
    std::vector<int64_t>  ring_t = std::vector<int64_t>(kRingSize, 0);
    std::vector<uint64_t> ring_b = std::vector<uint64_t>(kRingSize, 0);
    std::size_t head = 0, tail = 0;   // tail..head-1 live; head - tail <= kRingSize
    int64_t  start_ns = 0;

    void Record(int64_t fs, int64_t t_end, int64_t step_ns, uint64_t bytes, bool decoded) {
        ++steps;
        decode_ns += step_ns;
        bytes_per_channel += bytes;
        if (decoded) {
            ++frame_steps;
            const int64_t us = step_ns / 1000;
            ++hist[us < static_cast<int64_t>(kHistBuckets) ? static_cast<std::size_t>(us)
                                                            : kHistBuckets - 1];
            if (step_ns > worst_ns) worst_ns = step_ns;
        }
        // Sliding window over wall time.
        if (head - tail == kRingSize) ++tail;
        ring_t[head % kRingSize] = t_end;
        ring_b[head % kRingSize] = bytes_per_channel;
        ++head;
        const int64_t win = static_cast<int64_t>(kWindowSeconds * 1e9);
        while (head - tail > 1 && t_end - ring_t[(tail + 1) % kRingSize] >= win) ++tail;
        const int64_t span = t_end - ring_t[tail % kRingSize];
        if (span >= win) {
            const double audio_s = static_cast<double>(bytes_per_channel - ring_b[tail % kRingSize])
                                   * 8.0 / static_cast<double>(fs);
            const double rt = audio_s / (static_cast<double>(span) * 1e-9);
            if (worst_window_rt == 0.0 || rt < worst_window_rt) worst_window_rt = rt;
        }
    }
};

double Percentile(const Phase& p, double q) {
    if (p.frame_steps == 0) return 0.0;
    const uint64_t target = static_cast<uint64_t>(q * static_cast<double>(p.frame_steps - 1)) + 1;
    uint64_t acc = 0;
    for (std::size_t i = 0; i < kHistBuckets; ++i) {
        acc += p.hist[i];
        if (acc >= target) return static_cast<double>(i) / 1000.0;  // bucket floor, ms
    }
    return static_cast<double>(kHistBuckets) / 1000.0;
}

void PrintPhase(int64_t fs, const char* name, const Phase& p) {
    const double audio_s = static_cast<double>(p.bytes_per_channel) * 8.0 / static_cast<double>(fs);
    const double rt_decode = p.decode_ns > 0 ? audio_s / (static_cast<double>(p.decode_ns) * 1e-9) : 0.0;
    const double rt_wall = p.wall_ns > 0 ? audio_s / (static_cast<double>(p.wall_ns) * 1e-9) : 0.0;
    std::printf("phase=%s wall_s=%.3f audio_s=%.3f steps=%" PRIu64 " frames=%" PRIu64 "\n",
                name, static_cast<double>(p.wall_ns) * 1e-9, audio_s, p.steps, p.frame_steps);
    std::printf("phase=%s rt_mult_decode=%.3f rt_mult_wall=%.3f worst_5s_rt_mult=%.3f\n",
                name, rt_decode, rt_wall, p.worst_window_rt);
    std::printf("phase=%s frame_ms_p50=%.3f frame_ms_p99=%.3f frame_ms_p999=%.3f frame_ms_worst=%.3f\n",
                name, Percentile(p, 0.50), Percentile(p, 0.99), Percentile(p, 0.999),
                static_cast<double>(p.worst_ns) * 1e-6);
}

// Reads one integer from a sysfs file; false if unreadable.
bool ReadLong(const char* path, long& v) {
    FILE* f = std::fopen(path, "r");
    if (!f) return false;
    const bool ok = std::fscanf(f, "%ld", &v) == 1;
    std::fclose(f);
    return ok;
}

void PrintTelemetry(double t_s, double audio_s) {
    char path[128];
    long v = 0;
    std::printf("telemetry t_s=%.1f audio_s=%.1f cpu=%d", t_s, audio_s, sched_getcpu());
    for (int c = 0; c < 16; ++c) {
        std::snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", c);
        if (ReadLong(path, v)) std::printf(" cpu%d_khz=%ld", c, v);
    }
    for (int z = 0; z < 128; ++z) {
        std::snprintf(path, sizeof path, "/sys/class/thermal/thermal_zone%d/temp", z);
        if (ReadLong(path, v)) std::printf(" tz%d=%ld", z, v);
    }
    if (ReadLong("/sys/class/power_supply/battery/temp", v)) std::printf(" batt_temp=%ld", v);
    if (FILE* f = std::fopen("/sys/class/power_supply/battery/status", "r")) {
        char s[32] = {0};
        if (std::fscanf(f, "%31s", s) == 1) std::printf(" batt_status=%s", s);
        std::fclose(f);
    }
    std::printf("\n");
    std::fflush(stdout);
}

// Opens the file, prints its metadata, refuses a Frame_Length the step accounting cannot
// carry. Returns 0 on success, else the process exit code.
int OpenChecked(DstFileEngine& engine, const char* path) {
    const DstEngineError r = OpenEngine(engine, path);
    if (r != DstEngineError::kOk) {
        std::printf("status=%d last_error=%s\n", -static_cast<int>(r), engine.LastError());
        return 2;
    }
    std::printf("channels=%d dsd_bit_rate_hz=%" PRId64 " frame_length=%u num_frames=%" PRIu64 "\n",
                engine.Channels(), engine.DsdBitRateHz(), engine.FrameLength(), engine.NumFrames());
    if (engine.FrameLength() <= static_cast<uint32_t>(kDstEmitBlockBytes) || engine.DsdBitRateHz() <= 0) {
        std::printf("status=refused last_error=frame_length must exceed %d bytes and the bit rate be "
                    "positive (DST frames are 1/75 s, 4704 bytes at DSD64)\n", kDstEmitBlockBytes);
        engine.Close();
        return 3;
    }
    return 0;
}

int CrcOnly(const char* path) {
    DstFileEngine engine;
    if (const int rc = OpenChecked(engine, path); rc != 0) return rc;
    const int channels = engine.Channels();
    std::vector<uint8_t> out(static_cast<std::size_t>(kDstEmitBlockBytes) * channels, 0);
    PassDigest d{};
    d.Reset();
    int32_t n = 0;
    while ((n = engine.ReadEmissionCycle(out.data())) > 0) {
        for (int c = 0; c < channels; ++c) {
            d.ch[c] = Fnv1a(d.ch[c], out.data() + static_cast<std::size_t>(c) * kDstEmitBlockBytes,
                            static_cast<std::size_t>(n));
        }
        d.bytes_per_channel += static_cast<uint64_t>(n);
        if (n < kDstEmitBlockBytes) break;
    }
    PrintDigest(d, channels);
    std::printf("frames_decoded=%" PRIu64 " expected_bytes_per_channel=%" PRIu64 "\n",
                d.bytes_per_channel / engine.FrameLength(), engine.NumFrames() * engine.FrameLength());
    std::printf("status=%d last_error=%s\n", n < 0 ? n : 0, n < 0 ? engine.LastError() : "");
    engine.Close();
    return n < 0 ? 1 : 0;
}

int Bench(const char* path, double seconds) {
    DstFileEngine engine;
    if (const int rc = OpenChecked(engine, path); rc != 0) return rc;
    const int channels = engine.Channels();
    const int64_t fs = engine.DsdBitRateHz();
    const uint64_t frame_length = engine.FrameLength();
    std::printf("mode=bench seconds=%.1f warmup_s=%.0f window_s=%.0f telemetry_s=%.0f\n", seconds,
                kWarmupSeconds, kWindowSeconds, kTelemetrySeconds);

    std::vector<uint8_t> out(static_cast<std::size_t>(kDstEmitBlockBytes) * channels, 0);
    Phase warm, steady;
    PassDigest first{}, current{};
    current.Reset();
    uint64_t passes_complete = 0, digest_mismatch = 0, total_bytes = 0;
    int64_t reopen_ns = 0;
    int status = 0;
    uint64_t leftover = 0;  // engine's undelivered bytes per channel (mirrors its ring)

    const int64_t t0 = NowNs();
    const int64_t warm_end = t0 + static_cast<int64_t>(kWarmupSeconds * 1e9);
    const int64_t stop = t0 + static_cast<int64_t>(seconds * 1e9);
    const int64_t tel_step = static_cast<int64_t>(kTelemetrySeconds * 1e9);
    int64_t next_tel = t0 + tel_step;
    PrintTelemetry(0.0, 0.0);
    warm.start_ns = NowNs();
    Phase* ph = &warm;
    int64_t t = warm.start_ns;

    while (t < stop) {
        if (ph == &warm && t >= warm_end) {
            warm.wall_ns = t - warm.start_ns;
            ph = &steady;
            steady.start_ns = t;
        }
        if (t >= next_tel) {
            PrintTelemetry(static_cast<double>(t - t0) * 1e-9,
                           static_cast<double>(total_bytes) * 8.0 / static_cast<double>(fs));
            next_tel += tel_step;
        }
        const int64_t a = NowNs();
        const int32_t n = engine.ReadEmissionCycle(out.data());
        const int64_t b = NowNs();
        t = b;
        if (n < 0) {
            status = n;
            std::printf("status=%d last_error=%s\n", n, engine.LastError());
            break;
        }
        const uint64_t got = static_cast<uint64_t>(n);
        const bool decoded = got > leftover;  // at most one frame: frame_length > 4096
        leftover = decoded ? leftover + frame_length - got : leftover - got;
        ph->Record(fs, b, b - a, got, decoded);
        for (int c = 0; c < channels; ++c) {
            current.ch[c] = Fnv1a(current.ch[c], out.data() + static_cast<std::size_t>(c) * kDstEmitBlockBytes, got);
        }
        current.bytes_per_channel += got;
        total_bytes += got;

        if (got < static_cast<uint64_t>(kDstEmitBlockBytes)) {  // end of file
            if (passes_complete == 0) {
                first = current;
            } else if (std::memcmp(first.ch, current.ch, sizeof first.ch) != 0 ||
                       first.bytes_per_channel != current.bytes_per_channel) {
                ++digest_mismatch;
            }
            ++passes_complete;
            current.Reset();
            leftover = 0;
            const int64_t ra = NowNs();
            engine.Close();
            const DstEngineError r = OpenEngine(engine, path);
            reopen_ns += NowNs() - ra;
            if (r != DstEngineError::kOk) {
                status = -static_cast<int>(r);
                std::printf("status=%d last_error=%s\n", status, engine.LastError());
                break;
            }
            t = NowNs();
        }
    }
    ph->wall_ns = t - ph->start_ns;
    engine.Close();
    PrintTelemetry(static_cast<double>(NowNs() - t0) * 1e-9,
                   static_cast<double>(total_bytes) * 8.0 / static_cast<double>(fs));

    PrintPhase(fs, "warmup", warm);
    if (steady.steps > 0) PrintPhase(fs, "steady", steady);
    std::printf("reopen_ms_total=%.3f status=%d\n", static_cast<double>(reopen_ns) * 1e-6, status);
    // Final lines: the digest of the first complete pass (compare with --crc-only).
    if (passes_complete > 0) {
        PrintDigest(first, channels);
    } else {
        std::printf("partial_noncomparable=1\n");
        PrintDigest(current, channels);
    }
    std::printf("passes_complete=%" PRIu64 " digest_mismatch=%" PRIu64 "\n", passes_complete, digest_mismatch);
    return (status != 0 || digest_mismatch != 0) ? 1 : 0;
}

}  // namespace

int main(int argc, char** argv) {
    const char* path = nullptr;
    double seconds = 120.0;
    bool crc_only = false;
    bool bad = false;
    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--crc-only") == 0) {
            crc_only = true;
        } else if (std::strcmp(argv[i], "--seconds") == 0 && i + 1 < argc) {
            seconds = std::atof(argv[++i]);
        } else if (!path && argv[i][0] != '-') {
            path = argv[i];
        } else {
            bad = true;
        }
    }
    if (bad || !path || !(seconds > 0.0)) {
        std::fprintf(stderr, "usage: vox_dst_bench <file.dff> [--seconds S>0, default 120] [--crc-only]\n");
        return 64;
    }
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
    std::printf("file=%s\n", path);
    return crc_only ? CrcOnly(path) : Bench(path, seconds);
}
