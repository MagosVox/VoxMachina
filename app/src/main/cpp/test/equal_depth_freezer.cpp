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

// The FREEZER of the original float32 readings. A ONE-SHOT host program, NOT a CMake target and NOT part of any suite.
//
// It runs the ORIGINAL float32 eq_process (the sources as they stood before the double-face edits) on the cells and writes
// test/equal_depth_prerite.generated.h: per (cell, input), the float32 unit's error against the exact double-double reference
// (equal_depth_reference.h) and an FNV-1a 64 digest of its raw output bytes. equal_depth_tests.cpp judges against that fixture
// without ever rebuilding the original code (the resampler harness's precedent, resampler_prerite_blocks.fixture.h).
//
// Re-freezing (only ever from those original sources; the fixture is evidence, not a golden to be re-run after the edits):
//   <unpack app/src/main/cpp as it stood before the double-face edits> into C:/t/ed_prerite
//   mkdir C:/t/ed_prerite_stubs && echo "#pragma once\ninline int usleep(unsigned) { return 0; }" > C:/t/ed_prerite_stubs/unistd.h
//   clang++ -std=c++20 -O2 -ffp-contract=off -fno-fast-math -mfma -mavx2 -IC:/t/ed_prerite_stubs -IC:/t/ed_prerite/app/src/main/cpp/test/jni_host
//       -IC:/t/ed_prerite/app/src/main/cpp -I<worktree>/app/src/main/cpp/test  <snapshot>/eq_processor.cpp fir_synthesis.cpp convolver.cpp
//       fft_real.cpp  <worktree>/app/src/main/cpp/test/equal_depth_freezer.cpp -o equal_depth_freezer.exe
//   equal_depth_freezer.exe > <worktree>/app/src/main/cpp/test/equal_depth_prerite.generated.h
// (the snapshot's <unistd.h> is a POSIX header the host lacks: the stub include dir supplies an empty one with a usleep shim; no source is edited.)
//
// The convolver and the graphic EQ's FIR: the same one-shot, `equal_depth_freezer.exe g2 <out.bin> "<provenance>" > equal_depth_g2_prerite.generated.h`, built from a
// snapshot of the same original sources (C:/t/ed_g2_pre) with the original convolver.cpp, fft_real.cpp, fir_synthesis.cpp and eq_processor.cpp. It freezes, per cell and input, the
// original float32 unit's OUTPUT BYTES (test/equal_depth_g2_prerite.bin) -- the original graphic taps are a different filter from the double taps, so the error is taken against
// the LIVE reference at test time -- plus the original float taps (the taps-shift bound), the unit's published pre-gain, and the float32 unit's error against the exact
// convolution of ITS OWN taps (the arithmetic-only reading). Compile flags as the equal_depth_tests target gives each file: convolver.cpp, fft_real.cpp and
// fir_synthesis.cpp at `-O2 -std=c++20` (no ISA options); eq_processor.cpp at `-O3 -ffp-contract=off -fno-fast-math -mfma -mavx2`.
//
// TA1 (what tested): n/a to a suite (not registered); it records, for each of the kCellCount cells (the guard cells are read from the SAME original sources) x 3 inputs, the original float32 eq_process output's
//   RMS / peak error in dB re the reference RMS (per channel), and the reference RMS itself as a drift alarm.
// TA2 (user-observable): n/a (a recorder); the figures it freezes are what a listener's float32 EQ did to the signal before the double face.
// TA3 (semantics): the float32 reading is taken ONCE, before any edit, and frozen.

#include "convolver.h"
#include "eq_processor.h"
#include "equal_depth_conv_reference.h"
#include "equal_depth_reference.h"
#include "fir_synthesis.h"

#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>

int g_logErrors = 0;  // the jni_host <android/log.h> stub counts error lines here

using namespace equal_depth;

