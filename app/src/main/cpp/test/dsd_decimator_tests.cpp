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

// dsd_decimator_tests.cpp -- the DSD decimator's measurement and contract tests.
//
// WHAT THIS FILE IS. The measurement of the decimator's filter figures and the tests of its contract, built on the pattern of test/resampler_tests.cpp:
//
//   * FIDELITY (the fidelity floor) -- one row per (rate in D) x (held cell), judged against the quality peer (VHQ alone)
//     figures that the HARNESS EMITS into test/dsd_decimator_floors.generated.h. The bands live below as constants
//     (kBand*). A band is never loosened to turn a row green. A row the decimator misses carries gtest's DISABLED_ prefix (none does) and
//     names what must change to enable it; the cure deletes the prefix as its acceptance step. A row the
//     decimator meets is ENABLED (a regression floor, not a hope).
//   * COST (efficiency) -- one row per rate (DsdDecimatorI11Cost). Each row runs the COMMITTED HARNESS LIVE (`bench.py dsd-cost-live <RATE>`, the
//     same drivers, chunking and pinned core that emitted the header's cost figures), parses the ratio ENG_VHQ it prints and asserts it <= 1.0,
//     strict, no band. No timing is taken in this binary. The cost peer is libsoxr VHQ ALONE;
//     FFmpeg's ratio is printed in the failure message as information, never a floor. A row the as-built unit meets is ENABLED (D256..D2048); a
//     row it misses is DISABLED_ red-by-design, as every other family of this file (the ROWS line of its TA3 states which).
//   * CONTROLS (DsdDecimatorControls, ENABLED) prove the measurement and the comparators can FAIL and can PASS: the parity-band comparator (Meets / BandFor, the signal cells'
//     backstop) flips when its floor is moved; the verdict rules (RuleHolds, PairedHolds, PairedStats) pass and fail on hand figures; a synthetic perfect response passes every
//     filter cell; a boxcar decimator fails STOP and ALI by a wide margin; the bit-flip extraction reproduces the unit sample for sample; a non-linear-phase response trips the PH
//     reader; the cost line parses; N-channel planar decimation equals N mono runs bit for bit; whole-frame chunking equals one call; and
//     NegativeControl_PairedGateFailsOnAPlantedNoiseDefect runs the whole paired pipeline (stimulus, decimator, dsd_paired.py) on an ENG stream with planted white noise and asserts the
//     gate FAILS, while the clean stream passes; NegativeControl_PairedGateAndBackstopFailOnAPlantedUltrasonicTone does the same with a planted 100.5 kHz tone for FLOOR_U, LINE_U and the
//     parity-band backstop. The native reading of the as-built unit equals the harness's recorded filter figure (DsdDecimatorCrossCheck).
//   * TRAILING PARTIAL FRAME (a trailing partial frame must never be dropped) -- DsdDecimatorD10: the remainder carry
//     keeps the tail bytes for the next call and the rows are ENABLED. The contract tests (DsdDecimatorG1Contract) pin count, alignment, flush, reset, one loop, no allocation.
//   * THE FENCE: no modulator table or golden moves (dsd_filter_design.py --check-tables on dsd_modulator_tables.h; the kGolden rows
//     byte-pinned), no resampler header / baseline / source moves (bench.py --check-tables; content-hash pins), the decimator floors header is
//     the harness's emission (its own dsd-check-tables), and no peer design appears in the decimator source. Each python-dependent fence test
//     first checks its preconditions and fails with a message that NAMES the cause (it never skips).
//
// MEASUREMENT PROTOCOL (mono).
//   FILTER cells: the equivalent input-rate impulse response h of the unit by SINGLE-BIT FLIPS over a 0x55 background (the decimator is
//   linear in the +-1 bit sequence: flipping bit j changes output frame k by 2 h[m], m = (k+1)R - 1 - j the lag from the frame's newest
//   bit; flips at the R phases of one output period reconstruct every lag). Its zero-padded FFT gives, re DC and at the unit's input rate
//   fs = R fout: PB (max |dB| over 0-20 kHz), F3 (the -3 dB point), DC (20 log |sum h|), PH (max deviation of the 0-20 kHz phase from the
//   least-squares line, degrees), ALI (max |H| over the bands k fout +- 20 kHz folding onto 0-20 kHz), STOP (max |H| above fout/2).
//   SIGNAL cells (THDN, NOISE, LINES, NOISE_U, LINES_U): a 1 kHz tone at A = 0.5 through the PRODUCTION DSD modulator (declared: the Engine's own modulator, shaped noise, not a
//   neutral vector), decimated by the unit in production-size refills (kRefillBytesPerChannel = 4096 BYTES per channel), flushed, and the declared leading delay discarded (the stream
//   as delivered), written to a file. tools/resampler_bench/dsd_paired.py then reads ENG, VHQ and IDEAL on EIGHT DISJOINT segments of that one stimulus (segments 1..8 of 9; segment 0 is
//   the lead-in that gives VHQ its left context) -- the SAME segment, ONE reader, the harness's own cell definitions: a Kaiser(beta = 30) window over 2^17 output samples, power per bin
//   p_k = 2|X_k|^2 / (N sum w^2), a tone excluded +-16 bins, dBc re the tone: THDN (20 Hz-20 kHz minus the tone), NOISE (20 Hz-20 kHz minus the tone and its harmonics h = 1 ..
//   floor(f2/f0)+1, each +-16 bins), LINES (the strongest 3-bin sum of that same masked spectrum), NOISE_U and LINES_U (the same two over 20 kHz-0.45 fout). The harness's names:
//   FLOOR = NOISE, LINE = LINES, FLOOR_U = NOISE_U, LINE_U = LINES_U. THE PAIRED-EXCESS RULE:
//   per segment e_k = |ENG_k - IDEAL_k| - |VHQ_k - IDEAL_k|, mean_e = the mean of e_k, floor = max(e_k) - min(e_k); a row passes when mean_e <= 0 (CLOSER) or mean_e <= floor
//   (indistinguishable). THE PARITY-BAND BACKSTOP: each signal cell must ALSO meet the parity band against VHQ (Meets / BandFor, on the means of the same eight
//   segments), an absolute ceiling stacked on the paired gate and never a substitute for it. There is no native signal reader in this file.
//   FFT RESOLUTION (declared): the filter cells are read from a zero-padded FFT of size >= max(8 taps, fs/50), i.e. a bin of ~43-45 Hz (the longer equiripple final stage makes a coarse fs/200 grid, ~170-200 Hz, read STOP 0.229 dB low; a finer grid is the instrument's cure, not a looser tolerance) at the
//   large input rates (the harness's python reads a bin <= 2 Hz). The enabled cross-check (DsdDecimatorCrossCheck) pins the difference: F3 within 5 Hz,
//   ALI / STOP within a dB-fraction stated per probe and RIP within 0.001 dB of the header's recorded ENG figures (the probes are F3, ALI, STOP and RIP; there is no native signal reader). These tolerances compare TWO READERS of the same unit; they are not the fidelity verdict and never let ENG sit below VHQ: the fidelity rows compare ENG with VHQ directly.
//   DSD2048 (declared): the DSD modulator has no DSD2048 loop; the vector is the DSD1024 modulator stream with every bit repeated, so the
//   DSD2048 signal cells are the 128:1 filter's response to the DSD1024 modulator's noise (ZOH-imaged), not an independent DSD2048 modulation, and
//   the peer's DSD2048 signal figures equal its DSD1024 ones by construction. The D2048 signal rows exist and are ENABLED; they read the 128:1 cascade's response to that proxy stimulus (a valid reading of the cascade, a proxy only for the modulator).
//   DOMAIN: quality is measured in the DOUBLE domain. The core has a double face (processDouble); EVERY ENG output path of this
//   file (extraction, signal refills, controls, the trailing-frame and contract tests) goes through the ONE function UnitProcess, which calls it, so quality
//   is judged on the decimator's double output before the float32 cast. The float face is the cast of the same loop and is pinned bit for bit by
//   DsdDecimatorG1Contract.FloatFaceIsTheCastOfTheDoubleFace.
//   Cost is not measured in this binary (the harness measures it live; see the COST rows).
//
// Every TEST carries TA1 / TA2 / TA3 per Doctrine/test_attestation_charter.md. The fidelity and cost rows are generated by macros from one body per
// cell family; the TA block of the family is written once above its rows and applies to EVERY row of the family, each row's status being
// the line "ROWS" of the block.
//
// No peer coefficient, design or stage plan appears in this file as an expected value. Every floor is a peer FIGURE read from the
// generated header (the harness's measurement); the synthetic response of the positive control is a Kaiser-windowed sinc designed here.

#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <array>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <random>
#include <new>
#include <regex>
#include <sstream>
#include <string>
#include <vector>

#ifndef _WIN32
#include <sys/wait.h>
#endif

#include "dsd_decimator.h"
#include "dsd_decimator_plans.generated.h"
#include "dsd_modulator.h"

#include "dsd_decimator_floors.generated.h"

// ----------------------------------------------------------------------------------------------------------------
// The python hook (fence). Compile definitions come from the CMake DSD_DECIMATOR_TESTS block; absent, the repository root is derived
// from this file's own path (app/src/main/cpp/test/<this file> -> six path components up), so the fence never silently skips on a host build.
// ----------------------------------------------------------------------------------------------------------------
#ifndef DSD_DECIMATOR_TESTS_PYTHON
#define DSD_DECIMATOR_TESTS_PYTHON "python"
#endif

