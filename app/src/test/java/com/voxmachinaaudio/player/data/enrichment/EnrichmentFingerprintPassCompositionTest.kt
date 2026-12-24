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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.audio.assay.LowBandScanSeries
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.data.loudness.measurementRowFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Composition integration test for [EnrichmentFingerprintPass.run] — the G2
 * FIXUP conforming this build to the Antecessor verdict it always owed
 * (`memory/proposed/vision_rite_of_the_attested_identity.md` §9 caveat 2;
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G2, §7
 * INV-14).
 *
 * **Mirrors [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerCompositionTest]'s
 * own precedent exactly** — real in-memory Room database (`SongDao`,
 * `PendingEnrichmentDao`, `LoudnessMeasurementDao`), a REAL
 * [LoudnessDecodeBroker] instance, a scripted [LoudnessMeasurementDecoder]
 * test double (the established "override [LoudnessMeasurementDecoder.measure]"
 * seam). [EnrichmentFingerprintPass] is a plain top-level `object`
 * needing nothing from `CoroutineWorker` — no WorkManager test infrastructure
 * required (house precedent: no Mockito/MockK/`work-testing` dependency).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
// Rite of the Unstranded Witness, Gate 1 — Robolectric's default LEGACY
// SQLite shadow (com.almworks.sqlite4java) bundles an ancient SQLite (~3.7)
// that predates the `INSERT ... ON CONFLICT DO UPDATE` upsert clause (SQLite
// 3.24.0+) — Gate 1's own hand-written recordFingerprintAndAdvance/
// recordFingerprintFailureAndAdvance statements need it. NATIVE mode runs
// against Robolectric's real-SQLite shim (matched to the @Config sdk level),
// the SAME modern dialect production devices (minSdk 29 = SQLite 3.28+)
// already run — LEGACY mode cannot parse this suite's real-Room queries.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class EnrichmentFingerprintPassCompositionTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun song(id: Long, mimeType: String? = "audio/flac"): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = mimeType,
        fileSize = 40_000_000L,
        compressionType = null,
    )

    private fun admittedInputs(): ScanGovernor.ScanGovernorInputs = ScanGovernor.ScanGovernorInputs(
        isCharging = true,
        batteryLevelPercent = 90,
        isPowerSaveMode = false,
        coreCount = 8,
        isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery = null,
        sessionActive = false,
        assayInFlight = false,
        isInteractive = false,
    )

    /** Same shape as [com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerCompositionTest]'s
     *  own `scriptedDecoderFactory` — drives `fingerprintTap` through a
     *  minimal onStart/onEnd so [EnrichmentFingerprintTapWiring]'s post-decode
     *  `tap.fingerprint` read is exercised, mirroring
     *  [EnrichmentFingerprintTapWiringTest]'s own `FakeDecoder`. */
    private fun scriptedDecoderFactory(
        succeeds: (Long) -> Boolean = { true },
        onDecodeAttempt: ((songId: Long) -> Unit)? = null,
        lowBand: LowBandScanSeries.LowBandScalars? = null,
    ): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String,
                displayName: String,
                requestMimeType: String?,
                producerPriority: Int,
                requestCompressionType: String?,
                durationMs: Long,
                onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val songId = uriString.substringAfterLast("/").toLong()
                onDecodeAttempt?.invoke(songId)
                return if (succeeds(songId)) {
                    fingerprintTap?.onStart(44_100, 2)
                    fingerprintTap?.onEnd()
                    Result(integratedLufs = -18.0, truePeakDbtp = -1.0, lowBand = lowBand)
                } else {
                    null
                }
            }
        }
    }

    @Test
    fun `run fingerprints every un-queued candidate and admits the tap (INV-14 on)`() = runBlocking {
        val ids = (1L..3L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                onDecodeAttempt = { id -> decodeAttempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 10,
        )

        assertEquals(3, result.processedCount)
        assertFalse(result.workRemaining)
        for (id in ids) {
            assertEquals("songId=$id must be decoded exactly once", 1, decodeAttempts[id]?.get())
            val row = db.pendingEnrichmentDao().findBySongId(id)
            assertTrue("admission must ensure-queue a row", row != null)
        }
    }

    // =========================================================================
    // Rite of the Elected Ground, G1 P0 remediation (Scrutator) — Path A's
    // real worker entrypoint. FingerprintCandidateDaoTest already proves the
    // SQL `NOT EXISTS` clause in isolation; this proves the SAME exclusion
    // holds through the assembled [EnrichmentFingerprintPass.run] pass
    // (candidate selection -> decode -> tap) — the coverage a DAO-only test
    // cannot give.
    // =========================================================================

    @Test
    fun `an excluded-folder candidate never reaches the batch or the decoder — Path A end to end`() = runBlocking {
        val excludedId = 1L
        val inScopeId = 2L
        db.songDao().upsert(
            listOf(
                song(excludedId).copy(canonicalLocation = "/storage/x/Private/track1"),
                song(inScopeId).copy(canonicalLocation = "/storage/x/Music/track2"),
            ),
        )
        db.excludedFingerprintFolderDao().exclude(
            com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity(
                folderPath = "/storage/x/Private",
            ),
        )

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            excludedFingerprintFolderDao = db.excludedFingerprintFolderDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                onDecodeAttempt = { id -> decodeAttempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 10,
        )

        assertEquals(
            "only the in-scope song is a candidate at all — the SQL pre-filter already excludes it",
            1,
            result.processedCount,
        )
        assertTrue(
            "songId=$excludedId under the excluded folder must never even be decoded",
            (decodeAttempts[excludedId]?.get() ?: 0) == 0,
        )
        assertEquals(1, decodeAttempts[inScopeId]?.get())
        assertTrue(
            "songId=$excludedId must never gain a pending_enrichment row",
            db.pendingEnrichmentDao().findBySongId(excludedId) == null,
        )
        assertTrue(
            "songId=$inScopeId must be fingerprinted normally",
            db.pendingEnrichmentDao().findBySongId(inScopeId) != null,
        )
    }

    @Test
    fun `an already-loudness-measured song is STILL fingerprinted — the divergence this fixup closes`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "f",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1_000L,
                integratedLufs = -20.0,
                truePeakDbtp = -2.0,
                measuredAtMs = 1_000L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        var decoded = false
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { decoded = true }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertTrue(
            "a BACKFILL/QUEUE_SCAN cache-first query would have skipped this song entirely — " +
                "ENRICHMENT_FINGERPRINT's own work list is keyed on pending_enrichment coverage, never loudness",
            decoded,
        )
        assertEquals(1, result.processedCount)
        assertEquals(
            "the pre-existing loudness measurement must NEVER be overwritten (loudness-iff-absent)",
            -20.0,
            db.loudnessMeasurementDao().findBySongId(1L)!!.integratedLufs,
            0.0,
        )
        assertEquals(1_000L, db.loudnessMeasurementDao().findBySongId(1L)!!.measuredAtMs)
    }

    @Test
    fun `an un-measured song receives the loudness bonus from the same decode`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertTrue("a song with no prior loudness measurement gets the free bonus", row != null)
        assertEquals(-18.0, row!!.integratedLufs, 0.0)
        assertEquals(LoudnessProvenance.SCANNED, row.provenance)
    }

    // =========================================================================
    // Rite of the Single Decode: the bonus row carries the same decode's low-band scalars, so the low-band lane
    // (LOW_BAND_SCALARS_ABSENT_PREDICATE) never decodes the file a second time for them.
    // =========================================================================

    /** Every field set, binary-exact, each distinct; corner 50 Hz and rate 44.1 kHz make every predicate clause live. */
    private val decodedLowBand = LowBandScanSeries.LowBandScalars(
        lowBandLevelDb = -6.5, cornerHz = 50.0, lowPeakDbtp = -9.25, sourceEnvelopePeakDbtp = -14.75,
        shelfLowCross = 0.75, shelfLowPower = 0.625, shelfLoudnessCross = 0.375, shelfLoudnessPower = 0.25,
        emptyBand40Db = -9.5, emptyBand50Db = -10.5, emptyBand63Db = -11.5, emptyBand80Db = -12.5,
        synthBand40Db = -15.5, synthBand50Db = -16.5, synthBand63Db = -17.5, synthBand80Db = -18.5,
        shapingPeakDbtp = 2.5, bandReferenceDb = -20.25, shapingLoudnessCross = 0.125,
        shapingShelfLoudnessCross = 0.0625, shapingLoudnessPower = 0.03125,
        upperPeakDbtp = -12.25, upperLoudnessCross = 0.875, upperShelfLoudnessCross = -0.0625,
        upperShapingLoudnessCross = -0.03125, upperLoudnessPower = 0.4375, scanSampleRateHz = 44_100,
    )

    private suspend fun runWithLowBand(lowBand: LowBandScanSeries.LowBandScalars?) {
        EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(lowBand = lowBand),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )
    }

    @Test
    fun `the bonus row carries the decode result's low-band scalars, every field`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        runWithLowBand(decodedLowBand)

        val row = db.loudnessMeasurementDao().findBySongId(1L)!!
        val b = decodedLowBand
        assertEquals(b.lowPeakDbtp, row.lowPeakDbtp)
        assertEquals(b.shapingPeakDbtp, row.shapingPeakDbtp)
        assertEquals(b.cornerHz, row.lowCornerHz)
        assertEquals(b.shelfLoudnessCross, row.shelfLoudnessCross)
        assertEquals(b.shapingLoudnessPower, row.shapingLoudnessPower)
        assertEquals(b.sourceEnvelopePeakDbtp, row.sourceEnvelopePeakDbtp)
        assertEquals(b.scanSampleRateHz, row.scanSampleRateHz)
        assertEquals(b.upperPeakDbtp, row.upperPeakDbtp)
        assertEquals(
            "every column equals the one row-builder's mapping of the same result",
            measurementRowFor(
                song = db.songDao().findSongById(1L)!!,
                integratedLufs = -18.0,
                truePeakDbtp = -1.0,
                provenance = LoudnessProvenance.SCANNED,
                lowBand = b,
                nowMs = row.measuredAtMs,
            ),
            row,
        )
    }

    @Test
    fun `the bonus row is not low-band-absent, so the low-band lane leaves it`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        runWithLowBand(decodedLowBand)

        assertFalse(db.loudnessMeasurementDao().findBySongId(1L)!!.lacksLowBandScalars())
        assertEquals("the row counts as ready under the shared predicate", 1, db.songDao().countLowBandReady())
        assertEquals("the low-band lane has nothing to re-decode", 0, db.songDao().countLowBandUnmeasured())
        assertTrue(db.songDao().lowBandUnmeasuredCandidates().isEmpty())
    }

    @Test
    fun `control - a row written without the scalars, as on base, is low-band-absent`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        runWithLowBand(null)

        assertEquals(0, db.songDao().countLowBandReady())
        assertEquals(1, db.songDao().countLowBandUnmeasured())
    }

    @Test
    fun `an existing row is never overwritten, even by a decode that carries the scalars`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L, fingerprint = "f", bitDepth = 16, sampleRate = 44_100, mimeType = "audio/flac",
                fileSize = 1_000L, integratedLufs = -20.0, truePeakDbtp = -2.0, measuredAtMs = 1_000L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        runWithLowBand(decodedLowBand)

        val row = db.loudnessMeasurementDao().findBySongId(1L)!!
        assertEquals(-20.0, row.integratedLufs, 0.0)
        assertEquals(1_000L, row.measuredAtMs)
        assertEquals(null, row.lowPeakDbtp)
    }

    // =========================================================================
    // Loudness-acquisition consent gate — debugger-diagnosed fault cure
    // (fingerprinting was writing loudness measurements with NO consent
    // check, gated only on idempotence). processOneCandidate's own KDoc,
    // "Loudness handling" section.
    // =========================================================================

    @Test
    fun `loudnessAcquisitionEnabledProvider false — the decode still runs and the fingerprint work is unaffected, but NO loudness row is written`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        var decoded = false
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { decoded = true }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { false },
        )

        assertTrue("the fingerprint decode must still run — only the loudness side effect is gated", decoded)
        assertEquals("the fingerprint side effect is this pass's own success signal, unaffected by the loudness gate", 1, result.processedCount)
        assertTrue(
            "with Loudness Normalization OFF, the free bonus measurement must be discarded unwritten, never persisted without consent",
            db.loudnessMeasurementDao().findBySongId(1L) == null,
        )
    }

    @Test
    fun `loudnessAcquisitionEnabledProvider true — an un-measured song still receives the loudness bonus (regression guard against over-gating)`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        val row = db.loudnessMeasurementDao().findBySongId(1L)
        assertTrue("consent ON must not be a regression against the pre-existing idempotence-only gate", row != null)
        assertEquals(-18.0, row!!.integratedLufs, 0.0)
    }

    @Test
    fun `loudnessAcquisitionEnabledProvider false never disturbs an already-measured song either (idempotence gate still stands)`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = 1L,
                fingerprint = "f",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1_000L,
                integratedLufs = -20.0,
                truePeakDbtp = -2.0,
                measuredAtMs = 1_000L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )

        EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { false },
        )

        assertEquals(
            "an existing measurement must never be overwritten regardless of the consent gate's own reading",
            -20.0,
            db.loudnessMeasurementDao().findBySongId(1L)!!.integratedLufs,
            0.0,
        )
    }

    @Test
    fun `INV-14 off — never called at all in production (this pass's own doWork guard), but run() itself still honors the provider`() = runBlocking {
        // EnrichmentFingerprintWorker.doWork short-circuits BEFORE calling
        // EnrichmentFingerprintPass.run when INV-14 is off (Result.success(),
        // zero DB/decode work) — this test proves the pass-level fallback
        // (enrichmentEnabledProvider = { false }) independently degrades to
        // zero admission via EnrichmentFingerprintTapWiring's own INV-14 gate,
        // never a crash.
        db.songDao().upsert(listOf(song(1L)))

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { false },
            loudnessAcquisitionEnabledProvider = { true },
        )

        // The decode still runs (measureWithOptionalFingerprintTap's own
        // "call shape unchanged" contract) and this pass counts it as
        // processed (its own success signal), but NO pending_enrichment row
        // is ever created — INV-14 off means zero fingerprint work queued.
        assertEquals(1, result.processedCount)
        assertTrue("INV-14 off must never queue a pending_enrichment row", db.pendingEnrichmentDao().findBySongId(1L) == null)
    }

    @Test
    fun `a governor halt abandons the REMAINDER of the batch — songs past the halt boundary are untouched`() = runBlocking {
        val ids = (1L..5L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        // isPowerSaveMode (BATTERY_SAVER), not isCharging: ScanGovernor's
        // charging gate for ENRICHMENT_FINGERPRINT was struck by a separate,
        // pre-existing doctrinal amendment (Regent ruling 2026-08-04,
        // ScanGovernor.decide's own "ENRICHMENT_FINGERPRINT has NO charging
        // gate" KDoc) — isCharging=false alone no longer halts this work
        // class. BATTERY_SAVER is an unconditional halt applying to every
        // ScanWorkClass, so it still exercises this test's actual intent
        // (a mid-batch governor Halt abandons the remainder), independent of
        // that amendment.
        val haltingInputs = admittedInputs().copy(isPowerSaveMode = true)
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = { haltingInputs },
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 10,
        )

        assertEquals(0, result.processedCount)
        assertTrue("a Halt at the very first candidate must report workRemaining=true", result.workRemaining)
        for (id in ids) {
            assertTrue("songId=$id must never have been claimed/queued", db.pendingEnrichmentDao().findBySongId(id) == null)
        }
    }

    @Test
    fun `a full batch (size == limit) reports workRemaining=true — more candidates may exist beyond it`() = runBlocking {
        val ids = (1L..4L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 4,
        )

        assertEquals(4, result.processedCount)
        assertTrue(result.workRemaining)
    }

    @Test
    fun `a genuine decode failure records FAILED, skips the song, and does NOT crash the batch`() = runBlocking {
        val ids = listOf(1L, 2L)
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        val decodeAttempts = ConcurrentHashMap<Long, AtomicInteger>()
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(
                succeeds = { id -> id != 1L },
                onDecodeAttempt = { id -> decodeAttempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet() },
            ),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals("songId=2 succeeded", 1, result.processedCount)
        assertEquals(1, decodeAttempts[1L]?.get())
        assertEquals(1, decodeAttempts[2L]?.get())
        val failedRow = db.pendingEnrichmentDao().findBySongId(1L)
        assertTrue("the tap wiring records FINGERPRINT->FAILED on a genuine decode exception", failedRow != null)
        assertEquals(EnrichmentStage.FAILED, failedRow!!.stage)
    }

    @Test
    fun `a broker claim already held by another decode is skipped as contention, not failure`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(1L)) // simulate QUEUE_SCAN/BACKFILL already holding this song

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = broker,
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals(0, result.processedCount)
        assertTrue("a claim loss must not report workRemaining incorrectly for a sub-batch pull", !result.workRemaining)
        assertTrue(db.pendingEnrichmentDao().findBySongId(1L) == null)
    }

    @Test
    fun `a stale candidate that gained a row mid-batch is skipped, never decoded, never stage-reset (Juris P1)`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        // Simulate the race: a G3 EnrichmentFetchWorker pass advances this
        // song's row to RELEASE BEFORE this pass's own processOneCandidate
        // reaches it (the row did not exist when fingerprintCandidates() was
        // queried at batch-start, so id=1 is still in this batch).
        db.pendingEnrichmentDao().upsert(
            PendingEnrichmentEntity(
                songId = 1L,
                stage = EnrichmentStage.RELEASE,
                fingerprint = "already-fingerprinted",
                recordingMbid = "some-mbid",
                score = 0.9,
                fetchedTitle = null,
                fetchedArtist = null,
                attemptCount = 0,
                lastAttemptAtMs = null,
                failureReason = null,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        )

        var decoded = false
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { decoded = true }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertFalse("a stale candidate must never be decoded once another actor has claimed the row", decoded)
        assertEquals(0, result.processedCount)
        val row = db.pendingEnrichmentDao().findBySongId(1L)!!
        assertEquals(
            "the row's stage must NOT be reset back to MBID by an unconditional recordFingerprintAndAdvance write",
            EnrichmentStage.RELEASE,
            row.stage,
        )
        assertEquals("attemptCount must be untouched by the skip", 0, row.attemptCount)
        assertEquals("the other actor's fingerprint must be untouched", "already-fingerprinted", row.fingerprint)
    }

    @Test
    fun `a song with no row is still processed — coverage fix regression guard`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        var decoded = false
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { decoded = true }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertTrue("a song with no pending_enrichment row must still be decoded", decoded)
        assertEquals(1, result.processedCount)
        val row = db.pendingEnrichmentDao().findBySongId(1L)
        // Mirrors the existing "admission must ensure-queue a row" assertion
        // (first test in this file) — exact terminal stage depends on
        // whether the scripted decoder's onStart/onEnd (no real PCM samples
        // fed) lets ChromaprintFingerprinter resolve a fingerprint; not this
        // regression guard's concern. What matters here is that the
        // freshness re-check (FIX 1) never skips a song that had no row.
        assertTrue("the admission-time write must have created a fresh row", row != null)
    }

    @Test
    fun `the batch loop abandons the remainder once the injected clock crosses the wall-clock budget (Perf P2)`() = runBlocking {
        val ids = (1L..4L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        // Each call to nowMs() past the first two candidates jumps straight
        // past the budget, so the loop should process ids 1 and 2, then
        // abandon 3 and 4 at the START of candidate 3's iteration (never
        // mid-decode).
        var callCount = 0
        val nowMs = {
            callCount++
            if (callCount <= 3) 0L else EnrichmentFingerprintPass.BATCH_WALL_CLOCK_BUDGET_MS + 1L
        }

        val decodedIds = mutableListOf<Long>()
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { id -> decodedIds.add(id) }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 10,
            nowMs = nowMs,
        )

        assertTrue("the remainder must be abandoned once the budget is crossed", decodedIds.size < ids.size)
        assertTrue("an abandoned batch must report workRemaining=true", result.workRemaining)
        for (id in decodedIds) {
            assertTrue("$id must have been admitted before the budget was crossed", id in ids)
        }
    }

    // =========================================================================
    // Throughput-cure FIX 2 — BATCH_LIMIT is a memory guard on the query
    // load, not a throughput throttle. The prior BATCH_LIMIT=4 bound long
    // before EnrichmentPassTiming.BATCH_WALL_CLOCK_BUDGET_MS (~8min) at
    // normal (few-seconds-per-song) decode speeds, throttling real
    // throughput to ~3 songs/min. These tests prove the count cap no longer
    // binds at 4.
    // =========================================================================

    @Test
    fun `BATCH_LIMIT is 64, not the prior throughput-throttling 4 (memory guard on query load only)`() {
        assertEquals(64, EnrichmentFingerprintPass.BATCH_LIMIT)
    }

    @Test
    fun `run without an explicit batchLimit override (the real production default) processes MORE than the prior 4-cap with 5 eligible candidates`() = runBlocking {
        val ids = (1L..5L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        val decodedIds = mutableListOf<Long>()
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(onDecodeAttempt = { id -> decodedIds.add(id) }),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            // batchLimit deliberately OMITTED — exercises the real production
            // default (EnrichmentFingerprintPass.BATCH_LIMIT = 64), the same
            // default EnrichmentFingerprintWorker.doWork's own call site uses.
        )

        assertEquals(
            "all 5 candidates must be attempted — the prior BATCH_LIMIT=4 would have capped this at 4",
            5,
            decodedIds.size,
        )
        assertEquals(5, result.processedCount)
        assertFalse("fewer candidates than the 64 limit, fully processed under budget, has no more work", result.workRemaining)
    }

    @Test
    fun `the fingerprintCandidates query is invoked with limit=64 by default (not 4)`() = runBlocking {
        val ids = (1L..2L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        var observedLimit: Int? = null
        val recordingDao = object : FingerprintCandidateDao {
            override suspend fun fingerprintCandidates(limit: Int): List<SongEntity> {
                observedLimit = limit
                return db.fingerprintCandidateDao().fingerprintCandidates(limit)
            }

            // This test only asserts on observedLimit (the fingerprintCandidates
            // query's limit param); no assertion in this test reads the
            // candidate count, so a fixed 0 cannot invalidate anything here.
            override suspend fun countFingerprintCandidates(): Int = 0
        }

        EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = recordingDao,
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals(64, observedLimit)
    }

    @Test
    fun `the batch loop processes every candidate when the injected clock stays under budget (Perf P2)`() = runBlocking {
        val ids = (1L..4L).toList()
        for (id in ids) db.songDao().upsert(listOf(song(id)))

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
            batchLimit = 10,
            nowMs = { 0L },
        )

        assertEquals(4, result.processedCount)
        assertFalse("a batch smaller than the limit, fully processed under budget, has no more work", result.workRemaining)
    }

    // =========================================================================
    // Doze-eviction cure FIX 2 — CancellationException must propagate
    // unchanged out of processOneCandidate, never be swallowed by the
    // bare catch(Exception) sites that produced the misleading "Job was
    // cancelled" E-level logs. Structured-concurrency rule: always rethrow
    // cancellation.
    // =========================================================================

    /** A decoder whose [measure] throws [CancellationException] — simulates a
     *  Doze-evicted `doWork` coroutine cooperatively cancelled mid-decode. */
    private class CancellingDecoder(context: android.content.Context) : LoudnessMeasurementDecoder(context) {
        override fun measure(
            uriString: String,
            displayName: String,
            requestMimeType: String?,
            producerPriority: Int,
            requestCompressionType: String?,
            durationMs: Long,
            onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            throw CancellationException("synthetic Doze-eviction cancellation")
        }
    }

    @Test
    fun `a CancellationException from the decode call propagates unchanged, never mistaken for a genuine decode failure`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintPass.run(
                fingerprintCandidateDao = db.fingerprintCandidateDao(),
                pendingEnrichmentDao = db.pendingEnrichmentDao(),
                loudnessDao = db.loudnessMeasurementDao(),
                broker = LoudnessDecodeBroker(),
                decoderFactory = { CancellingDecoder(RuntimeEnvironment.getApplication()) },
                governorInputs = ::admittedInputs,
                enrichmentEnabledProvider = { true },
                loudnessAcquisitionEnabledProvider = { true },
            )
            fail("CancellationException must propagate out of run(), never be swallowed")
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue("the exact CancellationException must propagate unchanged", caught is CancellationException)
    }

    /** A [LoudnessMeasurementDao] decorator whose [upsert] throws
     *  [CancellationException] — simulates a Doze-evicted `doWork` coroutine
     *  cooperatively cancelled while writing the loudness-bonus row. Every
     *  other method delegates to the real Room-backed DAO (Kotlin interface
     *  delegation — `by delegate`). */
    private class CancellingUpsertLoudnessDao(
        private val delegate: LoudnessMeasurementDao,
    ) : LoudnessMeasurementDao by delegate {
        override suspend fun upsert(row: com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity) {
            throw CancellationException("synthetic Doze-eviction cancellation")
        }
    }

    @Test
    fun `a CancellationException from the loudness-bonus upsert propagates unchanged, never logged as a swallowed failure`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))

        var caught: Throwable? = null
        try {
            EnrichmentFingerprintPass.run(
                fingerprintCandidateDao = db.fingerprintCandidateDao(),
                pendingEnrichmentDao = db.pendingEnrichmentDao(),
                loudnessDao = CancellingUpsertLoudnessDao(db.loudnessMeasurementDao()),
                broker = LoudnessDecodeBroker(),
                decoderFactory = scriptedDecoderFactory(),
                governorInputs = ::admittedInputs,
                enrichmentEnabledProvider = { true },
                loudnessAcquisitionEnabledProvider = { true },
            )
            fail("CancellationException must propagate out of run(), never be swallowed")
        } catch (e: CancellationException) {
            caught = e
        }

        assertTrue("the exact CancellationException must propagate unchanged", caught is CancellationException)
    }

    // =========================================================================
    // Rite of the Unwearied Witness, Gate F — admission fast-path.
    // `memory/proposed/campaign_rite_of_the_unwearied_witness.md` §6 Gate F.
    // PassResult.candidateCount is the DB-row-existence signal
    // EnrichmentScanner's own admissionWatermarkArmed disarms on.
    // =========================================================================

    @Test
    fun `Gate F -- candidateCount is zero when fingerprintCandidates() finds nothing to admit`() = runBlocking {
        // No songs at all — the genuine "safe to disarm" case.
        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals(0, result.candidateCount)
        assertFalse("an empty candidate query is a fully-drained batch, not merely under the LIMIT", result.workRemaining)
    }

    @Test
    fun `Gate F -- candidateCount reflects the RAW query size, unaffected by a fenced-format exclusion`() = runBlocking {
        // A WAV song is EXCLUDED by FingerprintCandidateDao's own fenced-
        // format predicate (that DAO's own class KDoc) — it can never appear
        // in the query result at all, so it must not count toward
        // candidateCount either. Only the FLAC sibling is a real candidate.
        db.songDao().upsert(listOf(song(1L, mimeType = "audio/wav"), song(2L, mimeType = "audio/flac")))

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = LoudnessDecodeBroker(),
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals("the fenced WAV song must never be counted — only the FLAC candidate", 1, result.candidateCount)
        assertEquals(1, result.processedCount)
    }

    @Test
    fun `Gate F -- candidateCount stays non-zero for a candidate the batch could not actually claim (broker contention)`() = runBlocking {
        // A genuinely-present candidate that loses the LoudnessDecodeBroker
        // single-flight claim (another actor already decoding this exact
        // song) is NOT processed this tick, but it WAS present in the raw
        // query result — candidateCount must still report it, so the
        // scanner's own watermark never disarms while a real candidate
        // sits unclaimed.
        db.songDao().upsert(listOf(song(1L)))
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(1L)) // simulate a concurrent QUEUE_SCAN/BACKFILL holding the claim

        val result = EnrichmentFingerprintPass.run(
            fingerprintCandidateDao = db.fingerprintCandidateDao(),
            pendingEnrichmentDao = db.pendingEnrichmentDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            broker = broker,
            decoderFactory = scriptedDecoderFactory(),
            governorInputs = ::admittedInputs,
            enrichmentEnabledProvider = { true },
            loudnessAcquisitionEnabledProvider = { true },
        )

        assertEquals("the contested candidate was present in the raw query result", 1, result.candidateCount)
        assertEquals("contention means zero actually processed this tick", 0, result.processedCount)
        assertEquals(null, db.pendingEnrichmentDao().findBySongId(1L))
    }
}
