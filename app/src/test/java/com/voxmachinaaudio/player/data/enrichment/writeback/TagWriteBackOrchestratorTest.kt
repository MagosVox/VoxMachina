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

import com.voxmachinaaudio.player.data.enrichment.fullEnrichmentRow
import com.voxmachinaaudio.player.data.enrichment.payloadBytes
import com.voxmachinaaudio.player.data.enrichment.rawBackup
import com.voxmachinaaudio.player.data.enrichment.rawEnrichment
import com.voxmachinaaudio.player.data.enrichment.seedEnrichment
import org.junit.Assert.assertArrayEquals
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors

/**
 * [TagWriteBackOrchestrator] — Rite of the Attested Identity, Gate 5 Phase C.
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A canonical
 * motion, §7 INV-3/INV-4/INV-7/INV-9/INV-11/INV-13, §11 G5 Phase C.
 *
 * Drives the orchestrator against fakes for every port ([TagWorkerPort],
 * [DocumentWritePort], [AudioPayloadWitness], [LibraryReReadPort]) and a
 * REAL in-memory Room [AppDatabase] for [com.voxmachinaaudio.player.data.enrichment.EnrichmentDao]
 * / [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao] —
 * the DB-interaction half of the motion is exercised for real, only the
 * `:tagworker`/SAF/native-adjacent halves are faked (this project carries no
 * mocking framework; see [TagWorkerPort]'s own KDoc for why).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TagWriteBackOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var tagWorker: FakeTagWorkerPort
    private lateinit var documents: FakeDocumentWritePort
    private lateinit var witness: FakeAudioPayloadWitness
    private lateinit var reRead: FakeLibraryReReadPort
    private lateinit var pendingSwaps: FakePendingSwapStore
    private lateinit var artResolvePort: FakeArtResolvePort
    private lateinit var orchestrator: TagWriteBackOrchestrator

    /** FIX 5 (Veritas fold, 2026-08-03) — shared ordered call-log across
     *  [FakeDocumentWritePort]/[FakePendingSwapStore] so "marker record
     *  precedes swap" actually OBSERVES call order, not merely
     *  `recordCalls.isNotEmpty()`. */
    private val callLog = mutableListOf<String>()

    private val originalUri = Uri.parse("content://fake/document/original")
    private val parentUri = Uri.parse("content://fake/document/parent")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()

        tagWorker = FakeTagWorkerPort()
        documents = FakeDocumentWritePort(tempFolder.newFolder("saf"), callLog).apply {
            val originalFile = File(tempFolder.root, "original-bytes").apply { writeText("original-audio-bytes") }
            registerFile(originalUri, originalFile)
        }
        witness = FakeAudioPayloadWitness()
        reRead = FakeLibraryReReadPort(LibraryReReadPort.ReReadResult.Found(1L))
        pendingSwaps = FakePendingSwapStore(callLog)
        artResolvePort = FakeArtResolvePort()

        orchestrator = TagWriteBackOrchestrator(
            tagWorkerPort = tagWorker,
            enrichmentDao = db.enrichmentDao(),
            loudnessMeasurementDao = db.loudnessMeasurementDao(),
            documentWritePort = documents,
            audioPayloadWitness = witness,
            libraryReReadPort = reRead,
            writeBackLock = WriteBackLock(),
            pendingSwapStore = pendingSwaps,
            // Rite of the Concordant Ledger, Gate 1 — G1 Veritas remediation
            // (Logis P0 fold). A REAL DAO against the same in-memory `db`,
            // not the default-null no-op — the bump this class's own
            // `songEnrichmentGenerationDao` KDoc documents must actually be
            // exercised by this suite, not silently skipped as it was before
            // this fold.
            songEnrichmentGenerationDao = db.songEnrichmentGenerationDao(),
            clock = { 42_000L },
            artResolvePort = artResolvePort,
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun request(
        songId: Long = 1L,
        mimeType: String = "audio/flac",
        compressionType: String? = null,
        appliedFieldsJson: String? = """{"title":"New Title"}""",
        appliedProvenanceJson: String? = """{"title":"FETCHED_MUSICBRAINZ"}""",
        batchId: String? = null,
        // [P1, Juris] Veritas remediation ("concurrent cross-VM accept
        // bookkeeping race") — defaults `false`, preserving every
        // pre-existing test in this suite's own wholesale-replace
        // expectation byte-for-byte. Only the dedicated merge-race tests
        // below set this `true` (the two production accept paths' own
        // posture).
        mergeAppliedJsonOntoCurrent: Boolean = false,
        intendedTagBlob: ByteArray = "intended-tag-blob".toByteArray(),
    ) = WriteBackRequest(
        songId = songId,
        documentUri = originalUri,
        parentDocumentUri = parentUri,
        displayName = "Track.flac",
        mimeType = mimeType,
        compressionType = compressionType,
        intendedTagBlob = intendedTagBlob,
        title = "A Song",
        artist = "An Artist",
        durationMs = 180_000L,
        bitDepth = 16,
        sampleRate = 44_100,
        fileSize = 40_000_000L,
        canonicalLocation = "/Music/Track.flac",
        fileName = "Track.flac",
        appliedFieldsJson = appliedFieldsJson,
        appliedProvenanceJson = appliedProvenanceJson,
        batchId = batchId,
        mergeAppliedJsonOntoCurrent = mergeAppliedJsonOntoCurrent,
    )

    // =========================================================================
    // Column scope of the backup commit and the applied write, on the raw row
    // =========================================================================

    /** The columns an apply of [request] may change, with the values it must write. */
    private fun appliedColumns(batchId: String?): Map<String, Any?> = mapOf(
        "fingerprint" to com.voxmachinaaudio.player.data.dedup.fingerprintOf("A Song", "An Artist", 180_000L),
        "bitDepth" to 16L,
        "sampleRate" to 44_100L,
        "mimeType" to "audio/flac",
        "fileSize" to 40_000_000L,
        "canonicalLocation" to "/Music/Track.flac",
        "fileName" to "Track.flac",
        "appliedFieldsJson" to """{"title":"New Title"}""",
        "appliedProvenanceJson" to """{"title":"FETCHED_MUSICBRAINZ"}""",
        "appliedAtMs" to 42_000L,
        "batchId" to batchId,
    )

    /**
     * TA1 (what tested): writeBack with and without a batch id over a full row; compares all raw columns.
     *
     * TA2 (user-observable): A second accept keeps the original tags restorable and lands in the right
     *   batch in the history.
     *
     * TA3 (semantics): Local contract: a stored backup is never overwritten; an apply with no batch clears
     *   the batch id.
     */
    @Test
    fun `an apply over a row holding a backup changes only the anchor and applied columns`() = runBlocking {
        for (batchId in listOf(null, "new-batch")) {
            documents.registerFile(originalUri, File(tempFolder.root, "original-$batchId").apply { writeText("original-audio-bytes") })
            db.seedEnrichment(fullEnrichmentRow(1L))
            val before = db.rawEnrichment(1L)!!

            assertEquals(WriteBackOutcome.Success(1L, 1L), orchestrator.writeBack(request(batchId = batchId)))

            assertEquals(before + appliedColumns(batchId), db.rawEnrichment(1L))
        }
    }

    /**
     * TA1 (what tested): A multi-piece backup, then a second apply, a field revert and a re-key through
     *   writeBack; the stored bytes are compared after each.
     *
     * TA2 (user-observable): However often a song is changed or renamed, revert returns the tags the file
     *   had at first.
     *
     * TA3 (semantics): Local contract: a tag backup is immutable once captured.
     */
    @Test
    fun `the first backup stays byte for byte across a second apply, a field revert and a re-key`() = runBlocking {
        val original = payloadBytes(2 * 1024 * 1024 + 17)
        fun freshOriginal(n: Int) =
            documents.registerFile(originalUri, File(tempFolder.root, "original-step-$n").apply { writeText("original-audio-bytes") })

        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success(original)
        orchestrator.writeBack(request())
        assertArrayEquals("after the first apply", original, db.rawBackup(1L))

        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("already-enriched".toByteArray())
        freshOriginal(2)
        assertEquals(WriteBackOutcome.Success(1L, 1L), orchestrator.writeBack(request()))
        assertArrayEquals("after the second apply", original, db.rawBackup(1L))

        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())
        freshOriginal(3)
        val revert = request(appliedFieldsJson = null, appliedProvenanceJson = null).copy(
            intendedTagBlob = null,
            fieldMergeSpec = FieldMergeSpec(backupBlob = original, fieldCodes = intArrayOf(0)),
        )
        assertEquals(WriteBackOutcome.Success(1L, 1L), orchestrator.writeBack(revert))
        assertArrayEquals("after the revert", original, db.rawBackup(1L))

        reRead.result = LibraryReReadPort.ReReadResult.Found(2L)
        freshOriginal(4)
        assertEquals(WriteBackOutcome.Success(2L, 2L), orchestrator.writeBack(request()))
        assertNull(db.rawEnrichment(1L))
        assertArrayEquals("after the re-key", original, db.rawBackup(2L))
    }

    // =========================================================================
    // INV-7 fenced-format guard
    // =========================================================================

    @Test
    fun `fenced WAV mime type is refused before the lock is ever touched`() = runBlocking {
        val outcome = orchestrator.writeBack(request(mimeType = "audio/x-wav"))
        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
        assertNull(db.enrichmentDao().findBySongId(1L))
    }

    @Test
    fun `fenced DSD mime type is refused`() = runBlocking {
        val outcome = orchestrator.writeBack(request(mimeType = "audio/dsf"))
        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
    }

    @Test
    fun `P1-3 WavPack-DSD under a generic container mime is refused by compressionType`() = runBlocking {
        // The MIME alone is an ordinary, non-fenced WavPack container mime —
        // only the compressionType discriminates DSD content, mirroring
        // SongEntity.isDsd's own two-field derivation.
        val outcome = orchestrator.writeBack(
            request(mimeType = "audio/x-wavpack", compressionType = "WVDSD"),
        )
        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    @Test
    fun `WavPack-DSD generic mime with a known non-DSD compressionType is NOT fenced`() = runBlocking {
        // Sanity: ordinary WavPack-PCM with a POSITIVELY-known, non-DSD
        // compressionType must still be writable — the fence is specific to
        // the DSD 4CCs, never to WavPack as a container.
        val outcome = orchestrator.writeBack(
            request(mimeType = "audio/x-wavpack", compressionType = "PCM"),
        )
        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
    }

    @Test
    fun `data-safety hardening P2 fix - WavPack mime with a NULL compressionType is fenced, not silently treated as PCM`() = runBlocking {
        // Before the fenced-format-guard hardening fix, a null compressionType
        // on a WavPack-family mime read as "not fenced" — indistinguishable
        // from a positively-confirmed-PCM file. A stale/never-rescanned DB
        // row for a GENUINE WavPack-DSD file could carry exactly this shape
        // (null compressionType) and would have silently reached the taglib
        // write path. isWavpackCompressionTypeUnknown now refuses this case
        // — "unknown" must never be treated as "safe."
        val outcome = orchestrator.writeBack(
            request(mimeType = "audio/x-wavpack", compressionType = null),
        )
        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    @Test
    fun `data-safety hardening P2 fix - compressionType trimEnd matches SongEntity's own isDsd derivation`() = runBlocking {
        // A trailing-whitespace 4CC ("WVDSD ") must fence identically to the
        // exact "WVDSD" — SongEntity.toSong's own isDsd derivation applies
        // trimEnd() before the set-membership check; this fence must agree
        // with that derivation on the IDENTICAL string, not merely the SET.
        val outcome = orchestrator.writeBack(
            request(mimeType = "audio/x-wavpack", compressionType = "WVDSD "),
        )
        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
        assertTrue(tagWorker.capturedPfds.isEmpty())
    }

    /**
     * Rite of the Whole Fence, I4 (campaign §2, §3): revert is refused only for the policy
     * formats. A field revert of a row whose stored MIME became the wildcard MIME the folder
     * walker stores after its write (a rescan), or one of the Closed Fence twelve (refused
     * here on base), reaches the merge and lands.
     */
    @Test
    fun `Whole Fence I4 - a field revert of a row stored under an unmapped MIME is not refused`() = runBlocking {
        for ((i, mime) in listOf("audio/*", "audio/x-tta", "audio/x-matroska").withIndex()) {
            val songId = 70L + i
            tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("current".toByteArray())
            tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged".toByteArray())
            reRead.result = LibraryReReadPort.ReReadResult.Found(songId)
            // The previous iteration's swap consumed the original; register a fresh one.
            documents.registerFile(originalUri, File(tempFolder.root, "original-$i").apply { writeText("original-audio-bytes") })
            val outcome = orchestrator.writeBack(
                request(songId = songId, mimeType = mime).copy(
                    intendedTagBlob = null,
                    fieldMergeSpec = FieldMergeSpec(backupBlob = "backup".toByteArray(), fieldCodes = intArrayOf(0)),
                ),
            )
            assertEquals("$mime: a field revert must not be fenced", WriteBackOutcome.Success(songId, songId), outcome)
        }
    }

    // =========================================================================
    // Step 2 — CAPTURE failure => INV-3 forbids the write entirely
    // =========================================================================

    @Test
    fun `capture crash aborts with no backup row and original untouched`() = runBlocking {
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.WorkerCrashed

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.AbortedNoBackup, outcome)
        assertNull(db.enrichmentDao().findBySongId(1L))
        assertTrue(documents.createAndCopyCallCount == 0) // step 4 never reached
    }

    @Test
    fun `capture worker timeout also aborts with no backup`() = runBlocking {
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.WorkerTimedOut
        val outcome = orchestrator.writeBack(request())
        assertEquals(WriteBackOutcome.AbortedNoBackup, outcome)
    }

    // =========================================================================
    // Step 4 — WRITE to TEMP failure => backup stays reachable at CURRENT id
    // =========================================================================

    @Test
    fun `write failure reaps temp, leaves original untouched, backup revert-reachable at current id`() = runBlocking {
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Failed

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.AbortedWriteFailed, outcome)
        val backup = db.enrichmentDao().findBySongId(7L)
        assertNotNull("backup committed at step 3 must survive a step 4 failure", backup)
        assertNull(backup!!.appliedAtMs) // never applied — write never landed
        assertEquals(1, documents.reapedUris.size)
    }

    /**
     * Rite of the Kept Name, Gate 2 "Kept Hand" (Shape B): after `writeTag`
     * returns Success, a `false` durability [DocumentWritePort.fsync] must
     * abort the write exactly like any other step-4 failure — reap the
     * temp, leave the original untouched, never reach the witness (step 5)
     * or swap (step 6).
     */
    @Test
    fun `fsync failure after a successful tag write aborts, reaps temp, never reaches witness or swap`() = runBlocking {
        documents.failFsync = true

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.AbortedWriteFailed, outcome)
        assertEquals(1, documents.reapedUris.size)
        assertTrue(
            "swap must never be dispatched once fsync fails",
            callLog.none { it == "swap" },
        )
    }

    // =========================================================================
    // P0-B (Veritas G6·A fold, Scrutator — a Phase C failure-path defect):
    // step 3's backup-commit MERGES onto an existing row rather than
    // blind-REPLACing it. A mid-motion abort against an ALREADY-APPLIED row
    // must preserve that row's applied/batch/revert bookkeeping verbatim —
    // the file on disk is unchanged, so the row's OWN prior-applied state
    // must remain unchanged too.
    // =========================================================================

    private suspend fun seedAlreadyAppliedRow(songId: Long) {
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = songId,
                fingerprint = "stale|fingerprint|999000",
                bitDepth = 24,
                sampleRate = 96_000,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "prior-backup-bytes".toByteArray(),
                backupCapturedAtMs = 500L,
                appliedFieldsJson = """{"title":"Previously Applied"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ"}""",
                appliedAtMs = 600L,
                batchId = "prior-batch",
                lastRevertedAtMs = 700L,
            ),
        )
    }

    /**
     * AW-N3 merge-readiness remediation (P0-1, "sidecar-only art accept is
     * unrevertable") — [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.backupTagBlob]
     * is now nullable: a sidecar-carrier ART accept mints a minimal
     * anchoring row with NO text-tag backup
     * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.recordSidecarArtAppliedHistory]).
     * If that SAME song later takes its first-ever TEXT-TAG write, step 3's
     * "does a backup already exist" gate must be `existingRow?.backupTagBlob
     * != null`, NOT merely `existingRow != null` — the old gate would have
     * silently skipped capturing a backup at all for this row (an INV-3
     * breach: a real tag write landing with no backup ever committed).
     * Proves the fix: a null-backupTagBlob existing row captures a REAL
     * backup (this motion's own step-2 capture) on its first text-tag write,
     * while its pre-existing applied-overlay/batch/revert-timestamp columns
     * survive (the row is UPDATED, not replaced by a fresh one).
     *
     * TA1 (what tested): writeBack over a full row with no backup; the captured blob becomes the backup
     *   with its time, and every other column is compared raw, only anchors, applied columns and the re-read
     *   id changing.
     *
     * TA2 (user-observable): A song that first had only a folder cover accepted can have its first tag
     *   change undone.
     *
     * TA3 (semantics): Local contract: no tag write starts without a stored backup.
     */
    @Test
    fun `P0-1 - a null-backupTagBlob existing row (sidecar-only anchor) captures a real backup on its first text-tag write`() = runBlocking {
        db.seedEnrichment(fullEnrichmentRow(9L, backup = null))
        val before = db.rawEnrichment(9L)!!
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("freshly-captured-blob".toByteArray())

        val outcome = orchestrator.writeBack(request(songId = 9L))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertNotNull("a real backup must now be captured -- the row is no longer anchor-only", db.rawBackup(1L))
        assertEquals("freshly-captured-blob", String(db.rawBackup(1L)!!))
        assertEquals(42_000L, row.backupCapturedAtMs)
        // Every column, the revert and orphan times among those left alone; the row moved to the re-read id.
        assertEquals(
            before + appliedColumns(null) + mapOf(
                "songId" to 1L,
                "backupTagBlob" to "freshly-captured-blob".toByteArray().toList(),
                "backupCapturedAtMs" to 42_000L,
            ),
            db.rawEnrichment(1L),
        )
        assertNull(db.rawEnrichment(9L))
    }

    @Test
    fun `P0-B step-4 write failure against an already-applied row preserves applied,batch,revert bookkeeping`() = runBlocking {
        seedAlreadyAppliedRow(songId = 7L)
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Failed

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.AbortedWriteFailed, outcome)
        val row = db.enrichmentDao().findBySongId(7L)!!
        // Anchor-stamp columns DID update -- request()'s fresh anchor stamp
        // (16-bit), not the stale seed's 24-bit. backupTagBlob did NOT --
        // Gate 6 Phase B [P0] fold: an EXISTING row's backup is now
        // IMMUTABLE once captured, so it stays the PRIOR seed's pristine
        // bytes, never the fresh capture this motion's own step 2 took (that
        // capture is only ever committed as the backup on a FIRST-EVER
        // apply -- see TagWriteBackOrchestrator class KDoc).
        assertEquals(16, row.bitDepth)
        assertEquals("prior-backup-bytes", String(db.rawBackup(7L)!!))
        // Applied/batch/revert bookkeeping from BEFORE this motion survives
        // verbatim -- the file is unchanged, so this row's prior-applied
        // state must be too.
        assertEquals("""{"title":"Previously Applied"}""", row.appliedFieldsJson)
        assertEquals("""{"title":"FETCHED_MUSICBRAINZ"}""", row.appliedProvenanceJson)
        assertEquals(600L, row.appliedAtMs)
        assertEquals("prior-batch", row.batchId)
        assertEquals(700L, row.lastRevertedAtMs)
    }

    @Test
    fun `P0-B re-read NotFound (rebind never reached) against an already-applied row preserves bookkeeping`() = runBlocking {
        seedAlreadyAppliedRow(songId = 8L)
        reRead.result = LibraryReReadPort.ReReadResult.NotFound

        val outcome = orchestrator.writeBack(request(songId = 8L))

        assertEquals(WriteBackOutcome.WriteLandedRebindIncomplete(8L), outcome)
        val row = db.enrichmentDao().findBySongId(8L)!!
        assertEquals("""{"title":"Previously Applied"}""", row.appliedFieldsJson)
        assertEquals(600L, row.appliedAtMs)
        assertEquals("prior-batch", row.batchId)
        assertEquals(700L, row.lastRevertedAtMs)
    }

    @Test
    fun `P2-1 a successful RE-APPLY over an already-applied row lands the NEW overlay, never a stale merge of old+new`() = runBlocking {
        seedAlreadyAppliedRow(songId = 7L) // old: "Previously Applied" / "prior-batch" / appliedAtMs=600L
        reRead.result = LibraryReReadPort.ReReadResult.Found(7L)

        val outcome = orchestrator.writeBack(
            request(
                songId = 7L,
                appliedFieldsJson = """{"title":"Freshly Applied"}""",
                appliedProvenanceJson = """{"title":"FILE"}""",
                batchId = "new-batch",
            ),
        )

        assertEquals(WriteBackOutcome.Success(7L, 7L), outcome)
        val row = db.enrichmentDao().findBySongId(7L)!!
        // Step 8's named-field copy OVERRIDES what step 3's merge preserved
        // -- the final row carries the NEW request's overlay verbatim, not
        // a stale mix of the old seed's values and the new ones.
        assertEquals("""{"title":"Freshly Applied"}""", row.appliedFieldsJson)
        assertEquals("""{"title":"FILE"}""", row.appliedProvenanceJson)
        assertEquals(42_000L, row.appliedAtMs) // the clock's fresh value, not the stale 600L
        assertEquals("new-batch", row.batchId)
        // lastRevertedAtMs is untouched by an ordinary forward apply (P0-B/P1) --
        // still the seed's prior value, since this motion is not a revert.
        assertEquals(700L, row.lastRevertedAtMs)
    }

    @Test
    fun `P0 backup is immutable across a successful re-apply -- pristine original survives a second successful write`() = runBlocking {
        seedAlreadyAppliedRow(songId = 7L) // backupTagBlob = "prior-backup-bytes"
        reRead.result = LibraryReReadPort.ReReadResult.Found(7L)

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.Success(7L, 7L), outcome)
        val row = db.enrichmentDao().findBySongId(7L)!!
        assertEquals(
            "a SUCCESSFUL write against an existing row must not overwrite its pristine backup either",
            "prior-backup-bytes",
            String(db.rawBackup(7L)!!),
        )
        // Anchor stamp still updates -- immutability is scoped to
        // backupTagBlob/backupCapturedAtMs only, per class KDoc.
        assertEquals(16, row.bitDepth)
    }

    @Test
    fun `P0-B no-existing-row (first-ever apply) forward path is byte-identical to before this fold`() = runBlocking {
        // No seedAlreadyAppliedRow -- the pre-fold construction path.
        val outcome = orchestrator.writeBack(request(songId = 1L))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(42_000L, row.appliedAtMs)
        assertEquals("""{"title":"New Title"}""", row.appliedFieldsJson)
        assertNull("no prior row -- lastRevertedAtMs stays null, never fabricated", row.lastRevertedAtMs)
    }

    // =========================================================================
    // Step 5 — WITNESS (INV-4) — Unequal (genuine corruption) vs Unavailable
    // (stub/could-not-verify) are distinct outcomes [P2], both fail-closed.
    // =========================================================================

    @Test
    fun `witness Unequal (genuine corruption catch) aborts and reaps the temp`() = runBlocking {
        witness.verdict = AudioPayloadWitness.Verdict.Unequal

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.AbortedWitnessFailed, outcome)
        assertNotNull(db.enrichmentDao().findBySongId(7L))
        assertEquals(1, documents.reapedUris.size)
    }

    @Test
    fun `witness Unavailable (stub, not yet wired) is a DISTINCT outcome from a genuine failure`() = runBlocking {
        witness.verdict = AudioPayloadWitness.Verdict.Unavailable

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.WitnessUnavailable, outcome)
        assertNotNull("still revert-reachable, same fail-closed posture as a genuine failure", db.enrichmentDao().findBySongId(7L))
        assertEquals(1, documents.reapedUris.size)
    }

    // =========================================================================
    // Step 6 — SWAP orphaned (INV-11)
    // =========================================================================

    @Test
    fun `swap orphan surfaces SwapOrphaned and never reaps the sole-survivor temp`() = runBlocking {
        val orphanUri = Uri.parse("content://fake/temp/orphan")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.SwapOrphaned(orphanUri), outcome)
        assertTrue("an orphaned sole-survivor temp must NEVER be reaped", documents.reapedUris.isEmpty())
    }

    // =========================================================================
    // INV-11 durable in-flight-swap marker lifecycle (`memory/proposed/
    // campaign_rite_of_the_attested_identity.md` §6A, §7 INV-11) — recorded
    // (durably) BEFORE step 6's destructive swap; cleared on Promoted/
    // OriginalUntouched; deliberately LEFT PENDING on OrphanedNeedsRecovery
    // for SwapMarkerRecovery's own startup pass to resolve.
    // =========================================================================

    @Test
    fun `INV-11 marker recorded before swap and cleared on Promoted -- no orphan, nothing left pending`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        assertEquals("exactly one marker recorded for the one swap this motion performed", 1, pendingSwaps.recordCalls.size)
        val recorded = pendingSwaps.recordCalls.single()
        assertEquals(originalUri.toString(), recorded.documentUriKey)
        assertEquals(parentUri.toString(), recorded.parentDocumentUri)
        assertEquals("Track.flac.vmstmp", recorded.tempName)
        assertEquals("Track.flac", recorded.finalDisplayName)
        assertEquals(listOf(originalUri.toString()), pendingSwaps.clearCalls)
        assertTrue("Promoted -- no orphan, nothing left pending", pendingSwaps.markers.isEmpty())
    }

    @Test
    fun `INV-11 marker cleared on OriginalUntouched -- original never deleted, no orphan possible`() = runBlocking {
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OriginalUntouched

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.AbortedWriteFailed, outcome)
        assertEquals(1, pendingSwaps.recordCalls.size)
        assertEquals(listOf(originalUri.toString()), pendingSwaps.clearCalls)
        assertTrue(pendingSwaps.markers.isEmpty())
    }

    @Test
    fun `INV-11 marker is LEFT PENDING on OrphanedNeedsRecovery -- the temp genuinely IS the orphan`() = runBlocking {
        val orphanUri = Uri.parse("content://fake/temp/orphan")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.SwapOrphaned(orphanUri), outcome)
        assertEquals(1, pendingSwaps.recordCalls.size)
        assertTrue(
            "clearing a marker whose temp is STILL the sole survivor would re-create the exact " +
                "permanent-loss bug this whole design exists to close",
            pendingSwaps.clearCalls.isEmpty(),
        )
        assertEquals(1, pendingSwaps.markers.size)
        assertEquals(originalUri.toString(), pendingSwaps.markers.single().documentUriKey)
    }

    @Test
    fun `INV-11 marker record precedes the destructive swap call -- durability-before-delete ordering`() = runBlocking {
        // documents.swap() is the destructive call; a marker recorded AFTER
        // it would defeat the whole point (a crash in the delete-original
        // window would have nothing durable naming the in-flight swap yet).
        // FIX 5 (Veritas fold, 2026-08-03): asserts the ACTUAL call order via
        // the shared callLog, not merely that recordCalls is non-empty (which
        // would pass even if record() somehow ran AFTER swap()).
        orchestrator.writeBack(request())
        assertTrue(
            "the marker must be recorded before the swap that could orphan it",
            callLog.isNotEmpty(),
        )
        val recordIndex = callLog.indexOf("record")
        val swapIndex = callLog.indexOf("swap")
        assertTrue("both calls must have actually happened", recordIndex >= 0 && swapIndex >= 0)
        assertTrue(
            "record must be observed strictly BEFORE swap in the actual call order: $callLog",
            recordIndex < swapIndex,
        )
    }

    // =========================================================================
    // FIX 4 (Veritas fold, 2026-08-03) — record()/clear() exception posture.
    // `record()` fails CLOSED (abort before the destructive swap, never
    // proceed with no durable marker); `clear()` after a successful swap is
    // SWALLOWED (the physical write already landed; a stale marker
    // self-heals at the next SwapMarkerRecovery startup pass).
    // =========================================================================

    @Test
    fun `FIX4 -- record() throw aborts BEFORE the destructive swap, temp reaped, never propagates uncaught`() = runBlocking {
        pendingSwaps.recordShouldThrow = true

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(
            "a record() throw must fail closed exactly like any other step-4/5 abort -- never proceed to swap()",
            WriteBackOutcome.AbortedWriteFailed,
            outcome,
        )
        assertTrue(
            "swap() must NEVER be reached when the durable marker could not be persisted first",
            callLog.none { it == "swap" },
        )
        assertEquals("the temp must be reaped on this abort path, same as every other abort", 1, documents.reapedUris.size)
        // The backup row from step 3 survives -- same posture as every other
        // post-step-3 abort (AbortedWriteFailed's own class KDoc).
        assertNotNull(db.enrichmentDao().findBySongId(7L))
    }

    @Test
    fun `FIX4 -- clear() throw after a successful Promoted swap is swallowed -- writeBack still returns Success`() = runBlocking {
        pendingSwaps.clearShouldThrow = true
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request(songId = 1L))

        assertEquals(
            "the physical write already succeeded -- a clear() bookkeeping throw must never surface as a failure",
            WriteBackOutcome.Success(1L, 1L),
            outcome,
        )
        // record() still ran and durably recorded the marker (never
        // suppressed by the LATER clear() throw) -- it is the marker's own
        // clear that failed, not its creation.
        assertEquals(1, pendingSwaps.recordCalls.size)
    }

    // =========================================================================
    // Step 7 — RE-READ NotFound (INV-13): never substitute a guess
    // =========================================================================

    @Test
    fun `re-read NotFound leaves the backup anchored at the stale pre-write id, no rebind attempted`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.NotFound

        val outcome = orchestrator.writeBack(request(songId = 9L))

        assertEquals(WriteBackOutcome.WriteLandedRebindIncomplete(9L), outcome)
        val row = db.enrichmentDao().findBySongId(9L)
        assertNotNull("still revert-reachable at the stale id", row)
        assertNull("never rebound without an OBSERVED id", row!!.appliedAtMs)
    }

    // =========================================================================
    // Full success — songId UNCHANGED
    // =========================================================================

    @Test
    fun `full success with unchanged songId records the applied overlay`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request(songId = 1L))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(42_000L, row.appliedAtMs)
        assertEquals("""{"title":"New Title"}""", row.appliedFieldsJson)
        assertNotNull("backup blob must still be present after a successful write", db.rawBackup(1L))
    }

    @Test
    fun `G6 Phase A -- batchId round-trips through the forward stamp onto the applied-overlay row`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request(songId = 1L, batchId = "batch-2026-08-02-album-apply"))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals("batch-2026-08-02-album-apply", row.batchId)
    }

    @Test
    fun `G6 Phase A -- a null batchId (single-track apply) stamps null, never fabricates a group key`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request(songId = 1L, batchId = null))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        assertNull(db.enrichmentDao().findBySongId(1L)!!.batchId)
    }

    // =========================================================================
    // [P1, Juris] Veritas remediation — "concurrent cross-VM accept
    // bookkeeping race." `performMotion`'s own final bookkeeping step
    // (~:708-731) used to overwrite `appliedFieldsJson`/`appliedProvenanceJson`
    // WHOLESALE with `request.appliedFieldsJson` — computed by the CALLER
    // (EnrichmentReviewViewModel/DiscogsReviewViewModel `performAccept`) from
    // a PRE-LOCK `existingRow` read. Two independent ViewModels (AcoustID +
    // Discogs) accepting the SAME song near-simultaneously race that
    // pre-lock read: the second writer's own `request.appliedFieldsJson`
    // union never saw the first writer's field, so a wholesale overwrite
    // erased it from bookkeeping (the TAG VALUE landed fine via the
    // independent merge leg — only this JSON column regressed, making that
    // field invisible to revert + the Recent Updates count). The fix
    // re-merges `request.appliedFieldsJson`/`appliedProvenanceJson` ONE MORE
    // TIME, inside the lock, onto the FRESHLY-read `current` row.
    // =========================================================================

    @Test
    fun `P1 Juris fix -- two back-to-back writers with disjoint fields both survive in appliedFieldsJson`() = runBlocking {
        // Writer A (e.g. Discogs) — its own caller-side pre-lock merge saw
        // no prior row, so its request carries ONLY its own field.
        val outcomeA = orchestrator.writeBack(
            request(
                appliedFieldsJson = """{"label":"Warp Records"}""",
                appliedProvenanceJson = """{"label":"FETCHED_DISCOGS"}""",
                mergeAppliedJsonOntoCurrent = true,
            ),
        )
        assertEquals(WriteBackOutcome.Success(1L, 1L), outcomeA)

        // The fake's swap() promotes to a NEW content:// address (a
        // test-fixture-only address churn — production's real SAF
        // rename-in-place keeps ONE stable document URI across a swap); what
        // this test drives is the DB-bookkeeping race, not address
        // continuity, so the original address is simply re-registered as
        // still-reachable before writer B's own dispatch.
        documents.registerFile(originalUri, File(tempFolder.root, "post-writer-a-bytes").apply { writeText("post-writer-a") })

        // Writer B (e.g. AcoustID) — its OWN caller-side pre-lock
        // `existingRow` read predates writer A's in-lock write above (the
        // race this fix closes): its request carries ONLY its own field,
        // never a union with writer A's "label".
        val outcomeB = orchestrator.writeBack(
            request(
                appliedFieldsJson = """{"album":"Geogaddi"}""",
                appliedProvenanceJson = """{"album":"FETCHED_MUSICBRAINZ"}""",
                mergeAppliedJsonOntoCurrent = true,
            ),
        )
        assertEquals(WriteBackOutcome.Success(1L, 1L), outcomeB)

        val row = db.enrichmentDao().findBySongId(1L)!!
        val fields = org.json.JSONObject(row.appliedFieldsJson!!)
        assertEquals(
            "writer A's field must SURVIVE writer B's write -- the pre-fix wholesale overwrite erased it here",
            "Warp Records",
            fields.getString("label"),
        )
        assertEquals("writer B's own field must also land", "Geogaddi", fields.getString("album"))
        val provenance = org.json.JSONObject(row.appliedProvenanceJson!!)
        assertEquals("FETCHED_DISCOGS", provenance.getString("label"))
        assertEquals("FETCHED_MUSICBRAINZ", provenance.getString("album"))
    }

    @Test
    fun `P1 Juris fix -- single writer (first-ever apply) is byte-identical to the pre-fix result`() = runBlocking {
        // The ordinary, non-racing case this fix must leave untouched: no
        // prior APPLIED overlay, one writer, one merge -- `current` itself
        // is NOT null at the bookkeeping step (the backup-capture step
        // earlier in this SAME performMotion call already created the row),
        // but `current.appliedFieldsJson` IS null there (mergeAppliedJson's
        // own null-existing branch), so the re-merge is a documented no-op
        // reconstruction of the exact same JSON `request.appliedFieldsJson`
        // already carried.
        val outcome = orchestrator.writeBack(request(songId = 1L, mergeAppliedJsonOntoCurrent = true))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        val row = db.enrichmentDao().findBySongId(1L)!!
        assertEquals(
            "single-writer byte-identical result -- same JSON string the pre-fix wholesale assignment would have stored",
            """{"title":"New Title"}""",
            row.appliedFieldsJson,
        )
        assertEquals("""{"title":"FETCHED_MUSICBRAINZ"}""", row.appliedProvenanceJson)
    }

    @Test
    fun `P1 Juris fix -- single writer RE-APPLY (existing row) is byte-identical to the pre-fix result`() = runBlocking {
        // A second, non-racing apply from the SAME source against a row that
        // already carries an applied overlay -- exercises the non-null
        // `current.appliedFieldsJson` re-merge branch under ordinary
        // sequential use (no concurrent second source).
        seedAlreadyAppliedRow(songId = 7L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(7L)

        val outcome = orchestrator.writeBack(
            request(
                songId = 7L,
                appliedFieldsJson = """{"title":"New Title"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ"}""",
                mergeAppliedJsonOntoCurrent = true,
            ),
        )

        assertEquals(WriteBackOutcome.Success(7L, 7L), outcome)
        val row = db.enrichmentDao().findBySongId(7L)!!
        assertEquals(
            "re-applying the SAME source's own already-merged JSON onto its own prior row must reconstruct byte-identically",
            """{"title":"New Title"}""",
            row.appliedFieldsJson,
        )
    }

    // =========================================================================
    // Full success — songId CHANGES: INV-9 leg 2 + loudness overlay re-anchor
    // =========================================================================

    @Test
    fun `full success with a re-keyed songId rebinds both enrichment and loudness rows`() = runBlocking {
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 3L,
                fingerprint = "a song|an artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 40_000_000L,
                integratedLufs = -18.0,
                truePeakDbtp = -1.0,
                measuredAtMs = 1_000L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        assertEquals(WriteBackOutcome.Success(4L, 4L), outcome)
        // Enrichment row re-keyed 3 -> 4, applied overlay recorded at the new id.
        assertNull(db.enrichmentDao().findBySongId(3L))
        val moved = db.enrichmentDao().findBySongId(4L)!!
        assertEquals(4L, moved.songId)
        assertEquals(42_000L, moved.appliedAtMs)
        // Loudness row re-keyed too, in the SAME motion — no orphaned LUFS.
        assertNull(db.loudnessMeasurementDao().findBySongId(3L))
        assertNotNull(db.loudnessMeasurementDao().findBySongId(4L))
    }

    // NOTE (Rite of the Rooted Sidecar, 2026-08-06): the two tests that
    // previously lived here ("full success with a re-keyed songId ALSO
    // rebinds a sidecar art backup row" / "an unrelated sidecar backup at
    // the destination id does not block enrichment loudness rebind")
    // exercised TagWriteBackOrchestrator.rebind's own sidecar re-anchor
    // leg. That leg is DELETED — sidecar_art_backup is now keyed by the
    // sidecar's own stable folder location, never `songId`, so there is
    // nothing left to re-anchor here. Folder-key lookup coverage (INV-RS-1/
    // INV-RS-2/INV-RS-3) now lives in SidecarArtWritePortTest.

    @Test
    fun `rebind collision at the destination is skipped, never throws, stale row stays revert-reachable`() = runBlocking {
        // A concurrent writer already produced a fresh enrichment row at the
        // destination id before this motion's own step 8 runs.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 4L,
                fingerprint = "concurrent|writer|999000",
                bitDepth = 24,
                sampleRate = 96_000,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "concurrent-fresh".toByteArray(),
                backupCapturedAtMs = 5L,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        // Collision guard skipped the reanchor — the motion still reports
        // Success, but at the STALE id (3L), which is where the applied
        // overlay actually landed; the destination's concurrent row is
        // never disturbed.
        assertEquals(WriteBackOutcome.Success(songId = 3L, songRowId = 4L), outcome)
        assertNotNull(db.enrichmentDao().findBySongId(3L))
        assertEquals(
            "concurrent-fresh",
            String(db.rawBackup(4L)!!),
        )
    }

    // -- Test Attestation (Doctrine/test_attestation_charter.md) --
    // TA1: a write whose rebind stays at the old id because the destination holds an enrichment row
    //   reports the re-read's id as `songRowId` (4) beside the id the overlay stayed at (3). Fails on
    //   the code before the change: the outcome had no songRowId, so it did not compile, and an accept
    //   that stamped by the outcome's songId stamped the wrong row.
    // TA2: a song whose file was re-keyed by its own write is marked reviewed under the id it now
    //   lives at, so it does not reappear in the review queue.
    // TA3: no governing-document law applies; the property is that the outcome names both the
    //   overlay's id and the song row's id.
    @Test
    fun `a rebind that stays at the old id still reports the re-read song row id`() = runBlocking {
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 4L,
                fingerprint = "concurrent|writer|999000",
                bitDepth = 24,
                sampleRate = 96_000,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "concurrent-fresh".toByteArray(),
                backupCapturedAtMs = 5L,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L)) as WriteBackOutcome.Success

        assertEquals("the overlay stayed at the old id", 3L, outcome.songId)
        assertEquals("the song row is the re-read's id", 4L, outcome.songRowId)
    }

    // =========================================================================
    // P1-1 (Veritas Phase C fold, Logis + Scrutator convergent) — the
    // enrichment and loudness re-anchors must COUPLE: either BOTH move or
    // BOTH stay. Both sibling-collision-only directions are exercised.
    // =========================================================================

    @Test
    fun `P1-1 enrichment destination collides, loudness destination free -- BOTH stay coupled`() = runBlocking {
        // Concurrent writer's own fresh row already occupies the enrichment
        // destination; the loudness destination (4L) is entirely free.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 4L,
                fingerprint = "concurrent|writer|999000",
                bitDepth = 24,
                sampleRate = 96_000,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "concurrent-fresh-enrichment".toByteArray(),
                backupCapturedAtMs = 5L,
            ),
        )
        db.loudnessMeasurementDao().upsert(loudnessRow(songId = 3L, integratedLufs = -18.0))
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        // Coupled skip: BOTH stay at the pre-write id, even though loudness's
        // OWN destination was free — the prior (defective) shape would have
        // moved loudness alone here, diverging from enrichment.
        assertEquals(WriteBackOutcome.Success(songId = 3L, songRowId = 4L), outcome)
        assertNotNull(db.enrichmentDao().findBySongId(3L))
        assertEquals(
            "concurrent-fresh-enrichment",
            String(db.rawBackup(4L)!!),
        )
        assertNotNull("loudness must stay coupled with enrichment, not move alone", db.loudnessMeasurementDao().findBySongId(3L))
        assertNull(db.loudnessMeasurementDao().findBySongId(4L))
    }

    @Test
    fun `P1-1 loudness destination collides, enrichment destination free -- BOTH stay coupled, concurrent measurement never clobbered`() = runBlocking {
        // The MIRROR case: enrichment's own destination is free, but a
        // concurrent writer's fresh LUFS measurement already occupies the
        // loudness destination (4L). remapOne's own guard would never
        // clobber it directly, but the PRIOR (defective) shape would still
        // have moved enrichment alone — this test's real assertion is BOTH
        // the coupling (enrichment stays too) AND the non-clobber.
        db.loudnessMeasurementDao().upsert(loudnessRow(songId = 3L, integratedLufs = -18.0))
        db.loudnessMeasurementDao().upsert(loudnessRow(songId = 4L, integratedLufs = -9.0)) // concurrent fresh
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        assertEquals(WriteBackOutcome.Success(songId = 3L, songRowId = 4L), outcome)
        assertNotNull("enrichment must stay coupled with loudness, not move alone", db.enrichmentDao().findBySongId(3L))
        assertNull(db.enrichmentDao().findBySongId(4L))
        assertNotNull(db.loudnessMeasurementDao().findBySongId(3L))
        assertEquals(
            "the concurrent writer's fresh measurement at the destination must never be clobbered",
            -9.0,
            db.loudnessMeasurementDao().findBySongId(4L)!!.integratedLufs,
            0.0001,
        )
    }

    @Test
    fun `P1 no loudness row at the old id -- an unrelated stale loudness row at the destination must NOT strand enrichment`() = runBlocking {
        // Deterministic (no concurrency needed): this song was never
        // LUFS-scanned (no loudness row at the OLD id at all), enrichment's
        // own destination is free, but an UNRELATED stale loudness row
        // happens to already occupy newSongId. The over-corrected gate
        // treated that as a sibling-table collision and skipped BOTH
        // re-anchors even though there was nothing of THIS song's to move
        // in loudness — falsely stranding enrichment at the stale id.
        db.loudnessMeasurementDao().upsert(loudnessRow(songId = 4L, integratedLufs = -9.0)) // unrelated, pre-existing
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        // Enrichment MUST move — a loudness collision for a song with no
        // loudness row to move at all is not this song's collision.
        assertEquals(WriteBackOutcome.Success(4L, 4L), outcome)
        assertNull(db.enrichmentDao().findBySongId(3L))
        val moved = db.enrichmentDao().findBySongId(4L)!!
        assertEquals(4L, moved.songId)
        assertEquals(42_000L, moved.appliedAtMs)
        // The unrelated stale loudness row at the destination is untouched —
        // never clobbered, never re-anchored (nothing named it to move).
        assertEquals(
            -9.0,
            db.loudnessMeasurementDao().findBySongId(4L)!!.integratedLufs,
            0.0001,
        )
    }

    private fun loudnessRow(songId: Long, integratedLufs: Double) = LoudnessMeasurementEntity(
        songId = songId,
        fingerprint = "a song|an artist|180000",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        integratedLufs = integratedLufs,
        truePeakDbtp = -1.0,
        measuredAtMs = 1_000L,
        provenance = LoudnessProvenance.SCANNED,
    )

    // =========================================================================
    // Fd custody: the fake mirrors TagWorkerClient's own unconditional close
    // (jni.fd5) — proves the orchestrator never double-closes or retains a
    // copy of a pfd it has handed off.
    // =========================================================================

    @Test
    fun `orchestrator hands off exactly one pfd per tagworker call, never retaining a copy`() = runBlocking {
        orchestrator.writeBack(request())
        assertEquals(1, tagWorker.capturedPfds.size)
        assertEquals(1, tagWorker.writtenBlobs.size)
        assertEquals("intended-tag-blob", String(tagWorker.writtenBlobs.single()))
    }

    // =========================================================================
    // [P1-a] fold (Gate 6 Phase B Concillium, 2026-08-03) — fieldMergeSpec:
    // writeBack computes the write payload itself, against its OWN step-2
    // capture, closing the capture-TOCTOU window a caller-side second capture
    // used to leave open. FieldRevertOrchestratorTest exercises the full
    // caller-side flow; these tests prove writeBack's OWN contract in
    // isolation.
    // =========================================================================

    @Test
    fun `fieldMergeSpec present -- writeBack merges its OWN capture against the spec's backup, dispatches the merged blob`() = runBlocking {
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("writeBack-own-capture".toByteArray())
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("writeBack-merged-output".toByteArray())
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(
            request().copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = "spec-backup-blob".toByteArray(),
                    fieldCodes = intArrayOf(1, 7),
                ),
            ),
        )

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        assertEquals(1, tagWorker.mergeCalls.size)
        val (mergeCurrent, mergeBackup, mergeCodes) = tagWorker.mergeCalls.single()
        assertEquals("writeBack's OWN step-2 capture, not a caller-supplied blob", "writeBack-own-capture", String(mergeCurrent))
        assertEquals("spec-backup-blob", String(mergeBackup))
        assertEquals(listOf(1, 7), mergeCodes.toList())
        assertEquals(
            "the MERGED blob must be what gets written, never the (absent) intendedTagBlob",
            "writeBack-merged-output",
            String(tagWorker.writtenBlobs.single()),
        )
    }

    @Test
    fun `fieldMergeSpec present and merge fails -- AbortedFieldMergeFailed, backup-commit and write both skipped`() = runBlocking {
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Failed

        val outcome = orchestrator.writeBack(
            request(songId = 55L).copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(backupBlob = "backup".toByteArray(), fieldCodes = intArrayOf(0)),
            ),
        )

        assertEquals(WriteBackOutcome.AbortedFieldMergeFailed, outcome)
        assertNull("step 3 must never run -- no Room row written", db.enrichmentDao().findBySongId(55L))
        assertTrue("step 4 must never run -- no write dispatched", tagWorker.writtenBlobs.isEmpty())
        assertTrue("step 4 must never run -- no temp created", documents.createAndCopyCallCount == 0)
    }

    @Test
    fun `writeBack throws on a construction bug -- neither intendedTagBlob nor fieldMergeSpec supplied`() {
        val malformed = request().copy(intendedTagBlob = null, fieldMergeSpec = null)
        var threw = false
        try {
            runBlocking { orchestrator.writeBack(malformed) }
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("a caller supplying neither must fail loudly, not silently no-op", threw)
    }

    // =========================================================================
    // Rite of the Abiding Ledger — G1 "Anchor-stamp integrity" (prove, don't
    // assume). `memory/proposed/campaign_rite_of_the_abiding_ledger.md` §4
    // G1. [EnrichmentAnchorReconciler] (G2) can only ever self-heal a
    // SETTLED row across a re-key if that row's stored `fingerprint` reflects
    // the POST-write (applied) title/artist/duration, not the ORIGINAL
    // pre-write tags -- if it stamped the original, every settled row would
    // silently drop-not-match at reconcile (a no-op "recovery" that passes
    // superficial tests but never actually re-anchors anything, the exact
    // RG-1 failure mode the campaign's own G1 note warns against). This test
    // drives the REAL orchestrator (not a narrower unit) because the stamp
    // is computed inline at step 3, `performMotion` is private, and this
    // suite already carries the full fake rig -- the cheapest seam that
    // still proves the actual production code path, per the campaign
    // brief's own "narrowest seam that still proves the invariant" guidance.
    // =========================================================================

    @Test
    fun `G1 - a settled row's stored fingerprint reflects the APPLIED title,artist,duration, never a stale or original value`() = runBlocking {
        // Seed an EXISTING row whose anchor stamp names completely different
        // (pre-write / stale) identity -- if step 3 merely carried this
        // forward (or re-derived from some "original tags" source) rather
        // than re-stamping from request.title/artist/durationMs, the
        // post-write fingerprint would still read this stale value.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 11L,
                fingerprint = "stale original title|stale original artist|999000",
                bitDepth = 24,
                sampleRate = 96_000,
                mimeType = "audio/flac",
                fileSize = 1L,
                backupTagBlob = "prior-backup-bytes".toByteArray(),
                backupCapturedAtMs = 500L,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(11L)

        // request()'s own fixed identity: title="A Song", artist="An Artist",
        // durationMs=180_000L -- the values TagWriteBackOrchestrator's step 3
        // must stamp from (fingerprintOf's own contract: lowercased/trimmed,
        // duration rounded down to the nearest 30ms bucket -- see
        // Fingerprinter.kt). Expressed as a literal here (rather than calling
        // the `internal` fingerprintOf from this test source set) mirrors
        // LoudnessAnchorReconcilerTest's own house idiom of hand-deriving the
        // expected fingerprint string.
        val expectedAppliedFingerprint = "a song|an artist|180000"
        val outcome = orchestrator.writeBack(
            request(
                songId = 11L,
                appliedFieldsJson = """{"title":"A Song"}""",
                appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ"}""",
            ),
        )

        assertEquals(WriteBackOutcome.Success(11L, 11L), outcome)
        val row = db.enrichmentDao().findBySongId(11L)!!
        assertEquals(
            "the settled row's stored anchor must reflect the APPLIED (request) " +
                "title/artist/duration -- TagWriteBackOrchestrator.kt's own step-3 " +
                "stamp -- never the stale pre-write anchor this row started with",
            expectedAppliedFingerprint,
            row.fingerprint,
        )
        assertTrue(
            "sanity: the post-write fingerprint must actually have CHANGED from the seeded stale one",
            row.fingerprint != "stale original title|stale original artist|999000",
        )
    }

    @Test
    fun `writeBack throws on a construction bug -- BOTH intendedTagBlob and fieldMergeSpec supplied (Logis P1, true XOR)`() {
        // The original require() was `a != null || b != null` -- an OR that
        // only rejects both-null and silently ACCEPTS both-non-null,
        // contradicting the class's own "exactly one, enforced at entry"
        // contract (step 2.5 would then silently prefer fieldMergeSpec and
        // discard the caller's intendedTagBlob with no signal). Fixed to a
        // genuine XOR -- this is the missing half of that fix's coverage,
        // mirroring the "neither supplied" test immediately above.
        val malformed = request().copy(
            intendedTagBlob = "both-supplied-blob".toByteArray(),
            fieldMergeSpec = FieldMergeSpec(backupBlob = "backup".toByteArray(), fieldCodes = intArrayOf(0)),
        )
        var threw = false
        try {
            runBlocking { orchestrator.writeBack(malformed) }
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("a caller supplying BOTH must fail loudly, not silently prefer one", threw)
    }

    // =========================================================================
    // Rite of the Abiding Ledger — G2 Veritas [P0] fix. `memory/proposed/
    // campaign_rite_of_the_abiding_ledger.md` §7 INV-AL-2.
    // [rebind] itself never clears [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.orphanedSinceMs]
    // — it only re-keys `songId` (see [reanchorGuarded]'s own KDoc). A row
    // that carried a stale orphan clock into a `writeBack`-driven re-key
    // stays clocked at the OBSERVED post-write id until a LATER
    // [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]
    // pass clears it — proven end-to-end against the real orchestrator +
    // real reconciler + real Room here, not a narrower unit.
    // =========================================================================

    @Test
    fun `G2 -- a stale orphan clock survives a writeBack re-key untouched, then is cleared by the NEXT reconcile pass`() = runBlocking {
        // Seed a row already carrying a stale orphan clock from some earlier
        // (unrelated) orphan episode -- e.g. this song was transiently
        // absent from a prior scan before this write ever ran.
        db.seedEnrichment(
            com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity(
                songId = 3L,
                fingerprint = "a song|an artist|180000",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 40_000_000L,
                backupTagBlob = "pristine-backup".toByteArray(),
                backupCapturedAtMs = 500L,
                orphanedSinceMs = 1_000L,
            ),
        )
        reRead.result = LibraryReReadPort.ReReadResult.Found(4L)

        val outcome = orchestrator.writeBack(request(songId = 3L))

        assertEquals(WriteBackOutcome.Success(4L, 4L), outcome)
        val rebound = db.enrichmentDao().findBySongId(4L)!!
        assertEquals(
            "rebind()/reanchorGuarded only re-key songId -- the stale clock survives " +
                "the writeBack motion itself, untouched, until a reconciler pass clears it",
            1_000L,
            rebound.orphanedSinceMs,
        )

        // A live song must actually exist at songId=4 for the reconciler's
        // live-set read to see this row as currently-live (the fake
        // LibraryReReadPort used above never touches the real `songs` table).
        db.songDao().upsert(
            listOf(
                com.voxmachinaaudio.player.data.db.SongEntity(
                    id = 4L,
                    title = "A Song",
                    artist = "An Artist",
                    album = "Album",
                    albumId = 1L,
                    durationMs = 180_000L,
                    uri = "content://song/4",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "loc/4",
                    fileName = "track4.flac",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 44_100,
                    mimeType = "audio/flac",
                    fileSize = 40_000_000L,
                ),
            ),
        )
        val reconciler = com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler(
            scanGeneration = kotlinx.coroutines.flow.MutableStateFlow(0L),
            songDao = db.songDao(),
            enrichmentDao = db.enrichmentDao(),
        )
        reconciler.runReconcile()

        assertNull(
            "a reconcile pass over the live post-rebind row must clear the stale clock -- " +
                "EnrichmentDao.clearOrphanedSinceForLiveRows, Veritas Gate 2 [P0] fix",
            db.enrichmentDao().findBySongId(4L)!!.orphanedSinceMs,
        )
    }

    // =========================================================================
    // Rite of the Concordant Ledger, Gate 1 — [U6] staleness marker. G1
    // Veritas remediation (Logis P0/P1 folds). `memory/proposed/
    // campaign_rite_of_the_concordant_ledger.md` §6 G1, §7 [U6] resolution.
    //
    // Full path-level proof: a REAL writeBack() motion bumps
    // SongEntity.enrichmentWriteBackGeneration on BOTH ReReadResult outcomes
    // (Found AND NotFound/WriteLandedRebindIncomplete — the exact branch the
    // earlier "only inside rebind()" build silently missed), and a Discogs
    // PendingDiscogsEnrichmentDao row that was terminal BEFORE the write is
    // correctly detected as stale AFTER it, and re-admission clears that
    // staleness.
    // =========================================================================

    private suspend fun seedSong(songId: Long, generation: Long = 0L) {
        db.songDao().upsert(
            listOf(
                com.voxmachinaaudio.player.data.db.SongEntity(
                    id = songId,
                    title = "A Song",
                    artist = "An Artist",
                    album = "Album",
                    albumId = 1L,
                    durationMs = 180_000L,
                    uri = "content://song/$songId",
                    albumArtUri = null,
                    embeddedArtPath = null,
                    artResolved = false,
                    canonicalLocation = "loc/$songId",
                    fileName = "track$songId.flac",
                    dateAdded = 0L,
                    bitDepth = 16,
                    sampleRate = 44_100,
                    mimeType = "audio/flac",
                    fileSize = 40_000_000L,
                    enrichmentWriteBackGeneration = generation,
                ),
            ),
        )
    }

    private suspend fun seedTerminalDiscogsRow(songId: Long, admittedAtGeneration: Long) {
        db.pendingDiscogsEnrichmentDao().upsert(
            com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity(
                songId = songId,
                stage = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage.DONE,
                attemptCount = 0,
                lastAttemptAtMs = null,
                failureReason = null,
                createdAtMs = 0L,
                updatedAtMs = 0L,
                admittedAtGeneration = admittedAtGeneration,
            ),
        )
    }

    @Test
    fun `U6 - a real writeBack Success (ReReadResult Found) bumps enrichmentWriteBackGeneration`() = runBlocking {
        seedSong(songId = 5L, generation = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(5L)

        val outcome = orchestrator.writeBack(request(songId = 5L))

        assertEquals(WriteBackOutcome.Success(5L, 5L), outcome)
        assertEquals(
            "a landed write via the ordinary Found/rebind() path must bump the generation",
            1L,
            db.songDao().findSongById(5L)!!.enrichmentWriteBackGeneration,
        )
    }

    @Test
    fun `U6 - a real writeBack WriteLandedRebindIncomplete (ReReadResult NotFound) STILL bumps enrichmentWriteBackGeneration`() = runBlocking {
        // The load-bearing regression case (Logis P1): the write landed on
        // disk (step 6's atomic swap succeeded) but the post-swap MediaStore
        // re-read came back empty — rebind() is never reached at all. The
        // marker must still move.
        seedSong(songId = 6L, generation = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.NotFound

        val outcome = orchestrator.writeBack(request(songId = 6L))

        assertEquals(WriteBackOutcome.WriteLandedRebindIncomplete(6L), outcome)
        assertEquals(
            "a landed write whose re-read fails must STILL bump the generation — " +
                "this is exactly the branch the pre-fix build silently missed",
            1L,
            db.songDao().findSongById(6L)!!.enrichmentWriteBackGeneration,
        )
    }

    @Test
    fun `U6 - a terminal Discogs row goes stale after a real writeBack landing, and re-admission clears it`() = runBlocking {
        seedSong(songId = 7L, generation = 0L)
        seedTerminalDiscogsRow(songId = 7L, admittedAtGeneration = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(7L)

        // Before the write: the terminal row's admittedAtGeneration (0)
        // matches the song's live generation (0) — not stale.
        assertTrue(db.pendingDiscogsEnrichmentDao().findStaleTerminalRows().isEmpty())

        val outcome = orchestrator.writeBack(request(songId = 7L))
        assertEquals(WriteBackOutcome.Success(7L, 7L), outcome)

        // After the write: the song's live generation moved to 1 — the
        // terminal row now reads as stale.
        val stale = db.pendingDiscogsEnrichmentDao().findStaleTerminalRows()
        assertEquals(1, stale.size)
        assertEquals(7L, stale[0].songId)

        // Re-admission clears the staleness — CL-INV-5's own fixed point.
        db.pendingDiscogsEnrichmentDao().recordReAdmission(songId = 7L, currentGeneration = 1L, updatedAtMs = 99_000L)
        val found = db.pendingDiscogsEnrichmentDao().findBySongId(7L)!!
        assertEquals(com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage.SEARCH, found.stage)
        assertEquals(1L, found.admittedAtGeneration)
        assertTrue(db.pendingDiscogsEnrichmentDao().findStaleTerminalRows().isEmpty())
    }

    @Test
    fun `U6 - a terminal Discogs row goes stale after a WriteLandedRebindIncomplete landing too`() = runBlocking {
        // Proves the DAO-level consequence of the NotFound-path bump above —
        // the whole point of moving the bump off the rebind()-only path.
        seedSong(songId = 10L, generation = 0L)
        seedTerminalDiscogsRow(songId = 10L, admittedAtGeneration = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.NotFound

        val outcome = orchestrator.writeBack(request(songId = 10L))
        assertEquals(WriteBackOutcome.WriteLandedRebindIncomplete(10L), outcome)

        val stale = db.pendingDiscogsEnrichmentDao().findStaleTerminalRows()
        assertEquals(1, stale.size)
        assertEquals(10L, stale[0].songId)
    }

    @Test
    fun `U6 - a real writeBack SwapOrphaned STILL bumps enrichmentWriteBackGeneration`() = runBlocking {
        // The THIRD landed-adjacent outcome (Logis P1, delta re-audit) — the
        // original document is already deleted on this branch (the orphan
        // condition itself proves the destructive half of the swap
        // committed), so staleness is exactly as real as the Found/NotFound
        // outcomes, even though this branch returns before step 7's re-read
        // (and therefore before rebind()) ever runs.
        seedSong(songId = 11L, generation = 0L)
        val orphanUri = Uri.parse("content://fake/temp/orphan-11")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = orchestrator.writeBack(request(songId = 11L))

        assertEquals(WriteBackOutcome.SwapOrphaned(orphanUri), outcome)
        assertEquals(
            "a landed-but-orphaned write must STILL bump the generation — the branch " +
                "the delta re-audit found missing entirely",
            1L,
            db.songDao().findSongById(11L)!!.enrichmentWriteBackGeneration,
        )
    }

    @Test
    fun `U6 - a terminal Discogs row goes stale after a SwapOrphaned landing too`() = runBlocking {
        seedSong(songId = 12L, generation = 0L)
        seedTerminalDiscogsRow(songId = 12L, admittedAtGeneration = 0L)
        val orphanUri = Uri.parse("content://fake/temp/orphan-12")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = orchestrator.writeBack(request(songId = 12L))
        assertEquals(WriteBackOutcome.SwapOrphaned(orphanUri), outcome)

        val stale = db.pendingDiscogsEnrichmentDao().findStaleTerminalRows()
        assertEquals(1, stale.size)
        assertEquals(12L, stale[0].songId)
    }

    @Test
    fun `U6 - each of the three landed outcomes bumps EXACTLY ONCE, never a double-bump`() = runBlocking {
        // FakeDocumentWritePort's own (non-overridden) `swap()` mutates its
        // internal file map -- it REMOVES the originalUri entry on a real
        // (non-overridden) Promoted swap, so a SECOND `writeBack` call
        // reusing the SAME shared `originalUri` would find no source file
        // to copy. Re-registering a fresh original-bytes file before each
        // of this test's three sequential calls mirrors setUp()'s own
        // initial registration -- each call gets a genuine "document still
        // exists" starting state, exactly as three SEPARATE real motions
        // (three different songs' own files) would.
        fun reregisterOriginal(label: String) {
            documents.registerFile(
                originalUri,
                File(tempFolder.root, "original-bytes-$label").apply { writeText("original-audio-bytes") },
            )
        }

        // Found path.
        reregisterOriginal("13")
        seedSong(songId = 13L, generation = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.Found(13L)
        orchestrator.writeBack(request(songId = 13L))
        assertEquals(1L, db.songDao().findSongById(13L)!!.enrichmentWriteBackGeneration)

        // NotFound path — fresh song, fresh documents fake state not needed
        // beyond the re-registration above (documents/pendingSwaps are
        // shared across this test's three calls, but each call targets a
        // DIFFERENT songId, so there is no risk of one call's swap state
        // leaking into another's generation count).
        reregisterOriginal("14")
        seedSong(songId = 14L, generation = 0L)
        reRead.result = LibraryReReadPort.ReReadResult.NotFound
        orchestrator.writeBack(request(songId = 14L))
        assertEquals(1L, db.songDao().findSongById(14L)!!.enrichmentWriteBackGeneration)

        // SwapOrphaned path.
        reregisterOriginal("15")
        seedSong(songId = 15L, generation = 0L)
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(
            Uri.parse("content://fake/temp/orphan-15"),
        )
        orchestrator.writeBack(request(songId = 15L))
        assertEquals(1L, db.songDao().findSongById(15L)!!.enrichmentWriteBackGeneration)
    }

    // =========================================================================
    // Rite of the Concordant Ledger, Gate 2 — CL-INV-7 (shared backup, one row
    // per song) + field-selective revert reuse (Logis P0 REQUIRED test). `memory/
    // proposed/campaign_rite_of_the_concordant_ledger.md` §6 G2, §3 CL-INV-7.
    //
    // AcoustID-apply -> Discogs-apply (a DISJOINT field) -> revert-AcoustID-only
    // -> Discogs' own field must SURVIVE. Proves two things at once: (1) both
    // sources write through the SAME EnrichmentEntity row (CL-INV-7 — no
    // parallel backup table; both writes below hit db.enrichmentDao().findBySongId
    // at the SAME songId), and (2) FieldRevertOrchestrator's EXISTING
    // field-selective revert (no new revert code this campaign) prunes ONLY the
    // reverted field's own applied-bookkeeping key, never the sibling source's.
    // =========================================================================

    @Test
    fun `CL-INV-7 - AcoustID-apply then Discogs-apply (disjoint field) then revert-AcoustID-only leaves Discogs field intact`() = runBlocking {
        val songId = 20L
        seedSong(songId, generation = 0L)
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("original-bytes".toByteArray())
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged-output".toByteArray())
        reRead.result = LibraryReReadPort.ReReadResult.Found(songId)

        fun reregisterOriginal(label: String) {
            documents.registerFile(
                originalUri,
                File(tempFolder.root, "shared-backup-bytes-$label").apply { writeText("original-audio-bytes") },
            )
        }

        val fieldRevertOrchestrator = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator(
            db.enrichmentDao(),
            db.songDao(),
            orchestrator,
        )

        // --- AcoustID-style apply: ALBUM only ---
        reregisterOriginal("acoustid")
        val acoustIdFields = mapOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ALBUM to "AcoustID Album")
        val acoustIdOutcome = orchestrator.writeBack(
            request(songId = songId).copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = "acoustid-donor".toByteArray(),
                    fieldCodes = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codesOf(acoustIdFields.keys),
                ),
                appliedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(acoustIdFields),
                appliedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                    acoustIdFields.keys,
                    com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_MUSICBRAINZ,
                ),
            ),
        )
        assertEquals(WriteBackOutcome.Success(songId, songId), acoustIdOutcome)

        // --- Discogs-style apply: ALBUM_ARTIST only (DISJOINT field) ---
        // Mirrors DiscogsReviewViewModel.performAccept's own "merge onto the
        // row's EXISTING applied JSON" shape — read-then-merge, never a blind
        // replace (the SAME mergeAppliedJson helper that class calls).
        reregisterOriginal("discogs")
        val discogsFields = mapOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ALBUM_ARTIST to "Discogs Album Artist")
        val existingRow = db.enrichmentDao().findBySongId(songId)
        val mergedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedFieldsJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(discogsFields),
        )
        val mergedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedProvenanceJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                discogsFields.keys,
                com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_DISCOGS,
            ),
        )
        val discogsOutcome = orchestrator.writeBack(
            request(songId = songId).copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = "discogs-donor".toByteArray(),
                    fieldCodes = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codesOf(discogsFields.keys),
                ),
                appliedFieldsJson = mergedFieldsJson,
                appliedProvenanceJson = mergedProvenanceJson,
            ),
        )
        assertEquals(WriteBackOutcome.Success(songId, songId), discogsOutcome)

        // CL-INV-7 — ONE shared row, both sources' fields present on it.
        val afterBothApplies = org.json.JSONObject(db.enrichmentDao().findBySongId(songId)!!.appliedFieldsJson!!)
        assertTrue("AcoustID's field must be present before any revert", afterBothApplies.has("album"))
        assertTrue("Discogs' field must be present before any revert", afterBothApplies.has("album_artist"))

        // --- Revert AcoustID's field ONLY, via the EXISTING field-selective
        // revert orchestrator — no new revert code for this campaign. ---
        // FieldRevertOrchestrator.revertFields takes its documentUri as a
        // caller-derived, non-optional parameter (Rite of the Settled Ledger,
        // defect B) — this test passes the SAME `content://song/$songId`
        // shape as `song.uri` (document-shaped, so it would derive to itself
        // anyway) rather than `originalUri`, since seedSong's own SongEntity
        // carries that uri, a DIFFERENT one from `originalUri`; it needs its
        // own registration for the fake to resolve it.
        reregisterOriginal("revert")
        documents.registerFile(
            Uri.parse("content://song/$songId"),
            File(tempFolder.root, "shared-backup-bytes-revert-songuri").apply { writeText("original-audio-bytes") },
        )
        // Settled Ledger G2 [P2] dedup fold — revertFields no longer re-reads
        // the SongEntity itself; this suite's own row (seedSong's own shape)
        // is threaded straight through, same as production's caller does.
        val revertOutcome = fieldRevertOrchestrator.revertFields(
            songId,
            setOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ALBUM),
            parentUri,
            Uri.parse("content://song/$songId"),
            db.songDao().findSongById(songId)!!,
        )
        assertTrue(
            "the field-selective revert must succeed",
            revertOutcome is com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOutcome.Reverted,
        )

        val afterRevert = db.enrichmentDao().findBySongId(songId)!!
        val fieldsAfterRevert = org.json.JSONObject(afterRevert.appliedFieldsJson!!)
        assertFalse("AcoustID's own field must be PRUNED from applied bookkeeping", fieldsAfterRevert.has("album"))
        assertTrue(
            "Discogs' DISJOINT field must SURVIVE the AcoustID-only revert — the shared-backup " +
                "(CL-INV-7) + field-selective-revert-reuse proof this test exists for",
            fieldsAfterRevert.has("album_artist"),
        )
        assertEquals("Discogs Album Artist", fieldsAfterRevert.getString("album_artist"))

        val provenanceAfterRevert = org.json.JSONObject(afterRevert.appliedProvenanceJson!!)
        assertFalse("AcoustID's own provenance entry must also be pruned", provenanceAfterRevert.has("album"))
        assertEquals(
            "Discogs' own provenance badge must survive untouched",
            com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_DISCOGS.name,
            provenanceAfterRevert.getString("album_artist"),
        )

        // Exactly ONE EnrichmentEntity row for this song throughout — never a
        // parallel Discogs backup table (CL-INV-7's own "never a parallel
        // backup table" instruction). backupTagBlob is write-once and must
        // still be the FIRST-EVER capture (this method's own class KDoc,
        // "Backup is IMMUTABLE once captured") — unchanged by either the
        // Discogs apply or the AcoustID-only revert.
        assertEquals("original-bytes", String(db.rawBackup(songId)!!))
    }

    // =========================================================================
    // Regent Ruling 1 ("write ALL the distinctive Discogs fields") — the SAME
    // cross-source-revert proof above, but against one of the newly-widened
    // Discogs-exclusive fields (LABEL) rather than ALBUM_ARTIST, per the
    // Regent's own explicit example: "AcoustID writes ALBUM, Discogs writes
    // LABEL, revert-AcoustID leaves LABEL intact." Proves the six-field
    // widening in EnrichmentField / FieldRevertCodes / the native
    // FieldKeyTable rides the EXISTING field-selective-revert + shared-row
    // machinery with no special-casing for the new fields.
    // =========================================================================

    @Test
    fun `Regent Ruling 1 - AcoustID-apply ALBUM then Discogs-apply LABEL then revert-AcoustID-only leaves LABEL intact`() = runBlocking {
        val songId = 21L
        seedSong(songId, generation = 0L)
        tagWorker.captureResult = TagWorkerClient.CaptureOutcome.Success("original-bytes".toByteArray())
        tagWorker.mergeResult = TagWorkerClient.MergeOutcome.Success("merged-output".toByteArray())
        reRead.result = LibraryReReadPort.ReReadResult.Found(songId)

        fun reregisterOriginal(label: String) {
            documents.registerFile(
                originalUri,
                File(tempFolder.root, "shared-backup-bytes-ruling1-$label").apply { writeText("original-audio-bytes") },
            )
        }

        val fieldRevertOrchestrator = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator(
            db.enrichmentDao(),
            db.songDao(),
            orchestrator,
        )

        // --- AcoustID-style apply: ALBUM only ---
        reregisterOriginal("acoustid")
        val acoustIdFields = mapOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ALBUM to "AcoustID Album")
        val acoustIdOutcome = orchestrator.writeBack(
            request(songId = songId).copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = "acoustid-donor".toByteArray(),
                    fieldCodes = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codesOf(acoustIdFields.keys),
                ),
                appliedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(acoustIdFields),
                appliedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                    acoustIdFields.keys,
                    com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_MUSICBRAINZ,
                ),
            ),
        )
        assertEquals(WriteBackOutcome.Success(songId, songId), acoustIdOutcome)

        // --- Discogs-style apply: LABEL only (a Regent-Ruling-1 new, Discogs-
        // exclusive-in-practice field, disjoint from ALBUM) ---
        reregisterOriginal("discogs")
        val discogsFields = mapOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.LABEL to "Warp Records")
        val existingRow = db.enrichmentDao().findBySongId(songId)
        val mergedFieldsJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedFieldsJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson(discogsFields),
        )
        val mergedProvenanceJson = com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson(
            existingRow?.appliedProvenanceJson,
            com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson(
                discogsFields.keys,
                com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_DISCOGS,
            ),
        )
        val discogsOutcome = orchestrator.writeBack(
            request(songId = songId).copy(
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = "discogs-donor".toByteArray(),
                    fieldCodes = com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes.codesOf(discogsFields.keys),
                ),
                appliedFieldsJson = mergedFieldsJson,
                appliedProvenanceJson = mergedProvenanceJson,
            ),
        )
        assertEquals(WriteBackOutcome.Success(songId, songId), discogsOutcome)

        // CL-INV-7 — ONE shared row, both sources' fields present on it.
        val afterBothApplies = org.json.JSONObject(db.enrichmentDao().findBySongId(songId)!!.appliedFieldsJson!!)
        assertTrue("AcoustID's field must be present before any revert", afterBothApplies.has("album"))
        assertTrue("Discogs' LABEL field must be present before any revert", afterBothApplies.has("label"))

        // --- Revert AcoustID's field ONLY. ---
        reregisterOriginal("revert")
        documents.registerFile(
            Uri.parse("content://song/$songId"),
            File(tempFolder.root, "shared-backup-bytes-ruling1-revert-songuri").apply { writeText("original-audio-bytes") },
        )
        // Settled Ledger G2 [P2] dedup fold — revertFields no longer re-reads
        // the SongEntity itself; this suite's own row is threaded straight
        // through, same as production's caller does.
        val revertOutcome = fieldRevertOrchestrator.revertFields(
            songId,
            setOf(com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField.ALBUM),
            parentUri,
            Uri.parse("content://song/$songId"),
            db.songDao().findSongById(songId)!!,
        )
        assertTrue(
            "the field-selective revert must succeed",
            revertOutcome is com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOutcome.Reverted,
        )

        val afterRevert = db.enrichmentDao().findBySongId(songId)!!
        val fieldsAfterRevert = org.json.JSONObject(afterRevert.appliedFieldsJson!!)
        assertFalse("AcoustID's own field must be PRUNED from applied bookkeeping", fieldsAfterRevert.has("album"))
        assertTrue(
            "Discogs' DISJOINT LABEL field must SURVIVE the AcoustID-only revert — the new " +
                "Regent-Ruling-1 field rides the EXISTING shared-backup + field-selective-revert " +
                "machinery with no special-casing",
            fieldsAfterRevert.has("label"),
        )
        assertEquals("Warp Records", fieldsAfterRevert.getString("label"))

        val provenanceAfterRevert = org.json.JSONObject(afterRevert.appliedProvenanceJson!!)
        assertFalse("AcoustID's own provenance entry must also be pruned", provenanceAfterRevert.has("album"))
        assertEquals(
            "Discogs' own provenance badge must survive untouched",
            com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance.FETCHED_DISCOGS.name,
            provenanceAfterRevert.getString("label"),
        )

        // Exactly ONE EnrichmentEntity row for this song throughout — never a
        // parallel Discogs backup table (CL-INV-7).
        assertEquals("original-bytes", String(db.rawBackup(songId)!!))
    }

    // =========================================================================
    // Rite of the Renewed Ikon, Gate G1 (post-write art re-bake), Veritas [P0]
    // relocation fold — the hook used to live in the two accept-path VMs and
    // missed both revert orchestrators (Law XXVII whole-rite violation). Now
    // lives at THIS orchestrator's own writeBack() tail, so it covers every
    // one of the four sealed callers (EnrichmentReviewViewModel.performAccept,
    // DiscogsReviewViewModel's own accept dispatch, RevertOrchestrator,
    // FieldRevertOrchestrator) by construction — this suite only needs to
    // prove the ORCHESTRATOR's own fire/no-fire contract once.
    // =========================================================================

    @Test
    fun `G1 relocation -- resolveArtAfterWrite fires exactly once on a landed Success outcome`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)

        val outcome = orchestrator.writeBack(request(songId = 1L))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        assertEquals(1, artResolvePort.callCount)
    }

    @Test
    fun `GV-16 pin -- resolveArtAfterWrite re-arms after a back-cover-only-changed write, via the SAME unconditional re-resolve every landed write already gets`() = runBlocking {
        // Rite of the Graven Verso, Gate B (campaign §15 Gate B pins, item 8:
        // "confirm resolveArtAfterWrite re-arms/re-resolves after a
        // back-cover-changed write"). This orchestrator's own writeBack()
        // has NO notion of "front" vs "back" at all — WriteBackRequest carries
        // one opaque intendedTagBlob, and the post-write re-bake (constructor
        // artResolvePort KDoc) fires unconditionally off the LANDED-WRITE
        // outcome, never off which bytes changed inside that blob. So the
        // "instant on next open" claim GV-16/GV-7 rest on is structurally
        // satisfied by the SAME mechanism the `Success` test above already
        // proves — this test pins that satisfaction explicitly for a payload
        // standing in for a GV-16 coherent-pair encode (front unchanged +
        // newly-embedded back), rather than leaving it merely implied.
        reRead.result = LibraryReReadPort.ReReadResult.Found(1L)
        val backCoverPairBlob = "donor-blob-pair-front-unchanged-back-newly-embedded".toByteArray()

        val outcome = orchestrator.writeBack(request(songId = 1L, intendedTagBlob = backCoverPairBlob))

        assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
        assertEquals(
            "a back-cover-only-changed write must re-arm the same way every other landed write does",
            1,
            artResolvePort.callCount,
        )
    }

    @Test
    fun `G1 relocation -- resolveArtAfterWrite fires exactly once on WriteLandedRebindIncomplete (re-read NotFound)`() = runBlocking {
        reRead.result = LibraryReReadPort.ReReadResult.NotFound

        val outcome = orchestrator.writeBack(request(songId = 9L))

        assertEquals(WriteBackOutcome.WriteLandedRebindIncomplete(9L), outcome)
        assertEquals(1, artResolvePort.callCount)
    }

    @Test
    fun `G1 relocation -- resolveArtAfterWrite fires exactly once on SwapOrphaned`() = runBlocking {
        val orphanUri = Uri.parse("content://fake/temp/orphan")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = orchestrator.writeBack(request())

        assertEquals(WriteBackOutcome.SwapOrphaned(orphanUri), outcome)
        assertEquals(1, artResolvePort.callCount)
    }

    @Test
    fun `G1 relocation -- resolveArtAfterWrite does NOT fire on a non-landed abort outcome`() = runBlocking {
        tagWorker.writeResult = TagWorkerClient.WriteOutcome.Failed

        val outcome = orchestrator.writeBack(request(songId = 7L))

        assertEquals(WriteBackOutcome.AbortedWriteFailed, outcome)
        assertEquals(
            "a non-landed abort must never trigger the art re-bake -- nothing physically changed on disk",
            0,
            artResolvePort.callCount,
        )
    }

    @Test
    fun `G1 relocation -- resolveArtAfterWrite does NOT fire on the fenced-format entry guard (before the lock is ever touched)`() = runBlocking {
        val outcome = orchestrator.writeBack(request(mimeType = "audio/x-wav"))

        assertEquals(WriteBackOutcome.AbortedFencedFormat, outcome)
        assertEquals(0, artResolvePort.callCount)
    }

    // =========================================================================
    // Motion thread and cancellation
    // =========================================================================

    /**
     * TA1: Installs a single-thread dispatcher named "fake-main" as Main, calls `writeBack`
     * (orchestrator built WITHOUT a dispatcher argument, so the default) from a
     * `withContext(Dispatchers.Main)` caller, and asserts every fake port call of the motion
     * (capture, createAndCopy, writeTag, fsync, swap) ran on a thread other than the caller's
     * and not the "fake-main" thread. Pre-change the motion ran inline on the caller thread,
     * so the thread assertion fails.
     *
     * TA2: Accepting a tag edit never freezes the screen: the file copy, tag write, fsync and
     * swap are blocking I/O and must not run on the UI thread.
     *
     * TA3: Preserves `threading_charter.md` tc.Th2 (off-main-thread admission: I/O must not
     * block the main thread).
     */
    @Test
    fun `the tag motion runs off the caller thread under the default dispatcher`() {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "fake-main") }
        try {
            Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
            var callerThread: Thread? = null
            val outcome = runBlocking {
                withContext(Dispatchers.Main) {
                    callerThread = Thread.currentThread()
                    orchestrator.writeBack(request())
                }
            }

            assertEquals(WriteBackOutcome.Success(1L, 1L), outcome)
            assertEquals("fake-main", callerThread!!.name)
            val motionThreads = tagWorker.callThreads + documents.callThreads
            assertEquals("capture+write and createAndCopy+fsync+swap must all be observed", 5, motionThreads.size)
            for (t in motionThreads) {
                assertTrue("motion step ran on the caller (main) thread: ${t.name}", t !== callerThread)
                assertTrue("motion step ran on the main-named thread", t.name != "fake-main")
            }
        } finally {
            mainExecutor.shutdownNow()
        }
    }

    /** Runs `writeBack` in a launched job; [arm] wires the cancellation point and receives that job. */
    private fun runCancelledWriteBack(arm: (Job) -> Unit) = runBlocking {
        val job = launch { orchestrator.writeBack(request()) }
        arm(job)
        job.join()
        assertTrue("the motion's job must end cancelled", job.isCancelled)
    }

    private fun assertTempReapedExactlyOnceAndOriginalIntact() {
        assertEquals("the temp must be reaped exactly once", 1, documents.reapedUris.size)
        assertTrue(documents.reapedUris.single().toString().startsWith("content://fake/temp/"))
        assertTrue(
            "no temp may be left behind",
            documents.liveUris().none { it.startsWith("content://fake/temp/") },
        )
        assertTrue("the original document is untouched", originalUri.toString() in documents.liveUris())
        assertTrue("swap must never have run", callLog.none { it == "swap" })
    }

    /**
     * TA1: Cancels the saving job from inside `writeTag` (temp created and open, tag write in
     * flight) and asserts the temp is reaped exactly once, the original is still present, and
     * no swap happened. Pre-change nothing reaps on cancel, so the reap count is 0.
     *
     * TA2: Backing out of a save mid-write leaves no stray temp copy in the user's music folder.
     *
     * TA3: No governing-document law applies; the property held is that a save cancelled before
     * the swap leaves no temp file behind.
     */
    @Test
    fun `cancel during the tag write reaps the temp exactly once`() {
        runCancelledWriteBack { job ->
            tagWorker.onWriteTag = { job.cancel(); yield() }
        }
        assertTempReapedExactlyOnceAndOriginalIntact()
        assertTrue("no swap marker may have been recorded", pendingSwaps.recordCalls.isEmpty())
    }

    /**
     * TA1: Cancels the job inside the durability fsync (a non-suspending step) so the
     * cancellation is observed at the next suspension point, the witness; asserts one reap and
     * no swap. Pre-change the reap count is 0.
     *
     * TA2: Backing out right after the bytes are written leaves no stray temp copy.
     *
     * TA3: No governing-document law applies; the property held is that a save cancelled before
     * the swap leaves no temp file behind.
     */
    @Test
    fun `cancel during the fsync window reaps the temp exactly once`() {
        runCancelledWriteBack { job ->
            documents.onFsync = { job.cancel() }
            witness.onVerify = { yield() }
        }
        assertTempReapedExactlyOnceAndOriginalIntact()
        assertTrue("no swap marker may have been recorded", pendingSwaps.recordCalls.isEmpty())
    }

    /**
     * TA1: Cancels the job inside the audio-payload witness (after fsync, before the marker and
     * swap) and asserts one reap and no swap. Pre-change the reap count is 0.
     *
     * TA2: Backing out while the saved copy is being verified leaves no stray temp copy and the
     * original file is unchanged.
     *
     * TA3: No governing-document law applies; the property held is that a save cancelled before
     * the swap leaves no temp file behind.
     */
    @Test
    fun `cancel during the witness reaps the temp exactly once`() {
        runCancelledWriteBack { job ->
            witness.onVerify = { job.cancel(); yield() }
        }
        assertTempReapedExactlyOnceAndOriginalIntact()
        assertTrue("no swap marker may have been recorded", pendingSwaps.recordCalls.isEmpty())
    }

    /**
     * TA1: Cancels the job inside the durable marker record, the first step of the guarded swap,
     * and asserts the temp is reaped exactly once, swap is never called, the original is intact
     * and no temp is left. Pre-change nothing reaps on cancel, so the reap count is 0.
     *
     * TA2: Backing out of a save at the swap boundary leaves no stray temp copy and the original
     * song is unchanged.
     *
     * TA3: No governing-document law applies; the property held is that a save cancelled before
     * the swap runs leaves no temp file behind.
     */
    @Test
    fun `cancel inside the marker record reaps the temp exactly once and never swaps`() {
        runCancelledWriteBack { job ->
            pendingSwaps.onRecord = { job.cancel(); yield() }
        }
        assertTempReapedExactlyOnceAndOriginalIntact()
    }

    /**
     * TA1: Cancels the job inside the marker clear that follows a Promoted swap (the temp has
     * already been renamed into the listener's file) and asserts the temp URI is never reaped and
     * the promoted document is still present. A guard against a blanket reap-on-cancel: this
     * passes on pre-change code too (which never reaps) and fails if the reap is not gated on
     * the swap having begun.
     *
     * TA2: Cancelling just after a save lands never deletes the song the listener just saved.
     *
     * TA3: No governing-document law applies; the property held is that nothing is deleted once
     * the swap has begun.
     */
    @Test
    fun `cancel inside the marker clear after a promoted swap never reaps the document`() {
        runCancelledWriteBack { job ->
            pendingSwaps.onClear = { job.cancel(); yield() }
        }
        assertTrue("swap ran", callLog.contains("swap"))
        assertTrue("the clear was reached", callLog.contains("clear"))
        assertTrue("nothing may be reaped after the swap began", documents.reapedUris.isEmpty())
        assertTrue(
            "the promoted document must survive",
            documents.liveUris().any { it.startsWith("content://fake/swapped/") },
        )
    }
}