namespace {

using voxmachina::DsdModulator;
using voxmachina::DsdModulatorStatus;
using voxmachina::MultiStageDsdDecimator;

constexpr double kPi = 3.14159265358979323846;
constexpr double kNaN = std::numeric_limits<double>::quiet_NaN();
/** The room and carry refusals answer -2 (a room below framesFor(dsdBytes) = floor((carry + perCh) / bpf): nothing consumed, state untouched); every
 *  other refusal answers -1. */
constexpr int kRoomRefused = voxmachina::MultiStageDsdDecimator::kRefusedRoom;   // == -2
/** The production refill: DsdToPcmSource reads 4096 BYTES per channel per refill (`readChunkBytesPerChannel`, audio/dsd/DsdToPcmSource.kt:139;
 *  the heretical lane is identical) -- 512 frames at DSD1024, 256 at DSD2048, not 4096 frames. The harness holds the same value as its shared
 *  production-refill constant (tools/resampler_bench; the cost leg and the signal chunking read it). */
constexpr size_t kRefillBytesPerChannel = 4096;

std::string RepoRoot() {
#ifdef DSD_DECIMATOR_TESTS_REPO_ROOT
    const std::string fromBuild = DSD_DECIMATOR_TESTS_REPO_ROOT;
    if (!fromBuild.empty()) return fromBuild;
#endif
    std::string f = __FILE__;
    for (char& c : f) if (c == '\\') c = '/';
    for (int i = 0; i < 6; ++i) {
        const size_t s = f.find_last_of('/');
        if (s == std::string::npos) return ".";
        f = f.substr(0, s);
    }
    return f;
}

std::string CppDir() { return RepoRoot() + "/app/src/main/cpp"; }

bool FileExists(const std::string& path) { return std::ifstream(path, std::ios::binary).good(); }

std::string ReadAll(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    std::ostringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

/** Runs `cmd` through the shell; returns the exit code (or -1 when it could not be run). */
int RunShell(const std::string& cmd) {
#ifdef _WIN32
    return std::system(("\"" + cmd + "\"").c_str());   // cmd.exe strips one outer pair of quotes
#else
    const int rc = std::system(cmd.c_str());
    if (rc == -1) return -1;
    return WIFEXITED(rc) ? WEXITSTATUS(rc) : -1;
#endif
}

std::string Py() { return std::string("\"") + DSD_DECIMATOR_TESTS_PYTHON + "\" -I "; }

/** Runs `cmd` and captures its stdout; returns the exit code (-1 when it could not be run). */
int RunCapture(const std::string& cmd, std::string* out) {
#ifdef _WIN32
    FILE* p = _popen(("\"" + cmd + "\"").c_str(), "r");
#else
    FILE* p = popen(cmd.c_str(), "r");
#endif
    if (!p) return -1;
    char buf[512];
    while (std::fgets(buf, sizeof buf, p)) out->append(buf);
#ifdef _WIN32
    return _pclose(p);
#else
    const int rc = pclose(p);
    return WIFEXITED(rc) ? WEXITSTATUS(rc) : -1;
#endif
}

/** The number after `KEY=` in a harness line ("ENG_NS=55.4 VHQ_NS=47.5 ... ENG_VHQ=1.16"), NaN when the key is absent or not a number. */
double ParseKey(const std::string& text, const std::string& key) {
    const std::string k = key + "=";
    size_t at = 0;
    while ((at = text.find(k, at)) != std::string::npos) {
        if (at == 0 || text[at - 1] == ' ' || text[at - 1] == '\n') {
            char* end = nullptr;
            const double v = std::strtod(text.c_str() + at + k.size(), &end);
            return end == text.c_str() + at + k.size() ? kNaN : v;
        }
        at += k.size();
    }
    return kNaN;
}

/** A gtest failure that NAMES the missing python module, or success. Fence and cost tests stay RED on a missing precondition and never skip. */
::testing::AssertionResult PythonImports(const char* const* modules, size_t n) {
    for (size_t i = 0; i < n; ++i) {
        if (RunShell(Py() + "-c \"import " + modules[i] + "\"") != 0) {
            return ::testing::AssertionFailure() << "PRECONDITION: the interpreter \"" << DSD_DECIMATOR_TESTS_PYTHON << "\" cannot import '" << modules[i]
                                                 << "' (install tools/resampler_bench/requirements.txt, or pass -DDSD_DECIMATOR_TESTS_PYTHON=<interpreter>)";
        }
    }
    return ::testing::AssertionSuccess();
}

/** FNV-1a 64 over the bytes with every CR dropped (a CRLF checkout hashes as its LF blob). */
uint64_t Fnv1a64NoCr(const std::string& bytes) {
    uint64_t h = 0xcbf29ce484222325ULL;
    for (unsigned char c : bytes) {
        if (c == '\r') continue;
        h ^= c;
        h *= 0x100000001b3ULL;
    }
    return h;
}

// ----------------------------------------------------------------------------------------------------------------
// The rate set D at the production intermediate rates (selectDsdIntermediateRateHz).
// ----------------------------------------------------------------------------------------------------------------
struct RateCase {
    const char* name;
    double dsdHz;
    int outHz;
    int ratio;
};
constexpr int kRateCount = 6;
constexpr RateCase kRates[kRateCount] = {
    {"DSD64", 2822400.0, 352800, 8},   {"DSD128", 5644800.0, 705600, 8},   {"DSD256", 11289600.0, 705600, 16},
    {"DSD512", 22579200.0, 705600, 32}, {"DSD1024", 45158400.0, 705600, 64}, {"DSD2048", 90316800.0, 705600, 128},
};
enum RateIdx { kD64 = 0, kD128, kD256, kD512, kD1024, kD2048 };

// ----------------------------------------------------------------------------------------------------------------
// The held cells, their kinds and the bands. IMG does not exist for a pure decimator: declared N/A, not waived.
// ----------------------------------------------------------------------------------------------------------------
enum Cell { kPb = 0, kF3, kDc, kPh, kAli, kStop, kThdn, kNoise, kLines, kNoiseU, kLinesU, kCellCount };
enum class Kind { kCloseness, kLowerBetter, kHigherBetter };

struct CellSpec {
    const char* name;
    Kind kind;
    double band;     // dB (deg for PH; F3's band is a fraction of fout/2, see BandFor)
    const char* unit;
};
constexpr CellSpec kCellSpec[kCellCount] = {
    {"PB (passband deviation 0-20 kHz)", Kind::kCloseness, 0.01, "dB"},
    {"F3 (-3 dB point)", Kind::kHigherBetter, 0.0, "Hz"},
    {"DC", Kind::kCloseness, 0.001, "dB"},
    {"PH (phase deviation 0-20 kHz)", Kind::kLowerBetter, 1.0, "deg"},
    {"ALI (alias onto 0-20 kHz)", Kind::kLowerBetter, 3.0, "dB"},
    {"STOP (spill above fout/2)", Kind::kLowerBetter, 3.0, "dB"},
    {"THDN (THD+N 20 Hz-20 kHz)", Kind::kLowerBetter, 0.5, "dBc"},
    {"NOISE (noise floor 20 Hz-20 kHz)", Kind::kLowerBetter, 0.5, "dBc"},
    {"LINES (strongest spur 20 Hz-20 kHz)", Kind::kLowerBetter, 1.0, "dBc"},
    {"NOISE_U (noise floor 20 kHz-0.45 fout)", Kind::kLowerBetter, 0.5, "dBc"},
    {"LINES_U (strongest spur 20 kHz-0.45 fout)", Kind::kLowerBetter, 1.0, "dBc"},
};

/** The harness's cell names, in the header's order; LayoutMatchesThisFile compares them with the header's kCellName so a swap fails. */
constexpr const char* kCellKey[kCellCount] = {"RIP", "F3", "DC", "PH", "ALI", "STOP", "THDN", "FLOOR", "LINE", "FLOOR_U", "LINE_U"};

/** The band for a cell at a rate: F3 is the resampler's scaled band, +-250/22050 x fout/2 (+-2.0 kHz at 352.8 kHz, +-4.0 kHz at 705.6 kHz). */
double BandFor(Cell c, int rate) {
    if (c == kF3) return 250.0 / 22050.0 * (kRates[rate].outHz / 2.0);
    return kCellSpec[c].band;
}

/** The peer's verdict form (the resampler's metrics.py verdict()): true when the unit's figure `e` is not INFERIOR to the peer's `v` by more than the band. */
bool Meets(Kind kind, double e, double v, double band) {
    if (std::isnan(e) || std::isnan(v)) return false;
    switch (kind) {
        case Kind::kCloseness: return std::fabs(e) <= std::fabs(v) + band;
        case Kind::kLowerBetter: return e <= v + band;
        case Kind::kHigherBetter: return e >= v - band;
    }
    return false;
}

/** How far INFERIOR (positive) or superior (negative) `e` stands from the floor, in the cell's unit. */
double Shortfall(Kind kind, double e, double v, double band) {
    switch (kind) {
        case Kind::kCloseness: return std::fabs(e) - (std::fabs(v) + band);
        case Kind::kLowerBetter: return e - (v + band);
        case Kind::kHigherBetter: return (v - band) - e;
    }
    return kNaN;
}

// ----------------------------------------------------------------------------------------------------------------
// FFT (radix-2, in place).
// ----------------------------------------------------------------------------------------------------------------
using Cx = std::complex<double>;

void Fft(std::vector<Cx>& a) {
    const size_t n = a.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    std::vector<Cx> tw(n / 2 > 0 ? n / 2 : 1);   // one table, strided per stage (a 2^24-point transform must not allocate a table per stage)
    for (size_t k = 0; k < n / 2; ++k) {
        const double ang = -2.0 * kPi * static_cast<double>(k) / static_cast<double>(n);
        tw[k] = Cx(std::cos(ang), std::sin(ang));
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        const size_t stride = n / len;
        for (size_t i = 0; i < n; i += len) {
            for (size_t k = 0; k < len / 2; ++k) {
                const Cx u = a[i + k];
                const Cx v = a[i + k + len / 2] * tw[k * stride];
                a[i + k] = u + v;
                a[i + k + len / 2] = u - v;
            }
        }
    }
}

size_t NextPow2(size_t n) {
    size_t p = 1;
    while (p < n) p <<= 1;
    return p;
}

double Db20(double mag) { return 20.0 * std::log10(std::max(mag, 1e-30)); }

// ----------------------------------------------------------------------------------------------------------------
// The unit under test, through ONE face: the double face (processDouble). Quality is judged on the decimator's double output before the float32 cast.
// ----------------------------------------------------------------------------------------------------------------

/** THE ONE FACE (the double face, processDouble). One-call decimation of `bytes` (planar [ch0 bytes][ch1 bytes]..., N = d.numChannels()) through `d`; `out` receives the frames
 *  interleaved (n * N values); returns the frames produced. Every ENG output path of this file calls this function, so the switch to the double face
 *  is a change to this function alone. */
int UnitProcess(MultiStageDsdDecimator& d, const uint8_t* in, size_t bytes, std::vector<double>* out) {
    const size_t N = static_cast<size_t>(d.numChannels());
    const int bpf = d.dsdBytesPerOutputFrame();
    const int cap = static_cast<int>(bytes / N / static_cast<size_t>(bpf)) + 8;
    out->assign(static_cast<size_t>(cap) * N, 0.0);
    const int n = d.processDouble(in, bytes, out->data(), cap);
    if (n < 0) {
        out->clear();
        return n;
    }
    out->resize(static_cast<size_t>(n) * N);
    return n;
}

struct LagResponse {
    std::vector<double> h;        // h[m], m = lag from the frame's newest bit
    int taps = 0;
    int droppedNonzero = 0;       // flip responses that fell outside h (must be 0)
    int frames = 0;
};

/** The equivalent input-rate impulse response of MultiStageDsdDecimator(R, 1, 0) by R single-bit flips over a 0x55 background. */
LagResponse ExtractLagResponse(int R) {
    LagResponse r;
    MultiStageDsdDecimator d(R, 1, 0);
    r.taps = d.filterTaps();
    const int bpf = R / 8;
    const size_t L = ((static_cast<size_t>(std::max(32768, r.taps)) + 4095) / 4096) * 4096;
    std::vector<uint8_t> base(L, 0x55);
    std::vector<double> y0, y1;
    d.reset();
    r.frames = UnitProcess(d, base.data(), L, &y0);
    const size_t len = static_cast<size_t>(r.taps) + static_cast<size_t>(R);
    r.h.assign(len, 0.0);
    const long jc = static_cast<long>(L / 2) * 8;
    for (int p = 0; p < R; ++p) {
        const long j = jc + p;
        std::vector<uint8_t> b = base;
        const size_t byte = static_cast<size_t>(j / 8);
        const int bit = 7 - static_cast<int>(j % 8);
        const bool was = ((b[byte] >> bit) & 1) != 0;
        b[byte] = static_cast<uint8_t>(b[byte] ^ (1 << bit));
        d.reset();
        UnitProcess(d, b.data(), L, &y1);
        const double s = was ? -2.0 : 2.0;
        for (size_t k = 0; k < y1.size() && k < y0.size(); ++k) {
            const double diff = y1[k] - y0[k];
            if (diff == 0.0) continue;
            const long m = static_cast<long>(k + 1) * R - 1 - j;
            if (m >= 0 && m < static_cast<long>(len)) r.h[static_cast<size_t>(m)] = diff / s;
            else ++r.droppedNonzero;
        }
    }
    (void)bpf;
    return r;
}

struct FilterCells {
    double pbDevDb = kNaN, f3Hz = kNaN, dcDb = kNaN, phaseDevDeg = kNaN, aliDb = kNaN, stopDb = kNaN, ultDevDb = kNaN, tailHiDb = kNaN, tailLoDb = kNaN;
};

/** |H(f)| / |H(0)| of h at frequency f by a direct DFT (used to evaluate a band edge exactly). */
double MagAt(const std::vector<double>& h, double fs, double f) {
    double re = 0.0, im = 0.0, dc = 0.0;
    const double w = 2.0 * kPi * f / fs;
    for (size_t n = 0; n < h.size(); ++n) {
        re += h[n] * std::cos(w * static_cast<double>(n));
        im -= h[n] * std::sin(w * static_cast<double>(n));
        dc += h[n];
    }
    return std::sqrt(re * re + im * im) / std::fabs(dc);
}

/** The six filter cells of an input-rate impulse response h (any lag origin) for decimation ratio R to fout. */
FilterCells AnalyseH(const std::vector<double>& h, int R, double foutHz) {
    FilterCells c;
    const double fs = static_cast<double>(R) * foutHz;
    const size_t nf = NextPow2(std::max<size_t>(8 * h.size(), static_cast<size_t>(fs / 50.0)));
    std::vector<Cx> X(nf, Cx(0.0, 0.0));
    for (size_t i = 0; i < h.size(); ++i) X[i] = Cx(h[i], 0.0);
    Fft(X);
    const double df = fs / static_cast<double>(nf);
    const double h0 = std::abs(X[0]);
    const size_t half = nf / 2;
    c.dcDb = Db20(h0);
    std::vector<double> mag(half + 1);
    for (size_t i = 0; i <= half; ++i) mag[i] = std::abs(X[i]) / h0;

    // PB and F3
    double pb = 0.0;
    for (size_t i = 0; i <= half && static_cast<double>(i) * df <= 20000.0; ++i) pb = std::max(pb, std::fabs(Db20(mag[i])));
    c.pbDevDb = pb;
    const double thr = std::pow(10.0, -3.0 / 20.0);
    c.f3Hz = fs / 2.0;
    for (size_t i = 1; i <= half; ++i) {
        if (mag[i] < thr) {
            const double a = Db20(mag[i - 1]), b = Db20(mag[i]);
            const double frac = (-3.0 - a) / (b - a);
            c.f3Hz = (static_cast<double>(i - 1) + frac) * df;
            break;
        }
    }

    // ALI: every band k fout +- 20 kHz that folds onto 0-20 kHz
    double ali = 0.0;
    for (int k = 1; k * foutHz - 20000.0 < fs / 2.0; ++k) {
        const size_t lo = static_cast<size_t>(std::ceil((k * foutHz - 20000.0) / df));
        const size_t hi = std::min(half, static_cast<size_t>(std::floor((k * foutHz + 20000.0) / df)));
        for (size_t i = lo; i <= hi; ++i) ali = std::max(ali, mag[i]);
    }
    c.aliDb = Db20(ali);

    // STOP: everything above fout/2
    double stop = 0.0;
    for (size_t i = static_cast<size_t>(std::ceil(foutHz / 2.0 / df)); i <= half; ++i) stop = std::max(stop, mag[i]);
    c.stopDb = Db20(stop);

    // ULT (informational, never a held cell): peak |dB re DC| over 20 kHz .. 0.45 fout, the band edges evaluated exactly
    {
        const size_t a = static_cast<size_t>(std::ceil(20000.0 / df));
        const size_t b = std::min(half, static_cast<size_t>(0.45 * foutHz / df));
        double hi = 0.0, lo = 1e300;
        for (size_t i = a; i <= b; ++i) { hi = std::max(hi, mag[i]); lo = std::min(lo, mag[i]); }
        for (double fe : {20000.0, 0.45 * foutHz}) {
            const double m = MagAt(h, fs, fe);
            hi = std::max(hi, m);
            lo = std::min(lo, m);
        }
        c.ultDevDb = std::max(std::fabs(Db20(hi)), std::fabs(Db20(lo)));
    }
    // READOUT (no cell form fixed): the 0.45 fout .. 0.5 fout band, max and min |H| re DC in dB (the edges evaluated exactly)
    {
        const size_t a = static_cast<size_t>(std::ceil(0.45 * foutHz / df));
        const size_t b = std::min(half, static_cast<size_t>(0.5 * foutHz / df));
        double hi = 0.0, lo = 1e300;
        for (size_t i = a; i <= b; ++i) { hi = std::max(hi, mag[i]); lo = std::min(lo, mag[i]); }
        for (double fe : {0.45 * foutHz, 0.5 * foutHz}) {
            const double m = MagAt(h, fs, fe);
            hi = std::max(hi, m);
            lo = std::min(lo, m);
        }
        c.tailHiDb = Db20(hi);
        c.tailLoDb = Db20(lo);
    }

    // PH: deviation of the unwrapped 20 Hz-20 kHz phase from its least-squares line (slope and intercept), degrees
    std::vector<double> f, ph;
    double prev = 0.0;
    for (size_t i = static_cast<size_t>(std::ceil(20.0 / df)); i <= half && static_cast<double>(i) * df <= 20000.0; ++i) {
        double a = std::arg(X[i]);
        if (!f.empty()) {
            while (a - prev > kPi) a -= 2.0 * kPi;
            while (a - prev < -kPi) a += 2.0 * kPi;
        }
        prev = a;
        f.push_back(static_cast<double>(i) * df);
        ph.push_back(a);
    }
    double sf = 0.0, sp = 0.0, sfp = 0.0, sff = 0.0;
    const double nPts = static_cast<double>(f.size());
    for (size_t i = 0; i < f.size(); ++i) { sf += f[i]; sp += ph[i]; sfp += f[i] * ph[i]; sff += f[i] * f[i]; }
    const double den = nPts * sff - sf * sf;
    const double slope = den != 0.0 ? (nPts * sfp - sf * sp) / den : 0.0;
    const double icpt = nPts > 0.0 ? (sp - slope * sf) / nPts : 0.0;
    double dev = 0.0;
    for (size_t i = 0; i < f.size(); ++i) dev = std::max(dev, std::fabs(ph[i] - (slope * f[i] + icpt)));
    c.phaseDevDeg = dev * 180.0 / kPi;
    return c;
}

// ----------------------------------------------------------------------------------------------------------------
// Stimulus constants (the signal cells are read by tools/resampler_bench/dsd_paired.py, the harness's own definitions).
// ----------------------------------------------------------------------------------------------------------------
constexpr size_t kNseg = 1u << 17;
constexpr double kToneHz = 1000.0;

double BesselI0(double x) {
    double sum = 1.0, term = 1.0;
    for (int k = 1; k < 400; ++k) {
        term *= (x * x) / (4.0 * k * k);
        sum += term;
        if (term < 1e-17 * sum) break;
    }
    return sum;
}

// ----------------------------------------------------------------------------------------------------------------
// The signal vector: the production DSD modulator, 44.1 kHz source, 1 kHz at A = 0.5 .
// ----------------------------------------------------------------------------------------------------------------
std::vector<uint8_t> MakeVector(int rate, double secsOverride = 0.0) {
    std::vector<uint8_t> all;
    // DSD2048: the DSD modulator has no DSD2048 loop (kLoops ends at DSD1024), so the stimulus is the DSD1024 modulator stream with every bit
    // repeated (zero-order hold x2): a genuine 1-bit stream at the DSD2048 rate carrying the modulator's ultrasonic noise, with a ZOH image. Declared:
    // a proxy for the stimulus, not for the filter (the harness's own vector for this rate, tools/resampler_bench/dsd_metrics.py ZOH_BASE).
    const bool zoh = (rate == kD2048);
    const double dsdHz = zoh ? kRates[kD1024].dsdHz : kRates[rate].dsdHz;
    const uint32_t src = 44100, dsd = static_cast<uint32_t>(dsdHz);
    if (DsdModulator::Supports(src, dsd, 1) != DsdModulatorStatus::kOk) return all;
    const double secs = secsOverride > 0.0 ? secsOverride : 2.6 * static_cast<double>(kNseg) / kRates[rate].outHz + 0.15;
    const size_t n = static_cast<size_t>(src * secs);
    std::vector<float> x(n);
    for (size_t i = 0; i < n; ++i) {
        x[i] = static_cast<float>(0.5 * std::sin(2.0 * kPi * kToneHz * static_cast<double>(i) / static_cast<double>(src)));   // as the harness's dsd_probe mod
    }
    DsdModulator mod(src, dsd, 1);
    const size_t room = 1u << 20;
    std::vector<uint8_t> buf(room);
    size_t done = 0;
    while (done < n) {
        const auto r = mod.process(x.data() + done, n - done, buf.data(), room);
        done += r.framesConsumed;
        all.insert(all.end(), buf.begin(), buf.begin() + static_cast<long>(r.bytesPerChannel));
        if (r.framesConsumed == 0 && r.bytesPerChannel == 0) break;
    }
    if (!zoh) return all;
    std::vector<uint8_t> twice;
    twice.reserve(all.size() * 2);
    for (uint8_t byte : all) {
        uint8_t hi = 0, lo = 0;
        for (int b = 0; b < 4; ++b) {
            if ((byte >> (7 - b)) & 1) hi = static_cast<uint8_t>(hi | (3 << (6 - 2 * b)));      // bits 7..4 (MSB first) -> the high byte, each doubled
            if ((byte >> (3 - b)) & 1) lo = static_cast<uint8_t>(lo | (3 << (6 - 2 * b)));      // bits 3..0 -> the low byte
        }
        twice.push_back(hi);
        twice.push_back(lo);
    }
    return twice;
}

/** The unit's output (double) for a whole mono stream, fed in PRODUCTION refills of kRefillBytesPerChannel bytes (whole frames at every ratio in D),
 *  through the one face; flushed, and the declared leading trim discarded (the stream as delivered). */
std::vector<double> DecimateChunked(int R, const std::vector<uint8_t>& in) {
    MultiStageDsdDecimator d(R, 1, 0);
    const size_t chunk = kRefillBytesPerChannel;
    std::vector<double> y, part;
    size_t pos = 0;
    for (; pos + chunk <= in.size(); pos += chunk) {
        UnitProcess(d, in.data() + pos, chunk, &part);
        y.insert(y.end(), part.begin(), part.end());
    }
    if (pos < in.size()) {   // the final short read, as the harness feeds every byte of the stream
        UnitProcess(d, in.data() + pos, in.size() - pos, &part);
        y.insert(y.end(), part.begin(), part.end());
    }
    // The stream AS DELIVERED, as the harness's dsd_probe eng reads it: the flush drains the tail, then the declared leading delay (leadingTrimFrames) is discarded, so
    // the analysis segment is aligned with the input stream's own (the IDEAL and VHQ figures are read from the same stream segment; an unaligned segment would compare
    // two different noise realisations of the same modulator stream).
    std::vector<double> tail(4096);
    for (int n; (n = d.flush(tail.data(), 4096)) > 0;) y.insert(y.end(), tail.begin(), tail.begin() + n);
    const size_t trim = static_cast<size_t>(d.leadingTrimFrames());
    if (y.size() > trim) y.erase(y.begin(), y.begin() + static_cast<long>(trim));
    return y;
}

// ----------------------------------------------------------------------------------------------------------------
// The measured figures of the as-built unit, memoised per rate.
// ----------------------------------------------------------------------------------------------------------------
struct Measured {
    std::array<double, kCellCount> v;
    double ult = kNaN, tailHi = kNaN, tailLo = kNaN;   // ULT_DEV (held, +-0.01 dB) and the 0.45-0.5 fout readout
};

const Measured& MeasuredFor(int rate) {
    static std::array<Measured, kRateCount> cache;
    static std::array<bool, kRateCount> done{};
    if (!done[static_cast<size_t>(rate)]) {
        Measured m;
        m.v.fill(kNaN);
        const LagResponse lr = ExtractLagResponse(kRates[rate].ratio);
        const FilterCells fc = AnalyseH(lr.h, kRates[rate].ratio, kRates[rate].outHz);
        m.v[kPb] = fc.pbDevDb; m.v[kF3] = fc.f3Hz; m.v[kDc] = fc.dcDb; m.v[kPh] = fc.phaseDevDeg;
        m.v[kAli] = fc.aliDb; m.v[kStop] = fc.stopDb;
        m.ult = fc.ultDevDb; m.tailHi = fc.tailHiDb; m.tailLo = fc.tailLoDb;
        cache[static_cast<size_t>(rate)] = m;
        done[static_cast<size_t>(rate)] = true;
    }
    return cache[static_cast<size_t>(rate)];
}

/** The PAIRED-EXCESS reading of the five signal cells. On each of kPairedSegs DISJOINT segments of ONE
 *  longer stimulus (the same tone, modulator and vector construction; segments 1..8 of 9, segment 0 being the lead-in that gives VHQ its left context), ENG, VHQ and IDEAL are read on
 *  that SAME segment with ONE reader -- tools/resampler_bench/dsd_paired.py, the harness's own cell definitions (Kaiser(30), 2^17 output samples, the band masks, dBc scaling) -- ENG
 *  being the production decimator's delivered stream written here (flushed, the declared leading delay discarded) and VHQ and IDEAL being the yardsticks. Then
 *  e_k = |ENG_k - IDEAL_k| - |VHQ_k - IDEAL_k|, mean_e = the mean of e_k, and floor = max(e_k) - min(e_k): the measured scatter of the per-segment excess, no constant, no margin. */
constexpr int kPairedSegs = 8;
struct Paired {
    bool ok = false;
    std::string err;
    std::array<std::array<double, kPairedSegs>, kCellCount> eng, vhq, ideal, e;
    std::array<double, kCellCount> mean, floor, engMean, vhqMean;
};

/** mean_e and floor of the per-segment excess e_k (floor = max - min, the measured scatter): the ONE place this arithmetic is written. */
void PairedStats(const std::array<double, kPairedSegs>& e, double* mean, double* floor) {
    double sum = 0.0, hi = -1e300, lo = 1e300;
    for (double v : e) { sum += v; hi = std::max(hi, v); lo = std::min(lo, v); }
    *mean = sum / kPairedSegs;
    *floor = hi - lo;
}

/** A signal cell PASSES when mean_e <= 0 (CLOSER to IDEAL than VHQ) or mean_e <= floor (indistinguishable); margin >= 0 when it passes. */
bool PairedHolds(double meanE, double floor, double* margin) {
    *margin = (meanE <= 0.0) ? -meanE : floor - meanE;
    return !std::isnan(meanE) && !std::isnan(floor) && (meanE <= 0.0 || meanE <= floor);
}

/** The planted ULTRASONIC defect of the negative control: a pure tone at 100.5 kHz (inside 20 kHz .. 0.45 fout at every rate, off every harmonic of the 1 kHz tone, so dsd_metrics' harmonic mask
 *  does not exclude it) of amplitude kPlantedToneAmp (-20 dBFS; about -14 dBc against the 0.5 carrier). The amplitude is sized from the measured DSD64 figures: the clean LINE_U is
 *  about -40 dBc and the clean FLOOR_U about -10 dBc (the DSD modulator's own ultrasonic noise), so a weaker tone (1e-3 was tried) changes neither cell and is no defect worth the name. */
constexpr double kPlantedToneHz = 100500.0, kPlantedToneAmp = 0.1;

/** Runs the paired reading for a rate. noiseSigma > 0 plants a white-noise DEFECT of that sigma, and toneAmp > 0 plants an ultrasonic tone of that amplitude at kPlantedToneHz, on the delivered
 *  ENG stream (the NEGATIVE integration controls); both 0 = the real stream. */
Paired ComputePaired(int rate, double noiseSigma, double toneAmp = 0.0) {
    Paired p;
    for (auto& a : p.eng) a.fill(kNaN);
    p.vhq = p.eng; p.ideal = p.eng; p.e = p.eng;
    p.mean.fill(kNaN); p.floor.fill(kNaN); p.engMean.fill(kNaN); p.vhqMean.fill(kNaN);
    const double fo = kRates[rate].outHz;
    const int R = kRates[rate].ratio;
    const std::vector<uint8_t> vec = MakeVector(rate, static_cast<double>(kPairedSegs + 1) * static_cast<double>(kNseg) / fo + 0.15);
    std::vector<double> y = vec.empty() ? std::vector<double>() : DecimateChunked(R, vec);
    if (noiseSigma > 0.0) {
        std::mt19937_64 rng(0x5eedULL);
        std::normal_distribution<double> nd(0.0, noiseSigma);
        for (double& v : y) v += nd(rng);
    }
    if (toneAmp > 0.0) {
        for (size_t i = 0; i < y.size(); ++i) y[i] += toneAmp * std::sin(2.0 * kPi * kPlantedToneHz * static_cast<double>(i) / fo);
    }
    const char* envTmp = std::getenv("TEMP");
    const std::string dir = envTmp ? envTmp : ".";
    // The scratch names carry a per-process stamp: the suite runs one ctest process per row, and under `ctest -j` two rows of one rate would otherwise write and delete the same files.
    static const std::string runStamp = std::to_string(static_cast<unsigned long long>(std::chrono::steady_clock::now().time_since_epoch().count()));
    const std::string tag = std::string(kRates[rate].name) + (noiseSigma > 0.0 ? "_neg" : "") + (toneAmp > 0.0 ? "_negtone" : "") + "_" + runStamp;
    const std::string vecPath = dir + "/dsd_paired_" + tag + ".dsd", engPath = dir + "/dsd_paired_" + tag + ".f64";
    const std::string script = RepoRoot() + "/tools/resampler_bench/dsd_paired.py";
    if (vec.empty() || y.size() < static_cast<size_t>(kPairedSegs + 1) * kNseg) {
        p.err = "the stimulus or the delivered stream is too short";
        return p;
    }
    FILE* fv = std::fopen(vecPath.c_str(), "wb");
    FILE* fe = std::fopen(engPath.c_str(), "wb");
    if (fv && fe) {
        std::fwrite(vec.data(), 1, vec.size(), fv);
        std::fwrite(y.data(), sizeof(double), y.size(), fe);
    }
    if (fv) std::fclose(fv);
    if (fe) std::fclose(fe);
    std::string out;
    const int rc = RunCapture(Py() + "\"" + script + "\" --rate " + kRates[rate].name + " --vec \"" + vecPath + "\" --eng \"" + engPath + "\"", &out);
    std::remove(vecPath.c_str());
    std::remove(engPath.c_str());
    if (rc != 0) {
        p.err = "dsd_paired.py failed (rc " + std::to_string(rc) + "): " + out;
        return p;
    }
    std::istringstream is(out);
    std::string tagw, rname, cell, e1, e2, e3;
    int k;
    while (is >> tagw) {
        if (tagw != "SEG") { std::string rest; std::getline(is, rest); continue; }
        is >> rname >> cell >> k >> e1 >> e2 >> e3;
        Cell c = kCellCount;
        if (cell == "THDN") c = kThdn; else if (cell == "FLOOR") c = kNoise; else if (cell == "LINE") c = kLines;
        else if (cell == "FLOOR_U") c = kNoiseU; else if (cell == "LINE_U") c = kLinesU;
        if (c == kCellCount || k < 1 || k > kPairedSegs) continue;
        p.eng[c][static_cast<size_t>(k - 1)] = std::strtod(e1.c_str(), nullptr);
        p.vhq[c][static_cast<size_t>(k - 1)] = std::strtod(e2.c_str(), nullptr);
        p.ideal[c][static_cast<size_t>(k - 1)] = std::strtod(e3.c_str(), nullptr);
    }
    p.ok = true;
    for (Cell c : {kThdn, kNoise, kLines, kNoiseU, kLinesU}) {
        double se = 0.0, sv = 0.0;
        for (size_t g = 0; g < static_cast<size_t>(kPairedSegs); ++g) {
            p.e[c][g] = std::fabs(p.eng[c][g] - p.ideal[c][g]) - std::fabs(p.vhq[c][g] - p.ideal[c][g]);
            if (std::isnan(p.e[c][g])) p.ok = false;
            se += p.eng[c][g]; sv += p.vhq[c][g];
        }
        PairedStats(p.e[c], &p.mean[c], &p.floor[c]);
        p.engMean[c] = se / kPairedSegs;
        p.vhqMean[c] = sv / kPairedSegs;
    }
    if (!p.ok) p.err = "dsd_paired.py output incomplete: " + out;
    return p;
}

const Paired& PairedFor(int rate) {
    static std::array<Paired, kRateCount> cache;
    static std::array<bool, kRateCount> done{};
    if (!done[static_cast<size_t>(rate)]) {
        cache[static_cast<size_t>(rate)] = ComputePaired(rate, 0.0);
        done[static_cast<size_t>(rate)] = true;
    }
    return cache[static_cast<size_t>(rate)];
}

// ----------------------------------------------------------------------------------------------------------------
// The harness's figures (the generated header). ONE adapter: the rest of the file never names the header.
// ----------------------------------------------------------------------------------------------------------------
namespace df = voxmachina::dsd_decimator_floors;

// This file's Cell enum is the header's Cell enum in the same order (RIP=kPb, FLOOR=kNoise, LINE=kLines, FLOOR_U=kNoiseU, LINE_U=kLinesU); the
// consistency test DsdDecimatorFloorsHeader.LayoutMatchesThisFile pins the order by name, kind, band and rate.
static_assert(static_cast<int>(kCellCount) == static_cast<int>(df::kCellCount), "the header's cell set changed");
static_assert(kRateCount == static_cast<int>(df::kRateCount), "the header's rate set changed");

/** The quality peer's (VHQ) figure for a cell at a rate: the harness's measurement, read from the generated header. */
double PeerCell(int rate, Cell c) { return df::kVhq[rate][static_cast<int>(c)]; }


// ----------------------------------------------------------------------------------------------------------------
// The fidelity comparator body shared by every row.
// ----------------------------------------------------------------------------------------------------------------
/** The fidelity verdict of a cell. margin > 0 / == 0 means met. */
enum class Rule { kStrictAbsLower, kStrictHigher, kStrictLower, kAbsoluteDc, kAbsolutePh, kPairedExcess };
constexpr Rule kRule[kCellCount] = {Rule::kStrictAbsLower, Rule::kStrictHigher, Rule::kAbsoluteDc, Rule::kAbsolutePh, Rule::kStrictLower, Rule::kStrictLower,
                                    Rule::kPairedExcess, Rule::kPairedExcess, Rule::kPairedExcess, Rule::kPairedExcess, Rule::kPairedExcess};
constexpr double kDcFloorDb = 0.001, kPhFloorDeg = 1.0, kUltFloorDb = 0.01;   // the absolute, ratio-free floors

/** margin = how far ENG clears the rule (>= 0 is met). The signal cells' kPairedExcess is judged by PairedHolds on the paired per-segment excess, never here. */
bool RuleHolds(Rule r, double e, double v, double* margin) {
    switch (r) {
        case Rule::kStrictAbsLower: *margin = std::fabs(v) - std::fabs(e); break;
        case Rule::kStrictHigher: *margin = e - v; break;
        case Rule::kStrictLower: *margin = v - e; break;
        case Rule::kAbsoluteDc: *margin = kDcFloorDb - std::fabs(e); break;
        case Rule::kAbsolutePh: *margin = kPhFloorDeg - e; break;
        case Rule::kPairedExcess: *margin = kNaN; return false;   // the signal cells are judged by PairedHolds on the paired per-segment excess, never here
    }
    return !std::isnan(*margin) && *margin >= 0.0;
}

void ExpectCellHeld(Cell c, int rate) {
    const CellSpec& sp = kCellSpec[c];
    if (kRule[c] == Rule::kPairedExcess) {
        const Paired& pr = PairedFor(rate);
        ASSERT_TRUE(pr.ok) << kRates[rate].name << " " << sp.name << ": the paired reading failed: " << pr.err;
        double margin = kNaN;
        const bool ok = PairedHolds(pr.mean[c], pr.floor[c], &margin);
        std::printf("[paired] %-8s %-8s mean_e % .6e  floor %.6e  verdict %s\n", kRates[rate].name, kCellKey[c], pr.mean[c], pr.floor[c],
                    pr.mean[c] <= 0.0 ? "CLOSER" : (ok ? "INDISTINGUISHABLE (mean_e <= floor)" : "FAIL (mean_e > floor)"));
        std::printf("[paired] %-8s %-8s e_k:", kRates[rate].name, kCellKey[c]);
        for (double ek : pr.e[c]) std::printf(" % .4e", ek);
        std::printf("\n");
        EXPECT_TRUE(ok) << "I1 " << kRates[rate].name << " " << sp.name << ": mean_e " << pr.mean[c] << " > floor " << pr.floor[c] << " (the paired excess of ENG over VHQ, each against IDEAL, "
                        << "is not within its measured scatter; the rule is the Regent's, never loosened)";
        // The BACKSTOP: the parity band against VHQ, through Meets and BandFor, stacked on the paired gate as an absolute ceiling -- never a substitute for it.
        // ENG and VHQ are the means of the SAME eight segments' readings (one reader).
        const bool parity = Meets(sp.kind, pr.engMean[c], pr.vhqMean[c], BandFor(c, rate));
        std::printf("[paired] %-8s %-8s backstop: ENG mean % .6f  VHQ mean % .6f  band %.2f  %s\n", kRates[rate].name, kCellKey[c], pr.engMean[c], pr.vhqMean[c], BandFor(c, rate),
                    parity ? "within the lock's parity band" : "OUTSIDE");
        EXPECT_TRUE(parity) << "I1 " << kRates[rate].name << " " << sp.name << ": ENG " << pr.engMean[c] << " is outside the lock's parity band (" << BandFor(c, rate) << " " << sp.unit
                            << ") of VHQ " << pr.vhqMean[c] << " (the absolute ceiling under the paired gate)";
        return;
    }
    const Measured& m = MeasuredFor(rate);
    const double e = m.v[c];
    const double v = PeerCell(rate, c);
    ASSERT_FALSE(std::isnan(e)) << kRates[rate].name << " " << sp.name << ": the unit's figure could not be measured (no vector / no response)";
    ASSERT_FALSE(std::isnan(v)) << kRates[rate].name << " " << sp.name << ": the harness header carries no peer figure for this cell";
    double margin = kNaN;
    const bool ok = RuleHolds(kRule[c], e, v, &margin);
    std::printf("[i1] %-8s %-8s ENG % .9g  VHQ % .9g  margin % .6g %s\n", kRates[rate].name, kCellKey[c], e, v, margin, sp.unit);
    EXPECT_TRUE(ok) << "I1 " << kRates[rate].name << " " << sp.name << ": ENG " << e << " " << sp.unit << " against VHQ " << v << " -> margin " << margin
                    << " (L1: INFERIOR in any held cell is P1 and does not ship; the rule is the Regent's, never loosened)";
}

/** ULT_DEV: a HELD cell, peak flatness of |H| over 20 kHz .. 0.45 fout within +-0.01 dB (absolute). The 0.45-0.5 fout band is a READOUT only. */
void ExpectUltHeld(int rate) {
    const Measured& m = MeasuredFor(rate);
    ASSERT_FALSE(std::isnan(m.ult));
    std::printf("[ult] %-8s ULT_DEV native %.9g dB (floor %.2f); 0.45-0.5 fout readout: max %.4f dB, min %.4f dB re DC\n", kRates[rate].name, m.ult, kUltFloorDb, m.tailHi, m.tailLo);
    EXPECT_LE(m.ult, kUltFloorDb) << "ULT_DEV " << m.ult << " dB exceeds the held +-0.01 dB band at " << kRates[rate].name;
}

/** One cost row: the committed harness run live for this rate; both ratios parsed from its one line and asserted <= 1.0, strict. */
void ExpectCostLive(int rate, const char* pattern = nullptr) {
    const std::string script = RepoRoot() + "/tools/resampler_bench/bench.py";
    ASSERT_TRUE(FileExists(script)) << script;
    static const char* const kMods[] = {"numpy", "scipy", "soxr"};
    ASSERT_TRUE(PythonImports(kMods, 3));
    const std::string drv = RepoRoot() + "/tools/resampler_bench/build/bin/dsd_time";
    ASSERT_TRUE(FileExists(drv) || FileExists(drv + ".exe"))
        << "PRECONDITION: the harness cost driver dsd_time is not built (" << drv << "): run `python tools/resampler_bench/bench.py dsd-build`";
    // The harness REBUILDS dsd_time when it is older than any of its sources (the decimator, its plans header, dsd_time.cpp, dsd_refill.h, the candidates sources, the
    // ffmpeg shim) and refuses if it is still stale afterwards; a harness without that guard would time an old driver. Assert the guard's real text is present.
    const std::string costPy = ReadAll(RepoRoot() + "/tools/resampler_bench/dsd_cost.py") + ReadAll(RepoRoot() + "/tools/resampler_bench/bench.py");
    ASSERT_NE(costPy.find("dsd_time is older than its sources: rebuilding"), std::string::npos)
        << "the harness has no rebuild-on-stale guard for dsd_time (tools/resampler_bench/dsd_cost.py)";
    ASSERT_NE(costPy.find("refusing to read a cost through a stale driver"), std::string::npos) << "the harness's post-rebuild staleness refusal is missing";
    std::string out;
    const std::string pat = pattern ? std::string(" --pattern ") + pattern : std::string();
    const int rc = RunCapture(Py() + "\"" + script + "\" --repo-root \"" + RepoRoot() + "\" dsd-cost-live " + kRates[rate].name + pat, &out);
    ASSERT_EQ(rc, 0) << "bench.py dsd-cost-live " << kRates[rate].name << pat << " failed: " << out;
    const double rv = ParseKey(out, "ENG_VHQ");
    ASSERT_FALSE(std::isnan(rv)) << "the harness line carries no ENG_VHQ: " << out;
    EXPECT_LE(rv, 1.0) << "I11 " << kRates[rate].name << pat << " vs VHQ: ENG_VHQ = " << rv << " > 1.0 (strict; F-UD-B RULED (a) VHQ). Harness line (FFM printed for information): " << out;
}

// A synthetic Kaiser-windowed sinc (designed HERE, first principles): `taps` odd, cutoff fc cycles/sample, window beta.
std::vector<double> KaiserSinc(int taps, double fc, double beta) {
    std::vector<double> h(static_cast<size_t>(taps));
    const double mid = (taps - 1) / 2.0, i0b = BesselI0(beta);
    double sum = 0.0;
    for (int n = 0; n < taps; ++n) {
        const double x = n - mid;
        const double sinc = std::fabs(x) < 1e-12 ? 2.0 * fc : std::sin(2.0 * kPi * fc * x) / (kPi * x);
        const double u = x / mid;
        h[static_cast<size_t>(n)] = sinc * BesselI0(beta * std::sqrt(std::max(0.0, 1.0 - u * u))) / i0b;
        sum += h[static_cast<size_t>(n)];
    }
    for (auto& v : h) v /= sum;
    return h;
}

}  // namespace

// ================================================================================================================
// FIDELITY -- the fidelity floor, row by row. ROWS: "ENABLED" = the as-built unit already meets the cell, a regression floor. Each family block carries its own ROWS line with the measured statuses.
// ================================================================================================================
#define I1_GREEN(SUITE, CELL, RATE) TEST(SUITE, RATE) { ExpectCellHeld(CELL, k##RATE); }

// VERDICT RULES (bands apply only where a cell is an absolute floor):
//   RIP, F3, ALI, STOP  STRICT against VHQ raw, no tolerance: RIP |ENG| <= |VHQ|; F3 ENG >= VHQ; ALI and STOP ENG <= VHQ.
//   DC, PH              ABSOLUTE FLOORS, ratio-free: |DC| <= 0.001 dB and PH <= 1 degree, whatever VHQ's own figure is (these two cells have no meaningful ratio to a
//                       peer whose own figure is at the rounding floor); named here as the only banded cells besides ULT_DEV.
//   ULT_DEV             held at +-0.01 dB (ENG <= 0.01 dB peak flatness over 20 kHz .. 0.45 fout) at every rate; its own family below.
//   THDN, FLOOR, LINE, FLOOR_U, LINE_U (the signal cells)  PAIRED-EXCESS: on each of 8 DISJOINT
//                       segments of ONE stimulus, ENG, VHQ and IDEAL are read on the SAME segment with ONE reader (the harness's own cell definitions: Kaiser(30), 2^17 output samples,
//                       the band masks, dBc scaling); e_k = |ENG_k - IDEAL_k| - |VHQ_k - IDEAL_k|; mean_e = the mean of e_k; floor = max(e_k) - min(e_k), the measured scatter of the
//                       per-segment excess (no constant, no margin). A row PASSES when mean_e <= 0 (CLOSER to IDEAL) or mean_e <= floor (indistinguishable); mean_e > floor FAILS and is
//                       reported with all 8 e_k, the mean and the floor, never loosened. IDEAL = the stream's own spectrum below fout/2, no folding.
// VHQ and IDEAL are acceptance yardsticks only: neither is a design input.

// ---- RIP: passband deviation over 0-20 kHz (strict, against VHQ's deviation) ---------------------------------------
// TA1: Extracts the equivalent input-rate impulse response of the PRODUCTION MultiStageDsdDecimator(R, 1, 0) by R single-bit flips over a 0x55 background (through
//      the double face), takes its zero-padded FFT, reads max |20 log10 |H(f)/H(0)|| over 0-20 kHz, and asserts |ENG| <= |VHQ| (the header's kVhq), strict. One row per rate.
// TA2: Every tone from 20 Hz to 20 kHz reaches the listener's DAC at the level it had in the recording, at least as flat as the commonplace open-source decoder's:
//      no sag or ripple of the decimator's own filter over the audio band beyond the peer's.
// TA3: Held cell "passband deviation 0-20 kHz" (strict, no tolerance). VHQ is the yardstick.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Passband, kPb, D64)
I1_GREEN(DsdDecimatorI1Passband, kPb, D128)
I1_GREEN(DsdDecimatorI1Passband, kPb, D256)
I1_GREEN(DsdDecimatorI1Passband, kPb, D512)
I1_GREEN(DsdDecimatorI1Passband, kPb, D1024)
I1_GREEN(DsdDecimatorI1Passband, kPb, D2048)

// ---- F3: the -3 dB point (strict) -----------------------------------------------------------------------------
// TA1: As RIP, reading the first frequency at which |H/H(0)| falls below -3 dB (linear interpolation in dB between bins); asserts ENG >= VHQ, strict. One row per rate.
// TA2: The decimator keeps the ultrasonic part of the recording that the bypass regime delivers at least as far as the peer does: its roll-off does not begin earlier.
// TA3: Held cell "-3 dB point" (strict).
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D64)
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D128)
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D256)
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D512)
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D1024)
I1_GREEN(DsdDecimatorI1MinusThreeDb, kF3, D2048)

