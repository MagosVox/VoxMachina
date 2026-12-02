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

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.dedup.makeSong
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Data-safety hardening (write-back audit fix [P1], "real-taglib + real-SAF
 * on-device test for INV-R5") — closes the "only proven against fakes" gap
 * [TagWriteBackOrchestratorTest] (JVM unit suite, `app/src/test/`)
 * necessarily leaves open: that suite's own `FakeDocumentWritePort`/
 * `TagWorkerPort` doubles prove [TagWriteBackOrchestrator]'s ORCHESTRATION
 * logic (step ordering, abort branches, INV-9/INV-11 bookkeeping) but never
 * exercise a single real byte of taglib. This test drives the SAME
 * `writeBack()` entry point [EnrichmentReviewViewModel.performAccept]
 * dispatches, end to end, through the REAL cross-process `:tagworker`
 * service (mirrors [TagWorkerCrossProcessRoundTripTest]'s own "REAL
 * process, not in-process" precedent) and a REAL `java.io.File` on this
 * device's own filesystem — and asserts, via an INDEPENDENT read-back
 * (Android's own [MediaMetadataRetriever], never taglib reading its own
 * write back) that the landed tags are EXACTLY the picked candidate's
 * (INV-R5), no more, no less.
 *
 * **Residual SAF-layer gap, named honestly (per this fix's own governing
 * instruction).** Standing up a REAL third-party
 * [android.provider.DocumentsProvider] inside an instrumented test is not
 * feasible in this harness (no such provider is installable/controllable
 * from `androidTest` — the same reason [SafDocumentWritePort]'s OWN
 * `createAndCopy`/`swap` behavior has never been proven against a real
 * provider anywhere in this codebase, only against
 * `SafDocumentWritePortRecoveryDecisionTest`'s [DocumentsContract]-shaped
 * fixtures). This test therefore uses a real, on-device
 * [FileBackedDocumentWritePort] — genuine `java.io.File` create/copy/
 * delete/rename, on this device's own filesystem, through the SAME
 * [DocumentWritePort] contract [SafDocumentWritePort] implements — as the
 * closest-to-production substitute for the SAF half specifically. What
 * THIS test proves for real: the taglib capture/merge/write round trip
 * (the [TagWorkerPort] leg, cross-process, exactly as production runs it)
 * and the crash-atomic delete-then-rename swap sequencing (the
 * [DocumentWritePort] leg's OWN state machine, exercised against a real
 * filesystem rather than a real content provider). What it does NOT prove:
 * a specific third-party SAF provider's OWN `createDocument`/
 * `deleteDocument`/`renameDocument` semantics (auto-disambiguation
 * behavior, permission edge cases, provider-specific latency) — that
 * residual gap is unchanged by this fix and remains as it was before it.
 *
 * **What is proven for real, concretely:**
 *  1. [EnrichmentApplyEncoder.Real.encode] — the REAL native
 *     `SynthesizeDonorBlob` primitive — builds a genuine donor blob from
 *     picked TITLE/ARTIST values.
 *  2. [TagWriteBackOrchestrator.writeBack]'s own field-merge step
 *     (step 2.5) dispatches a REAL cross-process `mergeTagBlobs` call
 *     against a REAL capture of the fixture's own current tag state.
 *  3. The REAL cross-process `writeTag` call physically mutates a REAL
 *     file on disk (this device's own filesystem — the fsync hardening
 *     fix landing in the SAME batch as this test runs on this exact path).
 *  4. [AudioPayloadWitness.Real] computes a REAL FFmpeg demux-payload
 *     checksum across the real pre/post files (INV-4, incidental coverage).
 *  5. The crash-atomic swap promotes the temp over the original via real
 *     `java.io.File` delete+rename.
 *  6. [MediaMetadataRetriever] — Android's OWN, taglib-independent tag
 *     reader — confirms TITLE/ARTIST landed EXACTLY as picked, and that
 *     ALBUM (an UNTOUCHED field this dispatch never selected) survived the
 *     merge unchanged — the two halves of INV-R5 ("exactly the picked
 *     candidate's fields, nothing else").
 */
@RunWith(AndroidJUnit4::class)
class TagWriteBackOrchestratorRealDeviceTest {

    private companion object {
        const val FIXTURE = "flac_clean.flac"
        const val SONG_ID = 1L
        const val PICKED_TITLE = "INV-R5 Real Write Title"
        const val PICKED_ARTIST = "INV-R5 Real Write Artist"
    }

    private lateinit var db: AppDatabase
    private lateinit var tagWorkerClient: TagWorkerClient
    private lateinit var workingFile: File

    @Before
    fun setUp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(target, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tagWorkerClient = TagWorkerClient(target)
    }

    @After
    fun tearDown() {
        tagWorkerClient.unbind()
        db.close()
        if (::workingFile.isInitialized) workingFile.delete()
    }

    private fun copyAsset(name: String, destName: String): File {
        val instrumentationCtx = InstrumentationRegistry.getInstrumentation().context
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(target.cacheDir, destName)
        instrumentationCtx.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    /** [MediaMetadataRetriever] only implements [AutoCloseable] from API 29 —
     *  this codebase's own `minSdk` may run below that, so `release()` is
     *  called explicitly in a `finally` rather than relying on a stdlib
     *  `.use{}` that would not compile/resolve uniformly across every
     *  target API this suite runs against. Mirrors the pfd-custody
     *  discipline used throughout this package's own production code. */
    private fun readTag(file: File, key: Int): String? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.extractMetadata(key)
        } finally {
            mmr.release()
        }
    }

    @Test
    fun real_taglib_write_lands_exactly_the_picked_candidates_fields_inv_r5() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        workingFile = copyAsset(FIXTURE, "inv_r5_real_${System.nanoTime()}.flac")
        val originalUri = Uri.fromFile(workingFile)

        // Baseline read, BEFORE any write — this is what INV-R5's "nothing
        // else changed" half is checked against (never a hardcoded fixture
        // assumption; whatever the real file actually carries today).
        val albumBefore = readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_ALBUM)
        val titleBefore = readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_TITLE)
        assertTrue(
            "the fixture's own pre-write TITLE must differ from the picked value, or this test " +
                "cannot distinguish 'the write landed' from 'the file already said this'",
            titleBefore != PICKED_TITLE,
        )

        db.songDao().upsert(
            listOf(
                makeSong(
                    id = SONG_ID,
                    title = titleBefore ?: "Unset",
                    artist = "Original Artist",
                    mimeType = "audio/flac",
                ).copy(uri = originalUri.toString(), fileName = workingFile.name),
            ),
        )

        // --- Simulate "a candidate was picked" (EnrichmentReviewViewModel's
        // own performAccept shape) — the SAME EnrichmentApplyEncoder.Real
        // native call that ViewModel dispatches, building a donor blob from
        // the picked candidate's field values. ---
        val fetchedByField = mapOf(
            EnrichmentField.TITLE to PICKED_TITLE,
            EnrichmentField.ARTIST to PICKED_ARTIST,
        )
        val donorBlob = EnrichmentApplyEncoder.Real.encode("audio/flac", fetchedByField, art = null)
        assertNotNull("EnrichmentApplyEncoder.Real must produce a real donor blob", donorBlob)

        val documentWritePort = FileBackedDocumentWritePort()
        documentWritePort.registerFile(originalUri, workingFile)

        val orchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = TagWorkerClientAdapter(tagWorkerClient),
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documentWritePort,
            audioPayloadWitness = AudioPayloadWitness.Real(target.contentResolver),
            libraryReReadPort = FixedLibraryReReadPort(SONG_ID),
            writeBackLock = WriteBackLock(),
            pendingSwapStore = InMemoryPendingSwapStore(),
        )

        val request = WriteBackRequest(
            songId = SONG_ID,
            documentUri = originalUri,
            parentDocumentUri = Uri.fromFile(workingFile.parentFile),
            displayName = workingFile.name,
            mimeType = "audio/flac",
            compressionType = null,
            intendedTagBlob = null,
            fieldMergeSpec = FieldMergeSpec(
                backupBlob = donorBlob!!,
                fieldCodes = FieldRevertCodes.codesOf(setOf(EnrichmentField.TITLE, EnrichmentField.ARTIST)),
            ),
            title = titleBefore ?: "Unset",
            artist = "Original Artist",
            durationMs = 0L,
            bitDepth = 16,
            sampleRate = 44_100,
            fileSize = workingFile.length(),
            canonicalLocation = workingFile.path,
            fileName = workingFile.name,
            appliedFieldsJson = null,
            appliedProvenanceJson = null,
            batchId = null,
        )

        val outcome = orchestrator.writeBack(request)
        assertTrue("the real write-back motion must succeed end-to-end: $outcome", outcome is WriteBackOutcome.Success)

        // The swap renames the temp back onto workingFile's OWN name inside
        // its own parent directory (FileBackedDocumentWritePort mirrors
        // SafDocumentWritePort's own "same parent, promote-not-truncate"
        // contract) — re-read the SAME path, never a URI the fake minted,
        // so this assertion is exercising the actual on-disk file a real
        // listener's file manager would show.
        assertTrue("the original path must still exist post-swap", workingFile.exists())

        val titleAfter = readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_TITLE)
        val artistAfter = readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_ARTIST)
        val albumAfter = readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_ALBUM)

        assertEquals("TITLE must land EXACTLY as picked (INV-R5)", PICKED_TITLE, titleAfter)
        assertEquals("ARTIST must land EXACTLY as picked (INV-R5)", PICKED_ARTIST, artistAfter)
        assertEquals(
            "ALBUM was never selected for this dispatch — INV-R5's OTHER half: an " +
                "unselected field must survive the merge byte-for-byte, never blanked or guessed",
            albumBefore,
            albumAfter,
        )
    }

    /**
     * Rite of the Lesser Voices, G1 cure round (lock §5 Tag write-back as corrected at G1; I4).
     * TA1 (what tested): FATE's Musepack SV7 vector (asset `lesser_voices_inside_mp7.mpc`) with a library row under
     *   `audio/x-musepack` (the MIME the folder scan stores): the real [EnrichmentApplyEncoder.Real], with the real
     *   native TagLib bridge loaded on the device, refuses both Musepack spellings (no donor blob), so no write-back is
     *   dispatched; the file's bytes are unchanged and no enrichment row is written. Not retryable: the review screens
     *   turn an encoder refusal into the do-not-retry failure (`EnrichmentReviewViewModel.kt` `?: return
     *   WriteVisibleState.DoNotRetryFailure(ENCODER_UNAVAILABLE_MESSAGE)`), proven through the real view model in
     *   `EnrichmentReviewViewModelAcceptTest` ("an accept on a TTA, TAK or Musepack row fails closed").
     *   Fails on the G1 first round, where the encoder built an APE donor blob and the write aborted in the tag worker
     *   (AbortedNoBackup, classed retryable).
     * TA2 (user-observable): applying enrichment to a Musepack file writes nothing to it, and the review screen shows
     *   the encoder's failure with no Retry, as for a TTA, TAK or bare `.aac` file.
     * TA3 (semantics): I4 "No enrichment apply writes to a TTA, TAK or Musepack file"; §5.
     */
    @Test
    fun lesser_voices_musepack_apply_fails_closed_in_the_encoder_and_writes_nothing() = runBlocking {
        workingFile = copyAsset("lesser_voices_inside_mp7.mpc", "lv_wb_${System.nanoTime()}.mpc")
        val bytesBefore = workingFile.readBytes()
        db.songDao().upsert(
            listOf(
                makeSong(id = SONG_ID, title = "Unset", artist = "Original Artist", mimeType = "audio/x-musepack")
                    .copy(uri = Uri.fromFile(workingFile).toString(), fileName = workingFile.name),
            ),
        )
        val fetchedByField = mapOf(EnrichmentField.TITLE to PICKED_TITLE, EnrichmentField.ARTIST to PICKED_ARTIST)
        // Control: on this device the encoder is live, so its refusal below is the Musepack mapping's, not a dead bridge.
        assertNotNull("the encoder builds a donor blob for a WavPack row", EnrichmentApplyEncoder.Real.encode("audio/x-wavpack", fetchedByField, art = null))
        for (mime in listOf("audio/x-musepack", "audio/musepack")) {
            assertNull("$mime: the encoder refuses, so nothing is dispatched", EnrichmentApplyEncoder.Real.encode(mime, fetchedByField, art = null))
        }
        assertTrue("the file's bytes are unchanged", bytesBefore.contentEquals(workingFile.readBytes()))
        assertNull("no enrichment row", db.enrichmentDao().findBySongId(SONG_ID))
    }
}