// =============================================================================
// Fakes — this project carries no mocking framework (verified against
// app/build.gradle.kts before choosing this shape; see TagWorkerPort's own
// KDoc).
// =============================================================================

private class FakeTagWorkerPort(
    var captureResult: TagWorkerClient.CaptureOutcome = TagWorkerClient.CaptureOutcome.Success("backup-blob".toByteArray()),
    var writeResult: TagWorkerClient.WriteOutcome = TagWorkerClient.WriteOutcome.Success,
    // Gate 6 Phase B [P1-a] fold (Concillium 2026-08-03): TagWriteBackOrchestrator
    // itself now calls mergeTagBlobs (when WriteBackRequest.fieldMergeSpec is
    // present) — this fake must actually support it, not stub it out. Default
    // Failed preserves every EXISTING test's behavior unchanged (none of them
    // set fieldMergeSpec, so mergeTagBlobs is never invoked at all for them).
    var mergeResult: TagWorkerClient.MergeOutcome = TagWorkerClient.MergeOutcome.Failed,
) : TagWorkerPort {
    val capturedPfds = mutableListOf<ParcelFileDescriptor>()
    val writtenBlobs = mutableListOf<ByteArray>()
    val mergeCalls = mutableListOf<Triple<ByteArray, ByteArray, IntArray>>()

    /** Threads each port call ran on, in call order (read only after the motion has finished). */
    val callThreads = mutableListOf<Thread>()

    /** Runs inside [writeTag] before it returns; a throw here is a cancellation landing at that step. */
    var onWriteTag: (suspend () -> Unit)? = null

    override suspend fun captureCompleteTag(pfd: ParcelFileDescriptor): TagWorkerClient.CaptureOutcome {
        callThreads += Thread.currentThread()
        capturedPfds += pfd
        runCatching { pfd.close() } // mirrors TagWorkerClient's own unconditional close (jni.fd5)
        return captureResult
    }

    override suspend fun writeTag(pfd: ParcelFileDescriptor, blob: ByteArray): TagWorkerClient.WriteOutcome {
        callThreads += Thread.currentThread()
        writtenBlobs += blob
        runCatching { pfd.close() }
        onWriteTag?.invoke()
        return writeResult
    }

    override suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
    ): TagWorkerClient.MergeOutcome {
        mergeCalls += Triple(currentBlob, backupBlob, fieldCodes)
        return mergeResult
    }
}