// ---- DC: an ABSOLUTE FLOOR, +-0.001 dB ------------------------------------------------------------------------------
// TA1: As RIP, reading 20 log10 |sum h| (the cascade's gain at 0 Hz: stage 1's Q58 integer centre tap makes its taps sum to exactly 2^58, and every later stage sums
//      to 1 in double); asserts |DC| <= 0.001 dB, an ABSOLUTE floor independent of VHQ's own (rounding-floor) figure. One row per rate.
// TA2: A constant (a held level, an offset) passes through the decimator at unity gain: no level error at the bottom of the band.
// TA3: Held cell "DC, +-0.001 dB". An absolute, ratio-free floor.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Dc, kDc, D64)
I1_GREEN(DsdDecimatorI1Dc, kDc, D128)
I1_GREEN(DsdDecimatorI1Dc, kDc, D256)
I1_GREEN(DsdDecimatorI1Dc, kDc, D512)
I1_GREEN(DsdDecimatorI1Dc, kDc, D1024)
I1_GREEN(DsdDecimatorI1Dc, kDc, D2048)

// ---- PH: an ABSOLUTE FLOOR, 1 degree --------------------------------------------------------------------------------
// TA1: As RIP, reading the maximum deviation, in degrees, of the unwrapped 20 Hz-20 kHz phase of H from its least-squares line (a linear-phase response reads 0);
//      asserts PH <= 1 degree, an ABSOLUTE floor independent of VHQ's own figure. One row per rate.
// TA2: The decimator delays every frequency of the audio band by the same time (a pure delay), so waveform shape (a step, a transient) is preserved to within 1 degree.
// TA3: Held cell "phase +-1 degree over 20 Hz-20 kHz" (linear phase is by construction). An absolute, ratio-free floor.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Phase, kPh, D64)
I1_GREEN(DsdDecimatorI1Phase, kPh, D128)
I1_GREEN(DsdDecimatorI1Phase, kPh, D256)
I1_GREEN(DsdDecimatorI1Phase, kPh, D512)
I1_GREEN(DsdDecimatorI1Phase, kPh, D1024)
I1_GREEN(DsdDecimatorI1Phase, kPh, D2048)

// ---- ALI: alias onto 0-20 kHz (strict) ----------------------------------------------------------------------------
// TA1: As RIP, reading max |H/H(0)| (dB) over every band k fout +- 20 kHz (k >= 1, below fs/2) whose content folds onto 0-20 kHz on decimation; asserts ENG <= VHQ, strict.
// TA2: Ultrasonic content of the DSD stream (the modulator's shaped noise) does not descend into the audio band beyond the peer's rejection: the noise floor of a
//      quiet passage is not raised by folding.
// TA3: Held cell "alias onto 0-20 kHz (ALI)" (strict). Read through the double face, so the cell is resolved well below -199 dB.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Alias, kAli, D64)
I1_GREEN(DsdDecimatorI1Alias, kAli, D128)
I1_GREEN(DsdDecimatorI1Alias, kAli, D256)
I1_GREEN(DsdDecimatorI1Alias, kAli, D512)
I1_GREEN(DsdDecimatorI1Alias, kAli, D1024)
I1_GREEN(DsdDecimatorI1Alias, kAli, D2048)

// ---- STOP: spill above fout/2 (strict) ------------------------------------------------------------------------------
// TA1: As RIP, reading max |H/H(0)| (dB) over every frequency above fout/2 up to fs/2; asserts ENG <= VHQ, strict.
// TA2: Ultrasonic content anywhere above the output Nyquist is rejected at least as well as the peer rejects it, so it neither folds into the output band nor reaches the
//      DAC's filter as spill.
// TA3: Held cell "stopband above fout/2 (STOP)" (strict).
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Stopband, kStop, D64)
I1_GREEN(DsdDecimatorI1Stopband, kStop, D128)
I1_GREEN(DsdDecimatorI1Stopband, kStop, D256)
I1_GREEN(DsdDecimatorI1Stopband, kStop, D512)
I1_GREEN(DsdDecimatorI1Stopband, kStop, D1024)
I1_GREEN(DsdDecimatorI1Stopband, kStop, D2048)

// ---- THDN: in-band THD+N (closer to ideal) ----------------------------------------------------------------------------
// TA1: Modulates a 1 kHz tone (A = 0.5, 44.1 kHz source) with the production DSD modulator to the rate's DSD stream, decimates it with the production unit in
//      4096-byte-per-channel refills (kRefillBytesPerChannel), reads the power outside the tone (+-16 bins) over 20 Hz-20 kHz from one Kaiser(30) segment of 2^17 samples,
//      in dBc re the tone; asserts the paired-excess rule (see VERDICT RULES): mean_e <= 0 or mean_e <= floor, over 8 disjoint segments read with ONE reader (dsd_paired.py). One row per rate; the file prints mean_e, the floor and all 8 e_k.
// TA2: A quiet passage played through the fallback path is at least as close to the DSD stream's own content as the peer's is: the decimator adds no folded noise to the audio band.
// TA3: Held cell "THD+N"; the paired-excess rule. At D2048 the vector is the DSD1024 stream with every bit repeated (declared in the file header: a proxy stimulus).
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D64)
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D128)
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D256)
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D512)
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D1024)
I1_GREEN(DsdDecimatorI1ThdPlusN, kThdn, D2048)

// ---- LINES: the strongest non-tone line in 20 Hz-20 kHz (closer to ideal) ---------------------------------------------
// TA1: As THDN, reading the strongest 3-bin sum outside the tone and every harmonic (+-16 bins) over 20 Hz-20 kHz, dBc re the tone; asserts the paired-excess rule (mean_e <= 0 or mean_e <= floor).
// TA2: No discrete spur stands out of the decimator's own noise in the audio band farther from the stream's own than the peer's.
// TA3: Held cell "lines"; the paired-excess rule.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Lines, kLines, D64)
I1_GREEN(DsdDecimatorI1Lines, kLines, D128)
I1_GREEN(DsdDecimatorI1Lines, kLines, D256)
I1_GREEN(DsdDecimatorI1Lines, kLines, D512)
I1_GREEN(DsdDecimatorI1Lines, kLines, D1024)
I1_GREEN(DsdDecimatorI1Lines, kLines, D2048)

// ---- NOISE: in-band noise floor (closer to ideal) ----------------------------------------------------------------------
// TA1: As THDN, excluding the tone AND its harmonics h = 1 .. floor(20000/1000)+1 = 1..21 (+-16 bins each, the harness's mask): the noise floor of 20 Hz-20 kHz, dBc re the tone;
//      asserts the paired-excess rule (mean_e <= 0 or mean_e <= floor).
// TA2: As THDN: the audio band's noise is the stream's own, not the stream's plus folded ultrasonic noise.
// TA3: Held cell "noise floors (in-band)"; the paired-excess rule.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1Noise, kNoise, D64)
I1_GREEN(DsdDecimatorI1Noise, kNoise, D128)
I1_GREEN(DsdDecimatorI1Noise, kNoise, D256)
I1_GREEN(DsdDecimatorI1Noise, kNoise, D512)
I1_GREEN(DsdDecimatorI1Noise, kNoise, D1024)
I1_GREEN(DsdDecimatorI1Noise, kNoise, D2048)

// ---- NOISE_U: the 20 kHz-0.45 fout noise floor (closer to ideal) -----------------------------------------------------
// TA1: As NOISE over 20 kHz-0.45 fout (the tone's harmonics excluded), dBc re the tone; asserts the paired-excess rule (mean_e <= 0 or mean_e <= floor).
// TA2: A DAC that receives the decimator's output directly (the bypass regime) is fed an ultrasonic band no farther from the stream's own than the peer's.
// TA3: Held cell "noise floors (the 20 kHz-0.45 fout band)"; the paired-excess rule.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D64)
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D128)
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D256)
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D512)
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D1024)
I1_GREEN(DsdDecimatorI1NoiseBypass, kNoiseU, D2048)

// ---- LINES_U: the strongest spur in 20 kHz-0.45 fout (closer to ideal) ----------------------------------------------------
// TA1: As LINES over 20 kHz-0.45 fout (the tone and its harmonics excluded up to floor(0.45 fout/1000)+1); asserts the paired-excess rule (mean_e <= 0 or mean_e <= floor).
// TA2: No discrete spur stands out of the ultrasonic band that a bypass-regime DAC receives farther from the stream's own than the peer's.
// TA3: Held cell "lines" read in the bypass regime's band; the paired-excess rule.
// ROWS (self-contained): ENABLED (met by the cascade): D64, D128, D256, D512, D1024, D2048.
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D64)
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D128)
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D256)
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D512)
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D1024)
I1_GREEN(DsdDecimatorI1LinesBypass, kLinesU, D2048)

// (IMG, images, does not exist for a pure decimator: declared N/A, not waived, and no row exists for it.)


// ================================================================================================================
// COST -- efficiency (live harness ratio against libsoxr VHQ).
// ================================================================================================================
// TA1: Runs the COMMITTED HARNESS LIVE for the rate -- `python -I tools/resampler_bench/bench.py --repo-root <root> dsd-cost-live <RATE>` -- which prints one
//      line `ENG_NS=<x> VHQ_NS=<y> FFM_NS=<z> ENG_VHQ=<r1> ENG_FFM=<r2>` (exit 0); parses ENG_VHQ and asserts it <= 1.0, STRICT (no band). The failure
//      message carries the whole harness line, FFM information included. Preconditions (named on failure, never skipped): numpy / scipy / soxr import,
//      and the dsd_time driver exists under tools/resampler_bench/build/bin (`bench.py dsd-build`). One row per rate in D. No timing is taken in this binary.
// PREMISE (named): the host cost ratio is measured on an x86-64 host with AVX2 + FMA (the target compiles -mfma -mavx2); the device (arm64) ratio is measured on the device, so this row
//      is a host proxy, not a device claim.
// TA2: The fallback path (digital volume / EQ / 48 kHz-family DACs) costs the device no more per output sample than the commonplace open-source decoder
//      (host ratio as the proxy; the device is measured separately); a decimator costlier than the peer drains the battery faster and leaves less headroom for the
//      two-branch crossfade. A ratio above 1.0 is that cost.
// TA3: "host cost per output sample per channel <= 1.0 x the cost peer, strict, no tolerance band". The cost peer is libsoxr VHQ alone;
//      FFmpeg is a reported yardstick, never a floor. ROWS (self-contained): all six rows ENABLED, met (live ENG_VHQ, mono, random pattern, idle sole-holder; host AVX2+FMA): D64 0.8815, D128 0.8829, D256 0.4746, D512 0.2989, D1024 0.1916, D2048 0.1366 (FFM printed for information, never a floor).
TEST(DsdDecimatorI11Cost, D64) { ExpectCostLive(kD64); }
TEST(DsdDecimatorI11Cost, D128) { ExpectCostLive(kD128); }
TEST(DsdDecimatorI11Cost, D256) { ExpectCostLive(kD256); }
TEST(DsdDecimatorI11Cost, D512) { ExpectCostLive(kD512); }
TEST(DsdDecimatorI11Cost, D1024) { ExpectCostLive(kD1024); }
TEST(DsdDecimatorI11Cost, D2048) { ExpectCostLive(kD2048); }

// TA1: As the rows above, on the IDLE pattern: `bench.py dsd-cost-live <RATE> --pattern idle` runs the committed harness live with the 0x69 DSD silence byte as input
//      (both ENG and the peers on the same pattern), parses ENG_VHQ and asserts it <= 1.0, STRICT. The harness refuses (or rebuilds) a stale dsd_time driver; this
//      test asserts that guard is present in the harness source before it trusts the figure.
// TA2: Silence, and the heads and tails of tracks, are where a cost overrun would starve the refill: a decimator that is cheap on noise but several times slower
//      on idle input (denormals, a cache pathology) would drop out exactly where the listener is most attentive to dropouts.
// TA3: host cost per output sample per channel <= 1.0 x the cost peer, strict; the idle finding (a 2.6x idle slowdown
//      cured by padding the stage-1 table rows). ROWS (self-contained): all six idle rows ENABLED, met (live ENG_VHQ, mono, the 0x69 idle pattern for ENG, VHQ and FFM alike): D64 0.8681, D128 0.8689, D256 0.4485, D512 0.2884, D1024 0.1616, D2048 0.1186 (FFM printed for information, never a floor).
TEST(DsdDecimatorI11CostIdle, D64) { ExpectCostLive(kD64, "idle"); }
TEST(DsdDecimatorI11CostIdle, D128) { ExpectCostLive(kD128, "idle"); }
TEST(DsdDecimatorI11CostIdle, D256) { ExpectCostLive(kD256, "idle"); }
TEST(DsdDecimatorI11CostIdle, D512) { ExpectCostLive(kD512, "idle"); }
TEST(DsdDecimatorI11CostIdle, D1024) { ExpectCostLive(kD1024, "idle"); }
TEST(DsdDecimatorI11CostIdle, D2048) { ExpectCostLive(kD2048, "idle"); }


// ================================================================================================================
// TRAILING PARTIAL FRAME.
// ================================================================================================================
namespace {
std::vector<uint8_t> RandomBytes(size_t n, uint32_t seed) {
    std::vector<uint8_t> v(n);
    uint32_t s = seed;
    for (auto& b : v) { s ^= s << 13; s ^= s >> 17; s ^= s << 5; b = static_cast<uint8_t>(s >> 3); }
    return v;
}
}  // namespace

// TA1: For each production ratio whose frame spans more than one byte (R = 16, 32, 64, 128), feeds the same 40-frame random stream to the PRODUCTION
//      MultiStageDsdDecimator (a) in one call and (b) in two calls split ONE BYTE past a frame boundary (5 frames + 1 byte, then the rest), and
//      asserts that the two-call total equals the one-call total (40 frames) and that every common output sample is identical, bit for bit. (A core that carried nothing would fail here: the
//      loop guard `inputPos + dsdBytesPerFrame <= bytesPerChannel` alone would drop the extra byte of the first call, the two-call total
//      would be 39 frames and every later frame misaligned. The core CARRIES the bytes of a trailing partial frame, per channel, to the next call.)
// TA2: Content is never cut off. A chunk that is not a whole number of frames (the last chunk of a stream, or any chunk whose size the container
//      fixes) must not lose its tail bytes or shift the music after them by one byte (8 bits of the 1-bit stream).
//      Without this test a dropped byte at a chunk edge ships unseen.
// TA3: Seamlessness ("no content is cut"). The row is ENABLED, a regression floor. DSD64 / DSD128
//      (R = 8, one byte per frame) cannot produce a partial frame; PositiveControl_WholeFrameChunkingIsIdenticalToOneCall holds that case.
TEST(DsdDecimatorD10, ChunkedFeedWithAPartialFrameTailEqualsOneCall) {
    for (int R : {16, 32, 64, 128}) {
        SCOPED_TRACE(::testing::Message() << "ratio " << R);
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t total = 40 * bpf;
        const std::vector<uint8_t> in = RandomBytes(total, 0x1234abcdu + static_cast<uint32_t>(R));
        MultiStageDsdDecimator whole(R, 1, 0), chunked(R, 1, 0);
        std::vector<double> yw, a, b;
        UnitProcess(whole, in.data(), total, &yw);
        const size_t split = 5 * bpf + 1;
        UnitProcess(chunked, in.data(), split, &a);
        UnitProcess(chunked, in.data() + split, total - split, &b);
        std::vector<double> yc = a;
        yc.insert(yc.end(), b.begin(), b.end());
        EXPECT_EQ(yc.size(), yw.size()) << "R=" << R << ": the two-call total differs from the one-call total: content was cut off (D10)";
        const size_t common = std::min(yc.size(), yw.size());
        size_t mismatches = 0;
        for (size_t i = 0; i < common; ++i) if (yc[i] != yw[i]) ++mismatches;
        EXPECT_EQ(mismatches, 0u) << "R=" << R << ": " << mismatches << " of " << common << " common output samples differ after the dropped byte (D10)";
    }
}

// TA1: Multichannel variant of the trailing-partial-frame witness at R = 16 (two bytes per frame) for N = 2 and 6 channels. Per channel a 40-frame random stream; (a) one planar
//      call [ch0][ch1]... versus (b) two planar calls, each carrying every channel split ONE BYTE past a frame boundary (5 frames + 1 byte, then the rest);
//      asserts equal frame totals and identical interleaved samples. Then (c) the whole-channel rule: the same first call with N-1 stray bytes appended
//      (dsdBytes % N != 0) is REFUSED, returns -1 and writes nothing.
// TA2: Content is never cut off, in stereo or 5.1 as in mono: a chunk that is not a whole number of frames per channel loses its tail bytes in every
//      channel at once, and the music after them is shifted.
// TA3: "No content is cut" at every admitted channel count. The row is ENABLED. WHAT THE CORE DOES with dsdBytes % N != 0
//      (stated, not hoped): the call is REFUSED with -1 and consumes nothing -- a total that does not split into whole channels cannot be assigned to any
//      channel, so it is never floored, never carried and never played; the TA2 loss otherwise would be one channel shifted against another. The multichannel COST row is a harness figure
//      (bench.py dsd-cost-live --channels N), not a gtest row.
TEST(DsdDecimatorD10, MultichannelPartialFrameTailAndTruncatingDivision) {
    const int R = 16;
    const size_t bpf = static_cast<size_t>(R / 8);
    const size_t per = 40 * bpf;
    const size_t split = 5 * bpf + 1;
    for (int N : {2, 6}) {
        SCOPED_TRACE(::testing::Message() << N << " channels");
        std::vector<std::vector<uint8_t>> ch;
        for (int c = 0; c < N; ++c) ch.push_back(RandomBytes(per, 0x51ed270bu + static_cast<uint32_t>(c * 7919 + N)));
        auto planar = [&](size_t from, size_t to) {
            std::vector<uint8_t> v;
            for (int c = 0; c < N; ++c) v.insert(v.end(), ch[static_cast<size_t>(c)].begin() + static_cast<long>(from), ch[static_cast<size_t>(c)].begin() + static_cast<long>(to));
            return v;
        };
        MultiStageDsdDecimator whole(R, N, 0), chunked(R, N, 0), strayed(R, N, 0);
        std::vector<double> yw, a, b, ys;
        const std::vector<uint8_t> all = planar(0, per), first = planar(0, split), rest = planar(split, per);
        UnitProcess(whole, all.data(), all.size(), &yw);
        UnitProcess(chunked, first.data(), first.size(), &a);
        UnitProcess(chunked, rest.data(), rest.size(), &b);
        std::vector<uint8_t> firstStray = first;
        for (int i = 0; i < N - 1; ++i) firstStray.push_back(0xA5);
        const int strayRc = UnitProcess(strayed, firstStray.data(), firstStray.size(), &ys);
        EXPECT_EQ(strayRc, -1) << "dsdBytes % numChannels != 0 must be refused, not floored";
        EXPECT_TRUE(ys.empty());
        std::vector<double> yc = a;
        yc.insert(yc.end(), b.begin(), b.end());
        EXPECT_EQ(yc.size(), yw.size()) << N << " ch: the two-call total differs from the one-call total: content was cut off in every channel (D10)";
        size_t mismatches = 0;
        for (size_t i = 0; i < std::min(yc.size(), yw.size()); ++i) if (yc[i] != yw[i]) ++mismatches;
        EXPECT_EQ(mismatches, 0u) << N << " ch: " << mismatches << " interleaved samples differ after the dropped per-channel byte (D10)";
    }
}


// ================================================================================================================
// Positive controls.
// ================================================================================================================
// TA1: Compares the generated header with this file: the rate set (name, DSD rate, output rate, ratio), the cell names and order, the kinds
//      (kClose / kLower / kHigher), every band at every rate, and kParityFloor = the VHQ figure moved by exactly the band in the cell's direction
//      (VHQ + band for lower-is-better, VHQ - band for higher-is-better, |VHQ| + band for closeness); and that every VHQ figure and cost-peer
//      figure of a held cell is finite.
// TA2: Were this control absent, a header that quietly widened a band, swapped two cells or dropped one would let an inferior decimator be judged
//      "parity": a floor that can never fail, so a regression (folded noise in the listener's audio band) ships unseen under a green suite.
// TA3: Never loosen a band to turn a row green; VHQ alone gates.
TEST(DsdDecimatorFloorsHeader, LayoutMatchesThisFile) {
    for (int r = 0; r < kRateCount; ++r) {
        SCOPED_TRACE(kRates[r].name);
        EXPECT_STREQ(df::kRates[r].name, kRates[r].name);
        EXPECT_EQ(static_cast<double>(df::kRates[r].dsdHz), kRates[r].dsdHz);
        EXPECT_EQ(df::kRates[r].outHz, kRates[r].outHz);
        EXPECT_EQ(df::kRates[r].ratio, kRates[r].ratio);
        EXPECT_EQ(df::kRates[r].dsdHz, static_cast<long>(df::kRates[r].outHz) * df::kRates[r].ratio);
        for (int c = 0; c < kCellCount; ++c) {
            const Cell cell = static_cast<Cell>(c);
            SCOPED_TRACE(df::kCellName[c]);
            EXPECT_STREQ(df::kCellName[c], kCellKey[c]) << "the header's cell order or naming differs from this file's (a swap of ALI/STOP or THDN/FLOOR)";
            EXPECT_STREQ(df::kCellUnit[c], kCellSpec[c].unit);
            const Kind mine = kCellSpec[c].kind;
            const df::Kind theirs = df::kKind[c];
            EXPECT_EQ(mine == Kind::kCloseness ? 0 : mine == Kind::kLowerBetter ? 1 : 2, static_cast<int>(theirs));
            EXPECT_DOUBLE_EQ(BandFor(cell, r), df::kBand[r][c]) << "the header's band is not the lock's";
            const double v = df::kVhq[r][c];
            ASSERT_FALSE(std::isnan(v)) << "the harness carries no VHQ figure for this cell";
            const double floor = mine == Kind::kCloseness ? std::fabs(v) + BandFor(cell, r)
                               : mine == Kind::kLowerBetter ? v + BandFor(cell, r) : v - BandFor(cell, r);
            EXPECT_NEAR(floor, df::kParityFloor[r][c], 1e-9 * std::max(1.0, std::fabs(floor)));
        }
        EXPECT_GT(df::kCostNsVhq[r], 0.0);
        EXPECT_GT(df::kCostNsFfm[r], 0.0);
    }
}

// TA1: POSITIVE CONTROL for Meets / BandFor / Shortfall, the PARITY-BAND comparator, which is the BACKSTOP stacked on the paired gate of every signal cell.
//      Takes the unit's REAL measured STOP figure at DSD64 and judges it against (a) the header's floor (VHQ + 3 dB),
//      (b) that floor moved 200 dB toward permissive, (c) moved 200 dB toward strict and (d) one dB stricter than the figure itself; and runs each comparator kind on a hand figure:
//      the verdict accepts (a) and (b), rejects (c) and (d), and each kind accepts a figure inside its band and rejects one outside it.
// TA2: Were this control absent, a comparator that could not fail would let an inferior decimator reach a listener under a green suite (a floor that
//      can never fail: a regression ships unseen), and one that could not pass would make a cure unprovable.
// TA3: Never loosen a band to turn a row green; the parity band is an absolute ceiling under the paired gate.
TEST(DsdDecimatorControls, PositiveControl_ComparatorFlipsWhenTheFloorIsMoved) {
    const double e = MeasuredFor(kD64).v[kStop];
    const double v = PeerCell(kD64, kStop);
    ASSERT_FALSE(std::isnan(e));
    ASSERT_FALSE(std::isnan(v));
    const double band = BandFor(kStop, kD64);
    EXPECT_TRUE(Meets(Kind::kLowerBetter, e, v, band)) << "the cascade's DSD64 STOP " << e << " dB must meet the real floor " << v + band;
    EXPECT_TRUE(Meets(Kind::kLowerBetter, e, v + 200.0, band)) << "a floor loosened by 200 dB must still pass";
    EXPECT_FALSE(Meets(Kind::kLowerBetter, e, v - 200.0, band)) << "a floor tightened by 200 dB must flip the verdict to failed";
    EXPECT_FALSE(Meets(Kind::kLowerBetter, e, e - band - 1.0, band)) << "a floor one dB stricter than the measured figure must fail";
    // hand figures for each kind
    EXPECT_TRUE(Meets(Kind::kCloseness, 0.0099, 0.0, 0.01));
    EXPECT_FALSE(Meets(Kind::kCloseness, 0.0101, 0.0, 0.01));
    EXPECT_TRUE(Meets(Kind::kCloseness, -0.0099, 0.0, 0.01)) << "closeness is on magnitudes";
    EXPECT_TRUE(Meets(Kind::kLowerBetter, -10.0, -10.0, 0.5));
    EXPECT_FALSE(Meets(Kind::kLowerBetter, -9.4, -10.0, 0.5));
    EXPECT_TRUE(Meets(Kind::kLowerBetter, -50.0, -10.0, 0.5)) << "better than the peer is not inferior";
    EXPECT_TRUE(Meets(Kind::kHigherBetter, 165600.0, 167600.0, 2000.0));
    EXPECT_FALSE(Meets(Kind::kHigherBetter, 165500.0, 167600.0, 2000.0));
    EXPECT_FALSE(Meets(Kind::kLowerBetter, kNaN, 0.0, 1.0)) << "an unmeasured figure never meets";
}

// TA1: POSITIVE CONTROL for the filter-cell analysis. A Kaiser-windowed sinc (beta = 30, 1025 taps, cutoff 98.2 kHz at fs = 2.8224 MHz, designed in
//      this file from the window-sinc definition) is a synthetic near-perfect decimation response for DSD64; AnalyseH reads its six cells and the parity-band
//      comparator (Meets / BandFor, the signal cells' backstop) judges PB, DC, PH, ALI and STOP against the DSD64 header floors: every one meets, with STOP and ALI more than 150 dB down.
//      (It proves the cell READER can pass; the strict fidelity verdicts themselves are RuleHolds.)
// TA2: Were this control absent, a green cure row could mean a reader that reports the best number for any input: a floor that can never fail, so a
//      cure that leaves folded noise in the listener's band would ship unseen.
// TA3: The response is derived here from first principles; no peer coefficient is used.
TEST(DsdDecimatorControls, PositiveControl_SyntheticPerfectResponsePassesEveryFilterCell) {
    const std::vector<double> h = KaiserSinc(1025, 98200.0 / 2822400.0, 30.0);
    const FilterCells c = AnalyseH(h, 8, 352800.0);
    EXPECT_LT(c.pbDevDb, 1e-6);
    EXPECT_LT(std::fabs(c.dcDb), 1e-9);
    EXPECT_LT(c.phaseDevDeg, 1e-3);
    EXPECT_LT(c.stopDb, -150.0);
    EXPECT_LT(c.aliDb, -150.0);
    EXPECT_GT(c.f3Hz, 60000.0);
    EXPECT_LT(c.f3Hz, 120000.0);
    const Cell cells[] = {kPb, kDc, kPh, kAli, kStop};
    const double vals[] = {c.pbDevDb, c.dcDb, c.phaseDevDeg, c.aliDb, c.stopDb};
    for (int i = 0; i < 5; ++i) {
        const double v = PeerCell(kD64, cells[i]);
        ASSERT_FALSE(std::isnan(v)) << kCellSpec[cells[i]].name;
        EXPECT_TRUE(Meets(kCellSpec[cells[i]].kind, vals[i], v, BandFor(cells[i], kD64)))
            << kCellSpec[cells[i]].name << ": synthetic " << vals[i] << " against floor " << v << " + band " << BandFor(cells[i], kD64);
    }
}

