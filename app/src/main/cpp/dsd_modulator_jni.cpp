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
#include <android/log.h>

#include <exception>
#include <memory>
#include <new>

#include "dsd_modulator.h"
#include "handle_registry.h"

#define TAG "DsdModulatorJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/**
 * JNI bridge for the PCM -> DSD delta-sigma modulator.
 *
 * Same opaque-handle / per-handle-mutex shape
 * as dsd_decimator_jni.cpp, with ONE symbol set (audio.dsd package): the
 * modulator has no heretical twin consumer.
 *
 * The per-handle mutex is held for the WHOLE native call, so reset()/destroy from
 * another thread wait for an in-flight process()/finish(); the caller sizes the chunk.
 *
 * COUNTERS TRAVEL IN THE RESULT. The cumulative overload / clip / non-finite counters are
 * written by nativeProcess and nativeFinish themselves, inside the same locked call, into a
 * caller-supplied long[3] ([0] overloads, [1] clips, [2] non-finite). There is no stand-alone
 * counter entry point: a cross-thread read would have to take the per-handle mutex, which
 * process() holds for its whole duration (about 0.25 s for one second of stereo DSD512 and 0.5 s at DSD1024 on the host bench, x86-64, one thread; arm64 unmeasured), so a
 * pacer reading a counter would stall behind the producer. The counters keep counting events
 * in the discarded leading-trim region (they are loop events, not delivered-output events).
 *
 * Return conventions (Kotlin: DsdModulatorBridge):
 *   nativeSupports : the DsdModulatorStatus integer (0 = supported).
 *   nativeDescribe : null when the pair is refused, else a double[10]:
 *                    [0] headroomDb  [1] loopOrder  [2] rationalFrontEnd (0/1)  [3] rationalP
 *                    [4] rationalQ   [5] stageCount [6] groupDelayFrames        [7] groupDelayMs
 *                    [8] leadingDelayTrimmed (0/1)  [9] tailFlushFrames
 * Rates and channel counts are classified by DsdModulator::Supports alone (no JNI pre-classification);
 * a non-positive rate cannot be represented as uint32 and is passed as 0, which Supports refuses
 * with the same status it gives for any unsupported rate.
 *   nativeCreate   : > 0 handle, or -(DsdModulatorStatus) when the combination is refused or
 *                    construction failed (kInternalFailure).
 *   nativeProcess  : (framesConsumed << 32) | bytesPerChannel, or a negative error
 *                    (-1 pin failure, -2 stale handle, -3 argument/array size or a counters
 *                    array shorter than 3). `counters` is written only on a non-negative return.
 *   nativeFinish   : (done << 32) | bytesPerChannel, done in {0, 1}; negative errors and the
 *                    `counters` rule as above.
 *   nativeReset    : 0, or -2 (stale / destroyed handle) -- a status like nativeProcess / nativeFinish, never a
 *                    silent no-op (a caller that resets a unit it no longer owns must learn it).
 *
 * Host execution: dsd_modulator_jni_tests compiles this very file against a stub <jni.h> (test/jni_host/) and drives
 * every entry point, so the bridge is no longer reachable only on a device.
 * Output is PLANAR: [ch0 N bytes][ch1 N bytes], N = bytesPerChannel returned.
 */

