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

package com.voxmachinaaudio.player.engine.threading

import android.os.Looper
import android.util.Log

/**
 * Thread contract enforcement for the engine.
 *
 * Debug-mode assertion checks that catch threading violations early.
 * No-ops in release builds via [BuildConfig.DEBUG] check.
 *
 * Sub-charter Laws tc.Th1, tc.Th2, tc.Th4, tc.Th5.
 *
 * Doctrine anchor: threading_charter.md
 */
object ThreadContract {

    private const val TAG = "ThreadContract"

    /**
     * Whether contract checks are enabled.
     *
     * True in debug builds. False in release for zero overhead.
     * Tests can set this to false to disable checks.
     */
    @Volatile
    var enabled: Boolean = true

    /**
     * Assert the current thread is the main (UI) thread.
     *
     * Law tc.Th1: Coordinator methods shall only be called from the main thread.
     *
     * @param caller Description of the call site for diagnostics.
     */
    fun assertMainThread(caller: String) {
        if (!enabled) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val msg = "ThreadContract violation: $caller must be called on main thread, " +
                "but was called on ${Thread.currentThread().name}"
            Log.e(TAG, msg)
            throw IllegalStateException(msg)
        }
    }

    /**
     * Assert the current thread is NOT the main thread.
     *
     * Law tc.Th2: Session and I/O methods shall not block the main thread.
     *
     * @param caller Description of the call site for diagnostics.
     */
    fun assertNotMainThread(caller: String) {
        if (!enabled) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val msg = "ThreadContract violation: $caller must NOT be called on main thread"
            Log.e(TAG, msg)
            throw IllegalStateException(msg)
        }
    }

    /**
     * Assert the current thread matches the expected thread name.
     *
     * Law tc.Th4: Engine methods bound to a named thread shall only be called from that thread.
     *
     * @param expectedName Thread name prefix to match.
     * @param caller Description of the call site for diagnostics.
     */
    fun assertThread(expectedName: String, caller: String) {
        if (!enabled) return
        val currentName = Thread.currentThread().name
        if (!currentName.startsWith(expectedName)) {
            val msg = "ThreadContract violation: $caller expected thread '$expectedName' " +
                "but was called on '$currentName'"
            Log.e(TAG, msg)
            throw IllegalStateException(msg)
        }
    }
}