// TA1: POSITIVE CONTROL for the filter-cell analysis. A boxcar decimator (h = 1/R over R input bits, the crudest possible 1-bit to PCM decimation) at
//      DSD64 and at DSD256 is read by AnalyseH; its STOP and ALI exceed the header's floors by more than 100 dB and the parity-band comparator (Meets / Shortfall, the
//      signal cells' backstop) rejects both. It proves the cell READER can fail by a wide margin; the strict fidelity verdicts themselves are RuleHolds.
// TA2: Were this control absent, a reader that could not fail would leave every fidelity row able to go green on a crude filter: a floor that can never
//      fail, so audible folding in the listener's band ships unseen. (It also shows a red row is a measured shortfall.)
// TA3: The crude filter is derived here from the definition of a mean, not from any peer.
TEST(DsdDecimatorControls, PositiveControl_BoxcarDecimatorFailsStopbandByAWideMargin) {
    for (int rate : {static_cast<int>(kD64), static_cast<int>(kD256)}) {
        const int R = kRates[rate].ratio;
        const std::vector<double> h(static_cast<size_t>(R), 1.0 / R);
        const FilterCells c = AnalyseH(h, R, kRates[rate].outHz);
        for (Cell cell : {kStop, kAli}) {
            const double v = PeerCell(rate, cell);
            ASSERT_FALSE(std::isnan(v)) << kRates[rate].name;
            const double e = (cell == kStop) ? c.stopDb : c.aliDb;
            EXPECT_FALSE(Meets(Kind::kLowerBetter, e, v, BandFor(cell, rate))) << kRates[rate].name << " " << kCellSpec[cell].name << " boxcar " << e;
            EXPECT_GT(Shortfall(Kind::kLowerBetter, e, v, BandFor(cell, rate)), 100.0)
                << kRates[rate].name << " " << kCellSpec[cell].name << ": boxcar " << e << " dB against floor " << v + BandFor(cell, rate);
        }
    }
}

// TA1: POSITIVE CONTROL for the bit-flip extraction. For every rate in D, the equivalent impulse response h extracted from the PRODUCTION unit is
//      convolved with a random +-1 bit stream (y[k] = sum_m h[m] x[(k+1)R - 1 - m]) and compared with the unit's own output for 64 frames beyond the
//      seed's reach: the largest difference is below 1e-10 (the double face), and no flip response fell outside h.
// TA2: Were this control absent, a mistaken extraction (a wrong lag, a missed phase) would make every fidelity filter row speak of a filter nobody plays:
//      a floor that can never fail on the real decimator, so a regression in the response a listener's stream passes through ships unseen.
// TA3: Measurement validity: the production binary equals an LTI convolution of the design's taps to
//      1.5e-8, the float32 ulp.
TEST(DsdDecimatorControls, PositiveControl_BitFlipExtractionReproducesTheUnit) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        SCOPED_TRACE(kRates[rate].name);
        const int R = kRates[rate].ratio;
        const LagResponse lr = ExtractLagResponse(R);
        EXPECT_EQ(lr.droppedNonzero, 0);
        const size_t warm = static_cast<size_t>(lr.taps / R + 4);
        const size_t frames = warm + 64;
        const std::vector<uint8_t> in = RandomBytes(frames * static_cast<size_t>(R / 8), 0x9e3779b9u + static_cast<uint32_t>(R));
        MultiStageDsdDecimator d(R, 1, 0);
        std::vector<double> y;
        UnitProcess(d, in.data(), in.size(), &y);
        ASSERT_EQ(y.size(), frames);
        double worst = 0.0;
        for (size_t k = warm; k < frames; ++k) {
            double acc = 0.0;
            for (size_t m = 0; m < lr.h.size(); ++m) {
                const long j = static_cast<long>((k + 1) * R) - 1 - static_cast<long>(m);
                if (j < 0) break;
                const int bit = (in[static_cast<size_t>(j / 8)] >> (7 - (j % 8))) & 1;
                acc += lr.h[m] * (bit ? 1.0 : -1.0);
            }
            worst = std::max(worst, std::fabs(acc - y[k]));
        }
        EXPECT_LT(worst, 1e-10) << "the extracted response does not reproduce the unit";
    }
}

// TA1: POSITIVE CONTROL for the cost-line parse. A sample harness line `ENG_NS=55.4 VHQ_NS=47.5 FFM_NS=3.75 ENG_VHQ=1.1667 ENG_FFM=14.8` yields ENG_VHQ = 1.1667
//      and ENG_FFM = 14.8 (positive, finite), the ratio of the stated nanoseconds agrees with the stated ratios, a key absent from the line parses to NaN,
//      and a key that is only a suffix of another (`VHQ=` inside `ENG_VHQ=`) does not match.
// TA2: Were this control absent, a parse that read the wrong field (or none) would make a cost row compare a meaningless number with 1.0: a cost floor
//      that can never fail, so a decimator costlier than the peer (battery and crossfade headroom) ships unseen.
// TA3: The committed harness measures live; this binary parses its line.
TEST(DsdDecimatorControls, PositiveControl_CostLineParses) {
    const std::string line = "ENG_NS=55.4 VHQ_NS=47.5 FFM_NS=3.75 ENG_VHQ=1.1667 ENG_FFM=14.8\n";
    EXPECT_DOUBLE_EQ(ParseKey(line, "ENG_VHQ"), 1.1667);
    EXPECT_DOUBLE_EQ(ParseKey(line, "ENG_FFM"), 14.8);
    EXPECT_GT(ParseKey(line, "ENG_VHQ"), 0.0);
    EXPECT_NEAR(ParseKey(line, "ENG_NS") / ParseKey(line, "VHQ_NS"), ParseKey(line, "ENG_VHQ"), 1e-3);
    EXPECT_TRUE(std::isnan(ParseKey(line, "MISSING")));
    EXPECT_TRUE(std::isnan(ParseKey("XENG_VHQ=2.0", "ENG_VHQ")));
    EXPECT_TRUE(std::isnan(ParseKey(line, "VHQ")));
}

// TA1: POSITIVE CONTROL for multichannel. For N = 2 and 6 channels at R = 8 and R = 64, a planar N-channel MultiStageDsdDecimator(R, N, 0) is fed N DISTINCT
//      random channels; its interleaved output equals, sample for sample and bit for bit, the output of N mono MultiStageDsdDecimator(R, 1, 0) runs on
//      the same channels.
// TA2: Were this control absent, stereo and 5.1 DSD could be filtered differently from the mono figures this file measures (a channel mixed with its
//      neighbour, or decimated at the wrong stride): a floor that can never fail on any channel but the first, so a regression on the rear channels ships unseen.
// TA3: At every channel count the Engine admits, the figures measured on mono hold per channel; lane parity of the shared core.
TEST(DsdDecimatorControls, PositiveControl_PlanarMultichannelEqualsMonoRunsBitForBit) {
    for (int R : {8, 64}) {
        for (int N : {2, 6}) {
            SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N);
            const size_t bpf = static_cast<size_t>(R / 8);
            const size_t frames = 100;
            const size_t per = frames * bpf;
            std::vector<std::vector<uint8_t>> ch;
            std::vector<uint8_t> planarIn;
            for (int c = 0; c < N; ++c) {
                ch.push_back(RandomBytes(per, 0x2545f491u + static_cast<uint32_t>(c * 104729 + R)));
                planarIn.insert(planarIn.end(), ch.back().begin(), ch.back().end());
            }
            MultiStageDsdDecimator multi(R, N, 0);
            std::vector<double> y;
            UnitProcess(multi, planarIn.data(), planarIn.size(), &y);
            ASSERT_EQ(y.size(), frames * static_cast<size_t>(N));
            for (int c = 0; c < N; ++c) {
                MultiStageDsdDecimator mono(R, 1, 0);
                std::vector<double> ym;
                UnitProcess(mono, ch[static_cast<size_t>(c)].data(), per, &ym);
                ASSERT_EQ(ym.size(), frames);
                size_t bad = 0;
                for (size_t f = 0; f < frames; ++f) if (y[f * static_cast<size_t>(N) + static_cast<size_t>(c)] != ym[f]) ++bad;
                EXPECT_EQ(bad, 0u) << "channel " << c << ": " << bad << " samples differ from the mono run";
            }
        }
    }
}

// TA1: POSITIVE CONTROL for the PH reader. The synthetic symmetric Kaiser-sinc response reads a phase deviation below 1e-3 degrees; the SAME response with
//      one asymmetric tap added (0.1 at 100 taps past the centre, a non-linear-phase response) reads MORE than 1 degree.
// TA2: Were this control absent, the PH row (enabled for every rate) could never fail: a cure that broke the filter's linear phase (smearing transients
//      in the listener's audio band) would ship unseen -- a floor that can never fail.
// TA3: Held cell "phase +-1 degree over 0-20 kHz".
TEST(DsdDecimatorControls, PositiveControl_PhaseReaderSeesAnAsymmetricTap) {
    std::vector<double> h = KaiserSinc(1025, 98200.0 / 2822400.0, 30.0);
    const FilterCells sym = AnalyseH(h, 8, 352800.0);
    EXPECT_LT(sym.phaseDevDeg, 1e-3);
    h[512 + 100] += 0.1;
    const FilterCells asym = AnalyseH(h, 8, 352800.0);
    EXPECT_GT(asym.phaseDevDeg, 1.0) << "an asymmetric tap must trip the PH reader (tolerance +-1 degree)";
}

// TA1: CROSS-CHECK of the native readings against the harness. For the as-built unit, the file's native reading equals the header's recorded as-built
//      figure (kEng) within a stated tolerance: F3 at D64 and D1024 within 5 Hz; ALI and STOP at D64 and D1024 within 0.05 dB; RIP at D1024 within 0.001 dB. The two readers differ in their grid: the harness reads a bin <= 2 Hz, this file a bin of ~43-45 Hz (fs/50). On the cascade's
//      equiripple final stage a coarser grid reads a ripple peak LOW (measured at a ~170 Hz bin: STOP 0.229 dB low), so the grid is finer rather
//      than the tolerance looser; the STOP probe is allowed 0.15 dB on that one-sided grid argument. These tolerances compare two readers of ONE unit; they are NOT the
//      fidelity verdict, and the fidelity rows compare ENG with VHQ with no such allowance on ALI, STOP and the other strict cells.
// TA2: Were this control absent, the native readings that decide every fidelity row could differ from the harness's, so a row
//      would be red or green for a measurement difference and not for the decimator: a floor that can never fail, or fails falsely.
// TA3: Measurement validity: two independent readers of the same unit agree. Valid as long as the header's kEng is re-emitted with the unit;
//      it then tracks the cured unit with no edit here.
TEST(DsdDecimatorCrossCheck, NativeReadingEqualsTheHarnessAsBuiltFigures) {
    struct Probe { int rate; Cell cell; double tol; };
    const Probe probes[] = {{kD64, kF3, 5.0}, {kD1024, kF3, 5.0}, {kD64, kAli, 0.05}, {kD1024, kAli, 0.05},
                            {kD64, kStop, 0.15}, {kD1024, kStop, 0.05}, {kD1024, kPb, 0.001}};
    for (const Probe& p : probes) {
        const double native = MeasuredFor(p.rate).v[p.cell];
        const double harness = df::kEng[p.rate][static_cast<int>(p.cell)];
        EXPECT_NEAR(native, harness, p.tol) << kRates[p.rate].name << " " << kCellKey[p.cell] << ": native " << native << " against the harness " << harness;
    }
}

// TA1: POSITIVE CONTROL for the trailing partial frame and for chunking. For every ratio in D, the same random stream is fed (a) in one call and (b) in two calls split on a
//      whole-frame boundary; the totals and every sample are IDENTICAL (bitwise). At R = 8 (one byte per frame) a split at ANY byte is a frame
//      boundary, so DSD64 / DSD128 are identical for every split.
// TA2: Were this control absent, the trailing-frame equality assertion could be unable to pass, and a cure of the cut-off could never be seen to work; it also
//      proves the unit is chunk-invariant on whole frames, so a red trailing-frame row is caused by the partial frame alone (a content cut-off ships unseen
//      otherwise).
// TA3: No content is cut.
TEST(DsdDecimatorControls, PositiveControl_WholeFrameChunkingIsIdenticalToOneCall) {
    for (int R : {8, 16, 32, 64, 128}) {
        SCOPED_TRACE(::testing::Message() << "ratio " << R);
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t total = 40 * bpf;
        const std::vector<uint8_t> in = RandomBytes(total, 0x1234abcdu + static_cast<uint32_t>(R));
        for (size_t splitFrames : {size_t{5}, size_t{17}}) {
            const size_t split = (R == 8) ? splitFrames * bpf + (splitFrames % 3) : splitFrames * bpf;   // R = 8: any byte is a frame boundary
            MultiStageDsdDecimator whole(R, 1, 0), chunked(R, 1, 0);
            std::vector<double> yw, a, b;
            UnitProcess(whole, in.data(), total, &yw);
            UnitProcess(chunked, in.data(), split, &a);
            UnitProcess(chunked, in.data() + split, total - split, &b);
            std::vector<double> yc = a;
            yc.insert(yc.end(), b.begin(), b.end());
            ASSERT_EQ(yc.size(), yw.size());
            EXPECT_EQ(yc, yw);
        }
    }
}
// ================================================================================================================
// Contract: the cascade's declared behaviour (count and alignment, flush, reset, one loop, no allocation, no build on a timed thread).
// The declarations are the core's (dsd_decimator.h "TIME ORIGIN", "STREAMING", "REAL TIME") and the generated plans' (dsd_decimator_plans.generated.h).
// ================================================================================================================
namespace dp = voxmachina::dsd_decimator_plans;

// The counting allocator ("process() allocates nothing"): replaces the global operator new of THIS test binary; armed only around the calls under test.
std::atomic<long> gAllocCount{0};
std::atomic<bool> gAllocArmed{false};
std::atomic<long> gLiveBytes{0};   // live bytes obtained through operator new (every allocation carries a 16-byte size header)
std::atomic<long> gPeakBytes{0};
static void* TrackedAlloc(std::size_t n) {
    if (gAllocArmed.load(std::memory_order_relaxed)) gAllocCount.fetch_add(1, std::memory_order_relaxed);
    char* p = static_cast<char*>(std::malloc(n + 16));
    if (!p) throw std::bad_alloc();
    *reinterpret_cast<std::size_t*>(p) = n;
    const long live = gLiveBytes.fetch_add(static_cast<long>(n), std::memory_order_relaxed) + static_cast<long>(n);
    long peak = gPeakBytes.load(std::memory_order_relaxed);
    while (live > peak && !gPeakBytes.compare_exchange_weak(peak, live, std::memory_order_relaxed)) {}
    return p + 16;
}
static void TrackedFree(void* ptr) {
    if (!ptr) return;
    char* q = static_cast<char*>(ptr) - 16;
    gLiveBytes.fetch_sub(static_cast<long>(*reinterpret_cast<std::size_t*>(q)), std::memory_order_relaxed);
    std::free(q);
}
void* operator new(std::size_t n) { return TrackedAlloc(n); }
void* operator new[](std::size_t n) { return TrackedAlloc(n); }
void operator delete(void* p) noexcept { TrackedFree(p); }
void operator delete[](void* p) noexcept { TrackedFree(p); }
void operator delete(void* p, std::size_t) noexcept { TrackedFree(p); }
void operator delete[](void* p, std::size_t) noexcept { TrackedFree(p); }

namespace {

const dp::DecimatorPlan* PlanFor(int ratio) {
    for (int i = 0; i < dp::kPlanCount; ++i) if (dp::kPlans[i].ratio == ratio) return &dp::kPlans[i];
    return nullptr;
}

/** Planar chunk [from, to) of every channel's bytes. */
std::vector<uint8_t> PlanarChunk(const std::vector<std::vector<uint8_t>>& ch, size_t from, size_t to) {
    std::vector<uint8_t> v;
    for (const auto& c : ch) v.insert(v.end(), c.begin() + static_cast<long>(from), c.begin() + static_cast<long>(to));
    return v;
}

std::vector<std::vector<uint8_t>> RandomChannels(int n, size_t perChannel, uint32_t seed) {
    std::vector<std::vector<uint8_t>> ch;
    for (int c = 0; c < n; ++c) ch.push_back(RandomBytes(perChannel, seed + static_cast<uint32_t>(c) * 104729u));
    return ch;
}

struct FlushResult {
    std::vector<double> y;     // interleaved
    int calls = 0;
    bool overrun = false;      // a call returned more than maxFrames (or negative), or wrote past maxFrames
    bool finite = true;        // false when flush never returned 0
};

/** Drains flush(double*) with calls of at most maxFrames frames until it returns 0; a canary beyond the buffer's stated room is checked on every call. */
FlushResult FlushAll(MultiStageDsdDecimator& d, int maxFrames) {
    FlushResult r;
    const size_t N = static_cast<size_t>(d.numChannels());
    const size_t room = static_cast<size_t>(maxFrames) * N;
    std::vector<double> buf(room + 16, 777.0);
    for (int guard = 0; guard < 1000000; ++guard) {
        std::fill(buf.begin(), buf.end(), 777.0);
        const int n = d.flush(buf.data(), maxFrames);
        ++r.calls;
        if (n < 0 || n > maxFrames) { r.overrun = true; return r; }
        for (size_t i = room; i < buf.size(); ++i) if (buf[i] != 777.0) r.overrun = true;
        if (n == 0) return r;
        r.y.insert(r.y.end(), buf.begin(), buf.begin() + static_cast<long>(static_cast<size_t>(n) * N));
    }
    r.finite = false;
    return r;
}

}  // namespace

// TA1: For every rate in D and N = 1 and 2 channels, feeds N*R/8-byte-per-channel streams of 300 whole frames (and, where a frame spans more than one byte,
//      300 frames plus ONE byte) to the PRODUCTION cascade in one call, then drains flush(): asserts process yields exactly 300 frames, flush yields exactly
//      leadingTrimFrames() frames (plus one when a carried partial frame was completed), flush then returns 0 again, and (process + flush) minus the trim
//      equals the frames owed.
// TA2: A track's last half-window of music leaves the filter: once the caller discards the declared leading delay, N*R/8 bytes per channel give back
//      exactly N frames of audio, none missing at the end (a content cut-off) and none extra (a click or a duplicated tail). Without this test a lost or
//      doubled tail ships unseen.
// TA3: Exact count and alignment, one contract; no content is cut (the core declares the frames owed); dsd_decimator.h STREAMING.
TEST(DsdDecimatorG1Contract, CountAfterFlushIsTheFramesPlusTheDeclaredTrim) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        const size_t bpf = static_cast<size_t>(R / 8);
        for (int N : {1, 2}) {
            std::vector<size_t> extras = {0};
            if (bpf > 1) extras.push_back(1);
            for (size_t extra : extras) {
                SCOPED_TRACE(::testing::Message() << kRates[rate].name << " N " << N << " extra " << extra);
                const size_t frames = 300, per = frames * bpf + extra;
                const auto ch = RandomChannels(N, per, 0x1000u + static_cast<uint32_t>(R * 31 + N));
                const auto in = PlanarChunk(ch, 0, per);
                MultiStageDsdDecimator d(R, N, 0);
                ASSERT_TRUE(d.valid());
                std::vector<double> y;
                const int n = UnitProcess(d, in.data(), in.size(), &y);
                ASSERT_EQ(n, static_cast<int>(frames));
                const FlushResult f = FlushAll(d, 4096);
                ASSERT_FALSE(f.overrun);
                ASSERT_TRUE(f.finite);
                const size_t owed = static_cast<size_t>(d.leadingTrimFrames()) + (extra ? 1u : 0u);
                EXPECT_EQ(f.y.size() / static_cast<size_t>(N), owed);
                EXPECT_EQ(static_cast<size_t>(n) + f.y.size() / static_cast<size_t>(N) - static_cast<size_t>(d.leadingTrimFrames()), frames + (extra ? 1u : 0u));
                EXPECT_EQ(d.flush(y.data(), 4), 0) << "flush must stay at 0 once drained";
            }
        }
    }
}

// TA1: For every rate in D, builds a 0x55 background stream and the same stream with ONE bit flipped at source bit n0 (a whole number of frames in), runs
//      both through fresh cascades (process + flush), and finds the output frame of the largest |difference|: asserts it equals round(n0/R + (delayBits + 1 - R)/R)
//      (the core's TIME ORIGIN), equals n0/R + leadingTrimFrames() exactly (the peak lines up with n0/R once the trim is discarded), and that the declared
//      alignResidualFrames equals the rounding left, |.| <= 0.5.
// TA2: A transient (a click, a drum hit) lands in the output at the time it was in the recording once the declared delay is discarded: no audible
//      smear, no shift against other tracks or a following gapless track, at every sample rate.
// TA3: An impulse at input bit n0 peaks at output n0/R within the tolerance the core declares (|alignResidual| <= 0.5 frame); dsd_decimator.h TIME ORIGIN.
TEST(DsdDecimatorG1Contract, ImpulseAlignmentMatchesTheDeclaredLag) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        MultiStageDsdDecimator probe(R, 1, 0);
        ASSERT_TRUE(probe.valid());
        const int delay = probe.groupDelayBits(), trim = probe.leadingTrimFrames();
        const long n0 = (static_cast<long>(delay / R) + 50) * R;
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t totalFrames = static_cast<size_t>(n0 / R) + 4 * static_cast<size_t>(delay / R + 2);
        std::vector<uint8_t> base(totalFrames * bpf, 0x55), flipped = base;
        flipped[static_cast<size_t>(n0 / 8)] = static_cast<uint8_t>(flipped[static_cast<size_t>(n0 / 8)] ^ (1 << (7 - static_cast<int>(n0 % 8))));
        auto run = [&](const std::vector<uint8_t>& in) {
            MultiStageDsdDecimator d(R, 1, 0);
            std::vector<double> y;
            UnitProcess(d, in.data(), in.size(), &y);
            const FlushResult f = FlushAll(d, 4096);
            y.insert(y.end(), f.y.begin(), f.y.end());
            return y;
        };
        const std::vector<double> y0 = run(base), y1 = run(flipped);
        ASSERT_EQ(y0.size(), y1.size());
        size_t arg = 0;
        double best = 0.0;
        for (size_t i = 0; i < y0.size(); ++i) {
            const double dv = std::fabs(y1[i] - y0[i]);
            if (dv > best) { best = dv; arg = i; }
        }
        const double p = static_cast<double>(n0) / R + (static_cast<double>(delay) + 1.0 - R) / R;
        EXPECT_EQ(static_cast<long>(arg), std::lround(p));
        EXPECT_EQ(static_cast<long>(arg) - trim, n0 / R) << "the peak must line up with n0/R once the declared trim is discarded";
        EXPECT_NEAR(p - static_cast<double>(n0) / R - trim, probe.alignResidualFrames(), 1e-9);
        EXPECT_LE(std::fabs(probe.alignResidualFrames()), 0.5);
    }
}

// TA1: For every rate in D (stereo), feeds a 500-frame random stream, then drains flush() three ways on identical handles: one call into a large buffer,
//      repeated calls of at most 7 frames, and (at R = 8) calls of 1 frame; asserts all three outputs are identical bit for bit, each call returns no more than
//      its maxFrames and never writes past it (a canary is checked), flush finishes (finite) and then returns 0, and a flush on a fresh handle owes nothing.
// TA2: The end of a track is the same music however the player sizes its buffers: no buffer-size-dependent click, gap or repeat at the tail.
// TA3: "Flush is finite, then 0; output never exceeds maxOutputFrames"; no content is cut; dsd_decimator.h STREAMING and REAL TIME.
TEST(DsdDecimatorG1Contract, FlushIsFiniteThenZeroAndMultiCallEqualsOneCall) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t per = 500 * bpf + (bpf > 1 ? 1 : 0);
        const auto ch = RandomChannels(2, per, 0x5150u + static_cast<uint32_t>(R));
        const auto in = PlanarChunk(ch, 0, per);
        MultiStageDsdDecimator fresh(R, 2, 0);
        std::vector<double> none(64, 0.0);
        EXPECT_EQ(fresh.flush(none.data(), 8), 0) << "a handle that has accepted nothing owes nothing";
        std::vector<int> sizes = {4096, 7};
        if (R == 8) sizes.push_back(1);
        std::vector<std::vector<double>> outs;
        for (int mf : sizes) {
            MultiStageDsdDecimator d(R, 2, 0);
            std::vector<double> y;
            UnitProcess(d, in.data(), in.size(), &y);
            const FlushResult f = FlushAll(d, mf);
            ASSERT_FALSE(f.overrun) << "maxFrames " << mf;
            ASSERT_TRUE(f.finite) << "maxFrames " << mf;
            EXPECT_GT(f.y.size(), 0u);
            outs.push_back(f.y);
        }
        for (size_t i = 1; i < outs.size(); ++i) EXPECT_EQ(outs[i], outs[0]) << "multi-call flush (maxFrames " << sizes[i] << ") differs from the one-call flush";
    }
}

// TA1: For every rate in D (stereo), a used cascade (a partial-frame stream processed, flush started and left half-drained, then reset()) and a fresh cascade
//      are fed the same second stream (process + full flush); asserts the outputs are identical bit for bit, so reset() clears the history, the carried
//      remainder and the flush state.
// TA2: After a seek or a track change the music starts from silence's state, not from the last track's tail: no remnant of the previous moment leaks into
//      the first frames after the cut.
// TA3: The seek keeps the cold reset (the post-seek transient is accepted and bounded); dsd_decimator.h reset() "reseed every stage with the 0x55 background".
TEST(DsdDecimatorG1Contract, ResetEqualsAFreshHandleBitForBit) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t perA = 123 * bpf + (bpf > 1 ? 1 : 0), perB = 200 * bpf + (bpf > 1 ? 1 : 0);
        const auto A = RandomChannels(2, perA, 0xA11Eu + static_cast<uint32_t>(R));
        const auto B = RandomChannels(2, perB, 0xB0B0u + static_cast<uint32_t>(R));
        const auto inA = PlanarChunk(A, 0, perA), inB = PlanarChunk(B, 0, perB);
        MultiStageDsdDecimator used(R, 2, 0), fresh(R, 2, 0);
        std::vector<double> y, half(3 * 2 + 16, 0.0);
        UnitProcess(used, inA.data(), inA.size(), &y);
        used.flush(half.data(), 3);          // leave the flush half-drained
        used.reset();
        std::vector<double> yu, yf;
        UnitProcess(used, inB.data(), inB.size(), &yu);
        UnitProcess(fresh, inB.data(), inB.size(), &yf);
        const FlushResult fu = FlushAll(used, 4096), ff = FlushAll(fresh, 4096);
        yu.insert(yu.end(), fu.y.begin(), fu.y.end());
        yf.insert(yf.end(), ff.y.begin(), ff.y.end());
        EXPECT_EQ(yu, yf);
    }
}