namespace {

/** The original float32 unit of one convolver cell on one input. Graphic: eq_process in USB-iso-sized calls; direct: convolver_process in whole blocks. */
std::vector<float> runPreRiteCell(int cellIdx, const std::vector<float>& ir, const std::vector<float>& x, double* preGain) {
    const ConvCell& cell = convCells()[static_cast<size_t>(cellIdx)];
    std::vector<float> y = x;
    const int frames = static_cast<int>(x.size() / kChannels);
    if (cell.kind == kGraphicEq) {
        const std::vector<GraphicBandSpec>& tab = graphicTable(cellIdx);
        float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
        int type[kMaxBands];
        bool en[kMaxBands];
        for (size_t i = 0; i < tab.size(); ++i) {
            freq[i] = tab[i].freq;
            gain[i] = tab[i].gainDb;
            q[i] = 1.0f;
            type[i] = 0;
            en[i] = true;
        }
        NativeEqState* st = eq_create(kMaxBands, kChannels, cell.sampleRate);
        eq_configure(st, freq, gain, q, type, en, static_cast<int>(tab.size()), 0.0f, 0.0f, EQ_MODE_GRAPHIC);
        *preGain = static_cast<double>(st->buffers[st->front_index.load()].pre_gain_linear);
        for (int at = 0; at < frames; at += cell.callFrames) {
            const int n = std::min(cell.callFrames, frames - at);
            eq_process(st, y.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
        }
        eq_destroy(st);
    } else {
        *preGain = 1.0;
        ConvolverState* cs = convolver_create(cell.sampleRate, kChannels, cell.block, ir.data(), cell.taps, cell.irChannels);
        if (!cs) {
            std::fprintf(stderr, "convolver_create failed for %s\n", cell.name);
            std::exit(2);
        }
        for (int at = 0; at < frames; at += cell.block) convolver_process(cs, y.data() + static_cast<size_t>(at) * kChannels, cell.block);
        convolver_destroy(cs);
    }
    return y;
}

/** The original float taps of a graphic cell (the call eq_configure makes). */
std::vector<float> preRiteGraphicTaps(int cellIdx) {
    const ConvCell& cell = convCells()[static_cast<size_t>(cellIdx)];
    const std::vector<GraphicBandSpec>& tab = graphicTable(cellIdx);
    std::vector<BiquadBandRaw> raw(tab.size());
    for (size_t i = 0; i < tab.size(); ++i) raw[i] = {tab[i].freq, tab[i].gainDb, 1.0f, true};
    std::vector<float> taps(static_cast<size_t>(compute_fir_tap_count(cell.sampleRate)));
    size_t actual = 0;
    synthesize_graphic_fir(raw.data(), raw.size(), cell.sampleRate, taps.data(), &actual);
    taps.resize(actual);
    return taps;
}

void putU32(std::string& b, uint32_t v) { b.append(reinterpret_cast<const char*>(&v), 4); }

int freezeG2(const char* binPath, const char* provenance) {
    std::string bin = "EDG2PRE1";
    putU32(bin, kConvCellCount);
    putU32(bin, kInputCount);
    putU32(bin, kFrames);
    putU32(bin, kChannels);
    struct Row {
        Err own;
        uint64_t digest;
    };
    std::vector<Row> rows;
    double preGain[kConvCellCount] = {};
    for (int c = 0; c < kConvCellCount; ++c) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        const std::vector<float> ir = cell.kind == kGraphicEq ? std::vector<float>() : makeSeededDecayingNoiseIr(cell.taps, cell.irChannels);
        std::vector<double> ownTaps;
        if (cell.kind == kGraphicEq) {
            const std::vector<float> ft = preRiteGraphicTaps(c);
            ownTaps.assign(ft.begin(), ft.end());
        }
        for (int in = 0; in < kInputCount; ++in) {
            const std::vector<float> x = makeInput(in, cell.sampleRate);
            const std::vector<float> y = runPreRiteCell(c, ir, x, &preGain[c]);
            Reference ref;
            if (cell.kind == kGraphicEq) ref = convolveReferenceDD({ownTaps, ownTaps}, cell.taps, x, kEqFirBlockStandard, preGain[c]);
            else ref = directCellReference(cell, ir, x);
            rows.push_back({measure(y.data(), ref), fnv1a64(y.data(), y.size() * sizeof(float))});
            bin.append(reinterpret_cast<const char*>(y.data()), y.size() * sizeof(float));
            const Row& r = rows.back();
            std::fprintf(stderr, "%-36s %-8s own-reference rms %9.3f %9.3f  peak %9.3f %9.3f dB\n", cell.name, inputName(in), r.own.rmsDb[0], r.own.rmsDb[1], r.own.peakDb[0],
                         r.own.peakDb[1]);
        }
    }
    uint64_t tapsDigest[2];
    for (int g = 0; g < 2; ++g) {
        const std::vector<float> t = preRiteGraphicTaps(g);
        bin.append(reinterpret_cast<const char*>(t.data()), t.size() * sizeof(float));
        tapsDigest[g] = fnv1a64(t.data(), t.size() * sizeof(float));
    }
    std::ofstream(binPath, std::ios::binary).write(bin.data(), static_cast<std::streamsize>(bin.size()));

    std::printf("// GENERATED by test/equal_depth_freezer.cpp (`g2` mode) from the ORIGINAL float32 convolver / fir_synthesis / eq_processor. DO NOT EDIT.\n");
    std::printf("// Provenance: %s\n", provenance);
    std::printf("// The float32 unit's output bytes live in test/equal_depth_g2_prerite.bin (layout below); this header carries their digests, the original float taps' digests,\n");
    std::printf("// the unit's published float pre-gain, and the unit's error against the exact convolution of ITS OWN taps (the arithmetic-only reading).\n");
    std::printf("#pragma once\n#include <cstdint>\n\nnamespace equal_depth {\n\n");
    std::printf("inline constexpr bool kG2PreRiteFrozen = true;\n");
    std::printf("// File layout: 8-byte magic \"EDG2PRE1\"; u32 cells, inputs, frames, channels; then cells x inputs records of frames x channels float32 (the original output,\n");
    std::printf("// interleaved); then the original float taps of graphic cell 0 (4096) and graphic cell 1 (65536).\n");
    std::printf("inline constexpr uint64_t kG2PreRiteFileDigest = 0x%016llxULL;\n", static_cast<unsigned long long>(fnv1a64(bin.data(), bin.size())));
    std::printf("inline constexpr unsigned long long kG2PreRiteFileBytes = %zuULL;\n", bin.size());
    std::printf("struct G2PreRiteReading {\n    double refRms[2];  // RMS of the exact reference of the unit's OWN taps and gain\n");
    std::printf("    double rmsDb[2];   // float32 unit error RMS vs that reference, dB re refRms\n    double peakDb[2];  // peak error, dB re refRms\n");
    std::printf("    uint64_t digest;   // FNV-1a 64 of the output record's bytes\n};\n");
    std::printf("inline constexpr G2PreRiteReading kG2PreRite[%d][%d] = {\n", kConvCellCount, kInputCount);
    for (int c = 0; c < kConvCellCount; ++c) {
        std::printf("    {  // %s\n", convCells()[static_cast<size_t>(c)].name);
        for (int in = 0; in < kInputCount; ++in) {
            const Row& r = rows[static_cast<size_t>(c * kInputCount + in)];
            std::printf("        {{%.17g, %.17g}, {%.17g, %.17g}, {%.17g, %.17g}, 0x%016llxULL},  // %s\n", r.own.refRms[0], r.own.refRms[1], r.own.rmsDb[0], r.own.rmsDb[1],
                        r.own.peakDb[0], r.own.peakDb[1], static_cast<unsigned long long>(r.digest), inputName(in));
        }
        std::printf("    },\n");
    }
    std::printf("};\n");
    std::printf("// The original unit's published float pre-gain (graphic cells; 1 for the direct cells), widened exactly.\n");
    std::printf("inline constexpr double kG2PreRitePreGain[%d] = {", kConvCellCount);
    for (int c = 0; c < kConvCellCount; ++c) std::printf("%s%.17g", c ? ", " : "", preGain[c]);
    std::printf("};\n");
    std::printf("inline constexpr uint64_t kG2PreRiteTapsDigest[2] = {0x%016llxULL, 0x%016llxULL};\n", static_cast<unsigned long long>(tapsDigest[0]),
                static_cast<unsigned long long>(tapsDigest[1]));
    std::printf("\n}  // namespace equal_depth\n");
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc >= 3 && std::strcmp(argv[1], "g2") == 0) return freezeG2(argv[2], argc >= 4 ? argv[3] : "");
    const std::vector<Cell>& cs = cells();
    std::printf("// GENERATED by test/equal_depth_freezer.cpp from the ORIGINAL float32 eq_process (the sources before the double-face edits). DO NOT EDIT.\n");
    std::printf("// Per (cell, input): the original float32 unit's error vs the exact double-double reference, in dB re the reference RMS, per channel.\n");
    std::printf("#pragma once\n#include <cstdint>\n\nnamespace equal_depth {\n\n");
    std::printf("struct PreRiteReading {\n    double refRms[2];   // reference RMS (drift alarm: the live reference must reproduce it)\n");
    std::printf("    double rmsDb[2];    // float32 unit error RMS, dB re refRms\n    double peakDb[2];   // float32 unit error peak, dB re refRms\n");
    std::printf("    uint64_t digest;    // FNV-1a 64 of the float32 output bytes\n};\n\n");
    std::printf("inline constexpr PreRiteReading kPreRite[%d][%d] = {\n", kCellCount, kInputCount);
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cs[static_cast<size_t>(c)];
        std::printf("    {  // %s\n", cell.name);
        for (int in = 0; in < kInputCount; ++in) {
            const std::vector<float> x = makeInput(in, cell.sampleRate);
            const Reference ref = referenceRun(cell, x);

            float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
            int type[kMaxBands];
            bool en[kMaxBands];
            for (int i = 0; i < cell.bandCount; ++i) {
                freq[i] = cell.bands[i].freq;
                gain[i] = cell.bands[i].gainDb;
                q[i] = cell.bands[i].q;
                type[i] = cell.bands[i].type;
                en[i] = true;
            }
            NativeEqState* st = eq_create(kMaxBands, kChannels, cell.sampleRate);
            eq_configure(st, freq, gain, q, type, en, cell.bandCount, 0.0f, 0.0f, EQ_MODE_PARAMETRIC);
            float prime[2] = {0.0f, 0.0f};  // one silent frame consumes the one-call coefficient smoothing (t = 0 on the first call)
            eq_process(st, prime, 2);
            std::vector<float> y = x;
            eq_process(st, y.data(), static_cast<int>(y.size()));
            eq_destroy(st);

            const Err e = measure(y.data(), ref);
            const uint64_t d = fnv1a64(y.data(), y.size() * sizeof(float));
            std::printf("        {{%.17g, %.17g}, {%.17g, %.17g}, {%.17g, %.17g}, 0x%016llxULL},  // %s\n", e.refRms[0], e.refRms[1], e.rmsDb[0], e.rmsDb[1],
                        e.peakDb[0], e.peakDb[1], static_cast<unsigned long long>(d), inputName(in));
            std::fprintf(stderr, "%-34s %-8s rms %9.3f %9.3f  peak %9.3f %9.3f dB\n", cell.name, inputName(in), e.rmsDb[0], e.rmsDb[1], e.peakDb[0], e.peakDb[1]);
        }
        std::printf("    },\n");
    }
    std::printf("};\n\n}  // namespace equal_depth\n");
    return 0;
}
