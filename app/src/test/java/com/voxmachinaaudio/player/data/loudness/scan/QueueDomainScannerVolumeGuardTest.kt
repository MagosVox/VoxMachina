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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Released Measure G2, I13 and I15: the queue arm through the REAL `QueueDomainScanner` controller chain,
 * real in-memory Room, the stalling double driving the REAL accumulation loop on an injected clock. Same scaffold as
 * [QueueDomainScannerReleasedMeasureTest].
 *
 * TA1: songs on `/storage/ABCD-1234/...` (the volume under test) or `/storage/1111-2222/...` (present); a mutable
 *      provider lets the decode "unplug" the volume mid-decode so each post-open charge site is reached.
 * TA2: a track on an unplugged volume costs no strike at any site (pre-open skip, FAILED, STALLED, the catch) and the
 *      scanner moves on; a present, unknown or unreadable-provider volume is charged exactly as before.
 * TA3: I13; I15 (marked before the decode, unmarked after, even on a throw).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueDomainScannerVolumeGuardTest {

    private enum class Mode { STALL, NULL_UNSET, LOOP_FAIL, THROW, MEASURED }

    private lateinit var db: AppDatabase
    private val scanJobs = kotlinx.coroutines.Job()
    private val attempts = ConcurrentHashMap<Long, AtomicInteger>()

    private class MutableVolumes(var volumes: List<VolumeSnapshot>) : StorageVolumeProvider {
        override fun getStorageVolumes(): List<VolumeSnapshot> = volumes
    }

    private fun mounted(uuid: String) = VolumeSnapshot(uuid, "v", isRemovable = true, state = "mounted")

    private class RecordingMarkers : ScanAttemptMarkers {
        val inFlightAtDecode = ConcurrentHashMap<Long, Boolean>()
        val live = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
        override suspend fun mark(songId: Long) { live += songId }
        override suspend fun clear(songId: Long) { live -= songId }
        override fun snapshot(): Map<Long, Long> = live.associateWith { 0L }
        override fun clearIfWrittenAt(songId: Long, writeMs: Long) { live -= songId }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration().allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        cancelAndJoinScanJobs(scanJobs)
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long, location: String) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = location, dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun admittedInputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = false, batteryLevelPercent = 80, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private class FakeClock { var ns = 0L; val reader: () -> Long = { ns } }

    private class StarvingSource(
        private val clock: FakeClock,
        private val onRead: (Int) -> Unit = {},
    ) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            onRead(reads)
            reads++
            return 0
        }
        override fun close() {}
    }

    private fun decoderFactory(
        modeFor: (Long) -> Mode,
        markers: RecordingMarkers?,
        onOpen: (Long) -> Unit,
    ): () -> LoudnessMeasurementDecoder = {
        val clock = FakeClock()
        object : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = clock.reader) {
            override fun measure(
                uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
                requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
                fingerprintTap: FingerprintDecodeTap?,
                tempoTap: TempoDecodeTap?,
            ): Result? {
                val id = uriString.substringAfterLast("/").toLong()
                attempts.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
                markers?.inFlightAtDecode?.put(id, id in markers.live)
                onOpen(id)
                val self = this
                fun loop(source: PcmFloatSource) = runAccumulationLoop(
                    source = source, displayName = displayName, durationMs = durationMs, onProgress = onProgress,
                    fingerprintTap = fingerprintTap, onCancelledQuiesce = {},
                )
                return when (modeFor(id)) {
                    Mode.STALL -> loop(StarvingSource(clock) { if (it >= 3_000) self.cancel() })
                    Mode.NULL_UNSET -> null
                    Mode.LOOP_FAIL -> loop(StarvingSource(clock) { throw RuntimeException("genuine decode failure") })
                    Mode.THROW -> throw IllegalStateException("decoder blew up")
                    Mode.MEASURED -> Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                }
            }
        }
    }

    private fun makeScanner(
        provider: StorageVolumeProvider,
        markers: ScanAttemptMarkers = NoOpScanAttemptMarkers,
        recording: RecordingMarkers? = null,
        onOpen: (Long) -> Unit = {},
        modeFor: (Long) -> Mode,
    ): QueueDomainScanner {
        val diagnostics = MutableStateFlow(PlaybackDiagnostics(queue = null))
        return QueueDomainScanner(
            queueOrderPublisher = QueueOrderPublisher(diagnostics, CoroutineScope(Dispatchers.Unconfined)),
            songDao = db.songDao(),
            loudnessDao = db.loudnessMeasurementDao(),
            decoderFactory = decoderFactory(modeFor, recording, onOpen),
            broker = LoudnessDecodeBroker(),
            governorInputs = ::admittedInputs,
            workerCount = { 1 },
            failureDao = db.loudnessScanFailureDao(),
            volumeProvider = provider,
            attemptMarkers = markers,
        )
    }

    private suspend fun awaitUntil(timeoutMs: Long = 8_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            kotlinx.coroutines.delay(20)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    /** One scanner pass over [songIds] (index 0 is the current track, visited last), a grace window after [done]. */
    private suspend fun runPass(scanner: QueueDomainScanner, songIds: List<Long>, done: suspend () -> Boolean) {
        scanner.forceAnchorForTest(
            QueueOrderSnapshot(playOrderSongIds = songIds, generation = 1L, currentDisplayIndex = 0),
        )
        val controller = scanner.ScannerController(CoroutineScope(Dispatchers.Default + scanJobs))
        controller.start()
        try {
            awaitUntil(predicate = done)
            kotlinx.coroutines.delay(300)
        } finally {
            controller.stop()
        }
    }

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0
    private suspend fun ledgerOf(id: Long) = db.loudnessScanFailureDao().findBySongId(id)

    private val absentLoc = "/storage/ABCD-1234/a.flac"
    private val presentLoc = "/storage/1111-2222/b.flac"

    // TA1: song 1 on the absent volume (would stall if opened), song 2 (current track, visited last) on a present
    //      volume and measuring; asserts song 1 is never opened and never charged, and song 2 is measured.
    @Test
    fun `an absent-volume track is skipped before the open, uncharged, and the scanner moves on`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L, absentLoc), song(2L, presentLoc)))
        val scanner = makeScanner(MutableVolumes(listOf(mounted("1111-2222")))) { if (it == 1L) Mode.STALL else Mode.MEASURED }

        runPass(scanner, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }

        assertEquals("pre-open skip: never decoded", 0, attemptsOf(1L))
        assertNull(ledgerOf(1L))
        assertNotNull(db.loudnessMeasurementDao().findBySongId(2L))
    }

    // TA1: mounted at the pre-open check, unplugged when the decode starts; for STALLED (real loop), a null
    //      result read as FAILED, a loop failure (FAILED from the real loop) and a throw (the catch); asserts one
    //      decode and no ledger row, and the current track still measures.
    private fun unpluggedMidDecodeIsNotCharged(mode: Mode) = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L, absentLoc), song(2L, presentLoc)))
        val provider = MutableVolumes(listOf(mounted("ABCD-1234"), mounted("1111-2222")))
        val scanner = makeScanner(
            provider,
            onOpen = { id -> if (id == 1L) provider.volumes = listOf(mounted("1111-2222")) },
        ) { if (it == 1L) mode else Mode.MEASURED }

        runPass(scanner, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }

        assertEquals(1, attemptsOf(1L))
        assertNull("no strike on an unplugged volume ($mode)", ledgerOf(1L))
        assertNotNull("the scanner moved on", db.loudnessMeasurementDao().findBySongId(2L))
    }

    @Test
    fun `a STALLED end on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.STALL)

    @Test
    fun `a FAILED (null, reason unset) end on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.NULL_UNSET)

    @Test
    fun `a FAILED (loop failure) end on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.LOOP_FAIL)

    @Test
    fun `a throw on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.THROW)

    // TA1: the same modes on a volume that stays mounted; asserts one strike each (as before G2).
    @Test
    fun `a present volume is charged as before at every outcome`() = kotlinx.coroutines.runBlocking {
        for ((i, mode) in listOf(Mode.STALL, Mode.NULL_UNSET, Mode.LOOP_FAIL, Mode.THROW).withIndex()) {
            val id = 10L + i
            db.songDao().upsert(listOf(song(id, "/storage/ABCD-1234/p$id.flac")))
            val scanner = makeScanner(MutableVolumes(listOf(mounted("ABCD-1234")))) { mode }
            runPass(scanner, listOf(id)) { ledgerOf(id) != null }
            assertEquals("mode $mode", 1, ledgerOf(id)?.failCount)
        }
    }

    // TA1: a throwing provider and NullStorageVolumeProvider (empty) on an absent-looking location; asserts a strike
    //      in both (fail-open).
    @Test
    fun `a throwing provider and an empty provider fail open and charge`() = kotlinx.coroutines.runBlocking {
        val throwing = object : StorageVolumeProvider {
            override fun getStorageVolumes(): List<VolumeSnapshot> = throw IllegalStateException("down")
        }
        db.songDao().upsert(listOf(song(1L, absentLoc), song(2L, "abcd-1234:Music/c.flac")))

        runPass(makeScanner(throwing) { Mode.STALL }, listOf(1L)) { ledgerOf(1L) != null }
        assertEquals("throwing provider charges", 1, ledgerOf(1L)?.failCount)

        runPass(makeScanner(NullStorageVolumeProvider) { Mode.STALL }, listOf(2L)) { ledgerOf(2L) != null }
        assertEquals("empty provider charges", 1, ledgerOf(2L)?.failCount)
    }

    // TA1: a recording marker store; asserts the id is marked during the decode and the set is empty after, for a
    //      measured track and a throwing one.
    @Test
    fun `the attempt is marked during the decode and unmarked after, even on a throw`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(1L, presentLoc), song(2L, "/storage/1111-2222/c.flac")))
        val markers = RecordingMarkers()
        val scanner = makeScanner(
            MutableVolumes(listOf(mounted("1111-2222"))), markers = markers, recording = markers,
        ) { if (it == 1L) Mode.THROW else Mode.MEASURED }

        runPass(scanner, listOf(2L, 1L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }

        assertEquals(true, markers.inFlightAtDecode[1L])
        assertEquals(true, markers.inFlightAtDecode[2L])
        assertTrue("nothing left behind", markers.live.isEmpty())
    }

    // TA1: a measured track through the real writer; asserts the row's measuredAtMs is at or above NEWEST_CUTOFF_MS.
    // TA2: a row the scan just wrote never reads as stale. TA3: I17. Honest limit: the writer reads the real
    //      System.currentTimeMillis() (no clock seam; Robolectric does not shadow it), already past the cutoff, so
    //      the floor's own arithmetic is proven in MeasurementRowForTest and the wiring by the source pins.
    @Test
    fun `the measurement the queue arm writes is stamped at or above the newest cutoff`() = kotlinx.coroutines.runBlocking {
        db.songDao().upsert(listOf(song(2L, presentLoc)))
        val scanner = makeScanner(MutableVolumes(listOf(mounted("1111-2222")))) { Mode.MEASURED }

        runPass(scanner, listOf(2L)) { db.loudnessMeasurementDao().findBySongId(2L) != null }

        val row = db.loudnessMeasurementDao().findBySongId(2L)
        assertNotNull(row)
        assertTrue(row!!.measuredAtMs >= LoudnessMeasurementEntity.NEWEST_CUTOFF_MS)
    }
}
