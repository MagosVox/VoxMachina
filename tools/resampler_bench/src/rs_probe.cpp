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

// resampler_bench quality driver: the production resampler (the linear-phase cascade core, all four modes, compiled UNCHANGED)
// through the SAME entry point the JNI uses -- voxmachina::resampler_cascade::Resampler::create(src, tgt, channels, mode, &status,
// doubleFace) -- in the production call pattern: 1024-frame input chunks (NativeResamplingPcmSource.INPUT_CHUNK_FRAMES),
// maxOut = ceil(n * ratio) + 64 (computeMaxOutputFrames), flush loop at EOS.
// usage: rs_probe <mode 0..3> <src> <tgt> <in.f64> <out.f64> [f64] [stage K [twin]]
//   mono; the output is written as float64 on disk.
//   DEFAULT (the float32 wire, the production face): the input stream is float64 on disk and is rounded to float32 at the call, exactly as
//     the Engine's decoded source is float32; the output is float32, widened to float64 on disk (every float32 is exact in float64).
//     This is the goldens' domain (the production 5-argument create, doubleFace = false).
//   `f64` (the DOUBLE domain, all four modes): the cascade is created with doubleFace = true. The input is fed as float64,
//     NO float32 rounding, through the cascade's test-binding processDouble / flushDouble, and the DOUBLE output (before the float32 cast)
//     is written as is. This is the quality bench's face for every mode.
//   `stage K [twin]` (per-stage isolation: every stage passes its per-stage figure before the path-level floor is read): writes stage K's
//     as-built taps (twin: the linear-phase prototype of a minimum-phase stage) through the cascade's designTaps TEST BINDING; see below.
#include "resampler_cascade.h"
namespace rc = voxmachina::resampler_cascade;
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <vector>
#include <algorithm>

static const char* kind_name(rc::StageKind k) {
    switch (k) {
        case rc::StageKind::kHalfbandUp: return "halfband_up";
        case rc::StageKind::kHalfbandDown: return "halfband_down";
        case rc::StageKind::kPoly: return "poly";
        case rc::StageKind::kDftLowpass: return "dft_lowpass";
        case rc::StageKind::kDftUp2: return "dft_up2";
        case rc::StageKind::kDftUpN: return "dft_upn";
        default: return "other";
    }
}