// ---- the post-seek transient bound, proven per rate ---------------------------------------------------------------
// A seek is a cold reset (the 0x55 seed) onto the stream at an aligned position p. Output frame j of the reset handle is continuous play's frame p + j. Frame
// m of the cascade is the filter output whose window is the equivalentTaps source bits ending at bit (m + 1) * R - 1 (dsd_decimator.h TIME ORIGIN), so a frame j
// reaches before the reset point only while (j + 1) * R < equivalentTaps: the transient is confined to the first
//     K = ceil(equivalentTaps / R) - 1   frames  (K is read from the generated plan, never typed here).
// Declared per rate (equivalentTaps from dsd_decimator_plans.generated.h; one output frame = R source bits):
//     rate     R   equivalentTaps   K (frames)   K in ms of output
//     DSD64    8   2513            314          314 / 352800 Hz = 0.89 ms
//     DSD128   8   2513            314          314 / 705600 Hz = 0.45 ms
//     DSD256   16  5121            320          0.45 ms
//     DSD512   32  10455           326          0.46 ms
//     DSD1024  64  20843           325          0.46 ms
//     DSD2048  128 42977           335          0.47 ms
// (the test recomputes K from the plan; this table is the declaration the doctrine asks for, and the test asserts the table's K equals the recomputed one).
// MEASURED (white 1-bit stream and modulator tone, this build): past K the reset handle equals continuous play BIT FOR BIT (maxPast = 0). The far taps of the
// support are below double resolution, so the last frames inside it already agree: the true minimal K, at tolerance 0, is K minus 2 to 5 frames; at the
// 1e-6 float-rounding tolerance the transient ends at kEff = 264 .. 278 frames (<= 0.4 ms of output at 705.6 kHz / 0.78 ms at 352.8 kHz). The declared K is the
// exact analytic support, an over-bound by at most a handful of frames at zero tolerance (asserted: K - kEff0 <= 8) and by ~50-70 frames at 1e-6. The positive
// control holds the bound tight (not vacuous): the transient is real (frame 0 differs by 0.09 .. 0.5), kEff >= 1, and the zero-tolerance extent sits within 8
// frames of K.
namespace {

constexpr int kDeclaredSeekK[kRateCount] = {314, 314, 320, 326, 325, 335};

struct SeekTransientProbe {
    int kPlan = 0;            // from the plan
    int kEff = 0;             // 1 + the last frame whose |difference| exceeds the tolerance (0 when none)
    double maxPast = 0.0;     // largest |difference| over every frame j >= kPlan
    double edge = 0.0;        // |difference| at frame kPlan - 1 (the last frame inside the support)
    double firstFrame = 0.0;  // |difference| at frame 0 (the cold start itself)
    size_t compared = 0;
};

SeekTransientProbe ProbeSeekTransient(int R, const std::vector<uint8_t>& stream, double tol) {
    SeekTransientProbe r;
    const dp::DecimatorPlan* plan = PlanFor(R);
    r.kPlan = (plan->equivalentTaps + R - 1) / R - 1;
    const size_t bpf = static_cast<size_t>(R / 8);
    const size_t p = static_cast<size_t>(r.kPlan) + 100;                  // the seek target, a whole number of frames in, past one full support
    const size_t total = stream.size() / bpf;
    MultiStageDsdDecimator cont(R, 1, 0), seeker(R, 1, 0);
    std::vector<double> yc, yr, junk;
    UnitProcess(cont, stream.data(), total * bpf, &yc);
    UnitProcess(seeker, stream.data(), p * bpf, &junk);     // listen to the start of the track ...
    seeker.reset();                                         // ... then seek: the cold reset
    UnitProcess(seeker, stream.data() + p * bpf, (total - p) * bpf, &yr);
    if (yc.size() != total || yr.size() != total - p) return r;
    r.compared = yr.size();
    for (size_t j = 0; j < yr.size(); ++j) {
        const double d = std::fabs(yr[j] - yc[p + j]);
        if (j == 0) r.firstFrame = d;
        if (j + 1 == static_cast<size_t>(r.kPlan)) r.edge = d;
        if (j >= static_cast<size_t>(r.kPlan)) r.maxPast = std::max(r.maxPast, d);
        if (d > tol) r.kEff = static_cast<int>(j) + 1;
    }
    return r;
}

}  // namespace

// TA1: For every rate in D (mono), on two realistic 1-bit streams (the production DSD modulator's 1 kHz tone, and a xorshift white 1-bit stream, the
//      worst case for the seed mismatch), decimates the stream continuously on one cascade, and on a second cascade that listens to the first p frames, is
//      reset() (a seek) and is fed the stream from the aligned position p (p = K + 100 frames in). Aligns the reset output to continuous output from frame p and
//      asserts (1) K recomputed from the generated plan's equivalentTaps equals the declared table value, (2) every frame j >= K agrees within 1e-6 absolute
//      (about 8 float32 ULP at full scale; the arithmetic past the support is in fact identical), (3) the transient is real: kEff >= 1 and the cold-start frame
//      differs by more than the tolerance (the seed is exercised); kEff and the edge difference are printed per rate. Tightness is the next test.
// TA2: A seek is click-free and bounded: after the listener seeks, the first fraction of a millisecond of music may carry the filter's warm-up (the 0x55
//      background in its memory), and from then on the music is exactly what continuous play would have sounded. Without this test the reset transient could grow
//      unbounded, or a stale-history defect could leak past the declared window into the music, unseen.
// TA3: The post-seek transient is bounded and declared per rate; no content is cut; dsd_decimator.h TIME ORIGIN.
TEST(DsdDecimatorG2SeekTransient, EveryFramePastTheDeclaredKAgreesWithContinuousPlayAtEveryRate) {
    constexpr double kTol = 1e-6;
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const dp::DecimatorPlan* plan = PlanFor(R);
        ASSERT_NE(plan, nullptr);
        const size_t bpf = static_cast<size_t>(R / 8);
        const int kPlan = (plan->equivalentTaps + R - 1) / R - 1;
        ASSERT_EQ(kPlan, kDeclaredSeekK[rate]) << "the declared table (comment above) disagrees with the plan";
        const size_t frames = static_cast<size_t>(kPlan) * 2 + 400;
        std::vector<uint8_t> mod = MakeVector(rate, 0.02);
        ASSERT_GE(mod.size(), frames * bpf) << "the modulator stream is too short";
        mod.resize(frames * bpf);
        std::vector<uint8_t> wide = RandomBytes(frames * bpf, 0x5EEDu + static_cast<uint32_t>(R));
        for (int which = 0; which < 2; ++which) {
            const std::vector<uint8_t>& s = which == 0 ? mod : wide;
            SCOPED_TRACE(which == 0 ? "Shaped Bit tone" : "white 1-bit stream");
            const SeekTransientProbe pr = ProbeSeekTransient(R, s, kTol);
            ASSERT_EQ(pr.compared, frames - (static_cast<size_t>(kPlan) + 100));
            std::printf("[I5b] %-7s %-16s K=%d kEff(>1e-6)=%d first=%.3e edge(K-1)=%.3e maxPast=%.3e\n", kRates[rate].name,
                        which == 0 ? "Shaped Bit tone" : "white 1-bit", pr.kPlan, pr.kEff, pr.firstFrame, pr.edge, pr.maxPast);
            EXPECT_LE(pr.maxPast, kTol) << "a frame past K differs from continuous play";
            EXPECT_GE(pr.kEff, 1) << "no transient measured: the bound is vacuous";
            EXPECT_LE(pr.kEff, pr.kPlan) << "a frame past K differs beyond the tolerance";
            EXPECT_GT(pr.firstFrame, kTol) << "the cold start does not differ from continuous play: the seed is not exercised";
        }
    }
}

// TA1: For every rate in D, on the white 1-bit stream with a ZERO tolerance (bit-exact comparison), asserts past the declared K the reset handle equals continuous
//      play bit for bit, and that the last differing frame lies inside [K - 8, K - 1]: K is tight to within 8 frames, so the bound is not vacuous or grossly loose.
//      The zero-tolerance extent (K - gap) is printed per rate. A bound shorter than K - 8 would be refuted by the very frames this test finds differing.
// TA2: The bound the listener is promised (a sub-millisecond warm-up after a seek) is the real size of the transient, not a number picked large enough to pass.
// TA3: Positive control of the bound (a vacuous or loose bound would prove nothing).
TEST(DsdDecimatorG2SeekTransient, PositiveControl_TheDeclaredKIsTheSupportToWithinAFewFrames) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const size_t bpf = static_cast<size_t>(R / 8);
        const int kPlan = (PlanFor(R)->equivalentTaps + R - 1) / R - 1;
        const SeekTransientProbe pr0 = ProbeSeekTransient(R, RandomBytes((static_cast<size_t>(kPlan) * 2 + 400) * bpf, 0xC0DEu + static_cast<uint32_t>(R)), 0.0);
        std::printf("[I5b0] %-7s K=%d zero-tolerance extent=%d (K - %d)\n", kRates[rate].name, pr0.kPlan, pr0.kEff, pr0.kPlan - pr0.kEff);
        EXPECT_EQ(pr0.maxPast, 0.0) << "past the support the reset handle must equal continuous play bit for bit";
        EXPECT_LE(pr0.kEff, pr0.kPlan);
        EXPECT_GE(pr0.kEff, pr0.kPlan - 8) << "K over-bounds the measured transient by more than 8 frames";
    }
}

// TA1: For every rate in D (stereo), a 20000-byte-per-channel random stream is fed to two fresh cascades in the same chunks (4096 bytes per channel, then the
//      remainder); one through process() (float32) and one through processDouble(); asserts each float sample equals static_cast<float>(the double sample),
//      bit for bit.
// TA2: The float32 samples the player hands the DAC are the double-domain result the quality was proved on, rounded once: no second filter loop whose
//      behaviour was never measured.
// TA3: "One hot loop": the shipping float face is a cast of the double result; quality is measured in the double domain.
TEST(DsdDecimatorG1Contract, FloatFaceIsTheCastOfTheDoubleFace) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const size_t per = 20000;
        const auto ch = RandomChannels(2, per, 0xF10Au + static_cast<uint32_t>(R));
        MultiStageDsdDecimator dd(R, 2, 0), df32(R, 2, 0);
        size_t bad = 0, compared = 0;
        for (size_t pos = 0; pos < per; pos += 4096) {
            const size_t end = std::min(per, pos + 4096);
            const auto in = PlanarChunk(ch, pos, end);
            std::vector<double> yd;
            const int n = UnitProcess(dd, in.data(), in.size(), &yd);
            std::vector<float> yf(static_cast<size_t>(n) * 2 + 16, 0.0f);
            const int nf = df32.process(in.data(), in.size(), yf.data(), n + 8);
            ASSERT_EQ(nf, n);
            for (size_t i = 0; i < yd.size(); ++i) {
                ++compared;
                const float cast = static_cast<float>(yd[i]);
                if (std::memcmp(&cast, &yf[i], sizeof(float)) != 0) ++bad;
            }
        }
        EXPECT_GT(compared, 1000u);
        EXPECT_EQ(bad, 0u) << bad << " float samples differ from the cast of the double face";
    }
}

// TA1: For every rate in D and 1 and 6 channels, a constructed cascade is warmed with one 4096-byte-per-channel call, then process(), processDouble() and
//      flush() (float and double) run inside a window in which the replaced global operator new counts every allocation; asserts zero allocations.
// TA2: The pacing thread never waits on the allocator: no dropout or crackle from a malloc on the real-time path.
// TA3: "process() allocates nothing"; no build on a timed thread; dsd_decimator.h REAL TIME.
TEST(DsdDecimatorG1Contract, ProcessAndFlushAllocateNothing) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        for (int N : {1, 6}) {
            SCOPED_TRACE(::testing::Message() << kRates[rate].name << " N " << N);
            const auto ch = RandomChannels(N, 4096, 0xA110Cu + static_cast<uint32_t>(R * 7 + N));
            const auto in = PlanarChunk(ch, 0, 4096);
            const int cap = static_cast<int>(4096 / static_cast<size_t>(R / 8)) + 8;
            std::vector<double> yd(static_cast<size_t>(cap) * static_cast<size_t>(N));
            std::vector<float> yf(yd.size());
            std::vector<double> fd(static_cast<size_t>(N) * 64);
            std::vector<float> ffl(fd.size());
            MultiStageDsdDecimator d(R, N, 0);
            ASSERT_TRUE(d.valid());
            d.processDouble(in.data(), in.size(), yd.data(), cap);   // warm
            gAllocCount.store(0);
            gAllocArmed.store(true);
            const int a = d.process(in.data(), in.size(), yf.data(), cap);
            const int b = d.processDouble(in.data(), in.size(), yd.data(), cap);
            const int c = d.flush(fd.data(), 64);
            const int e = d.flush(ffl.data(), 64);
            gAllocArmed.store(false);
            EXPECT_EQ(gAllocCount.load(), 0) << "process / processDouble / flush allocated on the real-time path";
            EXPECT_GT(a, 0);
            EXPECT_GT(b, 0);
            EXPECT_GE(c, 0);
            EXPECT_GE(e, 0);
        }
    }
}

// TA1: For every rate in D (stereo), a 4096-byte-per-channel call is made with maxOutputFrames 5, 1 and 0 (all below the room contract) and a canary after the
//      stated room; asserts each call is REFUSED (-2, the room refusal) and writes nothing; then a call with EXACTLY the contract room (4096 / bytesPerFrame frames) succeeds, returns
//      no more than that and writes nothing past maxOutputFrames * channels.
// TA2: The player's buffer is never overrun and never half-filled with the rest dropped: no memory corruption and no silent loss from a decimator that writes
//      more than it was given room for or truncates what it cannot fit.
// TA3: "Output never exceeds maxOutputFrames"; dsd_decimator.h ROOM CONTRACT and REAL TIME.
TEST(DsdDecimatorG1Contract, OutputNeverExceedsMaxOutputFramesAndAShortRoomIsRefused) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const auto ch = RandomChannels(2, 4096, 0x0A1Eu + static_cast<uint32_t>(R));
        const auto in = PlanarChunk(ch, 0, 4096);
        for (int mf : {5, 1, 0}) {
            MultiStageDsdDecimator d(R, 2, 0);
            std::vector<double> buf(static_cast<size_t>(mf) * 2 + 32, 777.0);
            EXPECT_EQ(d.processDouble(in.data(), in.size(), buf.data(), mf), kRoomRefused) << "maxOutputFrames " << mf;
            for (size_t i = 0; i < buf.size(); ++i) ASSERT_EQ(buf[i], 777.0) << "a refused call wrote at " << i;
        }
        const int room = 4096 / (R / 8);
        MultiStageDsdDecimator d(R, 2, 0);
        std::vector<double> buf(static_cast<size_t>(room) * 2 + 32, 777.0);
        const int n = d.processDouble(in.data(), in.size(), buf.data(), room);
        EXPECT_EQ(n, room);
        for (size_t i = static_cast<size_t>(room) * 2; i < buf.size(); ++i) ASSERT_EQ(buf[i], 777.0) << "wrote past maxOutputFrames at " << i;
    }
}

// ================================================================================================================
// Room refusal, terminal flush, whole-channel bytes, null flush buffer, the rate-pair constructor, the ultrasonic-band reading.
// ================================================================================================================

// (The room refusal answers -2; every other refusal -- null, negative, bad length, dsdBytes % N, flush begun -- is -1.)
// TA1: For R in {8, 128} and N in {1, 3}, with a carried byte (R = 128 only: at R = 8 a frame is one byte and nothing can be carried) and without, let
//      need = framesFor(bytes) = floor((carry + perCh) / bytesPerFrame) (perCh = 10*bpf, or 10*bpf + bpf - 1 with a carry, so need is 10 or 11). (a) A room of
//      need - 1 -- for process() and processDouble() -- is refused: returns -2 and writes nothing (a canary survives), and a correctly sized call on THAT handle
//      then gives output bit-identical to a handle that never saw the refused call, and so does the flush. (b) A room of EXACTLY need succeeds and emits need
//      frames; no whole frame is ever carried over (the carry is the remainder, below bytesPerFrame), so the flush owes exactly the declared trim plus one if a
//      partial frame remains.
// TA2: A buffer genuinely too small for the frames the new bytes complete fails whole and loud, losing and shifting nothing: the next correctly sized call plays
//      the audio exactly as if the mistake had not happened. A player that sizes its buffer with framesFor is never refused.
// TA3: dsd_decimator.h ROOM CONTRACT (a room below framesFor(dsdBytes) returns -2 with nothing consumed and state untouched; the carry is the remainder < bytesPerFrame);
//      no content is cut.
TEST(DsdDecimatorG1Fold, UndersizedRoomIsRefusedAndLeavesStateUntouched) {
    for (int R : {8, 128}) {
        for (int N : {1, 3}) {
            for (int withCarry : {0, 1}) {
                if (withCarry && R == 8) continue;
                SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N << " carry " << withCarry);
                const size_t bpf = static_cast<size_t>(R / 8);
                const size_t carry = withCarry ? 1 : 0;
                const size_t perCh = 10 * bpf + (withCarry ? bpf - 1 : 0);
                const size_t need = (carry + perCh) / bpf;
                const auto pre = RandomChannels(N, 1, 0xC0DEu + static_cast<uint32_t>(R + N));
                const auto ch = RandomChannels(N, perCh, 0xFADEu + static_cast<uint32_t>(R * 3 + N));
                const auto preIn = PlanarChunk(pre, 0, 1), in = PlanarChunk(ch, 0, perCh);
                auto prime = [&](MultiStageDsdDecimator& d) {
                    if (!withCarry) return;
                    std::vector<double> y;
                    ASSERT_EQ(UnitProcess(d, preIn.data(), preIn.size(), &y), 0);
                };
                MultiStageDsdDecimator refused(R, N, 0), clean(R, N, 0);
                ASSERT_TRUE(refused.valid());
                prime(refused);
                prime(clean);
                ASSERT_EQ(static_cast<size_t>(refused.framesFor(in.size())), need);
                std::vector<double> canary(need * static_cast<size_t>(N) + 64, 777.0);
                std::vector<float> canaryF(canary.size(), 777.0f);
                EXPECT_EQ(refused.processDouble(in.data(), in.size(), canary.data(), static_cast<int>(need) - 1), kRoomRefused);
                EXPECT_EQ(refused.process(in.data(), in.size(), canaryF.data(), static_cast<int>(need) - 1), kRoomRefused);
                for (double v : canary) ASSERT_EQ(v, 777.0) << "a refused call wrote";
                for (float v : canaryF) ASSERT_EQ(v, 777.0f) << "a refused call wrote";
                std::vector<double> yr, yc;
                ASSERT_EQ(UnitProcess(refused, in.data(), in.size(), &yr), static_cast<int>(need));
                ASSERT_EQ(UnitProcess(clean, in.data(), in.size(), &yc), static_cast<int>(need));
                EXPECT_EQ(yr, yc) << "output after a refusal differs from a handle that never saw it";
                const FlushResult fr = FlushAll(refused, 4096), fc = FlushAll(clean, 4096);
                EXPECT_EQ(fr.y, fc.y);
                const size_t partial = ((carry + perCh) % bpf) ? 1u : 0u;
                EXPECT_EQ(fr.y.size() / static_cast<size_t>(N), static_cast<size_t>(refused.leadingTrimFrames()) + partial) << "the flush owes the trim plus a completed partial only";
                // (b) exactly the contract room succeeds
                MultiStageDsdDecimator exact(R, N, 0);
                prime(exact);
                std::vector<double> ye(need * static_cast<size_t>(N) + 64, 777.0);
                EXPECT_EQ(exact.processDouble(in.data(), in.size(), ye.data(), static_cast<int>(need)), static_cast<int>(need));
                for (size_t i = need * static_cast<size_t>(N); i < ye.size(); ++i) ASSERT_EQ(ye[i], 777.0) << "wrote past the contract room";
            }
        }
    }
}

// TA1: (a) The room sized by the core: for each of the five plan ratios (8, 16, 32, 64, 128) and N in {1, 3}, a long random stream (40000 bytes per channel)
//      is fed in random SHORT reads of 1 to 4096 bytes per channel (not multiples of bytesPerFrame), each call with room = framesFor(bytes) -- the whole
//      frames of carry + new bytes -- then the stream is flushed. Asserts: no call returns -1; every call emits exactly framesFor(bytes) frames, so the
//      carry stays below bytesPerFrame bytes (frames emitted so far == floor(bytes fed / bytesPerFrame): whole frames never accumulate); the flush owes
//      at most trim + 1 (a completed partial); and the whole output (reads, then flush) is bit-identical to a one-call feed plus flush.
// TA2: Playback does not stop dead on a short network or ring read: DsdToPcmSource sizes its room this way (framesFor), and without it a read that ends
//      mid-frame, after a carried byte, would be refused and the producer's check on the result would stop the music in the middle of a track.
// TA3: dsd_decimator.h ROOM CONTRACT and framesFor() ("a room below framesFor is -2"; the carry is the remainder < bytesPerFrame); no content is cut;
//      the seam: audio/dsd/DsdToPcmSource.kt computes the room with framesFor(dsdBytes).
TEST(DsdDecimatorG1Fold, RoomSizedByFramesForNeverRefusesUnderShortReads) {
    for (int ratioIdx = 0; ratioIdx < 5; ++ratioIdx) {
        const int R = 8 << ratioIdx;
        for (int N : {1, 3}) {
            SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N);
            const size_t bpf = static_cast<size_t>(R / 8);
            const size_t total = 40000;
            const auto ch = RandomChannels(N, total, 0x5EEDu + static_cast<uint32_t>(R * 11 + N));
            MultiStageDsdDecimator d(R, N, 0), one(R, N, 0);
            ASSERT_TRUE(d.valid());
            std::vector<double> y;
            uint32_t rng = 0x2545F491u + static_cast<uint32_t>(R);
            size_t pos = 0, fed = 0, emitted = 0;
            bool never_refused = true;
            while (pos < total) {
                rng = rng * 1664525u + 1013904223u;
                size_t len = 1 + (rng >> 8) % 4096;
                if (len > total - pos) len = total - pos;
                const auto in = PlanarChunk(ch, pos, pos + len);
                const int room = d.framesFor(in.size());
                std::vector<double> out(static_cast<size_t>(room) * static_cast<size_t>(N) + 8, 0.0);
                const int n = d.processDouble(in.data(), in.size(), out.data(), room);
                if (n < 0) { never_refused = false; break; }
                EXPECT_EQ(n, room);
                y.insert(y.end(), out.begin(), out.begin() + static_cast<long>(static_cast<size_t>(n) * static_cast<size_t>(N)));
                pos += len;
                fed += len;
                emitted += static_cast<size_t>(n);
                ASSERT_EQ(emitted, fed / bpf) << "whole frames accumulated in the carry";
            }
            ASSERT_TRUE(never_refused) << "a room sized by framesFor was refused (-2)";
            const FlushResult f = FlushAll(d, 4096);
            ASSERT_FALSE(f.overrun);
            ASSERT_TRUE(f.finite);
            EXPECT_LE(f.y.size() / static_cast<size_t>(N), static_cast<size_t>(d.leadingTrimFrames()) + 1u);
            y.insert(y.end(), f.y.begin(), f.y.end());
            std::vector<double> y1;
            const auto all = PlanarChunk(ch, 0, total);
            UnitProcess(one, all.data(), all.size(), &y1);
            const FlushResult f1 = FlushAll(one, 4096);
            y1.insert(y1.end(), f1.y.begin(), f1.y.end());
            EXPECT_EQ(y, y1) << "short reads sized by framesFor differ from a one-call feed";
        }
    }
}

// TA1: (b) TODAY'S production shape, room = perCh * 8 / ratio = floor(perCh / bytesPerFrame) only. (i) Repeated 15-byte reads at R = 128 (bytesPerFrame 16):
//      the first call carries 15 bytes and emits 0 (framesFor 0 <= room 0), the SECOND completes a frame (15 + 15 = 30 bytes: framesFor 1 > room 0) and is
//      refused; (ii) a random pattern of reads of 1 to 4096 bytes per channel at every ratio, N in {1, 3}. For every call asserts it either succeeds or
//      returns -2 (the room refusal: the room is below framesFor because the carried remainder and the new bytes complete one more frame); a -2 consumed
//      nothing and wrote nothing (the buffer is untouched), and the corrected call (the same bytes, room = framesFor) succeeds; and the whole output, retries
//      included, followed by the flush, is bit-identical to a one-call feed plus flush -- so a refusal consumed nothing and left the state untouched (any
//      byte dropped or repeated would break the equality), and every frame emitted before it is the one-call stream's. At one byte per frame (R = 8) there is
//      no remainder, so floor-only is never refused.
// TA2: This pins the seam: sizing the room by floor(perCh/bpf) alone is correct only when no carried remainder completes a frame; otherwise it is refused. It
//      is a LOUD refusal, never a cut: no byte of the music is dropped or shifted; the caller that retries with framesFor hears the audio exactly as if the
//      refusal had not happened. The production source avoids it by sizing with framesFor.
// TA3: dsd_decimator.h ROOM CONTRACT ("a room below framesFor(dsdBytes) returns -2: nothing consumed, state untouched"); no content is cut;
//      audio/dsd/DsdToPcmSource.kt (the room it computes today).
TEST(DsdDecimatorG1Fold, FloorOnlyRoomUnderRepeatedShortReadsRefusesLoudlyNeverSilently) {
    struct Case { int R; int N; bool fixed15; };
    std::vector<Case> cases = {{128, 1, true}, {128, 3, true}};
    for (int ratioIdx = 0; ratioIdx < 5; ++ratioIdx) for (int N : {1, 3}) cases.push_back({8 << ratioIdx, N, false});
    for (const Case& c : cases) {
        const int R = c.R, N = c.N;
        SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N << (c.fixed15 ? " fixed 15-byte reads" : " random reads"));
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t total = c.fixed15 ? 15 * 40 : 40000;
        const auto ch = RandomChannels(N, total, 0xF100u + static_cast<uint32_t>(R * 13 + N));
        MultiStageDsdDecimator d(R, N, 0), one(R, N, 0);
        ASSERT_TRUE(d.valid());
        std::vector<double> y;
        uint32_t rng = 0x9E3779B9u + static_cast<uint32_t>(R);
        size_t pos = 0;
        int calls = 0, refusals = 0, firstRefusal = 0;
        while (pos < total) {
            rng = rng * 1664525u + 1013904223u;
            size_t len = c.fixed15 ? 15 : 1 + (rng >> 8) % 4096;
            if (len > total - pos) len = total - pos;
            const auto in = PlanarChunk(ch, pos, pos + len);
            const int floorRoom = static_cast<int>(len * 8 / static_cast<size_t>(R));
            ++calls;
            std::vector<double> out(static_cast<size_t>(d.framesFor(in.size())) * static_cast<size_t>(N) + 8, 0.0);
            int n = d.processDouble(in.data(), in.size(), out.data(), floorRoom);
            ASSERT_TRUE(n >= 0 || n == kRoomRefused) << "a refusal on a well-formed call must be -2, got " << n;
            if (n == kRoomRefused) {
                ++refusals;
                if (!firstRefusal) firstRefusal = calls;
                for (size_t i = 0; i < out.size(); ++i) ASSERT_EQ(out[i], 0.0) << "a refused call wrote";
                n = d.processDouble(in.data(), in.size(), out.data(), d.framesFor(in.size()));
                ASSERT_GE(n, 0) << "the corrected call (room = framesFor) was refused";
            }
            y.insert(y.end(), out.begin(), out.begin() + static_cast<long>(static_cast<size_t>(n) * static_cast<size_t>(N)));
            pos += len;
        }
        if (c.fixed15) {
            EXPECT_EQ(firstRefusal, 2) << "repeated 15-byte reads at bytesPerFrame 16 must be refused on the second call (15 + 15 bytes complete a frame)";
            EXPECT_GE(refusals, 1);
        }
        if (bpf == 1) EXPECT_EQ(refusals, 0) << "at one byte per frame there is no remainder to carry";
        const FlushResult f = FlushAll(d, 4096);
        y.insert(y.end(), f.y.begin(), f.y.end());
        std::vector<double> y1;
        const auto all = PlanarChunk(ch, 0, total);
        UnitProcess(one, all.data(), all.size(), &y1);
        const FlushResult f1 = FlushAll(one, 4096);
        y1.insert(y1.end(), f1.y.begin(), f1.y.end());
        EXPECT_EQ(y, y1) << "the floor-only stream (refusals retried with framesFor) differs from a one-call feed";
    }
}

