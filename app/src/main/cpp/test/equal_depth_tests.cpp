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

// Host tests of the EQ and convolver in float64.
//
// Target `equal_depth_tests` (vector) and `equal_depth_tests_scalar` (-DEQUAL_DEPTH_SCALAR, runs EqualDepthGoldens.* only): the production
// eq_processor.cpp (+ fir_synthesis / convolver / fft_real / resampler_trig, linked as they ship) driven on the host through the test/jni_host
// stubs. Three readings per cell: the EXACT double-double reference (equal_depth_reference.h), the scipy float64 PEER
// (tools/resampler_bench/equal_depth_peer.py), and the frozen baseline float32 unit (test/equal_depth_prerite.generated.h, frozen from the original float32 sources).
//
// SUITES
//   EqualDepthDesign      every band publishes the nearest filter of the +-1-ulp lattice around the correctly rounded design (not the correctly rounded point itself), bit for bit equal to the mpmath oracle over the cells, a 2,160-band sweep and two named witnesses; 0 dB peaks and shelves are unity; the Q clamp; lattice and kernel contract.
//   EqualDepthReference   the reference is itself TRUE (matches an mpmath 400-bit oracle to 1e-29) and the inputs are legal.
//   EqualDepthDepth       double <= float32 at every cell (absolute figures printed), and did float32 exceed the output word's rounding?.
//   EqualDepthPeer        peer parity: per filter setting, over 16 deterministic realizations, the double unit's power-mean error is at or below
//                         scipy float64 sosfilt on the SAME coefficients, both pooled over all inputs AND over the continuous inputs (sine + noise); no band.
//   EqualDepthNamedPeer   (bench, opt-in by executable path) the same peer parity against FFmpeg biquad precision=f64 and CamillaDSP Biquad Free.
//   EqualDepthKernels     the per-type kernel spellings (K3 / K2 / Q2 / E) are each reached, bit-exact against a scalar emulation, and the Q2 guard falls back to E.
//   EqualDepthGoldens     committed FNV-1a 64 digests of the DOUBLE face, scalar twin == vector, frame-count invariance, smoothing.
//   EqualDepthSourceScan  no libm transcendental (eq_processor.cpp, deep_simd.h, dd_math.h), #error under __FAST_MATH__, the CMake property line.
//   EqualDepthClamp       the one declared behaviour change: gains and preamp are clamped at +-200 dB, finite output.
//   EqualDepthFreezer     (env-gated, excluded from ctest) emits the goldens header.
//
// Conventions of every cell: one silent frame is processed first (it consumes the unit's one-call coefficient smoothing, whose first call runs
// at t = 0), then the 8,192-frame input in ONE call. Preamp and headroom are 0 dB, so the unit's pre-gain is the auto-attenuation alone.

#ifndef _CRT_SECURE_NO_WARNINGS
#define _CRT_SECURE_NO_WARNINGS  // std::getenv on the MSVC CRT
#endif

#include "convolver.h"
#include "convolver_cfft.h"
#include "resampler_fft.h"
#include "eq_processor.h"
#include "equal_depth_conv_goldens.generated.h"
#include "equal_depth_conv_reference.h"
#include "equal_depth_g2_prerite.generated.h"
#include "equal_depth_goldens.generated.h"
#include "equal_depth_prerite.generated.h"
#include "equal_depth_reference.h"
#include "equal_depth_reference_check.generated.h"
#include "fir_synthesis.h"

#include <gtest/gtest.h>

#include <atomic>
#include <thread>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <tuple>
#include <type_traits>
#include <chrono>
#include <numeric>
#include <set>
#include <filesystem>
#include <iterator>
#include <limits>
#include <map>
#include <fstream>
#include <regex>
#include <sstream>
#include <string>
#include <vector>

#ifdef _WIN32
#include <process.h>
#define ED_GETPID _getpid
#else
#include <sys/wait.h>
#include <unistd.h>
#define ED_GETPID getpid
#endif

#ifndef EQUAL_DEPTH_TESTS_PYTHON
#define EQUAL_DEPTH_TESTS_PYTHON "python"
#endif
#ifndef EQUAL_DEPTH_TESTS_REPO_ROOT
#error "EQUAL_DEPTH_TESTS_REPO_ROOT is defined by CMake (equal_depth_tests target)"
#endif
#ifndef EQUAL_DEPTH_TESTS_CPP_DIR
#error "EQUAL_DEPTH_TESTS_CPP_DIR is defined by CMake (equal_depth_tests target)"
#endif

int g_logErrors = 0;  // the jni_host <android/log.h> stub counts error-priority lines here

// No allocation in process: the global allocation functions are replaced by counting ones for this binary. The count only runs inside a window a test opens
// (g_countAllocs), so gtest's and the setup code's own allocations are never charged to a unit.
static std::atomic<long long> g_allocCount{0};
static std::atomic<bool> g_countAllocs{false};
void* operator new(std::size_t n) {
    if (g_countAllocs.load(std::memory_order_relaxed)) g_allocCount.fetch_add(1, std::memory_order_relaxed);
    if (void* p = std::malloc(n ? n : 1)) return p;
    throw std::bad_alloc();
}
void* operator new[](std::size_t n) { return operator new(n); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }

using namespace equal_depth;

static_assert(sizeof(kPreRite) / sizeof(kPreRite[0]) == kCellCount, "equal_depth_prerite.generated.h must cover every cell: re-freeze it with equal_depth_freezer.cpp from the PRE-RITE sources");
static_assert(sizeof(kGoldenOut) / sizeof(kGoldenOut[0]) == kCellCount, "equal_depth_goldens.generated.h must cover every cell: re-emit it (EqualDepthFreezer.EmitGoldens)");
static_assert(sizeof(kG2PreRite) / sizeof(kG2PreRite[0]) == kConvCellCount, "equal_depth_g2_prerite.generated.h must cover every G2 cell: re-freeze it with equal_depth_freezer.cpp g2 from the PRE-RITE sources");
static_assert(sizeof(kConvGoldenOut) / sizeof(kConvGoldenOut[0]) == kConvCellCount, "equal_depth_conv_goldens.generated.h must cover every G2 cell: re-emit it (EqualDepthFreezer.EmitConvGoldens)");

namespace {

// ----------------------------------------------------------------------------------------------------------------------------
// Helpers
// ----------------------------------------------------------------------------------------------------------------------------
std::string ReadAll(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    std::ostringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

/** Runs `cmd` through the shell; exit code, or -1 when it could not be run (precedent: dsd_decimator_tests.cpp RunShell). */
int RunShell(const std::string& cmd) {
#ifdef _WIN32
    return std::system(("\"" + cmd + "\"").c_str());  // cmd.exe strips one outer pair of quotes
#else
    const int rc = std::system(cmd.c_str());
    if (rc == -1) return -1;
    return WIFEXITED(rc) ? WEXITSTATUS(rc) : -1;
#endif
}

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

std::string Py() { return std::string("\"") + EQUAL_DEPTH_TESTS_PYTHON + "\" -I "; }

/** A failure that NAMES the missing python module, or success. A missing precondition is RED, never a skip. */
::testing::AssertionResult PythonImports() {
    const char* const modules[] = {"numpy", "scipy"};
    for (const char* m : modules) {
        if (RunShell(Py() + "-c \"import " + m + "\"") != 0)
            return ::testing::AssertionFailure() << "PRECONDITION: the interpreter \"" << EQUAL_DEPTH_TESTS_PYTHON << "\" cannot import '" << m
                                                 << "' (install tools/resampler_bench/requirements.txt, or pass -DEQUAL_DEPTH_TESTS_PYTHON=<interpreter>)";
    }
    return ::testing::AssertionSuccess();
}

NativeEqState* ConfigureUnit(NativeEqState* st, const Cell& cell, float gainScale = 1.0f) {
    float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
    int type[kMaxBands];
    bool en[kMaxBands];
    for (int i = 0; i < cell.bandCount; ++i) {
        freq[i] = cell.bands[i].freq;
        gain[i] = cell.bands[i].gainDb * gainScale;
        q[i] = cell.bands[i].q;
        type[i] = cell.bands[i].type;
        en[i] = true;
    }
    eq_configure(st, freq, gain, q, type, en, cell.bandCount, 0.0f, 0.0f, EQ_MODE_PARAMETRIC);
    return st;
}

/** Create + configure PARAMETRIC + consume the first-call smoothing with one silent frame (on the double face; the smoothing state is shared). */
NativeEqState* MakeUnit(const Cell& cell, int channels = 2) {
    NativeEqState* st = eq_create(kMaxBands, channels, cell.sampleRate);
    ConfigureUnit(st, cell);
    double z[2] = {0.0, 0.0};
    eq_process_double(st, z, channels);
    return st;
}

std::vector<double> Widen(const std::vector<float>& x) { return std::vector<double>(x.begin(), x.end()); }

std::vector<double> RunDoubleFace(const Cell& cell, const std::vector<float>& in) {
    NativeEqState* st = MakeUnit(cell);
    std::vector<double> y = Widen(in);
    eq_process_double(st, y.data(), static_cast<int>(y.size()));
    eq_destroy(st);
    return y;
}

std::vector<float> RunFloatExit(const Cell& cell, const std::vector<float>& in) {
    NativeEqState* st = MakeUnit(cell);
    std::vector<float> y = in;
    eq_process(st, y.data(), static_cast<int>(y.size()));
    eq_destroy(st);
    return y;
}

/** The unit's published coefficient snapshot: [pre_gain, band_count, then per band b0 b1 b2 a1 a2] as doubles. */
std::vector<double> UnitCoefficients(const NativeEqState* st) {
    const EqConfigSnapshot& s = st->buffers[st->front_index.load()];
    std::vector<double> v;
    v.push_back(static_cast<double>(s.pre_gain_linear));
    v.push_back(static_cast<double>(s.band_count));
    for (int i = 0; i < s.band_count; ++i) {
        v.push_back(static_cast<double>(s.coeffs[i].b0));
        v.push_back(static_cast<double>(s.coeffs[i].b1));
        v.push_back(static_cast<double>(s.coeffs[i].b2));
        v.push_back(static_cast<double>(s.coeffs[i].a1));
        v.push_back(static_cast<double>(s.coeffs[i].a2));
    }
    return v;
}

uint64_t DigestCoefficients(const NativeEqState* st) {
    const std::vector<double> v = UnitCoefficients(st);
    return fnv1a64(v.data(), v.size() * sizeof(double));
}

/** The references, computed once per process (a few hundred ms of double-double). */
const Reference& RefOf(int cell, int input) {
    static std::vector<Reference> cache;
    if (cache.empty()) {
        for (int c = 0; c < kCellCount; ++c)
            for (int i = 0; i < kInputCount; ++i) cache.push_back(referenceRun(cells()[static_cast<size_t>(c)], makeInput(i, cells()[static_cast<size_t>(c)].sampleRate)));
    }
    return cache[static_cast<size_t>(cell * kInputCount + input)];
}

/** The peer-parity cell table: the 10 cells (the freezer, the goldens, the baseline fixture and the oracle key on exactly those, and stay unchanged) PLUS three ordinary-setting HIGH_PASS cells
 *  (Q = float32 1/sqrt 2 = 0.70710676908493042) that only the peer-parity test reads: the settings on which nearest-filter coefficients can defeat the K3 kernel's rounding cancellation (b1 = -2 b0, b2 = b0). */
const std::vector<Cell>& V2Cells() {
    static const std::vector<Cell> table = [] {
        std::vector<Cell> t = cells();
        auto hp = [&t](const char* name, int fs, float f) {
            Cell c{};
            c.name = name;
            c.sampleRate = fs;
            c.bandCount = 1;
            c.bands[0] = {f, 0.0f, kQButterworth, kHighPass};
            t.push_back(c);
        };
        hp("hp80Hz_Q0.7071_44k1", 44100, 80.0f);
        hp("hp30Hz_Q0.7071_96k", 96000, 30.0f);
        hp("hp20Hz_Q0.7071_44k1", 44100, 20.0f);
        return t;
    }();
    return table;
}
inline int V2CellCount() { return static_cast<int>(V2Cells().size()); }

std::string CellTag(int c, int i) {
    return std::string(cells()[static_cast<size_t>(c)].name) + "/" + inputName(i);
}

// ----------------------------------------------------------------------------------------------------------------------------
// The peers (equal_depth_peer.py): scipy float64 sosfilt in the default suite; FFmpeg biquad precision=f64 and CamillaDSP Biquad Free on the
// bench (EqualDepthNamedPeer). Each runs once per process, outputs cached by peer.
// ----------------------------------------------------------------------------------------------------------------------------
struct PeerRun {
    bool ok = false;
    std::string detail;
    double seconds = 0.0;
    std::vector<std::vector<double>> out;  // [cell * kInputCount + input]: kRealizations consecutive stereo outputs
};

/** The peer-parity ensemble through one peer in ONE python invocation: for every (cell, input), the kRealizations inputs concatenated, widened exactly.
 *  `peer` is "scipy", "ffmpeg" or "camilladsp"; `exe` names the external peer's executable (empty for scipy). */
const PeerRun& Peer(const std::string& peer = "scipy", const std::string& exe = "") {
    static std::map<std::string, PeerRun> runs;
    const auto found = runs.find(peer);
    if (found != runs.end()) return found->second;
    PeerRun& run = runs[peer];
    const auto t0 = std::chrono::steady_clock::now();
    namespace fs = std::filesystem;
    const fs::path dir = fs::temp_directory_path() / ("equal_depth_peer_" + peer + "_" + std::to_string(ED_GETPID()));
    std::error_code ec;
    fs::create_directories(dir, ec);
    for (int c = 0; c < V2CellCount(); ++c) {
        const Cell& cell = V2Cells()[static_cast<size_t>(c)];
        NativeEqState* st = MakeUnit(cell);
        const std::vector<double> co = UnitCoefficients(st);
        eq_destroy(st);
        std::ofstream(dir / ("coef_" + std::to_string(c) + ".bin"), std::ios::binary).write(reinterpret_cast<const char*>(co.data()), static_cast<std::streamsize>(co.size() * sizeof(double)));
        {   // the band parameters for the -design peers: the cell's float32 values WIDENED to double, %.17g (the exact double; %.9g round-trips a float32 only when read back as float32, and the peers read double)
            std::ofstream spec(dir / ("spec_" + std::to_string(c) + ".txt"));
            char line[128];
            spec << cell.sampleRate << "\n";
            for (int b = 0; b < cell.bandCount; ++b) {
                std::snprintf(line, sizeof line, "%d %.17g %.17g %.17g\n", cell.bands[b].type, static_cast<double>(cell.bands[b].freq), static_cast<double>(cell.bands[b].gainDb),
                              static_cast<double>(cell.bands[b].q));
                spec << line;
            }
        }
        for (int i = 0; i < kInputCount; ++i) {
            std::vector<double> all;
            for (int r = 0; r < kRealizations; ++r) {
                const std::vector<double> x = Widen(makeInputRealization(i, cell.sampleRate, r));
                all.insert(all.end(), x.begin(), x.end());
            }
            std::ofstream(dir / ("in_" + std::to_string(c) + "_" + std::to_string(i) + ".bin"), std::ios::binary)
                .write(reinterpret_cast<const char*>(all.data()), static_cast<std::streamsize>(all.size() * sizeof(double)));
        }
    }
    const std::string script = std::string(EQUAL_DEPTH_TESTS_REPO_ROOT) + "/tools/resampler_bench/equal_depth_peer.py";
    std::string text;
    const std::string peerArgs = " " + peer + (exe.empty() ? std::string() : " \"" + exe + "\"");
    const int rc = RunCapture(Py() + "\"" + script + "\" \"" + dir.string() + "\" " + std::to_string(V2CellCount()) + " " + std::to_string(kInputCount) + " " + std::to_string(kRealizations) + peerArgs + " 2>&1", &text);
    run.detail = text;
    if (rc == 0) {
        run.ok = true;
        for (int c = 0; c < V2CellCount() && run.ok; ++c)
            for (int i = 0; i < kInputCount; ++i) {
                std::string b = ReadAll((dir / ("out_" + std::to_string(c) + "_" + std::to_string(i) + ".bin")).string());
                std::vector<double> y(b.size() / sizeof(double));
                std::memcpy(y.data(), b.data(), y.size() * sizeof(double));
                if (y.size() != static_cast<size_t>(kRealizations) * kFrames * kChannels) run.ok = false;
                run.out.push_back(std::move(y));
            }
    }
    fs::remove_all(dir, ec);
    run.seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    return run;
}

// ----------------------------------------------------------------------------------------------------------------------------
// Source scanning
// ----------------------------------------------------------------------------------------------------------------------------
/** Source with // and block comments and string / char literals blanked (newlines kept, so line structure survives). */
std::string StripCommentsAndLiterals(const std::string& s) {
    std::string o = s;
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        if (s[i] == '/' && i + 1 < n && s[i + 1] == '/') {
            while (i < n && s[i] != '\n') o[i++] = ' ';
        } else if (s[i] == '/' && i + 1 < n && s[i + 1] == '*') {
            o[i++] = ' ';
            o[i++] = ' ';
            while (i < n && !(s[i] == '*' && i + 1 < n && s[i + 1] == '/')) {
                if (s[i] != '\n') o[i] = ' ';
                ++i;
            }
            if (i < n) { o[i++] = ' '; if (i < n) o[i++] = ' '; }
        } else if (s[i] == '"' || s[i] == '\'') {
            const char q = s[i];
            ++i;
            while (i < n && s[i] != q && s[i] != '\n') {
                if (s[i] == '\\' && i + 1 < n) o[i++] = ' ';
                o[i++] = ' ';
            }
            if (i < n && s[i] == q) ++i;
        } else {
            ++i;
        }
    }
    return o;
}

const char* const kBannedLibm[] = {"sin",  "cos",  "tan",   "asin",  "acos", "atan",  "atan2", "sinh", "cosh", "tanh", "asinh", "acosh", "atanh", "exp",
                                   "exp2", "expm1", "log",  "log2",  "log10", "log1p", "pow",   "cbrt", "hypot", "erf",  "erfc",  "tgamma", "lgamma", "sincos"};

bool IsIdentChar(char c) { return std::isalnum(static_cast<unsigned char>(c)) || c == '_'; }

/** Every libm transcendental CALL in `code` (comments already stripped): `name(`, `name` + f / l suffix, `std::name(`, `::name(`. A call qualified by any
 *  OTHER namespace (resampler_trig::cos) or reached through `.` / `->` is not libm. Returns "line:name" entries. */
std::vector<std::string> FindLibmCalls(const std::string& code) {
    std::vector<std::string> hits;
    int line = 1;
    const size_t n = code.size();
    for (size_t i = 0; i < n;) {
        if (code[i] == '\n') { ++line; ++i; continue; }
        if (!(std::isalpha(static_cast<unsigned char>(code[i])) || code[i] == '_')) { ++i; continue; }
        size_t j = i;
        while (j < n && IsIdentChar(code[j])) ++j;
        const std::string id = code.substr(i, j - i);
        size_t k = j;
        while (k < n && (code[k] == ' ' || code[k] == '\t')) ++k;
        bool banned = false;
        if (k < n && code[k] == '(') {
            for (const char* b : kBannedLibm) {
                const std::string name = b;
                if (id == name || id == name + "f" || id == name + "l") { banned = true; break; }
            }
        }
        if (banned) {
            // What precedes the identifier decides whether it is libm.
            size_t p = i;
            while (p > 0 && (code[p - 1] == ' ' || code[p - 1] == '\t')) --p;
            bool libm = true;
            if (p >= 1 && code[p - 1] == '.') libm = false;
            else if (p >= 2 && code[p - 1] == '>' && code[p - 2] == '-') libm = false;
            else if (p >= 2 && code[p - 1] == ':' && code[p - 2] == ':') {
                size_t q = p - 2;
                while (q > 0 && (code[q - 1] == ' ' || code[q - 1] == '\t')) --q;
                size_t r = q;
                while (r > 0 && IsIdentChar(code[r - 1])) --r;
                const std::string qual = code.substr(r, q - r);
                libm = qual.empty() || qual == "std";
            }
            if (libm) hits.push_back(std::to_string(line) + ":" + id);
        }
        i = j;
    }
    return hits;
}

/** `#if ... __FAST_MATH__ ...` immediately followed by `#error`. */
bool HasFastMathError(const std::string& code) {
    static const std::regex re(R"(#[ \t]*if[^\n]*__FAST_MATH__[^\n]*\n[ \t]*#[ \t]*error)");
    return std::regex_search(code, re);
}

/** Does any set_source_files_properties(...) block name `file` with COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}"? (CMake comments stripped.) */
bool HasCascadeOptionsProperty(const std::string& cmake, const std::string& file) {
    std::string stripped;
    std::istringstream in(cmake);
    for (std::string ln; std::getline(in, ln);) {
        const size_t h = ln.find('#');
        stripped += (h == std::string::npos ? ln : ln.substr(0, h)) + "\n";
    }
    size_t at = 0;
    while ((at = stripped.find("set_source_files_properties(", at)) != std::string::npos) {
        const size_t end = stripped.find(')', at);
        if (end == std::string::npos) break;
        const std::string block = stripped.substr(at, end - at);
        if (block.find(file) != std::string::npos && block.find("PROPERTIES") != std::string::npos &&
            block.find("COMPILE_OPTIONS \"${RESAMPLER_CASCADE_COMPILE_OPTIONS}\"") != std::string::npos)
            return true;
        at = end;
    }
    return false;
}

std::string CppFile(const char* name) { return std::string(EQUAL_DEPTH_TESTS_CPP_DIR) + "/" + name; }

bool AllFinite(const std::vector<double>& v) {
    for (double d : v)
        if (!std::isfinite(d)) return false;
    return true;
}
bool AllFinite(const std::vector<float>& v) {
    for (float d : v)
        if (!std::isfinite(d)) return false;
    return true;
}

}  // namespace

// ================================================================================================================================
// EqualDepthReference
// ================================================================================================================================

// TA1 (what tested): compares equal_depth_reference.h (dd pi / ln2 / ln10, the dd Cookbook design of every band of the 10 cells, and the dd pre-gain) with
//   the mpmath 400-bit oracle committed in equal_depth_reference_check.generated.h; asserts relative difference <= 1e-29 (dd carries ~1e-32), and that
//   the dd constants are exact.
// TA2 (user-observable): the depth, peer-parity and output-word figures reported for the EQ ("the EQ is N dB cleaner than before") are measured against this reference;
//   if the reference itself were wrong, the report would tell a listener the EQ is better or worse than it is.
// TA3 (semantics): the exact reference in double-double, independent of long double; peer parity needs a TRUE yardstick; fidelity truth -- no "probably fine" figure.
TEST(EqualDepthReference, DoubleDoubleDesignMatchesMpmathOracle) {
    auto rel = [](DD a, const DDConst& b) {
        const DD d = ddSub(a, {b.hi, b.lo});
        return std::fabs(d.hi) / std::fabs(b.hi == 0.0 ? 1.0 : b.hi);
    };
    EXPECT_LE(rel(kPi, kOracleConstants[0]), 1e-31);
    EXPECT_LE(rel(kLn2, kOracleConstants[1]), 1e-31);
    EXPECT_LE(rel(kLn10, kOracleConstants[2]), 1e-31);
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cells()[static_cast<size_t>(c)];
        EXPECT_LE(rel(preGainDD(cell), kOraclePreGain[c]), 1e-29) << cell.name << " pre-gain";
        for (int b = 0; b < cell.bandCount; ++b) {
            const DDCoeffs d = designDD(cell.bands[b], cell.sampleRate);
            const DD v[5] = {d.b0, d.b1, d.b2, d.a1, d.a2};
            for (int k = 0; k < 5; ++k) EXPECT_LE(rel(v[k], kOracleCoeffs[c][b][k]), 1e-29) << cell.name << " band " << b << " coeff " << k;
        }
        // The oracle table also pins the cell table itself: bands past bandCount are zero in the oracle.
        for (int b = cell.bandCount; b < kMaxBands; ++b)
            for (int k = 0; k < 5; ++k) EXPECT_EQ(kOracleCoeffs[c][b][k].hi, 0.0) << cell.name << " oracle has a band the cell table lacks";
    }
}

// TA1 (what tested): generates the 3 inputs of each of the 4 sample rates; asserts every |sample| < 1 (full-scale safe), L differs from R, the sine and
//   noise are non-silent, the noise RMS is 0.1 +- 2 percent (-20 dBFS), the impulse has exactly its two non-zero samples, and a regeneration is bit-identical.
// TA2 (user-observable): the cells feed the EQ a legal programme signal (never clipped, never silent, a real stereo image), so a "clean" reading
//   is not an artefact of a degenerate input and a lane mix-up (L into R) would show.
// TA3 (semantics): inputs: 8,192 frames of a sine, seeded noise and an impulse, L/R differing; determinism of the dd-built sine (no libm).
TEST(EqualDepthReference, InputsAreLegalStereoAndDeterministic) {
    for (const Cell& cell : cells()) {
        for (int in = 0; in < kInputCount; ++in) {
            const std::vector<float> x = makeInput(in, cell.sampleRate);
            ASSERT_EQ(x.size(), static_cast<size_t>(kFrames) * kChannels);
            EXPECT_EQ(x, makeInput(in, cell.sampleRate)) << inputName(in) << " not deterministic";
            double sl = 0.0, sr = 0.0, mx = 0.0;
            bool differ = false;
            int nonzero = 0;
            for (int n = 0; n < kFrames; ++n) {
                const double l = x[2 * n], r = x[2 * n + 1];
                sl += l * l;
                sr += r * r;
                mx = std::max(mx, std::max(std::fabs(l), std::fabs(r)));
                differ = differ || (l != r);
                nonzero += (l != 0.0) + (r != 0.0);
            }
            EXPECT_LT(mx, 1.0) << cell.name << "/" << inputName(in);
            EXPECT_TRUE(differ) << cell.name << "/" << inputName(in) << ": L == R everywhere";
            if (in == 2) EXPECT_EQ(nonzero, 2);
            else EXPECT_GT(sl, 0.0);
            if (in == 1) {
                EXPECT_NEAR(std::sqrt(sl / kFrames), 0.1, 0.002);
                EXPECT_NEAR(std::sqrt(sr / kFrames), 0.1, 0.002);
            }
        }
    }
}

// ================================================================================================================================
// EqualDepthDepth -- depth against float32 and against the output word
// ================================================================================================================================

// TA1 (what tested): for each of the 10 cells x 3 inputs x 2 channels, runs the live unit (one silent priming frame, then 8,192 frames in one call) on the
//   DOUBLE face (eq_process_double) and through the float entry (eq_process), measures RMS and peak error against the double-double reference in dB
//   re the reference RMS, and asserts: double-face RMS and peak <= the frozen baseline float32 unit's RMS and peak; float-exit RMS <= the baseline RMS.
//   Prints the absolute figure of every cell, and the output-word statement per cell (the float32 unit's RMS error vs the float32 output word's own rounding,
//   i.e. the error of rounding the reference to float32; EXCEEDS when more than 3 dB above it, i.e. the unit's internal error power exceeds the
//   rounding's). Also asserts the live reference reproduces the frozen reference RMS (drift alarm on the fixture).
// TA2 (user-observable): the parametric EQ's output is closer to the mathematically exact filtered signal than the float32 baseline at every
//   sampled setting -- a low-frequency, high-Q, high-rate band no longer shifts or colours the sound (the float32 baseline error at 20 Hz / 768 kHz was
//   tens of dB above the rounding floor), and no setting got worse.
// TA3 (semantics): depth: double <= float32, absolute figure reported, no absolute floor imposed (a narrow IIR at a high rate is bounded by
//   the conditioning of its own coefficients); honesty of the gain: a release note claims only what the output-word lines show; whole-unit float64.
TEST(EqualDepthDepth, V1_DoubleUnitNoWorseThanFloat32_V5_Statement) {
    std::printf("\n%-34s %-8s %2s | %9s | %9s %9s | %9s | %9s | %s\n", "cell", "input", "ch", "f32 rms", "dbl rms", "dbl peak", "exit rms", "floor rms", "V5 (f32 vs output-word rounding)");
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cells()[static_cast<size_t>(c)];
        for (int i = 0; i < kInputCount; ++i) {
            SCOPED_TRACE(CellTag(c, i));
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const Reference& ref = RefOf(c, i);
            const Err dbl = measure(RunDoubleFace(cell, x).data(), ref);
            const Err ext = measure(RunFloatExit(cell, x).data(), ref);
            const Err flo = roundingFloor(ref);
            const PreRiteReading& pre = kPreRite[c][i];
            for (int ch = 0; ch < 2; ++ch) {
                EXPECT_NEAR(ref.hi.empty() ? 0.0 : dbl.refRms[ch], pre.refRms[ch], pre.refRms[ch] * 1e-13) << "reference drifted from the frozen fixture";
                EXPECT_LE(dbl.rmsDb[ch], pre.rmsDb[ch]) << "V1: double-face RMS error worse than the pre-rite float32 unit, ch " << ch;
                EXPECT_LE(dbl.peakDb[ch], pre.peakDb[ch]) << "V1: double-face peak error worse than the pre-rite float32 unit, ch " << ch;
                EXPECT_LE(ext.rmsDb[ch], pre.rmsDb[ch]) << "V1: float-exit RMS error worse than the pre-rite float32 unit, ch " << ch;
                const double over = pre.rmsDb[ch] - flo.rmsDb[ch];
                std::printf("%-34s %-8s %2d | %9.2f | %9.2f %9.2f | %9.2f | %9.2f | %s (%+.1f dB over the word)\n", cell.name, inputName(i), ch, pre.rmsDb[ch],
                            dbl.rmsDb[ch], dbl.peakDb[ch], ext.rmsDb[ch], flo.rmsDb[ch], over > 3.0 ? "EXCEEDS" : "AT-FLOOR", over);
            }
        }
    }
}

// ================================================================================================================================
// EqualDepthPeer -- peer parity
// ================================================================================================================================

// TA1 (what tested): peer parity. For each of the 13 filter
//   settings (the 7 base cells, the 3 guard cells: HP 200 Hz Q 0.7071, LP 17640 Hz Q 0.5, PEAK 17640 Hz Q 0.5 -20 dB, all at 44.1 kHz, and the 3 ordinary-setting
//   HIGH_PASS cells that only this test reads: hp80Hz_Q0.7071_44k1, hp30Hz_Q0.7071_96k, hp20Hz_Q0.7071_44k1 -- where nearest-filter coefficients can break the symmetry K3 needs), the 3 inputs
//   (sine, noise, impulse) x 16 DETERMINISTIC realizations each (sine: 16 phase offsets of both channels; noise: 16 distinct xorshift64* seeds; impulse: 16 positions and
//   amplitudes; realization 0 is the single-realization input of the other suites) go, widened exactly, to BOTH the live double-face unit and scipy.signal.sosfilt (float64,
//   shelled out in ONE `python -I` call) running the unit's OWN published double coefficients and pre-gain. Each realization's error against the double-double reference is an
//   error POWER relative to the reference power (per channel). Every cell ASSERTS BOTH (a) its POOLED figure, 10 log10 of the mean over all 96 powers (3 inputs x 16 x 2 channels),
//   and (b) its CONTINUOUS figure, the same over sine and noise only (64 powers), at or below the peer's -- NO band, NO absolute floor, NO aggregate clause. The impulse is a
//   free decay that dominates the pooled power-mean and, alone, hid the HP defect, which is why (b) exists. Every per-input row (impulse included) is PRINTED, not asserted.
//   A cell behind on either figure FAILS the test and is printed by name with both figures. scipy is a black box (its source is never read). The guard cells confirm the
//   per-type kernels: the OLD single (E) spelling measured behind there in the design search (HP 200 Hz continuous: E sine +0.45 dB / noise +0.21 dB behind the peer),
//   so (b) at that cell fails for E and holds for K3.
// TA2 (user-observable): the new EQ is at least as accurate as the standard open-source float64 filter implementation a listener's other software would run, at every filter
//   setting -- including a high-pass or low-pass and a steep peak near the band edges that real presets use -- judged on the method and not on one lucky or unlucky rounding
//   realization (a single realization of a recursion at its rounding floor measures luck), and judged on continuous programme material, not only on a free decay.
// TA3 (semantics): peer parity is the floor (inferior anywhere fails; superiority is reported where it holds): an ensemble
//   power-mean per cell, the cell being the filter setting, asserted pooled and continuous, no tolerance; the known residuals
//   (periodic tones on a high-Q resonance; the impulse-family pockets) are not asserted here; peers are yardsticks, never copied or read.
//   The PRECONDITION on numpy / scipy stays RED when missing (never a skip).
/** The peer-parity body, shared by the scipy peer (default suite) and the named peers (EqualDepthNamedPeer, the bench): one peer, all 10 cells. */
static void V2AgainstPeer(const std::string& peerName, const std::string& exe) {
    ASSERT_TRUE(PythonImports());
    const auto t0 = std::chrono::steady_clock::now();
    const PeerRun& peer = Peer(peerName, exe);
    ASSERT_TRUE(peer.ok) << "the " << peerName << " peer helper failed: " << peer.detail;
    std::printf("\n%s", peer.detail.c_str());
    std::printf("V2 ensemble: %d realizations per input; peer batch wall %.1f s\n", kRealizations, peer.seconds);
    std::printf("%-36s %-10s | %10s %10s | %9s | %s\n", "cell", "input", "unit (dB)", "peer (dB)", "margin", "V2");
    std::string behind;
    int cellsAhead = 0, cellsBehind = 0;
    for (int c = 0; c < V2CellCount(); ++c) {
        const Cell& cell = V2Cells()[static_cast<size_t>(c)];
        double sumU[kInputCount] = {}, sumP[kInputCount] = {};
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<double>& pout = peer.out[static_cast<size_t>(c * kInputCount + i)];
            for (int r = 0; r < kRealizations; ++r) {
                const std::vector<float> x = makeInputRealization(i, cell.sampleRate, r);
                const Reference ref = referenceRun(cell, x);
                const Err eu = measure(RunDoubleFace(cell, x).data(), ref);
                const Err ep = measure(pout.data() + static_cast<size_t>(r) * kFrames * kChannels, ref);
                for (int ch = 0; ch < 2; ++ch) {
                    sumU[i] += std::pow(10.0, eu.rmsDb[ch] / 10.0);
                    sumP[i] += std::pow(10.0, ep.rmsDb[ch] / 10.0);
                }
            }
            const double n = 2.0 * kRealizations;
            const double u = 10.0 * std::log10(sumU[i] / n), p = 10.0 * std::log10(sumP[i] / n);
            std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | row %s (printed, not asserted)\n", cell.name, inputName(i), u, p, u - p, u <= p ? "ahead" : "behind");
        }
        const double nCont = 2.0 * kRealizations * 2, nAll = 2.0 * kRealizations * kInputCount;
        const double cu = 10.0 * std::log10((sumU[0] + sumU[1]) / nCont), cp = 10.0 * std::log10((sumP[0] + sumP[1]) / nCont);
        const double pu = 10.0 * std::log10((sumU[0] + sumU[1] + sumU[2]) / nAll), pp = 10.0 * std::log10((sumP[0] + sumP[1] + sumP[2]) / nAll);
        const bool contAhead = cu <= cp, pooledAhead = pu <= pp;
        std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | CELL continuous %s\n", cell.name, "(sine+nz)", cu, cp, cu - cp, contAhead ? "AHEAD" : "BEHIND");
        std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | CELL pooled     %s\n", cell.name, "(all)", pu, pp, pu - pp, pooledAhead ? "AHEAD" : "BEHIND");
        ((contAhead && pooledAhead) ? cellsAhead : cellsBehind)++;
        if (!contAhead) behind += std::string("\n  CELL ") + cell.name + " CONTINUOUS (sine+noise): unit " + std::to_string(cu) + " dB, peer " + std::to_string(cp) + " dB (+" + std::to_string(cu - cp) + ")";
        if (!pooledAhead) behind += std::string("\n  CELL ") + cell.name + " POOLED (all inputs): unit " + std::to_string(pu) + " dB, peer " + std::to_string(pp) + " dB (+" + std::to_string(pu - pp) + ")";
    }
    const double wall = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    std::printf("V2 ENSEMBLE SUMMARY: cells ahead on both figures %d / behind on either %d; test wall %.1f s\n", cellsAhead, cellsBehind, wall);
    EXPECT_TRUE(behind.empty()) << "V2 INFERIOR (a filter setting behind the " << peerName << " peer on the 16-realization power-mean) -- goes to the Regent by name:" << behind;
    EXPECT_LE(wall, 30.0) << "the V2 test must stay within the 30 s per-test law";
}

TEST(EqualDepthPeer, V2_DoubleUnitNoWorseThanScipyFloat64Peer_EnsembleOf16) { V2AgainstPeer("scipy", ""); }

// ================================================================================================================================
// EqualDepthNamedPeer -- peer parity against the named peers, held on the BENCH
// ================================================================================================================================

// TA1 (what tested): the SAME peer parity as EqualDepthPeer above -- every cell, the 16-realization ensemble, the pooled AND the continuous figure asserted at or below the peer's,
//   against the same double-double reference -- with the peer being FFmpeg's `biquad` filter (precision=f64, its default direct form I) or CamillaDSP's Biquad Free (its
//   64-bit build), each running the unit's OWN published double coefficients and pre-gain (the pre-gain multiply is done in float64 by the driver, as for scipy). The driver
//   (tools/resampler_bench/equal_depth_peer.py) fails loudly if a peer returns its input unfiltered (FFmpeg 9.0.2 does so at channel counts without a default layout).
// TA2 (user-observable): the new EQ is at least as accurate, at every filter setting, as the float64 filters of the two programs a listener is most likely to run beside it on
//   a computer -- FFmpeg (in nearly every converter and player) and CamillaDSP (the open-source room-correction engine).
// TA3 (semantics): peer parity is the floor (inferior anywhere fails): the named peers are run on the bench, opt-in by
//   the executable's path, because their executables live outside the repository: EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg.exe>, EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp.exe>.
//   Unset, the test is SKIPPED by name (the EqualDepthFreezer precedent); the scipy peer above stays the default-suite floor. both peers are black boxes.
static std::string EnvOrEmpty(const char* name) {
    const char* v = std::getenv(name);
    return v ? std::string(v) : std::string();
}

