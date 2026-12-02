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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shared Witness, G1: the Share decode's two side effects, through the real [PlaybackViewModel] with real Room
 * and the real [LoudnessDecodeBroker.shared]. Lock section 3 Proof "plus the harvest write for a Share decode, and the broker
 * overlap" and section 5 F3 ("The consent-gated loudness write runs for the measured song as on any decode; keyed by song
 * id, never the playing one"; "A Share decode of a song not playing holds the scanner's halt for its whole life").
 * Production names behind [ShareRig] (ShareWitnessSeams.kt).
 *
 * AMENDMENT B (migrated, named; lock proof "`ShareWitnessHarvestAndBrokerTest` migrated to the DAO provider"): the Share decode's
 * harvest and provenance read through the process-lived owner's ONE DAO provider (`ShareWitnessCraft.databaseForTest`, defaulting
 * to `AppDatabase.getInstance`), set here by [ShareRig.setDaoProvider] to the test's in-memory database. The three Share-only
 * tests bind NO view-model DAO, so the provider is the only path by which a row can land (a job that still read the view model's
 * DAOs writes nothing and fails); the Charta-and-Share overlap test binds the view model's DAOs too, since the Charta's harvest
 * keeps them (Amendment B.3). Each of the three can still fail: consent ignored ([withoutConsentAShareDecodeWritesNoLoudnessRow],
 * H2), the wrong song harvested ([aShareDecodeHarvestsTheTappedSongNotThePlayingOne], H1), a throwing harvest that costs the
 * card its figures ([aThrowingHarvestStillYieldsTheSourceDetails], with a positive control that the provider was asked for the
 * harvest and that the harvest threw). Since the Veritas cure the owner harvests through the one shared re-read-and-harvest
 * helper (`harvestAssayForSong`, `AssayHarvest.kt`) and reads the provenance through the one shared read
 * (`readChartaProvenance`), both also called by the Charta; these tests drive them through the owner.
 *
 * NAMED MUTANTS: H1 the harvest keys on the playing song at completion time (the loudness row lands on song B);
 * H2 the harvest ignores consent; H3 the Share job takes no broker token (the scanner is not halted during a Share
 * decode); H4 the Share job's token is never finished (the halt leaks).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShareWitnessHarvestAndBrokerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetShareOwnerForTest()
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        runBlocking { db.songDao().upsert(listOf(entity(1L), entity(2L))) }
    }

    /** Amendment B.7: every fake's latch opened, the owner reset, then the database closed and Main restored. */
    @After
    fun tearDown() {
        releaseShareLatches()
        resetShareOwnerForTest()
        quiesceShareRigs()
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun entity(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    /** The owner's DAO provider on [db]; the view model's own DAOs bound only when [chartaDaos] (the Charta's harvest keeps them). */
    private fun boundRig(chartaDaos: Boolean = false): ShareRig {
        val rig = ShareRig()
        rig.setDaoProvider(db)
        if (chartaDaos) {
            rig.vm.bindSongDaoForTest(db.songDao())
            rig.vm.bindLoudnessMeasurementDaoForTest(db.loudnessMeasurementDao())
        }
        rig.seat(seamSong(1L))
        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)
        return rig
    }

    private fun rowFor(songId: Long) = runBlocking { db.loudnessMeasurementDao().findBySongId(songId) }

    /**
     * TA1: with consent on, taps Share on song 1, skips to song 2 (so song 2 is the playing song when the decode lands), lets
     *   the decode return a sealed result (-14.0 LUFS, -1.0 dBTP); asserts a loudness row exists for song 1 with provenance
     *   ASSAY_HARVEST and exactly those figures, and NO row for song 2.
     * TA2: measuring a song for the Gallery card also remembers its loudness for that same song (so its Charta, volume
     *   levelling and the scanner benefit), and never attaches those figures to whatever happens to be playing.
     * TA3: lock F3 (the consent-gated AssayHarvest "keyed by song id, never the playing one"); section 4 ("A Share-started
     *   Assay behaves as a Charta-started one: it may write the consent-gated loudness row"). BITE: H1 writes song 2 (or
     *   nothing for song 1); a Share that never harvests fails the row assertion.
     */
    @Test
    fun aShareDecodeHarvestsTheTappedSongNotThePlayingOne() {
        val rig = boundRig()
        rig.setAcquisition(true)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        rig.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        rig.skipTo(seamSong(2L))

        release.countDown()
        awaitTrue(what = "harvest row for song 1") { rowFor(1L) != null }

        val row = rowFor(1L)
        assertNotNull(row)
        assertEquals(LoudnessProvenance.ASSAY_HARVEST, row!!.provenance)
        assertEquals(-14.0, row.integratedLufs, 0.0)
        assertEquals(-1.0, row.truePeakDbtp, 0.0)
        assertNull("the playing song is not the measured song", rowFor(2L))
    }

    /**
     * TA1: the same craft with consent OFF; asserts the card is still produced (pending render) and no loudness row is written.
     * TA2: a listener who has not opted in to background loudness measurement has nothing written to their library by Share.
     * TA3: lock F3 / section 4 ("consent-gated"); INV-19 in spirit (nothing unbidden). BITE: H2 writes a row.
     */
    @Test
    fun withoutConsentAShareDecodeWritesNoLoudnessRow() {
        val rig = boundRig()
        rig.setAcquisition(false)

        rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertNull(rowFor(1L))
        assertNull(rowFor(2L))
    }

    /**
     * TA1: with consent on, the database is CLOSED while the Share decode is parked, so the harvest write after the decode throws;
     *   asserts the pending render still carries the decode's sealed figures ([RESULT_A]) and the craft is not stuck.
     * TA2: a failure to remember the track's loudness never costs the listener the card's Source Details section.
     * TA3: cure round ("A throwing harvest still yields section IV"); lock F3 (the harvest is a side effect of the decode, never
     *   a condition of the card). BITE: a harvest that throws inside the same try as the decode turns the card into one without
     *   section IV (`assay == null`) and fails the equality.
     */
    @Test
    fun aThrowingHarvestStillYieldsTheSourceDetails() {
        val rig = boundRig()
        rig.setAcquisition(true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val askedBeforeTheHarvest = rig.daoProviderCalls
        db.close()

        release.countDown()
        awaitTrue(what = "pending posted despite the harvest failure") { rig.peekPending() != null }

        assertEquals(SeamPending(songId = 1L, assay = RESULT_A), rig.peekPending())
        assertTrue(
            "positive control: the harvest asked the owner's DAO provider after the decode (so it did run, and threw)",
            rig.daoProviderCalls > askedBeforeTheHarvest,
        )
        assertTrue(
            "positive control: the harvest threw on the closed database (the owner logged it with its throwable)",
            org.robolectric.shadows.ShadowLog.getLogsForTag("ShareWitness").any { it.throwable != null && it.msg.contains("harvest") },
        )
    }

    /**
     * TA1: with consent on, a Share decode of song 1 parked mid-decode while the player has moved to song 2; asserts the
     *   broker's `assayInFlight` is true and song 1 is refused to the scanner during the decode, and both clear after it
     *   ends (success path), and again after a decode that throws.
     * TA2: the library scanner stays out of the way while the card's measurement runs, then resumes; a crash in the
     *   measurement never leaves it halted.
     * TA3: lock F3 (the broker counts each decode; "A Share decode of a song not playing holds the scanner's halt for its
     *   whole life"); INV-15. BITE: H3 (no token) fails the in-flight assertion; H4 (never finished) fails the clear assertion.
     */
    @Test
    fun aShareDecodeHoldsTheScannersHaltForItsWholeLifeAndReleasesIt() {
        val broker = LoudnessDecodeBroker.shared
        val rig = boundRig()
        rig.setAcquisition(true)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        try {
            rig.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A, throwAfterRelease = true))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            rig.skipTo(seamSong(2L))

            assertTrue("the halt holds during the decode", broker.assayInFlight)
            assertFalse("the tapped song is refused to the scanner", broker.tryClaimForScan(1L))

            release.countDown()
            awaitTrue(what = "halt released after a throwing decode") { !broker.assayInFlight }
            assertTrue("and the song is claimable again", broker.tryClaimForScan(1L))
            broker.releaseScanClaim(1L)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /**
     * TA1: with consent on, the Charta decodes song 1 and a Share decode of song 1 is tapped meanwhile; whichever ends first,
     *   `assayInFlight` stays true until the second ends (here: the Charta ends first, then Share).
     * TA2: opening the Charta and tapping Share on one track never lets the scanner resume under a measurement still reading
     *   the file.
     * TA3: lock F3 "The broker counts each decode, not each song"; INV-15. BITE: with the song-only token (base), the
     *   first finish clears the halt and the in-flight assertion fails.
     */
    @Test
    fun aChartaDecodeAndAShareDecodeOfOneSongHoldTheHaltUntilTheLastEnds() {
        val broker = LoudnessDecodeBroker.shared
        val rig = boundRig(chartaDaos = true)
        rig.setAcquisition(true)
        val chartaEntered = CountDownLatch(1)
        val chartaRelease = CountDownLatch(1)
        val shareRelease = CountDownLatch(1)
        try {
            rig.openCharta(holdingDriver(DecodeLedger(), chartaEntered, chartaRelease, RESULT_A))
            assertTrue(chartaEntered.await(5, TimeUnit.SECONDS))
            rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), shareRelease, RESULT_A))
            // The Share job reaches its decode (and so holds its own broker token) only after its prerender; wait for the decode
            // hook to be called by the Share job (it then queues on the gate behind the Charta's permit). Releasing the Charta
            // earlier would let a late-starting Share job legitimately reuse the Charta's published result and take no token.
            awaitTrue(what = "the Share job's decode is queued on the gate") { rig.hookLog.size >= 2 }
            assertTrue(broker.assayInFlight)

            chartaRelease.countDown()
            awaitTrue(what = "Charta result published") { rig.screenResult == RESULT_A }

            assertTrue("the Share decode still lives (parked): the halt must hold; craft=${rig.craftState()} toasts=${rig.toasts()} hooks=${rig.hookLog}", broker.assayInFlight)
            assertFalse("song 1 still refused to the scanner", broker.tryClaimForScan(1L))
        } finally {
            // Leave the process-wide broker quiescent for the next test class.
            chartaRelease.countDown()
            shareRelease.countDown()
            awaitTrue(what = "broker quiescent") { !broker.assayInFlight }
        }
    }
}