// TA1: (a) After flush() has begun -- on a handle that had input, and on a FRESH handle with perCh == 0 (a flush that owed nothing) -- process() and
//      processDouble() return -1 and flushed() is true, until reset(); after reset() a stream gives output bit-identical to a fresh handle's (process
//      + full flush), and flushed() is false. (b) dsdBytes that is not a multiple of numChannels (N = 2 and 3, one stray byte) returns -1 from process() and
//      processDouble() with nothing consumed: the next whole call equals a handle that never saw it. (c) flush(nullptr, n > 0) returns -1 for the double
//      and the float overload, flush(out, 0) and flush(nullptr, 0) return -1 and do not latch the flush.
// TA2: (a) The seed bytes a flush pads the stream with never reach the listener as music: once the track's tail has begun to leave, new audio cannot be
//      spliced after it (a click) until the player resets for the next track. (b) A byte count that does not split into whole channels cannot shift one
//      channel against another. (c) A null output buffer from the player is refused, not written through.
// TA3: dsd_decimator.h STREAMING ("FLUSH IS TERMINAL UNTIL reset()"), ROOM CONTRACT (dsdBytes a multiple of numChannels, else -1) and flush(); no content is cut.
TEST(DsdDecimatorG1Fold, FlushIsTerminalUntilResetWholeChannelBytesAndNullFlushBuffer) {
    for (int R : {8, 16, 128}) {
        for (int N : {1, 3}) {
            SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N);
            const size_t bpf = static_cast<size_t>(R / 8);
            const size_t per = 40 * bpf;
            const auto ch = RandomChannels(N, per, 0x7E5Eu + static_cast<uint32_t>(R * 5 + N));
            const auto in = PlanarChunk(ch, 0, per);
            std::vector<double> buf(static_cast<size_t>(64) * static_cast<size_t>(N) + 64, 0.0);
            std::vector<float> bufF(buf.size(), 0.0f);
            // (a) with input
            {
                MultiStageDsdDecimator d(R, N, 0);
                std::vector<double> y;
                ASSERT_EQ(UnitProcess(d, in.data(), in.size(), &y), 40);
                EXPECT_FALSE(d.flushed());
                d.flush(buf.data(), 1);
                EXPECT_TRUE(d.flushed());
                EXPECT_EQ(d.processDouble(in.data(), in.size(), buf.data(), 64), -1);
                EXPECT_EQ(d.process(in.data(), in.size(), bufF.data(), 64), -1);
                d.reset();
                EXPECT_FALSE(d.flushed());
                MultiStageDsdDecimator fresh(R, N, 0);
                std::vector<double> yd, yf;
                UnitProcess(d, in.data(), in.size(), &yd);
                UnitProcess(fresh, in.data(), in.size(), &yf);
                const FlushResult fd = FlushAll(d, 4096), ff = FlushAll(fresh, 4096);
                yd.insert(yd.end(), fd.y.begin(), fd.y.end());
                yf.insert(yf.end(), ff.y.begin(), ff.y.end());
                EXPECT_EQ(yd, yf) << "after reset the handle must equal a fresh one";
            }
            // (a) perCh == 0: a flush that owed nothing is still terminal
            {
                MultiStageDsdDecimator d(R, N, 0);
                EXPECT_EQ(d.flush(buf.data(), 8), 0);
                EXPECT_TRUE(d.flushed());
                EXPECT_EQ(d.processDouble(in.data(), in.size(), buf.data(), 64), -1);
                d.reset();
                MultiStageDsdDecimator fresh(R, N, 0);
                std::vector<double> yd, yf;
                UnitProcess(d, in.data(), in.size(), &yd);
                UnitProcess(fresh, in.data(), in.size(), &yf);
                EXPECT_EQ(yd, yf);
            }
            // (b) dsdBytes % N != 0
            if (N > 1) {
                MultiStageDsdDecimator d(R, N, 0), fresh(R, N, 0);
                std::vector<uint8_t> odd = in;
                odd.push_back(0xA5);
                EXPECT_EQ(d.processDouble(odd.data(), odd.size(), buf.data(), 64), -1);
                EXPECT_EQ(d.process(odd.data(), odd.size(), bufF.data(), 64), -1);
                std::vector<double> yd, yf;
                UnitProcess(d, in.data(), in.size(), &yd);
                UnitProcess(fresh, in.data(), in.size(), &yf);
                EXPECT_EQ(yd, yf) << "a refused odd-length call must leave the state untouched";
            }
            // (c) null flush buffer
            {
                MultiStageDsdDecimator d(R, N, 0);
                std::vector<double> y;
                UnitProcess(d, in.data(), in.size(), &y);
                EXPECT_EQ(d.flush(static_cast<double*>(nullptr), 4), -1);
                EXPECT_EQ(d.flush(static_cast<float*>(nullptr), 4), -1);
                EXPECT_EQ(d.flush(static_cast<double*>(nullptr), 0), -1) << "flush(out, 0) is refused";
                EXPECT_EQ(d.flush(buf.data(), 0), -1);
                EXPECT_FALSE(d.flushed()) << "a refused zero-room flush must not latch the flush";
            }
        }
    }
}

// TA1: The rate-pair constructor MultiStageDsdDecimator(ForRates, dsdHz, outHz, N): every (dsdHz, outHz) of the six rows of D constructs valid with the
//      row's ratio; pairs outside D are refused with Refusal::kRatePair -- DSD64 -> 44100 (ratio 64, but a plan designed for 705.6 kHz), DSD64 -> 705600
//      (ratio 4), DSD128 -> 352800 (ratio 16), DSD256 -> 352800 (ratio 32), DSD512 -> 352800, DSD1024 -> 44100, DSD2048 -> 44100, zero and negative
//      rates; a valid pair with 0 channels -> kChannels. The legacy ratio constructor still serves each production ratio (8, 16, 32, 64, 128), and the
//      same ratio-8 plan serves both DSD64 and DSD128.
// TA2: A DAC at a rate the Engine has no designed filter for is refused up front, not served a filter designed for another rate (DSD64 played to 44.1 kHz
//      with a 705.6 kHz filter would have the wrong transition band and an unproven stopband).
// TA3: dsd_decimator.h kRatePair; outside D a rate is refused, never designed at runtime, and no surface claims parity.
TEST(DsdDecimatorG1Fold, RatePairConstructorServesDAndRefusesTheRest) {
    using Ref = MultiStageDsdDecimator::Refusal;
    for (int rate = 0; rate < kRateCount; ++rate) {
        MultiStageDsdDecimator d(MultiStageDsdDecimator::ForRates{}, static_cast<int>(kRates[rate].dsdHz), kRates[rate].outHz, 2);
        EXPECT_TRUE(d.valid()) << kRates[rate].name;
        EXPECT_EQ(d.totalRatio(), kRates[rate].ratio) << kRates[rate].name;
    }
    struct Bad { int dsd, out; };
    const Bad bads[] = {{2822400, 44100}, {2822400, 705600}, {5644800, 352800}, {11289600, 352800}, {22579200, 352800},
                        {45158400, 44100}, {90316800, 44100}, {0, 352800}, {2822400, 0}, {-2822400, 352800}, {2822400, -352800}, {2822401, 352800}};
    for (const Bad& b : bads) {
        MultiStageDsdDecimator d(MultiStageDsdDecimator::ForRates{}, b.dsd, b.out, 2);
        EXPECT_FALSE(d.valid()) << b.dsd << " -> " << b.out;
        EXPECT_EQ(d.refusal(), Ref::kRatePair) << b.dsd << " -> " << b.out;
    }
    {
        MultiStageDsdDecimator d(MultiStageDsdDecimator::ForRates{}, 2822400, 352800, 0);
        EXPECT_FALSE(d.valid());
        EXPECT_EQ(d.refusal(), Ref::kChannels);
    }
    for (int ratio : {8, 16, 32, 64, 128}) {
        MultiStageDsdDecimator d(ratio, 2, 0);
        EXPECT_TRUE(d.valid()) << "legacy ratio " << ratio;
    }
    MultiStageDsdDecimator a(MultiStageDsdDecimator::ForRates{}, 2822400, 352800, 1), b2(MultiStageDsdDecimator::ForRates{}, 5644800, 705600, 1);
    EXPECT_EQ(a.filterTaps(), b2.filterTaps()) << "DSD64 and DSD128 share the one ratio-8 plan";
}

// TA1: A native reading of the cascade's peak deviation over the ultrasonic band 20 kHz .. 0.45 fout, in dB re DC: max(|dB(max |H|)|, |dB(min |H|)|) over
//      the FFT bins of the band PLUS the two band edges evaluated exactly by a direct DFT of the extracted equivalent response; asserted equal, at every
//      rate in D, to the harness's informational ULT_DEV for the ENG unit (tools/resampler_bench/baseline/dsd_quality.json) within 0.15 dB.
//      TOLERANCE, numerical argument: the harness reads a bin <= 2 Hz; this reader a bin of ~43-45 Hz (fs/50). The band edges are evaluated exactly, so the
//      difference left is the sampling of the response's interior ripple peaks on the coarser grid: the response is a smooth cascade whose interior
//      ripple amplitude is a fraction of a dB, and a grid of spacing df below a ripple of period P loses at most 1 - cos(pi df / P) of the peak, i.e. <= ~0.1 dB
//      at the STOP grid already measured (0.0995 dB); 0.15 dB is that bound with margin, one-sided (native <= harness). It is the HELD cell's reader: the peak flatness is
//      held at +-0.01 dB by DsdDecimatorI1UltraFlatness; this test pins that the native reading equals the harness's.
// TA2: Without this reading the bypass-regime band a DAC receives directly could change unseen between the harness and the host suite: the figure the
//      reader is asked to judge would not be the figure the Engine's own host binary reproduces.
// TA3: The 20 kHz-0.45 fout band is the bypass regime's (informational, never gating); measurement validity.
TEST(DsdDecimatorFold, UltrasonicBandPeakDeviationEqualsTheHarnessReading) {
    const std::string text = ReadAll(RepoRoot() + "/tools/resampler_bench/baseline/dsd_quality.json");
    ASSERT_FALSE(text.empty());
    const size_t figs = text.find("\"figs\"");
    ASSERT_NE(figs, std::string::npos);
    for (int rate = 0; rate < kRateCount; ++rate) {
        SCOPED_TRACE(kRates[rate].name);
        const size_t r = text.find(std::string("\"") + kRates[rate].name + "\"", figs);
        ASSERT_NE(r, std::string::npos);
        const size_t eng = text.find("\"ENG\"", r);
        ASSERT_NE(eng, std::string::npos);
        const size_t u = text.find("\"ULT_DEV\"", eng);
        ASSERT_NE(u, std::string::npos) << "the harness has no ULT_DEV readout";
        const double harness = std::strtod(text.c_str() + text.find(':', u) + 1, nullptr);
        const LagResponse lr = ExtractLagResponse(kRates[rate].ratio);
        const FilterCells fc = AnalyseH(lr.h, kRates[rate].ratio, kRates[rate].outHz);
        std::printf("[bench] %s ULT_DEV native %.4f dB, harness %.4f dB\n", kRates[rate].name, fc.ultDevDb, harness);
        EXPECT_NEAR(fc.ultDevDb, harness, 0.15);
    }
}


// TA1: For every rate in D at 1 and 6 channels, memoryBytes() is reported (printed with a [bench] prefix), asserted <= the 1 MiB per-handle ceiling
//      (kMemoryCeilingBytes), and asserted equal to the plan's declared tableBytes + channels * stateBytesPerChannel + scratchBytes.
// TA2: A prewarm that holds two handles (and a crossfade that holds two branches) stays within a bounded, declared memory: no out-of-memory kill of the
//      player on a small device from a decimator that grows with the rate.
// TA3: "Each handle's tables plus history stay under a per-handle memory ceiling ... sized for the prewarm pair"; 1 MiB per handle.
TEST(DsdDecimatorG1Contract, PerHandleMemoryIsReportedAndUnderTheCeiling) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        const dp::DecimatorPlan* plan = PlanFor(R);
        ASSERT_NE(plan, nullptr);
        for (int N : {1, 6}) {
            SCOPED_TRACE(::testing::Message() << kRates[rate].name << " N " << N);
            MultiStageDsdDecimator d(R, N, 0);
            ASSERT_TRUE(d.valid());
            std::printf("[bench] %s x%d: memoryBytes %zu (tables %zu, state/ch %zu, scratch %zu) of %d\n", kRates[rate].name, N, d.memoryBytes(), d.tableBytes(),
                        d.stateBytesPerChannel(), d.scratchBytes(), dp::kMemoryCeilingBytes);
            EXPECT_GT(d.memoryBytes(), 0u);
            EXPECT_LE(d.memoryBytes(), static_cast<size_t>(dp::kMemoryCeilingBytes));
            EXPECT_EQ(d.memoryBytes(), static_cast<size_t>(plan->tableBytes) + static_cast<size_t>(N) * static_cast<size_t>(plan->stateBytesPerChannel) +
                                           static_cast<size_t>(plan->scratchBytes));
        }
    }
}

// TA1: For every plan (the five ratios) at 1 and 6 channels, the counting operator new (every allocation carries a size header; live and peak bytes are tracked)
//      measures the construction's TRANSIENT PEAK -- the bytes live above the baseline at the highest point while the constructor builds its tables -- and asserts it
//      is <= the 1 MiB per-handle ceiling (kMemoryCeilingBytes), is not below the finished handle's resident bytes (memoryBytes()), and is printed with a [bench] prefix.
//      DECLARED-vs-MEASURED: the plan header declares tableBuildTransientBytes (the temporaries above the finished tables); the measured peak must equal max(resident total, tables + tableBuildTransientBytes) within 8 KiB. That is the core's own definition (dsd_decimator.h: the ceiling is checked against max(build peak, resident total); the build holds the finished tables, one temporary byte-group table and the coefficient copy cq; cq is local to the table-build block and freed before the state and scratch are allocated, and it is counted in the declared transient; measured, the peak does not grow with the channel count while the build dominates; the largest declared peak is 448,984 bytes, at ratio 64); the 8 KiB slack covers small vectors and the counting new's headers.
// TA2: Opening a track (and the prewarm that builds a second handle while the first plays) never needs more memory than the ceiling promises: no out-of-memory kill
//      of the player in the one moment the build holds a temporary table beside the finished ones.
// TA3: "Each handle's tables plus history stay under a per-handle memory ceiling" (the ceiling is checked against the build's transient peak as well as the
//      resident total, dsd_decimator.h); no build on a timed thread (the peak is a construction-time cost).
TEST(DsdDecimatorG1Contract, ConstructionTransientPeakIsWithinTheCeiling) {
    for (int i = 0; i < dp::kPlanCount; ++i) {
        const dp::DecimatorPlan& p = dp::kPlans[i];
        for (int N : {1, 6}) {
            SCOPED_TRACE(::testing::Message() << "ratio " << p.ratio << " N " << N);
            const long baseline = gLiveBytes.load();
            gPeakBytes.store(baseline);
            long peak = 0;
            {
                MultiStageDsdDecimator d(p.ratio, N, 0);
                peak = gPeakBytes.load() - baseline;
                ASSERT_TRUE(d.valid());
                EXPECT_GE(peak, static_cast<long>(d.memoryBytes()) - 4096) << "the measured peak is below the resident bytes";
            }
            std::printf("[bench] ratio %d x%d: measured construction peak %ld bytes of %d\n", p.ratio, N, peak, dp::kMemoryCeilingBytes);
            EXPECT_LE(peak, static_cast<long>(dp::kMemoryCeilingBytes)) << "the construction's transient peak exceeds the ceiling";
            const long resident = static_cast<long>(p.tableBytes) + static_cast<long>(N) * static_cast<long>(p.stateBytesPerChannel) + static_cast<long>(p.scratchBytes);
            const long duringBuild = static_cast<long>(p.tableBytes) + static_cast<long>(p.tableBuildTransientBytes);
            const long declaredPeak = std::max(resident, duringBuild);
            std::printf("[bench] ratio %d x%d: declared peak max(resident %ld, build %ld) = %ld\n", p.ratio, N, resident, duringBuild, declaredPeak);
            EXPECT_NEAR(static_cast<double>(peak), static_cast<double>(declaredPeak), 8192.0) << "the declared build peak differs from the measured one";
        }
    }
}

// TA1: Constructs handles that must be REFUSED and asserts valid() is false with the typed reason: a ratio with no plan (4, 24, 256, 0, -8) -> kRatio; a
//      non-zero filterTaps -> kFilterTaps; channels 0 and 1025 -> kChannels; and, for every plan, the largest channel count whose memory fits the ceiling is
//      valid while one more is refused with kMemory. A refused handle's process() and flush() return -1.
// TA2: A request the Engine cannot honour (a rate it has no filter for, a memory the device cannot spare) is refused up front and truthfully: never a
//      silently wrong filter, never an out-of-memory crash mid-track.
// TA3: Beyond the ceiling a rate is refused at admission; outside D a rate is refused, never designed at runtime; no runtime design (there is no filterTaps override).
TEST(DsdDecimatorG1Contract, RefusalsAreTypedAndTheCeilingIsExact) {
    using Ref = MultiStageDsdDecimator::Refusal;
    for (int bad : {4, 24, 256, 0, -8}) {
        MultiStageDsdDecimator d(bad, 1, 0);
        EXPECT_FALSE(d.valid()) << "ratio " << bad;
        EXPECT_EQ(d.refusal(), Ref::kRatio) << "ratio " << bad;
    }
    {
        MultiStageDsdDecimator d(16, 1, 256);
        EXPECT_FALSE(d.valid());
        EXPECT_EQ(d.refusal(), Ref::kFilterTaps);
    }
    for (int bad : {0, 1025}) {
        MultiStageDsdDecimator d(16, bad, 0);
        EXPECT_FALSE(d.valid()) << "channels " << bad;
        EXPECT_EQ(d.refusal(), Ref::kChannels) << "channels " << bad;
        std::vector<uint8_t> in(64, 0x55);
        std::vector<float> out(64);
        std::vector<double> outd(64);
        EXPECT_EQ(d.process(in.data(), in.size(), out.data(), 8), -1);
        EXPECT_EQ(d.flush(outd.data(), 8), -1);
    }
    for (int i = 0; i < dp::kPlanCount; ++i) {
        const dp::DecimatorPlan& p = dp::kPlans[i];
        SCOPED_TRACE(::testing::Message() << "ratio " << p.ratio);
        const int maxCh = (dp::kMemoryCeilingBytes - p.tableBytes - p.scratchBytes) / p.stateBytesPerChannel;
        ASSERT_GE(maxCh, 6);
        ASSERT_LE(maxCh + 1, 1024) << "the ceiling must bind before the channel limit for this check";
        MultiStageDsdDecimator fits(p.ratio, maxCh, 0), over(p.ratio, maxCh + 1, 0);
        EXPECT_TRUE(fits.valid()) << "channels " << maxCh;
        EXPECT_FALSE(over.valid()) << "channels " << maxCh + 1;
        EXPECT_EQ(over.refusal(), Ref::kMemory);
    }
}

// TA1: For every plan, asserts the core's own figures equal the generated plan's declared figures (stageCount, filterTaps = equivalentTaps, groupDelayBits =
//      delayBits, groupDelayBits / ratio = delayFrames, leadingTrimFrames, alignResidualFrames), and that the equivalent impulse response MEASURED by bit flips
//      has its largest |h| at lag delayBits, is symmetric about it (linear phase: the largest asymmetry below 1e-12 of the peak) and has no nonzero lag
//      beyond equivalentTaps.
// TA2: The group delay a player trims, the memory it budgets and the "linear phase" the Engine states about its decimator are the filter a listener's
//      stream passes through; a declared figure that disagreed with the built one would misalign every gapless join by a frame.
// TA3: Every displayed decimator figure is tied by test to the generated constants; the time origin is defined by the core; the plans are generated, not designed at runtime.
TEST(DsdDecimatorG1Contract, DeclaredFiguresAreTheBuiltCoresAndTheMeasuredResponse) {
    for (int i = 0; i < dp::kPlanCount; ++i) {
        const dp::DecimatorPlan& p = dp::kPlans[i];
        SCOPED_TRACE(::testing::Message() << "ratio " << p.ratio);
        MultiStageDsdDecimator d(p.ratio, 1, 0);
        ASSERT_TRUE(d.valid());
        EXPECT_EQ(d.stageCount(), p.stageCount);
        EXPECT_EQ(d.filterTaps(), p.equivalentTaps);
        EXPECT_EQ(d.groupDelayBits(), p.delayBits);
        EXPECT_DOUBLE_EQ(static_cast<double>(d.groupDelayBits()) / p.ratio, p.delayFrames);   // the output-frame delay is derived (bits / ratio, exact); the core does not export it
        EXPECT_EQ(d.leadingTrimFrames(), p.leadingTrimFrames);
        EXPECT_DOUBLE_EQ(d.alignResidualFrames(), p.alignResidualFrames);
        const LagResponse lr = ExtractLagResponse(p.ratio);
        EXPECT_EQ(lr.droppedNonzero, 0);
        size_t peak = 0, last = 0;
        double pk = 0.0;
        for (size_t m = 0; m < lr.h.size(); ++m) {
            if (std::fabs(lr.h[m]) > pk) { pk = std::fabs(lr.h[m]); peak = m; }
            if (lr.h[m] != 0.0) last = m;
        }
        EXPECT_EQ(static_cast<int>(peak), p.delayBits);
        EXPECT_LT(static_cast<int>(last), p.equivalentTaps);
        double asym = 0.0;
        for (int k = 1; k <= p.delayBits && static_cast<size_t>(p.delayBits + k) < lr.h.size(); ++k) {
            asym = std::max(asym, std::fabs(lr.h[static_cast<size_t>(p.delayBits - k)] - lr.h[static_cast<size_t>(p.delayBits + k)]));
        }
        EXPECT_LT(asym, 1e-12 * pk) << "the equivalent response is not symmetric about the declared group delay";
    }
}

// TA1: `python -I tools/dsd_filter_design.py --check-decimator-plans app/src/main/cpp/dsd_decimator_plans.generated.h` regenerates the plans in memory and
//      byte-compares them with the committed header: exit 0; and the same command with an unreadable header path exits NONZERO (positive control).
//      The plan taps are frozen in the generator's record, so `--check-decimator-plans` verifies record -> header on stdlib python alone;
//      the check designs nothing (the separate `--redesign-decimator-plans` scipy path is never run by a
//      test): emit and check read tools/dsd_decimator_plan_record.json. PRECONDITION named on failure: the
//      record file exists.
// TA2: The filter a listener's DSD plays through is the filter the Engine's own design tool produced and the tests measured; a hand-edited coefficient or a
//      header that no longer matches the frozen record would play a filter nobody designed.
// TA3: Design constants are generated (`--check-tables` as a gtest); no runtime design on any session path; the design is the Engine's own tool's.
TEST(DsdDecimatorFence, DecimatorPlansHeaderIsTheGeneratorEmission) {
    const std::string script = RepoRoot() + "/tools/dsd_filter_design.py";
    const std::string header = CppDir() + "/dsd_decimator_plans.generated.h";
    const std::string record = RepoRoot() + "/tools/dsd_decimator_plan_record.json";
    ASSERT_TRUE(FileExists(record)) << "PRECONDITION: the frozen plan record is missing: " << record;
    ASSERT_TRUE(FileExists(script)) << script;
    ASSERT_TRUE(FileExists(header)) << header;
    EXPECT_EQ(RunShell(Py() + "\"" + script + "\" --check-decimator-plans \"" + header + "\""), 0) << "the committed plans header differs from the generator's frozen record";
    EXPECT_NE(RunShell(Py() + "\"" + script + "\" --check-decimator-plans \"" + RepoRoot() + "/no_such_plans_header_for_the_positive_control.h\""), 0)
        << "POSITIVE CONTROL: a missing check target must fail the command";
}

// ================================================================================================================
// Adversarial properties: randomised state-machine, exhaustive residue and channel-isolation sweeps, adapted from external probes. Every test here is ENABLED. The room and carry refusals carry -2; every other refusal stays -1.
// ================================================================================================================
namespace {

constexpr int kFive[5] = {8, 16, 32, 64, 128};

/** The one-call stream: the data, then 0x55 pad, through a (reset) handle, for ceil(B / bpf) + trim frames. Empty on a core failure. */
std::vector<double> ReferenceStream(MultiStageDsdDecimator& h, const std::vector<std::vector<uint8_t>>& ch, size_t B) {
    const int N = h.numChannels();
    const size_t bpf = static_cast<size_t>(h.dsdBytesPerOutputFrame());
    h.reset();
    const size_t frames = (B + bpf - 1) / bpf + static_cast<size_t>(h.leadingTrimFrames());
    const size_t per = frames * bpf;
    std::vector<uint8_t> in(per * static_cast<size_t>(N), 0x55);
    for (int c = 0; c < N; ++c) if (B) std::memcpy(in.data() + static_cast<size_t>(c) * per, ch[static_cast<size_t>(c)].data(), B);
    std::vector<double> out(frames * static_cast<size_t>(N), 0.0);
    const int r = h.processDouble(in.data(), in.size(), out.data(), static_cast<int>(frames));
    if (r != static_cast<int>(frames)) out.clear();
    return out;
}

/** A long-double direct convolution of ONE channel through the generated plan (stage 1: the Q58 taps over the +-1 bits, MSB first, a 0x55 history; stages
 *  2..: the double taps), with `padBytes` of 0x55 appended: the independent reference of the cascade's arithmetic. */
std::vector<long double> RefChannel(int ratio, const std::vector<uint8_t>& data, size_t padBytes) {
    const dp::DecimatorPlan& P = *PlanFor(ratio);
    std::vector<int> bits;
    for (int i = 0; i < P.lutGroups + 8; ++i) for (int b = 0; b < 8; ++b) bits.push_back(((0x55 >> (7 - b)) & 1) ? 1 : -1);
    const size_t base = bits.size();
    std::vector<uint8_t> all = data;
    for (size_t i = 0; i < padBytes; ++i) all.push_back(0x55);
    for (uint8_t by : all) for (int b = 0; b < 8; ++b) bits.push_back(((by >> (7 - b)) & 1) ? 1 : -1);
    const size_t nbits = all.size() * 8;
    const int r1 = P.stageRatio[0], n1 = P.stageTaps[0];
    const size_t nout1 = nbits / static_cast<size_t>(r1);
    std::vector<long double> x(nout1);
    const long double scale = static_cast<long double>(1ULL << dp::kStage1FracBits);
    for (size_t j = 0; j < nout1; ++j) {
        long double s = 0;
        const long long end = static_cast<long long>(base) + static_cast<long long>((j + 1) * static_cast<size_t>(r1)) - 1;
        for (int k = 0; k < n1; ++k) s += (static_cast<long double>(P.stage1Q[n1 - 1 - k]) / scale) * bits[static_cast<size_t>(end - k)];
        x[j] = s;
    }
    for (int s = 1; s < P.stageCount; ++s) {
        const int r = P.stageRatio[s], n = P.stageTaps[s];
        const double* h = P.stageH[s];
        std::vector<long double> xe(static_cast<size_t>(n - 1), 0.0L);
        xe.insert(xe.end(), x.begin(), x.end());
        const size_t no = x.size() / static_cast<size_t>(r);
        std::vector<long double> y(no);
        for (size_t m = 0; m < no; ++m) {
            long double a = 0;
            const size_t st = (m + 1) * static_cast<size_t>(r) - 1;
            for (int t = 0; t < n; ++t) a += static_cast<long double>(h[t]) * xe[st + static_cast<size_t>(t)];
            y[m] = a;
        }
        x = y;
    }
    return x;
}

}  // namespace