TEST(EqualDepthNamedPeer, V2_DoubleUnitNoWorseThanFfmpegBiquadF64_EnsembleOf16) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_FFMPEG");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg executable> (campaign 13.9)";
    V2AgainstPeer("ffmpeg", exe);
}

TEST(EqualDepthNamedPeer, V2_DoubleUnitNoWorseThanCamillaDspBiquadFree_EnsembleOf16) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_CAMILLADSP");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp executable> (campaign 13.9)";
    V2AgainstPeer("camilladsp", exe);
}

// TA1 (what tested): the same peer parity, with each named peer DESIGNING every band itself from the cell's frequency, gain and Q at the cell's sample rate (FFmpeg equalizer /
//   lowshelf / highshelf / highpass / lowpass, width_type q, precision=f64; CamillaDSP Biquad Peaking / Lowshelf / Highshelf / Highpass / Lowpass by q), against the SAME
//   double-double designed reference of the cookbook form both tools also implement (shelf alpha = sin w0 / 2Q). The unit's error is its design plus its arithmetic; so is
//   the peer's. The pre-gain is the unit's (a scalar in float64, applied by the driver).
// TA2 (user-observable): a listener who dials the same band into FFmpeg or CamillaDSP gets a filter no closer to the intended one than the Engine's.
// TA3 (semantics): each peer is run two ways (the unit's own coefficients above; designing the bands itself here); the designed-reference yardstick governs; inferior anywhere fails; bench, opt-in as above.
TEST(EqualDepthNamedPeer, V2_DoubleUnitNoWorseThanFfmpegOwnDesignF64_EnsembleOf16) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_FFMPEG");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg executable> (campaign 13.9)";
    V2AgainstPeer("ffmpeg-design", exe);
}

TEST(EqualDepthNamedPeer, V2_DoubleUnitNoWorseThanCamillaDspOwnDesign_EnsembleOf16) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_CAMILLADSP");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp executable> (campaign 13.9)";
    V2AgainstPeer("camilladsp-design", exe);
}

// ================================================================================================================================
// EqualDepthGoldens  (the scalar twin binary runs this suite)
// ================================================================================================================================

// TA1 (what tested): for each of the 30 (cell, input) pairs, FNV-1a 64 of the double-face output bytes (the whole 8,192 x 2 double buffer) and of the
//   float32 exit bytes equal the committed constants; and FNV-1a 64 of the published double coefficients plus pre-gain of each of the 10 cells equals the
//   committed constant. The scalar twin (-DEQUAL_DEPTH_SCALAR) runs the SAME test against the SAME constants, so vector == scalar == golden, 0 ulp.
// TA2 (user-observable): the EQ sounds the same on every phone and on the host: no device-dependent colouration from a libm difference, a fused-multiply-add
//   contraction or a SIMD-vs-scalar difference; a later "harmless" refactor that moves one bit of the EQ's output is caught here.
// TA3 (semantics): vector equals scalar, 0 ulp, hashed on the DOUBLE face, equal to the committed goldens; the resampler's
//   byte-pinned numeric contract extended to the EQ.
TEST(EqualDepthGoldens, DoubleFaceFloatExitAndCoefficientDigests) {
    ASSERT_TRUE(kGoldensEmitted) << "goldens not yet emitted: run EQUAL_DEPTH_EMIT_GOLDENS=<path> equal_depth_tests --gtest_filter=EqualDepthFreezer.*";
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cells()[static_cast<size_t>(c)];
        NativeEqState* st = MakeUnit(cell);
        EXPECT_EQ(DigestCoefficients(st), kGoldenCoeffs[c]) << cell.name << ": coefficients / pre-gain digest";
        eq_destroy(st);
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const std::vector<double> yd = RunDoubleFace(cell, x);
            const std::vector<float> yf = RunFloatExit(cell, x);
            EXPECT_EQ(fnv1a64(yd.data(), yd.size() * sizeof(double)), kGoldenOut[c][i].doubleFace) << CellTag(c, i) << ": double face";
            EXPECT_EQ(fnv1a64(yf.data(), yf.size() * sizeof(float)), kGoldenOut[c][i].floatExit) << CellTag(c, i) << ": float exit";
        }
    }
}

// TA1 (what tested): runs the 31-band cascade (noise) and the 20 Hz peak (sine) through eq_process_double and eq_process in ONE 8,192-frame call and again
//   in irregular calls of 1, 7, 1023, 1024, 1025, 3000 and 2112 frames (the sum, straddling the 1,024-frame sub-block boundary every way); asserts the
//   chunked output equals the whole-buffer output bit for bit on both faces.
// TA2 (user-observable): the sound does not depend on how the player happens to chunk its audio (USB packet sizes of 441 / 480 / 1764 frames, a seek, a
//   short last buffer): no click, no phase slip, no colouration at a chunk or sub-block boundary.
// TA3 (semantics): frame counts unchanged (arch.DSP.4 frame-count preservation); the sub-block seam is invisible.
TEST(EqualDepthGoldens, IrregularCallSizesEqualWholeBufferCall) {
    const int sizes[] = {1, 7, 1023, 1024, 1025, 3000, kFrames - (1 + 7 + 1023 + 1024 + 1025 + 3000)};
    for (const auto& pick : {std::pair<int, int>{6, 1}, std::pair<int, int>{0, 0}}) {
        const Cell& cell = cells()[static_cast<size_t>(pick.first)];
        SCOPED_TRACE(CellTag(pick.first, pick.second));
        const std::vector<float> x = makeInput(pick.second, cell.sampleRate);

        const std::vector<double> whole = RunDoubleFace(cell, x);
        std::vector<double> chunked = Widen(x);
        NativeEqState* st = MakeUnit(cell);
        int at = 0;
        for (int f : sizes) {
            eq_process_double(st, chunked.data() + at * kChannels, f * kChannels);
            at += f;
        }
        eq_destroy(st);
        ASSERT_EQ(at, kFrames);
        EXPECT_EQ(0, std::memcmp(whole.data(), chunked.data(), whole.size() * sizeof(double))) << "double face differs between one call and irregular calls";

        const std::vector<float> wholeF = RunFloatExit(cell, x);
        std::vector<float> chunkedF = x;
        st = MakeUnit(cell);
        at = 0;
        for (int f : sizes) {
            eq_process(st, chunkedF.data() + at * kChannels, f * kChannels);
            at += f;
        }
        eq_destroy(st);
        EXPECT_EQ(0, std::memcmp(wholeF.data(), chunkedF.data(), wholeF.size() * sizeof(float))) << "float entry differs between one call and irregular calls";
    }
}

// TA1 (what tested): runs the 31-band cascade on noise; after 1,500 frames (calls of 1000 + 500) reconfigures the SAME unit to the same bands with every
//   gain negated, then processes the remaining 6,692 frames in calls of 700, 2000, 3000 and 992; hashes the whole double-face output (and, in a second
//   identical run, the float32 exit) and compares to the committed smoothing golden. Pins the smoothing schedule (once per call, t constant within a call,
//   the first call after a configure still at the old coefficients).
// TA2 (user-observable): moving an EQ slider mid-song changes the sound the same way on every phone, and the move to float64 does not change how it changes: the
//   first buffer after a move still plays on the OLD curve and the new curve takes over at the next buffer boundary (a step at a call boundary, not a glide inside
//   a call), exactly as in the float32 unit; this pins that behaviour and does not claim it is click-free.
// TA3 (semantics): the smoothing schedule (once per call, constant t within a call) and the frame count are unchanged from the float32 unit.
TEST(EqualDepthGoldens, MidStreamReconfigureSmoothingIsPinned) {
    ASSERT_TRUE(kGoldensEmitted) << "goldens not yet emitted";
    const Cell& cell = cells()[6];
    const std::vector<float> x = makeInput(1, cell.sampleRate);
    const int first[] = {1000, 500};
    const int second[] = {700, 2000, 3000, 992};

    std::vector<double> yd = Widen(x);
    NativeEqState* st = MakeUnit(cell);
    int at = 0;
    for (int f : first) { eq_process_double(st, yd.data() + at * kChannels, f * kChannels); at += f; }
    ConfigureUnit(st, cell, -1.0f);
    for (int f : second) { eq_process_double(st, yd.data() + at * kChannels, f * kChannels); at += f; }
    eq_destroy(st);
    ASSERT_EQ(at, kFrames);

    std::vector<float> yf = x;
    st = MakeUnit(cell);
    at = 0;
    for (int f : first) { eq_process(st, yf.data() + at * kChannels, f * kChannels); at += f; }
    ConfigureUnit(st, cell, -1.0f);
    for (int f : second) { eq_process(st, yf.data() + at * kChannels, f * kChannels); at += f; }
    eq_destroy(st);

    EXPECT_EQ(fnv1a64(yd.data(), yd.size() * sizeof(double)), kGoldenSmoothing.doubleFace) << "double face";
    EXPECT_EQ(fnv1a64(yf.data(), yf.size() * sizeof(float)), kGoldenSmoothing.floatExit) << "float exit";
    // The smoothing really happened: the reconfigured run is not the unreconfigured one.
    std::vector<double> steady = RunDoubleFace(cell, x);
    EXPECT_NE(0, std::memcmp(steady.data(), yd.data(), steady.size() * sizeof(double))) << "reconfigure had no effect";
}

// TA1 (what tested): a MONO unit (channel_count 1, the scalar kernel) processes the left channel of the sine through the 31-band cascade and the 20 Hz peak
//   sine; asserts its output equals the left lane of the STEREO unit's double-face output (the two-lane vector kernel) bit for bit, and the same for the
//   noise's right channel taken as a mono signal.
// TA2 (user-observable): a mono source and a stereo source get the identical EQ curve and identical sample values; mono and stereo playback of the same
//   material never sound different through the EQ.
// TA3 (semantics): stereo runs as one v2d, mono runs scalar; vector == scalar, 0 ulp: the two kernels are one arithmetic.
TEST(EqualDepthGoldens, MonoKernelEqualsStereoLane) {
    for (const auto& pick : {std::pair<int, int>{6, 0}, std::pair<int, int>{0, 0}, std::pair<int, int>{4, 1}}) {
        const Cell& cell = cells()[static_cast<size_t>(pick.first)];
        SCOPED_TRACE(CellTag(pick.first, pick.second));
        const std::vector<float> x = makeInput(pick.second, cell.sampleRate);
        const std::vector<double> stereo = RunDoubleFace(cell, x);
        for (int ch = 0; ch < 2; ++ch) {
            std::vector<double> mono(kFrames);
            for (int n = 0; n < kFrames; ++n) mono[n] = x[2 * n + ch];
            NativeEqState* st = MakeUnit(cell, 1);
            eq_process_double(st, mono.data(), kFrames);
            eq_destroy(st);
            for (int n = 0; n < kFrames; ++n) {
                double lane = stereo[2 * n + ch];
                ASSERT_EQ(0, std::memcmp(&lane, &mono[n], sizeof(double))) << "ch " << ch << " frame " << n << ": mono " << mono[n] << " lane " << lane;
            }
        }
    }
}

// ================================================================================================================================
// EqualDepthSourceScan
// ================================================================================================================================

// TA1 (what tested): positive controls for the scanner itself: planted `std::sin(`, `cosf (`, `::pow(`, an unqualified `log10(` and a `expm1l(` are FOUND; a
//   `resampler_trig::cos(`, a `std::sqrt(`, `obj.exp(`, `p->log(`, a name inside a comment or a string, and `std::fma(` are NOT; the #error and CMake detectors
//   reject text that lacks them.
// TA2 (user-observable): n/a to a listener directly; it keeps the next scan result below meaningful -- a scanner that finds nothing is only reassuring if it
//   can find something.
// TA3 (semantics): the scan is only a pin if it can fail ("a test that can't fail proves nothing").
TEST(EqualDepthSourceScan, ScannerPositiveControl) {
    EXPECT_EQ(FindLibmCalls(StripCommentsAndLiterals("double a = std::sin(x);\nfloat b = cosf (y);\ndouble c = ::pow(x, 2.0);\ndouble d = log10(x);\nlong double e = expm1l(z);\n")).size(), 5u);
    EXPECT_TRUE(FindLibmCalls(StripCommentsAndLiterals("double a = resampler_trig::cos(x);\ndouble b = std::sqrt(x);\nauto c = obj.exp(1);\nauto d = p->log(1);\n"
                                                       "// std::sin(x) in a comment\n/* pow(x) in a block */\nconst char* s = \"cos(\";\ndouble f = std::fma(a, b, c);\n"))
                    .empty());
    EXPECT_FALSE(HasFastMathError("#if defined(__GNUC__)\n#error \"x\"\n#endif\n"));
    EXPECT_FALSE(HasFastMathError("#if defined(__FAST_MATH__)\n#endif\n"));
    EXPECT_TRUE(HasFastMathError("#if defined(__FAST_MATH__)\n#error \"x\"\n#endif\n"));
    EXPECT_FALSE(HasCascadeOptionsProperty("set_source_files_properties(a.cpp PROPERTIES COMPILE_OPTIONS \"${RESAMPLER_CASCADE_COMPILE_OPTIONS}\")", "eq_processor.cpp"));
    EXPECT_FALSE(HasCascadeOptionsProperty("# set_source_files_properties(eq_processor.cpp PROPERTIES COMPILE_OPTIONS \"${RESAMPLER_CASCADE_COMPILE_OPTIONS}\")", "eq_processor.cpp"));
    EXPECT_TRUE(HasCascadeOptionsProperty("set_source_files_properties(eq_processor.cpp PROPERTIES\n  COMPILE_OPTIONS \"${RESAMPLER_CASCADE_COMPILE_OPTIONS}\"\n)", "eq_processor.cpp"));
}

// TA1 (what tested): reads eq_processor.cpp, convolver.cpp, convolver_cfft.h (the compensated inverse), fir_synthesis.cpp, deep_simd.h and dd_math.h (the double-double kit the design is computed with), blanks comments and literals, and asserts no libm
//   transcendental CALL remains (std::-qualified, unqualified, ::-qualified, f / l-suffixed; sin cos tan asin acos atan atan2 sinh cosh tanh asinh acosh atanh exp exp2 expm1 log
//   log2 log10 log1p pow cbrt hypot erf erfc tgamma lgamma sincos); sqrt, fma and the resampler_trig:: spellings are allowed, and so are std::nearbyint and std::ldexp, which dd_math.h
//   uses and which are EXACT (a round-to-integer and a power-of-two scaling, no rounding of the value). Positive control on the REAL files: each file's text with a planted
//   `std::log(` appended is reported, so the scan of each file can fail.
// TA2 (user-observable): the EQ's curve is the same bit for bit on every phone and every Android release; a libm that rounds sin / cos / pow differently on
//   one device (the float32 graphic and parametric designs called it) cannot colour that listener's sound, since the band design is rounded once from double-double.
// TA3 (semantics): the scan covers eq_processor.cpp, convolver.cpp, fir_synthesis.cpp plus the two kits; deterministic float64; the design is in
//   double-double, whose Taylor sincos / exp are the kit's own.
TEST(EqualDepthSourceScan, NoLibmTranscendentalInEqProcessorConvolverFirSynthesisDeepSimdOrDdMath) {
    for (const char* file : {"eq_processor.cpp", "convolver.cpp", "convolver_cfft.h", "fir_synthesis.cpp", "deep_simd.h", "dd_math.h"}) {
        const std::string text = ReadAll(CppFile(file));
        ASSERT_FALSE(text.empty()) << "cannot read " << CppFile(file);
        const std::vector<std::string> hits = FindLibmCalls(StripCommentsAndLiterals(text));
        std::string joined;
        for (const std::string& h : hits) joined += " " + h;
        EXPECT_TRUE(hits.empty()) << file << " calls libm (line:name):" << joined;
        EXPECT_FALSE(FindLibmCalls(StripCommentsAndLiterals(text + "\ndouble planted = std::log(1.0);\n")).empty()) << file << ": the scan cannot fail";
    }
}

// TA1 (what tested): asserts eq_processor.cpp, convolver.cpp, convolver_cfft.h, fir_synthesis.cpp, deep_simd.h and dd_math.h each carry `#if ... __FAST_MATH__` immediately followed by `#error` (comments blanked), and that
//   CMakeLists.txt (comments blanked) has a set_source_files_properties(...) block naming EACH of eq_processor.cpp, convolver.cpp and fir_synthesis.cpp with COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}".
// TA2 (user-observable): the build that ships on the phone can never silently be made fast-math or contracted (which would let the compiler re-associate the
//   EQ's recursion and change its sound per device and per toolchain release).
// TA3 (semantics): the property line reuses the variable; each file carries its #error; numeric flags are byte-pinned.
TEST(EqualDepthSourceScan, FastMathErrorAndPropertyLine) {
    for (const char* file : {"eq_processor.cpp", "convolver.cpp", "convolver_cfft.h", "fir_synthesis.cpp", "deep_simd.h", "dd_math.h"}) {
        const std::string text = ReadAll(CppFile(file));
        ASSERT_FALSE(text.empty()) << "cannot read " << CppFile(file);
        EXPECT_TRUE(HasFastMathError(StripCommentsAndLiterals(text))) << file << " lacks `#if ...__FAST_MATH__` + `#error`";
    }
    const std::string cmake = ReadAll(CppFile("CMakeLists.txt"));
    ASSERT_FALSE(cmake.empty());
    for (const char* file : {"eq_processor.cpp", "convolver.cpp", "fir_synthesis.cpp"})
        EXPECT_TRUE(HasCascadeOptionsProperty(cmake, file)) << "CMakeLists.txt has no set_source_files_properties naming " << file << " with ${RESAMPLER_CASCADE_COMPILE_OPTIONS}";
}

// ================================================================================================================================
// EqualDepthClamp
// ================================================================================================================================

// TA1 (what tested): configures a single 1 kHz Q 4 peak band at 48 kHz with gain +1000 dB and preamp +1000 dB (and again with -1000 / -1000), runs the sine through
//   eq_process_double and eq_process, and asserts every output sample is finite (no NaN, no inf); and that the published band coefficients and pre-gain are
//   bit-identical to those of the same configuration at +200 / +200 (-200 / -200): the clamp at +-200 dB.
// TA2 (user-observable): an absurd EQ setting (a corrupted preset, a mis-typed value) can never produce NaN or silence-forever: the EQ's recursion would hold a NaN
//   for the rest of the session, so the listener would lose audio until the app restarts.
// TA3 (semantics): the NaN rule: resampler_trig returns NaN outside its domain; eq_configure clamps each band gain and the preamp to +-200 dB (the
//   one declared behaviour change, absurd inputs only).
TEST(EqualDepthClamp, AbsurdGainAndPreampAreClampedAndOutputIsFinite) {
    const std::vector<float> x = makeInput(0, 48000);
    for (const float mag : {1000.0f, -1000.0f}) {
        SCOPED_TRACE(mag > 0 ? "+1000 dB" : "-1000 dB");
        Cell raw{};
        raw.name = "clamp";
        raw.sampleRate = 48000;
        raw.bandCount = 1;
        raw.bands[0] = {1000.0f, mag, 4.0f, kPeak};
        Cell edge = raw;
        edge.bands[0].gainDb = mag > 0 ? 200.0f : -200.0f;

        auto make = [&](const Cell& cell, float preamp) {
            NativeEqState* st = eq_create(kMaxBands, 2, cell.sampleRate);
            const float f = cell.bands[0].freq, g = cell.bands[0].gainDb, q = cell.bands[0].q;
            const int t = cell.bands[0].type;
            const bool en = true;
            eq_configure(st, &f, &g, &q, &t, &en, 1, preamp, 0.0f, EQ_MODE_PARAMETRIC);
            double z[2] = {0.0, 0.0};
            eq_process_double(st, z, 2);
            return st;
        };
        NativeEqState* a = make(raw, mag);
        NativeEqState* b = make(edge, mag > 0 ? 200.0f : -200.0f);
        EXPECT_EQ(UnitCoefficients(a).size(), UnitCoefficients(b).size());
        const std::vector<double> ca = UnitCoefficients(a), cb = UnitCoefficients(b);
        EXPECT_EQ(0, std::memcmp(ca.data(), cb.data(), ca.size() * sizeof(double))) << "clamped configuration differs from the +-200 dB configuration";
        EXPECT_TRUE(AllFinite(ca)) << "non-finite coefficients or pre-gain";

        std::vector<double> yd = Widen(x);
        eq_process_double(a, yd.data(), static_cast<int>(yd.size()));
        EXPECT_TRUE(AllFinite(yd)) << "double face produced NaN / inf";
        std::vector<float> yf = x;
        eq_destroy(a);
        a = make(raw, mag);
        eq_process(a, yf.data(), static_cast<int>(yf.size()));
        EXPECT_TRUE(AllFinite(yf)) << "float exit produced NaN / inf";
        eq_destroy(a);
        eq_destroy(b);
    }
}

// TA1 (what tested): configures a peak band whose gain is NaN (and a second with preamp NaN) and asserts the published coefficients and pre-gain are bit-identical
//   to the same configuration with gain 0 dB (a NaN maps to 0 dB), and the output is finite.
// TA2 (user-observable): a corrupt preset value never silences or poisons the EQ for the rest of the session.
// TA3 (semantics): the NaN rule (a NaN in a recursive state never clears).
TEST(EqualDepthClamp, NanGainMapsToZeroDb) {
    const std::vector<float> x = makeInput(0, 48000);
    const float nan = std::numeric_limits<float>::quiet_NaN();
    auto make = [&](float gain, float preamp) {
        NativeEqState* st = eq_create(kMaxBands, 2, 48000);
        const float f = 1000.0f, q = 4.0f;
        const int t = kPeak;
        const bool en = true;
        eq_configure(st, &f, &gain, &q, &t, &en, 1, preamp, 0.0f, EQ_MODE_PARAMETRIC);
        double z[2] = {0.0, 0.0};
        eq_process_double(st, z, 2);
        return st;
    };
    for (int which = 0; which < 2; ++which) {
        NativeEqState* a = which == 0 ? make(nan, 0.0f) : make(6.0f, nan);
        NativeEqState* b = make(which == 0 ? 0.0f : 6.0f, 0.0f);
        const std::vector<double> ca = UnitCoefficients(a), cb = UnitCoefficients(b);
        EXPECT_EQ(0, std::memcmp(ca.data(), cb.data(), ca.size() * sizeof(double))) << (which ? "NaN preamp" : "NaN gain") << " is not 0 dB";
        std::vector<double> y = Widen(x);
        eq_process_double(a, y.data(), static_cast<int>(y.size()));
        EXPECT_TRUE(AllFinite(y));
        eq_destroy(a);
        eq_destroy(b);
    }
}

// TA1 (what tested): GRAPHIC mode (non-flat 3-band table, 48 kHz) driven through eq_process_double with calls of 3000, 1025 and 5000 frames (all above the
//   1,024-frame parametric sub-block); asserts no crash / overrun (a guard canary of 64 doubles after the buffer stays intact) and finite output, and that the
//   graphic path produced non-silent audio once its pre-roll has passed.
// TA2 (user-observable): switching the EQ to graphic mode on a large buffer (a long USB chunk at a high rate) neither crashes the app nor injects garbage.
// TA3 (semantics): no seam: frame counts preserved (arch.DSP.4).
TEST(EqualDepthClamp, GraphicModeDoubleFaceLargeCallDoesNotOverrun) {
    const Cell& cell = cells()[6];
    NativeEqState* st = eq_create(kMaxBands, 2, 48000);
    const float f[3] = {100.0f, 1000.0f, 8000.0f}, g[3] = {6.0f, -4.0f, 3.0f}, q[3] = {1.0f, 1.0f, 1.0f};
    const int t[3] = {kPeak, kPeak, kPeak};
    const bool en[3] = {true, true, true};
    eq_configure(st, f, g, q, t, en, 3, 0.0f, 0.0f, EQ_MODE_GRAPHIC);
    const std::vector<float> x6 = makeInput(1, cell.sampleRate);
    double energy = 0.0;
    for (int frames : {3000, 1025, 5000}) {
        std::vector<double> buf(static_cast<size_t>(frames) * 2 + 64, 7.0e300);
        for (int n = 0; n < frames * 2; ++n) buf[static_cast<size_t>(n)] = x6[static_cast<size_t>(n) % x6.size()];
        eq_process_double(st, buf.data(), frames * 2);
        for (int n = 0; n < frames * 2; ++n) {
            ASSERT_TRUE(std::isfinite(buf[static_cast<size_t>(n)])) << "frames " << frames << " sample " << n;
            energy += buf[static_cast<size_t>(n)] * buf[static_cast<size_t>(n)];
        }
        for (int n = frames * 2; n < frames * 2 + 64; ++n) ASSERT_EQ(buf[static_cast<size_t>(n)], 7.0e300) << "guard canary overwritten (overrun) at +" << n - frames * 2;
    }
    EXPECT_GT(energy, 0.0);
    eq_destroy(st);
}

// ================================================================================================================================
// EqualDepthSourceScan (continued) -- the SIMD idiom twin
// ================================================================================================================================
namespace {

/** Code with comments / literals blanked, then whitespace collapsed: a space survives only between two identifier characters. */
std::string CompactCode(const std::string& text) {
    const std::string src = StripCommentsAndLiterals(text);
    std::string out;
    bool pending = false;
    for (char c : src) {
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') { pending = true; continue; }
        if (pending && !out.empty() && IsIdentChar(out.back()) && IsIdentChar(c)) out += ' ';
        pending = false;
        out += c;
    }
    return out;
}

/** The definitions of the typedef v2d and of vfma / cmulRe / cmulIm (every overload), keyed by name + parameter list, as compact token text. Namespaces are not part of
 *  the extraction, so the twin compares across `namespace {` / voxmachina::deep_simd alike. */
std::map<std::string, std::string> ExtractSimdDefs(const std::string& text) {
    const std::string c = CompactCode(text);
    std::map<std::string, std::string> defs;
    const size_t td = c.find("typedef double v2d");
    if (td != std::string::npos) defs["typedef v2d"] = c.substr(td, c.find(';', td) - td + 1);
    for (size_t at = 0; (at = c.find("inline ", at)) != std::string::npos; at += 7) {
        const size_t open = c.find('(', at);
        if (open == std::string::npos) break;
        size_t nameStart = open;
        while (nameStart > at && IsIdentChar(c[nameStart - 1])) --nameStart;
        const std::string name = c.substr(nameStart, open - nameStart);
        if (name != "vfma" && name != "cmulRe" && name != "cmulIm") continue;
        int depth = 0;
        size_t close = open;
        for (; close < c.size(); ++close) {
            if (c[close] == '(') ++depth;
            else if (c[close] == ')' && --depth == 0) break;
        }
        const size_t brace = close + 1;
        if (brace >= c.size() || c[brace] != '{') continue;
        int bd = 0;
        size_t end = brace;
        for (; end < c.size(); ++end) {
            if (c[end] == '{') ++bd;
            else if (c[end] == '}' && --bd == 0) break;
        }
        defs[name + c.substr(open, close - open + 1)] = c.substr(at, end - at + 1);
    }
    return defs;
}

/** Every definition of `b` must exist in `a` with identical token text; returns one message per violation, naming the twin. */
std::vector<std::string> DiffTwins(const std::map<std::string, std::string>& a, const std::string& nameA, const std::map<std::string, std::string>& b, const std::string& nameB) {
    std::vector<std::string> out;
    for (const auto& kv : b) {
        const auto it = a.find(kv.first);
        if (it == a.end()) out.push_back(nameB + " defines `" + kv.first + "` which its twin " + nameA + " lacks");
        else if (it->second != kv.second) out.push_back("`" + kv.first + "` differs between " + nameA + " and its twin " + nameB + ":\n    " + nameA + ": " + it->second + "\n    " + nameB + ": " + kv.second);
    }
    return out;
}

}  // namespace

// TA1 (what tested): reads deep_simd.h, resampler_cascade.cpp and resampler_fft.cpp READ-ONLY, extracts the definitions of v2d, vfma, cmulRe and cmulIm (every overload) as
//   whitespace- and comment-normalised, namespace-agnostic token text, and asserts every definition in either resampler file exists in deep_simd.h with identical text
//   (deep_simd.h: 6 definitions, the cascade: 6, the FFT: 4, so a silent extraction failure cannot pass). A planted one-token mutation of deep_simd.h is reported (naming the
//   twin), a comment / whitespace variant is not.
// TA2 (user-observable): the EQ's fused multiply-add and complex-multiply spelling is the very spelling the resampler and the DSD decimator were proven on; if the copy drifted,
//   the EQ would round differently from the engine's measured stages, on some devices only, without any other test noticing.
// TA3 (semantics): the EQ carries its own copy of the resampler's SIMD idiom ("two copies to keep in step") -- this test is the
//   keeping in step; byte-pinned numeric contract; the resampler files are read, never edited.
TEST(EqualDepthSourceScan, DeepSimdIsATokenForTokenTwinOfTheFurnaceIdiom) {
    const std::string deepText = ReadAll(CppFile("deep_simd.h"));
    const std::string cascadeText = ReadAll(CppFile("resampler_cascade.cpp"));
    const std::string fftText = ReadAll(CppFile("resampler_fft.cpp"));
    ASSERT_FALSE(deepText.empty());
    ASSERT_FALSE(cascadeText.empty());
    ASSERT_FALSE(fftText.empty());
    const auto deep = ExtractSimdDefs(deepText), cascade = ExtractSimdDefs(cascadeText), fft = ExtractSimdDefs(fftText);
    EXPECT_EQ(deep.size(), 6u);
    EXPECT_EQ(cascade.size(), 6u);
    EXPECT_EQ(fft.size(), 4u);
    for (const std::string& m : DiffTwins(deep, "deep_simd.h", cascade, "resampler_cascade.cpp")) ADD_FAILURE() << m;
    for (const std::string& m : DiffTwins(deep, "deep_simd.h", fft, "resampler_fft.cpp")) ADD_FAILURE() << m;

    // Positive control: one token moved in deep_simd.h is caught and names the twin; comments and whitespace are not differences.
    std::string mutated = deepText;
    const size_t at = mutated.find("ar * br");
    ASSERT_NE(at, std::string::npos);
    mutated.replace(at, 7, "ar * bi");
    const std::vector<std::string> caught = DiffTwins(ExtractSimdDefs(mutated), "deep_simd.h(mutated)", cascade, "resampler_cascade.cpp");
    ASSERT_FALSE(caught.empty()) << "the twin scan cannot fail";
    EXPECT_NE(caught[0].find("resampler_cascade.cpp"), std::string::npos);
    std::string spaced = deepText;
    const size_t v = spaced.find("inline v2d vfma(v2d a, v2d b, v2d c)");
    ASSERT_NE(v, std::string::npos);
    spaced.replace(v, 36, "inline   v2d  vfma( v2d a,v2d b ,v2d c )  /* noise */");
    EXPECT_TRUE(DiffTwins(ExtractSimdDefs(spaced), "deep_simd.h(spaced)", cascade, "resampler_cascade.cpp").empty()) << "whitespace / comment variation must not be a difference";
}

// ================================================================================================================================
// EqualDepthEdges -- trailing partial frame and the GRAPHIC interim path
// ================================================================================================================================
namespace {

void ConfigureGraphic(NativeEqState* st, float preampDb) {
    const float f[3] = {100.0f, 1000.0f, 8000.0f}, g[3] = {6.0f, -4.0f, 3.0f}, q[3] = {1.0f, 1.0f, 1.0f};
    const int t[3] = {kPeak, kPeak, kPeak};
    const bool en[3] = {true, true, true};
    eq_configure(st, f, g, q, t, en, 3, preampDb, 0.0f, EQ_MODE_GRAPHIC);
}

double RmsFrom(const std::vector<double>& y, int fromFrame) {
    double s = 0.0;
    size_t n = 0;
    for (size_t i = static_cast<size_t>(fromFrame) * kChannels; i < y.size(); ++i, ++n) s += y[i] * y[i];
    return std::sqrt(s / static_cast<double>(n));
}

const int kIrregular[] = {3000, 1025, 1, 7, 1023, 1024, 2112};  // sums to kFrames

}  // namespace

// TA1 (what tested): STEREO unit, one call whose sample_count is odd (2 x 5 frames + 1 trailing sample 0.3), through the float entry and the double face, in PARAMETRIC (the +20 dB
//   peak, pre-gain 0.1) and in GRAPHIC (3-band table, 48 kHz, non-unity pre-gain): asserts the trailing sample gets EXACTLY the pre-gain and nothing else --
//   PARAMETRIC float entry: (float)((double)x * pre); PARAMETRIC double face: x * pre; GRAPHIC float entry: (float)((double)x * pre); GRAPHIC double face: x * pre (the graphic path is float64 end to end,
//   the pre-gain a double) -- and that the pre-gain is not 1 (so a dropped gain would show).
// TA2 (user-observable): when a player hands the EQ a buffer with a stray last sample, that sample is level-matched to the rest of the programme (no single sample at the wrong gain,
//   which would be a click at a buffer boundary).
// TA3 (semantics): no seam: frame accounting and level preserved (arch.DSP.4); the pre-gain applies over the full sample_count.
TEST(EqualDepthEdges, TrailingPartialFrameGetsExactlyThePreGain) {
    const float x = 0.3f;
    // PARAMETRIC
    {
        const Cell& cell = cells()[0];
        for (int face = 0; face < 2; ++face) {
            NativeEqState* st = MakeUnit(cell);
            const double pre = UnitCoefficients(st)[0];
            ASSERT_NE(pre, 1.0);
            if (face == 0) {
                float b[11] = {0.1f, -0.2f, 0.3f, -0.1f, 0.2f, 0.0f, 0.4f, -0.3f, 0.1f, 0.2f, x};
                eq_process(st, b, 11);
                EXPECT_EQ(b[10], static_cast<float>(static_cast<double>(x) * pre)) << "parametric float entry trailing sample";
            } else {
                double b[11] = {0.1, -0.2, 0.3, -0.1, 0.2, 0.0, 0.4, -0.3, 0.1, 0.2, static_cast<double>(x)};
                eq_process_double(st, b, 11);
                EXPECT_EQ(b[10], static_cast<double>(x) * pre) << "parametric double face trailing sample";
            }
            eq_destroy(st);
        }
    }
    // GRAPHIC
    for (int face = 0; face < 2; ++face) {
        NativeEqState* st = eq_create(kMaxBands, 2, 48000);
        ConfigureGraphic(st, 0.0f);
        const double gain = UnitCoefficients(st)[0];
        ASSERT_NE(gain, 1.0);
        if (face == 0) {
            std::vector<float> b(2 * 600 + 1, 0.05f);
            b.back() = x;
            eq_process(st, b.data(), static_cast<int>(b.size()));
            EXPECT_EQ(b.back(), static_cast<float>(static_cast<double>(x) * gain)) << "graphic float entry trailing sample";
        } else {
            std::vector<double> b(2 * 600 + 1, 0.05);
            b.back() = static_cast<double>(x);
            eq_process_double(st, b.data(), static_cast<int>(b.size()));
            EXPECT_EQ(b.back(), static_cast<double>(x) * gain) << "graphic double face trailing sample";
        }
        eq_destroy(st);
    }
}

// TA1 (what tested): GRAPHIC mode (3-band table, 48 kHz), the noise input in irregular calls of 3000, 1025, 1, 7, 1023, 1024 and 2112 frames (calls above and below the 1,024-frame
//   scratch): (a) the float entry's output equals the double face's output narrowed to float, bit for bit, over the whole 8,192 frames; (b) the same unit configured with a
//   -20 dB preamp produces, from frame 512 on (past the pre-roll), an output whose RMS is 0.1 of the 0 dB unit's within 1e-4 relative, on BOTH faces -- a pre-gain dropped over any
//   part of any call (a call above 1,024 frames, a tail, a partial sub-block) would break the ratio; (c) every output is finite and a guard canary after each double-face buffer
//   is intact.
// TA2 (user-observable): the graphic EQ plays the same level and the same samples whichever way the player hands the audio in (large chunks, tiny chunks, either numeric format); no part
//   of a long buffer plays unattenuated or garbled.
// TA3 (semantics): the graphic path is float64 end to end; pre-gain over the full extent; frame-count invariance (arch.DSP.4).
TEST(EqualDepthEdges, GraphicFloatEntryEqualsDoubleFaceAndPreGainReachesEverySample) {
    const std::vector<float> x = makeInput(1, 48000);
    auto runFloat = [&](float preamp) {
        NativeEqState* st = eq_create(kMaxBands, 2, 48000);
        ConfigureGraphic(st, preamp);
        std::vector<float> y = x;
        int at = 0;
        for (int f : kIrregular) { eq_process(st, y.data() + at * kChannels, f * kChannels); at += f; }
        eq_destroy(st);
        return y;
    };
    auto runDouble = [&](float preamp, bool* canaryOk) {
        NativeEqState* st = eq_create(kMaxBands, 2, 48000);
        ConfigureGraphic(st, preamp);
        std::vector<double> y = Widen(x);
        y.resize(y.size() + 64, 7.0e300);
        int at = 0;
        for (int f : kIrregular) { eq_process_double(st, y.data() + at * kChannels, f * kChannels); at += f; }
        eq_destroy(st);
        for (size_t i = x.size(); i < y.size(); ++i) *canaryOk = *canaryOk && y[i] == 7.0e300;
        y.resize(x.size());
        return y;
    };
    bool canary = true;
    const std::vector<float> f0 = runFloat(0.0f), fm = runFloat(-20.0f);
    const std::vector<double> d0 = runDouble(0.0f, &canary), dm = runDouble(-20.0f, &canary);
    EXPECT_TRUE(canary) << "guard canary overwritten";
    EXPECT_TRUE(AllFinite(f0) && AllFinite(d0) && AllFinite(fm) && AllFinite(dm));
    for (size_t i = 0; i < f0.size(); ++i) {
        const float narrowed = static_cast<float>(d0[i]);
        ASSERT_EQ(0, std::memcmp(&narrowed, &f0[i], sizeof(float))) << "float entry and double face differ at sample " << i;
    }
    const double rf = RmsFrom(Widen(fm), 512) / RmsFrom(Widen(f0), 512);
    const double rd = RmsFrom(dm, 512) / RmsFrom(d0, 512);
    EXPECT_NEAR(rf, 0.1, 1e-5) << "float entry: -20 dB preamp must scale the whole output by 0.1";
    EXPECT_NEAR(rd, 0.1, 1e-5) << "double face: -20 dB preamp must scale the whole output by 0.1";
    EXPECT_GT(RmsFrom(d0, 512), 0.0);
}

