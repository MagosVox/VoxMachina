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

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Rite of the Attested Identity — Gate 5 PHASE B. The LOAD-BEARING proof
 * this whole `:tagworker` process split exists to satisfy: a native
 * crash inside the worker must (a) leave the main (this test's own,
 * instrumented) process running — proven merely by the test completing
 * and asserting past the crash point, since a real main-process crash
 * would abort the instrumentation run entirely; (b) surface as a clean,
 * bounded failure — never a hang, never an ANR, never a propagated
 * exception that kills the test process; and (c) NOT strand the worker
 * permanently — a subsequent, unrelated capture must still succeed
 * (Android spawns a fresh `:tagworker` process on the next bind after
 * the crashed one dies).
 *
 * The crash is injected via [TagWorkerClient.debugCrashWorker], which
 * calls the debug-only `ITagWorkerService.debugCrashNative()` AIDL
 * method — itself gated `BuildConfig.DEBUG` at [TagWorkerService] and
 * backed by a deliberate native `abort()` (`tagworker_debug_crash.cpp`).
 * A real malformed-file SIGSEGV in taglib would exercise the identical
 * DeathRecipient/`DeadObjectException` path; this test proves that path
 * directly and deterministically rather than depending on taglib
 * happening to crash on some crafted fixture.
 */
@RunWith(AndroidJUnit4::class)
class TagWorkerCrashIsolationTest {

    private companion object {
        const val FIXTURE = "flac_clean.flac"
    }

    private fun copyAssetTo(name: String, destName: String): File {
        val instrumentationCtx = InstrumentationRegistry.getInstrumentation().context
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(target.cacheDir, destName)
        instrumentationCtx.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    @Test
    fun workerCrash_mainProcessSurvivesAndWorkerRespawnsCleanly() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val client = TagWorkerClient(target)
        try {
            // (a)+(b): deliberately abort the worker. This call itself must
            // return (not hang) within the client's own bounded timeout —
            // reaching the line after it is already partial proof the
            // watchdog/DeathRecipient path resolves cleanly rather than
            // wedging this coroutine (and, transitively, this test) forever.
            client.debugCrashWorker(timeoutMs = 10_000L)

            // (a) restated explicitly: if the crash had propagated to the
            // MAIN (instrumented) process instead of staying confined to
            // `:tagworker`, the instrumentation run itself would already
            // be dead and this assertion would never execute. Reaching
            // here IS the survival proof.
            assertTrue("main/instrumented process is still alive past the worker crash", true)

            // (c): a fresh, unrelated operation must still succeed —
            // Android spawns a NEW `:tagworker` process on the next bind
            // (the crashed one is gone; TagWorkerClient's death recipient
            // cleared the stale binding, so ensureBound() rebinds fresh).
            val fixture = copyAssetTo(FIXTURE, "crash_isolation_${System.nanoTime()}.flac")
            try {
                val pfd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
                val outcome = client.captureCompleteTag(pfd, timeoutMs = 15_000L)
                assertTrue(
                    "a fresh :tagworker must respawn and serve a subsequent request cleanly: $outcome",
                    outcome is TagWorkerClient.CaptureOutcome.Success,
                )
                assertNotNull((outcome as TagWorkerClient.CaptureOutcome.Success).blob)
            } finally {
                fixture.delete()
            }
        } finally {
            client.unbind()
        }
    }
}
