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
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * Rite of the Attested Identity — Gate 5 Phase B Veritas-close (4-seat audit,
 * 2026-08-02). On-device proofs for the three P1 folds:
 *
 * 1. Large-art blob crosses the AIDL boundary via [SharedMemory][android.os.SharedMemory]
 *    byte-identically (Fold 2 — a >1.5 MB embedded picture would have thrown
 *    `TransactionTooLargeException` under the old inline-`byte[]` transport).
 * 2. Repeated crash-respawn does not leak `ServiceConnection` bindings (Fold 1).
 * 3. `:tagworker`'s re-executed `Application.onCreate()` does not run the
 *    Granted Tree reconciler (Fold 3).
 */
@RunWith(AndroidJUnit4::class)
class TagWorkerVeritasCloseFoldsTest {

    private companion object {
        const val FIXTURE = "flac_clean.flac"

        // Comfortably past Binder's ~1 MB transaction ceiling.
        const val LARGE_PICTURE_BYTES = 1_536_000 // 1.5 MB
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

    /**
     * Hand-builds a FLAC PICTURE metadata block (per the FLAC spec's
     * `METADATA_BLOCK_PICTURE` layout) carrying [pictureData], and splices
     * it into [source]'s metadata-block chain — immediately before whichever
     * block currently carries the "is-last" flag, taking over that flag
     * itself and clearing it on the original holder. The original audio
     * frame data (everything after the last metadata block) is copied
     * through byte-for-byte untouched. No native/taglib dependency — this
     * is pure container-format surgery so the test can synthesize a
     * large-embedded-picture fixture without checking in a multi-MB binary.
     */
    private fun spliceLargePicture(source: ByteArray, pictureData: ByteArray): ByteArray {
        require(source.size >= 4 && String(source, 0, 4, Charsets.US_ASCII) == "fLaC") {
            "source is not a well-formed FLAC file"
        }
        var pos = 4
        var lastBlockHeaderPos = -1
        while (true) {
            val header = source[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val length = ((source[pos + 1].toInt() and 0xFF) shl 16) or
                ((source[pos + 2].toInt() and 0xFF) shl 8) or
                (source[pos + 3].toInt() and 0xFF)
            if (isLast) {
                lastBlockHeaderPos = pos
                pos += 4 + length
                break
            }
            pos += 4 + length
        }
        val audioFramesStart = pos
        check(lastBlockHeaderPos >= 0) { "no is-last metadata block found in source fixture" }

        val mime = "image/jpeg".toByteArray(Charsets.US_ASCII)
        val description = ByteArray(0)
        val picturePayloadSize = 4 + 4 + mime.size + 4 + description.size + 4 + 4 + 4 + 4 + 4 + pictureData.size

        val pictureBlock = ByteArray(4 + picturePayloadSize)
        var w = 0
        // New PICTURE block takes over the is-last flag; type = 6 (PICTURE).
        pictureBlock[w++] = (0x80 or 6).toByte()
        pictureBlock[w++] = ((picturePayloadSize shr 16) and 0xFF).toByte()
        pictureBlock[w++] = ((picturePayloadSize shr 8) and 0xFF).toByte()
        pictureBlock[w++] = (picturePayloadSize and 0xFF).toByte()

        fun putU32(v: Int) {
            pictureBlock[w++] = ((v shr 24) and 0xFF).toByte()
            pictureBlock[w++] = ((v shr 16) and 0xFF).toByte()
            pictureBlock[w++] = ((v shr 8) and 0xFF).toByte()
            pictureBlock[w++] = (v and 0xFF).toByte()
        }

        putU32(3) // picture type: Cover (front)
        putU32(mime.size)
        mime.copyInto(pictureBlock, w); w += mime.size
        putU32(description.size)
        // description is empty — nothing to copy
        putU32(0) // width
        putU32(0) // height
        putU32(0) // color depth
        putU32(0) // number of colors (0 = not indexed)
        putU32(pictureData.size)
        pictureData.copyInto(pictureBlock, w); w += pictureData.size
        check(w == pictureBlock.size)

        // Clear the is-last bit on the block that used to hold it.
        val patchedOriginalHeader = source.copyOf()
        patchedOriginalHeader[lastBlockHeaderPos] =
            (patchedOriginalHeader[lastBlockHeaderPos].toInt() and 0x7F).toByte()

        val out = ByteArray(audioFramesStart + pictureBlock.size + (source.size - audioFramesStart))
        var outPos = 0
        patchedOriginalHeader.copyInto(out, outPos, 0, audioFramesStart); outPos += audioFramesStart
        pictureBlock.copyInto(out, outPos); outPos += pictureBlock.size
        source.copyInto(out, outPos, audioFramesStart, source.size)
        return out
    }

    @Test
    fun largeArtBlob_crossesSharedMemory_roundTripsByteIdentical() = runBlocking {
        val instrumentationCtx = InstrumentationRegistry.getInstrumentation().context
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val sourceBytes = instrumentationCtx.assets.open(FIXTURE).use { it.readBytes() }
        val pictureData = Random(seed = 42).nextBytes(LARGE_PICTURE_BYTES)
        val withLargeArt = spliceLargePicture(sourceBytes, pictureData)

        val fixture = File(target.cacheDir, "large_art_${System.nanoTime()}.flac")
        RandomAccessFile(fixture, "rw").use { it.write(withLargeArt) }

        // In-process ground truth — proves the fixture itself parses and that
        // taglib's own capture round-trip carries the large picture correctly,
        // independent of the :tagworker transport under test.
        val inProcessFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
        val inProcessBlob = TaglibNativeBridge.captureCompleteTag(inProcessFd.detachFd())
        assertNotNull("in-process capture of the large-art fixture must succeed", inProcessBlob)
        assertTrue(
            "the synthesized fixture's captured blob must be well past Binder's ~1MB ceiling",
            inProcessBlob!!.size > 1_000_000,
        )

        val client = TagWorkerClient(target)
        try {
            val crossProcessFd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
            // Before Fold 2, this would surface as WorkerCrashed
            // (TransactionTooLargeException misreported) rather than a clean
            // Success — the >1MB blob previously could not cross at all.
            val outcome = client.captureCompleteTag(crossProcessFd, timeoutMs = 20_000L)
            assertTrue(
                "cross-process capture of a >1.5MB-embedded-art file must succeed via SharedMemory: $outcome",
                outcome is TagWorkerClient.CaptureOutcome.Success,
            )
            val crossProcessBlob = (outcome as TagWorkerClient.CaptureOutcome.Success).blob
            assertArrayEquals(
                "cross-process complete-tag blob (large embedded art) must be byte-identical " +
                    "to the in-process capture — proves the SharedMemory transport carries the " +
                    "full blob faithfully, not merely a Binder-buffer-sized prefix",
                inProcessBlob,
                crossProcessBlob,
            )
        } finally {
            client.unbind()
            fixture.delete()
        }
    }

    @Test
    fun repeatedCrash_noBindingLeak_thenLiveCaptureSucceeds() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val client = TagWorkerClient(target)
        try {
            // Repeated crash-respawn cycles. Before Fold 1, each cycle left a
            // ServiceConnection registered with the framework forever (never
            // unbound on death detection) — this loop is the load-bearing
            // proof that no longer happens: if it did, this client's own
            // `connection` field (single reference) can never itself prove a
            // leak directly, but a leaked *framework-side* registration would
            // still let a stale ServiceConnection's onServiceConnected fire
            // out of turn and corrupt boundService — surfaced here as EITHER
            // an outright failure on the final live capture, or (more subtly)
            // instability across repeated bind/crash cycles. A clean success
            // after N crash cycles is the practical on-device signal.
            repeat(5) {
                client.debugCrashWorker(timeoutMs = 10_000L)
            }

            val fixture = copyAssetTo(FIXTURE, "repeated_crash_${System.nanoTime()}.flac")
            try {
                val pfd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
                val outcome = client.captureCompleteTag(pfd, timeoutMs = 15_000L)
                assertTrue(
                    "a live capture after 5 crash-respawn cycles must still succeed " +
                        "cleanly — no accumulated leaked-binding corruption: $outcome",
                    outcome is TagWorkerClient.CaptureOutcome.Success,
                )
                assertNotNull((outcome as TagWorkerClient.CaptureOutcome.Success).blob)
            } finally {
                fixture.delete()
            }

            // A SECOND round of crash+live-capture cycles, back to back — if
            // Fold 1's unbind were missing, the accumulating leaked
            // registrations would make this progressively more likely to
            // wedge or misbehave than the first round.
            repeat(3) {
                client.debugCrashWorker(timeoutMs = 10_000L)
            }
            val fixture2 = copyAssetTo(FIXTURE, "repeated_crash_2_${System.nanoTime()}.flac")
            try {
                val pfd2 = ParcelFileDescriptor.open(fixture2, ParcelFileDescriptor.MODE_READ_ONLY)
                val outcome2 = client.captureCompleteTag(pfd2, timeoutMs = 15_000L)
                assertTrue(
                    "a live capture after a SECOND crash-respawn round must still " +
                        "succeed cleanly: $outcome2",
                    outcome2 is TagWorkerClient.CaptureOutcome.Success,
                )
            } finally {
                fixture2.delete()
            }
        } finally {
            client.unbind()
        }
    }

    @Test
    fun tagWorkerRespawn_doesNotRunCrashLoggerReconciler() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val upgradeStateStore = LibraryUpgradeStateStore(target)
        val client = TagWorkerClient(target)
        try {
            // Force any already-warm :tagworker process to die so the next
            // bind spawns a genuinely FRESH process — and therefore a fresh
            // Application.onCreate() execution inside it — rather than
            // reusing one whose onCreate() already ran before this test set
            // the sentinel below.
            client.debugCrashWorker(timeoutMs = 10_000L)

            // Prime the Granted Tree reconcile sentinel. The MAIN process's
            // own VoxMachinaApplication.onCreate() already ran (and already consumed
            // any pre-existing sentinel) before this test started — from this
            // point on, only a freshly-spawned :tagworker's own onCreate()
            // has any opportunity to observe/clear this flag during this
            // test's window.
            upgradeStateStore.setNeedsGrantedTreeReconcile(true)
            upgradeStateStore.setReconcileRetryCount(0)

            val fixture = copyAssetTo(FIXTURE, "reconciler_guard_${System.nanoTime()}.flac")
            try {
                val pfd = ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY)
                val outcome = client.captureCompleteTag(pfd, timeoutMs = 15_000L)
                assertTrue(
                    "a freshly-spawned :tagworker must still serve a capture cleanly: $outcome",
                    outcome is TagWorkerClient.CaptureOutcome.Success,
                )
            } finally {
                fixture.delete()
            }

            // The sentinel must be UNCHANGED. If :tagworker's re-executed
            // Application.onCreate() had (incorrectly) run the reconciler, it
            // would have flipped this flag off and reset the retry counter on
            // a successful run.
            assertTrue(
                "needsGrantedTreeReconcile must remain SET — :tagworker's onCreate() " +
                    "must not run the Granted Tree reconciler (main-process-only work)",
                upgradeStateStore.needsGrantedTreeReconcile(),
            )
            assertEquals(
                "reconcileRetryCount must remain unchanged — :tagworker must not touch it",
                0,
                upgradeStateStore.reconcileRetryCount(),
            )
        } finally {
            upgradeStateStore.setNeedsGrantedTreeReconcile(false)
            upgradeStateStore.setReconcileRetryCount(0)
            client.unbind()
        }
    }
}