// ================================================================================================================================
// EqualDepthKernels -- the per-type kernel spellings
// ================================================================================================================================
namespace {

struct Coefs { double b0, b1, b2, a1, a2; };
enum Kernel { kK3, kK2, kQ2, kE };

double Flush(double v) { return std::fabs(v) < EQ_DENORMAL_THRESHOLD ? 0.0 : v; }

/** The per-type kernels as a scalar emulation, one channel, state from zero, every fma spelled with std::fma. Input is the unit's post-pre-gain signal (pre-gain is 1 in
 *  every cell used here). */
std::vector<double> EmulateKernel(Kernel k, const Coefs& c, const std::vector<double>& in) {
    std::vector<double> out(in.size());
    double w1 = 0.0, w2 = 0.0;
    for (size_t n = 0; n < in.size(); ++n) {
        const double x = in[n];
        double y, nw1, nw2;
        if (k == kK3) {
            const double p0 = c.b0 * x, p1 = c.b1 * x, p2 = c.b2 * x;
            y = p0 + w1;
            nw1 = std::fma(-c.a1, y, p1) + w2;
            nw2 = std::fma(-c.a2, y, p2);
        } else if (k == kK2) {
            const double p0 = c.b0 * x, p1 = c.b1 * x, p2 = c.b2 * x;
            y = p0 + w1;
            nw1 = std::fma(-c.a1, y, w2) + p1;
            nw2 = std::fma(-c.a2, y, p2);
        } else if (k == kQ2) {
            y = std::fma(c.b0, x, w1);
            const double d = x - y;
            nw1 = std::fma(c.b1, d, w2);
            nw2 = std::fma(-c.a2, y, c.b2 * x);
        } else {
            y = std::fma(c.b0, x, w1);
            nw1 = std::fma(-c.a1, y, std::fma(c.b1, x, w2));
            nw2 = std::fma(-c.a2, y, c.b2 * x);
        }
        w1 = Flush(nw1);
        w2 = Flush(nw2);
        out[n] = y;
    }
    return out;
}

/** Runs a MONO unit (the scalar kernel path) over the left channel of the noise input; `perturbB1` nudges the published b1 by one ulp (the Q2 guard's trigger). Returns the output
 *  and the unit's published coefficients. */
std::vector<double> RunMonoNoise(const Cell& cell, bool perturbB1, Coefs* coefsOut, std::vector<double>* inputOut) {
    NativeEqState* st = MakeUnit(cell, 1);
    for (int buf = 0; buf < 2; ++buf) {
        EqCoeffs& c = st->buffers[buf].coeffs[0];
        if (perturbB1) c.b1 = std::nextafter(c.b1, 0.0);
    }
    if (perturbB1) st->current_coeffs[0].b1 = std::nextafter(st->current_coeffs[0].b1, 0.0);
    const EqCoeffs& c = st->buffers[st->front_index.load()].coeffs[0];
    *coefsOut = {c.b0, c.b1, c.b2, c.a1, c.a2};
    const std::vector<float> x = makeInput(1, cell.sampleRate);
    std::vector<double> mono(kFrames);
    for (int n = 0; n < kFrames; ++n) mono[static_cast<size_t>(n)] = x[2 * static_cast<size_t>(n)];
    *inputOut = mono;
    eq_process_double(st, mono.data(), kFrames);
    eq_destroy(st);
    return mono;
}

Cell OneBand(const char* name, int fs, float f, float g, float q, int type) {
    Cell c{};
    c.name = name;
    c.sampleRate = fs;
    c.bandCount = 1;
    c.bands[0] = {f, g, q, type};
    return c;
}

bool SameBits(const std::vector<double>& a, const std::vector<double>& b) { return a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(double)) == 0; }

}  // namespace

// TA1 (what tested): a MONO unit (the scalar kernel) with ONE band of each type runs the left channel of the 8,192-frame noise input (pre-gain 1: HP / LP gain 0, peak and
//   shelves at a negative gain); its double-face output is compared BIT FOR BIT with a scalar emulation (spelled std::fma, in this file) of the kernel assigned to the
//   type, using the unit's own published coefficients: HIGH_PASS -> K3, LOW_PASS -> K2, PEAK with b1 == a1 -> Q2, LOW_SHELF and HIGH_SHELF -> E. For each of K3 / K2 / Q2 the emulation
//   of the assigned kernel must also DIFFER from the E emulation on this input (so the test can tell the kernels apart). The Q2 GUARD: the published b1 of the peak is moved one ulp
//   (b1 != a1, a state a fresh configure never produces, set directly in the snapshot) and the unit must then equal the E emulation and differ from the Q2 emulation.
// TA2 (user-observable): every filter type a listener can choose runs the arithmetic that was measured against the peer for it; a refactor that sends a high-pass down the shelf's
//   path, or lets the peak's shortcut run on coefficients that no longer satisfy its identity, would silently give up the accuracy the per-type kernels were chosen for.
// TA3 (semantics): the spelling is chosen per band from its type, Q2 is guarded by b1 == a1 bit-exact, E is the fallback; the vector kernel and its
//   scalar emulation are one arithmetic, 0 ulp; every fma is spelled.
TEST(EqualDepthKernels, EachKernelIsReachedAndTheQ2GuardFallsBackToE) {
    struct Case { Cell cell; Kernel kernel; const char* label; };
    const Case cases[] = {
        {cells()[7], kK3, "HIGH_PASS -> K3"},
        {cells()[8], kK2, "LOW_PASS -> K2"},
        {cells()[9], kQ2, "PEAK (b1 == a1) -> Q2"},
        {OneBand("lowshelf_-12dB_44k1", 44100, 200.0f, -12.0f, kQButterworth, kLowShelf), kE, "LOW_SHELF -> E"},
        {OneBand("highshelf_-12dB_44k1", 44100, 8000.0f, -12.0f, kQButterworth, kHighShelf), kE, "HIGH_SHELF -> E"},
    };
    for (const Case& cs : cases) {
        SCOPED_TRACE(cs.label);
        Coefs co;
        std::vector<double> in;
        const std::vector<double> got = RunMonoNoise(cs.cell, false, &co, &in);
        EXPECT_TRUE(SameBits(got, EmulateKernel(cs.kernel, co, in))) << cs.label << ": the unit does not equal the assigned kernel's emulation";
        if (cs.kernel != kE) {
            EXPECT_FALSE(SameBits(EmulateKernel(cs.kernel, co, in), EmulateKernel(kE, co, in))) << cs.label << ": K/Q emulation equals E here; the test could not tell them apart";
            EXPECT_FALSE(SameBits(got, EmulateKernel(kE, co, in))) << cs.label << ": the unit still runs E";
        }
        if (cs.kernel == kQ2) EXPECT_EQ(co.b1, co.a1) << "a fresh PEAK must publish b1 == a1 bit-exact";
    }
    // The Q2 guard: b1 != a1 falls back to E.
    Coefs co;
    std::vector<double> in;
    const std::vector<double> got = RunMonoNoise(cells()[9], true, &co, &in);
    ASSERT_NE(co.b1, co.a1);
    EXPECT_TRUE(SameBits(got, EmulateKernel(kE, co, in))) << "with b1 != a1 the peak must run E";
    EXPECT_FALSE(SameBits(got, EmulateKernel(kQ2, co, in))) << "with b1 != a1 the peak must NOT run Q2";
    EXPECT_FALSE(SameBits(EmulateKernel(kQ2, co, in), EmulateKernel(kE, co, in)));
}

// ================================================================================================================================
// EqualDepthDesign -- every band publishes the NEAREST FILTER among the +-1-ulp neighbours of the correctly rounded set
// ================================================================================================================================
namespace {

bool SameDouble(double a, double b) { return (a == 0.0 && b == 0.0) || std::memcmp(&a, &b, sizeof(double)) == 0; }

bool Same5(const double* a, const double* b) {
    for (int k = 0; k < 5; ++k)
        if (!SameDouble(a[k], b[k])) return false;
    return true;
}

const char* TypeName(int t) {
    static const char* const n[] = {"PEAK", "LOW_SHELF", "HIGH_SHELF", "HIGH_PASS", "LOW_PASS"};
    return n[t];
}

std::string BandLabel(const char* cell, int b, const Band& band, int fs) {
    char buf[200];
    std::snprintf(buf, sizeof buf, "%s band %d %s f=%.9g g=%.9g q=%.9g fs=%d", cell, b, TypeName(band.type), band.freq, band.gainDb, band.q, fs);
    return buf;
}

/** A 0 dB peak or shelf is published as unity {1, 0, 0, 0, 0}; a 0 dB high-pass or low-pass is a real filter. */
bool IsUnityKind(const Band& band) { return band.gainDb == 0.0f && (band.type == kPeak || band.type == kLowShelf || band.type == kHighShelf); }

/** Every coefficient of `p` is `cr` or one of its two adjacent doubles. */
bool InLattice(const double p[5], const double cr[5]) {
    for (int k = 0; k < 5; ++k)
        if (!(SameDouble(p[k], cr[k]) || SameDouble(p[k], std::nextafter(cr[k], HUGE_VAL)) || SameDouble(p[k], std::nextafter(cr[k], -HUGE_VAL)))) return false;
    return true;
}

enum BandKind { kCellBand = 0, kSweepBand, kNamedBand };

/** One band of the oracle tables, with the unit's published coefficients (b0 b1 b2 a1 a2) for it. */
struct BandRef {
    std::string label;
    Band band;
    int fs;
    const double* got;
    const double* cr;
    const OracleNearest* oracle;
    BandKind kind;
};

/** Configures a unit for every cell of the oracle (the 10 cells), for the oracle sweep (2,160 bands, grouped 31 to a unit by rate) and for each named band (alone), and calls f(BandRef) per band. */
template <typename F>
void ForEachOracleBand(F&& f) {
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cells()[static_cast<size_t>(c)];
        NativeEqState* st = MakeUnit(cell);
        const std::vector<double> v = UnitCoefficients(st);
        eq_destroy(st);
        for (int b = 0; b < cell.bandCount; ++b)
            f(BandRef{BandLabel(cell.name, b, cell.bands[b], cell.sampleRate), cell.bands[b], cell.sampleRate, &v[2 + 5 * static_cast<size_t>(b)], kOracleRounded[c][b],
                      &kOracleNearestCells[c][b], kCellBand});
        for (int b = cell.bandCount; b < kMaxBands; ++b)
            for (int k = 0; k < 5; ++k) EXPECT_EQ(kOracleNearestCells[c][b].best[k], 0.0) << cell.name << " oracle has a band the cell table lacks";
    }
    for (int at = 0; at < kOracleSweepCount;) {
        Cell cell{};
        cell.name = "sweep";
        cell.sampleRate = kOracleSweep[at].fs;
        int n = 0;
        while (at + n < kOracleSweepCount && n < kMaxBands && kOracleSweep[at + n].fs == cell.sampleRate) {
            const OracleSweepBand& s = kOracleSweep[at + n];
            cell.bands[n] = {static_cast<float>(s.freq), static_cast<float>(s.gainDb), static_cast<float>(s.q), s.type};
            ++n;
        }
        cell.bandCount = n;
        NativeEqState* st = MakeUnit(cell);
        const std::vector<double> v = UnitCoefficients(st);
        eq_destroy(st);
        for (int b = 0; b < n; ++b) {
            const OracleSweepBand& s = kOracleSweep[at + b];
            f(BandRef{BandLabel(cell.name, at + b, cell.bands[b], cell.sampleRate), cell.bands[b], cell.sampleRate, &v[2 + 5 * static_cast<size_t>(b)], s.cr, &s.nearest, kSweepBand});
        }
        at += n;
    }
    for (int i = 0; i < kOracleNamedCount; ++i) {
        const OracleNamedBand& nb = kOracleNamed[i];
        Cell cell{};
        cell.name = nb.name;
        cell.sampleRate = nb.fs;
        cell.bandCount = 1;
        cell.bands[0] = {static_cast<float>(nb.freq), static_cast<float>(nb.gainDb), static_cast<float>(nb.q), nb.type};
        NativeEqState* st = MakeUnit(cell);
        const std::vector<double> v = UnitCoefficients(st);
        eq_destroy(st);
        f(BandRef{std::string("NAMED ") + nb.name, cell.bands[0], nb.fs, &v[2], nb.cr, &nb.nearest, kNamedBand});
    }
}

/** The published coefficients of a one-band unit (b0 b1 b2 a1 a2). */
std::vector<double> PublishedOneBand(int fs, float f, float g, float q, int type) {
    Cell cell{};
    cell.name = "one";
    cell.sampleRate = fs;
    cell.bandCount = 1;
    cell.bands[0] = {f, g, q, type};
    NativeEqState* st = MakeUnit(cell);
    std::vector<double> v = UnitCoefficients(st);
    eq_destroy(st);
    return std::vector<double>(v.begin() + 2, v.begin() + 7);
}

}  // namespace

// TA1 (what tested): every band of the 10 cells (31 of them in the cascade), of the 2,160-band oracle sweep (5 types x fs 44.1 / 48 / 96 / 192 / 384 / 768 kHz x 72 settings: f0 log-spread
//   1 Hz .. fs/2 including the 0.5 Hz, fs/2 - 1 and above-fs/2 clamps, Q 0.005 .. 40 including the Q clamp, gain -30 .. +30 dB including 0 dB on every type) and of two NAMED witnesses (a
//   PEAK at 47,999 Hz at 96 kHz (fs/2 - 1), Q 4.346, -6.338 dB: poles near z = -1, a band the mutation check showed FAILS under a constant z0 = +1; a HIGH_PASS at 1 Hz at 768 kHz, Q 0.7071: poles near z = +1, so a wrong choice of the expansion point z0 on
//   either side of the circle has a named failing band) is configured on a unit, and the published coefficients must equal the mpmath oracle's lattice argmin (equal_depth_reference_check.py:
//   400 bits = 120 digits, the float32 band parameters widened exactly, the nearest-filter criterion transcribed independently with mp.lu_solve) BIT FOR BIT, inside and outside the
//   20 Hz .. 20 kHz UI range. The contract is total: no tolerance, no tie acceptance (the generator refuses an oracle band whose best two points are tied exactly; the 0 dB shelf, the only
//   exact-tie class, publishes unity and so is an ordinary oracle band), no fallback acceptance (a published set equal to the correctly rounded set but not to the argmin is a mismatch and is
//   counted separately). Also a PEAK's b1 == a1 bit for bit, and the oracle's bands beyond a cell's count are zero. REVERT CHECK built in: the number of bands whose argmin differs from CR is
//   counted and must be positive (a CR-only build fails exactly those bands). POSITIVE CONTROLS: the comparator accepts a copy of the argmin and a -0.0 for a unity band's +0.0, rejects a published
//   set one further ulp from the argmin, and rejects CR where the argmin is elsewhere.
//   MEASURED BASIS: bit-equality on all 2,202 bands is a property of this committed sample, not a proof for every input. The unit's dd energies carry the dd DESIGN error relative to one-ulp
//   deviations (measured median 6e-16, maximum 2.5e-13 of the energy), and the smallest nonzero gap between the oracle's best two points over the sample is 4.76e-14, so a band closer to a tie
//   than that could in principle be ranked differently by the unit; none in this sample is.
// TA2 (user-observable): every band a listener can set -- at any rate, any corner, any Q, to the ends of the sweep -- realizes the filter nearest to the one asked for, to the last bit of the
//   coefficient, judged by a computation that shares no code with the unit; the sound does not depend on whether the band happens to be well- or ill-conditioned.
// TA3 (semantics): the nearest-filter criterion, evaluated in the shifted Lyapunov form conditioned by the expansion point z0 = sign(-a1); a 0 dB peak or shelf
//   is unity; the production double-double solve has its own independent oracle, mpmath. Production keeps a hard-arithmetic-failure fallback to the correctly rounded set;
//   NO fallback was taken on any of these bands (the mismatch-is-CR count below is that witness). CR is the lattice centre; byte-pinned numeric contract.
TEST(EqualDepthDesign, PublishedCoefficientsEqualTheMpmathNearestFilterOracle) {
    const auto t0 = std::chrono::steady_clock::now();

    // Positive controls of the comparator.
    {
        const double cr[5] = {1.0, 2.0, 3.0, 4.0, 5.0};
        const OracleNearest o{{1.5, 2.5, 3.5, 4.5, 5.5}};
        // A published set copied bit for bit into its own buffer (as UnitCoefficients hands one over) must pass through the SAME comparator; a -0.0 where the oracle has +0.0 (a unity band's zeros) too.
        const std::vector<double> sameBits(o.best, o.best + 5);
        EXPECT_TRUE(Same5(sameBits.data(), o.best)) << "a published set equal bit for bit to the argmin is rejected";
        const double zeroOracle[5] = {1.0, 0.0, 0.0, 0.0, 0.0}, negZero[5] = {1.0, -0.0, -0.0, -0.0, -0.0};
        EXPECT_TRUE(Same5(negZero, zeroOracle)) << "-0.0 must equal +0.0 for a unity band's zero coefficients";
        double off[5];
        std::memcpy(off, o.best, sizeof off);
        off[4] = std::nextafter(off[4], HUGE_VAL);
        EXPECT_FALSE(Same5(off, o.best)) << "one more ulp from the argmin is not flagged";
        EXPECT_FALSE(Same5(cr, o.best)) << "the correctly rounded set must not pass where the argmin is elsewhere";
    }

    int bands = 0, cellBands = 0, namedBands = 0, mismatches = 0, mismatchIsCr = 0, argminDiffersFromCr = 0, printed = 0;
    std::vector<std::string> mismatchCrNames;
    ForEachOracleBand([&](const BandRef& r) {
        ++bands;
        if (r.kind == kCellBand) ++cellBands;
        if (r.kind == kNamedBand) ++namedBands;
        if (!Same5(r.oracle->best, r.cr)) ++argminDiffersFromCr;
        const bool ok = Same5(r.got, r.oracle->best);
        if (r.kind == kNamedBand) std::printf("[ ORACLE   ]   %s: %s (argmin %s CR)\n", r.label.c_str(), ok ? "equal to the argmin" : "MISMATCH", Same5(r.oracle->best, r.cr) ? "==" : "!=");
        if (!ok) {
            ++mismatches;
            const bool isCr = Same5(r.got, r.cr);
            if (isCr) {
                ++mismatchIsCr;
                mismatchCrNames.push_back(r.label);
            }
            if (printed++ < 20) {
                ADD_FAILURE() << r.label << (isCr ? " [published == CR]" : "") << ": published (b0 b1 b2 a1 a2) " << std::hexfloat << r.got[0] << ' ' << r.got[1] << ' ' << r.got[2] << ' '
                              << r.got[3] << ' ' << r.got[4] << " != oracle " << r.oracle->best[0] << ' ' << r.oracle->best[1] << ' ' << r.oracle->best[2] << ' ' << r.oracle->best[3] << ' '
                              << r.oracle->best[4] << std::defaultfloat;
            }
        }
        if (r.band.type == kPeak) EXPECT_EQ(std::memcmp(&r.got[1], &r.got[3], sizeof(double)), 0) << r.label << ": PEAK b1 and a1 must be one double";
    });

    const double wall = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    std::printf("[ ORACLE   ] bands %d (cells %d, sweep %d, named %d): MISMATCH %d (of which published == CR, i.e. a fallback: %d); argmin differs from CR (a CR-only build fails these) %d; wall %.2f s\n",
                bands, cellBands, bands - cellBands - namedBands, namedBands, mismatches, mismatchIsCr, argminDiffersFromCr, wall);
    for (const std::string& n : mismatchCrNames) std::printf("[ ORACLE   ]   FALLBACK (published == CR, not the argmin): %s\n", n.c_str());
    EXPECT_EQ(cellBands, 9 * 1 + 31);
    EXPECT_EQ(namedBands, kOracleNamedCount);
    EXPECT_EQ(kOracleNamedCount, 2);
    EXPECT_EQ(bands - cellBands - namedBands, kOracleSweepCount);
    EXPECT_GE(kOracleSweepCount, 2000);
    EXPECT_EQ(mismatches, 0);
    EXPECT_EQ(mismatchIsCr, 0) << "a band fell back to the correctly rounded set";
    EXPECT_GT(argminDiffersFromCr, 0) << "the oracle never leaves the correctly rounded set: a CR-only build could not fail this test";
    EXPECT_LT(wall, 30.0);
}

// TA1 (what tested): over the same cells, sweep and named bands, structural properties of the published set, independent of which lattice point is the argmin: each coefficient is within 1 ulp
//   of the correctly rounded design (the oracle's CR column: mpmath, rounded once at 400 bits), a PEAK's b1 and a1 are the same double (memcmp), and a 0 dB peak or shelf is exactly unity
//   {1, 0, 0, 0, 0}. POSITIVE CONTROLS: a coefficient 2 ulps from CR is reported outside the lattice, 1 ulp inside; and the +12 dB 30 Hz low shelf at 384 kHz has an oracle argmin
//   that is NOT the correctly rounded set, so a correct-rounding-only build fails the oracle test on it.
// TA2 (user-observable): no band is ever placed more than one representable step from the filter asked for; a peak keeps the shape its fast kernel assumes; a flat band is transparent.
// TA3 (semantics): the lattice is +-1 ulp around CR: 243 points, 81 for a PEAK; the Q2 kernel is selected by b1 == a1 bit-exact; peaks and shelves at 0 dB are unity.
TEST(EqualDepthDesign, PublishedCoefficientsStayInTheLatticeAndKeepTheKernelContract) {
    {
        double cr[5] = {1.0, -2.0, 1.0, -1.9, 0.9}, p[5];
        std::memcpy(p, cr, sizeof p);
        p[2] = std::nextafter(cr[2], HUGE_VAL);
        EXPECT_TRUE(InLattice(p, cr));
        p[2] = std::nextafter(p[2], HUGE_VAL);
        EXPECT_FALSE(InLattice(p, cr)) << "2 ulps outside the lattice is not flagged";
        EXPECT_FALSE(Same5(kOracleNearestCells[2][0].best, kOracleRounded[2][0])) << "the +12 dB low shelf's argmin must differ from CR (campaign 13.12), or this control is void";
    }
    int bands = 0, unity = 0, peaks = 0, outside = 0, printed = 0;
    ForEachOracleBand([&](const BandRef& r) {
        ++bands;
        if (IsUnityKind(r.band)) {
            const double u[5] = {1.0, 0.0, 0.0, 0.0, 0.0};
            ++unity;
            EXPECT_TRUE(Same5(r.got, u)) << r.label << ": a 0 dB peak or shelf must be unity";
            return;
        }
        if (r.band.type == kPeak) {
            ++peaks;
            EXPECT_EQ(std::memcmp(&r.got[1], &r.got[3], sizeof(double)), 0) << r.label << ": PEAK b1 and a1 must be one double";
        }
        if (!InLattice(r.got, r.cr)) {
            ++outside;
            if (printed++ < 20) ADD_FAILURE() << r.label << ": a published coefficient is more than 1 ulp from the correctly rounded design";
        }
    });
    std::printf("[ DESIGN   ] bands %d: unity %d, PEAK ties %d, outside the lattice %d\n", bands, unity, peaks, outside);
    EXPECT_EQ(outside, 0);
    EXPECT_GE(bands, 2000);
    EXPECT_GT(unity, 20) << "the sweep must contain 0 dB shelves, not only 0 dB peaks";
}

// TA1 (what tested): for every band type, a 0 dB PEAK, LOW_SHELF and HIGH_SHELF (gain +0.0f and -0.0f, at 44.1 / 96 / 768 kHz, f0 20 Hz / 1 kHz / 20 kHz, Q 0.1 / 0.7071 / 40) publishes exactly
//   {1, 0, 0, 0, 0}, bit for bit; and a 0 dB HIGH_PASS and LOW_PASS (control) do NOT publish unity.
// TA2 (user-observable): a flat band changes nothing the listener hears -- the unit does not run a recursion whose coefficients merely cancel -- and a high-pass or low-pass at "0 dB" still filters.
// TA3 (semantics): a 0 dB shelf publishes unity exactly as a 0 dB peak does, so the tie rule is literal and no noise-decided plateau remains.
TEST(EqualDepthDesign, ZeroDbPeaksAndShelvesPublishUnity) {
    const double unity[5] = {1.0, 0.0, 0.0, 0.0, 0.0};
    int checked = 0;
    for (const int fs : {44100, 96000, 768000})
        for (const float f : {20.0f, 1000.0f, 20000.0f})
            for (const float q : {0.1f, 0.7071f, 40.0f})
                for (const float g : {0.0f, -0.0f}) {
                    for (const int type : {kPeak, kLowShelf, kHighShelf}) {
                        const std::vector<double> v = PublishedOneBand(fs, f, g, q, type);
                        EXPECT_TRUE(Same5(v.data(), unity)) << TypeName(type) << " 0 dB f=" << f << " q=" << q << " fs=" << fs << " is not unity";
                        ++checked;
                    }
                    for (const int type : {kHighPass, kLowPass}) {
                        const std::vector<double> v = PublishedOneBand(fs, f, g, q, type);
                        EXPECT_FALSE(Same5(v.data(), unity)) << TypeName(type) << " at 0 dB must remain a real filter";
                    }
                }
    EXPECT_EQ(checked, 3 * 3 * 3 * 2 * 3);
}

// TA1 (what tested): for each of the five types, a band with Q = +infinity, Q = 1e30 and Q = 1e6 publishes the SAME finite coefficients bit for bit (the native Q clamp is [0.01, 1e6]); Q = 0.001
//   publishes the same as Q = 0.01; and a NaN Q, a NaN or infinite frequency and an infinite gain publish only finite coefficients (unity if the design is non-finite).
// TA2 (user-observable): a corrupted or absurd preset value can never turn the EQ into NaN (a NaN in the recursion never clears; the listener would lose audio until the app restarts), and a Q
//   beyond any musical value is the same filter as the limit.
// TA3 (semantics): Q is clamped natively to [0.01, 1e6]; unity is published if any designed coefficient is non-finite; the NaN rule.
TEST(EqualDepthDesign, QClampHoldsAndAbsurdInputsPublishFiniteCoefficients) {
    const float inf = std::numeric_limits<float>::infinity(), nan = std::numeric_limits<float>::quiet_NaN();
    for (const int type : {kPeak, kLowShelf, kHighShelf, kHighPass, kLowPass}) {
        SCOPED_TRACE(TypeName(type));
        const std::vector<double> atLimit = PublishedOneBand(48000, 1000.0f, 6.0f, 1.0e6f, type);
        for (const double d : atLimit) ASSERT_TRUE(std::isfinite(d));
        const std::vector<double> atInf = PublishedOneBand(48000, 1000.0f, 6.0f, inf, type);
        const std::vector<double> at1e30 = PublishedOneBand(48000, 1000.0f, 6.0f, 1.0e30f, type);
        EXPECT_TRUE(Same5(atInf.data(), atLimit.data())) << "Q = +inf differs from Q = 1e6";
        EXPECT_TRUE(Same5(at1e30.data(), atLimit.data())) << "Q = 1e30 differs from Q = 1e6";
        EXPECT_TRUE(Same5(PublishedOneBand(48000, 1000.0f, 6.0f, 0.001f, type).data(), PublishedOneBand(48000, 1000.0f, 6.0f, 0.01f, type).data())) << "Q = 0.001 differs from Q = 0.01";
        for (const std::vector<double>& v : {PublishedOneBand(48000, 1000.0f, 6.0f, nan, type), PublishedOneBand(48000, nan, 6.0f, 1.0f, type), PublishedOneBand(48000, inf, 6.0f, 1.0f, type),
                                             PublishedOneBand(48000, 1000.0f, inf, 1.0f, type), PublishedOneBand(48000, 1000.0f, -inf, 1.0f, type)})
            for (const double d : v) EXPECT_TRUE(std::isfinite(d)) << "an absurd input published a non-finite coefficient";
    }
}

// ================================================================================================================================
// The convolver and the graphic EQ's FIR in float64
// ================================================================================================================================
//
// The six cells (equal_depth_conv_reference.h): the graphic EQ at 4,096 taps / 44.1 kHz and 65,536 taps / 768 kHz through the real eq path (block 256, the 10-band and the
// 31-band table stated there), the room IR at 4,096 and 65,536 taps (block 1,024, stereo IR) and the EQ's private convolver (block 256, mono IR) at the same two sizes, through
// the convolver directly. Inputs: 8,192 frames of sine, seeded noise and an impulse. Three readings per cell: the exact double-double reference, the scipy / FFmpeg / CamillaDSP
// peers, and the frozen baseline float32 unit (test/equal_depth_g2_prerite.bin, frozen from the original float32 sources).
//
// A note on the reference's cost: an output frame n depends on taps 0 .. n only, so with 8,192-frame inputs a 65,536-tap cell costs the same direct sum as an 8,192-tap one.
// Only the 4,096-tap cells wrap the frequency-domain delay line (P = 6 partitions of 768 taps, S = 16 spectra, at block 256; P = 4, S = 4 at block 1,024; against 32 and 8 input blocks); the 65,536-tap cells fill
// it only partly (S = 256 / 64 against the same 32 / 8 blocks).
namespace {

constexpr int kRecordFloats = kFrames * kChannels;
constexpr size_t kPreHeaderBytes = 8 + 4 * 4;
constexpr int kConvRealizations = 16;  // the peer-parity ensemble: 16 deterministic realizations per input

const std::string& G2PreBytes() {
    static const std::string bytes = ReadAll(CppFile("test/equal_depth_g2_prerite.bin"));
    return bytes;
}

::testing::AssertionResult G2FixtureOk() {
    const std::string& b = G2PreBytes();
    if (b.size() != kG2PreRiteFileBytes) return ::testing::AssertionFailure() << "equal_depth_g2_prerite.bin is " << b.size() << " bytes, the header records " << kG2PreRiteFileBytes;
    if (fnv1a64(b.data(), b.size()) != kG2PreRiteFileDigest) return ::testing::AssertionFailure() << "equal_depth_g2_prerite.bin does not match its recorded digest";
    return ::testing::AssertionSuccess();
}

/** The frozen baseline float32 output of cell c on input i (interleaved stereo, kFrames frames). Call G2FixtureOk() first. */
std::vector<float> G2PreRecord(int c, int i) {
    std::vector<float> v(kRecordFloats);
    std::memcpy(v.data(), G2PreBytes().data() + kPreHeaderBytes + static_cast<size_t>(c * kInputCount + i) * kRecordFloats * sizeof(float), v.size() * sizeof(float));
    return v;
}

/** The frozen baseline float taps of graphic cell g (0: 4,096; 1: 65,536). */
std::vector<float> G2PreTaps(int g) {
    const size_t base = kPreHeaderBytes + static_cast<size_t>(kConvCellCount * kInputCount) * kRecordFloats * sizeof(float);
    std::vector<float> v(g == 0 ? 4096 : 65536);
    std::memcpy(v.data(), G2PreBytes().data() + base + (g == 0 ? 0 : 4096 * sizeof(float)), v.size() * sizeof(float));
    return v;
}

const std::vector<float>& RoomIr(int c) {
    static std::map<int, std::vector<float>> cache;
    auto it = cache.find(c);
    if (it == cache.end()) it = cache.emplace(c, makeSeededDecayingNoiseIr(convCells()[static_cast<size_t>(c)].taps, convCells()[static_cast<size_t>(c)].irChannels)).first;
    return it->second;
}

NativeEqState* MakeGraphicUnitAt(int tableCell, int sampleRate) {
    const std::vector<GraphicBandSpec>& tab = graphicTable(tableCell);
    float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
    int type[kMaxBands];
    bool en[kMaxBands];
    for (size_t i = 0; i < tab.size(); ++i) {
        freq[i] = tab[i].freq;
        gain[i] = tab[i].gainDb;
        q[i] = 1.0f;
        type[i] = kPeak;
        en[i] = true;
    }
    NativeEqState* st = eq_create(kMaxBands, kChannels, sampleRate);
    eq_configure(st, freq, gain, q, type, en, static_cast<int>(tab.size()), 0.0f, 0.0f, EQ_MODE_GRAPHIC);
    return st;
}

NativeEqState* MakeGraphicUnit(int c) { return MakeGraphicUnitAt(c, convCells()[static_cast<size_t>(c)].sampleRate); }

double GraphicPreGain(int c) {
    static std::map<int, double> cache;
    auto it = cache.find(c);
    if (it == cache.end()) {
        NativeEqState* st = MakeGraphicUnit(c);
        it = cache.emplace(c, UnitCoefficients(st)[0]).first;
        eq_destroy(st);
    }
    return it->second;
}

/** The unit's own double taps of graphic cell g: the very call eq_configure makes, on the same table (deterministic, so the same bytes). */
const std::vector<double>& GraphicTapsLive(int g) {
    static std::map<int, std::vector<double>> cache;
    auto it = cache.find(g);
    if (it == cache.end()) {
        const ConvCell& cell = convCells()[static_cast<size_t>(g)];
        const std::vector<GraphicBandSpec>& tab = graphicTable(g);
        std::vector<BiquadBandRaw> raw(tab.size());
        for (size_t i = 0; i < tab.size(); ++i) raw[i] = {tab[i].freq, tab[i].gainDb, 1.0f, true};
        std::vector<double> taps(static_cast<size_t>(compute_fir_tap_count(cell.sampleRate)));
        size_t actual = 0;
        synthesize_graphic_fir(raw.data(), raw.size(), cell.sampleRate, taps.data(), &actual);
        taps.resize(actual);
        it = cache.emplace(g, std::move(taps)).first;
    }
    return it->second;
}

/** The unit of cell c on interleaved float32-valued input x: T = double runs the double face (eq_process_double / convolver_process_double), T = float the float entry. */
template <typename T>
std::vector<T> RunConv(int c, const std::vector<float>& x, const std::vector<int>* callSizes = nullptr) {
    const ConvCell& cell = convCells()[static_cast<size_t>(c)];
    std::vector<T> y(x.begin(), x.end());
    const int frames = static_cast<int>(x.size() / kChannels);
    if (cell.kind == kGraphicEq) {
        NativeEqState* st = MakeGraphicUnit(c);
        auto call = [&](int at, int n) {
            T* p = y.data() + static_cast<size_t>(at) * kChannels;
            if constexpr (std::is_same_v<T, double>) eq_process_double(st, p, n * kChannels);
            else eq_process(st, p, n * kChannels);
        };
        if (callSizes) {
            int at = 0;
            for (int n : *callSizes) { call(at, n); at += n; }
        } else {
            for (int at = 0; at < frames; at += cell.callFrames) call(at, std::min(cell.callFrames, frames - at));
        }
        eq_destroy(st);
    } else {
        const std::vector<float>& ir = RoomIr(c);
        ConvolverState* cs;
        std::vector<double> ird;
        if constexpr (std::is_same_v<T, double>) {
            ird.assign(ir.begin(), ir.end());
            cs = convolver_create_double(cell.sampleRate, kChannels, cell.block, ird.data(), cell.taps, cell.irChannels);
        } else {
            cs = convolver_create(cell.sampleRate, kChannels, cell.block, ir.data(), cell.taps, cell.irChannels);
        }
        if (!cs) {
            ADD_FAILURE() << "convolver_create failed for " << cell.name;
            return y;
        }
        for (int at = 0; at < frames; at += cell.block) {
            T* p = y.data() + static_cast<size_t>(at) * kChannels;
            if constexpr (std::is_same_v<T, double>) convolver_process_double(cs, p, cell.block);
            else convolver_process(cs, p, cell.block);
        }
        convolver_destroy(cs);
    }
    return y;
}

/** The exact reference of cell c, input i, realization r (cached). Graphic: the unit's own double taps, the 256-frame latency and the unit's published pre-gain. */
const Reference& ConvRefOf(int c, int i, int r, int delay = -1) {
    static std::map<std::tuple<int, int, int, int>, Reference> cache;
    const auto key = std::make_tuple(c, i, r, delay);
    auto it = cache.find(key);
    if (it == cache.end()) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        const std::vector<float> x = makeInputRealization(i, cell.sampleRate, r);
        Reference ref;
        if (cell.kind == kGraphicEq) {
            const std::vector<double>& taps = GraphicTapsLive(c);
            ref = convolveReferenceDD({taps, taps}, cell.taps, x, delay < 0 ? cell.block : delay, GraphicPreGain(c));
        } else {
            ref = directCellReference(cell, RoomIr(c), x);
        }
        it = cache.emplace(key, std::move(ref)).first;
    }
    return it->second;
}

std::string ConvTag(int c, int i) { return std::string(convCells()[static_cast<size_t>(c)].name) + "/" + inputName(i); }

// ---- the named peers (equal_depth_peer.py, convolver modes) ----------------------------------------------------------------------------
struct ConvPeerRun {
    bool ok = false;
    std::string detail;
    double seconds = 0.0;
    std::vector<std::vector<double>> out;  // [local cell * kInputCount + input]: kConvRealizations consecutive stereo outputs
};

