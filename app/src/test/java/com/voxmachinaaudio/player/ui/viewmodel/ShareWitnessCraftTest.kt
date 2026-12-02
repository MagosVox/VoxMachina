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

import com.voxmachinaaudio.player.audio.assay.AssayResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shared Witness, G1 (cure round): the craft (Share) path through the REAL [PlaybackViewModel] with an injected
 * decode. Lock `memory/completed/campaign_rite_of_the_shared_witness.md` section 3 Proof (craft path, skip cases, the Share
 * decode never reaches `assayResult`, a failed Assay, render failures, lifecycle) and section 5 F3.
 *
 * THE HAND-OFF (cure round; Amendment B): four states, Idle / Crafting / Pending / Rendering, owned since Amendment B by the
 * process-lived `ShareWitnessCraft` (the view model forwards). The resumed Activity takes Pending with ONE CAS (Pending ->
 * Rendering(request)), captures, and hands the card (or the throwable) back; the owner finishes, writes, fires the toast and
 * returns to Idle. Amendment B.4 (supersedes the cure round's "There is no Rendering state" and "An Activity destroyed
 * mid-render ends with the failure toast"): a capture the Activity stops is re-pended, the same request by identity.
 * `canShareNow` is gone: a tap is `startShareWitness()` and the test asserts its OUTCOME.
 *
 * HARNESS POSTURE. A real `PlaybackViewModel()` and an injected `decode` (the `SlotLeakTest` posture), not a hand mirror of the
 * VM's logic. Every production name is behind [ShareRig] (ShareWitnessSeams.kt).
 * Fakes acquire the gate the production seam hands them (since Amendment B the process gate, `AssayDecodeGate.shared`, for
 * the Charta and the Share alike) as the real driver does, so "the same single-permit gate" is observable as
 * [DecodeLedger.maxRunning]. Expected values are hand-built literals.
 *
 * NAMED MUTANTS:
 *  M1 the Share job publishes to the screen's `assayResult` / `assayProgress`; M2 a skip cancels the Share job; M3 the Share job
 *  builds its own gate; M4 the "saved" toast fires before the write or twice; M5 a failure leaves the craft non-Idle;
 *  M6 the Share job joins or adopts a Charta decode; M7 the `shareCardWhole` re-check at the tap is deleted; M8 the
 *  Idle -> Crafting CAS is deleted (a second tap starts a second craft); M9 a render throwable of the Error class (OOM) escapes
 *  the VM's finally; M10 the craft's catch narrowed to Exception (an OOM in the prerender strands the craft); M11 a non-atomic take.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class ShareWitnessCraftTest {

    private val songA = seamSong(1L)
    private val songB = seamSong(2L)
    private val songC = seamSong(3L)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetShareOwnerForTest()
    }

    /** Amendment B.7: every fake's release latch opened, then the owner reset (its bounded join), then the rigs' view-model scopes ended, then Main restored. */
    @After
    fun tearDown() {
        releaseShareLatches()
        resetShareOwnerForTest()
        quiesceShareRigs()
        Dispatchers.resetMain()
    }

    private fun rigPlaying(song: com.voxmachinaaudio.player.data.Song): ShareRig =
        ShareRig().also {
            it.seat(song)
            it.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)
        }

    /** A rig whose craft has landed: a pending render for song 1 posted and untaken. */
    private fun readyToRender(): ShareRig {
        val rig = rigPlaying(songA)
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        return rig
    }

    /**
     * TA1 (what tested): seats song A, taps Share with a decode returning [RESULT_A]; asserts the tap started a craft, a
     *   CRAFTING toast at once, the state CRAFTING while the decode parks and the composed flag greyed; then a pending render
     *   for song 1 carrying exactly [RESULT_A] with NO "saved" toast yet; the Activity's step renders, the VM writes (once) and
     *   the toasts read [CRAFTING, SAVED] only after the write; the state is IDLE and Share is enabled again.
     * TA2 (user-observable): tapping Share says the card is being crafted, the player stays usable, and "saved to the Gallery"
     *   appears only after the picture has been written.
     * TA3 (semantics): lock G1.7 ("never waits"; "the saved toast fires only after the file exists"), section 5 F3. BITE: M4 (SAVED
     *   before the write, or at pending-post) fails the pre-write toast assertion; a Share that skips the decode fails the figure
     *   equality; M5 fails the Idle assertion.
     */
    @Test
    fun tapRunsTheAssayThenOneCardIsSavedAndTheSavedToastFollowsTheWrite() = runBlocking {
        val rig = rigPlaying(songA)
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val ledger = DecodeLedger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        assertTrue("a Share tap starts a craft", rig.tapShare(holdingDriver(ledger, entered, release, RESULT_A)))

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(SeamCraftState.CRAFTING, rig.craftState())
        assertEquals(listOf(SeamToast.CRAFTING), rig.toasts())
        assertTrue("Share is greyed while a craft runs", rig.awaitAvailable(false))

        release.countDown()
        awaitTrue(what = "pending render posted") { rig.peekPending() != null }
        assertEquals(SeamCraftState.PENDING, rig.craftState())
        assertEquals(SeamPending(songId = 1L, assay = RESULT_A), rig.peekPending())
        assertEquals("no saved toast before the write", listOf(SeamToast.CRAFTING), rig.toasts())
        assertEquals(0, writes.get())

        rig.activityStep { seamCard() }

        assertEquals("one write", 1, writes.get())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertTrue("Share un-greys at the end of the craft", rig.awaitAvailable(true))
        assertEquals("one decode for one tap", 1, ledger.calls.get())
    }

    /**
     * TA1: the Charta has measured song A (its decode published [RESULT_A] to the screen); Share is then tapped on A with a
     *   decode that records any call; asserts no decode ran and the pending render carries the Charta's figures.
     * TA2: when the listener has already opened the Charta on this track, Share does not make them wait 15-20 s again.
     * TA3: lock F3 "Reuse, without adoption" (a published result for the tapped song, slot holding that song, is taken at
     *   once). BITE: a Share that always decodes fails the call count; M6 fails when the screen result is ignored.
     */
    @Test
    fun aResultAlreadyOnTheScreenForTheTappedSongIsUsedAtOnceWithoutADecode() {
        val rig = rigPlaying(songA)
        val chartaLedger = DecodeLedger()
        rig.openCharta(holdingDriver(chartaLedger, CountDownLatch(1), openLatch(), RESULT_A))
        awaitTrue(what = "Charta publishes A") { rig.screenResult == RESULT_A }
        val shareLedger = DecodeLedger()

        rig.tapShare(holdingDriver(shareLedger, CountDownLatch(1), openLatch(), RESULT_B))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals("the screen's result, not a fresh decode", SeamPending(1L, RESULT_A), rig.peekPending())
        assertEquals("Share decoded nothing", 0, shareLedger.calls.get())
    }

    /**
     * TA1: taps Share on A (decode parked on the gate), the player skips to B and then to C, then the decode is released;
     *   asserts the pending render is song 1 with [RESULT_A] and the screen's `assayResult` and `assayProgress` never moved.
     * TA2: Share on a track, then skipping on, still ends with the card of the track that was tapped, with its own figures.
     * TA3: lock F3 "A skip never touches it"; "The screen never sees it". BITE: M2 (a skip cancels the job) fails the pending
     *   assertion; M1 fails the screen-null assertions.
     */
    @Test
    fun aSkipAndASecondSkipLeaveTheShareDecodeFinishingOnTheTappedSong() {
        val rig = rigPlaying(songA)
        val ledger = DecodeLedger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.tapShare(holdingDriver(ledger, entered, release, RESULT_A))
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        rig.skipTo(songB)
        rig.skipTo(songC)
        release.countDown()
        awaitTrue(what = "pending posted after two skips") { rig.peekPending() != null }

        assertEquals(SeamPending(songId = 1L, assay = RESULT_A), rig.peekPending())
        assertNull("the Share decode never reaches the screen's result", rig.screenResult)
        assertNull("nor its progress", rig.screenProgress)
        assertEquals("exactly one decode ran", 1, ledger.calls.get())
    }

    /**
     * TA1: Share on A parked on the gate; skip to B; the Charta is opened on B; asserts B's decode does not enter while A's
     *   holds the gate and the screen shows no result or progress in that wait; after A is released the Charta decodes B and
     *   publishes [RESULT_B]; a collector over `assayResult` never saw [RESULT_A]; the pending render is A's; the two decodes
     *   never overlapped (max concurrency 1).
     * TA2: opening the Charta on the new track during the wait shows only that track's own loading and figures, never the tapped
     *   song's, and the app never runs two heavy measurements at once.
     * TA3: lock F3 ("A Charta opened during the wait queues behind the Share decode on the gate"; "No result of one song can reach
     *   another song's Charta"). BITE: M1 fails the collector assertion; M3 fails `maxRunning`; a Charta that does not queue
     *   fails the not-entered assertion.
     */
    @Test
    fun aChartaOpenedOnTheNewTrackQueuesBehindTheShareDecodeAndShowsOnlyItsOwnFigures() {
        val rig = rigPlaying(songA)
        val ledger = DecodeLedger()
        val enteredA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val enteredB = CountDownLatch(1)
        val seen = CopyOnWriteArrayList<AssayResult?>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { rig.vm.assayResult.collect { seen.add(it) } }
        try {
            rig.tapShare(holdingDriver(ledger, enteredA, releaseA, RESULT_A))
            assertTrue(enteredA.await(5, TimeUnit.SECONDS))
            rig.skipTo(songB)
            rig.openCharta(holdingDriver(ledger, enteredB, openLatch(), RESULT_B))

            assertFalse("B queues behind A's permit", enteredB.await(300, TimeUnit.MILLISECONDS))
            assertNull("no result on the screen while queued", rig.screenResult)
            assertNull("no progress fraction until the Charta's own decode starts", rig.screenProgress)

            releaseA.countDown()
            awaitTrue(what = "Charta publishes B") { rig.screenResult == RESULT_B }
            awaitTrue(what = "pending posted") { rig.peekPending() != null }

            assertEquals(SeamPending(songId = 1L, assay = RESULT_A), rig.peekPending())
            assertFalse("the tapped song's figures never reached the screen", seen.contains(RESULT_A))
            assertEquals("two decodes, never at once", 1, ledger.maxRunning.get())
            assertEquals(2, ledger.calls.get())
        } finally {
            scope.cancel()
        }
    }

    /**
     * TA1: the Charta decodes A (parked), Share is tapped on A, the player skips to B; asserts Share started its OWN decode and
     *   its pending render carries the figures its own decode returned ([RESULT_B], chosen to differ from the Charta's).
     * TA2: whatever the Charta is doing, Share's card is the one its own measurement produced for the tapped song.
     * TA3: lock F3 "Share starts its own job, even when a Charta decode for the same song is in flight". BITE: M6 (adoption)
     *   fails the ledger count or the figures.
     */
    @Test
    fun shareStartsItsOwnJobEvenWhileAChartaDecodeOfTheSameSongIsInFlight() {
        val rig = rigPlaying(songA)
        val chartaLedger = DecodeLedger()
        val chartaEntered = CountDownLatch(1)
        val chartaRelease = CountDownLatch(1)
        rig.openCharta(holdingDriver(chartaLedger, chartaEntered, chartaRelease, RESULT_A))
        assertTrue(chartaEntered.await(5, TimeUnit.SECONDS))
        val shareLedger = DecodeLedger()

        rig.tapShare(holdingDriver(shareLedger, CountDownLatch(1), openLatch(), RESULT_B))
        rig.skipTo(songB)
        chartaRelease.countDown()
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals(SeamPending(songId = 1L, assay = RESULT_B), rig.peekPending())
        assertEquals("Share ran its own decode", 1, shareLedger.calls.get())
    }

    /**
     * TA1: Share on A, skip to B, return to A, open the Charta on A; asserts the Charta decodes (its driver runs) and
     *   publishes its result to the screen as it does today.
     * TA2: after a Share and a round trip, the Charta on the track still measures and shows its figures.
     * TA3: lock F3 "The Charta is never stranded". BITE: a Share that left the slot claimed makes `triggerAssay` take its
     *   cache-hit return and never decode.
     */
    @Test
    fun theChartaOnTheTappedSongStillDecodesAndPublishesAfterAShareAndARoundTrip() {
        val rig = rigPlaying(songA)
        val shareLedger = DecodeLedger()
        rig.tapShare(holdingDriver(shareLedger, CountDownLatch(1), openLatch(), RESULT_A))
        rig.skipTo(songB)
        rig.skipTo(songA)
        awaitTrue(what = "share card ready") { rig.peekPending() != null }
        val chartaLedger = DecodeLedger()

        rig.openCharta(holdingDriver(chartaLedger, CountDownLatch(1), openLatch(), RESULT_A))

        awaitTrue(what = "Charta publishes A") { rig.screenResult == RESULT_A }
        assertEquals("the Charta ran its own decode", 1, chartaLedger.calls.get())
    }

    /**
     * TA1: Share on A while the Charta slot is EMPTY (generation 0: after a skip and from a cold start); asserts
     *   `assayResult` and `assayProgress` stay null (and no progress fraction was ever emitted) once the decode returns.
     * TA2: a Share in the background never makes the Charta's loading ring jump or its rows fill in for a song it is not on.
     * TA3: lock F3 (a Share call carrying no generation would publish into the screen whenever the slot is EMPTY). BITE: M1
     *   (the core called through the Charta's wrapper with generation 0) writes RESULT_A to the screen and fails. (The production
     *   decode hook carries no progress sink, so the progress half asserts only that the flow never leaves null.)
     */
    @Test
    fun theShareDecodeNeverPublishesToTheScreenEvenWhenTheSlotIsEmpty() {
        val rig = rigPlaying(songA)
        rig.skipTo(songB)
        rig.skipTo(songA)
        val progressSeen = CopyOnWriteArrayList<Float?>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { rig.vm.assayProgress.collect { progressSeen.add(it) } }
        try {
            rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A))
            awaitTrue(what = "pending posted") { rig.peekPending() != null }

            assertNull(rig.screenResult)
            assertNull(rig.screenProgress)
            assertTrue("no progress fraction ever reached the screen: $progressSeen", progressSeen.none { it != null })
        } finally {
            scope.cancel()
        }
    }

    /**
     * TA1: the decode returns null (the driver's answer for a file it cannot open or decode); asserts the craft still produces
     *   a pending render for song 1 with `assay == null` (a card without Source Details); the Activity's step renders, the VM
     *   writes, and the state is IDLE with Share enabled.
     * TA2: a track whose measurement fails can still be shared: the card has no Source Details section; no track is unshareable.
     * TA3: lock F3 "A failed Assay still yields a card" (ruled: a card without section IV, the saved toast, Share un-greyed).
     *   BITE: M5 (no pending on a null result) leaves the craft stuck; a card that fabricates figures fails the null assertion.
     */
    @Test
    fun aFailedAssayYieldsACardWithoutSourceDetailsAndShareUngreys() = runBlocking {
        val rig = rigPlaying(songA)
        rig.setWriter { true }
        rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), result = null))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals(SeamPending(songId = 1L, assay = null), rig.peekPending())
        rig.activityStep { seamCard() }

        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: the Share decode throws; asserts NO exception reaches the uncaught handler (the Share job catches and logs it), the
     *   craft still ends with a pending render carrying no figures, and the broker's assay slot is not left held (consented
     *   listener). The Charta decode's own throw path is unchanged and is pinned by `PlaybackViewModelAssaySlotLeakTest` ("the
     *   function must propagate the exception, not swallow it"), which stays green beside this test.
     * TA2: a crash in the measurement never strands Share greyed, never crashes the app, and never keeps the library scanner
     *   halted; the card is simply saved without Source Details.
     * TA3: lock F3 as amended ("a throwing Share decode is caught and logged and gives a card without section IV"); INV-15 (the
     *   slot is always released). BITE: a missing catch lets the throw reach the uncaught handler; a missing `finally` leaves the
     *   state CRAFTING or the broker held.
     */
    @Test
    fun aThrowingAssayStillEndsTheCraftAndReleasesTheBroker() {
        val broker = com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared
        val rig = rigPlaying(songA)
        rig.setAcquisition(true)
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A, throwAfterRelease = true))
            awaitTrue(what = "pending posted after a throw") { rig.peekPending() != null }

            assertEquals(SeamPending(songId = 1L, assay = null), rig.peekPending())
            assertFalse("the broker's slot is not left held", broker.assayInFlight)
            assertTrue("no exception may reach the uncaught handler: $uncaught", uncaught.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /**
     * TA1: the prerender step (cover, QR, barcode) throws before any render is posted; asserts no pending render exists, the
     *   toasts are [CRAFTING, FAILED], the state is IDLE and Share is enabled.
     * TA2: if the card cannot be built, the listener is told so in a plain toast and Share is usable again.
     * TA3: lock G1.7 ("A failure before the render (the coroutine's own `finally`) ends the craft the same way. No path leaves
     *   Share greyed."). BITE: M5.
     */
    @Test
    fun aFailureBeforeTheRenderFiresTheFailureToastAndUngreysShare() {
        val rig = rigPlaying(songA)

        rig.tapShareWithPrerenderFailure()
        awaitTrue(what = "craft ends") { rig.craftState() == SeamCraftState.IDLE }

        assertNull(rig.peekPending())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * The whole path with the finish seam's PNG bytes [bytes] (G2: the Activity hands back a small test card bitmap, which the
     * finish seam turns into [bytes]): tap -> Pending -> take -> complete(success(card), cover); asserts the seam was handed exactly
     * that card, one SAVED toast, Idle.
     */
    private fun fullPathSavesOnce(rig: ShareRig, bytes: ByteArray) {
        rig.setFinish { bytes.copyOf() }
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        val request = rig.vm.takeShareRender()
        assertEquals(1L, request!!.snapshot.song!!.id)
        val card = seamCard()
        rig.vm.completeShareRender(Result.success(card), request.snapshot.cover)
        awaitTrue(what = "craft ends") { rig.craftState() == SeamCraftState.IDLE }
        awaitTrue(what = "saved toast") { rig.toasts().size >= 2 }

        assertEquals("exactly one saved toast", listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals("the finish seam was handed exactly the captured card, once", listOf(card), rig.finished.toList())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: the whole path through the real VM with the fake writer: `startShareWitness()` -> Pending -> `takeShareRender()` ->
     *   `completeShareRender(Result.success(card), cover)`; asserts exactly one write carrying exactly the finish seam's bytes, toasts
     *   [CRAFTING, SAVED] (one SAVED), state IDLE, Share enabled.
     * TA2: one tap yields one saved picture and one "saved" toast.
     * TA3: lock G1.7 (the VM writes and toasts, returns to Idle in its finally). BITE: M4 (SAVED twice or before the write), M5,
     *   a write that is skipped or doubled (writes != 1), bytes not handed through.
     */
    @Test
    fun theWholePathWithTheFakeWriterWritesOnceAndToastsSavedOnce() {
        val rig = rigPlaying(songA)
        val written = CopyOnWriteArrayList<List<Byte>>()
        rig.setWriter { written += it.toList(); true }

        fullPathSavesOnce(rig, byteArrayOf(4, 5, 6))

        assertEquals(listOf(listOf<Byte>(4, 5, 6)), written.toList())
    }

    /**
     * TA1: the same whole path with NO writer seam: the VM calls the real `SanctumShareWriter.writePngToMediaStore` against a
     *   recording fake media provider; asserts one insert on the Images collection (`image/png`, `Pictures/VoxMachina/`,
     *   IS_PENDING 1), one update clearing IS_PENDING, the file bytes equal the payload, no delete, toasts [CRAFTING, SAVED],
     *   state IDLE.
     * TA2: the card lands in the Gallery exactly once and only then does "saved" appear.
     * TA3: lock G1.6 / G1.7 (the real write path and the saved toast after the file exists). BITE: a VM that skips the real writer,
     *   writes twice, or fires SAVED without a successful write fails the insert/update/bytes assertions.
     */
    @Test
    fun theWholePathThroughTheRealWriterAndAFakeMediaProviderSavesOnce() {
        org.robolectric.Robolectric.setupContentProvider(
            com.voxmachinaaudio.player.share.RecordingMediaProvider::class.java, "media",
        )
        com.voxmachinaaudio.player.share.MediaRecorder.reset(
            insertResult = android.net.Uri.parse("content://media/external_primary/images/media/7"),
        )
        val rig = rigPlaying(songA)

        fullPathSavesOnce(rig, byteArrayOf(9, 8, 7))

        val rec = com.voxmachinaaudio.player.share.MediaRecorder
        val (insertUri, values) = rec.inserts.single()
        assertEquals("content://media/external_primary/images/media", insertUri.toString())
        assertEquals("image/png", values.getAsString(android.provider.MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Pictures/VoxMachina/", values.getAsString(android.provider.MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(android.provider.MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, rec.updates.single().second.getAsInteger(android.provider.MediaStore.MediaColumns.IS_PENDING))
        assertEquals(listOf<Byte>(9, 8, 7), rec.files.single().readBytes().toList())
        assertTrue("no orphan delete on a good write", rec.deletes.isEmpty())
    }

    /**
     * TA1: the prerender step throws an OutOfMemoryError (an Error: a cover or barcode bitmap too large); asserts the craft ends
     *   with the toasts [CRAFTING, FAILED], no pending render, the state IDLE and Share enabled.
     * TA2: a card whose pieces cannot be allocated never leaves Share greyed forever and never kills the craft silently.
     * TA3: cure round ("the craft catches Throwable"); lock G1.7 ("No path leaves Share greyed"). BITE: M10 (the craft's catch
     *   narrowed to `Exception`) lets the Error escape the launch: the state stays CRAFTING and FAILED never fires.
     */
    @Test
    fun anOutOfMemoryInThePrerenderEndsTheCraftWithTheFailureToast() {
        val rig = rigPlaying(songA)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        try {
            rig.tapShareWithPrerenderFailure(OutOfMemoryError("bitmap too large"))
            awaitTrue(what = "craft ends") { rig.craftState() == SeamCraftState.IDLE }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }

        assertNull(rig.peekPending())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: with a render pending, `takeShareRender()` is called twice; asserts the first returns the request (song 1,
     *   [RESULT_A]) and the state is RENDERING (Share greyed), and the second returns null and changes nothing.
     *   AMENDMENT B (changed, named): the take now moves Pending -> Rendering(request), no longer Pending -> Crafting (lock
     *   Amendment B.4, superseding G2.1's "no longer holds the request once taken"); the assertion reads RENDERING.
     * TA2: a card is rendered at most once, however many screens ask for it.
     * TA3: lock G1.7 (the take is one compare-and-set), Amendment B.4 (Pending -> Rendering), B-I5. BITE: M11 (a take that reads
     *   Pending without the swap, or swaps without comparing) returns the request twice; a take that leaves the state Pending
     *   fails the RENDERING assertion.
     */
    @Test
    fun aSecondTakeOfOnePendingRenderReturnsNull() {
        val rig = readyToRender()

        val first = rig.vm.takeShareRender()
        val second = rig.vm.takeShareRender()

        assertEquals(1L, first!!.snapshot.song!!.id)
        assertEquals(RESULT_A, first.assay)
        assertNull("the request is handed out once", second)
        assertEquals("Amendment B: the take moves to RENDERING", SeamCraftState.RENDERING, rig.craftState())
        assertTrue("Share stays greyed through the render", rig.awaitAvailable(false))
        rig.vm.completeShareRender(Result.failure(IllegalStateException("test cleanup")), first.snapshot.cover)
        awaitTrue(what = "craft ends") { rig.craftState() == SeamCraftState.IDLE }
    }

    /**
     * TA1: the Activity's render throws an ordinary exception; asserts no write happened, the toasts are [CRAFTING, FAILED], the
     *   state is IDLE and Share is enabled.
     * TA2: when the picture cannot be drawn the listener sees a failure toast, nothing is half-saved, and Share works again.
     * TA3: lock G1.7 (a `composeOffscreen` throw ends the craft; the VM alone returns to idle, un-greys and fires the toast).
     *   BITE: M5, M4 (SAVED on a failed render).
     */
    @Test
    fun aRenderThrowFiresTheFailureToastAndUngreysShare() = runBlocking {
        val rig = readyToRender()
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }

        rig.activityStep { throw IllegalStateException("render failed") }

        assertEquals("nothing was written", 0, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: the Activity's render throws an OutOfMemoryError (an Error, not an Exception: a tall card's bitmap); asserts the craft
     *   still ends with the failure toast, the state IDLE and Share enabled, and nothing was written.
     * TA2: a card too large to draw never leaves Share greyed and never crashes the app silently; the listener is told it failed.
     * TA3: lock G1.7 ("No path leaves Share greyed"); Veritas cure (the hand-back carries any Throwable). BITE: M9, a catch of
     *   `Exception` only leaves the craft non-Idle.
     */
    @Test
    fun anOutOfMemoryRenderEndsTheCraftWithTheFailureToastAndUngreysShare() = runBlocking {
        val rig = readyToRender()
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }

        rig.activityStep { throw OutOfMemoryError("bitmap too large") }

        assertEquals(0, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: the VM's write answers false (a null MediaStore insert); asserts no SAVED toast, the toasts read [CRAFTING, FAILED],
     *   the state is IDLE and Share is enabled. Second test: the write throws; the same outcome.
     * TA2: when the Gallery refuses the card the listener sees the failure toast, never a "saved" one, and Share works again.
     * TA3: lock G1.7 ("a null MediaStore insert, `SanctumShareWriter.kt:183`"; the VM alone returns to idle). BITE: M4 and
     *   M5.
     */
    @Test
    fun aNullMediaStoreInsertFiresTheFailureToastAndUngreysShare() = runBlocking {
        val rig = readyToRender()
        rig.setWriter { false }

        rig.activityStep { seamCard() }

        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
    }

    /** A throwing write. TA1: the write throws; asserts FAILED, IDLE, Share enabled. TA2/TA3/BITE as the null-insert sibling. */
    @Test
    fun aThrowingWriteFiresTheFailureToastAndUngreysShare() = runBlocking {
        val rig = readyToRender()
        rig.setWriter { throw java.io.IOException("disk full") }

        rig.activityStep { seamCard() }

        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.FAILED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: two Activity instances (the one being recreated and its successor) run their step against ONE pending render
     *   concurrently; asserts exactly ONE render and ONE write happened and the toasts read [CRAFTING, SAVED].
     * TA2: rotating the phone while the card is being rendered produces one file in the Gallery and one "saved" toast.
     * TA3: lock G1.7 (the Activity takes Pending with one CAS, so no duplicate file is written). BITE: a non-atomic take
     *   (read-then-clear) lets both render: renders == 2 or toasts == 3.
     */
    @Test
    fun twoActivityStepsOnOnePendingRenderRenderAndWriteOnce() = runBlocking {
        val rig = readyToRender()
        val renders = AtomicInteger(0)
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val inFirstRender = CountDownLatch(1)
        val releaseFirstRender = CountDownLatch(1)
        val render: (SeamPending) -> android.graphics.Bitmap = {
            renders.incrementAndGet()
            inFirstRender.countDown()
            releaseFirstRender.await(5, TimeUnit.SECONDS)
            seamCard()
        }

        val first = async(Dispatchers.IO) { rig.activityStep(render) }
        assertTrue(inFirstRender.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { rig.activityStep(render) }   // the recreated Activity resumes mid-render
        second.await()
        releaseFirstRender.countDown()
        first.await()

        assertEquals("one render", 1, renders.get())
        assertEquals("one file", 1, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
    }

    /**
     * TA1: an Activity's step while the Assay decode is still parked (a craft is CRAFTING, nothing Pending); asserts nothing is
     *   rendered, written or toasted and the state is unchanged; then the decode lands and a successor Activity's step renders
     *   and writes exactly once and SAVED fires.
     * TA2: rotating the phone while the card is still being measured neither saves a half card nor loses it; the new screen
     *   finishes the job and the listener gets one picture and one "saved" toast.
     * TA3: lock G1.3 ("A recreated Activity (rotation) picks up the same pending render"; the view model never holds an Activity)
     *   and G1.7 (take atomically). BITE: a step that renders without a Pending render writes early or throws; a VM that fires
     *   SAVED at take fails the toast equality.
     */
    @Test
    fun anActivityStepWithNothingPendingDoesNothingAndTheSuccessorFinishesTheCraft() = runBlocking {
        val rig = rigPlaying(songA)
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val renders = AtomicInteger(0)
        val render: (SeamPending) -> android.graphics.Bitmap = { renders.incrementAndGet(); seamCard() }

        rig.activityStep(render)   // the old Activity resumes mid-craft: nothing is pending yet

        assertEquals(0, renders.get())
        assertEquals(0, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING), rig.toasts())
        assertEquals(SeamCraftState.CRAFTING, rig.craftState())

        release.countDown()
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        rig.activityStep(render)   // the successor Activity

        assertEquals(1, renders.get())
        assertEquals(1, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
    }

    /**
     * TA1: the Assay lands while no Activity is resumed (nothing takes the render); asserts the pending render is held, the
     *   state is PENDING, Share stays greyed and no SAVED toast has fired; when an Activity's step runs the card is written and
     *   SAVED fires then.
     * TA2: a card finished while the app is in the background is saved when the listener returns, and not before.
     * TA3: lock G1.3 ("If the app is in the background when the Assay lands, the card is rendered and saved on return, and the
     *   saved toast fires then"). BITE: a VM that renders or writes on its own at landing fails the pre-step asserts.
     */
    @Test
    fun anAssayLandingWhileBackgroundedIsHeldUntilTheActivityResumes() = runBlocking {
        val rig = rigPlaying(songA)
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals(SeamCraftState.PENDING, rig.craftState())
        assertTrue("Share stays greyed until the end of the craft", rig.awaitAvailable(false))
        assertEquals(listOf(SeamToast.CRAFTING), rig.toasts())
        assertEquals(0, writes.get())

        var rendered: SeamPending? = null
        rig.activityStep { p -> rendered = p; seamCard() }

        assertEquals(SeamPending(1L, RESULT_A), rendered)
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
    }

    /**
     * INVERTED BY AMENDMENT B (named; was `anActivityDestroyedMidRenderEndsWithTheFailureToast`, which asserted FAILED and IDLE).
     * TA1: the Activity takes Pending and is destroyed (its capture cancelled) mid-capture; asserts NO failure toast (the toasts
     *   read [CRAFTING] only), nothing written, the state PENDING again with the SAME request (identity) and Share still greyed;
     *   then the next resumed Activity's step saves it: one write, the toasts [CRAFTING, SAVED], IDLE, Share enabled.
     * TA2: if the screen is closed while the card is being drawn, the card is not lost: it is saved when the app is next open,
     *   with one "saved" message.
     * TA3: lock Amendment B.4 ("A capture stopped by the Activity is re-pended, not failed"; supersedes the cure round and
     *   G1.3's failure toast), B-I1, B-I5. BITE: a hand-back that fails a cancelled capture (FAILED, IDLE); a re-pend with a
     *   fresh request (identity); a hand-off that strands the craft in RENDERING (the next step finds nothing to take).
     */
    @Test
    fun anActivityDestroyedMidRenderRePendsAndTheNextActivitySavesIt() = runBlocking {
        val rig = readyToRender()
        val writes = AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val started = CountDownLatch(1)

        val taken = rig.activityDestroyedMidRender(started)

        assertEquals(0, writes.get())
        assertEquals("no failure toast for a stopped capture", listOf(SeamToast.CRAFTING), rig.toasts())
        assertEquals("re-pended", SeamCraftState.PENDING, rig.craftState())
        assertTrue("the same request by identity", taken === rig.peekPendingRequest())
        assertTrue("Share stays greyed while the card waits", rig.awaitAvailable(false))

        rig.activityStep { seamCard() }

        assertEquals("one file", 1, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
    }

    /**
     * TA1: while a craft runs, a second Share tap is refused: it starts no second decode and fires no second CRAFTING toast;
     *   the tap's OUTCOME (not a helper predicate) is asserted.
     * TA2: tapping Share twice quickly never produces two cards or two toasts.
     * TA3: lock G1.7 "Edge made unreachable: no second craft overlaps" (the Idle -> Crafting swap in `startShareWitness`).
     *   BITE: M8 (the swap deleted) starts a second craft: a second decode, a second CRAFTING toast.
     */
    @Test
    fun aSecondTapDuringACraftIsRefused() {
        val rig = rigPlaying(songA)
        val ledger = DecodeLedger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        assertTrue(rig.tapShare(holdingDriver(ledger, entered, release, RESULT_A)))
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val second = rig.tapShare(holdingDriver(ledger, CountDownLatch(1), openLatch(), RESULT_B))

        assertFalse("a second tap is refused", second)
        assertEquals(listOf(SeamToast.CRAFTING), rig.toasts())
        release.countDown()
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        assertEquals("one decode in all", 1, ledger.calls.get())
    }

    /**
     * TA1: the player's queue track carries a stale display name, artist and album ("stale ..."), while the library song of the
     *   same id is titled "Song 1" by "Artist" on "Album"; after a craft, the frozen snapshot's title, artist and album are the
     *   SONG's.
     * TA2: the card names the track the listener is hearing as the library knows it, not a queue entry's leftover text.
     * TA3: cure round ("The title, artist and album come from the snapshot's song"); I3 (the card carries what the screen shows).
     *   BITE: a snapshot built from the queue track's display fields prints "stale ..." and fails.
     */
    @Test
    fun theSnapshotNamesComeFromTheSong() {
        val rig = ShareRig()
        rig.seatWithQueueNames(songA, queueTitle = "stale queue title", queueArtist = "stale queue artist")
        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)

        rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        val snap = rig.pendingSnapshot()!!
        assertEquals("Song 1", snap.title)
        assertEquals("Artist", snap.artist)
        assertEquals("Album", snap.album)
    }

    /**
     * TA1: the fake Share decode records its thread's priority, lowers it (as the real driver does: nice +5), and returns; after
     *   the craft lands, asserts that thread's priority is again what it was before the decode.
     * TA2: a Share never leaves a pooled background worker at the Assay's lowered priority, so later work on it is not slowed.
     * TA3: cure round (priority saved and restored around the Share decode). BITE: a Share decode that lowers the priority and never
     *   restores it leaves the thread lowered and fails.
     */
    @Test
    fun theShareDecodeDoesNotLeaveItsThreadAtALoweredPriority() {
        val rig = rigPlaying(songA)
        val tid = AtomicInteger(-1)
        val prior = AtomicInteger(-99)
        val driver = SeamDriver(run = { gate ->
            val permit = gate.acquire()
            try {
                tid.set(android.os.Process.myTid())
                prior.set(android.os.Process.getThreadPriority(android.os.Process.myTid()))
                android.os.Process.setThreadPriority(10)
                RESULT_A
            } finally {
                permit.release()
            }
        })
        rig.tapShare(driver)
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals(prior.get(), android.os.Process.getThreadPriority(tid.get()))
    }

    // ---- Amendment A: the saved toast vibrates ----

    /**
     * TA1 (what tested): a full successful craft (tap, decode, Activity render, write); asserts the haptic seam fires exactly
     *   once, and that the event order is CRAFTING, SAVED, HAPTIC (the pulse follows the saved toast, never precedes it).
     * TA2 (user-observable): when the card lands in the Gallery the phone gives one short confirming buzz, right after the
     *   "saved" message.
     * TA3: Amendment A (the saved toast vibrates; one caged `EFFECT_CLICK`). BITE: a VM that never vibrates fails the count; one
     *   that vibrates twice, or before the toast, fails the count or the order.
     */
    @Test
    fun theSavedToastIsFollowedByExactlyOneHaptic() = runBlocking {
        val rig = rigPlaying(songA)
        rig.setWriter { true }
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        assertEquals("no haptic while crafting", 0, rig.haptics())

        rig.activityStep { seamCard() }

        assertEquals(1, rig.haptics())
        assertEquals(listOf("CRAFTING", "SAVED", "HAPTIC"), rig.events.toList())
    }

    /**
     * TA1: taps Share and stops while the card is still crafting (decode parked, then pending, nothing taken); asserts the
     *   haptic seam has not fired at the crafting toast nor at the pending post.
     * TA2: the "Crafting the card" message is silent; only the saved card buzzes.
     * TA3: Amendment A ("none with the crafting or failure toasts"). BITE: a haptic wired to every share toast fails.
     */
    @Test
    fun theCraftingToastDoesNotVibrate() {
        val rig = rigPlaying(songA)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), entered, release, RESULT_A)))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("CRAFTING"), rig.events.toList())

        release.countDown()
        awaitTrue(what = "pending posted") { rig.peekPending() != null }

        assertEquals("no haptic at the crafting toast or at the pending post", 0, rig.haptics())
        assertEquals(listOf("CRAFTING"), rig.events.toList())
    }

    /**
     * TA1: the Gallery write throws; asserts the failure toast fires and the haptic seam never does.
     * TA2: a card that could not be saved gives no confirming buzz.
     * TA3: Amendment A ("none with ... either failure toast"). BITE: a haptic fired in the finally for any toast fails.
     */
    @Test
    fun aWriteFailureDoesNotVibrate() = runBlocking {
        val rig = readyToRender()
        rig.setWriter { throw java.io.IOException("disk full") }

        rig.activityStep { seamCard() }

        assertEquals(listOf("CRAFTING", "FAILED"), rig.events.toList())
        assertEquals(0, rig.haptics())
    }

    /**
     * TA1: the Activity's render throws; asserts the failure toast and no haptic. A second craft's capture is cancelled
     *   mid-capture (the Activity destroyed): INVERTED BY AMENDMENT B (named; it asserted [CRAFTING, FAILED]): it is re-pended,
     *   so no toast and no haptic follow; the next step saves it, and only then one haptic, after SAVED.
     * TA2: a card that could not be drawn gives no confirming buzz; one whose screen was closed mid-draw buzzes only when it is
     *   finally saved.
     * TA3: Amendment A ("none with ... either failure toast"); Amendment B.4 (a stopped capture is re-pended). BITE: a haptic
     *   wired at `completeShareRender` entry, or on the failure or re-pend path, fails.
     */
    @Test
    fun aRenderFailureOrCancellationDoesNotVibrate() = runBlocking {
        val failing = readyToRender()
        failing.setWriter { true }
        failing.activityStep { throw IllegalStateException("render blew up") }
        assertEquals(listOf("CRAFTING", "FAILED"), failing.events.toList())
        assertEquals(0, failing.haptics())

        val cancelled = readyToRender()
        cancelled.setWriter { true }
        cancelled.activityDestroyedMidRender(CountDownLatch(1))
        assertEquals("re-pended: no toast, no haptic", listOf("CRAFTING"), cancelled.events.toList())
        assertEquals(0, cancelled.haptics())
        cancelled.activityStep { seamCard() }
        assertEquals(listOf("CRAFTING", "SAVED", "HAPTIC"), cancelled.events.toList())
    }

    /**
     * TA1: the haptic seam throws a RuntimeException; a successful craft is run through the Activity's step; asserts nothing
     *   propagates, the craft ends IDLE with Share enabled, and the SAVED toast fired exactly once (the events read CRAFTING, SAVED).
     * TA2: a phone whose vibrator fails still saves the card and says so; the buzz is a courtesy, never a failure.
     * TA3: Amendment A (the vibration is caged; Logis P1-3). BITE: an uncaged haptic throws out of the write coroutine's finally and
     *   leaves the craft or the toast wrong (or propagates).
     */
    @Test
    fun aThrowingHapticStillEndsIdleWithOneSavedToast() = runBlocking {
        val rig = readyToRender()
        rig.setWriter { true }
        rig.setHaptic { throw RuntimeException("no vibrator") }

        rig.activityStep { seamCard() }

        assertEquals(SeamCraftState.IDLE, rig.craftState())
        assertTrue(rig.awaitAvailable(true))
        assertEquals(listOf("CRAFTING", "SAVED"), rig.events.toList())
        assertEquals(1, rig.toasts().count { it == SeamToast.SAVED })
    }
}