private class FakeDocumentWritePort(
    private val tempDir: File,
    /** FIX 5 (Veritas fold, 2026-08-03) — shared ordered call-log; see
     *  [TagWriteBackOrchestratorTest.callLog]'s own KDoc. Defaults to a
     *  fresh, unshared list for any construction site that does not care
     *  about cross-fake ordering. */
    private val callLog: MutableList<String> = mutableListOf(),
) : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    var failCreateAndCopy = false
    var failOpenForWrite = false
    var failFsync = false
    var swapOutcomeOverride: DocumentWritePort.SwapOutcome? = null
    val reapedUris = mutableListOf<Uri>()
    var createAndCopyCallCount = 0
    private var counter = 0

    /** Threads each port call ran on, in call order (read only after the motion has finished). */
    val callThreads = mutableListOf<Thread>()

    /** Runs inside [fsync]; used to cancel the motion's job at that step. */
    var onFsync: (() -> Unit)? = null

    /** Every document URI currently present, as strings. */
    fun liveUris(): Set<String> = files.keys.toSet()

    fun registerFile(uri: Uri, file: File) {
        files[uri.toString()] = file
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? {
        callThreads += Thread.currentThread()
        createAndCopyCallCount++
        if (failCreateAndCopy) return null
        val original = files[originalUri.toString()] ?: return null
        val tempFile = File(tempDir, "${originalDisplayName}${SafDocumentWritePort.TEMP_SUFFIX}-${counter++}")
        original.copyTo(tempFile, overwrite = true)
        val tempUri = Uri.parse("content://fake/temp/${tempFile.name}")
        files[tempUri.toString()] = tempFile
        return DocumentWritePort.TempDocument(tempUri, originalDisplayName + SafDocumentWritePort.TEMP_SUFFIX)
    }

    // AW-N2 addition (SidecarArtWritePort's own primitive) -- unused by this
    // suite, which exercises the tag-write path only.
    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? = null

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? {
        if (failOpenForWrite) return null
        return files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_WRITE) }
    }

    override fun reap(tempUri: Uri): Boolean {
        reapedUris += tempUri
        return files.remove(tempUri.toString()) != null
    }

    // Gate 2 "Kept Hand" (Shape B) — durability fsync for the tag-mutation
    // leg, called by TagWriteBackOrchestrator's step 4 after a Success write.
    override fun fsync(uri: Uri): Boolean {
        callLog += "fsync"
        callThreads += Thread.currentThread()
        onFsync?.invoke()
        return !failFsync
    }

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        callLog += "swap"
        callThreads += Thread.currentThread()
        swapOutcomeOverride?.let { return it }
        val tempFile = files[tempUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        files.remove(originalUri.toString())
        files.remove(tempUri.toString())
        val newUri = Uri.parse("content://fake/swapped/${tempFile.name}")
        files[newUri.toString()] = tempFile
        return DocumentWritePort.SwapOutcome.Promoted(newUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())

    // Unused by this suite -- SwapMarkerRecoveryTest exercises documentNamed
    // against SafDocumentWritePort's real listChildren-backed implementation.
    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}

