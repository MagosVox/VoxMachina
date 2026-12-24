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
 */

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.audio.assay.BeatGrid
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.foundTempo
import com.voxmachinaaudio.player.data.loudness.noTempo
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * The tempo lane through the real `BackfillPass.run` and the real queue scanner over in-memory Room. The fake
 * decoder stands in only for `measure`; where a tempo is produced it drives the real accumulation loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TempoLaneTest {

    /** CLICKS feeds 30 s of 120 BPM clicks through the real loop; SHORT ends 10 s early; SILENT_TAP never starts the tap; FAULT breaks it. */
    private enum class Mode { CLICKS, SHORT, SILENT_TAP, FAULT }

    private class Decode(val songId: Long, val tapPassed: Boolean)

    private lateinit var db: AppDatabase
    private val decodes = CopyOnWriteArrayList<Decode>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private class Clicks(seconds: Int = 30) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 1
        override val sourceBitDepth = 16
        private val random = Random(3)
        private var at = 0
        private val total = 8_000 * seconds
        override val isExhausted: Boolean get() = at >= total
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, total - at)
            for (i in 0 until n) {
                val inBeat = (at + i) % 4_000
                target[i] = if (inBeat < 40) random.nextFloat() - 0.5f else 0f
            }
            at += n
            return n
        }
        override fun close() {}
    }

    private fun factory(mode: Mode): () -> LoudnessMeasurementDecoder = {
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication()) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                decodes += Decode(uriString.substringAfterLast("/").toLong(), tempoTap != null)
                val result = runAccumulationLoop(
                    source = Clicks(if (mode == Mode.SHORT) 20 else 30), displayName = displayName, durationMs = 0L, onProgress = {},
                    tempoTap = tempoTap.takeIf { mode == Mode.CLICKS || mode == Mode.SHORT }, onCancelledQuiesce = {},
                )
                if (mode == Mode.FAULT) {
                    tempoTap?.onStart(8_000, 1)
                    tempoTap?.onSlice(FloatArray(1), 4_000)
                }
                return result
            }
        }
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 30_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "loc/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    /** A current row: no other stale lane selects it, only the missing tempo can. */
    private fun measured(id: Long, tempo: TempoGrid? = null) = LoudnessMeasurementEntity(
        songId = id, fingerprint = "title $id|artist|30000", bitDepth = 16, sampleRate = 44_100,
        mimeType = "audio/flac", fileSize = 40_000_000L, integratedLufs = -14.0, truePeakDbtp = -1.0,
        measuredAtMs = LoudnessMeasurementEntity.NEWEST_CUTOFF_MS, provenance = LoudnessProvenance.SCANNED,
        lowPeakDbtp = -9.0, shapingPeakDbtp = 2.5, upperPeakDbtp = -12.0,
        tempoGrid = tempo,
    )

    private fun inputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private fun pass(tempoWanted: Boolean, mode: Mode = Mode.CLICKS) = runBlocking {
        BackfillPass.run(
            songDao = db.songDao(), loudnessDao = db.loudnessMeasurementDao(), failureDao = db.loudnessScanFailureDao(),
            broker = LoudnessDecodeBroker(), decoderFactory = factory(mode), governorInputs = { inputs() },
            workerCount = 1, tempoWanted = tempoWanted,
        )
    }

    private fun row(id: Long) = runBlocking { db.loudnessMeasurementDao().findBySongId(id)!! }

    private fun seed(vararg ids: Long, tempo: TempoGrid? = null) = runBlocking {
        db.songDao().upsert(ids.map { song(it) })
        ids.forEach { db.loudnessMeasurementDao().upsert(measured(it, tempo)) }
    }

    private fun assertNeverTried(id: Long) = assertNull(row(id).tempoGrid)

    private fun assertTriedWithoutBeat(id: Long) = assertEquals(noTempo, row(id).tempoGrid)

    /** The head states the clicks' 0.5 s beat and the grid has no tail. */
    private fun assertHeadOnly(id: Long) {
        val grid = row(id).tempoGrid!!
        assertEquals("song $id head", 0.5, grid.head.periodSec, 0.001)
        assertEquals("song $id tail", BeatGrid.NONE, grid.tail)
    }

    /** Both ends of this row's grid state the clicks' 0.5 s beat. */
    private fun assertBeatFound(id: Long) {
        val grid = row(id).tempoGrid!!
        assertEquals("song $id head", 0.5, grid.head.periodSec, 0.001)
        assertEquals("song $id tail", 0.5, grid.tail.periodSec, 0.001)
    }

    /**
     * TA1: two measured rows without tempo; a pass with tempo not wanted, asserting no decode, a NULL column and no
     *   tap on a third, unmeasured track.
     * TA2: with crossfade off or outside Wide, the library is not decoded again and nothing new is computed.
     * TA3: local contract: off the condition the pass behaves as if tempo did not exist.
     */
    @Test
    fun `off the condition no tap runs, the lane selects nothing and the column stays null`() {
        seed(1L, 2L)
        pass(tempoWanted = false)
        assertTrue("no measured row is revisited", decodes.isEmpty())
        runBlocking { db.songDao().upsert(listOf(song(3L))) }
        pass(tempoWanted = false)
        assertEquals(listOf(3L), decodes.map { it.songId })
        assertFalse("no tap off the condition", decodes.single().tapPassed)
        for (id in 1L..3L) assertNeverTried(id)
    }

    /**
     * TA1: a measured row without tempo; two passes with tempo wanted over 30 s of 120 BPM clicks; asserts one
     *   decode in total and a 0.5 s beat stored for both ends.
     * TA2: an existing library gets its tempo once, not on every charge cycle.
     * TA3: local contract: the lane empties as rows are written.
     */
    @Test
    fun `an existing row is revisited exactly once and gets its tempo`() {
        seed(1L)
        pass(tempoWanted = true)
        pass(tempoWanted = true)
        assertEquals(1, decodes.size)
        assertTrue(decodes.single().tapPassed)
        assertBeatFound(1L)
    }

    /**
     * TA1: a decoder that never starts the tap (the network case); two passes; asserts one
     *   decode and "no beat" stored.
     * TA2: a track that can never be beat matched is not decoded again and again.
     * TA3: local contract: NULL is never tried; a stored "no beat" is tried.
     */
    @Test
    fun `a result without a beat is stored and never revisited`() {
        seed(1L)
        pass(tempoWanted = true, mode = Mode.SILENT_TAP)
        pass(tempoWanted = true, mode = Mode.SILENT_TAP)
        assertEquals(1, decodes.size)
        assertTriedWithoutBeat(1L)
    }

    /**
     * TA1: a 20 s decode of a song declared 30 s long, through the pass and through the queue scan; asserts the head's
     *   0.5 s beat stored and no tail.
     * TA2: a truncated file can still be faded into, and is not decoded again.
     * TA3: local contract: both workers judge the tail by the song's declared length.
     */
    @Test
    fun `a decode shorter than the song stores a head and no tail from either worker`() {
        seed(1L)
        pass(tempoWanted = true, mode = Mode.SHORT)
        assertHeadOnly(1L)
        runBlocking { db.songDao().upsert(listOf(song(2L))) }
        scan(tempoWanted = true, songIds = listOf(2L), lastId = 2L, mode = Mode.SHORT)
        assertHeadOnly(2L)
    }

    /**
     * TA1: a measured row without tempo and an unmeasured track, each decoded with a tap that faults, by the pass
     *   twice and then by the queue scan for a third; asserts "no beat" stored, one decode each and an empty lane.
     * TA2: a file whose tempo analysis fails is not decoded for ever.
     * TA3: local contract: a first-time fault is stored as tried.
     */
    @Test
    fun `a first-time fault stores an empty grid and leaves the lane`() {
        seed(1L)
        runBlocking { db.songDao().upsert(listOf(song(2L))) }
        pass(tempoWanted = true, mode = Mode.FAULT)
        pass(tempoWanted = true, mode = Mode.FAULT)
        runBlocking { db.songDao().upsert(listOf(song(3L))) }
        scan(tempoWanted = true, songIds = listOf(3L), lastId = 3L, mode = Mode.FAULT)
        assertEquals(listOf(1L, 2L, 3L), decodes.map { it.songId }.sorted())
        for (id in 1L..3L) assertTriedWithoutBeat(id)
        assertEquals(0, runBlocking { db.songDao().countTempoUnmeasured() })
    }

    /** Sample-peak rows holding a beat: 1 and 2 for the song's own audio, 3 for other audio. */
    private fun seedStaleWithBeat() = runBlocking {
        db.songDao().upsert((1L..3L).map { song(it) })
        db.loudnessMeasurementDao().upsert(staleWithTempo(1L, lowBandStale = false))
        db.loudnessMeasurementDao().upsert(staleWithTempo(2L, lowBandStale = false))
        db.loudnessMeasurementDao().upsert(staleWithTempo(3L, lowBandStale = false).copy(mimeType = "audio/wav"))
    }

    private fun assertEmptyGridReplacedOnlyOtherAudio() {
        assertEquals(listOf(1L, 2L, 3L), decodes.map { it.songId }.sorted())
        assertTrue(decodes.all { it.tapPassed })
        for (id in 1L..3L) assertTrue("song $id was rewritten", row(id).measuredAtMs > 0L)
        for (id in 1L..2L) assertEquals("song $id", foundTempo, row(id).tempoGrid)
        assertTriedWithoutBeat(3L)
    }

    /**
     * TA1: sample-peak rows with a beat, two for the song's audio and one for other audio, re-measured by the pass
     *   with tempo wanted and a tap that faults.
     * TA2: a re-measure that goes wrong keeps the beats already found; a replaced file drops the old one.
     * TA3: local contract: an empty grid replaces a real one only for different audio.
     */
    @Test
    fun `the pass never replaces a beat with an empty grid for the same audio`() {
        seedStaleWithBeat()
        pass(tempoWanted = true, mode = Mode.FAULT)
        assertEmptyGridReplacedOnlyOtherAudio()
    }

    /**
     * TA1: the same three rows re-measured by the queue scan with tempo wanted and a tap that faults.
     * TA2: playing a queue never costs a track the beats already found.
     * TA3: local contract: the queue scan writes through the same rule as the pass.
     */
    @Test
    fun `the queue scan never replaces a beat with an empty grid for the same audio`() {
        seedStaleWithBeat()
        scan(tempoWanted = true, songIds = listOf(1L, 2L, 3L), lastId = 1L, mode = Mode.FAULT) {
            (1L..3L).all { db.loudnessMeasurementDao().findBySongId(it)!!.measuredAtMs > 0L }
        }
        assertEmptyGridReplacedOnlyOtherAudio()
    }

    /**
     * TA1: a sample-peak row with a beat at both ends, re-measured by the pass with a decode 10 s short.
     * TA2: a song whose end can no longer be trusted is not matched at its end, and keeps its start.
     * TA3: local contract: a new grid with a head and no tail replaces the stored one.
     */
    @Test
    fun `a new grid with a head and no tail replaces the stored one`() {
        runBlocking {
            db.songDao().upsert(listOf(song(1L)))
            db.loudnessMeasurementDao().upsert(staleWithTempo(1L, lowBandStale = false))
        }
        pass(tempoWanted = true, mode = Mode.SHORT)
        assertHeadOnly(1L)
    }

    /** A row with tempo that another lane selects: a sample-peak row, or one without the low-band scalars. */
    private fun staleWithTempo(id: Long, lowBandStale: Boolean) = measured(id, foundTempo).let {
        if (lowBandStale) it.copy(lowPeakDbtp = null, shapingPeakDbtp = null, upperPeakDbtp = null) else it.copy(measuredAtMs = 0L)
    }

    /**
     * TA1: a sample-peak row and a row without low-band scalars, both with tempo, re-measured by the pass with tempo
     *   not wanted; then a third whose stored MIME type differs from the song's.
     * TA2: turning crossfade off does not throw away the beats already found; a replaced file still drops them.
     * TA3: local contract: a scan that does not measure tempo keeps it for the same audio only.
     */
    @Test
    fun `another lane's re-measure keeps tempo while tempo is not wanted`() = runBlocking {
        db.songDao().upsert((1L..3L).map { song(it) })
        db.loudnessMeasurementDao().upsert(staleWithTempo(1L, lowBandStale = false))
        db.loudnessMeasurementDao().upsert(staleWithTempo(2L, lowBandStale = true))
        db.loudnessMeasurementDao().upsert(staleWithTempo(3L, lowBandStale = false).copy(mimeType = "audio/wav"))
        pass(tempoWanted = false)
        assertEquals(listOf(1L, 2L, 3L), decodes.map { it.songId }.sorted())
        for (id in 1L..2L) {
            assertTrue("song $id was rewritten", row(id).integratedLufs != -14.0)
            assertEquals("song $id", foundTempo, row(id).tempoGrid)
        }
        assertNeverTried(3L)
    }

    /**
     * TA1: a sample-peak row with tempo re-measured by the queue scan with tempo not wanted.
     * TA2: playing a queue with crossfade off keeps the beats already found.
     * TA3: local contract: the queue scan writes through the same preserve rule.
     */
    @Test
    fun `the queue scan's re-measure keeps tempo while tempo is not wanted`() {
        runBlocking {
            db.songDao().upsert(listOf(song(1L)))
            db.loudnessMeasurementDao().upsert(staleWithTempo(1L, lowBandStale = false))
        }
        scan(tempoWanted = false, songIds = listOf(1L), lastId = 1L) {
            db.loudnessMeasurementDao().findBySongId(1L)!!.measuredAtMs > 0L
        }
        assertEquals(foundTempo, row(1L).tempoGrid)
    }

    /**
     * TA1: two identical tracks, one measured with tempo not wanted and one whose tap faults mid-decode; compares the
     *   rows with the tempo column, song identity and measurement stamp set aside.
     * TA2: a failure in tempo analysis leaves the loudness and tone figures exactly as they would have been.
     * TA3: local contract: tap fault isolation; a faulted tap stores "no beat".
     */
    @Test
    fun `a faulted tap stores no beat and leaves the loudness row identical`() {
        runBlocking { db.songDao().upsert(listOf(song(1L))) }
        pass(tempoWanted = false)
        runBlocking { db.songDao().upsert(listOf(song(2L))) }
        pass(tempoWanted = true, mode = Mode.FAULT)
        assertTriedWithoutBeat(2L)
        fun comparable(r: LoudnessMeasurementEntity) = r.copy(
            songId = 0L, fingerprint = "", measuredAtMs = 0L,
            tempoGrid = null,
        )
        assertEquals(comparable(row(1L)), comparable(row(2L)))
    }

    /**
     * TA1: 450 measured rows without tempo (more than one page), one holding "no beat", one a beat, one parked and
     *   one song with no row; asserts the lane and its count select exactly the NULL, unparked measured rows.
     * TA2: the whole library is reached, once, and unreadable files are left alone.
     * TA3: local contract: the SQL predicate agrees with `lacksTempo`.
     */
    @Test
    fun `the lane and its count select the never-tried unparked rows across pages`() = runBlocking {
        val ids = (1L..450L).toList()
        db.songDao().upsert((ids + listOf(451L, 452L, 453L, 454L)).map { song(it) })
        ids.forEach { db.loudnessMeasurementDao().upsert(measured(it)) }
        db.loudnessMeasurementDao().upsert(measured(451L, noTempo))
        db.loudnessMeasurementDao().upsert(measured(452L, foundTempo))
        db.loudnessMeasurementDao().upsert(measured(453L))
        db.loudnessScanFailureDao().upsert(LoudnessScanFailureEntity(songId = 453L, failCount = 3, lastFailedAtMs = 0L, parked = true))
        assertEquals(ids, db.songDao().tempoUnmeasuredCandidates().map { it.id })
        assertEquals(450, db.songDao().countTempoUnmeasured())
    }

    /** One DSD song per way the library records DSD: each MIME spelling in any case, each compression type. */
    private fun dsdSongs(): List<SongEntity> =
        (SongEntity.DSD_MIME_TYPES.map { it to null } +
            listOf("AUDIO/DSF" to null) +
            SongEntity.DSD_COMPRESSION_TYPES.map { "audio/x-wavpack" to it } +
            listOf<Pair<String?, String?>>(null to "DSD ", "audio/x-wavpack" to "DST "))
            .mapIndexed { i, (mime, compression) -> song(100L + i).copy(mimeType = mime, compressionType = compression) }

    /**
     * TA1: measured DSD rows without tempo, identified by every DSD MIME type and compression type, all of them in the
     *   lane and its count; two passes with tempo wanted.
     * TA2: a DSD library gets its tempo once, like any other.
     * TA3: local contract: DSD is in the tempo lane; each row is decoded once and leaves it.
     */
    @Test
    fun `DSD rows without tempo are selected, counted and measured exactly once`() = runBlocking {
        val dsd = dsdSongs()
        db.songDao().upsert(dsd)
        dsd.forEach { db.loudnessMeasurementDao().upsert(measured(it.id).copy(mimeType = it.mimeType)) }
        assertEquals(dsd.map { it.id }, db.songDao().tempoUnmeasuredCandidates().map { it.id })
        assertEquals(dsd.size, db.songDao().countTempoUnmeasured())
        pass(tempoWanted = true)
        pass(tempoWanted = true)
        assertEquals(dsd.map { it.id }, decodes.map { it.songId }.sorted())
        assertTrue(decodes.all { it.tapPassed })
        dsd.forEach { assertBeatFound(it.id) }
        assertEquals(0, db.songDao().countTempoUnmeasured())
    }

    /**
     * TA1: an unmeasured DSD track measured by the pass and another by the queue scan, tempo wanted.
     * TA2: a new DSD track gets its tempo with its loudness.
     * TA3: local contract: a DSD row stores tempo like any other.
     */
    @Test
    fun `a new DSD row stores its tempo from either worker`() {
        runBlocking { db.songDao().upsert(listOf(song(1L).copy(mimeType = "audio/dsf"))) }
        pass(tempoWanted = true)
        runBlocking { db.songDao().upsert(listOf(song(2L).copy(mimeType = "audio/dsf"))) }
        scan(tempoWanted = true, songIds = listOf(2L), lastId = 2L)
        assertEquals(listOf(1L, 2L), decodes.map { it.songId })
        for (id in 1L..2L) assertBeatFound(id)
    }

    /**
     * TA1: `needsRemeasure` with the tempo term on, over a current row without tempo, for a DSD song.
     * TA2: a DSD track is queued for its tempo like any other.
     * TA3: local contract: the row-level test agrees with the lane's predicate.
     */
    @Test
    fun `a DSD song's missing tempo is stale where the caller asks`() {
        assertTrue(measured(1L).needsRemeasure(remeasureLowBand = true, remeasureTempo = true) { true })
    }

    /**
     * TA1: `needsRemeasure` over a current row without and with tempo, with the tempo term on and off.
     * TA2: only the background backfill re-reads a track for tempo.
     * TA3: local contract: the tempo term is set by Backfill alone.
     */
    @Test
    fun `a missing tempo is stale only where the caller asks`() {
        val bare = measured(1L)
        assertTrue(bare.needsRemeasure(remeasureLowBand = true, remeasureTempo = true) { false })
        assertFalse(bare.needsRemeasure(remeasureLowBand = true, remeasureTempo = false) { false })
        assertFalse(measured(1L, noTempo).needsRemeasure(remeasureLowBand = true, remeasureTempo = true) { false })
    }

    /**
     * TA1: a coverage snapshot of a fully measured library with and without a waiting tempo lane.
     * TA2: the Loudness page shows its measuring status while tempo is being found, and "N of M ready" and the
     *   percentage do not move.
     * TA3: local contract: the tempo count joins the stale lanes and nothing else.
     */
    @Test
    fun `a waiting tempo lane is remaining work and moves no coverage figure`() {
        val idle = LoudnessCoverageWitness.Snapshot(totalTracks = 10, measuredTracks = 10, unreadableTracks = 0, lowBandReadyTracks = 7)
        val waiting = idle.copy(staleTempoTracks = 3)
        assertEquals(0, idle.staleTempoTracks)
        assertFalse(idle.hasMeasurableWorkRemaining)
        assertTrue(waiting.hasMeasurableWorkRemaining)
        assertTrue(waiting.onlyStaleWorkRemains)
        assertEquals(idle.coveragePercent, waiting.coveragePercent)
        assertEquals(idle.lowBandReadyTracks, waiting.lowBandReadyTracks)
        assertEquals(idle.benedictionDenominator, waiting.benedictionDenominator)
    }

    private fun scan(
        tempoWanted: Boolean,
        songIds: List<Long>,
        lastId: Long,
        mode: Mode = Mode.CLICKS,
        done: suspend () -> Boolean = { db.loudnessMeasurementDao().findBySongId(lastId) != null },
    ) = runBlocking {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        val scanner = QueueDomainScanner(
            queueOrderPublisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined)),
            songDao = db.songDao(), loudnessDao = db.loudnessMeasurementDao(), decoderFactory = factory(mode),
            broker = LoudnessDecodeBroker(), governorInputs = { inputs().copy(isCharging = false) }, workerCount = { 1 },
            failureDao = db.loudnessScanFailureDao(), tempoWantedProvider = { tempoWanted },
        )
        scanner.forceAnchorForTest(QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 0))
        val job = Job()
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + job))
        controller.start()
        try {
            val deadline = System.currentTimeMillis() + 8_000
            while (!done()) {
                check(System.currentTimeMillis() < deadline) { "the scanner never measured $lastId" }
                kotlinx.coroutines.delay(20)
            }
            kotlinx.coroutines.delay(300)
        } finally {
            controller.stop()
            job.cancelAndJoin() // no worker outlives the test's database
        }
    }

    /**
     * TA1: a queue holding a measured row without tempo (ahead) and an unmeasured track (current, visited last),
     *   scanned with tempo wanted; asserts the measured row is never decoded and the new one gets its tempo.
     * TA2: playing a queue does not set off a second decode of tracks already measured.
     * TA3: local contract: the queue scan keeps its cache-first skip.
     */
    @Test
    fun `the queue scan never re-decodes for tempo but taps a decode it makes anyway`() {
        seed(1L)
        runBlocking { db.songDao().upsert(listOf(song(2L))) }
        scan(tempoWanted = true, songIds = listOf(2L, 1L), lastId = 2L)
        assertEquals(listOf(2L), decodes.map { it.songId })
        assertTrue(decodes.single().tapPassed)
        assertBeatFound(2L)
        assertNeverTried(1L)
    }

    /**
     * TA1: an unmeasured track scanned with tempo not wanted; asserts no tap and a NULL column.
     * TA2: with crossfade off the queue scan computes nothing new.
     * TA3: local contract: the one condition governs both measuring workers.
     */
    @Test
    fun `the queue scan passes no tap off the condition`() {
        runBlocking { db.songDao().upsert(listOf(song(1L))) }
        scan(tempoWanted = false, songIds = listOf(1L), lastId = 1L)
        assertFalse(decodes.single().tapPassed)
        assertNeverTried(1L)
    }
}
