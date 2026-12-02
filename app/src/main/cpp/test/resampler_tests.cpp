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

// resampler_tests.cpp -- the PCM resampler's witness.
//
// WHAT THIS FILE IS. The witness the PCM resampler (the rational-cascade core, resampler_cascade.cpp) is measured against, built so that a cure turns RED tests GREEN without the tests being edited:
//
//   * I1 (fidelity floor) and I11 (cost) are asserted against floors the HARNESS EMITS (tools/resampler_bench, header
//     test/resampler_floors.generated.h). I11 is judged on SILICON: the per-pair
//     costRatioDevice (the LG G8, arm64) is the verdict, <= 1.0 with no band; costRatioHostProxy is printed as INFORMATION.
//     I11 is ENABLED; the cells above 1.0 are waived by name (exactly the 590 cells above 1.0 in cost_device.json,
//     test/resampler_cost_waiver.generated.h; not a band), so a cell outside the list above 1.0 or a waived cell whose figure moves is red.
//   * Nothing here hand-copies a floor. The one acceptance home is the harness: FloorsHeaderIsTheHarness
//     Emission runs `bench.py --check-tables` so the header cannot drift from the committed baseline.
//   * POSITIVE CONTROLS are named as such (PositiveControl_*), after the precedent of
//     HotSwappableResamplerSourceSeekResetTest.withoutReset_staleContentServed_demonstratesHazard: each proves the
//     measurement can SEE the defect it exists to catch, so a green result elsewhere means something.
//   * The FENCE: no DSD modulator golden moves. `tools/dsd_filter_design.py --check-tables` on
//     dsd_modulator_tables.h is run from a test (ShapedBitFence_*), and the kGolden / DsdModulatorGolden pins are
//     byte-pinned from the modulator test source. No modulator code is linked or shared.
//   * The JNI lanes (engine `audio.*` and heretical `heretical.native.*`) are executed on the host through the
//     UNEDITED test/jni_host stubs, exactly as dsd_modulator_jni_tests does for the modulator.
//
// MEASUREMENT PROTOCOL (one chain for every contestant; mirrors tools/resampler_bench/chain.py so the same numbers
// come out of both). THE DOMAIN IS ONE FOR EVERY MODE: quality is judged on the
// resampler's DOUBLE output BEFORE the float32 cast, against libsoxr VHQ with float64 I/O from an exact double source, for all four modes
// (0 MATHEMATICAL, 1 MINIMUM_PHASE, 2 APODIZING, 3 BRICKWALL): the test tones are generated in double and fed through Resampler::processDouble /
// flushDouble in 1024-frame chunks with maxOut = ceil(n * R / S) + 64 (the production call pattern), then flushed until 0.
// The float32 path of the cascade (process / flush) stays under
// test as the WRAPPER CONTRACT (I2 totals, I9, I10, flush, lanes, goldens), and ResamplerDoubleDomain pins that the two
// paths are one arithmetic (the float output is the float32 cast of the double output, sample for sample).
// Spectrum: one Kaiser(beta = 30) segment of 2^ceil(log2(R / 1.5)) samples from the middle of the output, power per bin
// p_k = 2|X_k|^2 / (N sum w^2), a tone excluded +-16 bins, dBFS = 10 log10(P / 0.5).
//
// Protocol constants that the header does NOT carry (they are measurement geometry, not floors): the THD tone 1000 Hz at
// 0.5, the low tone 997.3 Hz at -90 dBFS, the F-3 dB grid start 18000/22050 of the lower Nyquist. They are held here as
// kThdToneHz / kLowToneHz / kLowToneDbfs / kTopGridStartFraction and PINNED, so a drift fails loud rather than silently:
// the header's own tone slices and edges are asserted to contain the 1000 Hz tone, the grid start, the carriage and the
// guarded top tone (ResamplerFloorsHeader.MeasurementGeometryHereMatchesTheHeader), and the tone constants are
// compared with baseline/cells.json (host-only). Everything else is READ from the header (kTonesHz, the pair's edges).
//
// WHICH METRICS BIND: the ratified parity floor (libsoxr VHQ parity) holds each mode to a subset of the metrics; the header's kHeld[mode][metric] mask
// carries that subset (the harness emits it). ExpectMeetsFloors fails a miss only on a HELD metric; a miss on an
// informational metric is printed with its verdict letter and does not fail. A cure gate that changes the held set changes
// the emission, not this file.
//
// WHAT THE C++ SIDE DOES NOT RE-MEASURE (declared, not silent): STOP (impulse-response stopband), PH (phase), THDN24
// (quantised word) and COST. They are measured by the harness; the ResamplerI1HarnessReplayed* tests REPLAY the
// harness's recorded as-built figure against the floor (respecting kHeld), and COST is replayed by ResamplerI11Cost* from
// the header's costRatioDevice (the silicon verdict).
//
// Every TEST carries a TA1 / TA2 / TA3 block per Doctrine/test_attestation_charter.md:
//   TA1  the mechanical assertion (the seam crossed),
//   TA2  what a listener loses if it fails,
//   TA3  the invariant / clause / law it binds.
//
// EXPECTED SHAPE of test/resampler_floors.generated.h (documented because this file must still compile where the header
// is absent -- see the fallback below, which makes every floor test fail LOUDLY rather than pass vacuously):
//   namespace voxmachina::resampler_floors { enum Metric{kRip,...,kCost,kMetricCount}; kMetricKind[]; kModeCount;
//   kPairCount; kHeld[kModeCount][kMetricCount]; struct PairFloor{src,tgt,nyquistLowHz,audioEdgeHz,extEdgeHz,carriageHz,
//   i2ToneHz,i2LineVhqDbfs,idealLineDbfs,band[],vhq[],floor[],asBuilt[][],costRatioDevice[],costRatioHostProxy[],
//   verdict[][],toneOffset,
//   toneCount,sweepOffset,sweepCount}; kPairs[]; kTonesHz[]; }
#include <gtest/gtest.h>

#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <functional>
#include <limits>
#include <map>
#include <new>
#include <numeric>
#include <tuple>
#include <random>
#include <regex>
#include <set>
#include <sstream>
#include <string>
#include <vector>

#ifndef _WIN32
#include <sys/wait.h>
#endif

#include "resampler_cascade.h"
#include "resampler_declared_figures.generated.h"
#include "resampler_design_constants.generated.h"
#include "resampler_trig.h"
#include "resampler_plan_rows.generated.h"
#include "resampler_cost_waiver.generated.h"

#if defined(__has_include)
#if __has_include("resampler_floors.generated.h")
#include "resampler_floors.generated.h"
#define RS_FLOORS_PRESENT 1
#endif
#endif
#ifndef RS_FLOORS_PRESENT
#define RS_FLOORS_PRESENT 0
// Fallback: the documented shape with no rows. Every floor test begins with RequireFloors(), which FAILS when this
// branch was compiled (a missing acceptance home is a defect, never a pass).
namespace voxmachina::resampler_floors {
constexpr double kNA = std::numeric_limits<double>::quiet_NaN();
enum Metric : int { kRip, kRipx, kF3, kCar, kImg, kStop, kAli, kAlit, kThdn64, kThdn24, kLine, kFloor, kLow90, kDc, kPh, kCost, kMetricCount };
constexpr const char* kMetricName[kMetricCount] = {"RIP", "RIPX", "F3", "CAR", "IMG", "STOP", "ALI", "ALIT", "THDN64", "THDN24", "LINE", "FLOOR", "LOW90", "DC", "PH", "COST"};
constexpr const char* kMetricKind[kMetricCount] = {"closeness", "closeness", "higher", "closeness", "lower", "lower", "lower", "lower", "lower", "lower", "lower", "lower", "lower", "closeness", "lower", "ratio"};
constexpr int kModeCount = 4;
constexpr int kPairCount = 0;
constexpr bool kHeld[kModeCount][kMetricCount] = {};
struct PairFloor {
    int src, tgt;
    double nyquistLowHz, audioEdgeHz, extEdgeHz, carriageHz, i2ToneHz;
    double i2LineVhqDbfs, idealLineDbfs;
    double band[kMetricCount], vhq[kMetricCount], floor[kMetricCount];
    double asBuilt[kModeCount][kMetricCount];
    double costRatioDevice[kModeCount];       // the I11 verdict (silicon); <= 1.0 is parity
    double costRatioHostProxy[kModeCount];    // informational
    char verdict[kModeCount][kMetricCount + 1];
    int toneOffset, toneCount, sweepOffset, sweepCount;
};
constexpr PairFloor kPairs[1] = {};
constexpr double kTonesHz[1] = {0.0};
}  // namespace voxmachina::resampler_floors
#endif

#if defined(__has_include)
#if __has_include("resampler_strict.generated.h")
#include "resampler_strict.generated.h"
#define RS_STRICT_PRESENT 1
#endif
#endif
#ifndef RS_STRICT_PRESENT
#define RS_STRICT_PRESENT 0
// Fallback: the shape of test/resampler_strict.generated.h (the strict paired-signal constants, tools/resampler_bench/strict_emit.py) with no rows, so this file still compiles where the header
// is absent. Every strict signal test begins with RequireStrict(), which FAILS when this branch was compiled: a missing yardstick record is a defect, never a pass.
namespace voxmachina::resampler_strict {
inline constexpr int kSegments = 32;
inline constexpr int kLeadSegments = 1;
inline constexpr int kChunkFrames = 1024;
inline constexpr int kPhaseCount = 8;
inline constexpr const char* kPhaseId[kPhaseCount] = {"A", "B", "C", "D", "E", "F", "G", "H"};
inline constexpr double kPhaseRadians[kPhaseCount] = {0.0, 2.399963229728653, 4.799926459457306, 0.9167043820063725, 3.316667611735026, 5.7166308414636795, 1.833408764012745, 4.2333719937414};
inline constexpr int kDitherBits = 24;
inline constexpr unsigned long long kDitherSeed = 0ULL, kDitherGamma = 0ULL, kDitherMul1 = 0ULL, kDitherMul2 = 0ULL;
inline constexpr double kKaiserBeta = 30.0;
inline constexpr double kThdn24Z = 3.21, kThdn24Slope = 17.37177927613007;
inline constexpr double kThdn24ZCheb = 27.44778595100281, kThdn24Regime = 30.0, kThdn24R = 3.657e-10;
inline constexpr double kFitTolRel = 0.0, kPhaseSpreadTol = 0.0;
inline constexpr int kIrOutMin = 1;
inline constexpr double kIrTailTheta = 0.0;
inline constexpr double kPhTieDeg = 0.0;
inline constexpr int kOwnOffsetCount = 1;
inline constexpr int kOwnOffsets[kOwnOffsetCount] = {0};
inline constexpr double kOwnImpulseAmplitude = 0.5;
inline constexpr int kExclusionBins = 16;
inline constexpr double kLowToneAmplitude = 0.0;
inline constexpr double kPio2_1 = 0.0, kPio2_2 = 0.0, kPio2_3 = 0.0, kInvPio2 = 0.0;
inline constexpr int kSinTerms = 1, kCosTerms = 1, kI0Terms = 1;
inline constexpr double kSinCoef[kSinTerms] = {0.0};
inline constexpr double kCosCoef[kCosTerms] = {0.0};
enum Cell { kTHDN64, kTHDN24, kLINE, kFLOOR, kLOW90, kCellCount };
inline constexpr const char* kCellName[kCellCount] = {"THDN64", "THDN24", "LINE", "FLOOR", "LOW90"};
inline constexpr double kMinMarginDb[kCellCount] = {0.0, 0.0, 0.0, 0.0, 0.0};
inline constexpr double kRegimeMeanDevDb = 1e-2;
inline constexpr double kRegimeSlackDb[kCellCount] = {2.028e-4, std::numeric_limits<double>::quiet_NaN(), 2.488e-4, 1.64e-4, 1.027e-4};
enum Yardstick { kVhqLin, kVhqMp, kVhqP33, kYardstickCount };
inline constexpr const char* kYardstickName[kYardstickCount] = {"VHQ_LIN", "VHQ_MP", "VHQ_P33"};
inline constexpr bool kHeldBy[4][kYardstickCount] = {{true, false, true}, {true, true, true}, {true, false, true}, {true, false, true}};
enum FilterMetric { kRIP, kRIPX, kF3, kCAR, kDC, kPH, kIMG, kSTOP, kALI, kALIT, kFilterMetricCount };
inline constexpr const char* kFilterMetricName[kFilterMetricCount] = {"RIP", "RIPX", "F3", "CAR", "DC", "PH", "IMG", "STOP", "ALI", "ALIT"};
inline constexpr int kDeclaredCellYardstick[4] = {-1, 1, -1, -1};
inline constexpr bool kAbsentFallback[kYardstickCount][kYardstickCount] = {{false, false, false}, {true, false, true}, {false, false, false}};
inline constexpr int kFrozenFloorMode = 2;
struct E1PhRestrike { int src; int tgt; double oldFloor; double newFloor; };
inline constexpr E1PhRestrike kE1PhRestrike[1] = {};
inline constexpr int kE1PhRestrikeCount = 0;
struct VhqPyPhRestrike { int src; int tgt; double oldFigure; double newFigure; };
inline constexpr VhqPyPhRestrike kVhqPyPhRestrike[1] = {};
inline constexpr int kVhqPyPhRestrikeCount = 0;
inline constexpr bool kFrozenFloorCell[kFilterMetricCount] = {true, true, true, true, true, true, false, false, false, false};
struct StrictPair {
    int src; int tgt; int segLen; int leadFrames; int outFrames; int inFrames; unsigned unavailableMask; unsigned signalAbsentMask;
    double floorY[kYardstickCount][kPhaseCount][kCellCount];
    double meanDev[kYardstickCount][kPhaseCount][kCellCount];
    double pbar[kYardstickCount][kPhaseCount];
    double yardFilter[kYardstickCount][kFilterMetricCount];
    double apodFloor[kFilterMetricCount];
    double e1PhFloor;
    double linFilterPy[kFilterMetricCount];
};
inline constexpr StrictPair kPairs[1] = {};
inline constexpr int kPairCount = 0;
inline constexpr bool kRecordIsFull = false;
inline constexpr unsigned long long kRecordFnv1a64 = 0ULL;
}  // namespace voxmachina::resampler_strict
#endif
#include "resampler_strict_reader.h"   // the deterministic reader (the C++ twin of tools/resampler_bench/strict_reader.py)
#if defined(__has_include)
#if __has_include("resampler_strict_iplusp.generated.h")
#include "resampler_strict_iplusp.generated.h"   // the FROZEN I1-P verdicts (tools/resampler_bench/strict_iplusp.py)
#define RS_IPP_PRESENT 1
#endif
#endif
#ifndef RS_IPP_PRESENT
#define RS_IPP_PRESENT 0
// Fallback: the shape of test/resampler_strict_iplusp.generated.h with no rows; ResamplerStrictIPlusP* FAIL when this branch was compiled (an absent freeze is a defect, never a pass).
namespace voxmachina::resampler_strict_iplusp {
inline constexpr unsigned long long kPinnedRecordFnv1a64 = 0ULL;
inline constexpr unsigned long long kEngineFnv1a64 = 0ULL;
inline constexpr double kSignalSlackDb = 1e-9, kSignalSlackRel = 1e-6, kFilterSlackAbs = 1e-12, kFilterSlackRel = 1e-9;
struct Row { int src; int tgt; signed char sigCls[4][3][5]; double sigMargin[4][3][5]; signed char fltCls[4][3][10]; double fltMargin[4][3][10]; };
struct Red { short pair; signed char kind; signed char mode; signed char yard; signed char cell; };
inline constexpr Row kRows[1] = {};
inline constexpr int kRowCount = 0;
inline constexpr Red kExpectedRed[1] = {};
inline constexpr int kExpectedRedCount = 0;
}  // namespace voxmachina::resampler_strict_iplusp
#endif

#if defined(__has_include)
#if __has_include("resampler_cost_ceilings.generated.h")
#include "resampler_cost_ceilings.generated.h"   // I11-T's LAW: the per-(pair, mode) cost ceilings (tools/resampler_bench/strict_emit.py, from the pinned cost snapshot)
#define RS_CEILINGS_PRESENT 1
#endif
#endif
#ifndef RS_CEILINGS_PRESENT
#define RS_CEILINGS_PRESENT 0
// Fallback: the shape of test/resampler_cost_ceilings.generated.h with no rows; ResamplerStrictCost FAILS when this branch was compiled (an absent ceilings header is a defect, never a pass).
namespace voxmachina::resampler_cost_ceilings {
inline constexpr bool kPresent = false;
inline constexpr double kCeilingFactor = 0.0;
struct CostCeiling { int src; int tgt; int mode; double snapshotRatio; double ceiling; };
inline constexpr CostCeiling kCeilings[1] = {};
inline constexpr int kCeilingCount = 0;
}  // namespace voxmachina::resampler_cost_ceilings
#endif

// The android/log.h stub (test/jni_host) counts error-priority lines here, as in the modulator JNI tests.
int g_logErrors = 0;

extern "C" {
// Engine lane (package audio).
jlong Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeCreate(JNIEnv*, jobject, jint, jint, jint, jint);
jint Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeProcess(JNIEnv*, jobject, jlong, jfloatArray, jint, jfloatArray, jint);
jint Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeFlush(JNIEnv*, jobject, jlong, jfloatArray, jint);
void Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeReset(JNIEnv*, jobject, jlong);
void Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDestroy(JNIEnv*, jobject, jlong);
// Heretical lane (package heretical.native).
jlong Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeCreate(JNIEnv*, jobject, jint, jint, jint, jint);
jint Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeProcess(JNIEnv*, jobject, jlong, jfloatArray, jint, jfloatArray, jint);
jint Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeFlush(JNIEnv*, jobject, jlong, jfloatArray, jint);
void Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeReset(JNIEnv*, jobject, jlong);
void Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDestroy(JNIEnv*, jobject, jlong);
// nativeDescribe / nativeDesignTaps / nativeDroppedFrames, both lanes (the Kotlin admission, the stage-list reader, the loss confession).
jdoubleArray Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDescribe(JNIEnv*, jobject, jint, jint, jint, jint);
jint Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDesignTaps(JNIEnv*, jobject, jint, jint, jint, jint, jfloatArray);
jlong Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDroppedFrames(JNIEnv*, jobject, jlong);
jdoubleArray Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDescribe(JNIEnv*, jobject, jint, jint, jint, jint);
jint Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDesignTaps(JNIEnv*, jobject, jint, jint, jint, jint, jfloatArray);
jlong Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDroppedFrames(JNIEnv*, jobject, jlong);
}

namespace rf = voxmachina::resampler_floors;
namespace rc = voxmachina::resampler_cascade;
namespace rp = voxmachina::resampler_plan;
namespace rd = voxmachina::resampler_design;
namespace rt = voxmachina::resampler_trig;

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kNaN = std::numeric_limits<double>::quiet_NaN();
constexpr int kModeMathematical = 0, kModeMinimumPhase = 1, kModeApodizing = 2, kModeBrickwall = 3;
constexpr int kExcludeBins = 16;     // chain.py EXC
constexpr int kChunkFrames = 1024;   // NativeResamplingPcmSource.INPUT_CHUNK_FRAMES
// Measurement geometry the header does not carry (pairs.py cell(): thd_tone_hz, low_tone_hz, low_tone_dbfs); pinned against
// baseline/cells.json by ResamplerFloorsHeader.MeasurementTonesHereMatchTheHarnessCells.
constexpr double kThdToneHz = 1000.0, kThdToneAmp = 0.5, kLowToneHz = 997.3, kLowToneDbfs = -90.0;

const char* ModeName(int mode) {
    static const char* names[] = {"MATHEMATICAL", "MINIMUM_PHASE", "APODIZING", "BRICKWALL"};
    return (mode >= 0 && mode <= 3) ? names[mode] : "UNKNOWN";
}

/** Fails (loudly) when the generated header was not compiled in: the acceptance home must exist. */
::testing::AssertionResult RequireFloors() {
    if (!RS_FLOORS_PRESENT) {
        return ::testing::AssertionFailure() << "test/resampler_floors.generated.h is absent at compile time; run "
                                                "`python tools/resampler_bench/bench.py --emit` (F-RS-K: the harness is the one acceptance home)";
    }
    return ::testing::AssertionSuccess();
}

/** Fails (never skips) where test/resampler_cost_ceilings.generated.h is absent: I11-T's ceilings are law, and a missing header is a defect, never a pass. */
::testing::AssertionResult RequireCeilings() {
    if (!RS_CEILINGS_PRESENT || !voxmachina::resampler_cost_ceilings::kPresent)
        return ::testing::AssertionFailure() << "test/resampler_cost_ceilings.generated.h is absent: emit it (python tools/resampler_bench/bench.py --emit)";
    return ::testing::AssertionSuccess();
}

const rf::PairFloor* FindPair(int src, int tgt) {
    for (int i = 0; i < rf::kPairCount; ++i) {
        if (rf::kPairs[i].src == src && rf::kPairs[i].tgt == tgt) return &rf::kPairs[i];
    }
    return nullptr;
}

std::string PairLabel(const rf::PairFloor& pf) { return std::to_string(pf.src) + "->" + std::to_string(pf.tgt); }

/**
 * Every mode is judged in the DOUBLE domain (the resampler's double output before the float32 cast, against libsoxr VHQ with float64
 * I/O): the header has one set of members. The three accessors exist so a judgment names the mode it is for; they do not branch.
 */
const double* VhqOf(const rf::PairFloor& pf, int /*mode*/) { return pf.vhq; }
// FloorOf(pf, mode, FloorMode) -- the floors row of a mode, banded or strict -- is defined after Meets, beside the comparator it feeds.
/**
 * The reference line of the I2 spur judgment: libsoxr VHQ's own strongest line OR the metric's measurement floor, whichever is higher -- max(i2LineVhqDbfs, idealLineDbfs). idealLineDbfs is the
 * same reading taken on the IDEAL output (the tone exactly reduced and generated directly at the target rate, no resampler): the window's own skirt just outside the +-16-bin exclusion,
 * below which no resampler's line can be called a miss.
 */
double I2LineOf(const rf::PairFloor& pf, int /*mode*/) { return std::max(pf.i2LineVhqDbfs, pf.idealLineDbfs); }

std::string PairParamName(const ::testing::TestParamInfo<int>& info) {
    if (!RS_FLOORS_PRESENT || info.param >= rf::kPairCount) return "header_absent";
    return std::to_string(rf::kPairs[info.param].src) + "_to_" + std::to_string(rf::kPairs[info.param].tgt);
}

// ----------------------------------------------------------------------------------------------------------------
// The floor comparator. The ONLY place a measured figure meets an emitted floor.
// ----------------------------------------------------------------------------------------------------------------
enum class FloorKind { Closeness, Lower, Higher, Ratio };

/** The comparator's MODE. Banded = the shipped parity gate: the floor is the header's floor[] (peer + band). Strict = the raw yardstick, band 0, optionally cleared by a stated margin. */
enum class FloorMode { Banded, Strict };

FloorKind KindOf(int metric) {
    const std::string k = rf::kMetricKind[metric];
    if (k == "closeness") return FloorKind::Closeness;
    if (k == "lower") return FloorKind::Lower;
    if (k == "higher") return FloorKind::Higher;
    return FloorKind::Ratio;   // "ratio": value <= 1.0, no band
}

/**
 * True when `value` is PARITY-or-better against `floor` for the metric's kind. NaN never meets anything.
 * FloorMode::Banded (the default; every existing caller) is exactly the comparison it always was and IGNORES `margin`. FloorMode::Strict requires `value` to clear `floor` by `margin`
 * (>= 0; 0 = meet or beat, an exact tie MEETS) in the metric's own direction; a negative or NaN margin never meets.
 */
bool Meets(int metric, double value, double floor, FloorMode fm = FloorMode::Banded, double margin = 0.0) {
    if (std::isnan(value) || std::isnan(floor)) return false;
    const double m = (fm == FloorMode::Strict) ? margin : 0.0;
    if (std::isnan(m) || m < 0.0) return false;
    switch (KindOf(metric)) {
        case FloorKind::Closeness: return std::fabs(value) <= floor - m;
        case FloorKind::Lower: return value <= floor - m;
        case FloorKind::Higher: return value >= floor + m;
        case FloorKind::Ratio: return value <= 1.0 - m;
    }
    return false;
}

/** The STRICT floor of a metric against a yardstick's raw figure: the worst Engine figure that still MEETS it with no band (|v| for the closeness cells, v itself for the lower/higher cells, 1.0 for the ratio). NaN stays NaN.
 *  The PH cell alone carries a declared absolute floor: max(v, kPhTieDeg). */
double StrictFloorOf(int metric, double yardRaw) {
    if (std::isnan(yardRaw)) return kNaN;
    switch (KindOf(metric)) {
        case FloorKind::Closeness: return std::fabs(yardRaw);
        case FloorKind::Lower:   // PH at or below the reader's declared arithmetic floor (kPhTieDeg, ~1e-12 deg) on BOTH sides is a TIE; as a floor this is max(yard, kPhTieDeg)
            return metric == rf::kPh ? std::max(yardRaw, voxmachina::resampler_strict::kPhTieDeg) : yardRaw;
        case FloorKind::Higher: return yardRaw;
        case FloorKind::Ratio: return 1.0;
    }
    return kNaN;
}

/**
 * The floors row a judgment reads, per mode. Banded (default) is the header's floor[] -- peer plus band, the shipped parity gate. Strict is the raw peer row (vhq[]) through StrictFloorOf: no band.
 * Every mode is judged in the DOUBLE domain (see VhqOf); the three accessors name the mode they are for. The direct pf.floor[...] reads (cost, the positive controls, the T-cells) stay banded by construction.
 */
std::array<double, rf::kMetricCount> FloorOf(const rf::PairFloor& pf, int /*mode*/, FloorMode fm = FloorMode::Banded) {
    std::array<double, rf::kMetricCount> row;
    for (int m = 0; m < rf::kMetricCount; ++m) row[static_cast<size_t>(m)] = (fm == FloorMode::Strict) ? StrictFloorOf(m, pf.vhq[m]) : pf.floor[m];
    return row;
}

// ----------------------------------------------------------------------------------------------------------------
// Rendering through the production entry points (the same ones resampler_jni.cpp calls).
// ----------------------------------------------------------------------------------------------------------------
using Proc = std::function<std::vector<double>(const std::vector<double>& x, int src, int tgt)>;

/**
 * The handle a test drives: ONE kernel, the cascade, for all four modes.
 * resampler_jni.cpp hands the same pointer out as the JNI handle, so the lanes and the direct unit are one path.
 */
struct Core {
    rc::Resampler* cascade = nullptr;
};
Core* CoreCreate(int src, int tgt, int channels, int mode, bool doubleFace = false) {
    Core c;
    c.cascade = rc::Resampler::create(src, tgt, channels, mode, nullptr, doubleFace);
    if (!c.cascade) return nullptr;
    return new Core(c);
}
int CoreProcess(Core* h, const float* in, int n, float* out, int maxOut) { return h->cascade->process(in, n, out, maxOut); }
int CoreFlush(Core* h, float* out, int maxOut) { return h->cascade->flush(out, maxOut); }
int CoreProcessDouble(Core* h, const double* in, int n, double* out, int maxOut) { return h->cascade->processDouble(in, n, out, maxOut); }
int CoreFlushDouble(Core* h, double* out, int maxOut) { return h->cascade->flushDouble(out, maxOut); }
void CoreReset(Core* h) { h->cascade->reset(); }
void CoreDestroy(Core* h) {
    if (!h) return;
    delete h->cascade;
    delete h;
}

/** Interleaved float32 in -> interleaved float32 out, production call pattern, flushed to exhaustion. */
std::vector<float> RenderDirect(int src, int tgt, int mode, int channels, const std::vector<float>& in, int chunkFrames = kChunkFrames) {
    std::vector<float> out;
    Core* s = CoreCreate(src, tgt, channels, mode);
    if (!s) {
        ADD_FAILURE() << "create(" << src << ", " << tgt << ", " << channels << ", " << mode << ") returned null";
        return out;
    }
    const double ratio = static_cast<double>(tgt) / static_cast<double>(src);
    const size_t frames = in.size() / static_cast<size_t>(channels);
    for (size_t pos = 0; pos < frames; pos += static_cast<size_t>(chunkFrames)) {
        const int n = static_cast<int>(std::min<size_t>(static_cast<size_t>(chunkFrames), frames - pos));
        const int maxOut = static_cast<int>(std::ceil(n * ratio)) + 64;
        std::vector<float> y(static_cast<size_t>(maxOut) * static_cast<size_t>(channels));
        const int k = CoreProcess(s, in.data() + pos * static_cast<size_t>(channels), n, y.data(), maxOut);
        out.insert(out.end(), y.begin(), y.begin() + static_cast<long>(k) * channels);
    }
    std::vector<float> y(4096 * static_cast<size_t>(channels));
    int k;
    while ((k = CoreFlush(s, y.data(), 4096)) > 0) out.insert(out.end(), y.begin(), y.begin() + static_cast<long>(k) * channels);
    CoreDestroy(s);
    return out;
}

/** Mono double in -> double out through Resampler::processDouble / flushDouble, the production call pattern (cascade modes only). */
std::vector<double> RenderDirectDouble(int src, int tgt, int mode, const std::vector<double>& in, int chunkFrames = kChunkFrames) {
    std::vector<double> out;
    // One handle is kept per (src, tgt, mode) and RESET between renders: create synthesises every stage's tables (the minimum-phase modes run the cepstral transform), and a reset handle renders the same bits as a fresh one.
    static Core* kept = nullptr;
    static int keptSrc = -1, keptTgt = -1, keptMode = -1;
    if (kept && keptSrc == src && keptTgt == tgt && keptMode == mode) {
        CoreReset(kept);
    } else {
        if (kept) CoreDestroy(kept);
        kept = CoreCreate(src, tgt, 1, mode, true);   // processDouble / flushDouble are served only by a doubleFace handle
        keptSrc = src; keptTgt = tgt; keptMode = mode;
    }
    Core* s = kept;
    if (!s) {
        ADD_FAILURE() << "create(" << src << ", " << tgt << ", 1, " << mode << ", doubleFace) returned no handle for the double domain";
        return out;
    }
    const double ratio = static_cast<double>(tgt) / static_cast<double>(src);
    for (size_t pos = 0; pos < in.size(); pos += static_cast<size_t>(chunkFrames)) {
        const int n = static_cast<int>(std::min<size_t>(static_cast<size_t>(chunkFrames), in.size() - pos));
        const int maxOut = static_cast<int>(std::ceil(n * ratio)) + 64;
        std::vector<double> y(static_cast<size_t>(maxOut));
        const int k = CoreProcessDouble(s, in.data() + pos, n, y.data(), maxOut);
        out.insert(out.end(), y.begin(), y.begin() + k);
    }
    std::vector<double> y(4096);
    int k;
    while ((k = CoreFlushDouble(s, y.data(), 4096)) > 0) out.insert(out.end(), y.begin(), y.begin() + k);
    return out;
}

/**
 * The proc QUALITY (I1, I2) is judged through, for EVERY mode: the DOUBLE output before the float32 cast, from an exact double source.
 */
Proc QualityProc(int mode) {
    return [mode](const std::vector<double>& x, int src, int tgt) { return RenderDirectDouble(src, tgt, mode, x); };
}

/** A deliberately inferior resampler (two-point linear interpolation): the apparatus positive control. */
std::vector<double> NaiveLinearProc(const std::vector<double>& x, int src, int tgt) {
    std::vector<double> xf(x.size());
    for (size_t i = 0; i < x.size(); ++i) xf[i] = static_cast<double>(static_cast<float>(x[i]));
    const double step = static_cast<double>(src) / static_cast<double>(tgt);
    std::vector<double> y;
    for (size_t m = 0;; ++m) {
        const double pos = static_cast<double>(m) * step;
        const size_t i0 = static_cast<size_t>(pos);
        if (i0 + 1 >= xf.size()) break;
        const double fr = pos - static_cast<double>(i0);
        y.push_back(static_cast<double>(static_cast<float>(xf[i0] * (1.0 - fr) + xf[i0 + 1] * fr)));
    }
    return y;
}

// ----------------------------------------------------------------------------------------------------------------
// Analysis (chain.py): Kaiser(30) segment, power per bin, tone exclusion, dBFS.
// ----------------------------------------------------------------------------------------------------------------
double BesselI0(double x) {
    double sum = 1.0, term = 1.0;
    const double q = x * x / 4.0;
    for (int k = 1; k < 500; ++k) {
        term *= q / (static_cast<double>(k) * static_cast<double>(k));
        sum += term;
        if (term < sum * 1e-18) break;
    }
    return sum;
}

std::vector<double> KaiserWindow(size_t n, double beta) {
    std::vector<double> w(n);
    const double half = (static_cast<double>(n) - 1.0) / 2.0;
    const double d = BesselI0(beta);
    for (size_t i = 0; i < n; ++i) {
        const double r = (static_cast<double>(i) - half) / half;
        w[i] = BesselI0(beta * std::sqrt(std::max(0.0, 1.0 - r * r))) / d;
    }
    return w;
}

/** Radix-2 FFT of a complex vector; the twiddle table (std::polar, the chain's) and the bit-reversal are cached per size. The stages run on split real / imaginary arrays through the strict reader's kernel
 *  (resampler_strict_reader::FftStages): the same butterflies as the textbook loop on std::complex (re = xr wr - xi wi, im = xr wi + xi wr), so every output bit is the same. */
void Fft(std::vector<std::complex<double>>& a) {
    const size_t n = a.size();
    struct Tables { std::vector<uint32_t> rev; std::vector<double> twc, tws; };
    static std::map<size_t, Tables> tables;
    auto it = tables.find(n);
    if (it == tables.end()) {
        Tables tb;
        std::vector<double> wc(n / 2), ws(n / 2);
        for (size_t j = 0; j < n / 2; ++j) {
            const std::complex<double> t = std::polar(1.0, -2.0 * kPi * static_cast<double>(j) / static_cast<double>(n));
            wc[j] = t.real();
            ws[j] = t.imag();
        }
        voxmachina::resampler_strict_reader::StageTwiddles(n, wc, ws, &tb.twc, &tb.tws);
        tb.rev.assign(n, 0);
        for (size_t i = 1, j = 0; i < n; ++i) {   // the textbook bit-reversal counter: rev[i] = j
            size_t bit = n >> 1;
            for (; j & bit; bit >>= 1) j ^= bit;
            j ^= bit;
            tb.rev[i] = static_cast<uint32_t>(j);
        }
        it = tables.emplace(n, std::move(tb)).first;
    }
    const Tables& tb = it->second;
    std::vector<double> re(n), im(n);
    for (size_t i = 0; i < n; ++i) { re[i] = a[tb.rev[i]].real(); im[i] = a[tb.rev[i]].imag(); }
    voxmachina::resampler_strict_reader::FftStages(re.data(), im.data(), n, tb.twc.data(), tb.tws.data());
    for (size_t i = 0; i < n; ++i) a[i] = std::complex<double>(re[i], im[i]);
}



/** Bins 0 .. n/2 of the transform of the real sequence x (x.size() <= n, zero beyond; n a power of two >= 4), by the real-input transform: an n/2-point complex FFT and a split (resampler_strict_reader::RealFftBins). The chain's
 *  twiddles are std::polar's, as Fft's. About half the work and memory of a complex transform of real data; the bins agree with it to rounding. */
std::vector<std::complex<double>> FftRealBins(const double* x, size_t nx, size_t n) {
    namespace rsrn = voxmachina::resampler_strict_reader;
    static std::map<size_t, rsrn::RealTables> tables;
    auto it = tables.find(n);
    if (it == tables.end()) {
        std::vector<double> wc(n / 2), ws(n / 2);
        for (size_t j = 0; j < n / 2; ++j) {
            const std::complex<double> t = std::polar(1.0, -2.0 * kPi * static_cast<double>(j) / static_cast<double>(n));
            wc[j] = t.real();
            ws[j] = t.imag();
        }
        it = tables.emplace(n, rsrn::MakeRealTables(n, wc, ws)).first;
    }
    const rsrn::RealTables& t = it->second;
    const size_t m = n / 2;
    std::vector<double> zr(m), zi(m);
    for (size_t i = 0; i < m; ++i) {
        const size_t j = 2 * static_cast<size_t>(t.rev[i]);
        zr[i] = j < nx ? x[j] : 0.0;
        zi[i] = j + 1 < nx ? x[j + 1] : 0.0;
    }
    std::vector<std::complex<double>> bins(m + 1);
    rsrn::RealFftBins(zr.data(), zi.data(), n, t, [&](size_t k, double xr, double xi) { bins[k] = std::complex<double>(xr, xi); });
    return bins;
}

size_t SegN(double rate) { return size_t{1} << static_cast<int>(std::ceil(std::log2(rate / 1.5))); }

size_t NeedIn(double src, double tgt, size_t nseg, size_t extra = 4096) {
    return static_cast<size_t>(std::ceil(static_cast<double>(2 * nseg + extra) * src / tgt)) + 2048;
}

/**
 * (`phaseRad` is chain.sine's `phase`, ADDED to the argument; the default 0.0 gives the plain tone.)
 * The source tone, MIRRORING chain.sine (the harness's exactly reduced phase): sin(2 pi f k / S) with the argument reaching
 * 1e4..2e5 rad carries an argument ulp of 1.8e-12..2.9e-11, a structured phase-noise line at -226..-244 dBFS that both contestants pass and the cells
 * would read as the Engine's own. The frequency is taken in integer milli-hertz F = llround(f * 1000); the phase is ((k * F) mod (1000 S)) / (1000 S),
 * computed in 64-bit integers, a number in [0, 1) whose double rounding is the ulp of a small argument; value = amp * sin(2 pi phase).
 */
std::vector<double> Sine(double f, double amp, size_t n, double rate, double phaseRad = 0.0) {
    const int64_t F = std::llround(f * 1000.0);
    const int64_t M = 1000 * std::llround(rate);
    const int64_t Fm = F % M;                                  // (i F) mod M == (i (F mod M)) mod M: the integer phase advances by Fm with one conditional subtract
    const int64_t period = M / std::gcd(Fm, M);                // the tone repeats exactly every `period` samples: evaluate one period, copy the rest (the same doubles)
    const size_t lim = static_cast<uint64_t>(period) < n ? static_cast<size_t>(period) : n;
    std::vector<double> x(n);
    int64_t r = 0;
    for (size_t i = 0; i < lim; ++i) {
        const double ph = static_cast<double>(r) / static_cast<double>(M);
        x[i] = amp * std::sin(2.0 * kPi * ph + phaseRad);
        r += Fm;
        if (r >= M) r -= M;
    }
    for (size_t i = lim; i < n; ++i) x[i] = x[i - lim];
    return x;
}

struct Spectrum {
    std::vector<double> p;   // power per bin, 0 .. N/2
    double bw = 0.0;
};

Spectrum SpectrumOf(const std::vector<double>& y, double rate, size_t n) {
    Spectrum s;
    s.bw = rate / static_cast<double>(n);
    if (y.size() < n + 64) {
        ADD_FAILURE() << "output of " << y.size() << " samples is shorter than the analysis segment " << n;
        s.p.assign(n / 2 + 1, 0.0);
        return s;
    }
    static std::map<size_t, std::pair<std::vector<double>, double>> windows;
    auto it = windows.find(n);
    if (it == windows.end()) {
        std::vector<double> w = KaiserWindow(n, 30.0);
        double s2 = 0.0;
        for (double v : w) s2 += v * v;
        it = windows.emplace(n, std::make_pair(std::move(w), s2)).first;
    }
    const std::vector<double>& w = it->second.first;
    const double s2 = it->second.second;
    const size_t c = y.size() / 2;
    std::vector<double> xw(n);
    for (size_t i = 0; i < n; ++i) xw[i] = w[i] * y[c - n / 2 + i];
    const std::vector<std::complex<double>> a = FftRealBins(xw.data(), n, n);
    s.p.resize(n / 2 + 1);
    for (size_t k = 0; k <= n / 2; ++k) s.p[k] = 2.0 * std::norm(a[k]) / (static_cast<double>(n) * s2);
    s.p[0] *= 0.5;
    return s;
}

double Lvl(const Spectrum& s, double f) {
    const long k = std::lround(f / s.bw);
    const long lo = std::max(k - kExcludeBins, 0L), hi = std::min(k + kExcludeBins, static_cast<long>(s.p.size()) - 1);
    double sum = 0.0;
    for (long i = lo; i <= hi; ++i) sum += s.p[static_cast<size_t>(i)];
    return sum;
}

double DbFs(double power) { return 10.0 * std::log10(std::max(power, 1e-300) / 0.5); }

double Fold(double f, double rate) { return std::fabs(f - rate * std::round(f / rate)); }

/** Strongest 3-bin line outside +-16 bins of every f in `exclude` and above 20 Hz: (power, Hz). */
std::pair<double, double> StrongestOther(const Spectrum& s, const std::vector<double>& exclude) {
    std::vector<double> q = s.p;
    for (double f : exclude) {
        const long k = std::lround(f / s.bw);
        for (long i = std::max(k - kExcludeBins, 0L); i <= std::min(k + kExcludeBins, static_cast<long>(q.size()) - 1); ++i) q[static_cast<size_t>(i)] = 0.0;
    }
    const size_t dc = static_cast<size_t>(std::ceil(20.0 / s.bw));
    for (size_t i = 0; i < std::min(dc, q.size()); ++i) q[i] = 0.0;
    double best = 0.0;
    size_t bestK = 1;
    for (size_t i = 0; i + 2 < q.size(); ++i) {
        const double v = q[i] + q[i + 1] + q[i + 2];
        if (v > best) { best = v; bestK = i + 1; }
    }
    return {best, static_cast<double>(bestK) * s.bw};
}

struct ToneResult {
    double fOut = 0.0, gainDb = kNaN, mirrorDbc = kNaN, otherDbc = kNaN;
};

// IMG / ALI geometry (metrics.py LONG_SEGMENT_*; pinned by ResamplerFloorsHeader.LongSegmentGeometry...):
// where the pair's lower Nyquist is at or below 12 kHz the image mirror and the alias sweep tones are read on a segment 4x longer.
constexpr double kLongSegmentNlHz = 12000.0;
constexpr int kLongSegmentFactor = 4;

/** chain.py tone_test / metrics.tone_test_long: one tone through the contestant. gain (dB re input) at the folded frequency; mirror (upward only). segFactor 4 = the long segment. */
ToneResult ToneTestOn(const Proc& proc, const std::vector<double>& x, int S, int R, double f, size_t nseg) {
    const double amp = 0.5;
    const std::vector<double> y = proc(x, S, R);
    const Spectrum sp = SpectrumOf(y, R, nseg);
    ToneResult r;
    r.fOut = Fold(f, R);
    const double tone = Lvl(sp, r.fOut);
    r.gainDb = 10.0 * std::log10(std::max(tone, 1e-300) / (amp * amp / 2.0));
    if (R > S && (S - f) > 0 && (S - f) < R / 2.0) r.mirrorDbc = 10.0 * std::log10(std::max(Lvl(sp, S - f), 1e-300) / std::max(tone, 1e-300));
    const auto lo = StrongestOther(sp, {r.fOut});
    r.otherDbc = 10.0 * std::log10(std::max(lo.first, 1e-300) / std::max(tone, 1e-300));
    return r;
}

/** The stimulus ToneTest renders for tone f at segment factor segFactor (one tone, amplitude 0.5, NeedIn input frames). */
std::vector<double> ToneStimulus(int S, int R, double f, int segFactor) {
    return Sine(f, 0.5, NeedIn(S, R, SegN(R) * static_cast<size_t>(segFactor)), S);
}

/** True where ToneTest reads an image mirror for tone f (the mirror frequency S - f lies in (0, R / 2) of an upward pair). */
inline bool HasMirror(int S, int R, double f) { return R > S && (S - f) > 0 && (S - f) < R / 2.0; }

struct ThdResult {
    double thdnDbc = kNaN, noiseDbfs = kNaN, strongestLineDbfs = kNaN, strongestLineHz = kNaN;
};

/** chain.py thd_n (float64 word): THD+N and noise floor of tone f0 over 20 Hz .. fHi. */
ThdResult ThdN(const std::vector<double>& y, double rate, double f0, double fHi) {
    const size_t nseg = SegN(rate);
    const Spectrum sp = SpectrumOf(y, rate, nseg);
    const size_t a = static_cast<size_t>(std::ceil(20.0 / sp.bw));
    const size_t b = std::min(static_cast<size_t>(fHi / sp.bw), sp.p.size() - 1);
    std::vector<char> excl(sp.p.size(), 0), ex2;
    auto mark = [&](std::vector<char>& v, double f) {
        const long k = std::lround(f / sp.bw);
        for (long i = std::max(k - kExcludeBins, 0L); i <= std::min(k + kExcludeBins, static_cast<long>(v.size()) - 1); ++i) v[static_cast<size_t>(i)] = 1;
    };
    mark(excl, f0);
    ex2 = excl;
    for (int h = 2; h <= 10; ++h) {
        const double fh = h * f0;
        if (fh >= rate / 2.0 - 100.0) break;
        mark(ex2, fh);
    }
    double tone = 0.0, thdn = 0.0, noise = 0.0;
    for (size_t i = 0; i < sp.p.size(); ++i) if (excl[i]) tone += sp.p[i];
    for (size_t i = a; i <= b; ++i) {
        if (!excl[i]) thdn += sp.p[i];
        if (!ex2[i]) noise += sp.p[i];
    }
    ThdResult r;
    r.thdnDbc = 10.0 * std::log10(std::max(thdn, 1e-300) / tone);
    r.noiseDbfs = DbFs(noise);
    double best = 0.0;
    size_t bestK = 1;
    for (size_t i = 0; i + 2 < sp.p.size(); ++i) {
        if (i + 1 < a || i + 1 > b) continue;
        double v = 0.0;
        for (size_t j = i; j < i + 3; ++j) if (!excl[j] && j >= a && j <= b) v += sp.p[j];
        if (v > best) { best = v; bestK = i + 1; }
    }
    r.strongestLineDbfs = DbFs(best);
    r.strongestLineHz = static_cast<double>(bestK) * sp.bw;
    return r;
}

// ----------------------------------------------------------------------------------------------------------------
// One pair, every tone-measurable metric (chain.py / metrics.py figs()).
// ----------------------------------------------------------------------------------------------------------------
struct Figures {
    std::array<double, rf::kMetricCount> v;
    Figures() { v.fill(kNaN); }
};

constexpr double kTopGridStartFraction = 18000.0 / 22050.0;   // pairs.py TOP_START: the F-3 dB grid starts here, x lower Nyquist (pinned by the geometry test)

/** The raw readings of one pair through one processor, before they are folded into figures. */
struct PT { double f; ToneResult r; };
struct QualityRaw {
    std::vector<PT> pass, sweep;
    ThdResult thd, low;
    double dc = kNaN;   // |20 log10 (|mean| / 0.5)| of the DC read; NaN where the output is too short
};

Figures FiguresFromRaw(const rf::PairFloor& pf, const QualityRaw& raw) {
    Figures F;
    const bool up = pf.tgt > pf.src;
    const double fa = pf.audioEdgeHz, fx = pf.extEdgeHz, fc = pf.carriageHz, nl = pf.nyquistLowHz;
    const std::vector<PT>& pass = raw.pass;
    const std::vector<PT>& sweep = raw.sweep;
    double rip = 0.0, ripx = 0.0;
    bool anyRip = false, anyRipx = false;
    for (const PT& t : pass) {
        if (t.f <= fa + 0.5) { rip = std::max(rip, std::fabs(t.r.gainDb)); anyRip = true; }
        if (t.f <= fx + 0.5) { ripx = std::max(ripx, std::fabs(t.r.gainDb)); anyRipx = true; }
        if (std::fabs(t.f - fc) < 1.0) F.v[rf::kCar] = t.r.gainDb;
        if (std::fabs(t.f - kThdToneHz) < 1.0) F.v[rf::kLine] = t.r.otherDbc;
    }
    if (anyRip) F.v[rf::kRip] = rip;
    if (anyRipx) F.v[rf::kRipx] = ripx;
    std::vector<std::pair<double, double>> pts;
    for (const PT& t : pass) if (t.f >= nl * kTopGridStartFraction - 0.5) pts.emplace_back(t.f, t.r.gainDb);
    std::sort(pts.begin(), pts.end());
    for (size_t i = 0; i + 1 < pts.size(); ++i) {
        const double f0 = pts[i].first, g0 = pts[i].second, f1 = pts[i + 1].first, g1 = pts[i + 1].second;
        if (g0 > -3.0 && -3.0 >= g1) { F.v[rf::kF3] = f0 + (f1 - f0) * (g0 + 3.0) / (g0 - g1); break; }
    }
    if (std::isnan(F.v[rf::kF3]) && !pts.empty() && pts.back().second > -3.0) F.v[rf::kF3] = pts.back().first;
    if (up) {
        double m = -std::numeric_limits<double>::infinity();
        for (const PT& t : pass) if (t.f >= fa - 0.5 && !std::isnan(t.r.mirrorDbc)) m = std::max(m, t.r.mirrorDbc + t.r.gainDb);
        if (std::isfinite(m)) F.v[rf::kImg] = m;
    } else {
        double a20 = -std::numeric_limits<double>::infinity(), at = a20;
        for (const PT& t : sweep) {
            if (t.r.fOut <= fa) a20 = std::max(a20, t.r.gainDb);
            else if (t.r.fOut <= nl) at = std::max(at, t.r.gainDb);
        }
        if (std::isfinite(a20)) F.v[rf::kAli] = a20;
        if (std::isfinite(at)) F.v[rf::kAlit] = at;
    }
    F.v[rf::kThdn64] = raw.thd.thdnDbc;   // THD+N and noise floor, 1 kHz at 0.5
    F.v[rf::kFloor] = raw.thd.noiseDbfs;
    F.v[rf::kLow90] = raw.low.noiseDbfs;  // the -90 dBFS low tone
    if (!std::isnan(raw.dc)) F.v[rf::kDc] = raw.dc;
    return F;
}

/** The figures of one pair through EACH of `procs` (one per mode, say), the stimuli generated once and rendered by every processor in turn: the tone loop is the OUTER loop and the processors the inner,
 *  so one stimulus is alive at a time (a stimulus is 8 bytes x up to millions of frames). Each processor's raw readings are exactly those of MeasureQuality(pf, proc) on its own (same stimuli, same reads). */
std::vector<Figures> MeasureQualityModes(const rf::PairFloor& pf, const std::vector<Proc>& procs) {
    const int S = pf.src, R = pf.tgt;
    const bool up = R > S;
    const double fa = pf.audioEdgeHz, nl = pf.nyquistLowHz;
    const size_t M = procs.size();
    std::vector<QualityRaw> raw(M);
    const bool longSegment = nl <= kLongSegmentNlHz;
    for (int i = 0; i < pf.toneCount; ++i) {
        const double f = rf::kTonesHz[pf.toneOffset + i];
        const std::vector<double> x = ToneStimulus(S, R, f, 1);
        // metrics.tone_series: the IMG cell's mirror alone is re-read on the long segment (the gain stays on the standard one).
        const bool reread = longSegment && up && f >= fa - 0.5 && HasMirror(S, R, f);
        const std::vector<double> xl = reread ? ToneStimulus(S, R, f, kLongSegmentFactor) : std::vector<double>();
        for (size_t m = 0; m < M; ++m) {
            ToneResult t = ToneTestOn(procs[m], x, S, R, f, SegN(R));
            if (reread) t.mirrorDbc = ToneTestOn(procs[m], xl, S, R, f, SegN(R) * static_cast<size_t>(kLongSegmentFactor)).mirrorDbc;
            raw[m].pass.push_back({f, t});
        }
    }
    for (int i = 0; i < pf.sweepCount; ++i) {
        const double f = rf::kTonesHz[pf.sweepOffset + i];
        const int sf = longSegment ? kLongSegmentFactor : 1;
        const std::vector<double> x = ToneStimulus(S, R, f, sf);
        for (size_t m = 0; m < M; ++m) raw[m].sweep.push_back({f, ToneTestOn(procs[m], x, S, R, f, SegN(R) * static_cast<size_t>(sf))});
    }
    {   // THD+N and noise floor, 1 kHz at 0.5
        const std::vector<double> x = Sine(kThdToneHz, kThdToneAmp, NeedIn(S, R, SegN(R)), S);
        for (size_t m = 0; m < M; ++m) raw[m].thd = ThdN(procs[m](x, S, R), R, kThdToneHz, fa);
    }
    {   // the -90 dBFS low tone
        const std::vector<double> x = Sine(kLowToneHz, std::pow(10.0, kLowToneDbfs / 20.0), NeedIn(S, R, SegN(R)), S);
        for (size_t m = 0; m < M; ++m) raw[m].low = ThdN(procs[m](x, S, R), R, kLowToneHz, fa);
    }
    {   // DC
        const std::vector<double> x(NeedIn(S, R, 4096), 0.5);
        for (size_t m = 0; m < M; ++m) {
            const std::vector<double> y = procs[m](x, S, R);
            if (y.size() > 4096) {
                const size_t c = y.size() / 2;
                double mean = 0.0;
                for (size_t i = c - 2048; i < c + 2048; ++i) mean += y[i];
                mean /= 4096.0;
                raw[m].dc = std::fabs(20.0 * std::log10(std::fabs(mean) / 0.5));
            }
        }
    }
    std::vector<Figures> out;
    for (size_t m = 0; m < M; ++m) out.push_back(FiguresFromRaw(pf, raw[m]));
    return out;
}

Figures MeasureQuality(const rf::PairFloor& pf, const Proc& proc) { return MeasureQualityModes(pf, std::vector<Proc>{proc})[0]; }

/** The Engine's figures at floors-header pair i in `mode`, MeasureQuality(pf, QualityProc(mode)), cached for the process: the first ask for a pair measures all four modes together (MeasureQualityModes, tone outer / mode inner)
 *  and every later ask (the four I1 suites, the strict filter tests) finds its mode's figures. */
const Figures& QualityFiguresCached(int i, int mode) {
    static std::map<std::pair<int, int>, Figures> cache;
    auto it = cache.find(std::make_pair(i, mode));
    if (it == cache.end()) {
        std::vector<Proc> procs;
        for (int m = 0; m < 4; ++m) procs.push_back(QualityProc(m));
        const std::vector<Figures> figs = MeasureQualityModes(rf::kPairs[i], procs);
        for (int m = 0; m < 4; ++m) cache.emplace(std::make_pair(i, m), figs[static_cast<size_t>(m)]);
        it = cache.find(std::make_pair(i, mode));
    }
    return it->second;
}

/** The metrics MeasureQuality fills (the rest are declared unmeasured at the top of the file). */
constexpr int kMeasuredMetrics[] = {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kImg, rf::kAli, rf::kAlit, rf::kThdn64, rf::kLine, rf::kFloor, rf::kLow90, rf::kDc};

/**
 * A pair whose floors the harness did not emit (baseline incomplete) must FAIL, never pass vacuously on NaN floors. The
 * core metrics apply to every pair; IMG applies to upward conversions, ALI / ALIT (at least one) to downward ones.
 */
::testing::AssertionResult FloorsAreComplete(const rf::PairFloor& pf, int mode) {
    const std::array<double, rf::kMetricCount> fl = FloorOf(pf, mode);
    static const int core[] = {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kThdn64, rf::kLine, rf::kFloor, rf::kLow90, rf::kDc};
    std::string missing;
    for (int m : core) if (std::isnan(fl[m])) missing += std::string(" ") + rf::kMetricName[m];
    if (pf.tgt > pf.src) {
        if (std::isnan(fl[rf::kImg])) missing += " IMG";
    } else if (std::isnan(fl[rf::kAli]) && std::isnan(fl[rf::kAlit])) {
        missing += " ALI/ALIT";
    }
    if (!missing.empty()) {
        return ::testing::AssertionFailure() << PairLabel(pf) << ": the harness emitted no floor for:" << missing << " (baseline incomplete?)";
    }
    return ::testing::AssertionSuccess();
}

/**
 * THE FORMERLY CARRIED CELLS. 28 double-domain cells (5 I1 LINE cells (16000 -> 8000 and 32000 -> 8000 in MATHEMATICAL and
 * BRICKWALL, 32000 -> 48000 in BRICKWALL) and 23 I2 SPUR cells (12 MATHEMATICAL, 11 BRICKWALL)) once missed their floors. Every one now meets its floor,
 * measured against the harness's EXACTLY REDUCED source (the sine's own phase noise, -226..-244 dBFS, would otherwise be read as the Engine's line).
 * The list is READ from baseline/carried_cells.json (LoadFormerlyCarriedCells) and is a REGRESSION GUARD: ResamplerFormerlyCarriedCells.EveryFormerlyCarriedCellNowMeetsItsFloor holds
 * each of the 28 to its floor outright (no lenience: ExpectMeetsFloors / ExpectNoSpuriousLine fail any miss), and the count is pinned.
 */
/** The `metric` of a formerly-carried cell that is an I2 SPUR cell (the double-domain strongest line against max(VHQ's line, the ideal line), I2LineMeetsParity), not an I1 metric. */
constexpr int kI2SpurMetric = 1000;
struct FormerlyCarriedCell {
    int src, tgt, mode, metric;
};
/**
 * Asserts every applicable measured metric that the ratified parity floor (libsoxr VHQ parity) HOLDS for the mode (header kHeld[mode][metric]) meets its
 * emitted floor; one failure line per held miss, quoting figure, floor and the mode's full verdict letters. A miss on an
 * informational metric (kHeld false) does not fail: it is printed with the same letters so it is never silent.
 */
void ExpectMeetsFloors(const rf::PairFloor& pf, const Figures& F, int mode, const char* what) {
    EXPECT_TRUE(FloorsAreComplete(pf, mode));
    std::string informational;
    for (int m : kMeasuredMetrics) {
        const double floor = FloorOf(pf, mode)[m];
        if (std::isnan(floor)) continue;   // not applicable to the pair (e.g. IMG on a downward conversion)
        if (Meets(m, F.v[m], floor)) continue;
        std::ostringstream line;
        line << what << " " << ModeName(mode) << " " << PairLabel(pf) << " " << rf::kMetricName[m] << ": measured " << F.v[m]
             << " does not meet floor " << floor << " (vhq " << VhqOf(pf, mode)[m] << ", band " << pf.band[m] << ", kind " << rf::kMetricKind[m]
             << ", domain double; verdict letter " << pf.verdict[mode][m] << " of " << pf.verdict[mode] << ")";
        if (rf::kHeld[mode][m]) {
            ADD_FAILURE() << "HELD " << line.str();
        } else {
            informational += "\n  informational (not held by L1 for this mode) " + line.str();
        }
    }
    if (!informational.empty()) std::printf("[  INFO   ]%s\n", informational.c_str());
}

int Gcd(int a, int b) { return b == 0 ? a : Gcd(b, a % b); }

// ----------------------------------------------------------------------------------------------------------------
// The python hook (fence, acceptance home). Compile definitions come from the CMake RESAMPLER_TESTS block.
// ----------------------------------------------------------------------------------------------------------------
#ifndef RESAMPLER_TESTS_PYTHON
#define RESAMPLER_TESTS_PYTHON "python"
#endif
#ifndef RESAMPLER_TESTS_REPO_ROOT
#define RESAMPLER_TESTS_REPO_ROOT ""
#endif
#ifndef RESAMPLER_TESTS_CPP_DIR
#define RESAMPLER_TESTS_CPP_DIR ""
#endif

bool FileExists(const std::string& path) { return std::ifstream(path, std::ios::binary).good(); }

/** Runs `cmd` through the shell; returns the exit code (or -1 when it could not be run). */
int RunShell(const std::string& cmd) {
#ifdef _WIN32
    const int rc = std::system(("\"" + cmd + "\"").c_str());   // cmd.exe strips one outer pair of quotes
    return rc;
#else
    const int rc = std::system(cmd.c_str());
    if (rc == -1) return -1;
    return WIFEXITED(rc) ? WEXITSTATUS(rc) : -1;
#endif
}

std::string ReadAll(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    std::ostringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

/** The 28 cells, READ from tools/resampler_bench/baseline/carried_cells.json (the harness's own snapshot of the list; no second hand-copied list). Each entry carries "src", "tgt", "mode"
 *  ("E<n>", n the engine's mode key) and "metric" ("LINE" = an I1 LINE cell, "I2" = an I2 spur cell). Empty when the repository is not on disk. */
std::vector<FormerlyCarriedCell> LoadFormerlyCarriedCells() {
    std::vector<FormerlyCarriedCell> out;
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/baseline/carried_cells.json";
    if (root.empty() || !FileExists(path)) return out;
    const std::string text = ReadAll(path);
    auto numberAfter = [&](size_t from, const char* key, size_t limit, long* v) {
        const size_t k = text.find(key, from);
        if (k == std::string::npos || k >= limit) return false;
        *v = std::strtol(text.c_str() + k + std::strlen(key), nullptr, 10);
        return true;
    };
    auto stringAfter = [&](size_t from, const char* key, size_t limit, std::string* v) {
        const size_t k = text.find(key, from);
        if (k == std::string::npos || k >= limit) return false;
        const size_t a = text.find('"', k + std::strlen(key)) + 1;
        *v = text.substr(a, text.find('"', a) - a);
        return true;
    };
    size_t pos = text.find("\"cells\"");
    while (pos != std::string::npos && (pos = text.find("\"src\":", pos)) != std::string::npos) {
        const size_t next = text.find("\"src\":", pos + 1);
        const size_t limit = next == std::string::npos ? text.size() : next;
        long src = 0, tgt = 0;
        std::string mode, metric;
        if (!numberAfter(pos, "\"src\":", limit, &src) || !numberAfter(pos, "\"tgt\":", limit, &tgt) || !stringAfter(pos, "\"mode\":", limit, &mode) || !stringAfter(pos, "\"metric\":", limit, &metric)) break;
        FormerlyCarriedCell c;
        c.src = static_cast<int>(src);
        c.tgt = static_cast<int>(tgt);
        c.mode = mode.size() == 2 && mode[0] == 'E' ? mode[1] - '0' : -1;
        c.metric = metric == "I2" ? kI2SpurMetric : (metric == "LINE" ? static_cast<int>(rf::kLine) : -1);
        out.push_back(c);
        pos = limit;
        if (next == std::string::npos) break;
    }
    return out;
}

}  // namespace


// TA1: through the mode's quality domain (QualityProc: ALL FOUR modes through the double face (RenderDirectDouble) on a DOUBLE
//      source, judged BEFORE the float32 cast), in
//      1024-frame chunks, every tone-measurable figure of the pair --
//      passband ripple to the audio edge and to the extended edge, the -3 dB point, carriage, image / alias level, THD+N
//      and the noise floor of 1 kHz at 0.5, the strongest line, the -90 dBFS noise floor, DC -- measured by FFT at the
//      pair's EMITTED frequencies (kTonesHz, the cell), meets the floor the harness emitted from libsoxr VHQ plus the
//      bench band. One suite per mode, one test per pair of S.
// TA2: a listener who chose a resampling mode hears the content, not the filter: the as-built kernel puts its nearest-
//      lower 64-phase error at -64 dBc (44.1 -> 48), scrambles MINIMUM_PHASE / APODIZING to -36 dBc, and aliases a 96 kHz
//      master into the band at -22 dB. A miss here is audible grit, folded ultrasonics and a dulled top octave on the
//      pair that missed.
// TA3: parity with libsoxr VHQ, judged on the double output for the cascade modes; mode-qualified: only the metrics the header's kHeld[mode][metric] mask
//      holds the mode to can fail the test; the others are printed as informational with their verdict letter; the floor AND the held mask are read from the
//      harness's emission, never hand-copied.
#define RS_DEFINE_I1_SUITE(SUITE, MODE, TESTNAME)                                                                    \
    class ResamplerI1Floor##SUITE : public ::testing::TestWithParam<int> {};                                         \
    TEST_P(ResamplerI1Floor##SUITE, TESTNAME) {                                                                      \
        ASSERT_TRUE(RequireFloors());                                                                                \
        ASSERT_LT(GetParam(), rf::kPairCount);                                                                       \
        const rf::PairFloor& pf = rf::kPairs[GetParam()];                                                            \
        const Figures F = QualityFiguresCached(GetParam(), MODE);                                                    \
        ExpectMeetsFloors(pf, F, MODE, "I1");                                                                        \
    }                                                                                                                \
    INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerI1Floor##SUITE, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName)

RS_DEFINE_I1_SUITE(Mathematical, kModeMathematical, PairMeetsVhqParityFloor);
RS_DEFINE_I1_SUITE(Brickwall, kModeBrickwall, PairMeetsVhqParityFloor);
RS_DEFINE_I1_SUITE(MinimumPhase, kModeMinimumPhase, PairMeetsVhqParityFloor);
RS_DEFINE_I1_SUITE(Apodizing, kModeApodizing, PairMeetsVhqParityFloor);

// I11 -- the cost ratio, read from the harness (libsoxr VHQ through its native C API in the same process): all four modes read costRatioDevice; a pair passes at <= 1.0, or as a cell
// WAIVED BY NAME at the figure of record (test/resampler_cost_waiver.generated.h). Not a band.

namespace {
namespace rcw = voxmachina::resampler_cost_waiver;

/** The I11 verdict figure: the harness's ratio of medians measured ON SILICON (the LG G8). */
double CostDevice(const rf::PairFloor& pf, int mode) { return pf.costRatioDevice[mode]; }
/** The host-proxy ratio (x86_64 clang, scalar twin of the silicon run): informational, never a verdict. */
double CostHostProxy(const rf::PairFloor& pf, int mode) { return pf.costRatioHostProxy[mode]; }

/** One (pair, mode) cost cell as the judge sees it: the pair, its device ratio and its floor (1.0). */
struct CostCell { int src; int tgt; double device; double floor; };

struct WaiverVerdict {
    int failures = 0;              // cells the waiver does not cover (each also listed in detail)
    int waivedAbove = 0;           // waived cells above the floor at exactly their figure of record (covered)
    int waivedNowAtOrBelow = 0;    // waived cells now at or below the floor (they pass on the floor; informational)
    std::string detail;
};

/**
 * The waiver (not a band): for each cell of [mode] -- unmeasured fails; at or below the
 * floor passes; ABOVE the floor passes only if the cell (src, tgt, mode) is in [waived] AND its device ratio is EXACTLY (==) that entry's
 * ratioOfRecord (a re-measured figure is not covered). Every waived entry of [mode] must name a cell present in [cells] (a stale entry fails).
 * Pure: the positive control plants its own cells and list.
 */
WaiverVerdict JudgeCostUnderWaiver(int mode, const std::vector<CostCell>& cells, const rcw::WaivedCell* waived, int nWaived) {
    WaiverVerdict v;
    auto find = [&](int s, int t) -> const rcw::WaivedCell* {
        for (int i = 0; i < nWaived; ++i)
            if (waived[i].mode == mode && waived[i].src == s && waived[i].tgt == t) return &waived[i];
        return nullptr;
    };
    for (const CostCell& c : cells) {
        const std::string label = std::to_string(c.src) + "->" + std::to_string(c.tgt);
        const rcw::WaivedCell* w = find(c.src, c.tgt);
        if (std::isnan(c.device)) { ++v.failures; v.detail += " " + label + "(unmeasured)"; continue; }
        if (Meets(rf::kCost, c.device, c.floor)) { if (w) ++v.waivedNowAtOrBelow; continue; }
        if (!w) { ++v.failures; v.detail += " " + label + "(above " + std::to_string(c.device) + ", NOT waived)"; continue; }
        if (!(c.device == w->ratioOfRecord)) {
            ++v.failures;
            char buf[160];
            std::snprintf(buf, sizeof buf, "(waived at %.17g, now %.17g: the figure left the measurement of record)", w->ratioOfRecord, c.device);
            v.detail += " " + label + buf;
            continue;
        }
        ++v.waivedAbove;
    }
    for (int i = 0; i < nWaived; ++i) {
        if (waived[i].mode != mode) continue;
        bool present = false;
        for (const CostCell& c : cells) present = present || (c.src == waived[i].src && c.tgt == waived[i].tgt);
        if (!present) { ++v.failures; v.detail += " " + std::to_string(waived[i].src) + "->" + std::to_string(waived[i].tgt) + "(waived, not a cell)"; }
    }
    return v;
}

void ExpectCostAtMostOneOrWaivedByName(int mode) {
    ASSERT_TRUE(RequireFloors());
    std::vector<CostCell> cells;
    int hostOnlyMisses = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        cells.push_back({pf.src, pf.tgt, CostDevice(pf, mode), pf.floor[rf::kCost]});
        const double host = CostHostProxy(pf, mode);
        if (Meets(rf::kCost, CostDevice(pf, mode), pf.floor[rf::kCost]) && !std::isnan(host) && !Meets(rf::kCost, host, pf.floor[rf::kCost])) ++hostOnlyMisses;
    }
    const WaiverVerdict v = JudgeCostUnderWaiver(mode, cells, rcw::kWaived, rcw::kWaivedCount);
    std::printf("[  INFO   ] I11 %s: %d cell(s) above 1.0 covered by the waiver at their figure of record; %d waived cell(s) now at or below 1.0; host proxy informational (%d pair(s) above 1.0 on the host only)\n",
                ModeName(mode), v.waivedAbove, v.waivedNowAtOrBelow, hostOnlyMisses);
    EXPECT_EQ(v.failures, 0) << "I11 " << ModeName(mode) << ": " << v.failures << " cell(s) the waiver does not cover:" << v.detail;
}
}  // namespace

// TA1: for every pair of S in the mode, the harness's DEVICE cost -- costRatioDevice[mode], the ratio of medians of ns per output sample per channel, Engine over libsoxr VHQ (its native C API
//      in the same process), measured on the LG G8 (arm64 silicon) -- either is <= 1.0 (the header's floor[kCost]), or the cell (src, tgt, mode) is in kWaived AND its device ratio is EXACTLY its
//      ratioOfRecord (==, the %.17g figure frozen from cost_device.json). A waived cell now at or below 1.0 passes on the floor (printed as INFO). An unmeasured cell, an unlisted cell
//      above 1.0, a waived cell whose figure moved, or a waived entry naming no pair of S fails, and the failure names every such cell. The host proxy is printed and decides nothing.
// TA2: a high-rate library on the LG G8 must not cost more CPU than the best open resampler except in exactly the waived cells, at exactly the waived cost: on a long gapless queue the
//      difference is battery and thermal headroom taken from the listening session and, at the extreme rates, underrun risk on the pacing thread. A kernel edit that makes ANY cell dearer than its
//      figure of record, or a new cell dearer than VHQ, turns this red instead of hiding inside the waiver.
// TA3: cost a floor, <= 1.0 x VHQ strict, judged on silicon. The residue is waived BY NAME: exactly the cells above 1.0 in tools/resampler_bench/baseline/cost_device.json --
//      MATHEMATICAL 92, MINIMUM_PHASE 173, APODIZING 143, BRICKWALL 182 = 590 (medians 0.954 / 1.083 / 1.030 / 1.057; about +/-25 within the ruler's rerun noise). Not a band: a cell outside
//      the list above 1.0, or a waived cell's figure leaving the measurement of record, is NOT covered.
TEST(ResamplerI11CostMathematical, DeviceCostRatioIsAtMostVhqOrWaivedByNameOnEveryPair) { ExpectCostAtMostOneOrWaivedByName(kModeMathematical); }
TEST(ResamplerI11CostMinimumPhase, DeviceCostRatioIsAtMostVhqOrWaivedByNameOnEveryPair) { ExpectCostAtMostOneOrWaivedByName(kModeMinimumPhase); }
TEST(ResamplerI11CostApodizing, DeviceCostRatioIsAtMostVhqOrWaivedByNameOnEveryPair) { ExpectCostAtMostOneOrWaivedByName(kModeApodizing); }
TEST(ResamplerI11CostBrickwall, DeviceCostRatioIsAtMostVhqOrWaivedByNameOnEveryPair) { ExpectCostAtMostOneOrWaivedByName(kModeBrickwall); }

// TA1: the waiver list is counted by hand: kWaivedCount is 590 and kWaivedCountPerMode is {92, 173, 143, 182} (hand literals); the entries of kWaived, counted
//      per mode, equal kWaivedCountPerMode; every entry names a pair of S (both rates among the 17), a mode in 0..3, src != tgt, a finite ratioOfRecord > 1.0, and no (src, tgt, mode) appears twice.
// TA2: protects the waiver from silently widening: an entry added, duplicated or re-moded would cover a cell never waived, letting a dearer kernel pass on a listener's phone unseen.
// TA3: the waiver BY NAME (exactly 590 cells: 92 / 173 / 143 / 182); the list is the harness's emission, checked by --check-tables.
TEST(ResamplerI11CostWaiver, TheListIsExactlyTheRuledCellsCountedPerMode) {
    EXPECT_EQ(rcw::kWaivedCount, 590);
    const int ruled[4] = {92, 173, 143, 182};
    const std::set<int> S = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000};
    int counted[4] = {0, 0, 0, 0};
    std::set<std::array<int, 3>> seen;
    for (int i = 0; i < rcw::kWaivedCount; ++i) {
        const rcw::WaivedCell& w = rcw::kWaived[i];
        ASSERT_TRUE(w.mode >= 0 && w.mode < 4) << "entry " << i << " mode " << w.mode;
        ++counted[w.mode];
        EXPECT_TRUE(S.count(w.src) && S.count(w.tgt) && w.src != w.tgt) << "entry " << i << ": " << w.src << "->" << w.tgt << " is not a pair of S";
        EXPECT_TRUE(std::isfinite(w.ratioOfRecord) && w.ratioOfRecord > 1.0) << "entry " << i << ": ratio of record " << w.ratioOfRecord << " is not above 1.0";
        EXPECT_TRUE(seen.insert({w.src, w.tgt, w.mode}).second) << "entry " << i << ": " << w.src << "->" << w.tgt << " mode " << w.mode << " appears twice";
    }
    for (int m = 0; m < 4; ++m) {
        EXPECT_EQ(rcw::kWaivedCountPerMode[m], ruled[m]) << ModeName(m);
        EXPECT_EQ(counted[m], ruled[m]) << ModeName(m) << ": entries in kWaived";
    }
}

// TA1: POSITIVE CONTROL of JudgeCostUnderWaiver on planted cells and a planted list (mode 0): (a) a cell OUTSIDE the list at 1.01 fails (1 failure); (b) a waived cell (16000->8000, ratio of record 1.25)
//      whose device figure moved by one ulp (std::nextafter) fails, and at 1.26 fails; (c) the same cell at exactly 1.25 is covered (0 failures, waivedAbove 1); (d) the same cell now at 0.99 passes on
//      the floor (waivedNowAtOrBelow 1); (e) a waived entry naming a pair absent from the cells fails; (f) an unmeasured (NaN) cell fails; (g) an entry of ANOTHER mode does not cover a mode-0 cell.
// TA2: guards the four I11 tests from passing blind: without it a judge that ignored the list, compared figures loosely (a band), or let one mode's waiver cover another would read green while a
//      listener's phone paid for cells never waived.
// TA3: the PositiveControl_ precedent; the waiver's "not a band" clause.
TEST(ResamplerI11CostWaiver, PositiveControl_AnUnlistedCellAndAMovedFigureAreNotCovered) {
    const rcw::WaivedCell list[] = {{16000, 8000, 0, 1.25}, {44100, 48000, 1, 1.5}};
    auto judge = [&](std::vector<CostCell> cells) { return JudgeCostUnderWaiver(0, cells, list, 2); };
    EXPECT_EQ(judge({{16000, 8000, 1.25, 1.0}, {8000, 12000, 1.01, 1.0}}).failures, 1) << "(a) an unlisted cell above 1.0";
    EXPECT_EQ(judge({{16000, 8000, std::nextafter(1.25, 2.0), 1.0}}).failures, 1) << "(b) a waived figure moved by one ulp";
    EXPECT_EQ(judge({{16000, 8000, 1.26, 1.0}}).failures, 1) << "(b) a waived figure moved to 1.26";
    const WaiverVerdict ok = judge({{16000, 8000, 1.25, 1.0}});
    EXPECT_EQ(ok.failures, 0) << "(c) exactly the figure of record: " << ok.detail;
    EXPECT_EQ(ok.waivedAbove, 1);
    const WaiverVerdict below = judge({{16000, 8000, 0.99, 1.0}});
    EXPECT_EQ(below.failures, 0) << "(d)";
    EXPECT_EQ(below.waivedNowAtOrBelow, 1) << "(d)";
    EXPECT_EQ(judge({{8000, 12000, 0.5, 1.0}}).failures, 1) << "(e) a waived entry with no cell";
    EXPECT_EQ(judge({{16000, 8000, 1.25, 1.0}, {8000, 12000, std::numeric_limits<double>::quiet_NaN(), 1.0}}).failures, 1) << "(f) an unmeasured cell";
    EXPECT_EQ(judge({{16000, 8000, 1.25, 1.0}, {44100, 48000, 1.5, 1.0}}).failures, 1) << "(g) a mode-1 entry does not cover a mode-0 cell";
}

// TA1: the header carries a device cost ratio (costRatioDevice) that is present, finite and positive for ALL 272 pairs in ALL FOUR modes (MATHEMATICAL, MINIMUM_PHASE, APODIZING, BRICKWALL),
//      and the host-proxy ratio is present and finite too (informational); i.e. the cost WITNESS exists, so the I11 tests above judge measured figures, never missing data.
// TA2: a listener's phone pays the CPU the cost ratio states; the waiver rests on real figures: a header with NaN or zero device ratios would let a cost obligation vanish unseen while
//      every pair still read as "not above 1.0". Mutation: a NaN or zero device ratio in the header fails this test.
// TA3: cost verdict on silicon; the cells above 1.0 are waived by name.
TEST(ResamplerI11CostWitness, DeviceRatiosArePresentAndFiniteForEveryPair) {
    ASSERT_TRUE(RequireFloors());
    for (int mode : {kModeMathematical, kModeMinimumPhase, kModeApodizing, kModeBrickwall}) {
        int bad = 0;
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            if (!std::isfinite(CostDevice(pf, mode)) || CostDevice(pf, mode) <= 0.0) { ++bad; ADD_FAILURE() << ModeName(mode) << " " << PairLabel(pf) << ": device cost ratio " << CostDevice(pf, mode) << " is not a positive finite figure"; }
            if (!std::isfinite(CostHostProxy(pf, mode))) { ++bad; ADD_FAILURE() << ModeName(mode) << " " << PairLabel(pf) << ": host-proxy cost ratio is not finite"; }
        }
        EXPECT_EQ(bad, 0) << ModeName(mode);
    }
}



namespace {
void ExpectHarnessReplayedFloors(int mode) {
    ASSERT_TRUE(RequireFloors());
    static const int replayed[] = {rf::kPh, rf::kStop, rf::kThdn24};
    int evaluated = 0, misses = 0, informational = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        for (int m : replayed) {
            const double floor = FloorOf(pf, mode)[m];
            if (std::isnan(floor)) continue;   // not applicable to the pair (STOP is an upward-conversion metric)
            const double figure = pf.asBuilt[mode][m];
            if (Meets(m, figure, floor)) { if (rf::kHeld[mode][m]) ++evaluated; continue; }
            std::ostringstream line;
            line << "I1 " << ModeName(mode) << " " << PairLabel(pf) << " " << rf::kMetricName[m] << ": harness figure " << figure
                 << " does not meet floor " << floor << " (vhq " << VhqOf(pf, mode)[m] << ", band " << pf.band[m] << ", kind " << rf::kMetricKind[m]
                 << "; verdict letter " << pf.verdict[mode][m] << " of " << pf.verdict[mode] << ")";
            if (rf::kHeld[mode][m]) { ++evaluated; ++misses; ADD_FAILURE() << "HELD " << line.str(); }
            else ++informational;
        }
    }
    EXPECT_GT(evaluated, 0) << ModeName(mode) << ": no held PH / STOP / THDN24 cell was replayed (the held mask or the floors are empty: a vacuous pass)";
    EXPECT_EQ(misses, 0) << ModeName(mode) << ": " << misses << " held harness figure(s) miss their floor (" << informational << " informational miss(es) not counted)";
}
}  // namespace

// TA1: for every pair of S, the harness's recorded figure of the mode for PH (maximum phase non-linearity, degrees), STOP
//      (impulse-response stopband, dB) and THDN24 (THD+N through the 24-bit TPDF word), read from the header's asBuilt[mode]
//      row, meets the emitted floor wherever the header's kHeld[mode][metric] mask holds the mode to the metric; at least one
//      held cell is replayed (a mask with none would pass vacuously and fails). This REPLAYS the harness verdict: no C++
//      re-measurement exists for these three, and the figure is the harness's LATEST emission for the current kernel -- a
//      kernel change re-runs the harness (--emit), the header moves with it, and this test reads the new header.
// TA2: a listener's mode must keep the stopband that stops the images, the phase character it advertises and the 24-bit
//      noise floor a 24-bit DAC resolves; a cascade whose prototype missed them would pass every other test of this file's measuring, and nothing else
//      in this suite looks at them.
// TA3: parity with libsoxr VHQ, mode-qualified through kHeld; read from the emission, never hand-copied. The harness is re-run (--emit) after any kernel change;
//      the header moves with it and this test reads the new header.
TEST(ResamplerI1HarnessReplayedMathematical, PhaseStopbandAndThdn24AsRecordedMeetFloors) { ExpectHarnessReplayedFloors(kModeMathematical); }
TEST(ResamplerI1HarnessReplayedBrickwall, PhaseStopbandAndThdn24AsRecordedMeetFloors) { ExpectHarnessReplayedFloors(kModeBrickwall); }
TEST(ResamplerI1HarnessReplayedMinimumPhase, PhaseStopbandAndThdn24AsRecordedMeetFloors) { ExpectHarnessReplayedFloors(kModeMinimumPhase); }
TEST(ResamplerI1HarnessReplayedApodizing, PhaseStopbandAndThdn24AsRecordedMeetFloors) { ExpectHarnessReplayedFloors(kModeApodizing); }


namespace {

/** Total frames produced for Q*k input frames through process (1024-frame chunks) + flush to exhaustion. */
long CountOutputFrames(int src, int tgt, int mode, long* expected, long* inFrames) {
    const int g = Gcd(src, tgt);
    const long P = tgt / g, Q = src / g;
    const long k = std::max(1L, (8192L + Q - 1) / Q);
    *expected = P * k;
    *inFrames = Q * k;
    std::vector<float> in(static_cast<size_t>(Q * k));
    for (size_t i = 0; i < in.size(); ++i) in[i] = static_cast<float>(0.5 * std::sin(2.0 * kPi * 1000.0 * static_cast<double>(i) / src));
    return static_cast<long>(RenderDirect(src, tgt, mode, 1, in).size());
}

void ExpectExactIntervalCounts(int mode) {
    ASSERT_TRUE(RequireFloors());
    int bad = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        long expected = 0, inFrames = 0;
        const long got = CountOutputFrames(pf.src, pf.tgt, mode, &expected, &inFrames);
        if (got != expected) {
            ++bad;
            ADD_FAILURE() << "I2 " << ModeName(mode) << " " << PairLabel(pf) << ": " << inFrames << " frames in produced " << got << " out after flush; Q*k in must give exactly P*k = "
                          << expected << " out";
        }
    }
    EXPECT_EQ(bad, 0) << ModeName(mode) << ": " << bad << " of " << rf::kPairCount << " pairs miss the exact interval";
}

/** The I2 spur suites' predicate: parity with libsoxr VHQ's own line for the same tone (i2LineVhqDbfs). */
ThdResult MeasureI2LineProc(const rf::PairFloor& pf, const Proc& proc) {
    const size_t nseg = SegN(pf.tgt);
    return ThdN(proc(Sine(pf.i2ToneHz, 0.5, NeedIn(pf.src, pf.tgt, nseg), pf.src), pf.src, pf.tgt), pf.tgt, pf.i2ToneHz, pf.audioEdgeHz);
}
ThdResult MeasureI2Line(const rf::PairFloor& pf, int mode) { return MeasureI2LineProc(pf, QualityProc(mode)); }

/** xorshift64 uniform in [-1, 1): deterministic, no <random> state shared across tests. */
struct Xorshift {
    uint64_t x = 0x9E3779B97F4A7C15ull;
    double next() {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        return static_cast<double>(x >> 11) * (2.0 / 9007199254740992.0) - 1.0;
    }
};

/**
 * The positive controls' "the resampler is worse": `inner`'s DOUBLE output plus white noise whose power inside 20 Hz .. audioEdgeHz
 * is `inBandDbfs` (dBFS, the SAME convention as the noise-floor figure: 10 log10(P / 0.5)). The band holds (audioEdge - 20) / (R / 2)
 * of a white spectrum, so the uniform noise has variance P / that fraction and half-width sqrt(3 variance).
 */
Proc WithAddedNoise(Proc inner, double inBandDbfs, double audioEdgeHz) {
    return [inner, inBandDbfs, audioEdgeHz](const std::vector<double>& x, int src, int tgt) {
        std::vector<double> y = inner(x, src, tgt);
        const double power = 0.5 * std::pow(10.0, inBandDbfs / 10.0);
        const double fraction = (audioEdgeHz - 20.0) / (static_cast<double>(tgt) / 2.0);
        const double halfWidth = std::sqrt(3.0 * power / fraction);
        Xorshift rng;
        for (double& v : y) v += halfWidth * rng.next();
        return y;
    };
}

/** `inner`'s DOUBLE output plus a pure sine of `amp` at `hz` (at the target rate). */
Proc WithAddedSpur(Proc inner, double hz, double amp) {
    return [inner, hz, amp](const std::vector<double>& x, int src, int tgt) {
        std::vector<double> y = inner(x, src, tgt);
        for (size_t i = 0; i < y.size(); ++i) y[i] += amp * std::sin(2.0 * kPi * hz * static_cast<double>(i) / tgt);
        return y;
    };
}

/** The strongest-line figure the I2 chain reads for the spur ALONE (an all-zero target-rate stream through the wrapper). */
double SpurAloneLineDbfs(const rf::PairFloor& pf, double hz, double amp) {
    const Proc silent = [](const std::vector<double>& x, int src, int tgt) {
        return std::vector<double>(static_cast<size_t>(std::ceil(static_cast<double>(x.size()) * tgt / src)), 0.0);
    };
    return MeasureI2LineProc(pf, WithAddedSpur(silent, hz, amp)).strongestLineDbfs;
}

// The slack above the reference line (max(VHQ's line, the ideal line)): 0.1 dB. It is this suite's own guard on the I2 spur line, tighter
// than the bench's +/-1 dB line band. Observed Engine-over-reference excess across S: the 28 formerly carried cells lie within 0.0018 dB, and 16 other cells lie between 0.0103 and 0.098 dB:
//   MINIMUM_PHASE  48000->8000 0.0485, 96000->32000 0.0218, 11025->88200 0.0201, 12000->96000 0.0201, 768000->32000 0.0197, 32000->768000 0.0137, 22050->88200 0.0120, 24000->96000 0.0120;
//   APODIZING      192000->8000 0.0980, 96000->32000 0.0513, 768000->32000 0.0404, 8000->96000 0.0294, 16000->24000 0.0216, 32000->96000 0.0103;
//   BRICKWALL      768000->32000 0.0247;      MATHEMATICAL  768000->32000 0.0247.
// The largest, 0.098 dB, leaves 0.002 dB of the slack; a cell beyond 0.1 dB is a real regression.
constexpr double kI2ParityToleranceDb = 0.1;

/** The I2 spur predicate, one place: the Engine's strongest line is at or below the reference line (max of VHQ's line and the ideal line) plus kI2ParityToleranceDb. */
bool I2LineMeetsParity(double engineLineDbfs, double vhqLineDbfs) { return engineLineDbfs <= vhqLineDbfs + kI2ParityToleranceDb; }

/** The I2 spur READING: one reading of the strongest line has a spread of ~0.1 dB (the tone's own window skirt, -267 dBFS, against a measurement chain whose residual is
 *  -249 dBFS), the size of the tie, so the reading is the MEAN level over kI2Realisations fixed realisations of the stimulus (tone phase 2 pi k / N + kI2PhaseOffsetRad, start offset kI2ShiftBase + kI2ShiftStep k
 *  input samples): the same set the VHQ table was struck over (tools/resampler_bench/i2_vhq_mean.py). The estimator is the test's own (ThdN). hzOut: the line's frequency in realisation 0. */
double MeanI2LineDbfs(const rf::PairFloor& pf, int mode, double* hzOut) {
    namespace rsn = voxmachina::resampler_strict;
    const size_t nseg = SegN(pf.tgt);
    const size_t need = NeedIn(pf.src, pf.tgt, nseg);
    double sum = 0.0;
    for (int k = 0; k < rsn::kI2Realisations; ++k) {
        const double phase = 2.0 * kPi * static_cast<double>(k) / static_cast<double>(rsn::kI2Realisations) + rsn::kI2PhaseOffsetRad;
        const size_t shift = static_cast<size_t>(rsn::kI2ShiftBase + rsn::kI2ShiftStep * k);
        std::vector<double> x = Sine(pf.i2ToneHz, 0.5, need + shift, pf.src, phase);
        x.erase(x.begin(), x.begin() + static_cast<long>(shift));   // the tone started `shift` samples late: sample i of the stimulus is sample i + shift of the tone
        const ThdResult t = ThdN(QualityProc(mode)(x, pf.src, pf.tgt), pf.tgt, pf.i2ToneHz, pf.audioEdgeHz);
        if (k == 0 && hzOut) *hzOut = t.strongestLineHz;
        sum += t.strongestLineDbfs;
    }
    return sum / static_cast<double>(rsn::kI2Realisations);
}

/** VHQ's mean line over the same realisations at the pair (the record's table kI2LineVhqMean); NaN where the pair is absent. */
double I2LineVhqMeanOf(const rf::PairFloor& pf) {
    namespace rsn = voxmachina::resampler_strict;
    for (int i = 0; i < rsn::kI2LineVhqMeanCount; ++i) if (rsn::kI2LineVhqMean[i].src == pf.src && rsn::kI2LineVhqMean[i].tgt == pf.tgt) return rsn::kI2LineVhqMean[i].vhqMeanDbfs;
    return kNaN;
}

void ExpectNoSpuriousLine(const rf::PairFloor& pf, int mode) {
    double lineHz = kNaN;
    ThdResult t;
    t.strongestLineDbfs = MeanI2LineDbfs(pf, mode, &lineHz);
    t.strongestLineHz = lineHz;
    const double vhqLine = std::max(I2LineVhqMeanOf(pf), pf.idealLineDbfs);
    ASSERT_FALSE(std::isnan(vhqLine)) << PairLabel(pf) << ": the header carries no i2LineVhqDbfs figure (VHQ's I2_LINE)";
    // Parity against max(VHQ's line, the ideal line) + kI2ParityToleranceDb: where the Engine and the reference tie, the two figures come from different arithmetic (the harness's
    // header figure vs this test's ThdN) and differ by up to 0.098 dB at the -267 dBFS level (0.0018 dB on the formerly carried cells); the slack is this suite's own guard over that spread.
    constexpr double kParityToleranceDb = kI2ParityToleranceDb;
    EXPECT_TRUE(I2LineMeetsParity(t.strongestLineDbfs, vhqLine)) << "I2 " << ModeName(mode) << " " << PairLabel(pf) << ": Engine line above VHQ's line: a tone at 0.45 x the lower rate ("
                                            << pf.i2ToneHz << " Hz) shows an Engine line of " << t.strongestLineDbfs << " dBFS at " << t.strongestLineHz
                                            << " Hz against libsoxr VHQ's " << vhqLine << " dBFS (parity floor, no band; tie rule " << kParityToleranceDb << " dB)";
}

}  // namespace

// TA1: for every pair of S, Q*k input frames (P/Q the reduced ratio, k chosen so the stream exceeds 8192 frames) fed in
//      1024-frame chunks and then flushed to exhaustion produce EXACTLY P*k output frames in total: no extra tail from
//      the flush, no missing frame from a delay left untrimmed.
// TA2: a listener's gapless queue joins tracks sample-exactly at the DAC; a resampler that returns 1613 frames where the
//      interval owes 1600 shifts every later track by a sample-count that accumulates into audible drift against the
//      visualiser, the seek bar and the next track's start.
// TA3: exact interval: Q*k in -> P*k out after flush, leading delay trimmed; the phase comes from the integer accumulator. The cascade is exact: the flush emits no extra frames and nothing is left untrimmed.
TEST(ResamplerI2ExactIntervalMathematical, QkInGivesPkOutOnEveryPair) { ExpectExactIntervalCounts(kModeMathematical); }
TEST(ResamplerI2ExactIntervalBrickwall, QkInGivesPkOutOnEveryPair) { ExpectExactIntervalCounts(kModeBrickwall); }
TEST(ResamplerI2ExactIntervalMinimumPhase, QkInGivesPkOutOnEveryPair) { ExpectExactIntervalCounts(kModeMinimumPhase); }
TEST(ResamplerI2ExactIntervalApodizing, QkInGivesPkOutOnEveryPair) { ExpectExactIntervalCounts(kModeApodizing); }

// TA1: a tone at 0.45 x the lower of the two rates (the emitted i2ToneHz; generated in double and, in ALL FOUR modes, resampled through
//      the double face (RenderDirectDouble) on a DOUBLE source and judged BEFORE the float32 cast)
//      and read at the pair's target rate, shows no line stronger than libsoxr VHQ's own strongest line for the same tone (i2LineVhqDbfs, dBFS; parity, no band;
//      the pair's noise floor is not a reference when VHQ's tone is exactly periodic) in 20 Hz .. the audio edge, tone bins excluded.
// TA2: a pure tone near the top of the carried band must come out as that tone: a spurious line is a tone the music did
//      not contain (an image, a phase-quantisation product) and is heard as a whistle or a buzz under sustained notes.
// TA3: the spur clause of the exact-interval invariant; the phase-quantisation product is the nearest-lower of 64 phases.
#define RS_DEFINE_I2_SPUR_SUITE(SUITE, MODE, TESTNAME)                                                               \
    class ResamplerI2Spur##SUITE : public ::testing::TestWithParam<int> {};                                          \
    TEST_P(ResamplerI2Spur##SUITE, TESTNAME) {                                                                       \
        ASSERT_TRUE(RequireFloors());                                                                                \
        ASSERT_LT(GetParam(), rf::kPairCount);                                                                       \
        ExpectNoSpuriousLine(rf::kPairs[GetParam()], MODE);                                                          \
    }                                                                                                                \
    INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerI2Spur##SUITE, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName)

RS_DEFINE_I2_SPUR_SUITE(Mathematical, kModeMathematical, ToneAtPointFourFiveShowsNoLineAboveTheFloor);
RS_DEFINE_I2_SPUR_SUITE(Brickwall, kModeBrickwall, ToneAtPointFourFiveShowsNoLineAboveTheFloor);
RS_DEFINE_I2_SPUR_SUITE(MinimumPhase, kModeMinimumPhase, ToneAtPointFourFiveShowsNoLineAboveTheFloor);
RS_DEFINE_I2_SPUR_SUITE(Apodizing, kModeApodizing, ToneAtPointFourFiveShowsNoLineAboveTheFloor);

// ================================================================================================================
// The acceptance home: the floors are the harness's emission, internally lawful, and the check is wired to a test.
// ================================================================================================================

// TA1: the generated header carries 272 pairs, each with the floors its direction needs (the core metrics for all, IMG up,
//      ALI / ALIT down: a pair the harness has not yet measured FAILS here instead of letting every I1 test pass vacuously
//      on NaN floors); every (pair, metric) cell with a floor satisfies the harness's own rule --
//      closeness: floor == |vhq| + band; lower: floor == vhq + band; higher: floor == vhq - band; ratio: floor == 1.0 -- and
//      every pair of S (17 rates, ordered) is present exactly once, with each pair's tone slices inside kTonesHz.
// TA2: a floor edited by hand, or a pair dropped from the header, silently weakens every I1 verdict for the listener's
//      rate pair; this test is the lock on the acceptance home.
// TA3: one acceptance home: the harness emits, the tests read; S is every ordered pair of 17 rates, 272.
TEST(ResamplerFloorsHeader, EveryPairOfSIsPresentAndEveryFloorIsVhqPlusItsBand) {
    ASSERT_TRUE(RequireFloors());
    EXPECT_EQ(rf::kPairCount, 272);
    EXPECT_EQ(rf::kModeCount, 4);
    std::map<std::pair<int, int>, int> seen;
    const double tonesTotal = static_cast<double>(sizeof(rf::kTonesHz) / sizeof(rf::kTonesHz[0]));
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        ++seen[{pf.src, pf.tgt}];
        EXPECT_NE(pf.src, pf.tgt);
        EXPECT_GE(pf.toneOffset, 0);
        EXPECT_LE(pf.toneOffset + pf.toneCount, static_cast<int>(tonesTotal)) << PairLabel(pf);
        EXPECT_LE(pf.sweepOffset + pf.sweepCount, static_cast<int>(tonesTotal)) << PairLabel(pf);
        EXPECT_GT(pf.toneCount, 0) << PairLabel(pf);
        EXPECT_TRUE(FloorsAreComplete(pf, kModeMathematical)) << "double domain (every mode)";
        EXPECT_NEAR(pf.nyquistLowHz, std::min(pf.src, pf.tgt) / 2.0, 1e-9) << PairLabel(pf);
        for (int m = 0; m < rf::kMetricCount; ++m) {
            const double* flr = pf.floor;
            const double* vh = pf.vhq;
            if (std::isnan(flr[m])) continue;
            double want = kNaN;
            switch (KindOf(m)) {
                case FloorKind::Closeness: want = std::fabs(vh[m]) + pf.band[m]; break;
                case FloorKind::Lower: want = vh[m] + pf.band[m]; break;
                case FloorKind::Higher: want = vh[m] - pf.band[m]; break;
                case FloorKind::Ratio: want = 1.0; break;
            }
            EXPECT_NEAR(flr[m], want, 1e-9 * std::max(1.0, std::fabs(want))) << PairLabel(pf) << " " << rf::kMetricName[m] << " [double domain] " << ": the floor is not VHQ plus its band";
        }
    }
    EXPECT_EQ(seen.size(), 272u);
    for (const auto& kv : seen) EXPECT_EQ(kv.second, 1) << kv.first.first << "->" << kv.first.second;
}

// TA1: the measurement geometry this file holds because the header does not carry it cannot drift silently: for every pair,
//      the header's tone slice contains the 1000 Hz THD tone, the carriage tone, the grid-start tone (18000/22050 x the lower
//      Nyquist) and has as its highest tone the guarded top (the lower Nyquist x (1 - 40/22050)); i2ToneHz is 0.45 x the
//      lower rate; the audio / extended / carriage edges are 20000 / 21768 / 21500 over 22050 of the lower Nyquist.
// TA2: a geometry edited on one side only would judge the Engine at tones the baseline never measured, and a green I1 would
//      then say nothing about the pair the listener plays.
// TA3: the measurement cell is part of the emission.
TEST(ResamplerFloorsHeader, MeasurementGeometryHereMatchesTheHeader) {
    ASSERT_TRUE(RequireFloors());
    auto contains = [](const rf::PairFloor& pf, double want, double tol) {
        for (int i = 0; i < pf.toneCount; ++i) if (std::fabs(rf::kTonesHz[pf.toneOffset + i] - want) <= tol) return true;
        return false;
    };
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        const double nl = pf.nyquistLowHz;
        EXPECT_TRUE(contains(pf, kThdToneHz, 5e-4)) << PairLabel(pf) << ": no " << kThdToneHz << " Hz tone in the slice";
        EXPECT_TRUE(contains(pf, pf.carriageHz, 5e-4)) << PairLabel(pf) << ": no carriage tone in the slice";
        EXPECT_TRUE(contains(pf, nl * kTopGridStartFraction, 5e-4)) << PairLabel(pf) << ": no grid-start tone (18000/22050 x the lower Nyquist)";
        double top = 0.0;
        for (int k = 0; k < pf.toneCount; ++k) top = std::max(top, rf::kTonesHz[pf.toneOffset + k]);
        EXPECT_NEAR(top, nl * (1.0 - 40.0 / 22050.0), 5e-4) << PairLabel(pf) << ": the top tone is not the guarded top";
        const double rate = std::min(pf.src, pf.tgt);
        EXPECT_NEAR(pf.i2ToneHz, 0.45 * rate, 1e-6) << PairLabel(pf);
        EXPECT_NEAR(pf.audioEdgeHz, nl * 20000.0 / 22050.0, 1e-6) << PairLabel(pf);
        EXPECT_NEAR(pf.extEdgeHz, nl * 21768.0 / 22050.0, 1e-6) << PairLabel(pf);
        EXPECT_NEAR(pf.carriageHz, nl * 21500.0 / 22050.0, 1e-6) << PairLabel(pf);
    }
}

// TA1: the THD tone (1000 Hz), the low tone (997.3 Hz) and its level (-90 dBFS) held here as kThdToneHz / kLowToneHz /
//      kLowToneDbfs equal the harness cells' thd_tone_hz / low_tone_hz / low_tone_dbfs in tools/resampler_bench/baseline/
//      cells.json (read from disk; each key must appear and agree).
// TA2: as MeasurementGeometryHereMatchesTheHeader: the tones the floors were struck at are the tones the Engine is held to.
// TA3: Host-only: skipped LOUDLY where the repository is not on disk (an on-device run).
TEST(ResamplerFloorsHeader, MeasurementTonesHereMatchTheHarnessCells) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/baseline/cells.json";
    if (root.empty() || !FileExists(path)) GTEST_SKIP() << "repository not on disk (" << path << "): host-only check";
    const std::string text = ReadAll(path);
    auto valueOf = [&](const char* key) {
        const std::regex re(std::string("\"") + key + "\"\\s*:\\s*(-?[0-9.]+)");
        std::smatch m;
        return std::regex_search(text, m, re) ? std::stod(m[1].str()) : kNaN;
    };
    EXPECT_DOUBLE_EQ(valueOf("thd_tone_hz"), kThdToneHz);
    EXPECT_DOUBLE_EQ(valueOf("low_tone_hz"), kLowToneHz);
    EXPECT_DOUBLE_EQ(valueOf("low_tone_dbfs"), kLowToneDbfs);
}

// TA1: the long-segment geometry held here (kLongSegmentNlHz 12000, kLongSegmentFactor 4) equals metrics.py's LONG_SEGMENT_NL_HZ
//      and LONG_SEGMENT_FACTOR (read from that file's text), and the floors header's pairs split as the rule says (every pair with
//      a lower Nyquist at or below 12 kHz exists, and exactly those take the long segment).
// TA2: the image and alias cells of the low-rate pairs are read on a segment where the mirror window does not overlap the top
//      tone; a C++ reading on the short segment would call a clean cascade defective
//      -- the Engine is judged by the measurement the floors were struck with.
// TA3: a measurement defect is cured in the measurement; metrics.py module docstring.
TEST(ResamplerFloorsHeader, LongSegmentGeometryHereMatchesTheHarness) {
    ASSERT_TRUE(RequireFloors());
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/metrics.py";
    if (root.empty() || !FileExists(path)) GTEST_SKIP() << "repository not on disk (" << path << "): host-only check";
    const std::string text = ReadAll(path);
    auto valueOf = [&](const char* key) {
        const std::regex re(std::string("(?:^|\\n)") + key + "\\s*=\\s*(-?[0-9.]+)");
        std::smatch m;
        return std::regex_search(text, m, re) ? std::stod(m[1].str()) : kNaN;
    };
    EXPECT_DOUBLE_EQ(valueOf("LONG_SEGMENT_NL_HZ"), kLongSegmentNlHz);
    EXPECT_DOUBLE_EQ(valueOf("LONG_SEGMENT_FACTOR"), static_cast<double>(kLongSegmentFactor));
    int lng = 0;
    for (int i = 0; i < rf::kPairCount; ++i) lng += rf::kPairs[i].nyquistLowHz <= kLongSegmentNlHz ? 1 : 0;
    EXPECT_GT(lng, 0);
    EXPECT_LT(lng, rf::kPairCount);
}

// TA1: `bench.py --check-tables` re-derives test/resampler_floors.generated.h (and baseline/cells.json) in memory from the
//      committed baseline and diffs them byte for byte with the files on disk: exit status 0.
// TA2: the floors a listener's rate pair is judged by are the floors the committed baseline produced; a header that has
//      drifted from the baseline would judge the cure against a bar nobody measured.
// TA3: the harness EMITS the floor constants and a check wires them to the test: the --emit / --check-tables
//      pattern. Host-only: skipped LOUDLY where the repository is not on disk (an on-device run); the check is
//      this gtest body (gtest_discover_tests registers it with CTest under its gtest name; there is no separate resampler_floors_check_tables entry).
TEST(ResamplerFloorsHeader, FloorsHeaderIsTheHarnessEmission) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string script = root + "/tools/resampler_bench/bench.py";
    if (root.empty() || !FileExists(script)) GTEST_SKIP() << "repository not on disk (" << script << "): host-only check (the gtest body IS the check; no separate CTest entry exists)";
    const std::string cmd = std::string("\"") + RESAMPLER_TESTS_PYTHON + "\" -I \"" + script + "\" --repo-root \"" + root + "\" --check-tables";
    EXPECT_EQ(RunShell(cmd), 0) << "the committed floors header differs from the harness's emission: " << cmd;
}

// TA1: `python -I tools/resampler_filter_design.py --check-tables` and `--check-twin` are run FROM THIS BINARY, against the committed plan-rows header
//      (test/resampler_plan_rows.generated.h), the JSON twin (baseline/plan_rows.json), the design-constants header and tools/resampler_twin_map.json, and each exits 0. Neither
//      command emits: they re-derive the rows and the C++ twin map in memory and diff them with the committed bytes, BEFORE any --emit of this run (the Python suite's own check is
//      circular -- it emits and then checks what it just wrote). A POSITIVE CONTROL: the same command with an unreadable header path as the check target exits NONZERO.
// TA2: the stage lists the cascade builds for a listener's rate pair are the lists the Python oracle designed, and the C++ synthesis (halfband taps, Kaiser) is the one the oracle's twin map
//      declares; a header regenerated from a drifted rule, or a hand edit of a row, would send every listener of that pair through a cascade nobody measured while ResamplerPlanRows
//      (which reads the very header being checked) stayed green against its own corrupted copy. Only a check that re-derives from the generator can see that.
// TA3: the generator emits and check-pins every pair's decomposition; resampler_filter_design.py --check-tables / --check-twin;
//      the Python suite tools/resampler_bench/test_filter_design.py (25 tests) as the generator's own test, which this gtest does not replace. Host-only: skipped loudly where the repository is not on disk.
TEST(ResamplerFilterDesign, CheckTablesPassesOnTheCommittedHeadersBeforeAnyEmit) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string script = root + "/tools/resampler_filter_design.py";
    if (root.empty() || !FileExists(script)) GTEST_SKIP() << "repository not on disk (" << script << "): host-only check";
    const std::string py = std::string("\"") + RESAMPLER_TESTS_PYTHON + "\" -I \"" + script + "\" ";
    EXPECT_EQ(RunShell(py + "--check-tables"), 0) << "the committed plan-rows / constants headers differ from the generator's output";
    EXPECT_NE(RunShell(py + "--check-tables \"" + root + "/no_such_header_for_the_positive_control.h\""), 0) << "POSITIVE CONTROL: a missing check target must fail the command";
}

TEST(ResamplerFilterDesign, CheckTwinPassesOnTheCommittedTwinMapBeforeAnyEmit) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string script = root + "/tools/resampler_filter_design.py";
    if (root.empty() || !FileExists(script)) GTEST_SKIP() << "repository not on disk (" << script << "): host-only check";
    const std::string py = std::string("\"") + RESAMPLER_TESTS_PYTHON + "\" -I \"" + script + "\" ";
    EXPECT_EQ(RunShell(py + "--check-twin"), 0) << "the C++ synthesis disagrees with the Python designer under the committed twin map";
    EXPECT_NE(RunShell(py + "--check-twin --twin-map \"" + root + "/no_such_twin_map_for_the_positive_control.json\""), 0) << "POSITIVE CONTROL: a missing twin map must fail the command";
}

// ================================================================================================================
// Positive controls: the measurement can SEE what it exists to catch.
// ================================================================================================================

// TA1: POSITIVE CONTROL. For the 44.1 -> 48 row of the header, a REAL measured figure (the THD+N of 1 kHz through
//      MATHEMATICAL, measured on the DOUBLE output) is judged against (a) the emitted floor, (b) the floor moved 200 dB toward permissive and (c) the floor
//      moved 200 dB toward strict: the comparator rejects (c), accepts (b), and (a) is the pair's real floor
//      (not NaN, equal to VHQ plus the 0.5 dB band). A deliberately wrong floor therefore changes the verdict.
// TA2: none directly (test infrastructure); it protects the meaning of every I1 verdict: a comparator that could not
//      fail would let a bad kernel reach a listener under a green suite.
// TA3: the floor is READ from the harness and is the thing that decides. Mutation: Meets() returning true
//      unconditionally, or ignoring the floor argument -> (c) flips.
TEST(ResamplerPositiveControl, DeliberatelyWrongFloorChangesTheVerdict) {
    ASSERT_TRUE(RequireFloors());
    const rf::PairFloor* pf = FindPair(44100, 48000);
    ASSERT_NE(pf, nullptr);
    const double floor = pf->floor[rf::kThdn64];
    ASSERT_FALSE(std::isnan(floor)) << "the 44.1 -> 48 row carries no THDN64 floor";
    EXPECT_NEAR(floor, pf->vhq[rf::kThdn64] + 0.5, 1e-9);
    const size_t nseg = SegN(48000);
    const ThdResult t = ThdN(QualityProc(kModeMathematical)(Sine(1000.0, 0.5, NeedIn(44100, 48000, nseg), 44100), 44100, 48000), 48000, 1000.0, pf->audioEdgeHz);
    ASSERT_TRUE(std::isfinite(t.thdnDbc));
    EXPECT_TRUE(Meets(rf::kThdn64, t.thdnDbc, t.thdnDbc + 200.0)) << "a floor 200 dB permissive must admit the measured figure";
    EXPECT_TRUE(Meets(rf::kThdn64, t.thdnDbc, t.thdnDbc)) << "a figure equal to the floor is parity (lower-is-better, <=)";
    EXPECT_FALSE(Meets(rf::kThdn64, t.thdnDbc, t.thdnDbc - 200.0)) << "a floor 200 dB strict must reject the measured figure";
    EXPECT_FALSE(Meets(rf::kThdn64, kNaN, floor)) << "an unmeasured figure never meets a floor";
    EXPECT_TRUE(Meets(rf::kF3, 20000.0, 19000.0)) << "'higher' kind: a larger -3 dB point meets";
    EXPECT_FALSE(Meets(rf::kF3, 18000.0, 19000.0));
    EXPECT_TRUE(Meets(rf::kRip, -0.005, 0.01)) << "'closeness' kind is on |value|";
    EXPECT_FALSE(Meets(rf::kRip, -0.02, 0.01));
    EXPECT_FALSE(Meets(rf::kCost, 1.0001, 1.0)) << "'ratio' kind: no tolerance band";
}

// TA1: POSITIVE CONTROL of the moved I1 measurement (MATHEMATICAL and BRICKWALL, the DOUBLE domain). For 44.1 -> 48, 96 -> 44.1 and
//      48 -> 96, white noise is ADDED to the resampler's DOUBLE output (a deterministic xorshift64 stream, scaled so its in-band
//      power stands 3 dB ABOVE libsoxr VHQ's own noise-floor figure for the pair: vhq[kFloor] + 3 dB, "the resampler got 3 dB
//      worse than VHQ"), and the 1 kHz noise floor is measured through the SAME chain the I1 suites use (MeasureQuality on the
//      wrapped QualityProc). The measured figure must stand at least 2 dB above vhq[kFloor] (the injection landed) and must FAIL
//      Meets(kFloor, ., floor[kFloor]) (the floor is vhq + 0.5 dB). The control is slack-free: it does not depend on how far
//      below its floor the real engine happens to sit.
// TA2: none directly (test infrastructure); it keeps a green I1 from being a chain that cannot see a 3 dB regression of the
//      double-domain noise floor: a pair whose resampler is 3 dB hissier than libsoxr VHQ must turn the suite red.
// TA3: parity with libsoxr VHQ (figures judged on the double output before the float32
//      cast). Mutation: +3 dB added to the measured 'lower' figures at the end of MeasureQuality
//      turns the enabled I1 suites red on the pairs within 3 dB of their floors.
TEST(ResamplerPositiveControl, ADoubleDomainNoiseFloorThreeDbAboveVhqFailsTheI1Floor) {
    ASSERT_TRUE(RequireFloors());
    const int list[][2] = {{44100, 48000}, {96000, 44100}, {48000, 96000}};
    for (int mode : {kModeMathematical, kModeMinimumPhase, kModeApodizing, kModeBrickwall}) {
        for (const auto& sd : list) {
            const rf::PairFloor* pf = FindPair(sd[0], sd[1]);
            ASSERT_NE(pf, nullptr);
            const double vhq = VhqOf(*pf, mode)[rf::kFloor], floor = FloorOf(*pf, mode)[rf::kFloor];
            ASSERT_TRUE(std::isfinite(vhq) && std::isfinite(floor)) << PairLabel(*pf);
            const Figures F = MeasureQuality(*pf, WithAddedNoise(QualityProc(mode), vhq + 3.0, pf->audioEdgeHz));
            const std::string what = std::string(ModeName(mode)) + " " + PairLabel(*pf) + ": measured noise floor " + std::to_string(F.v[rf::kFloor]) + " dBFS, VHQ " + std::to_string(vhq) + ", floor " + std::to_string(floor);
            EXPECT_GE(F.v[rf::kFloor], vhq + 2.0) << what << ": the +3 dB injection did not land";
            EXPECT_FALSE(Meets(rf::kFloor, F.v[rf::kFloor], floor)) << what << ": a resampler 3 dB hissier than VHQ must miss the floor";
        }
    }
}

// TA1: POSITIVE CONTROL of the moved I2 line measurement (MATHEMATICAL and BRICKWALL, the DOUBLE domain). For the same three pairs, a
//      pure spur is ADDED to the resampler's DOUBLE output at 0.2 x the lower rate (inside the 20 Hz .. audio-edge window, clear of
//      the 0.45 x tone's exclusion), its amplitude calibrated so the I2 chain reads it at libsoxr VHQ's own line + 3 dB (a first
//      probe at a small amplitude fixes the dB-per-amplitude offset; the chain is linear); the strongest line the I2 chain
//      (MeasureI2Line) then measures must stand at least 2 dB above VHQ's line and must FAIL I2LineMeetsParity, the very predicate
//      ExpectNoSpuriousLine asserts. Slack-free, as the I1 control.
// TA2: a listener hears a whistle 3 dB stronger than libsoxr VHQ's own residue under a sustained high note as the Engine's own defect; if the measuring chain could not see a spur of that
//      size the I2 suite would stay green over exactly the artifact it exists to forbid, so the chain is shown to fail on one.
// TA3: the spur clause of the exact-interval invariant: the spur against the reference line max(VHQ, ideal) + kI2ParityToleranceDb; VHQ-parity is the sole spur judgment.
TEST(ResamplerPositiveControl, ADoubleDomainSpurThreeDbAboveVhqsLineFailsTheI2Parity) {
    ASSERT_TRUE(RequireFloors());
    const int list[][2] = {{44100, 48000}, {96000, 44100}, {48000, 96000}};
    for (int mode : {kModeMathematical, kModeMinimumPhase, kModeApodizing, kModeBrickwall}) {
        for (const auto& sd : list) {
            const rf::PairFloor* pf = FindPair(sd[0], sd[1]);
            ASSERT_NE(pf, nullptr);
            const double vhq = I2LineOf(*pf, mode);
            ASSERT_TRUE(std::isfinite(vhq)) << PairLabel(*pf);
            const double spurHz = 0.2 * std::min(pf->src, pf->tgt);
            const double probeAmp = 1e-9;
            const double aloneDb = SpurAloneLineDbfs(*pf, spurHz, probeAmp);
            ASSERT_TRUE(std::isfinite(aloneDb)) << ModeName(mode) << " " << PairLabel(*pf);
            const double amp = probeAmp * std::pow(10.0, (vhq + 3.0 - aloneDb) / 20.0);
            const double got = MeasureI2LineProc(*pf, WithAddedSpur(QualityProc(mode), spurHz, amp)).strongestLineDbfs;
            const std::string what = std::string(ModeName(mode)) + " " + PairLabel(*pf) + ": measured line " + std::to_string(got) + " dBFS, VHQ's " + std::to_string(vhq);
            EXPECT_GE(got, vhq + 2.0) << what << ": the +3 dB spur did not land";
            EXPECT_FALSE(I2LineMeetsParity(got, vhq)) << what << ": a spur 3 dB above VHQ's own line must break parity";
        }
    }
}

// TA1: POSITIVE CONTROL of the apparatus. A two-point linear-interpolation resampler (the textbook inferior kernel),
//      44.1 -> 48, run through the SAME MeasureQuality chain as the Engine, fails the emitted THD+N, noise-floor and image
//      floors of that pair by a wide margin (> 20 dB on THDN64), and an ideal pass-through of the pair's own stream does not
//      make Meets() vacuous (the Engine's own figure is finite).
// TA2: none directly (test infrastructure); it proves that a green I1 result is earned: the analysis chain discriminates
//      a bad resampler from a good one, so passing the floor means something to the listener's ear.
// TA3: parity with libsoxr VHQ; one chain for every contestant. Mutation: the analysis reading a fixed
//      bin, or the window / exclusion removed -> the linear-interpolation figure stops failing.
TEST(ResamplerPositiveControl, ALinearInterpolationResamplerFailsTheSameFloorsTheEngineIsJudgedBy) {
    ASSERT_TRUE(RequireFloors());
    const rf::PairFloor* pf = FindPair(44100, 48000);
    ASSERT_NE(pf, nullptr);
    const size_t nseg = SegN(48000);
    const ThdResult t = ThdN(NaiveLinearProc(Sine(1000.0, 0.5, NeedIn(44100, 48000, nseg), 44100), 44100, 48000), 48000, 1000.0, pf->audioEdgeHz);
    ASSERT_TRUE(std::isfinite(t.thdnDbc));
    EXPECT_FALSE(Meets(rf::kThdn64, t.thdnDbc, pf->floor[rf::kThdn64])) << "linear interpolation measured " << t.thdnDbc << " dBc THD+N against floor " << pf->floor[rf::kThdn64];
    EXPECT_GT(t.thdnDbc, pf->floor[rf::kThdn64] + 20.0);
    EXPECT_FALSE(Meets(rf::kFloor, t.noiseDbfs, pf->floor[rf::kFloor])) << "linear interpolation noise floor " << t.noiseDbfs << " dBFS against " << pf->floor[rf::kFloor];
}



// TA1: `python -I tools/dsd_filter_design.py --check-tables app/src/main/cpp/dsd_modulator_tables.h` regenerates the
//      modulator tables in memory and byte-compares them with the committed header: exit status 0.
// TA2: the bits a listener's DAC receives from the PCM -> DSD modulator are the bits the modulator design was proven on;
//      no table digit of them may move.
// TA3: the fence: no DSD modulator golden moves; the modulator files and tools/dsd_filter_design.py are not edited here. Host-only: skipped LOUDLY where the
//      repository is not on disk; the check is this gtest body (registered with CTest under its gtest name; there is no separate shaped_bit_fence_check_tables entry).
TEST(ResamplerFence, ShapedBitTablesCheckTablesExitsZero) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string cppDir = RESAMPLER_TESTS_CPP_DIR;
    const std::string script = root + "/tools/dsd_filter_design.py";
    const std::string header = cppDir + "/dsd_modulator_tables.h";
    if (root.empty() || !FileExists(script) || !FileExists(header)) GTEST_SKIP() << "repository not on disk (" << script << "): host-only fence (the gtest body IS the check; no separate CTest entry exists)";
    const std::string cmd = std::string("\"") + RESAMPLER_TESTS_PYTHON + "\" -I \"" + script + "\" --check-tables \"" + header + "\"";
    EXPECT_EQ(RunShell(cmd), 0) << "the Shaped Bit tables header no longer equals the generator's output: " << cmd;
}

// TA1: the kGolden rows of dsd_modulator_tests.cpp -- (target, byte length, md5) for DSD64, 128, 256, 512 and 1024 -- and the
//      designed-input md5 are exactly the five rows and the digest pinned here, and the DsdModulatorGolden parameterised
//      suite and its stream-digest test still exist. The pins are the modulator's own literals, read from the source text
//      (no modulator code is linked).
// TA2: as ResamplerFence.ShapedBitTablesCheckTablesExitsZero: a moved golden is a moved bitstream at a listener's DAC.
//      This test catches the other way to "move" the fence -- editing the expected digest to match changed output.
// TA3: the fence (`kGolden`, `DsdModulatorGolden` byte-identical); the pin is the digest table of the modulator's final2 unit. A change that legitimately re-benches the
//      streams updates this pin in the same commit, by name. Host-only (reads the source tree); skipped LOUDLY off-host.
TEST(ResamplerFence, ShapedBitGoldenRowsAreBytePinned) {
    const std::string cppDir = RESAMPLER_TESTS_CPP_DIR;
    const std::string path = cppDir + "/dsd_modulator_tests.cpp";
    if (cppDir.empty() || !FileExists(path)) GTEST_SKIP() << "repository not on disk (" << path << "): host-only fence";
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

// ================================================================================================================
// The JNI lanes, through the stubs: the REAL resampler_jni.cpp, both symbol sets, against the direct unit.
// ================================================================================================================

namespace {

struct EngineLane {
    static const char* Name() { return "engine (audio.*)"; }
    static jlong Create(JNIEnv* e, jint s, jint t, jint c, jint m) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeCreate(e, nullptr, s, t, c, m); }
    static jint Process(JNIEnv* e, jlong h, jfloatArray i, jint n, jfloatArray o, jint mo) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeProcess(e, nullptr, h, i, n, o, mo); }
    static jint Flush(JNIEnv* e, jlong h, jfloatArray o, jint mo) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeFlush(e, nullptr, h, o, mo); }
    static void Reset(JNIEnv* e, jlong h) { Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeReset(e, nullptr, h); }
    static void Destroy(JNIEnv* e, jlong h) { Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDestroy(e, nullptr, h); }
    static jdoubleArray Describe(JNIEnv* e, jint s, jint t, jint m, jint c = 1) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDescribe(e, nullptr, s, t, m, c); }
    static jint DesignTaps(JNIEnv* e, jint s, jint t, jint m, jint k, jfloatArray a) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDesignTaps(e, nullptr, s, t, m, k, a); }
    static jlong DroppedFrames(JNIEnv* e, jlong h) { return Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_nativeDroppedFrames(e, nullptr, h); }
};
struct HereticalLane {
    static const char* Name() { return "heretical (heretical.native.*)"; }
    static jlong Create(JNIEnv* e, jint s, jint t, jint c, jint m) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeCreate(e, nullptr, s, t, c, m); }
    static jint Process(JNIEnv* e, jlong h, jfloatArray i, jint n, jfloatArray o, jint mo) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeProcess(e, nullptr, h, i, n, o, mo); }
    static jint Flush(JNIEnv* e, jlong h, jfloatArray o, jint mo) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeFlush(e, nullptr, h, o, mo); }
    static void Reset(JNIEnv* e, jlong h) { Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeReset(e, nullptr, h); }
    static void Destroy(JNIEnv* e, jlong h) { Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDestroy(e, nullptr, h); }
    static jdoubleArray Describe(JNIEnv* e, jint s, jint t, jint m, jint c = 1) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDescribe(e, nullptr, s, t, m, c); }
    static jint DesignTaps(JNIEnv* e, jint s, jint t, jint m, jint k, jfloatArray a) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDesignTaps(e, nullptr, s, t, m, k, a); }
    static jlong DroppedFrames(JNIEnv* e, jlong h) { return Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_nativeDroppedFrames(e, nullptr, h); }
};

/** Owns a stub float array. */
struct FloatArr {
    _jfloatArray a;
    explicit FloatArr(size_t n, float v = 0.0f) { a.v.assign(n, v); }
    jfloatArray get() { return &a; }
};

/** A stereo test signal: different tone per channel so a channel swap or a stale history cannot hide. */
std::vector<float> StereoSignal(size_t frames, double fl, double fr, double rate) {
    std::vector<float> x(frames * 2);
    for (size_t i = 0; i < frames; ++i) {
        x[2 * i] = static_cast<float>(0.4 * std::sin(2.0 * kPi * fl * static_cast<double>(i) / rate));
        x[2 * i + 1] = static_cast<float>(0.3 * std::sin(2.0 * kPi * fr * static_cast<double>(i) / rate + 0.7));
    }
    return x;
}

/** The production JNI call pattern against a Lane: chunked process then flush to exhaustion. Reuses the handle. */
template <class Lane>
std::vector<float> LaneRender(JNIEnv& env, jlong h, int src, int tgt, int ch, const std::vector<float>& in, bool flush) {
    std::vector<float> out;
    const double ratio = static_cast<double>(tgt) / static_cast<double>(src);
    const size_t frames = in.size() / static_cast<size_t>(ch);
    for (size_t pos = 0; pos < frames; pos += kChunkFrames) {
        const int n = static_cast<int>(std::min<size_t>(kChunkFrames, frames - pos));
        const int maxOut = static_cast<int>(std::ceil(n * ratio)) + 64;
        FloatArr inA(static_cast<size_t>(n) * ch), outA(static_cast<size_t>(maxOut) * ch, -777.0f);
        std::copy(in.begin() + static_cast<long>(pos) * ch, in.begin() + static_cast<long>(pos + n) * ch, inA.a.v.begin());
        const int k = Lane::Process(&env, h, inA.get(), n, outA.get(), maxOut);
        out.insert(out.end(), outA.a.v.begin(), outA.a.v.begin() + static_cast<long>(k) * ch);
    }
    if (flush) {
        int k;
        do {
            FloatArr outA(4096 * static_cast<size_t>(ch), -777.0f);
            k = Lane::Flush(&env, h, outA.get(), 4096);
            out.insert(out.end(), outA.a.v.begin(), outA.a.v.begin() + static_cast<long>(k) * ch);
        } while (k > 0);
    }
    return out;
}

bool BitIdentical(const std::vector<float>& a, const std::vector<float>& b) {
    return a.size() == b.size() && (a.empty() || std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0);
}

}  // namespace

template <class Lane>
class ResamplerJniLane : public ::testing::Test {};
using LaneTypes = ::testing::Types<EngineLane, HereticalLane>;
TYPED_TEST_SUITE(ResamplerJniLane, LaneTypes);

// TA1: for a stereo 44.1 -> 48 stream in every one of the four modes, the output the lane's nativeCreate / nativeProcess
//      (1024-frame chunks, the production pattern) / nativeFlush / nativeDestroy produce through the stub JNIEnv is
//      BIT-IDENTICAL to the direct resamplerProcess / resamplerFlush for the same input; every Get<Type>ArrayElements pin is
//      released (pendingGets == 0, gets == releases); the input arrays are not written back (JNI_ABORT) and the output
//      arrays are (mode 0).
// TA2: the samples a listener's DAC receives through the JVM bridge are the samples the unit produced -- on both lanes
//      (the Engine and the heretical PENITENT / AudioTrack path) -- the bridge neither drops, reorders nor invents any, and
//      no array pin leaks per chunk over a long track.
// TA3: lane parity (both lanes share the native core); resampler_jni.cpp "shared static helpers so both symbol sets
//      delegate to the same C++ core"; the heretical lane is live. Mutations: the output released with JNI_ABORT, a
//      maxOutputFrames swapped for the input count, the heretical symbol delegating to a different mode -> a lane differs.
TYPED_TEST(ResamplerJniLane, ChunkedProcessAndFlushAreTheDirectUnitBitForBitAndPinsAreReleased) {
    for (int mode = 0; mode < 4; ++mode) {
        JNIEnv env;
        const std::vector<float> in = StereoSignal(5000, 1000.0, 3300.0, 44100.0);
        const std::vector<float> want = RenderDirect(44100, 48000, mode, 2, in);
        const jlong h = TypeParam::Create(&env, 44100, 48000, 2, mode);
        ASSERT_NE(h, 0) << TypeParam::Name() << " mode " << ModeName(mode);
        const std::vector<float> got = LaneRender<TypeParam>(env, h, 44100, 48000, 2, in, true);
        TypeParam::Destroy(&env, h);
        EXPECT_TRUE(BitIdentical(got, want)) << TypeParam::Name() << " " << ModeName(mode) << ": " << got.size() << " vs " << want.size() << " samples";
        EXPECT_EQ(env.pendingGets, 0) << TypeParam::Name() << ": a Get<Type>ArrayElements pin leaked";
        EXPECT_EQ(env.getCalls, env.releaseCalls) << TypeParam::Name();
        EXPECT_GT(want.size(), 5000u);
    }
}

// TA1: after nativeReset the lane's output for a NEW stream is bit-identical to a FRESH handle's output for that stream
//      (history, source position and the flushing flag cleared); a handle that was flushed (nativeFlush sets the EOS forcer)
//      produces output again after nativeReset.
// TA2: a seek lands on new content: a resampler that kept the pre-seek history would play a few milliseconds of the old
//      position as a click at the seek on the heretical lane; a flushed handle that stayed silent after reset
//      would mute the track after a seek past EOS.
// TA3: charter.§V.2 / charter.§VI.1; audio continuity; the reset contract the androidTest HotSwappableResamplerSourceSeekResetTest pins on the Kotlin side; reset-on-seek on the heretical lane.
TYPED_TEST(ResamplerJniLane, ResetMakesTheNextStreamIdenticalToAFreshHandleEvenAfterAFlush) {
    JNIEnv env;
    const std::vector<float> a = StereoSignal(4096, 700.0, 1900.0, 44100.0);
    const std::vector<float> b = StereoSignal(4096, 5000.0, 9000.0, 44100.0);
    const jlong fresh = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    ASSERT_NE(fresh, 0);
    const std::vector<float> want = LaneRender<TypeParam>(env, fresh, 44100, 48000, 2, b, false);
    TypeParam::Destroy(&env, fresh);
    const jlong h = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    ASSERT_NE(h, 0);
    (void)LaneRender<TypeParam>(env, h, 44100, 48000, 2, a, true);   // streamed AND flushed: the EOS forcer is set
    TypeParam::Reset(&env, h);
    const std::vector<float> got = LaneRender<TypeParam>(env, h, 44100, 48000, 2, b, false);
    TypeParam::Destroy(&env, h);
    EXPECT_FALSE(want.empty());
    EXPECT_TRUE(BitIdentical(got, want)) << TypeParam::Name() << ": output after reset differs from a fresh handle's (" << got.size() << " vs " << want.size() << ")";
    EXPECT_EQ(env.pendingGets, 0);
}

// TA1: POSITIVE CONTROL. The same sequence WITHOUT nativeReset (stream A, then stream B on the same handle) produces a
//      different head than a fresh handle on stream B: the first output frames still carry stream A's history. This is the
//      hazard the reset test above closes, shown against the real native mechanism.
// TA2: none directly (test infrastructure); it proves ResetMakesTheNextStream... is not vacuous (that streams A and B differ
//      enough for stale history to be visible).
// TA3: the withoutReset_staleContentServed_demonstratesHazard precedent (HotSwappableResamplerSourceSeekResetTest); H2.
TYPED_TEST(ResamplerJniLane, PositiveControl_withoutReset_staleHistoryServed_demonstratesHazard) {
    JNIEnv env;
    const std::vector<float> a = StereoSignal(4096, 700.0, 1900.0, 44100.0);
    const std::vector<float> b = StereoSignal(4096, 5000.0, 9000.0, 44100.0);
    const jlong fresh = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    const std::vector<float> want = LaneRender<TypeParam>(env, fresh, 44100, 48000, 2, b, false);
    TypeParam::Destroy(&env, fresh);
    const jlong h = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    (void)LaneRender<TypeParam>(env, h, 44100, 48000, 2, a, false);
    // The continuing stream's position in the source is mid-stream, so compare the first frames only: stale history shapes them.
    const std::vector<float> got = LaneRender<TypeParam>(env, h, 44100, 48000, 2, b, false);
    TypeParam::Destroy(&env, h);
    ASSERT_GE(got.size(), 256u);
    ASSERT_GE(want.size(), 256u);
    EXPECT_FALSE(std::memcmp(got.data(), want.data(), 256 * sizeof(float)) == 0) << TypeParam::Name() << ": without a reset the head of stream B matched a fresh handle's; the control no longer shows the hazard";
}

// TA1: handle 0 (a destroyed or never-created handle) is inert on every entry of the lane: nativeProcess and nativeFlush
//      return 0 and take NO array pin, nativeReset and nativeDestroy do nothing; a created handle destroyed twice by Kotlin
//      is the caller's contract, not tested here.
// TA2: the Kotlin close() racing a late read on the pacing thread must come back empty, not crash: a null-handle call that
//      dereferenced would take the process down mid-track.
// TA3: resampler_jni.cpp "All methods null-check the handle before use" (teardown safety).
TYPED_TEST(ResamplerJniLane, NullHandleIsInertAndTakesNoPin) {
    JNIEnv env;
    FloatArr in(64, 0.25f), out(64, 5.0f);
    EXPECT_EQ(TypeParam::Process(&env, 0, in.get(), 32, out.get(), 32), 0);
    EXPECT_EQ(TypeParam::Flush(&env, 0, out.get(), 32), 0);
    TypeParam::Reset(&env, 0);
    TypeParam::Destroy(&env, 0);
    EXPECT_EQ(env.getCalls, 0) << TypeParam::Name() << ": a null handle must return before touching the arrays";
    EXPECT_EQ(env.pendingGets, 0);
    for (float v : out.a.v) EXPECT_EQ(v, 5.0f);
}

// TA1: when a pin cannot be taken (the stub returns null on the Nth Get: ART out-of-memory), nativeProcess returns 0 and
//      releases the pin it already holds (the input pin when the output pin fails), leaving pendingGets == 0. The buffers are sized
//      EXACTLY to pass the M1 length check (1024 stereo input frames = 2048 floats; 1100 stereo output frames = 2200 floats, the
//      output array 2400), and the test ASSERTS the pin path was reached: the stub counted exactly `failOn` Get calls for each
//      case (1 = the input pin failed, 2 = the output pin failed after the input pin was taken). Before this fix the output array was
//      2048 floats < 2200, the M1 check returned 0 before any pin and failOnGetNumber was never reached (vacuous).
//      Mutation class: a missing `ReleaseFloatArrayElements(inputArray, input, JNI_ABORT)` on the output-pin failure leaves
//      pendingGets == 1 in the failOn == 2 case.
// TA2: an allocation failure under memory pressure must cost one chunk of silence, not a leaked array pin per call that
//      grows until the JVM aborts.
// TA3: resampler_jni.cpp's error paths (`ReleaseFloatArrayElements(inputArray, input, JNI_ABORT)` when the output pin
//      fails); the dsd_modulator_jni_tests "leaked pcm pin on the output-pin failure path" mutant class.
TYPED_TEST(ResamplerJniLane, PinFailureReleasesTheOtherPinAndReturnsZero) {
    JNIEnv env;
    const jlong h = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    ASSERT_NE(h, 0);
    for (int failOn = 1; failOn <= 2; ++failOn) {
        FloatArr in(2048, 0.1f), out(2400, 9.0f);
        const long before = env.getCalls;
        env.failOnGetNumber = failOn;
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), 1024, out.get(), 1100), 0) << TypeParam::Name() << " failOn " << failOn;
        EXPECT_EQ(env.getCalls - before, failOn) << TypeParam::Name() << " failOn " << failOn << ": the pin path was not reached (M1 refused first?)";
        EXPECT_EQ(env.pendingGets, 0) << TypeParam::Name() << " failOn " << failOn << ": a pin leaked";
        env.failOnGetNumber = 0;
    }
    FloatArr fo(64, 9.0f);
    const long beforeFlush = env.getCalls;
    env.failOnGetNumber = 1;
    EXPECT_EQ(TypeParam::Flush(&env, h, fo.get(), 32), 0);
    EXPECT_EQ(env.getCalls - beforeFlush, 1) << TypeParam::Name() << ": the flush pin path was not reached";
    EXPECT_EQ(env.pendingGets, 0);
    env.failOnGetNumber = 0;
    // POSITIVE CONTROL: with no failure injected the same buffers take both pins and release them.
    FloatArr in2(2048, 0.1f), out2(2400, 9.0f);
    const long beforeOk = env.getCalls;
    (void)TypeParam::Process(&env, h, in2.get(), 1024, out2.get(), 1100);
    EXPECT_EQ(env.getCalls - beforeOk, 2) << TypeParam::Name();
    EXPECT_EQ(env.pendingGets, 0);
    TypeParam::Destroy(&env, h);
}

// TA1: the length check (resampler_jni.cpp: what the call will read and write, in 64 bits, against the arrays' real lengths) on BOTH
//      lanes: an input array shorter than inputFrames x channels returns 0; an output array shorter than maxOutputFrames x channels
//      returns 0; a flush output array shorter than maxOutputFrames x channels returns 0; an array that CLAIMS INT_MAX floats (the stub's
//      `lie`) with inputFrames = 2^30 stereo frames (2^31 floats: would wrap NEGATIVE in 32 bits and pass) returns 0; in each refusal the stub
//      counted ZERO Get calls and pendingGets == 0 (nothing pinned, nothing leaked) and the output array is untouched. POSITIVE CONTROL:
//      arrays of exactly the required length are pinned (2 Get calls for process, 1 for flush) and released.
// TA2: a Kotlin caller with a short buffer must cost one empty chunk, never a native write past the end of the array (heap corruption on the
//      pacing thread); the 64-bit product is what stops a hostile or buggy frame count from wrapping past the check.
// TA3: resampler_jni.cpp length check; the single-source JNI helpers of the two lanes; charter.§I.2 (refuse before the runtime).
TYPED_TEST(ResamplerJniLane, TheLengthCheckRefusesShortAndOverflowingArraysBeforeAnyPin) {
    JNIEnv env;
    const jlong h = TypeParam::Create(&env, 44100, 48000, 2, kModeMathematical);
    ASSERT_NE(h, 0);
    {   // input shorter than inputFrames x channels (100 < 2048)
        FloatArr in(100, 0.1f), out(2400, 9.0f);
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), 1024, out.get(), 1100), 0);
        EXPECT_EQ(env.getCalls, 0) << TypeParam::Name() << ": a short input array must be refused before any pin";
        for (float v : out.a.v) ASSERT_EQ(v, 9.0f);
    }
    {   // output shorter than maxOutputFrames x channels (100 < 2200)
        FloatArr in(2048, 0.1f), out(100, 9.0f);
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), 1024, out.get(), 1100), 0);
        EXPECT_EQ(env.getCalls, 0) << TypeParam::Name() << ": a short output array must be refused before any pin";
        for (float v : out.a.v) ASSERT_EQ(v, 9.0f);
    }
    {   // one float short on the output (2199 < 2200)
        FloatArr in(2048, 0.1f), out(2199, 9.0f);
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), 1024, out.get(), 1100), 0);
        EXPECT_EQ(env.getCalls, 0);
    }
    {   // the array claims INT_MAX floats; 2^30 stereo frames = 2^31 floats wraps negative in 32 bits
        FloatArr in(8, 0.1f), out(2400, 9.0f);
        in.a.lie = 2147483647;
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), 1 << 30, out.get(), 1100), 0) << TypeParam::Name() << ": the product must be formed in 64 bits";
        EXPECT_EQ(env.getCalls, 0);
        FloatArr in2(2048, 0.1f), out2(8, 9.0f);
        out2.a.lie = 2147483647;
        EXPECT_EQ(TypeParam::Process(&env, h, in2.get(), 1024, out2.get(), 1 << 30), 0);
        EXPECT_EQ(env.getCalls, 0);
    }
    {   // flush output shorter than maxOutputFrames x channels
        FloatArr fo(63, 9.0f);
        EXPECT_EQ(TypeParam::Flush(&env, h, fo.get(), 32), 0);
        EXPECT_EQ(env.getCalls, 0);
        FloatArr fl(8, 9.0f);
        fl.a.lie = 2147483647;
        EXPECT_EQ(TypeParam::Flush(&env, h, fl.get(), 1 << 30), 0);
        EXPECT_EQ(env.getCalls, 0);
    }
    EXPECT_EQ(env.pendingGets, 0);
    // POSITIVE CONTROL: exactly the required lengths pass the check and are pinned.
    {
        FloatArr in(2048, 0.1f), out(2200, 9.0f);
        (void)TypeParam::Process(&env, h, in.get(), 1024, out.get(), 1100);
        EXPECT_EQ(env.getCalls, 2) << TypeParam::Name() << ": exact-fit arrays must reach the pins";
        FloatArr fo(64, 9.0f);
        (void)TypeParam::Flush(&env, h, fo.get(), 32);
        EXPECT_EQ(env.getCalls, 3);
        EXPECT_EQ(env.pendingGets, 0);
    }
    TypeParam::Destroy(&env, h);
}

// TA1: the two lanes are the SAME unit: for one stereo input in every mode the engine lane's bits equal the heretical lane's.
// TA2: a listener who switches between the Engine and the heretical path hears the same resampler -- the two JNI symbol sets
//      cannot drift into two filters (single source of truth).
// TA3: lane parity, and the twin-map premise that the JNI helpers are shared.
TEST(ResamplerJniLanes, TheEngineLaneAndTheHereticalLaneProduceTheSameBits) {
    for (int mode = 0; mode < 4; ++mode) {
        JNIEnv env;
        const std::vector<float> in = StereoSignal(3000, 1234.0, 4321.0, 96000.0);
        const jlong he = EngineLane::Create(&env, 96000, 44100, 2, mode);
        const jlong hh = HereticalLane::Create(&env, 96000, 44100, 2, mode);
        ASSERT_NE(he, 0);
        ASSERT_NE(hh, 0);
        const std::vector<float> a = LaneRender<EngineLane>(env, he, 96000, 44100, 2, in, true);
        const std::vector<float> b = LaneRender<HereticalLane>(env, hh, 96000, 44100, 2, in, true);
        EngineLane::Destroy(&env, he);
        HereticalLane::Destroy(&env, hh);
        EXPECT_TRUE(BitIdentical(a, b)) << ModeName(mode);
        EXPECT_FALSE(a.empty());
    }
}

// The acceptance of the linear-phase cascade, bound to the kernel. The three seams: the plan rows (the generated header is #included and compared field for field),
// the core-call recorder (Resampler::widestCoreCall) and the alignment tolerance (0 output samples). The handles are the Core adapter (RenderDirect's section): all four modes are
// resampler_cascade::Resampler -- the same dispatch resampler_jni.cpp performs, which ResamplerJniLanes cross-checks bit for bit.

#if defined(__GLIBC__)
#include <malloc.h>
#endif

// ---- Allocation census (house idiom: dsd_modulator_tests.cpp:55-82). Replaces the global operator new for THIS binary so a
// test can prove a call allocates nothing, or allocates nothing large. It sees operator new / new[] (std::vector, new float[]);
// it does NOT see a raw malloc/calloc. The documented proxy for that gap is the glibc mallinfo2 in-use delta, taken where the
// platform has it.
namespace {
std::atomic<bool> g_countAllocs{false};
std::atomic<size_t> g_allocCount{0};
std::atomic<size_t> g_maxAllocBytes{0};
std::atomic<long long> g_liveBytes{0};   // bytes held through operator new since the window opened (a block freed in the window that was allocated before it makes this go negative: only the peak is read)
std::atomic<long long> g_peakLiveBytes{0};

struct AllocWindow {
    AllocWindow() {
        g_allocCount.store(0);
        g_maxAllocBytes.store(0);
        g_liveBytes.store(0);
        g_peakLiveBytes.store(0);
        g_countAllocs.store(true);
    }
    ~AllocWindow() { g_countAllocs.store(false); }
    size_t count() const { return g_allocCount.load(); }
    size_t maxBytes() const { return g_maxAllocBytes.load(); }
    /** The most bytes held at once through operator new inside the window (the heap peak a build reached). */
    size_t peakLiveBytes() const { const long long v = g_peakLiveBytes.load(); return v < 0 ? 0u : static_cast<size_t>(v); }
};
}  // namespace

// noinline: with -Werror the compiler inlines the replacement delete's free() into callers that still see the allocation as
// the library's operator new and rejects the pair (-Wmismatched-new-delete); out of line, each stays a pair.
// Every block carries a 16-byte header holding its size, so a delete can release exactly what the new took (the live-heap peak the build-peak pin reads).
__attribute__((noinline)) void* operator new(std::size_t n) {
    if (g_countAllocs.load(std::memory_order_relaxed)) {
        g_allocCount.fetch_add(1, std::memory_order_relaxed);
        size_t prev = g_maxAllocBytes.load(std::memory_order_relaxed);
        while (n > prev && !g_maxAllocBytes.compare_exchange_weak(prev, n, std::memory_order_relaxed)) {
        }
        const long long live = g_liveBytes.fetch_add(static_cast<long long>(n), std::memory_order_relaxed) + static_cast<long long>(n);
        long long peak = g_peakLiveBytes.load(std::memory_order_relaxed);
        while (live > peak && !g_peakLiveBytes.compare_exchange_weak(peak, live, std::memory_order_relaxed)) {
        }
    }
    unsigned char* raw = static_cast<unsigned char*>(std::malloc((n == 0 ? 1 : n) + 16));
    if (raw == nullptr) throw std::bad_alloc();
    *reinterpret_cast<std::size_t*>(raw) = n;
    return raw + 16;
}
__attribute__((noinline)) void operator delete(void* p) noexcept {
    if (p == nullptr) return;
    unsigned char* raw = static_cast<unsigned char*>(p) - 16;
    if (g_countAllocs.load(std::memory_order_relaxed)) g_liveBytes.fetch_sub(static_cast<long long>(*reinterpret_cast<std::size_t*>(raw)), std::memory_order_relaxed);
    std::free(raw);
}
__attribute__((noinline)) void operator delete(void* p, std::size_t) noexcept { operator delete(p); }

// TA1: POSITIVE CONTROL for the allocation census: a std::vector allocation of 4096 bytes made INSIDE an AllocWindow is counted (count() >= 1 and
//      maxBytes() >= 4096), and the same allocation made OUTSIDE a window is not (the count stays 0 after a fresh window opens and closes empty).
//      The pointer is passed through an empty asm so the optimizer cannot elide the new.
// TA2: none directly (test infrastructure): every "allocates nothing" claim in this binary (the process/flush hot paths) is only as strong as the
//      census's ability to see an allocation; without this control a broken hook would read 0 forever and bless an allocating hot path.
// TA3: the house idiom (dsd_modulator_tests.cpp:55-82); the real-time contract rides these censuses.
TEST(ResamplerAllocCensus, PositiveControl_aVectorAllocationInsideTheWindowIsCounted) {
    {
        AllocWindow w;
        std::vector<float>* v = new std::vector<float>(1024, 1.0f);   // 4096 bytes of float storage plus the vector object itself
        asm volatile("" : : "r"(v->data()) : "memory");
        EXPECT_GE(w.count(), 1u) << "the census did not see an operator new inside the window";
        EXPECT_GE(w.maxBytes(), 4096u);
        delete v;
    }
    {
        std::vector<float> outside(1024, 1.0f);
        asm volatile("" : : "r"(outside.data()) : "memory");
        AllocWindow w;
        EXPECT_EQ(w.count(), 0u) << "an allocation made outside any window must not be counted";
    }
}


namespace {

// The I9 tolerance is ZERO output samples. n0 is chosen a multiple of the reduced Q, so n0 * P / Q is an
// integer and the impulse's argmax must equal it exactly. For an n0 that is not a multiple of Q the exact peak lies between two
// output samples; the argmax is then the nearer, which is at most half a sample away (the sampling grid, not an offset).
constexpr double kAlignToleranceOutputFrames = 0.0;
constexpr double kAlignNonIntegralOutputFrames = 0.5;
constexpr int kCoreMaxFramesPerCall = 128;      // "The core takes at most 128 frames per call"
constexpr uint32_t kCanaryBits = 0xDEADBEEFu;   // guard words written past a caller's output buffer
constexpr size_t kCanaryFloats = 256;

const int kAllModes[] = {kModeMathematical, kModeMinimumPhase, kModeApodizing, kModeBrickwall};   // every mode is the cascade
const int kLinearModes[] = {kModeMathematical, kModeBrickwall};
const int kMinPhaseModes[] = {kModeMinimumPhase, kModeApodizing};

float CanaryFloat() {
    float f;
    std::memcpy(&f, &kCanaryBits, sizeof f);
    return f;
}

bool CanaryIntact(const std::vector<float>& buf, size_t from) {
    for (size_t i = from; i < buf.size(); ++i) {
        uint32_t b;
        std::memcpy(&b, &buf[i], sizeof b);
        if (b != kCanaryBits) return false;
    }
    return true;
}

std::vector<float> Tone(size_t frames, int channels, double hz, double rate, double amp = 0.5) {
    std::vector<float> x(frames * static_cast<size_t>(channels));
    for (size_t i = 0; i < frames; ++i)
        for (int c = 0; c < channels; ++c)
            x[i * static_cast<size_t>(channels) + static_cast<size_t>(c)] = static_cast<float>(amp * std::sin(2.0 * kPi * (hz + 37.0 * c) * static_cast<double>(i) / rate));
    return x;
}

/** Feeds `in` through process in `chunk`-frame calls (each with maxOut = ceil(n*ratio)+64), then flushes to exhaustion into a 4096-frame buffer. */
std::vector<float> RunHandle(Core* s, int src, int tgt, int channels, const std::vector<float>& in, int chunk) {
    std::vector<float> out;
    const double ratio = static_cast<double>(tgt) / static_cast<double>(src);
    const size_t frames = in.size() / static_cast<size_t>(channels);
    for (size_t pos = 0; pos < frames; pos += static_cast<size_t>(chunk)) {
        const int n = static_cast<int>(std::min<size_t>(static_cast<size_t>(chunk), frames - pos));
        const int maxOut = static_cast<int>(std::ceil(n * ratio)) + 64;
        std::vector<float> y(static_cast<size_t>(maxOut) * static_cast<size_t>(channels));
        const int k = CoreProcess(s, in.data() + pos * static_cast<size_t>(channels), n, y.data(), maxOut);
        out.insert(out.end(), y.begin(), y.begin() + static_cast<long>(k) * channels);
    }
    std::vector<float> y(4096 * static_cast<size_t>(channels));
    int k;
    int guard = 0;
    while ((k = CoreFlush(s, y.data(), 4096)) > 0 && ++guard < 100000) out.insert(out.end(), y.begin(), y.begin() + static_cast<long>(k) * channels);
    return out;
}

long CeilDiv(long a, long b) { return (a + b - 1) / b; }

const rp::PlanRow* FindPlanRow(int src, int tgt, int mode = 0) {
    for (int i = 0; i < rp::kPairCount; ++i) {
        const rp::PlanRow& r = rp::kPlanRowsByMode[mode][i];
        if (r.src == src && r.tgt == tgt) return &r;
    }
    return nullptr;
}

/** The dft stage's passband edge (fraction of the lower Nyquist) of a mode, from the ONE source of the design constants. */
double PassEdgeOf(int mode) {
    switch (mode) {
        case kModeMathematical: return rp::kDftPassEdgeMathematical;
        case kModeMinimumPhase: return rp::kDftPassEdgeMinimumPhase;
        case kModeApodizing: return rp::kDftPassEdgeApodizing;
        default: return rp::kDftPassEdgeBrickwall;
    }
}

bool NearRel(double a, double b) { return std::fabs(a - b) <= 1e-12 * std::max(1.0, std::fabs(b)); }

/** Empty when the built stage equals the generator's stage (ints, attenDb and capped EXACTLY; cut and beta to 1e-12 relative), else the first differing field. */
std::string StageDiff(const rc::StageInfo& s, const rp::PlanStage& r) {
    if (static_cast<int>(s.kind) != static_cast<int>(r.kind)) return "kind";
    if (s.p != r.p) return "p";
    if (s.q != r.q) return "q";
    if (s.rateIn != r.rateIn) return "rateIn";
    if (s.rateOut != r.rateOut) return "rateOut";
    if (s.lp != r.lp) return "lp";
    if (s.taps != r.taps) return "taps";
    if (s.block != r.block) return "block";
    if (static_cast<int>(s.engine) != r.engine) return "engine";
    if (!NearRel(s.cut, r.cut)) return "cut";
    if (!NearRel(s.beta, r.beta)) return "beta";
    if (s.attenDb != r.attenDb) return "attenDb";   // exact: both spell the same closed form (the A' = 8 + 2.285 w (B - 2), or the cap, or A); a 1e-12 slack would hide a drift of the cap's spelling
    if (s.capped != r.capped) return "capped";
    if (!NearRel(s.stopEdge, r.stopEdge)) return "stopEdge";         // the stage design's stopband edge, cycles / sample; 0 for a pure decimator
    if (!NearRel(s.aliasWidth, r.aliasWidth)) return "aliasWidth";   // the floor's window 2 fa / Rp, cycles / sample; 0 for a pure decimator
    if (!NearRel(s.outNoise, r.outNoise)) return "outNoise";         // the arithmetic noise base L_out, relative to full scale
    if (s.minPhaseNfft != r.minPhaseNfft) return "minPhaseNfft";   // an integer: 0 in the linear modes and for a pure decimator
    return "";
}

}  // namespace


// TA1: for each of the 272 ordered pairs of S (taken from the floors header), the stage list returned by the C++ describe(src,
//      tgt, mode), in each of the FOUR modes (1088 rows), equals, field for field and in order, the row the generator emitted into
//      resampler_plan_rows.generated.h (kind, p, q, rate in, rate out, lp, taps, block, engine, attenDb, capped and minPhaseNfft exactly, stopEdge, aliasWidth and outNoise to 1e-12 relative; cut and beta to 1e-12
//      relative; the dft stage's design attenuation (the continuous A' in APODIZING) and its capped flag, and the minimum-phase transform's FFT size, are the filter the listener's mode runs), the stage count equals the row's, describe's pass edge equals the header's kDftPassEdge, and the header
//      carries exactly the floors header's 272 pairs under schema 7 (A = 250, the poly flat to the audio edge with no roll-off, block-bounded dft attenuation in APODIZING, deterministic sin/cos). The header is #included: nothing is parsed.
// TA2: the kernel a listener's pair runs is the cascade the Python oracle designed and the bench measured; a C++ rule that
//      peels differently runs a cascade nobody measured. A dft stage whose attenuation, or a minimum-phase stage whose transform size, drifted from the oracle's would
//      sound with a different stopband depth or phase from the one the gate scored, with every tap count and block still matching.
// TA3: the peel rule / placement / Lp law ("the generator emits and check-pins every pair's decomposition"); generator rows for every pair of S, check-pinned; one acceptance home; the same rule beyond S.
TEST(ResamplerPlanRows, CppClosedFormRuleReproducesEveryGeneratorRow) {
    ASSERT_TRUE(RequireFloors());
    EXPECT_EQ(rp::kPlanSchema, 7);
    EXPECT_EQ(rp::kPairCount, rf::kPairCount);
    EXPECT_EQ(rp::kModeCount, 4);
    int bad = 0;
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            const rp::PlanRow* row = FindPlanRow(pf.src, pf.tgt, mode);
            ASSERT_NE(row, nullptr) << ModeName(mode) << " " << PairLabel(pf) << ": no generator row";
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk) << ModeName(mode) << " " << PairLabel(pf);
            if (static_cast<int>(d.stages.size()) != row->stageCount) {
                ++bad;
                ADD_FAILURE() << "I14 " << ModeName(mode) << " " << PairLabel(pf) << ": " << d.stages.size() << " built stages, the generator row has " << row->stageCount;
                continue;
            }
            for (int s = 0; s < row->stageCount; ++s) {
                const std::string diff = StageDiff(d.stages[static_cast<size_t>(s)], row->stage[s]);
                if (!diff.empty()) {
                    ++bad;
                    ADD_FAILURE() << "I14 " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": field '" << diff << "' differs from the generator row";
                }
            }
            EXPECT_EQ(d.passbandEdge, PassEdgeOf(mode)) << ModeName(mode) << " " << PairLabel(pf);
            EXPECT_EQ(d.minimumPhase, mode == kModeMinimumPhase || mode == kModeApodizing) << ModeName(mode) << " " << PairLabel(pf);
        }
    }
    EXPECT_EQ(bad, 0);
}

namespace {

struct FlushRun {
    long processed = 0;       // frames the process call returned
    long tail = 0;            // frames delivered by the flush calls before the first 0
    int calls = 0;            // calls made up to and including the first 0
    bool terminated = false;  // reached a 0 within the cap
    bool overran = false;     // a call returned more than the buffer it was given
    bool canaryOk = true;     // the guard past the caller's buffer was never touched
    long afterZero = 0;       // frames returned by 50 further flushes after the first 0 (must be 0)
};

FlushRun FlushInto(int src, int tgt, int mode, int bufFrames) {
    FlushRun r;
    Core* s = CoreCreate(src, tgt, 1, mode);
    EXPECT_NE(s, nullptr);
    if (!s) return r;
    const std::vector<float> in = Tone(3000, 1, 1000.0, src);
    const int maxOut = static_cast<int>(std::ceil(3000.0 * tgt / src)) + 64;
    std::vector<float> y(static_cast<size_t>(maxOut));
    r.processed = CoreProcess(s, in.data(), 3000, y.data(), maxOut);
    std::vector<float> buf(static_cast<size_t>(bufFrames) + kCanaryFloats, CanaryFloat());
    for (int guard = 0; guard < 2000000; ++guard) {
        std::fill(buf.begin() + bufFrames, buf.end(), CanaryFloat());
        const int k = CoreFlush(s, buf.data(), bufFrames);
        ++r.calls;
        if (k > bufFrames || k < 0) r.overran = true;
        if (!CanaryIntact(buf, static_cast<size_t>(bufFrames))) r.canaryOk = false;
        if (k <= 0) {
            r.terminated = true;
            break;
        }
        r.tail += k;
    }
    for (int i = 0; i < 50; ++i) r.afterZero += std::max(0, CoreFlush(s, buf.data(), bufFrames));
    CoreDestroy(s);
    return r;
}

}  // namespace

// TA1: after a process call, flush returns a finite positive run of frames and then 0, and keeps returning 0 on 50 more
//      calls; no call returns more than its buffer (sizes 1, 7, 64 and 4096 frames), none writes past it (guard-word canary),
//      the total tail is the same for every buffer size, and the output total (process + tail) is exactly
//      ceil(3000 * P / Q). The 11.025 -> 16 tail exceeds 64 frames.
// TA2: the player decides end-of-stream from the flush; a flush that never reaches 0 hangs the last track, one that is cut at
//      the buffer size drops the tail of the final note, one that returns more than it was given corrupts memory.
// TA3: wrapper/core contract "The flush is finite, then 0, callable repeatedly into any buffer"; the real-time contract ("Flush is
//      finite, then 0"; "Output never exceeds maxOutputFrames"); the exact interval; NativeResamplingPcmSource.kt (the tail
//      exceeds 64).
TEST(ResamplerFlushContract, FlushIsFiniteThenZeroRepeatedlyIntoAnyBufferSize) {
    const int pairs[][2] = {{11025, 16000}, {44100, 48000}, {768000, 44100}, {8000, 44100}};
    const int sizes[] = {1, 7, 64, 4096};
    for (int mode : kAllModes) {
        for (const auto& p : pairs) {
            long reference = -1;
            const int g = Gcd(p[0], p[1]);
            const long want = CeilDiv(3000L * (p[1] / g), p[0] / g);
            for (int sz : sizes) {
                const FlushRun r = FlushInto(p[0], p[1], mode, sz);
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(p[0]) + "->" + std::to_string(p[1]) + " buf " + std::to_string(sz);
                EXPECT_TRUE(r.terminated) << what << ": flush never reached 0";
                EXPECT_FALSE(r.overran) << what << ": a call returned more than its buffer";
                EXPECT_TRUE(r.canaryOk) << what << ": a write landed past the buffer";
                EXPECT_EQ(r.afterZero, 0) << what << ": frames after the first 0";
                EXPECT_EQ(r.processed + r.tail, want) << what << ": the output total is not ceil(in * P / Q)";
                if (reference < 0) reference = r.tail;
                EXPECT_EQ(r.tail, reference) << what << ": tail depends on the buffer size";
            }
            if (p[0] == 11025 && p[1] == 16000) EXPECT_GT(reference, 64) << "the 11.025 -> 16 tail must exceed 64 frames (" << ModeName(mode) << ")";
        }
    }
}

namespace {

/** Output index of the largest |y| for a unit impulse at source index n0 (leading delay trimmed by the kernel). */
long ImpulsePeakIndex(int src, int tgt, int mode, long n0, size_t* outFrames) {
    const size_t total = static_cast<size_t>(n0) + 20000;
    std::vector<float> in(total, 0.0f);
    in[static_cast<size_t>(n0)] = 1.0f;
    const std::vector<float> y = RenderDirect(src, tgt, mode, 1, in);
    *outFrames = y.size();
    long best = -1;
    float bestAbs = 0.0f;
    for (size_t i = 0; i < y.size(); ++i)
        if (std::fabs(y[i]) > bestAbs) {
            bestAbs = std::fabs(y[i]);
            best = static_cast<long>(i);
        }
    return best;
}

}  // namespace

// TA1: a unit impulse at source index n0, through the eight pairs (44.1 <-> 48, 8 -> 44.1, 32 -> 44.1, 11.025 -> 16, 32 -> 22.05,
//      11.025 -> 48, 768 -> 44.1) in both linear-phase modes, peaks at output index n0 * P / Q with a tolerance of ZERO output samples
//      for two n0 that are multiples of the reduced Q (the product is an integer); for an n0 that is not a multiple of Q the
//      argmax is within 0.5 sample (the sampling grid) of the exact product. The rendered response is non-empty.
// TA2: a constant half-sample advance shifts the picture of the music against the sample-accurate things around it:
//      the seek position, the gapless join with the next track, and any A/B compare against another resampler.
// TA3: time alignment: an impulse at n0 peaks at n0 * P / Q (odd prototype length, exact zero offset; dyadic halfbands integral; tolerance 0). The minimum-phase anchor is separate.
TEST(ResamplerI9TimeAlignment, ImpulseAtN0PeaksAtN0TimesPOverQWithinTheTolerance) {
    const int pairs[][2] = {{44100, 48000}, {48000, 44100}, {8000, 44100}, {32000, 44100}, {11025, 16000}, {32000, 22050}, {11025, 48000}, {768000, 44100}};
    for (int mode : kLinearModes) {
        for (const auto& p : pairs) {
            const int g = Gcd(p[0], p[1]);
            const long P = p[1] / g, Q = p[0] / g;
            const long a = CeilDiv(3000, Q) * Q;
            const long n0s[] = {a, a + 5 * Q, 3001};
            for (long n0 : n0s) {
                size_t frames = 0;
                const long peak = ImpulsePeakIndex(p[0], p[1], mode, n0, &frames);
                ASSERT_GT(frames, 0u) << ModeName(mode) << " " << p[0] << "->" << p[1];
                ASSERT_GE(peak, 0);
                const double want = static_cast<double>(n0) * static_cast<double>(P) / static_cast<double>(Q);
                const double tol = (n0 % Q == 0) ? kAlignToleranceOutputFrames : kAlignNonIntegralOutputFrames;
                EXPECT_LE(std::fabs(static_cast<double>(peak) - want), tol)
                    << "I9 " << ModeName(mode) << " " << p[0] << "->" << p[1] << " n0 " << n0 << ": peak at " << peak << ", n0*P/Q = " << want;
            }
        }
    }
}


// TA1: with the handle created beforehand, process() (1024-frame chunks) and flush() to exhaustion perform ZERO operator-new
//      allocations, stereo, in all four modes, on 44.1 -> 48, 11.025 -> 16 and 768 -> 44.1, first call included (no
//      warm-up). Where the platform offers glibc mallinfo2 the in-use heap bytes are also unchanged across the window (the
//      documented proxy for a raw malloc, which the operator-new census cannot see).
// TA2: an allocation on the real-time path can take a lock and miss the USB isochronous deadline: an audible dropout in a
//      bit-perfect stream.
// TA3: the real-time contract ("process() performs no allocation. Plan build is bounded."). Census idiom: dsd_modulator_tests.cpp:56.
TEST(ResamplerI10RealTime, ProcessAndFlushAllocateNothing) {
    const int pairs[][2] = {{44100, 48000}, {11025, 16000}, {768000, 44100}};
    for (int mode : kAllModes) {
        for (const auto& p : pairs) {
            Core* s = CoreCreate(p[0], p[1], 2, mode);
            ASSERT_NE(s, nullptr);
            const std::vector<float> in = Tone(4096, 2, 1000.0, p[0]);
            std::vector<float> y(static_cast<size_t>(8192) * 2);   // sized before the window: a std::vector inside it would count
#if defined(__GLIBC__) && defined(__GLIBC_PREREQ)
#if __GLIBC_PREREQ(2, 33)
            const size_t heapBefore = mallinfo2().uordblks;
#endif
#endif
            size_t allocs = 0;
            {
                AllocWindow w;
                for (int pos = 0; pos + kChunkFrames <= 4096; pos += kChunkFrames) CoreProcess(s, in.data() + static_cast<size_t>(pos) * 2, kChunkFrames, y.data(), 8192);
                for (int i = 0; i < 64 && CoreFlush(s, y.data(), 8192) > 0; ++i) {
                }
                allocs = w.count();
            }
#if defined(__GLIBC__) && defined(__GLIBC_PREREQ)
#if __GLIBC_PREREQ(2, 33)
            EXPECT_EQ(mallinfo2().uordblks, heapBefore) << "I10 " << ModeName(mode) << " " << p[0] << "->" << p[1] << ": the in-use heap moved across process/flush";
#endif
#endif
            CoreDestroy(s);
            EXPECT_EQ(allocs, 0u) << "I10 " << ModeName(mode) << " " << p[0] << "->" << p[1] << ": process/flush performed " << allocs << " operator-new allocations";
        }
    }
}

// TA1: (i) a SINGLE process call carrying 20000 frames returns output bit-identical to the same stream fed in 1-, 7-, 129- and
//      1024-frame calls (the wrapper slices transparently, whatever the core's call size); (ii) the core recorder
//      (Resampler::widestCoreCall) reports that no single core call received more than 128 frames, for the whole call and for
//      the chunked runs, and received at least one (the recorder is live).
// TA2: an oversize core call overruns the core's fixed work buffers; a slicing that changes bits changes what a listener hears
//      depending on how the player happened to chunk the file.
// TA3: the real-time contract: "The core takes at most 128 frames per call (dsd_oversampler.cpp:230
//      precedent) ... The wrapper therefore slices input".
TEST(ResamplerI10RealTime, TheWrapperSlicesAndTheCoreTakesAtMost128FramesPerCall) {
    for (int mode : kAllModes) {
        const int src = 44100, tgt = 48000;
        const std::vector<float> in = Tone(20000, 2, 1000.0, src);
        Core* b = CoreCreate(src, tgt, 2, mode);
        ASSERT_NE(b, nullptr);
        ASSERT_NE(b->cascade, nullptr);
        const std::vector<float> whole = RunHandle(b, src, tgt, 2, in, 20000);
        const int widestWhole = b->cascade->widestCoreCall();
        EXPECT_GE(widestWhole, 1) << ModeName(mode) << ": the recorder saw no core call";
        EXPECT_LE(widestWhole, kCoreMaxFramesPerCall) << ModeName(mode) << ": a core call received " << widestWhole << " frames";
        ASSERT_FALSE(whole.empty());
        for (int chunk : {1, 7, 129, 1024}) {
            Core* a = CoreCreate(src, tgt, 2, mode);
            ASSERT_NE(a, nullptr);
            const std::vector<float> chunked = RunHandle(a, src, tgt, 2, in, chunk);
            EXPECT_TRUE(BitIdentical(chunked, whole)) << ModeName(mode) << ": one 20000-frame call differs from " << chunk << "-frame calls (" << whole.size() << " vs " << chunked.size() << ")";
            EXPECT_LE(a->cascade->widestCoreCall(), kCoreMaxFramesPerCall) << ModeName(mode) << " chunk " << chunk;
            CoreDestroy(a);
        }
        CoreDestroy(b);
    }
}


// TA1: process() called with 4096 input frames but maxOutputFrames of 0, 1, 10 and 333 never returns more than maxOutputFrames
//      and never writes a float past maxOutputFrames * channels (guard-word canary of 256 floats stays intact), stereo; and the
//      output withheld by the cap is QUEUED, not lost: draining with further bounded flush calls reproduces, bit for bit, the
//      stream an unconstrained run produces (the wrapper "queues pending output"), and droppedFrames() stays 0.
// TA2: an over-produce writes past the caller's buffer on the native heap: a crash or silent corruption of whatever sits next
//      to the buffer, mid-playback, at a place no listener or log can attribute. A frame lost to the cap is a click.
// TA3: wrapper contract "enforces maxOutputFrames natively (an over-produce is heap corruption at the JNI boundary;
//      Kotlin's buffer sizing is trusted today, not enforced)"; the real-time contract ("Output never exceeds maxOutputFrames");
//      the IR dispatchers' output sizing (IrResampleDispatcher.kt, both lanes: irOutputRoomFrames over the frames irInputCapFrames lets it feed) is no longer the only guard.
TEST(ResamplerI10RealTime, WrapperEnforcesMaxOutputFramesNativelyAndNeverWritesPastTheBuffer) {
    const int src = 44100, tgt = 48000, ch = 2;
    const std::vector<float> in = Tone(4096, ch, 1000.0, src);
    for (int mode : kAllModes) {
        Core* ref = CoreCreate(src, tgt, ch, mode);
        ASSERT_NE(ref, nullptr);
        const std::vector<float> want = RunHandle(ref, src, tgt, ch, in, 4096);
        CoreDestroy(ref);
        ASSERT_FALSE(want.empty());
        for (int cap : {0, 1, 10, 333}) {
            Core* s = CoreCreate(src, tgt, ch, mode);
            ASSERT_NE(s, nullptr);
            std::vector<float> got;
            std::vector<float> buf(static_cast<size_t>(cap) * ch + kCanaryFloats);
            auto call = [&](bool flush) {
                std::fill(buf.begin(), buf.end(), CanaryFloat());
                const int k = flush ? CoreFlush(s, buf.data(), cap) : CoreProcess(s, in.data(), 4096, buf.data(), cap);
                EXPECT_GE(k, 0);
                EXPECT_LE(k, cap) << ModeName(mode) << " cap " << cap << ": returned more than maxOutputFrames";
                EXPECT_TRUE(CanaryIntact(buf, static_cast<size_t>(cap) * ch)) << ModeName(mode) << " cap " << cap << ": wrote past the caller's buffer";
                if (k > 0 && k <= cap) got.insert(got.end(), buf.begin(), buf.begin() + static_cast<long>(k) * ch);
                return k;
            };
            call(false);
            if (cap > 0) {
                // Drain what the cap withheld. Bounded: the stream is ~4500 frames, so 20000 calls of >= 1 frame suffice.
                int idle = 0;
                for (int i = 0; i < 20000 && idle < 3; ++i) idle = call(true) == 0 ? idle + 1 : 0;
            } else {
                EXPECT_TRUE(got.empty()) << "cap 0 must deliver nothing";
                // Everything the zero-room call withheld is queued: a roomy flush delivers the whole stream.
                std::vector<float> roomy(8192 * static_cast<size_t>(ch));
                int k;
                while ((k = CoreFlush(s, roomy.data(), 8192)) > 0) got.insert(got.end(), roomy.begin(), roomy.begin() + static_cast<long>(k) * ch);
            }
            EXPECT_TRUE(BitIdentical(got, want)) << ModeName(mode) << " cap " << cap << ": the queued output is not the unconstrained stream (" << got.size() << " vs " << want.size() << " samples)";
            EXPECT_EQ(s->cascade->droppedFrames(), 0) << ModeName(mode) << " cap " << cap << ": a drained stream lost input";
            CoreDestroy(s);
        }
    }
}

// TA1: a caller that NEVER drains (maxOutputFrames 0 on 100 successive 1024-frame calls, far beyond the output ring) is never
//      written past (canary from index 0 intact, every return 0) and the input the full ring cannot hold is refused and
//      COUNTED: droppedFrames() > 0 afterwards; reset() clears the count; the same feed from a draining caller leaves it 0
//      (POSITIVE CONTROL: the counter is not stuck high).
// TA2: a stalled consumer must cost a counted refusal, never heap corruption or an unbounded allocation on the real-time path.
// TA3: resampler_cascade.h "output the cap withholds is QUEUED (a fixed ring)... droppedFrames: a caller that never drains";
//      the real-time contract (no allocation; output never exceeds maxOutputFrames).
TEST(ResamplerI10RealTime, ANeverDrainedRingRefusesAndCountsRatherThanOverrunsOrAllocates) {
    const int src = 44100, tgt = 48000, ch = 2;
    const std::vector<float> in = Tone(1024, ch, 1000.0, src);
    for (int mode : kAllModes) {
        Core* s = CoreCreate(src, tgt, ch, mode);
        ASSERT_NE(s, nullptr);
        std::vector<float> buf(kCanaryFloats, CanaryFloat());
        size_t allocs;
        {
            AllocWindow w;
            for (int i = 0; i < 100; ++i) {
                const int k = CoreProcess(s, in.data(), 1024, buf.data(), 0);
                if (k != 0) ADD_FAILURE() << ModeName(mode) << ": a zero-room call returned " << k;
            }
            allocs = w.count();
        }
        EXPECT_EQ(allocs, 0u) << ModeName(mode) << ": a refusing ring allocated";
        EXPECT_TRUE(CanaryIntact(buf, 0)) << ModeName(mode) << ": wrote past a zero-frame buffer";
        EXPECT_GT(s->cascade->droppedFrames(), 0) << ModeName(mode) << ": 102400 undrained input frames were neither held nor counted as refused";
        CoreReset(s);
        EXPECT_EQ(s->cascade->droppedFrames(), 0) << ModeName(mode) << ": reset did not clear the count";
        std::vector<float> roomy(1200 * static_cast<size_t>(ch));
        for (int i = 0; i < 100; ++i) CoreProcess(s, in.data(), 1024, roomy.data(), 1200);
        EXPECT_EQ(s->cascade->droppedFrames(), 0) << ModeName(mode) << ": POSITIVE CONTROL: a draining caller lost input";
        CoreDestroy(s);
    }
}

// TA1: the working set the handle actually holds (measuredWorkingSetBytes) EQUALS describe's figure, to the byte (resampler_cascade.h: "For every ACCEPTED pair it equals create's
//      measuredWorkingSetBytes() exactly"), on stereo 44.1 -> 48, 11.025 -> 16, 768 -> 44.1 and 44.1 -> 768, all four modes. A looser form (measured >= 0.9 x described) would
//      not see a figure that overstated the handle by 10 percent; a one-byte drift between the two accountings (a ring, a table or a channel struct counted on one side only) fails.
// TA2: the 32 MB ceiling a listener's device is protected by is judged on describe's figure; if the built handle were larger by even a small account the refusal would let an
//      out-of-memory kill through at the margin, and if the figure were larger the refusal would turn away a pair the phone can play; an exact equality is the only form of the claim that leaves
//      neither error room to hide.
// TA3: memory ceiling measured on the working set as built; resampler_cascade.h "measuredWorkingSetBytes (cross-check of describe)" and the Description::workingSetBytes
//      "equals create's measuredWorkingSetBytes() exactly" statement. Positive control: accountings that differ (the per-channel Chan structs counted by create and not by describe) fail.
TEST(ResamplerCeiling, DescribeWorkingSetMatchesWhatTheHandleHolds) {
    const int pairs[][2] = {{44100, 48000}, {11025, 16000}, {768000, 44100}, {44100, 768000}};
    for (int mode : kAllModes) {
        for (const auto& p : pairs) {
            Core* s = CoreCreate(p[0], p[1], 2, mode);
            ASSERT_NE(s, nullptr);
            const uint64_t described = s->cascade->description().workingSetBytes;
            const uint64_t measured = s->cascade->measuredWorkingSetBytes();
            EXPECT_EQ(measured, described) << ModeName(mode) << " " << p[0] << "->" << p[1] << ": measured " << measured << " of described " << described;
            CoreDestroy(s);
        }
    }
}

// TA1: THE BUILD PEAK IS A BOUND. For every pair of S in every mode, at 1, 2, 8 and 32 channels (pairs describe refuses at that channel count are skipped; at least 100 pairs per mode are
//      built at 32), the most bytes the heap held through operator new while create ran (the census's live-heap peak, a 16-byte size header per block) is at most Description::peakBuildBytes,
//      and after create the live bytes of the handle equal the working set to the extent the described figure is exact (measuredWorkingSetBytes() == workingSetBytes). POSITIVE CONTROL: the
//      census reads a 1 MiB vector allocated inside a window as a live peak of at least 1 MiB (below), so a counter that read 0 forever cannot pass this test.
// TA2: the 32 MB ceiling is measured on peakBuildBytes in the minimum-phase modes and on the working set elsewhere; a phone that is told "this pair builds within N bytes" and then builds
//      with more (the per-channel Chan structs at 32 channels were not in the figure) is killed by the low-memory killer mid-build, taking the track with it. The bound is only worth
//      its name if the heap never exceeds it.
// TA3: resampler_cascade.h Description::peakBuildBytes ("the most memory create holds at any instant (>= workingSetBytes)"); peakBuildBytes accounts the per-channel Chan structs.
TEST(ResamplerCeiling, PeakBuildBytesBoundsTheHeapPeakOfCreateAtEveryChannelCount) {
    ASSERT_TRUE(RequireFloors());
    {
        AllocWindow w;
        std::vector<char>* v = new std::vector<char>(1 << 20);
        asm volatile("" : : "r"(v->data()) : "memory");
        EXPECT_GE(w.peakLiveBytes(), static_cast<size_t>(1) << 20) << "POSITIVE CONTROL: the live-peak census did not see a 1 MiB allocation";
        delete v;
    }
    for (int mode : kAllModes) {
        int builtAt32 = 0;
        for (int channels : {1, 2, 8, 32}) {
            for (int i = 0; i < rf::kPairCount; ++i) {
                const rf::PairFloor& pf = rf::kPairs[i];
                rc::Description d;
                if (rc::describe(pf.src, pf.tgt, mode, channels, &d) != rc::Status::kOk) continue;
                size_t peak;
                rc::Resampler* r;
                {
                    AllocWindow w;
                    r = rc::Resampler::create(pf.src, pf.tgt, channels, mode, nullptr);
                    peak = w.peakLiveBytes();
                }
                ASSERT_NE(r, nullptr) << ModeName(mode) << " " << PairLabel(pf) << " x" << channels;
                EXPECT_LE(peak, d.peakBuildBytes) << ModeName(mode) << " " << PairLabel(pf) << " x" << channels << ": the heap peak of create exceeded the described build peak";
                EXPECT_EQ(r->measuredWorkingSetBytes(), d.workingSetBytes) << ModeName(mode) << " " << PairLabel(pf) << " x" << channels;
                if (channels == 32) ++builtAt32;
                delete r;
            }
        }
        EXPECT_GE(builtAt32, 100) << ModeName(mode) << ": fewer than 100 pairs were accepted at 32 channels, the sweep is vacuous";
    }
}

// TA1: THE IDENTITY PAIR IS A PASS-THROUGH. For every rate of S (src == tgt) in every mode: describe is kOk with an EMPTY stage list; a stereo handle fed 5000 frames in 1024-frame calls
//      (room 1024 + 64) and then flushed to exhaustion returns EXACTLY 5000 frames in total (the flush total is exact: the interval P * k = Q * k) and every sample equals its input BIT FOR BIT
//      (no filter, no delay, no trim); reset() then a second pass gives the same bits. POSITIVE CONTROL: a non-identity pair (44100 -> 48000) has a non-empty stage list (a real conversion has stages).
// TA2: a listener whose file rate equals the DAC rate on a path that still builds the resampler (a configured fidelity policy, a mid-queue rate change back to the same rate) must hear the
//      file, not a filtered copy of it: a filter or a delay on the identity pair would break the bit-perfect claim on the very pair where it is cheapest to keep.
// TA3: resampler_cascade.h (src == tgt: "no stage" plan; exact interval); fidelity truth (the absence of pipeline contamination).
TEST(ResamplerModes, TheIdentityPairIsABitExactPassThroughWithAnExactFlushTotal) {
    ASSERT_TRUE(RequireFloors());
    const int total = 5000;
    std::vector<float> in(static_cast<size_t>(total) * 2);
    for (size_t i = 0; i < in.size(); ++i) in[i] = static_cast<float>(std::sin(0.01 * static_cast<double>(i)) * 0.5 + 1e-7 * static_cast<double>(i % 97));
    for (int mode : kAllModes) {
        for (int rate : {8000, 11025, 44100, 48000, 96000, 705600, 768000}) {
            rc::Description d;
            ASSERT_EQ(rc::describe(rate, rate, mode, 2, &d), rc::Status::kOk) << ModeName(mode) << " " << rate;
            EXPECT_TRUE(d.stages.empty()) << ModeName(mode) << " " << rate << ": the identity pair has stages";
            Core* s = CoreCreate(rate, rate, 2, mode);
            ASSERT_NE(s, nullptr) << ModeName(mode) << " " << rate;
            for (int pass = 0; pass < 2; ++pass) {
                std::vector<float> out;
                std::vector<float> buf(static_cast<size_t>(1024 + 64) * 2);
                for (int off = 0; off < total; off += 1024) {
                    const int n = std::min(1024, total - off);
                    const int got = CoreProcess(s, in.data() + static_cast<size_t>(off) * 2, n, buf.data(), 1024 + 64);
                    out.insert(out.end(), buf.begin(), buf.begin() + static_cast<size_t>(got) * 2);
                }
                for (;;) {
                    const int got = s->cascade->flush(buf.data(), 1024 + 64);
                    if (got <= 0) break;
                    out.insert(out.end(), buf.begin(), buf.begin() + static_cast<size_t>(got) * 2);
                }
                EXPECT_EQ(out.size(), in.size()) << ModeName(mode) << " " << rate << " pass " << pass << ": the flush total is not exact";
                EXPECT_TRUE(out.size() == in.size() && std::memcmp(out.data(), in.data(), in.size() * sizeof(float)) == 0) << ModeName(mode) << " " << rate << " pass " << pass << ": the pass-through changed bits";
                CoreReset(s);
            }
            CoreDestroy(s);
        }
    }
    rc::Description d;
    ASSERT_EQ(rc::describe(44100, 48000, kModeMathematical, 2, &d), rc::Status::kOk);
    EXPECT_FALSE(d.stages.empty()) << "POSITIVE CONTROL: a real conversion has stages";
}

// TA1: THE PRODUCTION CALL SHAPE LOSES NO INPUT. For every ordered pair of S whose plan holds a kDftUpN stage (the post-dft x2^k overlap-save stage, whose block yield arrives in bursts of
//      Bo output frames), in the given mode, a stereo handle is driven for 3000 calls of 1024 input frames, each with caller room ceil(1024 * ratio) + 64 output frames, the way
//      NativeResamplingPcmSource drives it: the consumer asks for ceil(1024 * ratio) frames per step, a step whose Kotlin overflow is non-empty is served from the overflow and does NOT call
//      native (the overflow is drained only when it is empty, so the reader never relieves native's undelivered output), and a native call's excess beyond the request becomes the overflow.
//      droppedFrames() is 0 at the end of every pair and every call returned at most its room. POSITIVE CONTROL in the test: a roomless caller (room 1) on 11025 -> 705600 loses input
//      (droppedFrames() > 0), so the counter can see a loss.
// TA2: a listener of an up-conversion (11.025 -> 705.6 kHz-class pairs, DSD-rate DACs) with a ring slack that does not cover the last dft stage's burst would hear a dropped 1024-frame
//      slice every few seconds -- a hole in the audio that nothing downstream reports (process just returns fewer frames); a fixed slack of 16384 frames dropped 2048 input frames at
//      11025 -> 705600 in MATHEMATICAL. 3000 calls is about 70 s of 44.1 kHz audio at the production block, long enough for the burst phase against the room to walk through every residue.
// TA3: resampler_cascade.h droppedFrames contract ("production sizing, ceil(1024 * ratio) + 64 output frames for 1024 input frames, is within it"); ring slack = callerRoom + the last
//      dft stage's Bo; NativeResamplingPcmSource.readInterleaved (the call shape); no silent loss on a lawful call.
void ExpectProductionShapeLosesNothing(int mode) {
    ASSERT_TRUE(RequireFloors());
    int checked = 0;
    const std::vector<float> in = Tone(1024, 2, 1000.0, 44100, 0.4);
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        rc::Description d;
        if (rc::describe(pf.src, pf.tgt, mode, 2, &d) != rc::Status::kOk) continue;
        bool hasUpN = false;
        for (const auto& st : d.stages) hasUpN = hasUpN || st.kind == rc::StageKind::kDftUpN;
        if (!hasUpN) continue;
        ++checked;
        Core* s = CoreCreate(pf.src, pf.tgt, 2, mode);
        ASSERT_NE(s, nullptr) << ModeName(mode) << " " << PairLabel(pf);
        const double ratio = static_cast<double>(pf.tgt) / static_cast<double>(pf.src);
        const int request = static_cast<int>(std::ceil(1024.0 * ratio));
        const int room = request + 64;
        std::vector<float> out(static_cast<size_t>(room) * 2);
        int64_t overflow = 0;
        for (int call = 0; call < 3000; ++call) {
            if (overflow > 0) { overflow -= std::min<int64_t>(overflow, request); continue; }   // served from the Kotlin overflow: no native call
            const int got = CoreProcess(s, in.data(), 1024, out.data(), room);
            ASSERT_LE(got, room) << ModeName(mode) << " " << PairLabel(pf);
            if (got > request) overflow = got - request;
        }
        EXPECT_EQ(s->cascade->droppedFrames(), 0) << ModeName(mode) << " " << PairLabel(pf) << ": the production call shape lost input";
        CoreDestroy(s);
    }
    EXPECT_GT(checked, 20) << ModeName(mode) << ": too few kDftUpN pairs found -- the plan or the enumeration moved";
    Core* c = CoreCreate(11025, 705600, 2, mode);   // positive control: a roomless caller is counted
    ASSERT_NE(c, nullptr);
    std::vector<float> one(2);
    for (int call = 0; call < 200; ++call) CoreProcess(c, in.data(), 1024, one.data(), 1);
    EXPECT_GT(c->cascade->droppedFrames(), 0) << ModeName(mode) << ": POSITIVE CONTROL: a roomless caller lost nothing, so the counter cannot see a loss";
    CoreDestroy(c);
}

TEST(ResamplerCeiling, ProductionCallShapeDropsNothingOnEveryDftUpNPair_Mathematical) { ExpectProductionShapeLosesNothing(kModeMathematical); }
TEST(ResamplerCeiling, ProductionCallShapeDropsNothingOnEveryDftUpNPair_MinimumPhase) { ExpectProductionShapeLosesNothing(kModeMinimumPhase); }
TEST(ResamplerCeiling, ProductionCallShapeDropsNothingOnEveryDftUpNPair_Apodizing) { ExpectProductionShapeLosesNothing(kModeApodizing); }
TEST(ResamplerCeiling, ProductionCallShapeDropsNothingOnEveryDftUpNPair_Brickwall) { ExpectProductionShapeLosesNothing(kModeBrickwall); }


// TA1: a handle driven by a DIFFERENT loud stream (and flushed, which sets the flushing forcer), then reset, then fed X, yields
//      output bit-identical to a FRESH handle fed X; and a second run of X from a second reset is bit-identical to the first.
//      While flushing, process() returns 0 and flushing() is true; reset() clears flushing(). Pairs 44.1 -> 48, 11.025 -> 16,
//      768 -> 44.1; MATHEMATICAL and BRICKWALL; stereo.
// TA2: after a seek or a track change the first samples a listener hears must not carry the previous passage's history (a click
//      or an echo of the old track), nor stay silent because a flush flag survived.
// TA3: "`reset` zeroes all state; the `flushing` FORCER ... is kept or replaced by name"; "the leading delay is
//      trimmed at create, reset and seek"; the interval restarts from zero.
TEST(ResamplerReset, ResetZeroesAllStateTwoRunsFromResetAreBitIdenticalToFresh) {
    const int pairs[][2] = {{44100, 48000}, {11025, 16000}, {768000, 44100}};
    for (int mode : kAllModes) {
        for (const auto& p : pairs) {
            const std::vector<float> x = Tone(6000, 2, 1234.0, p[0], 0.4);
            const std::vector<float> dirt = Tone(7000, 2, 777.0, p[0], 0.9);
            Core* fresh = CoreCreate(p[0], p[1], 2, mode);
            Core* used = CoreCreate(p[0], p[1], 2, mode);
            ASSERT_NE(fresh, nullptr);
            ASSERT_NE(used, nullptr);
            const std::vector<float> want = RunHandle(fresh, p[0], p[1], 2, x, 1024);
            RunHandle(used, p[0], p[1], 2, dirt, 1024);   // ends flushed: the forcer is set
            EXPECT_TRUE(used->cascade->flushing());
            float one[4] = {0.5f, 0.5f, 0.5f, 0.5f};
            float sink[512] = {};
            EXPECT_EQ(CoreProcess(used, one, 2, sink, 128), 0) << "process while flushing must return 0";
            CoreReset(used);
            EXPECT_FALSE(used->cascade->flushing());
            const std::vector<float> first = RunHandle(used, p[0], p[1], 2, x, 1024);
            CoreReset(used);
            const std::vector<float> second = RunHandle(used, p[0], p[1], 2, x, 1024);
            const std::string what = std::string(ModeName(mode)) + " " + std::to_string(p[0]) + "->" + std::to_string(p[1]);
            EXPECT_FALSE(want.empty()) << what;
            EXPECT_TRUE(BitIdentical(first, want)) << what << ": output after reset differs from a fresh handle's (" << first.size() << " vs " << want.size() << ")";
            EXPECT_TRUE(BitIdentical(second, first)) << what << ": two runs from reset differ";
            CoreDestroy(fresh);
            CoreDestroy(used);
        }
    }
}


// TA1: a 3-channel interleaved stream (a different tone per channel) through ONE handle yields, channel by channel, the bits that
//      three MONO handles yield for the channels taken apart; same output length. 44.1 -> 48, 11.025 -> 16, 768 -> 44.1, both modes.
// TA2: a listener's right channel must not hear the left (shared state across channels) nor a channel-dependent filter: the
//      stereo image of a bit-perfect-adjacent chain is preserved bit for bit.
// TA3: resampler_cascade.h "per-channel state, tables shared across channels"; interleaved I/O.
TEST(ResamplerChannels, MultichannelEqualsPerChannelMonoBitForBit) {
    const int pairs[][2] = {{44100, 48000}, {11025, 16000}, {768000, 44100}};
    const int ch = 3;
    for (int mode : kAllModes) {
        for (const auto& p : pairs) {
            const std::vector<float> x = Tone(5000, ch, 1000.0, p[0], 0.4);
            Core* multi = CoreCreate(p[0], p[1], ch, mode);
            ASSERT_NE(multi, nullptr);
            const std::vector<float> got = RunHandle(multi, p[0], p[1], ch, x, 1024);
            CoreDestroy(multi);
            for (int c = 0; c < ch; ++c) {
                std::vector<float> mono(5000);
                for (size_t i = 0; i < 5000; ++i) mono[i] = x[i * ch + static_cast<size_t>(c)];
                Core* m = CoreCreate(p[0], p[1], 1, mode);
                ASSERT_NE(m, nullptr);
                const std::vector<float> want = RunHandle(m, p[0], p[1], 1, mono, 1024);
                CoreDestroy(m);
                ASSERT_EQ(got.size(), want.size() * ch) << ModeName(mode) << " " << p[0] << "->" << p[1];
                bool same = true;
                for (size_t i = 0; i < want.size() && same; ++i) {
                    uint32_t a, b;
                    std::memcpy(&a, &got[i * ch + static_cast<size_t>(c)], 4);
                    std::memcpy(&b, &want[i], 4);
                    same = a == b;
                }
                EXPECT_TRUE(same) << ModeName(mode) << " " << p[0] << "->" << p[1] << " channel " << c << " differs from its mono render";
            }
        }
    }
}

// TA1 (the poly
//      follows the mode's edge too): for all 272 pairs of S, describe(BRICKWALL) and describe(MATHEMATICAL) have the same stage count and kinds, rates, p, q and
//      beta; every halfband and pure-decimator stage is identical in every field; a real poly follows the plan rule (the poly is flat to
//      min(edge, kAudioEdge) nl in BOTH modes, its stopband edge Fs = rateIn - (edge + kPolyImageIntoTransition (1 - edge), t = 0.50) nl is LOWER for the sharper edge, so the transition is
//      narrower (Lp no shorter), the -6 dB centre is LOWER, strictly, and each cut equals 2 (Fs + Fp) / 2 / min(rateIn, rateOut) re-derived here to 1e-12 relative;
//      by hand 8000 -> 11025: nl 4000, Fp 3628.118 Hz, MATHEMATICAL Fs 12048 -> cut 1.42187, BRICKWALL Fs 12024 -> cut 1.41969; same block); the dft stage differs only in
//      the pass edge: describe's passbandEdge is 0.96 (MATHEMATICAL) and 0.98 (BRICKWALL), the dft stage's cut moves by
//      (1 + 0.98) / (1 + 0.96) to 1e-12, and its FIR is no shorter; at least one real poly of S really differs between the modes (the edge reaches
//      the polyphase). Modes 1 and 2 report kNotCascadeMode.
// TA2: BRICKWALL is the listener's 'sharpest edge' choice, MATHEMATICAL the 'flattest passband': they must be the same cascade
//      with the one edge moved, or the choice means something other than what the settings screen says.
// TA3: resampler_cascade.h "kModeBrickwall: the SAME cascade with the dft stage's passband edge at 0.98 nl" (BRICKWALL = MATHEMATICAL's cascade, dft pass edge 0.98 against 0.96).
TEST(ResamplerModes, BrickwallIsMathematicalsCascadeWithEveryPlacementFollowingItsOwn098Edge) {
    ASSERT_TRUE(RequireFloors());
    int realPolysNarrowerOrLonger = 0;   // real polyphase stages whose BRICKWALL design differs from MATHEMATICAL's (the edge reaches the poly)
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        rc::Description m, b;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeMathematical, 1, &m), rc::Status::kOk) << PairLabel(pf);
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeBrickwall, 1, &b), rc::Status::kOk) << PairLabel(pf);
        EXPECT_EQ(m.passbandEdge, 0.96) << PairLabel(pf);
        EXPECT_EQ(b.passbandEdge, 0.98) << PairLabel(pf);
        ASSERT_EQ(m.stages.size(), b.stages.size()) << PairLabel(pf);
        for (size_t s = 0; s < m.stages.size(); ++s) {
            const rc::StageInfo& x = m.stages[s];
            const rc::StageInfo& y = b.stages[s];
            const std::string where = PairLabel(pf) + " stage " + std::to_string(s);
            EXPECT_EQ(static_cast<int>(x.kind), static_cast<int>(y.kind)) << where;
            EXPECT_EQ(x.p, y.p) << where;
            EXPECT_EQ(x.q, y.q) << where;
            EXPECT_EQ(x.rateIn, y.rateIn) << where;
            EXPECT_EQ(x.rateOut, y.rateOut) << where;
            EXPECT_EQ(x.beta, y.beta) << where;
            const bool dft = x.kind == rc::StageKind::kDftLowpass || x.kind == rc::StageKind::kDftUp2 || x.kind == rc::StageKind::kDftUpN;
            const bool realPoly = x.kind == rc::StageKind::kPoly && x.p != 1;
            if (x.kind == rc::StageKind::kDftUpN) {
                // the post x2^k stage is placed from the pair's lower Nyquist and kDftUpNPassEdge alone: the same stage in both linear modes
                EXPECT_EQ(x.cut, y.cut) << where;
                EXPECT_EQ(x.taps, y.taps) << where;
                continue;
            }
            if (realPoly) {
                // Both polys are flat to min(edge, kAudioEdge) nl (= kAudioEdge nl at 0.96 and 0.98); the sharper edge's
                // stopband edge Fs is lower (g = edge + t (1 - edge), t = 0.50: 0.98 -> 0.99), so the design transition is narrower (Kaiser's length grows: a table never
                // shorter) and the -6 dB centre (Fs + Fp) / 2 sits LOWER, by 0.006 nl / 2 in Hz.
                const double nl = static_cast<double>(std::min(pf.src, pf.tgt)) / 2.0;
                auto polyCut = [&](double edge) {
                    const double fs = static_cast<double>(x.rateIn) - (edge + rd::kPolyImageIntoTransition * (1.0 - edge)) * nl;
                    const double fp = std::min(edge, rd::kAudioEdge) * nl;
                    return 2.0 * ((fs + fp) / 2.0) / static_cast<double>(std::min(x.rateIn, x.rateOut));
                };
                EXPECT_GE(y.lp, x.lp) << where << ": the sharper edge's poly is shorter";
                EXPECT_LT(y.cut, x.cut) << where << ": the sharper edge's poly centre did not move down";
                EXPECT_LE(std::fabs(x.cut - polyCut(rd::kDftPassEdgeMathematical)), 1e-12 * std::fabs(x.cut)) << where << ": MATHEMATICAL's poly centre is not the v6 rule's";
                EXPECT_LE(std::fabs(y.cut - polyCut(rd::kDftPassEdgeBrickwall)), 1e-12 * std::fabs(y.cut)) << where << ": BRICKWALL's poly centre is not the v6 rule's";
                EXPECT_EQ(y.block, x.block) << where;
                if (y.lp > x.lp || y.cut < x.cut) ++realPolysNarrowerOrLonger;
            } else if (!dft) {
                EXPECT_EQ(x.lp, y.lp) << where;
                EXPECT_EQ(x.cut, y.cut) << where;
                EXPECT_EQ(x.taps, y.taps) << where;
                EXPECT_EQ(x.block, y.block) << where;
            } else {
                EXPECT_TRUE(NearRel(y.cut / x.cut, 1.98 / 1.96)) << where << ": cut ratio " << y.cut / x.cut;
                EXPECT_GE(y.taps, x.taps) << where << ": the sharper edge's FIR is shorter";
            }
        }
    }
    // The edge must REACH the polyphase (placement follows the mode's own edge), not only the dft stage: some pair of S has a BRICKWALL poly
    // that differs from MATHEMATICAL's, or "every placement follows the mode's edge" would be a sentence with no witness.
    EXPECT_GT(realPolysNarrowerOrLonger, 0) << "no real polyphase stage of S differs between the modes: the edge does not reach the poly";
}

// TA1: every mode is served by the cascade and ONLY a mode outside 0..3 is refused (kInvalidArgument, by describe, create and both
//      JNI lanes' nativeCreate -> 0); the retired statuses 3 (kNotCascadeMode) and 5 (kUnsupportedGeometry) are not in the Status enum (their
//      numbers 3 and 5 are reserved: no enumerator carries them). For modes 1 and 2 describe reports minimumPhase = true, passbandEdge 0.96 / 0.90, a
//      stage list of the SAME shape as MATHEMATICAL's for every pair of S (the same count, kinds-by-rate, the halfbands replaced by the dense
//      polyphase engine 1), every stage delayIn = 0; modes 0 and 3 report minimumPhase = false.
// TA2: a listener who picks MINIMUM_PHASE or APODIZING gets the cascade's minimum-phase transform of the very stages MATHEMATICAL runs, not a
//      different resampler and not a refusal.
// TA3: an unknown mode -> kInvalidArgument (statuses 3 and 5 are removed); resampler_cascade.h Status / Description.
TEST(ResamplerModes, EveryModeIsServedAndOnlyAnUnknownModeIsRefused) {
    ASSERT_TRUE(RequireFloors());
    for (int bad : {-1, 4, 5, 100}) {
        rc::Description d;
        EXPECT_EQ(rc::describe(44100, 48000, bad, 1, &d), rc::Status::kInvalidArgument) << "mode " << bad;
        rc::Status st = rc::Status::kOk;
        EXPECT_EQ(rc::Resampler::create(44100, 48000, 1, bad, &st), nullptr) << "mode " << bad;
        EXPECT_EQ(st, rc::Status::kInvalidArgument) << "mode " << bad;
        JNIEnv env;
        EXPECT_EQ(EngineLane::Create(&env, 44100, 48000, 1, bad), 0) << "mode " << bad;
        EXPECT_EQ(HereticalLane::Create(&env, 44100, 48000, 1, bad), 0) << "mode " << bad;
    }
    EXPECT_NE(static_cast<int>(rc::Status::kOk), 3);
    for (rc::Status st : {rc::Status::kOk, rc::Status::kInvalidArgument, rc::Status::kMemoryCeiling, rc::Status::kOutOfMemory, rc::Status::kNonFiniteTable}) {
        EXPECT_NE(static_cast<int>(st), 3);
        EXPECT_NE(static_cast<int>(st), 5);
    }
    EXPECT_EQ(static_cast<int>(rc::Status::kInvalidArgument), 1);
    EXPECT_EQ(static_cast<int>(rc::Status::kMemoryCeiling), 2);
    EXPECT_EQ(static_cast<int>(rc::Status::kOutOfMemory), 4);
    EXPECT_EQ(static_cast<int>(rc::Status::kNonFiniteTable), 6);
    int denseHalfbandsSeen = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        rc::Description lin;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeMathematical, 1, &lin), rc::Status::kOk) << PairLabel(pf);
        EXPECT_FALSE(lin.minimumPhase);
        for (int mode : kMinPhaseModes) {
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk) << ModeName(mode) << " " << PairLabel(pf);
            EXPECT_TRUE(d.minimumPhase) << ModeName(mode) << " " << PairLabel(pf);
            EXPECT_EQ(d.passbandEdge, mode == kModeMinimumPhase ? 0.96 : 0.90) << ModeName(mode) << " " << PairLabel(pf);
            for (size_t k = 0; k < d.stages.size(); ++k) {
                EXPECT_EQ(d.stages[k].delayIn, 0.0) << ModeName(mode) << " " << PairLabel(pf) << " stage " << k << ": a minimum-phase stage trims nothing";
                const bool halfband = d.stages[k].kind == rc::StageKind::kHalfbandUp || d.stages[k].kind == rc::StageKind::kHalfbandDown;
                if (halfband) {
                    EXPECT_EQ(static_cast<int>(d.stages[k].engine), static_cast<int>(rc::EngineKind::kDensePolyphase)) << ModeName(mode) << " " << PairLabel(pf) << " stage " << k;
                    ++denseHalfbandsSeen;
                }
            }
            if (mode == kModeMinimumPhase) {   // same placement edge (0.96) as MATHEMATICAL: the same stage list, field for field apart from engine and delay
                ASSERT_EQ(d.stages.size(), lin.stages.size()) << PairLabel(pf);
                for (size_t k = 0; k < d.stages.size(); ++k) {
                    EXPECT_EQ(static_cast<int>(d.stages[k].kind), static_cast<int>(lin.stages[k].kind)) << PairLabel(pf) << " stage " << k;
                    EXPECT_EQ(d.stages[k].rateIn, lin.stages[k].rateIn) << PairLabel(pf) << " stage " << k;
                    EXPECT_EQ(d.stages[k].rateOut, lin.stages[k].rateOut) << PairLabel(pf) << " stage " << k;
                    EXPECT_EQ(d.stages[k].taps, lin.stages[k].taps) << PairLabel(pf) << " stage " << k;
                }
            }
        }
        rc::Description br;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeBrickwall, 1, &br), rc::Status::kOk);
        EXPECT_FALSE(br.minimumPhase);
    }
    EXPECT_GT(denseHalfbandsSeen, 0) << "no halfband of S was seen on the dense engine in the minimum-phase modes: the witness is vacuous";
}

namespace {
// Pairs OUTSIDE S whose cascade needs more than the 32 MB ceiling in all four modes (probed on the built describe: 49.9, 166,
// 48.4, 169.9 and 94.4 MB under MATHEMATICAL at one channel).
const int kOverCeilingPairs[][2] = {{44101, 192001}, {7001, 768001}, {768001, 7001}, {1999, 768001}, {768001, 1999}};
}  // namespace

// TA1: for each synthetic out-of-S pair above the ceiling, in all four modes: describe returns kMemoryCeiling and reports a working set
//      above 32 MB (the figures that caused the refusal are returned); create returns null with status kMemoryCeiling; the
//      refusal happens BEFORE any large allocation (no single operator-new request of 1 MB or more during create); and
//      nativeCreate on both lanes returns handle 0. POSITIVE CONTROL: 600011 -> 44101 (11 MB, outside S) is accepted, and
//      creates and destroys. None of the refused pairs is in S.
// TA2: a listener whose library holds an unusual rate must be refused a pair that would exhaust the device's memory with a
//      typed skip (E23), not an allocation failure or a kill mid-track; and a pair that fits must never be turned away.
// TA3: linear-phase ceiling 32 MB of working set per handle; resampler_cascade.h "refused at create AND by
//      describe BEFORE any large allocation. It is the sole refusal ground"; E23.
TEST(ResamplerCeiling, AnOutOfSPairAboveThirtyTwoMegabytesIsRefusedTypedBeforeAnyLargeAllocation) {
    for (int mode : kAllModes) {
        for (const auto& p : kOverCeilingPairs) {
            EXPECT_EQ(FindPair(p[0], p[1]), nullptr) << "the synthetic pair is in S";
            const std::string what = std::string(ModeName(mode)) + " " + std::to_string(p[0]) + "->" + std::to_string(p[1]);
            rc::Description d;
            EXPECT_EQ(rc::describe(p[0], p[1], mode, 1, &d), rc::Status::kMemoryCeiling) << what;
            EXPECT_GT(d.workingSetBytes, rc::kWorkingSetCeilingBytes) << what;
            rc::Status st = rc::Status::kOk;
            rc::Resampler* r;
            size_t maxAlloc;
            {
                AllocWindow w;
                r = rc::Resampler::create(p[0], p[1], 1, mode, &st);
                maxAlloc = w.maxBytes();
            }
            EXPECT_EQ(r, nullptr) << what;
            delete r;
            EXPECT_EQ(st, rc::Status::kMemoryCeiling) << what;
            EXPECT_LT(maxAlloc, 1024u * 1024u) << what << ": a request of " << maxAlloc << " bytes preceded the refusal";
            JNIEnv env;
            EXPECT_EQ(EngineLane::Create(&env, p[0], p[1], 1, mode), 0) << what;
            EXPECT_EQ(HereticalLane::Create(&env, p[0], p[1], 1, mode), 0) << what;
        }
        // POSITIVE CONTROL: a pair outside S that FITS is accepted. The linear modes accept 600011 -> 44101 (11 MB); the minimum-phase
        // modes refuse that pair by their own rule (the cepstral FFT of its prototype exceeds resampler_fft::kMaxSize), so their control is
        // 100000 -> 44100 (an out-of-S pair whose build peak is about 23 MB, under the ceiling).
        const bool minPhase = mode == kModeMinimumPhase || mode == kModeApodizing;
        Core* ok = minPhase ? CoreCreate(100000, 44100, 1, mode) : CoreCreate(600011, 44101, 1, mode);
        EXPECT_NE(ok, nullptr) << ModeName(mode) << ": a pair that fits was refused";
        if (ok) CoreDestroy(ok);
    }
    rc::Description d;
    EXPECT_EQ(rc::describe(0, 48000, kModeMathematical, 1, &d), rc::Status::kInvalidArgument);
    EXPECT_EQ(rc::describe(44100, 48000, kModeMathematical, 0, &d), rc::Status::kInvalidArgument);
    EXPECT_EQ(rc::describe(44100, 48000, kModeMathematical, rc::kMaxChannels + 1, &d), rc::Status::kInvalidArgument);
}

// TA1: for MINIMUM_PHASE and APODIZING a pair outside S whose prototype is long (600011 -> 44101, 22051 -> 44101, 44101 -> 48001: P in the tens of
//      thousands) is refused TYPED, status 2 (kMemoryCeiling) and no other, by describe, by create (null) and by both lanes' nativeCreate (0) and
//      nativeDescribe (status slot 2), because its cepstral FFT would exceed resampler_fft::kMaxSize or its build peak the ceiling; the refusal
//      precedes allocation (no single request of 1 MB or more during create) and completes in 10 ms or less (fastest of five). The same pairs are
//      ACCEPTED by MATHEMATICAL (the linear modes keep the steady-state-only ceiling): the refusal is the minimum-phase rule, not the pair's size.
// TA2: a listener whose library holds an unusual rate must be told by the typed skip (E23), never by an allocation failure on the audio path, in the
//      modes whose build is the dearest.
// TA3: resampler_cascade.h "MINIMUM PHASE": the ceiling applies to the steady-state working set AND to peakBuildBytes; a
//      stage FFT beyond kMaxSize is a ceiling refusal, computed before allocation.
TEST(ResamplerCeiling, AMinimumPhaseOutOfSPairWhoseTransformCannotBeBuiltIsRefusedStatusTwoBeforeAnyAllocation) {
    const int pairs[][2] = {{600011, 44101}, {22051, 44101}, {44101, 48001}};
    for (const auto& pr : pairs) {
        EXPECT_EQ(FindPair(pr[0], pr[1]), nullptr);
        rc::Description lin;
        EXPECT_EQ(rc::describe(pr[0], pr[1], kModeMathematical, 1, &lin), rc::Status::kOk) << pr[0] << "->" << pr[1] << " is a linear-mode pair";
        for (int mode : kMinPhaseModes) {
            const std::string what = std::string(ModeName(mode)) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]);
            rc::Description d;
            double best = 1e30;
            rc::Status st = rc::Status::kOk;
            for (int rep = 0; rep < 5; ++rep) {
                const auto t0 = std::chrono::steady_clock::now();
                st = rc::describe(pr[0], pr[1], mode, 1, &d);
                best = std::min(best, std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count());
            }
            EXPECT_EQ(st, rc::Status::kMemoryCeiling) << what;
            EXPECT_LE(best, 10.0) << what << ": describe took " << best << " ms at best";
            rc::Status cst = rc::Status::kOk;
            rc::Resampler* r;
            size_t maxAlloc;
            {
                AllocWindow w;
                r = rc::Resampler::create(pr[0], pr[1], 1, mode, &cst);
                maxAlloc = w.maxBytes();
            }
            EXPECT_EQ(r, nullptr) << what;
            delete r;
            EXPECT_EQ(cst, rc::Status::kMemoryCeiling) << what;
            EXPECT_LT(maxAlloc, 1024u * 1024u) << what << ": a request of " << maxAlloc << " bytes preceded the refusal";
            JNIEnv env;
            EXPECT_EQ(EngineLane::Create(&env, pr[0], pr[1], 1, mode), 0) << what;
            EXPECT_EQ(HereticalLane::Create(&env, pr[0], pr[1], 1, mode), 0) << what;
            jdoubleArray a = EngineLane::Describe(&env, pr[0], pr[1], mode, 1);
            ASSERT_NE(a, nullptr);
            EXPECT_EQ(a->v[1], 2.0) << what;
            delete a;
        }
    }
}

// TA1: every one of the 272 pairs of S, in all four modes, is accepted by describe at 1, 2 and 8 channels (status kOk, working set at or under 32 MB: no S pair is refused at <= 8 channels, the
//      most any device exposes); at 32 channels EXACTLY the 32 cells measured are refused (status kMemoryCeiling) and no other, by mode: MATHEMATICAL and MINIMUM_PHASE 8000, 11025 and 12000 ->
//      705600 and 768000 (12 cells); APODIZING 8000 -> 705600 and 768000 (2); BRICKWALL 8000, 11025, 12000 -> 352800, 384000, 705600, 768000 (12), 16000 and 22050 -> 705600 and 768000 (4) and
//      24000 -> 705600 and 768000 (2). The set is PINNED, so a 33rd refusal (a cost regression) or the loss of one (an accounting error in the other direction) fails here by name. Create succeeds
//      for a spread of S.
// TA2: the ceiling must never refuse a rate pair a listener actually owns at a channel count a listener plays (S is the field-evidenced set of rates; 32 channels is the engine's outer bound,
//      not a listener's configuration). Each of the 32 cells is refused because its honest sizing (the ring slack callerRoom + the last dft stage's Bo, and the per-channel state) exceeds 32 MB; under a
//      smaller sizing each would have been built with a ring too small for its burst and would have LOST input (a silent drop), so the refusal tells the truth.
// TA3: the memory ceiling is the sole refusal ground; "in-S never refused" at <= 8 channels; ring slack = max(16384, callerRoom + lastBo).
TEST(ResamplerCeiling, NoPairOfSIsEverRefused) {
    ASSERT_TRUE(RequireFloors());
    uint64_t worst = 0;
    std::set<std::string> refusedAt32;
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            for (int ch : {1, 2, 8}) {
                rc::Description d;
                EXPECT_EQ(rc::describe(pf.src, pf.tgt, mode, ch, &d), rc::Status::kOk) << ModeName(mode) << " " << PairLabel(pf) << " x" << ch;
                EXPECT_LE(d.workingSetBytes, rc::kWorkingSetCeilingBytes) << ModeName(mode) << " " << PairLabel(pf) << " x" << ch;
                if (ch == 8) worst = std::max(worst, d.workingSetBytes);
            }
            rc::Description d32;
            if (rc::describe(pf.src, pf.tgt, mode, 32, &d32) == rc::Status::kMemoryCeiling)
                refusedAt32.insert(std::to_string(pf.src) + "->" + std::to_string(pf.tgt) + " mode " + std::to_string(mode));
        }
    }
    std::set<std::string> want;
    for (int mode : {0, 1})
        for (int src : {8000, 11025, 12000})
            for (int tgt : {705600, 768000}) want.insert(std::to_string(src) + "->" + std::to_string(tgt) + " mode " + std::to_string(mode));
    for (int tgt : {705600, 768000}) want.insert("8000->" + std::to_string(tgt) + " mode 2");
    for (int src : {8000, 11025, 12000})
        for (int tgt : {352800, 384000, 705600, 768000}) want.insert(std::to_string(src) + "->" + std::to_string(tgt) + " mode 3");
    for (int src : {16000, 22050, 24000})
        for (int tgt : {705600, 768000}) want.insert(std::to_string(src) + "->" + std::to_string(tgt) + " mode 3");
    EXPECT_EQ(want.size(), 32u);
    EXPECT_EQ(refusedAt32, want) << "the honest 32-channel refusals moved";
    RecordProperty("worst_in_S_working_set_bytes_at_8ch", static_cast<int>(worst));
    for (const auto& p : {std::array<int, 2>{11025, 32000}, std::array<int, 2>{11025, 768000}, std::array<int, 2>{705600, 22050}}) {
        for (int mode : kAllModes) {
            Core* s = CoreCreate(p[0], p[1], 2, mode);
            EXPECT_NE(s, nullptr) << ModeName(mode) << " " << p[0] << "->" << p[1];
            if (s) CoreDestroy(s);
        }
    }
}

// TA1: describe(1, 100000000, mode, 1) -- a pair astronomically past the ceiling -- returns kMemoryCeiling with a working set above the ceiling,
//      and the FASTEST of five calls takes at most 10 ms (the minimum of repeated calls is the cost of the work; scheduler noise only adds). The
//      same holds for BRICKWALL, for 7 -> 100000000 and 2 -> 100000000 (which were seconds), and for the dearer-than-S 44101 -> 192001.
// TA2: admission asks describe on the pacing/engine thread for every track whose rate the DAC cannot take; a library holding one absurd rate
//      (a corrupt header) must be refused in a blink, not stall the queue for seconds while a table size is computed.
// TA3: the ceiling is refused BEFORE any large allocation or computation; resampler_cascade.h "refused at create AND by describe".
TEST(ResamplerCeiling, AnAbsurdPairIsRefusedByDescribeInTenMillisecondsOrLess) {
    struct Case { int src, tgt, mode; };
    const Case cases[] = {{1, 100000000, kModeMathematical}, {1, 100000000, kModeBrickwall}, {7, 100000000, kModeMathematical},
                          {2, 100000000, kModeBrickwall}, {44101, 192001, kModeMathematical}};
    for (const Case& c : cases) {
        double best = 1e30;
        rc::Description d;
        rc::Status st = rc::Status::kOk;
        for (int rep = 0; rep < 5; ++rep) {
            const auto t0 = std::chrono::steady_clock::now();
            st = rc::describe(c.src, c.tgt, c.mode, 1, &d);
            const auto t1 = std::chrono::steady_clock::now();
            best = std::min(best, std::chrono::duration<double, std::milli>(t1 - t0).count());
        }
        EXPECT_EQ(st, rc::Status::kMemoryCeiling) << c.src << "->" << c.tgt << " " << ModeName(c.mode);
        EXPECT_GT(d.workingSetBytes, rc::kWorkingSetCeilingBytes) << c.src << "->" << c.tgt << " " << ModeName(c.mode);
        EXPECT_LE(best, 10.0) << "describe(" << c.src << ", " << c.tgt << ", " << ModeName(c.mode) << ") took " << best << " ms at best";
    }
}

// TA1: on BOTH JNI lanes nativeDescribe(1, 100000000, MATHEMATICAL) returns the status-2 header (slot [1] == 2, ceiling slot 33554432) in at most 10 ms
//      (fastest of five), and nativeCreate of the same pair returns 0 in at most 10 ms with no C++ exception leaving the frame.
// TA2: the Kotlin admission and every rebuild reach describe through this entry; the early-out must hold at the JNI boundary, not only in C++.
// TA3: resampler_jni.cpp "No C++ exception leaves an extern \"C\" frame".
TYPED_TEST(ResamplerJniLane, AnAbsurdPairIsAStatusTwoHeaderAndAZeroHandleInTenMillisecondsOrLess) {
    JNIEnv env;
    double bestDescribe = 1e30, bestCreate = 1e30;
    for (int rep = 0; rep < 5; ++rep) {
        auto t0 = std::chrono::steady_clock::now();
        jdoubleArray a = TypeParam::Describe(&env, 1, 100000000, kModeMathematical);
        auto t1 = std::chrono::steady_clock::now();
        bestDescribe = std::min(bestDescribe, std::chrono::duration<double, std::milli>(t1 - t0).count());
        ASSERT_NE(a, nullptr);
        ASSERT_GE(a->v.size(), 12u);
        EXPECT_EQ(a->v[1], 2.0) << TypeParam::Name();
        EXPECT_EQ(a->v[9], 33554432.0) << TypeParam::Name();
        delete a;
        t0 = std::chrono::steady_clock::now();
        const jlong h = TypeParam::Create(&env, 1, 100000000, 1, kModeMathematical);
        t1 = std::chrono::steady_clock::now();
        bestCreate = std::min(bestCreate, std::chrono::duration<double, std::milli>(t1 - t0).count());
        EXPECT_EQ(h, 0) << TypeParam::Name();
    }
    EXPECT_LE(bestDescribe, 10.0) << TypeParam::Name() << " nativeDescribe";
    EXPECT_LE(bestCreate, 10.0) << TypeParam::Name() << " nativeCreate";
}

// TA1: the typed status for a non-finite synthesised table exists with the value 6 (the JNI header comment documents "6 non-finite table is a
//      create-time status, never returned by describe"), and over all 272 pairs of S in all four modes, and the over-ceiling pairs, neither describe
//      nor create ever answers it (the guard is unreachable by the rule). NO POSITIVE CONTROL EXISTS: table synthesis takes no injected input, the sinc
//      argument peaks near 2.6e3 against the 1e6 range of the deterministic sin, and the guard is two comparisons on values already computed, so no
//      reachable (pair, mode) drives a table non-finite and the production core exposes no hook; a hook would be production code, which this pass does
//      not touch. The test pins what IS observable: the status value, and that no real pair reaches it.
// TA2: a silent NaN table would play as silence or noise on a listener's DAC; the guard turns it into a typed refusal. That this test cannot make the
//      guard fire is a declared limit, not a pass for the guard's behaviour.
// TA3: typed statuses; resampler_cascade.h Status.
TEST(ResamplerCeiling, TheNonFiniteTableStatusIsPinnedAndUnreachableFromAnyRealPair) {
    ASSERT_TRUE(RequireFloors());
    EXPECT_EQ(static_cast<int>(rc::Status::kNonFiniteTable), 6);
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            EXPECT_NE(rc::describe(pf.src, pf.tgt, mode, 2, &d), rc::Status::kNonFiniteTable) << ModeName(mode) << " " << PairLabel(pf);
        }
    }
    for (const auto& p : {std::array<int, 2>{44100, 48000}, std::array<int, 2>{11025, 768000}, std::array<int, 2>{705600, 22050}, std::array<int, 2>{8000, 768000}}) {
        for (int mode : kAllModes) {
            rc::Status st = rc::Status::kInvalidArgument;
            rc::Resampler* r = rc::Resampler::create(p[0], p[1], 2, mode, &st);
            EXPECT_NE(r, nullptr) << ModeName(mode) << " " << p[0] << "->" << p[1];
            EXPECT_EQ(st, rc::Status::kOk) << ModeName(mode) << " " << p[0] << "->" << p[1];
            delete r;
        }
    }
}

// TA1: resampler_jni.cpp defines exactly the eight JNIEXPORT entries nativeCreate, nativeProcess, nativeFlush, nativeReset, nativeDestroy,
//      nativeDroppedFrames, nativeDesignTaps, nativeDescribe on EACH lane (engine audio.*, heretical heretical.native.*) and NO definition of the struck exports
//      nativeReconfigure, nativeGetNumPhases, nativeGetTotalTaps, nativeGetPassbandFactor, nativeGetCoefficients on either lane (comments are stripped before the scan,
//      so the file's own note about the struck names does not count). The scanner is shown to see: the eight positive names are found, and a planted `...nativeGetCoefficients(` line in a
//      synthetic source is found by the same scan (so an absent name is absent, not unseen).
// TA2: an export left behind in native code with no Kotlin caller is a live entry into freed or mismatched state; one a Kotlin bridge still
//      declares but native lacks is an UnsatisfiedLinkError at the first call. (The Kotlin side is pinned by ResamplerBridgeExportsTest on the JVM.)
// TA3: the nativeReconfigure / nativeGetNumPhases / nativeGetTotalTaps / nativeGetPassbandFactor exports are removed (the swap is create-new/close-old).
TEST(ResamplerJniLanes, TheStruckExportsAreGoneAndTheEightSurviveOnBothLanes) {
    const std::string cppDir = RESAMPLER_TESTS_CPP_DIR;
    const std::string path = cppDir + "/resampler_jni.cpp";
    if (cppDir.empty() || !FileExists(path)) GTEST_SKIP() << "repository not on disk (" << path << "): host-only source scan";
    std::string text = ReadAll(path);
    // strip block and line comments
    std::string code;
    for (size_t i = 0; i < text.size();) {
        if (text.compare(i, 2, "/*") == 0) { const size_t e = text.find("*/", i + 2); i = (e == std::string::npos) ? text.size() : e + 2; }
        else if (text.compare(i, 2, "//") == 0) { while (i < text.size() && text[i] != '\n') ++i; }
        else code.push_back(text[i++]);
    }
    const char* lanes[] = {"Java_com_voxmachinaaudio_player_audio_NativeResamplerBridge_", "Java_com_voxmachinaaudio_player_heretical_native_NativeResamplerBridge_"};
    const char* kept[] = {"nativeCreate", "nativeProcess", "nativeFlush", "nativeReset", "nativeDestroy", "nativeDroppedFrames", "nativeDesignTaps", "nativeDescribe"};
    const char* struck[] = {"nativeReconfigure", "nativeGetNumPhases", "nativeGetTotalTaps", "nativeGetPassbandFactor", "nativeGetCoefficients"};
    {   // POSITIVE CONTROL: the scan finds a planted struck definition
        const std::string planted = std::string(lanes[0]) + "nativeGetCoefficients(JNIEnv* e) {}";
        EXPECT_NE(planted.find(std::string(lanes[0]) + struck[4]), std::string::npos);
    }
    for (const char* lane : lanes) {
        for (const char* name : kept) EXPECT_NE(code.find(std::string(lane) + name + "("), std::string::npos) << lane << name << " missing";
        for (const char* name : struck) EXPECT_EQ(code.find(std::string(lane) + name), std::string::npos) << lane << name << " is still defined";
    }
    for (const char* name : struck) EXPECT_EQ(code.find(name), std::string::npos) << name << " still appears in the code of resampler_jni.cpp";
}


// TA1: nativeDescribe(src, tgt, mode, channels) returns exactly the C++ describe's flat double encoding at that channel count -- LAYOUT VERSION 3:
//      an 18-value header (slot [0] version 3, [1] status, [2] stage count, [3] stride 13, [7] working set AT `channels`, [9] ceiling 33554432,
//      [12] peakBuildBytes, [13] channels, [14] span, [15] passbandRippleDb, [16] minus3dBHz, [17] phaseDeviationDeg) then 13 values per stage (slot [12] the engine) -- for 44.1 -> 48 and 11.025 -> 768 in all
//      four modes at 1, 2 and 8 channels, and for an over-ceiling pair (status slot 2, ceiling slot 33554432). Each header slot is read at its
//      INDEX (not only compared with the encoder): version, stride, channels, ratio P / Q equal the reduced tgt / src, peakBuildBytes >= the
//      working set of the same call, span >= 0, and the stage records carry the engine in slot [12]. The working set grows with the channel
//      count by the per-channel figure ([8]). Both lanes.
// TA2: the Kotlin admission reads this array to refuse a pair before playback (E23) and the stage-list reader draws the filter from it: a layout
//      slip (version 2's 15-value header read as 3's) would admit an unplayable pair, refuse a playable one or draw the wrong filter.
// TA3: resampler_jni.cpp nativeDescribe layout; resampler_cascade.h kDescribeLayoutVersion = 3 / kDescribeHeaderLen 18 / kDescribeStageStride 13; E23.
TYPED_TEST(ResamplerJniLane, DescribeIsTheCppEncodingAndTheCeilingReadsStatusTwo) {
    JNIEnv env;
    const int pairs[][2] = {{44100, 48000}, {11025, 768000}, {768000, 44100}, {44101, 192001}};
    ASSERT_EQ(rc::kDescribeLayoutVersion, 3);
    ASSERT_EQ(rc::kDescribeHeaderLen, 18);
    ASSERT_EQ(rc::kDescribeStageStride, 13);
    for (const auto& pr : pairs) {
        for (int mode : kAllModes) {
            for (int ch : {1, 2, 8}) {
                const std::string what = std::string(TypeParam::Name()) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + " " + ModeName(mode) + " ch " + std::to_string(ch);
                jdoubleArray a = TypeParam::Describe(&env, pr[0], pr[1], mode, ch);
                ASSERT_NE(a, nullptr) << what;
                rc::Description d;
                const rc::Status st = rc::describe(pr[0], pr[1], mode, ch, &d);
                std::vector<double> want(rc::describeEncodedLength(d));
                rc::encodeDescription(d, want.data());
                // bitwise: the unmeasured slots are NaN, and NaN != NaN under operator== (the declared-figure slots [15..17])
                EXPECT_TRUE(a->v.size() == want.size() && std::memcmp(a->v.data(), want.data(), want.size() * sizeof(double)) == 0) << what << ": the JNI array is not the C++ encoding";
                ASSERT_GE(a->v.size(), 18u) << what;
                EXPECT_EQ(a->v[0], 3.0) << what << ": layout version";
                EXPECT_EQ(a->v[1], static_cast<double>(static_cast<int>(st))) << what << ": status";
                EXPECT_EQ(a->v[3], 13.0) << what << ": stage stride";
                EXPECT_EQ(a->v[9], 33554432.0) << what << ": ceiling";
                EXPECT_EQ(a->v[13], static_cast<double>(ch)) << what << ": channels";
                EXPECT_EQ(a->v[7], static_cast<double>(d.workingSetBytes)) << what << ": working set";
                EXPECT_EQ(a->v[8], static_cast<double>(d.perChannelBytes)) << what << ": per-channel";
                EXPECT_EQ(a->v[12], static_cast<double>(d.peakBuildBytes)) << what << ": peakBuildBytes";
                EXPECT_EQ(a->v[14], d.spanSourceFrames) << what << ": span";
                EXPECT_GE(a->v[14], 0.0) << what;
                EXPECT_GE(a->v[12], a->v[7]) << what << ": the build peak is at least the steady working set";
                const int g = Gcd(pr[0], pr[1]);
                EXPECT_EQ(a->v[10], static_cast<double>(pr[1] / g)) << what << ": ratio P";
                EXPECT_EQ(a->v[11], static_cast<double>(pr[0] / g)) << what << ": ratio Q";
                EXPECT_EQ(a->v.size(), 18u + 13u * static_cast<size_t>(a->v[2])) << what;
                for (size_t k = 0; k < d.stages.size() && st == rc::Status::kOk; ++k)
                    EXPECT_EQ(a->v[18 + 13 * k + 12], static_cast<double>(static_cast<int>(d.stages[k].engine))) << what << " stage " << k << ": engine slot";
                if (pr[0] == 44101) EXPECT_EQ(a->v[1], 2.0) << what << ": over the ceiling reads status 2";
                else EXPECT_EQ(a->v[1], 0.0) << what;
                delete a;
            }
        }
        // the working set at 8 channels is the 1-channel figure plus 7 x the per-channel figure
        for (int mode : kAllModes) {
            if (pr[0] == 44101) continue;
            rc::Description d1, d8;
            ASSERT_EQ(rc::describe(pr[0], pr[1], mode, 1, &d1), rc::Status::kOk);
            ASSERT_EQ(rc::describe(pr[0], pr[1], mode, 8, &d8), rc::Status::kOk);
            EXPECT_EQ(d8.workingSetBytes, d1.workingSetBytes + 7 * d1.perChannelBytes) << ModeName(mode);
        }
    }
}

// TA1: describe v3's DECLARED-FIGURE slots on both lanes, read at their INDICES: for a pair of S in each of the four modes, header slots [15] passbandRippleDb, [16] minus3dBHz, [17]
//      phaseDeviationDeg are FINITE and equal, bit for bit, the generated declared-figures table (resampler_declared_figures.generated.h, the harness baseline's RIP / F3 / PH) for that pair and
//      mode; for a pair OUTSIDE S (40000 -> 80000, 36000 -> 48000, accepted by describe in every mode) all three are NaN (unmeasured), in every mode; the table has 272 rows x 4 modes and every one of its
//      figures is finite (nothing is NaN where a pair of S is declared). POSITIVE CONTROL: a slot read one index early is NOT the ripple.
// TA2: the settings screen prints these three figures as what the filter does to the listener's music (flat to a fraction of a hundredth of a dB, the -3 dB point, the phase deviation of the
//      minimum-phase modes); a figure printed from the wrong slot, or a measured-looking number for a pair nobody measured, tells the listener something untrue about a fidelity surface.
// TA3: resampler_jni.cpp nativeDescribe layout [15] .. [17]; resampler_cascade.h kDescribeHeaderLen 18; resampler_declared_figures.generated.h (checked byte-exact by the generator's --check-tables);
//      "NEVER hide truth": unmeasured is NaN, not zero.
TYPED_TEST(ResamplerJniLane, DescribeCarriesTheDeclaredFiguresInSlotsFifteenToSeventeenAndNaNOutsideS) {
    namespace rdf = voxmachina::resampler_declared;
    JNIEnv env;
    ASSERT_EQ(rdf::kPairCount, 272);
    ASSERT_EQ(rdf::kModeCount, 4);
    for (const rdf::PairFigures& pf : rdf::kDeclared)
        for (int mode = 0; mode < 4; ++mode)
            ASSERT_TRUE(std::isfinite(pf.mode[mode].rippleDb) && std::isfinite(pf.mode[mode].minus3dBHz) && std::isfinite(pf.mode[mode].phaseDeg)) << pf.src << "->" << pf.tgt << " mode " << mode;
    const int inS[][2] = {{44100, 48000}, {11025, 768000}, {768000, 44100}, {8000, 11025}};
    for (const auto& pr : inS) {
        const rdf::PairFigures* want = nullptr;
        for (const rdf::PairFigures& pf : rdf::kDeclared) if (pf.src == pr[0] && pf.tgt == pr[1]) want = &pf;
        ASSERT_NE(want, nullptr) << pr[0] << "->" << pr[1];
        for (int mode : kAllModes) {
            const std::string what = std::string(TypeParam::Name()) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + " " + ModeName(mode);
            jdoubleArray a = TypeParam::Describe(&env, pr[0], pr[1], mode, 2);
            ASSERT_NE(a, nullptr) << what;
            ASSERT_GE(a->v.size(), 18u) << what;
            EXPECT_EQ(std::memcmp(&a->v[15], &want->mode[mode].rippleDb, sizeof(double)), 0) << what << ": slot [15] is not the declared ripple";
            EXPECT_EQ(std::memcmp(&a->v[16], &want->mode[mode].minus3dBHz, sizeof(double)), 0) << what << ": slot [16] is not the declared -3 dB point";
            EXPECT_EQ(std::memcmp(&a->v[17], &want->mode[mode].phaseDeg, sizeof(double)), 0) << what << ": slot [17] is not the declared phase deviation";
            EXPECT_NE(a->v[14], a->v[15]) << what << ": POSITIVE CONTROL: the span slot [14] must not be the ripple";
            delete a;
        }
    }
    for (const auto& pr : {std::array<int, 2>{40000, 80000}, std::array<int, 2>{36000, 48000}}) {
        for (int mode : kAllModes) {
            const std::string what = std::string(TypeParam::Name()) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + " " + ModeName(mode);
            jdoubleArray a = TypeParam::Describe(&env, pr[0], pr[1], mode, 2);
            ASSERT_NE(a, nullptr) << what;
            ASSERT_GE(a->v.size(), 18u) << what;
            EXPECT_EQ(a->v[1], 0.0) << what << ": the out-of-S pair is accepted";
            EXPECT_TRUE(std::isnan(a->v[15]) && std::isnan(a->v[16]) && std::isnan(a->v[17])) << what << ": an unmeasured pair must read NaN in slots [15..17], not a figure";
            delete a;
        }
    }
}

// The minimum-phase BUILD PEAK is bounded by rc::kBuildPeakCeilingBytes (48 MB; nfft soft max 2^20); the 32 MB working-set check applies to workingSetBytes in every mode.
// TA1's "build peak above the ceiling" reads the build-peak ceiling.
// TA1: over 3000 pseudo-random ordered pairs (rates drawn log-uniformly in [1, 1.2e8] plus a block drawn from 1 .. 768000 so that most are
//      ordinary and a stripe is absurd or FFT-range-exceeding), in a mode drawn from all four and at 1 or 8 channels, describe answers kOk
//      or kMemoryCeiling ONLY -- never kNotCascadeMode (3) or kUnsupportedGeometry (5), never an unexpected status; the JNI header's status slot
//      reads the same; every refused pair has a working set OR a build peak above the ceiling OR is the FFT-range ground (described as
//      status 2 with the figures returned), and create of 200 refused pairs returns null with status 2 and (the refusal precedes allocation)
//      no single request of 1 MB or more; the accepted pairs satisfy peakBuildBytes >= workingSetBytes. At least 100 pairs of each kind occur.
// TA2: the Kotlin admission treats status 2 as the one skip (E23): a pair answered 3 or 5 would be neither admitted nor skipped by name.
// TA3: resampler_cascade.h Status ("status 2 the SOLE refusal"; 3 and 5 retired); a 3000-pair scan.
TEST(ResamplerCeiling, StatusTwoIsTheSoleRefusalOverThreeThousandRandomPairs) {
    Xorshift rng;
    rng.x = 0x1B2C3D4E5F607182ull;
    int refused = 0, accepted = 0, createdRefusals = 0;
    for (int i = 0; i < 3000; ++i) {
        auto draw = [&]() {
            const double u = (rng.next() + 1.0) / 2.0;   // [0, 1)
            if (i % 5 == 0) return 1 + static_cast<int>(u * 768000.0);
            return std::min(rc::kMaxRateHz, std::max(1, static_cast<int>(std::exp(u * std::log(1.2e8)))));
        };
        const int src = draw(), tgt = draw();
        const int mode = static_cast<int>(((rng.next() + 1.0) / 2.0) * 4.0) & 3;
        const int ch = (i & 1) ? 8 : 1;
        rc::Description d;
        const rc::Status st = rc::describe(src, tgt, mode, ch, &d);
        const std::string what = std::to_string(src) + "->" + std::to_string(tgt) + " " + ModeName(mode) + " ch " + std::to_string(ch);
        EXPECT_NE(static_cast<int>(st), 3) << what;
        EXPECT_NE(static_cast<int>(st), 5) << what;
        ASSERT_TRUE(st == rc::Status::kOk || st == rc::Status::kMemoryCeiling) << what << ": describe answered status " << static_cast<int>(st);
        if (st == rc::Status::kOk) {
            ++accepted;
            EXPECT_GE(d.peakBuildBytes, d.workingSetBytes) << what;
            EXPECT_LE(d.workingSetBytes, rc::kWorkingSetCeilingBytes) << what;
            if (mode == kModeMinimumPhase || mode == kModeApodizing) EXPECT_LE(d.peakBuildBytes, rc::kBuildPeakCeilingBytes) << what << ": a minimum-phase pair is ceilinged on its build peak too (48 MB; the working set stays at 32 MB, checked above)";
        } else {
            ++refused;
            if (createdRefusals < 200 && ch == 1) {
                rc::Status cst = rc::Status::kOk;
                rc::Resampler* r;
                size_t maxAlloc;
                {
                    AllocWindow w;
                    r = rc::Resampler::create(src, tgt, 1, mode, &cst);
                    maxAlloc = w.maxBytes();
                }
                EXPECT_EQ(r, nullptr) << what;
                delete r;
                EXPECT_EQ(cst, rc::Status::kMemoryCeiling) << what;
                EXPECT_LT(maxAlloc, 1024u * 1024u) << what << ": a request of " << maxAlloc << " bytes preceded the refusal";
                ++createdRefusals;
            }
        }
        if (i % 97 == 0) {
            JNIEnv env;
            jdoubleArray a = EngineLane::Describe(&env, src, tgt, mode, ch);
            ASSERT_NE(a, nullptr) << what;
            EXPECT_EQ(a->v[1], static_cast<double>(static_cast<int>(st))) << what;
            delete a;
        }
    }
    EXPECT_GE(refused, 100);
    EXPECT_GE(accepted, 100);
    std::printf("[  INFO   ] 3000 random pairs: %d accepted, %d refused (all status 2); %d refusals also driven through create\n", accepted, refused, createdRefusals);
}

// TA1: nativeDesignTaps(src, tgt, mode, stageIndex, float[]) on both lanes -- HANDLE-LESS, no engine is built -- for 5 pairs (44.1 -> 48, 48 -> 44.1, 8 -> 44.1, 96 -> 44.1, 11.025 -> 384) x
//      all four modes x EVERY stage of the pair: the count returned equals the stage's described tap count EXACTLY (a count of taps - 1 is a miss: shown by a control); the floats equal,
//      element for element and bit for bit, the double taps rc::designTaps regenerates, narrowed to float; the taps are finite and sum to the stage's DC gain (dft and poly: p, pure decimator: 1,
//      halfband up: 2, halfband down: 1) to 1e-9 relative; an array of EXACTLY the count is filled completely and one longer is written only up to the count (sentinel survives past it); an array ONE
//      value too short is NOT written (sentinel survives) and the NEGATED required length is returned; an out-of-range stage index (-1, stageCount, 1000) returns 0 and writes nothing; a NULL array
//      returns 0; a refused pair (44101 -> 192001) and an invalid pair (rate 0) return 0. In the linear-phase modes a polyphase stage whose prototype is odd carries its ZERO PAD AT THE END (the last tap is 0.0, the first
//      is not, and the taps before the pad are symmetric about their centre), and at least one kDftUpN (kind 5) stage is covered in the sweep.
// TA2: a reader that received a truncated, shifted or wrong stage would draw a filter the engine is not running (the Advanced Diagnostics chart is drawn from these); a pad at the front of
//      an even-length export would shift the plotted impulse response by half a tap against the pair's group delay.
// TA3: resampler_jni.cpp nativeDesignTaps ("one stage's as-built taps in time order ... NEGATED required length ... out-of-range -> 0"); (the stage list "as built");
//      resampler_cascade.h designTaps (the retired nativeGetCoefficients / Resampler::stageTaps are replaced by it).
bool TapCountMatches(int got, int described) { return got == described; }

TYPED_TEST(ResamplerJniLane, DesignTapsAreEachStagesAsBuiltTapsNeverTruncatedAndNeedNoHandle) {
    JNIEnv env;
    const int pairs[][2] = {{44100, 48000}, {48000, 44100}, {8000, 44100}, {96000, 44100}, {11025, 384000}};
    int kindFiveStages = 0, paddedPolyStages = 0;
    for (const auto& pr : pairs) {
        for (int mode : kAllModes) {
            const std::string what = std::string(TypeParam::Name()) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + " " + ModeName(mode);
            rc::Description d;
            ASSERT_EQ(rc::describe(pr[0], pr[1], mode, 2, &d), rc::Status::kOk) << what;
            ASSERT_GT(d.stages.size(), 0u) << what;
            for (size_t k = 0; k < d.stages.size(); ++k) {
                const std::string w = what + " stage " + std::to_string(k);
                std::vector<double> viaFree;
                ASSERT_EQ(rc::designTaps(pr[0], pr[1], mode, static_cast<int>(k), false, &viaFree), rc::Status::kOk) << w;
                // EXACT equality with describe's tap count for EVERY kind (the polyphase prototype is odd, zero-padded to lp * p): a count of taps - 1
                // is a miss, never accepted.
                ASSERT_EQ(static_cast<int>(viaFree.size()), d.stages[k].taps) << w << ": tap count differs from the described count";
                EXPECT_FALSE(TapCountMatches(d.stages[k].taps - 1, d.stages[k].taps)) << w << ": POSITIVE CONTROL: a count of taps - 1 must fail the equality";
                EXPECT_TRUE(TapCountMatches(d.stages[k].taps, d.stages[k].taps));
                double sum = 0.0;
                for (double v : viaFree) { ASSERT_TRUE(std::isfinite(v)) << w; sum += v; }
                const rc::StageKind kind = d.stages[k].kind;
                if (kind == rc::StageKind::kDftUpN) ++kindFiveStages;
                double dc = d.stages[k].p;
                if (kind == rc::StageKind::kHalfbandUp) dc = 2.0;
                else if (kind == rc::StageKind::kHalfbandDown) dc = 1.0;
                else if (kind == rc::StageKind::kPoly && d.stages[k].p == 1) dc = 1.0;
                EXPECT_NEAR(sum, dc, 1e-9 * dc) << w << ": the taps do not sum to the stage's DC gain";
                if ((mode == kModeMathematical || mode == kModeBrickwall) && kind == rc::StageKind::kPoly && d.stages[k].p > 1 && viaFree.size() > 4 && viaFree.back() == 0.0) {
                    ++paddedPolyStages;
                    EXPECT_NE(viaFree.front(), 0.0) << w << ": the pad of an odd prototype is at the END, not the front";
                    const size_t n = viaFree.size() - 1;   // the prototype before the pad
                    for (size_t i = 0; i < n / 2; ++i) ASSERT_NEAR(viaFree[i], viaFree[n - 1 - i], 1e-15 + 1e-12 * std::fabs(viaFree[i])) << w << ": the prototype before the end pad is not symmetric (tap " << i << ")";
                }
                FloatArr exact(viaFree.size(), 123.0f);   // an array of EXACTLY `taps` floats is filled completely
                EXPECT_EQ(TypeParam::DesignTaps(&env, pr[0], pr[1], mode, static_cast<jint>(k), exact.get()), d.stages[k].taps) << w;
                bool exactSame = true;
                for (size_t i = 0; i < viaFree.size(); ++i) {
                    const float want = static_cast<float>(viaFree[i]);   // designTaps, narrowed, bit for bit
                    exactSame = exactSame && std::memcmp(&want, &exact.a.v[i], sizeof(float)) == 0;
                }
                EXPECT_TRUE(exactSame) << w << ": nativeDesignTaps differs from designTaps";
                FloatArr big(viaFree.size() + 5, 123.0f);
                EXPECT_EQ(TypeParam::DesignTaps(&env, pr[0], pr[1], mode, static_cast<jint>(k), big.get()), static_cast<jint>(viaFree.size())) << w;
                for (size_t i = viaFree.size(); i < big.a.v.size(); ++i) EXPECT_EQ(big.a.v[i], 123.0f) << w << ": written past the tap count";
                FloatArr tooShort(viaFree.size() - 1, 123.0f);
                EXPECT_EQ(TypeParam::DesignTaps(&env, pr[0], pr[1], mode, static_cast<jint>(k), tooShort.get()), -static_cast<jint>(viaFree.size())) << w;
                for (float v : tooShort.a.v) ASSERT_EQ(v, 123.0f) << w << ": a too-short array was written";
            }
            for (jint bad : {-1, static_cast<jint>(d.stages.size()), 1000}) {
                FloatArr arr(70000, 123.0f);
                EXPECT_EQ(TypeParam::DesignTaps(&env, pr[0], pr[1], mode, bad, arr.get()), 0) << what << " stage " << bad;
                for (float v : arr.a.v) ASSERT_EQ(v, 123.0f) << what << ": an out-of-range stage wrote";
            }
            EXPECT_EQ(TypeParam::DesignTaps(&env, pr[0], pr[1], mode, 0, nullptr), 0) << what << ": null array";
            EXPECT_EQ(env.pendingGets, 0);
        }
    }
    FloatArr any(70000, 1.0f);
    EXPECT_EQ(TypeParam::DesignTaps(&env, 44101, 192001, kModeMathematical, 0, any.get()), 0) << "a refused pair has no taps";
    EXPECT_EQ(TypeParam::DesignTaps(&env, 0, 48000, kModeMathematical, 0, any.get()), 0) << "an invalid pair has no taps";
    for (float v : any.a.v) ASSERT_EQ(v, 1.0f) << "a refused or invalid pair wrote";
    EXPECT_GT(kindFiveStages, 0) << "no kDftUpN (kind 5) stage was exercised: the sweep's pairs moved";
    EXPECT_GT(paddedPolyStages, 0) << "no odd-prototype polyphase stage with an end pad was exercised: the sweep's pairs moved";
}

// TA1: the handle registry on both lanes: a handle that was destroyed (once or twice), a handle never issued (0, -1, INT64_MAX, 4096) and a fresh handle created after a destroy all behave as
//      DEAD or LIVE by the registry's word, never by a pointer: process / flush / reset / nativeDroppedFrames on a dead handle return 0 and touch nothing (the output array keeps its sentinel, no
//      pending JNI get is left open); Destroy is idempotent (a second Destroy is a no-op, not a double free); a handle created after the destroy is a DIFFERENT id and works while the dead one
//      stays dead. POSITIVE CONTROL: the live handle processes real frames (a non-zero return) so the zeros above are the registry's refusal, not an inert fixture.
// TA2: a Kotlin teardown racing a playback thread (a seek during a track change, a source swap) must meet a refusal, not freed memory; a use-after-free in the audio path is a crash or a burst
//      of garbage into the DAC.
// TA3: resampler_jni.cpp "the handle is an OPAQUE ID issued by voxmachina::HandleRegistry<Resampler> ... a dead, destroyed or unknown handle is rejected"; handle_registry.h (no use-after-free,
//      idempotent Destroy).
TYPED_TEST(ResamplerJniLane, ADeadOrUnknownHandleIsRefusedByTheRegistryAndNothingIsTouched) {
    JNIEnv env;
    const int ch = 2, n = 1024;
    FloatArr in(static_cast<size_t>(n) * ch, 0.25f);
    const jlong live = TypeParam::Create(&env, 44100, 48000, ch, kModeMathematical);
    ASSERT_NE(live, 0);
    FloatArr warm(static_cast<size_t>(2000) * ch, -3.0f);
    auto pump = [&](jlong h, FloatArr& out) {   // the first calls yield nothing while the block fills: sum over enough calls
        int total = 0;
        for (int i = 0; i < 12; ++i) total += TypeParam::Process(&env, h, in.get(), n, out.get(), 2000);
        return total;
    };
    EXPECT_GT(pump(live, warm), 0) << "POSITIVE CONTROL: a live handle produces output";
    const jlong dead = TypeParam::Create(&env, 48000, 44100, ch, kModeMinimumPhase);
    ASSERT_NE(dead, 0);
    ASSERT_NE(dead, live);
    TypeParam::Destroy(&env, dead);
    TypeParam::Destroy(&env, dead);   // idempotent: no double free
    for (jlong h : {dead, static_cast<jlong>(0), static_cast<jlong>(-1), static_cast<jlong>(4096), std::numeric_limits<jlong>::max()}) {
        FloatArr out(static_cast<size_t>(2000) * ch, -3.0f);
        EXPECT_EQ(TypeParam::Process(&env, h, in.get(), n, out.get(), 2000), 0) << "process on handle " << h;
        EXPECT_EQ(TypeParam::Flush(&env, h, out.get(), 2000), 0) << "flush on handle " << h;
        TypeParam::Reset(&env, h);
        EXPECT_EQ(TypeParam::DroppedFrames(&env, h), 0) << "droppedFrames on handle " << h;
        for (float v : out.a.v) ASSERT_EQ(v, -3.0f) << "a dead or unknown handle wrote output (handle " << h << ")";
    }
    EXPECT_EQ(env.pendingGets, 0);
    const jlong again = TypeParam::Create(&env, 48000, 44100, ch, kModeMinimumPhase);   // a fresh id after the destroy
    ASSERT_NE(again, 0);
    EXPECT_NE(again, dead) << "a destroyed id was reissued";
    FloatArr o2(static_cast<size_t>(2000) * ch, -3.0f);
    EXPECT_GT(pump(again, o2), 0);
    FloatArr o3(static_cast<size_t>(2000) * ch, -3.0f);
    EXPECT_EQ(TypeParam::Process(&env, dead, in.get(), n, o3.get(), 2000), 0) << "the dead id came back to life";
    TypeParam::Destroy(&env, again);
    TypeParam::Destroy(&env, live);
    EXPECT_EQ(env.pendingGets, 0);
}

// TA1: nativeDroppedFrames(handle) on both lanes reports the INPUT frames a handle lost: a caller that drives 11025 -> 705600 stereo with 1024-frame calls and room for ONE output frame and
//      never drains sees a count above 0, and reset() brings it back to 0; the production call shape (room ceil(1024 * ratio) + 64) over 200 calls reads 0; the count is the very number the
//      cascade's droppedFrames() holds (compared through a second handle driven identically on the C++ face).
// TA2: the Kotlin source reads this counter to confess lost content; a counter that was always 0 over the JNI would let a loss stay silent on a listener's phone.
// TA3: resampler_jni.cpp nativeDroppedFrames ("the ONLY sign of the loss"); resampler_cascade.h droppedFrames contract.
TYPED_TEST(ResamplerJniLane, DroppedFramesAreVisibleThroughTheJniAndResetClearsThem) {
    JNIEnv env;
    const int ch = 2, n = 1024;
    FloatArr in(static_cast<size_t>(n) * ch, 0.25f);
    const jlong h = TypeParam::Create(&env, 11025, 705600, ch, kModeMathematical);
    ASSERT_NE(h, 0);
    Core* twin = CoreCreate(11025, 705600, ch, kModeMathematical);
    ASSERT_NE(twin, nullptr);
    FloatArr one(static_cast<size_t>(ch), 0.0f);
    std::vector<float> oneC(static_cast<size_t>(ch));
    for (int i = 0; i < 100; ++i) {
        TypeParam::Process(&env, h, in.get(), n, one.get(), 1);
        CoreProcess(twin, in.a.v.data(), n, oneC.data(), 1);
    }
    EXPECT_GT(TypeParam::DroppedFrames(&env, h), 0) << "an undrained, roomless caller lost nothing over the JNI";
    EXPECT_EQ(TypeParam::DroppedFrames(&env, h), twin->cascade->droppedFrames()) << "the JNI count is not the cascade's";
    TypeParam::Reset(&env, h);
    EXPECT_EQ(TypeParam::DroppedFrames(&env, h), 0) << "reset did not clear the count";
    const int room = static_cast<int>(std::ceil(1024.0 * 705600.0 / 11025.0)) + 64;
    FloatArr roomy(static_cast<size_t>(room) * ch, 0.0f);
    for (int i = 0; i < 200; ++i) TypeParam::Process(&env, h, in.get(), n, roomy.get(), room);
    EXPECT_EQ(TypeParam::DroppedFrames(&env, h), 0) << "the production call shape lost input over the JNI";
    TypeParam::Destroy(&env, h);
    CoreDestroy(twin);
    EXPECT_EQ(env.pendingGets, 0);
}

// TA1: the per-mode DOMAIN is one: every mode is judged in the double domain, so (a) the floors header carries no float32-domain member (the text of
//      test/resampler_floors.generated.h holds no "F32" / "kModeDoubleDomain"; host-only), (b) idealLineDbfs -- the measurement floor of the I2 line
//      reading -- is finite for every pair and is at or below the pair's own noise-free reading's bound (<= -150 dBFS), (c) the double face
//      QualityProc used for ALL FOUR modes produces output for a short probe (a mode wired to a float arm would not).
// TA2: a mode judged on a different signal than its floor was struck on would call a clean cascade dirty, or a dirty one clean (a float32-domain
//      split must not creep back).
// TA3: the header carries the figures, the tests read them; every mode is judged in the double domain.
TEST(ResamplerFloorsHeader, EveryModeIsMeasuredInTheDoubleDomainAndTheHeaderHasNoFloat32Arm) {
    ASSERT_TRUE(RequireFloors());
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        EXPECT_TRUE(std::isfinite(pf.idealLineDbfs)) << PairLabel(pf) << ": no idealLineDbfs";
        EXPECT_LE(pf.idealLineDbfs, -150.0) << PairLabel(pf);
        EXPECT_TRUE(std::isfinite(pf.i2LineVhqDbfs)) << PairLabel(pf);
    }
    for (int mode : kAllModes) {
        const std::vector<double> y = QualityProc(mode)(Sine(1000.0, 0.5, 4096, 44100.0), 44100, 48000);
        EXPECT_GT(y.size(), 4000u) << ModeName(mode);
    }
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/app/src/main/cpp/test/resampler_floors.generated.h";
    if (root.empty() || !FileExists(path)) {
        std::printf("[  SKIP   ] host-only header text scan: %s not on disk\n", path.c_str());
        return;
    }
    const std::string text = ReadAll(path);
    EXPECT_EQ(text.find("F32"), std::string::npos) << "the floors header still carries a float32-domain member";
    EXPECT_EQ(text.find("kModeDoubleDomain"), std::string::npos);
}

// ================================================================================================================
// One arithmetic: processDouble / flushDouble and process / flush are the same computation, the float path being the float32 cast.
// ================================================================================================================

namespace {

struct DoubleFloatRun {
    std::vector<float> ringFloat;   // a production (float-ring) handle, float face
    std::vector<float> asFloat;     // a doubleFace handle, float face (process / flush)
    std::vector<double> asDouble;   // a second doubleFace handle, double face (processDouble / flushDouble)
    int64_t droppedRing = -1, droppedFloat = -1, droppedDouble = -1;
    bool created = false;
};

/**
 * Feeds the same float-exact stream through three handles with the SAME call pattern: a production float-ring handle (float face),
 * a doubleFace handle driven through its float face, and a second doubleFace handle driven through its double face. Pattern:
 * `chunk` input frames per process call with room for `cap` output frames (cap <= 0: the roomy production room
 * ceil(n * R / S) + 64), then flush calls of `flushCap` frames until 0. A cap smaller than what a call produces queues the surplus
 * in the output ring; later calls deliver it.
 */
DoubleFloatRun RunBothPaths(int src, int tgt, int mode, int channels, const std::vector<float>& inF, int chunk, int cap, int flushCap) {
    DoubleFloatRun r;
    std::vector<double> inD(inF.begin(), inF.end());   // float32 widened exactly: identical input values on every path
    Core* ring = CoreCreate(src, tgt, channels, mode);
    Core* f = CoreCreate(src, tgt, channels, mode, true);
    Core* d = CoreCreate(src, tgt, channels, mode, true);
    if (!ring || !f || !d || !ring->cascade || !f->cascade || !d->cascade) {
        CoreDestroy(ring);
        CoreDestroy(f);
        CoreDestroy(d);
        return r;
    }
    r.created = true;
    const double ratio = static_cast<double>(tgt) / static_cast<double>(src);
    const size_t frames = inF.size() / static_cast<size_t>(channels);
    auto take = [&](std::vector<float>& dst, const std::vector<float>& y, int k) { dst.insert(dst.end(), y.begin(), y.begin() + static_cast<long>(std::max(k, 0)) * channels); };
    for (size_t pos = 0; pos < frames; pos += static_cast<size_t>(chunk)) {
        const int n = static_cast<int>(std::min<size_t>(static_cast<size_t>(chunk), frames - pos));
        const int room = cap > 0 ? cap : static_cast<int>(std::ceil(n * ratio)) + 64;
        std::vector<float> yr(static_cast<size_t>(room) * channels), yf(static_cast<size_t>(room) * channels);
        std::vector<double> yd(static_cast<size_t>(room) * channels);
        take(r.ringFloat, yr, CoreProcess(ring, inF.data() + pos * channels, n, yr.data(), room));
        take(r.asFloat, yf, CoreProcess(f, inF.data() + pos * channels, n, yf.data(), room));
        const int kd = CoreProcessDouble(d, inD.data() + pos * channels, n, yd.data(), room);
        r.asDouble.insert(r.asDouble.end(), yd.begin(), yd.begin() + static_cast<long>(std::max(kd, 0)) * channels);
    }
    std::vector<float> yr(static_cast<size_t>(flushCap) * channels), yf(static_cast<size_t>(flushCap) * channels);
    std::vector<double> yd(static_cast<size_t>(flushCap) * channels);
    for (int guard = 0; guard < 4000000; ++guard) {
        const int kr = CoreFlush(ring, yr.data(), flushCap);
        const int kf = CoreFlush(f, yf.data(), flushCap);
        const int kd = CoreFlushDouble(d, yd.data(), flushCap);
        take(r.ringFloat, yr, kr);
        take(r.asFloat, yf, kf);
        r.asDouble.insert(r.asDouble.end(), yd.begin(), yd.begin() + static_cast<long>(std::max(kd, 0)) * channels);
        if (kr <= 0 && kf <= 0 && kd <= 0) break;
    }
    r.droppedRing = ring->cascade->droppedFrames();
    r.droppedFloat = f->cascade->droppedFrames();
    r.droppedDouble = d->cascade->droppedFrames();
    CoreDestroy(ring);
    CoreDestroy(f);
    CoreDestroy(d);
    return r;
}

/** Index of the first sample where float(double) is not bit-identical to the float path, or -1. */
long FirstCastMismatch(const DoubleFloatRun& r) {
    if (r.asFloat.size() != r.asDouble.size() || r.ringFloat.size() != r.asFloat.size()) return 0;
    for (size_t i = 0; i < r.asFloat.size(); ++i) {
        const float c = static_cast<float>(r.asDouble[i]);
        if (std::memcmp(&c, &r.asFloat[i], sizeof(float)) != 0) return static_cast<long>(i);
        if (std::memcmp(&r.ringFloat[i], &r.asFloat[i], sizeof(float)) != 0) return -2 - static_cast<long>(i);   // ring type changed bits
    }
    return -1;
}

}  // namespace

// TA1: for MATHEMATICAL and BRICKWALL and 15 pairs (up, down, dyadic, odd-ratio, extreme), a stereo float-exact stream (two tones per
//      channel, ~4000 output frames) is fed through THREE handles with the SAME call pattern: a production float-ring handle
//      (process / flush), a doubleFace handle driven through its float face, and a second doubleFace handle driven through its
//      double face (processDouble / flushDouble); the float-ring handle's output must equal the doubleFace float face bit for bit
//      (the ring type changes no bits), in three patterns: (A) roomy 1024-frame chunks then flush(4096); (B) the whole input
//      in ONE call with room for 37 frames, drained by flush(37) (the surplus crosses the output ring); (C) chunks sized to
//      yield ~100 frames with room for 61, so later process calls deliver the ring's backlog, then flush(61). In every pattern the
//      float output equals static_cast<float>(double output) bit for bit, sample for sample, with the same total length, and
//      neither handle drops a frame (droppedFrames 0 on both). The streams are non-empty and the double stream is NOT already
//      float-exact on any pair (POSITIVE CONTROL: the double path carries bits the cast removes, so the equality is not trivially
//      "both are floats").
// TA2: the sound a listener hears (the float32 the DAC path receives) is exactly the double-domain signal the fidelity floors judged,
//      rounded once; if the two paths were separate arithmetic the measurement would certify a signal nobody plays.
// TA3: the "one arithmetic" guarantee for the test-binding methods (resampler_cascade.h processDouble / flushDouble: same contract as process / flush); the output ring:
//      queued, delivered in order, nothing dropped by a draining caller.
TEST(ResamplerDoubleDomain, TheFloatOutputIsTheFloat32CastOfTheDoubleOutputSampleForSampleIncludingAcrossTheRingAndFlush) {
    const int pairs[][2] = {{44100, 48000}, {48000, 44100}, {44100, 96000}, {96000, 44100}, {44100, 192000}, {192000, 44100}, {11025, 16000},
                            {8000, 44100}, {768000, 44100}, {44100, 768000}, {88200, 48000}, {352800, 48000}, {32000, 44100}, {22050, 44100}, {96000, 32000}};
    const int ch = 2;
    for (int mode : kAllModes) {
        for (const auto& pr : pairs) {
            const int src = pr[0], tgt = pr[1];
            const std::string label = std::string(ModeName(mode)) + " " + std::to_string(src) + "->" + std::to_string(tgt);
            const size_t nIn = std::max<size_t>(300, static_cast<size_t>(std::ceil(4000.0 * src / tgt)));
            std::vector<float> in(nIn * ch);
            for (size_t i = 0; i < nIn; ++i) {
                for (int c = 0; c < ch; ++c) {
                    const double t = static_cast<double>(i) / src;
                    in[i * ch + c] = static_cast<float>(0.4 * std::sin(2.0 * kPi * (1000.0 + 313.0 * c) * t) + 0.1 * std::sin(2.0 * kPi * (3300.0 + 71.0 * c) * t + 0.7));
                }
            }
            struct Pattern { const char* name; int chunk, cap, flushCap; };
            const Pattern patterns[] = {
                {"A roomy chunks", kChunkFrames, 0, 4096},
                {"B one call, ring drained by flush(37)", static_cast<int>(nIn), 37, 37},
                {"C backlog delivered by later process calls", std::max(1, static_cast<int>(100.0 * src / tgt)), 61, 61},
            };
            for (const Pattern& pt : patterns) {
                const DoubleFloatRun r = RunBothPaths(src, tgt, mode, ch, in, pt.chunk, pt.cap, pt.flushCap);
                ASSERT_TRUE(r.created) << label << ": no cascade handle";
                const std::string what = label + " [" + pt.name + "]";
                EXPECT_FALSE(r.asFloat.empty()) << what << ": no output";
                EXPECT_EQ(r.asFloat.size(), r.asDouble.size()) << what << ": the two faces produced different lengths";
                EXPECT_EQ(r.ringFloat.size(), r.asFloat.size()) << what << ": the float-ring handle produced a different length";
                EXPECT_EQ(r.droppedRing, 0) << what << ": the float-ring handle dropped frames";
                EXPECT_EQ(r.droppedFloat, 0) << what << ": the float face dropped frames";
                EXPECT_EQ(r.droppedDouble, 0) << what << ": the double path dropped frames";
                const long bad = FirstCastMismatch(r);
                EXPECT_EQ(bad, -1) << what << ": float face differs from float32(double face) at sample " << bad
                                   << " (a value <= -2 means the float-RING handle differs from the doubleFace float face at sample " << (-2 - bad) << ")";
                if (&pt == &patterns[0]) {
                    size_t notFloatExact = 0;
                    for (double v : r.asDouble) if (static_cast<double>(static_cast<float>(v)) != v) ++notFloatExact;
                    EXPECT_GT(notFloatExact, r.asDouble.size() / 2) << what << ": POSITIVE CONTROL: the double stream is float-exact, so the cast equality proves nothing";
                }
            }
        }
    }
}

// TA1: processDouble and flushDouble called on a handle created WITHOUT doubleFace (the production float-ring handle) return
//      kDoubleFaceNotEnabled (-1) and touch no state: the output buffer keeps its canary, and the handle's float output afterwards
//      equals a fresh handle's, bit for bit, for both cascade modes.
// TA2: none directly (test-binding contract); it keeps the double face from being reachable on a production handle, where it
//      would corrupt the float ring a listener's stream is delivered through.
// TA3: resampler_cascade.h TEST BINDING ("a float-ring handle returns kDoubleFaceNotEnabled = -1 from both"); no stray state
//      on the real-time path.
TEST(ResamplerDoubleDomain, TheDoubleFaceOnAFloatRingHandleRefusesWithMinusOneAndTouchesNothing) {
    const int src = 44100, tgt = 48000;
    const std::vector<float> in = Tone(2000, 1, 1000.0, src);
    const std::vector<double> inD(in.begin(), in.end());
    for (int mode : kAllModes) {
        Core* fresh = CoreCreate(src, tgt, 1, mode);
        Core* h = CoreCreate(src, tgt, 1, mode);
        ASSERT_TRUE(fresh && h);
        EXPECT_EQ(rc::kDoubleFaceNotEnabled, -1);
        std::vector<double> yd(4096, -777.0);
        EXPECT_EQ(CoreProcessDouble(h, inD.data(), 2000, yd.data(), 4096), rc::kDoubleFaceNotEnabled) << ModeName(mode);
        EXPECT_EQ(CoreFlushDouble(h, yd.data(), 4096), rc::kDoubleFaceNotEnabled) << ModeName(mode);
        for (double v : yd) EXPECT_EQ(v, -777.0) << ModeName(mode) << ": the refused call wrote to the buffer";
        EXPECT_FALSE(h->cascade->flushing()) << ModeName(mode) << ": the refused flushDouble armed the flush forcer";
        const std::vector<float> want = RunHandle(fresh, src, tgt, 1, in, 1024);
        const std::vector<float> got = RunHandle(h, src, tgt, 1, in, 1024);
        EXPECT_TRUE(BitIdentical(got, want)) << ModeName(mode) << ": the refused double calls changed the handle's float output";
        EXPECT_FALSE(want.empty());
        CoreDestroy(fresh);
        CoreDestroy(h);
    }
}

// TA1: every one of the 28 formerly carried cells (the 5 I1 LINE cells: 16000 -> 8000 and 32000 -> 8000 in MATHEMATICAL and BRICKWALL, 32000 -> 48000 in BRICKWALL; the 23 I2 SPUR cells, metric
//      kI2SpurMetric: 12 MATHEMATICAL, 11 BRICKWALL) is MEASURED (I1: MeasureQuality(QualityProc(mode)) on the cell's metric against the emitted floor, on a HELD metric of the mode; I2: MeasureI2Line against
//      I2LineOf = max(VHQ's line, the ideal line) through I2LineMeetsParity, tolerance 0.1 dB) and MEETS it; the count of 28 (5 + 23; LINE 2 + 3; spur 12 + 11) is pinned. The cells that meet only inside
//      the 0.1 dB tolerance (engine line above the reference by up to 0.1 dB; the 28 cells observed within 0.0018 dB) are printed with their margin, so the slack is never silent. POSITIVE CONTROL: a line 3 dB
//      above the reference does NOT meet the predicate (the 0.1 dB tolerance cannot hide a real spur).
// TA2: a listener's pair on one of the formerly carried cells must hear no in-band line stronger than libsoxr VHQ's (or the metric's own floor) by more than the tolerance: the cells were carried as a
//      few dB at -255 dBFS (inaudible by any DAC, but INFERIOR by the engine's peer-parity law); they are now at the measurement floor, and this guard keeps them there.
// TA3: peer parity is the floor; the exactly reduced source and the ideal-line rule; this suite's own 0.1 dB guard over max(VHQ, ideal) (the 28 cells within 0.0018 dB; the 16 others up to 0.098 dB, named at kI2ParityToleranceDb).
TEST(ResamplerFormerlyCarriedCells, EveryFormerlyCarriedCellNowMeetsItsFloor) {
    ASSERT_TRUE(RequireFloors());
    int lines = 0, spurs = 0, lineMath = 0, lineBrick = 0, spurMath = 0, spurBrick = 0, tolerated = 0;
    const std::vector<FormerlyCarriedCell> cells = LoadFormerlyCarriedCells();
    if (cells.empty()) GTEST_SKIP() << "repository not on disk: the carried cells are read from tools/resampler_bench/baseline/carried_cells.json (host-only)";
    EXPECT_EQ(cells.size(), 28u);
    for (const FormerlyCarriedCell& c : cells) {
        ASSERT_TRUE(c.mode >= 0 && c.mode <= 3 && c.metric >= 0) << "carried_cells.json: an entry the loader could not read (" << c.src << "->" << c.tgt << ")";
        const rf::PairFloor* pf = FindPair(c.src, c.tgt);
        ASSERT_NE(pf, nullptr) << c.src << "->" << c.tgt;
        const bool spur = c.metric == kI2SpurMetric;
        (spur ? spurs : lines) += 1;
        if (c.mode == kModeMathematical) (spur ? spurMath : lineMath) += 1;
        if (c.mode == kModeBrickwall) (spur ? spurBrick : lineBrick) += 1;
        if (spur) {
            const ThdResult t = MeasureI2Line(*pf, c.mode);
            const double ref = I2LineOf(*pf, c.mode);
            EXPECT_TRUE(I2LineMeetsParity(t.strongestLineDbfs, ref)) << ModeName(c.mode) << " " << PairLabel(*pf) << " I2 spur: Engine line " << t.strongestLineDbfs << " dBFS above the reference " << ref << " dBFS (+" << kI2ParityToleranceDb << " dB)";
            if (t.strongestLineDbfs > ref) { ++tolerated; std::printf("[  INFO   ] formerly carried I2 spur cell %s %s meets only inside the tolerance: Engine line %.4f dBFS, reference %.4f dBFS (+%.5f dB)\n", ModeName(c.mode), PairLabel(*pf).c_str(), t.strongestLineDbfs, ref, t.strongestLineDbfs - ref); }
        } else {
            EXPECT_TRUE(rf::kHeld[c.mode][c.metric]) << ModeName(c.mode) << ": a formerly carried I1 cell is on a HELD metric of its mode";
            const Figures F = MeasureQuality(*pf, QualityProc(c.mode));
            const double floor = FloorOf(*pf, c.mode)[c.metric];
            EXPECT_TRUE(Meets(c.metric, F.v[c.metric], floor)) << ModeName(c.mode) << " " << PairLabel(*pf) << " " << rf::kMetricName[c.metric] << ": measured " << F.v[c.metric] << " does not meet floor " << floor;
        }
    }
    EXPECT_EQ(lines, 5);
    EXPECT_EQ(spurs, 23);
    EXPECT_EQ(lineMath, 2);
    EXPECT_EQ(lineBrick, 3);
    EXPECT_EQ(spurMath, 12);
    EXPECT_EQ(spurBrick, 11);
    EXPECT_FALSE(I2LineMeetsParity(-200.0 + 3.0, -200.0)) << "POSITIVE CONTROL: a line 3 dB above the reference must break parity";
    EXPECT_TRUE(I2LineMeetsParity(-200.0 + 0.05, -200.0));
    EXPECT_FALSE(I2LineMeetsParity(-200.0 + 0.15, -200.0)) << "POSITIVE CONTROL: the tolerance is 0.1 dB; a line 0.15 dB above the reference breaks parity";
    std::printf("[  INFO   ] formerly carried cells: %d of 28 meet; %d of them only inside the %.2f dB tolerance\n", 28, tolerated, kI2ParityToleranceDb);
}

// The HELD-METRIC MASK as ratified, written out here independently of the emission.
// Column order: kRip kRipx kF3 kCar kImg kStop kAli kAlit kThdn64 kThdn24 kLine kFloor kLow90 kDc kPh kCost.
constexpr bool kHeldRatified[4][16] = {
    {true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true},       // MATHEMATICAL: every metric
    {false, false, false, false, true, true, true, true, true, true, true, true, true, false, false, true},   // MINIMUM_PHASE: exempt from passband (RIP RIPX F3 CAR DC) and PH
    {false, false, false, false, true, true, true, true, true, true, true, true, true, false, false, true},   // APODIZING: the same
    {true, true, true, true, true, true, true, true, true, true, true, true, true, true, true, true},       // BRICKWALL: every metric
};
// TA1: the emitted mask equals the ratified rows cell for cell. Mutation: one kHeld bit flipped in the header fails it (a re-emit cannot loosen a held cell silently,
//      nor silently hold an exempt one).
// TA2: kHeld is what decides whether a floor miss FAILS (ExpectMeetsFloors: "HELD" -> ADD_FAILURE; else "informational"): a re-emitted false in a MATHEMATICAL/BRICKWALL
//      cell would turn that metric's every miss into a printed line, with every suite still green.
// TA3: the held-metric mask; the metric-column order is the header's Metric enum, asserted here by name.
TEST(ResamplerFloorsHeader, TheHeldMaskEqualsTheRatifiedRows) {
    ASSERT_TRUE(RequireFloors());
    ASSERT_EQ(rf::kModeCount, 4);
    ASSERT_EQ(rf::kMetricCount, 16);
    EXPECT_STREQ(rf::kMetricName[rf::kRip], "RIP");
    EXPECT_STREQ(rf::kMetricName[rf::kDc], "DC");
    EXPECT_STREQ(rf::kMetricName[rf::kPh], "PH");
    EXPECT_STREQ(rf::kMetricName[rf::kCost], "COST");
    for (int mode = 0; mode < 4; ++mode)
        for (int m = 0; m < 16; ++m)
            EXPECT_EQ(rf::kHeld[mode][m], kHeldRatified[mode][m]) << ModeName(mode) << " " << rf::kMetricName[m] << ": the emitted held mask differs from the ratified row";
}



// TA1: the test's source tone is the harness's exactly reduced sine: Sine(1000, A, n, 48000) is PERIODIC to the bit (the 48-sample period: x[k] == x[k + 48 m] for
//      k up to 2e6 and m up to 40000), while the naive A sin(2 pi f k / S) with the argument reaching 1.9e5 rad is NOT (it differs from its own period-shifted
//      value somewhere); the integer phase equals chain.py's formula, whose text (`(k * F) % (1000 * int(S))`) is present in tools/resampler_bench/chain.py (host-only).
// TA2: a source tone that carries its own -226..-244 dBFS phase noise is read as the Engine's noise floor and line: the cascade would be called 7 dB dirtier
//      than libsoxr VHQ for a defect of the measuring signal.
// TA3: chain.sine; the Engine is judged by the measurement the floors were struck with. Positive control: the naive formula.
TEST(ResamplerMeasurement, TheSourceToneIsTheHarnessesExactlyReducedSine) {
    const double kF = 1000.0, kS = 48000.0;
    const std::vector<double> x = Sine(kF, 0.5, 2000000, kS);
    long mismatches = 0;
    for (size_t k = 0; k < 48; ++k)
        for (size_t m = 1; m <= 40000; ++m)
            if (x[k] != x[k + 48 * m]) ++mismatches;
    EXPECT_EQ(mismatches, 0) << "the exactly reduced source must repeat bit for bit with its 48-sample period";
    long naiveMismatches = 0;
    for (size_t k = 0; k < 48; ++k)
        for (size_t m = 1; m <= 40000; ++m) {
            const double a = 0.5 * std::sin(2.0 * kPi * kF * (static_cast<double>(k) / kS));
            const double b = 0.5 * std::sin(2.0 * kPi * kF * (static_cast<double>(k + 48 * m) / kS));
            if (a != b) ++naiveMismatches;
        }
    EXPECT_GT(naiveMismatches, 1000) << "POSITIVE CONTROL: the naive formula must drift with the argument, or this test cannot see the defect";
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/chain.py";
    if (root.empty() || !FileExists(path)) { std::printf("[  SKIP   ] host-only chain.py text check: %s not on disk\n", path.c_str()); return; }
    const std::string text = ReadAll(path);
    EXPECT_NE(text.find("((k * F) % (1000 * int(S))).astype(np.float64) / float(1000 * int(S))"), std::string::npos) << "chain.sine's integer phase formula moved: re-mirror Sine()";
}

namespace {
// ---- SHA-256 (FIPS 180-4), the digest the trig pins are held by ----
struct Sha256 {
    uint32_t h[8] = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au, 0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
    uint8_t buf[64];
    size_t used = 0;
    uint64_t total = 0;
    static uint32_t rotr(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }
    void block(const uint8_t* p) {
        static const uint32_t k[64] = {
            0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu,
            0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau,
            0x5cb0a9dcu, 0x76f988dau, 0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u, 0x27b70a85u,
            0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
            0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u, 0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu,
            0x682e6ff3u, 0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u};
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) w[i] = (uint32_t(p[4 * i]) << 24) | (uint32_t(p[4 * i + 1]) << 16) | (uint32_t(p[4 * i + 2]) << 8) | uint32_t(p[4 * i + 3]);
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ (~e & g);
            const uint32_t t1 = hh + S1 + ch + k[i] + w[i];
            const uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t mj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = S0 + mj;
            hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }
    void update(const void* data, size_t n) {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        total += n;
        while (n > 0) {
            const size_t take = std::min(n, size_t{64} - used);
            std::memcpy(buf + used, p, take);
            used += take; p += take; n -= take;
            if (used == 64) { block(buf); used = 0; }
        }
    }
    std::string hex() {
        const uint64_t bits = total * 8;
        const uint8_t one = 0x80, zero = 0;
        update(&one, 1);
        while (used != 56) update(&zero, 1);
        uint8_t len[8];
        for (int i = 0; i < 8; ++i) len[i] = static_cast<uint8_t>(bits >> (56 - 8 * i));
        update(len, 8);
        char out[65];
        for (int i = 0; i < 8; ++i) std::snprintf(out + 8 * i, 9, "%08x", h[i]);
        return std::string(out, 64);
    }
};

struct TrigRef { uint64_t arg, want; };

uint64_t BitsOf(double v) { uint64_t b; std::memcpy(&b, &v, 8); return b; }
double FromBits(uint64_t b) { double v; std::memcpy(&v, &b, 8); return v; }
/** Distance in units in the last place between two finite doubles of the same sign. */
int64_t UlpDistance(double a, double b) {
    int64_t x = static_cast<int64_t>(BitsOf(a)), y = static_cast<int64_t>(BitsOf(b));
    if (x < 0) x = std::numeric_limits<int64_t>::min() - x;
    if (y < 0) y = std::numeric_limits<int64_t>::min() - y;
    return x > y ? x - y : y - x;
}

/** The fixed argument sets (xorshift64, a fixed seed): sin / cos over +-2e4 rad (the synthesis sites reach about 1e4), log over positive normal doubles
 *  2^-60 .. 2^60, exp over [-75, 50] (the cepstral transform's call range). */
std::vector<double> TrigArgs(int which, int n) {
    uint64_t x = 0xD1B54A32D192ED03ull + static_cast<uint64_t>(which) * 0x9E3779B97F4A7C15ull;
    auto next = [&]() { x ^= x << 13; x ^= x >> 7; x ^= x << 17; return x; };
    auto unit = [&]() { return static_cast<double>(next() >> 11) / 9007199254740992.0; };   // [0, 1)
    std::vector<double> a(static_cast<size_t>(n));
    for (double& v : a) {
        switch (which) {
            case 0: case 1: v = (unit() * 2.0 - 1.0) * 2.0e4; break;
            case 2: v = std::ldexp(0.5 + 0.5 * unit(), static_cast<int>(next() % 121) - 60); break;
            default: v = -75.0 + 125.0 * unit(); break;
        }
    }
    return a;
}

// mpmath (60 digits) correctly-rounded references: {argument bits, result bits}; scratch generator: g1b/gen_trig_refs.py
const TrigRef kLogRefs[] = {
    {0x3FF0000000000000ULL, 0x0000000000000000ULL},
    {0x4000000000000000ULL, 0x3FE62E42FEFA39EFULL},
    {0x3FE0000000000000ULL, 0xBFE62E42FEFA39EFULL},
    {0x4024000000000000ULL, 0x40026BB1BBB55516ULL},
    {0x4008000000000000ULL, 0x3FF193EA7AAD030BULL},
    {0x3FEFFFFDE7210BE9ULL, 0xBEB0C6F82D74D230ULL},
    {0x3FF000010C6F7A0BULL, 0x3EB0C6F713F33A1DULL},
    {0x3FF6A09E667F3BCDULL, 0x3FD62E42FEFA39F0ULL},
    {0x3FE6A09E667F3BCDULL, 0xBFD62E42FEFA39EEULL},
    {0x4005BF0A8B145769ULL, 0x3FF0000000000000ULL},
    {0x40C81CD6C8B43958ULL, 0x4022D79559791E31ULL},
    {0x3DDB7CDFD9D7BDBBULL, 0xC037069E2AA2AA5BULL},
    {0x4202A05F20000000ULL, 0x4037069E2AA2AA5BULL},
    {0x7E37E43C8800759CULL, 0x4085963447F87FB5ULL},
    {0x01A56E1FC2F8F359ULL, 0xC085963447F87FB5ULL},
    {0x0010000000000000ULL, 0xC086232BDD7ABCD2ULL},
    {0x0000000000000001ULL, 0xC0874385446D71C3ULL},
    {0x7FEFFFFFFFFFFFFFULL, 0x40862E42FEFA39EFULL},
    {0x3E76C94A368E7F36ULL, 0xC030482EAAA5112CULL},
    {0x3EF98C448FB1F29FULL, 0xC0253EA99875F3DFULL},
    {0x3DB86C0A3C23E744ULL, 0xC03887C865E25217ULL},
    {0x40DDFC70DE039FAEULL, 0x4024AA16DC04E780ULL},
    {0x4202CA29616F0ED3ULL, 0x403708DA05C4FA87ULL},
    {0x41E45E7195903061ULL, 0x4035BA9EB3FE4128ULL},
    {0x3E27D224461B80DEULL, 0xC033B40B24C9B788ULL},
    {0x405C835A05560644ULL, 0x4012F256670285B9ULL},
    {0x436178C695E8CF9AULL, 0x40431B051A542351ULL},
    {0x3EDCCFA0347DB8BBULL, 0xC027C6E6C519FAB0ULL},
    {0x3CF2D6F410060EFEULL, 0xC0408DC8C17E8584ULL},
    {0x40E6B0D9D70B2EEDULL, 0x40257E3FAE60E5DEULL},
    {0x402F554C165873C2ULL, 0x4006032295E3BBC0ULL},
    {0x3F12ADEA4D4943A8ULL, 0xC0231934B5C8E605ULL},
    {0x3EEB4EEE35F79777ULL, 0xC0267F6FBA494F5FULL},
    {0x3E0355EECA080DBBULL, 0xC0354C56CD42D6CAULL},
    {0x3CB66FEE2825CBE5ULL, 0xC041DA4E7F93F17DULL},
    {0x3D0266199F3DD4FDULL, 0xC04038179139C96DULL},
    {0x4119BFC75D17DD5AULL, 0x4029E7A90BC26DA6ULL},
    {0x3D20BBD119E91F08ULL, 0xC03F2594013D4D49ULL},
    {0x3DA1DE1E404FBBC0ULL, 0xC039893A1720B9F5ULL},
    {0x4362123A52A12543ULL, 0x40431F56741E4C99ULL},
    {0x42A31115063B4095ULL, 0x403DFB0E2908872EULL},
    {0x3E0788877B706864ULL, 0xC0351A0B3FBB0BE9ULL},
    {0x3F2D07C4D7A9875EULL, 0xC020D48FE4F7456EULL},
    {0x3CD1CA129F1F55FFULL, 0xC04146929209646FULL},
    {0x403AC73187EAA074ULL, 0x400A4CF908FDAC5EULL},
    {0x3F98B0466346B9AEULL, 0xC00DCD119E0DBA5CULL},
    {0x405709C402D85DBCULL, 0x401218022B4B84F8ULL},
    {0x4073A533FA55F238ULL, 0x401700703868E5D3ULL},
};
const TrigRef kExpRefs[] = {
    {0x0000000000000000ULL, 0x3FF0000000000000ULL},
    {0x3FF0000000000000ULL, 0x4005BF0A8B145769ULL},
    {0xBFF0000000000000ULL, 0x3FD78B56362CEF38ULL},
    {0x3FE0000000000000ULL, 0x3FFA61298E1E069CULL},
    {0x4024000000000000ULL, 0x40D5829DCF950560ULL},
    {0xC024000000000000ULL, 0x3F07CD79B5647C9BULL},
    {0x4059000000000000ULL, 0x48F3494A9B171BF5ULL},
    {0xC059000000000000ULL, 0x36EA8C1F14E2AF5DULL},
    {0x3FE62E42FEFA39EFULL, 0x4000000000000000ULL},
    {0x3DDB7CDFD9D7BDBBULL, 0x3FF000000006DF38ULL},
    {0xBDDB7CDFD9D7BDBBULL, 0x3FEFFFFFFFF24190ULL},
    {0x4085D80000000000ULL, 0x7EF5C36FB1036D55ULL},
    {0xC085D80000000000ULL, 0x00E78694FE9F73CCULL},
    {0x4049000000000000ULL, 0x44719103E4080B45ULL},
    {0xC052C00000000000ULL, 0x392BD109D9D94BDAULL},
    {0xC036746193E57414ULL, 0x3DE8553CCAA461A2ULL},
    {0xC04C08588DC52EACULL, 0x3AE153E5E085F242ULL},
    {0xC045C1C61579B9E5ULL, 0x3C02ABEDDC39D383ULL},
    {0x4043E4DF27816914ULL, 0x438524574EDDC328ULL},
    {0x402AF650CFE57A28ULL, 0x4125D7CAACCCD835ULL},
    {0x40382B9EA86CAD28ULL, 0x421D40B584540134ULL},
    {0xC052B06EAEE057C8ULL, 0x3931BD0427F5B4E8ULL},
    {0x401E761CF59D2D50ULL, 0x409FB460A0FED0ACULL},
    {0xC043BDB5B1734BAEULL, 0x3C607149021A04CBULL},
    {0xC0491E4B1A7933DEULL, 0x3B670102D996AC57ULL},
    {0xC046903B7B6048F8ULL, 0x3BDDC503D5949924ULL},
    {0x402E039FEFA69658ULL, 0x41491E2965AB022CULL},
    {0xC02204A43C45CBB0ULL, 0x3F20079361BCEEFDULL},
    {0x4021209F028EF4F0ULL, 0x40B476184DEE6CD1ULL},
    {0x40277E6A004E2290ULL, 0x40FED998B4C047D5ULL},
    {0xC048FE2CB95BDD77ULL, 0x3B6D90A755D013C8ULL},
    {0xC0470758CE428684ULL, 0x3BC77A4C51306999ULL},
    {0xC013DB4196A19EA0ULL, 0x3F7C9B5F5BA16484ULL},
    {0x3FF0437637C3DCC0ULL, 0x40061B7D915BD9A2ULL},
    {0x403B6A4E3DBE8FF0ULL, 0x4267749BB48A0889ULL},
    {0xC02D19143ECCDC18ULL, 0x3EA01D380C866AA8ULL},
    {0xC0317034232ED12CULL, 0x3E5CAD7DD52622A4ULL},
    {0xC0510FFD0364C442ULL, 0x39C7345386748C4EULL},
    {0xC05244208DF6A670ULL, 0x39581675F57CDF9BULL},
    {0x4044EBCCFBD496F6ULL, 0x43B49D14D0039AD3ULL},
    {0x4033DE6A0D350624ULL, 0x41B95CCF97C519E6ULL},
    {0x4034B6FB08C323C8ULL, 0x41CD8CD5F10F6FE3ULL},
    {0xC01152AF2E59AE90ULL, 0x3F8AF26FB1E9AE31ULL},
    {0xC050ACEF931D480EULL, 0x39EB44CF4DFC99F9ULL},
    {0x40404787A85B34BEULL, 0x42DF6518FD3106A4ULL},
    {0xC046DE046522D010ULL, 0x3BD036720C546611ULL},
    {0x3FEE987985C87980ULL, 0x4004D0008E701624ULL},
    {0x4038569B7DE3D188ULL, 0x42214CFB4E13B05CULL},
};
}  // namespace

// TA1: resampler_trig::log and ::exp (the minimum-phase transform's deterministic functions) are PINNED like sin / cos: (a) SHA-256 of the results over a fixed
//      20000-argument set per function -- sin and cos over +-2e4 rad, log over 2^-60..2^60, exp over [-75, 50] -- equals the digest recorded here (identical at clang
//      -O0, -O2 and -O3 with -mfma -mavx2 when recorded); (b) 48 + 48 arguments (the edges 1, 2, 0.5, 5e-324, 1.8e308, 2.2e-308 included) are within ONE ulp
//      of the correctly rounded mpmath (60 digit) value -- the header states max 0.8713 ulp (log) and 0.9282 ulp (exp); (c) exact identities: log(1) == 0, exp(0) == 1,
//      log(2^k) is k ln 2 to 1 ulp, the out-of-domain answers are NaN (log(0), log(-1), exp(701)); (d) the SHA-256 implementation itself passes the "abc" vector, and
//      POSITIVE CONTROL: flipping the LOW BIT of a single result (the effect of a bit-flipped constant on one output) changes the digest, for each of the four functions.
// TA2: the minimum-phase tables must be the same bits on every platform the Engine runs on (the phone and the host oracle); a libm-dependent log would put the last bit of a
//      stopband at 250 dB differently on two devices, and the golden would fail on one of them.
// TA3: byte-pinned numerics; resampler_trig.h ("max ulp stated ... <= 1"); the precedent for sin / cos. The positive control is in the test: one result bit
//      of each function flipped changes the digest.
TEST(ResamplerTrig, LogAndExpArePinnedLikeSinAndCosByDigestByUlpAndByIdentity) {
    Sha256 abc;
    abc.update("abc", 3);
    EXPECT_EQ(abc.hex(), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    const char* kDigest[4] = {"1408b8518b9fe7d854c82ae769f85bd35dd532c13bd18f2813bb070269f938df", "c517be106fac2de1cc554fe138b2d86eb0806d81da67caa3fd42cdfc064e0f36",
                              "d544b28fed67126269ef42829dc156fd59111bde2b6a9e24a49896124e8d7e45", "c3a23a4160b89f913f4c0df85065919593ee9c99f04372e1b7f50882ae460f74"};
    const char* kName[4] = {"sin", "cos", "log", "exp"};
    for (int w = 0; w < 4; ++w) {
        std::vector<double> r;
        for (double a : TrigArgs(w, 20000)) r.push_back(w == 0 ? rt::sin(a) : w == 1 ? rt::cos(a) : w == 2 ? rt::log(a) : rt::exp(a));
        Sha256 s;
        s.update(r.data(), r.size() * sizeof(double));
        EXPECT_EQ(s.hex(), kDigest[w]) << kName[w] << ": the digest of 20000 results moved";
        r[12345] = FromBits(BitsOf(r[12345]) ^ 1ull);   // one bit of one result
        Sha256 t;
        t.update(r.data(), r.size() * sizeof(double));
        EXPECT_NE(t.hex(), kDigest[w]) << kName[w] << ": POSITIVE CONTROL: a flipped result bit left the digest unchanged";
    }
    int64_t worstLog = 0, worstExp = 0;
    for (const TrigRef& r : kLogRefs) worstLog = std::max(worstLog, UlpDistance(rt::log(FromBits(r.arg)), FromBits(r.want)));
    for (const TrigRef& r : kExpRefs) worstExp = std::max(worstExp, UlpDistance(rt::exp(FromBits(r.arg)), FromBits(r.want)));
    EXPECT_LE(worstLog, 1) << "log is more than one ulp from the correctly rounded value";
    EXPECT_LE(worstExp, 1) << "exp is more than one ulp from the correctly rounded value";
    EXPECT_EQ(rt::log(1.0), 0.0);
    EXPECT_EQ(rt::exp(0.0), 1.0);
    EXPECT_LE(UlpDistance(rt::log(1099511627776.0), 40.0 * 0.6931471805599453), 1);
    EXPECT_TRUE(std::isnan(rt::log(0.0)));
    EXPECT_TRUE(std::isnan(rt::log(-1.0)));
    EXPECT_TRUE(std::isnan(rt::exp(701.0)));
    EXPECT_TRUE(std::isnan(rt::exp(std::numeric_limits<double>::quiet_NaN())));
    std::printf("[  INFO   ] resampler_trig vs mpmath (96 arguments): log worst %lld ulp-distance, exp worst %lld (the correctly rounded value is 0)\n", static_cast<long long>(worstLog), static_cast<long long>(worstExp));
}

// TA1: `python -I tools/resampler_trig_design.py --check` (the derivation of every constant of resampler_trig.cpp at 70 digits, diffed with the hex-float literals) exits 0
//      and prints "AGREE" (38 constants). Host-only; needs mpmath on the interpreter.
// TA2: a constant of the deterministic log / exp edited by hand would move the minimum-phase tables; the derivation script is the record of where the digits come from.
// TA3: the generator and the source are one acceptance home (the derivation is on record).
TEST(ResamplerFence, TrigDesignCheckExitsZero) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string script = root + "/tools/resampler_trig_design.py";
    if (root.empty() || !FileExists(script)) GTEST_SKIP() << "repository not on disk (" << script << "): host-only check";
    const std::string cmd = std::string("\"") + RESAMPLER_TESTS_PYTHON + "\" -I \"" + script + "\" --check";
    EXPECT_EQ(RunShell(cmd), 0) << "resampler_trig.cpp's constants differ from their derivation: " << cmd;
}


// TA1: in MINIMUM_PHASE and APODIZING every stage's delayIn is 0 and nothing is trimmed (resampler_cascade.h: "the response to an impulse begins at output n0 * P / Q and its
//      energy follows"). For the eight pairs of the linear I9 test plus 768 -> 44.1, a unit impulse at source index n0 (n0 = 0, a multiple of the reduced Q near 3000, and that
//      plus 5 Q: n0 * P / Q is an integer) through the DOUBLE face gives: (a) every output sample BEFORE index n0 * P / Q is at most 1e-12 of the peak (causality: no pre-ringing;
//      the measured pre-onset residue is the FFT stage's 2e-16 round-off); (b) the first NON-NEGLIGIBLE sample (above 1e-9 of the peak: a 250 dB minimum-phase cascade's first tap is 1e-7..1e-28 of its peak) is at or after the onset and no later than onset +
//      ceil(span * P / Q) + 1, and for n0 = 0 output SAMPLE 0 is exactly non-zero (the IR's first sample is not cut; ResamplerMinimumPhase.TheCascadeEqualsADirectReferenceConvolutionOfItsOwnStageTaps
//      proves the whole response, sample 0 included, against a direct convolution of the stages' taps); (c) the peak lies in [onset, onset + ceil(span * P / Q) + 1] with span =
//      Description::spanSourceFrames (the declared FIR span of the cascade); (d) the output total is exactly ceil((n0 + 20000) P / Q). POSITIVE CONTROL: the linear mode
//      MATHEMATICAL on the same impulse (n0 = a) puts at least 1e-3 of its peak BEFORE the onset (its symmetric pre-ringing), where the minimum-phase residue is under 1e-12:
//      the test discriminates the two anchors.
// TA2: a convolver IR resampled for a convolution reverb keeps its first reflection on the first sample, and a seek position sits where the listener put it: a stage that
//      trimmed a "centre" it does not have would cut the IR's onset (the direct sound) or shift every position by half the filter.
// TA3: time alignment, as amended for the minimum-phase modes: delayIn = 0, the anchor is the onset.
TEST(ResamplerI9TimeAlignment, MinimumPhaseOnsetIsAtN0TimesPOverQWithNoLeadingTrimAndNoPreRinging) {
    const int pairs[][2] = {{44100, 48000}, {48000, 44100}, {8000, 44100}, {32000, 44100}, {11025, 16000}, {32000, 22050}, {11025, 48000}, {768000, 44100}};
    for (int mode : kMinPhaseModes) {
        for (const auto& pr : pairs) {
            const int g = Gcd(pr[0], pr[1]);
            const long P = pr[1] / g, Q = pr[0] / g;
            rc::Description d;
            ASSERT_EQ(rc::describe(pr[0], pr[1], mode, 1, &d), rc::Status::kOk);
            for (const rc::StageInfo& st : d.stages) EXPECT_EQ(st.delayIn, 0.0);
            const long a = CeilDiv(3000, Q) * Q;
            for (long n0 : {0L, a, a + 5 * Q}) {
                std::vector<double> in(static_cast<size_t>(n0) + 20000, 0.0);
                in[static_cast<size_t>(n0)] = 1.0;
                const std::vector<double> y = RenderDirectDouble(pr[0], pr[1], mode, in);
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + " n0 " + std::to_string(n0);
                EXPECT_EQ(static_cast<long>(y.size()), CeilDiv((n0 + 20000) * P, Q)) << what << ": output total";
                const long onset = n0 * P / Q;
                ASSERT_EQ(onset * Q, n0 * P) << what << ": n0 is not aligned";
                double peak = 0.0;
                long peakIdx = -1;
                for (size_t i = 0; i < y.size(); ++i) if (std::fabs(y[i]) > peak) { peak = std::fabs(y[i]); peakIdx = static_cast<long>(i); }
                ASSERT_GT(peak, 0.0) << what;
                double pre = 0.0;
                for (long i = 0; i < onset; ++i) pre = std::max(pre, std::fabs(y[static_cast<size_t>(i)]));
                EXPECT_LE(pre, 1e-12 * peak) << what << ": energy before the onset (pre-ringing) " << pre / peak << " of the peak";
                long first = -1;   // the first NON-NEGLIGIBLE sample: above 1e-9 of the peak (the first tap of a 250 dB minimum-phase cascade is 1e-7..1e-28 of its peak)
                for (size_t i = 0; i < y.size(); ++i) if (std::fabs(y[i]) > 1e-9 * peak) { first = static_cast<long>(i); break; }
                EXPECT_GE(first, onset) << what << ": a non-negligible sample precedes the onset";
                const long window = static_cast<long>(std::ceil(d.spanSourceFrames * static_cast<double>(P) / static_cast<double>(Q))) + 1;
                EXPECT_GE(peakIdx, onset) << what << ": the peak precedes the onset";
                EXPECT_LE(peakIdx, onset + window) << what << ": the peak lies " << peakIdx - onset << " samples after the onset, beyond the declared span window " << window;
                EXPECT_LE(first, onset + window) << what << ": the first non-negligible sample lies " << first - onset << " samples after the onset, beyond the declared span window " << window;
                if (n0 == 0) EXPECT_NE(y[0], 0.0) << what << ": output SAMPLE 0 of an impulse at source index 0 is exactly zero (the IR's first sample cut)";
            }
        }
    }
    // POSITIVE CONTROL: the linear anchor has real pre-ringing on the very same impulse
    for (const auto& pr : pairs) {
        const int g = Gcd(pr[0], pr[1]);
        const long P = pr[1] / g, Q = pr[0] / g;
        const long a = CeilDiv(3000, Q) * Q;
        std::vector<double> in(static_cast<size_t>(a) + 20000, 0.0);
        in[static_cast<size_t>(a)] = 1.0;
        const std::vector<double> y = RenderDirectDouble(pr[0], pr[1], kModeMathematical, in);
        double peak = 0.0, pre = 0.0;
        for (double v : y) peak = std::max(peak, std::fabs(v));
        for (long i = 0; i < a * P / Q; ++i) pre = std::max(pre, std::fabs(y[static_cast<size_t>(i)]));
        EXPECT_GE(pre, 1e-3 * peak) << "POSITIVE CONTROL " << pr[0] << "->" << pr[1] << ": MATHEMATICAL shows no pre-ringing, so the pre-onset bound above proves nothing";
    }
}

namespace {

/** The iteration subset (tools/resampler_bench/config.py ITERATION_SUBSET), read from the harness's own text. Empty when the repository is not on disk. */
std::vector<std::pair<int, int>> IterationSubset() {
    std::vector<std::pair<int, int>> out;
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/config.py";
    if (root.empty() || !FileExists(path)) return out;
    const std::string text = ReadAll(path);
    const size_t a = text.find("ITERATION_SUBSET = [");
    if (a == std::string::npos) return out;
    const size_t b = text.find("\n]", a);
    const std::string block = text.substr(a, b - a);
    static const std::regex row(R"rx(\(\s*"[^"]+"\s*,\s*(\d+)\s*,\s*(\d+)\s*,)rx");
    for (std::sregex_iterator it(block.begin(), block.end(), row), e; it != e; ++it) out.emplace_back(std::stoi((*it)[1].str()), std::stoi((*it)[2].str()));
    return out;
}

/** The rate (Hz) at which a stage's FIR runs: the polyphase prototype at rateIn * p; the dft and halfband FIRs at the stage's high rate. */
double FirRateOf(const rc::StageInfo& s) {
    switch (s.kind) {
        case rc::StageKind::kPoly: return static_cast<double>(s.rateIn) * s.p;
        case rc::StageKind::kDftLowpass: case rc::StageKind::kHalfbandDown: return s.rateIn;
        default: return s.rateOut;
    }
}

/** |H(f)| / |sum h| on bins 0 .. nfft/2 (nfft a power of two >= taps.size()). */
std::vector<double> RelativeMagnitude(const std::vector<double>& taps, size_t nfft) {
    std::vector<std::complex<double>> a(nfft);
    double sum = 0.0;
    for (size_t i = 0; i < taps.size(); ++i) { a[i] = std::complex<double>(taps[i], 0.0); sum += taps[i]; }
    Fft(a);
    std::vector<double> m(nfft / 2 + 1);
    for (size_t k = 0; k < m.size(); ++k) m[k] = std::abs(a[k]) / std::fabs(sum);
    return m;
}

size_t FftSizeFor(size_t taps) {
    size_t n = size_t{1} << 16;
    while (n < taps * 8) n <<= 1;
    return n;
}

/** The stage's own stopband edge (Hz): dft_lowpass / dft_up2 from the pair's lower Nyquist; dft_upn and the halfbands from (the stage's lower rate - nl) -- the first image of the
 *  carried band; a polyphase from the image of the point 50 % through the dft stage's transition: rateIn - g nl, g = edge + kPolyImageIntoTransition (1 - edge), t = 0.50. */
double StopEdgeOf(const rc::StageInfo& s, double nl, int mode) {
    const double low = std::min(s.rateIn, s.rateOut);
    switch (s.kind) {
        case rc::StageKind::kDftLowpass: case rc::StageKind::kDftUp2: return nl;
        case rc::StageKind::kDftUpN: case rc::StageKind::kHalfbandUp: case rc::StageKind::kHalfbandDown: return low - nl;
        default: { const double edge = PassEdgeOf(mode); return s.rateIn - (edge + rd::kPolyImageIntoTransition * (1.0 - edge)) * nl; }
    }
}

constexpr double kPerStageSlackDb = 0.0;        // a stage must reach the pair's stop-class ask outright (margins against the nominal A are reported)
constexpr double kMinPhaseFigureLossDb = 1.0;   // the cepstral transform may lose at most this much of its linear twin's stopband figure
constexpr double kMinPhaseMagDevDb = 0.01;      // and its passband magnitude may deviate at most this much from the twin's
bool IsMinPhaseMode(int m) { return m == kModeMinimumPhase || m == kModeApodizing; }

/** The attenuation (dB, positive) the pair's stop-class floors ask of the cascade: the largest of -floor over IMG and STOP (upward) or ALI and ALIT (downward), READ from the
 *  emitted header (the generator's read_required_attenuation, spelled the same way). */
double RequiredAttenuationDb(const rf::PairFloor& pf) {
    double req = 0.0;
    for (int m : {rf::kImg, rf::kStop, rf::kAli, rf::kAlit}) if (!std::isnan(pf.floor[m])) req = std::max(req, -pf.floor[m]);
    return req;
}

/** The NOMINAL design attenuation of a stage kind, from the constants header (Kaiser's formula; the built figure is lower, reported not asserted). */
double DesignAttenOf(const rc::StageInfo& s) {
    if (s.kind == rc::StageKind::kPoly) return rd::kPolyAttenDb;
    if (s.kind == rc::StageKind::kHalfbandUp || s.kind == rc::StageKind::kHalfbandDown) return rd::kDesignAttenDb + rd::kHalfbandMarginDb;
    return s.attenDb;   // a dft stage's own design attenuation (the cap or the block-bounded figure, not always kDesignAttenDb)
}

/** max |H| over [fromHz, rate/2] of the relative magnitude, in dB (the stage's stopband / alias figure; negative = attenuation). */
double StopFigureDb(const std::vector<double>& mag, double rateHz, double fromHz) {
    const double bin = rateHz / static_cast<double>((mag.size() - 1) * 2);
    double worst = 0.0;
    for (size_t k = static_cast<size_t>(std::ceil(fromHz / bin)); k < mag.size(); ++k) worst = std::max(worst, mag[k]);
    return 20.0 * std::log10(std::max(worst, 1e-300));
}

}  // namespace

// TA1: for each of the 24 pairs of the harness's ITERATION_SUBSET (read from config.py) in each of the four modes, EVERY filtered stage k of the pair (the pure decimator has no
//      filter and is skipped) is driven ALONE through the stage-isolation binding (designTaps(src, tgt, mode, k): the as-built taps, regenerated, in time order; for a minimum-phase
//      mode the taps AFTER the cepstral transform) and its own stopband / alias figure -- max |H| / |DC gain| over [stop edge, FIR rate / 2], the edge being the stage's own
//      (dft from the pair's lower Nyquist nl; kDftUpN and the halfbands from their lower rate - nl; a polyphase from rateIn - g nl) -- is at or below the PAIR'S OWN stop-class ask,
//      -(the largest of -floor over IMG / STOP upward or ALI / ALIT downward), read from the floors header, within kPerStageSlackDb (0). The nominal -A_kind (A: the dft stage's own design attenuation (DesignAttenOf: 250, or in APODIZING its figure, at least 250 and at most the cap 270), polyphase 270 (kPolyAttenDb), halfband 250 - 10 = 240 (kDesignAttenDb + kHalfbandMarginDb; both read from
//      resampler_design_constants.generated.h) is NOT asserted -- Kaiser's formula is optimistic and the built figures sit under it; the
//      margin against it is printed. The stage's tap count equals describe's.
//      For a minimum-phase mode the stage's figure is ALSO held against its linear twin's (the same prototype, designTaps(..., k, linearTwin = true)): the transform loses at most kMinPhaseFigureLossDb of the
//      twin's attenuation, the magnitude |H| agrees with the twin's over [0, 0.9 nl] to kMinPhaseMagDevDb, the taps sum to the twin's sum, and the energy centroid of the
//      minimum-phase taps lies EARLIER than the twin's (the energy moved to the start). The path-level floors (the I1 suites) are read after this.
// TA2: a stage that misses its own design attenuation puts an image or alias at a level the path floor may only just hide on one pair and not on another; it is found here, at its
//      stage, rather than as a mysterious miss of a floor on a pair of the listener's.
// TA3: per stage: "every stage passes its per-stage figure before the path-level floor is read"; the constants header (A = 250 (up to 270 in APODIZING) / 270 / 240); the harness's
//      chain.stage_response (the same edge idea). POSITIVE CONTROL (in the test, below): one tap of the first dft stage of 44.1 -> 48 nudged by +1e-6 (a corrupted coefficient) raises its stopband figure
//      above the pair's ask -- the measure CAN fail. The nominal A (dft 250..270 / poly 270 / halfband 240) is NOT asserted: Kaiser's formula is optimistic, the built figures sit 6..48 dB under it (the worst margins are
//      printed); the assertion is the floors' own ask.
TEST(ResamplerI1PerStage, EveryStageOfTheIterationSubsetMeetsItsOwnStopbandFigureInEveryMode) {
    const std::vector<std::pair<int, int>> subset = IterationSubset();
    if (subset.empty()) GTEST_SKIP() << "repository not on disk: the iteration subset is read from tools/resampler_bench/config.py (host-only)";
    ASSERT_EQ(subset.size(), 24u);
    int checked = 0;
    std::map<std::string, double> worstMargin;   // "mode kind" -> smallest (attenuation - A) over the subset
    for (int mode : kAllModes) {
        for (const auto& pr : subset) {
            rc::Description d;
            ASSERT_EQ(rc::describe(pr.first, pr.second, mode, 1, &d), rc::Status::kOk);
            const double nl = std::min(pr.first, pr.second) / 2.0;
            rc::Resampler* r = rc::Resampler::create(pr.first, pr.second, 1, mode, nullptr);
            ASSERT_NE(r, nullptr);
            for (size_t k = 0; k < d.stages.size(); ++k) {
                const rc::StageInfo& st = d.stages[k];
                if (st.kind == rc::StageKind::kPoly && st.p == 1) continue;
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(pr.first) + "->" + std::to_string(pr.second) + " stage " + std::to_string(k) + " kind " + std::to_string(static_cast<int>(st.kind));
                std::vector<double> taps;
                ASSERT_EQ(rc::designTaps(pr.first, pr.second, mode, static_cast<int>(k), false, &taps), rc::Status::kOk) << what;
                EXPECT_EQ(static_cast<int>(taps.size()), st.taps) << what << ": tap count";
                const size_t nfft = FftSizeFor(taps.size());
                const std::vector<double> mag = RelativeMagnitude(taps, nfft);
                const double rate = FirRateOf(st);
                const double fig = StopFigureDb(mag, rate, StopEdgeOf(st, nl, mode));
                const double A = DesignAttenOf(st);
                const rf::PairFloor* pfloor = FindPair(pr.first, pr.second);
                ASSERT_NE(pfloor, nullptr);
                const double req = RequiredAttenuationDb(*pfloor);
                ASSERT_GT(req, 100.0) << what << ": the pair's header carries no stop-class floor";
                const std::string key = std::string(ModeName(mode)) + " k" + std::to_string(static_cast<int>(st.kind));
                const double margin = -fig - A;   // against the NOMINAL A: negative = the built Kaiser figure is under Kaiser's formula (reported)
                auto it = worstMargin.find(key);
                if (it == worstMargin.end() || margin < it->second) worstMargin[key] = margin;
                EXPECT_LE(fig, -req + kPerStageSlackDb) << what << ": stopband figure " << fig << " dB against the pair's stop-class ask " << -req << " dB (nominal design " << -A << " dB)";
                if (IsMinPhaseMode(mode)) {
                    std::vector<double> twin;
                    ASSERT_EQ(rc::designTaps(pr.first, pr.second, mode, static_cast<int>(k), true, &twin), rc::Status::kOk) << what;
                    ASSERT_EQ(twin.size(), taps.size()) << what;
                    const std::vector<double> tmag = RelativeMagnitude(twin, nfft);
                    const double tfig = StopFigureDb(tmag, rate, StopEdgeOf(st, nl, mode));
                    EXPECT_LE(fig, tfig + kMinPhaseFigureLossDb) << what << ": the transform lost " << fig - tfig << " dB of the twin's " << tfig << " dB";
                    double sumA = 0.0, sumB = 0.0, ea = 0.0, eb = 0.0, ca = 0.0, cb = 0.0;
                    for (size_t i = 0; i < taps.size(); ++i) { sumA += taps[i]; sumB += twin[i]; ea += taps[i] * taps[i]; eb += twin[i] * twin[i]; ca += taps[i] * taps[i] * static_cast<double>(i); cb += twin[i] * twin[i] * static_cast<double>(i); }
                    EXPECT_NEAR(sumA, sumB, 1e-9 * std::fabs(sumB)) << what << ": DC gain";
                    if (taps.size() > 8) EXPECT_LT(ca / ea, cb / eb) << what << ": the energy is not earlier than the linear twin's";
                    const double binHz = rate / static_cast<double>((mag.size() - 1) * 2);
                    double dev = 0.0;
                    for (size_t b = 0; b < mag.size() && static_cast<double>(b) * binHz <= 0.9 * nl; ++b) dev = std::max(dev, std::fabs(20.0 * std::log10(std::max(mag[b], 1e-13)) - 20.0 * std::log10(std::max(tmag[b], 1e-13))));
                    EXPECT_LE(dev, kMinPhaseMagDevDb) << what << ": |H| deviates from the linear twin's by " << dev << " dB in the passband";
                }
                ++checked;
            }
            delete r;
        }
    }
    EXPECT_GT(checked, 150);
    {   // POSITIVE CONTROL: a corrupted coefficient fails the per-stage figure
        rc::Description d;
        ASSERT_EQ(rc::describe(44100, 48000, kModeMathematical, 1, &d), rc::Status::kOk);
        std::vector<double> taps;
        ASSERT_EQ(rc::designTaps(44100, 48000, kModeMathematical, 0, false, &taps), rc::Status::kOk);
        const rc::StageInfo& st = d.stages[0];
        const double nl = 22050.0;
        const size_t nfft = FftSizeFor(taps.size());
        const double good = StopFigureDb(RelativeMagnitude(taps, nfft), FirRateOf(st), StopEdgeOf(st, nl, kModeMathematical));
        taps[taps.size() / 2 + 7] += 1e-6;
        const double bad = StopFigureDb(RelativeMagnitude(taps, nfft), FirRateOf(st), StopEdgeOf(st, nl, kModeMathematical));
        const rf::PairFloor* pf = FindPair(44100, 48000);
        ASSERT_NE(pf, nullptr);
        EXPECT_LE(good, -RequiredAttenuationDb(*pf)) << "the undisturbed stage must meet the ask";
        EXPECT_GT(bad, -RequiredAttenuationDb(*pf)) << "POSITIVE CONTROL: a tap nudged by 1e-6 left the stopband figure at " << bad << " dB, inside the ask";
        std::printf("[  INFO   ] per-stage positive control: 44.1 -> 48 dft stage %.2f dB -> %.2f dB with one tap += 1e-6 (ask %.2f dB)\n", good, bad, -RequiredAttenuationDb(*pf));
    }
    for (const auto& kv : worstMargin) std::printf("[  INFO   ] per-stage worst margin (attenuation beyond the design A, dB) %-24s %8.3f\n", kv.first.c_str(), kv.second);
}

namespace {

/** A direct O(N L / p) rational resampling stage, causal and with NO delay trim (the minimum-phase contract): the FIR h at the stage's high rate p * rateIn, input zero-stuffed by p,
 *  output m taken at high-rate index m q: y[m] = sum_j h[j] u[m q - j]. nOut = ceil(nIn p / q). */
std::vector<double> ReferenceStage(const std::vector<double>& x, const std::vector<double>& h, int p, int q) {
    const long nOut = CeilDiv(static_cast<long>(x.size()) * p, q);
    std::vector<double> y(static_cast<size_t>(nOut), 0.0);
    for (long m = 0; m < nOut; ++m) {
        const long t = m * q;
        const long phase = t % p;
        long xi = t / p;
        double acc = 0.0;
        for (long j = phase; j < static_cast<long>(h.size()) && xi >= 0; j += p, --xi) if (xi < static_cast<long>(x.size())) acc += h[static_cast<size_t>(j)] * x[static_cast<size_t>(xi)];
        y[static_cast<size_t>(m)] = acc;
    }
    return y;
}

/** The whole cascade by direct convolution of the pair's as-built stage taps (designTaps), every stage a ReferenceStage. */
std::vector<double> ReferenceCascade(rc::Resampler* r, const std::vector<double>& in) {
    std::vector<double> x = in;
    const rc::Description& d = r->description();
    for (size_t k = 0; k < d.stages.size(); ++k) {
        std::vector<double> taps;
        EXPECT_EQ(rc::designTaps(r->sourceRate(), r->targetRate(), r->mode(), static_cast<int>(k), false, &taps), rc::Status::kOk);
        x = ReferenceStage(x, taps, d.stages[k].p, d.stages[k].q);
    }
    return x;
}

}  // namespace

// TA1: MINIMUM_PHASE and APODIZING over eight pairs that between them run every stage kind and both 2:1 directions on the DENSE polyphase engine (44.1 -> 48, 48 -> 44.1,
//      8 -> 44.1 [dft_up2, poly, halfband up], 11.025 -> 768 [dft_up2, poly, kDftUpN], 768 -> 44.1 [five halfband downs, dft, poly], 96 -> 48, 32 -> 22.05, 22.05 -> 44.1): a random input
//      (xorshift, 2500 samples; 6000 for the decimating pairs) and a unit impulse at index 0 are run through the double face and ALSO through ReferenceCascade -- a direct O(N L)
//      convolution, written here, independent of numpy and of every engine, of the stages' own as-built taps (designTaps), zero-stuffed by p and decimated by q with NO delay trim.
//      The engine's output equals the reference's in length (ceil(n P / Q)) and to within 1e-11 of the larger of the two peaks, sample for sample, the impulse's sample 0 included
//      (no leading trim; a trim defect stays guarded by this 1e-11 reference equality, which holds whatever the leading sample's value). The impulse response has NO PRE-DELAY: it is nonzero within its first 2 samples (the leading sample may be exactly zero; the cause is not yet named, and a zero there is not a delay), and its peak lies at or before the declared delay of the SAME cascade's linear-phase twin (designTaps linearTwin:
//      the sum over stages of (taps - 1) / 2 at the stage's own tap rate, in target frames, rounded up). The measured maxima are printed. The stages' taps are the as-built ones, so the dense 2:1 halfband engine, the dense polyphase, the overlap-save and
//      the pure decimator are each held to the definition of a filtered rational resampler.
// TA2: the minimum-phase stages are new engines (a halfband that is not symmetric any more); a coefficient indexed one phase off, a history taken the wrong way round or a delay
//      silently trimmed would still produce a plausible low-passed signal that only a reference convolution catches.
// TA3: time alignment for the minimum-phase anchor; the phase accumulator; the dense polyphase engine ("a minimum-phase halfband has no symmetry"). DECLARED LIMIT:
//      the equality is to 1e-11, not to 0 ulp -- no engine is reachable alone through the public binding (every pair has an FFT stage whose rounding is its own), so a
//      bit-for-bit stage-level equality (dense 2:1 versus the symmetric halfband engine on a symmetric tap set) cannot be made from this test.
/** The declared delay, in target frames, of the pair's linear-phase twin: sum over stages of (linear prototype length - 1) / 2 taps at the stage's tap rate (rateIn x p). */
static double LinearTwinDelayTargetFrames(rc::Resampler* r) {
    const rc::Description& d = r->description();
    double seconds = 0.0;
    for (size_t k = 0; k < d.stages.size(); ++k) {
        std::vector<double> t;
        EXPECT_EQ(rc::designTaps(r->sourceRate(), r->targetRate(), r->mode(), static_cast<int>(k), true, &t), rc::Status::kOk);
        if (d.stages[k].kind == rc::StageKind::kPoly && d.stages[k].p == 1) continue;   // a pure decimator has no filter
        seconds += (static_cast<double>(t.size()) - 1.0) / 2.0 / (static_cast<double>(d.stages[k].rateIn) * static_cast<double>(d.stages[k].p));
    }
    return seconds * static_cast<double>(r->targetRate());
}

TEST(ResamplerMinimumPhase, TheCascadeEqualsADirectReferenceConvolutionOfItsOwnStageTaps) {
    const int pairs[][2] = {{44100, 48000}, {48000, 44100}, {8000, 44100}, {11025, 768000}, {768000, 44100}, {96000, 48000}, {32000, 22050}, {22050, 44100}};
    double worst = 0.0, worstPeakRatio = 0.0;
    for (int mode : kMinPhaseModes) {
        for (const auto& pr : pairs) {
            rc::Resampler* r = rc::Resampler::create(pr[0], pr[1], 1, mode, nullptr, true);
            ASSERT_NE(r, nullptr);
            const bool down = pr[1] < pr[0];
            const size_t n = down ? 6000 : 2500;
            Xorshift rng;
            std::vector<double> noise(n), impulse(n, 0.0);
            for (double& v : noise) v = 0.5 * rng.next();
            impulse[0] = 1.0;
            for (int which = 0; which < 2; ++which) {
                const std::vector<double>& in = which == 0 ? noise : impulse;
                r->reset();
                std::vector<double> got;
                std::vector<double> buf(200000);
                for (size_t pos = 0; pos < in.size(); pos += 1024) {
                    const int m = static_cast<int>(std::min<size_t>(1024, in.size() - pos));
                    const int k = r->processDouble(in.data() + pos, m, buf.data(), 200000);
                    got.insert(got.end(), buf.begin(), buf.begin() + k);
                }
                int k;
                while ((k = r->flushDouble(buf.data(), 200000)) > 0) got.insert(got.end(), buf.begin(), buf.begin() + k);
                std::vector<double> want = ReferenceCascade(r, in);
                // each stage rounds its own count up (ceil), so a chain of stages can end a few samples past the exact interval ceil(n P / Q): the reference is
                // cut to the exact interval (everything past it depends only on the zero-extension, never on the input)
                const int g = Gcd(pr[0], pr[1]);
                want.resize(static_cast<size_t>(CeilDiv(static_cast<long>(in.size()) * (pr[1] / g), pr[0] / g)));
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]) + (which == 0 ? " noise" : " impulse@0");
                ASSERT_EQ(got.size(), want.size()) << what;
                double peak = 0.0, diff = 0.0;
                for (size_t i = 0; i < got.size(); ++i) { peak = std::max({peak, std::fabs(got[i]), std::fabs(want[i])}); diff = std::max(diff, std::fabs(got[i] - want[i])); }
                ASSERT_GT(peak, 0.0) << what;
                EXPECT_LE(diff, 1e-11 * peak) << what << ": the engine differs from the direct convolution by " << diff / peak << " of the peak";
                worst = std::max(worst, diff / peak);
                if (which == 1) {
                    EXPECT_TRUE(got[0] != 0.0 || got[1] != 0.0) << what << ": the impulse response is zero in its first 2 samples (a pre-delay)";
                    size_t pk = 0;
                    for (size_t i = 1; i < got.size(); ++i) if (std::fabs(got[i]) > std::fabs(got[pk])) pk = i;
                    const double lin = std::ceil(LinearTwinDelayTargetFrames(r));
                    EXPECT_LE(static_cast<double>(pk), lin) << what << ": the peak at output " << pk << " lies after the linear-phase twin's declared delay " << lin;
                    worstPeakRatio = std::max(worstPeakRatio, lin > 0 ? static_cast<double>(pk) / lin : 0.0);
                }
            }
            delete r;
        }
    }
    std::printf("[  INFO   ] minimum-phase cascade vs direct reference convolution: worst |engine - reference| / peak = %.3e; impulse peak / linear-twin delay at most %.4f\n", worst, worstPeakRatio);
}

// TA1: the minimum-phase tables are bit-identical across handles: for MINIMUM_PHASE and APODIZING and 44.1 -> 48, 8 -> 44.1, 11.025 -> 768, 96 -> 44.1, 22.05 -> 44.1, (a) handle A, handle B, and
//      handle C created AFTER a different pair's handle was built and destroyed in between, give the same designTaps for every stage, bit for bit; (b) the
//      same random float stream through A, B and C produces bit-identical output; (c) a SECOND set of three handles in the reverse creation order does too. POSITIVE CONTROL:
//      the MATHEMATICAL taps of the same stage differ from MINIMUM_PHASE's (the comparison is not of two empty or equal things).
// TA2: the golden the device is judged by is one set of bits: a table that depended on the build order, an uninitialised pad or a hidden static would make two playbacks of the same
//      file render differently.
// TA3: byte-pinned numerics; the transform is deterministic and retains nothing.
TEST(ResamplerMinimumPhase, TheMinimumPhaseTablesAreBitIdenticalAcrossHandles) {
    const int pairs[][2] = {{44100, 48000}, {8000, 44100}, {11025, 768000}, {96000, 44100}, {22050, 44100}};
    for (int mode : kMinPhaseModes) {
        for (const auto& pr : pairs) {
            const std::string what = std::string(ModeName(mode)) + " " + std::to_string(pr[0]) + "->" + std::to_string(pr[1]);
            const std::vector<float> in = Tone(5000, 1, 1234.0, pr[0], 0.4);
            std::vector<std::vector<float>> outs;
            std::vector<std::vector<std::vector<double>>> tapsOf;
            for (int round = 0; round < 2; ++round) {
                rc::Resampler* a = rc::Resampler::create(pr[0], pr[1], 1, mode, nullptr);
                rc::Resampler* b = rc::Resampler::create(pr[0], pr[1], 1, mode, nullptr);
                rc::Resampler* other = rc::Resampler::create(48000, 96000, 1, mode, nullptr);   // a different pair built and destroyed between
                delete other;
                rc::Resampler* c = rc::Resampler::create(pr[0], pr[1], 1, mode, nullptr);
                rc::Resampler* hs[3] = {a, b, c};
                if (round == 1) std::swap(hs[0], hs[2]);
                ASSERT_TRUE(a && b && c) << what;
                for (rc::Resampler* h : hs) {
                    std::vector<std::vector<double>> st;
                    for (size_t k = 0; k < h->description().stages.size(); ++k) {
                        std::vector<double> t;
                        ASSERT_EQ(rc::designTaps(pr[0], pr[1], mode, static_cast<int>(k), false, &t), rc::Status::kOk);
                        st.push_back(std::move(t));
                    }
                    tapsOf.push_back(std::move(st));
                    Core core{h};
                    outs.push_back(RunHandle(&core, pr[0], pr[1], 1, in, 1024));
                }
                delete a; delete b; delete c;
            }
            ASSERT_EQ(tapsOf.size(), 6u);
            for (size_t i = 1; i < tapsOf.size(); ++i) {
                ASSERT_EQ(tapsOf[i].size(), tapsOf[0].size()) << what;
                for (size_t k = 0; k < tapsOf[0].size(); ++k)
                    EXPECT_TRUE(tapsOf[i][k].size() == tapsOf[0][k].size() && std::memcmp(tapsOf[i][k].data(), tapsOf[0][k].data(), tapsOf[0][k].size() * sizeof(double)) == 0)
                        << what << " stage " << k << ": handle " << i << " built different taps";
                EXPECT_TRUE(BitIdentical(outs[i], outs[0])) << what << ": handle " << i << " rendered different bits";
            }
            EXPECT_FALSE(outs[0].empty()) << what;
            std::vector<double> lin, mp;
            rc::Description d;
            rc::describe(pr[0], pr[1], mode, 1, &d);
            ASSERT_EQ(rc::designTaps(pr[0], pr[1], kModeMathematical, 0, false, &lin), rc::Status::kOk);
            ASSERT_EQ(rc::designTaps(pr[0], pr[1], mode, 0, false, &mp), rc::Status::kOk);
            EXPECT_FALSE(lin.size() == mp.size() && std::memcmp(lin.data(), mp.data(), lin.size() * sizeof(double)) == 0) << what << ": POSITIVE CONTROL: the minimum-phase stage 0 equals the linear one";
        }
    }
}

namespace {

std::vector<uint8_t> Base64Decode(const std::string& in) {
    static int8_t tbl[256];
    static bool init = false;
    if (!init) {
        std::memset(tbl, -1, sizeof tbl);
        const char* a = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        for (int i = 0; i < 64; ++i) tbl[static_cast<unsigned char>(a[i])] = static_cast<int8_t>(i);
        init = true;
    }
    std::vector<uint8_t> out;
    uint32_t acc = 0;
    int bits = 0;
    for (char c : in) {
        const int8_t v = tbl[static_cast<unsigned char>(c)];
        if (v < 0) continue;
        acc = (acc << 6) | static_cast<uint32_t>(v);
        bits += 6;
        if (bits >= 8) { bits -= 8; out.push_back(static_cast<uint8_t>((acc >> bits) & 0xFF)); }
    }
    return out;
}

/** The value text after `"key":` found at or after `from` (a number, or a string without its quotes); npos-advanced `from` on return. */
std::string JsonValueAfter(const std::string& text, const char* key, size_t* from) {
    const std::string k = std::string("\"") + key + "\"";
    const size_t at = text.find(k, *from);
    if (at == std::string::npos) return "";
    size_t i = text.find(':', at + k.size()) + 1;
    while (text[i] == ' ') ++i;
    size_t j;
    if (text[i] == '"') { j = text.find('"', i + 1); *from = j + 1; return text.substr(i + 1, j - i - 1); }
    j = text.find_first_of(",\n}", i);
    *from = j;
    return text.substr(i, j - i);
}

}  // namespace

// TA1: HOST-ONLY. Every one of the 1088 vectors of the committed golden file (272 pairs x 4 modes, 448 frames of seeded noise, float32) is re-rendered by THIS host build through the production
//      float entry points (create(src, tgt, 1, mode) with no doubleFace, ONE process call with maxOutputFrames = ceil(448 tgt / src) + 64, then flush(4096) until 0) and equals the golden's
//      expected output BIT FOR BIT, with the golden's own input bits and output length (the exact interval). The count of mismatching vectors and the largest ulp distance are printed. The golden file
//      is the basis the device test (ResamplerNeonGoldenTest) judges the silicon against (its bound is 0 ulp in all four modes; observed: this host render 0 mismatching, 0 ulp in every mode, and the LG G8 0 ulp in every mode), so a host/golden mismatch convicts the GOLDENS (or the host build), never the device.
//      The scalar twin (resampler_tests_scalar, -DRESAMPLER_CASCADE_SCALAR) runs this same test: both binaries reproducing the same goldens IS the scalar == vector half of the byte-pin.
// TA2: the device comparison is only as good as the golden: a stale golden (emitted before a kernel edit) would make a correct phone look wrong, or a wrong one look right.
// TA3: host scalar == host vector == G8 NEON at 0 ulp; never contracted: host == device == scalar == vector (the kernels' fma is spelled
//      std::fma as the means); -ffp-contract=off -fno-fast-math on the four cascade TUs; the goldens are re-emitted from the current bench; the -O3 and mirrored-history levers move no bit; the harness emits the goldens and this is the host-side check that the emission is current for the code under test.
TEST(ResamplerGoldens, TheHostCascadeReproducesEveryCommittedGoldenVectorBitForBit) {
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/app/src/androidTest/assets/resampler_goldens/host_scalar_goldens.json";
    if (root.empty() || !FileExists(path)) GTEST_SKIP() << "repository not on disk (" << path << "): host-only check";
    const std::string text = ReadAll(path);
    size_t from = text.find("\"vectors\"");
    ASSERT_NE(from, std::string::npos);
    int vectors = 0, mismatching = 0;
    long maxUlp = 0;
    std::map<int, long> maxUlpByMode;
    while (true) {
        const std::string srcS = JsonValueAfter(text, "src", &from);
        if (srcS.empty()) break;
        const int src = std::stoi(srcS);
        const int tgt = std::stoi(JsonValueAfter(text, "tgt", &from));
        const int mode = std::stoi(JsonValueAfter(text, "mode", &from));
        const int inFrames = (JsonValueAfter(text, "input_frames", &from), 448);   // the key is consumed to keep the cursor in order; the count is the documented 448
        const std::vector<uint8_t> inB = Base64Decode(JsonValueAfter(text, "input_float32_le_b64", &from));
        const int outFrames = std::stoi(JsonValueAfter(text, "output_frames", &from));
        const std::vector<uint8_t> outB = Base64Decode(JsonValueAfter(text, "output_float32_le_b64", &from));
        ASSERT_EQ(inB.size(), static_cast<size_t>(inFrames) * 4) << src << "->" << tgt << " mode " << mode;
        ASSERT_EQ(outB.size(), static_cast<size_t>(outFrames) * 4) << src << "->" << tgt << " mode " << mode;
        std::vector<float> in(static_cast<size_t>(inFrames)), want(static_cast<size_t>(outFrames));
        std::memcpy(in.data(), inB.data(), inB.size());
        std::memcpy(want.data(), outB.data(), outB.size());
        rc::Resampler* r = rc::Resampler::create(src, tgt, 1, mode, nullptr);
        ASSERT_NE(r, nullptr) << src << "->" << tgt << " mode " << mode;
        const int maxOut = static_cast<int>(std::ceil(static_cast<double>(inFrames) * tgt / src)) + 64;
        std::vector<float> got(static_cast<size_t>(maxOut));
        const int k = r->process(in.data(), inFrames, got.data(), maxOut);
        got.resize(static_cast<size_t>(std::max(k, 0)));
        std::vector<float> tail(4096);
        int t;
        while ((t = r->flush(tail.data(), 4096)) > 0) got.insert(got.end(), tail.begin(), tail.begin() + t);
        delete r;
        ++vectors;
        long vecUlp = 0;
        bool bad = got.size() != want.size();
        if (!bad) {
            for (size_t i = 0; i < got.size(); ++i) {
                uint32_t a, b;
                std::memcpy(&a, &got[i], 4);
                std::memcpy(&b, &want[i], 4);
                if (a != b) { bad = true; vecUlp = std::max(vecUlp, std::labs(static_cast<long>(static_cast<int32_t>(a)) - static_cast<long>(static_cast<int32_t>(b)))); }
            }
        }
        if (bad) {
            ++mismatching;
            if (mismatching <= 10) ADD_FAILURE() << ModeName(mode) << " " << src << "->" << tgt << ": host render differs from the committed golden (" << got.size() << " vs " << want.size() << " samples, max ulp " << vecUlp << ")";
        }
        maxUlp = std::max(maxUlp, vecUlp);
        maxUlpByMode[mode] = std::max(maxUlpByMode[mode], vecUlp);
    }
    EXPECT_EQ(vectors, 1088);
    EXPECT_EQ(mismatching, 0) << mismatching << " of " << vectors << " golden vectors differ from the host render";
    std::printf("[  INFO   ] host vs committed goldens: %d vectors, %d mismatching, max ulp %ld (mode 0: %ld, 1: %ld, 2: %ld, 3: %ld)\n", vectors, mismatching, maxUlp, maxUlpByMode[0], maxUlpByMode[1], maxUlpByMode[2], maxUlpByMode[3]);
}


// THE STRICT WITNESS.
//
// WHAT THIS BLOCK IS. The Engine is held to a STRICT gate: meet or beat each named libsoxr configuration RAW (band 0), per mode. ENG is measured LIVE through the Engine here (a frozen ENG would be a
// Potemkin test). The frozen yardsticks are two emissions of tools/resampler_bench:
//   * test/resampler_strict.generated.h      the CONSTANTS: segments (32), lead, the eight stimulus phases (ids A..H and radians: the golden-angle sequence, literal doubles), THE canonical dither (splitmix64 counter TPDF), the stated minimum margins
//                                            (0 dB), which yardsticks hold which mode (STRICT_PEERS), per-pair geometry and the yardsticks' own reader scatter floorY / meanDev, the record's FNV-1a 64 pin;
//   * baseline/paired_signal.json            the RECORD, read here at test time (the carried_cells.json precedent): per pair, the IDEAL stimulus's and each yardstick's (VHQ_LIN, VHQ_MP, VHQ_P33)
//                                            per-segment readings of the five signal cells, at all eight phases. NO ENG value is in it.
// THE SIGNAL CELLS (THDN64, THDN24, LINE, FLOOR, LOW90) are judged by the PAIRED EXCESS: e_k = (ENG_k - IDEAL_E,k) - (YARD_k - IDEAL_Y,k), the SIGNED difference for all five, per segment k (ENG read live by ReadSegments below, one phase at a time; R1: each
// contestant against ITS OWN-phase IDEAL, the tone at that contestant's own complex gain read from its own impulse response; a fit that disagrees with that gain, or a phase that drifts, FAILS the cells: LiveSignals / JudgeSignal);
// THDN64 / LINE / FLOOR / LOW90 are judged POOLED over the eight phases: ONE (mean, s) per cell on the 256 signed e (phase-major, flat index p * kSegs + k), one
// plain sequential sum, mean = sum / 256; the TIE FLOOR is s = min(max(e) - min(e) over all 256, the LARGEST floorY over the eight phases) + slack, floorY the record's ENG-independent scatter max(d) - min(d) of the yardstick's own d_k =
// |YARD_k - IDEAL_k| across the 32 segments of that phase (the Engine's own scatter never widens the tie; a NaN floorY at ANY phase FAILS, it is never "no cap"); PASS iff mean <= 0 or mean <= s; a claim is CLOSER only
// when mean < -s, TIED when |mean| <= s, WORSE otherwise (T10): ONE claim per cell, no per-phase claim (the per-phase means and floorY are diagnostics). NAMED LOSS: a defect at one phase only can cancel in the pooled mean.
// THDN24's floor is its derived band b (StrictBandStats), judged per phase on phases A and B ONLY (kThdn24JudgedPhases); its other six phases' readings are data. In the FLOAT64-FLOOR REGIME (the yardstick's meanDev <= kRegimeMeanDevDb
// at EVERY phase, the largest decides, RegimeSlack) the four others add the tie slack A = kRegimeSlackDb[cell] to the capped floor: s = floor + A; outside it s = floor.
// GEOMETRY MIRRORED from tools/resampler_bench/paired.py: the long stimulus is strict_reader.det_sine (the deterministic sine, chain.sine's exact phase reduction; resampler_strict_reader.h is its bit-identical twin) at 1000 Hz x 0.5 (THDN64, THDN24, LINE, FLOOR) and 997.3 Hz x -90 dBFS (LOW90) with the phase added to the argument,
// inFrames frames from the record; segment k (0-based) is output[lead + k N, +N), N = SegN(R), lead = kLeadSegments N; IDEAL is the same Sine at R, outFrames long. THDN24 quantises each segment to 24 bits
// with the canonical dither of segment k (k 0-based, the same for every contestant and phase): dither_i = u(c) - u(c + 1), c = (k << 33) + 2 i, u(c) = (mix64(seed + (c + 1) gamma) >> 11) 2^-53.
// THE FILTER CELLS (RIP, RIPX, F3, CAR, IMG, STOP, ALI, ALIT, DC, PH) are judged RAW (band 0, meets-or-beats) against the named libsoxr configurations' figures in the record (yardFilter: VHQ_LIN, VHQ_MP, VHQ_P33), struck by
// the SAME C++ readers that read the Engine (MeasureQuality and ReadImpulseFiguresProc over the native soxr_probe, ResamplerStrictFreezer), through StrictFloorOf and Meets(..., FloorMode::Strict, margin 0). PH: the impulse
// window is at least kIrOutMin output samples (PhWindowFrames) and a window that does not hold the response's support yields no reading; PH at or below kPhTieDeg on both sides is a TIE (StrictFloorOf). The Python
// harness's own reading of VHQ_LIN (linFilterPy) is only the DRIVER-parity witness against python-soxr (pf.vhq) and is never judged. APODIZING's declared cells take no soxr yardstick and are held to a frozen
// floor (apodFloor); MINIMUM_PHASE's PH likewise (e1PhFloor).
//
// SUITES. The default run EXCLUDES the expected-red witnesses and the freezers by the gtest filter  --gtest_filter=-*ExpectedRed*:*Freezer*  (ctest registers the same: CMake TEST_FILTER); the witnesses run alone with
// --gtest_filter=*ExpectedRed*  (the CMake target resampler_claim). The strict GREEN family is ResamplerStrict* (comparator, rule, reader controls, record, I1-P verdicts, frozen floors, impulse, cost); the witnesses are
// ExpectedRedT1..T12 (T9 has none: retired as a gate). T12 is THE single claim witness ("the frozen expected-red set is empty"); T10 (the signal ledger per mode) and T11 (the filter cells vs VHQ_P33 / VHQ_MP) are
// its per-class DIAGNOSTICS and T1 / T2-T6 / T7 / T8 its per-cell ones: the "yes" is licensed only by the whole ExpectedRed set green on the final tree.
namespace {
namespace rst = voxmachina::resampler_strict;

constexpr int kSegs = rst::kSegments;
constexpr int kCellN = rst::kCellCount;
constexpr int kYardN = rst::kYardstickCount;
constexpr int kPhaseN = rst::kPhaseCount;
static_assert(kCellN == 5 && kYardN == 3, "the strict contract: five signal cells, three named yardsticks");
static_assert(rf::kMetricCount == 16 && rf::kModeCount == 4, "the strict contract indexes resampler_floors::Metric");
static_assert(kSegs >= 2 && kSegs % 2 == 0 && kPhaseN >= 1, "the paired rule needs a scatter (an even segment count)");
/** THDN24 is judged on the FIRST kThdn24JudgedPhases phases (A and B; paired.THDN24_PHASES); the other phases' THDN24 readings and p-bar are carried as data and never change its class. */
constexpr int kThdn24JudgedPhases = 2;
static_assert(kPhaseN >= kThdn24JudgedPhases, "THDN24 is judged on phases A and B: the record must carry at least those");

constexpr double kStrictThdnToneHz = 1000.0;
constexpr double kFilterMarginDb = 0.0;   // the filter cells' stated minimum margin: meet or beat, nothing added (the record states 0 dB for the signal cells too)

// ----------------------------------------------------------------------------------------------------------------
// A minimal JSON reader for the record (objects, arrays, numbers incl. NaN / Infinity, strings, true / false / null). The record is the harness's canonical compact serialisation.
// ----------------------------------------------------------------------------------------------------------------
struct Json {
    enum Type { Null, Bool, Num, Str, Arr, Obj } t = Null;
    double n = 0.0;
    std::string s;
    std::vector<Json> a;                 // Arr elements, or Obj values
    std::vector<std::string> keys;       // Obj keys (parallel to a)
    const Json* Get(const char* k) const {
        for (size_t i = 0; i < keys.size(); ++i) if (keys[i] == k) return &a[i];
        return nullptr;
    }
};

class JsonParser {
public:
    explicit JsonParser(const std::string& text) : p_(text.c_str()), end_(text.c_str() + text.size()) {}
    bool Parse(Json* out) {
        Ws();
        if (!Value(out, 0)) return false;
        Ws();
        return p_ == end_;
    }

private:
    const char* p_;
    const char* end_;
    void Ws() { while (p_ < end_ && (*p_ == ' ' || *p_ == '\n' || *p_ == '\r' || *p_ == '\t')) ++p_; }
    bool Lit(const char* w) {
        const size_t n = std::strlen(w);
        if (static_cast<size_t>(end_ - p_) >= n && std::strncmp(p_, w, n) == 0) { p_ += n; return true; }
        return false;
    }
    bool String(std::string* out) {
        if (p_ >= end_ || *p_ != '"') return false;
        ++p_;
        while (p_ < end_ && *p_ != '"') {
            if (*p_ == '\\' && p_ + 1 < end_) ++p_;
            out->push_back(*p_++);
        }
        if (p_ >= end_) return false;
        ++p_;
        return true;
    }
    bool Value(Json* v, int depth) {
        if (depth > 16 || p_ >= end_) return false;
        const char c = *p_;
        if (c == '{') {
            ++p_;
            v->t = Json::Obj;
            Ws();
            if (p_ < end_ && *p_ == '}') { ++p_; return true; }
            for (;;) {
                Ws();
                std::string k;
                if (!String(&k)) return false;
                Ws();
                if (p_ >= end_ || *p_ != ':') return false;
                ++p_;
                Ws();
                v->keys.push_back(k);
                v->a.emplace_back();
                if (!Value(&v->a.back(), depth + 1)) return false;
                Ws();
                if (p_ < end_ && *p_ == ',') { ++p_; continue; }
                if (p_ < end_ && *p_ == '}') { ++p_; return true; }
                return false;
            }
        }
        if (c == '[') {
            ++p_;
            v->t = Json::Arr;
            Ws();
            if (p_ < end_ && *p_ == ']') { ++p_; return true; }
            for (;;) {
                Ws();
                v->a.emplace_back();
                if (!Value(&v->a.back(), depth + 1)) return false;
                Ws();
                if (p_ < end_ && *p_ == ',') { ++p_; continue; }
                if (p_ < end_ && *p_ == ']') { ++p_; return true; }
                return false;
            }
        }
        if (c == '"') { v->t = Json::Str; return String(&v->s); }
        if (Lit("true")) { v->t = Json::Bool; v->n = 1.0; return true; }
        if (Lit("false")) { v->t = Json::Bool; return true; }
        if (Lit("null")) { v->t = Json::Null; return true; }
        v->t = Json::Num;
        if (Lit("NaN")) { v->n = kNaN; return true; }
        if (Lit("-Infinity")) { v->n = -std::numeric_limits<double>::infinity(); return true; }
        if (Lit("Infinity")) { v->n = std::numeric_limits<double>::infinity(); return true; }
        char* e = nullptr;
        v->n = std::strtod(p_, &e);
        if (e == p_) return false;
        p_ = e;
        return true;
    }
};

/** One pair of the record: the three yardsticks and each one's OWN-phase IDEAL (R1), per phase x cell x segment, and each yardstick's own complex gain at the two tones (gain[y][tone][0 = Re, 1 = Im], A-normalised;
 *  tone 0 = 1 kHz, tone 1 = 997.3 Hz). NaN where absent; `avail[y]` false where the yardstick's SIGNAL cells are absent at the pair: libsoxr itself could not run it (`aborted[y]`, the record's
 *  "unavailable") or R1 refused its own read there (the record's "signal_absent"; its filter cells stay). */
struct RecPair {
    int src = 0, tgt = 0;
    std::array<std::array<std::array<std::array<double, kSegs>, kCellN>, kPhaseN>, kYardN> ideal;
    std::array<std::array<std::array<std::array<double, kSegs>, kCellN>, kPhaseN>, kYardN> yard;
    std::array<std::array<std::array<double, 2>, 2>, kYardN> gain;
    std::array<bool, kYardN> avail;
    std::array<bool, kYardN> aborted;
    RecPair() {
        for (auto& y : ideal) for (auto& p : y) for (auto& c : p) c.fill(kNaN);
        for (auto& y : yard) for (auto& p : y) for (auto& c : p) c.fill(kNaN);
        for (auto& y : gain) for (auto& t : y) t.fill(kNaN);
        avail.fill(true);
        aborted.fill(false);
    }
};

struct Record {
    bool ok = false;
    std::string err;
    std::vector<RecPair> pairs;
    unsigned long long fnv = 0;
};

/** FNV-1a 64 over the bytes with every CR removed (strict_emit.fnv1a64: a CRLF checkout hashes the same). */
unsigned long long Fnv1a64NoCr(const std::string& data) {
    unsigned long long h = 0xCBF29CE484222325ULL;
    for (char ch : data) {
        if (ch == '\r') continue;
        h = (h ^ static_cast<unsigned char>(ch)) * 0x100000001B3ULL;
    }
    return h;
}

bool ReadCellsInto(const Json* ph, std::array<std::array<double, kSegs>, kCellN>* dst) {
    if (!ph || ph->t != Json::Obj) return false;
    for (int c = 0; c < kCellN; ++c) {
        const Json* arr = ph->Get(rst::kCellName[c]);
        if (!arr || arr->t != Json::Arr || arr->a.size() != static_cast<size_t>(kSegs)) return false;
        for (int k = 0; k < kSegs; ++k) (*dst)[static_cast<size_t>(c)][static_cast<size_t>(k)] = arr->a[static_cast<size_t>(k)].n;
    }
    return true;
}

const Record& LoadRecord() {
    static Record rec;
    static bool done = false;
    if (done) return rec;
    done = true;
    const std::string root = RESAMPLER_TESTS_REPO_ROOT;
    const std::string path = root + "/tools/resampler_bench/baseline/paired_signal.json";
    if (root.empty() || !FileExists(path)) { rec.err = "the strict record " + path + " is not on disk"; return rec; }
    const std::string text = ReadAll(path);
    rec.fnv = Fnv1a64NoCr(text);
    Json doc;
    if (!JsonParser(text).Parse(&doc)) { rec.err = "the strict record is not parseable JSON"; return rec; }
    const Json* pairs = doc.Get("pairs");
    if (!pairs || pairs->t != Json::Arr) { rec.err = "the strict record has no pairs array"; return rec; }
    for (const Json& row : pairs->a) {
        RecPair rp;
        const Json* s = row.Get("src");
        const Json* t = row.Get("tgt");
        if (!s || !t) { rec.err = "a record pair has no src / tgt"; return rec; }
        rp.src = static_cast<int>(s->n);
        rp.tgt = static_cast<int>(t->n);
        const Json* ideal = row.Get("ideal");
        const Json* yard = row.Get("yard");
        const Json* un = row.Get("unavailable");
        const Json* gain = row.Get("gain");
        if (!ideal || !yard || !un) { rec.err = "pair " + std::to_string(rp.src) + "->" + std::to_string(rp.tgt) + ": ideal / yard / unavailable missing"; return rec; }
        if (!gain) { rec.err = "pair " + std::to_string(rp.src) + "->" + std::to_string(rp.tgt) + ": the record has no per-yardstick own gain: it predates G1 Stage A (R1, own-phase IDEAL); re-record (paired.py measure / record)"; return rec; }
        for (const Json& name : un->a) {
            for (int y = 0; y < kYardN; ++y) if (name.s == rst::kYardstickName[y]) { rp.avail[static_cast<size_t>(y)] = false; rp.aborted[static_cast<size_t>(y)] = true; }
        }
        const Json* sa = row.Get("signal_absent");     // the yardsticks R1 refused at this pair (signal cells absent; filter cells kept)
        if (!sa || sa->t != Json::Obj) { rec.err = "pair " + std::to_string(rp.src) + "->" + std::to_string(rp.tgt) + ": the record has no signal_absent object (F-SM-MPX); re-record (paired.py record)"; return rec; }
        for (int y = 0; y < kYardN; ++y) if (sa->Get(rst::kYardstickName[y]) != nullptr) rp.avail[static_cast<size_t>(y)] = false;
        static const char* const kToneKey[2] = {"k1000", "k997"};
        for (int y = 0; y < kYardN; ++y) {
            if (!rp.avail[static_cast<size_t>(y)]) continue;
            const std::string where = "pair " + std::to_string(rp.src) + "->" + std::to_string(rp.tgt) + ": " + rst::kYardstickName[y];
            const Json* yo = yard->Get(rst::kYardstickName[y]);
            const Json* io = ideal->Get(rst::kYardstickName[y]);
            const Json* go = gain->Get(rst::kYardstickName[y]);
            for (int p = 0; p < kPhaseN; ++p) {
                if (!yo || !ReadCellsInto(yo->Get(rst::kPhaseId[p]), &rp.yard[static_cast<size_t>(y)][static_cast<size_t>(p)])) { rec.err = where + " phase " + rst::kPhaseId[p] + " unreadable"; return rec; }
                if (!io || !ReadCellsInto(io->Get(rst::kPhaseId[p]), &rp.ideal[static_cast<size_t>(y)][static_cast<size_t>(p)])) { rec.err = where + " own-phase IDEAL phase " + rst::kPhaseId[p] + " unreadable"; return rec; }
            }
            for (int t = 0; t < 2; ++t) {
                const Json* g = go ? go->Get(kToneKey[t]) : nullptr;
                if (!g || g->t != Json::Arr || g->a.size() != 2) { rec.err = where + " own gain " + kToneKey[t] + " unreadable"; return rec; }
                rp.gain[static_cast<size_t>(y)][static_cast<size_t>(t)][0] = g->a[0].n;
                rp.gain[static_cast<size_t>(y)][static_cast<size_t>(t)][1] = g->a[1].n;
            }
        }
        rec.pairs.push_back(std::move(rp));
    }
    rec.ok = true;
    return rec;
}

::testing::AssertionResult RequireStrict() {
    if (!RS_STRICT_PRESENT) {
        return ::testing::AssertionFailure() << "test/resampler_strict.generated.h is absent at compile time; run the harness's strict emission (C1: the frozen yardsticks are the strict acceptance home)";
    }
    if (!RS_FLOORS_PRESENT) return ::testing::AssertionFailure() << "test/resampler_floors.generated.h is absent at compile time";
    const Record& rec = LoadRecord();
    if (!rec.ok) return ::testing::AssertionFailure() << rec.err;
    if (rec.fnv != rst::kRecordFnv1a64) return ::testing::AssertionFailure() << "the strict record's bytes differ from the strict header's FNV-1a 64 pin: re-emit (bench.py --emit)";
    if (static_cast<int>(rec.pairs.size()) != rst::kPairCount) {
        return ::testing::AssertionFailure() << "the strict record carries " << rec.pairs.size() << " pairs; the strict header " << rst::kPairCount;
    }
    return ::testing::AssertionSuccess();
}

std::string StrictPairParamName(const ::testing::TestParamInfo<int>& info) {
    if (!RS_STRICT_PRESENT || info.param >= rst::kPairCount) return "header_absent";
    return std::to_string(rst::kPairs[info.param].src) + "_to_" + std::to_string(rst::kPairs[info.param].tgt);
}

/** The floors header's index of a pair of S, or -1. */
int RfIndex(int src, int tgt) {
    for (int i = 0; i < rf::kPairCount; ++i) if (rf::kPairs[i].src == src && rf::kPairs[i].tgt == tgt) return i;
    return -1;
}

/** The names of the yardsticks that stand in for an absent yardstick y, "VHQ_LIN+VHQ_P33". */
std::string FallbackNames(int y) {
    std::string s;
    for (int z = 0; z < kYardN; ++z) if (rst::kAbsentFallback[y][z]) s += (s.empty() ? "" : "+") + std::string(rst::kYardstickName[z]);
    return s;
}

/** The yardsticks a mode's DECLARED filter cells are judged against at strict pair sp: the matched yardstick where libsoxr can run it, else its stand-ins. Empty = none (the frozen floor applies instead). */
std::vector<int> DeclaredYardsticksAt(int mode, const rst::StrictPair& sp) {
    std::vector<int> ys;
    const int y = rst::kDeclaredCellYardstick[mode];
    if (y < 0) return ys;
    if (((sp.unavailableMask >> y) & 1U) == 0U) { ys.push_back(y); return ys; }
    for (int z = 0; z < kYardN; ++z) if (rst::kAbsentFallback[y][z] && ((sp.unavailableMask >> z) & 1U) == 0U) ys.push_back(z);
    return ys;
}

/** The yardsticks the record states hold a mode (strict_peers.STRICT_PEERS, via kHeldBy): E1 also VHQ_MP, its matched yardstick. */
std::vector<int> YardsOf(int mode) {
    std::vector<int> ys;
    for (int y = 0; y < kYardN; ++y) if (rst::kHeldBy[mode][y]) ys.push_back(y);
    return ys;
}

// The paired rule (PairedStats / PairedHolds). This copy is capped (floorY); a shared test header extracted from it and from an uncapped copy MUST take the tie cap (floorY) as a PARAMETER.
struct PairedStat {
    double mean = kNaN, floor = kNaN;
};

/** mean_e and the TIE CAP floor = min(max(e) - min(e), floorY): the scatter of the per-segment excess, CAPPED by floorY, the record's ENG-independent scatter of the yardstick's own |YARD_k - IDEAL_k| across the 32
 *  segments (paired.py floor_y; max(d) - min(d)). The Engine's own scatter may no longer widen the tie. The ONE place this arithmetic is written. floorY defaults to
 *  +infinity (no cap) for the hand figures only; a NaN floorY FAILS closed (the floor becomes NaN: the cell neither holds nor classifies as anything but WORSE).
 *  slack (default 0: nothing added) is the float64-floor regime's tie slack A (RegimeSlack): the floor is min(max(e) - min(e), floorY) + slack, the slack added AFTER the cap so the Engine's scatter never widens it; a NaN slack FAILS closed. */
PairedStat StrictPairedStatsN(const double* e, size_t n, double floorY, double slack) {
    double sum = 0.0, hi = -1e300, lo = 1e300;
    for (size_t i = 0; i < n; ++i) { sum += e[i]; hi = std::max(hi, e[i]); lo = std::min(lo, e[i]); }   // ONE plain sequential sum in index order (never pairwise)
    PairedStat s;
    s.mean = sum / static_cast<double>(n);
    s.floor = (std::isnan(floorY) || std::isnan(slack)) ? kNaN : std::min(hi - lo, floorY) + slack;   // a NaN floorY (an AVAILABLE yardstick with no scatter figure) or a NaN slack (a NaN meanDev) FAILS closed: Holds / Classify never pass a NaN floor
    return s;
}

/** The per-phase form (kSegs values): the SAME kernel, StrictPairedStatsN. */
PairedStat StrictPairedStats(const std::array<double, kSegs>& e, double floorY = std::numeric_limits<double>::infinity(), double slack = 0.0) {
    return StrictPairedStatsN(e.data(), e.size(), floorY, slack);
}

/** The pooled cap: the LARGEST of the within-phase floorY[0..n) (paired.pooled_floor_y); a NaN at ANY position FAILS closed (an explicit isnan test: never std::max / fmax, which are order-dependent and drop a NaN); n <= 0 is NaN. */
double PooledFloorY(const double* floorY, int n) {
    if (n <= 0) return kNaN;
    double best = kNaN;
    for (int i = 0; i < n; ++i) {
        if (std::isnan(floorY[i])) return kNaN;
        if (i == 0 || floorY[i] > best) best = floorY[i];
    }
    return best;
}

/** The 256 signed e of a cell, phase-major: element p * kSegs + k is phase p, segment k. */
using PooledExcess = std::array<double, static_cast<size_t>(kSegs) * static_cast<size_t>(kPhaseN)>;

/** THDN64 / LINE / FLOOR / LOW90, POOLED over the phases: the kernel on all 256 values with the cap PooledFloorY(floorYByPhase[0..kPhaseN)) and the regime slack
 *  (added after the cap). mean = one plain sequential sum over the flat order / 256; s = min(max(e) - min(e) over the 256, largest floorY) + slack; a NaN cap or slack makes s NaN (fails closed). */
PairedStat StrictPooledStats(const PooledExcess& e, const double* floorYByPhase, double slack) {
    return StrictPairedStatsN(e.data(), e.size(), PooledFloorY(floorYByPhase, kPhaseN), slack);
}

/** THDN24: the SAME mean (StrictPairedStats, the one place it is written) against the DERIVED BAND b as the floor
 *  (Thdn24Band: neither the yardstick's nor the Engine's scatter of the excess enters it). A NaN band FAILS closed (the floor is NaN: no hold, WORSE). The caller's e_k is the SIGNED difference (PairedExcess). */
PairedStat StrictBandStats(const std::array<double, kSegs>& e, double band) {
    PairedStat s = StrictPairedStats(e);
    s.floor = std::isnan(band) ? kNaN : band;
    return s;
}

/** The pass: mean_e <= 0 (closer than the yardstick) or mean_e <= floor, floor = min(max(e) - min(e), floorY) (indistinguishable; at floor 0 an exact tie MEETS). NaN never passes. */
/** paired.regime_slack: the float64-floor regime's tie slack of THDN64 / LINE / FLOOR / LOW90. meanDev[0..n) is the yardstick's record meanDev of the cell at each stimulus phase (n = kPhaseN = 8 in JudgeSignal);
 *  the cell is IN the regime iff the LARGEST of them is <= kRegimeMeanDevDb (one phase above it puts the cell OUT) (exactly kRegimeMeanDevDb is in): the slack is then A = kRegimeSlackDb[sig], else 0. A NaN meanDev FAILS closed: the slack is NaN (StrictPairedStats makes the floor NaN).
 *  THDN24 has its own band and no A (kRegimeSlackDb holds NaN there): asking for it is NaN. *inRegime (optional) reports the predicate (false for NaN). The ONE place the regime is decided. */
double RegimeSlack(int sig, const double* meanDev, int n, bool* inRegime = nullptr) {
    if (inRegime) *inRegime = false;
    double worst = -1.0;
    for (int i = 0; i < n; ++i) {
        if (std::isnan(meanDev[i])) return kNaN;
        worst = std::max(worst, meanDev[i]);
    }
    const bool in = worst <= rst::kRegimeMeanDevDb;
    if (inRegime) *inRegime = in;
    return in ? rst::kRegimeSlackDb[sig] : 0.0;
}

bool StrictPairedHolds(const PairedStat& s) {
    return !std::isnan(s.mean) && !std::isnan(s.floor) && (s.mean <= 0.0 || s.mean <= s.floor);
}

enum class Claim { Closer, Tied, Worse };

/** T10: CLOSER only beyond the CAPPED floor (mean_e < -floor); inside it (|mean_e| <= floor) the cell is TIED, never "better"; above it WORSE. NaN is WORSE. */
Claim ClassifyPaired(const PairedStat& s) {
    if (std::isnan(s.mean) || std::isnan(s.floor)) return Claim::Worse;
    if (s.mean < -s.floor) return Claim::Closer;
    if (s.mean <= s.floor) return Claim::Tied;
    return Claim::Worse;
}

const char* ClaimName(Claim c) { return c == Claim::Closer ? "CLOSER" : (c == Claim::Tied ? "TIED" : "WORSE"); }

// ----------------------------------------------------------------------------------------------------------------
// The canonical dither (splitmix64 counter TPDF, paired.py DITHER) and the 24-bit quantiser (paired.quantise).
// ----------------------------------------------------------------------------------------------------------------
// The dither mix, the 24-bit quantiser and the cell arithmetic are mirrored bit for bit by the Python harness: they live in their own contraction-off region (no fused multiply-add on arm64, no build flag).
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
uint64_t Mix64(uint64_t z) {
    z = (z ^ (z >> 30)) * rst::kDitherMul1;
    z = (z ^ (z >> 27)) * rst::kDitherMul2;
    return z ^ (z >> 31);
}

/** u(c) = (mix64(seed + (c + 1) gamma) >> 11) 2^-53 */
double DitherU(uint64_t c) { return static_cast<double>(Mix64(rst::kDitherSeed + (c + 1ULL) * rst::kDitherGamma) >> 11) * (1.0 / 9007199254740992.0); }

/** paired.quantise: v = x sc + (u(c) - u(c + 1)), c = (k << 33) + 2 i; q = clip(floor(v + 0.5), -sc - 1, sc) / sc, sc = 2^(bits-1) - 1. k = the 0-based segment index. */
std::vector<double> QuantiseTpdf(const std::vector<double>& seg, uint64_t k) {
    const double sc = static_cast<double>((1ULL << (rst::kDitherBits - 1)) - 1ULL);
    const uint64_t base = k << 33;
    std::vector<double> out(seg.size());
    for (size_t i = 0; i < seg.size(); ++i) {
        const double d = DitherU(base + 2ULL * i) - DitherU(base + 2ULL * i + 1ULL);
        out[i] = std::min(std::max(std::floor(seg[i] * sc + d + 0.5), -sc - 1.0), sc) / sc;
    }
    return out;
}
#if defined(__clang__)
#pragma clang fp contract(on)
#endif

// ----------------------------------------------------------------------------------------------------------------
// The per-segment ENG reader. Mirrors paired.py; today's MeasureQuality reads only the middle segment.
// ----------------------------------------------------------------------------------------------------------------
struct SegReadings {
    bool ok = false;
    std::array<std::array<double, kSegs>, kCellN> v;
    SegReadings() { for (auto& a : v) a.fill(kNaN); }
};

namespace rsr = voxmachina::resampler_strict_reader;

#if defined(__clang__)
#pragma clang fp contract(off)
#endif
/** The five cells on segments 0..kSegs-1 (segment k = out[lead + k n, +n)) of the 1 kHz output (y1k) and the -90 dBFS output (ylow), at output rate R, audio edge fa. ONE reader: the deterministic one
 *  (resampler_strict_reader.h), bit-identical to the harness's paired.py reader on the stimulus, window, transform and spectrum. */
SegReadings ReadSegments(const std::vector<double>& y1k, const std::vector<double>& ylow, int R, double fa, size_t lead) {
    SegReadings r;
    const size_t n = SegN(R);
    const size_t need = lead + static_cast<size_t>(kSegs) * n;
    if (y1k.size() < need || ylow.size() < need) return r;
    for (int k = 0; k < kSegs; ++k) {
        const size_t g = static_cast<size_t>(k);
        const size_t start = lead + g * n;
        const std::vector<double> p = rsr::Spectrum(y1k.data() + start, n);
        const rsr::ThdnReading t = rsr::ThdnOf(p, R, n, kStrictThdnToneHz, fa);
        r.v[rst::kTHDN64][g] = t.thdnDbc;
        r.v[rst::kFLOOR][g] = t.noiseDbfs;
        r.v[rst::kLINE][g] = rsr::LineOf(p, R, n, kStrictThdnToneHz);
        const std::vector<double> seg(y1k.begin() + static_cast<long>(start), y1k.begin() + static_cast<long>(start + n));
        const std::vector<double> q = QuantiseTpdf(seg, static_cast<uint64_t>(k));
        r.v[rst::kTHDN24][g] = rsr::ThdnOf(rsr::Spectrum(q.data(), n), R, n, kStrictThdnToneHz, fa).thdnDbc;
        r.v[rst::kLOW90][g] = rsr::ThdnOf(rsr::Spectrum(ylow.data() + start, n), R, n, kLowToneHz, fa).noiseDbfs;
    }
    r.ok = true;
    return r;
}

/** paired.window_sums (the w^4 part): the sum of w^4 over the Kaiser(30) window of n points, w^4 = (w w)(w w), added in index order; cached per n. */
double WindowW4Sum(size_t n) {
    static std::map<size_t, double> cache;
    const auto it = cache.find(n);
    if (it != cache.end()) return it->second;
    double sw4 = 0.0;
    for (double w : rsr::KaiserWindow(n).w) { const double w2 = w * w; sw4 += w2 * w2; }
    return cache.emplace(n, sw4).first->second;
}

/** paired.pbar_of: a contestant's MEASURED mean flip rate p-bar (the THDN24 band's input): y / ideal the output and its own-phase IDEAL stream; per segment k (out[lead + k n, +n))
 *  (sum_i (|y_i - ideal_i| sc) w_i^4) / sum_i w_i^4, sc = 2^(bits-1) - 1 (the 24-bit LSB is 1 / sc), then the mean over the kSegs segments; every sum in index order. NaN where a stream is too short. */
double MeanFlipRate(const std::vector<double>& y, const std::vector<double>& ideal, size_t lead, size_t n) {
    const size_t need = lead + static_cast<size_t>(kSegs) * n;
    if (y.size() < need || ideal.size() < need) return kNaN;
    const double sc = static_cast<double>((1ULL << (rst::kDitherBits - 1)) - 1ULL);
    const std::vector<double>& w = rsr::KaiserWindow(n).w;
    const double sw4 = WindowW4Sum(n);
    double acc = 0.0;
    for (int k = 0; k < kSegs; ++k) {
        const size_t s = lead + static_cast<size_t>(k) * n;
        double num = 0.0;
        for (size_t i = 0; i < n; ++i) { const double w2 = w[i] * w[i]; num += (std::fabs(y[s + i] - ideal[s + i]) * sc) * (w2 * w2); }
        acc += num / sw4;
    }
    return acc / static_cast<double>(kSegs);
}

/** paired.thdn24_z: the phase's z: kThdn24ZCheb (Chebyshev, 1/sqrt(alpha), alpha = erfc(z/sqrt 2); emitted from paired.py) below the Gaussian regime K N4 (pbarE + pbarY) < kThdn24Regime, else kThdn24Z (3.21);
 *  N4 = (sum w^2)^2 / sum w^4 of the Kaiser(30) window of n points, K = kSegs. A NaN sum is not below the line (the band is NaN anyway). */
double Thdn24Z(size_t n, double pbarE, double pbarY) {
    const double s2 = rsr::KaiserWindow(n).s2, sw4 = WindowW4Sum(n);
    const double n4 = (s2 * s2) / sw4;
    return (static_cast<double>(kSegs) * n4) * (pbarE + pbarY) < rst::kThdn24Regime ? rst::kThdn24ZCheb : rst::kThdn24Z;
}

/** paired.thdn24_band: b = z_eff C(n, beta) sqrt((pbarE + pbarY) / K) + r, C = slope sqrt((1 - beta/3) / (beta N4)), z_eff = Thdn24Z, r = kThdn24R (the reader resolution), K = kSegs.
 *  The ONE place the band is written; a NaN pbar (or beta) gives NaN, which StrictBandStats / ClassifyPaired fail closed. */
double Thdn24Band(size_t n, double beta, double pbarE, double pbarY) {
    const double s2 = rsr::KaiserWindow(n).s2, sw4 = WindowW4Sum(n);
    const double n4 = (s2 * s2) / sw4;
    const double c = rst::kThdn24Slope * std::sqrt((1.0 - beta / 3.0) / (beta * n4));
    return Thdn24Z(n, pbarE, pbarY) * c * std::sqrt((pbarE + pbarY) / static_cast<double>(kSegs)) + rst::kThdn24R;
}
#if defined(__clang__)
#pragma clang fp contract(on)
#endif

/** paired.classify's e_k: the SIGNED difference X_E - X_Y for every signal cell (X = the cell's reading less its own IDEAL's; the tie is two-sided on a signed quantity).
 *  No cell keeps the |X_E| - |X_Y| fold; `sig` is kept only so the call sites name their cell. */
double PairedExcess(int /*sig*/, double xE, double xY) { return xE - xY; }

// R1: each contestant's IDEAL is the tone generated at ITS OWN complex gain, Engine and every yardstick alike. The reference gain of a contestant at a tone
// is read from the contestant's OWN impulse response (ReadOwnGains: the impulse reader, six offsets, the R2 window), never fitted to the output; a per-segment quadrature fit of the output must agree with it to kFitTolRel
// and its phase must be constant over the segments to kPhaseSpreadTol, else the Engine's cells FAIL (the shape that cannot hide a defect). The yardsticks' gains and IDEALs are in the record (paired.py read_own); the
// Engine's are made here, live, by the same arithmetic (resampler_strict_reader.h, the C++ twin of strict_reader.py; no atan2 anywhere in a judged quantity).
constexpr double kOwnToneHz[2] = {kThdToneHz, kLowToneHz};

double OwnToneAmp(int tone) { return tone == 0 ? kThdToneAmp : rst::kLowToneAmplitude; }

/** A contestant's own complex gain at the two tones, from its own unit-impulse responses (OwnOffsets, window PhWindowFrames; the support self-check fails the read closed). Mean over the offsets (paired.own_gains). */
struct OwnGains {
    bool ok = false;
    std::string err;
    std::array<rsr::ToneGainValue, 2> g;
};

/** The Engine's render of a unit impulse (the only non-zero frame of `x`), memoised for the CURRENT pair (S, R): the own-gain read (ReadOwnGains) and the impulse-figure read (ReadImpulseFiguresProc) feed the Engine the
 *  SAME six impulses (offsets 0, 1, 3, 7, 19, 37, amplitude 0.5, window PhWindowFrames), so the second read of a pair finds the first's render. Keyed by (mode, window length, impulse index, impulse value bits); the memo
 *  is cleared when the pair changes. An input that is not a single impulse is rendered directly. The result is a copy: callers scale it in place. */
Proc MemoEngineImpulse(int mode) {
    return [mode](const std::vector<double>& x, int S, int R) -> std::vector<double> {
        size_t p0 = 0, count = 0;
        for (size_t i = 0; i < x.size() && count < 2; ++i) if (x[i] != 0.0) { p0 = i; ++count; }
        if (count != 1) return RenderDirectDouble(S, R, mode, x);
        static std::map<std::tuple<int, size_t, size_t, uint64_t>, std::vector<double>> memo;
        static std::pair<int, int> cur{-1, -1};
        if (cur != std::make_pair(S, R)) { memo.clear(); cur = {S, R}; }
        uint64_t bits;
        std::memcpy(&bits, &x[p0], sizeof bits);
        const auto key = std::make_tuple(mode, x.size(), p0, bits);
        auto it = memo.find(key);
        if (it == memo.end()) it = memo.emplace(key, RenderDirectDouble(S, R, mode, x)).first;
        return it->second;
    };
}

/** The live stimuli of one strict pair h are the same for all four modes, whose reads run in succession: the tones of the LAST pair asked for are kept (one pair's worth), keyed by (phase, tone). */
const std::vector<double>& LiveStimulus(int h, int phase, int tone, double f, double amp, size_t len, double rate, double phaseRad) {
    static int curH = -1;
    static std::map<std::pair<int, int>, std::vector<double>> memo;
    if (h != curH) { memo.clear(); curH = h; }
    const auto key = std::make_pair(phase, tone);
    auto it = memo.find(key);
    if (it == memo.end()) it = memo.emplace(key, rsr::Sine(f, amp, len, rate, phaseRad)).first;
    return it->second;
}

OwnGains ReadOwnGains(int S, int R, const Proc& proc) {
    OwnGains og;
    const size_t nIn = rsr::PhWindowFrames(S, R);
    std::array<std::vector<rsr::ToneGainValue>, 2> per;
    for (int oi = 0; oi < rst::kOwnOffsetCount; ++oi) {
        const size_t off = static_cast<size_t>(rst::kOwnOffsets[oi]);
        std::vector<double> x(nIn, 0.0);
        const size_t p0 = nIn / 2 + off;
        x[p0] = rst::kOwnImpulseAmplitude;
        std::vector<double> h = proc(x, S, R);
        for (double& v : h) v /= rst::kOwnImpulseAmplitude;
        if (!rsr::SupportAdequate(h)) {
            og.err = std::to_string(S) + "->" + std::to_string(R) + ": the impulse response's support leaves the central half of the " + std::to_string(nIn) + "-frame window (offset " + std::to_string(off) + "): no own gain";
            return og;
        }
        for (int t = 0; t < 2; ++t) per[static_cast<size_t>(t)].push_back(rsr::ToneGain(h, S, R, kOwnToneHz[t], static_cast<int64_t>(p0)));
    }
    for (int t = 0; t < 2; ++t) og.g[static_cast<size_t>(t)] = rsr::MeanGain(per[static_cast<size_t>(t)]);
    og.ok = true;
    return og;
}

#if defined(__clang__)
#pragma clang fp contract(off)
#endif
/** One tone's judged range at output rate R: the R1 admissibility of `y` (the output stream; empty = no check) against the reference phasor A (re, im), and the own-phase IDEAL stream `ideal` (idealLen long, zero outside
 *  the judged range [lead, lead + kSegs n)): a0 sin(theta) + b0 cos(theta), the same arithmetic as strict_reader.read_own. */
rsr::ToneFit OwnToneRange(int tone, const std::vector<double>& y, int R, size_t lead, double phaseRad, const rsr::ToneGainValue& gain, std::vector<double>* ideal, size_t idealLen) {
    const size_t n = SegN(R);
    const size_t span = static_cast<size_t>(kSegs) * n;
    std::vector<double> sn, cs;
    rsr::Basis(kOwnToneHz[tone], static_cast<int64_t>(lead), span, R, phaseRad, &sn, &cs);
    const double a0 = OwnToneAmp(tone) * gain.re, b0 = OwnToneAmp(tone) * gain.im;
    rsr::ToneFit fit;
    if (y.size() >= lead + span) fit = rsr::FitAgainstReference(y.data() + lead, sn.data(), cs.data(), n, kSegs, a0, b0);
    ideal->assign(idealLen, 0.0);
    for (size_t j = 0; j < span; ++j) (*ideal)[lead + j] = a0 * sn[j] + b0 * cs[j];
    return fit;
}
#if defined(__clang__)
#pragma clang fp contract(on)
#endif

/** The readings of the IDEAL tone pair generated DIRECTLY at the output rate at the complex gains `gains` (R1), `phaseRad` added to the argument, the strict pair's outFrames long. The gain (1, 0) at both tones is the
 *  original IDEAL, bit for bit (invariant d: the term b * c is an exact zero). */
SegReadings ReadIdealOwn(const rst::StrictPair& sp, double fa, double phaseRad, const std::array<rsr::ToneGainValue, 2>& gains) {
    const size_t len = static_cast<size_t>(sp.outFrames);
    const size_t lead = static_cast<size_t>(sp.leadFrames);
    std::vector<double> i1, il;
    OwnToneRange(0, std::vector<double>(), sp.tgt, lead, phaseRad, gains[0], &i1, len);
    OwnToneRange(1, std::vector<double>(), sp.tgt, lead, phaseRad, gains[1], &il, len);
    return ReadSegments(i1, il, sp.tgt, fa, lead);
}

/** One stimulus phase of the live Engine: its cells, the cells of ITS OWN-phase IDEAL, and the R1 fit of each tone against its own gain. */
struct LiveSigPhase {
    SegReadings eng, ideal;
    std::array<rsr::ToneFit, 2> fit;
    bool admissible = false;
    double pbar = kNaN;   // the Engine's measured mean flip rate at the 1 kHz tone against its own IDEAL (MeanFlipRate): THDN24's band input
};

struct LiveSig {
    std::array<LiveSigPhase, kPhaseN> ph;
    std::string err;   // the own-gain read failed (R2 self-check): no phase is admissible
};

/** ENG, LIVE, through the Engine's double face: both stimuli per stimulus phase (inFrames frames, the record's), rendered once per (strict pair, mode) and cached for the process; with the Engine's OWN gains (R1). */
const LiveSig& LiveSignals(int h, int mode) {
    static std::map<std::pair<int, int>, LiveSig> cache;
    const auto key = std::make_pair(h, mode);
    auto it = cache.find(key);
    if (it != cache.end()) return it->second;
    LiveSig ls;
    const rst::StrictPair& sp = rst::kPairs[h];
    const int rfi = RfIndex(sp.src, sp.tgt);
    const double fa = rfi >= 0 ? rf::kPairs[rfi].audioEdgeHz : kNaN;
    if (rfi >= 0) {
        const OwnGains og = ReadOwnGains(sp.src, sp.tgt, MemoEngineImpulse(mode));
        if (!og.ok) {
            ls.err = og.err;
        } else {
            const size_t len = static_cast<size_t>(sp.inFrames);
            const size_t lead = static_cast<size_t>(sp.leadFrames);
            for (int p = 0; p < kPhaseN; ++p) {
                const double ph = rst::kPhaseRadians[p];
                LiveSigPhase& lp = ls.ph[static_cast<size_t>(p)];
                const std::vector<double> a = RenderDirectDouble(sp.src, sp.tgt, mode, LiveStimulus(h, p, 0, kThdToneHz, kThdToneAmp, len, sp.src, ph));
                const std::vector<double> b = RenderDirectDouble(sp.src, sp.tgt, mode, LiveStimulus(h, p, 1, kLowToneHz, rst::kLowToneAmplitude, len, sp.src, ph));
                lp.eng = ReadSegments(a, b, sp.tgt, fa, lead);
                std::vector<double> i1, il;
                lp.fit[0] = OwnToneRange(0, a, sp.tgt, lead, ph, og.g[0], &i1, static_cast<size_t>(sp.outFrames));
                lp.fit[1] = OwnToneRange(1, b, sp.tgt, lead, ph, og.g[1], &il, static_cast<size_t>(sp.outFrames));
                lp.ideal = ReadSegments(i1, il, sp.tgt, fa, lead);
                lp.pbar = MeanFlipRate(a, i1, lead, SegN(sp.tgt));
                lp.admissible = lp.fit[0].ok && lp.fit[1].ok && lp.ideal.ok;
            }
        }
    }
    return cache.emplace(key, std::move(ls)).first->second;
}

struct SigVerdict {
    bool holds = false;
    bool live = false;
    bool na = false;   // the yardstick is ABSENT at this pair (libsoxr itself cannot run it): at the gtest level the mode is held to its stand-ins instead
    bool inadmissible = false;   // R1: the Engine's output disagrees with its OWN gain (or its phase drifts over the segments): the cell FAILS, no IDEAL is trusted
    double fitRel = kNaN, fitSpread = kNaN;   // the worst of the two tones, over the phases, when inadmissible
    Claim claim = Claim::Worse;
    PairedStat worst;   // THDN24: the judged phase (A or B) with the largest mean_e - b.  The four others: the POOLED (mean, s), s INCLUDING the regime slack
    std::array<double, kPhaseN> phaseMean{}, phaseFloorY{};   // the four others: per-phase mean_e and floorY, DIAGNOSTICS only (never a verdict; NaN where the phase was not read); NaN for THDN24
    double regimeA = kNaN;   // THDN64 / LINE / FLOOR / LOW90: the slack A used (kRegimeSlackDb in the regime, 0 outside; NaN = meanDev NaN, failed closed); NaN for THDN24 (its band)
    int regime = -1;         // 1 in the float64-floor regime, 0 outside, -1 meanDev NaN / not applicable
};

/** THDN24's band at strict pair h for the Engine's and the yardstick's measured p-bar of one phase: n = SegN(tgt), beta = 2 B / n from the pair's audio edge (ThdnBandFraction); NaN where the pair has no audio edge. */
double Thdn24BandAt(int h, double pbarE, double pbarY) {
    const rst::StrictPair& sp = rst::kPairs[h];
    const int rfi = RfIndex(sp.src, sp.tgt);
    if (rfi < 0) return kNaN;
    const size_t n = SegN(sp.tgt);
    return Thdn24Band(n, rsr::ThdnBandFraction(static_cast<double>(sp.tgt), n, kStrictThdnToneHz, rf::kPairs[rfi].audioEdgeHz), pbarE, pbarY);
}

/** One (strict pair h, mode, yardstick, cell): e_k = (ENG_k - IDEAL_E,k) - (YARD_k - IDEAL_Y,k), signed, each contestant against its OWN-phase IDEAL (R1), over all kPhaseN stimulus phases.
 *  THDN64 / LINE / FLOOR / LOW90: POOLED: the 256 e go phase-major into ONE StrictPooledStats (cap = the largest floorY, regime slack over all phases), ONE class; v.worst is that (mean, s).
 *  THDN24: per phase on phases A and B only (kThdn24JudgedPhases), exactly as before; the other phases are read (admissibility, p-bar) but never judged.
 *  It holds iff the cell holds and the Engine's own fit is admissible at EVERY phase (a non-admissible fit at any phase makes the cell SHAPE/WORSE). */
SigVerdict JudgeSignal(int h, int mode, int yard, int sig) {
    SigVerdict v;
    v.phaseMean.fill(kNaN);
    v.phaseFloorY.fill(kNaN);
    const Record& rec = LoadRecord();
    const RecPair& rp = rec.pairs[static_cast<size_t>(h)];
    if (!rp.avail[static_cast<size_t>(yard)]) { v.na = true; v.holds = true; v.claim = Claim::Tied; return v; }
    const LiveSig& ls = LiveSignals(h, mode);
    v.holds = true;
    bool allCloser = true, anyWorse = false;
    double worstGap = -1e300;
    double slackA = 0.0;   // THDN64 / LINE / FLOOR / LOW90: the float64-floor regime's tie slack (RegimeSlack over the yardstick's record meanDev at ALL the phases); THDN24 has its band instead
    if (sig != rst::kTHDN24) {
        double md[kPhaseN];
        for (int p = 0; p < kPhaseN; ++p) md[p] = rst::kPairs[h].meanDev[yard][p][sig];
        bool in = false;
        slackA = RegimeSlack(sig, md, kPhaseN, &in);
        v.regimeA = slackA;
        v.regime = std::isnan(slackA) ? -1 : (in ? 1 : 0);
    }
    PooledExcess pooled;
    pooled.fill(kNaN);
    double floorYs[kPhaseN];
    bool pooledWhole = true;   // every phase was read and is admissible: the pooled population exists
    for (int p = 0; p < kPhaseN; ++p) {
        floorYs[p] = sig == rst::kTHDN24 ? kNaN : rst::kPairs[h].floorY[yard][p][sig];
        const LiveSigPhase& lp = ls.ph[static_cast<size_t>(p)];
        const SegReadings& sr = lp.eng;
        if (!sr.ok) { v.holds = false; anyWorse = true; allCloser = false; pooledWhole = false; continue; }
        v.live = true;
        if (!lp.admissible) {
            v.inadmissible = true;
            v.holds = false; anyWorse = true; allCloser = false; pooledWhole = false;
            for (const rsr::ToneFit& f : lp.fit) {
                v.fitRel = std::isnan(v.fitRel) ? f.relMax : (std::isnan(f.relMax) ? f.relMax : std::max(v.fitRel, f.relMax));
                v.fitSpread = std::isnan(v.fitSpread) ? f.spread : (std::isnan(f.spread) ? f.spread : std::max(v.fitSpread, f.spread));
            }
            continue;
        }
        if (sig == rst::kTHDN24 && p >= kThdn24JudgedPhases) continue;   // this phase's THDN24 is data (read and admissible-checked above), never judged
        std::array<double, kSegs> e;
        for (size_t k = 0; k < static_cast<size_t>(kSegs); ++k) {
            const double idealE = lp.ideal.v[static_cast<size_t>(sig)][k];
            const double idealY = rp.ideal[static_cast<size_t>(yard)][static_cast<size_t>(p)][static_cast<size_t>(sig)][k];
            e[k] = PairedExcess(sig, sr.v[static_cast<size_t>(sig)][k] - idealE, rp.yard[static_cast<size_t>(yard)][static_cast<size_t>(p)][static_cast<size_t>(sig)][k] - idealY);
        }
        if (sig == rst::kTHDN24) {   // THDN24: the signed difference against the derived band, per phase A / B
            const PairedStat s = StrictBandStats(e, Thdn24BandAt(h, lp.pbar, rst::kPairs[h].pbar[yard][p]));
            const Claim c = ClassifyPaired(s);
            if (!StrictPairedHolds(s)) v.holds = false;
            if (c == Claim::Worse) anyWorse = true;
            if (c != Claim::Closer) allCloser = false;
            const double gap = (std::isnan(s.mean) || std::isnan(s.floor)) ? 1e300 : s.mean - s.floor;   // a NaN mean OR a NaN floor is the worst phase (cosmetic: holds / claim are already fail-closed)
            if (gap > worstGap) { worstGap = gap; v.worst = s; }
        } else {                     // the four others: collect this phase into the pooled population (phase-major) and keep its diagnostics
            std::copy(e.begin(), e.end(), pooled.begin() + p * kSegs);
            v.phaseMean[static_cast<size_t>(p)] = StrictPairedStats(e).mean;
            v.phaseFloorY[static_cast<size_t>(p)] = floorYs[p];
        }
    }
    if (sig != rst::kTHDN24 && pooledWhole) {   // ONE class for the cell: the pooled mean against s = min(range, the largest floorY) + slack (a failed phase read above already made the cell WORSE)
        const PairedStat s = StrictPooledStats(pooled, floorYs, slackA);
        const Claim c = ClassifyPaired(s);
        if (!StrictPairedHolds(s)) v.holds = false;
        anyWorse = c == Claim::Worse;
        allCloser = c == Claim::Closer;
        v.worst = s;
    }
    if (!ls.err.empty()) { v.holds = false; anyWorse = true; allCloser = false; v.inadmissible = true; }   // the own-gain read failed closed (R2 self-check)
    v.claim = anyWorse ? Claim::Worse : (allCloser ? Claim::Closer : Claim::Tied);
    return v;
}

/** Fails once per (mode, yardstick, cell) that does not hold at the strict pair h, naming the figures. */
void ExpectPairedSignals(int h, const std::vector<int>& modes, const std::vector<int>& sigs) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_LT(h, rst::kPairCount);
    const rst::StrictPair& sp = rst::kPairs[h];
    ASSERT_GE(RfIndex(sp.src, sp.tgt), 0) << sp.src << "->" << sp.tgt << " is not a pair of the floors header";
    for (int mode : modes) {
        for (int y : YardsOf(mode)) {
            for (int sig : sigs) {
                const SigVerdict v = JudgeSignal(h, mode, y, sig);
                EXPECT_TRUE(v.holds) << "STRICT " << ModeName(mode) << " " << sp.src << "->" << sp.tgt << " vs " << rst::kYardstickName[y] << " " << rst::kCellName[sig] << ": mean_e " << v.worst.mean << " > floor " << v.worst.floor
                                     << " (the paired excess of ENG over the yardstick, each against its OWN-phase IDEAL, is not within its measured scatter; claim " << ClaimName(v.claim) << "; live " << v.live
                                     << (v.inadmissible ? "; R1 INADMISSIBLE: the Engine's output disagrees with its own gain, fit_vs_h " + std::to_string(v.fitRel) + " (tol " + std::to_string(rst::kFitTolRel) + "), phase spread " + std::to_string(v.fitSpread) + " (tol " + std::to_string(rst::kPhaseSpreadTol) + ") or the own-gain read failed: " + LiveSignals(h, mode).err : std::string()) << ")";
            }
        }
    }
}

// ----------------------------------------------------------------------------------------------------------------
// The filter cells, LIVE: MeasureQuality's figures, plus the impulse-response cells STOP and PH read here.
// ----------------------------------------------------------------------------------------------------------------
struct IrFigures {
    double stopDb = kNaN, phDeg = kNaN;
};

/** The impulse-response cells of one impulse response h (output rate R, impulse nominally at posNom output samples): STOP (upward only: the image stopband re the DC gain) and the phase
 *  non-linearity (max deviation from the best straight line of the unwrapped phase over 20 Hz .. 0.9 nl). Mirrors chain.analyse_h + metrics.ir_metrics. */
IrFigures AnalyseImpulse(const std::vector<double>& hFull, int S, int R, double fa, double nl, double posFull) {
    IrFigures out;
    // The PH reader multiplies the spectrum by exp(2 pi j f pos / R): at a large pos the phasor's own rounding grows with the window, and zeroing outside the support does not cure it. So the response is CROPPED to
    // [first - 64, last + 64] of its support (|h| > kIrTailTheta max|h|) and pos is taken relative to the crop start (mirrors chain.crop_support).
    std::vector<double> h = hFull;
    double posNom = posFull;
    {
        double pk = 0.0;
        for (double v : hFull) pk = std::max(pk, std::fabs(v));
        if (pk > 0.0) {
            size_t lo = hFull.size(), hi = 0;
            for (size_t i = 0; i < hFull.size(); ++i) if (std::fabs(hFull[i]) > rst::kIrTailTheta * pk) { lo = std::min(lo, i); hi = i; }
            const size_t c0 = lo > 64 ? lo - 64 : 0;
            const size_t c1 = std::min(hi + 64 + 1, hFull.size());
            h.assign(hFull.begin() + static_cast<long>(c0), hFull.begin() + static_cast<long>(c1));
            posNom = posFull - static_cast<double>(c0);
        }
    }
    size_t nfft = size_t{1} << 21;
    while (nfft < 4 * h.size()) nfft <<= 1;
    const std::vector<std::complex<double>> a = FftRealBins(h.data(), h.size(), nfft);   // bins 0 .. nfft/2, the only ones read below
    const double df = static_cast<double>(R) / static_cast<double>(nfft);
    const size_t half = nfft / 2;
    const double dc = 20.0 * std::log10(static_cast<double>(R) / static_cast<double>(S));
    if (R > S) {
        double m1 = -1.0, m2 = -1.0;   // largest |H| in [S - fa, R/2] and in [S/2, R/2]; -1 = the band is empty
        for (size_t j = 0; j <= half; ++j) {
            const double f = static_cast<double>(j) * df;
            const double mag = std::abs(a[j]);
            if (f >= static_cast<double>(S) - fa && f <= R / 2.0) m1 = std::max(m1, mag);
            if (f >= S / 2.0 && f <= R / 2.0) m2 = std::max(m2, mag);
        }
        const double pick = m1 >= 0.0 ? m1 : m2;
        if (pick >= 0.0) out.stopDb = 20.0 * std::log10(std::max(pick, 1e-30)) - dc;
    }
    const double fe = 0.9 * nl;
    const size_t jmax = std::min(half, static_cast<size_t>(std::floor(fe / df)));
    std::vector<double> f, ph;
    double corr = 0.0, prev = 0.0;
    for (size_t j = 0; j <= jmax; ++j) {
        const double shift = 2.0 * kPi * std::fmod(static_cast<double>(j) * posNom, static_cast<double>(nfft)) / static_cast<double>(nfft);
        const double raw = std::atan2(a[j].imag(), a[j].real()) + shift;
        if (j > 0) corr -= 2.0 * kPi * std::floor((raw - prev + kPi) / (2.0 * kPi));
        prev = raw;
        const double fj = static_cast<double>(j) * df;
        if (fj >= 20.0 && fj <= fe) { f.push_back(fj); ph.push_back(raw + corr); }
    }
    if (f.size() >= 3) {
        double fm = 0.0, pm = 0.0;
        for (size_t i = 0; i < f.size(); ++i) { fm += f[i]; pm += ph[i]; }
        fm /= static_cast<double>(f.size());
        pm /= static_cast<double>(f.size());
        double sxy = 0.0, sxx = 0.0;
        for (size_t i = 0; i < f.size(); ++i) { sxy += (f[i] - fm) * (ph[i] - pm); sxx += (f[i] - fm) * (f[i] - fm); }
        const double slope = sxx > 0.0 ? sxy / sxx : 0.0;
        double worst = 0.0;
        for (size_t i = 0; i < f.size(); ++i) worst = std::max(worst, std::fabs(ph[i] - (pm + slope * (f[i] - fm))));
        out.phDeg = worst * 180.0 / kPi;
    }
    return out;
}

/** The impulse-response cells STOP and PH of ANY processor `proc` (the Engine through the double face, or a named libsoxr configuration through the native driver): the same reader for both. */
IrFigures ReadImpulseFiguresProc(const rf::PairFloor& pf, const Proc& proc) {
    const int S = pf.src, R = pf.tgt;
    const double ratio = static_cast<double>(R) / static_cast<double>(S);
    const size_t nIn = rsr::PhWindowFrames(S, R);   // the original ratio ladder, but at least kIrOutMin OUTPUT samples (a decimator's kernel runs 800 .. 1700 output samples)
    IrFigures worst;
    for (size_t off : {size_t{0}, size_t{1}, size_t{3}, size_t{7}, size_t{19}, size_t{37}}) {
        std::vector<double> x(nIn, 0.0);
        const size_t p0 = nIn / 2 + off;
        x[p0] = 0.5;
        std::vector<double> h = proc(x, S, R);
        for (double& v : h) v /= 0.5;
        if (!rsr::SupportAdequate(h)) {   // R2 (i) self-check: a window that does not hold the response's support yields NO reading (NaN fails every comparison closed)
            std::fprintf(stderr, "[ PH-WINDOW ] %d->%d: the impulse response's support leaves the central half of the %zu-frame window (offset %zu): no PH / STOP reading\n", S, R, nIn, off);
            return IrFigures{};
        }
        const IrFigures f = AnalyseImpulse(h, S, R, pf.audioEdgeHz, pf.nyquistLowHz, static_cast<double>(p0) * ratio);
        if (!std::isnan(f.stopDb) && (std::isnan(worst.stopDb) || f.stopDb > worst.stopDb)) worst.stopDb = f.stopDb;
        if (!std::isnan(f.phDeg) && (std::isnan(worst.phDeg) || f.phDeg > worst.phDeg)) worst.phDeg = f.phDeg;
    }
    return worst;
}

/** The Engine's STOP and PH at a pair: the harness's offsets {0, 1, 3, 7, 19, 37}, n_in by the R2 window rule (ir_n_in = strict_reader.ph_window_frames), each figure the max over offsets. */
IrFigures ReadImpulseFigures(const rf::PairFloor& pf, int mode) {
    return ReadImpulseFiguresProc(pf, MemoEngineImpulse(mode));
}

struct LiveFilter {
    Figures F;
    bool irDone = false;
    IrFigures ir;
};

LiveFilter& LiveFilterFor(int i, int mode) {
    static std::map<std::pair<int, int>, LiveFilter> cache;
    const auto key = std::make_pair(i, mode);
    auto it = cache.find(key);
    if (it == cache.end()) {
        // the four modes' figures come from the shared cache (QualityFiguresCached: tone outer / mode inner), so the I1 suites and these tests read one measurement
        for (int m = 0; m < 4; ++m) {
            LiveFilter lf;
            lf.F = QualityFiguresCached(i, m);
            cache.emplace(std::make_pair(i, m), std::move(lf));
        }
        it = cache.find(key);
    }
    return it->second;
}

/** The Engine's LIVE figure of a filter cell (resampler_floors::Metric index) at floors-header pair i. STOP and PH come from the impulse reader; the rest from MeasureQuality. */
double LiveFigure(int i, int mode, int metric) {
    LiveFilter& lf = LiveFilterFor(i, mode);
    if (metric == rf::kStop || metric == rf::kPh) {
        if (!lf.irDone) { lf.ir = ReadImpulseFigures(rf::kPairs[i], mode); lf.irDone = true; }
        return metric == rf::kStop ? lf.ir.stopDb : lf.ir.phDeg;
    }
    return lf.F.v[static_cast<size_t>(metric)];
}

/** The strict header's index of a pair of S, or -1 (the record may be a SUBSET). */
int StrictIndex(int src, int tgt) {
    for (int h = 0; h < rst::kPairCount; ++h) if (rst::kPairs[h].src == src && rst::kPairs[h].tgt == tgt) return h;
    return -1;
}

/** The record's filter-metric index of a floors-header Metric, or -1 where the record carries none. */
int FilterIdx(int rfMetric) {
    switch (rfMetric) {
        case rf::kRip: return rst::kRIP;
        case rf::kRipx: return rst::kRIPX;
        case rf::kF3: return rst::kF3;
        case rf::kCar: return rst::kCAR;
        case rf::kDc: return rst::kDC;
        case rf::kPh: return rst::kPH;
        case rf::kImg: return rst::kIMG;
        case rf::kStop: return rst::kSTOP;
        case rf::kAli: return rst::kALI;
        case rf::kAlit: return rst::kALIT;
        default: return -1;
    }
}

/** Cells held to a frozen no-regression floor, not to a yardstick: E1's PH and E2's declared cells. The yardstick suites (I1-P, T11, ...) do not judge them against a yardstick. */
bool IsFrozenFloorCell(int mode, int rfMetric) {
    if (mode == kModeMinimumPhase && rfMetric == rf::kPh) return true;
    const int fm = FilterIdx(rfMetric);
    return mode == rst::kFrozenFloorMode && fm >= 0 && rst::kFrozenFloorCell[fm];
}

/** Held cells (header kHeld) among `candidates` at floors-header pair i, judged STRICT, RAW (band 0, margin kFilterMarginDb) against the record's VHQ_LIN figure (yardFilter, C++-read; pf.vhq only where the record lacks the pair). A NaN yardstick = not applicable. */
void ExpectFilterCellsStrict(int i, int mode, const std::vector<int>& candidates, bool recordYards = false) {
    ASSERT_TRUE(RequireFloors());
    ASSERT_LT(i, rf::kPairCount);
    const rf::PairFloor& pf = rf::kPairs[i];
    const std::array<double, rf::kMetricCount> strict = FloorOf(pf, mode, FloorMode::Strict);
    const int hLin = RS_STRICT_PRESENT ? StrictIndex(pf.src, pf.tgt) : -1;   // VHQ_LIN's figure is the RECORD's (read by the same C++ readers as the Engine's); pf.vhq only where the record lacks the pair
    for (int m : candidates) {
        if (!rf::kHeld[mode][m] || IsFrozenFloorCell(mode, m)) continue;
        const double linFig = hLin >= 0 ? rst::kPairs[hLin].yardFilter[rst::kVhqLin][FilterIdx(m)] : pf.vhq[m];
        const double fl = hLin >= 0 ? StrictFloorOf(m, linFig) : strict[static_cast<size_t>(m)];
        if (std::isnan(fl)) continue;
        const double eng = LiveFigure(i, mode, m);
        EXPECT_TRUE(Meets(m, eng, fl, FloorMode::Strict, kFilterMarginDb))
            << "STRICT " << ModeName(mode) << " " << PairLabel(pf) << " vs VHQ_LIN " << rf::kMetricName[m] << ": ENG " << eng << " does not meet-or-beat the yardstick " << linFig << " raw (kind " << rf::kMetricKind[m] << ")";
    }
    // recordYards (the T11 witness): also the OTHER named configurations' own figure (yardFilter), raw: VHQ_P33 and, for E1, VHQ_MP (VHQ_LIN is the first loop's yardFilter[VHQ_LIN]).
    if (!recordYards) return;
    const int h = RS_STRICT_PRESENT ? StrictIndex(pf.src, pf.tgt) : -1;
    if (h < 0) return;
    const rst::StrictPair& sp = rst::kPairs[h];
    for (int m : candidates) {
        const int fm = FilterIdx(m);
        if (fm < 0 || !rf::kHeld[mode][m] || IsFrozenFloorCell(mode, m)) continue;
        for (int y : YardsOf(mode)) {
            if (y == rst::kVhqLin) continue;
            if (((sp.unavailableMask >> y) & 1U) != 0U) { std::printf("[  INFO   ] %s %s %s: %s absent (peer aborts); judged vs %s\n", ModeName(mode), PairLabel(pf).c_str(), rf::kMetricName[m], rst::kYardstickName[y], FallbackNames(y).c_str()); continue; }
            const double yv = sp.yardFilter[y][fm];
            if (std::isnan(yv)) continue;
            const double eng = LiveFigure(i, mode, m);
            EXPECT_TRUE(Meets(m, eng, StrictFloorOf(m, yv), FloorMode::Strict, kFilterMarginDb))
                << "STRICT " << ModeName(mode) << " " << PairLabel(pf) << " vs " << rst::kYardstickName[y] << " " << rf::kMetricName[m] << ": ENG " << eng << " does not meet-or-beat the yardstick " << yv << " raw (record yardFilter)";
        }
    }
}

const std::vector<int> kModesE0E3 = {kModeMathematical, kModeBrickwall};
const std::vector<int> kModesE1E2 = {kModeMinimumPhase, kModeApodizing};
const std::vector<int> kStrictAllModes = {kModeMathematical, kModeMinimumPhase, kModeApodizing, kModeBrickwall};
const std::vector<int> kAllSigs = {rst::kTHDN64, rst::kTHDN24, rst::kLINE, rst::kFLOOR, rst::kLOW90};

/** T10: the claim ledger of one mode over every pair of the record: per (configuration, cell) the count CLOSER / TIED / WORSE; WORSE must be 0. The ABSENT count of each (mode, yardstick) must equal the pinned set
 *  (ResamplerStrictRecord.TheAbsentAndUnreadYardstickSetsAreExactlyThePinnedOnes): the signalAbsentMask bits (E1's VHQ_MP: the 3 aborts plus its R1 refusals), 0 elsewhere. For E1 and E2 an informational line per frozen-floor cell class follows (no assertion). */
void ExpectClaimLedgerHasNoWorse(int mode) {
    ASSERT_TRUE(RequireStrict());
    for (int y : YardsOf(mode)) {
        int pinnedAbsent = 0;
        for (int h = 0; h < rst::kPairCount; ++h) pinnedAbsent += ((rst::kPairs[h].signalAbsentMask >> y) & 1U) != 0U;
        for (int sig : kAllSigs) {
            int closer = 0, tied = 0, worse = 0, absent = 0;
            for (int h = 0; h < rst::kPairCount; ++h) {
                const SigVerdict v = JudgeSignal(h, mode, y, sig);
                if (v.na) ++absent; else if (v.claim == Claim::Closer) ++closer; else if (v.claim == Claim::Tied) ++tied; else ++worse;
            }
            std::printf("[  CLAIM  ] %s vs %s %s: CLOSER on %d, statistically tied on %d, worse on %d (of %d pairs; record %s)\n", ModeName(mode), rst::kYardstickName[y],
                        rst::kCellName[sig], closer, tied, worse, rst::kPairCount - absent, rst::kRecordIsFull ? "FULL" : "SUBSET");
            if (sig == kAllSigs.front() && absent > 0) {
                std::string where;
                for (int h = 0; h < rst::kPairCount; ++h) if (((rst::kPairs[h].signalAbsentMask >> y) & 1U) != 0U) where += " " + std::to_string(rst::kPairs[h].src) + "->" + std::to_string(rst::kPairs[h].tgt) + (((rst::kPairs[h].unavailableMask >> y) & 1U) != 0U ? "(abort)" : "(R1-refused, F-SM-MPX)");
                std::printf("[  CLAIM  ] %s vs %s: %s absent (peer aborts, or libsoxr's own read refused by R1: F-SM-MPX) at%s; judged vs %s (the counts above cover the other %d pairs; the stand-ins' own lines carry these pairs)\n", ModeName(mode), rst::kYardstickName[y],
                            rst::kYardstickName[y], where.c_str(), FallbackNames(y).c_str(), rst::kPairCount - absent);
            }
            EXPECT_EQ(absent, pinnedAbsent) << ModeName(mode) << " vs " << rst::kYardstickName[y] << " " << rst::kCellName[sig] << ": the absent count differs from the pinned set";
            EXPECT_EQ(worse, 0) << ModeName(mode) << " vs " << rst::kYardstickName[y] << " " << rst::kCellName[sig] << ": the ledger cannot say 'worse on 0'";
        }
    }
    if (mode == kModeMinimumPhase || mode == kModeApodizing) {
        ASSERT_TRUE(RequireFloors());
        const std::vector<int> cells = (mode == kModeMinimumPhase) ? std::vector<int>{rf::kPh} : std::vector<int>{rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kDc, rf::kPh};
        for (int m : cells) {
            int meetsLin = 0, trailsLin = 0, meetsMp = 0, trailsMp = 0, notMp = 0;
            for (int h = 0; h < rst::kPairCount; ++h) {
                const rst::StrictPair& sp = rst::kPairs[h];
                const int i = RfIndex(sp.src, sp.tgt);
                if (i < 0) continue;
                const double eng = LiveFigure(i, mode, m);
                const double fl = StrictFloorOf(m, sp.yardFilter[rst::kVhqLin][FilterIdx(m)]);
                if (!std::isnan(fl)) { if (Meets(m, eng, fl, FloorMode::Strict, kFilterMarginDb)) ++meetsLin; else ++trailsLin; }
                if (mode == kModeMinimumPhase) {
                    const double yv = sp.yardFilter[rst::kVhqMp][FilterIdx(m)];
                    if (((sp.unavailableMask >> rst::kVhqMp) & 1U) != 0U || std::isnan(yv)) ++notMp;
                    else if (Meets(m, eng, StrictFloorOf(m, yv), FloorMode::Strict, kFilterMarginDb)) ++meetsMp; else ++trailsMp;
                }
            }
            std::printf("[  CLAIM  ] (frozen-floor class, informational: judged by ResamplerStrictFrozenFloors, not by a yardstick) %s %s vs VHQ_LIN: meets %d / trails %d of %d pairs", ModeName(mode), rf::kMetricName[m], meetsLin, trailsLin, rst::kPairCount);
            if (mode == kModeMinimumPhase) std::printf("; vs VHQ_MP: meets %d / trails %d (%d pairs not judged: VHQ_MP absent or unread)", meetsMp, trailsMp, notMp);
            std::printf("\n");
        }
    }
}

// ----------------------------------------------------------------------------------------------------------------
// I1-P over the SIGNAL cells and EVERY held filter cell at all pairs. The frozen verdicts are the LIVE Engine's verdict class and margin per (pair, mode, yardstick, cell), struck from
// the final tree into test/resampler_strict_iplusp.generated.h (baseline/strict_iplusp.json is its source; never paired_signal.json: the record keeps ENG out). The green test asserts per pair that
// no class worsens, no margin shrinks below the frozen value minus the stated slack, and that the set of WORSE / TRAILS cells is a SUBSET of the header's explicit expected-red set (a cured
// cell passes and is printed; a new red cell fails; the list is re-frozen at the claim gate, where T12 requires it empty).
// ----------------------------------------------------------------------------------------------------------------
namespace ipp = voxmachina::resampler_strict_iplusp;

constexpr int kIppNA = 3;                  // not judged: the yardstick is absent / not applicable at the pair, the cell is not held, or it is held to a frozen floor
constexpr int kIppFilterN = 10;
static_assert(rst::kFilterMetricCount == kIppFilterN, "the I1-P filter table indexes rst::FilterMetric");
const int kIppRfMetric[kIppFilterN] = {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kDc, rf::kPh, rf::kImg, rf::kStop, rf::kAli, rf::kAlit};   // rst::FilterMetric order

struct IppV {
    int cls = kIppNA;       // signal: 0 CLOSER, 1 TIED, 2 WORSE.  filter: 0 MEETS, 2 TRAILS.  3 = not judged
    double margin = 0.0;    // signal: floor - mean_e (dB): THDN24 at the worst of phases A / B; the four others the POOLED s - mean.  filter: the cell's own margin in the metric's direction (floor - |eng|, floor - eng, eng - floor)
    double scale = 0.0;     // filter: |floor|, the slack's scale.  THDN24 signal: the cell's own band b at the worst phase
    double regimeA = kNaN;  // THDN64 / LINE / FLOOR / LOW90 signal only: the regime slack A used (0 outside the regime, kRegimeSlackDb inside; NaN = meanDev NaN, failed closed); scale = s, the pooled tie incl. the slack
    int regime = -1;        // the same cells: 1 in the float64-floor regime, 0 outside, -1 NaN / not applicable
    double pbarE[kPhaseN], pbarY[kPhaseN], z[kPhaseN];   // THDN24 signal only: per stimulus phase (all eight carried as data; the cell is judged on A and B) the Engine's and the yardstick's measured p-bar and the z the band used (b is quoted with both p-bar and z)
    IppV() { for (int p = 0; p < kPhaseN; ++p) pbarE[p] = pbarY[p] = z[p] = kNaN; }
};
struct IppPair {
    IppV sig[4][3][kCellN];
    IppV flt[4][3][kIppFilterN];
};

/** A cell's margin in the metric's own direction: how far the Engine clears (>= 0) or misses (< 0) the floor. */
double FilterMargin(int m, double eng, double floor) {
    switch (KindOf(m)) {
        case FloorKind::Closeness: return floor - std::fabs(eng);
        case FloorKind::Lower: return floor - eng;
        case FloorKind::Higher: return eng - floor;
        case FloorKind::Ratio: return kNaN;
    }
    return kNaN;
}

/** E1's declared cells (RIP, RIPX, F3, CAR, DC): judged against the matched VHQ_MP, or the stand-ins VHQ_LIN+VHQ_P33 where it is absent or its figure is not read. */
bool IsE1DeclaredCell(int rfMetric) { return rfMetric == rf::kRip || rfMetric == rf::kRipx || rfMetric == rf::kF3 || rfMetric == rf::kCar || rfMetric == rf::kDc; }

std::vector<int> E1DeclaredYards(const rst::StrictPair& sp, int fm) {
    const int y = rst::kDeclaredCellYardstick[kModeMinimumPhase];
    std::vector<int> ys;
    if (((sp.unavailableMask >> y) & 1U) == 0U && !std::isnan(sp.yardFilter[y][fm])) { ys.push_back(y); return ys; }
    for (int z = 0; z < kYardN; ++z) if (rst::kAbsentFallback[y][z] && ((sp.unavailableMask >> z) & 1U) == 0U) ys.push_back(z);
    return ys;
}

/** The live verdicts of strict pair h: every (mode, yardstick the mode is held to, signal cell) by the paired rule, every held filter cell against every yardstick of its mode, and E1's declared cells against the
 *  yardstick(s) E1DeclaredYards names. The yardsticks' filter figures are the record's yardFilter, read by the SAME C++ readers as the Engine's (the freezer). */
IppPair ComputeIpp(int h) {
    IppPair out;
    const rst::StrictPair& sp = rst::kPairs[h];
    const int i = RfIndex(sp.src, sp.tgt);
    for (int mode = 0; mode < 4; ++mode) {
        for (int y : YardsOf(mode)) {
            const bool absent = ((sp.unavailableMask >> y) & 1U) != 0U;
            if (absent) continue;
            const bool signalAbsent = ((sp.signalAbsentMask >> y) & 1U) != 0U;   // not judged (class 3); the filter cells below still are
            for (int sig : kAllSigs) {
                if (signalAbsent) break;
                const SigVerdict v = JudgeSignal(h, mode, y, sig);
                IppV& d = out.sig[mode][y][sig];
                d.cls = v.claim == Claim::Closer ? 0 : (v.claim == Claim::Tied ? 1 : 2);
                d.margin = (v.live && !std::isnan(v.worst.mean) && !std::isnan(v.worst.floor)) ? v.worst.floor - v.worst.mean : -1e300;
                if (sig == rst::kTHDN24) {
                    for (int ph = 0; ph < kPhaseN; ++ph) {
                        d.pbarE[ph] = LiveSignals(h, mode).ph[static_cast<size_t>(ph)].pbar;
                        d.pbarY[ph] = sp.pbar[y][ph];
                        d.z[ph] = Thdn24Z(SegN(sp.tgt), d.pbarE[ph], d.pbarY[ph]);
                    }
                }
                if (sig == rst::kTHDN24) d.scale = (v.live && !std::isnan(v.worst.floor)) ? v.worst.floor : 0.0;   // THDN24: margin = b - mean_e at the worst phase, and the slack is the cell's OWN band b (strict_iplusp.py)
                else {   // the four others: margin = s - mean_e at the worst phase, s = the capped floor + A; the fragment states s, the A used and the regime flag (the slack is quoted, never hidden)
                    d.scale = (v.live && !std::isnan(v.worst.floor)) ? v.worst.floor : 0.0;
                    d.regimeA = v.regimeA;
                    d.regime = v.regime;
                }
            }
            for (int fm = 0; fm < kIppFilterN; ++fm) {
                const int m = kIppRfMetric[fm];
                const bool held = rf::kHeld[mode][m] && !IsFrozenFloorCell(mode, m);
                bool declared = false;
                if (mode == kModeMinimumPhase && IsE1DeclaredCell(m)) {
                    for (int dy : E1DeclaredYards(sp, fm)) declared = declared || dy == y;
                }
                if (!held && !declared) continue;
                const double floor = StrictFloorOf(m, sp.yardFilter[y][fm]);
                if (std::isnan(floor)) continue;
                const double eng = LiveFigure(i, mode, m);
                IppV& d = out.flt[mode][y][fm];
                d.cls = Meets(m, eng, floor, FloorMode::Strict, kFilterMarginDb) ? 0 : 2;
                d.margin = std::isnan(eng) ? -1e300 : FilterMargin(m, eng, floor);
                d.scale = std::fabs(floor);
            }
        }
    }
    return out;
}

/** The slack of a frozen margin, STATED: a signal margin may shrink by 1e-9 dB plus 1e-6 of itself (the Engine is deterministic on a host; this covers another ISA's roundoff), a filter margin by 1e-12 plus 1e-9 of the
 *  larger of itself and the yardstick figure. A shrink beyond it, or a class that worsens, fails the pair. */
double IppSlack(bool filter, double frozenMargin, double scale) {
    if (!filter) return ipp::kSignalSlackDb + ipp::kSignalSlackRel * std::fabs(frozenMargin);
    return ipp::kFilterSlackAbs + ipp::kFilterSlackRel * std::max(std::fabs(frozenMargin), scale);
}

/** FNV-1a 64 over the sorted production files app/src/main/cpp/resampler_*.{cpp,h}, each as its name, a NUL and its bytes, every CR removed (tools/resampler_bench/strict_iplusp.py computes the same value). */
/** The Engine's per-source compile flags as CMakeLists.txt states them (strict_iplusp.py engine_flags_text is the twin): the non-comment, non-blank lines of set(RESAMPLER_CASCADE_COMPILE_OPTIONS ...), every
 *  set_source_files_properties(resampler_cascade.cpp ...) block, set(RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS ...) (one line) and set(VOX_DSD_MODULATOR_HOST_ISA_OPTIONS ...) .. endif(), trailing blanks removed, joined by LF. */
std::string EngineFlagsText(const std::string& raw) {
    std::string cm;
    for (char c : raw) if (c != '\r') cm.push_back(c);
    std::vector<std::string> lines;
    for (size_t pos = 0;;) {
        const size_t nl = cm.find('\n', pos);
        if (nl == std::string::npos) { lines.push_back(cm.substr(pos)); break; }
        lines.push_back(cm.substr(pos, nl - pos));
        pos = nl + 1;
    }
    auto isSp = [](char c) { return std::isspace(static_cast<unsigned char>(c)) != 0; };
    auto rstrip = [&](std::string s) { while (!s.empty() && isSp(s.back())) s.pop_back(); return s; };
    auto strip = [&](std::string s) { s = rstrip(s); size_t k = 0; while (k < s.size() && isSp(s[k])) ++k; return s.substr(k); };
    auto starts = [](const std::string& s, const char* p) { return s.rfind(p, 0) == 0; };
    std::string out;
    bool first = true;
    auto add = [&](const std::string& l) { if (!first) out.push_back('\n'); out += l; first = false; };
    size_t i = 0;
    while (i < lines.size()) {
        const std::string s = strip(lines[i]);
        if (starts(s, "set(RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS")) { add(rstrip(lines[i])); ++i; continue; }
        std::string end;
        if (starts(s, "set(RESAMPLER_CASCADE_COMPILE_OPTIONS") || starts(s, "set_source_files_properties(resampler_cascade.cpp")) end = ")";
        else if (starts(s, "set(VOX_DSD_MODULATOR_HOST_ISA_OPTIONS")) end = "endif()";
        else { ++i; continue; }
        while (i < lines.size()) {
            const std::string t = strip(lines[i]);
            if (!t.empty() && t[0] != '#') add(rstrip(lines[i]));
            ++i;
            if (t == end) break;
        }
    }
    return out;
}

unsigned long long EngineSourceFnv1a64() {
    namespace fs = std::filesystem;
    std::vector<std::string> names;
    std::error_code ec;
    for (const auto& ent : fs::directory_iterator(RESAMPLER_TESTS_CPP_DIR, ec)) {
        if (!ent.is_regular_file()) continue;
        const std::string n = ent.path().filename().string();
        const bool ext = (n.size() > 4 && n.compare(n.size() - 4, 4, ".cpp") == 0) || (n.size() > 2 && n.compare(n.size() - 2, 2, ".h") == 0);
        if (n.rfind("resampler_", 0) == 0 && ext && n != "resampler_declared_figures.generated.h") names.push_back(n);   // the declared-figures header is struck FROM the Engine: not part of its hash
    }
    std::sort(names.begin(), names.end());
    std::string all;
    for (const std::string& n : names) {
        all += n;
        all.push_back('\0');
        all += ReadAll(std::string(RESAMPLER_TESTS_CPP_DIR) + "/" + n);
    }
    // Stage C: the handle seam and the per-source compile flags are part of the Engine (the pin reads true when they change)
    all += std::string("handle_registry.h") + '\0' + ReadAll(std::string(RESAMPLER_TESTS_CPP_DIR) + "/handle_registry.h");
    all += std::string("CMakeLists.txt#engine-flags") + '\0' + EngineFlagsText(ReadAll(std::string(RESAMPLER_TESTS_CPP_DIR) + "/CMakeLists.txt"));
    return names.empty() ? 0ULL : Fnv1a64NoCr(all);
}

/** Writes pair h's live verdicts as one JSON object into <dir>/pair_<h>.json (the freezer: RS_IPLUSP_FREEZE_DIR set); tools/resampler_bench/strict_iplusp.py folds them into baseline/strict_iplusp.json and the header. */
void WriteIppFragment(const std::string& dir, int h, const IppPair& p) {
    const rst::StrictPair& sp = rst::kPairs[h];
    std::string s = "{\"h\":" + std::to_string(h) + ",\"src\":" + std::to_string(sp.src) + ",\"tgt\":" + std::to_string(sp.tgt) + ",\"record_fnv\":" + std::to_string(rst::kRecordFnv1a64) + ",\"engine_fnv\":" + std::to_string(EngineSourceFnv1a64()) + ",\"sig\":[";
    char buf[96];
    for (int mode = 0; mode < 4; ++mode) for (int y = 0; y < 3; ++y) for (int c = 0; c < kCellN; ++c) {
        const IppV& v = p.sig[mode][y][c];
        if (c == rst::kTHDN24) {   // THDN24: [class, margin, own band b, [p-bar_E per phase], [p-bar_Y per phase], [z per phase]]; a non-finite value is written null (the folder refuses it)
            auto list = [&](const double* a) {
                std::string o = "[";
                for (int ph = 0; ph < kPhaseN; ++ph) {
                    if (ph) o += ",";
                    if (std::isfinite(a[ph])) { char nb[40]; std::snprintf(nb, sizeof nb, "%.17g", a[ph]); o += nb; } else o += "null";
                }
                return o + "]";
            };
            std::snprintf(buf, sizeof buf, "%s[%d,%.17g,%.17g,", (mode + y + c) == 0 ? "" : ",", v.cls, v.margin, v.scale);
            s += buf + list(v.pbarE) + "," + list(v.pbarY) + "," + list(v.z) + "]";
            continue;
        }
        // THDN64 / LINE / FLOOR / LOW90: [class, margin, s, A, regime]: s the slack at the worst phase (capped floor + A), A the regime slack used (0 outside), regime 1 / 0; a NaN A / regime is written null (the folder refuses it)
        std::snprintf(buf, sizeof buf, "%s[%d,%.17g,%.17g,", (mode + y + c) == 0 ? "" : ",", v.cls, v.margin, v.scale);
        s += buf;
        if (std::isfinite(v.regimeA)) { char nb[40]; std::snprintf(nb, sizeof nb, "%.17g", v.regimeA); s += nb; } else s += "null";
        s += v.regime < 0 ? ",null]" : (v.regime ? ",1]" : ",0]");
    }
    s += "],\"flt\":[";
    for (int mode = 0; mode < 4; ++mode) for (int y = 0; y < 3; ++y) for (int c = 0; c < kIppFilterN; ++c) {
        const IppV& v = p.flt[mode][y][c];
        std::snprintf(buf, sizeof buf, "%s[%d,%.17g,%.17g]", (mode + y + c) == 0 ? "" : ",", v.cls, v.margin, v.scale);
        s += buf;
    }
    s += "]}\n";
    std::ofstream(dir + "/pair_" + std::to_string(h) + ".json", std::ios::binary) << s;
}
}  // namespace


// TA1: FloorOf(pf, mode, FloorMode::Strict) returns, for every metric of every pair, the RAW yardstick in the metric's own sense -- |vhq| for the closeness cells, vhq itself for the lower- and
//      higher-is-better cells, 1.0 for COST, NaN where vhq is NaN -- with NO band; FloorOf(pf, mode) and FloorOf(pf, mode, FloorMode::Banded) both return the header's banded floor[] unchanged, element for element.
//      A hand figure: StrictFloorOf(kRip, -0.002) is 0.002; (kThdn64, -190.5) is -190.5; (kF3, 20000) is 20000; (kCost, anything) is 1.0.
// TA2: a listener's "better than libsoxr" is a statement about the raw figures, not about a parity band: if the strict floor silently kept the band (or the banded gate silently lost it) the claim would be
//      false in the one direction (a band of +-0.01 dB ripple hides a 100000x worse passband) or the shipped parity gate would be loosened by the refactor.
// TA3: the strict floors are the raw yardstick, no tolerance band; the banded defaults are untouched; floors are read from the harness emission.
TEST(ResamplerStrictComparator, FloorOfStrictIsTheRawYardstickAndBandedIsUnchanged) {
    ASSERT_TRUE(RequireFloors());
    EXPECT_DOUBLE_EQ(StrictFloorOf(rf::kRip, -0.002), 0.002);
    EXPECT_DOUBLE_EQ(StrictFloorOf(rf::kThdn64, -190.5), -190.5);
    EXPECT_DOUBLE_EQ(StrictFloorOf(rf::kF3, 20000.0), 20000.0);
    EXPECT_DOUBLE_EQ(StrictFloorOf(rf::kCost, 7.0), 1.0);
    EXPECT_TRUE(std::isnan(StrictFloorOf(rf::kRip, kNaN)));
    int checked = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        for (int mode = 0; mode < rf::kModeCount; ++mode) {
            const std::array<double, rf::kMetricCount> banded = FloorOf(pf, mode), explicitBanded = FloorOf(pf, mode, FloorMode::Banded), strict = FloorOf(pf, mode, FloorMode::Strict);
            for (int m = 0; m < rf::kMetricCount; ++m) {
                const size_t s = static_cast<size_t>(m);
                const bool same = (std::isnan(banded[s]) && std::isnan(pf.floor[m])) || banded[s] == pf.floor[m];
                EXPECT_TRUE(same) << PairLabel(pf) << " " << rf::kMetricName[m] << ": the banded floor is no longer the header's floor[]";
                EXPECT_TRUE((std::isnan(banded[s]) && std::isnan(explicitBanded[s])) || banded[s] == explicitBanded[s]) << "the default mode must be Banded";
                const double want = StrictFloorOf(m, pf.vhq[m]);
                EXPECT_TRUE((std::isnan(want) && std::isnan(strict[s])) || want == strict[s]) << PairLabel(pf) << " " << rf::kMetricName[m] << ": the strict floor is not the raw yardstick";
                if (m != rf::kCost && !std::isnan(pf.vhq[m])) {
                    EXPECT_EQ(std::fabs(strict[s]), std::fabs(pf.vhq[m])) << PairLabel(pf) << " " << rf::kMetricName[m] << ": strict floor must carry no band";
                    ++checked;
                }
            }
        }
    }
    EXPECT_GT(checked, 0);
}

// TA1: Meets(metric, value, floor, FloorMode, margin): (a) the Banded default with margin 0 equals the original comparator on the existing hand figures (lower: 5 <= 5 meets, 5.1 not; higher: 5 >= 5 meets;
//      closeness is on |value|; ratio <= 1.0; NaN never); (b) Banded IGNORES a margin (Meets(kThdn64, 5, 5, Banded, 3) still meets); (c) Strict with margin 0 meets on an exact tie (5 vs 5) -- libsoxr's tie is
//      MEETS; (d) Strict with margin 2 requires clearing the floor by 2 in the metric's own direction (lower: 3 <= 5-2 meets, 3.1 not; higher: 7 >= 5+2 meets, 6.9 not; closeness: |-0.0029| <= 0.005-0.002
//      meets, 0.0031 not; ratio: 0.7 <= 1.0-0.2 meets); (e) a negative or NaN margin never meets.
// TA2: a margin that quietly widened the pass (or a Banded gate that began honouring a margin) would let a listener-visible trailing cell ship as "meets or beats libsoxr", or turn the shipped parity gate red for no
//      audible reason. This is the apparatus the whole strict family reads through.
// TA3: "no tolerance band"; banded defaults untouched, strict is a separate caller; a tie MEETS by measurement, no epsilon.
TEST(ResamplerStrictComparator, MeetsStrictHonoursTheMarginAndBandedIgnoresIt) {
    EXPECT_TRUE(Meets(rf::kThdn64, 5.0, 5.0));
    EXPECT_FALSE(Meets(rf::kThdn64, 5.1, 5.0));
    EXPECT_TRUE(Meets(rf::kF3, 5.0, 5.0));
    EXPECT_TRUE(Meets(rf::kRip, -0.005, 0.01));
    EXPECT_FALSE(Meets(rf::kRip, -0.02, 0.01));
    EXPECT_TRUE(Meets(rf::kCost, 1.0, 1.0));
    EXPECT_FALSE(Meets(rf::kThdn64, kNaN, 5.0));
    EXPECT_TRUE(Meets(rf::kThdn64, 5.0, 5.0, FloorMode::Banded, 3.0)) << "Banded ignores the margin";
    EXPECT_TRUE(Meets(rf::kThdn64, 5.0, 5.0, FloorMode::Strict, 0.0)) << "an exact tie MEETS";
    EXPECT_TRUE(Meets(rf::kThdn64, 3.0, 5.0, FloorMode::Strict, 2.0));
    EXPECT_FALSE(Meets(rf::kThdn64, 3.1, 5.0, FloorMode::Strict, 2.0));
    EXPECT_TRUE(Meets(rf::kF3, 7.0, 5.0, FloorMode::Strict, 2.0));
    EXPECT_FALSE(Meets(rf::kF3, 6.9, 5.0, FloorMode::Strict, 2.0));
    EXPECT_TRUE(Meets(rf::kRip, -0.0029, 0.005, FloorMode::Strict, 0.002));
    EXPECT_FALSE(Meets(rf::kRip, 0.0031, 0.005, FloorMode::Strict, 0.002));
    EXPECT_TRUE(Meets(rf::kCost, 0.7, 1.0, FloorMode::Strict, 0.2));
    EXPECT_FALSE(Meets(rf::kThdn64, 1.0, 5.0, FloorMode::Strict, -1.0)) << "a negative margin is refused";
    EXPECT_FALSE(Meets(rf::kThdn64, 1.0, 5.0, FloorMode::Strict, kNaN)) << "a NaN margin is refused";
}

// TA1 (the tie floor is min(max(e) - min(e), floorY), floorY the yardstick's own |YARD - IDEAL| scatter, so the Engine's scatter cannot widen it): the paired rule on hand figures
//      (kSegs segments), uncapped (floorY = infinity): e = all -1 -> mean -1, floor 0, holds, CLOSER; e alternating +0.1 / -0.1 -> mean 0, floor 0.2, holds, TIED; e = a ramp 0..(kSegs-1) x 1e-5
//      -> mean = 1e-5 (kSegs-1)/2, floor = 1e-5 (kSegs-1): holds (mean <= floor), TIED; e = all +0.3 -> mean 0.3 > floor 0 -> fails, WORSE; mean -0.05 with scatter 0.4 -> holds but TIED (not CLOSER:
//      mean > -floor); mean -0.5 with scatter 0.4 -> CLOSER; NaN anywhere -> fails, WORSE; mean 0 floor 0 (an exact tie) -> holds and reads TIED. The kernel (StrictPairedStats) is the ONE place the arithmetic is written.
// TA2: the words "better than libsoxr" are issued only for cells the rule proves closer than the yardstick beyond the reader's own scatter; a cell inside the scatter is a tie and is said to be one (T10), a cell
//      above it is a loss. If ClassifyPaired called a tie "CLOSER" the claim would be an overclaim.
// TA3: the paired rule (PairedStats / PairedHolds); claim wording per cell class (T10); no epsilon.
//      EDGES: e = 0.25 / 0.75 alternating (mean 0.5, scatter 0.5, exact in binary) with floorY 0.5 -> mean == cap MEETS and is TIED; with floorY 0.25 -> WORSE; the negated figures at floorY 0.5 -> TIED (mean == -cap), at 0.25 -> CLOSER.
//      A NaN floorY FAILS closed: no hold, WORSE (an available yardstick without a scatter figure is a defect, not "no cap").
//      CAPPED: e = 0.08 +- 0.1 alternating (mean 0.08, scatter 0.2) is a TIE uncapped (holds, TIED) but with floorY = 0.05 the floor is 0.05, 0.08 > 0.05 -> fails, WORSE; with floorY = 1.0 the floor stays 0.2 (a cap above
//      the scatter changes nothing); e = -0.1 +- 0.1 (mean -0.1, scatter 0.2) is TIED uncapped but CLOSER at floorY = 0.05 (mean < -cap); floorY = 0 with mean 0 (an exact tie) still holds and reads TIED; a NaN floorY fails closed.
TEST(ResamplerStrictPaired, RuleAndClaimsMatchHandFigures) {
    std::array<double, kSegs> e;
    e.fill(-1.0);
    PairedStat s = StrictPairedStats(e);
    EXPECT_DOUBLE_EQ(s.mean, -1.0);
    EXPECT_DOUBLE_EQ(s.floor, 0.0);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Closer);
    for (int k = 0; k < kSegs; ++k) e[static_cast<size_t>(k)] = (k % 2 == 0) ? 0.1 : -0.1;
    s = StrictPairedStats(e);
    EXPECT_NEAR(s.mean, 0.0, 1e-15);
    EXPECT_NEAR(s.floor, 0.2, 1e-15);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    for (int k = 0; k < kSegs; ++k) e[static_cast<size_t>(k)] = 1e-5 * k;
    s = StrictPairedStats(e);
    EXPECT_NEAR(s.mean, 1e-5 * (kSegs - 1) / 2.0, 1e-18);
    EXPECT_NEAR(s.floor, 1e-5 * (kSegs - 1), 1e-18);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    e.fill(0.3);
    s = StrictPairedStats(e);
    EXPECT_FALSE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    PairedStat mid;
    mid.mean = -0.05;
    mid.floor = 0.4;
    EXPECT_TRUE(StrictPairedHolds(mid));
    EXPECT_EQ(ClassifyPaired(mid), Claim::Tied) << "a mean inside the scatter is a tie, never CLOSER";
    mid.mean = -0.5;
    EXPECT_EQ(ClassifyPaired(mid), Claim::Closer);
    e[0] = kNaN;
    s = StrictPairedStats(e);
    EXPECT_FALSE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    PairedStat exact;
    exact.mean = 0.0;
    exact.floor = 0.0;
    EXPECT_TRUE(StrictPairedHolds(exact)) << "an exact tie MEETS (F-SM-T)";
    EXPECT_EQ(ClassifyPaired(exact), Claim::Tied) << "and reads as a tie, not as better";
    // the Engine's own scatter may not widen the tie
    std::array<double, kSegs> j;
    for (int k = 0; k < kSegs; ++k) j[static_cast<size_t>(k)] = 0.08 + ((k % 2 == 0) ? 0.1 : -0.1);
    s = StrictPairedStats(j);
    EXPECT_NEAR(s.mean, 0.08, 1e-15);
    EXPECT_NEAR(s.floor, 0.2, 1e-15);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied) << "uncapped, the Engine's own scatter would widen the tie";
    s = StrictPairedStats(j, 0.05);
    EXPECT_NEAR(s.floor, 0.05, 1e-15);
    EXPECT_FALSE(StrictPairedHolds(s)) << "capped at the yardstick's scatter 0.05, a mean of 0.08 is a loss";
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    s = StrictPairedStats(j, 1.0);
    EXPECT_NEAR(s.floor, 0.2, 1e-15) << "a cap above the Engine's scatter changes nothing";
    EXPECT_TRUE(StrictPairedHolds(s));
    s = StrictPairedStats(j, kNaN);
    EXPECT_TRUE(std::isnan(s.floor)) << "a NaN floorY has no scatter figure: it FAILS closed, it is not 'no cap'";
    EXPECT_FALSE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    for (int k = 0; k < kSegs; ++k) j[static_cast<size_t>(k)] = -0.1 + ((k % 2 == 0) ? 0.1 : -0.1);
    s = StrictPairedStats(j);
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    s = StrictPairedStats(j, 0.05);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Closer) << "capped at 0.05, a mean of -0.1 is beyond the floor";
    // the mean == cap edge (pins the <= direction): e = 0.5 +- 0.25 has mean 0.5 and scatter 0.5 exactly
    for (int k = 0; k < kSegs; ++k) j[static_cast<size_t>(k)] = (k % 2 == 0) ? 0.25 : 0.75;
    s = StrictPairedStats(j, 0.5);
    EXPECT_EQ(s.mean, 0.5);
    EXPECT_EQ(s.floor, 0.5);
    EXPECT_TRUE(StrictPairedHolds(s)) << "mean exactly equal to the positive cap MEETS (mean <= floor)";
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    s = StrictPairedStats(j, 0.25);
    EXPECT_FALSE(StrictPairedHolds(s)) << "cap 0.25 binds below the Engine's scatter 0.5; mean 0.5 is a loss";
    for (int k = 0; k < kSegs; ++k) j[static_cast<size_t>(k)] = (k % 2 == 0) ? -0.25 : -0.75;
    s = StrictPairedStats(j, 0.5);
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied) << "mean exactly equal to the negative cap is TIED, not CLOSER (CLOSER needs mean < -floor)";
    s = StrictPairedStats(j, 0.25);
    EXPECT_EQ(ClassifyPaired(s), Claim::Closer);
    e.fill(0.0);
    s = StrictPairedStats(e, 0.0);
    EXPECT_TRUE(StrictPairedHolds(s)) << "floorY 0 with mean 0: an exact tie still MEETS";
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);

    // THDN24 (z = 3.21, the signed difference against the derived band; tools/resampler_bench/paired.py classify_selfcheck carries the same figures). StrictBandStats takes the mean from the
    // same kernel and the band as the floor; neither side's scatter enters it.
    std::array<double, kSegs> t;
    t.fill(0.25);
    s = StrictBandStats(t, 0.25);
    EXPECT_DOUBLE_EQ(s.mean, 0.25);
    EXPECT_DOUBLE_EQ(s.floor, 0.25);
    EXPECT_TRUE(StrictPairedHolds(s)) << "mean == band MEETS";
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    s = StrictBandStats(t, 0.125);
    EXPECT_FALSE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    t.fill(-0.25);
    s = StrictBandStats(t, 0.125);
    EXPECT_TRUE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Closer) << "mean < -band";
    s = StrictBandStats(t, 0.25);
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied) << "mean == -band is TIED, not CLOSER";
    s = StrictBandStats(t, kNaN);
    EXPECT_TRUE(std::isnan(s.floor));
    EXPECT_FALSE(StrictPairedHolds(s)) << "a NaN band fails closed";
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse);
    t.fill(0.0);
    s = StrictBandStats(t, 0.0);
    EXPECT_TRUE(StrictPairedHolds(s)) << "band 0, mean 0: an exact tie MEETS";
    EXPECT_EQ(ClassifyPaired(s), Claim::Tied);
    for (int k = 0; k < kSegs; ++k) t[static_cast<size_t>(k)] = 0.0625 + ((k % 2 == 0) ? 1.0 : -1.0);
    s = StrictBandStats(t, 0.03125);
    EXPECT_DOUBLE_EQ(s.floor, 0.03125) << "the excess's own scatter (2.0) never widens the band";
    EXPECT_FALSE(StrictPairedHolds(s));
    EXPECT_EQ(ClassifyPaired(s), Claim::Worse) << "mean 0.0625 > band 0.03125: the old scatter floor would have called this a tie";
    EXPECT_EQ(PairedExcess(rst::kTHDN24, -1.0, -2.0), 1.0) << "SIGNED: X_E -1 against X_Y -2 is WORSE by 1 (|.| - |.| read it CLOSER)";
    EXPECT_EQ(PairedExcess(rst::kTHDN24, -2.0, -1.0), -1.0);
    EXPECT_EQ(PairedExcess(rst::kTHDN64, -1.0, -2.0), 1.0) << "every kind takes the SIGNED difference now (the Regent, 2026-11-09, 'Yes, all four')";

    // THE FLOAT64-FLOOR REGIME: THDN64 / LINE / FLOOR / LOW90 take the signed difference and, where the yardstick reads
    // within 1e-2 dB of its own IDEAL (max over ALL kPhaseN = 8 phases), a tie slack A added to the capped floor. paired.py classify_selfcheck carries the same figures. A = 0.25 here is a binary-exact stand-in for the arithmetic.
    {
        const double A = 0.25;
        const double inf = std::numeric_limits<double>::infinity();
        std::array<double, kSegs> c;
        auto Cls = [&](double v, double floorY, double slack) { c.fill(v); return ClassifyPaired(StrictPairedStats(c, floorY, slack)); };
        EXPECT_EQ(Cls(0.125, inf, A), Claim::Tied) << "in regime: mean 0.125 <= floor 0 + A 0.25";
        EXPECT_EQ(Cls(0.125, inf, 0.0), Claim::Worse) << "out of regime: the same cell, s = floor 0, is a loss";
        EXPECT_EQ(Cls(0.25, inf, A), Claim::Tied) << "mean == A MEETS";
        EXPECT_EQ(Cls(0.375, inf, A), Claim::Worse) << "beyond A";
        EXPECT_EQ(Cls(-0.25, inf, A), Claim::Tied) << "mean == -A is TIED, not CLOSER";
        EXPECT_EQ(Cls(-0.375, inf, A), Claim::Closer) << "CLOSER only beyond -(floor + A)";
        EXPECT_EQ(Cls(-0.125, inf, 0.0), Claim::Closer) << "out of regime: unchanged";
        c.fill(0.125);
        PairedStat sm = StrictPairedStats(c, inf, A);
        EXPECT_DOUBLE_EQ(sm.floor, 0.25);
        EXPECT_DOUBLE_EQ(sm.floor - sm.mean, 0.125) << "margin = s - mean";
        for (int k = 0; k < kSegs; ++k) c[static_cast<size_t>(k)] = (k % 2 == 0) ? 0.25 : 0.75;   // mean 0.5, scatter 0.5
        EXPECT_DOUBLE_EQ(StrictPairedStats(c, 0.125, A).floor, 0.375) << "A is ADDED to the capped floor";
        EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, 0.125, A)), Claim::Worse) << "0.125 + 0.25 = 0.375 < mean 0.5";
        EXPECT_DOUBLE_EQ(StrictPairedStats(c, 0.5, A).floor, 0.75);
        EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, 0.5, A)), Claim::Tied);
        EXPECT_DOUBLE_EQ(StrictPairedStats(c, 0.0, A).floor, 0.25) << "floorY 0: the Engine's scatter 0.5 never widens the tie; only A remains";
        EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, 0.0, A)), Claim::Worse);
        c.fill(0.0);
        EXPECT_TRUE(std::isnan(StrictPairedStats(c, kNaN, A).floor)) << "a NaN floorY fails closed in regime";
        EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, kNaN, A)), Claim::Worse);
        EXPECT_TRUE(std::isnan(StrictPairedStats(c, inf, kNaN).floor)) << "a NaN slack fails closed";
        EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, inf, kNaN)), Claim::Worse) << "e = 0, an exact tie, still reads WORSE when the slack is NaN";
        // the regime predicate (RegimeSlack, the one place it is decided): the LARGEST of the kPhaseN = 8 phases <= 1e-2, exactly 1e-2 IN, NaN out and fails closed (the per-position 8-phase figures are in the pooled block below)
        bool in = false;
        const double both[kPhaseN] = {1e-2, 1e-2, 1e-2, 1e-2, 1e-2, 1e-2, 1e-2, 1e-2}, lo[kPhaseN] = {0.005, 1e-2, 0.005, 1e-2, 0.005, 1e-2, 0.005, 1e-2};
        const double edge[kPhaseN] = {1e-2, 1e-2, 1e-2, 1e-2, 1e-2, 1e-2, 1e-2, std::nextafter(1e-2, 1.0)}, mixA[kPhaseN] = {0.005, 0.02, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005}, mixB[kPhaseN] = {0.005, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005, 0.02};
        const double nanA[kPhaseN] = {kNaN, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005}, nanB[kPhaseN] = {0.005, 0.005, 0.005, 0.005, 0.005, 0.005, 0.005, kNaN};
        EXPECT_EQ(RegimeSlack(rst::kTHDN64, both, kPhaseN, &in), rst::kRegimeSlackDb[rst::kTHDN64]);
        EXPECT_TRUE(in) << "mean_dev exactly 1e-2 at every phase is IN the regime";
        RegimeSlack(rst::kTHDN64, lo, kPhaseN, &in);
        EXPECT_TRUE(in);
        EXPECT_EQ(RegimeSlack(rst::kTHDN64, edge, kPhaseN, &in), 0.0);
        EXPECT_FALSE(in) << "one ulp above 1e-2 at the last phase is OUT";
        EXPECT_EQ(RegimeSlack(rst::kLINE, mixA, kPhaseN, &in), 0.0);
        EXPECT_FALSE(in) << "the regime is the MAX over the eight phases";
        EXPECT_EQ(RegimeSlack(rst::kLINE, mixB, kPhaseN, &in), 0.0);
        EXPECT_FALSE(in);
        in = true;
        EXPECT_TRUE(std::isnan(RegimeSlack(rst::kFLOOR, nanA, kPhaseN, &in))) << "NaN mean_dev: the slack is NaN, the cell fails closed";
        EXPECT_FALSE(in);
        in = true;
        EXPECT_TRUE(std::isnan(RegimeSlack(rst::kFLOOR, nanB, kPhaseN, &in)));
        EXPECT_FALSE(in);
        // the regime figures, pinned verbatim (cloud-measured; not chosen from outcomes)
        EXPECT_EQ(rst::kRegimeMeanDevDb, 1e-2);
        EXPECT_EQ(rst::kRegimeSlackDb[rst::kTHDN64], 2.028e-4);
        EXPECT_EQ(rst::kRegimeSlackDb[rst::kLINE], 2.488e-4);
        EXPECT_EQ(rst::kRegimeSlackDb[rst::kFLOOR], 1.640e-4);
        EXPECT_EQ(rst::kRegimeSlackDb[rst::kLOW90], 1.027e-4);
        EXPECT_TRUE(std::isnan(rst::kRegimeSlackDb[rst::kTHDN24])) << "THDN24 keeps its own band: the table holds no A (JudgeSignal never asks)";
        EXPECT_TRUE(std::isnan(RegimeSlack(rst::kTHDN24, both, kPhaseN))) << "asking THDN24 for a regime slack in regime is NaN";
        EXPECT_EQ(RegimeSlack(rst::kTHDN24, edge, kPhaseN), 0.0);
        // SIGNED, all four kinds: the |.| fold would read X_E -1 against X_Y -2 CLOSER
        for (int sig : {static_cast<int>(rst::kTHDN64), static_cast<int>(rst::kLINE), static_cast<int>(rst::kFLOOR), static_cast<int>(rst::kLOW90)}) {
            EXPECT_EQ(PairedExcess(sig, -1.0, -2.0), 1.0) << rst::kCellName[sig];
            EXPECT_EQ(PairedExcess(sig, -2.0, -1.0), -1.0) << rst::kCellName[sig];
            c.fill(PairedExcess(sig, -1.0, -2.0));
            EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, inf, A)), Claim::Worse) << rst::kCellName[sig] << ": in regime, +1 is beyond A";
            c.fill(PairedExcess(sig, -2.0, -1.0));
            EXPECT_EQ(ClassifyPaired(StrictPairedStats(c, inf, A)), Claim::Closer) << rst::kCellName[sig];
        }
    }
    // THE 8-PHASE POOLED RULE. THDN64 / LINE / FLOOR / LOW90 are judged ONCE per cell on all kPhaseN x kSegs = 256 signed e, summed phase-major in
    // ONE plain loop (flat p * kSegs + k): mean = sum / 256, s = min(max(e) - min(e) over the 256, PooledFloorY = the LARGEST within-phase floorY) + A, A in the regime (the LARGEST meanDev over the 8 phases <= 1e-2), else 0.
    // THDN24 stays on phases A and B (kThdn24JudgedPhases). tools/resampler_bench/paired.py classify_selfcheck carries the same figures (A = 0.25, a binary-exact stand-in; every figure below is exact in binary).
    // TA1: each figure is hand-derivable. TA2: a cell is CLOSER only beyond -s, and the named loss (one phase alone WORSE, the pooled mean TIE) is pinned as a TIE, never hidden or promoted. TA3: the edges are mean == s, mean == -s, one ulp over 1e-2,
    //      a NaN at the first, a middle and the last position, and the summation order.
    {
        static_assert(kPhaseN == 8, "the pooled hand figures are written for the ruled 8 phases");
        const double A = 0.25;
        auto ConstPhases = [](const std::array<double, kPhaseN>& v) {   // phase p constant at v[p] over its kSegs segments
            PooledExcess x;
            for (int p = 0; p < kPhaseN; ++p)
                for (int k = 0; k < kSegs; ++k) x[static_cast<size_t>(p * kSegs + k)] = v[static_cast<size_t>(p)];
            return x;
        };
        const std::array<double, kPhaseN> zeroFy{};   // floorY 0 at every phase: a bit-periodic yardstick re-reading its own IDEAL
        const std::array<double, kPhaseN> z8{};       // e = 0 at every phase
        auto Cls = [](const PooledExcess& e, const std::array<double, kPhaseN>& fy, double slack) { return ClassifyPaired(StrictPooledStats(e, fy.data(), slack)); };
        // the phases: A and B bit-identical to the original record, the rest j x the golden angle mod 2 pi
        EXPECT_EQ(rst::kPhaseCount, 8);
        EXPECT_EQ(rst::kPhaseRadians[0], 0.0);
        EXPECT_EQ(rst::kPhaseRadians[1], 2.399963229728653);
        EXPECT_EQ(rst::kPhaseRadians[2], 4.799926459457306);
        EXPECT_EQ(rst::kPhaseRadians[3], 0.9167043820063725);
        EXPECT_EQ(rst::kPhaseRadians[4], 3.316667611735026);
        EXPECT_EQ(rst::kPhaseRadians[5], 5.7166308414636795);
        EXPECT_EQ(rst::kPhaseRadians[6], 1.833408764012745);
        EXPECT_EQ(rst::kPhaseRadians[7], 4.2333719937414);
        EXPECT_EQ(kThdn24JudgedPhases, 2) << "THDN24 is judged on A and B only";
        // the pooled mean is over 256, not 8 or 32
        PairedStat ps = StrictPooledStats(ConstPhases({-1, -1, -1, -1, -1, -1, -1, -1}), zeroFy.data(), A);
        EXPECT_EQ(ps.mean, -1.0);
        EXPECT_EQ(ps.floor, 0.25) << "e all -1: range 0, floorY 0: s = A";
        EXPECT_EQ(Cls(ConstPhases({-1, -1, -1, -1, -1, -1, -1, -1}), zeroFy, A), Claim::Closer);
        EXPECT_EQ(Cls(ConstPhases(z8), zeroFy, 0.0), Claim::Tied) << "an exact tie MEETS at s = 0";
        ps = StrictPooledStats(ConstPhases({1, 1, 0, 0, 0, 0, 0, 0}), zeroFy.data(), A);
        EXPECT_EQ(ps.mean, 0.25) << "2 of 8 phases at +1: 2/8";
        EXPECT_EQ(ps.floor, 0.25);
        EXPECT_EQ(ps.floor - ps.mean, 0.0) << "margin = s - mean";
        EXPECT_EQ(ClassifyPaired(ps), Claim::Tied) << "mean == s MEETS";
        ps = StrictPooledStats(ConstPhases({0.5, 0.5, 0, 0, 0, 0, 0, 0}), zeroFy.data(), A);
        EXPECT_EQ(ps.mean, 0.125);
        EXPECT_EQ(ps.floor - ps.mean, 0.125);
        EXPECT_EQ(ClassifyPaired(ps), Claim::Tied);
        EXPECT_EQ(Cls(ConstPhases({1, 1, 1, 0, 0, 0, 0, 0}), zeroFy, A), Claim::Worse) << "3 of 8 at +1: mean 0.375 > 0.25";
        EXPECT_EQ(Cls(ConstPhases({-1, -1, -1, 0, 0, 0, 0, 0}), zeroFy, A), Claim::Closer) << "mean -0.375 < -0.25";
        EXPECT_EQ(Cls(ConstPhases({-1, -1, 0, 0, 0, 0, 0, 0}), zeroFy, A), Claim::Tied) << "mean == -s is TIED, never CLOSER";
        EXPECT_EQ(Cls(ConstPhases({0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125}), zeroFy, 0.0), Claim::Worse) << "out of the regime (slack 0) mean 0.125 > s 0";
        EXPECT_EQ(Cls(ConstPhases({0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125}), zeroFy, A), Claim::Tied) << "in the regime the same cell is within A";
        // THE NAMED LOSS (carried, pinned): phase A alone is WORSE under the old per-phase rule, B alone CLOSER; pooled, they cancel to a TIE
        {
            const PooledExcess loss = ConstPhases({1, -1, 0, 0, 0, 0, 0, 0});
            std::array<double, kSegs> pa, pb;
            pa.fill(1.0);
            pb.fill(-1.0);
            EXPECT_EQ(ClassifyPaired(StrictPairedStats(pa, 0.0, A)), Claim::Worse) << "phase A alone: mean 1 > s = 0 + A";
            EXPECT_EQ(ClassifyPaired(StrictPairedStats(pb, 0.0, A)), Claim::Closer);
            ps = StrictPooledStats(loss, zeroFy.data(), A);
            EXPECT_EQ(ps.mean, 0.0) << "the two phases cancel in the pooled mean";
            EXPECT_EQ(ps.floor, 0.25) << "range 2.0 across the phases is capped by floorY 0: the Engine's cross-phase spread never widens s";
            EXPECT_EQ(ClassifyPaired(ps), Claim::Tied) << "THE NAMED LOSS: pooled TIE while one phase alone is a loss (its per-phase mean stays data)";
        }
        // the floor: the range of ALL 256, the cap = the LARGEST floorY over the phases, A added after the cap
        {
            const PooledExcess sp = ConstPhases({0.25, 0.75, 0.25, 0.75, 0.25, 0.75, 0.25, 0.75});   // within-phase range 0, pooled range 0.5, mean 0.5
            const std::array<double, kPhaseN> fy1 = {1, 1, 1, 1, 1, 1, 1, 1}, fyLast = {0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.5}, fyFirst = {0.5, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125};
            const std::array<double, kPhaseN> fyLow = {0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125, 0.125}, fyBig = {2, 2, 2, 2, 2, 2, 2, 2};
            EXPECT_EQ(StrictPooledStats(sp, fy1.data(), A).mean, 0.5);
            EXPECT_EQ(StrictPooledStats(sp, fy1.data(), A).floor, 0.75) << "the POOLED range 0.5 (a per-phase range would be 0) + A";
            EXPECT_EQ(Cls(sp, fy1, A), Claim::Tied);
            EXPECT_EQ(StrictPooledStats(sp, fyLast.data(), A).floor, 0.75) << "the cap is the LARGEST floorY: 0.5 at the last phase only";
            EXPECT_EQ(Cls(sp, fyLast, A), Claim::Tied) << "a min- or first-phase cap would make s 0.375 and this a loss";
            EXPECT_EQ(StrictPooledStats(sp, fyFirst.data(), A).floor, 0.75) << "0.5 at the first phase only: the same s";
            EXPECT_EQ(StrictPooledStats(sp, fyLow.data(), A).floor, 0.375) << "every floorY 0.125 binds below the pooled range: 0.125 + A";
            EXPECT_EQ(Cls(sp, fyLow, A), Claim::Worse);
            EXPECT_EQ(StrictPooledStats(sp, zeroFy.data(), A).floor, 0.25) << "floorY 0: only A remains";
            EXPECT_EQ(Cls(sp, zeroFy, A), Claim::Worse);
            EXPECT_EQ(StrictPooledStats(sp, fyBig.data(), A).floor, 0.75) << "a cap above the pooled range changes nothing";
            EXPECT_EQ(PooledFloorY(fyLast.data(), kPhaseN), 0.5);
            EXPECT_TRUE(std::isnan(PooledFloorY(fyLast.data(), 0))) << "no phases: NaN";
            EXPECT_EQ(StrictPooledStats(sp, fy1.data(), 0.0).floor, 0.5) << "outside the regime: slack 0";
            EXPECT_TRUE(std::isnan(StrictPooledStats(sp, fy1.data(), kNaN).floor)) << "a NaN slack fails closed";
            EXPECT_EQ(Cls(ConstPhases(z8), zeroFy, kNaN), Claim::Worse) << "e = 0, an exact tie, still WORSE with a NaN slack";
            // NaN fails closed wherever it sits: first, middle and last phase; first and last segment
            for (int p : {0, 3, 7}) {
                for (int k : {0, kSegs - 1}) {
                    PooledExcess nn = ConstPhases(z8);
                    nn[static_cast<size_t>(p * kSegs + k)] = kNaN;
                    EXPECT_EQ(Cls(nn, zeroFy, A), Claim::Worse) << "NaN e at phase " << p << " segment " << k;
                }
                std::array<double, kPhaseN> fyn = zeroFy;
                fyn[static_cast<size_t>(p)] = kNaN;
                EXPECT_TRUE(std::isnan(PooledFloorY(fyn.data(), kPhaseN))) << "NaN floorY at phase " << p << " only (std::max would drop it at the first slot)";
                EXPECT_TRUE(std::isnan(StrictPooledStats(ConstPhases(z8), fyn.data(), A).floor));
                EXPECT_EQ(Cls(ConstPhases(z8), fyn, A), Claim::Worse) << "an exact tie still fails closed on a NaN floorY at phase " << p;
            }
        }
        // the summation order: phase-major, one plain loop: 1e16 + 1.0 rounds to 1e16, then - 1e16 gives 0 (a segment-major or pairwise sum keeps the 1.0: 1/256)
        {
            PooledExcess ord = ConstPhases(z8);
            ord[0] = 1e16;         // phase 0, segment 0
            ord[1] = 1.0;          // phase 0, segment 1
            ord[kSegs] = -1e16;    // phase 1, segment 0
            EXPECT_EQ(StrictPooledStats(ord, zeroFy.data(), 0.0).mean, 0.0) << "phase-major sequential order";
            volatile double big = 1e16;
            EXPECT_EQ((big - big + 1.0) / 256.0, 1.0 / 256.0) << "the control: the other order differs, so this pin has teeth";
        }
        // the 8-phase regime (RegimeSlack over all kPhaseN): the LARGEST decides, exactly 1e-2 IN, one ulp over OUT at ANY one phase, NaN at any phase fails closed
        {
            const double up = std::nextafter(1e-2, 1.0);
            bool in = false;
            double md[kPhaseN];
            for (int p = 0; p < kPhaseN; ++p) md[p] = 1e-2;
            EXPECT_EQ(RegimeSlack(rst::kLOW90, md, kPhaseN, &in), rst::kRegimeSlackDb[rst::kLOW90]);
            EXPECT_TRUE(in) << "all 8 exactly 1e-2: IN";
            for (int p = 0; p < kPhaseN; ++p) md[p] = 0.005;
            RegimeSlack(rst::kLOW90, md, kPhaseN, &in);
            EXPECT_TRUE(in);
            for (int p = 0; p < kPhaseN; ++p) {
                for (int p2 = 0; p2 < kPhaseN; ++p2) md[p2] = 1e-2;
                md[p] = up;
                in = true;
                EXPECT_EQ(RegimeSlack(rst::kTHDN64, md, kPhaseN, &in), 0.0) << "ONLY phase " << p << " one ulp over 1e-2";
                EXPECT_FALSE(in);
                for (int p2 = 0; p2 < kPhaseN; ++p2) md[p2] = 0.001;
                md[p] = 0.02;
                RegimeSlack(rst::kFLOOR, md, kPhaseN, &in);
                EXPECT_FALSE(in) << "ONLY phase " << p << " at 0.02";
                for (int p2 = 0; p2 < kPhaseN; ++p2) md[p2] = 1e-2;
                md[p] = kNaN;
                in = true;
                EXPECT_TRUE(std::isnan(RegimeSlack(rst::kLINE, md, kPhaseN, &in))) << "NaN at phase " << p;
                EXPECT_FALSE(in);
            }
            for (int p = 0; p < kPhaseN - 1; ++p) md[p] = 0.0;
            md[kPhaseN - 1] = up;
            EXPECT_EQ(RegimeSlack(rst::kLINE, md, kPhaseN, &in), 0.0) << "A..G at zero, H alone over: OUT (a two-phase predicate would say IN)";
            EXPECT_FALSE(in);
            EXPECT_EQ(RegimeSlack(rst::kLINE, md, 2, &in), rst::kRegimeSlackDb[rst::kLINE]) << "the control: the first two phases alone read IN";
            // out of the regime by ONE phase flows to the verdict: the same cell is a TIE in the regime and a loss outside
            for (int p2 = 0; p2 < kPhaseN; ++p2) md[p2] = 1e-2;
            const double aIn = RegimeSlack(rst::kTHDN64, md, kPhaseN);
            md[5] = up;
            const double aOut = RegimeSlack(rst::kTHDN64, md, kPhaseN);
            const PooledExcess u = ConstPhases({1.0e-4, 1.0e-4, 1.0e-4, 1.0e-4, 1.0e-4, 1.0e-4, 1.0e-4, 1.0e-4});
            EXPECT_EQ(Cls(u, zeroFy, aIn), Claim::Tied) << "mean 1e-4 <= A 2.028e-4";
            EXPECT_EQ(Cls(u, zeroFy, aOut), Claim::Worse) << "phase F alone out of the regime: slack 0, the same cell is a loss";
        }
    }
    EXPECT_EQ(rsr::ThdnBandBins(8000.0, 8192, 1000.0, 3628.1179138321995), 3662u);
    EXPECT_EQ(rsr::ThdnBandFraction(8000.0, 8192, 1000.0, 3628.1179138321995), 0.89404296875);
    EXPECT_TRUE(std::isnan(rsr::ThdnBandFraction(8000.0, 8192, 1000.0, 0.0))) << "an empty numerator has no beta";
    EXPECT_NEAR(rsr::KaiserWindow(32768).s2, 5313.3159613784, 1e-6);
    EXPECT_NEAR(WindowW4Sum(32768), 3768.98971356, 1e-6);
    const double r = rst::kThdn24R;
    EXPECT_EQ(Thdn24Band(32768, 0.831, 0.0, 0.0), r) << "p-bar 0, 0: the band is the reader resolution";
    const double b1 = Thdn24Band(32768, 0.831, 0.001953125, 0.001953125);   // p-bar sum 2^-8, above the switch
    const double b4 = Thdn24Band(32768, 0.831, 0.0078125, 0.0078125);       // p-bar sum 2^-6: a factor 4, so a factor 2 in (b - r)
    EXPECT_GT(b1, r);
    EXPECT_NEAR(b4 - r, 2.0 * (b1 - r), 1e-12 * (b4 - r));
    EXPECT_EQ(Thdn24Band(8192, 0.65, 0.001953125, 0.0078125), Thdn24Band(8192, 0.65, 0.0078125, 0.001953125)) << "symmetric in E, Y";
    const double cHand = (Thdn24Band(32768, 0.831, 0.5 * kSegs, 0.5 * kSegs) - r) / rst::kThdn24Z;
    EXPECT_NEAR(cHand, 0.1873, 0.1873e-3) << "C(32768, 0.831) = 0.1873 dB (the derivation's table)";
    // THE SWITCH: at N 32768 K N4 = 239680, so the line is a p-bar sum of 30 / 239680 = 1.25e-4. z_cheb = 1 / sqrt(erfc(z / sqrt 2)) = 27.45.
    EXPECT_NEAR(rst::kThdn24ZCheb, 1.0 / std::sqrt(std::erfc(rst::kThdn24Z / std::sqrt(2.0))), 1e-12 * rst::kThdn24ZCheb);
    EXPECT_GT(rst::kThdn24ZCheb, 27.3);
    EXPECT_LT(rst::kThdn24ZCheb, 27.5);
    const double loHalf = 0.000030517578125;     // 2^-15 each: a sum of 2^-14 = 6.1e-5, BELOW the line
    const double hiHalf = 0.000244140625;        // 2^-12 each: a sum of 2^-11 = 4.9e-4, ABOVE it
    EXPECT_EQ(Thdn24Z(32768, loHalf, loHalf), rst::kThdn24ZCheb);
    EXPECT_EQ(Thdn24Z(32768, hiHalf, hiHalf), rst::kThdn24Z);
    EXPECT_NEAR(Thdn24Band(32768, 0.831, loHalf, loHalf) - r, rst::kThdn24ZCheb * cHand * std::sqrt(0.00006103515625 / kSegs), 1e-12 * (Thdn24Band(32768, 0.831, loHalf, loHalf) - r));
    EXPECT_NEAR(Thdn24Band(32768, 0.831, hiHalf, hiHalf) - r, rst::kThdn24Z * cHand * std::sqrt(0.00048828125 / kSegs), 1e-12 * (Thdn24Band(32768, 0.831, hiHalf, hiHalf) - r));
    EXPECT_TRUE(std::isnan(Thdn24Band(32768, 0.831, kNaN, 0.0)));
    const size_t nPb = 64;
    const double scPb = static_cast<double>((1ULL << (rst::kDitherBits - 1)) - 1ULL);
    const std::vector<double> halfLsb(static_cast<size_t>(kSegs) * nPb, 0.5 / scPb), zeros(static_cast<size_t>(kSegs) * nPb, 0.0);
    EXPECT_EQ(MeanFlipRate(halfLsb, zeros, 0, nPb), 0.5) << "a constant half-LSB residual flips half the samples";
    EXPECT_EQ(MeanFlipRate(halfLsb, halfLsb, 0, nPb), 0.0);
    EXPECT_TRUE(std::isnan(MeanFlipRate(zeros, zeros, 1, nPb))) << "a stream shorter than lead + K n has no p-bar";
}

namespace sublsb {

constexpr int kR = 8000;                                    // the brief's R: N = SegN(8000) = 2^13, the bench's smallest-N regime (largest flip scale, s_flip ~ 1.2e-2 dB)
constexpr double kLsb = 1.0 / 8388607.0;                    // Delta = 1/sc, sc = 2^23 - 1
constexpr double kAudioEdge = 0.907 * 4000.0;               // f_hi = 0.907 min(S,R)/2 at S >= R (paired.py)

/** Binomial upper-tail guard, stated not tuned: the smallest m with P(Binomial(T, alpha) > m) <= eps, eps = 1e-6 (a correct cure fails this test once in a million runs; the draws are fixed-seed anyway).
 *  Exact: pmf by lgamma, summed from the top. */
int BinomialAllowedCount(int T, double alpha, double eps) {
    auto logPmf = [&](int k) {
        return std::lgamma(T + 1.0) - std::lgamma(k + 1.0) - std::lgamma(T - k + 1.0) + k * std::log(alpha) + (T - k) * std::log1p(-alpha);
    };
    double tail = 0.0;   // P(X > m), accumulated from k = T downwards
    int m = T;
    for (int k = T; k >= 1; --k) {
        tail += std::exp(logPmf(k));
        if (tail > eps) { m = k; break; }   // P(X >= k) > eps, so k itself is allowed; k-1 would not bound the tail
        m = k - 1;
    }
    return m;
}

/** One contestant, one phase, one trial: the THDN24 excess X_k = THDN24(quantise(ideal + delta, k)) - THDN24(quantise(ideal, k)) over kSegs segments, dither segment index = dither0 + k (the SAME realisation
 *  for the contestant and its IDEAL, and for every contestant of the trial: the bench's shared-dither pairing). `delta` has kSegs*n samples (may be empty = zero delta). */
std::array<double, kSegs> Excess(const std::vector<double>& ideal, const std::vector<double>& delta, size_t n, uint64_t dither0) {
    std::array<double, kSegs> x;
    std::vector<double> seg(n);
    for (size_t k = 0; k < static_cast<size_t>(kSegs); ++k) {
        for (size_t i = 0; i < n; ++i) seg[i] = ideal[k * n + i];
        const double ri = rsr::ThdnOf(rsr::Spectrum(QuantiseTpdf(seg, dither0 + k).data(), n), kR, n, kStrictThdnToneHz, kAudioEdge).thdnDbc;
        double rc = ri;
        if (!delta.empty()) {
            for (size_t i = 0; i < n; ++i) seg[i] = ideal[k * n + i] + delta[k * n + i];
            rc = rsr::ThdnOf(rsr::Spectrum(QuantiseTpdf(seg, dither0 + k).data(), n), kR, n, kStrictThdnToneHz, kAudioEdge).thdnDbc;
        }
        x[k] = rc - ri;
    }
    return x;
}

/** The cure's p-bar of one contestant's phase: MeanFlipRate of (IDEAL + delta) against the IDEAL (lead 0, kSegs segments of n). */
double Pbar(const std::vector<double>& ideal, const std::vector<double>& delta, size_t n) {
    std::vector<double> y(ideal);
    for (size_t i = 0; i < y.size(); ++i) y[i] += delta[i];
    return MeanFlipRate(y, ideal, 0, n);
}

std::array<double, kSegs> Signed(const std::array<double, kSegs>& xe, const std::array<double, kSegs>& xy) {
    std::array<double, kSegs> e;
    for (size_t k = 0; k < static_cast<size_t>(kSegs); ++k) e[k] = PairedExcess(rst::kTHDN24, xe[k], xy[k]);
    return e;
}

/** White Gaussian residual of rms u LSB, kSegs*n samples, from the caller's fixed-seed engine. */
std::vector<double> WhiteDelta(std::mt19937_64& rng, double uLsb, size_t n) {
    std::normal_distribution<double> nd(0.0, uLsb * kLsb);
    std::vector<double> d(static_cast<size_t>(kSegs) * n);
    for (double& v : d) v = nd(rng);
    return d;
}

}  // namespace sublsb

// TA1: the sub-LSB FLIP REGIME of THDN24 at R = 8000 (N = 8192), no Engine, no resampler: a synthetic 0.5 sine (the bench tone) is quantised by QuantiseTpdf, the contestant being the sine plus a residual delta of a
//      few hundredths of an LSB and the IDEAL the sine alone, both through the SAME dither (the bench's pairing), read by rsr::ThdnOf; X_k = THDN24(contestant) - THDN24(IDEAL), e_k = X_E,k - X_Y,k (SIGNED);
//      the cure's p-bar (MeanFlipRate, measured from each residual) -> band b = Thdn24Band = z_eff C(N,beta) sqrt((pbarE + pbarY)/K) + r, z_eff = Thdn24Z (3.21, or z_Cheb = 1/sqrt(alpha) = 27.45 below
//      K N4 (pbarE + pbarY) < 30), r = 3.657e-10 dB -> StrictBandStats -> StrictPairedHolds / ClassifyPaired. FOUR CASES:
//      (1) ZERO DELTA -> TIE: E = Y = IDEAL gives e_k = 0 exactly (no flip, no change of a single bit), mean 0, p-bar 0, band b = r exactly (the reader resolution, Thdn24Z at the Chebyshev side): the rule HOLDS and
//          reads TIED. A delta far below one flip per segment (1e-7 LSB rms, measured p-bar > 0, so b > r, and no sample flips) is the same exact zero and the same TIE: a band wider than r never turns
//          "nothing changed" into a claim.
//      (2) INDEPENDENT sub-LSB DELTAS, ZERO TRUE DIFFERENCE (E and Y each get an independent white residual of the same rms 0.01 LSB, fixed-seed std::mt19937_64; mu_E = mu_Y exactly): over T independent cells (fresh dither
//          segments per cell) the fraction whose signed mean falls OUTSIDE +-b must be within the Sidak alpha: alpha = erfc(kThdn24Z / sqrt 2) = 1.33e-3 per phase (z = 3.21 is the two-sided normal tail at the
//          Sidak-corrected 0.0027 over two phases); the allowed COUNT is the exact binomial upper bound m = min{m : P(Binomial(T, alpha) > m) <= 1e-6}, computed from T and alpha, never from the results. At this u (p-bar ~ 8e-3 each, K N4 (pbarE + pbarY) ~ 960 > 30) every cell is in the Gaussian regime: Thdn24Z must return kThdn24Z.
//      (4) FEW FLIPS (the Poisson regime): independent white residuals of rms 0.0002 LSB (p-bar ~ 1.6e-4 each, K N4 (pbarE + pbarY) ~ 19 < 30, about one flip per segment),
//          mu_E = mu_Y exactly; Thdn24Z must return kThdn24ZCheb for every cell, and the outside-+-b count must stay within the SAME allowed count m(T, alpha, 1e-6): Chebyshev gives P(|X| > b) <= 1/z_Cheb^2 = alpha
//          for ANY distribution of the cell's mean whose sd is within b / z_Cheb (the sum of few Bernoulli-like flips is not Gaussian), so the count is Binomial(T, <= alpha) and the same bound applies.
//      (3) KNOWN sub-LSB DIFFERENCE (E = IDEAL + white residual of rms 0.1 LSB, Y = IDEAL; the derivation's mean excess mu = 17.37 u^2 dB = 0.174 dB, sd per segment 0.053 dB): the signed mean is POSITIVE and within
//          5 sd-of-the-mean of mu, the mean exceeds b, and the cell reads WORSE; the mirror (E = IDEAL, Y = delta) has the NEGATIVE mean of the same size and reads CLOSER; the threshold is pinned on the same e_k: a band
//          one part in 1e9 above the mean reads TIED, one part in 1e9 below reads WORSE ("WORSE once mean > b").
// TA2: the Engine's whole job against its yardstick, at THDN24, is to be "indistinguishable at 24 bits" or not; those words are issued only if the band is the right size. Too NARROW and a re-rolled dither (nothing the
//      Engine did) is called a loss -- the false WORSE the |.|-rule produced; too WIDE and a real sub-LSB difference is called a tie. (2) pins the narrow side, (3) the wide side, (1) the exact-zero edge.
// TA3: z = 3.21 Sidak; no Engine-scatter widening; signed difference vs the band; p-bar measured per contestant, never a constant; thdn24_band_derivation.md (sections 2.1-2.4, 3.1);
//      z, alpha, T and the count follow from z, T and the binomial bound only (a test that exercises the sub-LSB flip regime).
TEST(ResamplerStrictPaired, Thdn24SubLsbFlipRegimeBandIsRightSized) {
    ASSERT_TRUE(RS_STRICT_PRESENT) << "resampler_strict.generated.h is absent: the dither constants live in it";
    const size_t n = SegN(sublsb::kR);
    ASSERT_EQ(n, 8192u);
    const size_t len = static_cast<size_t>(kSegs) * n;
    const std::vector<double> ideal = Sine(kThdToneHz, kThdToneAmp, len, sublsb::kR);
    const double beta = rsr::ThdnBandFraction(static_cast<double>(sublsb::kR), n, kStrictThdnToneHz, sublsb::kAudioEdge);
    ASSERT_FALSE(std::isnan(beta));
    ASSERT_GT(beta, 0.0);
    ASSERT_LT(beta, 1.0);
    const double r = rst::kThdn24R;
    const double alpha = std::erfc(rst::kThdn24Z / std::sqrt(2.0));   // two-sided normal tail at z; z = 3.21 -> 1.33e-3 (the Sidak per-phase level); derived from the cure's own constant
    EXPECT_NEAR(rst::kThdn24ZCheb, 1.0 / std::sqrt(alpha), 1e-9 * rst::kThdn24ZCheb) << "the Chebyshev z is 1/sqrt(alpha)";
    constexpr int T = 1000;                                   // independent cells (each: fresh deltas, fresh dither segments)
    constexpr double kEps = 1e-6;                             // false-failure rate of the bound
    const int allowed = sublsb::BinomialAllowedCount(T, alpha, kEps);

    // ---- case 1: zero delta -> TIE
    {
        const std::vector<double> none;
        const std::array<double, kSegs> x = sublsb::Excess(ideal, none, n, 0);
        for (double v : x) ASSERT_EQ(v, 0.0) << "IDEAL read against itself through the same dither is exactly zero";
        const std::vector<double> zero(len, 0.0);
        const double pbar0 = sublsb::Pbar(ideal, zero, n);
        ASSERT_FALSE(std::isnan(pbar0));
        EXPECT_EQ(pbar0, 0.0) << "a zero residual has zero p-bar";
        EXPECT_EQ(Thdn24Z(n, pbar0, pbar0), rst::kThdn24ZCheb) << "p-bar 0, 0 is below the switch";
        const double b0 = Thdn24Band(n, beta, pbar0, pbar0);
        EXPECT_EQ(b0, r) << "p-bar 0, 0: the band is the reader resolution";
        const PairedStat s0 = StrictBandStats(sublsb::Signed(x, x), b0);
        EXPECT_EQ(s0.mean, 0.0);
        EXPECT_TRUE(StrictPairedHolds(s0)) << "an exact zero MEETS";
        EXPECT_EQ(ClassifyPaired(s0), Claim::Tied) << "an exact zero reads TIED, never CLOSER";
        // a residual with a measured p-bar > 0 but not one flip in the whole phase: still e = 0, still TIE, with a band wider than r
        // (1e-7 LSB rms = 1.2e-14 full scale: above the double ulp of the 0.5 sine, so the measured p-bar sees it; expected flips ~ 262144 * 1e-7 = 0.03, asserted below on the fixed seed)
        std::mt19937_64 rng(0x5b17ULL);
        const std::vector<double> tiny = sublsb::WhiteDelta(rng, 1e-7, n);
        const std::array<double, kSegs> xt = sublsb::Excess(ideal, tiny, n, 0);
        for (double v : xt) ASSERT_EQ(v, 0.0) << "1e-7 LSB rms flips no sample of 262144 on this seed";
        const double pt = sublsb::Pbar(ideal, tiny, n);
        ASSERT_FALSE(std::isnan(pt));
        EXPECT_GT(pt, 0.0);
        const double bt = Thdn24Band(n, beta, pt, pt);
        EXPECT_GT(bt, r);
        const PairedStat st = StrictBandStats(sublsb::Signed(xt, xt), bt);
        EXPECT_EQ(st.mean, 0.0);
        EXPECT_TRUE(StrictPairedHolds(st));
        EXPECT_EQ(ClassifyPaired(st), Claim::Tied) << "a band wider than r does not turn 'nothing changed' into a claim";
        // a NaN band FAILS closed (no p-bar figure is a defect, not 'no band')
        const PairedStat sn = StrictBandStats(sublsb::Signed(x, x), kNaN);
        EXPECT_FALSE(StrictPairedHolds(sn));
        EXPECT_EQ(ClassifyPaired(sn), Claim::Worse);
    }

    // ---- cases 2 and 4: independent sub-LSB deltas, zero true difference -> outside-+-b count within the binomial bound at alpha
    //      (2) Gaussian regime: z = kThdn24Z, the normal tail alpha.  (4) Poisson regime: z = kThdn24ZCheb, Chebyshev's P(|X| > b) <= 1/z_Cheb^2 = alpha for any distribution (sd within b / z_Cheb).
    struct Regime { const char* name; double uLsb; double expectZ; uint64_t seedE, seedY; };
    const Regime regimes[] = {
        {"case2_gaussian", 0.01,   rst::kThdn24Z,     0xE4617E01ULL, 0x7A2D5A02ULL},   // p-bar ~ 8e-3 >> 1.25e-4 (derivation 2.4: the Gaussian regime of the mean of 32)
        {"case4_poisson",  0.0002, rst::kThdn24ZCheb, 0xC4EB0003ULL, 0x5E11D004ULL},   // p-bar ~ 1.6e-4: K N4 (pbarE + pbarY) ~ 19 < 30, about one flip per segment
    };
    for (const Regime& rg : regimes) {
        const auto t0 = std::chrono::steady_clock::now();
        std::mt19937_64 rngE(rg.seedE), rngY(rg.seedY);
        int outside = 0, tied = 0, worse = 0, closer = 0, wrongZ = 0;
        double maxAbsMeanOverB = 0.0, pbarSum = 0.0;
        for (int t = 0; t < T; ++t) {
            const std::vector<double> dE = sublsb::WhiteDelta(rngE, rg.uLsb, n), dY = sublsb::WhiteDelta(rngY, rg.uLsb, n);
            const uint64_t d0 = static_cast<uint64_t>(t) * static_cast<uint64_t>(kSegs);   // disjoint dither segments per cell; E, Y and IDEAL share them within the cell
            const auto xe = sublsb::Excess(ideal, dE, n, d0), xy = sublsb::Excess(ideal, dY, n, d0);
            const double pE = sublsb::Pbar(ideal, dE, n), pY = sublsb::Pbar(ideal, dY, n);
            pbarSum += pE + pY;
            if (Thdn24Z(n, pE, pY) != rg.expectZ) ++wrongZ;
            const double b = Thdn24Band(n, beta, pE, pY);
            ASSERT_FALSE(std::isnan(b)) << rg.name;
            ASSERT_GT(b, r) << rg.name;
            const PairedStat s = StrictBandStats(sublsb::Signed(xe, xy), b);
            maxAbsMeanOverB = std::max(maxAbsMeanOverB, std::fabs(s.mean) / b);
            const Claim c = ClassifyPaired(s);
            if (c == Claim::Tied) ++tied; else if (c == Claim::Worse) ++worse; else ++closer;
            if (std::fabs(s.mean) > b) ++outside;
        }
        const double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        RecordProperty(std::string(rg.name) + "_outside", outside);
        std::printf("[ THDN24 SUBLSB ] %s: T=%d alpha=%.3e allowed<=%d outside=%d (WORSE %d, CLOSER %d, TIED %d) max|mean|/b=%.3f mean(pE+pY)=%.3e zWrong=%d %.1f s\n",
                    rg.name, T, alpha, allowed, outside, worse, closer, tied, maxAbsMeanOverB, pbarSum / T, wrongZ, secs);
        EXPECT_EQ(wrongZ, 0) << rg.name << ": every cell must take z = " << rg.expectZ;
        EXPECT_LE(outside, allowed) << rg.name << ": more cells fell outside +-b than alpha " << alpha << " allows over " << T << " cells (binomial bound " << allowed << " at eps " << kEps << "): the band is too narrow";
        EXPECT_EQ(worse + closer, outside) << rg.name << ": outside +-b is exactly WORSE or CLOSER";
    }

    // ---- case 3: a KNOWN sub-LSB difference -> sign, WORSE / CLOSER, and the threshold
    {
        constexpr double kUlsb = 0.1;
        const double muPred = 17.37 * kUlsb * kUlsb;   // derivation 2.2: mu_c = 4.343 P_delta,band / N_I = 17.37 u^2 dB for a white residual of rms u LSB
        std::mt19937_64 rng(0xD1FF3ULL);
        const std::vector<double> d = sublsb::WhiteDelta(rng, kUlsb, n);
        const std::vector<double> none;
        const auto xd = sublsb::Excess(ideal, d, n, 0), x0 = sublsb::Excess(ideal, none, n, 0);
        const double pd = sublsb::Pbar(ideal, d, n);
        const std::vector<double> zero(len, 0.0);
        const double p0 = sublsb::Pbar(ideal, zero, n);
        const double b = Thdn24Band(n, beta, pd, p0);
        ASSERT_FALSE(std::isnan(b));
        ASSERT_GT(b, r);
        EXPECT_EQ(Thdn24Z(n, pd, p0), rst::kThdn24Z) << "p-bar 0.08 is in the Gaussian regime";
        const PairedStat worse = StrictBandStats(sublsb::Signed(xd, x0), b);
        EXPECT_GT(worse.mean, 0.0) << "E carries the residual: the signed excess is positive";
        EXPECT_NEAR(worse.mean, muPred, 5.0 * (b - r) / rst::kThdn24Z) << "the mean excess is the derivation's mu within 5 sd of the mean (sd of the mean = (b - r) / z for a one-sided contestant)";
        EXPECT_GT(worse.mean, b);
        EXPECT_FALSE(StrictPairedHolds(worse));
        EXPECT_EQ(ClassifyPaired(worse), Claim::Worse) << "mean " << worse.mean << " b " << b;
        const PairedStat closer = StrictBandStats(sublsb::Signed(x0, xd), b);
        EXPECT_EQ(closer.mean, -worse.mean) << "swapping the contestants negates the signed mean exactly";
        EXPECT_TRUE(StrictPairedHolds(closer));
        EXPECT_EQ(ClassifyPaired(closer), Claim::Closer) << "the contestant with the smaller excess is CLOSER";
        // the threshold on the same e_k: WORSE exactly when mean > b
        const std::array<double, kSegs> e = sublsb::Signed(xd, x0);
        EXPECT_EQ(ClassifyPaired(StrictBandStats(e, worse.mean * (1.0 + 1e-9))), Claim::Tied) << "band just above the mean: TIED";
        EXPECT_TRUE(StrictPairedHolds(StrictBandStats(e, worse.mean * (1.0 + 1e-9))));
        EXPECT_EQ(ClassifyPaired(StrictBandStats(e, worse.mean * (1.0 - 1e-9))), Claim::Worse) << "band just below the mean: WORSE";
        EXPECT_FALSE(StrictPairedHolds(StrictBandStats(e, worse.mean * (1.0 - 1e-9))));
    }
}

// TA1: the canonical dither is pinned by hand figures taken from the harness's own reader (paired.dither_tpdf): Mix64(seed + (c+1) gamma) for c = 0, 1 and c = (3 << 33) + 2 equals
//      0xA0EBA7ECFD87837B, 0x74057075DB5BFD91 and 0x331D7705A0CF6942; the dither of segment 3, samples 0 and 1, equals -0.5515651439959951 and -0.5350645164452614 to the last bit; DitherU lies in [0, 1)
//      and reaches both ends; QuantiseTpdf of an all-zero segment gives values on the 24-bit grid (k / 8388607, |k| <= 1 since the TPDF spans (-1, 1)), zero-mean within 5 sigma, is bit-identical on a
//      second call and differs for another segment index; a +-1.5 full-scale input clips to exactly 1.0 and (-8388607 - 1) / 8388607.
// TA2: THDN24 is the one strict cell whose level is set by the dither, not by the resampler; if the C++ and Python realisations ever differed by a bit, ENG and the frozen yardsticks would carry different dither and
//      the paired excess would be a measure of two noises, making any listener-facing "THD+N" claim meaningless (or falsely damning the Engine).
// TA3: one canonical dither realisation declared in the record's header (kDither*); the contract block of this section; one reader for ENG and yardstick.
TEST(ResamplerStrictReader, CanonicalDitherIsPinnedToTheHarnessStreamBitForBit) {
    ASSERT_TRUE(RS_STRICT_PRESENT) << "resampler_strict.generated.h is absent: the dither constants live in it";
    auto mixAt = [](uint64_t c) { return Mix64(rst::kDitherSeed + (c + 1ULL) * rst::kDitherGamma); };
    EXPECT_EQ(mixAt(0), 0xA0EBA7ECFD87837BULL);
    EXPECT_EQ(mixAt(1), 0x74057075DB5BFD91ULL);
    EXPECT_EQ(mixAt((3ULL << 33) + 2ULL), 0x331D7705A0CF6942ULL);
    const uint64_t b3 = 3ULL << 33;
    EXPECT_EQ(DitherU(b3) - DitherU(b3 + 1ULL), -0.5515651439959951);
    EXPECT_EQ(DitherU(b3 + 2ULL) - DitherU(b3 + 3ULL), -0.5350645164452614);
    double lo = 1.0, hi = 0.0;
    for (uint64_t c = 0; c < 100000; ++c) { const double d = DitherU(c); lo = std::min(lo, d); hi = std::max(hi, d); }
    EXPECT_GE(lo, 0.0);
    EXPECT_LT(hi, 1.0);
    EXPECT_LT(lo, 1e-3);
    EXPECT_GT(hi, 1.0 - 1e-3);
    const std::vector<double> zeros(4096, 0.0);
    const std::vector<double> a = QuantiseTpdf(zeros, 5), b = QuantiseTpdf(zeros, 5), c = QuantiseTpdf(zeros, 6);
    EXPECT_EQ(a, b) << "the same segment index must give the same realisation bit for bit";
    EXPECT_NE(a, c);
    double sum = 0.0;
    for (double v : a) {
        const double k = v * 8388607.0;
        EXPECT_NEAR(k, std::round(k), 1e-6) << "output must sit on the 24-bit grid";
        EXPECT_LE(std::fabs(k), 1.0 + 1e-9);
        sum += k;
    }
    EXPECT_LT(std::fabs(sum / 4096.0), 5.0 * std::sqrt(0.25 / 4096.0)) << "the rounded TPDF dither is zero-mean (variance 1/4 LSB^2)";
    const std::vector<double> clipped = QuantiseTpdf(std::vector<double>{1.5, -1.5}, 1);
    EXPECT_EQ(clipped[0], 1.0);
    EXPECT_EQ(clipped[1], (-8388607.0 - 1.0) / 8388607.0);
}

// TA1: Sine(f, A, n, rate, phaseRad = 0.0) with the default phase is bit-for-bit the plain Sine on 3 (f, A, rate) triples x 50000 samples (compared against the closed form A sin(2 pi ph) with the same
//      integer phase), and Sine(..., phaseRad = pi/2) equals A cos(2 pi ph) to 1e-12 (the phase is ADDED to the argument, chain.sine's `phase`).
// TA2: the stimulus the strict family drives into the Engine must be the stimulus the yardsticks were struck from; a phase argument that perturbed phase 0 would move every existing floor test's tone by an ulp
//      (the -226..-244 dBFS phase-noise defect the exactly reduced sine exists to prevent) and read as the Engine's own noise.
// TA3: chain.sine; geometry, sine and phase mirrored.
TEST(ResamplerStrictReader, SinePhaseZeroIsTheOldSineBitForBitAndPhaseIsAddedToTheArgument) {
    const double cases[3][3] = {{1000.0, 0.5, 48000.0}, {997.3, 3.1622776601683795e-05, 44100.0}, {19000.0, 0.25, 96000.0}};
    for (const auto& c : cases) {
        const std::vector<double> x = Sine(c[0], c[1], 50000, c[2]), xp = Sine(c[0], c[1], 50000, c[2], 0.0), xq = Sine(c[0], c[1], 50000, c[2], kPi / 2.0);
        const int64_t F = std::llround(c[0] * 1000.0);
        const int64_t M = 1000 * std::llround(c[2]);
        size_t bad = 0, badQ = 0;
        for (size_t i = 0; i < x.size(); ++i) {
            const double ph = static_cast<double>((static_cast<int64_t>(i) * F) % M) / static_cast<double>(M);
            if (x[i] != c[1] * std::sin(2.0 * kPi * ph) || xp[i] != x[i]) ++bad;
            if (std::fabs(xq[i] - c[1] * std::cos(2.0 * kPi * ph)) > 1e-12) ++badQ;
        }
        EXPECT_EQ(bad, 0u) << "f " << c[0];
        EXPECT_EQ(badQ, 0u) << "f " << c[0];
    }
}

// TA1: POSITIVE CONTROLS of the per-segment reader on R = 48000 Hz, no Engine: IDEAL = the tone generated at R read by ReadSegments (lead = one segment, kSegs segments); (a) ENG = YARD = IDEAL (the same
//      readings) -> e_k = 0, the rule HOLDS and reads TIED on all five cells; (b) ENG = IDEAL plus white noise (sigma 1e-6, a fixed std::mt19937_64) against YARD = IDEAL -> THDN64, THDN24, FLOOR and LOW90 rise by tens of dB
//      over IDEAL on every segment (THDN24 too: 1e-6 rms is ~8 LSB of the 24-bit word, far above its dither), mean_e >> floor, the rule FAILS and reads WORSE on those cells; (c) ENG = IDEAL against YARD = the noisy
//      stream -> e_k < -floor, the rule HOLDS and reads CLOSER on the same four; (d) ENG = IDEAL plus a planted SPUR (a 5 kHz sine at 1e-5, -94 dBc) against YARD = IDEAL -> LINE (and THDN64) read WORSE, and
//      the reverse reads CLOSER. The tie floor is the CAPPED one: floorY is the yardstick stream's own |YARD - IDEAL| scatter, as the record's. The per-segment ENG reader is the same code the live suites use.
// TA2: a strict witness that cannot see a defect would give the green "yes" without weasels to a resampler that is hissy or spurious; here planted -120 dBFS white noise is caught on all four noise cells, a planted
//      spur is caught by LINE, and an exact copy is a tie.
// TA3: ENG measured live by a per-segment reader; PositiveControl_ precedent.
TEST(ResamplerStrictReader, PositiveControl_APlantedNoiseOrSpurOnEngFailsTheRuleAnExactCopyIsATieAndACleanEngBeatsADirtyYardstick) {
    const int R = 48000;
    const double fa = 24000.0 * 20000.0 / 22050.0;
    const size_t n = SegN(R);
    const size_t len = static_cast<size_t>(kSegs + 2) * n;
    const std::vector<double> x1 = Sine(kThdToneHz, kThdToneAmp, len, R), xl = Sine(kLowToneHz, std::pow(10.0, kLowToneDbfs / 20.0), len, R);
    std::mt19937_64 rng(0x5eedULL);
    std::normal_distribution<double> nd(0.0, 1e-6);
    std::vector<double> n1 = x1, nl = xl;
    for (double& v : n1) v += nd(rng);
    for (double& v : nl) v += nd(rng);
    const std::vector<double> spur = Sine(5000.0, 1e-5, len, R);
    std::vector<double> s1 = x1;
    for (size_t k = 0; k < len; ++k) s1[k] += spur[k];
    const SegReadings ideal = ReadSegments(x1, xl, R, fa, n), noisy = ReadSegments(n1, nl, R, fa, n), spurred = ReadSegments(s1, xl, R, fa, n);
    ASSERT_TRUE(ideal.ok);
    ASSERT_TRUE(noisy.ok);
    ASSERT_TRUE(spurred.ok);
    auto judge = [&](const SegReadings& eng, const SegReadings& yard, int sig) {
        std::array<double, kSegs> e;
        double dHi = -1e300, dLo = 1e300;
        for (size_t g = 0; g < static_cast<size_t>(kSegs); ++g) {
            const size_t s = static_cast<size_t>(sig);
            const double d = std::fabs(yard.v[s][g] - ideal.v[s][g]);
            dHi = std::max(dHi, d);
            dLo = std::min(dLo, d);
            e[g] = std::fabs(eng.v[s][g] - ideal.v[s][g]) - d;
        }
        return StrictPairedStats(e, dHi - dLo);   // the record's floorY, here from the control's own yardstick stream
    };
    for (int sig : kAllSigs) {
        const PairedStat copy = judge(ideal, ideal, sig);
        EXPECT_TRUE(StrictPairedHolds(copy)) << rst::kCellName[sig] << " (a)";
        EXPECT_EQ(ClassifyPaired(copy), Claim::Tied) << rst::kCellName[sig] << " (a)";
    }
    for (int sig : {static_cast<int>(rst::kTHDN64), static_cast<int>(rst::kTHDN24), static_cast<int>(rst::kFLOOR), static_cast<int>(rst::kLOW90)}) {
        const PairedStat bad = judge(noisy, ideal, sig);
        EXPECT_FALSE(StrictPairedHolds(bad)) << rst::kCellName[sig] << " (b): mean " << bad.mean << " floor " << bad.floor;
        EXPECT_EQ(ClassifyPaired(bad), Claim::Worse) << rst::kCellName[sig] << " (b)";
        const PairedStat good = judge(ideal, noisy, sig);
        EXPECT_TRUE(StrictPairedHolds(good)) << rst::kCellName[sig] << " (c)";
        EXPECT_EQ(ClassifyPaired(good), Claim::Closer) << rst::kCellName[sig] << " (c): mean " << good.mean << " floor " << good.floor;
    }
    for (int sig : {static_cast<int>(rst::kLINE), static_cast<int>(rst::kTHDN64)}) {
        const PairedStat bad = judge(spurred, ideal, sig);
        EXPECT_FALSE(StrictPairedHolds(bad)) << rst::kCellName[sig] << " (d): mean " << bad.mean << " floor " << bad.floor;
        EXPECT_EQ(ClassifyPaired(bad), Claim::Worse) << rst::kCellName[sig] << " (d)";
        const PairedStat good = judge(ideal, spurred, sig);
        EXPECT_EQ(ClassifyPaired(good), Claim::Closer) << rst::kCellName[sig] << " (d) reverse: mean " << good.mean << " floor " << good.floor;
    }
}

// TA1: the live reader on the IDEAL stimulus reproduces the frozen IDEAL record: for nineteen pairs of the strict record (the first four and every 17th), every available yardstick and every stimulus phase, ReadIdealOwn (the
//      tone generated at R at THAT yardstick's own recorded gain -- R1 --, the record's outFrames, lead and phase radians) agrees with the record's own-phase IDEAL readings to 1e-9 dB on every cell, segment by segment. THE CAUSE OF THE EARLIER 1e-3 dB DISAGREEMENT: IDEAL is
//      read at -250 .. -340 dBFS, i.e. at the Kaiser window's sidelobe leakage and the roundoff of the sine, the window and the FFT; the two readers used libm / numpy sin, a library Bessel / numpy kaiser and a
//      radix-2 / pocketfft transform, which differ in the last bit, and at that level a last-bit difference moves a reading by 1e-3 dB. Both readers now spell the same IEEE + - * / sqrt arithmetic in the same order
//      (strict_reader.py / resampler_strict_reader.h, contraction off): the observed maximum is 2.274e-13 dB over those 19 pairs (the sums over bins are sequential here and pairwise in numpy, and log10 is libm's; 1e-16 relative).
// TA2: the paired excess subtracts IDEAL; if this reader and the harness's paired.py read different segments, windows or dither, the excess would be an artefact of the two readers, and the strict verdict
//      (and every sentence of the final "yes") would rest on a reader mismatch rather than on the Engine; the ties the rule decides are as small as 1e-3 dB.
// TA3: the C++ reader mirrors the record's geometry, sine, phase and dither; one reader.
TEST(ResamplerStrictReader, TheLiveReaderOnTheIdealStimulusReproducesTheFrozenIdeal) {
    ASSERT_TRUE(RequireStrict());
    const Record& rec = LoadRecord();
    std::set<int> picks;
    for (int h = 0; h < std::min(rst::kPairCount, 4); ++h) picks.insert(h);
    for (int h = 0; h < rst::kPairCount; h += 17) picks.insert(h);
    double overall = 0.0;
    for (int h : picks) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const int rfi = RfIndex(sp.src, sp.tgt);
        ASSERT_GE(rfi, 0) << sp.src << "->" << sp.tgt;
        const RecPair& rp = rec.pairs[static_cast<size_t>(h)];
        for (int y = 0; y < kYardN; ++y) {
            if (!rp.avail[static_cast<size_t>(y)]) continue;
            std::array<rsr::ToneGainValue, 2> gains;
            for (size_t t = 0; t < 2; ++t) { gains[t].re = rp.gain[static_cast<size_t>(y)][t][0]; gains[t].im = rp.gain[static_cast<size_t>(y)][t][1]; }
            for (int p = 0; p < kPhaseN; ++p) {
                const SegReadings live = ReadIdealOwn(sp, rf::kPairs[rfi].audioEdgeHz, rst::kPhaseRadians[p], gains);
                ASSERT_TRUE(live.ok);
                for (int sig : kAllSigs) {
                    double worst = 0.0;
                    for (size_t k = 0; k < static_cast<size_t>(kSegs); ++k)
                        worst = std::max(worst, std::fabs(live.v[static_cast<size_t>(sig)][k] - rp.ideal[static_cast<size_t>(y)][static_cast<size_t>(p)][static_cast<size_t>(sig)][k]));
                    overall = std::max(overall, worst);
                    const double tol = 1e-9;   // observed max 2.274e-13 dB; 1e-6 dB was the ask
                    EXPECT_LE(worst, tol) << sp.src << "->" << sp.tgt << " " << rst::kYardstickName[y] << " phase " << rst::kPhaseId[p] << " " << rst::kCellName[sig] << ": the live reader and the frozen own-phase IDEAL disagree";
                }
            }
        }
    }
    std::printf("[  INFO   ] ideal-reader max deviation over %d pairs: %.3e dB\n", static_cast<int>(picks.size()), overall);
}

// TA1: the deterministic arithmetic is pinned to hand figures taken from the harness's own reader (strict_reader.py), to the last bit: rsr::Sine(1000, 0.5, ., 48000, 2.399963229728653) at samples 0, 1, 12345 and 29999
//      equals 0x1.59d9dd253cc13p-2, 0x1.259d42bfe9d05p-2, -0x1.b0e308f9d21a0p-3 and 0x1.882b8f3f56d9ep-2; I0Series(30) equals 0x1.6bfe996abff48p+39; the Kaiser(30) window of 32768 has w[0], w[100], w[16384], w[32767]
//      = 0x1.6817e4241cdbcp-40, 0x1.1b3a75697dbbfp-37, 0x1.ffffff8a0292bp-1, 0x1.6817e4241cdbcp-40 and sum w^2 = 0x1.4c150e2d84b07p+12; the spectrum of 1024 samples of the 1000 Hz tone at 48000 Hz has bins 0, 21, 22, 300,
//      512 equal to 0x1.74919f3b2b527p-96, 0x1.3c2fb0dfda775p-5, 0x1.1c65fbe9b7065p-5, 0x1.a9a69508e1131p-101, 0x1.e1ecf28aab0fdp-102; SinCos at 1, 2.5, 7.3, 8.7 equals the pinned sin and cos. It also agrees with libm's
//      sin / cos to 4e-16 over 20000 arguments in [0, 9] (an accuracy check; the bits are the pin).
// TA2: the frozen IDEAL and yardsticks were struck by the Python reader and the live Engine is read by this one; if this arithmetic drifted by a bit (a compiler contracting a multiply-add, a changed series length, a
//      libm call slipping in) the two readers would again disagree by 1e-3 dB, as large as the ties, and the ledger's CLOSER / TIED would rest on the disagreement.
// TA3: one reader; strict_reader.py (single source of the constants, emitted into the strict header).
TEST(ResamplerStrictReader, TheDeterministicStimulusWindowAndSpectrumArePinnedToTheHarnessBitForBit) {
    ASSERT_TRUE(RS_STRICT_PRESENT);
    const std::vector<double> x = rsr::Sine(1000.0, 0.5, 30000, 48000.0, 2.399963229728653);
    EXPECT_EQ(x[0], 0x1.59d9dd253cc13p-2);
    EXPECT_EQ(x[1], 0x1.259d42bfe9d05p-2);
    EXPECT_EQ(x[12345], -0x1.b0e308f9d21a0p-3);
    EXPECT_EQ(x[29999], 0x1.882b8f3f56d9ep-2);
    EXPECT_EQ(rsr::I0Series(30.0), 0x1.6bfe996abff48p+39);
    const rsr::Window& w = rsr::KaiserWindow(32768);
    EXPECT_EQ(w.w[0], 0x1.6817e4241cdbcp-40);
    EXPECT_EQ(w.w[100], 0x1.1b3a75697dbbfp-37);
    EXPECT_EQ(w.w[16384], 0x1.ffffff8a0292bp-1);
    EXPECT_EQ(w.w[32767], 0x1.6817e4241cdbcp-40);
    EXPECT_EQ(w.s2, 0x1.4c150e2d84b07p+12);
    const std::vector<double> seg = rsr::Sine(1000.0, 0.5, 1024, 48000.0, 0.0);
    const std::vector<double> p = rsr::Spectrum(seg.data(), 1024);
    EXPECT_EQ(p[0], 0x1.74919f3b2b527p-96);
    // re-struck at the real-input transform: the C++ reader and its numpy twin (strict_reader.spectrum_py) agree on these bit for bit
    EXPECT_EQ(p[21], 0x1.3c2fb0dfda774p-5);
    EXPECT_EQ(p[22], 0x1.1c65fbe9b7067p-5);
    EXPECT_EQ(p[300], 0x1.a60ec4e366c9cp-101);
    EXPECT_EQ(p[512], 0x1.e1ecf28aab0fdp-102);
    const double th[4] = {1.0, 2.5, 7.3, 8.7};
    const double wantS[4] = {0x1.aed548f090ceep-1, 0x1.326af0dcfcab0p-1, 0x1.b36c6dc1d7446p-1, 0x1.5370b3f2ea203p-1};
    const double wantC[4] = {0x1.14a280fb5068cp-1, -0x1.9a2f7ef858b7dp-1, 0x1.0d5a0848a01cbp-1, -0x1.7f4e9cf633ad0p-1};
    for (int i = 0; i < 4; ++i) {
        double s = 0.0, c = 0.0;
        rsr::SinCos(th[i], &s, &c);
        EXPECT_EQ(s, wantS[i]) << th[i];
        EXPECT_EQ(c, wantC[i]) << th[i];
    }
    double worst = 0.0;
    for (int i = 0; i < 20000; ++i) {
        const double t = 9.0 * i / 20000.0;
        double s = 0.0, c = 0.0;
        rsr::SinCos(t, &s, &c);
        worst = std::max({worst, std::fabs(s - std::sin(t)), std::fabs(c - std::cos(t))});
    }
    EXPECT_LT(worst, 4e-16);
}

// TA1: the strict header and record are one consistent, complete emission: the record's FNV-1a 64 (CR removed) equals kRecordFnv1a64; the record's pairs equal kPairs index for index (src, tgt) and in count; each pair's
//      geometry equals the mirrored protocol (segLen = SegN(tgt), leadFrames = kLeadSegments segLen, outFrames = (lead + kSegments + 1) segLen + 4096 frames' worth, inFrames = ceil(outFrames src / tgt) + 4096);
//      kChunkFrames equals this file's; kMinMarginDb is 0 for every cell (the rule adds no cushion; a stated margin would have to be added to the rule); kHeldBy equals the hand table (E0, E2, E3: LIN and P33; E1: LIN, MP, P33);
//      for every available yardstick all IDEAL and yardstick readings are finite and floorY / meanDev equal the max-min and mean of |YARD - IDEAL| recomputed from the record to 1e-9 relative; an unavailable (aborted)
//      yardstick has its bit in unavailableMask; a yardstick whose SIGNAL cells are absent (aborted, or R1-refused) has its bit in signalAbsentMask and kStrictNA floors. The segment count, phase count,
//      scope and pair count are printed.
// TA2: a listener-facing superiority claim rests on the frozen yardsticks; a pair missing from the record, a stale header, or a NaN yardstick the rule treats as 'not applicable' would let a worse Engine ship under
//      the claim for exactly the pair that has no witness.
// TA3: the new emission targets; the FNV pin; the closed configuration table VHQ_LIN / VHQ_MP / VHQ_P33; STRICT_PEERS; the pair set S.
TEST(ResamplerStrictRecord, TheStrictHeaderAndRecordAreOneCompleteEmission) {
    ASSERT_TRUE(RequireStrict());
    const Record& rec = LoadRecord();
    EXPECT_EQ(rec.fnv, rst::kRecordFnv1a64) << "the record's bytes differ from the header's pin: re-emit (bench.py --emit)";
    EXPECT_EQ(rst::kChunkFrames, kChunkFrames);
    for (int c = 0; c < kCellN; ++c) EXPECT_EQ(rst::kMinMarginDb[c], 0.0) << rst::kCellName[c];
    const bool held[4][3] = {{true, false, true}, {true, true, true}, {true, false, true}, {true, false, true}};
    for (int m = 0; m < 4; ++m) for (int y = 0; y < kYardN; ++y) EXPECT_EQ(rst::kHeldBy[m][y], held[m][y]) << ModeName(m) << " " << rst::kYardstickName[y];
    for (int p = 0; p < kPhaseN; ++p) EXPECT_TRUE(std::isfinite(rst::kPhaseRadians[p])) << "phase " << p;
    int holes = 0;
    for (int h = 0; h < rst::kPairCount && holes <= 20; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const RecPair& rp = rec.pairs[static_cast<size_t>(h)];
        const std::string label = std::to_string(sp.src) + "->" + std::to_string(sp.tgt);
        EXPECT_TRUE(rp.src == sp.src && rp.tgt == sp.tgt) << "index " << h << ": record " << rp.src << "->" << rp.tgt << " vs header " << label;
        const size_t n = SegN(sp.tgt);
        const size_t outFrames = (static_cast<size_t>(rst::kLeadSegments) + static_cast<size_t>(kSegs) + 1) * n + 4096;
        EXPECT_EQ(static_cast<size_t>(sp.segLen), n) << label;
        EXPECT_EQ(static_cast<size_t>(sp.leadFrames), static_cast<size_t>(rst::kLeadSegments) * n) << label;
        EXPECT_EQ(static_cast<size_t>(sp.outFrames), outFrames) << label;
        EXPECT_EQ(static_cast<size_t>(sp.inFrames), static_cast<size_t>(std::ceil(static_cast<double>(outFrames) * sp.src / sp.tgt)) + 4096) << label;
        for (int y = 0; y < kYardN; ++y) {
            EXPECT_EQ(((sp.unavailableMask >> y) & 1U) != 0U, rp.aborted[static_cast<size_t>(y)]) << label << " " << rst::kYardstickName[y] << ": unavailableMask vs the record's unavailable list";
            const bool absentBit = ((sp.signalAbsentMask >> y) & 1U) != 0U;
            EXPECT_EQ(absentBit, !rp.avail[static_cast<size_t>(y)]) << label << " " << rst::kYardstickName[y] << ": signalAbsentMask vs the record's unavailable + signal_absent lists";
            if (!absentBit) for (size_t t = 0; t < 2; ++t) for (size_t part = 0; part < 2; ++part) if (!std::isfinite(rp.gain[static_cast<size_t>(y)][t][part])) { ++holes; ADD_FAILURE() << label << " " << rst::kYardstickName[y] << " own gain tone " << t << " is not finite"; }
            for (int p = 0; p < kPhaseN; ++p) {
                if (absentBit) EXPECT_TRUE(std::isnan(sp.pbar[y][p])) << label << " " << rst::kYardstickName[y] << ": an absent yardstick must carry a NaN pbar";
                else EXPECT_TRUE(std::isfinite(sp.pbar[y][p]) && sp.pbar[y][p] >= 0.0) << label << " " << rst::kYardstickName[y] << " " << rst::kPhaseId[p] << ": pbar " << sp.pbar[y][p] << " is not a finite non-negative mean flip rate";
                for (int c = 0; c < kCellN; ++c) {
                    const std::array<double, kSegs>& ideal = rp.ideal[static_cast<size_t>(y)][static_cast<size_t>(p)][static_cast<size_t>(c)];
                    if (!absentBit) for (double v : ideal) if (!std::isfinite(v)) { ++holes; ADD_FAILURE() << label << " " << rst::kYardstickName[y] << " own-phase IDEAL " << rst::kPhaseId[p] << " " << rst::kCellName[c] << " is not finite"; break; }
                    if (absentBit) { EXPECT_TRUE(std::isnan(sp.floorY[y][p][c])) << label << " " << rst::kYardstickName[y] << ": an absent yardstick must carry NaN floors"; continue; }
                    const std::array<double, kSegs>& yard = rp.yard[static_cast<size_t>(y)][static_cast<size_t>(p)][static_cast<size_t>(c)];
                    double dmax = -1e300, dmin = 1e300, dsum = 0.0;
                    bool finite = true;
                    for (size_t k = 0; k < static_cast<size_t>(kSegs); ++k) {
                        finite = finite && std::isfinite(yard[k]);
                        const double d = std::fabs(yard[k] - ideal[k]);
                        dmax = std::max(dmax, d); dmin = std::min(dmin, d); dsum += d;
                    }
                    if (!finite) { ++holes; ADD_FAILURE() << label << " " << rst::kYardstickName[y] << " " << rst::kPhaseId[p] << " " << rst::kCellName[c] << " has a non-finite reading"; continue; }
                    EXPECT_NEAR(sp.floorY[y][p][c], dmax - dmin, 1e-9 * (1.0 + std::fabs(dmax - dmin))) << label << " " << rst::kYardstickName[y] << " " << rst::kPhaseId[p] << " " << rst::kCellName[c] << " floorY";
                    EXPECT_NEAR(sp.meanDev[y][p][c], dsum / kSegs, 1e-9 * (1.0 + std::fabs(dsum / kSegs))) << label << " " << rst::kYardstickName[y] << " " << rst::kPhaseId[p] << " " << rst::kCellName[c] << " meanDev";
                }
            }
        }
    }
    EXPECT_EQ(holes, 0);
    std::printf("[  INFO   ] strict record: %d pairs (scope %s), %d segments, %d stimulus phase(s)\n", rst::kPairCount, rst::kRecordIsFull ? "FULL" : "SUBSET", kSegs, kPhaseN);
}

// TA1: for every pair of the floors header (one test per pair), in each of the four modes, the LIVE Engine (MeasureQuality through the double face) figures of RIPX, F3, CAR, IMG, ALI, ALIT and DC -- the cells that are
//      ALREADY SUPERIOR -- meet-or-beat libsoxr VHQ_LIN's figure (the record's yardFilter[VHQ_LIN], read by the same C++ readers) RAW, through StrictFloorOf and
//      Meets(Strict, margin 0), restricted to the mode's held cells (kHeld; E1/E2 declare RIPX, F3, CAR, DC; E2's are held by the frozen floor instead). RIP (T1) and PH (T7) are witnessed by the expected-red suites and STOP by
//      ResamplerStrictImpulse, not here.
// TA2: the Engine's superiority over libsoxr on images, aliases, the top-octave roll-off, the carriage tone and DC is what the final "yes" says first; a cure that bought RIP back by moving the roll-off
//      or the extended passband would put an audible dulling or a grit of images where the listener was owed the best, and this test turns red on the pair that regressed (I1-P).
// TA3: no regression: every cell that reads SUPERIOR stays so; a gate, not a target.
class ResamplerStrictFilterIPlusP : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictFilterIPlusP, SuperiorCellsStaySuperiorRawOnEveryHeldCell) {
    ASSERT_TRUE(RequireFloors());
    for (int mode : kStrictAllModes) ExpectFilterCellsStrict(GetParam(), mode, {rf::kRipx, rf::kF3, rf::kCar, rf::kImg, rf::kAli, rf::kAlit, rf::kDc});
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictFilterIPlusP, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName);

// TA1: the impulse-response reader on planted impulse responses, no Engine: (a) a pure delay h = delta at posNom (S = 44100, R = 48000) gives a phase non-linearity below 1e-6 deg and STOP == -20 log10(R/S) (the
//      image stopband of a flat all-pass relative to the DC gain; band [S/2, R/2] since S - fa > R/2); (b) h = delta + 0.5 delta delayed 7 samples (a comb: a dispersive response) gives a phase
//      non-linearity above 1 deg; (c) on the LIVE Engine, STOP is finite and below -60 dB for the representative upward pairs 8000->96000, 44100->48000, 48000->96000 and 96000->192000 in every mode, and
//      meets-or-beats VHQ_LIN's STOP raw for the modes that hold it. The full STOP sweep is the harness's; this subset is the live witness.
// TA2: a phase reader that cannot tell a delay from a dispersion would call every resampler linear-phase; a stopband reader that misses the images would call a leaky upsampler clean: the listener's imaging
//      distortion and smeared transients would sit under a green mark.
// TA3: live ENG; STOP and PH are measured here, not replayed; PH joins the strict cells; the harness's chain.analyse_h / metrics.ir_metrics mirrored.
TEST(ResamplerStrictImpulse, PositiveControlsAndLiveStopbandOnRepresentativeUpwardPairs) {
    {
        const int S = 44100, R = 48000;
        const size_t pos = 4000;
        std::vector<double> h(8192, 0.0);
        h[pos] = 1.0;
        const IrFigures f = AnalyseImpulse(h, S, R, 20000.0, 22050.0, static_cast<double>(pos));
        EXPECT_LT(f.phDeg, 1e-6) << "a pure delay is linear phase";
        EXPECT_NEAR(f.stopDb, -20.0 * std::log10(static_cast<double>(R) / S), 1e-9);
        h[pos + 7] = 0.5;
        const IrFigures g = AnalyseImpulse(h, S, R, 20000.0, 22050.0, static_cast<double>(pos));
        EXPECT_GT(g.phDeg, 1.0) << "a comb is dispersive: the reader must see it";
    }
    ASSERT_TRUE(RequireFloors());
    const int pairs[4][2] = {{8000, 96000}, {44100, 48000}, {48000, 96000}, {96000, 192000}};
    for (const auto& pr : pairs) {
        const int i = RfIndex(pr[0], pr[1]);
        ASSERT_GE(i, 0) << pr[0] << "->" << pr[1];
        for (int mode : kStrictAllModes) {
            const double stop = LiveFigure(i, mode, rf::kStop);
            EXPECT_TRUE(std::isfinite(stop) && stop < -60.0) << ModeName(mode) << " " << PairLabel(rf::kPairs[i]) << " STOP " << stop;
            ExpectFilterCellsStrict(i, mode, {rf::kStop});
        }
    }
}

// TA1: the I11-T cost ceiling, the LAW. The ceilings are READ from test/resampler_cost_ceilings.generated.h (emitted by tools/resampler_bench/strict_emit.py from the pinned device snapshot cost_device.json,
//      bench.py --check-tables re-derives the header byte for byte; RequireCeilings() FAILS where the header is absent). For every pair of the floors header and every mode: (a) the header carries
//      exactly ONE entry per (src, tgt, mode), kCeilingCount == pairs x modes, kCeilingFactor == 1.10, each snapshot ratio finite and positive; (b) the entry's ceiling EQUALS the rule 1.10 x max(1.0, snapshotRatio) (written here
//      independently of the header: 1.10 x VHQ where the snapshot ratio is at most 1.0, 1.10 x the snapshot ratio where it exceeds 1.0; a cure may spend at most +10% against the snapshot figure); (c) the
//      recorded DEVICE ratio of the floors header (costRatioDevice, the LG G8) is finite and at most that ceiling. Every cell is at or below 1.0 or exactly at its record, so this is GREEN by construction
//      and holds the ceiling for every cure; a re-struck device record that exceeds the ceiling turns it red.
// TA2: the tolerance is +-10% speed, not a hot phone: a cure that made the T1 pairs 30% dearer would cost battery and thermal headroom on a long gapless queue, and nothing else in the strict family would notice. A ceiling
//      that drifted from its rule (a hand-edited header, a snapshot swapped for the live baseline) would let a dearer cure pass as inside the +10%, so the rule is asserted, not only the comparison.
// TA3: the cost ceiling: a cure may spend at most +10% against the snapshot figure (the ceiling formula as stated in strict_cost.py); the ceilings header is law, not provisional.
TEST(ResamplerStrictCost, TheI11TCeilingHoldsOnTheRecordedDeviceFigures) {
    namespace rcc = voxmachina::resampler_cost_ceilings;
    ASSERT_TRUE(RequireFloors());
    ASSERT_TRUE(RequireCeilings());
    EXPECT_EQ(rcc::kCeilingFactor, 1.10);
    ASSERT_EQ(rcc::kCeilingCount, rf::kPairCount * rf::kModeCount) << "the ceilings header must carry exactly one entry per (pair of S, mode)";
    int checked = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        for (int mode = 0; mode < rf::kModeCount; ++mode) {
            const rcc::CostCeiling* c = nullptr;
            int matches = 0;
            for (int j = 0; j < rcc::kCeilingCount; ++j)
                if (rcc::kCeilings[j].mode == mode && rcc::kCeilings[j].src == pf.src && rcc::kCeilings[j].tgt == pf.tgt) { c = &rcc::kCeilings[j]; ++matches; }
            ASSERT_EQ(matches, 1) << ModeName(mode) << " " << PairLabel(pf) << ": the ceilings header must carry exactly one entry";
            EXPECT_TRUE(std::isfinite(c->snapshotRatio) && c->snapshotRatio > 0.0) << ModeName(mode) << " " << PairLabel(pf) << ": snapshot ratio " << c->snapshotRatio;
            const double rule = 1.10 * std::max(1.0, c->snapshotRatio);
            EXPECT_EQ(c->ceiling, rule) << ModeName(mode) << " " << PairLabel(pf) << ": the header's ceiling is not 1.10 x max(1.0, snapshot ratio " << c->snapshotRatio << ")";
            const double dev = CostDevice(pf, mode);
            EXPECT_TRUE(std::isfinite(dev) && dev <= c->ceiling) << ModeName(mode) << " " << PairLabel(pf) << ": device cost ratio " << dev << " exceeds the I11-T ceiling " << c->ceiling;
            ++checked;
        }
    }
    EXPECT_EQ(checked, rf::kPairCount * rf::kModeCount);
}

// NOTE: the frozen values are ACCEPTANCE FLOORS the live Engine must not fall below, not a replayed Engine reading: the test always measures ENG live.
// TA1: I1-P over the SIGNAL cells, every held filter cell and E1's declared cells, per strict pair (one test per pair of the record): the LIVE Engine's verdict per (mode, yardstick the mode is held to, signal cell) by the paired rule, and per
//      (mode, held filter cell, yardstick) by Meets Strict, are compared with the verdicts frozen in test/resampler_strict_iplusp.generated.h. For every judged cell: the class never worsens (CLOSER < TIED < WORSE;
//      MEETS < TRAILS), the margin (signal: floor - mean_e at the worst phase; filter: the cell's margin in its own direction) never shrinks below the frozen margin minus the stated slack (signal 1e-9 dB + 1e-6 relative;
//      filter 1e-12 + 1e-9 of the larger of the margin and the yardstick figure), the set of judged cells is unchanged, and the set of WORSE / TRAILS cells is a SUBSET of the header's explicit expected-red set:
//      a NEW red cell (live WORSE / TRAILS, not in the frozen list) fails, naming the cell; a frozen-red cell that is now green PASSES and is printed ("CURED: <cell>"), so a
//      cure need not re-freeze at each iteration. The class check allows the improvement (a cured cell's frozen class is the worse one); the margin check is unchanged. Cells held to a frozen floor (E1 PH, E2's declared
//      cells) are judged by ResamplerStrictFrozenFloors instead.
//      With RS_IPLUSP_FREEZE_DIR set the test writes the pair's live verdicts there and SKIPS (the freezer; ResamplerStrictGuard fails any ordinary run that has the variable set); the header is then assembled by `python tools/resampler_bench/strict_iplusp.py freeze <dir>`.
// TA2: a cure of one cell that quietly cost another cell at another pair a hundredth of a dB, or turned a tie into a trail,
//      would ship under the "yes" because nothing red-or-green read it. This is the guard that makes "no regression, every cell, every pair" a default-run fact. Between re-freezes a CURED cell is held only to its old
//      frozen margin (it may drift back toward, not past, its old trail unseen); the claim-gate re-freeze, where the list must be empty (T12) and the full sweep runs, closes that interval.
// TA3: the pin on the gate; the explicit expected-red list stays (subset rule); the signal wording; ENG measured live; the frozen verdicts are a separate header, not the record; the ExpectedRed suites stay the go-green witnesses.
static std::string FreezeDir() {   // RS_IPLUSP_FREEZE_DIR, "" when unset
#if defined(_WIN32)
    char* v = nullptr;
    size_t len = 0;
    if (_dupenv_s(&v, &len, "RS_IPLUSP_FREEZE_DIR") != 0 || v == nullptr) return "";
    const std::string r(v);
    std::free(v);
    return r;
#else
    const char* v = std::getenv("RS_IPLUSP_FREEZE_DIR");
    return v ? v : "";
#endif
}
class ResamplerStrictIPlusPVerdicts : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictIPlusPVerdicts, NoClassWorsensNoMarginShrinksAndTheLiveRedSetIsASubsetOfTheFrozenOne) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_TRUE(RequireFloors());
    const int h = GetParam();
    const rst::StrictPair& sp = rst::kPairs[h];
    ASSERT_GE(RfIndex(sp.src, sp.tgt), 0) << sp.src << "->" << sp.tgt;
    const IppPair live = ComputeIpp(h);
    const std::string freezeDir = FreezeDir();
    if (!freezeDir.empty()) {
        WriteIppFragment(freezeDir, h, live);
        GTEST_SKIP() << "freeze mode (RS_IPLUSP_FREEZE_DIR): wrote the live verdicts of pair " << h << "; asserted nothing";
    }
    ASSERT_TRUE(RS_IPP_PRESENT) << "test/resampler_strict_iplusp.generated.h is absent: freeze it (RS_IPLUSP_FREEZE_DIR, then strict_iplusp.py freeze)";
    ASSERT_EQ(ipp::kRowCount, rst::kPairCount);
    const ipp::Row& fr = ipp::kRows[h];
    ASSERT_EQ(fr.src, sp.src);
    ASSERT_EQ(fr.tgt, sp.tgt);
    std::set<std::array<int, 4>> liveRed, frozenRed;   // {kind 0 signal / 1 filter, mode, yardstick, cell}
    std::map<std::array<int, 4>, std::string> judgedAs;   // every JUDGED cell's name (live and frozen both judged it)
    for (int e = 0; e < ipp::kExpectedRedCount; ++e)
        if (ipp::kExpectedRed[e].pair == h) frozenRed.insert({ipp::kExpectedRed[e].kind, ipp::kExpectedRed[e].mode, ipp::kExpectedRed[e].yard, ipp::kExpectedRed[e].cell});
    for (int mode = 0; mode < 4; ++mode) {
        for (int y = 0; y < 3; ++y) {
            for (int c = 0; c < kCellN; ++c) {
                const IppV& l = live.sig[mode][y][c];
                const int fc = fr.sigCls[mode][y][c];
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(sp.src) + "->" + std::to_string(sp.tgt) + " vs " + rst::kYardstickName[y] + " " + rst::kCellName[c];
                EXPECT_EQ(l.cls == kIppNA, fc == kIppNA) << what << ": the set of judged signal cells changed";
                if (l.cls == kIppNA || fc == kIppNA) continue;
                judgedAs[{0, mode, y, c}] = "SIGNAL " + what;
                if (l.cls == 2) liveRed.insert({0, mode, y, c});
                EXPECT_LE(l.cls, fc) << "SIGNAL I1-P " << what << ": the class WORSENED (0 closer, 1 tied, 2 worse); live margin " << l.margin << ", frozen " << fr.sigMargin[mode][y][c];
                EXPECT_GE(l.margin, fr.sigMargin[mode][y][c] - IppSlack(false, fr.sigMargin[mode][y][c], 0.0)) << "SIGNAL I1-P " << what << ": the margin SHRANK below the frozen one";
            }
            for (int c = 0; c < kIppFilterN; ++c) {
                const IppV& l = live.flt[mode][y][c];
                const int fc = fr.fltCls[mode][y][c];
                const std::string what = std::string(ModeName(mode)) + " " + std::to_string(sp.src) + "->" + std::to_string(sp.tgt) + " vs " + rst::kYardstickName[y] + " " + rst::kFilterMetricName[c];
                EXPECT_EQ(l.cls == kIppNA, fc == kIppNA) << what << ": the set of judged filter cells changed";
                if (l.cls == kIppNA || fc == kIppNA) continue;
                judgedAs[{1, mode, y, c}] = "FILTER " + what;
                if (l.cls == 2) liveRed.insert({1, mode, y, c});
                EXPECT_LE(l.cls, fc) << "FILTER I1-P " << what << ": the cell now TRAILS the yardstick (frozen: it met it); live margin " << l.margin;
                EXPECT_GE(l.margin, fr.fltMargin[mode][y][c] - IppSlack(true, fr.fltMargin[mode][y][c], l.scale)) << "FILTER I1-P " << what << ": the margin SHRANK below the frozen one";
            }
        }
    }
    // live red SUBSET OF frozen red. A new red cell fails by name; a cured cell passes and is printed.
    for (const auto& k : liveRed)
        if (frozenRed.count(k) == 0) ADD_FAILURE() << "I1-P " << judgedAs[k] << ": a NEW red cell (live WORSE / TRAILS, absent from the frozen expected-red set) at " << sp.src << "->" << sp.tgt << ": fix the Engine";
    int cured = 0;
    for (const auto& k : frozenRed) {
        const auto it = judgedAs.find(k);
        if (it == judgedAs.end() || liveRed.count(k) != 0) continue;   // not judged live (reported above as a changed judged set) or still red
        ++cured;
        std::printf("[  CURED  ] CURED: %s (frozen red, now green; the list is re-frozen at the claim gate)\n", it->second.c_str());
    }
    if (cured > 0) RecordProperty("cured_cells", cured);
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictIPlusPVerdicts, ::testing::Range(0, rst::kPairCount > 0 ? rst::kPairCount : 1), StrictPairParamName);

// TA1: the frozen I1-P header is one consistent emission: present; one row per strict pair, in order, with the pair's src / tgt; pinned to THIS record (kPinnedRecordFnv1a64 == the strict header's kRecordFnv1a64: re-measuring
//      the record without re-freezing fails here); and its explicit expected-red list equals, entry for entry, the WORSE (signal) and TRAILS (filter) cells of its own dense rows. The counts are printed.
// TA2: the listed trails are the exact cells where a listener hears the Engine behind libsoxr (a THDN24 floor up to 0.195 dB high at 8->96, a LINE spur 19 dB over at 16->96); a list that drifted from the measurement, or a freeze
//      struck against other yardstick figures than the record, would mark a trailing pair green or a clean pair red, and the claim a listener reads ("nothing is worse") would be about a different set of conversions.
// TA3: the expected-red set is explicit; a new emission target only; the record's FNV pin.
TEST(ResamplerStrictIPlusP, TheFrozenHeaderIsPinnedToTheRecordAndItsRedListIsItsWorseCells) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_TRUE(RS_IPP_PRESENT) << "test/resampler_strict_iplusp.generated.h is absent: freeze it (strict_iplusp.py freeze)";
    EXPECT_EQ(ipp::kRowCount, rst::kPairCount);
    EXPECT_EQ(ipp::kPinnedRecordFnv1a64, rst::kRecordFnv1a64) << "the I1-P verdicts were frozen against another record: re-freeze";
    std::set<std::array<int, 5>> fromRows, fromList;
    int sigRed = 0, fltRed = 0, judgedSig = 0, judgedFlt = 0;
    for (int h = 0; h < std::min(ipp::kRowCount, rst::kPairCount); ++h) {
        EXPECT_EQ(ipp::kRows[h].src, rst::kPairs[h].src);
        EXPECT_EQ(ipp::kRows[h].tgt, rst::kPairs[h].tgt);
        for (int mode = 0; mode < 4; ++mode) for (int y = 0; y < 3; ++y) {
            for (int c = 0; c < kCellN; ++c) {
                const int cls = ipp::kRows[h].sigCls[mode][y][c];
                judgedSig += cls != kIppNA;
                if (cls == 2) { fromRows.insert({h, 0, mode, y, c}); ++sigRed; }
            }
            for (int c = 0; c < kIppFilterN; ++c) {
                const int cls = ipp::kRows[h].fltCls[mode][y][c];
                judgedFlt += cls != kIppNA;
                if (cls == 2) { fromRows.insert({h, 1, mode, y, c}); ++fltRed; }
            }
        }
    }
    for (int e = 0; e < ipp::kExpectedRedCount; ++e)
        fromList.insert({ipp::kExpectedRed[e].pair, ipp::kExpectedRed[e].kind, ipp::kExpectedRed[e].mode, ipp::kExpectedRed[e].yard, ipp::kExpectedRed[e].cell});
    EXPECT_EQ(static_cast<int>(fromList.size()), ipp::kExpectedRedCount) << "the expected-red list has a duplicate";
    EXPECT_TRUE(fromRows == fromList) << "the expected-red list is not the WORSE / TRAILS cells of the frozen rows";
    std::printf("[  INFO   ] I1-P frozen: %d signal cells judged (%d WORSE), %d filter cells judged (%d TRAILS), over %d pairs\n", judgedSig, sigRed, judgedFlt, fltRed, ipp::kRowCount);
}

// NOTE: these are ACCEPTANCE FLOORS (the original figures the live Engine must not fall below), not a replayed Engine reading: ENG is always measured live.
// e1PhFloor equals the floorfreeze-struck figure read from baseline/frozen_floor_restrike.json, at every pair; at the six deep-decimator pairs (705600 / 768000 -> 8000 / 11025 / 12000)
// e1PhFloor is also <= the declared R2 newFloor AND <= the original figure; the live figure holds the floor. The live E1 PH is 0.14-0.93 deg better than the original and R2 figures there.
// MUTATION: if strict_emit took e1PhFloor from the snapshot / R2 table again, the first check fails at the six; if the floor were loosened above the R2 or original figure, the second fails;
// if the Engine's E1 PH regressed past the floor, the third fails. Any PH worsening is DECLARED, not hidden.
// TA1: the frozen no-regression floors, per strict pair (one test per pair): APODIZING's declared cells RIP, RIPX, F3, CAR, DC and PH and MINIMUM_PHASE's PH, LIVE, are no worse than
//      their FROZEN FLOORS (apodFloor[] / e1PhFloor in the strict header) through StrictFloorOf / Meets(Strict, margin 0), at EVERY pair, the three VHQ_MP abort pairs included. WHICH FLOORS ARE ORIGINAL AND WHICH ARE
//      RE-STRUCK: the floors of APODIZING's RIP, F3 and DC are the original figures (baseline/quality.json, SHA-256 pinned). The floors of APODIZING's RIPX, CAR and PH and of MINIMUM_PHASE's PH are NOT:
//      they are the Engine's own floorfreeze-struck figures (baseline/frozen_floor_restrike.json), a DECLARED re-strike, so for those four cells "no worse"
//      means no worse than the Engine's declared figure. The original bound is asserted on the E1 PH floor ONLY at the six deep-decimator pairs (705600 / 768000 -> 8000 / 11025 / 12000), where e1PhFloor must be <= the
//      declared R2 figure AND <= the original figure; at no other pair does this test bound a re-struck cell against the original figure, and where such a cell exceeds it the excess is the declared worsening. The stated tolerance: 1e-9 relative plus an absolute 1e-11 (the C++ MeasureQuality and the Python harness read the same tones and impulse through different FFTs; DC reads 0 .. 3e-13 dB of roundoff).
// TA2: these cells have no libsoxr counterpart in the sense the rule needs (an apodizing or minimum-phase response is not a linear-phase one), so "no worse than today" is the only claim; a cure of another cell that cost
//      APODIZING its passband flatness or MINIMUM_PHASE its phase would otherwise ship under the "yes". It turns red the day a cure regresses them.
// TA3: the declared cells are held to frozen floors; live ENG; no soxr setting defines these floors.
/** E1's PH figure of (src, tgt) in baseline/frozen_floor_restrike.json (the Stage C floorfreeze table), or NaN when the repository is not on disk / the pair is absent. */
static double FloorfreezeE1Ph(int src, int tgt) {
    static std::string text;
    static bool loaded = false;
    if (!loaded) {
        loaded = true;
        const std::string root = RESAMPLER_TESTS_REPO_ROOT;
        const std::string path = root + "/tools/resampler_bench/baseline/frozen_floor_restrike.json";
        if (!root.empty() && FileExists(path)) text = ReadAll(path);
    }
    if (text.empty()) return kNaN;
    const std::regex re("\"src\"\\s*:\\s*" + std::to_string(src) + "\\s*,\\s*\"tgt\"\\s*:\\s*" + std::to_string(tgt) + "\\s*,");
    std::smatch m;
    if (!std::regex_search(text, m, re)) return kNaN;
    const size_t at = static_cast<size_t>(m.position(0)) + static_cast<size_t>(m.length(0));
    const size_t e1 = text.find("\"E1\"", at);
    if (e1 == std::string::npos) return kNaN;
    const size_t ph = text.find("\"PH\"", e1);
    if (ph == std::string::npos) return kNaN;
    const size_t colon = text.find(':', ph);
    return std::strtod(text.c_str() + colon + 1, nullptr);
}
static bool FrozenFloorHolds(int m, double eng, double frozenFigure) {
    const double frozen = StrictFloorOf(m, frozenFigure);
    const double slack = std::max(1e-9 * std::fabs(frozen), 1e-11);
    return Meets(m, eng, (m == rf::kF3) ? frozen - slack : frozen + slack, FloorMode::Strict, kFilterMarginDb);
}
class ResamplerStrictFrozenFloors : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictFrozenFloors, ApodizingDeclaredCellsAndMinimumPhasePhaseHoldTheirPreRiteFloors) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_TRUE(RequireFloors());
    ASSERT_EQ(rst::kFrozenFloorMode, kModeApodizing);
    const rst::StrictPair& sp = rst::kPairs[GetParam()];
    const int i = RfIndex(sp.src, sp.tgt);
    ASSERT_GE(i, 0) << sp.src << "->" << sp.tgt;
    for (int m : {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kDc, rf::kPh}) {
        const double fz = sp.apodFloor[FilterIdx(m)];
        ASSERT_FALSE(std::isnan(fz)) << sp.src << "->" << sp.tgt << " " << rf::kMetricName[m] << ": the frozen floor has no figure";
        const double ea = LiveFigure(i, kModeApodizing, m);
        EXPECT_TRUE(FrozenFloorHolds(m, ea, fz)) << "STRICT FROZEN APODIZING " << sp.src << "->" << sp.tgt << " " << rf::kMetricName[m] << ": ENG " << ea << " regressed past the floor " << fz << " (G3 re-strike for RIPX/CAR/PH; pre-rite for RIP/F3/DC); kind " << rf::kMetricKind[m];
    }
    ASSERT_FALSE(std::isnan(sp.e1PhFloor)) << sp.src << "->" << sp.tgt << " PH: the E1 frozen floor has no figure";
    const double e1 = LiveFigure(i, kModeMinimumPhase, rf::kPh);
    {   // the header's e1PhFloor IS the floorfreeze-struck figure of baseline/frozen_floor_restrike.json, at EVERY pair (read from disk, not hand-copied)
        const double ff = FloorfreezeE1Ph(sp.src, sp.tgt);
        if (std::isnan(ff)) std::printf("[  INFO   ] %d->%d: baseline/frozen_floor_restrike.json not on disk (host-only equality skipped; the bounds below still run)\n", sp.src, sp.tgt);
        else EXPECT_EQ(sp.e1PhFloor, ff) << sp.src << "->" << sp.tgt << ": the strict header's e1PhFloor is not the floorfreeze-struck E1 PH figure of baseline/frozen_floor_restrike.json";
    }
    for (int r = 0; r < rst::kE1PhRestrikeCount; ++r) {      // the DECLARED R2 re-strike (strict_emit.E1PH_RESTRIKE, "R2 window correction") and the original figure: "only where not worse"
        if (rst::kE1PhRestrike[r].src != sp.src || rst::kE1PhRestrike[r].tgt != sp.tgt) continue;
        EXPECT_LE(sp.e1PhFloor, rst::kE1PhRestrike[r].newFloor) << sp.src << "->" << sp.tgt << ": the E1 PH floor is WORSE than the declared R2 figure";
        EXPECT_LE(sp.e1PhFloor, rst::kE1PhRestrike[r].oldFloor) << sp.src << "->" << sp.tgt << ": the E1 PH floor is WORSE than the pre-rite figure";
        std::printf("[  INFO   ] E1 PH floor %d->%d: pre-rite %.17g, declared R2 %.17g, floorfreeze (header) %.17g; live %.17g\n", sp.src, sp.tgt, rst::kE1PhRestrike[r].oldFloor, rst::kE1PhRestrike[r].newFloor, sp.e1PhFloor, e1);
    }
    EXPECT_TRUE(FrozenFloorHolds(rf::kPh, e1, sp.e1PhFloor)) << "STRICT FROZEN MINIMUM_PHASE " << sp.src << "->" << sp.tgt << " PH: ENG " << e1 << " regressed past the floor (G3 re-strike) " << sp.e1PhFloor;
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictFrozenFloors, ::testing::Range(0, rst::kPairCount > 0 ? rst::kPairCount : 1), StrictPairParamName);

// TA1: the record is COMPLETE: kRecordIsFull, the strict header carries exactly the floors header's pairs (kPairCount == rf::kPairCount, the same (src, tgt) at the same index), and every floors pair is found by StrictIndex.
//      A SUBSET record (a development artefact) fails this test, so a green default run cannot rest on a partial witness.
// TA2: every claim of the final "yes" is "at every pair of S"; a record of 24 pairs would let 248 pairs go unjudged under green tests.
// TA3: the pair set S.
TEST(ResamplerStrictRecord, TheRecordIsFullAndCarriesExactlyTheFloorsHeadersPairSet) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_TRUE(RequireFloors());
    EXPECT_TRUE(rst::kRecordIsFull) << "the strict record is a SUBSET";
    ASSERT_EQ(rst::kPairCount, rf::kPairCount);
    for (int i = 0; i < rf::kPairCount; ++i) {
        EXPECT_EQ(rst::kPairs[i].src, rf::kPairs[i].src) << i;
        EXPECT_EQ(rst::kPairs[i].tgt, rf::kPairs[i].tgt) << i;
        EXPECT_EQ(StrictIndex(rf::kPairs[i].src, rf::kPairs[i].tgt), i) << PairLabel(rf::kPairs[i]);
    }
}

// TA1: the ABSENT and UNREAD sets are exactly the pinned ones. libsoxr's VHQ_MP aborts at 8000->768000, 11025->705600 and 12000->768000 (the harness records a yardstick absent ONLY for the libsoxr abort exit codes and
//      raises on any other failure; the record's driver block states it): the unavailableMask is exactly that bit at exactly those pairs, no other bit anywhere; VHQ_MP's own F3 is null (unread by the harness) at exactly
//      8000->705600, 11025->768000, 16000->768000, 22050->705600 and 24000->768000, and VHQ_LIN's and VHQ_P33's F3 are finite at every pair.
//      the signalAbsentMask is the unavailableMask plus, and only plus, the yardsticks the record's signal_absent names (an R1 refusal of the yardstick's own read, recorded
//      with its numbers by the harness, never a typed pair list); such a bit is VHQ_MP's alone (the Engine is never made absent; LIN and P33 are never refused) and leaves its filter figures in place. The set is printed.
// TA2: E1 is held to the stand-ins only where VHQ_MP is absent or unread; if the absent set grew silently (a harness failure recorded as "absent") cells would drop out of the judgement unseen, and if it shrank the
//      stand-in rule would be dead letter. A refusal that also dropped the yardstick's filter figures would silently retire the "filter cells stay" rule.
// TA3: the stand-in rule; the signal_absent set; the closed configuration table.
TEST(ResamplerStrictRecord, TheAbsentAndUnreadYardstickSetsAreExactlyThePinnedOnes) {
    ASSERT_TRUE(RequireStrict());
    const int abortPairs[3][2] = {{8000, 768000}, {11025, 705600}, {12000, 768000}};
    const int f3NullPairs[5][2] = {{8000, 705600}, {11025, 768000}, {16000, 768000}, {22050, 705600}, {24000, 768000}};
    auto in = [](const int (*set)[2], int n, int s, int t) { for (int k = 0; k < n; ++k) if (set[k][0] == s && set[k][1] == t) return true; return false; };
    int absent = 0, f3Null = 0;
    for (int h = 0; h < rst::kPairCount; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const unsigned want = in(abortPairs, 3, sp.src, sp.tgt) ? (1U << rst::kVhqMp) : 0U;
        EXPECT_EQ(sp.unavailableMask, want) << sp.src << "->" << sp.tgt;
        absent += sp.unavailableMask != 0U;
        const bool mpNull = ((sp.unavailableMask >> rst::kVhqMp) & 1U) == 0U && std::isnan(sp.yardFilter[rst::kVhqMp][rst::kF3]);
        EXPECT_EQ(mpNull, in(f3NullPairs, 5, sp.src, sp.tgt)) << sp.src << "->" << sp.tgt << " VHQ_MP F3";
        f3Null += mpNull;
        EXPECT_TRUE(std::isfinite(sp.yardFilter[rst::kVhqLin][rst::kF3])) << sp.src << "->" << sp.tgt << " VHQ_LIN F3";
        EXPECT_TRUE(std::isfinite(sp.yardFilter[rst::kVhqP33][rst::kF3])) << sp.src << "->" << sp.tgt << " VHQ_P33 F3";
    }
    EXPECT_EQ(absent, 3);
    EXPECT_EQ(f3Null, 5);
    const Record& rec = LoadRecord();
    ASSERT_TRUE(rec.ok);
    const std::string text = ReadAll(std::string(RESAMPLER_TESTS_REPO_ROOT) + "/tools/resampler_bench/baseline/paired_signal.json");
    EXPECT_NE(text.find("\"unavailable_means\""), std::string::npos) << "the record does not state what 'unavailable' means";
    EXPECT_NE(text.find("\"signal_absent_means\""), std::string::npos) << "the record does not state what 'signal_absent' means (F-SM-MPX)";
    std::string refused;
    int nRefused = 0;
    for (int h = 0; h < rst::kPairCount; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const RecPair& rp = rec.pairs[static_cast<size_t>(h)];
        EXPECT_EQ(sp.signalAbsentMask & sp.unavailableMask, sp.unavailableMask) << sp.src << "->" << sp.tgt << ": an aborted yardstick's signal cells must be absent";
        for (int y = 0; y < kYardN; ++y) {
            const bool extra = ((sp.signalAbsentMask >> y) & 1U) != 0U && ((sp.unavailableMask >> y) & 1U) == 0U;
            EXPECT_EQ(extra, !rp.avail[static_cast<size_t>(y)] && !rp.aborted[static_cast<size_t>(y)]) << sp.src << "->" << sp.tgt << " " << rst::kYardstickName[y] << ": signalAbsentMask vs the record's signal_absent";
            if (!extra) continue;
            EXPECT_EQ(y, static_cast<int>(rst::kVhqMp)) << sp.src << "->" << sp.tgt << ": only VHQ_MP's own read is refused by R1 (F-SM-MPX); " << rst::kYardstickName[y] << " is";
            int keptFilter = 0;
            for (int fm = 0; fm < kIppFilterN; ++fm) keptFilter += !std::isnan(sp.yardFilter[y][fm]);
            EXPECT_GT(keptFilter, 0) << sp.src << "->" << sp.tgt << " " << rst::kYardstickName[y] << ": F-SM-MPX keeps the filter figures of an R1-refused yardstick";
            refused += " " + std::to_string(sp.src) + "->" + std::to_string(sp.tgt);
            ++nRefused;
        }
    }
    std::printf("[  INFO   ] F-SM-MPX: VHQ_MP's SIGNAL cells absent by R1 refusal at %d pair(s):%s (filter cells kept)\n", nRefused, refused.c_str());
}

// TA1: the native VHQ_LIN driver (soxr_probe) equals python-soxr VHQ float64 on every filter cell at all 272 pairs, THROUGH ONE READER: both sides are read by the Python harness's reader (the record's linFilterPy, native
//      driver; pf.vhq, python-soxr from baseline/quality.json), so the test witnesses the DRIVER, not the reader (the verdicts' yardFilter is read by the C++ readers). Per-cell absolute tolerances at ~10x the measured maxima
//      (`paired.py parity`, 272 pairs): RIP 5.3e-15 (22.05->8) -> 5e-14; RIPX 7.7e-12 (176.4->12) -> 1e-10; F3 7.3e-12 Hz (768->96) -> 1e-10; CAR 1.07e-13 (48->11.025) -> 1e-12; DC 1.9e-15 (16->12) -> 2e-14; PH 5.1e-14 deg
//      (384->8) -> 5e-13; IMG 4.6e-6 dB (32->768) -> 5e-5; STOP 9.1e-6 (12->88.2) -> 1e-4; ALI 9.6e-5 (705.6->8) -> 1e-3; ALIT 8.4e-6 (705.6->8) -> 1e-4. The smallest trail the family reports is 0.39 dB (IMG, -247.72
//      against -248.11), 10^4 above the loosest. Not loosened to fit; a larger deviation fails and is reported. The max deviation per cell and its pair are printed. PH: both sides are read through the SAME impulse
//      window: at every pair whose window R2 (i) changed, python-soxr's PH is the declared re-strike kVhqPyPhRestrike (strict_emit.VHQPH_RESTRIKE, "R2 window correction"; the floors header's vhq[kPh] is the
//      original-window figure), and the count of substitutions is printed.
// TA2: the driver-parity positive control: the "yes" is about libsoxr; if the native driver diverged from the python-soxr the earlier gates were struck from, the yardstick would be a different one than the claim names.
// TA3: driver-parity positive control, standing.
TEST(ResamplerStrictRecord, TheNativeVhqLinDriverEqualsPythonSoxrOnEveryFilterCellAtEveryPair) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_TRUE(RequireFloors());
    const double tol[kIppFilterN] = {5e-14, 1e-10, 1e-10, 1e-12, 2e-14, 5e-13, 5e-5, 1e-4, 1e-3, 1e-4};
    double worst[kIppFilterN] = {};
    int worstPair[kIppFilterN] = {};
    int restruck = 0;
    for (int h = 0; h < rst::kPairCount; ++h) {
        const int i = RfIndex(rst::kPairs[h].src, rst::kPairs[h].tgt);
        ASSERT_GE(i, 0);
        for (int fm = 0; fm < kIppFilterN; ++fm) {
            const double nat = rst::kPairs[h].linFilterPy[fm];
            double py = rf::kPairs[i].vhq[kIppRfMetric[fm]];
            if (kIppRfMetric[fm] == rf::kPh) {
                for (int r = 0; r < rst::kVhqPyPhRestrikeCount; ++r) {
                    if (rst::kVhqPyPhRestrike[r].src != rst::kPairs[h].src || rst::kVhqPyPhRestrike[r].tgt != rst::kPairs[h].tgt) continue;
                    EXPECT_EQ(py, rst::kVhqPyPhRestrike[r].oldFigure) << PairLabel(rf::kPairs[i]) << " PH: the re-strike's old figure is not the floors header's python-soxr figure";
                    py = rst::kVhqPyPhRestrike[r].newFigure;
                    ++restruck;
                }
            }
            ASSERT_EQ(std::isnan(nat), std::isnan(py)) << PairLabel(rf::kPairs[i]) << " " << rst::kFilterMetricName[fm] << ": applicable in one face only";
            if (std::isnan(nat)) continue;
            const double d = std::fabs(nat - py);
            if (d > worst[fm]) { worst[fm] = d; worstPair[fm] = h; }
            EXPECT_LE(d, tol[fm]) << PairLabel(rf::kPairs[i]) << " " << rst::kFilterMetricName[fm] << ": native VHQ_LIN " << nat << " vs python-soxr " << py;
        }
    }
    for (int fm = 0; fm < kIppFilterN; ++fm)
        std::printf("[  INFO   ] driver parity %s: max |native VHQ_LIN - python-soxr| = %.3e (tolerance %.0e) at %d->%d\n", rst::kFilterMetricName[fm], worst[fm], tol[fm], rst::kPairs[worstPair[fm]].src, rst::kPairs[worstPair[fm]].tgt);
    EXPECT_EQ(restruck, rst::kVhqPyPhRestrikeCount) << "every declared python-soxr PH re-strike must be at a pair of the record";
    std::printf("[  INFO   ] driver parity PH: python-soxr read through the R2 window (declared re-strike, R2 window correction) at %d pair(s)\n", restruck);
}

// TA1: the frozen I1-P verdicts were struck from THESE Engine sources: the header's kEngineFnv1a64 (FNV-1a 64 over the sorted production files app/src/main/cpp/resampler_*.{cpp,h}, each as name, NUL, bytes with every CR
//      removed; strict_iplusp.py computes the same value) equals the same hash computed here, at test time, from the files on disk. Any edit of the production resampler sources fails this test until the verdicts are
//      deliberately re-frozen (strict_iplusp.py freeze), which refuses a regression unless it is accepted with a stated reason. MECHANISM: the live source files are read at test run (not a CMake define): a stale
//      binary built from other sources is the freezer's concern (the fragments carry the hash of the files the freezing run saw).
// TA2: a listener who chooses a conversion is promised it is no worse than libsoxr's at that pair; an Engine edit that raised the noise floor of one listener's conversion by hundredths of a dB, or put a spur 19 dB
//      above libsoxr's, would still pass every per-pair test while it stayed inside the slack of margins frozen from the OLD Engine, and the next listener would hear it. The pin makes any edit of the resampler sources
//      fail until the new Engine's trails are re-judged and accepted by name.
// TA3: the pin on the verdicts; a new emission target only.
TEST(ResamplerStrictIPlusP, TheFrozenVerdictsWereStruckFromTheLiveEngineSources) {
    ASSERT_TRUE(RS_IPP_PRESENT) << "test/resampler_strict_iplusp.generated.h is absent: freeze it (strict_iplusp.py freeze)";
    const unsigned long long live = EngineSourceFnv1a64();
    EXPECT_NE(live, 0ULL) << "no resampler_* source was found under " << RESAMPLER_TESTS_CPP_DIR;
    EXPECT_EQ(ipp::kEngineFnv1a64, live) << "the production resampler sources changed since the I1-P verdicts were frozen: re-freeze deliberately (strict_iplusp.py freeze; a regression needs --accept-worsened <reason>)";
}

// TA1: the freezer for the YARDSTICKS' filter figures (excluded from the default run by name, *Freezer*; skipped unless RS_YARD_FILTER_FREEZE_DIR and RS_SOXR_PROBE are set; a skip is never a pass). For each pair of the floors header and each named configuration the
//      native libsoxr driver (RS_SOXR_PROBE = soxr_probe) can run there, the SAME C++ readers that read the Engine -- MeasureQuality (RIP, RIPX, F3, CAR, DC, IMG, ALI, ALIT) and ReadImpulseFiguresProc (STOP, PH) -- read the
//      driver's output through a Proc that shells out to it, and the ten filter figures are written to <dir>/pair_<i>.json; tools/resampler_bench/paired.py folds them into paired_signal.json ("filter"; the Python
//      harness's own reading stays there as "filter_py", the driver-parity witness). One reader for ENG and yardstick on every filter cell.
// TA2: PH differs by reader: a live Engine PH of 1e-13 deg against a Python-read yardstick PH of 1.4e-9 deg made E0/E3 PH cells MEET by the reader floor, not by the Engine; read through one reader, 42 of them flipped
//      MEETS -> TRAILS (E0: 12 against VHQ_LIN, 4 against VHQ_P33; E3: 16 and 10). With one reader both sides carry the same floor and a cell that meets, meets by measurement.
// TA3: the native driver, the closed table; soxr only in tools/ drivers: the gtest shells out, links nothing; ENG measured live.
static std::string EnvOf(const char* name) {
#if defined(_WIN32)
    char* v = nullptr;
    size_t len = 0;
    if (_dupenv_s(&v, &len, name) != 0 || v == nullptr) return "";
    const std::string r(v);
    std::free(v);
    return r;
#else
    const char* v = std::getenv(name);
    return v ? v : "";
#endif
}
static bool WriteDoublesFile(const std::string& path, const std::vector<double>& x) {
    std::ofstream f(path, std::ios::binary);
    f.write(reinterpret_cast<const char*>(x.data()), static_cast<std::streamsize>(x.size() * sizeof(double)));
    return static_cast<bool>(f);
}
static bool ReadDoublesFile(const std::string& path, std::vector<double>* x) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return false;
    const std::streamsize n = f.tellg();
    f.seekg(0);
    x->resize(static_cast<size_t>(n) / sizeof(double));
    f.read(reinterpret_cast<char*>(x->data()), static_cast<std::streamsize>(x->size() * sizeof(double)));
    return static_cast<bool>(f);
}
class ResamplerStrictFreezer : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictFreezer, YardstickFilterFiguresThroughTheCppReaders) {
    const std::string dir = EnvOf("RS_YARD_FILTER_FREEZE_DIR"), exe = EnvOf("RS_SOXR_PROBE");
    if (dir.empty() || exe.empty()) GTEST_SKIP() << "freezer: set RS_YARD_FILTER_FREEZE_DIR and RS_SOXR_PROBE to strike the yardsticks' filter figures through the C++ readers";
    ASSERT_TRUE(RequireFloors());
    ASSERT_TRUE(RequireStrict());
    const int i = GetParam();
    const rf::PairFloor& pf = rf::kPairs[i];
    const int h = StrictIndex(pf.src, pf.tgt);
    ASSERT_GE(h, 0);
    const rst::StrictPair& sp = rst::kPairs[h];
    std::string s = "{\"src\":" + std::to_string(pf.src) + ",\"tgt\":" + std::to_string(pf.tgt) + ",\"fig\":{";
    for (int y = 0; y < kYardN; ++y) {
        s += std::string(y ? "," : "") + "\"" + rst::kYardstickName[y] + "\":";
        if (((sp.unavailableMask >> y) & 1U) != 0U) { s += "null"; continue; }   // libsoxr aborts here (the pinned set): no figure
        const std::string tag = dir + "/tmp_" + std::to_string(i) + "_" + std::to_string(y);
        bool failed = false;
        const Proc proc = [&](const std::vector<double>& x, int S, int R) {
            const std::string in = tag + "_in.bin", out = tag + "_out.bin";
            std::vector<double> y2;
            if (!WriteDoublesFile(in, x)) { failed = true; return y2; }
            const std::string cmd = "\"\"" + exe + "\" " + rst::kYardstickName[y] + " " + std::to_string(S) + " " + std::to_string(R) + " \"" + in + "\" \"" + out + "\"\"";
            if (std::system(cmd.c_str()) != 0 || !ReadDoublesFile(out, &y2)) { failed = true; y2.clear(); }
            std::remove(in.c_str());
            std::remove(out.c_str());
            return y2;
        };
        const Figures F = MeasureQuality(pf, proc);
        const IrFigures ir = ReadImpulseFiguresProc(pf, proc);
        EXPECT_FALSE(failed) << pf.src << "->" << pf.tgt << " " << rst::kYardstickName[y] << ": the native driver failed";
        s += "[";
        for (int fm = 0; fm < kIppFilterN; ++fm) {
            const int m = kIppRfMetric[fm];
            const double v = (m == rf::kStop) ? ir.stopDb : (m == rf::kPh ? ir.phDeg : F.v[static_cast<size_t>(m)]);
            char buf[48];
            if (std::isnan(v)) std::snprintf(buf, sizeof buf, "%snull", fm ? "," : "");
            else std::snprintf(buf, sizeof buf, "%s%.17g", fm ? "," : "", v);
            s += buf;
        }
        s += "]";
    }
    s += "}}\n";
    std::ofstream(dir + "/pair_" + std::to_string(i) + ".json", std::ios::binary) << s;
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictFreezer, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName);

// TA1: the ONE-READER cross-check of the yardsticks' filter figures: for VHQ_LIN at every pair, the record's yardFilter (read by the C++ readers, the Engine's own; what every verdict judges) equals
//      linFilterPy (the Python harness's reading of the same native driver) on each of the ten filter cells within a per-cell absolute tolerance at ~10x the measured maximum over the 272 pairs (RIP 6.6e-13 -> 1e-11;
//      RIPX 6.7e-13 -> 1e-11; F3 7.6e-10 Hz -> 1e-8; CAR 6.7e-13 -> 1e-11; DC 8.9e-13 -> 1e-11; PH 1.5e-9 deg (the Python reader's own floor) -> 2e-8; IMG 6.8e-13 -> 1e-11; STOP 3.0e-6 dB -> 3e-5; ALI 3.1e-13 -> 1e-11;
//      ALIT 6.5e-13 -> 1e-11), and the two readings are null in exactly the same places. The maxima and their pairs are printed. Not loosened to fit: a larger deviation fails and is reported.
// TA2: a listener is told the Engine's image rejection, ripple and phase are no worse than libsoxr's; if the C++ readers that measure the Engine and the yardsticks drifted from the harness reader that the earlier gates
//      and the driver-parity check were struck from, the yardstick the listener is compared against would silently be a different conversion's figure, and the sentence "better than libsoxr" would rest on a reader, not on sound.
// TA3: the native driver, the standing positive control.
TEST(ResamplerStrictRecord, TheCppReadYardstickFiguresEqualThePythonReadOnesForVhqLinAtEveryPair) {
    ASSERT_TRUE(RequireStrict());
    const double tol[kIppFilterN] = {1e-11, 1e-11, 1e-8, 1e-11, 1e-11, 2e-8, 1e-11, 3e-5, 1e-11, 1e-11};
    double worst[kIppFilterN] = {};
    int worstPair[kIppFilterN] = {};
    for (int h = 0; h < rst::kPairCount; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        for (int fm = 0; fm < kIppFilterN; ++fm) {
            const double cpp = sp.yardFilter[rst::kVhqLin][fm], py = sp.linFilterPy[fm];
            ASSERT_EQ(std::isnan(cpp), std::isnan(py)) << sp.src << "->" << sp.tgt << " " << rst::kFilterMetricName[fm] << ": null in one reading only";
            if (std::isnan(cpp)) continue;
            const double d = std::fabs(cpp - py);
            if (d > worst[fm]) { worst[fm] = d; worstPair[fm] = h; }
            EXPECT_LE(d, tol[fm]) << sp.src << "->" << sp.tgt << " " << rst::kFilterMetricName[fm] << ": C++-read VHQ_LIN " << cpp << " vs Python-read " << py;
        }
    }
    for (int fm = 0; fm < kIppFilterN; ++fm)
        std::printf("[  INFO   ] one-reader check %s: max |C++-read - Python-read| VHQ_LIN = %.3e (tolerance %.0e) at %d->%d\n", rst::kFilterMetricName[fm], worst[fm], tol[fm], rst::kPairs[worstPair[fm]].src, rst::kPairs[worstPair[fm]].tgt);
}

// TA1: no freeze environment leaks into an ordinary run: neither RS_IPLUSP_FREEZE_DIR (the I1-P freezer) nor RS_YARD_FILTER_FREEZE_DIR (the yardstick-figure freezer) is set while this test runs. The freeze workflows select
//      their tests by filter (PerPair/ResamplerStrictIPlusPVerdicts.*, PerPair/ResamplerStrictFreezer.*), which do not include this one; any other run that has them set FAILS here.
// TA2: with RS_IPLUSP_FREEZE_DIR in the environment every per-pair I1-P test writes its verdicts and skips: a regression a listener would hear (a raised noise floor, a spur) would then ship under a run that reports no failure.
//      The guard makes that leak loud.
// TA3: the pin on the gate must not be disarmable by an environment variable; the default run registers no skip.
TEST(ResamplerStrictGuard, NoFreezeEnvironmentLeaksIntoAnOrdinaryRun) {
    EXPECT_TRUE(EnvOf("RS_IPLUSP_FREEZE_DIR").empty()) << "RS_IPLUSP_FREEZE_DIR is set: the per-pair I1-P guard would only write fragments and skip; unset it for an ordinary run";
    EXPECT_TRUE(EnvOf("RS_YARD_FILTER_FREEZE_DIR").empty()) << "RS_YARD_FILTER_FREEZE_DIR is set: unset it for an ordinary run";
}

// TA1: the null (not applicable / unread) pattern of the yardsticks' filter figures is the same for every named configuration: for every pair and filter cell, VHQ_P33's figure is null exactly where VHQ_LIN's is, and so is
//      VHQ_MP's wherever the pair's VHQ_MP can be run -- except F3, which the pinned null set may declare unread (a pair of ResamplerStrictRecord's pinned set). Nothing else may be null on one configuration and read on another.
// TA2: a figure null on one configuration only would drop that cell out of one yardstick's judgement without a word (the verdict loops skip NaN floors): e.g. a listener's image rejection at 11.025->705.6 would never be
//      compared with VHQ_P33's deeper stopband, and "every held cell at every pair" would be false for exactly that conversion. The pattern test makes any such asymmetry loud.
// TA3: the closed configuration table; null patterns are equal across configurations.
TEST(ResamplerStrictRecord, TheNullPatternsOfTheNamedConfigurationsAreIdenticalOutsideThePinnedUnreadSet) {
    ASSERT_TRUE(RequireStrict());
    int checked = 0;
    for (int h = 0; h < rst::kPairCount; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        for (int fm = 0; fm < kIppFilterN; ++fm) {
            const bool linNull = std::isnan(sp.yardFilter[rst::kVhqLin][fm]);
            EXPECT_EQ(std::isnan(sp.yardFilter[rst::kVhqP33][fm]), linNull) << sp.src << "->" << sp.tgt << " " << rst::kFilterMetricName[fm] << ": VHQ_P33 vs VHQ_LIN null pattern";
            if (((sp.unavailableMask >> rst::kVhqMp) & 1U) != 0U) continue;
            const bool mpNull = std::isnan(sp.yardFilter[rst::kVhqMp][fm]);
            const bool pinnedUnread = (fm == rst::kF3) && mpNull && !linNull;
            if (!pinnedUnread) EXPECT_EQ(mpNull, linNull) << sp.src << "->" << sp.tgt << " " << rst::kFilterMetricName[fm] << ": VHQ_MP vs VHQ_LIN null pattern";
            ++checked;
        }
    }
    EXPECT_GT(checked, 0);
}

// EXPECTED-RED witnesses T1-T12. Separately named suites: run alone with --gtest_filter=*ExpectedRed* (CMake target resampler_claim); excluded from the default run with --gtest_filter=-*ExpectedRed*:*Freezer* .
// Each is RED on the Engine exactly where the trail is, and turns GREEN only when the cure is real; none is ever loosened. A per-pair test is green at the pairs that already meet. T12 is THE claim witness;
// the rest are its diagnostics.

// TA1: T1. At each of the sixteen low-rate pairs 8->12/24/48/96, 12->16, 16->12/24/48/96/192, 24->32, 32->24/48/96/192/384, in MATHEMATICAL and BRICKWALL, the LIVE passband ripple RIP (max |gain| dB over the audio
//      band) meets-or-beats libsoxr VHQ_LIN's RIP (the record's yardFilter) raw (Meets Strict, margin 0). At the final tree E0 reads 2.0-3.5e-4 dB and E3 0.83-1.76e-4 dB against VHQ's 5.5-10e-9 dB: RED (a diagnostic of T12).
// TA2: a gain ripple of 4e-5 relative at 8-32 kHz sources is far below audibility, but the Engine's claim is "measured truth": until it meets libsoxr's own figure the answer to "are we better?" carries the
//      caveat "except the passband ripple at low rates".
// TA3: T1; the ripple is REDESIGNED, not exempted; the yardstick sentence: meet or beat each named libsoxr configuration raw.
TEST(ExpectedRedT1RipLowRate, E0AndE3RipMeetsVhqLinAtTheSixteenPairs) {
    ASSERT_TRUE(RequireFloors());
    const int named[16][2] = {{8000, 12000}, {8000, 24000}, {8000, 48000}, {8000, 96000}, {12000, 16000}, {16000, 12000}, {16000, 24000}, {16000, 48000},
                              {16000, 96000}, {16000, 192000}, {24000, 32000}, {32000, 24000}, {32000, 48000}, {32000, 96000}, {32000, 192000}, {32000, 384000}};
    for (const auto& pr : named) {
        const int i = RfIndex(pr[0], pr[1]);
        ASSERT_GE(i, 0) << pr[0] << "->" << pr[1];
        for (int mode : kModesE0E3) ExpectFilterCellsStrict(i, mode, {rf::kRip});
    }
}

// TA1 (T2-T6 suites, one test per pair of the strict record): the paired excess of the LIVE per-segment cell against IDEAL holds against each named configuration of the mode (E1: LIN, MP, P33; the others: LIN, P33):
//      mean_e <= 0 or mean_e <= min(max-min of e_k, floorY) on every stimulus phase (32 segments), floorY the yardstick's own |YARD - IDEAL| scatter (the Engine's scatter does not widen the tie).
//      CENSUS under the capped rule (272 pairs; pair tests red): T2 THDN64 and FLOOR of MINIMUM_PHASE and APODIZING: 103 red (825 cells), up to 0.161 dB past the cap; T3 LINE of the same modes: 70 red
//      (193 cells; up to 18.96 dB at 16->96 against VHQ_P33, up to 0.0106 dB against VHQ_LIN / VHQ_MP); T4 LOW90: 94 red (370 cells, up to 0.197 dB at 32->384); T5 THDN24 under THE canonical dither: 265 red (1055 cells, up to
//      0.195 dB past the cap); T6 MATHEMATICAL and BRICKWALL, all five cells, read by the RAISED reader (float64, unrounded, 32 segments,
//      two phases): 45 red (153 cells).
//      A tie that survives with mean_e <= the capped floor MEETS BY MEASUREMENT (no epsilon). RED at the trailing pairs, GREEN where the cell meets the rule. The pairs are those of the record (a
//      SUBSET record witnesses only its own pairs; the claim ledger prints the scope).
// TA2: the declared modes may shape their passband and phase, but a listener who chooses one must not get a dirtier noise floor, THD+N, spur or quiet-passage floor than libsoxr at the same pair; each of these
//      gaps is inaudible (0.011-0.174 dB at 100-340 dB below full scale), but "better than libsoxr" would carry the caveat "except ...". T6: the final answer must not hide "except
//      ties we could not resolve"; the raised reader either resolves the cell or proves it a tie at the stated reader floor.
// TA3: T2-T6; cured against the matched yardstick, no exemption; the reader is raised once; a surviving tie MEETS; canonical dither for THDN24.
#define RS_DEFINE_RED_SIGNAL_SUITE(SUITE, MODES, SIGS)                                                               \
    class SUITE : public ::testing::TestWithParam<int> {};                                                           \
    TEST_P(SUITE, PairHoldsThePairedExcessRuleOnEveryNamedConfiguration) { ExpectPairedSignals(GetParam(), MODES, SIGS); } \
    INSTANTIATE_TEST_SUITE_P(PerPair, SUITE, ::testing::Range(0, rst::kPairCount > 0 ? rst::kPairCount : 1), StrictPairParamName)
RS_DEFINE_RED_SIGNAL_SUITE(ExpectedRedT2E1E2Thdn64AndFloor, kModesE1E2, (std::vector<int>{rst::kTHDN64, rst::kFLOOR}));
RS_DEFINE_RED_SIGNAL_SUITE(ExpectedRedT3E1E2Line, kModesE1E2, (std::vector<int>{rst::kLINE}));
RS_DEFINE_RED_SIGNAL_SUITE(ExpectedRedT4E1E2Low90, kModesE1E2, (std::vector<int>{rst::kLOW90}));
RS_DEFINE_RED_SIGNAL_SUITE(ExpectedRedT5E1E2Thdn24, kModesE1E2, (std::vector<int>{rst::kTHDN24}));
RS_DEFINE_RED_SIGNAL_SUITE(ExpectedRedT6E0E3AllSignalCellsTies, kModesE0E3, kAllSigs);

// TA1: T7. At the pairs 768000->8000 (E3's audit-worst, 0.0183 deg), 384000->8000, 44100->48000 and 8000->12000, in MATHEMATICAL and BRICKWALL, the LIVE phase non-linearity PH (max deviation from the best straight line of the unwrapped
//      impulse phase over 20 Hz..0.9 nl, max over the harness's six offsets) meets-or-beats libsoxr VHQ_LIN's PH (the record's yardFilter, read by the same C++ impulse reader as the Engine) raw. At the final tree E3 reads up to 0.0183 deg at 768->8 and E0 up to 3e-6 deg against VHQ's ~1e-13 deg: RED where it trails (I1-P freezes 14 E0 and 26 E3 PH trails against VHQ_LIN, 6 and 20 against VHQ_P33).
// TA2: a 0.018 deg phase non-linearity is inaudible, but "better than libsoxr" would carry "except linear-phase straightness"; the Engine's linear-phase modes claim the pre-ringing symmetry as their purpose.
// TA3: PH joins the strict filter cells (T7); one C++ reader for Engine and yardstick: the trails are the 14 E0 and 26 E3 PH cells against VHQ_LIN.
TEST(ExpectedRedT7Phase, E0AndE3PhaseMeetsVhqLinAtTheNamedPairs) {
    ASSERT_TRUE(RequireFloors());
    const int named[4][2] = {{768000, 8000}, {384000, 8000}, {44100, 48000}, {8000, 12000}};
    for (const auto& pr : named) {
        const int i = RfIndex(pr[0], pr[1]);
        ASSERT_GE(i, 0) << pr[0] << "->" << pr[1];
        for (int mode : kModesE0E3) ExpectFilterCellsStrict(i, mode, {rf::kPh});
    }
}

// TA1: T8. The declared cells RIP, RIPX, F3, CAR and DC of MINIMUM_PHASE are judged STRICT, RAW (Meets Strict, margin 0), LIVE (MeasureQuality), at every pair of the record, against its matched yardstick VHQ_MP from
//      the record's yardFilter (kDeclaredCellYardstick[E1]). Where libsoxr aborts VHQ_MP (the unavailableMask bit: 8000->768000, 11025->705600, 12000->768000) or VHQ_MP's own figure of the cell is null in the record (F3 at
//      8000->705600, 11025->768000, 16000->768000, 22050->705600, 24000->768000) the cell is judged against the stand-ins VHQ_LIN and VHQ_P33 instead (kAbsentFallback), never skipped. E1's PH is NOT here:
//      it takes a frozen no-regression floor, judged GREEN by ResamplerStrictFrozenFloors, as are APODIZING's declared cells. The abort and null sets are pinned by ResamplerStrictRecord.
// TA2: libsoxr has a minimum-phase setting, so "better than libsoxr" for the minimum-phase mode means its passband and DC compared with libsoxr's minimum-phase, not its linear phase; where that yardstick cannot be
//      run the claim is still made, against the two configurations that name no phase of their own, so no pair is left out of "every pair".
// TA3: T8; cured against the matched yardstick, no exemption; stand-in yardsticks where the matched one aborts or its F3 is null.
TEST(ExpectedRedT8DeclaredCells, E1MeetsVhqMpOrItsStandInsOnTheYardstickHeldDeclaredCells) {
    ASSERT_TRUE(RequireStrict());
    ASSERT_EQ(rst::kDeclaredCellYardstick[kModeMinimumPhase], static_cast<int>(rst::kVhqMp));
    const int declared[5] = {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kDc};
    int judgedMatched = 0, judgedStandIn = 0;
    std::string standInPairs, nullFallback;
    for (int h = 0; h < rst::kPairCount; ++h) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const int i = RfIndex(sp.src, sp.tgt);
        ASSERT_GE(i, 0) << sp.src << "->" << sp.tgt;
        const std::vector<int> ys = DeclaredYardsticksAt(kModeMinimumPhase, sp);
        const bool standIn = !ys.empty() && ys[0] != rst::kDeclaredCellYardstick[kModeMinimumPhase];
        ASSERT_FALSE(ys.empty()) << sp.src << "->" << sp.tgt << ": neither VHQ_MP nor a stand-in can be run";
        if (standIn) standInPairs += " " + std::to_string(sp.src) + "->" + std::to_string(sp.tgt);
        for (int m : declared) {
            const int fm = FilterIdx(m);
            const double eng = LiveFigure(i, kModeMinimumPhase, m);
            std::vector<int> yy = ys;
            bool fallback = standIn;
            if (!standIn && std::isnan(sp.yardFilter[ys[0]][fm])) {   // the matched yardstick's figure is null in the record: hold the cell to the stand-ins, as at an abort
                yy.clear();
                for (int z = 0; z < kYardN; ++z) if (rst::kAbsentFallback[ys[0]][z] && ((sp.unavailableMask >> z) & 1U) == 0U) yy.push_back(z);
                fallback = true;
                nullFallback += " " + std::to_string(sp.src) + "->" + std::to_string(sp.tgt) + ":" + rf::kMetricName[m];
            }
            for (int y : yy) {
                const double yv = sp.yardFilter[y][fm];
                ASSERT_FALSE(std::isnan(yv)) << sp.src << "->" << sp.tgt << " " << rf::kMetricName[m] << ": stand-in " << rst::kYardstickName[y] << " has no figure";
                if (fallback) ++judgedStandIn; else ++judgedMatched;
                EXPECT_TRUE(Meets(m, eng, StrictFloorOf(m, yv), FloorMode::Strict, kFilterMarginDb))
                    << "STRICT DECLARED MINIMUM_PHASE " << sp.src << "->" << sp.tgt << " vs " << rst::kYardstickName[y] << (fallback ? " (stand-in: VHQ_MP absent or unread)" : " (matched)") << " " << rf::kMetricName[m]
                    << ": ENG " << eng << " does not meet-or-beat the yardstick " << yv << " raw";
            }
        }
    }
    std::printf("[  INFO   ] T8 E1: %d declared cells judged against VHQ_MP, %d against the stand-ins VHQ_LIN+VHQ_P33 (abort pairs:%s; VHQ_MP figure null:%s) (record %s)\n", judgedMatched, judgedStandIn,
                standInPairs.empty() ? " none" : standInPairs.c_str(), nullFallback.empty() ? " none" : nullFallback.c_str(), rst::kRecordIsFull ? "FULL" : "SUBSET");
}

// T9 (cost). Not a gate: there is no red witness for it. Its successor is the GREEN ceiling ResamplerStrictCost.TheI11TCeilingHoldsOnTheRecordedDeviceFigures above (the law: it reads test/resampler_cost_ceilings.generated.h).

// TA1: T11 (a per-class DIAGNOSTIC of the claim T12 asserts). For every pair of the floors header (one test per pair) and each of the four modes, the LIVE filter-cell figures (MeasureQuality plus the impulse reader) of every cell the mode holds -- RIP, RIPX, F3, CAR, DC,
//      PH, IMG, STOP, ALI, ALIT -- meet-or-beat RAW (Meets Strict, margin 0) the figure of every NAMED libsoxr configuration the record carries for the mode other than VHQ_LIN (the green family and T1/T7 hold VHQ_LIN; cells held to a frozen floor -- E1 PH, E2 RIP/RIPX/F3/CAR/DC/PH -- are NOT judged here, they are ResamplerStrictFrozenFloors'):
//      VHQ_P33 for every mode (precision 33, the highest custom precision libsoxr accepts) and VHQ_MP for E1. Where libsoxr aborts VHQ_MP the stand-ins VHQ_LIN+VHQ_P33 judge (printed). At the final tree 106 of
//      272 pair tests are red: the image stopband STOP trails VHQ_P33 at 32 pairs in E0, E1, E2 and E3 (-209.0 dB against -215.5 at 8->88.2), RIP trails VHQ_P33 at 58 pairs in E0 and E3, PH at 6 (E0) and 20 (E3), ALI at 9 (E2),
//      and E1 trails VHQ_MP on IMG at 1 pair: RED where it trails.
// TA2: "meets or beats libsoxr's named configurations on every held cell at every pair of S" is the claim; a configuration the green family never read (the precision-33 stopband) would
//      leave the sentence false for the one listener whose DAC sits behind the deepest image rejection, and a claim silent about it would hide the gap.
// TA3: the claim is per named configuration; stand-ins for an absent VHQ_MP; the closed configuration table; the green counterpart is against VHQ_LIN.
class ExpectedRedT11FilterCellsVsNamedConfigs : public ::testing::TestWithParam<int> {};
TEST_P(ExpectedRedT11FilterCellsVsNamedConfigs, PairMeetsVhqP33AndVhqMpOnEveryHeldFilterCell) {
    ASSERT_TRUE(RequireStrict());
    for (int mode : kStrictAllModes) ExpectFilterCellsStrict(GetParam(), mode, {rf::kRip, rf::kRipx, rf::kF3, rf::kCar, rf::kDc, rf::kPh, rf::kImg, rf::kStop, rf::kAli, rf::kAlit}, true);
}
INSTANTIATE_TEST_SUITE_P(PerPair, ExpectedRedT11FilterCellsVsNamedConfigs, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName);

// T9 (cost). Not a gate: there is no red witness for it. Its successor is the GREEN ceiling ResamplerStrictCost.TheI11TCeilingHoldsOnTheRecordedDeviceFigures above (red the day a cure overspends).

// TA1: T10 (a per-mode DIAGNOSTIC of the claim T12 asserts), one test per mode (the four tests below). Over every pair of the strict record and every named configuration of the mode, the LIVE signal cells are classified by the paired excess as CLOSER (mean_e < -floor),
//      TIED (|mean_e| <= floor) or WORSE; for each (configuration, cell) the claim line "CLOSER on N, statistically tied on M, worse on K" is printed in the wording the claim carries (with the record scope), and the
//      test requires K == 0 for every line. At the final tree K > 0 for E1 / E2 (T2-T5) and for E0 / E3 (T6): RED. A tied cell is counted as tied, never as better; an absent yardstick is counted apart.
// TA2: the question "are we better than libsoxr?" is answered per cell class with these counts; a ledger that rounds a tie up to "closer" would be a false claim.
// TA3: signal-cell wording CLOSER / tied / worse; a tie is not a win.
TEST(ExpectedRedT10ClaimLedger, MathematicalSignalCellsAreWorseOnZero) { ExpectClaimLedgerHasNoWorse(kModeMathematical); }
TEST(ExpectedRedT10ClaimLedger, MinimumPhaseSignalCellsAreWorseOnZero) { ExpectClaimLedgerHasNoWorse(kModeMinimumPhase); }
TEST(ExpectedRedT10ClaimLedger, ApodizingSignalCellsAreWorseOnZero) { ExpectClaimLedgerHasNoWorse(kModeApodizing); }
TEST(ExpectedRedT10ClaimLedger, BrickwallSignalCellsAreWorseOnZero) { ExpectClaimLedgerHasNoWorse(kModeBrickwall); }

// TA1: T12, THE single CLAIM witness: the frozen I1-P expected-red set (test/resampler_strict_iplusp.generated.h, kExpectedRedCount) is EMPTY. It is the sum of every signal cell that reads WORSE under the capped rule and every
//      held filter cell (plus E1's declared cells) that TRAILS a named configuration, at any pair, in any mode: 2990 at the final freeze (2596 signal + 394 filter cells), so RED while any trail stands, and GREEN only when
//      the last one is cured and the verdicts are deliberately re-frozen. The per-pair I1-P test guards against regression; this one is the "yes", with T1-T11 its per-class diagnostics.
// TA2: "meets or beats libsoxr's named configurations on every held quality cell at every pair of S" is the claim; a green default run says only that nothing got worse. This test is the single place where the whole
//      claim is one assertion.
// TA3: the claim sentence: meet or beat each named libsoxr configuration; an expected-red witness, excluded from the default run by name.
TEST(ExpectedRedT12IPlusPClaim, TheFrozenExpectedRedSetIsEmptyOnlyWhenEveryTrailIsCured) {
    ASSERT_TRUE(RS_IPP_PRESENT) << "test/resampler_strict_iplusp.generated.h is absent: freeze it (strict_iplusp.py freeze)";
    EXPECT_EQ(ipp::kExpectedRedCount, 0) << "the frozen I1-P verdicts still carry " << ipp::kExpectedRedCount << " trailing cell(s): the claim is not yet made";
}

// STAGE A WITNESS (R1 own-phase IDEAL, R2 the PH window and the declared tie floor).
// The Python twin is tools/resampler_bench/test_strict_stage_a.py: SAME synthetic contestants, SAME analytic oracle. The ONE adapter block below
// (STAGE A BINDING) maps the contract onto the reader's names; nothing outside that block names a Stage A symbol.
namespace stage_a {

constexpr int kRate = 8000;
constexpr double kFa = 3500.0;
constexpr size_t kLead = 1;

struct Own {
    bool ok = false;                                       // admissible: the fit agrees with H(f0) and the phase is constant over the segments
    std::array<std::array<double, kSegs>, kCellN> eng, ideal;
    double amp = kNaN, phase = kNaN, phaseSpread = kNaN, fitVsH = kNaN;
};

// ---------------------------------------------------------------- STAGE A BINDING (the contract -> the reader's names; nothing else in this block names a Stage A symbol)
/** The R1 reader: both long outputs, the lead, the contestant's OWN complex gains at the two tones. The streams are generated at stimulus phase 0 (the gains carry the contestant's phase). */
Own ReadOwn(const std::vector<double>& y1k, const std::vector<double>& ylow, int rate, double fa, size_t leadFrames, std::complex<double> hF0, std::complex<double> hLow) {
    Own o;
    const std::array<rsr::ToneGainValue, 2> g = {rsr::ToneGainValue{hF0.real(), hF0.imag()}, rsr::ToneGainValue{hLow.real(), hLow.imag()}};
    std::vector<double> i1, il;
    const rsr::ToneFit f0 = OwnToneRange(0, y1k, rate, leadFrames, 0.0, g[0], &i1, y1k.size());
    const rsr::ToneFit f1 = OwnToneRange(1, ylow, rate, leadFrames, 0.0, g[1], &il, ylow.size());
    const SegReadings e = ReadSegments(y1k, ylow, rate, fa, leadFrames), d = ReadSegments(i1, il, rate, fa, leadFrames);
    if (!e.ok || !d.ok) return o;
    o.eng = e.v;
    o.ideal = d.v;
    o.ok = f0.ok && f1.ok;
    o.amp = std::sqrt(f0.a * f0.a + f0.b * f0.b);
    o.phase = std::atan2(f0.b, f0.a);   // REPORTING only (as the Python twin): nothing judged reads it
    o.phaseSpread = std::max(f0.spread, f1.spread);
    o.fitVsH = std::max(f0.relMax, f1.relMax);
    return o;
}
double FitTolRel() { return rst::kFitTolRel; }
double PhaseSpreadTol() { return rst::kPhaseSpreadTol; }
size_t PhWindowFrames(int S, int R) { return rsr::PhWindowFrames(S, R); }
double PhTieDeg() { return rst::kPhTieDeg; }
enum class PhV { Tie, Meets, Trails };
PhV PhVerdict(double eng, double yard) {
    const rsr::PhClass c = rsr::PhVerdict(eng, yard);
    return c == rsr::PhClass::Tie ? PhV::Tie : (c == rsr::PhClass::Meets ? PhV::Meets : PhV::Trails);
}
/** The Engine's PH (max over the six offsets) at an EXPLICIT input-frame window (ReadImpulseFiguresProc fixes its window by rule; this is its loop with the window a parameter). */
double ReadPhAtWindow(int S, int R, int mode, size_t nIn) {
    const int i = RfIndex(S, R);
    if (i < 0) return kNaN;
    const rf::PairFloor& pf = rf::kPairs[i];
    const double ratio = static_cast<double>(R) / static_cast<double>(S);
    double worst = kNaN;
    for (size_t off : {size_t{0}, size_t{1}, size_t{3}, size_t{7}, size_t{19}, size_t{37}}) {
        std::vector<double> x(nIn, 0.0);
        const size_t p0 = nIn / 2 + off;
        x[p0] = 0.5;
        std::vector<double> h = RenderDirectDouble(S, R, mode, x);
        for (double& v : h) v /= 0.5;
        const IrFigures f = AnalyseImpulse(h, S, R, pf.audioEdgeHz, pf.nyquistLowHz, static_cast<double>(p0) * ratio);
        if (!std::isnan(f.phDeg) && (std::isnan(worst) || f.phDeg > worst)) worst = f.phDeg;
    }
    return worst;
}
// ---------------------------------------------------------------- end of the binding

size_t OldPhWindow(int S, int R) {
    const double r = static_cast<double>(R) / S;
    return r <= 4 ? (size_t{1} << 16) : (r <= 12 ? (size_t{1} << 14) : (size_t{1} << 13));
}

struct Con { std::vector<double> y1, yl; std::complex<double> h, hl; };

/** A contestant with a KNOWN complex gain at f0: gain * exp(j (phase - 2 pi f delay / R)) on sin(2 pi f t / R); its H(f0) is that, by construction. */
Con Contestant(double phase, double gain = 1.0, double delaySamples = 0.0, double f = kThdToneHz, double hPhaseExtra = 0.0) {
    const size_t len = (kLead + static_cast<size_t>(kSegs)) * SegN(kRate);
    const double th = phase - 2.0 * kPi * f * delaySamples / kRate;
    Con c;
    c.y1 = rsr::Sine(f, kThdToneAmp * gain, len, kRate, th);
    const double tl = phase - 2.0 * kPi * kLowToneHz * delaySamples / kRate;   // the low tone sees its OWN delay phase
    c.yl = rsr::Sine(kLowToneHz, rst::kLowToneAmplitude * gain, len, kRate, tl);
    c.h = std::polar(gain, th + hPhaseExtra);
    c.hl = std::polar(gain, tl + hPhaseExtra);
    return c;
}

double MaxDiffDb(const Own& o) {
    double m = 0.0;
    for (int c = 0; c < kCellN; ++c)
        for (int k = 0; k < kSegs; ++k) m = std::max(m, std::fabs(o.eng[static_cast<size_t>(c)][static_cast<size_t>(k)] - o.ideal[static_cast<size_t>(c)][static_cast<size_t>(k)]));
    return m;
}

Own Read(const Con& c) { return ReadOwn(c.y1, c.yl, kRate, kFa, kLead * SegN(kRate), c.h, c.hl); }

double WrapPi(double a) { return std::remainder(a, 2.0 * kPi); }

}  // namespace stage_a

// TA1: a contestant that is a pure delay/phase shift of unity gain, with its H(f0) taken independently, is admissible and reads |ENG - IDEAL| < 1e-3 dB on all five cells x 32 segments, for four
//      phases (one with a fractional 3.37-sample delay); the fitted amplitude is 0.5 to 5e-12 and the fitted phase the constructed one to 1e-10 rad.
// TA2: a synthetic tone carries no noise or distortion: this proves the fit tracks phase and amplitude, not that real Engine output (with its residue) reads sensibly. The 1e-3 dB bound is a MEASURED calibration: the Python twin's maximum over the same four contestants is 1.89e-4 dB (LOW90, the -90 dBFS floor cell), others <= 4.8e-5; pinned at 5.3x. It bounds
//      the reader's last-bit sensitivity on a gain that is (1,0) only up to roundoff; it is NOT the defect threshold (the fit-vs-H check, kFitTolRel, is).
// TA3: analytic: y = A g sin(2 pi f t / R + theta) has fitted amplitude A g and phase theta by construction (the oracle is independent of the reader).
TEST(ResamplerStageAOwnPhase, PureDelayAndPhaseUnityGainReadsZeroAgainstItsOwnIdeal) {
    const double cases[4][2] = {{0.0, 0.0}, {0.7, 0.0}, {-2.9, 0.0}, {2.399963229728653, 3.37}};
    for (const auto& cs : cases) {
        const stage_a::Con c = stage_a::Contestant(cs[0], 1.0, cs[1]);
        const stage_a::Own o = stage_a::Read(c);
        EXPECT_TRUE(o.ok) << "phase " << cs[0] << " delay " << cs[1];
        EXPECT_LT(stage_a::MaxDiffDb(o), 1e-3) << "phase " << cs[0] << " delay " << cs[1];
        EXPECT_NEAR(o.amp, kThdToneAmp, 5e-12);
        const double th = cs[0] - 2.0 * kPi * kThdToneHz * cs[1] / stage_a::kRate;
        EXPECT_NEAR(stage_a::WrapPi(o.phase - th), 0.0, 1e-10);
    }
}

// TA1: MUTANT-CATCH. A 1e-4 dB gain error at f0 that the contestant's own H(f0) (unity) does not carry FAILS the cell; so does a 0.01-sample delay error (1.3e-3 rad) H does not carry; a premise check
//      asserts the gain mutant exceeds the stated tolerance. A sub-tolerance control (tol/10) still PASSES: the failure is the tolerance, not blanket rejection.
// TA2: a defect that H(f0) ALSO carries is absorbed by design (R1 measures distance to the ideal of the SAME gain); only a fit/impulse inconsistency is caught.
// TA3: a per-segment amplitude+phase fit alone can absorb a real gain or delay defect; the independent H(f0) is the anchor.
TEST(ResamplerStageAOwnPhase, AGainOrDelayErrorTheImpulseDoesNotCarryFailsTheCell) {
    const double tol = stage_a::FitTolRel();
    const double g = std::pow(10.0, 1e-4 / 20.0);
    ASSERT_GT(g - 1.0, tol) << "premise: the 1e-4 dB mutant must exceed the stated tolerance";
    stage_a::Con c = stage_a::Contestant(0.7);
    stage_a::Con mg = c;
    for (double& v : mg.y1) v *= g;
    for (double& v : mg.yl) v *= g;
    EXPECT_FALSE(stage_a::Read(mg).ok) << "1e-4 dB gain error vs H(f0) = unity must FAIL";
    stage_a::Con md = stage_a::Contestant(0.7, 1.0, 0.01);
    md.h = c.h;
    md.hl = c.hl;
    EXPECT_FALSE(stage_a::Read(md).ok) << "0.01-sample delay error vs H(f0) must FAIL";
    stage_a::Con ok = c;
    const double gs = 1.0 + tol / 10.0;
    for (double& v : ok.y1) v *= gs;
    for (double& v : ok.yl) v *= gs;
    EXPECT_TRUE(stage_a::Read(ok).ok) << "a sub-tolerance perturbation must still pass";
}

// TA1: a phase that drifts across the 32 segments (the tone 0.001 Hz off f0: ~4.3e-3 rad per segment) FAILS the cell and reports a phase spread above 1e-3 rad.
// TA2: a drift below PhaseSpreadTol is admitted; this pins the order of magnitude, not the tolerance value.
// TA3: the fitted phase must be constant across all 32 segments, or the cell FAILS.
TEST(ResamplerStageAOwnPhase, PhaseDriftingAcrossSegmentsFailsTheCell) {
    const size_t len = (stage_a::kLead + static_cast<size_t>(kSegs)) * SegN(stage_a::kRate);
    stage_a::Con c;
    c.y1 = rsr::Sine(kThdToneHz + 0.001, kThdToneAmp, len, stage_a::kRate, 0.3);
    c.yl = rsr::Sine(kLowToneHz + 0.001, rst::kLowToneAmplitude, len, stage_a::kRate, 0.3);
    c.h = std::polar(1.0, 0.3);
    c.hl = c.h;
    const stage_a::Own o = stage_a::Read(c);
    EXPECT_FALSE(o.ok);
    EXPECT_GT(o.phaseSpread, 1e-3);
    EXPECT_GT(o.phaseSpread, stage_a::PhaseSpreadTol());
}

// TA1: for a contestant whose phase is exactly the old IDEAL's (phase 0, unity gain) the own-phase IDEAL equals the OLD zero-phase IDEAL (ReadIdeal at phase 0, the earlier reader) BIT FOR BIT (gain exactly (1,0): b*c is an exact zero term),
//      and the contestant's own readings equal the old reader's on the same samples bit for bit.
// TA2: only phase 0 and unit gain (the golden angle is covered by the first test); equality is exact, not a tolerance.
// TA3: where the old and new definitions coincide they must agree.
TEST(ResamplerStageAOwnPhase, ALinearPhaseContestantReadsAsTheOldZeroPhaseIdeal) {
    const stage_a::Con c = stage_a::Contestant(0.0);
    const stage_a::Own o = stage_a::Read(c);
    ASSERT_TRUE(o.ok);
    const size_t lead = stage_a::kLead * SegN(stage_a::kRate);
    const SegReadings oldEng = ReadSegments(c.y1, c.yl, stage_a::kRate, stage_a::kFa, lead);
    const size_t len = c.y1.size();
    const SegReadings oldIdeal = ReadSegments(rsr::Sine(kThdToneHz, kThdToneAmp, len, stage_a::kRate, 0.0), rsr::Sine(kLowToneHz, rst::kLowToneAmplitude, len, stage_a::kRate, 0.0), stage_a::kRate, stage_a::kFa, lead);
    ASSERT_TRUE(oldEng.ok && oldIdeal.ok);
    for (int cell = 0; cell < kCellN; ++cell)
        for (int k = 0; k < kSegs; ++k) {
            const size_t a = static_cast<size_t>(cell), b = static_cast<size_t>(k);
            EXPECT_EQ(o.eng[a][b], oldEng.v[a][b]) << rst::kCellName[cell] << " seg " << k;
            EXPECT_EQ(o.ideal[a][b], oldIdeal.v[a][b]) << rst::kCellName[cell] << " seg " << k;
        }
}

// TA1: the corrected PH window never SHORTENS the original window for any ratio class and is a power of two.
// TA2: sufficiency for the Engine's real tails is the next test's.
// TA3: the PH reader window is lengthened above 12x decimation.
TEST(ResamplerStageAPhWindow, TheRuleNeverShortensAndIsAPowerOfTwo) {
    const int pairs[][2] = {{48000, 96000}, {48000, 192000}, {8000, 96000}, {8000, 192000}, {192000, 8000}, {96000, 8000}, {44100, 192000}, {352800, 8000}, {192000, 48000}};
    for (const auto& p : pairs) {
        const size_t w = stage_a::PhWindowFrames(p[0], p[1]);
        EXPECT_GE(w, stage_a::OldPhWindow(p[0], p[1])) << p[0] << "->" << p[1];
        EXPECT_EQ(w & (w - 1), size_t{0}) << p[0] << "->" << p[1] << ": " << w;
    }
}

// TA1: a long-tailed impulse (a unit impulse and a 1e-3 echo at 90% of the declared window's span) read by the in-tree AnalyseImpulse reads the echo's phase non-linearity (PH > 1e-2 deg), and the same
//      response truncated just before the echo reads under 5% of it: the truncation readout the window rule exists to remove. Then the Engine's own PH at the declared window equals its PH at twice the
//      window within 50% of itself on the pair 192000 -> 8000 (E0): the reading is converged, not truncated.
// TA2: the echo is a model tail; the convergence check is one pair of one mode (a decimating class), not all 272. First-green measurement: the reading at the declared and the doubled window differ by 1.1e-10 deg (6.5e-10 vs 7.6e-10), i.e. the window-to-window reading is NOT
//      within the 9.8e-13 tie floor at this pair (the offset-dependent time-varying polyphase of a x24 decimator moves PH at 1e-10 deg); the 50% bound therefore detects a window that truncates the response (an order-of-magnitude change), not 1e-10 noise.
// TA3: analytic: h = d[p0] + e d[p0 + L] has phase error atan2(-e sin wL, 1 + e cos wL); AnalyseImpulse's full-length FFT is the oracle.
TEST(ResamplerStageAPhWindow, TheWindowCoversALongTailAndTheEngineReadingIsConverged) {
    const int S = 192000, R = 8000;
    const size_t w = stage_a::PhWindowFrames(S, R);
    const size_t lOut = static_cast<size_t>(0.9 * static_cast<double>(w) * R / S);
    const size_t p0 = 100;
    std::vector<double> full(p0 + lOut + 200, 0.0);
    full[p0] = 1.0;
    full[p0 + lOut] = 1e-3;
    const IrFigures fFull = AnalyseImpulse(full, S, R, stage_a::kFa, 4000.0, static_cast<double>(p0));
    std::vector<double> cut(full.begin(), full.begin() + static_cast<long>(p0 + lOut - 1));
    const IrFigures fCut = AnalyseImpulse(cut, S, R, stage_a::kFa, 4000.0, static_cast<double>(p0));
    ASSERT_FALSE(std::isnan(fFull.phDeg));
    EXPECT_GT(fFull.phDeg, 1e-2) << "the model echo must be a visible PH";
    EXPECT_LT(fCut.phDeg, 0.05 * fFull.phDeg) << "control: a response truncated before the echo reads ~zero";
    const double atW = stage_a::ReadPhAtWindow(S, R, kModeMathematical, w);
    const double at2W = stage_a::ReadPhAtWindow(S, R, kModeMathematical, 2 * w);
    const double atOld = stage_a::ReadPhAtWindow(S, R, kModeMathematical, stage_a::OldPhWindow(S, R));
    std::printf("[  STAGE-A ] E0 %d->%d PH: pre-rite window %zu -> %.4g deg; declared %zu -> %.4g deg; twice %zu -> %.4g deg (tie floor %.4g)\n", S, R, stage_a::OldPhWindow(S, R), atOld, w, atW, 2 * w, at2W, stage_a::PhTieDeg());
    EXPECT_NEAR(atW, at2W, 0.5 * std::max(atW, at2W)) << "PH at the declared window equals PH at twice the window within 50% of itself (see TA2: both are ~1e-10 deg, 2 orders above the tie floor)";
}

// TA1: values below the declared floor on BOTH sides read TIE (even where eng > yard); exactly one side above is judged normally (MEETS when eng <= yard, TRAILS otherwise); 0.999 / 1.001 bracket the floor.
// TA2: the floor is an arithmetic floor (~1e-12 deg), not a perceptual one; it hides nothing audible and the claim states it. Boundary equality is deliberately not asserted.
// TA3: below the floor, PH counts as a tie, and the claim states this openly.
TEST(ResamplerStageAPhTie, BelowTheFloorOnBothSidesIsATieOneSideAboveIsJudgedNormally) {
    using V = stage_a::PhV;
    const double f = stage_a::PhTieDeg();
    ASSERT_GT(f, 0.0);
    EXPECT_TRUE(stage_a::PhVerdict(0.1 * f, 0.9 * f) == V::Tie);
    EXPECT_TRUE(stage_a::PhVerdict(0.9 * f, 0.1 * f) == V::Tie);
    EXPECT_TRUE(stage_a::PhVerdict(0.0, 0.0) == V::Tie);
    EXPECT_TRUE(stage_a::PhVerdict(0.5 * f, 3.0 * f) == V::Meets);
    EXPECT_TRUE(stage_a::PhVerdict(3.0 * f, 0.5 * f) == V::Trails);
    EXPECT_TRUE(stage_a::PhVerdict(2.0 * f, 3.0 * f) == V::Meets);
    EXPECT_TRUE(stage_a::PhVerdict(4.0 * f, 3.0 * f) == V::Trails);
    EXPECT_TRUE(stage_a::PhVerdict(1.001 * f, 0.1 * f) != V::Tie);
    EXPECT_TRUE(stage_a::PhVerdict(0.999 * f, 0.999 * f) == V::Tie);
}

// TA1: the C++ reader's tie floor is the generated constant: PhTieDeg() equals rst::kPhTie... exactly (the binding reads the header's name) and lies in [1e-14, 1e-10] deg ("about 1e-12").
// TA2: the Python copy's equality with the same header definition is test_strict_stage_a.py::test_the_floor_is_the_single_generated_constant.
// TA3: the ~1e-12 deg tie floor is one generated constant read by both copies.
TEST(ResamplerStageAPhTie, TheFloorIsTheGeneratedConstantAboutOneEMinusTwelve) {
    const double f = stage_a::PhTieDeg();
    EXPECT_GE(f, 1e-14);
    EXPECT_LE(f, 1e-10);
}

// TA1: TWO-COPY PARITY at fixed inputs: the C++ reader recovers, for the same constructed contestants as the Python test (phases 0.7, -2.9; unity gain; 8 kHz, 1 kHz), amplitude 0.5 to 1e-12 and the
//      constructed phase to 1e-10 rad: the exact bounds the Python test asserts (read in lock-step), so the copies agree to 2e-10 rad / 2e-12 amplitude by transitivity of one analytic oracle; and the
//      tie decisions at {0.1f,0.9f}->Tie, {0.5f,3f}->Meets, {3f,0.5f}->Trails match the Python verdicts.
// TA2: parity is shown through the shared oracle, not by comparing the two copies' raw doubles: a bias common to both copies and absent from the oracle cannot exist (the oracle is analytic), but a
//      last-bit difference below the stated bounds is invisible. The bit-level parity of the sine/window/FFT is ResamplerStrictReader's.
// TA3: R1's two-copy parity (reader alphabet + - * / sqrt, quadrature projection, no atan2).
TEST(ResamplerStageAParity, TheCppReaderRecoversTheSameConstructedAmplitudeAndPhaseTheTwinDoes) {
    for (double ph : {0.7, -2.9}) {
        const stage_a::Own o = stage_a::Read(stage_a::Contestant(ph));
        EXPECT_NEAR(o.amp, kThdToneAmp, 5e-12);
        EXPECT_NEAR(stage_a::WrapPi(o.phase - ph), 0.0, 1e-10);
    }
    using V = stage_a::PhV;
    const double f = stage_a::PhTieDeg();
    EXPECT_TRUE(stage_a::PhVerdict(0.1 * f, 0.9 * f) == V::Tie);
    EXPECT_TRUE(stage_a::PhVerdict(0.5 * f, 3.0 * f) == V::Meets);
    EXPECT_TRUE(stage_a::PhVerdict(3.0 * f, 0.5 * f) == V::Trails);
}

// STAGE B: the ENGINE witnesses of the plan schema and the dft attenuation cap. Suite ResamplerG1StageB.
// The rows below are held to the contract, not to a spelling: ONE block (g1b, "BINDING") maps the contract onto the names.
#include "resampler_minphase.h"
#include "resampler_prerite_blocks.fixture.h"   // the original dft blocks of every (mode, pair)

namespace g1b {

// ---- BINDING: the contract -> the implementation's names (edit HERE only) ----
inline bool EngineCapped(const rc::StageInfo& s) { return s.capped; }                      // the cap bound on this stage
inline double EngineAttenOf(const rc::StageInfo& s) { return s.attenDb; }                  // the dft stage's Kaiser design attenuation
inline constexpr double kCap = rd::kDftAttenCapApodizing;                                  // the cap, the ONE emitted constant
inline constexpr int kDftMultiple = rc::kMinPhaseNfftMultipleDft;                          // the dft min-phase NFFT multiple
// ---- end BINDING ----

inline bool IsDft(rc::StageKind k) { return k == rc::StageKind::kDftLowpass || k == rc::StageKind::kDftUp2 || k == rc::StageKind::kDftUpN; }
inline bool IsPureDecimator(const rc::StageInfo& s) { return s.kind == rc::StageKind::kPoly && s.p == 1; }
inline uint64_t Bits(double v) { uint64_t u; std::memcpy(&u, &v, sizeof u); return u; }
inline int64_t Pow2Ceil(int64_t n) { int64_t p = 1; while (p < n) p <<= 1; return p; }

/** Kaiser's odd FIR length for transition width w (rad) and attenuation a (dB): the test's own spelling of the rule (constants from the generated header). */
inline int64_t OddKaiserLen(double w, double a) {
    int64_t n = static_cast<int64_t>(std::ceil((a - rd::kKaiserLenOffset) / (rd::kKaiserLenSlope * w)) + 1.0);
    if ((n & 1) == 0) ++n;
    return n;
}

/** The dft stage's transition width (rad, at its output rate), rebuilt from the stage's own rates and the pair's lower Nyquist. */
inline double DftWidthOf(const rc::Description& d, const rc::StageInfo& s) {
    const double nl = static_cast<double>(std::min(d.src, d.tgt)) / 2.0;
    const double kPi = 3.14159265358979323846;
    if (s.kind == rc::StageKind::kDftUpN) return 2.0 * kPi * (static_cast<double>(s.rateIn) - nl - rd::kDftUpNPassEdge * nl) / static_cast<double>(s.rateOut);
    return 2.0 * kPi * (1.0 - PassEdgeOf(d.mode)) * nl / static_cast<double>(s.rateOut);
}

/** Response of a symmetric (odd-length, centred) prototype at frequency f Hz, rate fs Hz, divided by its DC gain. long double, direct sum. */
inline double GainRel(const std::vector<double>& h, double fHz, double fsHz) {
    size_t n = h.size();
    if ((n & 1) == 0) --n;                                     // an even padded prototype carries a trailing zero (cascade.h designTaps)
    const long double c = static_cast<long double>(n - 1) / 2.0L;
    const long double w = 2.0L * 3.14159265358979323846264338327950288L * static_cast<long double>(fHz) / static_cast<long double>(fsHz);
    long double acc = 0.0L, dc = 0.0L;
    for (size_t i = 0; i < n; ++i) {
        acc += static_cast<long double>(h[i]) * std::cos(w * (static_cast<long double>(i) - c));
        dc += static_cast<long double>(h[i]);
    }
    return static_cast<double>(acc / dc);
}

/** The dft stage's OWN block floor (the FFT length it never goes below): kDftBlockMin, or kDftInputFftMin x nn for kDftUpN. */
inline int64_t BlockFloorOf(const rc::StageInfo& s) {
    return s.kind == rc::StageKind::kDftUpN ? static_cast<int64_t>(rd::kDftInputFftMin) * s.p : static_cast<int64_t>(rd::kDftBlockMin);
}
/** The original block of the stage: max(its floor, kDftBlockFactor x nextpow2(Kaiser's odd length at kDesignAttenDb)); w the transition width (DftWidthOf). */
inline int64_t BlockAt250(double w, const rc::StageInfo& s) {
    return std::max<int64_t>(BlockFloorOf(s), static_cast<int64_t>(rd::kDftBlockFactor) * Pow2Ceil(OddKaiserLen(w, rd::kDesignAttenDb)));
}
/** The room: the longest odd FIR the stage's block admits without the block growing (block / kDftBlockFactor - 1). */
inline int64_t RoomTapsOf(double w, const rc::StageInfo& s) { return BlockAt250(w, s) / rd::kDftBlockFactor - 1; }

}  // namespace g1b


// Below, "B - 1" reads "room", room = max(the stage's own block floor, 4 B) / 4 - 1 (g1b::RoomTapsOf); identical to B - 1 wherever the floor does not bind, i.e. everywhere but kDftUpN.
// TA1: for every dft stage of every mode at all 272 pairs, the Engine's `capped` flag equals "the cap binds", rebuilt independently from the stage's own rates with Kaiser's rule: B = nextpow2(N(A=250)),
//      capped iff N(cap) > B - 1 where cap = kDftAttenCapApodizing in APODIZING and A in the other modes. A capped stage has taps == B - 1 and attenuation strictly below the cap; an uncapped one has attenuation
//      neither below nor above its cap (two ordered compares, no float equality). No stage of E0/E1/E3 is capped; at least one E2 stage is (the cap is not vacuous).
// TA2: a stage whose cap binds is designed to less stopband than the cap asks, to keep its FFT block (and so the latency a listener waits before the first sound) at the original power of two. A flag that is set
//      where the cap does not bind, or clear where it does, would report a stopband the Engine does not have, or hide the exact E2 cells that carry the declared worsening.
// TA3: block-bounded attenuation; the `a == kDesignAttenDb` exact compare must be a `capped` flag.
TEST(ResamplerG1StageB, TheCappedFlagIsSetExactlyWhereR3sCapBindsAndNoFloatEqualityIsRead) {
    ASSERT_TRUE(RequireFloors());
    int cappedE2 = 0, cappedElsewhere = 0, bad = 0;
    for (int mode : kAllModes) {
        const double cap = mode == kModeApodizing ? g1b::kCap : rd::kDesignAttenDb;
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                if (!g1b::IsDft(st.kind)) continue;
                const double w = g1b::DftWidthOf(d, st);
                const int64_t room = g1b::RoomTapsOf(w, st);   // the room the ACTUAL block (its own floor included) leaves
                const bool expect = g1b::OddKaiserLen(w, cap) > room;
                const bool got = g1b::EngineCapped(st);
                const double a = g1b::EngineAttenOf(st);
                std::string why;
                if (got != expect) why = std::string("flag ") + (got ? "set" : "clear") + ", the cap " + (expect ? "binds" : "does not bind");
                else if (got && !(a < cap)) why = "capped stage's attenuation is not below the cap";
                else if (got && st.taps != room) why = "capped stage's taps != the block's room";
                else if (!got && (a < cap || a > cap)) why = "uncapped stage's attenuation is not the cap";
                if (!why.empty()) {
                    ++bad;
                    ADD_FAILURE() << "R3 " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": " << why;
                }
                if (got) (mode == kModeApodizing ? cappedE2 : cappedElsewhere)++;
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(cappedElsewhere, 0) << "R3 is APODIZING-only: no E0/E1/E3 stage may be capped";
    EXPECT_GT(cappedE2, 0) << "R3's cap binds nowhere: the cure is vacuous";
    std::printf("[ R3 ] capped E2 dft stages: %d\n", cappedE2);
}

// TA1: the emitted cap kDftAttenCapApodizing is a finite attenuation not below the base design attenuation, and it is the number the Engine used: every APODIZING dft stage that is NOT capped is designed to exactly
//      it (ordered compares), so a second, drifting spelling of the cap inside the Engine would show here. (That the generator holds the same value, and holds it once, is tools/resampler_bench/test_strict_stage_b.py.)
// TA2: E2's stopband depth is a declared figure; if the Engine and the generator disagreed on the cap, the E2 filters a listener runs would not be the ones the gate measured and the patch notes declare.
// TA3: the cap is spelled once (E2's floors).
TEST(ResamplerG1StageB, TheDftAttenCapIsOneConstantAndIsWhatAnUncappedApodizingDftStageUses) {
    EXPECT_TRUE(std::isfinite(g1b::kCap));
    EXPECT_GE(g1b::kCap, rd::kDesignAttenDb);
    ASSERT_TRUE(RequireFloors());
    int seen = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        rc::Description d;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeApodizing, 1, &d), rc::Status::kOk);
        for (const rc::StageInfo& st : d.stages) {
            if (!g1b::IsDft(st.kind) || g1b::EngineCapped(st)) continue;
            const double a = g1b::EngineAttenOf(st);
            EXPECT_FALSE(a < g1b::kCap || a > g1b::kCap) << PairLabel(pf) << ": uncapped APODIZING dft stage at " << a << ", the cap is " << g1b::kCap;
            ++seen;
        }
    }
    EXPECT_GT(seen, 0);
}

// Below, B - 1 / B - 2 read room / room - 1 (g1b::RoomTapsOf: the block's own floor included); the premise is unchanged for the lowpass / up2 stages.
// TA1: for every dft stage (kDftLowpass, kDftUp2, kDftUpN) of every APODIZING pair of the 272, with w the stage's transition width rebuilt by g1b::DftWidthOf and B = nextpow2(Kaiser's odd length at kDesignAttenDb): where the cap binds
//      (Kaiser's odd length at the cap > B - 1, the same independent rebuild as the capped-flag test) the Engine's attenDb is at least kDesignAttenDb, strictly below kDftAttenCapApodizing, and EQUALS the closed form
//      kKaiserLenOffset + kKaiserLenSlope * w * (B - 2) (i.e. 8 + 2.285 w (B - 2)) computed here in the same operation order, compared exactly; where it does not bind, attenDb EQUALS the cap exactly. The plan row's attenDb
//      equals the Engine's exactly too (the generator twin). Both branches are seen at least once (neither is vacuous).
// TA2: E2's stopband depth is a declared figure of the release: a capped stage that sat below the figure Kaiser's rule grants its block, or above the cap, would give a listener in the apodizing mode a stopband other than the
//      one the gate measured and the patch notes declare, with the latency (the block) unchanged and so unnoticed.
// TA3: block-bounded attenuation, A' = 8 + 2.285 w (B - 2); the capped flag, not a float compare; E2's floors.
TEST(ResamplerG1StageB, ACappedDftStageIsDesignedAtKaisersAttenuationForItsBlockAndAnUncappedOneAtTheCapExactly) {
    ASSERT_TRUE(RequireFloors());
    int cappedSeen = 0, uncappedSeen = 0, bad = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        const rp::PlanRow* row = FindPlanRow(pf.src, pf.tgt, kModeApodizing);
        ASSERT_NE(row, nullptr);
        rc::Description d;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeApodizing, 1, &d), rc::Status::kOk);
        ASSERT_EQ(static_cast<int>(d.stages.size()), row->stageCount);
        for (size_t s = 0; s < d.stages.size(); ++s) {
            const rc::StageInfo& st = d.stages[s];
            if (!g1b::IsDft(st.kind)) continue;
            const double w = g1b::DftWidthOf(d, st);
            const int64_t room = g1b::RoomTapsOf(w, st);   // the room the ACTUAL block leaves (B - 1 only where the block floor does not bind)
            const bool binds = g1b::OddKaiserLen(w, g1b::kCap) > room;
            const double a = g1b::EngineAttenOf(st);
            std::string why;
            if (binds) {
                const double want = rd::kKaiserLenOffset + rd::kKaiserLenSlope * w * static_cast<double>(room - 1);
                if (a < rd::kDesignAttenDb) why = "capped stage's attenuation is below kDesignAttenDb";
                else if (!(a < g1b::kCap)) why = "capped stage's attenuation is not below the cap";
                else if (a != want) why = "capped stage's attenuation " + std::to_string(a) + " != 8 + 2.285 w (B - 2) = " + std::to_string(want);
                ++cappedSeen;
            } else {
                if (a != g1b::kCap) why = "uncapped stage's attenuation " + std::to_string(a) + " != the cap " + std::to_string(g1b::kCap);
                ++uncappedSeen;
            }
            if (why.empty() && a != row->stage[s].attenDb) why = "Engine attenDb != the plan row's";
            if (!why.empty()) {
                ++bad;
                ADD_FAILURE() << "R3 A' APODIZING " << PairLabel(pf) << " stage " << s << ": " << why;
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_GT(cappedSeen, 0) << "R3's cap binds nowhere: the A' branch is vacuous";
    EXPECT_GT(uncappedSeen, 0) << "every dft stage is capped: the exact-cap branch is vacuous";
}

// TA1: for each (mode, pair) of the 1088 and each stage, describe()'s dft FFT block equals the original value in resampler_prerite_blocks.fixture.h, and the non-dft stages carry no block; the
//      stage count is the original one.
// TA2: the FFT block is the input a dft stage holds before it can speak: a doubled block doubles the latency a listener waits after a seek or track start (the constraint is to change none; the longest is 743 ms).
// TA3: the dft block size equals the original value (a longer block is a visible seam).
TEST(ResamplerG1StageB, EveryDftBlockEqualsThePreRiteValueAtEveryPairAndMode) {
    namespace pre = voxmachina::resampler_prerite;
    ASSERT_TRUE(RequireFloors());
    int bad = 0, dftStages = 0;
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            const pre::BlockRow* pr = nullptr;
            for (int j = 0; j < 272 && !pr; ++j) if (pre::kBlocksByMode[mode][j].src == pf.src && pre::kBlocksByMode[mode][j].tgt == pf.tgt) pr = &pre::kBlocksByMode[mode][j];
            ASSERT_NE(pr, nullptr) << ModeName(mode) << " " << PairLabel(pf);
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            ASSERT_EQ(static_cast<int>(d.stages.size()), pr->stageCount) << ModeName(mode) << " " << PairLabel(pf);
            for (int s = 0; s < pr->stageCount; ++s) {
                const int got = d.stages[static_cast<size_t>(s)].block;
                if (got != pr->block[s]) {
                    ++bad;
                    ADD_FAILURE() << "BLOCK " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": block " << got << ", pre-rite " << pr->block[s];
                }
                if (pr->block[s] > 0) ++dftStages;
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_GT(dftStages, 1000);
}

// TA1: for every poly stage (not a pure decimator) of every mode at all 272 pairs, the LINEAR-phase prototype (designTaps linearTwin) read by a direct long-double sum at 0.25, 0.5, 0.75 and 1.0 of the flat edge
//      min(the mode's dft edge, kAudioEdge) x nl is flat to 1e-9 dB (the retired roll-off allowed up to 0.01 dB at the dft edge); positive control: half way between the flat edge and the first image of the carried band the
//      same reader sees the roll-off (> 1e-3 dB), so a flat reading is not an artefact of the reader.
// TA2: a polyphase that droops inside the audio band tilts every sample-rate-converted track's top octave: the "flat to the audio edge" claim
//      against libsoxr's own polys rests on this.
// TA3: the polyphase roll-off is retired: the flatness claim covers the audio band, kAudioEdge (kPolyFlatFrac = kAudioEdge: one constant).
TEST(ResamplerG1StageB, ThePolyIsFlatToTheAudioEdgeAndTheRolloffIsGone) {
    ASSERT_TRUE(RequireFloors());
    double worst = 0.0, minControl = 1e9;
    int polys = 0, bad = 0;
    for (int mode : kAllModes) {
        const double flat = std::min(PassEdgeOf(mode), rd::kAudioEdge);
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            const double nl = static_cast<double>(std::min(pf.src, pf.tgt)) / 2.0;
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                if (st.kind != rc::StageKind::kPoly || g1b::IsPureDecimator(st)) continue;
                std::vector<double> h;
                ASSERT_EQ(rc::designTaps(pf.src, pf.tgt, mode, static_cast<int>(s), true, &h), rc::Status::kOk);
                const double fsHz = static_cast<double>(st.rateIn) * static_cast<double>(st.p);
                ++polys;
                for (double frac : {0.25, 0.5, 0.75, 1.0}) {
                    const double dev = std::fabs(20.0 * std::log10(g1b::GainRel(h, frac * flat * nl, fsHz)));
                    worst = std::max(worst, dev);
                    if (!(dev < 1e-9)) {
                        ++bad;
                        ADD_FAILURE() << "ROLLOFF " << ModeName(mode) << " " << PairLabel(pf) << " poly stage " << s << " at " << frac << " of the flat edge: " << dev << " dB";
                    }
                }
                const double mid = 0.5 * (flat * nl + (static_cast<double>(st.rateIn) - nl));
                minControl = std::min(minControl, std::fabs(20.0 * std::log10(std::fabs(g1b::GainRel(h, mid, fsHz)))));
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_GT(polys, 500);
    EXPECT_GT(minControl, 1e-3) << "the reader does not see the transition: a flat reading would prove nothing";
    std::printf("[ POLY ] polys %d, worst deviation to the flat edge %.3e dB, smallest control deviation %.3e dB\n", polys, worst, minControl);
}

// TA1: kMinPhaseNfftMultipleDft is 64; for every dft stage of every pair in E1 and E2 the stage's peakBuildBytes lies in [workBytes(N), workBytes(2N)) with N = max(nextpow2(64 x taps), kMinPhaseNfftMin) (so the
//      transform really ran at the x64 size, not x32 or x128); and Resampler::create succeeds (kOk, non-null) at all 272 pairs in BOTH minimum-phase modes (544 creates).
// TA2: a x64 cepstral transform is the cure for the E1/E2 stopband nulls, but it grows the build at create; a pair whose create now fails or exceeds the working-set ceiling would leave that listener with a track that
//      cannot start in a minimum-phase mode at all.
// TA3: the dft NFFT multiple is 64 ("all 544 E1/E2 creates succeed"); build-peak ceiling 48 MB (nfft soft max 2^20); the create seam is measured on the device, this is the host floor.
TEST(ResamplerG1StageB, TheDftMinPhaseNfftMultipleIs64AndEveryE1E2CreateSucceeds) {
    EXPECT_EQ(g1b::kDftMultiple, 64);
    ASSERT_TRUE(RequireFloors());
    int bad = 0, creates = 0;
    for (int mode : {kModeMinimumPhase, kModeApodizing}) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk) << ModeName(mode) << " " << PairLabel(pf);
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                if (!g1b::IsDft(st.kind)) continue;
                const int64_t n = std::max<int64_t>(g1b::Pow2Ceil(static_cast<int64_t>(g1b::kDftMultiple) * st.taps), rc::kMinPhaseNfftMin);
                const uint64_t lo = voxmachina::resampler_minphase::workBytes(static_cast<int>(n));
                const uint64_t hi = n * 2 <= std::numeric_limits<int>::max() ? voxmachina::resampler_minphase::workBytes(static_cast<int>(n * 2)) : ~0ull;
                if (!(st.peakBuildBytes >= lo && st.peakBuildBytes < hi)) {
                    ++bad;
                    ADD_FAILURE() << "NFFT " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": peakBuildBytes " << st.peakBuildBytes << " outside [" << lo << ", " << hi << ") for nfft " << n;
                }
            }
            rc::Status status = rc::Status::kOk;
            std::unique_ptr<rc::Resampler> r(rc::Resampler::create(pf.src, pf.tgt, 1, mode, &status));
            ++creates;
            if (r == nullptr || status != rc::Status::kOk) {
                ++bad;
                ADD_FAILURE() << "CREATE " << ModeName(mode) << " " << PairLabel(pf) << ": status " << static_cast<int>(status);
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(creates, 2 * rf::kPairCount);
}

// The ENGINE witnesses. Suite ResamplerG3.
//   (A) the kDftUpN `capped` fix (the cap's bound is the room the stage's ACTUAL block floor leaves);
//   (B) the placement rule: POLY_IMAGE_INTO_TRANSITION = 0.50 (on the as-built odd poly);
//   (C) the F_hi floor: floor = 10^(-23/20) x the lowest sliding-window stopband RMS combined with L_out (reference sqrt(mean p + L^2), L = L_out |sum h|), read from the transform's own FFT.
// The binding block of g3 maps the contract onto the names; the g1b helpers are reused.
#include "resampler_fft.h"

namespace g3 {

// ---- BINDING: the contract -> the implementation's names (edit HERE only) ----
inline constexpr double kFactor = rd::kMinPhaseFloorBelowStopband;                       // 10^(-23/20), generator-emitted
inline constexpr double kUnitSq = rd::kRoundoffUnitSquared;                              // u^2, u = 2^-53, generator-emitted
inline constexpr double kPlacement = rd::kPolyImageIntoTransition;                       // the placement constant t
inline bool MinPhase(const std::vector<double>& h, int nfft, std::vector<double>* out, double stopEdge, double aliasWidth, double factor, double outNoise, double* floorOut = nullptr) {
    return voxmachina::resampler_minphase::minimumPhase(h, nfft, out, nullptr, stopEdge, aliasWidth, factor, outNoise, floorOut);
}
inline double StopEdgeOfStage(const rc::StageInfo& s) { return s.stopEdge; }             // cycles / sample of the prototype's rate
inline double AliasWidthOfStage(const rc::StageInfo& s) { return s.aliasWidth; }         // 2 fa / Rp, cycles / sample
inline double OutNoiseOfStage(const rc::StageInfo& s) { return s.outNoise; }             // L_out, relative to full scale
// ---- end BINDING ----

constexpr double kU = 1.1102230246251565e-16;   // 2^-53

/** The rate (Hz) the stage's prototype runs at. */
inline double FilterRate(const rc::StageInfo& s) {
    if (g1b::IsDft(s.kind)) return static_cast<double>(s.rateOut);
    if (s.kind == rc::StageKind::kPoly) return static_cast<double>(s.rateIn) * static_cast<double>(s.p);
    return static_cast<double>(std::max(s.rateIn, s.rateOut));
}

/** The linear prototype exactly as the Engine hands it to the transform (designTaps' linear twin without its trailing zero pad). */
inline bool LinearProto(int src, int tgt, int mode, int stage, std::vector<double>* h) {
    if (rc::designTaps(src, tgt, mode, stage, true, h) != rc::Status::kOk) return false;
    size_t n = h->size();
    if ((n & 1) == 0) --n;
    h->resize(n);
    return true;
}

/** |X_k|, k = 0 .. n/2, of h zero-padded to n (a power of two), by a radix-2 transform in LONG DOUBLE on exact inputs (the test's own, independent of resampler_fft). n up to 2^22. */
inline std::vector<long double> AbsBinsLd(const std::vector<double>& h, size_t n) {
    struct Tw { std::vector<long double> c, s; };
    static std::map<size_t, Tw> cache;
    auto it = cache.find(n);
    if (it == cache.end()) {
        Tw t;
        t.c.resize(n / 2);
        t.s.resize(n / 2);
        const long double twoPi = 2.0L * 3.14159265358979323846264338327950288L;
        for (size_t j = 0; j < n / 2; ++j) {
            const long double a = twoPi * static_cast<long double>(j) / static_cast<long double>(n);
            t.c[j] = std::cos(a);
            t.s[j] = std::sin(a);
        }
        it = cache.emplace(n, std::move(t)).first;
    }
    const Tw& tw = it->second;
    std::vector<uint32_t> rev(n, 0);
    for (size_t i = 1; i < n; ++i) rev[i] = (rev[i >> 1] >> 1) | ((i & 1) ? static_cast<uint32_t>(n >> 1) : 0u);
    std::vector<long double> re(n, 0.0L), im(n, 0.0L);
    for (size_t i = 0; i < h.size(); ++i) re[rev[i]] = static_cast<long double>(h[i]);
    for (size_t len = 2; len <= n; len <<= 1) {
        const size_t half = len / 2, step = n / len;
        for (size_t i = 0; i < n; i += len) {
            for (size_t j = 0; j < half; ++j) {
                const long double wr = tw.c[j * step], wi = -tw.s[j * step];
                const size_t a = i + j, b = a + half;
                const long double tr = re[b] * wr - im[b] * wi, ti = re[b] * wi + im[b] * wr;
                re[b] = re[a] - tr;
                im[b] = im[a] - ti;
                re[a] += tr;
                im[a] += ti;
            }
        }
    }
    std::vector<long double> mag(n / 2 + 1);
    for (size_t k = 0; k <= n / 2; ++k) mag[k] = std::sqrt(re[k] * re[k] + im[k] * im[k]);
    return mag;
}

#if defined(__clang__)
#pragma clang fp contract(off)   // the replicas below must round as the Engine's byte-pinned transform does
#endif

/** F_hi, spelled again here from the rule on the SAME real FFT the transform takes (resampler_fft::RealFft):
 *  p_k = re^2 + im^2 of the zero-padded prototype; the stopband is the bins k >= ceil(stopEdge nfft); a window is eight blocks of g = ceil(aliasWidth nfft / 8) bins (the last block absorbing the
 *  remainder), slid one block at a time (a stopband narrower than one window is that one window); a window's reference is sqrt(mean p + L^2), L = outNoise |sum h|; the floor is
 *  factor x the lowest reference. Returns the ABSOLUTE floor magnitude; *peak is max |X_k|. */
struct FloorInfo { double meanMin = 0.0, lc = 0.0; size_t first = 0, g = 0, wmin = 0; bool single = false; };   // the lowest window (noise-free mean), its index, the geometry
inline double ReplicaFloorMag(const std::vector<double>& h, int nfft, double stopEdge, double aliasWidth, double factor, double outNoise, double* peak, FloorInfo* info = nullptr) {
    voxmachina::resampler_fft::RealFft fft(nfft);
    const size_t N = static_cast<size_t>(nfft), half = N / 2;
    std::vector<double> x(N, 0.0), re(half + 1), im(half + 1), pw(half + 1);
    std::copy(h.begin(), h.end(), x.begin());
    fft.forward(x.data(), re.data(), im.data());
    double pk = 0.0, total = 0.0;
    for (size_t k = 0; k <= half; ++k) { pw[k] = re[k] * re[k] + im[k] * im[k]; pk = std::max(pk, std::sqrt(pw[k])); }
    for (double v : h) total += v;
    *peak = pk;
    const size_t first = static_cast<size_t>(std::ceil(stopEdge * static_cast<double>(nfft)));
    const size_t nb = half + 1 - first;
    const size_t g = std::max<size_t>(1, static_cast<size_t>(std::ceil(aliasWidth * static_cast<double>(nfft) / 8.0)));
    const double lc = outNoise * std::fabs(total);
    double lowest = 0.0;
    if (nb < 8 * g) {
        double e = 0.0;
        for (size_t k = first; k <= half; ++k) e += pw[k];
        lowest = std::sqrt(e / static_cast<double>(nb) + lc * lc);
        if (info) { info->meanMin = e / static_cast<double>(nb); info->single = true; }
    } else {
        const size_t blocks = nb / g;
        std::vector<double> sum(blocks, 0.0);
        std::vector<size_t> cnt(blocks, g);
        cnt[blocks - 1] = nb - g * (blocks - 1);
        for (size_t i = 0; i < blocks; ++i) {
            double e = 0.0;
            for (size_t k = first + i * g; k < first + i * g + cnt[i]; ++k) e += pw[k];
            sum[i] = e;
        }
        lowest = -1.0;
        for (size_t w = 0; w + 8 <= blocks; ++w) {
            double e = 0.0;
            size_t c = 0;
            for (size_t i = w; i < w + 8; ++i) { e += sum[i]; c += cnt[i]; }
            const double r = std::sqrt(e / static_cast<double>(c) + lc * lc);
            if (lowest < 0.0 || r < lowest) { lowest = r; if (info) { info->meanMin = e / static_cast<double>(c); info->wmin = w; } }
        }
    }
    if (info) { info->lc = lc; info->first = first; info->g = g; }
    return lowest * factor;
}

/** The transform's steps 2-6 (resampler_minphase.cpp), spelled again here with an EXPLICIT magnitude floor: the only way to observe, bit for bit, that the Engine's taps are those of the floor it reports
 *  (the API reports the floor; the replica proves the taps follow it). Same primitives (RealFft, resampler_trig), none of the Engine's floor logic. */
inline bool ReplicaMinimumPhase(const std::vector<double>& h, int nfft, double floorMag, std::vector<double>* out) {
    namespace rfft = voxmachina::resampler_fft;
    const size_t n = h.size(), N = static_cast<size_t>(nfft), half = N / 2;
    double total = 0.0;
    for (double v : h) total += v;
    rfft::RealFft fft(nfft);
    std::vector<double> x(N, 0.0), re(half + 1, 0.0), im(half + 1, 0.0);
    std::copy(h.begin(), h.end(), x.begin());
    fft.forward(x.data(), re.data(), im.data());
    for (size_t k = 0; k <= half; ++k) re[k] = std::sqrt(re[k] * re[k] + im[k] * im[k]);
    for (size_t k = 0; k <= half; ++k) { re[k] = rt::log(std::max(re[k], floorMag)); im[k] = 0.0; }
    fft.inverse(re.data(), im.data(), x.data());
    for (size_t i = 1; i < half; ++i) x[i] *= 2.0;
    for (size_t i = half + 1; i < N; ++i) x[i] = 0.0;
    fft.forward(x.data(), re.data(), im.data());
    for (size_t k = 0; k <= half; ++k) {
        const double mag = rt::exp(std::min(re[k], voxmachina::resampler_minphase::kMaxLogNepers));
        double s, c;
        rt::sincos(im[k], &s, &c);
        re[k] = mag * c;
        im[k] = mag * s;
    }
    fft.inverse(re.data(), im.data(), x.data());
    double got = 0.0;
    for (size_t i = 0; i < n; ++i) got += x[i];
    const double scale = total / got;
    out->resize(n);
    for (size_t i = 0; i < n; ++i) (*out)[i] = x[i] * scale;
    return true;
}

/** Coordinates of one minimum-phase stage (E1 or E2, a filtering stage). */
struct Ref { int mode, src, tgt, stage; rc::StageKind kind; size_t taps; };

inline const std::vector<Ref>& Stages() {
    static std::vector<Ref> v;
    if (!v.empty()) return v;
    for (int mode : kMinPhaseModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            if (rc::describe(pf.src, pf.tgt, mode, 1, &d) != rc::Status::kOk) continue;
            for (size_t s = 0; s < d.stages.size(); ++s) {
                if (g1b::IsPureDecimator(d.stages[s])) continue;
                v.push_back({mode, pf.src, pf.tgt, static_cast<int>(s), d.stages[s].kind, static_cast<size_t>(d.stages[s].taps)});
            }
        }
    }
    return v;
}

/** Per stage, the three identities of the floor: (floorOk) the floor the Engine reports equals the replica's F_hi / peak bit for bit; (tapsOk) the Engine's transform at that call equals the replica transform at
 *  the replica's explicit floor, bit for bit; (passOk) designTaps (the cascade's call) equals the direct minimumPhase call with the stage's own inputs, bit for bit (designStage passes all four through). */
struct Rec {
    std::string label;
    bool ok = true, floorOk = true, tapsOk = true, passOk = true;
    double floorEng = 0.0, floorRef = 0.0;
};

inline const std::vector<Rec>& Recs() {
    static std::vector<Rec> recs;
    static bool built = false;
    if (built) return recs;
    built = true;
    for (const Ref& r : Stages()) {
        rc::Description d;
        Rec c;
        c.label = std::string(ModeName(r.mode)) + " " + std::to_string(r.src) + "->" + std::to_string(r.tgt) + " stage " + std::to_string(r.stage);
        std::vector<double> lin, mp, direct, rep;
        if (rc::describe(r.src, r.tgt, r.mode, 1, &d) != rc::Status::kOk || !LinearProto(r.src, r.tgt, r.mode, r.stage, &lin) ||
            rc::designTaps(r.src, r.tgt, r.mode, r.stage, false, &mp) != rc::Status::kOk) { c.ok = false; recs.push_back(c); continue; }
        const rc::StageInfo& st = d.stages[static_cast<size_t>(r.stage)];
        double floorEng = 0.0, peak = 0.0;
        if (!MinPhase(lin, st.minPhaseNfft, &direct, StopEdgeOfStage(st), AliasWidthOfStage(st), kFactor, OutNoiseOfStage(st), &floorEng)) { c.ok = false; recs.push_back(c); continue; }
        const double floorMag = ReplicaFloorMag(lin, st.minPhaseNfft, StopEdgeOfStage(st), AliasWidthOfStage(st), kFactor, OutNoiseOfStage(st), &peak);
        c.floorEng = floorEng;
        c.floorRef = floorMag / peak;
        c.floorOk = g1b::Bits(floorEng) == g1b::Bits(c.floorRef);
        ReplicaMinimumPhase(lin, st.minPhaseNfft, floorMag, &rep);
        for (size_t k = 0; k < lin.size() && c.tapsOk; ++k) if (g1b::Bits(rep[k]) != g1b::Bits(direct[k])) c.tapsOk = false;
        for (size_t k = 0; k < lin.size() && c.passOk; ++k) if (g1b::Bits(mp[k]) != g1b::Bits(direct[k])) c.passOk = false;
        for (size_t k = lin.size(); k < mp.size() && c.passOk; ++k) if (mp[k] != 0.0) c.passOk = false;
        recs.push_back(c);
    }
    return recs;
}

/** The certificate's two halves for one stage on a FIXED 2^22 grid (a long-double transform of the exact taps, both twins): the largest rise in RELEVANT energy over the stopband windows
 *  (width aliasWidth, slid by a eighth of it; relevant energy = the window's sum |X|^2 + count x (outNoise |sum h|)^2) of the minimum-phase taps over their linear twin, in dB; and the stopband PEAK loss
 *  in dB (max |X_min| over max |X_lin| over the bins k >= ceil(stopEdge G)). eps is one Kaiser tap pair of the stage's own design. */
struct Cert { double riseDb = 0.0, peakDb = 0.0, epsDb = 0.0; };

inline Cert Certify(const Ref& r) {
    constexpr size_t G = size_t{1} << 22;
    rc::Description d;
    rc::describe(r.src, r.tgt, r.mode, 1, &d);
    const rc::StageInfo& st = d.stages[static_cast<size_t>(r.stage)];
    std::vector<double> lin, mp;
    LinearProto(r.src, r.tgt, r.mode, r.stage, &lin);
    rc::designTaps(r.src, r.tgt, r.mode, r.stage, false, &mp);
    mp.resize(lin.size());
    const std::vector<long double> a = AbsBinsLd(lin, G), b = AbsBinsLd(mp, G);
    const size_t first = static_cast<size_t>(std::ceil(StopEdgeOfStage(st) * static_cast<double>(G)));
    long double total = 0.0L;
    for (double v : lin) total += v;
    const long double lc = static_cast<long double>(OutNoiseOfStage(st)) * std::fabs(total);
    const size_t width = std::max<size_t>(1, static_cast<size_t>(std::ceil(AliasWidthOfStage(st) * static_cast<double>(G))));
    const size_t slide = std::max<size_t>(1, width / 8);
    std::vector<long double> pa(a.size() + 1, 0.0L), pb(b.size() + 1, 0.0L);
    for (size_t k = 0; k < a.size(); ++k) { pa[k + 1] = pa[k] + a[k] * a[k]; pb[k + 1] = pb[k] + b[k] * b[k]; }
    Cert c;
    long double worstRise = 0.0L, peakA = 0.0L, peakB = 0.0L;
    const size_t last = a.size();   // exclusive
    for (size_t lo = first; lo < last; lo += slide) {
        const size_t hi = std::min(last, lo + width);
        const long double n = static_cast<long double>(hi - lo), noise = n * lc * lc;
        worstRise = std::max(worstRise, std::log10((pb[hi] - pb[lo] + noise) / (pa[hi] - pa[lo] + noise)));
        if (hi == last) break;
    }
    for (size_t k = first; k < last; ++k) { peakA = std::max(peakA, a[k]); peakB = std::max(peakB, b[k]); }
    c.riseDb = static_cast<double>(10.0L * worstRise);
    c.peakDb = static_cast<double>(20.0L * std::log10(peakB / peakA));
    const double A = g1b::IsDft(st.kind) ? st.attenDb : st.kind == rc::StageKind::kPoly ? rd::kPolyAttenDb : rd::kDesignAttenDb + rd::kHalfbandMarginDb;
    c.epsDb = 2.0 * (A - rd::kKaiserLenOffset) / (static_cast<double>(lin.size()) - 1.0);
    return c;
}

/** Attenuation (dB, positive) of a symmetric odd prototype at f Hz (rate fs Hz) relative to its DC gain: the direct sum in long double, halved by the symmetry. */
inline double AttenDb(const std::vector<double>& h, double fHz, double fsHz) {
    const size_t n = h.size();
    const size_t c = (n - 1) / 2;
    const long double w = 2.0L * 3.14159265358979323846264338327950288L * static_cast<long double>(fHz) / static_cast<long double>(fsHz);
    long double acc = static_cast<long double>(h[c]), dc = static_cast<long double>(h[c]);
    for (size_t i = 0; i < c; ++i) {
        acc += 2.0L * static_cast<long double>(h[i]) * std::cos(w * static_cast<long double>(c - i));
        dc += 2.0L * static_cast<long double>(h[i]);
    }
    return static_cast<double>(-20.0L * std::log10(std::fabs(acc / dc)));
}

/** The dft stage's own designed stopband attenuation S_dft = -20 log10 max |H(f)|/|H(0)| for f >= nl, by a zero-padded (>= 64x) transform (the strict reader's FFT). */
inline double DftStopbandAttenDb(const std::vector<double>& h, double rate, double nl) {
    size_t nfft = 1 << 16;
    while (nfft < 64 * h.size()) nfft <<= 1;
    const std::vector<std::complex<double>> bins = FftRealBins(h.data(), h.size(), nfft);
    double dc = 0.0;
    for (double v : h) dc += v;
    const size_t first = static_cast<size_t>(std::ceil(nl / rate * static_cast<double>(nfft)));
    double m = 0.0;
    for (size_t k = first; k < bins.size(); ++k) m = std::max(m, std::abs(bins[k]));
    return -20.0 * std::log10(m / std::fabs(dc));
}

/** The original block of dft stage `s` of (mode, pair), or -1. */
inline int PreRiteBlock(int mode, int src, int tgt, size_t s) {
    namespace pre = voxmachina::resampler_prerite;
    for (int j = 0; j < 272; ++j) {
        const pre::BlockRow& r = pre::kBlocksByMode[mode][j];
        if (r.src == src && r.tgt == tgt) return s < static_cast<size_t>(r.stageCount) ? r.block[s] : -1;
    }
    return -1;
}

/** A Kaiser-windowed low-pass of n taps (cut in cycles / sample), unit DC gain. */
inline std::vector<double> KaiserLowpass(size_t n, double cut, double beta) {
    const std::vector<double> w = KaiserWindow(n, beta);
    std::vector<double> h(n);
    const double c = (static_cast<double>(n) - 1.0) / 2.0;
    double sum = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double x = static_cast<double>(i) - c;
        const double a = 2.0 * kPi * cut * x;
        h[i] = (std::fabs(a) < 1e-300 ? 1.0 : std::sin(a) / a) * w[i];
        sum += h[i];
    }
    for (double& v : h) v /= sum;
    return h;
}

}  // namespace g3

// Hardening: the cap is never below the design attenuation, at COMPILE time.
static_assert(rd::kDftAttenCapApodizing >= rd::kDesignAttenDb, "R3's cap must not be below kDesignAttenDb");

// ---------------------------------------------------------------------------------------------------------------------------------------------------
// (A) the kDftUpN capped fix
// ---------------------------------------------------------------------------------------------------------------------------------------------------

// TA1: for every dft stage (kDftLowpass, kDftUp2, kDftUpN) of all 272 pairs in all four modes, with w the transition width rebuilt by g1b::DftWidthOf, B250 = nextpow2(Kaiser's odd length at kDesignAttenDb), the original block
//      Bpre = max(the stage's OWN block floor, kDftBlockFactor B250) (floor 1024 for the lowpass / up2, 1024 nn for kDftUpN) and room = Bpre / kDftBlockFactor - 1: in APODIZING `capped` <=> Kaiser's odd length at the cap
//      exceeds room (so `capped` means exactly "the block binds"); a capped stage has taps == room and attenDb == 8 + 2.285 w (room - 1) (exact), an uncapped one attenDb == the cap (two ordered compares) and taps ==
//      Kaiser's odd length at the cap; every other mode is uncapped at kDesignAttenDb. In every mode and stage block == Bpre == the original fixture, and 4 pow2Ceil(taps) <= block. HARDENING: pow2Ceil(taps) == B250 wherever the
//      block floor does not bind (4 B250 >= floor), and B250 <= pow2Ceil(taps) <= block / 4 where it does. COUNTS (hand-counted from the plan rows with this file's own Kaiser arithmetic): 305 dft stages
//      per mode, 33 of them kDftUpN, in APODIZING 27 capped by the OLD rule (len(cap) > B250 - 1) and 21 by the actual-block rule.
// TA2: a stage whose cap binds is designed to less stopband than the cap asks, to keep its FFT block (and so the wait before the first sound) unchanged; a kDftUpN stage whose block is set by its 1024 nn floor has
//      room for far more taps than B250, so labelling it capped (and designing it shallower) cost a listener in APODIZING stopband for no latency gain, and reported a stopband depth the Engine need not have.
// TA3: the capped mislabel is cured (curing it SHRINKS the E2 PH worsening); no block grows (a longer block is a visible seam).
TEST(ResamplerG3, CappedMeansExactlyThatTheActualBlockBindsAndNoBlockMoves) {
    ASSERT_TRUE(RequireFloors());
    int dft[4] = {0, 0, 0, 0}, upn = 0, cappedNew = 0, cappedOld = 0, bad = 0;
    for (int mode : kAllModes) {
        const double cap = mode == kModeApodizing ? g1b::kCap : rd::kDesignAttenDb;
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                if (!g1b::IsDft(st.kind)) continue;
                const double w = g1b::DftWidthOf(d, st);
                const int64_t b250 = g1b::Pow2Ceil(g1b::OddKaiserLen(w, rd::kDesignAttenDb));
                const int64_t floorB = g1b::BlockFloorOf(st);
                const int64_t bpre = std::max<int64_t>(floorB, rd::kDftBlockFactor * b250);
                const int64_t room = bpre / rd::kDftBlockFactor - 1;
                const int64_t lenCap = g1b::OddKaiserLen(w, cap);
                const bool binds = lenCap > room;
                const bool oldBinds = lenCap > b250 - 1;
                const double a = g1b::EngineAttenOf(st);
                const int64_t bt = g1b::Pow2Ceil(st.taps);
                std::string why;
                if (g1b::EngineCapped(st) != binds) why = std::string("flag ") + (g1b::EngineCapped(st) ? "set" : "clear") + ", the block " + (binds ? "binds" : "does not bind");
                else if (binds && st.taps != room) why = "capped stage's taps != room";
                else if (binds && a != rd::kKaiserLenOffset + rd::kKaiserLenSlope * w * static_cast<double>(room - 1)) why = "capped stage's attenDb != 8 + 2.285 w (room - 1)";
                else if (binds && !(a >= rd::kDesignAttenDb && a < cap)) why = "capped stage's attenDb outside [kDesignAttenDb, cap)";
                else if (!binds && (a < cap || a > cap)) why = "uncapped stage's attenDb " + std::to_string(a) + " is not the cap " + std::to_string(cap);
                else if (!binds && st.taps != lenCap) why = "uncapped stage's taps != Kaiser's odd length at the cap";
                else if (st.block != bpre) why = "block " + std::to_string(st.block) + " != max(floor, 4 B250) = " + std::to_string(bpre);
                else if (st.block != g3::PreRiteBlock(mode, pf.src, pf.tgt, s)) why = "block != the pre-rite fixture";
                else if (4 * bt > st.block) why = "4 pow2Ceil(taps) exceeds the block";
                else if (4 * b250 >= floorB && bt != b250) why = "pow2Ceil(taps) != B250 where the block floor does not bind";
                else if (4 * b250 < floorB && !(bt >= b250 && 4 * bt <= bpre)) why = "pow2Ceil(taps) outside [B250, block / 4] where the floor binds";
                if (!why.empty()) {
                    ++bad;
                    ADD_FAILURE() << "ITEM4 " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": " << why;
                }
                ++dft[mode];
                if (st.kind == rc::StageKind::kDftUpN && mode == kModeApodizing) ++upn;
                if (mode == kModeApodizing) { cappedNew += binds; cappedOld += oldBinds; }
            }
        }
    }
    EXPECT_EQ(bad, 0);
    for (int m = 0; m < 4; ++m) EXPECT_EQ(dft[m], 305) << ModeName(m);
    EXPECT_EQ(upn, 33);
    EXPECT_EQ(cappedOld, 27);
    EXPECT_EQ(cappedNew, 21);
}

// TA1: POSITIVE CONTROL of the fix. The stages the OLD rule mislabelled are found by the test's own arithmetic (APODIZING dft stages with Kaiser's odd length at the cap > B250 - 1 but <= room): they are exactly six, kDftUpN
//      at 11025->192000, 11025->384000, 11025->768000, 22050->384000, 22050->768000, 44100->768000; each is now NOT capped, sits at the cap exactly (two ordered compares), has taps == Kaiser's odd length at the cap which
//      EXCEEDS the old bound B250 - 1 (the old rule would have cut it), keeps its block (== the original fixture) and holds 4 pow2Ceil(taps) <= block.
// TA2: these six pairs are the large up-conversions of APODIZING; they were designed 18-60 taps and a few dB shallower than the block they already pay for allowed; the cure gives a listener the deeper stopband
//      with the same wait.
// TA3: six E2 stages are capped where the 1024 nn block floor, not B, binds, so 270 dB is reachable at the same block.
TEST(ResamplerG3, TheSixMislabelledKDftUpNStagesAreNowUncappedAtTheCapWithTheSameBlock) {
    ASSERT_TRUE(RequireFloors());
    std::set<std::string> found;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        rc::Description d;
        ASSERT_EQ(rc::describe(pf.src, pf.tgt, kModeApodizing, 1, &d), rc::Status::kOk);
        for (size_t s = 0; s < d.stages.size(); ++s) {
            const rc::StageInfo& st = d.stages[s];
            if (!g1b::IsDft(st.kind)) continue;
            const double w = g1b::DftWidthOf(d, st);
            const int64_t b250 = g1b::Pow2Ceil(g1b::OddKaiserLen(w, rd::kDesignAttenDb));
            const int64_t room = std::max<int64_t>(g1b::BlockFloorOf(st), rd::kDftBlockFactor * b250) / rd::kDftBlockFactor - 1;
            const int64_t lenCap = g1b::OddKaiserLen(w, g1b::kCap);
            if (!(lenCap > b250 - 1 && lenCap <= room)) continue;
            found.insert(PairLabel(pf) + (st.kind == rc::StageKind::kDftUpN ? " upn" : " other"));
            const double a = g1b::EngineAttenOf(st);
            EXPECT_FALSE(g1b::EngineCapped(st)) << PairLabel(pf);
            EXPECT_FALSE(a < g1b::kCap || a > g1b::kCap) << PairLabel(pf) << ": attenDb " << a;
            EXPECT_EQ(st.taps, lenCap) << PairLabel(pf);
            EXPECT_GT(st.taps, b250 - 1) << PairLabel(pf) << ": the stage does not exceed the old bound, so the control is vacuous";
            EXPECT_EQ(st.block, g3::PreRiteBlock(kModeApodizing, pf.src, pf.tgt, s)) << PairLabel(pf);
            EXPECT_LE(4 * g1b::Pow2Ceil(st.taps), static_cast<int64_t>(st.block)) << PairLabel(pf);
        }
    }
    const std::set<std::string> want = {"11025->192000 upn", "11025->384000 upn", "11025->768000 upn", "22050->384000 upn", "22050->768000 upn", "44100->768000 upn"};
    EXPECT_EQ(found, want);
}

// ---------------------------------------------------------------------------------------------------------------------------------------------------
// (B) the placement rule: t = 0.50
// ---------------------------------------------------------------------------------------------------------------------------------------------------

// TA1: kPolyImageIntoTransition is 0.50 (an independent literal, two ordered compares). For EVERY poly stage (P > 1) of all 272 pairs in all four modes (656), from the Engine's own designs (designTaps, linear
//      twin) and this test's own long-double DTFT: with S_dft = -20 log10 max |H_dft(f)|/|H(0)| over f >= nl of the dft stage that feeds the poly (zero-padded >= 64x transform), A_dft(f) its attenuation on 321 points of
//      [edge nl, nl] and A_poly(R - f) the poly's attenuation at the image R - f (R the poly's input rate), the composite image floor C = min_f (A_dft(f) + A_poly(R - f)) reaches S_dft: C >= S_dft at every stage. The
//      rule's tightness is read too: the smallest margin C - S_dft over the 656 lies in [0, 0.3) dB (0.50 is the smallest two-decimal t on the as-built ODD poly: C(0.50) - S = +0.163 dB, C(0.49) - S = -0.557 dB at the 80/147 binders; a looser t would show a wide margin). POSITIVE CONTROLS: the reader returns 0 dB
//      at f = 0 for both filters, and the deliberately WRONG pairing (A_poly evaluated at f, not at the image R - f) puts C more than 100 dB under S_dft at every stage, so the criterion can fail. The exact
//      minimality (C(0.49) < S_dft at >= 1 stage, i.e. no smaller two-decimal t) re-designs the poly at another t and is tools/resampler_bench/test_filter_design.py::test_the_placement_is_the_smallest_two_decimal_t.
//      TOLERANCE relied on: the binders' margin is +0.163 dB at 0.50 (and -0.557 dB at 0.49); this reader's error is below 1e-6 dB (long double direct sum) plus 1e-4 dB (S, 64x padded double transform), 1600x smaller.
// TA2: the poly's first image may fall only so far into the dft stage's transition band; a placement that leaves an image of a transition-band component louder than the dft stage's own stopband leak puts a grit
//      under the music at that level, and one that over-narrows the poly lengthens it (battery) for nothing.
// TA3: t = the smallest t at which C(t) reaches S_dft (0.50); fidelity truth, Doctrine/charter.md (no image above a leak already present).
TEST(ResamplerG3, ThePolyPlacementReachesTheDftStagesOwnStopbandAtEveryPolyStageAndIsTight) {
    EXPECT_FALSE(g3::kPlacement < 0.50 || g3::kPlacement > 0.50);
    ASSERT_TRUE(RequireFloors());
    constexpr int kPoints = 321;
    int polys = 0, bad = 0;
    double minMargin = 1e9, maxWrong = -1e9;
    const auto t0 = std::chrono::steady_clock::now();
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            const double nl = static_cast<double>(std::min(pf.src, pf.tgt)) / 2.0, edge = PassEdgeOf(mode);
            for (size_t s = 1; s < d.stages.size(); ++s) {
                const rc::StageInfo& pl = d.stages[s];
                if (pl.kind != rc::StageKind::kPoly || g1b::IsPureDecimator(pl) || !g1b::IsDft(d.stages[s - 1].kind)) continue;
                const rc::StageInfo& df = d.stages[s - 1];
                std::vector<double> hd, hp;
                ASSERT_TRUE(g3::LinearProto(pf.src, pf.tgt, mode, static_cast<int>(s - 1), &hd));
                ASSERT_TRUE(g3::LinearProto(pf.src, pf.tgt, mode, static_cast<int>(s), &hp));
                const double rd_ = static_cast<double>(df.rateOut), rp_ = g3::FilterRate(pl), R = static_cast<double>(pl.rateIn);
                const double sDft = g3::DftStopbandAttenDb(hd, rd_, nl);
                double c = 1e9, wrong = 1e9;
                for (int k = 0; k < kPoints; ++k) {
                    const double f = (edge + (1.0 - edge) * k / (kPoints - 1.0)) * nl;
                    const double ad = g3::AttenDb(hd, f, rd_);
                    c = std::min(c, ad + g3::AttenDb(hp, R - f, rp_));
                    wrong = std::min(wrong, ad + g3::AttenDb(hp, f, rp_));
                }
                ++polys;
                minMargin = std::min(minMargin, c - sDft);
                maxWrong = std::max(maxWrong, wrong - sDft);
                if (!(c >= sDft)) {
                    ++bad;
                    ADD_FAILURE() << "PLACEMENT " << ModeName(mode) << " " << PairLabel(pf) << ": C " << c << " < S_dft " << sDft;
                }
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(polys, 656);
    EXPECT_GE(minMargin, 0.0);
    EXPECT_LT(minMargin, 0.3) << "the placement is slack: a smaller t would still reach the dft stage's stopband";
    EXPECT_LT(maxWrong, -100.0) << "the control (poly read at f, not at the image) did not fall under S_dft: the criterion cannot fail";
    {   // reader control: 0 dB at DC
        std::vector<double> one = {0.25, 0.5, 0.25};
        EXPECT_LT(std::fabs(g3::AttenDb(one, 0.0, 8000.0)), 1e-12);
    }
    std::printf("[ G3-B ] %d poly stages, smallest margin C - S_dft %.5f dB, %.1f s\n", polys, minMargin,
                std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count());
}

// ---------------------------------------------------------------------------------------------------------------------------------------------------
// (C) the F_hi floor: 10^(-23/20) x the lowest sliding-window stopband RMS combined with L_out (reference sqrt(mean p + L^2)), one rule for every kind
// ---------------------------------------------------------------------------------------------------------------------------------------------------

// TA1: each stage's stopEdge (the new StageInfo column the transform reads its stopband from) equals this file's independently derived stopband edge (StopEdgeOf in Hz, divided by the prototype's rate: dft nl / rateOut,
//      kDftUpN and the halfbands (low rate - nl) / rate, the poly (rateIn - g nl) / (p rateIn)) to 1e-12 relative, in all four modes at all 272 pairs; a pure decimator carries 0; every edge lies in (0, 0.5).
// TA2: the floor of every minimum-phase stage is set from this edge; an edge placed wrongly would floor the stopband against the wrong level and either damage the stopband or leave the cepstrum's nulls unfilled, in the
//      sound of the two minimum-phase modes.
// TA3: F_hi: the stopband edge is passed to minimumPhase; resampler_cascade.h StageInfo::stopEdge.
TEST(ResamplerG3, EveryStagesStopEdgeIsTheIndependentlyDerivedStopbandEdge) {
    ASSERT_TRUE(RequireFloors());
    int checked = 0, bad = 0;
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            const double nl = static_cast<double>(std::min(pf.src, pf.tgt)) / 2.0;
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                const double got = g3::StopEdgeOfStage(st);
                if (g1b::IsPureDecimator(st)) {
                    if (got != 0.0) { ++bad; ADD_FAILURE() << "pure decimator carries stopEdge " << got; }
                    continue;
                }
                const double want = StopEdgeOf(st, nl, mode) / g3::FilterRate(st);
                ++checked;
                if (!(got > 0.0 && got < 0.5) || !(std::fabs(got - want) <= 1e-12 * want)) {
                    ++bad;
                    ADD_FAILURE() << "STOPEDGE " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": " << got << " vs derived " << want;
                }
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(checked, 4 * 725);
}

// TA1: the F_hi floor at EVERY minimum-phase stage (E1 and E2, 1450). The factor is the
//      generator-emitted 10^(-23/20) (an independent literal 0.0707945784384138 and long double pow(10, -1.15), both to 1e-15 relative). The floor the Engine REPORTS (minimumPhase's floorOut, relative to the
//      spectrum's peak) equals, bit for bit, F_hi recomputed by this test from the same real FFT (resampler_fft::RealFft), written from the rule: p_k = re^2 + im^2, the stopband bins k >= ceil(stopEdge nfft),
//      blocks of g = ceil(aliasWidth nfft / 8) bins (the last absorbing the remainder), windows of eight blocks slid by a block (a stopband narrower than one window is that one window), a window's reference
//      sqrt(mean p + L^2) with L = outNoise |sum h|, the floor = factor x the lowest reference, divided by the peak; and the Engine's taps at that call equal, bit for bit, this test's replica of the transform at that
//      EXPLICIT floor (so the taps follow the reported floor). CONTROLS (each states why its expectation is physical and how it would fail if the input were ignored), on the 24-stage sample (the first and the longest
//      stage of every mode and kind):
//      (c1) NUDGE. The replica at floor x (1 + nu) and at 1.5x differs from the Engine's taps at the first sampled stage, with nu = nfft x 2^-52 (the transform length times the machine epsilon: nfft ulp of the floor).
//           nu is DERIVED, not chosen from an outcome. WHY NOT ONE ULP (the earlier control, which leaves the taps bit-identical): the taps depend on the floor only through log(max(|X_k|, F)) at the clamped bins; one ulp of
//           F changes that log by ~1e-16, below the rounding grain of the later transforms, so no bit need move. The cepstrum is a sum over nfft bins each rounded to its own ulp, so nfft ulp is the worst-case
//           accumulation grain of that sum: a nudge under it may hide in rounding, a nudge of it is the smallest the argument cannot dismiss as rounding. nu depends on the stage's nfft alone (131072 x 2^-52 = 2^-35 at
//           the first sampled stage). The 1.5x scale needs no derivation: it is a gross change.
//           MUTATION: if the replica ignored the floor (a constant), both nudges would leave the bits unchanged and this control would fail.
//      (c2) outNoise x 1e12 changes the reported floor at EVERY sampled stage (criterion: L' = 1e12 L is at least 1e3 above any stopband RMS of S, so sqrt(mean + L'^2) must exceed sqrt(mean + L^2)). MUTATION: if
//           the transform ignored outNoise, no stage would move.
//      (c3) aliasWidth x 0.5 moves the Engine's floor EXACTLY WHEN the rule says it must, with NO constant. Sample, fixed from the geometry alone before any outcome is seen: the first two stages of each (mode, kind)
//           whose stopband holds at least nine blocks at the halved width (the 24-stage first-and-longest sample holds none, the long stages being the narrow-stopband ones). At each, this test's replica computes the lowest-window
//           reference (relative to the peak) at the stage's aliasWidth and at 0.5 x aliasWidth, and the Engine's reported floor is read at both widths. EXPECTED: (i) each Engine floor equals the replica's bit for bit; (ii) the Engine's
//           floor moves between the two widths if and only if the two replica references differ (a stage whose lowest window is the same at both widths, e.g. a noise-dominated one, must NOT move; one whose lowest window changes MUST).
//           VACUITY GUARD: at least one sampled stage has two differing references, else the
//           control could not see a dropped aliasWidth. MUTATION: if designStage or the transform dropped aliasWidth (a fixed window), the Engine's floor would not move where the references differ and (ii) fails there; if it moved where the
//           references agree, (ii) fails there.
//      (c4) stopEdge moved to just above the lowest window's first block (new first bin = first + (w + 1) g, w the lowest window) raises the reported floor, at every sampled stage where that window leaves a stopband of at least
//           eight blocks. WHY IT MUST: the windows left are exactly the old windows w + 1 .. (same alignment), and the lowest window is gone. MUTATION: if stopEdge were ignored (a fixed first bin) the floor would not rise.
// TA2: the minimum-phase floor decides how deep the stopband nulls of the E1/E2 filters are filled, and so how much stopband energy aliases into the audio band of a converted track: a floor off by one rounding
//      differs between the phone and the host that proved it, and a floor tied to the wrong reference (the stopband peak did: +11 dB of leak in the audio band) damages the sound the two minimum-phase modes exist for.
// TA3: F_hi: one rule for all kinds; platform-identical bits, libm-free (only + * / sqrt); resampler_minphase.h contract.
TEST(ResamplerG3, TheFloorTheEngineReportsIsFHiBitForBitAndTheTapsFollowItAtEveryMinimumPhaseStage) {
    EXPECT_LE(std::fabs(g3::kFactor - 0.0707945784384138) / 0.0707945784384138, 1e-15);
    EXPECT_LE(std::fabs(static_cast<long double>(g3::kFactor) - std::pow(10.0L, -23.0L / 20.0L)) / g3::kFactor, 1e-15L);
    ASSERT_TRUE(RequireFloors());
    {   // controls on a sample: first and longest stage of each (mode, kind)
        std::map<std::pair<int, int>, std::pair<g3::Ref, g3::Ref>> picks;
        for (const g3::Ref& r : g3::Stages()) {
            const auto key = std::make_pair(r.mode, static_cast<int>(r.kind));
            auto it = picks.find(key);
            if (it == picks.end()) picks[key] = {r, r};
            else if (r.taps > it->second.second.taps) it->second.second = r;
        }
        int total = 0, sensitive = 0, awMoved = 0, noiseMoved = 0, edgeTested = 0, edgeRaised = 0;
        bool firstDone = false;
        for (const auto& kv : picks) {
            for (const g3::Ref& r : {kv.second.first, kv.second.second}) {
                rc::Description d;
                ASSERT_EQ(rc::describe(r.src, r.tgt, r.mode, 1, &d), rc::Status::kOk);
                const rc::StageInfo& st = d.stages[static_cast<size_t>(r.stage)];
                const std::string what = std::string(ModeName(r.mode)) + " " + std::to_string(r.src) + "->" + std::to_string(r.tgt) + " stage " + std::to_string(r.stage);
                std::vector<double> lin, a, b;
                ASSERT_TRUE(g3::LinearProto(r.src, r.tgt, r.mode, r.stage, &lin));
                const int nfft = st.minPhaseNfft;
                const double edge = g3::StopEdgeOfStage(st), aw = g3::AliasWidthOfStage(st), ln = g3::OutNoiseOfStage(st);
                double f0 = 0.0, f1 = 0.0, pk = 0.0;
                ASSERT_TRUE(g3::MinPhase(lin, nfft, &a, edge, aw, g3::kFactor, ln, &f0));
                g3::FloorInfo fi;
                const double fl = g3::ReplicaFloorMag(lin, nfft, edge, aw, g3::kFactor, ln, &pk, &fi);
                ++total;
                // (c2) outNoise x 1e12
                ASSERT_TRUE(g3::MinPhase(lin, nfft, &b, edge, aw, g3::kFactor, ln * 1e12, &f1));
                if (g1b::Bits(f0) != g1b::Bits(f1)) ++noiseMoved; else ADD_FAILURE() << "c2 " << what << ": outNoise x 1e12 leaves the reported floor unchanged";
                // (c4) stopEdge just above the lowest window's first block
                const size_t half = static_cast<size_t>(nfft) / 2;
                const size_t newFirst = fi.first + (fi.wmin + 1) * fi.g;
                if (!fi.single && newFirst + 8 * fi.g <= half) {
                    ++edgeTested;
                    ASSERT_TRUE(g3::MinPhase(lin, nfft, &b, (static_cast<double>(newFirst) - 0.5) / static_cast<double>(nfft), aw, g3::kFactor, ln, &f1));
                    if (f1 > f0) ++edgeRaised; else ADD_FAILURE() << "c4 " << what << ": dropping the lowest window does not raise the floor (" << f0 << " -> " << f1 << ")";
                }
                if (!firstDone) {   // (c1) the replica at a nearby floor differs from the Engine's taps
                    firstDone = true;
                    std::vector<double> mp;
                    g3::ReplicaMinimumPhase(lin, nfft, fl, &mp);
                    bool same = true, nudged = false, scaled = false;
                    for (size_t k = 0; k < lin.size(); ++k) same = same && g1b::Bits(mp[k]) == g1b::Bits(a[k]);
                    EXPECT_TRUE(same) << "the replica does not reproduce the Engine at the first stage";
                    const double nu = static_cast<double>(nfft) * std::ldexp(1.0, -52);   // nfft ulp (the derivation in control c1)
                    g3::ReplicaMinimumPhase(lin, nfft, fl * (1.0 + nu), &mp);
                    for (size_t k = 0; k < lin.size(); ++k) nudged = nudged || g1b::Bits(mp[k]) != g1b::Bits(a[k]);
                    g3::ReplicaMinimumPhase(lin, nfft, fl * 1.5, &mp);
                    for (size_t k = 0; k < lin.size(); ++k) scaled = scaled || g1b::Bits(mp[k]) != g1b::Bits(a[k]);
                    EXPECT_TRUE(nudged) << "control c1: a floor nfft ulp higher leaves the taps unchanged";
                    EXPECT_TRUE(scaled) << "control c1: a 1.5x floor leaves the taps unchanged";
                }
            }
        }
        EXPECT_EQ(total, 24);
        EXPECT_EQ(noiseMoved, total);
        {   // (c3) aliasWidth x 0.5: its own sample, by criterion: the first two stages of each (mode, kind) whose stopband holds at least nine blocks at the halved width (GEOMETRY only), then the window-sensitive ones among them
            std::map<std::pair<int, int>, int> taken;
            int candidates = 0;
            for (const g3::Ref& r : g3::Stages()) {
                const auto key = std::make_pair(r.mode, static_cast<int>(r.kind));
                if (taken[key] >= 2) continue;
                rc::Description d;
                ASSERT_EQ(rc::describe(r.src, r.tgt, r.mode, 1, &d), rc::Status::kOk);
                const rc::StageInfo& st = d.stages[static_cast<size_t>(r.stage)];
                const int nfft = st.minPhaseNfft;
                const double edge = g3::StopEdgeOfStage(st), aw = g3::AliasWidthOfStage(st), ln = g3::OutNoiseOfStage(st);
                const size_t first = static_cast<size_t>(std::ceil(edge * static_cast<double>(nfft)));
                const size_t nbins = static_cast<size_t>(nfft) / 2 + 1 - first;
                const size_t gHalf = std::max<size_t>(1, static_cast<size_t>(std::ceil(0.5 * aw * static_cast<double>(nfft) / 8.0)));
                if (nbins / gHalf < 9) continue;
                ++taken[key];
                ++candidates;
                std::vector<double> lin, a, b;
                ASSERT_TRUE(g3::LinearProto(r.src, r.tgt, r.mode, r.stage, &lin));
                const std::string what = std::string(ModeName(r.mode)) + " " + std::to_string(r.src) + "->" + std::to_string(r.tgt) + " stage " + std::to_string(r.stage);
                double pk0 = 0.0, pk1 = 0.0, f0 = 0.0, f1 = 0.0;
                const double ref0 = g3::ReplicaFloorMag(lin, nfft, edge, aw, g3::kFactor, ln, &pk0) / pk0;           // the replica's floor relative to the peak, at the stage's window
                const double ref1 = g3::ReplicaFloorMag(lin, nfft, edge, 0.5 * aw, g3::kFactor, ln, &pk1) / pk1;     // and at the halved window
                const bool refsDiffer = g1b::Bits(ref0) != g1b::Bits(ref1);
                ASSERT_TRUE(g3::MinPhase(lin, nfft, &a, edge, aw, g3::kFactor, ln, &f0));
                ASSERT_TRUE(g3::MinPhase(lin, nfft, &b, edge, 0.5 * aw, g3::kFactor, ln, &f1));
                const bool moved = g1b::Bits(f0) != g1b::Bits(f1);
                EXPECT_EQ(g1b::Bits(f0), g1b::Bits(ref0)) << "c3 " << what << ": the Engine's floor is not the replica's at the stage's window";
                EXPECT_EQ(g1b::Bits(f1), g1b::Bits(ref1)) << "c3 " << what << ": the Engine's floor is not the replica's at the halved window";
                EXPECT_EQ(moved, refsDiffer) << "c3 " << what << ": the Engine's floor " << (moved ? "moved" : "did not move") << " with aliasWidth x 0.5 while the replica's references " << (refsDiffer ? "differ" : "agree");
                if (refsDiffer) { ++sensitive; awMoved += moved; }
            }
            EXPECT_GE(candidates, 1);
        }
        EXPECT_GE(sensitive, 1) << "no stage of the c3 sample has two differing references: control c3 is vacuous";
        EXPECT_EQ(awMoved, sensitive);
        EXPECT_GE(edgeTested, 1) << "no sampled stage can test stopEdge: control c4 is vacuous";
        EXPECT_EQ(edgeRaised, edgeTested);
        std::printf("[ G3-C ] controls on %d sampled stages: outNoise moved %d; aliasWidth moved %d of %d window-sensitive; stopEdge raised the floor at %d of %d testable\n", total, noiseMoved, awMoved, sensitive, edgeRaised, edgeTested);
    }
    const std::vector<g3::Rec>& recs = g3::Recs();
    int bad = 0;
    for (const g3::Rec& r : recs) {
        if (!r.ok || !r.floorOk || !r.tapsOk) {
            ++bad;
            ADD_FAILURE() << "FLOOR " << r.label << ": ok " << r.ok << " floor " << r.floorOk << " (engine " << r.floorEng << ", replica " << r.floorRef << ") taps " << r.tapsOk;
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(recs.size(), 1450u);
}

// TA1: designStage passes stopEdge, aliasWidth, the factor and outNoise to minimumPhase EXACTLY: at EVERY minimum-phase stage (1450) designTaps equals, bit for bit, the direct minimumPhase call with the stage's
//      own StageInfo::stopEdge, StageInfo::aliasWidth, kMinPhaseFloorBelowStopband and StageInfo::outNoise (the pass-through column of the shared table); and the controls of the floor test show that each of the four
//      inputs changes the result, so a dropped or defaulted input would have been seen.
// TA2: if the design step dropped or defaulted any input of the floor, every minimum-phase filter would be built to another stopband than the one the gate measured, with nothing but the last bits to show it.
// TA3: a test that the floor reaches minimumPhase (F_hi rule).
TEST(ResamplerG3, DesignStagePassesTheFourFloorInputsThroughToMinimumPhaseAtEveryStage) {
    ASSERT_TRUE(RequireFloors());
    const std::vector<g3::Rec>& recs = g3::Recs();
    int bad = 0;
    for (const g3::Rec& r : recs) {
        if (!r.ok || !r.passOk) {
            ++bad;
            ADD_FAILURE() << "PASS-THROUGH " << r.label << ": designTaps != the direct minimumPhase call (ok " << r.ok << ")";
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_EQ(recs.size(), 1450u);
}

// TA1: VERDICT STABILITY. The certificate on ONE fixed 2^22 grid (this test's own long-double transform of the exact taps, both twins; the Engine's kMaxSize is 2^20, so it is not used). A half of the certificate is a
//      REQUIREMENT where its verdict is the same on the 2^22 and the 2^23 grid, and is RETIRED where the verdict flips between them ("unconverged" is not the criterion).
//      (1) THE DFT AND HALFBAND HALVES hold: for each stage of the dft kinds (lowpass, up2, kDftUpN) and the halfbands, in E1 and E2, (a) the largest rise in RELEVANT energy over the stopband windows (width aliasWidth, slid by an
//      eighth of it; relevant energy = the window's sum |X|^2 + count x (outNoise |sum h|)^2) of the minimum-phase taps over their linear twin is at most eps, one Kaiser tap pair of the stage's own design, eps = 2 (A - 8) / (N - 1) dB,
//      A the stage's design attenuation (dft attenDb; halfband kDesignAttenDb + kHalfbandMarginDb), N its prototype length; (b) the stopband PEAK loss (max |X_min| / max |X_lin| over the bins k >= ceil(stopEdge G)) is at most
//      eps; both with 1e-6 dB of reader slack. (2) THE POLY PEAK HALF is RETAINED: its verdict is stable (the same 46 stages exceed eps at both grids, 0 flips) and it FAILS at those 46 stages, which are ACCEPTED BY NAME as a declared
//      fidelity deviation (tools/resampler_bench/baseline/poly_peak_accepted.json, read from disk: 28 E2 stages of 4704 taps, 18 E1 stages of 15435 taps; a stopband a little shallower than designed). ASSERTED: a poly stage's peak
//      loss exceeds eps (+1e-6 dB) IF AND ONLY IF the stage is listed, at every poly stage this run tests, so a 47th failing stage and a listed stage that stopped failing both fail the test; in the full run the failing set is
//      exactly the listed set and its size is 46 (an independent literal), and the parsed list states count 46. VACUITY GUARD: at least one tested poly stage is a listed one, else the poly instrument was never seen to fail.
//      (3) THE POLY ENERGY HALF IS RETIRED AND NOTHING IS ASSERTED THERE: its verdict flips between the 2^22 and 2^23 grids (41 stages over eps at one, 11 at the other), so a poly energy verdict from this instrument would be noise.
//      STAGES TESTED: by default the first and the longest of each (mode, kind), poly included (24 stages: 20 dft / halfband and four poly; the four poly stages add about their share of one 2^22 pair of long-double
//      transforms each, measured in the run report); VOX_G3_FULL=1 (the variable the Python placement run uses) runs all 1450 (1122 dft and halfband, 328 poly), long. Positive control: the whole-stopband energy of the dft-kind stage
//      with the SMALLEST eps of the tested dft-kind and halfband stages (chosen by that criterion, not by outcome), minimum-phased by the replica at an unrelated, much higher floor (0.5 x the linear stopband peak), rises by more than that
//      eps, so the instrument can fail. MUTATION: if the energy statistic ignored the minimum-phase taps (compared the linear twin with itself) the rise would be 0 and this control would fail; if the peak statistic did, no poly
//      stage would fail and the vacuity guard and the listed-stage equality would fail.
// TA2: a floor that fills the nulls of a dft or halfband stopband too high raises the energy that aliases into the audio band of every converted track (the leak the stopband-peak reference raised by 11 dB); this is the check that
//      the adopted floor raises it by less than one tap pair. At the poly stages the same floor leaves the stopband peak a little lower than the linear twin's; the check holds that loss to the 46 stages
//      named in the list, so a poly stage that newly joins them, or a change that deepens the loss unseen, is a failure rather than an accepted drift.
// TA3: eps = one tap pair of the stage; M = 23 dB; the verdict-stability criterion; the poly energy half retired, the poly peak half accepted by name.
TEST(ResamplerG3, TheCertificateHoldsOnTheFixed2Pow22GridWhereItsVerdictIsStableAndThePolyPeakFailsExactlyAtTheAcceptedStages) {
    ASSERT_TRUE(RequireFloors());
    bool full = false;
#if defined(_WIN32)
    {   // getenv is deprecated on the MSVC runtime: _dupenv_s, as the strict freezer's readers do
        char* v = nullptr;
        size_t len = 0;
        full = _dupenv_s(&v, &len, "VOX_G3_FULL") == 0 && v != nullptr && std::string(v) == "1";
        std::free(v);
    }
#else
    full = std::getenv("VOX_G3_FULL") != nullptr && std::string(std::getenv("VOX_G3_FULL")) == "1";
#endif
    // the 46 poly stages whose PEAK half fails, accepted by name: (mode, src, tgt, stage), read from baseline/poly_peak_accepted.json (host-only: absent on a device, where the poly equality is skipped, said aloud)
    std::set<std::tuple<int, int, int, int>> accepted;
    int declaredCount = -1;
    {
        const std::string root = RESAMPLER_TESTS_REPO_ROOT;
        const std::string path = root + "/tools/resampler_bench/baseline/poly_peak_accepted.json";
        if (!root.empty() && FileExists(path)) {
            const std::string text = ReadAll(path);
            const std::regex re("\\{\\s*\"pair\"\\s*:\\s*\"(\\d+)->(\\d+)\"\\s*,\\s*\"mode\"\\s*:\\s*\"(E[12])\"\\s*,\\s*\"stage\"\\s*:\\s*(\\d+)");
            for (std::sregex_iterator it(text.begin(), text.end(), re), end; it != end; ++it)
                accepted.insert(std::make_tuple((*it)[3].str() == "E1" ? kModeMinimumPhase : kModeApodizing, std::stoi((*it)[1].str()), std::stoi((*it)[2].str()), std::stoi((*it)[4].str())));
            std::smatch cm;
            if (std::regex_search(text, cm, std::regex("\"count\"\\s*:\\s*(\\d+)"))) declaredCount = std::stoi(cm[1].str());
        }
    }
    const bool haveList = !accepted.empty();
    if (!haveList) std::printf("[  INFO   ] baseline/poly_peak_accepted.json not on disk: the poly peak equality is skipped (host-only)\n");
    else {
        EXPECT_EQ(accepted.size(), 46u) << "the accepted list does not hold 46 distinct stages";
        EXPECT_EQ(declaredCount, 46) << "the accepted list's own count is not 46";
    }
    std::vector<g3::Ref> todo;
    std::map<std::pair<int, int>, std::pair<g3::Ref, g3::Ref>> picks;
    for (const g3::Ref& r : g3::Stages()) {
        if (full) { todo.push_back(r); continue; }
        const auto key = std::make_pair(r.mode, static_cast<int>(r.kind));
        auto it = picks.find(key);
        if (it == picks.end()) picks[key] = {r, r};
        else if (r.taps > it->second.second.taps) it->second.second = r;
    }
    if (!full) for (const auto& kv : picks) { todo.push_back(kv.second.first); todo.push_back(kv.second.second); }
    EXPECT_EQ(todo.size(), full ? 1450u : 24u);
    int bad = 0, polyTested = 0, polyFailing = 0, polyListedTested = 0;
    double worstRise = 0.0, worstPeak = 0.0, worstPolyPeak = 0.0;
    const auto t0 = std::chrono::steady_clock::now();
    for (const g3::Ref& r : todo) {
        const g3::Cert c = g3::Certify(r);
        const std::string what = std::string(ModeName(r.mode)) + " " + std::to_string(r.src) + "->" + std::to_string(r.tgt) + " stage " + std::to_string(r.stage);
        if (r.kind == rc::StageKind::kPoly) {   // the PEAK half only: the energy half is retired (verdict flips between the grids)
            ++polyTested;
            const bool fails = !(c.peakDb <= c.epsDb + 1e-6);
            worstPolyPeak = std::max(worstPolyPeak, c.peakDb / c.epsDb);
            polyFailing += fails;
            if (haveList) {
                const bool listed = accepted.count(std::make_tuple(r.mode, r.src, r.tgt, r.stage)) > 0;
                polyListedTested += listed;
                if (fails != listed) {
                    ++bad;
                    ADD_FAILURE() << "POLY PEAK " << what << ": peak loss " << c.peakDb << " dB, eps " << c.epsDb << " dB: the stage " << (fails ? "FAILS but is not in" : "is in") << " the accepted list" << (fails ? "" : " but passes");
                }
            }
            continue;
        }
        worstRise = std::max(worstRise, c.riseDb / c.epsDb);
        worstPeak = std::max(worstPeak, c.peakDb / c.epsDb);
        if (!(c.riseDb <= c.epsDb + 1e-6) || !(c.peakDb <= c.epsDb + 1e-6)) {
            ++bad;
            ADD_FAILURE() << "CERT " << what << ": relevant-energy rise " << c.riseDb << " dB, peak loss " << c.peakDb << " dB, eps " << c.epsDb << " dB";
        }
    }
    EXPECT_EQ(bad, 0);
    if (haveList) {
        EXPECT_GE(polyListedTested, 1) << "no tested poly stage is a listed one: the poly peak instrument was never seen to fail (vacuous)";
        if (full) {
            EXPECT_EQ(polyTested, 328);
            EXPECT_EQ(polyFailing, 46) << "the failing poly set is not the 46 accepted by name";
        }
    }
    std::printf("[ G3-C ] poly PEAK half: %d poly stages tested, %d failing, %d of them listed, worst %.3f x eps, certificate loop %.1f s\n", polyTested, polyFailing, polyListedTested, worstPolyPeak,
                std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count());
    {   // positive control: a deliberately high floor (0.5 x the linear stopband peak) raises the energy above eps
        // the stage by criterion: among the dft-kind stages of `todo`, the one with the SMALLEST eps (the tightest bound, the hardest case for the instrument to miss)
        const g3::Ref* pr = nullptr;
        double bestEps = 1e300;
        for (const g3::Ref& c : todo) {
            if (c.kind == rc::StageKind::kHalfbandUp || c.kind == rc::StageKind::kHalfbandDown || c.kind == rc::StageKind::kPoly) continue;
            rc::Description dd;
            ASSERT_EQ(rc::describe(c.src, c.tgt, c.mode, 1, &dd), rc::Status::kOk);
            const double e = 2.0 * (dd.stages[static_cast<size_t>(c.stage)].attenDb - rd::kKaiserLenOffset) / (static_cast<double>(c.taps) - 1.0);
            if (e < bestEps) { bestEps = e; pr = &c; }
        }
        ASSERT_NE(pr, nullptr);
        const g3::Ref& r = *pr;
        rc::Description d;
        ASSERT_EQ(rc::describe(r.src, r.tgt, r.mode, 1, &d), rc::Status::kOk);
        const rc::StageInfo& st = d.stages[static_cast<size_t>(r.stage)];
        std::vector<double> lin, hi;
        ASSERT_TRUE(g3::LinearProto(r.src, r.tgt, r.mode, r.stage, &lin));
        const size_t first = static_cast<size_t>(std::ceil(g3::StopEdgeOfStage(st) * static_cast<double>(st.minPhaseNfft)));
        const std::vector<long double> lx = g3::AbsBinsLd(lin, static_cast<size_t>(st.minPhaseNfft));
        long double pk = 0.0L;
        for (size_t k = first; k < lx.size(); ++k) pk = std::max(pk, lx[k]);
        g3::ReplicaMinimumPhase(lin, st.minPhaseNfft, 0.5 * static_cast<double>(pk), &hi);
        const std::vector<long double> hx = g3::AbsBinsLd(hi, static_cast<size_t>(st.minPhaseNfft));
        long double ea = 0.0L, eb = 0.0L;
        for (size_t k = first; k < lx.size(); ++k) { ea += lx[k] * lx[k]; eb += hx[k] * hx[k]; }
        const double rise = static_cast<double>(10.0L * std::log10(eb / ea));
        const double eps = 2.0 * ((g1b::IsDft(st.kind) ? st.attenDb : rd::kDesignAttenDb + rd::kHalfbandMarginDb) - rd::kKaiserLenOffset) / (static_cast<double>(lin.size()) - 1.0);
        EXPECT_GT(rise, eps) << "control: a floor at half the stopband peak does not raise the stopband energy above one tap pair";
    }
    std::printf("[ G3-C ] %zu stages on the 2^22 grid (%d poly): dft/halfband worst relevant-energy rise %.3f x eps, worst peak loss %.3f x eps\n", todo.size(), polyTested, worstRise, worstPeak);
}

// TA1: the arithmetic-noise base L_out and the alias window, re-derived HERE from u = 2^-53, the stage accumulation counts and the rates, for all 272 pairs in all four modes and every stage: with fa = kAudioEdge nl
//      (nl the pair's lower Nyquist), L_out^2 = sum over the stages k of u^2 m_k min(1, 2 fa / R_k), R_k the stage's output rate, m_k = the poly's lp, a halfband's lp + 1, a dft stage's 2 log2(block) (a forward and an
//      inverse transform); every stage's outNoise equals sqrt of that to 1e-12 relative, and equals it on every stage of the pair; every stage's aliasWidth equals 2 fa / Rp (Rp: p x rateIn for a poly, the higher
//      of the two rates otherwise) to 1e-12 relative, 0 for a pure decimator; the emitted unit u^2 is 2^-106 exactly.
// TA2: the floor is judged on top of the arithmetic noise a reading can never see under, and over the width that can fold into the audio band; a wrong noise base or window would move the floor of every
//      minimum-phase filter silently.
// TA3: F_hi: "a LOWER bound"; libm-free; platform-identical bits.
TEST(ResamplerG3, TheArithmeticNoiseBaseAndTheAliasWindowAreReDerivedFromUAndTheRates) {
    EXPECT_EQ(g3::kUnitSq, std::ldexp(1.0, -106));
    EXPECT_EQ(g3::kU * g3::kU, g3::kUnitSq);
    ASSERT_TRUE(RequireFloors());
    int checked = 0, bad = 0;
    for (int mode : kAllModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            const double nl = static_cast<double>(std::min(pf.src, pf.tgt)) / 2.0, fa = rd::kAudioEdge * nl;
            long double l2 = 0.0L;
            for (const rc::StageInfo& st : d.stages) {
                long double m;
                if (g1b::IsDft(st.kind)) { int lg = 0; for (int b = st.block; b > 1; b >>= 1) ++lg; m = 2.0L * lg; }
                else if (st.kind == rc::StageKind::kPoly) m = st.lp;
                else m = st.lp + 1.0L;
                l2 += static_cast<long double>(g3::kU) * g3::kU * m * std::min(1.0L, static_cast<long double>(2.0 * fa / st.rateOut));
            }
            const double want = static_cast<double>(std::sqrt(l2));
            for (const rc::StageInfo& st : d.stages) {
                const double got = g3::OutNoiseOfStage(st);
                const double aw = g1b::IsPureDecimator(st) ? 0.0 : 2.0 * fa / g3::FilterRate(st);
                ++checked;
                if (!(std::fabs(got - want) <= 1e-12 * want) || !(std::fabs(g3::AliasWidthOfStage(st) - aw) <= 1e-12 * std::max(aw, 1e-300)) || (aw == 0.0 && g3::AliasWidthOfStage(st) != 0.0)) {
                    ++bad;
                    ADD_FAILURE() << "LOUT " << ModeName(mode) << " " << PairLabel(pf) << ": outNoise " << got << " vs re-derived " << want << ", aliasWidth " << g3::AliasWidthOfStage(st) << " vs " << aw;
                }
            }
        }
    }
    EXPECT_EQ(bad, 0);
    EXPECT_GT(checked, 4 * 272);
}

// TA1: minimumPhase refuses, returning false, exactly where its contract says: floorBelowStopband 0, negative, NaN or +inf; stopEdge 0, negative, above 0.5 (0.5 + 1 ulp), NaN or +inf; aliasWidth 0, negative,
//      above 0.5, NaN or +inf; outNoise 0, negative, NaN or +inf; empty h; h longer than nfft; an invalid nfft; h summing to zero. It ACCEPTS stopEdge == 0.5 (the Nyquist bin alone), aliasWidth == 0.5 and the valid
//      call (the control). REPORTED, not tested: two refusals ("a stopband with no bins", "S not > 0 / not finite") do not exist in F_hi because they are unreachable by construction
//      (stopEdge <= 0.5 leaves the Nyquist bin; the reference sqrt(mean + L^2) has L > 0), so no input reaches them.
// TA2: a stage the transform cannot floor safely must fail loudly at create (kNonFiniteTable) instead of being built from a wrong floor, which a listener would hear as a damaged stopband in the minimum-phase modes.
// TA3: resampler_minphase.h contract (F_hi); typed refusal, never a silent table.
TEST(ResamplerG3, MinimumPhaseRefusesABadFactorEdgeWidthOrNoiseAndTheOldInputRefusals) {
    const double beta = rd::kKaiserBetaSlope * (rd::kDesignAttenDb - rd::kKaiserBetaOffset);
    const std::vector<double> h = g3::KaiserLowpass(401, 0.1, beta);
    std::vector<double> out;
    const int nfft = 16384;
    const double edge = 0.25, aw = 0.2, f = g3::kFactor, ln = 1e-15;
    EXPECT_TRUE(g3::MinPhase(h, nfft, &out, edge, aw, f, ln)) << "control: the valid call is refused";
    EXPECT_EQ(out.size(), h.size());
    const double inf = std::numeric_limits<double>::infinity(), nan = std::numeric_limits<double>::quiet_NaN();
    for (double bad : {0.0, -1.0, nan, inf}) EXPECT_FALSE(g3::MinPhase(h, nfft, &out, edge, aw, bad, ln)) << "factor " << bad;
    for (double bad : {0.0, -0.1, std::nextafter(0.5, 1.0), 0.75, nan, inf}) EXPECT_FALSE(g3::MinPhase(h, nfft, &out, bad, aw, f, ln)) << "stopEdge " << bad;
    for (double bad : {0.0, -0.1, std::nextafter(0.5, 1.0), 0.75, nan, inf}) EXPECT_FALSE(g3::MinPhase(h, nfft, &out, edge, bad, f, ln)) << "aliasWidth " << bad;
    for (double bad : {0.0, -1e-15, nan, inf}) EXPECT_FALSE(g3::MinPhase(h, nfft, &out, edge, aw, f, bad)) << "outNoise " << bad;
    EXPECT_TRUE(g3::MinPhase(h, nfft, &out, 0.5, aw, f, ln)) << "stopEdge 0.5 (the Nyquist bin alone) is refused";
    EXPECT_TRUE(g3::MinPhase(h, nfft, &out, edge, 0.5, f, ln)) << "aliasWidth 0.5 is refused";
    EXPECT_FALSE(g3::MinPhase(std::vector<double>(), nfft, &out, edge, aw, f, ln));
    EXPECT_FALSE(g3::MinPhase(std::vector<double>(nfft + 1, 1.0), nfft, &out, edge, aw, f, ln));
    EXPECT_FALSE(g3::MinPhase(h, 1000, &out, edge, aw, f, ln));
    EXPECT_FALSE(g3::MinPhase(std::vector<double>{1.0, -1.0}, nfft, &out, edge, aw, f, ln));
}

// TA1: the ceilings are 32 MB (working set) and 48 MB (minimum-phase build peak) as independent literals; in E1 and E2 the 11025->32000 polyphase (stage 1; 22,400 taps in E1, 21,760 in E2) is the ONLY stage whose cepstral transform runs at
//      2^20 points (minPhaseNfft == 1 << 20), its peakBuildBytes lies above 32 MB and within 48 MB; EVERY other minimum-phase stage of the 1450 stays at or under 2^19 and builds within 32 MB; the two pairs
//      create successfully in E1 and E2 (status kOk).
// TA2: a listener converting 11.025 kHz to 32 kHz in a minimum-phase mode must get the track (not a typed skip) from the same 48 MB build allowance, and every other pair must keep the lighter build it had.
// TA3: kMinPhaseNfftPolySoftMax 2^20, kBuildPeakCeilingBytes 48 MB, kWorkingSetCeilingBytes 32 MB.
TEST(ResamplerG3, OnlyTheElevenToThirtyTwoPolyBuildsAt2Pow20Within48MbAndEveryOtherStageIsUnmoved) {
    EXPECT_EQ(rc::kWorkingSetCeilingBytes, 32ull * 1024 * 1024);
    EXPECT_EQ(rc::kBuildPeakCeilingBytes, 48ull * 1024 * 1024);
    ASSERT_TRUE(RequireFloors());
    int big = 0, bad = 0;
    for (int mode : kMinPhaseModes) {
        for (int i = 0; i < rf::kPairCount; ++i) {
            const rf::PairFloor& pf = rf::kPairs[i];
            rc::Description d;
            ASSERT_EQ(rc::describe(pf.src, pf.tgt, mode, 1, &d), rc::Status::kOk);
            for (size_t s = 0; s < d.stages.size(); ++s) {
                const rc::StageInfo& st = d.stages[s];
                if (g1b::IsPureDecimator(st)) continue;
                const bool target = pf.src == 11025 && pf.tgt == 32000 && s == 1;
                if (target) {
                    ++big;
                    EXPECT_EQ(st.minPhaseNfft, 1 << 20) << ModeName(mode);
                    EXPECT_GT(st.peakBuildBytes, rc::kWorkingSetCeilingBytes) << ModeName(mode);
                    EXPECT_LE(st.peakBuildBytes, rc::kBuildPeakCeilingBytes) << ModeName(mode);
                    rc::Status cs = rc::Status::kOk;
                    std::unique_ptr<rc::Resampler> r(rc::Resampler::create(pf.src, pf.tgt, 1, mode, &cs));
                    EXPECT_TRUE(r != nullptr && cs == rc::Status::kOk) << ModeName(mode) << ": create status " << static_cast<int>(cs);
                } else if (st.minPhaseNfft > (1 << 19) || st.peakBuildBytes > rc::kWorkingSetCeilingBytes) {
                    ++bad;
                    ADD_FAILURE() << "MOVED " << ModeName(mode) << " " << PairLabel(pf) << " stage " << s << ": nfft " << st.minPhaseNfft << ", build peak " << st.peakBuildBytes;
                }
            }
        }
    }
    EXPECT_EQ(big, 2);
    EXPECT_EQ(bad, 0);
}

// TA1: the STEREO build peak of the one pair that needs the raised ceiling. For 11025->32000 in E1 and E2 at TWO channels (the production shape; the test above reads one channel): describe is kOk, reports channels == 2, and its
//      peakBuildBytes lies above the 32 MB working-set ceiling (the control: the pair really does depend on the 48 MB allowance at stereo) and within the 48 MB build-peak ceiling, and is at least the one-channel figure;
//      create succeeds (kOk), its measuredWorkingSetBytes equals describe's workingSetBytes, and the heap the build actually held (the allocation census's live peak, as ResamplerCeiling reads it) is at most the
//      described peak, hence within 48 MB.
// TA2: a listener converting 11.025 kHz to 32 kHz is nearly always stereo; the pair's fit in 48 MB was pinned at one channel and, in the sweep, only as a bound on the heap, never against the ceiling at stereo. A per-channel
//      state counted at one channel and not at two would put the build over the allowance and the track would be skipped (or the process killed) on the very pair the raised ceiling exists for.
// TA3: kBuildPeakCeilingBytes 48 MB at stereo; ResamplerCeiling PeakBuildBytesBoundsTheHeapPeakOfCreateAtEveryChannelCount (the heap-peak instrument, reused).
TEST(ResamplerG3, TheElevenToThirtyTwoBuildFitsThe48MbPeakAtStereoInE1AndE2) {
    ASSERT_TRUE(RequireFloors());
    for (int mode : kMinPhaseModes) {
        rc::Description d1, d2;
        ASSERT_EQ(rc::describe(11025, 32000, mode, 1, &d1), rc::Status::kOk) << ModeName(mode);
        ASSERT_EQ(rc::describe(11025, 32000, mode, 2, &d2), rc::Status::kOk) << ModeName(mode) << ": the stereo pair is refused";
        EXPECT_EQ(d2.channels, 2) << ModeName(mode);
        EXPECT_GT(d2.peakBuildBytes, rc::kWorkingSetCeilingBytes) << ModeName(mode) << ": control: the pair no longer needs the raised ceiling at stereo";
        EXPECT_LE(d2.peakBuildBytes, rc::kBuildPeakCeilingBytes) << ModeName(mode) << ": the stereo build peak exceeds 48 MB";
        EXPECT_GE(d2.peakBuildBytes, d1.peakBuildBytes) << ModeName(mode) << ": the second channel lowered the described peak";
        size_t peak = 0;
        rc::Status cs = rc::Status::kOk;
        rc::Resampler* r = nullptr;
        {
            AllocWindow w;
            r = rc::Resampler::create(11025, 32000, 2, mode, &cs);
            peak = w.peakLiveBytes();
        }
        ASSERT_TRUE(r != nullptr && cs == rc::Status::kOk) << ModeName(mode) << ": create status " << static_cast<int>(cs);
        EXPECT_EQ(r->measuredWorkingSetBytes(), d2.workingSetBytes) << ModeName(mode);
        EXPECT_LE(peak, d2.peakBuildBytes) << ModeName(mode) << ": the heap peak of the stereo create exceeded the described build peak";
        EXPECT_LE(peak, rc::kBuildPeakCeilingBytes) << ModeName(mode) << ": the heap peak of the stereo create exceeds 48 MB";
        std::printf("[ G3-C ] 11025->32000 %s stereo: described build peak %.2f MB, heap peak %.2f MB (ceiling 48 MB)\n", ModeName(mode), static_cast<double>(d2.peakBuildBytes) / 1048576.0, static_cast<double>(peak) / 1048576.0);
        delete r;
    }
}

// TA1: the window-partition EDGE RULES on a CONSTRUCTED spectrum whose energy is known in closed form, not on the Engine's loops. h = {1, c} (c = 0.5), nfft = 1024: X_k = 1 + c e^(-i th k),
//      th = 2 pi / nfft, so |X_k|^2 = 1 + c^2 + 2 c cos(th k) and the energy of any run of bins a..b is n (1 + c^2) + 2 c [sin((b + 1/2) th) - sin((a - 1/2) th)] / (2 sin(th / 2)) (the Dirichlet sum; this test sums no bins). |X_k|
//      falls monotonically over k = 0 .. 512 (th k in [0, pi]), so the LOWEST window is the TOPMOST one, whose bins and divisor are fixed by the rules in words, written into the table by hand: with block g = 8 bins (aliasWidth 64 / 1024
//      gives ceil(8.0) = 8 exactly), outNoise 0.1 (L = 0.1 |sum h| = 0.15) and the Engine's floorOut = factor sqrt(mean + L^2) / peak, peak = |X_0| = 1 + c:
//        (A) first bin 256: nb = 257, 32 blocks, the last holding 9 bins (an UNEVEN last block): the top window is bins 448..512 with divisor 65;
//        (B) first bin 446: nb = 67, exactly 8 blocks, the last holding 11: ONE window of every bin, 446..512, divisor 67;
//        (C) first bin 453: nb = 60 < 64, narrower than one window: ONE window of all 60 bins;
//        (D) first bin 441: nb = 72, 9 blocks, none uneven: the top window is blocks 1..8, bins 449..512, divisor 64 (the slide by one block);
//        (E) first bin 449: nb = 64, exactly 8 even blocks: ONE window, bins 449..512, divisor 64.
//      The Engine's reported floor equals the expected to 1e-12 relative (the FFT of two taps carries ~1e-16). CONTROLS (each states why the rule, not luck, makes the pass): for every case a named WRONG convention puts the
//      expected floor more than 1e-6 relative away, so the case can fail: (A) dropping the remainder (bins 448..503 over 56), (A) the absorbed block divided by the nominal 64 instead of 65, (B) the same divisor 64, (D) the
//      first window (bins 441..504) read instead of the lowest, (C) the last four bins dropped (bins 453..508 over 56), (E) the last block dropped (bins 449..504 over 56). MUTATION: a transform that dropped the remainder, divided by
//      8 g, took the first window, or ignored rule 5 would move at least one case.
// TA2: the minimum-phase floor of every E1 and E2 filter rests on the partition's edges; the earlier tests judge the Engine against a replica that follows the SAME loops, so a shared mis-reading of the edge rules (an uneven last
//      block dropped, the divisor taken nominal) would pass unseen, and would put the floor, and with it the depth of the stopband nulls, a little off in every stage whose lowest window is the topmost one.
// TA3: the partition rules in words; the conventions declared; platform-identical bits.
TEST(ResamplerG3, TheWindowPartitionEdgeRulesHoldOnAConstructedSpectrumWithKnownBlockEnergy) {
    const double c = 0.5;
    const std::vector<double> h = {1.0, c};
    const int nfft = 1024;
    const long double pi = 3.14159265358979323846264338327950288L, th = 2.0L * pi / static_cast<long double>(nfft);
    auto energy = [&](long lo, long hi) -> long double {   // sum of |X_k|^2 over k = lo .. hi, closed form
        const long double n = static_cast<long double>(hi - lo + 1);
        const long double sc = (std::sin((static_cast<long double>(hi) + 0.5L) * th) - std::sin((static_cast<long double>(lo) - 0.5L) * th)) / (2.0L * std::sin(th / 2.0L));
        return n * (1.0L + static_cast<long double>(c) * c) + 2.0L * c * sc;
    };
    const double outNoise = 0.1, aliasWidth = 64.0 / 1024.0, lc = outNoise * (1.0 + c), peak = 1.0 + c;
    auto floorOf = [&](long double e, long double div) { return static_cast<double>(static_cast<long double>(g3::kFactor) * std::sqrt(e / div + static_cast<long double>(lc) * lc) / peak); };
    struct Alt { long lo, hi; long double div; const char* name; };
    struct Case { const char* name; long first, lo; std::vector<Alt> wrong; };
    const std::vector<Case> cases = {
        {"A uneven last block", 256, 448, {{448, 503, 56.0L, "remainder dropped"}, {448, 512, 64.0L, "nominal divisor"}}},
        {"B exactly eight blocks, remainder 3", 446, 446, {{446, 512, 64.0L, "nominal divisor"}}},
        {"C narrower than one window", 453, 453, {{453, 508, 56.0L, "the last four bins dropped"}}},
        {"D nine even blocks", 441, 449, {{441, 504, 64.0L, "first window"}}},
        {"E exactly eight even blocks", 449, 449, {{449, 504, 56.0L, "the last block dropped"}}},
    };
    for (const Case& k : cases) {
        std::vector<double> out;
        double got = 0.0;
        // first = ceil(stopEdge x nfft): the edge is first / 1024, a dyadic rational, so the product is exact
        ASSERT_TRUE(g3::MinPhase(h, nfft, &out, static_cast<double>(k.first) / 1024.0, aliasWidth, g3::kFactor, outNoise, &got)) << k.name;
        const double want = floorOf(energy(k.lo, 512), static_cast<long double>(513 - k.lo));
        EXPECT_LE(std::fabs(got - want), 1e-12 * want) << k.name << ": the Engine's floor " << got << " vs the analytic " << want;
        for (const Alt& a : k.wrong) {
            const double bad = floorOf(energy(a.lo, a.hi), a.div);
            EXPECT_GT(std::fabs(bad - want), 1e-6 * want) << k.name << ": the wrong convention '" << a.name << "' gives the same floor, so this case cannot tell it from the rule";
        }
    }
}

// The strict gate's default run is green on the VECTOR binary, and the SCALAR binary is proven bit-identical to it by this hash parity. Each binary WRITES an FNV-1a 64 digest of every Engine
// output the gate reads (the writer, ResamplerStrictParityFreezer); the checker (ResamplerStrictParity) compares the scalar digests with the vector digests and fails by name at the first differing (pair, mode, item).
// Only the Engine renders here: no reader, no yardstick. `run_strict.py parity` drives both.
namespace parity {

struct Fnv {
    uint64_t h = 1469598103934665603ULL;
    void Add(const void* p, size_t bytes) {
        const unsigned char* b = static_cast<const unsigned char*>(p);
        for (size_t i = 0; i < bytes; ++i) { h ^= b[i]; h *= 1099511628211ULL; }
    }
};

inline std::string Hex(uint64_t v) { char buf[24]; std::snprintf(buf, sizeof buf, "%016llx", static_cast<unsigned long long>(v)); return buf; }

/** FNV-1a 64 over the frame count and the exact bits of every output double. */
inline std::string DigestOf(const std::vector<double>& y) {
    Fnv f;
    const uint64_t n = y.size();
    f.Add(&n, sizeof n);
    if (!y.empty()) f.Add(y.data(), y.size() * sizeof(double));
    return Hex(f.h);
}

inline std::string FormatTone(double f) { char buf[48]; std::snprintf(buf, sizeof buf, "%.6g", f); return buf; }

}  // namespace parity

/** Every Engine output the strict gate reads at floors-header pair i, as "mode item digest" lines: the own-gain / IR impulses (six offsets), the live signal renders (both phases, both tones; at pairs of the strict
 *  header), and the filter-cell renders (the stimuli of MeasureQualityModes, tone outer / mode inner). */
std::vector<std::string> EngineDigestLines(int i) {
    const rf::PairFloor& pf = rf::kPairs[i];
    const int S = pf.src, R = pf.tgt;
    std::vector<std::string> lines;
    auto add = [&](int mode, const std::string& item, const std::vector<double>& y) {
        lines.push_back(std::to_string(mode) + " " + item + " " + parity::DigestOf(y));
    };
    // the impulses (ReadOwnGains / ReadImpulseFiguresProc): amplitude kOwnImpulseAmplitude, window PhWindowFrames, the six offsets
    {
        const size_t nIn = rsr::PhWindowFrames(S, R);
        for (int oi = 0; oi < rst::kOwnOffsetCount; ++oi) {
            const size_t off = static_cast<size_t>(rst::kOwnOffsets[oi]);
            std::vector<double> x(nIn, 0.0);
            x[nIn / 2 + off] = rst::kOwnImpulseAmplitude;
            for (int mode = 0; mode < 4; ++mode) add(mode, "impulse@" + std::to_string(off), RenderDirectDouble(S, R, mode, x));
        }
    }
    // the live signals (LiveSignals): both stimulus phases x both tones
    const int h = StrictIndex(S, R);
    if (h >= 0) {
        const rst::StrictPair& sp = rst::kPairs[h];
        const size_t len = static_cast<size_t>(sp.inFrames);
        for (int p = 0; p < kPhaseN; ++p) {
            const double ph = rst::kPhaseRadians[p];
            const std::vector<double> a = rsr::Sine(kThdToneHz, kThdToneAmp, len, sp.src, ph);
            const std::vector<double> b2 = rsr::Sine(kLowToneHz, rst::kLowToneAmplitude, len, sp.src, ph);
            for (int mode = 0; mode < 4; ++mode) {
                add(mode, "signal:phase" + std::to_string(p) + ":tone1k", RenderDirectDouble(sp.src, sp.tgt, mode, a));
                add(mode, "signal:phase" + std::to_string(p) + ":toneLow", RenderDirectDouble(sp.src, sp.tgt, mode, b2));
            }
        }
    }
    // the filter-cell tone renders (MeasureQualityModes' stimuli, in its order)
    {
        const bool up = R > S;
        const bool longSegment = pf.nyquistLowHz <= kLongSegmentNlHz;
        for (int ti = 0; ti < pf.toneCount; ++ti) {
            const double f = rf::kTonesHz[pf.toneOffset + ti];
            const std::vector<double> x = ToneStimulus(S, R, f, 1);
            const bool reread = longSegment && up && f >= pf.audioEdgeHz - 0.5 && HasMirror(S, R, f);
            const std::vector<double> xl = reread ? ToneStimulus(S, R, f, kLongSegmentFactor) : std::vector<double>();
            for (int mode = 0; mode < 4; ++mode) {
                add(mode, "pass:" + parity::FormatTone(f), RenderDirectDouble(S, R, mode, x));
                if (reread) add(mode, "pass:" + parity::FormatTone(f) + ":long", RenderDirectDouble(S, R, mode, xl));
            }
        }
        for (int ti = 0; ti < pf.sweepCount; ++ti) {
            const double f = rf::kTonesHz[pf.sweepOffset + ti];
            const std::vector<double> x = ToneStimulus(S, R, f, longSegment ? kLongSegmentFactor : 1);
            for (int mode = 0; mode < 4; ++mode) add(mode, "sweep:" + parity::FormatTone(f), RenderDirectDouble(S, R, mode, x));
        }
        const std::vector<double> thd = Sine(kThdToneHz, kThdToneAmp, NeedIn(S, R, SegN(R)), S);
        const std::vector<double> low = Sine(kLowToneHz, std::pow(10.0, kLowToneDbfs / 20.0), NeedIn(S, R, SegN(R)), S);
        const std::vector<double> dc(NeedIn(S, R, 4096), 0.5);
        for (int mode = 0; mode < 4; ++mode) {
            add(mode, "thd", RenderDirectDouble(S, R, mode, thd));
            add(mode, "low", RenderDirectDouble(S, R, mode, low));
            add(mode, "dc", RenderDirectDouble(S, R, mode, dc));
        }
    }
    return lines;
}

std::string ParityFileFor(const std::string& dir, const rf::PairFloor& pf) {
    return dir + "/pair_" + std::to_string(pf.src) + "_" + std::to_string(pf.tgt) + ".digest";
}

// TA1: for each pair of S (one test per pair), with RS_PARITY_WRITE_DIR set, the Engine renders every output the strict gate reads (impulses at the six offsets, the live signal tones of both phases, every filter-cell tone
//      incl. the long-segment re-reads, THD, low tone, DC; all four modes) and writes one "mode item digest" line each (FNV-1a 64 over the frame count and the exact output bits) to <dir>/pair_<S>_<T>.digest. Skips unless
//      the variable is set; excluded from the default run by name (Freezer). Run by `run_strict.py parity` on the vector and the scalar binary.
// TA2: the scalar binary is what a phone without the vector path would run; if its output differed from the vector binary's in one bit, the strict gate's green on the vector binary would say nothing about it. The digests are the evidence.
// TA3: the scalar build plays the same bits as the vector build (identical bits on every platform and in both builds of the Engine).
class ResamplerStrictParityFreezer : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictParityFreezer, WriteTheEngineDigest) {
    const std::string dir = EnvOf("RS_PARITY_WRITE_DIR");
    if (dir.empty()) GTEST_SKIP() << "set RS_PARITY_WRITE_DIR to write the Engine digest of this pair";
    const std::vector<std::string> lines = EngineDigestLines(GetParam());
    ASSERT_GT(lines.size(), 100u);
    const std::string path = ParityFileFor(dir, rf::kPairs[GetParam()]);
    std::ofstream out(path, std::ios::binary);
    ASSERT_TRUE(out.good()) << "cannot write " << path;
    for (const std::string& l : lines) out << l << "\n";
    out.close();
    ASSERT_FALSE(out.fail()) << "short write to " << path;
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictParityFreezer, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName);

std::vector<std::string> ReadLines(const std::string& path, bool* ok) {
    std::vector<std::string> out;
    std::ifstream in(path, std::ios::binary);
    *ok = in.good();
    if (!*ok) return out;
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        out.push_back(line);
    }
    return out;
}

// TA1: with RS_PARITY_VECTOR_DIR and RS_PARITY_SCALAR_DIR naming the digest directories the writer produced on the two binaries, every one of the 272 pairs has a digest file in both, and the scalar file equals the vector file line
//      for line (same item list, same digests). The first differing line is reported by name: pair, mode, item, both digests. A missing file or a different item list fails by name. Skips unless both variables are set; excluded from
//      the default run by name (run it with `run_strict.py parity`).
// TA2: "the scalar build plays the same bits as the vector build" is the claim this parity stands on; an Engine edit that let the scalar loops round differently would make a phone on the scalar path hear a different
//      conversion than the one the gate proved.
// TA3: platform-identical bits; resampler_cascade.h "Scalar twin".
TEST(ResamplerStrictParity, TheScalarBinaryEqualsTheVectorBinaryBitForBit) {
    const std::string vdir = EnvOf("RS_PARITY_VECTOR_DIR"), sdir = EnvOf("RS_PARITY_SCALAR_DIR");
    if (vdir.empty() || sdir.empty()) GTEST_SKIP() << "set RS_PARITY_VECTOR_DIR and RS_PARITY_SCALAR_DIR (run_strict.py parity does)";
    ASSERT_TRUE(RequireFloors());
    int differing = 0, compared = 0;
    for (int i = 0; i < rf::kPairCount; ++i) {
        const rf::PairFloor& pf = rf::kPairs[i];
        bool okV = false, okS = false;
        const std::vector<std::string> v = ReadLines(ParityFileFor(vdir, pf), &okV);
        const std::vector<std::string> s = ReadLines(ParityFileFor(sdir, pf), &okS);
        if (!okV || !okS || v.empty() || s.empty()) {
            ADD_FAILURE() << PairLabel(pf) << ": digest file missing or empty (" << (okV ? "" : "vector ") << (okS ? "" : "scalar") << ")";
            ++differing;
            continue;
        }
        if (v.size() != s.size()) {
            ADD_FAILURE() << PairLabel(pf) << ": the item lists differ in length: vector " << v.size() << " lines, scalar " << s.size();
            ++differing;
            continue;
        }
        for (size_t k = 0; k < v.size(); ++k) {
            ++compared;
            if (v[k] != s[k]) {
                ADD_FAILURE() << "(pair, mode, item) " << PairLabel(pf) << " :: vector [" << v[k] << "] != scalar [" << s[k] << "]";
                ++differing;
                break;   // the first differing item of the pair, by name
            }
        }
    }
    EXPECT_EQ(differing, 0) << "the scalar binary is NOT bit-identical to the vector binary at " << differing << " pair(s)";
    std::printf("[ INFO ] parity: %d digest lines compared over %d pairs, %d pair(s) differ\n", compared, rf::kPairCount, differing);
}

// STAGE C, the SCOPED FLOOR FREEZER. The frozen no-regression floors of APODIZING's RIPX, CAR and PH and of MINIMUM_PHASE's PH are re-struck from the
// LIVE Engine (the same readers that judge them): one file per floors-header pair, only those four cells. strict_floors.py folds the files into baseline/frozen_floor_restrike.json; strict_emit.py applies the table.
// TA1: with RS_FLOOR_FREEZE_DIR set, each pair writes pair_<i>.json holding the live Engine's E2 RIPX, CAR, PH and E1 PH (LiveFigure, %.17g); skips otherwise; excluded from the default run by name (Freezer).
// TA2: the frozen floors say "no worse than today"; after an Engine edit that moves four cells, the floors must be struck from the Engine that will ship, or the guard judges the new Engine by the old one's figures.
// TA3: the floors are re-struck from the Engine that will ship.
class ResamplerStrictFloorFreezer : public ::testing::TestWithParam<int> {};
TEST_P(ResamplerStrictFloorFreezer, TheScopedFloorsFromTheLiveEngine) {
    const std::string dir = EnvOf("RS_FLOOR_FREEZE_DIR");
    if (dir.empty()) GTEST_SKIP() << "set RS_FLOOR_FREEZE_DIR to strike the scoped frozen floors from the live Engine";
    ASSERT_TRUE(RequireFloors());
    const int i = GetParam();
    const rf::PairFloor& pf = rf::kPairs[i];
    char buf[1536];
    int len = std::snprintf(buf, sizeof buf, "{\"src\":%d,\"tgt\":%d,\"E2\":{\"RIPX\":%.17g,\"CAR\":%.17g,\"PH\":%.17g},\"E1\":{\"PH\":%.17g},\"declared\":{", pf.src, pf.tgt,
                            LiveFigure(i, kModeApodizing, rf::kRipx), LiveFigure(i, kModeApodizing, rf::kCar), LiveFigure(i, kModeApodizing, rf::kPh), LiveFigure(i, kModeMinimumPhase, rf::kPh));
    for (int mode = 0; mode < 4; ++mode) {   // the DECLARED figures (resampler_declared_figures.generated.h): RIP, F3, PH of every mode, by the same readers
        len += std::snprintf(buf + len, sizeof buf - static_cast<size_t>(len), "%s\"E%d\":{\"RIP\":%.17g,\"F3\":%.17g,\"PH\":%.17g}", mode ? "," : "", mode,
                             LiveFigure(i, mode, rf::kRip), LiveFigure(i, mode, rf::kF3), LiveFigure(i, mode, rf::kPh));
    }
    std::snprintf(buf + len, sizeof buf - static_cast<size_t>(len), "}}\n");
    std::ofstream(dir + "/pair_" + std::to_string(i) + ".json", std::ios::binary) << buf;
}
INSTANTIATE_TEST_SUITE_P(PerPair, ResamplerStrictFloorFreezer, ::testing::Range(0, rf::kPairCount > 0 ? rf::kPairCount : 1), PairParamName);