/** The ensemble of the cells `sel` through one peer ("oaconvolve", "ffmpeg-afir", "camilladsp-conv") in ONE python invocation. */
const ConvPeerRun& ConvPeer(const std::string& peer, const std::string& exe, const std::vector<int>& sel) {
    static std::map<std::string, ConvPeerRun> runs;
    std::string key = peer;
    for (int c : sel) key += ":" + std::to_string(c);
    const auto found = runs.find(key);
    if (found != runs.end()) return found->second;
    ConvPeerRun& run = runs[key];
    const auto t0 = std::chrono::steady_clock::now();
    namespace fs = std::filesystem;
    const fs::path dir = fs::temp_directory_path() / ("equal_depth_convpeer_" + std::to_string(runs.size()) + "_" + std::to_string(ED_GETPID()));
    std::error_code ec;
    fs::create_directories(dir, ec);
    for (size_t lc = 0; lc < sel.size(); ++lc) {
        const int c = sel[lc];
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        std::vector<double> head = {static_cast<double>(cell.kind == kGraphicEq ? 1 : cell.irChannels), static_cast<double>(cell.taps),
                                    static_cast<double>(cell.kind == kGraphicEq ? cell.block : 0), cell.kind == kGraphicEq ? GraphicPreGain(c) : 1.0,
                                    static_cast<double>(cell.sampleRate)};
        if (cell.kind == kGraphicEq) {
            const std::vector<double>& t = GraphicTapsLive(c);
            head.insert(head.end(), t.begin(), t.end());
        } else {
            for (int ch = 0; ch < cell.irChannels; ++ch) {
                const std::vector<double> h = irChannelOf(RoomIr(c), cell.irChannels, ch);
                head.insert(head.end(), h.begin(), h.end());
            }
        }
        std::ofstream(dir / ("conv_" + std::to_string(lc) + ".bin"), std::ios::binary).write(reinterpret_cast<const char*>(head.data()), static_cast<std::streamsize>(head.size() * sizeof(double)));
        for (int i = 0; i < kInputCount; ++i) {
            std::vector<double> all;
            for (int r = 0; r < kConvRealizations; ++r) {
                const std::vector<double> x = Widen(makeInputRealization(i, cell.sampleRate, r));
                all.insert(all.end(), x.begin(), x.end());
            }
            std::ofstream(dir / ("in_" + std::to_string(lc) + "_" + std::to_string(i) + ".bin"), std::ios::binary)
                .write(reinterpret_cast<const char*>(all.data()), static_cast<std::streamsize>(all.size() * sizeof(double)));
        }
    }
    const std::string script = std::string(EQUAL_DEPTH_TESTS_REPO_ROOT) + "/tools/resampler_bench/equal_depth_peer.py";
    std::string text;
    const std::string peerArgs = " " + peer + (exe.empty() ? std::string() : " \"" + exe + "\"");
    const int rc = RunCapture(Py() + "\"" + script + "\" \"" + dir.string() + "\" " + std::to_string(sel.size()) + " " + std::to_string(kInputCount) + " " + std::to_string(kConvRealizations) + peerArgs + " 2>&1", &text);
    run.detail = text;
    if (rc == 0) {
        run.ok = true;
        for (size_t lc = 0; lc < sel.size() && run.ok; ++lc)
            for (int i = 0; i < kInputCount; ++i) {
                const std::string b = ReadAll((dir / ("out_" + std::to_string(lc) + "_" + std::to_string(i) + ".bin")).string());
                std::vector<double> y(b.size() / sizeof(double));
                std::memcpy(y.data(), b.data(), y.size() * sizeof(double));
                if (y.size() != static_cast<size_t>(kConvRealizations) * kRecordFloats) run.ok = false;
                run.out.push_back(std::move(y));
            }
    }
    fs::remove_all(dir, ec);
    run.seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    return run;
}

/** Peer-parity body for the cells `sel` against one peer; `wallLimit` > 0 asserts the 30 s law. */
void ConvV2AgainstPeer(const std::string& peerName, const std::string& exe, const std::vector<int>& sel, double wallLimit) {
    ASSERT_TRUE(PythonImports());
    const auto t0 = std::chrono::steady_clock::now();
    const ConvPeerRun& peer = ConvPeer(peerName, exe, sel);
    ASSERT_TRUE(peer.ok) << "the " << peerName << " peer helper failed: " << peer.detail;
    std::printf("\n%s", peer.detail.c_str());
    std::printf("V2 ensemble: %d realizations per input; peer batch wall %.1f s\n", kConvRealizations, peer.seconds);
    std::printf("%-36s %-10s | %10s %10s | %9s | %s\n", "cell", "input", "unit (dB)", "peer (dB)", "margin", "V2");
    std::string behind, insane;
    int ahead = 0, bad = 0;
    for (size_t lc = 0; lc < sel.size(); ++lc) {
        const int c = sel[lc];
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        double sumU[kInputCount] = {}, sumP[kInputCount] = {};
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<double>& pout = peer.out[lc * kInputCount + static_cast<size_t>(i)];
            for (int r = 0; r < kConvRealizations; ++r) {
                const std::vector<float> x = makeInputRealization(i, cell.sampleRate, r);
                const Reference& ref = ConvRefOf(c, i, r);
                const Err eu = measure(RunConv<double>(c, x).data(), ref);
                const Err ep = measure(pout.data() + static_cast<size_t>(r) * kRecordFloats, ref);
                for (int ch = 0; ch < 2; ++ch) {
                    sumU[i] += std::pow(10.0, eu.rmsDb[ch] / 10.0);
                    sumP[i] += std::pow(10.0, ep.rmsDb[ch] / 10.0);
                }
            }
            const double n = 2.0 * kConvRealizations;
            const double u = 10.0 * std::log10(sumU[i] / n), p = 10.0 * std::log10(sumP[i] / n);
            std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | row %s (printed, not asserted)\n", cell.name, inputName(i), u, p, u - p, u <= p ? "ahead" : "behind");
        }
        const double nCont = 2.0 * kConvRealizations * 2, nAll = 2.0 * kConvRealizations * kInputCount;
        const double cu = 10.0 * std::log10((sumU[0] + sumU[1]) / nCont), cp = 10.0 * std::log10((sumP[0] + sumP[1]) / nCont);
        const double pu = 10.0 * std::log10((sumU[0] + sumU[1] + sumU[2]) / nAll), pp = 10.0 * std::log10((sumP[0] + sumP[1] + sumP[2]) / nAll);
        const bool contAhead = cu <= cp, pooledAhead = pu <= pp;
        std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | CELL continuous %s\n", cell.name, "(sine+nz)", cu, cp, cu - cp, contAhead ? "AHEAD" : "BEHIND");
        std::printf("%-36s %-10s | %10.2f %10.2f | %+8.2f  | CELL pooled     %s\n", cell.name, "(all)", pu, pp, pu - pp, pooledAhead ? "AHEAD" : "BEHIND");
        ((contAhead && pooledAhead) ? ahead : bad)++;
        if (!contAhead) behind += std::string("\n  CELL ") + cell.name + " CONTINUOUS (sine+noise): unit " + std::to_string(cu) + " dB, peer " + std::to_string(cp) + " dB (+" + std::to_string(cu - cp) + ")";
        if (!pooledAhead) behind += std::string("\n  CELL ") + cell.name + " POOLED (all inputs): unit " + std::to_string(pu) + " dB, peer " + std::to_string(pp) + " dB (+" + std::to_string(pu - pp) + ")";
        // Sanity, not a verdict: both are float64 convolutions of the same taps, so both must sit far below the float32 word. A figure above -200 dB says the reference
        // or the peer's alignment / normalisation is the suspect, not the unit.
        if (!(cu < -200.0 && cp < -200.0)) insane += std::string("\n  CELL ") + cell.name + ": unit " + std::to_string(cu) + " dB, peer " + std::to_string(cp) + " dB";
    }
    const double wall = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    std::printf("V2 ENSEMBLE SUMMARY: cells ahead on both figures %d / behind on either %d; test wall %.1f s\n", ahead, bad, wall);
    EXPECT_TRUE(behind.empty()) << "V2 INFERIOR (a cell behind the " << peerName << " peer on the 16-realization power-mean) -- goes to the Regent by name:" << behind;
    EXPECT_TRUE(insane.empty()) << "a float64 convolution reads worse than -200 dB against the exact reference: the reference or the peer alignment is the suspect:" << insane;
    if (wallLimit > 0.0) EXPECT_LE(wall, wallLimit) << "the V2 test must stay within the 30 s per-test law";
}

const std::vector<int> kTier4k = {0, 2, 4};
const std::vector<int> kTier64k = {1, 3, 5};
const std::vector<int> kTier32k = {6};  // the 352.8 kHz graphic tier (block 256, 32,768 taps)

// ---- no-allocation scan: function bodies of the process paths --------------------------------------------------------------------------------
/** name -> brace-matched body, for every function-like definition `name(...) {` in `code` (comments and literals already blanked). */
std::map<std::string, std::string> FunctionBodies(const std::string& code) {
    static const std::regex head(R"((\w+)\s*\(([^;{}]*)\)\s*(?:const\s*)?(?:noexcept\s*)?\{)");
    std::map<std::string, std::string> bodies;
    for (std::sregex_iterator it(code.begin(), code.end(), head), end; it != end; ++it) {
        const std::string name = (*it)[1];
        if (name == "if" || name == "for" || name == "while" || name == "switch" || name == "catch") continue;
        size_t open = static_cast<size_t>(it->position(0) + it->length(0)) - 1, depth = 0, k = open;
        for (; k < code.size(); ++k) {
            if (code[k] == '{') ++depth;
            else if (code[k] == '}' && --depth == 0) break;
        }
        bodies[name] += code.substr(open, k - open + 1);
    }
    return bodies;
}

/** Allocation spellings in a body: the C allocators, new / delete, and the growing std containers. Returns the offending tokens. */
std::vector<std::string> AllocationTokens(const std::string& body) {
    static const std::regex bad(R"(\b(malloc|calloc|realloc|free|aligned_alloc|posix_memalign|new|delete|make_unique|make_shared|push_back|emplace_back|resize|reserve)\b|std::(vector|string|map|deque|list))");
    std::vector<std::string> hits;
    for (std::sregex_iterator it(body.begin(), body.end(), bad), end; it != end; ++it) hits.push_back(it->str());
    return hits;
}

/** The process-path closure: every function defined in `bodies` that a root (transitively) names. */
std::set<std::string> ProcessClosure(const std::map<std::string, std::string>& bodies, const std::vector<std::string>& roots) {
    std::set<std::string> seen;
    std::vector<std::string> todo = roots;
    while (!todo.empty()) {
        const std::string n = todo.back();
        todo.pop_back();
        const auto b = bodies.find(n);
        if (b == bodies.end() || !seen.insert(n).second) continue;
        for (const auto& other : bodies)
            if (!seen.count(other.first) && std::regex_search(b->second, std::regex("\\b" + other.first + "\\s*[(<]"))) todo.push_back(other.first);
    }
    return seen;
}

}  // namespace

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvReference -- the reference is itself TRUE, and the cells are legal
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): convolveReferenceDD (direct convolution in double-double) on four controls: (1) dyadic taps and inputs whose every product and partial sum is exactly representable in
//   double (1,000 taps, 2,000 frames, both channels): the dd result equals the plain double sum bit for bit with a zero low word; (2) taps {2^60, 1, -2^60} on a constant input: the exact
//   answer 1 is returned where the plain double sum returns 0 (the cancellation a double accumulator loses); (3) an impulse input (the sparse path) with a 3-frame delay and gain 0.5:
//   y[3 + m] equals 0.5 * x0 * h[m] exactly, and the 3 frames before are zero; (4) a dense input over a 100-tap filter equals the same sum done as two half-length convolutions added in dd.
// TA2 (user-observable): every figure reported about the convolver ("N dB cleaner than before") is measured against this reference; a reference that lost a bit would tell a listener the
//   room correction or the graphic EQ is better or worse than it is.
// TA3 (semantics): direct time-domain convolution in double-double, deterministic, no libm; a TRUE yardstick; the peers' agreement with it to -200 dB is
//   asserted again by every peer-parity test (its sanity clause).
TEST(EqualDepthConvReference, DirectConvolutionInDoubleDoubleIsExactOnItsControls) {
    {
        const int nh = 1000, nx = 2000;
        std::vector<double> h(static_cast<size_t>(nh));
        std::vector<float> in(static_cast<size_t>(nx) * 2);
        for (int k = 0; k < nh; ++k) h[static_cast<size_t>(k)] = ((k * 7) % 13 - 6) / 1024.0;
        for (int n = 0; n < nx; ++n) {
            in[static_cast<size_t>(2 * n)] = static_cast<float>(((n * 5) % 11 - 5) / 256.0);
            in[static_cast<size_t>(2 * n + 1)] = static_cast<float>(((n * 3) % 7 - 3) / 256.0);
        }
        const Reference r = convolveReferenceDD({h, h}, nh, in, 0, 1.0);
        for (int ch = 0; ch < 2; ++ch)
            for (int n = 0; n < nx; ++n) {
                double s = 0.0;
                for (int k = 0; k <= std::min(n, nh - 1); ++k) s += h[static_cast<size_t>(k)] * static_cast<double>(in[static_cast<size_t>(2 * (n - k) + ch)]);
                ASSERT_EQ(s, r.hi[static_cast<size_t>(2 * n + ch)]) << "n " << n << " ch " << ch;
                ASSERT_EQ(0.0, r.lo[static_cast<size_t>(2 * n + ch)]);
            }
    }
    {
        const std::vector<double> h = {std::ldexp(1.0, 60), 1.0, -std::ldexp(1.0, 60)};
        const std::vector<float> in(static_cast<size_t>(6) * 2, 1.0f);
        const Reference r = convolveReferenceDD({h, h}, 3, in, 0, 1.0);
        const double plain = (h[0] * 1.0 + h[1] * 1.0) + h[2] * 1.0;
        EXPECT_EQ(plain, 0.0) << "the control is void: the plain double sum must lose the 1";
        EXPECT_EQ(r.hi[4] + r.lo[4], 1.0);
    }
    {
        const int nh = 300, nx = 600, delay = 3;
        const std::vector<float> h32 = makeSeededDecayingNoiseIr(nh, 1);
        const std::vector<double> h = irChannelOf(h32, 1, 0);
        std::vector<float> in(static_cast<size_t>(nx) * 2, 0.0f);
        in[0] = 0.5f;
        in[static_cast<size_t>(2 * 5 + 1)] = -0.25f;
        const Reference r = convolveReferenceDD({h, h}, nh, in, delay, 0.5);
        for (int n = 0; n < delay; ++n) EXPECT_EQ(r.hi[static_cast<size_t>(2 * n)], 0.0);
        for (int m = 0; m < nh; ++m) {
            ASSERT_EQ(r.hi[static_cast<size_t>(2 * (delay + m))], 0.5 * 0.5 * h[static_cast<size_t>(m)]) << "m " << m;
            ASSERT_EQ(r.hi[static_cast<size_t>(2 * (delay + m + 5) + 1)], 0.5 * -0.25 * h[static_cast<size_t>(m)]) << "m " << m;
        }
    }
    {
        const int nh = 100, nx = 700;
        const std::vector<double> h = irChannelOf(makeSeededDecayingNoiseIr(nh, 1), 1, 0);
        const std::vector<float> in = makeInput(1, 48000);
        std::vector<float> x(in.begin(), in.begin() + nx * 2);
        std::vector<double> hA(h.begin(), h.begin() + 50), hB(h.begin() + 50, h.end());
        const Reference whole = convolveReferenceDD({h, h}, nh, x, 0, 1.0);
        const Reference a = convolveReferenceDD({hA, hA}, 50, x, 0, 1.0);
        const Reference b = convolveReferenceDD({hB, hB}, 50, x, 50, 1.0);  // taps 50 .. 99 are the second half, delayed by 50
        double worst = 0.0;
        for (size_t i = 0; i < whole.hi.size(); ++i) {
            const DD s = ddAdd({a.hi[i], a.lo[i]}, {b.hi[i], b.lo[i]});
            worst = std::max(worst, std::fabs((whole.hi[i] - s.hi) + (whole.lo[i] - s.lo)));
        }
        EXPECT_LE(worst, 1e-28) << "the split sum disagrees with the whole sum beyond double-double rounding";
    }
}

// TA1 (what tested): the generated IRs and tables: makeSeededDecayingNoiseIr is bit-identical on regeneration, has unit L2 norm per channel (1e-6), a stereo IR's channels differ, the energy of
//   the first quarter exceeds the last quarter's by more than 40 dB (it decays); the six cells' taps, blocks and call sizes are the stated ones; the 4,096-tap cells wrap the FDL
//   (S = (P - 1) hop + 1 delay-line spectra, P = ceil(taps / (fft - block)), against 8192 / block input blocks) and the 65,536-tap cells do not; both graphic tables are in range and have a largest positive gain (so the pre-gain is not 1).
// TA2 (user-observable): the "room" the measurement convolves is a legal reverberant tail, not a degenerate impulse or silence, and the graphic curves are the kind of curve a listener dials.
// TA3 (semantics): cells: tiers, block 1,024 room and block 256 private, seeded decaying noise, the FDL wraps at 4,096 taps (P = 6, S = 16 at block 256).
TEST(EqualDepthConvReference, CellsIrsAndTablesAreLegal) {
    ASSERT_EQ(convCells().size(), static_cast<size_t>(kConvCellCount));
    for (int c = 0; c < kConvCellCount; ++c) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        EXPECT_TRUE(cell.taps == 4096 || cell.taps == 32768 || cell.taps == 65536);
        // A partition is fft - block taps (fft = max(2 block, 1024)), spanning hop = (fft - block) / block input blocks; the FDL holds S = (P - 1) hop + 1 spectra.
        const int fft = std::max(2 * cell.block, 1024), span = fft - cell.block, hop = span / cell.block;
        const int p = (cell.taps + span - 1) / span, slots = (p - 1) * hop + 1, blocks = kFrames / cell.block;
        if (cell.taps == 4096) EXPECT_GT(blocks, slots) << "a 4,096-tap cell must wrap the FDL (block 256: P 6, S 16 of 32 blocks; block 1024: P 4, S 4 of 8 blocks)";
        else EXPECT_LE(blocks, slots) << "a 32,768- or 65,536-tap cell never wraps within 8,192 frames";
        if (cell.kind == kRoomConvolver) EXPECT_EQ(cell.block, 1024);
        else EXPECT_EQ(cell.block, cell.kind == kGraphicEq ? eqFirBlockForRate(cell.sampleRate) : kEqFirBlockStandard);
        if (cell.kind == kGraphicEq) {
            float peak = 0.0f;
            for (const GraphicBandSpec& b : graphicTable(c)) {
                EXPECT_GE(b.freq, 20.0f);
                EXPECT_LE(b.freq, 20000.0f);
                peak = std::max(peak, b.gainDb);
            }
            EXPECT_GT(peak, 0.0f);
            EXPECT_EQ(cell.callFrames, cell.sampleRate / 100);
            EXPECT_EQ(cell.block, eq_fir_block_for_rate(cell.sampleRate)) << "the cell's graphic block must be the production tier block (13.19)";
        } else {
            const std::vector<float>& ir = RoomIr(c);
            ASSERT_EQ(ir.size(), static_cast<size_t>(cell.taps) * static_cast<size_t>(cell.irChannels));
            EXPECT_EQ(ir, makeSeededDecayingNoiseIr(cell.taps, cell.irChannels)) << "not deterministic";
            for (int ch = 0; ch < cell.irChannels; ++ch) {
                const std::vector<double> h = irChannelOf(ir, cell.irChannels, ch);
                double e = 0.0, q1 = 0.0, q4 = 0.0;
                for (size_t k = 0; k < h.size(); ++k) {
                    e += h[k] * h[k];
                    if (k < h.size() / 4) q1 += h[k] * h[k];
                    if (k >= 3 * h.size() / 4) q4 += h[k] * h[k];
                }
                EXPECT_NEAR(e, 1.0, 1e-6);
                EXPECT_GT(10.0 * std::log10(q1 / q4), 40.0) << "the IR does not decay";
            }
            if (cell.irChannels == 2) EXPECT_NE(irChannelOf(ir, 2, 0), irChannelOf(ir, 2, 1));
        }
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvFixture -- the frozen baseline bytes are intact
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): reads test/equal_depth_g2_prerite.bin; asserts its size and FNV-1a 64 equal the header's, its magic and counts are "EDG2PRE1" / 6 / 3 / 8192 / 2, every one of the 18 output
//   records hashes to the digest recorded for it, and the two float-tap blocks hash to the recorded tap digests.
// TA2 (user-observable): the "before" every depth / output-word sentence is measured against is the float32 engine as it shipped; a corrupted or re-frozen fixture would make the gain look larger or smaller than it is.
// TA3 (semantics): the float32 baseline reading is taken once, before the float64 change, and frozen; provenance and flags are recorded in the header.
TEST(EqualDepthConvFixture, PreRiteBytesAreIntactAndMatchTheirRecordedDigests) {
    ASSERT_TRUE(G2FixtureOk());
    ASSERT_TRUE(kG2PreRiteFrozen);
    const std::string& b = G2PreBytes();
    EXPECT_EQ(b.substr(0, 8), "EDG2PRE1");
    uint32_t counts[4];
    std::memcpy(counts, b.data() + 8, sizeof counts);
    EXPECT_EQ(counts[0], static_cast<uint32_t>(kConvCellCount));
    EXPECT_EQ(counts[1], static_cast<uint32_t>(kInputCount));
    EXPECT_EQ(counts[2], static_cast<uint32_t>(kFrames));
    EXPECT_EQ(counts[3], static_cast<uint32_t>(kChannels));
    for (int c = 0; c < kConvCellCount; ++c)
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<float> rec = G2PreRecord(c, i);
            EXPECT_EQ(fnv1a64(rec.data(), rec.size() * sizeof(float)), kG2PreRite[c][i].digest) << ConvTag(c, i);
        }
    for (int g = 0; g < 2; ++g) {
        const std::vector<float> t = G2PreTaps(g);
        EXPECT_EQ(fnv1a64(t.data(), t.size() * sizeof(float)), kG2PreRiteTapsDigest[g]) << "pre-rite taps " << g;
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvDepth -- depth and output word
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): for each of the 6 cells x 3 inputs x 2 channels, runs the live unit (graphic: eq_process_double in sr/100-frame calls through the real eq path; direct: convolver_process_double
//   in whole blocks) and its float entry (eq_process / convolver_process), measures RMS and peak error against the double-double reference in dB re the reference RMS, and the frozen baseline
//   float32 unit's output against the SAME reference. Asserts: double-face RMS and peak <= the baseline float32 unit's, and float-entry RMS <= the baseline float32 unit's. Prints every figure in
//   absolute dB, and the output-word statement per cell: the baseline float32 unit's error against the exact convolution of ITS OWN taps (the arithmetic alone, frozen) against the rounding floor of the
//   float32 output word (the reference rounded to float32): EXCEEDS when more than 3 dB above. For the direct cells it also asserts the live reference reproduces the frozen reference RMS
//   (drift alarm); for the graphic cells the design shift of the taps is the baseline unit's error against the live reference minus its own-taps error, printed.
// TA2 (user-observable): the room correction and the graphic EQ are closer to the mathematically exact filtered signal than the float32 baseline at every sampled setting, so neither adds
//   hiss or colour of its own at the float32 level, and no setting got worse.
// TA3 (semantics): double <= float32 at every cell, absolute figure reported, no absolute floor imposed; honesty of the gain: a release note claims only what the output-word lines show;
//   whole-unit float64; worse than the baseline anywhere fails the test, named.
TEST(EqualDepthConvDepth, V1_DoubleUnitNoWorseThanFloat32_V5_Statement) {
    ASSERT_TRUE(G2FixtureOk());
    std::printf("\n%-36s %-8s %2s | %9s %9s | %9s %9s | %9s | %9s | %s\n", "cell", "input", "ch", "f32 vsLive", "f32 own", "dbl rms", "dbl peak", "f32entry", "floor rms", "V5 (f32 arithmetic vs output-word rounding)");
    for (int c = 0; c < kConvCellCount; ++c) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        for (int i = 0; i < kInputCount; ++i) {
            SCOPED_TRACE(ConvTag(c, i));
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const Reference& ref = ConvRefOf(c, i, 0);
            const std::vector<float> pre = G2PreRecord(c, i);
            // The baseline engine delayed the graphic path by 256 frames at every rate; the top tiers now use a 1,024-frame block. The frozen float32 output is judged against the same
            // exact convolution at ITS latency, so the depth comparison is of precision, not of the deliberate latency difference.
            const Err preErr = measure(pre.data(), cell.kind == kGraphicEq ? ConvRefOf(c, i, 0, kEqFirBlockStandard) : ref);
            const Err dbl = measure(RunConv<double>(c, x).data(), ref);
            const Err ext = measure(RunConv<float>(c, x).data(), ref);
            const Err flo = roundingFloor(ref);
            const G2PreRiteReading& own = kG2PreRite[c][i];
            for (int ch = 0; ch < 2; ++ch) {
                if (cell.kind != kGraphicEq) EXPECT_NEAR(dbl.refRms[ch], own.refRms[ch], own.refRms[ch] * 1e-13) << "reference drifted from the frozen fixture";
                EXPECT_LE(dbl.rmsDb[ch], preErr.rmsDb[ch]) << "V1: double-face RMS error worse than the pre-rite float32 unit, ch " << ch;
                EXPECT_LE(dbl.peakDb[ch], preErr.peakDb[ch]) << "V1: double-face peak error worse than the pre-rite float32 unit, ch " << ch;
                EXPECT_LE(ext.rmsDb[ch], preErr.rmsDb[ch]) << "V1: float-entry RMS error worse than the pre-rite float32 unit, ch " << ch;
                const double over = own.rmsDb[ch] - flo.rmsDb[ch];
                std::printf("%-36s %-8s %2d | %9.2f %9.2f | %9.2f %9.2f | %9.2f | %9.2f | %s (%+.1f dB over the word)\n", cell.name, inputName(i), ch, preErr.rmsDb[ch], own.rmsDb[ch],
                            dbl.rmsDb[ch], dbl.peakDb[ch], ext.rmsDb[ch], flo.rmsDb[ch], over > 3.0 ? "EXCEEDS" : "AT-FLOOR", over);
            }
        }
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvTaps -- the taps' design shift
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): synthesizes the 4,096-tap (10-band table, 44.1 kHz) and 65,536-tap (31-band table, 768 kHz) graphic FIRs with the live double synthesis and compares them with the frozen
//   baseline float taps of the same tables: prints the max absolute difference, the RMS difference, the baseline taps' peak and RMS and the differences relative to them, and asserts the
//   differences stay within the STATED bounds kShiftMaxAbs = 1.3e-7 / 6.0e-8 and kShiftRms = 8.5e-9 / 1.2e-9 (4,096 / 65,536 taps; measured 6.27e-8 / 2.98e-8 and 4.14e-9 / 5.69e-10). Also asserts the two sets are the same filter in kind (the
//   largest tap of each is within 1e-3 relative and they share the position of the peak tap).
// TA2 (user-observable): the graphic EQ the listener dials keeps the same curve in float64: the double synthesis moves the FIR by no more than the stated, tiny amount.
// TA3 (semantics): the taps' shift against the float32 baseline is measured and reported as a bound.
TEST(EqualDepthConvTaps, DoubleTapsShiftAgainstPreRiteFloatTapsIsBounded) {
    ASSERT_TRUE(G2FixtureOk());
    // STATED BOUND, set from the first measurement with about 2x headroom. Measured: max|dh| 6.27e-8 / 2.98e-8 (-145.5 / -147.7 dB re the peak tap),
    // rms|dh| 4.14e-9 / 5.69e-10 (-133.1 / -134.0 dB re the taps' RMS) at 4,096 / 65,536 taps.
    const double kShiftMaxAbs[2] = {1.3e-7, 6.0e-8};
    const double kShiftRms[2] = {8.5e-9, 1.2e-9};
    for (int g = 0; g < 2; ++g) {
        const std::vector<double>& live = GraphicTapsLive(g);
        const std::vector<float> pre = G2PreTaps(g);
        ASSERT_EQ(live.size(), pre.size());
        double maxAbs = 0.0, ss = 0.0, preSs = 0.0, prePeak = 0.0, livePeak = 0.0;
        size_t preAt = 0, liveAt = 0;
        for (size_t k = 0; k < live.size(); ++k) {
            const double d = live[k] - static_cast<double>(pre[k]);
            maxAbs = std::max(maxAbs, std::fabs(d));
            ss += d * d;
            preSs += static_cast<double>(pre[k]) * pre[k];
            if (std::fabs(static_cast<double>(pre[k])) > prePeak) { prePeak = std::fabs(static_cast<double>(pre[k])); preAt = k; }
            if (std::fabs(live[k]) > livePeak) { livePeak = std::fabs(live[k]); liveAt = k; }
        }
        const double rms = std::sqrt(ss / static_cast<double>(live.size()));
        std::printf("[ TAPS     ] %-34s taps %zu: max|dh| %.3e (%.1f dB re peak tap %.3e), rms|dh| %.3e (%.1f dB re taps rms %.3e)\n", convCells()[static_cast<size_t>(g)].name, live.size(), maxAbs,
                    20.0 * std::log10(maxAbs / prePeak), prePeak, rms, 20.0 * std::log10(rms / std::sqrt(preSs / static_cast<double>(live.size()))), std::sqrt(preSs / static_cast<double>(live.size())));
        EXPECT_LE(maxAbs, kShiftMaxAbs[g]) << "taps max abs shift exceeds the stated bound";
        EXPECT_LE(rms, kShiftRms[g]) << "taps RMS shift exceeds the stated bound";
        EXPECT_EQ(preAt, liveAt);
        EXPECT_NEAR(livePeak, prePeak, prePeak * 1e-3);
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvPeer -- peer parity
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): peer parity, per cell: the 3 inputs (sine, noise, impulse) x 16 deterministic realizations go, widened exactly, to the live double unit AND to
//   scipy.signal.oaconvolve (float64, one `python -I` call per tier) on the SAME taps (graphic: the unit's own double taps; direct: the float32 IR widened), gain and 256-frame latency; each
//   realization's error power against the double-double reference is taken per channel, and every cell ASSERTS its POOLED figure (96 powers) and its CONTINUOUS figure (sine + noise, 64 powers)
//   at or below the peer's. Both figures must also read below -200 dB (a sanity clause: a float64 convolution that reads worse says the reference or the alignment is wrong). Per-input rows are
//   printed, not asserted. One test per tier (4,096 taps, 65,536 taps, and the 32,768-tap 352.8 kHz graphic cell) so each stays inside the 30 s limit. scipy is a black box.
// TA2 (user-observable): the new room correction and graphic EQ are at least as accurate as the standard open-source float64 FFT convolution a listener's other software would run.
// TA3 (semantics): peer parity is the floor (inferior anywhere fails); ensemble power-mean per cell, no band; scipy.signal.oaconvolve is the convolver's peer.
TEST(EqualDepthConvPeer, V2_DoubleUnitNoWorseThanScipyOaconvolve_Tier4096) { ConvV2AgainstPeer("oaconvolve", "", kTier4k, 30.0); }
TEST(EqualDepthConvPeer, V2_DoubleUnitNoWorseThanScipyOaconvolve_Tier65536) { ConvV2AgainstPeer("oaconvolve", "", kTier64k, 30.0); }
TEST(EqualDepthConvPeer, V2_DoubleUnitNoWorseThanScipyOaconvolve_Tier32768_352k8) { ConvV2AgainstPeer("oaconvolve", "", kTier32k, 30.0); }

// TA1 (what tested): the same peer-parity body against FFmpeg 9's `afir` (precision=double, irnorm=-1 and irgain=1 so the IR is applied RAW, unnormalised; stock partitioning) and CamillaDSP's `Conv`
//   (Raw IR in F64_LE, its 64-bit build). The driver refuses a peer that is not the double convolution of the raw taps (relative RMS against scipy above 1e-9: float precision, a normalised IR, a
//   misaligned output).
// TA2 (user-observable): the new convolver is at least as accurate as the float64 convolvers of the programs a listener is most likely to run beside it.
// TA3 (semantics): peer parity is the floor; named peers, opt-in by the executable's path: EQUAL_DEPTH_PEER_FFMPEG / EQUAL_DEPTH_PEER_CAMILLADSP, skipped by name when unset; the peers are black boxes.
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanFfmpegAfirDouble_Tier4096) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_FFMPEG");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg executable> (campaign 13.9)";
    ConvV2AgainstPeer("ffmpeg-afir", exe, kTier4k, 0.0);
}
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanFfmpegAfirDouble_Tier65536) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_FFMPEG");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg executable> (campaign 13.9)";
    ConvV2AgainstPeer("ffmpeg-afir", exe, kTier64k, 0.0);
}
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanFfmpegAfirDouble_Tier32768_352k8) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_FFMPEG");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_FFMPEG=<ffmpeg executable> (campaign 13.9)";
    ConvV2AgainstPeer("ffmpeg-afir", exe, kTier32k, 0.0);
}
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanCamillaDspConv64_Tier32768_352k8) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_CAMILLADSP");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp executable> (campaign 13.9)";
    ConvV2AgainstPeer("camilladsp-conv", exe, kTier32k, 0.0);
}
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanCamillaDspConv64_Tier4096) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_CAMILLADSP");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp executable> (campaign 13.9)";
    ConvV2AgainstPeer("camilladsp-conv", exe, kTier4k, 0.0);
}
TEST(EqualDepthConvNamedPeer, V2_DoubleUnitNoWorseThanCamillaDspConv64_Tier65536) {
    const std::string exe = EnvOrEmpty("EQUAL_DEPTH_PEER_CAMILLADSP");
    if (exe.empty()) GTEST_SKIP() << "bench peer: set EQUAL_DEPTH_PEER_CAMILLADSP=<camilladsp executable> (campaign 13.9)";
    ConvV2AgainstPeer("camilladsp-conv", exe, kTier64k, 0.0);
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthGoldens (convolver additions) (the scalar twin binary runs these too)
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): for each of the 6 cells x 3 inputs (base realization), FNV-1a 64 of the double-face output bytes (the whole 8,192 x 2 double buffer) and of the float-entry output bytes
//   equal the committed constants. The 4,096-tap cells (graphic and direct block 256: P = 6, S = 16, 32 input blocks; room block 1,024: P = 4, S = 4, 8 blocks) wrap the FDL; the test
//   asserts that (partition count from a live state against the block count) so the goldens include the wrap. The scalar twin runs the SAME test against the SAME constants, so vector == scalar
//   == golden, 0 ulp.
// TA2 (user-observable): the room correction and the graphic EQ sound the same on every phone and on the host: no device-dependent colouration from a libm difference, a fused-multiply-add
//   contraction or a SIMD-vs-scalar difference in the convolver's multiply-accumulate; a "harmless" refactor that moves one bit is caught here.
// TA3 (semantics): vector equals scalar 0 ulp, hashed on the double face, equal to the committed goldens, including an FDL-wrapping case.
TEST(EqualDepthGoldens, ConvolverAndGraphicEqDigestsIncludingTheFdlWrap) {
    ASSERT_TRUE(kConvGoldensEmitted) << "goldens not yet emitted: run EQUAL_DEPTH_EMIT_CONV_GOLDENS=<path> equal_depth_tests --gtest_filter=EqualDepthFreezer.EmitConvGoldens";
    for (int c = 0; c < kConvCellCount; ++c) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const std::vector<double> yd = RunConv<double>(c, x);
            const std::vector<float> yf = RunConv<float>(c, x);
            EXPECT_EQ(fnv1a64(yd.data(), yd.size() * sizeof(double)), kConvGoldenOut[c][i].doubleFace) << ConvTag(c, i) << ": double face";
            EXPECT_EQ(fnv1a64(yf.data(), yf.size() * sizeof(float)), kConvGoldenOut[c][i].floatExit) << ConvTag(c, i) << ": float entry";
        }
    }
    // The FDL-wrapping cells, (partitions of fft - block taps): the private convolver 4096 taps at block 256 (fft 1024, partition 768 taps: P = 6, hop 3, S = 16 spectra,
    // 32 input blocks, so the delay line wraps twice) and the room convolver 4096 taps at block 1024 (P = 4, S = 4, 8 blocks, wraps twice). The graphic 4096 cell is the same geometry as cell 4.
    for (const auto& w : {std::pair<int, int>{4, 6}, std::pair<int, int>{2, 4}}) {
        const ConvCell& wrap = convCells()[static_cast<size_t>(w.first)];
        ConvolverState* cs = convolver_create_double(wrap.sampleRate, kChannels, wrap.block, std::vector<double>(static_cast<size_t>(wrap.taps), 0.001).data(), wrap.taps, 1);
        ASSERT_NE(cs, nullptr);
        EXPECT_EQ(convolver_get_partition_count(cs), w.second) << wrap.name;
        const int hop = (std::max(2 * wrap.block, 1024) - wrap.block) / wrap.block;
        const int slots = (convolver_get_partition_count(cs) - 1) * hop + 1;
        EXPECT_GT(kFrames / wrap.block, slots) << wrap.name << ": the FDL-wrapping case must wrap (slots " << slots << ")";
        convolver_destroy(cs);
    }
}