/** In-memory fake -- exact-mirror of [PendingSwapStore]'s record/clear/all
 *  contract, without a real DataStore round-trip, so this suite's marker-
 *  lifecycle tests can assert directly against a plain list. [PendingSwapStore]
 *  itself is covered by its own JSON-round-trip test suite
 *  ([PendingSwapStoreTest]). */
private class FakePendingSwapStore(
    /** FIX 5 (Veritas fold, 2026-08-03) — shared ordered call-log; see
     *  [TagWriteBackOrchestratorTest.callLog]'s own KDoc. Defaults to a
     *  fresh, unshared list for any construction site that does not care
     *  about cross-fake ordering. */
    private val callLog: MutableList<String> = mutableListOf(),
) : PendingSwapStorePort {
    val markers = mutableListOf<PendingSwapMarker>()
    val recordCalls = mutableListOf<PendingSwapMarker>()
    val clearCalls = mutableListOf<String>()

    /** FIX 4 (Veritas fold, 2026-08-03) test hooks — a `record()`/`clear()`
     *  throw must be handled by [TagWriteBackOrchestrator] itself (fail
     *  closed on `record()`, swallow on `clear()`), never propagate
     *  uncaught. */
    var recordShouldThrow = false
    var clearShouldThrow = false

    /** Runs inside [clear]; a throw here is a cancellation landing in the marker clear. */
    var onClear: (suspend () -> Unit)? = null

    /** Runs inside [record]; a cancel here lands at the start of the guarded swap. */
    var onRecord: (suspend () -> Unit)? = null

    override suspend fun record(marker: PendingSwapMarker) {
        callLog += "record"
        onRecord?.invoke()
        if (recordShouldThrow) throw IllegalStateException("simulated PendingSwapStore.record() failure")
        recordCalls += marker
        markers.removeAll { it.documentUriKey == marker.documentUriKey }
        markers += marker
    }

    override suspend fun clear(documentUriKey: String) {
        callLog += "clear"
        onClear?.invoke()
        if (clearShouldThrow) throw IllegalStateException("simulated PendingSwapStore.clear() failure")
        clearCalls += documentUriKey
        markers.removeAll { it.documentUriKey == documentUriKey }
    }

    override suspend fun all(): List<PendingSwapMarker> = markers.toList()
}

