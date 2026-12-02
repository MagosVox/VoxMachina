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

#include <jni.h>

#include <cstdint>
#include <new>
#include <stdexcept>
#include <utility>

#include "handle_registry.h"
#include "loudness_scan_meter.h"

// The bridge moves the slice and the raw state across and does no arithmetic of its own; it carries the meter's flags and guard all
// the same (RESAMPLER_CASCADE_COMPILE_OPTIONS), so the two translation units are held to one numeric contract.
#if defined(__FAST_MATH__) || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__) || defined(__ARM_FP_FAST)
#error "loudness_scan_meter_jni.cpp is held bit-for-bit to the Kotlin meter: build with -ffp-contract=off -fno-fast-math, never -ffast-math (or -ffinite-math-only, -funsafe-math-optimizations)"
#endif
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

/**
 * JNI bridge of the loudness scan's native meter (Kotlin side: audio.assay.LoudnessScanMeterJni, driven by
 * NativeLoudnessScanMeter). Handles are HandleRegistry ids (> 0). Every entry catches everything and throws into Java: a missing handle
 * or a broken contract is an exception (IllegalStateException / IllegalArgumentException), never a sentinel return, so no slice is ever
 * silently skipped. The slice is copied by GetFloatArrayRegion into the handle's own buffer (never a critical section); results are
 * written by Set*ArrayRegion into Kotlin-owned primitive arrays sized at create. No JNI object is constructed and nothing is allocated
 * after create.
 */