// TA1 (what tested): (a) GRAPHIC eq_process_double and eq_process (cell 0 at 441-frame natural calls, cell 1) are driven with the same 8,192 noise frames in calls of 256 (block-aligned) and in
//   irregular calls (1, 7, 255, 256, 257, 441, 1023, 1024, 1025, 3000, 903 / 1, 7, 255, 256, 257, 4000, 3416 frames); the outputs are bit-identical on both faces, and a canary after the buffer
//   is intact; the first BLOCK output frames of a non-silent input are exactly zero and the output at frame BLOCK of an impulse at frame 0 is non-zero (latency exactly one block: 256 at 44.1 kHz, 1,024 at 768 kHz); (b)
//   convolver_process / convolver_process_double with frames != block (block - 1, block + 1, 0) leave the buffer untouched and log an error; the impulse at frame 0 shows at output frame 0
//   (no latency beyond the block), and the right-sized calls return exactly their block (the impulse test above).
// TA2 (user-observable): the sound does not depend on how the player happens to chunk its audio (USB packet sizes of 441 / 480 / 1764 frames, a seek, a short last buffer), and engaging the EQ
//   delays the sound by one block (5.3 ms at 48 kHz, 1.3 ms at 768 kHz), no more.
// TA3 (semantics): frame counts and latency unchanged (arch.DSP.4), and the convolver's documented contract (exactly block_size frames per call, no latency beyond it).
TEST(EqualDepthGoldens, ConvFrameCountsAndLatencyUnchangedAcrossCallSizes) {
    const std::vector<int> sizes0 = {1, 7, 255, 256, 257, 441, 1023, 1024, 1025, 3000, 903};
    const std::vector<int> sizes1 = {1, 7, 255, 256, 257, 4000, 3416};
    ASSERT_EQ(std::accumulate(sizes0.begin(), sizes0.end(), 0), kFrames);
    ASSERT_EQ(std::accumulate(sizes1.begin(), sizes1.end(), 0), kFrames);
    for (int g = 0; g < 2; ++g) {
        const int blk = convCells()[static_cast<size_t>(g)].block;  // 256 at 44.1 kHz, 1,024 at 768 kHz
        const std::vector<int> aligned(kFrames / blk, blk);
        const std::vector<int>& irr = g == 0 ? sizes0 : sizes1;
        SCOPED_TRACE(convCells()[static_cast<size_t>(g)].name);
        const std::vector<float> x = makeInput(1, convCells()[static_cast<size_t>(g)].sampleRate);
        const std::vector<double> base = RunConv<double>(g, x, &aligned), other = RunConv<double>(g, x, &irr);
        EXPECT_EQ(0, std::memcmp(base.data(), other.data(), base.size() * sizeof(double))) << "double face differs between block-aligned and irregular calls";
        const std::vector<float> baseF = RunConv<float>(g, x, &aligned), otherF = RunConv<float>(g, x, &irr);
        EXPECT_EQ(0, std::memcmp(baseF.data(), otherF.data(), baseF.size() * sizeof(float))) << "float entry differs between block-aligned and irregular calls";
        for (int n = 0; n < blk * kChannels; ++n) EXPECT_EQ(base[static_cast<size_t>(n)], 0.0) << "output before the one-block latency at sample " << n;
        EXPECT_NE(base[static_cast<size_t>(blk) * kChannels + 4], 0.0);
        // the impulse (L at frame 0): first non-zero output at frame 256, nothing before
        const std::vector<float> imp = makeInput(2, convCells()[static_cast<size_t>(g)].sampleRate);
        const std::vector<double> yi = RunConv<double>(g, imp, &irr);
        for (int n = 0; n < blk; ++n) ASSERT_EQ(yi[static_cast<size_t>(2 * n)], 0.0) << "L output before the latency, frame " << n;
        EXPECT_NE(yi[static_cast<size_t>(2 * blk)], 0.0) << "the impulse must appear at frame " << blk;
        // the canary: a unit must write exactly the frames it was handed
        NativeEqState* st = MakeGraphicUnit(g);
        std::vector<double> buf = Widen(x);
        buf.resize(buf.size() + 64, 7.0e300);
        int at = 0;
        for (int f : irr) { eq_process_double(st, buf.data() + static_cast<size_t>(at) * kChannels, f * kChannels); at += f; }
        eq_destroy(st);
        for (size_t k = x.size(); k < buf.size(); ++k) ASSERT_EQ(buf[k], 7.0e300) << "the graphic path wrote past its frames";
    }
    for (int c : {2, 4}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        const std::vector<float>& ir = RoomIr(c);
        const std::vector<double> ird(ir.begin(), ir.end());
        ConvolverState* cd = convolver_create_double(cell.sampleRate, kChannels, cell.block, ird.data(), cell.taps, cell.irChannels);
        ConvolverState* cf = convolver_create(cell.sampleRate, kChannels, cell.block, ir.data(), cell.taps, cell.irChannels);
        ASSERT_NE(cd, nullptr);
        ASSERT_NE(cf, nullptr);
        for (const int wrong : {cell.block - 1, cell.block + 1, 0}) {
            const int before = g_logErrors;
            std::vector<double> d(static_cast<size_t>(cell.block + 2) * kChannels, 0.25);
            std::vector<float> f(d.begin(), d.end());
            convolver_process_double(cd, d.data(), wrong);
            convolver_process(cf, f.data(), wrong);
            for (double v : d) ASSERT_EQ(v, 0.25) << "a wrong frame count touched the double buffer (frames " << wrong << ")";
            for (float v : f) ASSERT_EQ(v, 0.25f) << "a wrong frame count touched the float buffer (frames " << wrong << ")";
            EXPECT_EQ(g_logErrors, before + 2) << "a wrong frame count must log an error on each face (frames " << wrong << ")";
        }
        std::vector<double> d(static_cast<size_t>(cell.block) * kChannels, 0.0);
        d[0] = 0.5;
        convolver_process_double(cd, d.data(), cell.block);
        const std::vector<double> h0 = irChannelOf(ir, cell.irChannels, 0);
        EXPECT_NEAR(d[0], 0.5 * h0[0], 1e-15) << "no latency beyond the block: the impulse at frame 0 must show at output frame 0";
        convolver_destroy(cd);
        convolver_destroy(cf);
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvAlloc -- no allocation on the process path
// ----------------------------------------------------------------------------------------------------------------------------

// TA1 (what tested): with the global operator new / new[] replaced by counting ones (this binary), builds and configures the graphic EQ (cell 0 and 1), the parametric EQ, and the room / private
//   convolvers (double and float entries), runs one warm-up call, then opens the counting window and processes the whole 8,192-frame input through each (graphic in sr/100-frame calls, convolvers in
//   blocks, plus a reset), asserting zero allocations. Positive control: a std::vector built inside the window is counted (count > 0), so the counter can fail.
// TA2 (user-observable): the audio thread never waits on the allocator, so a heavy convolver or a long graphic FIR never drops a buffer at the moment memory is scarce.
// TA3 (semantics): no allocation on the audio thread (arch.DSP.2/.3). C-allocator calls (malloc / calloc) are not seen by this counter; the source-scan test below covers them.
TEST(EqualDepthConvAlloc, ProcessPathsAllocateNothing) {
    {
        g_allocCount = 0;
        g_countAllocs = true;
        std::vector<int> control(100, 3);
        g_countAllocs = false;
        EXPECT_GT(g_allocCount.load(), 0) << "the counter cannot fail";
        EXPECT_EQ(control[7], 3);
    }
    struct Case { const char* what; long long allocs; };
    std::vector<Case> cases;
    auto window = [&](const char* what, auto&& body) {
        g_allocCount = 0;
        g_countAllocs = true;
        body();
        g_countAllocs = false;
        cases.push_back({what, g_allocCount.load()});
    };
    for (int g = 0; g < 2; ++g) {
        const ConvCell& cell = convCells()[static_cast<size_t>(g)];
        const std::vector<float> x = makeInput(1, cell.sampleRate);
        NativeEqState* st = MakeGraphicUnit(g);
        std::vector<double> yd = Widen(x);
        std::vector<float> yf = x;
        eq_process_double(st, yd.data(), cell.block * kChannels);
        eq_process(st, yf.data(), cell.block * kChannels);
        window(g == 0 ? "graphic 4096 double+float" : "graphic 65536 double+float", [&] {
            for (int at = 0; at < kFrames; at += cell.callFrames) {
                const int n = std::min(cell.callFrames, kFrames - at);
                eq_process_double(st, yd.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
                eq_process(st, yf.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
            }
            eq_reset(st);
        });
        eq_destroy(st);
    }
    {
        const Cell& cell = cells()[6];
        NativeEqState* st = MakeUnit(cell);
        std::vector<double> yd = Widen(makeInput(1, cell.sampleRate));
        std::vector<float> yf = makeInput(1, cell.sampleRate);
        window("parametric double+float", [&] {
            eq_process_double(st, yd.data(), kFrames * kChannels);
            eq_process(st, yf.data(), kFrames * kChannels);
        });
        eq_destroy(st);
    }
    for (int c : {2, 3, 4, 5}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        const std::vector<float>& ir = RoomIr(c);
        const std::vector<double> ird(ir.begin(), ir.end());
        ConvolverState* cd = convolver_create_double(cell.sampleRate, kChannels, cell.block, ird.data(), cell.taps, cell.irChannels);
        ConvolverState* cf = convolver_create(cell.sampleRate, kChannels, cell.block, ir.data(), cell.taps, cell.irChannels);
        ASSERT_NE(cd, nullptr);
        ASSERT_NE(cf, nullptr);
        std::vector<double> yd = Widen(makeInput(1, cell.sampleRate));
        std::vector<float> yf = makeInput(1, cell.sampleRate);
        window(cell.name, [&] {
            for (int at = 0; at < kFrames; at += cell.block) {
                convolver_process_double(cd, yd.data() + static_cast<size_t>(at) * kChannels, cell.block);
                convolver_process(cf, yf.data() + static_cast<size_t>(at) * kChannels, cell.block);
            }
            convolver_reset(cd);
            convolver_reset(cf);
        });
        convolver_destroy(cd);
        convolver_destroy(cf);
    }
    for (const Case& k : cases) EXPECT_EQ(k.allocs, 0) << k.what << " allocated " << k.allocs << " times on its process path";
}

// TA1 (what tested): reads eq_processor.cpp, convolver.cpp, convolver_cfft.h (the compensated inverse the convolver calls) and resampler_fft.cpp, blanks comments and literals, extracts every function body, and takes the closure of the process roots
//   (eq_process, eq_process_double, eq_process_impl, convolver_process, convolver_process_double, convolver_reset, eq_reset) through every function they (transitively) name; asserts no body of the closure
//   contains malloc / calloc / realloc / free / new / delete / make_unique / push_back / resize / reserve / std::vector / std::string / std::map. Asserts the closure reaches RealFft's forward and
//   inverseRange (so the scan really follows the call into the FFT) and the graphic ring routine. Positive control: a root body with a planted `calloc(` is flagged.
// TA2 (user-observable): as the runtime test above, including the C allocator that its counter cannot see.
// TA3 (semantics): no allocation on the audio thread.
TEST(EqualDepthConvAlloc, ProcessClosureNamesNoAllocatorInSource) {
    std::map<std::string, std::string> bodies;
    for (const char* f : {"eq_processor.cpp", "convolver.cpp", "convolver_cfft.h", "resampler_fft.cpp"}) {
        const std::string text = ReadAll(CppFile(f));
        ASSERT_FALSE(text.empty()) << f;
        for (const auto& kv : FunctionBodies(StripCommentsAndLiterals(text))) bodies[kv.first] += kv.second;
    }
    const std::set<std::string> closure = ProcessClosure(bodies, {"eq_process", "eq_process_double", "eq_process_impl", "convolver_process", "convolver_process_double", "convolver_reset", "eq_reset"});
    for (const char* must : {"eq_process_impl", "process_impl", "process_channel", "forward", "inverseRange", "complexFft", "eq_process_graphic_fir"})
        EXPECT_TRUE(closure.count(must)) << "the closure does not reach " << must << ": the scan is not following the process path";
    std::string report;
    for (const std::string& n : closure) {
        const std::vector<std::string> hits = AllocationTokens(bodies[n]);
        for (const std::string& h : hits) report += "\n  " + n + ": " + h;
    }
    EXPECT_TRUE(report.empty()) << "allocation spellings on the process path:" << report;
    EXPECT_FALSE(AllocationTokens("{ double* p = (double*)calloc(4, 8); }").empty());
    EXPECT_FALSE(AllocationTokens("{ std::vector<double> v; v.push_back(1.0); }").empty());
    EXPECT_TRUE(AllocationTokens("{ double a = std::fma(1.0, 2.0, 3.0); memcpy(b, c, 8); }").empty());
}

// TA1 (what tested): the graphic block is keyed to the TAP TIER, not to a second rate threshold: eq_fir_block_for_rate(sr) == 1024 exactly when compute_fir_tap_count(sr) == kMaxFirTapCount (65,536 taps), else 256,
//   asserted over a sweep of every rate from 8,000 to 1,600,000 Hz in 1,000 Hz steps and at the boundaries; named rates: 48,000 / 192,000 / 352,800 / 384,000 / 480,000 -> 256; 480,001 / 500,000 / 600,000 / 705,599 /
//   705,600 / 768,000 -> 1024 (500,000 and 600,000 are NON-STANDARD rates between 480 and 705.6 kHz that a 705.6 kHz threshold would put at 256); EQ_FIR_BLOCK_STANDARD / _TOP / _MAX are 256 / 1024 / 1024; the test
//   mirror (eqFirBlockForRate) equals production over the same sweep; a live eq_create at 480000 / 480001 / 500000 / 705600 records fir_block 256 / 1024 / 1024 / 1024.
// TA2 (user-observable): the large block, and its extra 1 ms of latency, is paid only where the 65,536-tap FIR needs it to keep real time: a rate that gets the top tap tier gets the top block, whatever the rate, and
//   no other rate pays it; no rate can have the top FIR with the small block (the cost the block was introduced to avoid) or the small FIR with the large block.
// TA3 (semantics): the block tier is keyed to compute_fir_tap_count == kMaxFirTapCount, not to a separate rate threshold; the test mirror cannot drift from production.
TEST(EqualDepthGoldens, EqFirBlockIsKeyedToTheTapTier) {
    EXPECT_EQ(EQ_FIR_BLOCK_STANDARD, 256);
    EXPECT_EQ(EQ_FIR_BLOCK_TOP, 1024);
    EXPECT_EQ(EQ_FIR_BLOCK_MAX, 1024);
    for (const int sr : {44100, 48000, 96000, 192000, 352800, 384000, 480000}) EXPECT_EQ(eq_fir_block_for_rate(sr), 256) << sr;
    for (const int sr : {480001, 500000, 600000, 705599, 705600, 768000, 1536000}) EXPECT_EQ(eq_fir_block_for_rate(sr), 1024) << sr;
    int checked = 0, top = 0;
    auto check = [&](int sr) {
        const bool topTier = compute_fir_tap_count(sr) == static_cast<size_t>(kMaxFirTapCount);
        EXPECT_EQ(eq_fir_block_for_rate(sr), topTier ? 1024 : 256) << "not keyed to the tap tier at " << sr;
        EXPECT_EQ(eqFirBlockForRate(sr), eq_fir_block_for_rate(sr)) << "test mirror differs from production at " << sr;
        ++checked;
        top += topTier;
    };
    for (int sr = 8000; sr <= 1600000; sr += 1000) check(sr);
    for (const int sr : {479999, 480000, 480001, 705599, 705600}) check(sr);
    EXPECT_GT(top, 100) << "the sweep must reach the top tier";
    EXPECT_GT(checked - top, 100) << "the sweep must reach the lower tiers";
    for (const int sr : {480000, 480001, 500000, 705600}) {
        NativeEqState* st = eq_create(kMaxBands, kChannels, sr);
        EXPECT_EQ(st->fir_block, sr > 480000 ? 1024 : 256) << sr;
        eq_destroy(st);
    }
}

// TA1 (what tested): the GRAPHIC path (10-band table) at 192,000 Hz (block 256, the control), 352,800 Hz (32,768 taps, block 256), 500,000 Hz (a non-standard rate above 480 kHz: 65,536 taps, so block 1,024 since the tier is keyed to the taps), 705,600 Hz and 768,000 Hz (block 1,024) is driven
//   with the same 8,192 noise frames in block-aligned calls and in irregular calls (1, 7, 255, 256, 257, 1023, 1024, 1025, 3000, 1344 frames); the outputs are bit-identical on the double face and the
//   float entry; a canary after the buffer is intact; fir_block equals eq_fir_block_for_rate; the first BLOCK output frames are exactly zero and an impulse at frame 0 first appears at frame BLOCK.
// TA2 (user-observable): at the top sample rates the sound does not depend on how the player chunks its audio, and the EQ delays the sound by exactly its one block (0.73 ms at 352.8 kHz on the 256-frame block, 1.45 ms at 705.6 kHz on the 1,024-frame block).
// TA3 (semantics): frame counts and latency per tier (arch.DSP.4).
TEST(EqualDepthGoldens, GraphicTopTierAnyCallSizeAndTierLatency) {
    const std::vector<int> irr = {1, 7, 255, 256, 257, 1023, 1024, 1025, 3000, 1344};
    ASSERT_EQ(std::accumulate(irr.begin(), irr.end(), 0), kFrames);
    for (const int sr : {192000, 352800, 500000, 705600, 768000}) {
        SCOPED_TRACE(sr);
        const int blk = eq_fir_block_for_rate(sr);
        auto runD = [&](const std::vector<float>& x, const std::vector<int>& sizes) {
            NativeEqState* st = MakeGraphicUnitAt(0, sr);
            EXPECT_EQ(st->fir_block, blk);
            std::vector<double> y = Widen(x);
            y.resize(y.size() + 64, 7.0e300);  // canary
            int at = 0;
            for (int f : sizes) { eq_process_double(st, y.data() + static_cast<size_t>(at) * kChannels, f * kChannels); at += f; }
            eq_destroy(st);
            bool canary = true;
            for (size_t k = x.size(); k < y.size(); ++k) canary = canary && y[k] == 7.0e300;
            EXPECT_TRUE(canary) << "wrote past its frames";
            y.resize(x.size());
            return y;
        };
        auto runF = [&](const std::vector<float>& x, const std::vector<int>& sizes) {
            NativeEqState* st = MakeGraphicUnitAt(0, sr);
            std::vector<float> y = x;
            int at = 0;
            for (int f : sizes) { eq_process(st, y.data() + static_cast<size_t>(at) * kChannels, f * kChannels); at += f; }
            eq_destroy(st);
            return y;
        };
        const std::vector<int> aligned(kFrames / blk, blk);
        const std::vector<float> x = makeInput(1, sr);
        const std::vector<double> bd = runD(x, aligned), od = runD(x, irr);
        const std::vector<float> bf = runF(x, aligned), of = runF(x, irr);
        EXPECT_EQ(0, std::memcmp(bd.data(), od.data(), bd.size() * sizeof(double))) << "double face differs between block-aligned and irregular calls";
        EXPECT_EQ(0, std::memcmp(bf.data(), of.data(), bf.size() * sizeof(float))) << "float entry differs between block-aligned and irregular calls";
        for (int n = 0; n < blk * kChannels; ++n) ASSERT_EQ(od[static_cast<size_t>(n)], 0.0) << "output before the one-block latency at sample " << n;
        EXPECT_NE(od[static_cast<size_t>(blk) * kChannels + 4], 0.0);
        const std::vector<double> yi = runD(makeInput(2, sr), irr);
        for (int n = 0; n < blk; ++n) ASSERT_EQ(yi[static_cast<size_t>(2 * n)], 0.0) << "L output before the latency, frame " << n;
        EXPECT_NE(yi[static_cast<size_t>(2 * blk)], 0.0) << "the impulse must appear at frame " << blk;
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthConvTransform -- the convolver-private compensated inverse real FFT
// ----------------------------------------------------------------------------------------------------------------------------
namespace {

/** The exact inverse real FFT of a Hermitian half spectrum, by the DIRECT sum in double-double (no FFT, so independent of every transform under test and of the octant twiddle scheme):
 *  x[n] = (1/N) (X0 + (-1)^n X_{N/2} + 2 sum_{k=1}^{N/2-1} (Re X_k cos(2 pi k n / N) - Im X_k sin(2 pi k n / N))). The angle table is evaluated point by point with ddSinVers. */
std::vector<DD> ExactInverseReal(int N, const std::vector<double>& re, const std::vector<double>& im) {
    std::vector<DD> cs(static_cast<size_t>(N)), sn(static_cast<size_t>(N));
    for (int j = 0; j < N; ++j) {
        DD s, v;
        ddSinVers(ddDiv(ddMulD(ddMulD(kPi, 2.0), static_cast<double>(j)), ddOf(static_cast<double>(N))), &s, &v);
        sn[static_cast<size_t>(j)] = s;
        cs[static_cast<size_t>(j)] = ddSub(ddOf(1.0), v);
    }
    std::vector<DD> out(static_cast<size_t>(N));
    parallelFor(N, 16, [&](int n) {
        DD acc = ddAdd(ddOf(re[0]), ddOf((n & 1) ? -re[static_cast<size_t>(N / 2)] : re[static_cast<size_t>(N / 2)]));
        for (int k = 1; k < N / 2; ++k) {
            const size_t j = static_cast<size_t>((static_cast<long long>(k) * n) % N);
            const DD t = ddSub(ddMulD(cs[j], re[static_cast<size_t>(k)]), ddMulD(sn[j], im[static_cast<size_t>(k)]));
            acc = ddAdd(acc, ddScale(t, 2.0));
        }
        out[static_cast<size_t>(n)] = ddScale(acc, 1.0 / N);
    });
    return out;
}

struct InverseUlps {
    double compensated = 0.0, realFft = 0.0;  // mean over trials of rms error / rms signal, in units of u = 2^-53
};

/** Mean relative-rms error (in u) of CompensatedInverse<double> and of RealFft::inverse against the exact inverse, over `trials` random Hermitian half spectra of size N. */
InverseUlps MeasureInverseUlps(int N) {
    const double u = std::ldexp(1.0, -53);
    const int H = N / 2 + 1, trials = 6;
    voxmachina::resampler_fft::RealFft rf(N);
    voxmachina::convolver_cfft::CompensatedInverse<double> cf(N);
    XorShift rng{0xABCDEFULL + static_cast<uint64_t>(N)};
    InverseUlps r;
    for (int t = 0; t < trials; ++t) {
        std::vector<double> re(static_cast<size_t>(H)), im(static_cast<size_t>(H));
        for (int k = 0; k < H; ++k) {
            re[static_cast<size_t>(k)] = rng.uniform();
            im[static_cast<size_t>(k)] = (k == 0 || k == N / 2) ? 0.0 : rng.uniform();
        }
        const std::vector<DD> exact = ExactInverseReal(N, re, im);
        std::vector<double> y0(static_cast<size_t>(N)), y1(static_cast<size_t>(N));
        rf.inverse(re.data(), im.data(), y0.data());
        cf.inverseRange(re.data(), im.data(), y1.data(), 0, N);
        double e0 = 0.0, e1 = 0.0, sr = 0.0;
        for (int i = 0; i < N; ++i) {
            const DD& x = exact[static_cast<size_t>(i)];
            const double d0 = (y0[static_cast<size_t>(i)] - x.hi) - x.lo, d1 = (y1[static_cast<size_t>(i)] - x.hi) - x.lo;
            e0 += d0 * d0;
            e1 += d1 * d1;
            sr += x.hi * x.hi;
        }
        r.realFft += std::sqrt(e0 / sr) / trials / u;
        r.compensated += std::sqrt(e1 / sr) / trials / u;
    }
    return r;
}

}  // namespace

// TA1 (what tested): at N = 1024 and 2048 (the convolver's two FFT sizes), over 6 seeded random Hermitian half spectra each, the relative RMS error of convolver_cfft::CompensatedInverse<double>::inverseRange
//   and, as POSITIVE CONTROL, of resampler_fft::RealFft::inverse against the exact inverse (a direct double-double sum with its own point-by-point angle table, no FFT), in units of u = 2^-53. Asserts the
//   compensated transform reads <= 0.6 u and RealFft reads > 1.5 u (the meter can see the error it is meant to bound); prints both and their ratio.
// TA2 (user-observable): the inverse transform is the last arithmetic step of every convolved sample; a transform at 0.4 u instead of 1.9 u is what puts the room correction and the graphic EQ ahead of the standard
//   open-source float64 convolvers instead of behind them.
// TA3 (semantics): the compensated inverse reaches 0.43 u rms at N = 1024 / 2048 against RealFft's 1.81 to 1.95 u; peer parity is the floor, and the margin it rests on is pinned at its own level.
TEST(EqualDepthConvTransform, CompensatedInverseReadsUnderPoint6UlpWhereRealFftReadsOver1Point5) {
    for (const int N : {1024, 2048}) {
        const InverseUlps r = MeasureInverseUlps(N);
        std::printf("[ ULP      ] inverse real FFT N=%d: CompensatedInverse %.3f u rms, RealFft %.3f u rms (ratio %.1fx)\n", N, r.compensated, r.realFft, r.realFft / r.compensated);
        EXPECT_LE(r.compensated, 0.6) << "N " << N;
        EXPECT_GT(r.realFft, 1.5) << "positive control: RealFft must read over 1.5 u at N " << N << " or the meter cannot see the error";
    }
}

// TA1 (what tested): the two-lane vector face CompensatedInverse<v2d> and the scalar twin CompensatedInverse<double> are run on the same 8 seeded Hermitian half spectra at N = 1024 and 2048, over the full range
//   (first 0, count N) and a partial range (first 512 / 1000, count N/2 / 24, the convolver's valid-output window shape); outputs are bit-identical (memcmp).
// TA2 (user-observable): the convolver sounds the same bit for bit whether the phone runs the vector or the scalar path of the transform.
// TA3 (semantics): vector equals scalar, 0 ulp, applied to the transform alone: a v2d face and a bit-identical scalar twin.
TEST(EqualDepthConvTransform, VectorFaceEqualsScalarTwinOnTheTransformAlone) {
    for (const int N : {1024, 2048}) {
        const int H = N / 2 + 1;
        voxmachina::convolver_cfft::CompensatedInverse<double> sc(N);
        voxmachina::convolver_cfft::CompensatedInverse<voxmachina::deep_simd::v2d> ve(N);
        XorShift rng{0x1234567ULL + static_cast<uint64_t>(N)};
        for (int t = 0; t < 8; ++t) {
            std::vector<double> re(static_cast<size_t>(H)), im(static_cast<size_t>(H));
            for (int k = 0; k < H; ++k) {
                re[static_cast<size_t>(k)] = rng.uniform();
                im[static_cast<size_t>(k)] = (k == 0 || k == N / 2) ? 0.0 : rng.uniform();
            }
            for (const std::pair<int, int> range : {std::pair<int, int>{0, N}, std::pair<int, int>{N / 2, N / 2}, std::pair<int, int>{1000, 24}}) {
                std::vector<double> a(static_cast<size_t>(range.second)), b(static_cast<size_t>(range.second));
                sc.inverseRange(re.data(), im.data(), a.data(), range.first, range.second);
                ve.inverseRange(re.data(), im.data(), b.data(), range.first, range.second);
                EXPECT_EQ(0, std::memcmp(a.data(), b.data(), a.size() * sizeof(double))) << "N " << N << " trial " << t << " range first " << range.first;
            }
        }
    }
}

// TA1 (what tested): eq_get_tail_frames (the frames the EQ still holds back at end of stream): a null state reports 0; a freshly created state (no band yet) 0; at 44,100 / 192,000 / 352,800 / 500,000 / 768,000 Hz a
//   non-flat GRAPHIC configuration reports exactly the state's FIR block (256, 256, 256, 1024, 1024) and equals eq_fir_block_for_rate; the same unit reconfigured PARAMETRIC reports 0; reconfigured GRAPHIC non-flat again
//   reports the block; reconfigured GRAPHIC with every gain 0 (flat: no FIR in the chain) reports 0; non-flat again reports the block, and survives eq_reset (a reset keeps the live configuration, so the tail is still owed).
// TA2 (user-observable): the end-of-stream drain feeds exactly as many zeros as the EQ really holds: nothing is cut off the last block of a track when the graphic EQ is on, and no silence is appended when the EQ is
//   off, flat or parametric.
// TA3 (semantics): the tail contract: eq_get_tail_frames returns fir_block when GRAPHIC, non-flat and a convolver is present, else 0; null state -> 0; arch.DSP.4 (frame accounting).
TEST(EqualDepthGoldens, EqGetTailFramesReportsTheLiveBlock) {
    EXPECT_EQ(eq_get_tail_frames(nullptr), 0);
    const std::vector<GraphicBandSpec>& tab = graphicTable(0);
    auto configure = [&](NativeEqState* st, int mode, float gainScale) {
        float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
        int type[kMaxBands];
        bool en[kMaxBands];
        for (size_t i = 0; i < tab.size(); ++i) {
            freq[i] = tab[i].freq;
            gain[i] = tab[i].gainDb * gainScale;
            q[i] = 1.0f;
            type[i] = kPeak;
            en[i] = true;
        }
        eq_configure(st, freq, gain, q, type, en, static_cast<int>(tab.size()), 0.0f, 0.0f, mode);
    };
    for (const int sr : {44100, 192000, 352800, 500000, 768000}) {
        SCOPED_TRACE(sr);
        const int block = sr > 480000 ? 1024 : 256;
        NativeEqState* st = eq_create(kMaxBands, kChannels, sr);
        EXPECT_EQ(eq_get_tail_frames(st), 0) << "no band configured yet";
        configure(st, EQ_MODE_GRAPHIC, 1.0f);
        EXPECT_EQ(eq_get_tail_frames(st), block);
        EXPECT_EQ(eq_get_tail_frames(st), eq_fir_block_for_rate(sr));
        EXPECT_EQ(eq_get_tail_frames(st), st->fir_block);
        configure(st, EQ_MODE_PARAMETRIC, 1.0f);
        EXPECT_EQ(eq_get_tail_frames(st), 0) << "parametric holds no tail";
        configure(st, EQ_MODE_GRAPHIC, 1.0f);
        EXPECT_EQ(eq_get_tail_frames(st), block);
        configure(st, EQ_MODE_GRAPHIC, 0.0f);
        EXPECT_EQ(eq_get_tail_frames(st), 0) << "a flat graphic table puts no FIR in the chain";
        configure(st, EQ_MODE_GRAPHIC, 1.0f);
        eq_reset(st);
        EXPECT_EQ(eq_get_tail_frames(st), block) << "a reset keeps the live configuration";
        eq_destroy(st);
    }
}

// TA1 (what tested): for graphic cells 0 (44.1 kHz, block 256), 6 (352.8 kHz, 32,768 taps, block 256) and 1 (768 kHz, block 1,024): the unit is fed the 8,192-frame noise input FOLLOWED BY eq_get_tail_frames zero frames
//   (in the sr/100-frame calls the session uses); the whole output (8,192 + tail frames) is compared with the exact double-double convolution of the padded input at the unit's one-block latency: its error stays below -250 dB
//   (so every program frame, the last block included, emerges), the LAST tail frames of the output (where the final program block lives) carry energy and match the reference to the same bound, and, as the negative control, the
//   frames a drain-less end of stream would have cut (the reference over the last `tail` frames) hold real signal energy (more than 1e-3 of the whole), so truncating them is a measurable loss.
// TA2 (user-observable): when a track ends with the graphic EQ on, the last block of the music (up to 1,024 frames, 1.3 ms at 768 kHz and 5.3 ms at 48 kHz) is heard, not cut off.
//   SCOPE: this test feeds the LATENCY BLOCK only (eq_get_tail_frames, the block); it proves the last program block emerges, not the FIR's ring-out after it. The whole end-of-stream tail is
//   block + taps - 1 (the processor adds the FIR's taps - 1), measured by AnchoredCeiling.TheGraphicEqsLastNonzeroOutputLandsBlockPlusTapsMinusOneAfterTheLastInput.
// TA3 (semantics): the end-of-stream tail drain: zero-feed for eq_get_tail_frames so the flushed block reaches the output (the whole tail being block + taps - 1),
//   and arch.DSP.4 (frame accounting: frames out = frames in + the frames fed).
TEST(EqualDepthGoldens, GraphicTailFlushEmitsTheLastProgramFrames) {
    for (const int c : {0, 6, 1}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        NativeEqState* st = MakeGraphicUnit(c);
        const int tail = eq_get_tail_frames(st);
        ASSERT_EQ(tail, cell.block);
        std::vector<float> padded = makeInput(1, cell.sampleRate);
        padded.resize(padded.size() + static_cast<size_t>(tail) * kChannels, 0.0f);
        const int total = kFrames + tail;
        std::vector<double> out = Widen(padded);
        for (int at = 0; at < total; at += cell.callFrames) {
            const int n = std::min(cell.callFrames, total - at);
            eq_process_double(st, out.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
        }
        eq_destroy(st);
        const std::vector<double>& taps = GraphicTapsLive(c);
        const Reference ref = convolveReferenceDD({taps, taps}, cell.taps, padded, tail, GraphicPreGain(c));
        const Err all = measure(out.data(), ref);
        for (int ch = 0; ch < 2; ++ch) EXPECT_LT(all.rmsDb[ch], -250.0) << "ch " << ch << ": the flushed output differs from the exact convolution";
        double lastEnergy = 0.0, totalEnergy = 0.0, lastErr = 0.0, outLast = 0.0;
        for (size_t i = 0; i < ref.hi.size(); ++i) {
            totalEnergy += ref.hi[i] * ref.hi[i];
            if (i >= static_cast<size_t>(kFrames) * kChannels) {
                lastEnergy += ref.hi[i] * ref.hi[i];
                const double d = (out[i] - ref.hi[i]) - ref.lo[i];
                lastErr += d * d;
                outLast += out[i] * out[i];
            }
        }
        EXPECT_GT(lastEnergy / totalEnergy, 1e-3) << "the cut-off region must hold real signal or the control is void";
        EXPECT_GT(outLast, 0.0) << "the flushed frames must reach the output";
        EXPECT_LT(std::sqrt(lastErr / lastEnergy), 1e-12) << "the last program block is not the exact convolution";
    }
}

// TA1 (what tested): convolver_create_double returns nullptr for a 64-tap IR holding one NaN, +infinity or -infinity tap at the first, an interior and the last position (mono), and for a stereo IR whose RIGHT channel holds one
//   (ir_channels 2); the float entry convolver_create returns nullptr for a NaN or infinite float tap; controls: the same IR with all-finite taps creates (not null), an all-zero IR creates and reports peak -infinity, and a
//   huge but finite tap (1e30) creates.
// TA2 (user-observable): a corrupt impulse-response file (a NaN or infinity in it) can never reach the audio path: the loader's refusal leaves the music dry and finite, instead of a convolver that would put NaN into every
//   sample for the rest of the session.
// TA3 (semantics): convolver_create_double returns nullptr on any non-finite tap (there is no infinite-peak branch); the NaN rule (a NaN in a recursive or accumulated state never clears).
TEST(EqualDepthGoldens, ConvolverRefusesNonFiniteImpulseResponse) {
    const double inf = std::numeric_limits<double>::infinity(), nan = std::numeric_limits<double>::quiet_NaN();
    for (const double bad : {nan, inf, -inf}) {
        for (const int at : {0, 17, 63}) {
            std::vector<double> ir(64, 0.01);
            ir[static_cast<size_t>(at)] = bad;
            EXPECT_EQ(convolver_create_double(48000, 2, 256, ir.data(), 64, 1), nullptr) << "mono, tap " << at << " = " << bad;
            std::vector<float> irf(ir.begin(), ir.end());
            EXPECT_EQ(convolver_create(48000, 2, 256, irf.data(), 64, 1), nullptr) << "float entry, tap " << at << " = " << bad;
        }
        std::vector<double> st(128, 0.01);  // stereo interleaved: the right channel's last tap
        st[127] = bad;
        EXPECT_EQ(convolver_create_double(48000, 2, 256, st.data(), 64, 2), nullptr) << "stereo right channel = " << bad;
    }
    const std::vector<double> good(64, 0.01), zero(64, 0.0), huge(64, 1.0e30);
    for (const std::vector<double>* ir : {&good, &zero, &huge}) {
        ConvolverState* cs = convolver_create_double(48000, 2, 256, ir->data(), 64, 1);
        ASSERT_NE(cs, nullptr) << "a finite IR must create";
        if (ir == &zero) EXPECT_TRUE(std::isinf(convolver_get_peak_ir_gain_db(cs)) && convolver_get_peak_ir_gain_db(cs) < 0.0f);
        convolver_destroy(cs);
    }
}

// TA1 (what tested): CompensatedInverse<double>(N, ddTwiddles(N)) (the shared-table constructor the convolver uses, so the twiddles are built once per create) and CompensatedInverse<double>(N) (the table-owning one) are run on
//   the same 4 seeded Hermitian half spectra at N = 1024 and 2048; their outputs are bit-identical; and two instances sharing ONE DdTwiddles object give bit-identical outputs to each other.
// TA2 (user-observable): sharing the twiddle table saves the work of building it twice at every IR load and changes no sample of the sound.
// TA3 (semantics): the twiddle table is built once (CompensatedInverse(N, const DdTwiddles&) shares the table with DdFft; CompensatedInverse(N) is kept); 0 ulp.
TEST(EqualDepthConvTransform, SharedTwiddleTableChangesNoBit) {
    for (const int N : {1024, 2048}) {
        const int H = N / 2 + 1;
        const voxmachina::convolver_cfft::DdTwiddles tw = voxmachina::convolver_cfft::ddTwiddles(N);
        voxmachina::convolver_cfft::CompensatedInverse<double> owned(N), sharedA(N, tw), sharedB(N, tw);
        XorShift rng{0x7654321ULL + static_cast<uint64_t>(N)};
        for (int t = 0; t < 4; ++t) {
            std::vector<double> re(static_cast<size_t>(H)), im(static_cast<size_t>(H)), a(static_cast<size_t>(N)), b(static_cast<size_t>(N)), c(static_cast<size_t>(N));
            for (int k = 0; k < H; ++k) {
                re[static_cast<size_t>(k)] = rng.uniform();
                im[static_cast<size_t>(k)] = (k == 0 || k == N / 2) ? 0.0 : rng.uniform();
            }
            owned.inverseRange(re.data(), im.data(), a.data(), 0, N);
            sharedA.inverseRange(re.data(), im.data(), b.data(), 0, N);
            sharedB.inverseRange(re.data(), im.data(), c.data(), 0, N);
            EXPECT_EQ(0, std::memcmp(a.data(), b.data(), a.size() * sizeof(double))) << "N " << N << " trial " << t;
            EXPECT_EQ(0, std::memcmp(b.data(), c.data(), b.size() * sizeof(double))) << "N " << N << " trial " << t;
        }
    }
}

// ----------------------------------------------------------------------------------------------------------------------------
// EqualDepthSwap -- the kernel swap, its refusals, the warm fill, the pre-gain fold
// ----------------------------------------------------------------------------------------------------------------------------
namespace {

/** `frames` frames of the seeded noise (interleaved stereo float32): the realizations of the peer-parity ensemble laid end to end. */
std::vector<float> LongNoise(int frames) {
    std::vector<float> x;
    for (int r = 0; static_cast<int>(x.size()) < frames * kChannels; ++r) {
        const std::vector<float> v = makeInputRealization(1, 48000, r);
        x.insert(x.end(), v.begin(), v.end());
    }
    x.resize(static_cast<size_t>(frames) * kChannels);
    return x;
}

std::vector<double> IrDouble(int taps, int channels) {
    const std::vector<float> f = makeSeededDecayingNoiseIr(taps, channels);
    return std::vector<double>(f.begin(), f.end());
}

ConvKernel* PrepareKernel(int block, int taps, int irChannels, int signalChannels = kChannels) {
    const std::vector<double> ir = IrDouble(taps, irChannels);
    return convolver_prepare_kernel_double(48000, signalChannels, block, ir.data(), taps, irChannels);
}

/** Processes whole blocks [b0, b1) of `y` (interleaved stereo double) in place. */
void RunBlocks(ConvolverState* cs, std::vector<double>& y, int block, int b0, int b1) {
    for (int b = b0; b < b1; ++b) convolver_process_double(cs, y.data() + static_cast<size_t>(b) * block * kChannels, block);
}

bool SameBits(const double* a, const double* b, size_t n) { return std::memcmp(a, b, n * sizeof(double)) == 0; }

/** The graphic band table of `tableCell`, with every gain multiplied by `scale`, as the flat arrays eq_configure takes. */
struct GraphicArrays {
    float freq[kMaxBands], gain[kMaxBands], q[kMaxBands];
    int type[kMaxBands];
    bool en[kMaxBands];
    int count = 0;
    explicit GraphicArrays(int tableCell, float scale = 1.0f) {
        const std::vector<GraphicBandSpec>& tab = graphicTable(tableCell);
        count = static_cast<int>(tab.size());
        for (int i = 0; i < count; ++i) {
            freq[i] = tab[static_cast<size_t>(i)].freq;
            gain[i] = tab[static_cast<size_t>(i)].gainDb * scale;
            q[i] = 1.0f;
            type[i] = kPeak;
            en[i] = true;
        }
    }
};

NativeEqState* MakeGraphicFrom(const GraphicArrays& g, int sampleRate, float preampDb = 0.0f) {
    NativeEqState* st = eq_create(kMaxBands, kChannels, sampleRate);
    eq_configure(st, g.freq, g.gain, g.q, g.type, g.en, g.count, preampDb, 0.0f, EQ_MODE_GRAPHIC);
    return st;
}

EqKernelPlan* PlanFrom(const GraphicArrays& g, int sampleRate, int channels = kChannels, float preampDb = 0.0f) {
    return eq_prepare_graphic_plan(sampleRate, channels, g.freq, g.gain, g.q, g.type, g.en, g.count, preampDb, 0.0f);
}

/** Runs frames [f0, f1) of `y` (interleaved stereo double) through the EQ in calls of `call` frames (a multiple of the block). */
void RunEq(NativeEqState* st, std::vector<double>& y, int call, int f0, int f1) {
    for (int at = f0; at < f1; at += call) eq_process_double(st, y.data() + static_cast<size_t>(at) * kChannels, std::min(call, f1 - at) * kChannels);
}

}  // namespace

// TA1 (what tested): on the room / private convolvers, a kernel committed MID-STREAM (convolver_commit_kernel) continues bit-identically to a convolver built with that kernel from the start and fed the same input.
//   Cases (block, taps before -> after, blocks before, blocks after): (1024, 4096 -> 65536, 20, 8) a LONGER partition count after a long history; (1024, 65536 -> 4096, 20, 8) a SHORTER one; (1024, 4096 -> 65536,
//   2, 8) a short history (fewer blocks than the new P); (256, 4096 -> 65536, 3, 20) and (256, 65536 -> 4096, 100, 20) at the EQ's block with its hop-3 partitions; (1024, 4096 -> 4000, 10, 8) the same P; and a stereo-IR
//   case. For every case: the old kernel is returned (non-null) and is freed by the caller; the blocks BEFORE the commit equal a control built with the first kernel; the blocks AFTER the commit equal the fresh build's, memcmp.
// TA2 (user-observable): changing the room-correction file while the music plays picks up at the next block with exactly the sound a fresh start would have had, with no click, no gap and no restart of the tail.
// TA3 (semantics): the FDL and the overlap are kept; the commit is O(1); bit-identical to a fresh build after a warm replay (arch.DSP.1(c): same-geometry kernel change; arch.DSP.2: the IR swap is a warm kernel swap).
TEST(EqualDepthSwap, ConvolverKernelCommitContinuesBitIdenticalToAFreshBuild) {
    struct Case { int block, t1, t2, n1, n2, irch; };
    const Case cases[] = {{1024, 4096, 65536, 20, 8, 1}, {1024, 65536, 4096, 20, 8, 1}, {1024, 4096, 65536, 2, 8, 1}, {256, 4096, 65536, 3, 20, 1},
                          {256, 65536, 4096, 100, 20, 1}, {1024, 4096, 4000, 10, 8, 1}, {1024, 4096, 65536, 10, 8, 2}};
    for (const Case& k : cases) {
        SCOPED_TRACE("block " + std::to_string(k.block) + " taps " + std::to_string(k.t1) + " -> " + std::to_string(k.t2) + " history " + std::to_string(k.n1) + " irch " + std::to_string(k.irch));
        const int total = k.n1 + k.n2;
        const std::vector<float> xf = LongNoise(total * k.block);
        std::vector<double> yS = Widen(xf), yF = yS, yC = yS;
        ConvolverState* S = convolver_create_from_kernel(PrepareKernel(k.block, k.t1, k.irch), kConvolverMaxIrTaps);
        ConvolverState* control = convolver_create_from_kernel(PrepareKernel(k.block, k.t1, k.irch), kConvolverMaxIrTaps);
        ConvolverState* F = convolver_create_from_kernel(PrepareKernel(k.block, k.t2, k.irch), kConvolverMaxIrTaps);
        ASSERT_NE(S, nullptr);
        ASSERT_NE(control, nullptr);
        ASSERT_NE(F, nullptr);
        RunBlocks(S, yS, k.block, 0, k.n1);
        ConvKernel* next = PrepareKernel(k.block, k.t2, k.irch);
        ConvKernel* old = nullptr;
        ASSERT_EQ(convolver_commit_kernel(S, next, &old), 0);
        ASSERT_NE(old, nullptr) << "the retired kernel must be handed back";
        EXPECT_EQ(convolver_kernel_taps(old), k.t1);
        convolver_kernel_free(old);
        EXPECT_EQ(convolver_get_ir_taps(S), k.t2) << "the live kernel's taps";
        EXPECT_EQ(convolver_get_partition_count(S), convolver_get_partition_count(F)) << "the live kernel's own P";
        RunBlocks(S, yS, k.block, k.n1, total);
        RunBlocks(F, yF, k.block, 0, total);
        RunBlocks(control, yC, k.block, 0, total);
        const size_t before = static_cast<size_t>(k.n1) * k.block * kChannels;
        EXPECT_TRUE(SameBits(yS.data(), yC.data(), before)) << "the blocks before the commit differ from the old kernel's run";
        EXPECT_TRUE(SameBits(yS.data() + before, yF.data() + before, yS.size() - before)) << "the blocks after the commit differ from a fresh build with the new kernel";
        convolver_destroy(S);
        convolver_destroy(F);
        convolver_destroy(control);
    }
}

// TA1 (what tested): convolver_commit_kernel refuses, leaving the convolver untouched and the kernel with the caller: a kernel of another block (1), another signal channel count (1), a kernel whose partition count exceeds the
//   FDL's capacity (a convolver created with fdl_taps = 4,096 offered a 65,536-tap kernel) (2), null arguments (-1). After the refusals *out_old is untouched (a sentinel), the live partition count is unchanged, the convolver's
//   next blocks equal a twin that was never offered anything (memcmp), and a valid kernel still commits (0) afterwards. A prepare with mismatched arguments or a non-finite IR returns nullptr.
// TA2 (user-observable): a wrong or oversized room file can never corrupt the sound that is playing: the swap is declined and the music goes on exactly as before.
// TA3 (semantics): the JNI contract: nonzero if the block or channels mismatch; P over the cap -> 2; the state is untouched after a refusal; the caller still owns the kernel.
TEST(EqualDepthSwap, ConvolverCommitRefusalsLeaveTheStateUntouched) {
    const int block = 1024;
    ConvolverState* S = convolver_create_from_kernel(PrepareKernel(block, 4096, 1), kConvolverMaxIrTaps);
    ConvolverState* twin = convolver_create_from_kernel(PrepareKernel(block, 4096, 1), kConvolverMaxIrTaps);
    ConvolverState* small = convolver_create_from_kernel(PrepareKernel(block, 4096, 1), 4096);  // FDL for 4 partitions only
    ASSERT_NE(S, nullptr);
    ASSERT_NE(twin, nullptr);
    ASSERT_NE(small, nullptr);
    const int total = 12;
    const std::vector<float> xf = LongNoise(total * block);
    std::vector<double> yS = Widen(xf), yT = yS;
    RunBlocks(S, yS, block, 0, 4);
    RunBlocks(twin, yT, block, 0, 4);
    ConvKernel* sentinel = reinterpret_cast<ConvKernel*>(static_cast<uintptr_t>(0x1234));
    ConvKernel* wrongBlock = PrepareKernel(256, 4096, 1);
    ConvKernel* wrongChannels = PrepareKernel(block, 4096, 1, 1);
    ConvKernel* tooLong = PrepareKernel(block, 65536, 1);
    ASSERT_NE(wrongBlock, nullptr);
    ASSERT_NE(wrongChannels, nullptr);
    ASSERT_NE(tooLong, nullptr);
    ConvKernel* out = sentinel;
    EXPECT_EQ(convolver_commit_kernel(S, wrongBlock, &out), 1) << "block mismatch";
    EXPECT_EQ(convolver_commit_kernel(S, wrongChannels, &out), 1) << "channel mismatch";
    EXPECT_EQ(convolver_commit_kernel(small, tooLong, &out), 2) << "P over the FDL's capacity";
    EXPECT_EQ(convolver_commit_kernel(nullptr, wrongBlock, &out), -1);
    EXPECT_EQ(convolver_commit_kernel(S, nullptr, &out), -1);
    EXPECT_EQ(out, sentinel) << "*out_old must be untouched by a refusal";
    EXPECT_EQ(convolver_get_partition_count(S), 4);
    EXPECT_EQ(convolver_get_partition_count(small), 4);
    RunBlocks(S, yS, block, 4, total);
    RunBlocks(twin, yT, block, 4, total);
    EXPECT_TRUE(SameBits(yS.data(), yT.data(), yS.size())) << "a refusal changed the convolver's output";
    ConvKernel* good = PrepareKernel(block, 8192, 1);
    ConvKernel* old = nullptr;
    EXPECT_EQ(convolver_commit_kernel(S, good, &old), 0) << "a valid kernel must still commit after refusals";
    convolver_kernel_free(old);
    convolver_kernel_free(wrongBlock);
    convolver_kernel_free(wrongChannels);
    convolver_kernel_free(tooLong);
    convolver_destroy(S);
    convolver_destroy(twin);
    convolver_destroy(small);
    std::vector<double> nanIr(64, 0.01);
    nanIr[5] = std::numeric_limits<double>::quiet_NaN();
    EXPECT_EQ(convolver_prepare_kernel_double(48000, 2, 1024, nanIr.data(), 64, 1), nullptr) << "a non-finite IR is refused at prepare";
    EXPECT_EQ(convolver_prepare_kernel_double(48000, 2, 1024, nullptr, 64, 1), nullptr);
}

// TA1 (what tested): the graphic EQ's plan swap (eq_prepare_graphic_plan, eq_commit_graphic_plan) at 44.1 kHz (block 256), 352.8 kHz (block 256, 32,768 taps) and 768 kHz (block 1,024, 65,536 taps): unit S runs 20 blocks
//   with the band table T1, a plan for a DIFFERENT table T2 (every gain negated) is committed (0; the old plan comes back non-null), and 12 more blocks run; a fresh unit F configured with T2 from the start runs all 32.
//   Asserts: the block emitted right after the commit is the old kernel's queued output (it equals a control that never swapped); every later block of S equals F's, memcmp, on the double face; the peak and the effective
//   pre-gain readouts after the commit equal F's, bit for bit; the tail frames are unchanged by the commit.
// TA2 (user-observable): moving a graphic-EQ slider mid-song puts the new curve in at the next block with exactly the sound a fresh start of that curve would have, with no reset of the filter's memory (no click, no dropout).
// TA3 (semantics): graphic edit at the same rate: prepare off-lock, commit O(1), FDL, partial-block rings and output ring kept; arch.DSP.3 (graphic private state is kept across edits).
TEST(EqualDepthSwap, GraphicPlanCommitContinuesBitIdenticalToAFreshBuild) {
    for (const int c : {0, 6, 1}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        const int blk = eq_fir_block_for_rate(cell.sampleRate), n1 = 20, n2 = 12, total = n1 + n2;
        const GraphicArrays t1(c, 1.0f), t2(c, -1.0f);
        std::vector<double> yS = Widen(LongNoise(total * blk)), yF = yS, yC = yS;
        NativeEqState* S = MakeGraphicFrom(t1, cell.sampleRate);
        NativeEqState* control = MakeGraphicFrom(t1, cell.sampleRate);
        NativeEqState* F = MakeGraphicFrom(t2, cell.sampleRate);
        RunEq(S, yS, blk, 0, n1 * blk);
        EqKernelPlan* plan = PlanFrom(t2, cell.sampleRate);
        ASSERT_NE(plan, nullptr);
        const int tailBefore = eq_get_tail_frames(S);
        EqKernelPlan* old = nullptr;
        ASSERT_EQ(eq_commit_graphic_plan(S, plan, &old), 0);
        ASSERT_NE(old, nullptr);
        eq_plan_free(old);
        EXPECT_EQ(eq_get_tail_frames(S), tailBefore);
        RunEq(S, yS, blk, n1 * blk, total * blk);
        RunEq(F, yF, blk, 0, total * blk);
        RunEq(control, yC, blk, 0, total * blk);
        const size_t nextBlocks = static_cast<size_t>(n1 + 1) * blk * kChannels;
        EXPECT_TRUE(SameBits(yS.data(), yC.data(), nextBlocks)) << "the output up to and including the queued block must be the old kernel's";
        EXPECT_TRUE(SameBits(yS.data() + nextBlocks, yF.data() + nextBlocks, yS.size() - nextBlocks)) << "after the queued block the swapped unit must equal a fresh build of the new table";
        EXPECT_EQ(eq_peak_gain_db(S), eq_peak_gain_db(F)) << "the peak readout is refreshed at commit";
        EXPECT_EQ(eq_effective_pre_gain_db(S), eq_effective_pre_gain_db(F)) << "the effective pre-gain readout is refreshed at commit";
        eq_destroy(S);
        eq_destroy(F);
        eq_destroy(control);
    }
}

// TA1 (what tested): eq_commit_graphic_plan refusals: a PARAMETRIC unit (1); a plan prepared at 48,000 Hz offered to a 44,100 Hz unit (2); a plan prepared for 1 channel offered to a stereo unit (2); null state or plan (-1).
//   After them *out_old is a sentinel still, and the graphic unit's next 8 blocks equal a twin never offered a plan (memcmp). eq_prepare_graphic_plan returns nullptr for a FLAT table (every gain 0), for a null table and for a
//   non-positive channel count.
// TA2 (user-observable): a stale or wrong plan (arriving after a mode or rate change) can never put a mismatched curve into a unit that is playing.
// TA3 (semantics): the native commit refuses a plan whose taps or block mismatch the state; the caller keeps the plan; the JNI contract's commit codes.
TEST(EqualDepthSwap, GraphicPlanCommitRefusalsLeaveTheUnitUntouched) {
    const GraphicArrays t(0, 1.0f), t2(0, -1.0f), flat(0, 0.0f);
    NativeEqState* st = MakeGraphicFrom(t, 44100);
    NativeEqState* twin = MakeGraphicFrom(t, 44100);
    NativeEqState* parametric = MakeUnit(cells()[5]);
    std::vector<double> yA = Widen(LongNoise(16 * 256)), yB = yA;
    RunEq(st, yA, 256, 0, 8 * 256);
    RunEq(twin, yB, 256, 0, 8 * 256);
    EqKernelPlan* sentinel = reinterpret_cast<EqKernelPlan*>(static_cast<uintptr_t>(0x4321));
    EqKernelPlan* out = sentinel;
    EqKernelPlan* plan44 = PlanFrom(t2, 44100);
    EqKernelPlan* plan48 = PlanFrom(t2, 48000);
    EqKernelPlan* planMono = PlanFrom(t2, 44100, 1);
    ASSERT_NE(plan44, nullptr);
    ASSERT_NE(plan48, nullptr);
    ASSERT_NE(planMono, nullptr);
    EXPECT_EQ(eq_commit_graphic_plan(parametric, plan44, &out), 1) << "not graphic-live";
    EXPECT_EQ(eq_commit_graphic_plan(st, plan48, &out), 2) << "sample rate mismatch";
    EXPECT_EQ(eq_commit_graphic_plan(st, planMono, &out), 2) << "channel count mismatch";
    EXPECT_EQ(eq_commit_graphic_plan(nullptr, plan44, &out), -1);
    EXPECT_EQ(eq_commit_graphic_plan(st, nullptr, &out), -1);
    EXPECT_EQ(out, sentinel) << "*out_old must be untouched by a refusal";
    RunEq(st, yA, 256, 8 * 256, 16 * 256);
    RunEq(twin, yB, 256, 8 * 256, 16 * 256);
    EXPECT_TRUE(SameBits(yA.data(), yB.data(), yA.size())) << "a refusal changed the unit's output";
    eq_plan_free(plan44);
    eq_plan_free(plan48);
    eq_plan_free(planMono);
    EXPECT_EQ(PlanFrom(flat, 44100), nullptr) << "a flat table has no kernel";
    EXPECT_EQ(eq_prepare_graphic_plan(44100, 2, nullptr, nullptr, nullptr, nullptr, nullptr, 3, 0.0f, 0.0f), nullptr);
    EXPECT_EQ(PlanFrom(t, 44100, 0), nullptr);
    eq_destroy(st);
    eq_destroy(twin);
    eq_destroy(parametric);
}

// TA1 (what tested): convolver_warm_from_history. A convolver A runs a 22-block noise stream from the start. A convolver B is built with the same kernel, filled from input history x[0, H) and then run over the blocks that
//   follow H. Asserts bit-identity (memcmp) of B's output with A's for: (1) H = 12 blocks (a history longer than the reach); (2) the history passed with 37 extra LEADING frames before the block grid (a start that is not on a
//   block boundary) while its END is on the grid; (3) a SHORT history of 2 blocks (frames before it count as silence, matching A fed from stream start); (4) a bounded fill, max_units 1 per call: every call returns fewer-or-equal
//   units remaining, it takes more than 2 calls, and the result equals the one-shot fill; (5) a fill STOPPED after 2 units and RESTARTED (convolver_reset abandons it) and a fill continued across calls with the same history;
//   (6) a second warm after a completed fill (a new fill: it clears and refills) equals A again. For a history whose END is OFF the block grid (H = 12 blocks + 100 frames) bit-identity with A is not defined (the two run on
//   different grids); the test pins the real requirement: B's output equals the EXACT double-double convolution of the stream (below -250 dB), so correctness needs no alignment, bit-identity needs the end on the grid.
// TA2 (user-observable): turning the room correction on (or the EQ into graphic) mid-song starts it already holding the music that just played, so its first block is the right sound instead of a ramp-up.
// TA3 (semantics): warmed incoming forms; the fill is forward transforms only, bounded per call; the JNI contract's stateful warm (idle cursor, same history on every call).
TEST(EqualDepthSwap, ConvolverWarmFromHistoryEqualsAFreshRunAndNeedsOnlyAnAlignedEnd) {
    const int block = 1024, taps = 4096, total = 22;
    const std::vector<float> xf = LongNoise(total * block + 100);
    auto makeConv = [&] { return convolver_create_from_kernel(PrepareKernel(block, taps, 1), kConvolverMaxIrTaps); };
    ConvolverState* A = makeConv();
    std::vector<double> yA = Widen(xf);
    RunBlocks(A, yA, block, 0, total);
    auto history = [&](int fromFrame, int toFrame) { return std::vector<float>(xf.begin() + static_cast<size_t>(fromFrame) * kChannels, xf.begin() + static_cast<size_t>(toFrame) * kChannels); };
    auto fill = [&](ConvolverState* cs, const std::vector<float>& h, int unitsPerCall, int* calls) {
        int rem = convolver_warm_from_history(cs, h.data(), static_cast<int>(h.size() / kChannels), unitsPerCall), n = 1;
        while (rem > 0 && n < 1000) {
            const int next = convolver_warm_from_history(cs, h.data(), static_cast<int>(h.size() / kChannels), unitsPerCall);
            EXPECT_LE(next, rem) << "the units remaining must not grow";
            rem = next;
            ++n;
        }
        if (calls) *calls = n;
        return rem;
    };
    auto continueAndCompare = [&](ConvolverState* B, int h, const char* what) {
        std::vector<double> y = Widen(xf);
        for (int b = h; b < total; ++b) convolver_process_double(B, y.data() + static_cast<size_t>(b) * block * kChannels, block);
        EXPECT_TRUE(SameBits(y.data() + static_cast<size_t>(h) * block * kChannels, yA.data() + static_cast<size_t>(h) * block * kChannels, static_cast<size_t>(total - h) * block * kChannels)) << what;
    };
    {  // (1) aligned, long
        ConvolverState* B = makeConv();
        EXPECT_EQ(fill(B, history(0, 12 * block), 1000, nullptr), 0);
        continueAndCompare(B, 12, "(1) a fill from a long aligned history");
        convolver_destroy(B);
    }
    {  // (2) the history starts 37 frames before a block boundary of the grid (its end is on the grid)
        ConvolverState* B2 = makeConv();
        const int h = 12;
        // drop the first 37 frames of the history: the history is x[37, 12 blocks), its end is still on the grid
        EXPECT_EQ(fill(B2, history(37, h * block), 1000, nullptr), 0);
        continueAndCompare(B2, h, "(2) a history that does not start on the grid");
        convolver_destroy(B2);
    }
    {  // (3) short history: 2 blocks, equal to A fed from the stream start
        ConvolverState* B = makeConv();
        EXPECT_EQ(fill(B, history(0, 2 * block), 1000, nullptr), 0);
        continueAndCompare(B, 2, "(3) a short history");
        convolver_destroy(B);
    }
    {  // (4) bounded: one unit per call
        ConvolverState* B = makeConv();
        int calls = 0;
        EXPECT_EQ(fill(B, history(0, 12 * block), 1, &calls), 0);
        EXPECT_GT(calls, 2) << "a one-unit fill must take several calls";
        continueAndCompare(B, 12, "(4) a bounded fill equals the one-shot fill");
        convolver_destroy(B);
    }
    {  // (5) stopped and restarted; continued across calls
        ConvolverState* B = makeConv();
        const std::vector<float> h = history(0, 12 * block);
        EXPECT_GT(convolver_warm_from_history(B, h.data(), 12 * block, 2), 0) << "a 2-unit call must not finish a 12-block fill";
        convolver_reset(B);  // abandons the fill
        EXPECT_EQ(fill(B, h, 1000, nullptr), 0);
        continueAndCompare(B, 12, "(5a) a fill abandoned by a reset, then restarted");
        convolver_destroy(B);
        ConvolverState* B2 = makeConv();
        EXPECT_GT(convolver_warm_from_history(B2, h.data(), 12 * block, 2), 0);
        EXPECT_EQ(fill(B2, h, 3, nullptr), 0) << "continuing the same fill with the same history";
        continueAndCompare(B2, 12, "(5b) a fill continued across calls");
        convolver_destroy(B2);
    }
    {  // (6) a second warm after a completed fill begins a new fill
        ConvolverState* B = makeConv();
        const std::vector<float> h = history(0, 12 * block);
        EXPECT_EQ(fill(B, h, 1000, nullptr), 0);
        EXPECT_EQ(fill(B, h, 1000, nullptr), 0);
        continueAndCompare(B, 12, "(6) a second fill after a completed one");
        convolver_destroy(B);
    }
    {  // off-grid end: correctness without bit-identity
        const int h = 12 * block + 100;
        ConvolverState* B = makeConv();
        EXPECT_EQ(fill(B, history(0, h), 1000, nullptr), 0);
        std::vector<double> y = Widen(xf);
        const int blocks = 8;
        for (int b = 0; b < blocks; ++b) convolver_process_double(B, y.data() + static_cast<size_t>(h + b * block) * kChannels, block);
        const std::vector<float> whole(xf.begin(), xf.begin() + static_cast<size_t>(h + blocks * block) * kChannels);
        const Reference ref = convolveReferenceDD({IrDouble(taps, 1), IrDouble(taps, 1)}, taps, whole, 0, 1.0);
        double se = 0.0, sr = 0.0;
        for (size_t i = static_cast<size_t>(h) * kChannels; i < ref.hi.size(); ++i) {
            const double d = (y[i] - ref.hi[i]) - ref.lo[i];
            se += d * d;
            sr += ref.hi[i] * ref.hi[i];
        }
        EXPECT_LT(10.0 * std::log10(se / sr), -250.0) << "a warm fill whose end is off the grid must still be the exact convolution";
        convolver_destroy(B);
    }
    convolver_destroy(A);
}

// TA1 (what tested): eq_warm_from_history on the graphic EQ at 44.1 kHz (block 256). Unit A is graphic from the start and runs 40 blocks. Unit B runs PARAMETRIC for 24 blocks, is then switched to GRAPHIC (eq_configure builds the
//   convolver and pre-rolls one block of silence), is warmed from x[0, 24 blocks) (max_units 1 per call until 0, the bounded fill), and runs the rest. Asserts: B's output from one block after the switch equals A's, memcmp
//   (the first block after the switch is the declared pre-roll silence); and for a switch 100 frames OFF the grid (history 24 blocks + 100 frames) B equals the exact double-double convolution (below -250 dB), so only
//   bit-identity needs alignment. A warm on a parametric unit returns 0 and changes nothing.
// TA2 (user-observable): switching the EQ from parametric to graphic mid-song starts the graphic filter already holding the music that just played; the first sound is correct (after the one block of declared latency), not a ramp.
// TA3 (semantics): warm only what has history: the EQ's internal transitions into graphic non-flat; bounded fill; frames waiting in the EQ input ring are excluded.
TEST(EqualDepthSwap, EqWarmFromHistoryEqualsAGraphicRunFromTheStart) {
    const int blk = 256, total = 40, sr = 44100;
    const GraphicArrays g(0, 1.0f);
    const std::vector<float> xf = LongNoise(total * blk + 100);
    NativeEqState* A = MakeGraphicFrom(g, sr);
    std::vector<double> yA = Widen(xf);
    RunEq(A, yA, blk, 0, total * blk);
    for (const int offGrid : {0, 100}) {
        SCOPED_TRACE("history end offset " + std::to_string(offGrid));
        const int h = 24 * blk + offGrid;
        NativeEqState* B = MakeUnit(cells()[5], kChannels);  // parametric, 44.1 kHz
        std::vector<double> yB = Widen(xf);
        RunEq(B, yB, blk, 0, 24 * blk);
        if (offGrid) {
            RunEq(B, yB, offGrid, 24 * blk, h);
        }
        EXPECT_EQ(eq_get_tail_frames(B), 0);
        std::vector<float> hist(xf.begin(), xf.begin() + static_cast<size_t>(h) * kChannels);
        EXPECT_EQ(eq_warm_from_history(B, hist.data(), h, 1), 0) << "a warm on a parametric unit has nothing to fill";
        eq_configure(B, g.freq, g.gain, g.q, g.type, g.en, g.count, 0.0f, 0.0f, EQ_MODE_GRAPHIC);
        int rem = eq_warm_from_history(B, hist.data(), h, 1), calls = 1;
        while (rem > 0 && calls < 1000) {
            const int next = eq_warm_from_history(B, hist.data(), h, 1);
            EXPECT_LE(next, rem);
            rem = next;
            ++calls;
        }
        EXPECT_GT(calls, 2) << "the one-unit fill is bounded per call";
        EXPECT_EQ(rem, 0);
        RunEq(B, yB, blk, h, total * blk);
        if (offGrid == 0) {
            const size_t from = static_cast<size_t>(h + blk) * kChannels;
            EXPECT_TRUE(SameBits(yB.data() + from, yA.data() + from, static_cast<size_t>(total * blk) * kChannels - from)) << "a warmed graphic unit must equal a graphic unit run from the start";
        } else {
            const std::vector<double>& taps = GraphicTapsLive(0);
            const std::vector<float> whole(xf.begin(), xf.begin() + static_cast<size_t>(total * blk) * kChannels);
            const Reference ref = convolveReferenceDD({taps, taps}, convCells()[0].taps, whole, blk, GraphicPreGain(0));
            double se = 0.0, sr2 = 0.0;
            for (size_t i = static_cast<size_t>(h + blk) * kChannels; i < static_cast<size_t>(total * blk) * kChannels; ++i) {
                const double d = (yB[i] - ref.hi[i]) - ref.lo[i];
                se += d * d;
                sr2 += ref.hi[i] * ref.hi[i];
            }
            EXPECT_LT(10.0 * std::log10(se / sr2), -250.0) << "an off-grid warmed unit must still be the exact convolution";
        }
        eq_destroy(B);
    }
    eq_destroy(A);
}

// TA1 (what tested): the pre-gain FOLD. (a) For graphic cells 0, 6 and 1 the unit's double output equals the exact double-double convolution of its taps times the published pre-gain to below -290 dB (the gain is folded in
//   double-double and rounded once with the spectrum, so no gain-rounding term sits above the FFT's own error), and the float entry is within the float word of the same. (b) The gain is applied exactly ONCE: the same table
//   with preamp -6.0206 dB gives, in RMS, the ratio 10^(delta effective pre-gain / 20) against preamp 0 dB, to 1e-6 relative (the readouts are float dB figures). (c) Diagnostics: eq_plan_effective_pre_gain_db(plan) equals eq_effective_pre_gain_db of a unit
//   configured with the same table (bit for bit) and is -(largest positive gain) to 1e-5 dB for preamp = headroom = 0 (-5 dB for the ten-band table, -4 dB for the 31-band one); eq_plan_peak_gain_db(plan) equals eq_peak_gain_db of the
//   unit bit for bit and the live synthesis's peak (compute_fir_peak_db of the taps) to 1e-4 dB; both readouts are 0 for a null plan.
// TA2 (user-observable): the level of the graphic EQ is the level the readout says: the automatic attenuation is applied once and exactly, with no rounding of the gain audible anywhere, and the readouts a listener sees match the sound.
// TA3 (semantics): the fold applies to the graphic FIR only; the gain is folded in double-double before the single rounding; the diagnostic caches are set at commit.
TEST(EqualDepthSwap, FoldedPreGainIsAppliedOnceInsideTheKernelAndTheReadoutsAgree) {
    for (const int c : {0, 6, 1}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        const std::vector<float> x = makeInput(1, cell.sampleRate);
        const Reference& ref = ConvRefOf(c, 1, 0);
        const Err dbl = measure(RunConv<double>(c, x).data(), ref);
        for (int ch = 0; ch < 2; ++ch) EXPECT_LT(dbl.rmsDb[ch], -290.0) << "ch " << ch << ": the folded unit differs from the exact gain * convolution";
        const Err ext = measure(RunConv<float>(c, x).data(), ref);
        const Err flo = roundingFloor(ref);
        for (int ch = 0; ch < 2; ++ch) EXPECT_LE(ext.rmsDb[ch], flo.rmsDb[ch] + 3.0) << "the float entry must sit at the float word";
        // (b) once
        const GraphicArrays g(c, 1.0f);
        NativeEqState* u0 = MakeGraphicFrom(g, cell.sampleRate, 0.0f);
        NativeEqState* u6 = MakeGraphicFrom(g, cell.sampleRate, -6.0206f);
        std::vector<double> y0 = Widen(LongNoise(4096)), y6 = y0;
        RunEq(u0, y0, cell.callFrames, 0, 4096);
        RunEq(u6, y6, cell.callFrames, 0, 4096);
        const double wantRatio = std::pow(10.0, (static_cast<double>(eq_effective_pre_gain_db(u6)) - static_cast<double>(eq_effective_pre_gain_db(u0))) / 20.0);
        double s0 = 0.0, s6 = 0.0;
        for (size_t i = static_cast<size_t>(eq_get_tail_frames(u0)) * kChannels; i < y0.size(); ++i) { s0 += y0[i] * y0[i]; s6 += y6[i] * y6[i]; }
        EXPECT_NEAR(std::sqrt(s6 / s0) / wantRatio, 1.0, 1e-6) << "the pre-gain must be applied exactly once (the readout is a float dB figure)";
        // (c) readouts
        EqKernelPlan* plan = PlanFrom(g, cell.sampleRate);
        ASSERT_NE(plan, nullptr);
        EXPECT_EQ(eq_plan_effective_pre_gain_db(plan), eq_effective_pre_gain_db(u0));
        EXPECT_NEAR(eq_plan_effective_pre_gain_db(plan), c == 0 ? -5.0f : -4.0f, 1e-5) << "the readout is derived from the linear gain: -peak to float precision";
        EXPECT_EQ(eq_plan_peak_gain_db(plan), eq_peak_gain_db(u0));
        EXPECT_NEAR(static_cast<double>(eq_plan_peak_gain_db(plan)), static_cast<double>(compute_fir_peak_db(GraphicTapsLive(c).data(), GraphicTapsLive(c).size())), 1e-4) << "the plan's peak is the synthesis's peak (before the fold)";
        eq_plan_free(plan);
        eq_destroy(u0);
        eq_destroy(u6);
    }
    EXPECT_EQ(eq_plan_peak_gain_db(nullptr), 0.0f);
    EXPECT_EQ(eq_plan_effective_pre_gain_db(nullptr), 0.0f);
}

// TA1 (what tested): eq_get_fir_taps (the number Kotlin sizes a warm history from) equals the LIVE plan's tap count at every rate tier: for the standard rates 44,100 / 48,000 / 88,200 / 96,000 / 176,400 / 192,000 / 352,800 / 384,000 /
//   705,600 / 768,000 and the non-standard 500,000 Hz, a graphic non-flat unit reports exactly compute_fir_tap_count(rate) (4,096 / 8,192 / 16,384 / 32,768 / 65,536 by tier), the very value of its live convolver (convolver_get_ir_taps of
//   the private convolver) and of a freshly prepared plan's kernel (eq_prepare_graphic_plan then eq_commit onto a twin changes nothing); it reports the same tier for a PARAMETRIC unit (it is the tier, whether or not the FIR is live)
//   and for a flat graphic table; and over a sweep of every rate from 8,000 to 1,600,000 Hz in 1,000 Hz steps it equals compute_fir_tap_count(rate) and is non-decreasing; a null state reports 0.
// TA2 (user-observable): the warm fill is always given enough history for the filter that is actually running, at every sample rate: never a half-warmed FIR that leaves a dip in the first moments after a mode switch.
// TA3 (semantics): Kotlin declares a flip cold when the ring holds fewer than eq_get_fir_taps frames; the native side is the one source of truth for the tap tiers.
TEST(EqualDepthSwap, FirTapsReadoutEqualsTheLivePlansTapsAtEveryRateTier) {
    EXPECT_EQ(eq_get_fir_taps(nullptr), 0);
    for (const int sr : {44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 500000, 705600, 768000}) {
        SCOPED_TRACE(sr);
        const int tier = static_cast<int>(compute_fir_tap_count(sr));
        const GraphicArrays g(0, 1.0f), flat(0, 0.0f);
        NativeEqState* st = MakeGraphicFrom(g, sr);
        EXPECT_EQ(eq_get_fir_taps(st), tier);
        ASSERT_NE(st->fir_convolver, nullptr);
        EXPECT_EQ(eq_get_fir_taps(st), convolver_get_ir_taps(st->fir_convolver)) << "the readout is the live convolver's taps";
        EXPECT_EQ(eq_get_fir_taps(st), st->fir_convolver_taps);
        EqKernelPlan* plan = PlanFrom(GraphicArrays(0, -1.0f), sr);
        ASSERT_NE(plan, nullptr);
        EqKernelPlan* old = nullptr;
        ASSERT_EQ(eq_commit_graphic_plan(st, plan, &old), 0);
        eq_plan_free(old);
        EXPECT_EQ(eq_get_fir_taps(st), tier) << "a committed plan keeps the geometry";
        EXPECT_EQ(convolver_get_ir_taps(st->fir_convolver), tier);
        eq_destroy(st);
        NativeEqState* param = eq_create(kMaxBands, kChannels, sr);
        EXPECT_EQ(eq_get_fir_taps(param), tier) << "parametric: the tier, FIR live or not";
        eq_configure(param, flat.freq, flat.gain, flat.q, flat.type, flat.en, flat.count, 0.0f, 0.0f, EQ_MODE_GRAPHIC);
        EXPECT_EQ(eq_get_fir_taps(param), tier) << "flat graphic: the tier";
        eq_destroy(param);
    }
    int prev = 0;
    for (int sr = 8000; sr <= 1600000; sr += 1000) {
        NativeEqState* st = eq_create(kMaxBands, kChannels, sr);
        const int taps = eq_get_fir_taps(st);
        EXPECT_EQ(taps, static_cast<int>(compute_fir_tap_count(sr))) << sr;
        EXPECT_GE(taps, prev) << "the tier must not decrease with the rate at " << sr;
        prev = taps;
        eq_destroy(st);
    }
}

// ================================================================================================================================
// EqualDepthFreezer -- emits the goldens header (env-gated; excluded from ctest by TEST_FILTER)

// ================================================================================================================================

// TA1 (what tested): with EQUAL_DEPTH_EMIT_GOLDENS=<path> set, writes test/equal_depth_goldens.generated.h from the live unit (the vector build is the basis);
//   without it, skips. Not a verdict: it asserts only that the file could be written.
// TA2 (user-observable): n/a (a generator); the constants it writes are what EqualDepthGoldens holds the shipped EQ to.
// TA3 (semantics): committed goldens on the double face, as the resampler's Freezer suite does (resampler_tests.cpp).
TEST(EqualDepthFreezer, EmitGoldens) {
    const char* path = std::getenv("EQUAL_DEPTH_EMIT_GOLDENS");
    if (!path || !*path) GTEST_SKIP() << "set EQUAL_DEPTH_EMIT_GOLDENS=<path> to emit the goldens header";
    std::ostringstream o;
    char buf[160];
    o << "// GENERATED by `EQUAL_DEPTH_EMIT_GOLDENS=<path> equal_depth_tests --gtest_filter=EqualDepthFreezer.*`. DO NOT EDIT BY HAND.\n"
         "// FNV-1a 64 over the DOUBLE-face output bytes, the float32 exit bytes, the published double coefficients + pre-gain, and the smoothing scenario.\n"
         "#pragma once\n#include <cstdint>\n\nnamespace equal_depth {\n\n"
         "struct GoldenOut {\n    uint64_t doubleFace;  // FNV-1a 64 of the double-face output bytes\n    uint64_t floatExit;   // FNV-1a 64 of the float32 exit bytes (eq_process)\n};\n"
         "inline constexpr bool kGoldensEmitted = true;\n\ninline constexpr GoldenOut kGoldenOut[" + std::to_string(kCellCount) + "][3] = {\n";
    std::vector<uint64_t> coeffs;
    for (int c = 0; c < kCellCount; ++c) {
        const Cell& cell = cells()[static_cast<size_t>(c)];
        NativeEqState* st = MakeUnit(cell);
        coeffs.push_back(DigestCoefficients(st));
        eq_destroy(st);
        o << "    {  // " << cell.name << "\n";
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const std::vector<double> yd = RunDoubleFace(cell, x);
            const std::vector<float> yf = RunFloatExit(cell, x);
            std::snprintf(buf, sizeof buf, "        {0x%016llxULL, 0x%016llxULL},  // %s\n", static_cast<unsigned long long>(fnv1a64(yd.data(), yd.size() * sizeof(double))),
                          static_cast<unsigned long long>(fnv1a64(yf.data(), yf.size() * sizeof(float))), inputName(i));
            o << buf;
        }
        o << "    },\n";
    }
    o << "};\n\ninline constexpr uint64_t kGoldenCoeffs[" << kCellCount << "] = {\n";
    for (int c = 0; c < kCellCount; ++c) {
        std::snprintf(buf, sizeof buf, "    0x%016llxULL,  // %s\n", static_cast<unsigned long long>(coeffs[static_cast<size_t>(c)]), cells()[static_cast<size_t>(c)].name);
        o << buf;
    }
    // The smoothing scenario, identical to EqualDepthGoldens.MidStreamReconfigureSmoothingIsPinned.
    const Cell& cell = cells()[6];
    const std::vector<float> x = makeInput(1, cell.sampleRate);
    const int first[] = {1000, 500};
    const int second[] = {700, 2000, 3000, 992};
    std::vector<double> yd = Widen(x);
    std::vector<float> yf = x;
    for (int pass = 0; pass < 2; ++pass) {
        NativeEqState* st = MakeUnit(cell);
        int at = 0;
        for (int f : first) { if (pass == 0) eq_process_double(st, yd.data() + at * kChannels, f * kChannels); else eq_process(st, yf.data() + at * kChannels, f * kChannels); at += f; }
        ConfigureUnit(st, cell, -1.0f);
        for (int f : second) { if (pass == 0) eq_process_double(st, yd.data() + at * kChannels, f * kChannels); else eq_process(st, yf.data() + at * kChannels, f * kChannels); at += f; }
        eq_destroy(st);
    }
    std::snprintf(buf, sizeof buf, "};\n\ninline constexpr GoldenOut kGoldenSmoothing = {0x%016llxULL, 0x%016llxULL};\n\n}  // namespace equal_depth\n",
                  static_cast<unsigned long long>(fnv1a64(yd.data(), yd.size() * sizeof(double))), static_cast<unsigned long long>(fnv1a64(yf.data(), yf.size() * sizeof(float))));
    o << buf;
    std::ofstream f(path, std::ios::binary);
    ASSERT_TRUE(f.good()) << "cannot write " << path;
    f << o.str();
}

// TA1 (what tested): with EQUAL_DEPTH_EMIT_CONV_GOLDENS=<path> set, writes test/equal_depth_conv_goldens.generated.h from the live units (the vector build is the basis); without it, skips.
// TA2 (user-observable): n/a (a generator); the constants it writes are what EqualDepthGoldens holds the shipped convolver and graphic EQ to.
// TA3 (semantics): committed goldens on the double face, as EmitGoldens does.
TEST(EqualDepthFreezer, EmitConvGoldens) {
    const char* path = std::getenv("EQUAL_DEPTH_EMIT_CONV_GOLDENS");
    if (!path || !*path) GTEST_SKIP() << "set EQUAL_DEPTH_EMIT_CONV_GOLDENS=<path> to emit the convolver goldens header";
    std::ostringstream o;
    char buf[160];
    o << "// GENERATED by `EQUAL_DEPTH_EMIT_CONV_GOLDENS=<path> equal_depth_tests --gtest_filter=EqualDepthFreezer.EmitConvGoldens`. DO NOT EDIT BY HAND.\n"
         "// FNV-1a 64 over the DOUBLE-face output bytes and the float-entry output bytes of the seven cells (graphic EQ x3, room IR x2, private convolver x2) on the three inputs.\n"
         "#pragma once\n#include <cstdint>\n\nnamespace equal_depth {\n\n"
         "inline constexpr bool kConvGoldensEmitted = true;\n"
         "struct ConvGolden {\n    uint64_t doubleFace;  // FNV-1a 64 of the double-face output bytes\n    uint64_t floatExit;   // FNV-1a 64 of the float-entry output bytes\n};\n"
         "inline constexpr ConvGolden kConvGoldenOut[" + std::to_string(kConvCellCount) + "][3] = {\n";
    for (int c = 0; c < kConvCellCount; ++c) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        o << "    {  // " << cell.name << "\n";
        for (int i = 0; i < kInputCount; ++i) {
            const std::vector<float> x = makeInput(i, cell.sampleRate);
            const std::vector<double> yd = RunConv<double>(c, x);
            const std::vector<float> yf = RunConv<float>(c, x);
            std::snprintf(buf, sizeof buf, "        {0x%016llxULL, 0x%016llxULL},  // %s\n", static_cast<unsigned long long>(fnv1a64(yd.data(), yd.size() * sizeof(double))),
                          static_cast<unsigned long long>(fnv1a64(yf.data(), yf.size() * sizeof(float))), inputName(i));
            o << buf;
        }
        o << "    },\n";
    }
    o << "};\n\n}  // namespace equal_depth\n";
    std::ofstream f(path, std::ios::binary);
    ASSERT_TRUE(f.good()) << "cannot write " << path;
    f << o.str();
}

// ======================================================================================================================================
// The convolver's gain stated truly.
// NATIVE (host gtest). compute_kernel_peak_gain_db measures a ROOM kernel's peak gain: max over channels of 20 log10 max|H|, each channel zero-padded to
// max(1024, nextpow2(8 * frames)). convolver_create / convolver_create_double publish that figure as convolver_get_peak_ir_gain_db. The EQ's
// compute_fir_peak_db (an UNPADDED grid) is a separate function and is deliberately unpadded.
// ======================================================================================================================================
namespace stated_room {

double RoomPeakDb(const std::vector<float>& taps, size_t frames, int channels) {
    double db = 123456.0;
    EXPECT_TRUE(compute_kernel_peak_gain_db(taps.data(), frames, channels, &db));
    return db;
}

// Reference: max |H| in dB of ONE channel's float taps by a direct double DFT, on the grid of `pad` x the tap count, over the bins [loBin, hiBin] of
// the UNPADDED grid (the window holds the sinusoid's line; everything outside it is far lower). Independent of RealFft by construction.
double DftPeakDb(const std::vector<float>& h, int pad, int loBin, int hiBin) {
    const long long n_total = static_cast<long long>(h.size()) * pad;
    const double two_pi = 6.283185307179586476925286766559;
    double best = 0.0;
    for (long long m = static_cast<long long>(loBin) * pad; m <= static_cast<long long>(hiBin) * pad; ++m) {
        double re = 0.0, im = 0.0;
        for (size_t n = 0; n < h.size(); ++n) {
            const double ang = two_pi * static_cast<double>((m * static_cast<long long>(n)) % n_total) / static_cast<double>(n_total);
            re += static_cast<double>(h[n]) * std::cos(ang);
            im -= static_cast<double>(h[n]) * std::sin(ang);
        }
        best = std::max(best, re * re + im * im);
    }
    return 10.0 * std::log10(best);
}

// A sinusoid of (k0 + offsetBins) cycles per L frames, Hann-windowed (periodic Hann) or rectangular (a plain truncation), amplitude 0.5.
std::vector<float> Sinusoid(size_t L, int k0, double offsetBins, bool hann) {
    const double two_pi = 6.283185307179586476925286766559;
    std::vector<float> h(L);
    for (size_t n = 0; n < L; ++n) {
        const double w = hann ? 0.5 - 0.5 * std::cos(two_pi * static_cast<double>(n) / static_cast<double>(L)) : 1.0;
        h[n] = static_cast<float>(0.5 * w * std::sin(two_pi * (static_cast<double>(k0) + offsetBins) * static_cast<double>(n) / static_cast<double>(L) + 0.37));
    }
    return h;
}

}  // namespace stated_room

// TA1 (what tested): [native] compute_kernel_peak_gain_db on kernels whose peak is figured by hand. Mono: unit Dirac {1,0,0,0}; {0.9, 0.9}; 64 taps of 0.1; {1.5, -1.5}; an all-zero kernel. Stereo (interleaved): a kernel whose
//   LOUDER channel decides, with the loud channel first and then second, and one whose right channel is silent. The double overload gives the same figures. Invalid arguments (null, zero frames, three channels, a NaN tap) return false and
//   leave *out_db as it was.
//   Hand figures (each tap sum is the DC gain, and each kernel's peak sits ON a bin of the 1,024-point grid, so the padding cannot blur them):
//     unit Dirac            |H| = 1 at every frequency                                        -> 20 log10(1)   =  0.000 dB
//     {0.9, 0.9}            H(w) = 0.9 (1 + e^-jw), |H| = 1.8 |cos(w/2)|, max 1.8 at w = 0    -> 20 log10(1.8) = +5.105 dB (log10 1.8 = 0.25527)
//     64 x 0.1              |H| = 0.1 |sin(32 w) / sin(w/2)|, max 64 * 0.1 = 6.4 at w = 0     -> 20 log10(6.4) = +16.124 dB (log10 6.4 = 0.80618)
//     {1.5, -1.5}           H(w) = 1.5 (1 - e^-jw), |H| = 3 |sin(w/2)|, max 3 at w = pi (bin N/2)  -> 20 log10(3) = +9.542 dB (log10 3 = 0.47712)
//     all-zero              |H| = 0 everywhere                                                -> -infinity
//     stereo {0.5,0 | 0.9,0.9}: left a 0.5 Dirac = -6.021 dB, right {0.9,0.9} = +5.105 dB -> the figure is the maximum, +5.105 dB, neither the sum, the mean nor the first channel's.
// TA2 (user-observable): the Peak gain row on the convolver card and the DSP screen states the room's true loudest gain at any frequency, not the loudest single sample of its file.
// TA3 (semantics): hand-figured known kernels; the native function's contract (fir_synthesis.h); a readout: the return is a figure and a flag.
TEST(StatedRoomPeak, KnownKernelsReadTheirHandFiguredPeak) {
    using stated_room::RoomPeakDb;
    EXPECT_NEAR(RoomPeakDb({1.0f, 0.0f, 0.0f, 0.0f}, 4, 1), 0.0, 1e-4);
    EXPECT_NEAR(RoomPeakDb({0.9f, 0.9f}, 2, 1), 5.105, 1e-3);
    EXPECT_NEAR(RoomPeakDb({0.9f, 0.9f}, 2, 1), 20.0 * std::log10(1.8), 1e-5);
    EXPECT_NEAR(RoomPeakDb(std::vector<float>(64, 0.1f), 64, 1), 16.124, 1e-3);
    EXPECT_NEAR(RoomPeakDb(std::vector<float>(64, 0.1f), 64, 1), 20.0 * std::log10(6.4), 1e-5);
    EXPECT_NEAR(RoomPeakDb({1.5f, -1.5f}, 2, 1), 9.542, 1e-3);
    EXPECT_NEAR(RoomPeakDb({1.5f, -1.5f}, 2, 1), 20.0 * std::log10(3.0), 1e-5);

    double zero_db = 0.0;
    const std::vector<float> zeros(64, 0.0f);
    ASSERT_TRUE(compute_kernel_peak_gain_db(zeros.data(), 64, 1, &zero_db)) << "an all-zero kernel is a valid measurement";
    EXPECT_TRUE(std::isinf(zero_db) && zero_db < 0.0) << "an all-zero kernel reads -infinity, got " << zero_db;
    const std::vector<float> zeros_st(128, 0.0f);
    ASSERT_TRUE(compute_kernel_peak_gain_db(zeros_st.data(), 64, 2, &zero_db));
    EXPECT_TRUE(std::isinf(zero_db) && zero_db < 0.0) << "an all-zero stereo kernel reads -infinity";

    // Stereo, interleaved L R L R. The louder channel decides, whichever side it is on.
    EXPECT_NEAR(RoomPeakDb({0.5f, 0.9f, 0.0f, 0.9f}, 2, 2), 5.105, 1e-3) << "right channel {0.9, 0.9} is louder than left {0.5, 0}";
    EXPECT_NEAR(RoomPeakDb({0.9f, 0.5f, 0.9f, 0.0f}, 2, 2), 5.105, 1e-3) << "left channel {0.9, 0.9} is louder than right {0.5, 0}";
    EXPECT_NEAR(RoomPeakDb({0.9f, 0.0f, 0.9f, 0.0f}, 2, 2), 5.105, 1e-3) << "a silent channel (-inf) never hides the other";
    EXPECT_NEAR(RoomPeakDb({0.5f, 0.0f, 0.0f, 0.0f}, 2, 2), -6.021, 1e-3) << "left a 0.5 Dirac (-6.021 dB), right silent";

    // The double overload: same figures.
    double d = 0.0;
    const double h09[2] = {0.9, 0.9};
    ASSERT_TRUE(compute_kernel_peak_gain_db(h09, 2, 1, &d));
    EXPECT_NEAR(d, 20.0 * std::log10(1.8), 1e-9);
    const std::vector<double> tenth(64, 0.1);
    ASSERT_TRUE(compute_kernel_peak_gain_db(tenth.data(), 64, 1, &d));
    EXPECT_NEAR(d, 20.0 * std::log10(6.4), 1e-9);
    const double nyq[2] = {1.5, -1.5};
    ASSERT_TRUE(compute_kernel_peak_gain_db(nyq, 2, 1, &d));
    EXPECT_NEAR(d, 20.0 * std::log10(3.0), 1e-9);

    // Invalid arguments: false, *out_db untouched.
    double keep = 7.25;
    const float one[1] = {1.0f};
    EXPECT_FALSE(compute_kernel_peak_gain_db(static_cast<const float*>(nullptr), 1, 1, &keep));
    EXPECT_FALSE(compute_kernel_peak_gain_db(one, 0, 1, &keep));
    EXPECT_FALSE(compute_kernel_peak_gain_db(one, 1, 3, &keep));
    const float bad[2] = {1.0f, std::numeric_limits<float>::quiet_NaN()};
    EXPECT_FALSE(compute_kernel_peak_gain_db(bad, 2, 1, &keep));
    EXPECT_EQ(keep, 7.25) << "a refused measurement writes nothing";
}

// TA1 (what tested): [native] BETWEEN-BIN: 1,024-frame sinusoids whose line sits a fraction of a bin OFF the kernel's own (unpadded) grid. For each case: (1) the measured figure is within 0.1 dB of a 16x-padded reference computed here in
//   double by a direct DFT (no FFT, independent of RealFft); (2) it equals the 8x-padded direct DFT to 1e-6 dB (so the padding IS 8x: this pins the length, not only the tolerance); (3) POSITIVE CONTROL, the same reference at the lower padding
//   the case is named for reads more than 0.1 dB low, so that padding would FAIL (1), and its loss matches the hand figure; (4) the EQ's compute_fir_peak_db (unpadded, untouched) equals the 1x direct DFT to 1e-6 dB.
//   Hand figures (the line-offset response of the window: rectangular sinc(d) = sin(pi d)/(pi d); Hann sinc(d) / (1 - d^2); d in bins from the nearest grid point; loss = 20 log10 of it):
//     Hann, d = 0.25 (2x padding: grid points 0 and 0.5 bins away, the line is 0.25 from each):  sinc(0.25) = 0.9003, / (1 - 0.0625) = 0.9603  -> -0.351 dB at 2x
//     rectangular, d = 0.25 (2x padding):                                                           sinc(0.25) = 0.9003                          -> -0.911 dB at 2x  (the "about -0.9 dB" figure is the rectangular one; the Hann line loses -0.35 dB there, still > 0.1)
//     rectangular, d = 0.125 (4x padding: grid spacing 0.25 bins):                                  sinc(0.125) = 0.9745                         -> -0.224 dB at 4x
//     rectangular, d = 0.0625 (8x padding: grid spacing 0.125 bins; this is the WORST case of 8x):   sinc(0.0625) = 0.9936                         -> -0.056 dB at 8x (the 0.056 dB worst between-bin under-read)
//   The 8x grid also contains the 0.25 and 0.125 offsets exactly, so the first three cases read true at 8x; they discriminate the LOWER paddings. The fourth case is the 8x worst case.
// TA2 (user-observable): a room with a sharp resonance between two grid bins is stated at its true height, not a fraction of a dB low.
// TA3 (semantics): this test discriminates the padding (the known-kernel test's kernels all peak on a bin); the 8x padding clause; the EQ's measurement is a separate, unpadded function.
TEST(StatedRoomPeak, BetweenBinPeakReadsWithinTenthOfADbOfA16xReferenceAndFailsAtLowerPadding) {
    using stated_room::DftPeakDb;
    using stated_room::RoomPeakDb;
    using stated_room::Sinusoid;
    struct Case { const char* name; bool hann; double offset; int lowerPad; double handLossDb; double handTol; };
    const Case cases[] = {
        {"Hann, quarter-bin", true, 0.25, 2, -0.351, 0.03},
        {"rectangular, quarter-bin", false, 0.25, 2, -0.911, 0.05},
        {"rectangular, eighth-bin", false, 0.125, 4, -0.224, 0.05},
        {"rectangular, sixteenth-bin (the 8x worst case)", false, 0.0625, 0, -0.056, 0.03},
    };
    const size_t L = 1024;
    const int k0 = 100;
    for (const Case& c : cases) {
        SCOPED_TRACE(c.name);
        const std::vector<float> h = Sinusoid(L, k0, c.offset, c.hann);
        const double measured = RoomPeakDb(h, L, 1);
        const double ref16 = DftPeakDb(h, 16, k0 - 8, k0 + 8);
        const double ref8 = DftPeakDb(h, 8, k0 - 8, k0 + 8);
        EXPECT_NEAR(measured, ref16, 0.1) << "measured " << measured << " vs the 16x reference " << ref16;
        EXPECT_NEAR(measured, ref8, 1e-6) << "the figure is the 8x-padded spectrum's maximum";
        if (c.lowerPad > 0) {
            const double low = DftPeakDb(h, c.lowerPad, k0 - 8, k0 + 8);
            EXPECT_GT(ref16 - low, 0.1) << "positive control: " << c.lowerPad << "x padding reads " << (low - ref16) << " dB, outside the 0.1 dB window, so it would fail this test";
            EXPECT_NEAR(low - ref16, c.handLossDb, c.handTol) << "the lower padding's loss matches the hand figure";
        } else {
            EXPECT_NEAR(measured - ref16, c.handLossDb, c.handTol) << "the 8x worst-case under-read matches the hand figure";
        }
        // The EQ's peak function reads the kernel's own (unpadded) grid.
        const std::vector<double> hd(h.begin(), h.end());
        EXPECT_NEAR(compute_fir_peak_db(hd.data(), hd.size()), DftPeakDb(h, 1, k0 - 8, k0 + 8), 1e-6) << "compute_fir_peak_db is the 1x grid, unchanged";
    }
}

// TA1 (what tested): [native] ONE FIGURE: convolver_create (float entry) and convolver_create_double publish, as convolver_get_peak_ir_gain_db, the same dB figure as compute_kernel_peak_gain_db for the same taps: mono 64 x 0.1 (+16.124 dB by hand, see
//   above), stereo {0.5,0 | 0.9,0.9} (+5.105 dB), the Nyquist kernel {1.5, -1.5} (+9.542 dB), and an all-zero kernel (-infinity). The 64 x 0.1 kernel's TAP peak is 0.1 = -20 dB: the figure must be +16.124, never the tap-peak scan's -20 (what a scan of the raw tap peak
//   would read). The figure is a float cast of the double.
// TA2 (user-observable): the card's Peak gain row and the DSP screen's number come from one function and one figure.
// TA3 (semantics): measured at create, in the failure block; one function; a readout: the unit still creates for every finite kernel.
TEST(StatedRoomPeak, ConvolverPublishesTheMeasuredFigureNotTheTapPeak) {
    using stated_room::RoomPeakDb;
    struct K { const char* name; std::vector<float> taps; int frames; int ch; };
    const K kernels[] = {
        {"64 x 0.1 mono", std::vector<float>(64, 0.1f), 64, 1},
        {"stereo {0.5,0|0.9,0.9}", {0.5f, 0.9f, 0.0f, 0.9f}, 2, 2},
        {"Nyquist {1.5,-1.5}", {1.5f, -1.5f}, 2, 1},
    };
    for (const K& k : kernels) {
        SCOPED_TRACE(k.name);
        const double want = RoomPeakDb(k.taps, static_cast<size_t>(k.frames), k.ch);
        ConvolverState* f = convolver_create(48000, 2, 256, k.taps.data(), k.frames, k.ch);
        ASSERT_NE(f, nullptr);
        EXPECT_EQ(convolver_get_peak_ir_gain_db(f), static_cast<float>(want)) << "float entry";
        convolver_destroy(f);
        const std::vector<double> dtaps(k.taps.begin(), k.taps.end());
        ConvolverState* d = convolver_create_double(48000, 2, 256, dtaps.data(), k.frames, k.ch);
        ASSERT_NE(d, nullptr);
        EXPECT_EQ(convolver_get_peak_ir_gain_db(d), static_cast<float>(want)) << "double entry";
        convolver_destroy(d);
    }
    const std::vector<float> tenth(64, 0.1f);
    ConvolverState* c = convolver_create(48000, 1, 256, tenth.data(), 64, 1);
    ASSERT_NE(c, nullptr);
    EXPECT_NEAR(convolver_get_peak_ir_gain_db(c), 16.124f, 1e-3f);
    EXPECT_GT(convolver_get_peak_ir_gain_db(c), 0.0f) << "not the tap peak (-20 dB)";
    convolver_destroy(c);
    const std::vector<float> zero(64, 0.0f);
    ConvolverState* z = convolver_create(48000, 1, 256, zero.data(), 64, 1);
    ASSERT_NE(z, nullptr);
    EXPECT_TRUE(std::isinf(convolver_get_peak_ir_gain_db(z)) && convolver_get_peak_ir_gain_db(z) < 0.0f) << "all-zero stays -infinity";
    convolver_destroy(z);
}

// TA1 (what tested): [native] THE BOUND. compute_kernel_peak_gain_db refuses frames above resampler_fft::kMaxSize / 8 (= 131,072: its 8x padding would pass kMaxSize), for the float and the double entry, and a refusal leaves *out_db exactly as it was.
//   The boundary itself (131,072 mono) and the largest legal room (131,072 frames, STEREO: the room's ceiling at every rate up to 384 kHz, kConvolverMaxRoomTaps) both succeed with a finite figure.
// TA2 (user-observable): an over-long kernel yields no readout rather than a wrong or a crashing one; the largest loadable room still reads.
// TA3 (semantics): over-limit refusal; a figure and a flag, nothing driven.
TEST(StatedRoomPeak, FramesAboveTheBoundAreRefusedAndLeaveTheOutputUntouchedWhileFullLengthSucceeds) {
    const size_t bound = static_cast<size_t>(voxmachina::resampler_fft::kMaxSize) / 8u;
    ASSERT_EQ(bound, 131072u);

    double keep = 7.25;
    const std::vector<float> over(bound + 1, 0.001f);
    EXPECT_FALSE(compute_kernel_peak_gain_db(over.data(), bound + 1, 1, &keep)) << "float, mono, one frame over";
    EXPECT_EQ(keep, 7.25) << "a refused measurement writes nothing";
    const std::vector<float> over_st((bound + 1) * 2, 0.001f);
    EXPECT_FALSE(compute_kernel_peak_gain_db(over_st.data(), bound + 1, 2, &keep)) << "float, stereo";
    EXPECT_EQ(keep, 7.25);
    const std::vector<double> over_d(bound + 1, 0.001);
    EXPECT_FALSE(compute_kernel_peak_gain_db(over_d.data(), bound + 1, 1, &keep)) << "double entry";
    EXPECT_EQ(keep, 7.25);

    // The boundary: 131,072 frames pads to exactly kMaxSize and is admitted. A constant kernel of 0.001 has H(0) = 131.072.
    double edge = 0.0;
    const std::vector<float> at_bound(bound, 0.001f);
    ASSERT_TRUE(compute_kernel_peak_gain_db(at_bound.data(), bound, 1, &edge)) << "frames == kMaxSize/8 is within the bound";
    EXPECT_NEAR(edge, 20.0 * std::log10(131.072), 1e-3);

    // The largest legal room: 131,072 frames, stereo, a decaying pseudo-noise.
    const size_t frames = 131072;
    std::vector<float> room(frames * 2);
    uint32_t seed = 12345u;
    for (size_t n = 0; n < frames; ++n) {
        const float env = std::exp(-static_cast<float>(n) / 12000.0f);
        for (size_t c = 0; c < 2; ++c) {
            seed = seed * 1664525u + 1013904223u;
            room[n * 2 + c] = env * (static_cast<float>(seed >> 8) / 8388608.0f - 1.0f) * 0.5f;
        }
    }
    double full = 7.25;
    ASSERT_TRUE(compute_kernel_peak_gain_db(room.data(), frames, 2, &full)) << "a 131,072-frame stereo kernel succeeds";
    EXPECT_TRUE(std::isfinite(full)) << "figure " << full;
    EXPECT_NE(full, 7.25) << "a successful measurement writes the figure";
}

// ======================================================================================================================================
// The peak's frequency. NATIVE (host gtest).
// compute_kernel_peak_gain_db(taps, frames, channels, &db, &fraction): the dB stays the true maximum of |H|; the fraction is the LOWEST bin, over both channels,
// whose magnitude is within a relative 1e-9 of that maximum, as k/n of the padded transform (n = max(1024, nextpow2(8 * frames))): DC is 0, Nyquist exactly 0.5. An all-zero kernel has no frequency: NaN.
// Every expected figure below is a hand figure; the one cross-check against a computed reference is a direct double DFT written here (stated_room_hz::DftPeakBin), independent of RealFft.
// ======================================================================================================================================
namespace stated_room_hz {

struct Measured { bool ok; double db; double fraction; };

Measured Measure(const std::vector<float>& taps, size_t frames, int channels) {
    Measured m{false, 123456.0, 654321.0};
    m.ok = compute_kernel_peak_gain_db(taps.data(), frames, channels, &m.db, &m.fraction);
    return m;
}

// The bin of the (size x pad)-point grid with the largest |H| among the bins [loBin x pad, hiBin x pad], by a direct double DFT of ONE channel. Independent of RealFft.
long long DftPeakBin(const std::vector<float>& h, int pad, int loBin, int hiBin) {
    const long long n_total = static_cast<long long>(h.size()) * pad;
    const double two_pi = 6.283185307179586476925286766559;
    double best = -1.0;
    long long best_m = -1;
    for (long long m = static_cast<long long>(loBin) * pad; m <= static_cast<long long>(hiBin) * pad; ++m) {
        double re = 0.0, im = 0.0;
        for (size_t n = 0; n < h.size(); ++n) {
            const double ang = two_pi * static_cast<double>((m * static_cast<long long>(n)) % n_total) / static_cast<double>(n_total);
            re += static_cast<double>(h[n]) * std::cos(ang);
            im -= static_cast<double>(h[n]) * std::sin(ang);
        }
        const double mag2 = re * re + im * im;
        if (mag2 > best) { best = mag2; best_m = m; }
    }
    return best_m;
}

// Two mono kernels of equal length as one interleaved stereo kernel (L R L R ...).
std::vector<float> Interleave(const std::vector<float>& left, const std::vector<float>& right) {
    std::vector<float> v(left.size() * 2);
    for (size_t i = 0; i < left.size(); ++i) { v[2 * i] = left[i]; v[2 * i + 1] = right[i]; }
    return v;
}

std::vector<float> Scaled(std::vector<float> v, float g) {
    for (float& x : v) x *= g;
    return v;
}

}  // namespace stated_room_hz

// TA1 (what tested): [native] FLAT AND EDGE KERNELS READ THEIR HAND FREQUENCY. (a) A constant kernel, 64 x 0.1 (the DC oracle of KnownKernelsReadTheirHandFiguredPeak, |H| = 0.1 |sin(32 w) / sin(w/2)|, max 6.4 at w = 0): fraction 0 exactly.
//   (b) A scaled Dirac {0.5, 0, 0, 0}: |H| = 0.5 at EVERY frequency, so the response is flat and the gain is reached at DC: fraction 0 (the lowest-bin tolerance rule; a strict ">" would keep whichever bin the FFT's rounding favoured).
//   (c) A pure delay, 1.0 at tap 37 of 1,024 frames: |H| = 1 at every frequency (a delay only turns the phase): fraction 0. (d) A STEREO flat kernel, left a 0.5 Dirac and right a 0.5 Dirac delayed by 5 taps: flat in both channels: 0.
//   (e) The Nyquist kernel {1.5, -1.5} (|H| = 3 |sin(w/2)|, max 3 at w = pi): n = 1,024 for 2 frames (max(1024, nextpow2(16))), Nyquist is bin 512: 512 / 1024 = 0.5 exactly. (f) {1.0, -0.001}: |H| = |1 - 0.001 e^-jw|, max
//   1.001 at w = pi, min 0.999 at DC (a relative gap of 2e-3, far above the 1e-9 tolerance): so the rule does NOT force 0 on a response that is not flat: fraction 0.5, and 20 log10(1.001) = +0.00868 dB (log10 1.001 = 0.00043408). (g) The mirror, {1.0, +0.001}: max at DC: 0.
//   (h) The double overload gives the same fractions for a scaled Dirac, the Nyquist kernel and the constant kernel. (i) The DC oracle at the room's top length, 131,072 x 0.001 (n = 1,048,576; |H(0)| = 131.072, 20 log10 = 42.350 dB): fraction 0 (the tolerance rule holds at the largest transform).
// TA2 (user-observable): a flat or low-pass room reads 0 Hz, a true statement (its gain is reached at DC), never an arbitrary bin the arithmetic happened to favour; a room whose gain peaks at the top reads Nyquist.
// TA3 (semantics): the lowest-bin tolerance rule; one frequency, from the measurement of the dB.
TEST(StatedRoomPeakFrequency, FlatAndEdgeKernelsReadTheirHandFrequency) {
    using stated_room_hz::Measure;
    {
        const auto m = Measure(std::vector<float>(64, 0.1f), 64, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, 16.124, 1e-3) << "the DC oracle's dB is unchanged";
        EXPECT_EQ(m.fraction, 0.0) << "a constant kernel peaks at DC";
    }
    {
        const auto m = Measure({0.5f, 0.0f, 0.0f, 0.0f}, 4, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, -6.021, 1e-3) << "20 log10(0.5)";
        EXPECT_EQ(m.fraction, 0.0) << "a scaled Dirac is flat: its gain is reached at 0 Hz";
    }
    {
        std::vector<float> delay(1024, 0.0f);
        delay[37] = 1.0f;
        const auto m = Measure(delay, 1024, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, 0.0, 1e-6) << "|H| = 1 everywhere";
        EXPECT_EQ(m.fraction, 0.0) << "a pure delay is flat: 0 Hz under the tolerance rule";
    }
    {
        std::vector<float> l(256, 0.0f), r(256, 0.0f);
        l[0] = 0.5f;
        r[5] = 0.5f;
        const auto m = Measure(stated_room_hz::Interleave(l, r), 256, 2);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, -6.021, 1e-3);
        EXPECT_EQ(m.fraction, 0.0) << "a flat stereo kernel reads 0";
    }
    {
        const auto m = Measure({1.5f, -1.5f}, 2, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, 9.542, 1e-3);
        EXPECT_EQ(m.fraction, 0.5) << "Nyquist is exactly bin 512 of 1,024";
    }
    {
        const auto m = Measure({1.0f, -0.001f}, 2, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, 0.00868, 1e-4) << "20 log10(1.001)";
        EXPECT_EQ(m.fraction, 0.5) << "a response 2e-3 higher at Nyquist than at DC is not flat: the peak is at Nyquist";
    }
    {
        const auto m = Measure({1.0f, 0.001f}, 2, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_EQ(m.fraction, 0.0) << "the mirror: 1.001 at DC, 0.999 at Nyquist";
    }
    {
        double db = 0.0, fraction = 7.0;
        const double dirac[4] = {0.5, 0.0, 0.0, 0.0};
        ASSERT_TRUE(compute_kernel_peak_gain_db(dirac, 4, 1, &db, &fraction));
        EXPECT_EQ(fraction, 0.0) << "double overload, flat";
        fraction = 7.0;
        const double nyq[2] = {1.5, -1.5};
        ASSERT_TRUE(compute_kernel_peak_gain_db(nyq, 2, 1, &db, &fraction));
        EXPECT_EQ(fraction, 0.5) << "double overload, Nyquist";
        fraction = 7.0;
        const std::vector<double> tenth(64, 0.1);
        ASSERT_TRUE(compute_kernel_peak_gain_db(tenth.data(), 64, 1, &db, &fraction));
        EXPECT_EQ(fraction, 0.0) << "double overload, constant";
    }
    {
        const std::vector<float> top(131072, 0.001f);
        const auto m = Measure(top, 131072, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.db, 42.350, 1e-3);
        EXPECT_EQ(m.fraction, 0.0) << "the tolerance rule holds at the largest transform";
    }
}

// TA1 (what tested): [native] A PEAKED KERNEL READS ITS FREQUENCY WITHIN HALF A PADDED BIN. Hann-windowed sinusoids (stated_room::Sinusoid, amplitude 0.5, so |H| at the line is amplitude x L / 4 = 128 for L = 1,024), well clear of DC and Nyquist.
//   (a) L = 1,024, 100.3 cycles per kernel. n = max(1024, nextpow2(8 x 1024)) = 8,192, so the padded grid is 1/8 cycle: 100.3 = 100 + 2.4/8, the nearest grid point is 100.25 (0.05 cycle off; the next, 100.375, is 0.075 off), bin 800 + 2 = 802.
//   fraction = 802 / 8,192 = 0.097900390625 (dyadic, exact); the true line is 100.3 / 1,024 = 0.0979492; their difference 4.88e-5 is under the half padded bin 0.5 / 8,192 = 6.10e-5. At 48 kHz the bin is 802 x 48,000 / 8,192 = 4,699.21875 Hz (the line is
//   4,701.5625 Hz, 2.34 Hz off, under the half bin 2.93 Hz). An independent direct DFT on the same 8x grid (stated_room_hz::DftPeakBin over cycles 90..110) names the same bin, 802.
//   (b) L = 1,000 (not a power of two), 100 cycles (f = 0.1 of the rate): n = nextpow2(8,000) = 8,192 again; the line sits at 0.1 x 8,192 = 819.2 padded bins; the nearest is 819 (0.2 off, the next is 0.8 off): fraction 819 / 8,192 = 0.0999755859375, within the
//   half padded bin of the true 0.1 (|0.1 - 819/8192| = 2.4e-5 < 6.10e-5).
//   (c) L = 1,024, 400.25 cycles (on the 8x grid exactly: 400.25 x 8 = 3,202): fraction 3,202 / 8,192 = 0.390869140625 (= 400.25 / 1,024, exact).
// TA2 (user-observable): a room with a resonance at about 4.7 kHz states 4.7 kHz, to the grid the dB was measured on.
// TA3 (semantics): the frequency is the grid bin of the same maximum as the dB; the 8x padding clause.
TEST(StatedRoomPeakFrequency, APeakedKernelReadsItsFrequencyWithinHalfAPaddedBin) {
    using stated_room::Sinusoid;
    using stated_room_hz::DftPeakBin;
    using stated_room_hz::Measure;
    {
        const std::vector<float> h = Sinusoid(1024, 100, 0.3, true);
        const auto m = Measure(h, 1024, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_NEAR(m.fraction, 100.3 / 1024.0, 0.5 / 8192.0) << "within half a padded bin of the true line";
        EXPECT_EQ(m.fraction, 802.0 / 8192.0) << "the pinned bin: 802 of 8,192";
        EXPECT_EQ(DftPeakBin(h, 8, 90, 110), 802) << "an independent direct DFT names the same bin";
        EXPECT_NEAR(m.fraction * 48000.0, 4699.21875, 1e-3) << "the Hz at 48 kHz";
    }
    {
        const std::vector<float> h = Sinusoid(1000, 100, 0.0, true);
        const auto m = Measure(h, 1000, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_EQ(m.fraction, 819.0 / 8192.0) << "a 1,000-frame kernel pads to 8,192; its line, 819.2 padded bins up, reads bin 819";
        EXPECT_NEAR(m.fraction, 0.1, 0.5 / 8192.0);
    }
    {
        const std::vector<float> h = Sinusoid(1024, 400, 0.25, true);
        const auto m = Measure(h, 1024, 1);
        ASSERT_TRUE(m.ok);
        EXPECT_EQ(m.fraction, 3202.0 / 8192.0);
        EXPECT_EQ(m.fraction, 400.25 / 1024.0) << "400.25 cycles per 1,024 frames, exactly on the grid";
    }
}

// TA1 (what tested): [native] A STEREO KERNEL WITH DIFFERENT CHANNEL PEAKS READS THE LOUDER CHANNEL'S FREQUENCY, whichever side it is on. Quiet: a Hann sinusoid, 100.25 cycles per 1,024 frames, amplitude 0.5 (|H| = 0.5 x 1,024 / 4 = 128 at the line).
//   Loud: a Hann sinusoid at 200.25 cycles, amplitude 0.9 (the same shape scaled by 1.8: |H| = 0.9 x 1,024 / 4 = 230.4). n = 8,192; 200.25 x 8 = 1,602: fraction 1,602 / 8,192 = 0.195556640625 (= 801 / 4,096, exact); the quiet line is 100.25 x 8 = bin 802.
//   With the loud one on the right the figure is 1,602 / 8,192 and NOT the lower, quieter left channel's 802 / 8,192 (a "lowest bin over all channels" without the tolerance gate would read the left). With the channels swapped the figure is the same:
//   the louder channel decides, whichever side it is on. The dB is the louder channel's: 20 log10(230.4) = 47.25 dB (log10 230.4 = 2.36248), to 0.05 dB. A third case: the quiet line left, right SILENT: the figure is the left's, 802 / 8,192 (a silent channel never hides the other).
// TA2 (user-observable): the stereo room's stated frequency is the frequency of the channel whose gain the card states.
// TA3 (semantics): on a stereo kernel the frequency is the louder channel's, as the dB already is.
TEST(StatedRoomPeakFrequency, AStereoKernelReadsTheLouderChannelsFrequency) {
    using stated_room::Sinusoid;
    using stated_room_hz::Interleave;
    using stated_room_hz::Measure;
    using stated_room_hz::Scaled;
    const std::vector<float> quiet = Sinusoid(1024, 100, 0.25, true);
    const std::vector<float> loud = Scaled(Sinusoid(1024, 200, 0.25, true), 1.8f);
    const auto rightLoud = Measure(Interleave(quiet, loud), 1024, 2);
    ASSERT_TRUE(rightLoud.ok);
    EXPECT_EQ(rightLoud.fraction, 1602.0 / 8192.0) << "the louder RIGHT channel's frequency, not the quieter left's 802 / 8192";
    EXPECT_NEAR(rightLoud.db, 47.25, 0.05) << "the dB is the louder channel's";
    const auto leftLoud = Measure(Interleave(loud, quiet), 1024, 2);
    ASSERT_TRUE(leftLoud.ok);
    EXPECT_EQ(leftLoud.fraction, 1602.0 / 8192.0) << "the louder LEFT channel's frequency";
    EXPECT_EQ(leftLoud.db, rightLoud.db) << "swapping the channels changes neither figure";
    const auto rightSilent = Measure(Interleave(quiet, std::vector<float>(1024, 0.0f)), 1024, 2);
    ASSERT_TRUE(rightSilent.ok);
    EXPECT_EQ(rightSilent.fraction, 802.0 / 8192.0) << "a silent channel never hides the other";
}

// TA1 (what tested): [native] AN ALL-ZERO KERNEL HAS NO FREQUENCY, AND A REFUSAL WRITES NONE. Mono 64 zeros and stereo 64 x 2 zeros: compute_kernel_peak_gain_db succeeds, the dB is -infinity and the fraction is NaN (not 0, not a bin). A refusal
//   (null taps, 0 frames, 3 channels, a NaN tap, 131,073 frames, a null out_fraction) returns false and leaves BOTH outputs exactly as they were (7.25 and 9.5).
// TA2 (user-observable): a silent room states no frequency (the card omits the row, the DSP screen says "silent"); a refused measurement states nothing.
// TA3 (semantics): all-zero -> NaN; a figure and a flag.
TEST(StatedRoomPeakFrequency, AnAllZeroKernelHasNoFrequencyAndARefusalWritesNone) {
    using stated_room_hz::Measure;
    const auto mono = Measure(std::vector<float>(64, 0.0f), 64, 1);
    ASSERT_TRUE(mono.ok);
    EXPECT_TRUE(std::isinf(mono.db) && mono.db < 0.0);
    EXPECT_TRUE(std::isnan(mono.fraction)) << "silent: no frequency, got " << mono.fraction;
    const auto stereo = Measure(std::vector<float>(128, 0.0f), 64, 2);
    ASSERT_TRUE(stereo.ok);
    EXPECT_TRUE(std::isinf(stereo.db) && stereo.db < 0.0);
    EXPECT_TRUE(std::isnan(stereo.fraction));

    double keepDb = 7.25, keepFr = 9.5;
    const float one[1] = {1.0f};
    EXPECT_FALSE(compute_kernel_peak_gain_db(static_cast<const float*>(nullptr), 1, 1, &keepDb, &keepFr));
    EXPECT_FALSE(compute_kernel_peak_gain_db(one, 0, 1, &keepDb, &keepFr));
    EXPECT_FALSE(compute_kernel_peak_gain_db(one, 1, 3, &keepDb, &keepFr));
    const float bad[2] = {1.0f, std::numeric_limits<float>::quiet_NaN()};
    EXPECT_FALSE(compute_kernel_peak_gain_db(bad, 2, 1, &keepDb, &keepFr));
    const std::vector<float> over(131073, 0.001f);
    EXPECT_FALSE(compute_kernel_peak_gain_db(over.data(), over.size(), 1, &keepDb, &keepFr));
    EXPECT_FALSE(compute_kernel_peak_gain_db(one, 1, 1, &keepDb, static_cast<double*>(nullptr)));
    EXPECT_EQ(keepDb, 7.25) << "a refused measurement writes no dB";
    EXPECT_EQ(keepFr, 9.5) << "a refused measurement writes no frequency";
}

// TA1 (what tested): [native] ONE MEASUREMENT: the handle publishes the SAME fraction the measure returns, for convolver_create, _double, convolver_create_room and _double. Kernels: constant 64 x 0.1 (0), the Nyquist {1.5, -1.5} (0.5 exactly),
//   the Hann sinusoid of 100.3 cycles per 1,024 (802 / 8,192 = 0.097900390625, float-exact), the stereo {quiet 100.25 | loud 200.25} (1,602 / 8,192 = 0.195556640625), and an all-zero kernel (NaN). A null state reads NaN. The handle's value is the float cast of
//   the measure's double, so for these dyadic hand fractions the equality is exact; the dB beside it is the same measurement's.
// TA2 (user-observable): the card (which multiplies the handle's fraction by the session rate) and the DSP screen (which multiplies the measure's) state one frequency for one room.
// TA3 (semantics): native carriers: ConvKernel.peak_ir_frequency_fraction is written in the same set_room_peak_gain overwrite as the dB.
TEST(StatedRoomPeakFrequency, TheHandlePublishesTheSameFractionAsTheMeasure) {
    using stated_room::Sinusoid;
    using stated_room_hz::Interleave;
    using stated_room_hz::Measure;
    using stated_room_hz::Scaled;
    struct K { const char* name; std::vector<float> taps; int frames; int ch; double hand; };
    const std::vector<float> quiet = Sinusoid(1024, 100, 0.25, true);
    const std::vector<float> loud = Scaled(Sinusoid(1024, 200, 0.25, true), 1.8f);
    const K kernels[] = {
        {"64 x 0.1 mono", std::vector<float>(64, 0.1f), 64, 1, 0.0},
        {"Nyquist {1.5,-1.5}", {1.5f, -1.5f}, 2, 1, 0.5},
        {"Hann 100.3 cycles", Sinusoid(1024, 100, 0.3, true), 1024, 1, 802.0 / 8192.0},
        {"stereo quiet 100.25 | loud 200.25", Interleave(quiet, loud), 1024, 2, 1602.0 / 8192.0},
    };
    for (const K& k : kernels) {
        SCOPED_TRACE(k.name);
        const auto m = Measure(k.taps, static_cast<size_t>(k.frames), k.ch);
        ASSERT_TRUE(m.ok);
        EXPECT_EQ(m.fraction, k.hand) << "the measure's own hand fraction";
        const std::vector<double> dtaps(k.taps.begin(), k.taps.end());
        ConvolverState* handles[4] = {
            convolver_create(48000, 2, 256, k.taps.data(), k.frames, k.ch),
            convolver_create_double(48000, 2, 256, dtaps.data(), k.frames, k.ch),
            convolver_create_room(48000, 2, 256, k.taps.data(), k.frames, k.ch),
            convolver_create_room_double(48000, 2, 256, dtaps.data(), k.frames, k.ch),
        };
        const char* names[4] = {"convolver_create", "convolver_create_double", "convolver_create_room", "convolver_create_room_double"};
        for (int i = 0; i < 4; ++i) {
            ASSERT_NE(handles[i], nullptr) << names[i];
            EXPECT_EQ(convolver_get_peak_ir_frequency_fraction(handles[i]), static_cast<float>(m.fraction)) << names[i];
            EXPECT_EQ(convolver_get_peak_ir_gain_db(handles[i]), static_cast<float>(m.db)) << names[i] << ": the dB beside it is the same measurement's";
            convolver_destroy(handles[i]);
        }
    }
    const std::vector<float> zero(64, 0.0f);
    ConvolverState* z = convolver_create(48000, 1, 256, zero.data(), 64, 1);
    ASSERT_NE(z, nullptr);
    EXPECT_TRUE(std::isnan(convolver_get_peak_ir_frequency_fraction(z))) << "an all-zero room has no frequency";
    convolver_destroy(z);
    EXPECT_TRUE(std::isnan(convolver_get_peak_ir_frequency_fraction(nullptr))) << "a null state reads NaN";
}

// ======================================================================================================================================
// The room's own limit and door. NATIVE (host gtest).
// The room (convolver_create_room, _double: the JNI create path of both lanes) admits up to kConvolverMaxRoomTaps = 131,072 taps and sizes its FDL to its own kernel;
// the EQ's constants (kConvolverMaxIrTaps, EQ_FIR_MAX_TAPS, kMaxFirTapCount, all 65,536) and the legacy entries (convolver_create, _double, convolver_prepare_kernel*,
// convolver_create_from_kernel) keep the EQ's cap.
// ======================================================================================================================================
namespace anchored_ceiling {
std::vector<float> RoomNoise(size_t frames, int channels, uint32_t seed) {
    std::vector<float> v(frames * static_cast<size_t>(channels));
    for (size_t n = 0; n < frames; ++n) {
        const float env = std::exp(-static_cast<float>(n) / 9000.0f);
        for (int c = 0; c < channels; ++c) {
            seed = seed * 1664525u + 1013904223u;
            v[n * static_cast<size_t>(channels) + static_cast<size_t>(c)] = env * (static_cast<float>(seed >> 8) / 8388608.0f - 1.0f) * 0.5f;
        }
    }
    return v;
}
}  // namespace anchored_ceiling

// TA1 (what tested): [native] THE ROOM'S DOOR. (a) A 131,072-tap STEREO room at block 1024 builds through convolver_create_room (float) and convolver_create_room_double: non-null, taps 131,072, partitions 128
//   (hand: seg_len = 2048 - 1024 = 1024, 131072 / 1024), its peak gain the measurer's figure for the same taps. (b) 131,073 taps is refused by both room entries. (c) The legacy entries keep
//   the EQ's cap: convolver_create and convolver_create_double refuse 65,537 and 131,072; convolver_prepare_kernel refuses 65,537. (d) The constants: kConvolverMaxIrTaps, EQ_FIR_MAX_TAPS, kMaxFirTapCount stay 65,536; the room's is 131,072.
//   (e) A room of 4,096 taps through the room door and through convolver_create gives the SAME BITS over six blocks (the FDL's size changes memory, never a figure).
// TA2 (user-observable): a room of up to 131,072 taps plays at the rates that can afford it, and no other stage's limit is raised.
// TA3 (semantics): kMaxRoomTaps is the room's own entry; kMaxIrTaps and the EQ are untouched.
TEST(AnchoredCeiling, TheRoomDoorAdmits131072TapsAndTheEqAndLegacyDoorsKeep65536) {
    static_assert(kConvolverMaxIrTaps == 65536, "the EQ's limit does not move");
    static_assert(EQ_FIR_MAX_TAPS == 65536, "the EQ's limit does not move");
    static_assert(kMaxFirTapCount == 65536, "the EQ's limit does not move");
    static_assert(kConvolverMaxRoomTaps == 131072, "the room's top");
    static_assert(static_cast<size_t>(kConvolverMaxRoomTaps) * 8u == static_cast<size_t>(voxmachina::resampler_fft::kMaxSize), "the peak measurer admits exactly the room's top");

    const int top = kConvolverMaxRoomTaps;
    const std::vector<float> room = anchored_ceiling::RoomNoise(static_cast<size_t>(top), 2, 987654321u);
    const double want = stated_room::RoomPeakDb(room, static_cast<size_t>(top), 2);
    {
        ConvolverState* f = convolver_create_room(48000, 2, 1024, room.data(), top, 2);
        ASSERT_NE(f, nullptr) << "float room entry, 131,072 taps";
        EXPECT_EQ(convolver_get_ir_taps(f), top);
        EXPECT_EQ(convolver_get_partition_count(f), 128);
        EXPECT_EQ(convolver_get_peak_ir_gain_db(f), static_cast<float>(want));
        // One process pass over a few blocks on the largest room: every output sample is finite.
        std::vector<float> x = anchored_ceiling::RoomNoise(3 * 1024, 2, 55555u);
        for (int blk = 0; blk < 3; ++blk) convolver_process(f, x.data() + static_cast<size_t>(blk) * 1024 * 2, 1024);
        bool all_finite = true;
        for (float v : x) all_finite = all_finite && std::isfinite(v);
        EXPECT_TRUE(all_finite) << "the 131,072-tap stereo room processes to finite output";
        convolver_destroy(f);
    }
    {
        const std::vector<double> droom(room.begin(), room.end());
        ConvolverState* d = convolver_create_room_double(48000, 2, 1024, droom.data(), top, 2);
        ASSERT_NE(d, nullptr) << "double room entry, 131,072 taps";
        EXPECT_EQ(convolver_get_ir_taps(d), top);
        EXPECT_EQ(convolver_get_partition_count(d), 128);
        EXPECT_EQ(convolver_get_peak_ir_gain_db(d), static_cast<float>(want));
        convolver_destroy(d);
    }
    {
        const std::vector<float> over(static_cast<size_t>(top + 1) * 2, 0.001f);
        EXPECT_EQ(convolver_create_room(48000, 2, 1024, over.data(), top + 1, 2), nullptr) << "float room entry refuses 131,073";
        const std::vector<double> dover(over.begin(), over.end());
        EXPECT_EQ(convolver_create_room_double(48000, 2, 1024, dover.data(), top + 1, 2), nullptr) << "double room entry refuses 131,073";
    }
    {
        // The legacy doors keep the EQ's cap.
        const std::vector<float> legacy_over(static_cast<size_t>(kConvolverMaxIrTaps + 1), 0.001f);
        EXPECT_EQ(convolver_create(48000, 1, 1024, legacy_over.data(), kConvolverMaxIrTaps + 1, 1), nullptr) << "convolver_create keeps 65,536";
        EXPECT_EQ(convolver_prepare_kernel(48000, 1, 1024, legacy_over.data(), kConvolverMaxIrTaps + 1, 1), nullptr) << "convolver_prepare_kernel keeps 65,536";
        const std::vector<double> dlegacy_over(legacy_over.begin(), legacy_over.end());
        EXPECT_EQ(convolver_create_double(48000, 1, 1024, dlegacy_over.data(), kConvolverMaxIrTaps + 1, 1), nullptr) << "convolver_create_double keeps 65,536";
        const std::vector<float> legacy_top(static_cast<size_t>(top), 0.001f);
        EXPECT_EQ(convolver_create(48000, 1, 1024, legacy_top.data(), top, 1), nullptr) << "convolver_create refuses 131,072";
        ConvKernel* k = convolver_prepare_kernel(48000, 1, 1024, legacy_top.data(), kConvolverMaxIrTaps, 1);
        ASSERT_NE(k, nullptr);
        EXPECT_EQ(convolver_create_from_kernel(k, top), nullptr) << "convolver_create_from_kernel keeps its 65,536 reach";
        convolver_kernel_free(k);
    }
    {
        // Same bits: the room door (FDL = its own kernel's partitions) and convolver_create (FDL = the cap) over 1-, 100- and 4,096-tap stereo rooms, at block 16 and block 1024: six 1,024-frame stretches of noise
        // processed through both, bitwise equal; and a convolver_warm_from_history of the same history through both doors, then the same continuation, bitwise equal.
        for (const int taps : {1, 100, 4096}) {
            for (const int block : {16, 1024}) {
                const std::vector<float> small = anchored_ceiling::RoomNoise(static_cast<size_t>(taps), 2, 24680u + static_cast<uint32_t>(taps));
                const std::string what = "taps " + std::to_string(taps) + " block " + std::to_string(block);
                ConvolverState* a = convolver_create_room(48000, 2, block, small.data(), taps, 2);
                ConvolverState* b = convolver_create(48000, 2, block, small.data(), taps, 2);
                ASSERT_NE(a, nullptr) << what;
                ASSERT_NE(b, nullptr) << what;
                EXPECT_EQ(convolver_get_peak_ir_gain_db(a), convolver_get_peak_ir_gain_db(b)) << what;
                const int frames = 6 * 1024;
                std::vector<float> xa = anchored_ceiling::RoomNoise(static_cast<size_t>(frames), 2, 13579u);
                std::vector<float> xb = xa;
                for (int off = 0; off < frames; off += block) {
                    convolver_process(a, xa.data() + static_cast<size_t>(off) * 2, block);
                    convolver_process(b, xb.data() + static_cast<size_t>(off) * 2, block);
                }
                EXPECT_EQ(std::memcmp(xa.data(), xb.data(), xa.size() * sizeof(float)), 0) << "the room door and the legacy door make the same bits: " << what;
                // The warm: both doors filled from the same history (the first 4,096 frames), then the next 2,048 frames through each.
                convolver_reset(a);
                convolver_reset(b);
                const std::vector<float> in = anchored_ceiling::RoomNoise(static_cast<size_t>(4096 + 2048), 2, 97531u);
                int ra = convolver_warm_from_history(a, in.data(), 4096, 1 << 20);
                int rb = convolver_warm_from_history(b, in.data(), 4096, 1 << 20);
                EXPECT_EQ(ra, 0) << what;
                EXPECT_EQ(rb, 0) << what;
                std::vector<float> ya(in.begin() + 4096 * 2, in.end());
                std::vector<float> yb = ya;
                for (int off = 0; off < 2048; off += block) {
                    convolver_process(a, ya.data() + static_cast<size_t>(off) * 2, block);
                    convolver_process(b, yb.data() + static_cast<size_t>(off) * 2, block);
                }
                EXPECT_EQ(std::memcmp(ya.data(), yb.data(), ya.size() * sizeof(float)), 0) << "the warm makes the same bits through both doors: " << what;
                convolver_destroy(a);
                convolver_destroy(b);
            }
        }
    }
}

// TA1 (what tested): [native] THE FIGURE AT THE NATIVE DOOR. A real room from convolver_create_room (mono signal, mono IR, block 1024, 48 kHz) with an IR whose LAST tap is nonzero
//   (h[0] = 1.0 and h[T-1] = 0.5; for T = 1 the lone tap h[0] = 0.5) is fed x[0] = 1.0 and x[1500] = 1.0 (the last nonzero input frame, inside the second block), in blocks of 1024 in place, then zeros. The native kernel
//   adds NO block delay (measured on the host): y[n] = x[n]*h[0] + x[n-(T-1)]*h[T-1], so the last nonzero output is the last input's image through the LAST tap, n = 1500 + (T - 1), value 0.5:
//   T = 1: 1500; T = 4,096: 5,595; T = 131,072: 132,571. "Nonzero" = |y| > 1e-3 (the FFT noise floor is far below; the smallest wanted value is 0.5). Asserted: the last such index equals the hand figure, its value is 0.5
//   within 1e-3, and no later sample exceeds the threshold. The processor's tail figure block + taps - 1 is this (taps - 1) plus the Kotlin rebuffer's one block (the output ring pre-filled with one block), pinned
//   by ConvolverTailFigureTest / RoomTailPathTest.
// TA2 (user-observable): the room's ring-out ends exactly taps - 1 frames after the last input at the kernel, including the 131,072-tap top; no tap is cut and nothing rings past it.
// TA3 (semantics): the room's tail figure is block + taps - 1 (the kernel's share of it).
TEST(AnchoredCeiling, TheRoomDoorsLastNonzeroOutputLandsTapsMinusOneAfterTheLastInput) {
    const int block = 1024;
    const int lastInput = 1500;
    for (const int taps : {1, 4096, 131072}) {
        std::vector<float> ir(static_cast<size_t>(taps), 0.0f);
        if (taps == 1) {
            ir[0] = 0.5f;
        } else {
            ir[0] = 1.0f;
            ir[static_cast<size_t>(taps) - 1] = 0.5f;
        }
        ConvolverState* room = convolver_create_room(48000, 1, block, ir.data(), taps, 1);
        ASSERT_NE(room, nullptr) << "taps " << taps;
        const long long expectedLast = static_cast<long long>(lastInput) + (taps - 1);
        const long long totalBlocks = (expectedLast + 2 * block) / block + 1;
        std::vector<float> y(static_cast<size_t>(totalBlocks) * block, 0.0f);
        y[0] = 1.0f;
        y[static_cast<size_t>(lastInput)] = 1.0f;
        for (long long b = 0; b < totalBlocks; ++b) convolver_process(room, y.data() + static_cast<size_t>(b) * block, block);
        long long last = -1;
        for (size_t n = 0; n < y.size(); ++n) {
            if (std::fabs(y[n]) > 1e-3f) last = static_cast<long long>(n);
        }
        EXPECT_EQ(last, expectedLast) << "taps " << taps << ": the last nonzero output is taps - 1 after the last input";
        ASSERT_GE(last, 0);
        EXPECT_NEAR(y[static_cast<size_t>(last)], 0.5f, 1e-3f) << "taps " << taps;
        for (size_t n = static_cast<size_t>(expectedLast) + 1; n < y.size(); ++n) {
            ASSERT_LE(std::fabs(y[n]), 1e-3f) << "taps " << taps << ": nothing nonzero after the figure, at " << n;
        }
        convolver_destroy(room);
    }
}

// TA1 (what tested): [native] THE GRAPHIC EQ'S END-OF-STREAM FIGURE, MEASURED. For graphic cells 0 (44.1 kHz), 6 (352.8 kHz)
//   and 1 (768 kHz), a real unit (MakeGraphicUnit: the cell's band table, GRAPHIC) is fed ONE impulse of 1.0 at input frame L - 1 = 2,999 (the last nonzero input; both channels), then zeros, in the cell's
//   session call size, on the double face (what the unit computes) and on the float entry (what the JNI bridge calls), through L - 1 + block + taps - 1 + 4 x block frames. Measured, never presumed:
//   (a) the latency: the first nonzero output sits exactly block (eq_get_tail_frames) frames after the impulse; (b) the response from there equals the unit's own live taps (GraphicTapsLive) x its folded pre-gain
//   (GraphicPreGain), tap for tap, to 1e-12 of the peak; (c) the live kernel has exactly eq_get_fir_taps taps and its LAST tap h[T-1] is not zero, so the true last nonzero output sits
//   block + taps - 1 after the last input, the processor-level figure (EqProcessor.tailFrames) = 4,351 / 33,023 / 66,559 at the three cells; (d) the ROUND-OFF FLOOR is measured where the exact output is
//   zero (the block between the impulse and the latency), x 100: on BOTH faces the first output above it is at +block and the LAST is at exactly +figure, and past the figure the double output never exceeds it.
//   MEASURED (host): last above round-off at +4,351 / +33,023 / +66,559 on both faces; h[T-1] x gain = -246 / -236 / -249 dB re peak; past the figure <= 8e-29. The float entry's last EXACTLY
//   nonzero frame (+4,936 / +33,352 / +66,632) is FFT round-off below 1e-28, printed for the record, not asserted.
//   TABLE-DEPENDENT, declared: where the kernel's last taps land against round-off depends on the curve. At a FIXED floor of 1e-12 of peak the last output was
//   +4,103 / +33,023 / +62,903; on the LG G8 a two-band curve (+6 dB at 1 kHz, +4 dB at 60 Hz) ended above its measured floor 346 frames short of the chain figure (its last frame 5.6e-17,
//   about -307 dB). What held in every run: the latency is one block, the response is the kernel tap for tap, nothing above round-off lies past block + taps - 1. So the figure is the
//   kernel's whole support and is never short (nothing is cut); for some curves it overstates by a few hundred to a few thousand frames, all below about -240 dB.
// TA2 (user-observable): with the graphic EQ on, a track's last note rings out through the whole EQ filter before the track ends; nothing of it is cut and nothing is appended past it.
// TA3 (semantics): the graphic EQ's processor-level tail is FIR block + the live FIR's taps - 1, checked against the native truth; no content is cut off.
TEST(AnchoredCeiling, TheGraphicEqsLastNonzeroOutputLandsBlockPlusTapsMinusOneAfterTheLastInput) {
    const int lastInput = 2999;
    for (const int c : {0, 6, 1}) {
        const ConvCell& cell = convCells()[static_cast<size_t>(c)];
        SCOPED_TRACE(cell.name);
        NativeEqState* st = MakeGraphicUnit(c);
        const int block = eq_get_tail_frames(st);
        const int taps = eq_get_fir_taps(st);
        ASSERT_EQ(block, cell.block);
        ASSERT_EQ(taps, cell.taps);
        const std::vector<double>& h = GraphicTapsLive(c);
        ASSERT_EQ(static_cast<int>(h.size()), taps) << "the live kernel's length is the tap count the processor reads";
        const double g = GraphicPreGain(c);
        const long long figure = static_cast<long long>(block) + taps - 1;
        const long long total = lastInput + 1 + figure + 4LL * block;
        std::vector<double> y(static_cast<size_t>(total) * kChannels, 0.0);
        y[static_cast<size_t>(lastInput) * kChannels] = 1.0;
        y[static_cast<size_t>(lastInput) * kChannels + 1] = 1.0;
        for (long long at = 0; at < total; at += cell.callFrames) {
            const int n = static_cast<int>(std::min<long long>(cell.callFrames, total - at));
            eq_process_double(st, y.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
        }
        eq_destroy(st);
        NativeEqState* fs = MakeGraphicUnit(c);
        std::vector<float> yf(static_cast<size_t>(total) * kChannels, 0.0f);
        yf[static_cast<size_t>(lastInput) * kChannels] = 1.0f;
        yf[static_cast<size_t>(lastInput) * kChannels + 1] = 1.0f;
        for (long long at = 0; at < total; at += cell.callFrames) {
            const int n = static_cast<int>(std::min<long long>(cell.callFrames, total - at));
            eq_process(fs, yf.data() + static_cast<size_t>(at) * kChannels, n * kChannels);
        }
        eq_destroy(fs);

        double peak = 0.0;
        for (double v : y) peak = std::max(peak, std::fabs(v));
        ASSERT_GT(peak, 0.0);
        // The ROUND-OFF FLOOR, measured where the exact output is zero: the block of frames from the impulse up to the latency (the FFT spreads round-off there).
        double noise = 0.0, noiseF = 0.0;
        for (long long n = lastInput; n < lastInput + block; ++n) {
            noise = std::max(noise, std::fabs(y[static_cast<size_t>(n) * kChannels]));
            noiseF = std::max(noiseF, static_cast<double>(std::fabs(yf[static_cast<size_t>(n) * kChannels])));
        }
        const double floor = 100.0 * noise, floorF = 100.0 * noiseF;
        long long first = -1, lastAbove = -1, firstF = -1, lastAboveF = -1, lastExactF = -1;
        for (long long n = 0; n < total; ++n) {
            const double l = std::fabs(y[static_cast<size_t>(n) * kChannels]);
            const double lf = std::fabs(static_cast<double>(yf[static_cast<size_t>(n) * kChannels]));
            if (first < 0 && l > floor) first = n;
            if (l > floor) lastAbove = n;
            if (firstF < 0 && lf > floorF) firstF = n;
            if (lf > floorF) lastAboveF = n;
            if (lf != 0.0) lastExactF = n;
        }
        EXPECT_EQ(first - lastInput, block) << "the latency is one FIR block";
        double maxErr = 0.0;
        for (int k = 0; k < taps; ++k) {
            const size_t i = static_cast<size_t>(lastInput + block + k) * kChannels;
            maxErr = std::max(maxErr, std::fabs(y[i] - g * h[static_cast<size_t>(k)]));
            maxErr = std::max(maxErr, std::fabs(y[i + 1] - g * h[static_cast<size_t>(k)]));
        }
        EXPECT_LT(maxErr, 1e-12 * peak) << "the response is the live kernel x the pre-gain, tap for tap";
        double past = 0.0;
        for (long long n = lastInput + figure + 1; n < total; ++n) past = std::max(past, std::fabs(y[static_cast<size_t>(n) * kChannels]));
        EXPECT_LE(past, floor) << "past the figure only round-off";
        const double lastTap = std::fabs(h[static_cast<size_t>(taps) - 1]);
        EXPECT_GT(lastTap, 0.0) << "the kernel's last tap is nonzero, so its support ends exactly at the figure";
        EXPECT_EQ(lastAbove - lastInput, figure) << "the measured last nonzero (above round-off) output after the last input";
        EXPECT_EQ(firstF - lastInput, block) << "float entry: the latency is one FIR block";
        EXPECT_EQ(lastAboveF - lastInput, figure) << "float entry: the measured last nonzero (above round-off) output after the last input";
        std::printf("[ measured ] %s: block %d taps %d figure %lld | double: latency %lld, last above round-off (%.2e) at +%lld, max |y| past figure %.2e | "
                    "|h[T-1]| x gain %.3e (%.1f dB re peak %.3f) | float entry: latency %lld, last above round-off (%.2e) at +%lld, last exactly nonzero at +%lld\n",
                    cell.name, block, taps, figure, first - lastInput, floor, lastAbove - lastInput, past, g * lastTap,
                    20.0 * std::log10(g * lastTap / peak), peak, firstF - lastInput, floorF, lastAboveF - lastInput, lastExactF - lastInput);
        ::testing::Test::RecordProperty(std::string("measured_figure_") + cell.name, static_cast<int>(lastAbove - lastInput));
    }
}

// ================================================================================================================================
// EqualDepthKeptFilter -- a cut band is an active band, and its stored gain is never a boost
// ================================================================================================================================
namespace {

/** One-state helper: configure `count` bands (parametric or graphic) at preamp 0 / headroom 0 and return the state; the caller destroys it. */
NativeEqState* KeptFilterState(const float* f, const float* g, const float* q, const int* t, const bool* en, int count, int mode) {
    NativeEqState* st = eq_create(kMaxBands, 2, 48000);
    eq_configure(st, f, g, q, t, en, count, 0.0f, 0.0f, mode);
    return st;
}

}  // namespace

// TA1 (what tested): eq_is_flat over parametric configs at preamp 0: an enabled HIGH_PASS or LOW_PASS at stored gain 0 is NOT flat; the same band disabled IS flat; a PEAK, LOW_SHELF
//   or HIGH_SHELF at gain 0 IS flat (unchanged); a PEAK at +3 dB is not flat; an HP at 0 dB beside a 0 dB PEAK is not flat.
// TA2 (user-observable): a file whose only bands are cuts (HP 30 Hz) is an active EQ, not "flat": native eq_is_flat agrees with the Kotlin EqConfiguration.isFlat() predicate.
// TA3 (semantics): the unity rule of compute_coefficients: identity iff disabled, or gain 0 on a peak or shelf; HP/LP never identity.
TEST(EqualDepthKeptFilter, CutBandAtZeroGainIsNotFlatAndOthersAreUnchanged) {
    const float f = 100.0f, g0 = 0.0f, q = 0.7071f;
    for (const int type : {kHighPass, kLowPass}) {
        SCOPED_TRACE(TypeName(type));
        const bool on = true, off = false;
        NativeEqState* a = KeptFilterState(&f, &g0, &q, &type, &on, 1, EQ_MODE_PARAMETRIC);
        EXPECT_FALSE(eq_is_flat(a)) << "an enabled cut at 0 dB is an active band";
        eq_destroy(a);
        NativeEqState* b = KeptFilterState(&f, &g0, &q, &type, &off, 1, EQ_MODE_PARAMETRIC);
        EXPECT_TRUE(eq_is_flat(b)) << "a disabled cut is flat";
        eq_destroy(b);
    }
    for (const int type : {kPeak, kLowShelf, kHighShelf}) {
        SCOPED_TRACE(TypeName(type));
        const bool on = true;
        NativeEqState* a = KeptFilterState(&f, &g0, &q, &type, &on, 1, EQ_MODE_PARAMETRIC);
        EXPECT_TRUE(eq_is_flat(a)) << "a peak or shelf at 0 dB stays inactive";
        eq_destroy(a);
    }
    {
        const float g3 = 3.0f;
        const int t = kPeak;
        const bool on = true;
        NativeEqState* a = KeptFilterState(&f, &g3, &q, &t, &on, 1, EQ_MODE_PARAMETRIC);
        EXPECT_FALSE(eq_is_flat(a)) << "a peak at +3 dB is not flat";
        eq_destroy(a);
    }
    {
        const float fr[2] = {100.0f, 1000.0f}, gn[2] = {0.0f, 0.0f}, qq[2] = {0.7071f, 1.0f};
        const int ty[2] = {kHighPass, kPeak};
        const bool en[2] = {true, true};
        NativeEqState* a = KeptFilterState(fr, gn, qq, ty, en, 2, EQ_MODE_PARAMETRIC);
        EXPECT_FALSE(eq_is_flat(a)) << "an HP at 0 dB beside a 0 dB PEAK is not flat";
        eq_destroy(a);
    }
}

// TA1 (what tested): GRAPHIC mode (all bands PEAK): a 3-band table at 0 dB is flat; a table with one band at +3 dB is not flat. The graphic answer is exactly what the gain-only
//   band_table_flat gives.
// TA2 (user-observable): the graphic EQ at rest still reads flat and builds no FIR; a moved graphic band still reads active.
// TA3 (semantics): graphic bands are PEAK by construction; band_table_flat stays gain-only.
TEST(EqualDepthKeptFilter, GraphicBandTableFlatnessIsUnchanged) {
    const float f[3] = {100.0f, 1000.0f, 8000.0f}, q[3] = {1.0f, 1.0f, 1.0f};
    const int t[3] = {kPeak, kPeak, kPeak};
    const bool en[3] = {true, true, true};
    const float flat[3] = {0.0f, 0.0f, 0.0f}, moved[3] = {0.0f, 3.0f, 0.0f};
    NativeEqState* a = KeptFilterState(f, flat, q, t, en, 3, EQ_MODE_GRAPHIC);
    EXPECT_TRUE(eq_is_flat(a)) << "a 0 dB graphic table is flat";
    eq_destroy(a);
    NativeEqState* b = KeptFilterState(f, moved, q, t, en, 3, EQ_MODE_GRAPHIC);
    EXPECT_FALSE(eq_is_flat(b)) << "a graphic table with a +3 dB band is not flat";
    eq_destroy(b);
}

// TA1 (what tested): eq_peak_gain_db and eq_effective_pre_gain_db (preamp 0, headroom 0, so the pre-gain is the auto-attenuation alone) over parametric configs: an HP (or LP) holding a
//   stored +6 dB beside a PEAK at +2 dB reports peak 2.0 dB and pre-gain -2.0 dB (hand figure: max over non-cut bands = 2); an HP holding +6 dB alone reports peak 0 and pre-gain 0; a
//   PEAK at +6 dB beside an HP holding +2 dB reports 6.0.
// TA2 (user-observable): a file that stores a gain on a cut band does not lower the listening level for nothing.
// TA3 (semantics): the cut's filter ignores its gain, so it cannot be the peak.
TEST(EqualDepthKeptFilter, CutBandStoredGainDoesNotEnterThePeak) {
    for (const int cut : {kHighPass, kLowPass}) {
        SCOPED_TRACE(TypeName(cut));
        const float fr[2] = {30.0f, 1000.0f}, qq[2] = {0.7071f, 1.0f};
        const bool en[2] = {true, true};
        {
            const float gn[2] = {6.0f, 2.0f};
            const int ty[2] = {cut, kPeak};
            NativeEqState* a = KeptFilterState(fr, gn, qq, ty, en, 2, EQ_MODE_PARAMETRIC);
            EXPECT_FLOAT_EQ(2.0f, eq_peak_gain_db(a));
            EXPECT_FLOAT_EQ(-2.0f, eq_effective_pre_gain_db(a));
            eq_destroy(a);
        }
        {
            const float gn[1] = {6.0f};
            const int ty[1] = {cut};
            const bool on = true;
            NativeEqState* a = KeptFilterState(fr, gn, qq, ty, &on, 1, EQ_MODE_PARAMETRIC);
            EXPECT_FLOAT_EQ(0.0f, eq_peak_gain_db(a));
            EXPECT_FLOAT_EQ(0.0f, eq_effective_pre_gain_db(a));
            eq_destroy(a);
        }
        {
            const float gn[2] = {2.0f, 6.0f};
            const int ty[2] = {cut, kPeak};
            NativeEqState* a = KeptFilterState(fr, gn, qq, ty, en, 2, EQ_MODE_PARAMETRIC);
            EXPECT_FLOAT_EQ(6.0f, eq_peak_gain_db(a));
            eq_destroy(a);
        }
    }
}
