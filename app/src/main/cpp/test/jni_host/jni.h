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

// Minimal HOST stub of <jni.h> for compiling and executing app/src/main/cpp/dsd_modulator_jni.cpp.
// It is NOT the real JNI: it exists so the bridge's own code -- argument
// checking, the array pins and their release modes, the packed results, the stale-handle paths -- runs in the host
// suite (dsd_modulator_jni_tests). It mimics ART's COPYING behaviour for movable arrays: Get<Type>ArrayElements
// returns a COPY, Release with mode 0 copies the WHOLE array back, JNI_ABORT discards, and every unreleased pin is
// counted (pendingGets), so a leaked pin on an error path is observable. Only the calls the bridge makes exist.
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

#define JNIEXPORT
#define JNICALL
#define JNI_ABORT 2

typedef int32_t jint;
typedef int64_t jlong;
typedef int32_t jsize;
typedef float jfloat;
typedef double jdouble;
typedef int8_t jbyte;

struct _jobject {};
typedef _jobject* jobject;
typedef _jobject* jclass;
// `lie` (when non-zero) is what GetArrayLength reports instead of the true size: the bridge must size-check its
// products in 64 bits (a claimed length of INT_MAX with frames in the billions).
struct _jfloatArray : _jobject { std::vector<jfloat> v; int32_t lie = 0; };
typedef _jfloatArray* jfloatArray;
struct _jbyteArray : _jobject { std::vector<jbyte> v; };
typedef _jbyteArray* jbyteArray;
struct _jlongArray : _jobject { std::vector<jlong> v; };
typedef _jlongArray* jlongArray;
struct _jdoubleArray : _jobject { std::vector<jdouble> v; };
typedef _jdoubleArray* jdoubleArray;

struct JNIEnv_ {
    long getCalls = 0;
    long releaseCalls = 0;
    int failOnGetNumber = 0;   // the Nth Get<Type>ArrayElements call returns null (OOM), counting from 1; 0 = never
    int pendingGets = 0;       // pins taken and not yet released

    bool shouldFail() {
        ++getCalls;
        if (failOnGetNumber > 0 && --failOnGetNumber == 0) return true;
        return false;
    }
    jsize GetArrayLength(jfloatArray a) { return a->lie ? a->lie : static_cast<jsize>(a->v.size()); }
    jsize GetArrayLength(jbyteArray a) { return static_cast<jsize>(a->v.size()); }
    jsize GetArrayLength(jlongArray a) { return static_cast<jsize>(a->v.size()); }
    jfloat* GetFloatArrayElements(jfloatArray a, void*) {
        if (shouldFail()) return nullptr;
        ++pendingGets;
        auto* c = new jfloat[a->v.size()];
        std::memcpy(c, a->v.data(), a->v.size() * sizeof(jfloat));
        return c;
    }
    jbyte* GetByteArrayElements(jbyteArray a, void*) {
        if (shouldFail()) return nullptr;
        ++pendingGets;
        auto* c = new jbyte[a->v.size()];
        std::memcpy(c, a->v.data(), a->v.size());
        return c;
    }
    void ReleaseFloatArrayElements(jfloatArray a, jfloat* p, jint mode) {
        ++releaseCalls;
        --pendingGets;
        if (mode != JNI_ABORT) std::memcpy(a->v.data(), p, a->v.size() * sizeof(jfloat));
        delete[] p;
    }
    void ReleaseByteArrayElements(jbyteArray a, jbyte* p, jint mode) {
        ++releaseCalls;
        --pendingGets;
        if (mode != JNI_ABORT) std::memcpy(a->v.data(), p, a->v.size());
        delete[] p;
    }
    void SetLongArrayRegion(jlongArray a, jsize start, jsize len, const jlong* buf) {
        for (jsize i = 0; i < len; ++i) a->v[static_cast<size_t>(start + i)] = buf[i];
    }
    jdoubleArray NewDoubleArray(jsize n) {
        auto* a = new _jdoubleArray();
        a->v.resize(static_cast<size_t>(n));
        return a;
    }
    void SetDoubleArrayRegion(jdoubleArray a, jsize start, jsize len, const jdouble* buf) {
        for (jsize i = 0; i < len; ++i) a->v[static_cast<size_t>(start + i)] = buf[i];
    }
};
typedef JNIEnv_ JNIEnv;
