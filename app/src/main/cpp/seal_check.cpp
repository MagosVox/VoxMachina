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

// Runtime APK signing certificate verification.
// Fires in JNI_OnLoad before any engine initialisation. Immediate abort on mismatch.
//
// The fingerprint table is seal_fingerprints.h in src/full/cpp, found through the include
// path CMake sets. Rows are added and retired there.

#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <cstdlib>
#include <ctime>

#define LOG_TAG "VoxSeal"

// ---------------------------------------------------------------------------
// Expected cert allowlist — Play App Signing distribution key SHA-256 fingerprints.
// Any match passes. Defines kExpectedFingerprints.
// ---------------------------------------------------------------------------
// The header comes from src/full/cpp through the include path CMake sets.
// The angle form never searches this file's own directory.
#include <seal_fingerprints.h>
static const size_t kFingerprintCount =
    sizeof(kExpectedFingerprints) / sizeof(kExpectedFingerprints[0]);

// ---------------------------------------------------------------------------
// degrade: clear any pending exception and return true (fail-open).
// Must be called before return true at every Call*/Get*ArrayElement/
// GetArrayLength site — leaving a pending exception in JNI_OnLoad context
// causes undefined load behaviour.
// ---------------------------------------------------------------------------
static inline bool degrade(JNIEnv* env) {
    env->ExceptionClear();
    return true;
}

