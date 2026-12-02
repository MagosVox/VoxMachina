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

package com.voxmachinaaudio.player

/**
 * Safe replacement for three-argument [android.util.Log.e].
 *
 * [android.util.Log.e] internally calls [android.util.Log.getStackTraceString], which creates an
 * unbounded [java.io.StringWriter] + [java.io.PrintWriter] and calls
 * [Throwable.printStackTrace]. On a deeply-nested coroutine exception chain — specifically a
 * [kotlinx.coroutines.JobCancellationException] with suppressed children — this allocates a
 * string large enough to exhaust the heap, producing a secondary OOM on whichever thread
 * called [android.util.Log.e].
 *
 * [VoxLog.e] replaces the raw stack trace with a call to [boundedTrace], which truncates at
 * [boundedTrace]'s declared frame and cause limits. A two-level try/catch guards against
 * [boundedTrace] itself OOMing (possible because [Throwable.getStackTrace] materialises the
 * full [StackTraceElement] array before truncation); the outer fallback emits the original log
 * message and the exception class name using the two-argument [android.util.Log.e] form, which
 * does not call [android.util.Log.getStackTraceString].
 */
object VoxLog {
    fun e(tag: String, msg: String, throwable: Throwable) {
        try {
            android.util.Log.e(tag, "$msg\n${boundedTrace(throwable)}")
        } catch (_: Throwable) {
            // Last-resort fallback: if boundedTrace itself fails (e.g. called
            // on a near-exhausted heap), emit at least the original log message
            // and the exception class name. Note: throwable.message is intentionally
            // absent here — this path may be executing under OOM, so we minimise
            // allocations. The two-argument Log.e form does not call getStackTraceString.
            try { android.util.Log.e(tag, "$msg [log-bounded-failed: ${throwable.javaClass.name}]") }
            catch (_: Throwable) { /* nothing left to do */ }
        }
    }
}
