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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.os.ParcelFileDescriptor
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ArtCarrierDetector] — Rite of the Attested Identity, AW-N3. `memory/
 * proposed/campaign_rite_of_the_attested_identity.md` §12.2 AW-N3.
 *
 * **Environment note (mirrors [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModelAcceptTest]'s
 * own "Real encoder" caveat).** [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge]
 * `System.loadLibrary`s the real `voxmachina_taglib` `.so`, unavailable to a
 * host-JVM Robolectric run — [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.blobHasEmbeddedPicture]
 * therefore ALWAYS reports `false` on this test runner regardless of the
 * captured blob's real content, so [detect] can only ever resolve to
 * [ArtCarrierDetector.ArtCarrier.Sidecar] or [ArtCarrierDetector.ArtCarrier.CaptureFailed]
 * here — never [ArtCarrierDetector.ArtCarrier.Embedded]. This suite proves
 * every Kotlin-side branch reachable on this runner (capture failure at
 * every seam, and the fail-closed-to-Sidecar path when native is
 * unavailable); the genuine embedded-vs-sidecar DISCRIMINATION is the
 * on-device gtest coverage in `taglib_merge_tests.cpp` (`TaglibArtCarrier.*`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ArtCarrierDetectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val documentUri = Uri.parse("content://fake/document/original")

    @Test
    fun `openForRead failure surfaces CaptureFailed`() = runBlocking {
        val documents = FakeArtCarrierDocumentWritePort(emptyMap())
        val tagWorker = FakeArtCarrierTagWorkerPort(TagWorkerClient.CaptureOutcome.Success("unused".toByteArray()))
        val detector = ArtCarrierDetector(documents, tagWorker)

        val result = detector.detect(documentUri)

        assertEquals(ArtCarrierDetector.ArtCarrier.CaptureFailed, result)
    }

    @Test
    fun `a capture Failed outcome surfaces CaptureFailed`() = runBlocking {
        val file = tempFolder.newFile("bytes").apply { writeText("current-tag-bytes") }
        val documents = FakeArtCarrierDocumentWritePort(mapOf(documentUri to file))
        val tagWorker = FakeArtCarrierTagWorkerPort(TagWorkerClient.CaptureOutcome.Failed)
        val detector = ArtCarrierDetector(documents, tagWorker)

        val result = detector.detect(documentUri)

        assertEquals(ArtCarrierDetector.ArtCarrier.CaptureFailed, result)
    }

    @Test
    fun `a capture WorkerCrashed outcome surfaces CaptureFailed`() = runBlocking {
        val file = tempFolder.newFile("bytes").apply { writeText("current-tag-bytes") }
        val documents = FakeArtCarrierDocumentWritePort(mapOf(documentUri to file))
        val tagWorker = FakeArtCarrierTagWorkerPort(TagWorkerClient.CaptureOutcome.WorkerCrashed)
        val detector = ArtCarrierDetector(documents, tagWorker)

        val result = detector.detect(documentUri)

        assertEquals(ArtCarrierDetector.ArtCarrier.CaptureFailed, result)
    }

    @Test
    fun `a successful capture resolves to Sidecar on this runner -- native lib unavailable, fails closed`() = runBlocking {
        val file = tempFolder.newFile("bytes").apply { writeText("current-tag-bytes") }
        val documents = FakeArtCarrierDocumentWritePort(mapOf(documentUri to file))
        val tagWorker = FakeArtCarrierTagWorkerPort(TagWorkerClient.CaptureOutcome.Success("current-tag-bytes".toByteArray()))
        val detector = ArtCarrierDetector(documents, tagWorker)

        val result = detector.detect(documentUri)

        assertEquals(ArtCarrierDetector.ArtCarrier.Sidecar, result)
    }

    @Test
    fun `captureBlob returns the captured bytes on success, null on failure`() = runBlocking {
        val file = tempFolder.newFile("bytes").apply { writeText("current-tag-bytes") }
        val documents = FakeArtCarrierDocumentWritePort(mapOf(documentUri to file))
        val tagWorker = FakeArtCarrierTagWorkerPort(TagWorkerClient.CaptureOutcome.Success("current-tag-bytes".toByteArray()))
        val detector = ArtCarrierDetector(documents, tagWorker)

        val blob = detector.captureBlob(documentUri)
        assertEquals("current-tag-bytes", blob?.let { String(it) })

        tagWorker.result = TagWorkerClient.CaptureOutcome.TransportFailure
        val failedBlob = detector.captureBlob(documentUri)
        org.junit.Assert.assertNull(failedBlob)
    }
}

private class FakeArtCarrierTagWorkerPort(var result: TagWorkerClient.CaptureOutcome) : TagWorkerPort {
    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        runCatching { pfd.close() }
        return result
    }
    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        runCatching { pfd.close() }
        return TagWorkerClient.WriteOutcome.Success
    }
    override suspend fun mergeTagBlobs(currentBlob: ByteArray, backupBlob: ByteArray, fieldCodes: IntArray): TagWorkerClient.MergeOutcome =
        TagWorkerClient.MergeOutcome.Success(currentBlob)
}

private class FakeArtCarrierDocumentWritePort(private val files: Map<Uri, File>) : DocumentWritePort {
    override suspend fun createAndCopy(parentDocumentUri: Uri, originalUri: Uri, originalDisplayName: String, mimeType: String): DocumentWritePort.TempDocument? = null
    override suspend fun createAndWrite(parentDocumentUri: Uri, displayName: String, mimeType: String, bytes: ByteArray): Uri? = null
    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        files[uri]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
    override fun openForWrite(uri: Uri): ParcelFileDescriptor? = null
    override fun reap(tempUri: Uri): Boolean = false
    override fun fsync(uri: Uri): Boolean = true
    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome =
        DocumentWritePort.SwapOutcome.OriginalUntouched
    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())
    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}