namespace {

constexpr int kDescriptionFields = 10;
constexpr int kCounterFields = 3;   // overloads, clips, non-finite

/** A non-positive jint does not fit uint32: hand Supports 0, whose status is the refusal the unit itself gives. */
uint32_t RateArg(jint v) { return v > 0 ? static_cast<uint32_t>(v) : 0u; }

voxmachina::HandleRegistry<voxmachina::DsdModulator>& ModulatorRegistry() {
    static voxmachina::HandleRegistry<voxmachina::DsdModulator> instance;
    return instance;
}

/** The cumulative counters, written inside the caller's locked call (the registry guard is still held). */
void WriteCounters(JNIEnv* env, jlongArray counters, const voxmachina::DsdModulator& m) {
    const jlong values[kCounterFields] = {
        static_cast<jlong>(m.overloadCount()),
        static_cast<jlong>(m.clipCount()),
        static_cast<jlong>(m.nonFiniteCount()),
    };
    env->SetLongArrayRegion(counters, 0, kCounterFields, values);
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeSupports(
        JNIEnv* /* env */, jclass /* clazz */,
        jint sourceRateHz, jint targetRateHz, jint channels) {
    return static_cast<jint>(voxmachina::DsdModulator::Supports(RateArg(sourceRateHz), RateArg(targetRateHz), channels));
}

JNIEXPORT jdoubleArray JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeDescribe(
        JNIEnv* env, jclass /* clazz */,
        jint sourceRateHz, jint targetRateHz) {
    voxmachina::DsdModulatorDescription d{};
    if (voxmachina::DsdModulator::Describe(RateArg(sourceRateHz), RateArg(targetRateHz), &d) !=
        voxmachina::DsdModulatorStatus::kOk) {
        return nullptr;
    }
    const jdouble fields[kDescriptionFields] = {
        d.headroomDb,
        static_cast<jdouble>(d.loopOrder),
        d.rationalFrontEnd ? 1.0 : 0.0,
        static_cast<jdouble>(d.rationalP),
        static_cast<jdouble>(d.rationalQ),
        static_cast<jdouble>(d.stageCount),
        d.groupDelayFrames,
        d.groupDelayMs,
        d.leadingDelayTrimmed ? 1.0 : 0.0,
        static_cast<jdouble>(d.tailFlushFrames),
    };
    jdoubleArray result = env->NewDoubleArray(kDescriptionFields);
    if (result == nullptr) return nullptr;   // OOM: a Java exception is pending
    env->SetDoubleArrayRegion(result, 0, kDescriptionFields, fields);
    return result;
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeCreate(
        JNIEnv* /* env */, jobject /* thiz */,
        jint sourceRateHz, jint targetRateHz, jint channels) {
    const auto status = voxmachina::DsdModulator::Supports(RateArg(sourceRateHz), RateArg(targetRateHz), channels);
    if (status != voxmachina::DsdModulatorStatus::kOk) {
        LOGE("nativeCreate refused: source=%d target=%d ch=%d status=%d",
             sourceRateHz, targetRateHz, channels, static_cast<int>(status));
        return -static_cast<jlong>(status);
    }
    try {
        // Owned by the unique_ptr until Register succeeds: a throw anywhere before then frees it.
        auto modulator = std::make_unique<voxmachina::DsdModulator>(
            static_cast<uint32_t>(sourceRateHz), static_cast<uint32_t>(targetRateHz), channels);
        const int order = modulator->loopOrder();
        const int64_t id = ModulatorRegistry().Register(modulator.get());
        if (id <= 0) {
            LOGE("nativeCreate: registry refused the modulator");
            return -static_cast<jlong>(voxmachina::DsdModulatorStatus::kInternalFailure);
        }
        modulator.release();   // the registry owns it now
        LOGI("Created DSD modulator: source=%d target=%d ch=%d order=%d id=%lld",
             sourceRateHz, targetRateHz, channels, order, static_cast<long long>(id));
        return static_cast<jlong>(id);
    } catch (const std::bad_alloc&) {
        LOGE("nativeCreate failed: out of memory");
    } catch (const std::exception& ex) {
        LOGE("nativeCreate failed: %s", ex.what());
    } catch (...) {
        LOGE("nativeCreate failed: unknown exception");
    }
    return -static_cast<jlong>(voxmachina::DsdModulatorStatus::kInternalFailure);
}

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeDestroy(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    if (ModulatorRegistry().Destroy(static_cast<int64_t>(handle))) {
        LOGI("Destroyed DSD modulator");
    }
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeProcess(
        JNIEnv* env, jobject /* thiz */, jlong handle,
        jfloatArray pcm, jint frames, jbyteArray out, jint outBytesPerChannel, jlongArray counters) {
    auto guard = ModulatorRegistry().Acquire(static_cast<int64_t>(handle));
    auto* modulator = guard.get();
    if (modulator == nullptr) {
        LOGE("nativeProcess: handle invalid or destroyed");
        return -2;
    }
    // frames > 0 with no output room can make no progress: an argument error, never a silent no-op.
    if (frames < 0 || outBytesPerChannel < 0 || (frames > 0 && outBytesPerChannel == 0)) return -3;
    const jsize channels = modulator->channels();
    if (counters == nullptr || env->GetArrayLength(counters) < kCounterFields ||
        static_cast<int64_t>(env->GetArrayLength(pcm)) < static_cast<int64_t>(frames) * channels ||
        static_cast<int64_t>(env->GetArrayLength(out)) < static_cast<int64_t>(outBytesPerChannel) * channels) {
        LOGE("nativeProcess: array too small (frames=%d outBytesPerChannel=%d ch=%d)",
             frames, outBytesPerChannel, channels);
        return -3;
    }

    jfloat* pcmElems = env->GetFloatArrayElements(pcm, nullptr);
    if (pcmElems == nullptr) {
        LOGE("GetFloatArrayElements(pcm) returned null (OOM or invalid array)");
        return -1;
    }
    jbyte* outElems = env->GetByteArrayElements(out, nullptr);
    if (outElems == nullptr) {
        LOGE("GetByteArrayElements(out) returned null (OOM or invalid array)");
        env->ReleaseFloatArrayElements(pcm, pcmElems, JNI_ABORT);
        return -1;
    }

    const auto result = modulator->process(
        pcmElems, static_cast<size_t>(frames),
        reinterpret_cast<uint8_t*>(outElems), static_cast<size_t>(outBytesPerChannel));

    env->ReleaseFloatArrayElements(pcm, pcmElems, JNI_ABORT);  // read-only
    env->ReleaseByteArrayElements(out, outElems, 0);           // copy back
    WriteCounters(env, counters, *modulator);

    return (static_cast<jlong>(result.framesConsumed) << 32) | static_cast<jlong>(result.bytesPerChannel);
}

JNIEXPORT jlong JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeFinish(
        JNIEnv* env, jobject /* thiz */, jlong handle, jbyteArray out, jint outBytesPerChannel, jlongArray counters) {
    auto guard = ModulatorRegistry().Acquire(static_cast<int64_t>(handle));
    auto* modulator = guard.get();
    if (modulator == nullptr) {
        LOGE("nativeFinish: handle invalid or destroyed");
        return -2;
    }
    // A finish() with no room makes no progress while the tail is outstanding: an argument error.
    if (outBytesPerChannel <= 0) return -3;
    const jsize channels = modulator->channels();
    if (counters == nullptr || env->GetArrayLength(counters) < kCounterFields ||
        static_cast<int64_t>(env->GetArrayLength(out)) < static_cast<int64_t>(outBytesPerChannel) * channels) {
        LOGE("nativeFinish: array too small (outBytesPerChannel=%d ch=%d)", outBytesPerChannel, channels);
        return -3;
    }
    jbyte* outElems = env->GetByteArrayElements(out, nullptr);
    if (outElems == nullptr) {
        LOGE("GetByteArrayElements(out) returned null (OOM or invalid array)");
        return -1;
    }

    const auto result = modulator->finish(reinterpret_cast<uint8_t*>(outElems), static_cast<size_t>(outBytesPerChannel));

    env->ReleaseByteArrayElements(out, outElems, 0);   // copy back
    WriteCounters(env, counters, *modulator);

    return (static_cast<jlong>(result.done ? 1 : 0) << 32) | static_cast<jlong>(result.bytesPerChannel);
}

JNIEXPORT jint JNICALL
Java_com_voxmachinaaudio_player_audio_dsd_DsdModulatorBridge_nativeReset(
        JNIEnv* /* env */, jobject /* thiz */, jlong handle) {
    auto guard = ModulatorRegistry().Acquire(static_cast<int64_t>(handle));
    auto* modulator = guard.get();
    if (modulator == nullptr) {
        LOGE("nativeReset: handle invalid or destroyed");
        return -2;
    }
    modulator->reset();
    return 0;
}

}  // extern "C"
