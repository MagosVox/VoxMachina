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

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.dedup.makeSong
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOutcome
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson
import com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
        const val ORIGINAL_TITLE = "Original Title"
        const val ORIGINAL_ARTIST = "Original Artist"
        const val ORIGINAL_ALBUM = "Original Album"
        const val ART_LOCATOR = "https://example.invalid/front.jpg"
        const val JPEG = "image/jpeg"
        const val FRONT_COVER = 3
        const val MIB = 1024 * 1024
        /** "fLaC" plus the STREAMINFO block, the only metadata [FIXTURE] carries. */
        const val FIXTURE_FRAMES_AT = 42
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

    /**
     * TA1 (what tested): A FLAC file with a 5 MiB front picture is accepted (TITLE, ARTIST and a small picture)
     *   through [TagWriteBackOrchestrator.writeBack] on a file-backed database, then all three fields are reverted
     *   through [FieldRevertOrchestrator.revertFields]; tags, picture bytes, audio frames and row are asserted.
     * TA2 (user-observable): a song with a large cover can be updated and then put back as it was, with the
     *   original picture and unchanged audio.
     * TA3 (semantics): a stored tag backup larger than one cursor window stays readable for revert.
     */
    @Test
    fun a_5_mib_original_picture_is_accepted_and_reverted() = runBlocking { acceptThenRevert(5 * MIB) }

    /**
     * TA1 (what tested): the same accept and revert with a 15 MiB front picture, close to the FLAC block limit.
     * TA2 (user-observable): a song with the largest cover FLAC can hold can be updated and then put back as it was.
     * TA3 (semantics): a stored tag backup larger than one cursor window stays readable for revert.
     */
    @Test
    fun a_15_mib_original_picture_is_accepted_and_reverted() = runBlocking { acceptThenRevert(15 * MIB) }

    private suspend fun acceptThenRevert(pictureSize: Int) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val frames = InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE)
            .use { it.readBytes() }.let { it.copyOfRange(FIXTURE_FRAMES_AT, it.size) }
        workingFile = File(target.cacheDir, "large_revert_${System.nanoTime()}.flac")
        writeFlacWithPicture(workingFile, pictureSize)
        assertTags(ORIGINAL_TITLE, ORIGINAL_ARTIST)
        assertOriginalPicture(pictureSize)
        assertFrames(frames)

        val uri = Uri.fromFile(workingFile)
        val witness = AudioPayloadWitness.Real(target.contentResolver)
        val checksumBefore = witness.checksumOf(uri)
        assertNotNull("the payload witness must read the original", checksumBefore)

        val dbFile = File(target.cacheDir, "large_revert_${System.nanoTime()}.db")
        val fileDb = Room.databaseBuilder(target, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        try {
            val dao = fileDb.enrichmentDao()
            fileDb.songDao().upsert(
                listOf(
                    makeSong(id = SONG_ID, title = ORIGINAL_TITLE, artist = ORIGINAL_ARTIST, album = ORIGINAL_ALBUM)
                        .copy(uri = uri.toString(), fileName = workingFile.name, fileSize = workingFile.length()),
                ),
            )
            val song = checkNotNull(fileDb.songDao().findSongById(SONG_ID))
            val port = FileBackedDocumentWritePort().apply { registerFile(uri, workingFile) }
            val parentUri = Uri.fromFile(workingFile.parentFile)
            val orchestrator = TagWriteBackOrchestrator(
                tagWorkerPort = TagWorkerClientAdapter(tagWorkerClient),
                enrichmentDao = dao,
                loudnessMeasurementDao = fileDb.loudnessMeasurementDao(),
                documentWritePort = port,
                audioPayloadWitness = witness,
                libraryReReadPort = FixedLibraryReReadPort(SONG_ID),
                writeBackLock = WriteBackLock(),
                pendingSwapStore = InMemoryPendingSwapStore(),
                songEnrichmentGenerationDao = fileDb.songEnrichmentGenerationDao(),
            )

            // The accept request, field for field as the review view model builds it.
            val fields = setOf(EnrichmentField.TITLE, EnrichmentField.ARTIST, EnrichmentField.ART)
            val fetched = mapOf(
                EnrichmentField.TITLE to PICKED_TITLE,
                EnrichmentField.ARTIST to PICKED_ARTIST,
                EnrichmentField.ART to ART_LOCATOR,
            )
            val newPicture = jpegBytes(4 * 1024)
            val donor = checkNotNull(
                EnrichmentApplyEncoder.Real.encode("audio/flac", fetched, EnrichmentApplyEncoder.ArtPayload(newPicture, JPEG)),
            ) { "no donor blob" }
            val request = WriteBackRequest(
                songId = SONG_ID,
                documentUri = uri,
                parentDocumentUri = parentUri,
                displayName = song.fileName,
                mimeType = "audio/flac",
                compressionType = song.compressionType,
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(backupBlob = donor, fieldCodes = FieldRevertCodes.codesOf(fields)),
                title = song.title,
                artist = song.artist,
                durationMs = song.durationMs,
                bitDepth = song.bitDepth,
                sampleRate = song.sampleRate,
                fileSize = song.fileSize,
                canonicalLocation = song.canonicalLocation,
                fileName = song.fileName,
                appliedFieldsJson = mergeAppliedJson(null, buildAppliedFieldsJson(fetched)),
                appliedProvenanceJson = mergeAppliedJson(null, buildAppliedProvenanceJson(fields)),
                batchId = null,
                mergeAppliedJsonOntoCurrent = true,
            )

            val heap = PeakHeap()
            Runtime.getRuntime().gc()
            var started = System.nanoTime()
            val accepted = heap.during { orchestrator.writeBack(request) }
            val acceptMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("accept: $accepted", accepted is WriteBackOutcome.Success)

            assertTags(PICKED_TITLE, PICKED_ARTIST)
            // With only the small picture in the file, the platform reader must cope.
            assertEquals(PICKED_TITLE, readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_TITLE))
            assertEquals(PICKED_ARTIST, readTag(workingFile, MediaMetadataRetriever.METADATA_KEY_ARTIST))
            val written = readFlac(workingFile)
            assertEquals("one picture after accept", 1, written.pictures.size)
            assertEquals(FRONT_COVER, written.pictures[0].type)
            assertArrayEquals("the new picture", newPicture, readAt(workingFile, written.pictures[0]))
            assertFrames(frames)
            val row = checkNotNull(dao.findBySongId(SONG_ID))
            assertTrue("hasBackup", row.hasBackup)
            val applied = JSONObject(checkNotNull(row.appliedFieldsJson))
            assertEquals(3, applied.length())
            assertEquals(PICKED_TITLE, applied.getString("title"))
            assertEquals(PICKED_ARTIST, applied.getString("artist"))
            assertEquals(ART_LOCATOR, applied.getString("art"))
            val blobSize = checkNotNull(dao.backupTagBlobLength(SONG_ID))
            assertTrue("the backup holds the picture: $blobSize", blobSize > pictureSize)
            assertThrows(SQLiteBlobTooBigException::class.java) {
                fileDb.openHelper.readableDatabase
                    .query("SELECT * FROM enrichment_records WHERE songId = $SONG_ID")
                    .use { c ->
                        c.moveToFirst()
                        for (i in 0 until c.columnCount) {
                            if (c.getType(i) == android.database.Cursor.FIELD_TYPE_BLOB) c.getBlob(i)
                        }
                    }
            }

            val revert = FieldRevertOrchestrator(dao, fileDb.songDao(), orchestrator)
            val songNow = checkNotNull(fileDb.songDao().findSongById(SONG_ID))
            val revertFrom = System.currentTimeMillis()
            Runtime.getRuntime().gc()
            started = System.nanoTime()
            val reverted = heap.during { revert.revertFields(SONG_ID, fields, parentUri, uri, songNow) }
            val revertMs = (System.nanoTime() - started) / 1_000_000
            Log.i(
                "LargeRevert",
                "blob=$blobSize acceptMs=$acceptMs revertMs=$revertMs " +
                    "peakHeap=${heap.peak} maxMemory=${Runtime.getRuntime().maxMemory()}",
            )
            assertTrue("revert: $reverted", reverted is FieldRevertOutcome.Reverted)

            assertTags(ORIGINAL_TITLE, ORIGINAL_ARTIST)
            assertOriginalPicture(pictureSize)
            assertFrames(frames)
            assertEquals("payload checksum across the round trip", checksumBefore, witness.checksumOf(uri))
            val after = checkNotNull(dao.findBySongId(SONG_ID))
            assertNull("applied JSON cleared", after.appliedFieldsJson)
            assertTrue("revert time stamped", checkNotNull(after.lastRevertedAtMs) >= revertFrom)
        } finally {
            fileDb.close()
            SQLiteDatabase.deleteDatabase(dbFile)
            workingFile.parentFile?.listFiles()?.filter { it.name.startsWith(workingFile.name) }?.forEach { it.delete() }
        }
    }

    /** Java heap in use, sampled every 2 ms while [during]'s block runs. */
    private class PeakHeap {
        @Volatile var peak = 0L
            private set

        private fun sample() {
            val rt = Runtime.getRuntime()
            peak = maxOf(peak, rt.totalMemory() - rt.freeMemory())
        }

        suspend fun <T> during(block: suspend () -> T): T {
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val sampler = kotlin.concurrent.thread(isDaemon = true) {
                while (running.get()) {
                    sample()
                    Thread.sleep(2)
                }
            }
            return try {
                block().also { sample() }
            } finally {
                running.set(false)
                sampler.join()
            }
        }
    }

    /** A JPEG/JFIF header, [size] - 22 seeded random bytes and the end marker, handed out in chunks. */
    private fun forEachPictureChunk(size: Int, action: (ByteArray) -> Unit) {
        val header = byteArrayOf(-1, -40, -1, -32, 0, 16, 74, 70, 73, 70, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0)
        action(header)
        val random = java.util.Random(size.toLong())
        var left = size - header.size - 2
        while (left > 0) {
            val chunk = ByteArray(minOf(left, 64 * 1024))
            random.nextBytes(chunk)
            action(chunk)
            left -= chunk.size
        }
        action(byteArrayOf(-1, -39))
    }

    private fun jpegBytes(size: Int): ByteArray =
        ByteArrayOutputStream().also { out -> forEachPictureChunk(size) { out.write(it) } }.toByteArray()

    private fun be32(value: Int) = ByteBuffer.allocate(4).putInt(value).array()

    private fun le32(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    /** [FIXTURE]'s STREAMINFO and frames around a Vorbis comment block and a front-cover PICTURE block. */
    private fun writeFlacWithPicture(file: File, pictureSize: Int) {
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE).use { it.readBytes() }
        assertEquals("the fixture's STREAMINFO is its only metadata block", 0x80, fixture[4].toInt() and 0xFF)
        val comments = ByteArrayOutputStream().apply {
            val entries = listOf("TITLE=$ORIGINAL_TITLE", "ARTIST=$ORIGINAL_ARTIST", "ALBUM=$ORIGINAL_ALBUM")
            write(le32(4))
            write("test".toByteArray())
            write(le32(entries.size))
            entries.forEach {
                write(le32(it.toByteArray().size))
                write(it.toByteArray())
            }
        }.toByteArray()
        val pictureHead = ByteArrayOutputStream().apply {
            write(be32(FRONT_COVER))
            write(be32(JPEG.length))
            write(JPEG.toByteArray())
            repeat(5) { write(be32(0)) } // description length, width, height, depth, colours
            write(be32(pictureSize))
        }.toByteArray()
        file.outputStream().buffered().use { out ->
            out.write(fixture, 0, 4)
            out.write(be32(34)) // STREAMINFO, no longer the last block
            out.write(fixture, 8, 34)
            out.write(be32((4 shl 24) or comments.size))
            out.write(comments)
            out.write(be32((0x86 shl 24) or (pictureHead.size + pictureSize)))
            out.write(pictureHead)
            forEachPictureChunk(pictureSize) { out.write(it) }
            out.write(fixture, FIXTURE_FRAMES_AT, fixture.size - FIXTURE_FRAMES_AT)
        }
    }

    private class FlacPicture(val type: Int, val mime: String, val offset: Long, val length: Int)

    private class Flac(val comments: Map<String, List<String>>, val pictures: List<FlacPicture>, val framesAt: Long)

    /** FLAC metadata blocks read directly, independent of the app's tag library. */
    private fun readFlac(file: File): Flac = RandomAccessFile(file, "r").use { f ->
        fun bytes(n: Int) = ByteArray(n).also { f.readFully(it) }
        assertEquals("fLaC", String(bytes(4)))
        val comments = mutableMapOf<String, MutableList<String>>()
        val pictures = mutableListOf<FlacPicture>()
        do {
            val header = f.readInt()
            val length = header and 0xFFFFFF
            val end = f.filePointer + length
            when ((header ushr 24) and 0x7F) {
                4 -> {
                    val block = ByteBuffer.wrap(bytes(length)).order(ByteOrder.LITTLE_ENDIAN)
                    fun text() = String(ByteArray(block.int).also { block.get(it) }, Charsets.UTF_8)
                    text() // vendor
                    repeat(block.int) {
                        val entry = text()
                        comments.getOrPut(entry.substringBefore('=').uppercase()) { mutableListOf() } += entry.substringAfter('=')
                    }
                }
                6 -> {
                    val type = f.readInt()
                    val mime = String(bytes(f.readInt()))
                    val descriptionLength = f.readInt()
                    f.seek(f.filePointer + descriptionLength + 16) // then four dimension words
                    val dataLength = f.readInt()
                    pictures += FlacPicture(type, mime, f.filePointer, dataLength)
                }
            }
            f.seek(end)
        } while (header >= 0) // the top bit marks the last block
        Flac(comments, pictures, f.filePointer)
    }

    private fun readAt(file: File, picture: FlacPicture): ByteArray = RandomAccessFile(file, "r").use { f ->
        f.seek(picture.offset)
        ByteArray(picture.length).also { f.readFully(it) }
    }

    /** TITLE, ARTIST and the original ALBUM, by the block parser and, where it reads the file, by the platform. */
    private fun assertTags(title: String, artist: String) {
        val comments = readFlac(workingFile).comments
        listOf(
            Triple("TITLE", title, MediaMetadataRetriever.METADATA_KEY_TITLE),
            Triple("ARTIST", artist, MediaMetadataRetriever.METADATA_KEY_ARTIST),
            Triple("ALBUM", ORIGINAL_ALBUM, MediaMetadataRetriever.METADATA_KEY_ALBUM),
        ).forEach { (name, expected, key) ->
            assertEquals(name, listOf(expected), comments[name])
            val platform = try {
                readTag(workingFile, key)
            } catch (e: RuntimeException) {
                Log.w("LargeRevert", "MediaMetadataRetriever cannot open the file", e)
                null
            }
            if (platform == null) {
                Log.w("LargeRevert", "MediaMetadataRetriever returned no $name")
            } else {
                assertEquals("$name by MediaMetadataRetriever", expected, platform)
            }
        }
    }

    private fun assertOriginalPicture(size: Int) {
        val picture = readFlac(workingFile).pictures.single()
        assertEquals(FRONT_COVER, picture.type)
        assertEquals(JPEG, picture.mime)
        assertEquals("picture length", size, picture.length)
        RandomAccessFile(workingFile, "r").use { f ->
            f.seek(picture.offset)
            forEachPictureChunk(size) { expected ->
                val actual = ByteArray(expected.size).also { f.readFully(it) }
                assertTrue("picture bytes differ before offset ${f.filePointer}", expected.contentEquals(actual))
            }
        }
    }

    private fun assertFrames(expected: ByteArray) {
        val framesAt = readFlac(workingFile).framesAt
        RandomAccessFile(workingFile, "r").use { f ->
            f.seek(framesAt)
            assertEquals("audio frame length", expected.size.toLong(), f.length() - framesAt)
            assertArrayEquals("audio frames", expected, ByteArray(expected.size).also { f.readFully(it) })
        }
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
