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

/**
 * `:tagworker` process isolation. Test-only native crash-injection hook --
 * proves the crash-isolation contract end-to-end (TagWorkerCrashIsolationTest):
 * a deliberate abort() inside THIS worker process must kill only
 * `:tagworker`, never the main process, and the main-side watchdog
 * (TagWorkerClient) must surface a clean failure outcome, never a hang
 * or a propagated main-process crash.
 *
 * Deliberately its OWN translation unit, separate from
 * `taglib_native_bridge.cpp` -- the crash-test scaffolding must never touch
 * the capture/write logic.
 *
 * Reachability is gated Kotlin-side (TagWorkerService.debugCrashNative
 * throws UnsupportedOperationException unless BuildConfig.DEBUG) -- this
 * native symbol is trivial and side-effect-free until invoked, so its
 * mere presence in a release binary carries no risk; the release Kotlin
 * call path never reaches it.
 */
#include <jni.h>
#include <cstdlib>

// Belt-and-braces on top of CMakeLists.txt's Debug-only source-list gating —
// TAGWORKER_DEBUG is
// defined only when this translation unit is compiled into a Debug
// CMAKE_BUILD_TYPE build. If this file were ever mistakenly added to a
// non-Debug source list, this #ifdef still keeps nativeDebugAbort's symbol
// out of that binary.
#if defined(TAGWORKER_DEBUG)

extern "C" {

JNIEXPORT void JNICALL
Java_com_voxmachinaaudio_player_audio_tagworker_TagWorkerDebugCrashBridge_nativeDebugAbort(
        JNIEnv* /*env*/, jclass /*clazz*/) {
    // Deliberate, unconditional process abort — the crash-isolation
    // proof. NEVER reachable outside TagWorkerCrashIsolationTest via the
    // BuildConfig.DEBUG-gated Kotlin call path (TagWorkerService).
    abort();
}

}  // extern "C"

#endif  // TAGWORKER_DEBUG