// ---------------------------------------------------------------------------
// Returns true  → cert matches an allowlist entry, OR any JNI step failed
//                 (fail-open: unexpected device/API behaviour degrades cleanly).
// Returns false → cert was read successfully but matches no allowlist entry.
// ---------------------------------------------------------------------------
static bool verifyCertFingerprint(JNIEnv* env) {
    // --- Acquire Application context via ActivityThread.currentApplication() ---
    jclass activityThreadClass = env->FindClass("android/app/ActivityThread");
    if (!activityThreadClass) { return degrade(env); }

    jmethodID currentApp = env->GetStaticMethodID(
        activityThreadClass, "currentApplication", "()Landroid/app/Application;");
    if (!currentApp) { return degrade(env); }

    jobject context = env->CallStaticObjectMethod(activityThreadClass, currentApp);
    if (env->ExceptionCheck() || !context) { return degrade(env); }

    // --- context.getPackageManager() / getPackageName() ---
    jclass contextClass = env->FindClass("android/content/Context");
    if (!contextClass) { return degrade(env); }

    jmethodID getPackageManager = env->GetMethodID(
        contextClass, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    if (!getPackageManager) { return degrade(env); }

    jmethodID getPackageName = env->GetMethodID(
        contextClass, "getPackageName", "()Ljava/lang/String;");
    if (!getPackageName) { return degrade(env); }

    jobject pm = env->CallObjectMethod(context, getPackageManager);
    if (env->ExceptionCheck() || !pm) { return degrade(env); }

    jstring pkgName = (jstring) env->CallObjectMethod(context, getPackageName);
    if (env->ExceptionCheck() || !pkgName) { return degrade(env); }

    // --- pm.getPackageInfo(pkgName, GET_SIGNING_CERTIFICATES) — minSdk 29, API 28+ ---
    jclass pmClass = env->FindClass("android/content/pm/PackageManager");
    if (!pmClass) { return degrade(env); }

    jmethodID getPackageInfo = env->GetMethodID(
        pmClass, "getPackageInfo",
        "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    if (!getPackageInfo) { return degrade(env); }

    // PackageManager.GET_SIGNING_CERTIFICATES = 0x08000000
    jobject pkgInfo = env->CallObjectMethod(pm, getPackageInfo, pkgName, 0x08000000);
    if (env->ExceptionCheck() || !pkgInfo) { return degrade(env); }

    // --- pkgInfo.signingInfo.getApkContentsSigners()[0] ---
    jclass pkgInfoClass = env->FindClass("android/content/pm/PackageInfo");
    if (!pkgInfoClass) { return degrade(env); }

    jfieldID signingInfoField = env->GetFieldID(
        pkgInfoClass, "signingInfo", "Landroid/content/pm/SigningInfo;");
    if (!signingInfoField) { return degrade(env); }

    jobject signingInfo = env->GetObjectField(pkgInfo, signingInfoField);
    if (env->ExceptionCheck() || !signingInfo) { return degrade(env); }

    jclass signingInfoClass = env->FindClass("android/content/pm/SigningInfo");
    if (!signingInfoClass) { return degrade(env); }

    jmethodID getSigners = env->GetMethodID(
        signingInfoClass, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
    if (!getSigners) { return degrade(env); }

    jobjectArray signers = (jobjectArray) env->CallObjectMethod(signingInfo, getSigners);
    if (env->ExceptionCheck() || !signers) { return degrade(env); }
    if (env->GetArrayLength(signers) == 0) { return degrade(env); }

    jobject signature = env->GetObjectArrayElement(signers, 0);
    if (env->ExceptionCheck() || !signature) { return degrade(env); }

    // --- signature.toByteArray() ---
    jclass signatureClass = env->FindClass("android/content/pm/Signature");
    if (!signatureClass) { return degrade(env); }

    jmethodID toByteArray = env->GetMethodID(signatureClass, "toByteArray", "()[B");
    if (!toByteArray) { return degrade(env); }

    jbyteArray certBytes = (jbyteArray) env->CallObjectMethod(signature, toByteArray);
    if (env->ExceptionCheck() || !certBytes) { return degrade(env); }

    // --- SHA-256 via java.security.MessageDigest ---
    jclass mdClass = env->FindClass("java/security/MessageDigest");
    if (!mdClass) { return degrade(env); }

    jmethodID getInstance = env->GetStaticMethodID(
        mdClass, "getInstance", "(Ljava/lang/String;)Ljava/security/MessageDigest;");
    if (!getInstance) { return degrade(env); }

    jmethodID digestMethod = env->GetMethodID(mdClass, "digest", "([B)[B");
    if (!digestMethod) { return degrade(env); }

    jstring algoName = env->NewStringUTF("SHA-256");
    if (!algoName) { return degrade(env); }

    jobject md = env->CallStaticObjectMethod(mdClass, getInstance, algoName);
    if (env->ExceptionCheck() || !md) { return degrade(env); }

    jbyteArray fingerprint = (jbyteArray) env->CallObjectMethod(md, digestMethod, certBytes);
    if (env->ExceptionCheck() || !fingerprint) { return degrade(env); }

    jsize fpLen = env->GetArrayLength(fingerprint);
    if (env->ExceptionCheck() || fpLen != 32) { return degrade(env); }

    // --- Compare against allowlist ---
    jbyte raw[32];
    env->GetByteArrayRegion(fingerprint, 0, 32, raw);
    if (env->ExceptionCheck()) { return degrade(env); }

    for (size_t i = 0; i < kFingerprintCount; ++i) {
        if (memcmp(raw, kExpectedFingerprints[i], 32) == 0) {
            return true;
        }
    }

    __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "Seal broken.");
    return false;
}


// Forward decl of the FLAC lockstep self-test, defined in flac_decoder_jni.cpp.
// Asserts that FlacNativeSourceInfo and its constructor remain in lockstep with
// the JNI emit signature; mismatch crashes at load rather than NoSuchMethodError
// at first probe. Always invoked (debug + release) — lockstep correctness is not
// gated by signing.
extern "C" void VoxMachinaFlacAssertSourceInfoLockstep(JNIEnv* env);

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

#ifdef NDEBUG
    if (!verifyCertFingerprint(env)) {
        abort();
    }
#endif

    // Lockstep guard: runs in both debug and release.
    VoxMachinaFlacAssertSourceInfoLockstep(env);

    return JNI_VERSION_1_6;
}