/**
 * Real, on-device `java.io.File`-backed [DocumentWritePort] — see this
 * file's class KDoc "Residual SAF-layer gap" section for exactly what this
 * substitutes for and what it does not prove. Genuine filesystem
 * create/copy/delete/rename, never an in-memory map standing in for I/O —
 * the one thing this class does NOT do is talk to a real
 * [android.provider.DocumentsProvider].
 */
private class FileBackedDocumentWritePort : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    private var counter = 0

    fun registerFile(uri: Uri, file: File) {
        files[uri.toString()] = file
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? {
        val original = files[originalUri.toString()] ?: return null
        val tempFile = File(original.parentFile, "$originalDisplayName${SafDocumentWritePort.TEMP_SUFFIX}-${counter++}")
        original.copyTo(tempFile, overwrite = true)
        val tempUri = Uri.fromFile(tempFile)
        files[tempUri.toString()] = tempFile
        return DocumentWritePort.TempDocument(tempUri, tempFile.name)
    }

    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? = null // unused by this suite — the tag-write leg only.

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_WRITE) }

    override fun reap(tempUri: Uri): Boolean {
        val f = files.remove(tempUri.toString()) ?: return false
        return f.delete()
    }

    // Gate 2 "Kept Hand" (Shape B) — durability fsync; genuine on-disk File
    // here, so a real fsync-on-fd round-trip via FileOutputStream.fd.sync()
    // is meaningful (not a bare stub) without needing SAF at all.
    override fun fsync(uri: Uri): Boolean {
        val f = files[uri.toString()] ?: return false
        return runCatching { java.io.FileOutputStream(f, true).use { it.fd.sync() } }.isSuccess
    }

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        val originalFile = files[originalUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        val tempFile = files[tempUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        if (!originalFile.delete()) return DocumentWritePort.SwapOutcome.OriginalUntouched
        files.remove(originalUri.toString())
        files.remove(tempUri.toString())
        val promoted = File(originalFile.parentFile, finalDisplayName)
        if (!tempFile.renameTo(promoted)) {
            // Mirrors SafDocumentWritePort.swap's own real orphan contract —
            // the original IS gone; tempFile is the sole survivor and this
            // fake, like the real one, never reaps it here.
            files[tempUri.toString()] = tempFile
            return DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(tempUri)
        }
        val newUri = Uri.fromFile(promoted)
        files[newUri.toString()] = promoted
        return DocumentWritePort.SwapOutcome.Promoted(newUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}

/** In-memory [PendingSwapStorePort] — INV-11 durability itself is proven
 *  elsewhere ([PendingSwapStoreTest]'s own JSON-round-trip suite); this
 *  test's own concern is the taglib write + swap sequencing, not marker
 *  durability. */
private class InMemoryPendingSwapStore : PendingSwapStorePort {
    private val markers = mutableListOf<PendingSwapMarker>()
    override suspend fun record(marker: PendingSwapMarker) {
        markers.removeAll { it.documentUriKey == marker.documentUriKey }
        markers += marker
    }
    override suspend fun clear(documentUriKey: String) {
        markers.removeAll { it.documentUriKey == documentUriKey }
    }
    override suspend fun all(): List<PendingSwapMarker> = markers.toList()
}

/** Fixed-answer [LibraryReReadPort] — this test's `songId` never actually
 *  changes across the write (no title/artist FINGERPRINT-relevant enough to
 *  provoke a real re-key against a single-song in-memory DB), so a real
 *  [com.voxmachinaaudio.player.data.LibrarySyncManager] re-scan would
 *  add MediaStore/SAF-tree-walk machinery this test's own INV-R5 focus does
 *  not need — INV-13's re-read/re-key seam has its own coverage elsewhere. */
private class FixedLibraryReReadPort(private val songId: Long) : LibraryReReadPort {
    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult =
        LibraryReReadPort.ReReadResult.Found(songId)
}
