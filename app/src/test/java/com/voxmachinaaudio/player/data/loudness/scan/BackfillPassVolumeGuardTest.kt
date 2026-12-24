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
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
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
 * Rite of the Released Measure G2, I13 and I15: the Backfill arm through the REAL `BackfillPass.run`, real in-memory
 * Room store and ledger, a stalling double that drives the REAL accumulation loop on an injected clock. Same scaffold
 * as [BackfillPassReleasedMeasureTest].
 *
 * TA1: songs live on `/storage/ABCD-1234/...` (the volume under test) or `/storage/1111-2222/...` (a present one); a
 *      mutable provider double lets the decode "unplug" the volume mid-decode so each post-open charge site is hit.
 * TA2: a track on an unplugged volume costs no strike at any of the four sites (pre-open skip, FAILED, STALLED,
 *      throw), the pass moves on to the next track; a track on a present, unknown or unreadable-provider volume is
 *      charged exactly as before.
 * TA3: I13 (absent never charged at any site; present and fail-open charged as before); I15 (the attempt is marked
 *      before the decode and unmarked after).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassVolumeGuardTest {

    private enum class Mode { STALL, NULL_RESULT, THROW, MEASURED }

    private lateinit var db: AppDatabase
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
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long, location: String) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = location, dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun inputs() = ScanGovernor.ScanGovernorInputs(
        isCharging = true, batteryLevelPercent = 90, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = false, isInteractive = false,
    )

    private class FakeClock { var ns = 0L; val reader: () -> Long = { ns } }

    private class StarvingSource(private val clock: FakeClock, private val decoder: LoudnessMeasurementDecoder) : PcmFloatSource {
        override val sampleRateHz = 8_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            clock.ns += 1_000_000_000L
            if (++reads >= 3_000) decoder.cancel() // valve: a missing fuse reads CANCELLED, not a hang
            return 0
        }
        override fun close() {}
    }

    /** [onOpen] runs when the decode starts (the test uses it to unplug the volume mid-decode). */
    private fun decoderFactory(
        modeFor: (Long) -> Mode,
        markers: RecordingMarkers? = null,
        onOpen: (Long) -> Unit = {},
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
                return when (modeFor(id)) {
                    Mode.STALL -> runAccumulationLoop(
                        source = StarvingSource(clock, this), displayName = displayName, durationMs = durationMs,
                        onProgress = onProgress, fingerprintTap = fingerprintTap, onCancelledQuiesce = {},
                    )
                    Mode.NULL_RESULT -> null
                    Mode.THROW -> throw IllegalStateException("decoder blew up")
                    Mode.MEASURED -> Result(integratedLufs = -18.0, truePeakDbtp = -1.0)
                }
            }
        }
    }

    private suspend fun runPass(
        provider: StorageVolumeProvider,
        modeFor: (Long) -> Mode,
        markers: ScanAttemptMarkers = NoOpScanAttemptMarkers,
        recording: RecordingMarkers? = null,
        onOpen: (Long) -> Unit = {},
    ) = BackfillPass.run(
        songDao = db.songDao(),
        loudnessDao = db.loudnessMeasurementDao(),
        failureDao = db.loudnessScanFailureDao(),
        broker = LoudnessDecodeBroker(),
        decoderFactory = decoderFactory(modeFor, recording, onOpen),
        governorInputs = { inputs() },
        workerCount = 1,
        volumeProvider = provider,
        attemptMarkers = markers,
    )

    private fun attemptsOf(id: Long) = attempts[id]?.get() ?: 0
    private suspend fun ledgerOf(id: Long) = db.loudnessScanFailureDao().findBySongId(id)

    private val absentLoc = "/storage/ABCD-1234/a.flac"
    private val presentLoc = "/storage/1111-2222/b.flac"

    // TA1: song 1 on the absent volume (would stall if opened), song 2 on a present volume (measures); asserts song 1
    //      is never opened and never charged, and song 2 is measured in the same pass.
    @Test
    fun `an absent-volume track is skipped before the open, uncharged, and the pass continues`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, absentLoc), song(2L, presentLoc)))
        val provider = MutableVolumes(listOf(mounted("1111-2222")))

        runPass(provider, modeFor = { if (it == 1L) Mode.STALL else Mode.MEASURED })

        assertEquals("pre-open skip: never decoded", 0, attemptsOf(1L))
        assertNull(ledgerOf(1L))
        assertNotNull("the pass continued to the next track", db.loudnessMeasurementDao().findBySongId(2L))
    }

    // TA1: the volume is mounted at the pre-open check and unplugged when the decode starts; for each of STALLED
    //      (real loop), a null result (FAILED), and a throw (the catch); asserts one decode and no ledger row, and
    //      that song 2 still measures.
    private fun unpluggedMidDecodeIsNotCharged(mode: Mode) = runBlocking {
        db.songDao().upsert(listOf(song(1L, absentLoc), song(2L, presentLoc)))
        val provider = MutableVolumes(listOf(mounted("ABCD-1234"), mounted("1111-2222")))

        runPass(
            provider,
            modeFor = { if (it == 1L) mode else Mode.MEASURED },
            onOpen = { id -> if (id == 1L) provider.volumes = listOf(mounted("1111-2222")) },
        )

        assertEquals(1, attemptsOf(1L))
        assertNull("no strike on an unplugged volume ($mode)", ledgerOf(1L))
        assertNotNull("the pass continued", db.loudnessMeasurementDao().findBySongId(2L))
    }

    @Test
    fun `a STALLED end on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.STALL)

    @Test
    fun `a FAILED (null) end on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.NULL_RESULT)

    @Test
    fun `a throw on an unplugged volume is not charged`() = unpluggedMidDecodeIsNotCharged(Mode.THROW)

    // TA1: the same three modes with a volume that stays mounted; asserts a charge of 1 for each (as before G2).
    @Test
    fun `a present volume is charged as before at every outcome`() = runBlocking {
        for ((i, mode) in listOf(Mode.STALL, Mode.NULL_RESULT, Mode.THROW).withIndex()) {
            val id = 10L + i
            db.songDao().upsert(listOf(song(id, "/storage/ABCD-1234/p$id.flac")))
            runPass(MutableVolumes(listOf(mounted("ABCD-1234"))), modeFor = { Mode.valueOf(mode.name) })
            assertEquals("mode $mode", 1, ledgerOf(id)?.failCount)
            // park every earlier song so the next iteration's pass has only its own candidate
            db.loudnessScanFailureDao().upsert(ledgerOf(id)!!.copy(parked = true))
        }
    }

    // TA1: a provider that throws and NullStorageVolumeProvider (empty) with an otherwise-absent-looking location;
    //      asserts a charge in both (fail-open).
    @Test
    fun `a throwing provider and an empty provider fail open and charge`() = runBlocking {
        val throwing = object : StorageVolumeProvider {
            override fun getStorageVolumes(): List<VolumeSnapshot> = throw IllegalStateException("down")
        }
        db.songDao().upsert(listOf(song(1L, absentLoc)))
        runPass(throwing, modeFor = { Mode.STALL })
        assertEquals("throwing provider charges", 1, ledgerOf(1L)?.failCount)

        db.songDao().upsert(listOf(song(2L, "abcd-1234:Music/c.flac")))
        runPass(NullStorageVolumeProvider, modeFor = { if (it == 2L) Mode.STALL else Mode.MEASURED })
        assertEquals("empty provider charges", 1, ledgerOf(2L)?.failCount)
    }

    // TA1: a recording marker store; asserts the id is marked during the decode, and the set is empty after the pass,
    //      for a measured track and for a throwing one.
    @Test
    fun `the attempt is marked during the decode and unmarked after, even on a throw`() = runBlocking {
        db.songDao().upsert(listOf(song(1L, presentLoc), song(2L, "/storage/1111-2222/c.flac")))
        val markers = RecordingMarkers()

        runPass(
            MutableVolumes(listOf(mounted("1111-2222"))),
            modeFor = { if (it == 2L) Mode.THROW else Mode.MEASURED },
            markers = markers, recording = markers,
        )

        assertEquals(true, markers.inFlightAtDecode[1L])
        assertEquals(true, markers.inFlightAtDecode[2L])
        assertTrue("nothing left behind", markers.live.isEmpty())
    }

    // TA1: a measured track through the real writer; asserts the row's measuredAtMs is at or above NEWEST_CUTOFF_MS.
    // TA2: a row the scan just wrote never reads as stale. TA3: I17. Honest limit: the writer reads the real
    //      System.currentTimeMillis() (no clock seam; Robolectric does not shadow it), already past the cutoff, so
    //      the floor's own arithmetic is proven in MeasurementRowForTest and the wiring by the source pins.
    @Test
    fun `the measurement the Backfill arm writes is stamped at or above the newest cutoff`() = runBlocking {
        db.songDao().upsert(listOf(song(2L, presentLoc)))

        runPass(MutableVolumes(listOf(mounted("1111-2222"))), modeFor = { Mode.MEASURED })

        val row = db.loudnessMeasurementDao().findBySongId(2L)
        assertNotNull(row)
        assertTrue(row!!.measuredAtMs >= LoudnessMeasurementEntity.NEWEST_CUTOFF_MS)
    }
}