int main(int argc, char** argv) {
    if (argc < 6) { std::fprintf(stderr, "usage: rs_probe <mode> <src> <tgt> <in.f64> <out.f64> [f64] [stage K [twin]]\n"); return 2; }
    const int mode = std::atoi(argv[1]), src = std::atoi(argv[2]), tgt = std::atoi(argv[3]);
    bool dbl = false;
    int stage = -1;
    bool twin = false;
    for (int i = 6; i < argc; ++i) {
        if (std::strcmp(argv[i], "f64") == 0) dbl = true;
        else if (std::strcmp(argv[i], "stage") == 0 && i + 1 < argc) { stage = std::atoi(argv[++i]); dbl = true; }
        else if (std::strcmp(argv[i], "twin") == 0) twin = true;
        else { std::fprintf(stderr, "unknown argument %s\n", argv[i]); return 2; }
    }
    FILE* f = std::fopen(argv[4], "rb");
    if (!f) return 3;
    std::fseek(f, 0, SEEK_END);
    const long sz = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    std::vector<double> in((size_t)sz / 8);
    if (std::fread(in.data(), 8, in.size(), f) != in.size()) { std::fclose(f); return 4; }
    std::fclose(f);

    {
        rc::Description d;
        if (rc::describe(src, tgt, mode, 1, &d, dbl) == rc::Status::kOk) {
            std::fprintf(stderr, "describe: stages=%zu", d.stages.size());
            for (const auto& s : d.stages) std::fprintf(stderr, " %s(%d/%d)", kind_name(s.kind), s.p, s.q);
            std::fprintf(stderr, "\n");
            if (stage >= (int)d.stages.size()) { std::fprintf(stderr, "stage %d out of range (%zu stages)\n", stage, d.stages.size()); return 7; }
        }
    }
    if (stage >= 0) {
        // STAGE ISOLATION: the cascade's stage-isolated TEST BINDING is designTaps (resampler_cascade.h): one stage's as-built taps in time order,
        // exactly as the engine was given them; linearTwin = the linear-phase prototype a minimum-phase stage was derived from (the per-stage
        // figure's reference). The taps are written to <out.f64>; the stage's record goes to stdout. The harness (chain.py stage_response)
        // measures the stage's own response from them -- the stage alone, before any other stage or the path-level floor is read.
        std::vector<double> taps;
        rc::Status ds = rc::designTaps(src, tgt, mode, stage, twin, &taps);
        if (ds != rc::Status::kOk) { std::fprintf(stderr, "designTaps status %d\n", (int)ds); return 11; }
        rc::Description d;
        rc::describe(src, tgt, mode, 1, &d, false);
        const auto& sg = d.stages[(size_t)stage];
        FILE* g = std::fopen(argv[5], "wb");
        if (!g) return 6;
        std::fwrite(taps.data(), 8, taps.size(), g);
        std::fclose(g);
        std::printf("stage=%d of=%zu kind=%s p=%d q=%d rateIn=%d rateOut=%d taps=%zu twin=%d\n", stage, d.stages.size(), kind_name(sg.kind), sg.p, sg.q,
                    sg.rateIn, sg.rateOut, taps.size(), twin ? 1 : 0);
        return 0;
    }

    rc::Status st = rc::Status::kOk;
    rc::Resampler* r = rc::Resampler::create(src, tgt, 1, mode, &st, dbl);
    if (!r) { std::fprintf(stderr, "resampler create failed (status %d)\n", (int)st); return 5; }

    const double ratio = (double)tgt / (double)src;
    std::vector<double> out;
    out.reserve((size_t)((double)in.size() * ratio) + 4096);
    if (dbl) {
        for (size_t pos = 0; pos < in.size(); pos += 1024) {
            const size_t n = std::min<size_t>(1024, in.size() - pos);
            const int maxOut = (int)std::ceil((double)n * ratio) + 64;
            std::vector<double> y((size_t)maxOut);
            const int k = r->processDouble(in.data() + pos, (int)n, y.data(), maxOut);
            if (k < 0) { std::fprintf(stderr, "processDouble returned %d\n", k); return 9; }
            out.insert(out.end(), y.begin(), y.begin() + k);
        }
        std::vector<double> y(4096);
        int k;
        while ((k = r->flushDouble(y.data(), (int)y.size())) > 0) out.insert(out.end(), y.begin(), y.begin() + k);
    } else {
        std::vector<float> x(1024);
        for (size_t pos = 0; pos < in.size(); pos += 1024) {
            const size_t n = std::min<size_t>(1024, in.size() - pos);
            for (size_t i = 0; i < n; ++i) x[i] = static_cast<float>(in[pos + i]);
            const int maxOut = (int)std::ceil((double)n * ratio) + 64;
            std::vector<float> y((size_t)maxOut);
            const int k = r->process(x.data(), (int)n, y.data(), maxOut);
            for (int i = 0; i < k; ++i) out.push_back((double)y[i]);
        }
        std::vector<float> y(4096);
        int k;
        while ((k = r->flush(y.data(), (int)y.size())) > 0)
            for (int i = 0; i < k; ++i) out.push_back((double)y[i]);
    }
    delete r;

    FILE* g = std::fopen(argv[5], "wb");
    if (!g) return 6;
    std::fwrite(out.data(), 8, out.size(), g);
    std::fclose(g);
    std::printf("mode=%d %d->%d domain=%s in=%zu out=%zu\n", mode, src, tgt, dbl ? "double" : "float32", in.size(), out.size());
    return 0;
}