namespace {

using voxmachina::loudness_scan::Design;
using voxmachina::loudness_scan::LoudnessScanMeter;
using voxmachina::loudness_scan::Section;
namespace ls = voxmachina::loudness_scan;

voxmachina::HandleRegistry<LoudnessScanMeter>& Registry() {
    static voxmachina::HandleRegistry<LoudnessScanMeter> instance;
    return instance;
}

void throwJava(JNIEnv* env, const char* className, const char* message) {
    if (env->ExceptionCheck()) return;  // a pending exception (from a region call) already stands
    jclass cls = env->FindClass(className);
    if (cls == nullptr) return;  // FindClass threw (NoClassDefFoundError); that one stands
    env->ThrowNew(cls, message);
    env->DeleteLocalRef(cls);
}

constexpr const char* kIllegalArgument = "java/lang/IllegalArgumentException";
constexpr const char* kIllegalState = "java/lang/IllegalStateException";

// Translates the in-flight C++ exception (called inside a catch block only).
void throwCurrent(JNIEnv* env) {
    try {
        throw;
    } catch (const std::invalid_argument& e) {
        throwJava(env, kIllegalArgument, e.what());
    } catch (const std::bad_alloc&) {
        throwJava(env, kIllegalState, "loudness scan meter: allocation failed");
    } catch (const std::exception& e) {
        throwJava(env, kIllegalState, e.what());
    } catch (...) {
        throwJava(env, kIllegalState, "loudness scan meter: unknown native failure");
    }
}

// The array's length, which must be at least [needed]; throws (C++) otherwise, null arrays included.
void requireLength(JNIEnv* env, jarray array, int64_t needed, const char* what) {
    if (array == nullptr) throw std::invalid_argument(what);
    if (static_cast<int64_t>(env->GetArrayLength(array)) < needed) throw std::invalid_argument(what);
}

void requireExactLength(JNIEnv* env, jarray array, int64_t length, const char* what) {
    if (array == nullptr) throw std::invalid_argument(what);
    if (static_cast<int64_t>(env->GetArrayLength(array)) != length) throw std::invalid_argument(what);
}

// A pending Java exception from a region call ends the entry (C++ side), the exception left standing.
struct JavaPending {};
void checkPending(JNIEnv* env) {
    if (env->ExceptionCheck()) throw JavaPending{};
}

jlong createImpl(JNIEnv* env, jint channels, jint maxSliceFrames, jint blockFrames, jint hopFrames, jint ringCapacity,
                 jint maxRetiredPerSlice, jint decimation, jintArray sectionCounts, jdoubleArray sections, jdoubleArray truePeakPhases,
                 jintArray synthesisBandsBelow, jdoubleArray punch, jint seriesCount, jint peakCount) {
    // The two strides fixed here are declared by Kotlin too; a disagreement is a broken contract.
    if (seriesCount != ls::kSeries) throw std::invalid_argument("seriesCount differs from the native kSeries");
    if (peakCount != ls::kPeaks) throw std::invalid_argument("peakCount differs from the native kPeaks");
    Design d;
    d.channels = channels;
    d.maxSliceFrames = maxSliceFrames;
    d.blockFrames = blockFrames;
    d.hopFrames = hopFrames;
    d.ringCapacity = ringCapacity;
    d.maxRetiredPerSlice = maxRetiredPerSlice;
    d.decimation = decimation;

    requireExactLength(env, sectionCounts, ls::kFilterCount, "sectionCounts must hold one count per filter");
    env->GetIntArrayRegion(sectionCounts, 0, ls::kFilterCount, d.sectionCounts);
    checkPending(env);
    int64_t total = 0;
    for (int f = 0; f < ls::kFilterCount; ++f) {
        if (d.sectionCounts[f] < 1 || d.sectionCounts[f] > 64) throw std::invalid_argument("every filter has between 1 and 64 sections");
        total += d.sectionCounts[f];
    }
    requireExactLength(env, sections, 5 * total, "sections must hold five coefficients per section");
    std::vector<double> flat(static_cast<size_t>(5 * total));
    env->GetDoubleArrayRegion(sections, 0, static_cast<jsize>(5 * total), flat.data());
    checkPending(env);
    d.sections.resize(static_cast<size_t>(total));
    for (int64_t i = 0; i < total; ++i) {
        const double* c = flat.data() + 5 * i;
        d.sections[static_cast<size_t>(i)] = Section{c[0], c[1], c[2], c[3], c[4]};
    }

    requireExactLength(env, truePeakPhases, ls::kPhases * ls::kTapsPerPhase, "truePeakPhases must hold 4 x 12 taps");
    env->GetDoubleArrayRegion(truePeakPhases, 0, ls::kPhases * ls::kTapsPerPhase, &d.truePeakPhases[0][0]);
    checkPending(env);
    requireExactLength(env, synthesisBandsBelow, ls::kCorners, "synthesisBandsBelow must hold one count per admissible corner");
    env->GetIntArrayRegion(synthesisBandsBelow, 0, ls::kCorners, d.synthesisBandsBelow);
    checkPending(env);
    requireExactLength(env, punch, ls::kPunchValues, "punch must hold the follower's ten values");
    env->GetDoubleArrayRegion(punch, 0, ls::kPunchValues, d.punch);
    checkPending(env);

    auto* meter = new LoudnessScanMeter(std::move(d));
    int64_t id = 0;
    try {
        id = Registry().Register(meter);
    } catch (...) {
        delete meter;
        throw;
    }
    return static_cast<jlong>(id);
}

jint processImpl(JNIEnv* env, jlong handle, jfloatArray interleaved, jint frameCount, jintArray retiredFramesSeen,
                 jdoubleArray retiredKSums, jdoubleArray retiredSeriesSums) {
    auto guard = Registry().Acquire(static_cast<int64_t>(handle));
    LoudnessScanMeter* meter = guard.get();
    if (meter == nullptr) throw std::logic_error("loudness scan meter: no such handle");
    const Design& d = meter->design();
    if (frameCount < 0 || frameCount > d.maxSliceFrames) throw std::invalid_argument("slice larger than the meter's buffer");
    const int64_t values = static_cast<int64_t>(frameCount) * d.channels;
    requireLength(env, interleaved, values, "the slice array is shorter than frameCount frames");
    requireLength(env, retiredFramesSeen, d.maxRetiredPerSlice, "retiredFramesSeen is below the retire room");
    requireLength(env, retiredKSums, static_cast<int64_t>(d.maxRetiredPerSlice) * d.channels, "retiredKSums is below the retire room");
    requireLength(env, retiredSeriesSums, static_cast<int64_t>(d.maxRetiredPerSlice) * ls::kSeries, "retiredSeriesSums is below the retire room");
    if (frameCount == 0) return 0;
    env->GetFloatArrayRegion(interleaved, 0, static_cast<jsize>(values), meter->input());
    checkPending(env);
    const int retired = meter->process(frameCount);
    if (retired > 0) {
        env->SetIntArrayRegion(retiredFramesSeen, 0, retired, meter->retiredFramesSeen());
        checkPending(env);
        env->SetDoubleArrayRegion(retiredKSums, 0, static_cast<jsize>(static_cast<int64_t>(retired) * d.channels), meter->retiredKSums());
        checkPending(env);
        env->SetDoubleArrayRegion(retiredSeriesSums, 0, static_cast<jsize>(static_cast<int64_t>(retired) * ls::kSeries), meter->retiredSeriesSums());
        checkPending(env);
    }
    return static_cast<jint>(retired);
}

jint finishImpl(JNIEnv* env, jlong handle, jintArray openFramesSeen, jdoubleArray openKSums, jdoubleArray openSeriesSums, jdoubleArray peaks) {
    auto guard = Registry().Acquire(static_cast<int64_t>(handle));
    LoudnessScanMeter* meter = guard.get();
    if (meter == nullptr) throw std::logic_error("loudness scan meter: no such handle");
    const Design& d = meter->design();
    const int64_t kValues = static_cast<int64_t>(d.ringCapacity) * d.channels;
    const int64_t seriesValues = static_cast<int64_t>(d.ringCapacity) * ls::kSeries;
    requireLength(env, openFramesSeen, d.ringCapacity, "openFramesSeen is below the ring capacity");
    requireLength(env, openKSums, kValues, "openKSums is below the ring capacity");
    requireLength(env, openSeriesSums, seriesValues, "openSeriesSums is below the ring capacity");
    requireExactLength(env, peaks, ls::kPeaks, "peaks must hold the meter's eight linear peaks");
    const int open = meter->finish();  // into the handle's own room, sized at create
    if (open > 0) {
        env->SetIntArrayRegion(openFramesSeen, 0, open, meter->openFramesSeen());
        checkPending(env);
        env->SetDoubleArrayRegion(openKSums, 0, static_cast<jsize>(static_cast<int64_t>(open) * d.channels), meter->openKSums());
        checkPending(env);
        env->SetDoubleArrayRegion(openSeriesSums, 0, static_cast<jsize>(static_cast<int64_t>(open) * ls::kSeries), meter->openSeriesSums());
        checkPending(env);
    }
    env->SetDoubleArrayRegion(peaks, 0, ls::kPeaks, meter->peaks());
    checkPending(env);
    return static_cast<jint>(open);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_assay_LoudnessScanMeterJni_nativeCreate(
        JNIEnv* env, jobject /* thiz */, jint channels, jint maxSliceFrames, jint blockFrames, jint hopFrames, jint ringCapacity,
        jint maxRetiredPerSlice, jint decimation, jintArray sectionCounts, jdoubleArray sections, jdoubleArray truePeakPhases,
        jintArray synthesisBandsBelow, jdoubleArray punch, jint seriesCount, jint peakCount) {
    try {
        return createImpl(env, channels, maxSliceFrames, blockFrames, hopFrames, ringCapacity, maxRetiredPerSlice, decimation,
                          sectionCounts, sections, truePeakPhases, synthesisBandsBelow, punch, seriesCount, peakCount);
    } catch (const JavaPending&) {
        return 0;
    } catch (...) {
        throwCurrent(env);
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_assay_LoudnessScanMeterJni_nativeProcess(
        JNIEnv* env, jobject /* thiz */, jlong handle, jfloatArray interleaved, jint frameCount, jintArray retiredFramesSeen,
        jdoubleArray retiredKSums, jdoubleArray retiredSeriesSums) {
    try {
        return processImpl(env, handle, interleaved, frameCount, retiredFramesSeen, retiredKSums, retiredSeriesSums);
    } catch (const JavaPending&) {
        return 0;
    } catch (...) {
        throwCurrent(env);
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_assay_LoudnessScanMeterJni_nativeFinish(
        JNIEnv* env, jobject /* thiz */, jlong handle, jintArray openFramesSeen, jdoubleArray openKSums, jdoubleArray openSeriesSums,
        jdoubleArray peaks) {
    try {
        return finishImpl(env, handle, openFramesSeen, openKSums, openSeriesSums, peaks);
    } catch (const JavaPending&) {
        return 0;
    } catch (...) {
        throwCurrent(env);
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_assay_LoudnessScanMeterJni_nativeDestroy(
        JNIEnv* env, jobject /* thiz */, jlong handle) {
    try {
        Registry().Destroy(static_cast<int64_t>(handle));
    } catch (...) {
        throwCurrent(env);
    }
}

}  // extern "C"
