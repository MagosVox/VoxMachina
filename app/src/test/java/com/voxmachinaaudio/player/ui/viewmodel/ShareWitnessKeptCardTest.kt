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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shared Witness, Amendment B ("Keep the card", the Regent, 2026-11-27): the craft lives in a process-lived owner,
 * not the Activity-scoped view model. Lock `memory/completed/campaign_rite_of_the_shared_witness.md` "### Amendment B", its
 * proof list (Testificator) and invariants B-I1..B-I5.
 *
 * HARNESS POSTURE. Real `PlaybackViewModel`s behind [ShareRig]; a view model's clear is a real clear (`ViewModelStore.clear`,
 * [storedVm]). View model B's rig ATTACHES to A's ([ShareRig.attach]): it wires B's own context, diagnostics and Charta decode,
 * and never resets the owner (a reset would end A's craft). The owner's DAO provider reads a real in-memory Room database;
 * A's own DAOs are bound to the SAME database, so the only thing a job that still read A would trip on is A's `onCleared`
 * nulling. Every latch is minted by the rig and released in `@After` before the owner's reset.
 *
 * NAMED MUTANTS: K1 the craft launched in `viewModelScope` (a clear ends it silently); K2 the job reads the view model's DAOs
 * after the tap (provenance or harvest lost once A is cleared); K3 a cancelled capture fails the craft instead of re-pending;
 * K4 the re-pend builds a fresh request (identity or stamp lost); K5 a per-view-model gate (B's Charta overlaps A's Share
 * decode); K6 the stamp read at the post, not the tap; K7 `shareAvailable` reads a per-view-model craft state (B enabled
 * while A crafts); K8 a foreign cancellation in the owner's scope ends silently (a catch that rethrows a cancellation);
 * K9 (INVERTED BY "CUT THEM", the Regent, 2026-11-27; was "the test reset toasts") a reset-only discrimination kept in the
 * owner (an `isActive` test, or an `ensureActive` placed after the catch: a reset-cancelled job ends silently; an
 * `ensureActive` inside the try is caught and still toasts FAILED, so it is no K9); K10 the craft state and its pending slot
 * held per view model (they die with A's: B finds nothing to take).
 *
 * ISOLATION ("Cut them", Amendment B.7 amended): the reset's bounded join is the whole of the test isolation. A craft the reset
 * cancels while it is at (or still reaches) a cancellable suspension ends as any failed craft does, idle with the failure
 * toast, into its own test's sink during the join (the seams are nulled only after it); a job already past its last
 * suspension when the cancel lands posts Pending or saves as usual. Either way every toast assertion is taken in the test
 * body, before `@After`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShareWitnessKeptCardTest {

    private lateinit var db: AppDatabase
    private val stores = VmStores()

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

    @After
    fun tearDown() {
        releaseShareLatches()
        resetShareOwnerForTest()
        quiesceShareRigs()
        stores.clearAll()
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private fun entity(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
        recordLabel = if (id == 1L) "Kept Label" else "Other Label",
        composer = if (id == 1L) "Kept Composer" else "Other Composer",
    )

    /** View model A's rig (resets the owner, installs its seams), its DAOs and the owner's DAO provider on [db]. */
    private fun rigA(vm: PlaybackViewModel): ShareRig = ShareRig(vm).also { rig ->
        rig.vm.bindSongDaoForTest(db.songDao())
        rig.vm.bindLoudnessMeasurementDaoForTest(db.loudnessMeasurementDao())
        rig.setDaoProvider(db)
        rig.seat(seamSong(1L))
        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)
    }

    /** View model B's rig, attached to [a]'s owner seams and logs (never resetting the owner). */
    private fun rigB(a: ShareRig, vm: PlaybackViewModel = stores.vm()): ShareRig = ShareRig.attach(vm, a).also { rig ->
        rig.vm.bindSongDaoForTest(db.songDao())
        rig.vm.bindLoudnessMeasurementDaoForTest(db.loudnessMeasurementDao())
        rig.seat(seamSong(1L))
        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)
    }

    private fun rowFor(songId: Long) = runBlocking { db.loudnessMeasurementDao().findBySongId(songId) }

    /**
     * TA1: consent on; view model A (its own store) taps Share on song 1; the Share decode parks on the gate; A's store is
     *   CLEARED (its scope cancelled, its DAOs nulled); the decode is released; asserts the craft reaches PENDING, the request
     *   carries [RESULT_A] and song 1's Charta tags ("Kept Label", "Kept Composer"), the harvest row for song 1 is written
     *   (ASSAY_HARVEST, -14.0 LUFS); then view model B's resumed Activity takes and hands back the card: exactly one file, the
     *   toasts [CRAFTING, SAVED] (one SAVED), the state IDLE.
     * TA2: swiping the app away while the card is being measured no longer loses it: the card, with its full Source Details
     *   and tags, is saved when the app is next open, with one "saved" message.
     * TA3: Amendment B ("Keep the card"; B-I1, B-I2; build spec 1-3); proof bullet 1. BITE: K1 (no pending after the clear,
     *   no file, no toast); K2 (no harvest row once A's DAOs are nulled; the provenance is read before the clear, so only the
     *   harvest row bites K2, the tags assertion pins the provider path's content).
     */
    @Test
    fun aViewModelClearedMidAssayStillSavesOneCardDrawnByTheNextViewModel() {
        val (vmA, storeA) = stores.stored()
        val a = rigA(vmA)
        a.setAcquisition(true)
        val written = AtomicInteger(0)
        a.setWriter { written.incrementAndGet(); true }
        val ledger = DecodeLedger()
        val entered = a.latch()
        val release = a.latch()
        assertTrue(a.tapShare(holdingDriver(ledger, entered, release, RESULT_A)))
        assertTrue("the Share decode began", entered.await(5, TimeUnit.SECONDS))

        storeA.clear()
        release.countDown()

        awaitTrue(what = "the craft reaches PENDING after A was cleared") { a.craftState() == SeamCraftState.PENDING }
        val request = a.peekPendingRequest()!!
        assertEquals(1L, request.snapshot.song?.id)
        assertEquals(RESULT_A, request.assay)
        assertEquals("the card carries song 1's Charta tags", "Kept Label", request.snapshot.provenance?.recordLabel)
        assertEquals("Kept Composer", request.snapshot.provenance?.composer)
        awaitTrue(what = "the harvest row for song 1") { rowFor(1L) != null }
        val row = rowFor(1L)!!
        assertEquals(LoudnessProvenance.ASSAY_HARVEST, row.provenance)
        assertEquals(-14.0, row.integratedLufs, 0.0)

        val b = rigB(a)
        b.activityStep { seamCard() }

        assertEquals("exactly one file", 1, written.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), a.toasts())
        assertEquals(SeamCraftState.IDLE, b.craftState())
        assertEquals("one decode", 1, ledger.calls.get())
    }

    /**
     * TA1: view model A's craft has posted its pending render (untaken: the app in the background); A's store is cleared;
     *   view model B's Activity then takes and hands back the card; asserts one file, the toasts [CRAFTING, SAVED], one haptic,
     *   the state IDLE.
     * TA2: a card finished while the app was in the background and then swiped away is saved when the app is next opened.
     * TA3: Amendment B, proof bullet 2; B-I1. BITE: K10 (the pending slot dies with A's state: B finds nothing to take). Not K1:
     *   the craft's launch has ended before the clear (Logis P2-3, Amendment B Veritas).
     */
    @Test
    fun aViewModelClearedWhileTheRenderIsPendingStillSavesOneCard() {
        val (vmA, storeA) = stores.stored()
        val a = rigA(vmA)
        val written = AtomicInteger(0)
        a.setWriter { written.incrementAndGet(); true }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }

        storeA.clear()
        val b = rigB(a)
        assertEquals("B sees A's pending render", SeamCraftState.PENDING, b.craftState())
        b.activityStep { seamCard() }

        assertEquals("exactly one file", 1, written.get())
        assertEquals(listOf("CRAFTING", "SAVED", "HAPTIC"), a.events.toList())
        assertEquals(SeamCraftState.IDLE, b.craftState())
    }

    /**
     * TA1: a pending render is taken (the state RENDERING) and the capture's hand-back is `Result.failure(CancellationException)`
     *   (the Activity paused or ended mid-capture); asserts the state returns to PENDING holding the SAME request object
     *   (`assertSame`) with the same stamp, no toast after CRAFTING, nothing finished or written; the next take returns that
     *   same request, and its hand-back saves exactly one file with one SAVED toast.
     * TA2: pressing Home in the few frames while the picture is taken no longer loses it: the card is saved on return.
     * TA3: Amendment B build spec 4 (B-I5: "a re-pended render is the same request"); supersedes G1.3's failure toast. BITE: K3
     *   (FAILED, IDLE); K4 (a fresh request: `assertSame` or the stamp fails).
     */
    @Test
    fun aCancelledCaptureIsRePendedAsTheSameRequestAndTheNextTakeSavesOnce() {
        val a = rigA(stores.vm())
        val written = AtomicInteger(0)
        a.setWriter { written.incrementAndGet(); true }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }
        val posted = a.peekPendingRequest()!!

        val taken = a.activityCancelledMidCapture()

        assertSame("the take handed out the posted request", posted, taken)
        assertEquals(SeamCraftState.PENDING, a.craftState())
        val rePended = a.peekPendingRequest()!!
        assertSame("the same request by identity", posted, rePended)
        assertEquals("the same stamp", posted.struckAtMillis, rePended.struckAtMillis)
        assertEquals("no toast for a cancelled capture", listOf(SeamToast.CRAFTING), a.toasts())
        assertEquals("nothing finished", 0, a.finished.size)
        assertEquals("nothing written", 0, written.get())

        a.activityStep { seamCard() }

        assertSame("the next take is the same request", posted, a.takenRequests.last())
        assertEquals("exactly one file", 1, written.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), a.toasts())
        assertEquals(SeamCraftState.IDLE, a.craftState())
    }

    /**
     * TA1: a pending render is taken and the capture throws an ordinary exception; asserts the toasts [CRAFTING, FAILED] (one
     *   FAILED), the state IDLE, no pending render, nothing written, Share enabled; a later take returns nothing.
     * TA2: a card that cannot be drawn is reported once, and Share works again.
     * TA3: Amendment B build spec 4 ("Any other failure ends Idle with the failure toast, once"); B-I1. BITE: a re-pend of every
     *   failure (the craft loops, no toast); a double toast.
     */
    @Test
    fun aCaptureThatThrowsEndsWithTheFailureToastOnce() {
        val a = rigA(stores.vm())
        val written = AtomicInteger(0)
        a.setWriter { written.incrementAndGet(); true }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }

        a.activityStep { throw IllegalStateException("capture failed") }

        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts())
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertEquals(0, written.get())
        assertEquals("nothing left to take", null, a.vm.takeShareRender())
        assertTrue(a.awaitAvailable(true))
    }

    /**
     * TA1: view model A's Share decode holds the process gate (parked); view model B opens its Charta on song 2 with a decode
     *   on the same ledger; asserts B's decode does not enter while A's holds the permit; after A is released, B's Charta
     *   decodes and publishes [RESULT_B]; max concurrency across both is 1 and both ran.
     * TA2: opening the Charta on a new screen while a card is still being measured waits for it: one heavy measurement at a
     *   time, as before.
     * TA3: Amendment B build spec 3 (`AssayDecodeGate.shared`, B-I3); proof bullet "the gate". BITE: K5 (per-view-model gates:
     *   B enters at once, maxRunning 2).
     */
    @Test
    fun aChartaDecodeOnViewModelBAndAShareDecodeFromANeverRunAtOnce() {
        val a = rigA(stores.vm())
        val ledger = DecodeLedger()
        val enteredA = a.latch()
        val releaseA = a.latch()
        assertTrue(a.tapShare(holdingDriver(ledger, enteredA, releaseA, RESULT_A)))
        assertTrue(enteredA.await(5, TimeUnit.SECONDS))
        val b = rigB(a)
        b.seat(seamSong(2L))
        val enteredB = b.latch()

        b.openCharta(holdingDriver(ledger, enteredB, openLatch(), RESULT_B))

        assertFalse("B's Charta queues behind A's Share permit", enteredB.await(300, TimeUnit.MILLISECONDS))
        releaseA.countDown()
        awaitTrue(what = "B's Charta publishes") { b.screenResult == RESULT_B }
        awaitTrue(what = "A's pending posted") { a.peekPending() != null }
        assertEquals("never two at once", 1, ledger.maxRunning.get())
        assertEquals("both decodes ran", 2, ledger.calls.get())
    }

    /**
     * TA1: the owner's clock reads T0 = 1_700_000_000_000 at the tap; the Share decode parks; the clock is moved to
     *   T1 = 1_700_000_999_000; the decode is released; asserts the pending request's `struckAtMillis` is T0, not T1.
     * TA2: the time printed on the card is the moment Share was tapped, not when the measurement finished.
     * TA3: Amendment B build spec 5 (B-I4; Errant P2); since the Veritas cure `start` reads the stamp itself, at entry, from the
     *   owner's clock (the facade passes none). BITE: K6 (stamp read at the post: T1); a stamp read from the wall clock rather
     *   than the owner's clock (neither T0 nor T1).
     */
    @Test
    fun theStampIsTheTapsInstantNotThePosts() {
        val a = rigA(stores.vm())
        val t0 = 1_700_000_000_000L
        val t1 = 1_700_000_999_000L
        a.setClock(t0)
        val entered = a.latch()
        val release = a.latch()
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A)))
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        a.setClock(t1)
        release.countDown()
        awaitTrue(what = "pending posted") { a.peekPending() != null }

        assertEquals(t0, a.peekPendingRequest()!!.struckAtMillis)
    }

    /**
     * TA1: view model A's craft is running (decode parked); view model B's screen card is whole; asserts B's `shareAvailable`
     *   is false and a Share tap on B is refused (no second CRAFTING toast, no second decode); after A's craft ends (pending
     *   taken and saved), B's Share is enabled again.
     * TA2: while a card is being crafted, Share stays greyed on every screen, and comes back when the card is saved.
     * TA3: Amendment B build spec 2 (`shareAvailable` combines the owner's flow); proof bullet "Share stays greyed on view
     *   model B". BITE: K7 (B enabled while A crafts, or B's tap starts a second craft).
     */
    @Test
    fun shareStaysGreyedOnViewModelBWhileAsCraftRuns() {
        val a = rigA(stores.vm())
        a.setWriter { true }
        val ledger = DecodeLedger()
        val entered = a.latch()
        val release = a.latch()
        assertTrue(a.tapShare(holdingDriver(ledger, entered, release, RESULT_A)))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val b = rigB(a)

        assertTrue("B's Share is greyed while A's craft runs", b.awaitAvailable(false))
        assertFalse("a tap on B is refused", b.tapShare(holdingDriver(ledger, b.latch(), openLatch(), RESULT_B)))
        assertEquals(listOf(SeamToast.CRAFTING), a.toasts())

        release.countDown()
        awaitTrue(what = "pending posted") { a.peekPending() != null }
        assertTrue("still greyed while pending", b.awaitAvailable(false))
        b.activityStep { seamCard() }

        assertTrue("B un-greys when the craft ends", b.awaitAvailable(true))
        assertEquals("one decode in all", 1, ledger.calls.get())
    }

    /**
     * TA1: a pending render is taken and the card handed back; the finish seam throws a `CancellationException` while the owner's
     *   scope is live (a foreign cancellation); asserts the toasts [CRAFTING, FAILED], the state IDLE and nothing written.
     * TA2: a card cut off by an unexpected stop is reported, never silently lost.
     * TA3: Amendment B build spec 6 as amended, "Cut them" ("every throwable caught in the craft or the finish, a cancellation
     *   included, ends Idle with the failure toast, once"); B-I1. BITE: K8 (a silent end: no FAILED).
     */
    @Test
    fun aForeignCancellationInTheFinishEndsWithTheFailureToast() {
        val a = rigA(stores.vm())
        val written = AtomicInteger(0)
        a.setWriter { written.incrementAndGet(); true }
        a.setFinish { throw java.util.concurrent.CancellationException("foreign") }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }

        a.activityStep { seamCard() }

        awaitTrue(what = "the failure toast") { a.toasts().size >= 2 }
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts())
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertEquals(0, written.get())
    }

    /**
     * TA1: the Share decode throws a `CancellationException` while the owner's scope is live (a foreign cancellation, not a
     *   cancel of the craft); asserts the craft ends with the toasts [CRAFTING, FAILED], the state IDLE and Share enabled.
     * TA2: an unexpected stop during the measurement never strands Share greyed and never loses the card without a word.
     * TA3: Amendment B build spec 6 as amended, "Cut them" ("every throwable caught in the craft or the finish, a cancellation
     *   included, ends Idle with the failure toast, once"); B-I1. BITE: K8 (the start's catch rethrows every cancellation
     *   silently: no FAILED, or the state stuck CRAFTING).
     */
    @Test
    fun aForeignCancellationInTheShareDecodeEndsWithTheFailureToast() {
        val a = rigA(stores.vm())
        assertTrue(a.tapShare(SeamDriver(run = { throw java.util.concurrent.CancellationException("foreign") })))

        awaitTrue(what = "the craft settles") { a.toasts().size >= 2 || a.craftState() == SeamCraftState.PENDING }

        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts())
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertTrue(a.awaitAvailable(true))
    }

    /**
     * INVERTED BY "CUT THEM" (the Regent, 2026-11-27; named; was `theTestResetEndsACraftSilentlyAndLeavesTheOwnerIdle`, which
     *   asserted no toast after CRAFTING).
     * TA1: a craft parked mid-decode (its fake holds the process gate); `resetForTest()` runs on a worker thread (it cancels the
     *   craft's children and joins them, bounded); while it joins, the fake's latch is released, so the cancelled job resumes
     *   with the toast sink still installed; asserts the reset returned, the state is IDLE, the toasts read [CRAFTING, FAILED]
     *   (the reset's cancel is a failure like any other, toasted once into this rig's sink during the join), the gate is free;
     *   then a fresh rig starts and posts a new craft at once, its own sink holding only [CRAFTING] (the reset's FAILED never
     *   reaches the next rig).
     * TA2: (test isolation; no user surface) one test's leftover craft never bleeds into the next.
     * TA3: Amendment B build spec 6-7 as amended, "Cut them" (no reset-only discrimination; "a reset-cancelled job's failure toast
     *   lands in the finished test's sink before the seams are nulled"). BITE: K9-inverted (an `isActive` test kept: the
     *   reset-cancelled job ends silently, no FAILED); a double FAILED; a reset that nulls the seams before its join (FAILED
     *   lost); a reset that leaves the state non-Idle fails the fresh tap.
     */
    @Test
    fun theTestResetEndsACraftWithOneFailureToastDuringItsJoinAndLeavesTheOwnerIdle() {
        val a = rigA(stores.vm())
        val ledger = DecodeLedger()
        val entered = a.latch()
        val release = a.latch()
        assertTrue(a.tapShare(holdingDriver(ledger, entered, release, RESULT_A)))
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val reset = Thread { resetShareOwnerForTest() }.apply { start() }
        awaitTrue(what = "the reset is joining the cancelled craft") {
            reset.state == Thread.State.WAITING || reset.state == Thread.State.TIMED_WAITING
        }
        release.countDown()
        reset.join(5_000)

        assertFalse("the reset returned", reset.isAlive)
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertEquals(
            "the reset-cancelled craft toasts FAILED once, during the join",
            listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts(),
        )
        awaitTrue(what = "the fake left the gate") { ledger.running.get() == 0 }

        val fresh = rigA(stores.vm())
        assertTrue("a new craft starts after the reset", fresh.tapShare(holdingDriver(DecodeLedger(), fresh.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { fresh.peekPending() != null }
        assertNotNull(fresh.peekPendingRequest())
        assertEquals("the reset's FAILED never reaches the next rig", listOf(SeamToast.CRAFTING), fresh.toasts())
        assertEquals("nothing more reached the reset rig", listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts())
    }

    /**
     * TA1: a pending render is taken and the card handed back from a worker thread; the finish seam is held on a latch (so the
     *   finish's job is live); `resetForTest()` runs on another thread and, while it joins, the finish is released; the writer
     *   suspends with a real dispatch (`withContext(Dispatchers.IO)`, as the production MediaStore write), so the cancelled job
     *   throws there; asserts the reset returned, the toasts [CRAFTING, FAILED] (one FAILED, during the join), nothing written,
     *   the card recycled and the state IDLE.
     * TA2: (test isolation; no user surface) the finish's half of the reset behaves as the craft's: one failure, never silence.
     * TA3: Amendment B build spec 6-7 as amended, "Cut them" (no `isActive` test, no `ensureActive`, no recycle guard in the
     *   finish; "the finish recycles the card on every path its body runs"). BITE: K9-inverted at the finish (an `isActive` test in its
     *   catch, or an `ensureActive` placed after the catch: the reset-cancelled finish ends silently, no FAILED); a double
     *   FAILED; the card left unrecycled. Not bitten: an `ensureActive` inside the try before the write (it is caught and
     *   still toasts FAILED, the behaviour this test asserts).
     */
    @Test
    fun theTestResetMidFinishEndsWithOneFailureToastAndTheCardRecycled() {
        val a = rigA(stores.vm())
        val written = AtomicInteger(0)
        a.setSuspendingWriter { kotlinx.coroutines.withContext(Dispatchers.IO) { written.incrementAndGet() } }
        val finishEntered = java.util.concurrent.CountDownLatch(1)
        val releaseFinish = a.latch()
        a.setFinish { finishEntered.countDown(); releaseFinish.await(5, TimeUnit.SECONDS); byteArrayOf(7, 7, 7) }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }
        val request = a.vm.takeShareRender()!!
        val card = seamCard()
        val handBack = Thread { a.vm.completeShareRender(Result.success(card), request.snapshot.cover) }.apply { start() }
        assertTrue("the finish began", finishEntered.await(5, TimeUnit.SECONDS))

        val reset = Thread { resetShareOwnerForTest() }.apply { start() }
        awaitTrue(what = "the reset is joining the cancelled finish") {
            reset.state == Thread.State.WAITING || reset.state == Thread.State.TIMED_WAITING
        }
        releaseFinish.countDown()
        reset.join(5_000)
        handBack.join(5_000)

        assertFalse("the reset returned", reset.isAlive)
        assertEquals(
            "the reset-cancelled finish toasts FAILED once, during the join",
            listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts(),
        )
        assertEquals("nothing written", 0, written.get())
        assertTrue("the card is recycled", card.isRecycled)
        assertEquals(SeamCraftState.IDLE, a.craftState())
    }

    /**
     * TA1: the owner's prerender hook throws a `CancellationException` (a foreign cancellation thrown straight into the craft's
     *   own catch, not through the Share decode); asserts the toasts [CRAFTING, FAILED] (one FAILED), the state IDLE, no
     *   pending render, Share enabled.
     * TA2: an unexpected stop while the card's pieces are gathered never strands Share greyed and never loses the card without
     *   a word.
     * TA3: Amendment B build spec 6 as amended, "Cut them" ("every throwable caught in the craft ..., a cancellation included,
     *   ends Idle with the failure toast, once"); B-I1. BITE: K8 at the start's catch (the `if (t is CancellationException)
     *   throw t` idiom: no FAILED, the state stuck CRAFTING); a double FAILED.
     */
    @Test
    fun aForeignCancellationInThePrerenderEndsWithOneFailureToast() {
        val a = rigA(stores.vm())

        assertTrue(a.tapShareWithPrerenderFailure(java.util.concurrent.CancellationException("foreign")))

        awaitTrue(what = "the craft settles") { a.toasts().size >= 2 || a.craftState() == SeamCraftState.PENDING }
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), a.toasts())
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertEquals(null, a.peekPending())
        assertTrue(a.awaitAvailable(true))
    }

    /**
     * TA1: a pending render is taken and the card handed back; the finish seam returns its bytes; the WRITER seam throws a
     *   `CancellationException` (foreign); asserts the events [CRAFTING, FAILED] (one FAILED, no haptic), the state IDLE, the
     *   finish handed exactly the card, and the card recycled.
     * TA2: a card whose saving is cut off by an unexpected stop is reported once, and Share works again.
     * TA3: Amendment B build spec 6 as amended, "Cut them" ("every throwable caught in ... the finish, a cancellation included,
     *   ends Idle with the failure toast, once"; "the finish recycles the card on every path its body runs"); B-I1. BITE: K8 at
     *   the finish's catch (the writer's cancellation rethrown: no FAILED, the state stuck RENDERING); a double FAILED; a
     *   haptic on the failure path; the card left unrecycled.
     */
    @Test
    fun aForeignCancellationInTheWriteEndsWithOneFailureToastAndTheCardRecycled() {
        val a = rigA(stores.vm())
        a.setSuspendingWriter { throw java.util.concurrent.CancellationException("foreign") }
        assertTrue(a.tapShare(holdingDriver(DecodeLedger(), a.latch(), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { a.peekPending() != null }
        val card = seamCard()

        a.activityStep { card }

        awaitTrue(what = "the failure toast") { a.toasts().size >= 2 }
        assertEquals(listOf("CRAFTING", "FAILED"), a.events.toList())
        assertEquals(SeamCraftState.IDLE, a.craftState())
        assertEquals("the finish was handed exactly the card", listOf(card), a.finished.toList())
        assertTrue("the card is recycled", card.isRecycled)
        assertTrue(a.awaitAvailable(true))
    }
}
