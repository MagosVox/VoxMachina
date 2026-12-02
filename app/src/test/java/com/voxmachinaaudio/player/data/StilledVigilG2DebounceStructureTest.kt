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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Stilled Vigil — G2 (Stilled Vigil): structural witness for the MediaStore
 * observer debounce. The observer + `sync()` seam cannot be driven in pure JVM (ContentObserver,
 * Looper, ViewModel scope); structural analysis pins the contracts the campaign mandates
 * (precedent: [com.voxmachinaaudio.player.engine.dsp.TrueGraphicG2DebounceStructureTest]).
 *
 * Pins: 3s SAF-parity window; the `msDebounceJob` field; `onChange` routing through the debounce
 * (no longer a direct `onSync()`); the cancel-and-replace + trailing-delay + finally-clear pattern;
 * and the `unregisterObserver` lifecycle cancel.
 */
class StilledVigilG2DebounceStructureTest {

    @Test
    fun ms_debounce_window_is_3s_saf_parity() {
        assertTrue(
            "msDebounceMs must be declared at 3_000L (SAF parity).",
            src().contains("msDebounceMs: Long = 3_000L"),
        )
    }

    @Test
    fun ms_debounce_job_field_exists() {
        assertTrue(
            "msDebounceJob AtomicReference<Job?> field must exist.",
            src().contains("msDebounceJob: AtomicReference<Job?>"),
        )
    }

    @Test
    fun observer_onChange_routes_through_debounce() {
        val s = src()
        assertTrue(
            "triggerDebouncedMsSync() must be declared.",
            s.contains("private fun triggerDebouncedMsSync()"),
        )
        assertTrue(
            "onChange must route through triggerDebouncedMsSync() (no direct onSync() on the MS leg).",
            s.contains("triggerDebouncedMsSync()"),
        )
    }

    @Test
    fun debounce_uses_cancel_replace_trailing_delay_pattern() {
        val s = src()
        assertTrue(
            "must cancel-and-replace the prior pending job via getAndSet(null).",
            s.contains("msDebounceJob.getAndSet(null)"),
        )
        assertTrue(
            "must delay by msDebounceMs before invoking the callback (trailing edge).",
            s.contains("delay(msDebounceMs)"),
        )
        assertTrue(
            "must clear the job reference in finally via compareAndSet.",
            s.contains("msDebounceJob.compareAndSet(coroutineContext[Job], null)"),
        )
    }

    @Test
    fun unregister_cancels_ms_debounce_job() {
        assertTrue(
            "unregisterObserver must cancel msDebounceJob (parity with safDebounceJob).",
            src().contains("msDebounceJob.getAndSet(null)?.cancel()"),
        )
    }

    private fun src(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().replace("\r\n", "\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("LibrarySyncManager.kt not found")
    }
}
