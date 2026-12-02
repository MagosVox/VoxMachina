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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Rite of the Attested Identity — Gate 5 PHASE B. Happy-path cross-process
 * round-trip: exercises [TagWorkerClient] driving the REAL `:tagworker`
 * process (not in-process) and asserts its capture output matches an
 * in-process [TaglibNativeBridge] capture of the same file byte-for-byte
 * — proving the AIDL transport + fd-custody handoff (`jni.fd5`) carries
 * the complete-tag blob faithfully across the process boundary. Also
 * exercises a cross-process WRITE, asserting the worker reports success
 * and the written file re-captures (in-process) without error.
 *
 * `:tagworker` PHASE A is proven correct by the native gtest suite
 * (`taglib_roundtrip_tests`); this test's job is PHASE B's transport
 * only — does the SAME parse, done in a different process over Binder,
 * survive the trip.
 */
@RunWith(AndroidJUnit4::class)
class TagWorkerCrossProcessRoundTripTest {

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
    fun crossProcessCapture_matchesInProcessCapture() = runBlocking {
        val fixture = copyAssetTo(FIXTURE, "roundtrip_capture_${System.nanoTime()}.flac")

        // In-process ground truth (Phase A, direct).
        val inProcessFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
        val inProcessBlob = TaglibNativeBridge.captureCompleteTag(inProcessFd.detachFd())
        assertNotNull("in-process capture must succeed on a clean FLAC fixture", inProcessBlob)

        // Cross-process (Phase B, via :tagworker).
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val client = TagWorkerClient(target)
        try {
            val crossProcessFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
            val outcome = client.captureCompleteTag(crossProcessFd)
            assertTrue(
                "cross-process capture must succeed: $outcome",
                outcome is TagWorkerClient.CaptureOutcome.Success,
            )
            val crossProcessBlob = (outcome as TagWorkerClient.CaptureOutcome.Success).blob
            assertArrayEquals(
                "cross-process complete-tag blob must be byte-identical to the in-process capture",
                inProcessBlob,
                crossProcessBlob,
            )
        } finally {
            client.unbind()
            fixture.delete()
        }
    }

    @Test
    fun crossProcessWrite_succeedsAndReWrittenFileStillParses() = runBlocking {
        val fixture = copyAssetTo(FIXTURE, "roundtrip_write_${System.nanoTime()}.flac")

        // Capture in-process to get a real blob to write back (identity write).
        val captureFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
        val blob = TaglibNativeBridge.captureCompleteTag(captureFd.detachFd())
        assertNotNull("capture must succeed before the write round-trip", blob)

        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val client = TagWorkerClient(target)
        try {
            val writeFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_WRITE)
            val writeOutcome = client.writeTag(writeFd, blob!!)
            assertTrue(
                "cross-process write must succeed: $writeOutcome",
                writeOutcome is TagWorkerClient.WriteOutcome.Success,
            )

            // Witness: the re-written file still parses cleanly in-process
            // (mirrors INV-4's tag-half self-witness — audio-payload
            // witnessing is Phase C's TRUSTED-demuxer concern, not this
            // transport test's).
            val reReadFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
            val reReadBlob = TaglibNativeBridge.captureCompleteTag(reReadFd.detachFd())
            assertNotNull("re-read after cross-process write must still parse", reReadBlob)
        } finally {
            client.unbind()
            fixture.delete()
        }
    }
}