// TA1: (a) A randomised STATE MACHINE, fixed seeds 1..3, 40 iterations each, over all five ratios and N in {1, 2, 3}: a random stream of 0 to ~12000 bytes per
//      channel is fed in random chunks (some empty, some not multiples of bytesPerFrame, some whole frames) with four room modes -- floor(chunk/bpf),
//      framesFor, floor + 0..2 (generous), and a random mix; a refused call (which must answer exactly -2: the room and carry refusals) is retried with room =
//      framesFor and must then succeed; the stream is then flushed with random caps (cap 0 must answer -1 and not latch the flush) until 0; after the flush
//      process returns -1. Asserts every call's frames <= min(room, framesFor), nothing is written past the frames returned, and the concatenated output
//      (calls, retries, flush) is BIT-IDENTICAL to one call over the data plus 0x55 pad, ceil(B / bpf) + trim frames.
// TA2: However a player slices a track -- short reads, odd lengths, a buffer one frame generous or one short, a flush asked for in tiny pieces -- the audio
//      that reaches the DAC is the same samples: no click, no gap, no repeated or dropped frame at any chunk edge or at the end of the track.
// TA3: dsd_decimator.h STREAMING, ROOM CONTRACT (-2 for a room below framesFor(dsdBytes); -1 for every other refusal), and
//      flush (flush(out, 0) is -1); no content is cut.
TEST(DsdDecimatorAdversarial, RandomisedStateMachineEqualsOneCallPlusPad) {
    for (unsigned seed = 1; seed <= 3; ++seed) {
        std::mt19937_64 rng(seed);
        long calls = 0, refusals = 0;
        for (int it = 0; it < 40; ++it) {
            const int R = kFive[rng() % 5];
            const int N = 1 + static_cast<int>(rng() % 3);
            const size_t bpf = static_cast<size_t>(R / 8);
            size_t B = rng() % 12000 + (rng() % 4 == 0 ? 0 : 1);
            if (rng() % 8 == 0) B = rng() % 40;
            if (B == 0) B = 1;   // a handle that accepted nothing owes nothing: the empty stream has no one-call reference
            SCOPED_TRACE(::testing::Message() << "seed " << seed << " it " << it << " R " << R << " N " << N << " B " << B);
            std::vector<std::vector<uint8_t>> ch(static_cast<size_t>(N), std::vector<uint8_t>(B));
            for (auto& v : ch) for (auto& b : v) b = static_cast<uint8_t>(rng());
            MultiStageDsdDecimator d(R, N, 0), refH(R, N, 0);
            ASSERT_TRUE(d.valid());
            const std::vector<double> ref = ReferenceStream(refH, ch, B);
            ASSERT_FALSE(ref.empty());
            std::vector<double> got;
            size_t pos = 0;
            const int mode = static_cast<int>(rng() % 4);
            while (pos < B) {
                size_t chunk = std::min<size_t>(B - pos, (rng() % 3 == 0) ? rng() % 40 : rng() % 3000);
                if (rng() % 5 == 0) chunk = std::min<size_t>(B - pos, bpf * (rng() % 5));
                std::vector<uint8_t> in(chunk * static_cast<size_t>(N));
                for (int c = 0; c < N; ++c) if (chunk) std::memcpy(in.data() + static_cast<size_t>(c) * chunk, ch[static_cast<size_t>(c)].data() + pos, chunk);
                const int fl = static_cast<int>(chunk / bpf);
                int room;
                switch (mode) {
                    case 0: room = fl; break;
                    case 1: room = d.framesFor(in.size()); break;
                    case 2: room = fl + static_cast<int>(rng() % 3); break;
                    default: room = (rng() % 4 == 0) ? fl : d.framesFor(in.size());
                }
                const int avail = d.framesFor(in.size());
                std::vector<double> out(static_cast<size_t>(std::max(room, 1)) * static_cast<size_t>(N), -777.0);
                ++calls;
                int r = d.processDouble(in.data(), in.size(), out.data(), room);
                for (size_t i = static_cast<size_t>(std::max(r, 0)) * static_cast<size_t>(N); i < out.size(); ++i) ASSERT_EQ(out[i], -777.0) << "wrote beyond the frames returned";
                if (r < 0) {
                    ++refusals;
                    ASSERT_EQ(r, kRoomRefused) << "a room/carry refusal must answer -2";
                    room = d.framesFor(in.size());
                    out.assign(static_cast<size_t>(std::max(room, 1)) * static_cast<size_t>(N), -777.0);
                    r = d.processDouble(in.data(), in.size(), out.data(), room);
                    ASSERT_EQ(r, room) << "the retry with room = framesFor must succeed";
                }
                ASSERT_LE(r, std::min(room, avail));
                got.insert(got.end(), out.begin(), out.begin() + static_cast<long>(static_cast<size_t>(r) * static_cast<size_t>(N)));
                pos += chunk;
            }
            int guard = 0;
            for (;;) {
                const int cap = (rng() % 7 == 0) ? 0 : static_cast<int>(rng() % 40) + 1;
                std::vector<double> o(static_cast<size_t>(cap) * static_cast<size_t>(N) + 3, -5.0);
                const int r = d.flush(o.data(), cap);
                if (cap == 0) { ASSERT_EQ(r, -1) << "flush(out, 0) must answer -1"; continue; }
                ASSERT_GE(r, 0);
                ASSERT_LE(r, cap);
                for (size_t i = static_cast<size_t>(r) * static_cast<size_t>(N); i < o.size(); ++i) ASSERT_EQ(o[i], -5.0) << "flush overwrote";
                if (r > 0) got.insert(got.end(), o.begin(), o.begin() + static_cast<long>(static_cast<size_t>(r) * static_cast<size_t>(N)));
                if (r == 0) break;
                ASSERT_LT(++guard, 100000) << "flush does not terminate";
            }
            ASSERT_EQ(got.size(), ref.size());
            size_t bad = 0;
            for (size_t i = 0; i < got.size(); ++i) if (std::memcmp(&got[i], &ref[i], sizeof(double)) != 0) ++bad;
            EXPECT_EQ(bad, 0u) << bad << " samples differ from the one-call stream";
            uint8_t one[8] = {};
            double dd[4];
            EXPECT_EQ(d.processDouble(one, static_cast<size_t>(N), dd, 4), -1) << "process after flush must be -1";
        }
        std::printf("[bench] state machine seed %u: calls=%ld refusals=%ld\n", seed, calls, refusals);
    }
}

// TA1: (b) An INDEPENDENT long-double direct convolution of the generated plan (stage 1: Q58 taps over the +-1 bits, MSB first, the 0x55 history; stages 2..:
//      the double taps; written here from the plan's declared structure and sharing no code with the core) is compared with the core at every ratio, for
//      N in {1, 2}, with whole-frame and partial-frame streams (extra 0, 1, bpf-1 bytes) and the flush tail (seed-padded: trim*bpf plus the completion of a partial
//      frame): every frame within 2e-15 (the measured tolerance). A NEGATIVE CONTROL reverses the bit order of the same data (LSB first) and
//      the reference then differs from the core by more than 1e-6, so the check can see a bit-order mistake.
// TA2: The samples a listener hears are the filter the plan declares applied to the bits in the file's own order: a wrong bit order, a wrong table entry, a
//      wrong seed or a wrong tail would play a different (wrong) waveform that every self-consistency test above would still accept.
// TA3: Measurement validity; the plan header's declared structure (dsd_decimator_plans.generated.h); the reference is derived from the Engine's own plan.
TEST(DsdDecimatorAdversarial, LongDoubleReferenceMatchesBitOrderLutSeedAndFlushTail) {
    for (int R : kFive) {
        const size_t bpf = static_cast<size_t>(R / 8);
        for (int N : {1, 2}) {
            std::vector<size_t> extras = {0};
            if (bpf > 1) { extras.push_back(1); if (bpf > 2) extras.push_back(bpf - 1); }
            for (size_t extra : extras) {
                SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N << " extra " << extra);
                const size_t per = bpf * 400 + extra;
                const auto ch = RandomChannels(N, per, 0xB17Eu + static_cast<uint32_t>(R * 7 + N * 3) + static_cast<uint32_t>(extra));
                const auto in = PlanarChunk(ch, 0, per);
                MultiStageDsdDecimator d(R, N, 0);
                ASSERT_TRUE(d.valid());
                std::vector<double> y;
                UnitProcess(d, in.data(), in.size(), &y);
                const FlushResult f = FlushAll(d, 4096);
                y.insert(y.end(), f.y.begin(), f.y.end());
                const size_t padb = static_cast<size_t>(d.leadingTrimFrames()) * bpf + (extra ? bpf - extra : 0);
                const size_t frames = y.size() / static_cast<size_t>(N);
                double worst = 0.0;
                for (int c = 0; c < N; ++c) {
                    const auto ref = RefChannel(R, ch[static_cast<size_t>(c)], padb);
                    ASSERT_EQ(ref.size(), frames);
                    for (size_t i = 0; i < frames; ++i) worst = std::max(worst, static_cast<double>(std::fabsl(ref[i] - y[i * static_cast<size_t>(N) + static_cast<size_t>(c)])));
                }
                EXPECT_LE(worst, 2e-15) << "the core differs from the long-double reference";
                if (N == 1 && extra == 0) {
                    std::vector<uint8_t> rev = ch[0];
                    for (auto& b : rev) { uint8_t o = 0; for (int k = 0; k < 8; ++k) if ((b >> k) & 1) o = static_cast<uint8_t>(o | (1 << (7 - k))); b = o; }
                    const auto refRev = RefChannel(R, rev, padb);
                    double w2 = 0.0;
                    for (size_t i = 0; i < std::min(frames, refRev.size()); ++i) w2 = std::max(w2, static_cast<double>(std::fabsl(refRev[i] - y[i])));
                    EXPECT_GT(w2, 1e-6) << "NEGATIVE CONTROL: a reversed bit order must be visible to the reference";
                }
            }
        }
    }
}

// TA1: (c) CHANNEL ISOLATION at N in {2, 3, 6} and every ratio: for each channel k, noise (and, separately, a single flipped bit -- an impulse) on channel k ONLY,
//      every other channel held at the 0x55 seed pattern; asserts every other channel's output is BIT-IDENTICAL to the mono seed response (a mono handle fed the
//      0x55 stream), and channel k's output is bit-identical to a mono handle fed the same noise / impulse.
// TA2: In stereo or 5.1, one channel's music never leaks into another: no crosstalk or bleed between left, right or the rear channels from the decimator.
// TA3: At every channel count the Engine admits, the figures measured on mono hold per channel; channel isolation.
TEST(DsdDecimatorAdversarial, ChannelIsolationAtEveryChannelCount) {
    for (int R : kFive) {
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t per = bpf * 300;
        for (int N : {2, 3, 6}) {
            for (int kind = 0; kind < 2; ++kind) {   // 0 noise, 1 impulse
                for (int k = 0; k < N; ++k) {
                    SCOPED_TRACE(::testing::Message() << "R " << R << " N " << N << " k " << k << (kind ? " impulse" : " noise"));
                    std::vector<std::vector<uint8_t>> ch(static_cast<size_t>(N), std::vector<uint8_t>(per, 0x55));
                    if (kind == 0) ch[static_cast<size_t>(k)] = RandomBytes(per, 0xC0FFEEu + static_cast<uint32_t>(R + 31 * N + k));
                    else ch[static_cast<size_t>(k)][per / 2] = static_cast<uint8_t>(ch[static_cast<size_t>(k)][per / 2] ^ 0x08);
                    const auto in = PlanarChunk(ch, 0, per);
                    MultiStageDsdDecimator multi(R, N, 0);
                    std::vector<double> y;
                    ASSERT_EQ(UnitProcess(multi, in.data(), in.size(), &y), static_cast<int>(per / bpf));
                    for (int c = 0; c < N; ++c) {
                        MultiStageDsdDecimator mono(R, 1, 0);
                        std::vector<double> ym;
                        UnitProcess(mono, ch[static_cast<size_t>(c)].data(), per, &ym);
                        ASSERT_EQ(ym.size(), per / bpf);
                        size_t bad = 0;
                        for (size_t f = 0; f < ym.size(); ++f) if (y[f * static_cast<size_t>(N) + static_cast<size_t>(c)] != ym[f]) ++bad;
                        EXPECT_EQ(bad, 0u) << "channel " << c << (c == k ? " (the driven one)" : " (should equal the mono seed response)");
                    }
                }
            }
        }
    }
}

// TA1: (d) An EXHAUSTIVE RESIDUE SWEEP at every ratio (mono, one persistent handle reset between cases): for every carried remainder c in [0, bpf) (one small
//      read of c bytes, room 0) and every residue rem in [0, bpf) of a second read of 2*bpf + rem bytes (floor-only room 2): framesFor = 2 + (1 if c + rem >= bpf);
//      asserts the second call is REFUSED with -2 exactly when c + rem >= bpf (the carried remainder and the new bytes complete a third frame the floor room
//      cannot hold) and succeeds otherwise; a refusal consumed nothing -- the retry with room = framesFor succeeds; the flush owes the declared trim plus one if a
//      partial remains ((c + 2*bpf + rem) mod bpf bytes); and the whole output (calls, retry, flush) is bit-identical to one call over the data plus 0x55 pad. At
//      least one refusal and one success are required per ratio with bpf > 1.
// TA2: Whatever the arithmetic of a track's byte counts -- every residue of a short read against every residue of the carry -- the music is neither cut nor
//      shifted; the only outcomes are a clean play or a loud refusal the caller can retry.
// TA3: dsd_decimator.h ROOM CONTRACT (the carry is the remainder < bytesPerFrame; a room below framesFor is -2 with state untouched); no content is cut.
TEST(DsdDecimatorAdversarial, ExhaustiveResidueSweepRefusalAndRetry) {
    for (int R : kFive) {
        const int bpf = R / 8;
        MultiStageDsdDecimator d(R, 1, 0), refH(R, 1, 0);
        ASSERT_TRUE(d.valid());
        const int trim = d.leadingTrimFrames();
        long refusals = 0, successes = 0;
        for (int c = 0; c < bpf; ++c) {
            for (int rem = 0; rem < bpf; ++rem) {
                SCOPED_TRACE(::testing::Message() << "R " << R << " c " << c << " rem " << rem);
                d.reset();
                const size_t M = static_cast<size_t>(2 * bpf + rem);
                const size_t total = static_cast<size_t>(c) + M;
                const std::vector<uint8_t> s = RandomBytes(total, 0xE5D1u + static_cast<uint32_t>(R * 1000 + c * 100 + rem));
                std::vector<double> got, out(64, 0.0);
                ASSERT_EQ(d.processDouble(s.data(), static_cast<size_t>(c), out.data(), 0), 0);
                int r = d.processDouble(s.data() + c, M, out.data(), 2);
                const bool shouldRefuse = (c + rem) >= bpf;
                if (shouldRefuse) {
                    ++refusals;
                    ASSERT_EQ(r, kRoomRefused);
                    r = d.processDouble(s.data() + c, M, out.data(), d.framesFor(M));
                    ASSERT_EQ(r, 3) << "the retry after the refusal";
                } else {
                    ++successes;
                    ASSERT_EQ(r, 2);
                }
                got.insert(got.end(), out.begin(), out.begin() + r);
                const FlushResult f = FlushAll(d, 4096);
                ASSERT_FALSE(f.overrun);
                const int partial = static_cast<int>(total % static_cast<size_t>(bpf));
                EXPECT_EQ(f.y.size(), static_cast<size_t>(trim + (partial ? 1 : 0)));
                got.insert(got.end(), f.y.begin(), f.y.end());
                const auto ref = ReferenceStream(refH, {s}, total);
                ASSERT_EQ(got.size(), ref.size());
                EXPECT_EQ(0, std::memcmp(got.data(), ref.data(), got.size() * sizeof(double))) << "differs from the one-call stream";
            }
        }
        if (bpf > 1) {
            EXPECT_GT(refusals, 0) << "R " << R << ": no refusal case was exercised";
            EXPECT_GT(successes, 0) << "R " << R << ": no success case was exercised";
        }
    }
}


// ---- ULT_DEV: peak flatness of |H| over 20 kHz .. 0.45 fout, HELD at +-0.01 dB (absolute) ----------------------------------------
// TA1: Reads from the extracted equivalent response the peak |dB re DC| over 20 kHz .. 0.45 fout (FFT bins plus both band edges exactly by direct DFT) and asserts it
//      <= 0.01 dB at every rate. The 0.45-0.5 fout band is printed as a READOUT (max and min |H| re DC) and is NOT a cell. One row per rate.
// TA2: A DAC fed the decimator's output directly (the bypass regime) receives an ultrasonic band flat to within 0.01 dB up to 0.45 fout: no tilt or ripple from the
//      decimator in the part of the band the listener's DAC keeps.
// TA3: Held cell "ULT_DEV (20 kHz-0.45 fout magnitude flatness)", held at +-0.01 dB. An absolute floor.
TEST(DsdDecimatorI1UltraFlatness, D64) { ExpectUltHeld(kD64); }
TEST(DsdDecimatorI1UltraFlatness, D128) { ExpectUltHeld(kD128); }
TEST(DsdDecimatorI1UltraFlatness, D256) { ExpectUltHeld(kD256); }
TEST(DsdDecimatorI1UltraFlatness, D512) { ExpectUltHeld(kD512); }
TEST(DsdDecimatorI1UltraFlatness, D1024) { ExpectUltHeld(kD1024); }
TEST(DsdDecimatorI1UltraFlatness, D2048) { ExpectUltHeld(kD2048); }

// TA1: POSITIVE CONTROL for the fidelity verdict rules. RuleHolds is run on hand figures: each strict rule (RIP |ENG| <= |VHQ|, F3 ENG >= VHQ, ALI / STOP ENG <= VHQ) accepts
//      an equal and a better figure and rejects a worse one by any amount; the DC and PH floors accept a figure inside the floor whatever VHQ is and reject one
//      outside it; the signal cells' PAIRED-EXCESS clause (PairedHolds) accepts mean_e <= 0 (CLOSER) and 0 < mean_e <= floor (indistinguishable), rejects mean_e > floor, a zero
//      floor with a positive mean, and NaN either way; PairedStats forms mean_e and floor = max - min from hand arrays (a constant positive excess has floor 0 and fails).
// TA2: Were this control absent, the verdicts that decide whether the decimator is at least as good as the peer could be unable to fail (a rule that always passes), so a
//      regression into audible folding or a dull roll-off would ship unseen under a green suite.
// TA3: The strict verdict rules.
TEST(DsdDecimatorControls, PositiveControl_VerdictRulesCanPassAndFail) {
    double m = 0.0;
    EXPECT_TRUE(RuleHolds(Rule::kStrictLower, -190.0, -190.0, &m));
    EXPECT_TRUE(RuleHolds(Rule::kStrictLower, -191.0, -190.0, &m));
    EXPECT_FALSE(RuleHolds(Rule::kStrictLower, -189.999, -190.0, &m));
    EXPECT_TRUE(RuleHolds(Rule::kStrictHigher, 336000.0, 335000.0, &m));
    EXPECT_FALSE(RuleHolds(Rule::kStrictHigher, 334999.0, 335000.0, &m));
    EXPECT_TRUE(RuleHolds(Rule::kStrictAbsLower, -1e-9, 2e-9, &m));
    EXPECT_FALSE(RuleHolds(Rule::kStrictAbsLower, 3e-9, 2e-9, &m));
    EXPECT_TRUE(RuleHolds(Rule::kAbsoluteDc, 0.0009, 123.0, &m)) << "DC is an absolute floor, independent of VHQ";
    EXPECT_FALSE(RuleHolds(Rule::kAbsoluteDc, 0.0011, 0.0, &m));
    EXPECT_TRUE(RuleHolds(Rule::kAbsolutePh, 0.9, 123.0, &m));
    EXPECT_FALSE(RuleHolds(Rule::kAbsolutePh, 1.1, 0.0, &m));
    // the PAIRED-EXCESS clause for the signal cells: PairedHolds(mean_e, floor): mean_e <= 0 passes (CLOSER); 0 < mean_e <= floor passes (indistinguishable); mean_e > floor FAILS
    EXPECT_TRUE(PairedHolds(-3e-5, 0.0, &m)) << "a negative mean excess is CLOSER, whatever the floor";
    EXPECT_TRUE(PairedHolds(0.0, 0.0, &m));
    EXPECT_TRUE(PairedHolds(1e-4, 2e-4, &m)) << "a positive mean excess within the measured scatter is indistinguishable";
    EXPECT_TRUE(PairedHolds(2e-4, 2e-4, &m));
    EXPECT_FALSE(PairedHolds(3e-4, 2e-4, &m)) << "a mean excess beyond the scatter must stay a failure";
    EXPECT_FALSE(PairedHolds(1e-4, 0.0, &m)) << "no measured scatter, no allowance";
    EXPECT_FALSE(PairedHolds(kNaN, 1.0, &m));
    EXPECT_FALSE(PairedHolds(1e-4, kNaN, &m));
    EXPECT_FALSE(RuleHolds(Rule::kPairedExcess, -140.0, -140.0, &m)) << "the signal rule is never judged by RuleHolds";
    // PairedStats on hand arrays: e = {1,2,3,4,5,6,7,8} * 1e-5 -> mean 4.5e-5, floor (max - min) 7e-5; a constant e has floor 0
    {
        std::array<double, kPairedSegs> e{};
        for (int i = 0; i < kPairedSegs; ++i) e[static_cast<size_t>(i)] = (i + 1) * 1e-5;
        double mean = 0.0, floor = 0.0;
        PairedStats(e, &mean, &floor);
        EXPECT_NEAR(mean, 4.5e-5, 1e-12);
        EXPECT_NEAR(floor, 7e-5, 1e-12);
        EXPECT_TRUE(PairedHolds(mean, floor, &m)) << "mean 4.5e-5 <= floor 7e-5: indistinguishable";
        e.fill(4e-5);
        PairedStats(e, &mean, &floor);
        EXPECT_NEAR(floor, 0.0, 1e-18);
        EXPECT_FALSE(PairedHolds(mean, floor, &m)) << "a constant positive excess has no scatter to hide in";
    }
}


// TA1: NEGATIVE INTEGRATION CONTROL for the paired gate and dsd_paired.py. At DSD64 the same pipeline that the fidelity signal rows use (stimulus, production decimator, delivered stream, dsd_paired.py
//      reading ENG, VHQ and IDEAL on eight disjoint segments) is run on the ENG stream PLUS a planted defect -- white noise of sigma = 3e-7 -- and the gate is asserted to FAIL for THDN and
//      FLOOR (mean_e > floor; a probe measured a mean_e near 15 dB against a floor under 1); the clean stream through the same code passes both cells.
// TA2: Were this control absent, the paired gate could be unable to fail end to end (a reader that ignores the ENG file, a rule that always passes): a decimator that added a noise floor to the
//      listener's quiet passages would ship unseen under a green suite.
// TA3: The paired-excess rule; VHQ and IDEAL are yardsticks only.
TEST(DsdDecimatorControls, NegativeControl_PairedGateFailsOnAPlantedNoiseDefect) {
    const Paired& clean = PairedFor(kD64);
    ASSERT_TRUE(clean.ok) << clean.err;
    const Paired bad = ComputePaired(kD64, 3e-7);
    ASSERT_TRUE(bad.ok) << bad.err;
    for (Cell c : {kThdn, kNoise}) {
        double m = 0.0;
        std::printf("[negctl] DSD64 %-6s clean mean_e % .6e floor %.6e | planted sigma 3e-7: mean_e % .6e floor %.6e\n", kCellKey[c], clean.mean[c], clean.floor[c], bad.mean[c], bad.floor[c]);
        EXPECT_TRUE(PairedHolds(clean.mean[c], clean.floor[c], &m)) << kCellKey[c] << ": the clean stream must pass";
        EXPECT_FALSE(PairedHolds(bad.mean[c], bad.floor[c], &m)) << kCellKey[c] << ": the planted noise defect must FAIL the paired gate (mean_e " << bad.mean[c] << ", floor " << bad.floor[c] << ")";
    }
}


// TA1: NEGATIVE INTEGRATION CONTROL for the ULTRASONIC cells (FLOOR_U and LINE_U) and for the parity-band BACKSTOP. At DSD64 the same pipeline as the fidelity signal rows is run on the ENG stream PLUS a
//      planted defect -- a pure tone of amplitude 0.1 (-20 dBFS, about -14 dBc) at 100.5 kHz, inside 20 kHz .. 0.45 fout and off every harmonic of the 1 kHz tone -- and for each of FLOOR_U and LINE_U the paired
//      gate (PairedHolds) is asserted to FAIL and the backstop (Meets on the ENG and VHQ means, through BandFor) is asserted to be OUTSIDE the band; the clean stream passes both.
// TA2: Were this control absent, the ultrasonic cells and the backstop could be unable to fail end to end (a mask that drops the band, a reader that never sees the tone): a decimator that let a
//      spur into the band a bypassed DAC keeps (20 kHz to 0.45 fout) would ship unseen under a green suite, the white-noise control above proving the audio-band cells only.
// TA3: The paired-excess rule; the parity-band backstop (the bands are fixed); VHQ and IDEAL are
//      yardsticks only.
TEST(DsdDecimatorControls, NegativeControl_PairedGateAndBackstopFailOnAPlantedUltrasonicTone) {
    const Paired& clean = PairedFor(kD64);
    ASSERT_TRUE(clean.ok) << clean.err;
    const Paired bad = ComputePaired(kD64, 0.0, kPlantedToneAmp);
    ASSERT_TRUE(bad.ok) << bad.err;
    for (Cell c : {kNoiseU, kLinesU}) {
        double m = 0.0;
        std::printf("[negctl] DSD64 %-7s clean mean_e % .6e floor %.6e eng % .4f vhq % .4f | planted 100.5 kHz tone: mean_e % .6e floor %.6e eng % .4f vhq % .4f\n", kCellKey[c], clean.mean[c],
                    clean.floor[c], clean.engMean[c], clean.vhqMean[c], bad.mean[c], bad.floor[c], bad.engMean[c], bad.vhqMean[c]);
        EXPECT_TRUE(PairedHolds(clean.mean[c], clean.floor[c], &m)) << kCellKey[c] << ": the clean stream must pass the paired gate";
        EXPECT_TRUE(Meets(kCellSpec[c].kind, clean.engMean[c], clean.vhqMean[c], BandFor(c, kD64))) << kCellKey[c] << ": the clean stream must pass the backstop";
        EXPECT_FALSE(PairedHolds(bad.mean[c], bad.floor[c], &m)) << kCellKey[c] << ": the planted ultrasonic tone must FAIL the paired gate (mean_e " << bad.mean[c] << ", floor " << bad.floor[c] << ")";
        EXPECT_FALSE(Meets(kCellSpec[c].kind, bad.engMean[c], bad.vhqMean[c], BandFor(c, kD64)))
            << kCellKey[c] << ": the planted ultrasonic tone must fall OUTSIDE the parity-band backstop (ENG " << bad.engMean[c] << ", VHQ " << bad.vhqMean[c] << ", band " << BandFor(c, kD64) << ")";
    }
}


// ================================================================================================================
// The fence.
// ================================================================================================================
namespace {
struct FilePin {
    const char* path;
    uint64_t fnv;
};
// The DSD modulator and the resampler cascade sources, content-pinned. FNV-1a 64 over the file bytes with CRs dropped.
// A change that legitimately moves one of these files updates its pin in the same commit, by name.
constexpr FilePin kFencePins[] = {
    {"app/src/main/cpp/convolver.cpp", 0x4aeb35b12f425060ULL},
    {"app/src/main/cpp/convolver.h", 0x7e60c95baf500ef5ULL},
    {"app/src/main/cpp/convolver_cfft.h", 0x2dff173fddd96c03ULL},
    {"app/src/main/cpp/convolver_jni.cpp", 0x01c873504961639eULL},
    {"app/src/main/cpp/deep_simd.h", 0x17c9c177f31a0e37ULL},    {"app/src/main/cpp/dd_math.h", 0x63ed31d13c6466ffULL},
    {"app/src/main/cpp/dsd_modulator.cpp", 0x0e8c16f1fef7d655ULL},
    {"app/src/main/cpp/dsd_modulator.h", 0x26e5ef676f90185bULL},
    {"app/src/main/cpp/dsd_modulator_jni.cpp", 0xf5574a9d59549395ULL},
    {"app/src/main/cpp/dsd_modulator_tables.h", 0x7032e4b0963d5c87ULL},
    {"app/src/main/cpp/dsd_modulator_tests.cpp", 0x077c228641f6daedULL},
    {"app/src/main/cpp/dsd_oversampler.cpp", 0xd915af2c7f08349fULL},
    {"app/src/main/cpp/dsd_oversampler.h", 0xdecefbce2ae69c49ULL},
    {"app/src/main/cpp/eq_processor.cpp", 0x8aed9ade4398bed2ULL},
    {"app/src/main/cpp/eq_processor.h", 0x9e6b974d72dc0fb2ULL},
    {"app/src/main/cpp/eq_processor_jni.cpp", 0xd7bdc6eb2b4ec065ULL},
    {"app/src/main/cpp/fir_synthesis.cpp", 0x60cc5ec66fa2bce7ULL},
    {"app/src/main/cpp/fir_synthesis.h", 0x8561b733c3243bdbULL},
    {"app/src/main/cpp/resampler_cascade.cpp", 0x0cadd7ed0f8f1907ULL},
    {"app/src/main/cpp/resampler_cascade.h", 0x4f2c26981debcfbdULL},
    {"app/src/main/cpp/resampler_declared_figures.generated.h", 0x3c8ee8f35b7c123dULL},
    {"app/src/main/cpp/resampler_design_constants.generated.h", 0x65b6e940666b376aULL},
    {"app/src/main/cpp/resampler_fft.cpp", 0x7d2a2694e50bf89eULL},
    {"app/src/main/cpp/resampler_fft.h", 0xbad8171f86e40ffaULL},
    {"app/src/main/cpp/resampler_jni.cpp", 0x29b8472f1a227aa9ULL},
    {"app/src/main/cpp/resampler_minphase.cpp", 0xb83ee87d14192062ULL},
    {"app/src/main/cpp/resampler_minphase.h", 0x6f8f50a6fd5bd27bULL},
    {"app/src/main/cpp/resampler_trig.cpp", 0x578cb7f88b30b14fULL},
    {"app/src/main/cpp/resampler_trig.h", 0xd82fa4abff3c7e92ULL},
    {"app/src/main/cpp/test/resampler_cost_waiver.generated.h", 0xffffa2ee9cf60525ULL},
    {"app/src/main/cpp/test/resampler_floors.generated.h", 0x42cc7b1d3eb482f4ULL},
    {"app/src/main/cpp/test/resampler_plan_rows.generated.h", 0xd950295aa0970e88ULL},
    {"tools/resampler_bench/baseline/carried_cells.json", 0xa0251311d56ce6e5ULL},
    {"tools/resampler_bench/baseline/cells.json", 0x861047e27752ade1ULL},
    {"tools/resampler_bench/baseline/cost.json", 0x77f568bcb7336a2dULL},
    {"tools/resampler_bench/baseline/cost_baseline.csv", 0x71ee3c635a300be3ULL},
    {"tools/resampler_bench/baseline/cost_device.json", 0x91268904270aa5e2ULL},
    {"tools/resampler_bench/baseline/plan_rows.json", 0x6deb4dfef6ef6d32ULL},
    {"tools/resampler_bench/baseline/quality.json", 0x1ee096ac9f818195ULL},
    {"tools/resampler_bench/baseline/quality_baseline.csv", 0x321aed6b40d345b0ULL},
    {"tools/resampler_bench/baseline/verdicts.txt", 0x8135e98eb690bb68ULL},
};
}  // namespace