private class FakeAudioPayloadWitness(
    var verdict: AudioPayloadWitness.Verdict = AudioPayloadWitness.Verdict.Equal,
) : AudioPayloadWitness {
    /** Runs inside [verify]; a throw (or a `yield` after a cancel) here is a cancellation landing at the witness. */
    var onVerify: (suspend () -> Unit)? = null

    override suspend fun checksumOf(documentUri: Uri): String? =
        if (verdict == AudioPayloadWitness.Verdict.Unavailable) null else "checksum"

    override suspend fun verify(originalUri: Uri, tempUri: Uri): AudioPayloadWitness.Verdict {
        onVerify?.invoke()
        return verdict
    }
}

private class FakeLibraryReReadPort(var result: LibraryReReadPort.ReReadResult) : LibraryReReadPort {
    override suspend fun reReadAfterSwap(swappedDocumentUri: Uri): LibraryReReadPort.ReReadResult = result
}

/** Recording fake for [ArtResolvePort] — Veritas [P0] remediation (Rite of the
 *  Renewed Ikon, Gate G1 relocation). Counts [resolveArtAfterWrite] calls so
 *  the orchestrator-level test below can assert the hook fires exactly once
 *  per landed outcome and never on a non-landed one. */
private class FakeArtResolvePort : ArtResolvePort {
    var callCount = 0
        private set

    override suspend fun resolveArtAfterWrite() {
        callCount++
    }
}
