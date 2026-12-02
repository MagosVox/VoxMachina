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

// resampler_bench STRICT YARDSTICK driver: libsoxr through its C API, the closed
// table of NAMED CONFIGURATIONS the strict gate holds the Engine to. Acceptance yardstick only: nothing here, and nothing measured with
// it, is an input to tools/resampler_filter_design.py or to the Engine.
//
// usage: soxr_probe <CONFIG> <src> <tgt> <in.f64> <out.f64>      mono; float64 in, float64 out (SOXR_FLOAT64_I both ways)
//        soxr_probe LIST                                         the closed table as the library resolves it (the harness re-reads it)
//
// THE CLOSED TABLE (there is no free phase flag, no free precision: a name outside it is refused):
//   VHQ_LIN  soxr_quality_spec(SOXR_VHQ, 0), linear phase (phase_response 50), precision 28
//   VHQ_MP   VHQ_LIN with phase_response = 0 (minimum phase); nothing else changed
//   VHQ_P33  VHQ_LIN with precision = 33, the highest custom precision libsoxr accepts ([15, 33] bits; cr.c); the band edges stay VHQ's own
//
// STREAM PROTOCOL (mirrors chain.py Chain.run_peer, python-soxr's ResampleStream): 1024-frame soxr_process chunks, the last chunk followed by
// a NULL-input flush (the end-of-stream drain), the output concatenated. Output capacity per call is soxr_delay + n * ratio + slack; a call
// that leaves input unconsumed or the output buffer full is repeated until both are exhausted (libsoxr's output does not depend on how the
// calls are sliced).
#include "soxr.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <vector>
#include <algorithm>

static const size_t CHUNK = 1024;

struct Config { const char* name; double phase_response; double precision; };
static const Config kTable[] = {
    {"VHQ_LIN", 50.0, 28.0},
    {"VHQ_MP", 0.0, 28.0},
    {"VHQ_P33", 50.0, 33.0},
};

static soxr_quality_spec_t make_quality(const char* name) {
    soxr_quality_spec_t q = soxr_quality_spec(SOXR_VHQ, 0);
    if (!std::strcmp(name, "VHQ_LIN")) return q;
    if (!std::strcmp(name, "VHQ_MP")) { q.phase_response = 0.0; return q; }
    if (!std::strcmp(name, "VHQ_P33")) { q.precision = 33.0; return q; }
    std::fprintf(stderr, "soxr_probe: configuration '%s' is not in the closed table (VHQ_LIN, VHQ_MP, VHQ_P33)\n", name);
    std::exit(2);
}

static soxr_t make_soxr(const char* name, int S, int R) {
    soxr_error_t err = nullptr;
    soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT64_I, SOXR_FLOAT64_I);
    soxr_quality_spec_t q = make_quality(name);
    soxr_t s = soxr_create((double)S, (double)R, 1, &err, &io, &q, nullptr);
    if (err || !s) { std::fprintf(stderr, "soxr_create: %s\n", err ? err : "null"); std::exit(8); }
    return s;
}

static int list_table() {
    std::printf("soxr_version %s\n", soxr_version());
    for (const Config& c : kTable) {
        soxr_quality_spec_t q = make_quality(c.name);
        soxr_t s = make_soxr(c.name, 48000, 44100);
        std::printf("%s precision=%g phase_response=%g passband_end=%.17g stopband_begin=%.17g flags=%lu engine=%s\n",
                    c.name, q.precision, q.phase_response, q.passband_end, q.stopband_begin, q.flags, soxr_engine(s));
        soxr_delete(s);
    }
    return 0;
}

int main(int argc, char** argv) {
    if (argc == 2 && !std::strcmp(argv[1], "LIST")) return list_table();
    if (argc != 6) { std::fprintf(stderr, "usage: soxr_probe <VHQ_LIN|VHQ_MP|VHQ_P33> <src> <tgt> <in.f64> <out.f64> | soxr_probe LIST\n"); return 2; }
    const char* name = argv[1];
    const int S = std::atoi(argv[2]), R = std::atoi(argv[3]);
    if (S <= 0 || R <= 0) { std::fprintf(stderr, "bad rates\n"); return 2; }
    std::vector<double> in;
    {
        FILE* f = std::fopen(argv[4], "rb");
        if (!f) { std::fprintf(stderr, "cannot open %s\n", argv[4]); return 3; }
        std::fseek(f, 0, SEEK_END);
        const long bytes = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        in.resize((size_t)bytes / sizeof(double));
        if (!in.empty() && std::fread(in.data(), sizeof(double), in.size(), f) != in.size()) { std::fprintf(stderr, "short read\n"); return 3; }
        std::fclose(f);
    }
    soxr_t s = make_soxr(name, S, R);
    const double ratio = (double)R / (double)S;
    std::vector<double> out, buf(4096);
    auto drive = [&](const double* p, size_t n, bool flush) {
        size_t pos = 0;
        for (;;) {
            const size_t req = (size_t)soxr_delay(s) + (size_t)((double)(n - pos) * ratio) + 16;
            if (buf.size() < req) buf.resize(req * 2);
            size_t idone = 0, odone = 0;
            soxr_error_t e = soxr_process(s, flush ? nullptr : p + pos, flush ? 0 : n - pos, &idone, buf.data(), buf.size(), &odone);
            if (e) { std::fprintf(stderr, "soxr_process: %s\n", e); std::exit(9); }
            out.insert(out.end(), buf.begin(), buf.begin() + (long)odone);
            pos += idone;
            if (flush ? odone == 0 : (pos >= n && odone < buf.size())) break;
        }
    };
    for (size_t pos = 0; pos < in.size(); pos += CHUNK) drive(in.data() + pos, std::min(CHUNK, in.size() - pos), false);
    drive(nullptr, 0, true);
    soxr_delete(s);
    FILE* o = std::fopen(argv[5], "wb");
    if (!o) { std::fprintf(stderr, "cannot write %s\n", argv[5]); return 4; }
    if (!out.empty()) std::fwrite(out.data(), sizeof(double), out.size(), o);
    std::fclose(o);
    std::printf("config=%s src=%d tgt=%d in=%zu out=%zu\n", name, S, R, in.size(), out.size());
    return 0;
}