// TA1: `python -I tools/dsd_filter_design.py --check-tables app/src/main/cpp/dsd_modulator_tables.h` regenerates the modulator tables in memory and
//      byte-compares them with the committed header: exit status 0.
// TA2: The bits a listener's DAC receives from the PCM -> DSD modulator are the bits the modulator design was proven on; this fence must not move one
//      table digit of them.
// TA3: No modulator golden moves; the DSD modulator is not edited. Mirrors ResamplerFence.ShapedBitTablesCheckTablesExitsZero.
TEST(DsdDecimatorFence, ShapedBitTablesCheckTablesExitsZero) {
    static const char* const kMods[] = {"numpy", "scipy"};
    ASSERT_TRUE(PythonImports(kMods, 2));
    const std::string script = RepoRoot() + "/tools/dsd_filter_design.py";
    const std::string header = CppDir() + "/dsd_modulator_tables.h";
    ASSERT_TRUE(FileExists(script)) << script;
    ASSERT_TRUE(FileExists(header)) << header;
    EXPECT_EQ(RunShell(Py() + "\"" + script + "\" --check-tables \"" + header + "\""), 0) << "the Shaped Bit tables header no longer equals the generator's output";
}

// TA1: The kGolden rows of dsd_modulator_tests.cpp (target, byte length, md5) for DSD64..DSD1024, the designed-input md5 and the DsdModulatorGolden suite
//      are exactly the five rows and the digest pinned here.
// TA2: A moved golden is a moved bitstream at a listener's DAC; this catches the other way to "move" the fence: editing the expected digest to match changed output.
// TA3: kGolden and DsdModulatorGolden are byte-identical; the pins are the modulator's own literals, read from the source text (no modulator code is linked into the assertion).
TEST(DsdDecimatorFence, ShapedBitGoldenRowsAreBytePinned) {
    const std::string path = CppDir() + "/dsd_modulator_tests.cpp";
    ASSERT_TRUE(FileExists(path)) << path;
    const std::string text = ReadAll(path);
    const size_t begin = text.find("constexpr GoldenRow kGolden[] = {");
    ASSERT_NE(begin, std::string::npos) << "kGolden table not found";
    const size_t end = text.find("};", begin);
    ASSERT_NE(end, std::string::npos);
    const std::string block = text.substr(begin, end - begin);
    static const std::regex row(R"rx(\{\s*(kDsd\d+)\s*,\s*(\d+)\s*,\s*"([0-9a-f]{32})"\s*\})rx");
    std::vector<std::string> rows;
    for (std::sregex_iterator it(block.begin(), block.end(), row), e; it != e; ++it) rows.push_back((*it)[1].str() + ":" + (*it)[2].str() + ":" + (*it)[3].str());
    const std::vector<std::string> pinned = {
        "kDsd64:883465:5a8612f4aad3ebaf8b2f7f3de475510c",
        "kDsd128:1766929:e909d871fd07f9cc1bd47414697dec77",
        "kDsd256:3533888:c32f751210a18f94b6bb5dda0762366f",
        "kDsd512:7067774:796826eaac192d638ae1b109a54740fc",
        "kDsd1024:14135548:288fd2ccb27e2680a8d483cd2ef37b0c",
    };
    EXPECT_EQ(rows, pinned) << "a Shaped Bit golden row moved";
    EXPECT_NE(text.find("kDesignedInputMd5 = \"3a8c3f2ac179f90f128c054802ed2fd9\""), std::string::npos) << "the designed-input digest moved";
    EXPECT_NE(text.find("class DsdModulatorGolden : public ::testing::TestWithParam<GoldenRow>"), std::string::npos);
    EXPECT_NE(text.find("TEST_P(DsdModulatorGolden, StreamDigestIsTheDesignedStream)"), std::string::npos);
}

// TA1: Every file in kFencePins -- the DSD modulator sources, the resampler cascade core sources and generated headers, the resampler's test
//      headers (floors, cost waiver, plan rows) and its committed baseline files -- hashes (FNV-1a 64, CR dropped) to the pin recorded at the base.
// TA2: Neither the bits the PCM -> DSD modulator hands a DAC nor the resampler cascade's figures (the floors every PCM resample is judged by) may move.
// TA3: "No resampler golden or baseline moves; the modulator and resampler sources are not edited".
TEST(DsdDecimatorFence, ShapedBitAndFurnaceFilesAreContentPinned) {
    for (const FilePin& p : kFencePins) {
        const std::string path = RepoRoot() + "/" + p.path;
        ASSERT_TRUE(FileExists(path)) << path;
        EXPECT_EQ(Fnv1a64NoCr(ReadAll(path)), p.fnv) << p.path << " moved (the fence: L5 / I12)";
    }
}

// TA1: `python -I tools/resampler_bench/bench.py --repo-root <root> --check-tables` re-derives the resampler's floors header and baseline cells from the
//      committed baseline and diffs them with the files on disk: exit status 0.
// TA2: The floors a listener's PCM rate pair is judged by are the floors the committed resampler baseline produced; extending the bench for DSD did not
//      drift them.
// TA3: No resampler floors header or baseline moves. Mirrors ResamplerFloorsHeader.FloorsHeaderIsTheHarnessEmission.
//      PRECONDITIONS (named on failure, never skipped): numpy, scipy and soxr import; tools/resampler_bench/build/bin/rs_probe(.exe) exists; the resampler
//      baselines are LF. THIS TEST IS RED ON A CRLF CHECKOUT (core.autocrlf=true: the digest is over the LF blob) and on a tree where rs_probe is not built;
//      the bring-up recipe is in tools/resampler_bench/README. The content-hash pin test below is CR-insensitive and is the evidence that nothing moved.
TEST(DsdDecimatorFence, FurnaceFloorsHeaderCheckTablesExitsZero) {
    const std::string script = RepoRoot() + "/tools/resampler_bench/bench.py";
    ASSERT_TRUE(FileExists(script)) << script;
    static const char* const kMods[] = {"numpy", "scipy", "soxr"};
    ASSERT_TRUE(PythonImports(kMods, 3));
    const std::string probe = RepoRoot() + "/tools/resampler_bench/build/bin/rs_probe";
    ASSERT_TRUE(FileExists(probe) || FileExists(probe + ".exe"))
        << "PRECONDITION: the Furnace driver rs_probe is not built (" << probe << "): run `bench.py build` per the bring-up recipe in tools/resampler_bench/README";
    for (const char* f : {"/tools/resampler_bench/baseline/quality.json", "/tools/resampler_bench/baseline/cells.json", "/app/src/main/cpp/test/resampler_floors.generated.h"}) {
        ASSERT_EQ(ReadAll(RepoRoot() + f).find('\r'), std::string::npos)
            << "PRECONDITION: " << f << " has CRLF line endings (a CRLF checkout, core.autocrlf=true): the Furnace's digest is over the LF blob; check out the Furnace "
            << "baselines with LF (the bring-up recipe in tools/resampler_bench/README)";
    }
    EXPECT_EQ(RunShell(Py() + "\"" + script + "\" --repo-root \"" + RepoRoot() + "\" --check-tables"), 0)
        << "the Furnace floors header differs from the harness's emission";
}

// TA1: The decimator floors header's own generator check (`python -I tools/resampler_bench/bench.py --repo-root <root> dsd-check-tables`) re-derives test/dsd_decimator_floors.generated.h in memory and diffs it
//      with the file on disk: exit status 0.
// TA2: The floors every fidelity and cost row is judged by are the floors the harness measured; a hand-edited or stale header would judge a cure against a
//      bar nobody measured.
// TA3: "The decimator floors header reproduces" (the harness emits, a check wires it to the test).
TEST(DsdDecimatorFence, DecimatorFloorsHeaderIsTheHarnessEmission) {
    static const char* const kMods[] = {"numpy", "scipy", "soxr"};
    ASSERT_TRUE(PythonImports(kMods, 3));
    const std::string script = RepoRoot() + "/tools/resampler_bench/bench.py";
    ASSERT_TRUE(FileExists(script)) << script;
    EXPECT_EQ(RunShell(Py() + "\"" + script + "\" --repo-root \"" + RepoRoot() + "\" dsd-check-tables"), 0)
        << "the committed decimator floors header differs from the harness's emission of dsd_quality.json / dsd_cost.json";
}

// TA1: Scans dsd_decimator.cpp, dsd_decimator.h and dsd_decimator_plans.generated.h for the tokens that would mark a ported peer design (libsoxr, libavcodec, ff_dsd2pcm, dsd2pcm,
//      htaps) and asserts none is present.
// TA2: What the listener hears from DSD in fallback is the Engine's own filter, whose behaviour the Engine measured and can state truthfully per rate; were this scan
//      absent, a ported peer design could enter the decimator unseen and the sound would be a filter whose figures the Engine never designed or measured.
// TA3: First principles: peers are yardsticks only; "no peer code links into the app". A textual guard, not a proof
//      of independence.
TEST(DsdDecimatorFence, DecimatorSourceCarriesNoPeerDesign) {
    for (const char* f : {"dsd_decimator.cpp", "dsd_decimator.h", "dsd_decimator_plans.generated.h"}) {
        const std::string path = CppDir() + "/" + f;
        ASSERT_TRUE(FileExists(path)) << path;
        const std::string text = ReadAll(path);
        for (const char* tok : {"soxr", "libavcodec", "ff_dsd2pcm", "dsd2pcm", "htaps"}) {
            EXPECT_EQ(text.find(tok), std::string::npos) << f << " mentions '" << tok << "' (L7)";
        }
    }
}

// TA1: POSITIVE CONTROL for the fence. FNV-1a 64 of "a" is the published vector 0xaf63dc4c8601ec8c and is blind to CRs; a different content hashes
//      differently; the same generator command with an unreadable check target exits NONZERO.
// TA2: Were this control absent, the fence's hash or python hook could be unable to fail: a floor that can never fail, so a moved modulator table (a
//      different bitstream at a listener's DAC) ships unseen under a green suite.
// TA3: The fence's hash and python hook can fail.
TEST(DsdDecimatorFence, PositiveControl_FenceCanFail) {
    EXPECT_EQ(Fnv1a64NoCr("a"), 0xaf63dc4c8601ec8cULL);
    EXPECT_EQ(Fnv1a64NoCr("a\r\n"), Fnv1a64NoCr("a\n"));
    EXPECT_NE(Fnv1a64NoCr("b"), Fnv1a64NoCr("a"));
    const std::string script = RepoRoot() + "/tools/dsd_filter_design.py";
    ASSERT_TRUE(FileExists(script)) << script;
    EXPECT_NE(RunShell(Py() + "\"" + script + "\" --check-tables \"" + RepoRoot() + "/no_such_header_for_the_positive_control.h\""), 0)
        << "POSITIVE CONTROL: a missing check target must fail the command";
}

// ================================================================================================================
// The same-format JOIN on the real core.
// The join feeds ONE decimator the bytes of track A and then, with no reset, flush or trim re-arm, the bytes of track B. The Kotlin adapters
// (the floor(S/8) clamp and the byte canonicaliser) are not in this binary, so the tests below state each adapter as the small function it must be
// and prove the CORE's half: a join is a byte concatenation, a rebind is a per-channel byte rewrite, and a clamped tail is the unpadded music.
// ================================================================================================================
namespace {

/** The bit reversal the canonicaliser applies to an LSB-first (DSF) byte: bit 0 becomes bit 7. Computed, not tabled, so it shares no code with the adapter. */
uint8_t RevBits(uint8_t b) {
    uint8_t r = 0;
    for (int i = 0; i < 8; ++i) if (b & (1u << i)) r = static_cast<uint8_t>(r | (0x80u >> i));
    return r;
}

/** Appends the double-face output of one planar chunk (`ch[c][from, to)`) to `out` through the ONE face; returns false on a refusal. */
bool FeedChunk(MultiStageDsdDecimator& d, const std::vector<std::vector<uint8_t>>& ch, size_t from, size_t to, std::vector<double>* out) {
    if (to <= from) return true;
    const std::vector<uint8_t> planar = PlanarChunk(ch, from, to);
    std::vector<double> y;
    const int n = UnitProcess(d, planar.data(), planar.size(), &y);
    if (n < 0) return false;
    out->insert(out->end(), y.begin(), y.end());
    return true;
}

/** Feeds `ch` in chunks of `chunk` bytes per channel (the production refill when 4096); appends the frames produced across the calls. */
bool FeedChunked(MultiStageDsdDecimator& d, const std::vector<std::vector<uint8_t>>& ch, size_t chunk, std::vector<double>* out) {
    const size_t len = ch.empty() ? 0 : ch[0].size();
    for (size_t at = 0; at < len; at += chunk) if (!FeedChunk(d, ch, at, std::min(len, at + chunk), out)) return false;
    return true;
}

std::vector<std::vector<uint8_t>> Concat(const std::vector<std::vector<uint8_t>>& a, const std::vector<std::vector<uint8_t>>& b) {
    std::vector<std::vector<uint8_t>> r = a;
    for (size_t c = 0; c < r.size(); ++c) r[c].insert(r[c].end(), b[c].begin(), b[c].end());
    return r;
}

}  // namespace

// TA1: For each ratio in D (8, 16, 32, 64, 128) and N = 1, 2 and 6 channels, A and B are random streams of NON-multiple lengths (A = 40 frames + 3 bytes and B = 25 frames + 1 byte wherever a frame
//      spans more than one byte, each plus one 4096-byte refill, so A is not whole frames and spans more than one refill). ONE production handle is fed A in 4096-byte-per-channel chunks (the production
//      refill) and then B in the same, with NO reset and NO flush between them, then flushed; a second handle is fed the byte concatenation A+B in one call, then flushed. Asserts (1) the first handle's
//      frames after A alone are exactly floor(lenA / bpf), the straddling frame belonging to the FIRST call of B, (2) the joined stream and the whole stream are equal in count and in every sample, bit
//      for bit, (3) the frame count is floor((lenA+lenB)/bpf) before the flush and the flush owes the same frames as the whole-stream flush.
// TA2: At a gapless DSD join, track B continues the filter that track A ran: no click, no dropped or repeated sample where A ends and B begins, and the frame that straddles the boundary is whole. A join
//      that reset the filter or flushed A's tail would insert a ramp-up (the "gap") between two tracks that are meant to flow.
// TA3: A one-stream decimation equals the byte concatenation, and N_A = delivered_at_cross + leadingTrimFrames (i.e. the core has produced
//      floor(lenA/bpf) frames at the crossing and the straddling frame is B's); no content is cut; dsd_decimator.h STREAMING.
TEST(DsdDecimatorG2BJoin, ChunkedAcrossAByteConcatenatedJoinEqualsTheWholeStreamWithNonMultipleLengths) {
    for (int R : kFive) {
        const size_t bpf = static_cast<size_t>(R / 8);
        for (int N : {1, 2, 6}) {
            SCOPED_TRACE(::testing::Message() << "ratio " << R << ", " << N << " channels");
            const size_t lenA = 40 * bpf + (bpf > 1 ? 3 : 0) + 4096;
            const size_t lenB = 25 * bpf + (bpf > 1 ? 1 : 0) + 4096;
            const auto A = RandomChannels(N, lenA, 0xA11CE000u + static_cast<uint32_t>(R * 8 + N));
            const auto B = RandomChannels(N, lenB, 0xB0B00000u + static_cast<uint32_t>(R * 8 + N));

            MultiStageDsdDecimator joined(R, N, 0), whole(R, N, 0);
            ASSERT_TRUE(joined.valid());
            std::vector<double> yj, yw;
            ASSERT_TRUE(FeedChunked(joined, A, kRefillBytesPerChannel, &yj));
            const size_t framesAfterA = yj.size() / static_cast<size_t>(N);
            EXPECT_EQ(framesAfterA, lenA / bpf) << "A alone yields floor(lenA / bpf) frames: the straddling frame is not A's";
            ASSERT_TRUE(FeedChunked(joined, B, kRefillBytesPerChannel, &yj));
            ASSERT_TRUE(FeedChunk(whole, Concat(A, B), 0, lenA + lenB, &yw));
            ASSERT_EQ(yj.size() / static_cast<size_t>(N), (lenA + lenB) / bpf);
            ASSERT_EQ(yj.size(), yw.size());
            EXPECT_EQ(std::memcmp(yj.data(), yw.data(), yj.size() * sizeof(double)), 0) << "the joined stream differs from the byte-concatenated stream";

            const FlushResult fj = FlushAll(joined, 37), fw = FlushAll(whole, 1000);
            EXPECT_TRUE(fj.finite && fw.finite && !fj.overrun && !fw.overrun);
            ASSERT_EQ(fj.y.size(), fw.y.size()) << "the tail owed after the join differs from the tail of the whole stream";
            EXPECT_EQ(std::memcmp(fj.y.data(), fw.y.data(), fj.y.size() * sizeof(double)), 0);
            EXPECT_EQ(fj.y.size() / static_cast<size_t>(N), static_cast<size_t>(joined.leadingTrimFrames()) + (((lenA + lenB) % bpf) ? 1u : 0u));
        }
    }
}

// TA1: The REBIND. Track A is DSF (LSB-first bytes, file plane order = canonical); track B is DSDIFF (MSB-first, planes in a declared PERMUTED order: stereo swapped, and 5.1 with
//      perm = {0, 1, 4, 5, 2, 3}, where perm[file plane] = canonical channel). The canonicaliser (stated here as its spec: reverse the bits of LSB-first bytes, then place file plane f at
//      canonical plane perm[f]) is applied to each track, and ONE handle is fed canonical(A) then canonical(B) at R = 16 and R = 128 in production chunks. The reference is DECIMATE THEN
//      POSITION: for each canonical channel c a MONO handle is fed bitreverse(A file plane c) followed by B's file plane f with perm[f] = c, and its frames are interleaved at channel c.
//      Asserts the multichannel join equals the per-channel reference bit for bit, with equal counts; the POSITIVE CONTROL feeds A WITHOUT the bit reversal and B WITHOUT the plane
//      permute and asserts each differs from the reference (the equality is sensitive to the two rewrites it claims to prove).
// TA2: A DSF track followed by a DFF track (or the reverse) plays gaplessly: the left channel stays left and the music of each channel continues through the boundary, whatever the
//      containers' bit order or declared channel order; a mis-ordered plane would put a channel's music onto another speaker, and an un-reversed byte would be heard as noise.
// TA3: Bit order and DSDIFF channel order are NOT format keys; a per-track adapter canonicalises both before the decimator;
//      permutation semantics: perm[file index] = canonical index.
TEST(DsdDecimatorG2BJoin, RebindAcrossLsbFirstToMsbFirstAndAPermutedPlaneOrderEqualsDecimateThenPosition) {
    struct Case { int R; int N; std::vector<int> perm; };
    const std::vector<Case> cases = {{16, 2, {1, 0}}, {128, 2, {1, 0}}, {16, 6, {0, 1, 4, 5, 2, 3}}, {128, 6, {0, 1, 4, 5, 2, 3}}};
    for (const Case& cs : cases) {
        const int R = cs.R, N = cs.N;
        SCOPED_TRACE(::testing::Message() << "ratio " << R << ", " << N << " channels");
        const size_t bpf = static_cast<size_t>(R / 8);
        const size_t lenA = 30 * bpf + 3 + 4096, lenB = 22 * bpf + 1 + 4096;
        const auto Afile = RandomChannels(N, lenA, 0xD5F00000u + static_cast<uint32_t>(R + N));
        const auto Bfile = RandomChannels(N, lenB, 0xD1FF0000u + static_cast<uint32_t>(R + N));

        // The adapters, as specs.
        auto canonA = Afile;
        for (auto& plane : canonA) for (auto& b : plane) b = RevBits(b);
        auto canonB = Bfile;
        for (int f = 0; f < N; ++f) canonB[static_cast<size_t>(cs.perm[static_cast<size_t>(f)])] = Bfile[static_cast<size_t>(f)];

        MultiStageDsdDecimator join(R, N, 0), noRev(R, N, 0), noPerm(R, N, 0);
        std::vector<double> yj, yRev, yPerm;
        ASSERT_TRUE(FeedChunked(join, canonA, kRefillBytesPerChannel, &yj) && FeedChunked(join, canonB, kRefillBytesPerChannel, &yj));
        ASSERT_TRUE(FeedChunked(noRev, Afile, kRefillBytesPerChannel, &yRev) && FeedChunked(noRev, canonB, kRefillBytesPerChannel, &yRev));
        ASSERT_TRUE(FeedChunked(noPerm, canonA, kRefillBytesPerChannel, &yPerm) && FeedChunked(noPerm, Bfile, kRefillBytesPerChannel, &yPerm));

        std::vector<double> ref;
        const size_t frames = yj.size() / static_cast<size_t>(N);
        ref.assign(yj.size(), 0.0);
        for (int c = 0; c < N; ++c) {
            int f = -1;
            for (int i = 0; i < N; ++i) if (cs.perm[static_cast<size_t>(i)] == c) f = i;
            ASSERT_GE(f, 0);
            MultiStageDsdDecimator mono(R, 1, 0);
            std::vector<double> ym;
            const std::vector<std::vector<uint8_t>> a1 = {canonA[static_cast<size_t>(c)]};
            const std::vector<std::vector<uint8_t>> b1 = {Bfile[static_cast<size_t>(f)]};
            ASSERT_TRUE(FeedChunked(mono, a1, kRefillBytesPerChannel, &ym) && FeedChunked(mono, b1, kRefillBytesPerChannel, &ym));
            ASSERT_EQ(ym.size(), frames);
            for (size_t m = 0; m < frames; ++m) ref[m * static_cast<size_t>(N) + static_cast<size_t>(c)] = ym[m];
        }
        ASSERT_EQ(yj.size(), ref.size());
        EXPECT_EQ(std::memcmp(yj.data(), ref.data(), ref.size() * sizeof(double)), 0) << "the canonicalised join differs from decimate-then-position";
        EXPECT_NE(std::memcmp(yRev.data(), ref.data(), ref.size() * sizeof(double)), 0) << "POSITIVE CONTROL: skipping the bit reversal of A must change the output";
        EXPECT_NE(std::memcmp(yPerm.data(), ref.data(), ref.size() * sizeof(double)), 0) << "POSITIVE CONTROL: skipping B's plane permute must change the output";
    }
}

// TA1: The DSF-padding defect, on the real core at every rate in D. The music is the production modulator tone (mono, 2K + 400 frames, with a byte count that is NOT a whole
//      number of frames where a frame spans more than one byte); the "DSF file" is that music followed by 0x00 padding up to the next 4096-byte block (0x00 is the 1-bit stream at full-scale
//      NEGATIVE DC). S = 8 * (music bytes), so the declared frames are floor(S / R). Three runs, each process + multi-call flush, the leading trim discarded: (i) UNPADDED music; (ii) the
//      padded file CLAMPED at floor(S/8) bytes per channel (the adapter's rule, applied here by truncating the feed); (iii) the padded file UNCLAMPED. Asserts (ii) equals (i) bit for bit
//      over all floor(S/R) declared frames (which is "within float rounding" with margin), and the POSITIVE CONTROL: (iii) differs from (i) over the last 64 declared frames by more than
//      1e-3 at its worst (the pad reaches the delivered tail), while its first 64 frames still agree (the pad cannot reach back).
// TA2: The last fraction of a second of a DSF track is its music, not a swing toward full-scale negative from the container's padding; and at a gapless join the padding is not carried into the
//      next track, nor integrated into the loudness true peak. A track that ended with a thump of DC would be heard at every DSF track end.
// TA3: Each stream fed to a decimator is clamped at floor(S/8) bytes per channel; no delivered frame is lost because target = floor(S/R) and R is a
//      multiple of 8; the seed flush supplies the tail (DsfContainerParser.kt:215, DsdByteSource.kt:352/439).
TEST(DsdDecimatorG2BClamp, AZeroPaddedDsfTailClampedAtFloorSOver8EqualsTheUnpaddedMusicAndUnclampedItDoesNot) {
    for (int rate = 0; rate < kRateCount; ++rate) {
        const int R = kRates[rate].ratio;
        SCOPED_TRACE(kRates[rate].name);
        const size_t bpf = static_cast<size_t>(R / 8);
        const int kPlan = (PlanFor(R)->equivalentTaps + R - 1) / R - 1;
        const size_t frames = static_cast<size_t>(kPlan) * 2 + 400;
        const std::vector<uint8_t> mod = MakeVector(rate, 0.02);
        ASSERT_GE(mod.size(), frames * bpf);
        const size_t musicBytes = frames * bpf - (bpf > 1 ? 3 : 0);          // S/8: not whole frames where a frame spans more than one byte
        const size_t declared = (musicBytes * 8) / static_cast<size_t>(R);   // floor(S / R)
        ASSERT_EQ(declared, musicBytes / bpf);
        const std::vector<uint8_t> music(mod.begin(), mod.begin() + static_cast<long>(musicBytes));
        std::vector<uint8_t> padded = music;
        padded.resize(((musicBytes + 4095) / 4096) * 4096 + (musicBytes % 4096 == 0 ? 4096 : 0), 0x00);
        ASSERT_GT(padded.size(), musicBytes);

        auto run = [&](const std::vector<uint8_t>& bytes, size_t fed) {
            MultiStageDsdDecimator d(R, 1, 0);
            std::vector<double> y;
            const std::vector<std::vector<uint8_t>> ch = {std::vector<uint8_t>(bytes.begin(), bytes.begin() + static_cast<long>(fed))};
            EXPECT_TRUE(FeedChunked(d, ch, kRefillBytesPerChannel, &y));
            const FlushResult f = FlushAll(d, 64);
            EXPECT_TRUE(f.finite && !f.overrun);
            y.insert(y.end(), f.y.begin(), f.y.end());
            const size_t trim = static_cast<size_t>(d.leadingTrimFrames());
            EXPECT_GE(y.size(), trim + declared);
            y.resize(std::max(y.size(), trim + declared), 0.0);
            return std::vector<double>(y.begin() + static_cast<long>(trim), y.begin() + static_cast<long>(trim + declared));
        };
        const std::vector<double> unpadded = run(music, music.size());
        const std::vector<double> clamped = run(padded, musicBytes);
        const std::vector<double> unclamped = run(padded, padded.size());
        ASSERT_EQ(unpadded.size(), declared);
        ASSERT_EQ(clamped.size(), declared);
        ASSERT_EQ(unclamped.size(), declared);

        EXPECT_EQ(std::memcmp(clamped.data(), unpadded.data(), declared * sizeof(double)), 0) << "the clamped padded file differs from the unpadded music";
        double worstTail = 0.0, worstHead = 0.0;
        for (size_t m = 0; m < declared; ++m) {
            const double d = std::fabs(unclamped[m] - unpadded[m]);
            if (m + 64 >= declared) worstTail = std::max(worstTail, d);
            if (m < 64) worstHead = std::max(worstHead, d);
        }
        std::printf("[G2B-clamp] %-7s declared=%zu unclamped worst tail diff=%.3e head diff=%.3e\n", kRates[rate].name, declared, worstTail, worstHead);
        EXPECT_GT(worstTail, 1e-3) << "POSITIVE CONTROL: the unclamped padding must reach the delivered tail, or the defect this clamp cures is not real";
        EXPECT_EQ(worstHead, 0.0) << "the padding cannot reach the head of the stream";
    }
}

