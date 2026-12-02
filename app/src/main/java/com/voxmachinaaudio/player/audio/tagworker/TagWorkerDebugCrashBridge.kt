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

package com.voxmachinaaudio.player.audio.tagworker

import android.util.Log

/**
 * JNI bridge to the test-only native crash-injection hook
 * (`tagworker_debug_crash.cpp`).
 * Loads the SAME `voxmachina_taglib` shared library
 * [TaglibNativeBridge] loads; `System.loadLibrary` is idempotent per
 * process, so this object deliberately does its own independent load
 * rather than reaching into [TaglibNativeBridge]'s private load state —
 * keeps the crash-test scaffolding fully decoupled from the tag
 * bridge it must never modify.
 *
 * Only ever called from [TagWorkerService.debugCrashNative], which is
 * itself gated `BuildConfig.DEBUG`-only. NEVER call [crash] from any
 * production code path.
 */
internal object TagWorkerDebugCrashBridge {
    private const val LIB_NAME = "voxmachina_taglib"
    private const val TAG = "TagWorkerDebugCrash"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { throwable ->
                Log.e(TAG, "native-lib-load-failed-permanently", throwable)
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    /** Deliberately aborts this process. Test-only — see class doc. */
    fun crash() {
        if (ensureLoaded()) {
            nativeDebugAbort()
        }
    }

    @JvmStatic
    private external fun nativeDebugAbort()
}
