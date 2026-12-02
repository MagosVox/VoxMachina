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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import com.voxmachinaaudio.player.share.ShareWitnessRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rite of the Shared Witness, G2 and Amendment B: the hand-off split at the capture (lock G2.1). The Activity captures the card's
 * bitmap and hands it back with `completeShareRender(card, cover)` (the view model's forward); since Amendment B the craft's
 * process-lived owner, `ShareWitnessCraft`, finishes it (`finishPng`: backdrop, composite, encode) on `Dispatchers.Default` in
 * its own never-cancelled scope, writes, and toasts. Proof "the hand-off" and "through `completeShareRender`, one saved toast";
 * Amendment B proof "inversions" (of the G2 file, each renamed and marked INVERTED BY AMENDMENT B below).
 *
 * HARNESS POSTURE. The real `PlaybackViewModel` behind [ShareRig]; the Activity's collect is the rig's
 * [ShareRig.activityCollect], a mirror of `MainActivity.renderPendingShareCards` (private). The owner's finish seam
 * (`finishForTest`) is held on a latch where the proof needs a finish in flight; the real `finishPng` runs where the proof
 * names its own behaviour (a throwing backdrop, the 256 px cover). A cleared view model is a real clear (`ViewModelStore.clear`).
 * Real bitmaps: `GraphicsMode.NATIVE`.
 *
 * NAMED MUTANTS: H1 the finish runs inside `completeShareRender`'s caller (the Activity's collect, the main thread; G2-I7), so the
 * Activity's cancellation after the capture drops the card; H2 a cancelled capture is not handed back (the craft strands);
 * H3 the "saved" toast twice or before the write; H4 (inverted by Amendment B) a cleared view model ends the finish or the write;
 * H5 (inverted) a hand-back to a cleared view model never runs; H6 the cover recycled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33])
class ShareWitnessFinishHandOffTest {

    private val songA = seamSong(1L)
    private val stores = VmStores()
    private val scopes = CopyOnWriteArrayList<CoroutineScope>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetShareOwnerForTest()
    }

    /** Amendment B.7: the Activity scopes and stores ended, every fake's latch opened, the owner reset, then Main restored. */
    @After
    fun tearDown() {
        scopes.forEach { it.coroutineContext[Job]?.cancel() }
        stores.clearAll()
        releaseShareLatches()
        resetShareOwnerForTest()
        quiesceShareRigs()
        Dispatchers.resetMain()
    }

    /** A view model held by its own store, so a clear is a real clear. */
    private fun storedVm(): Pair<PlaybackViewModel, androidx.lifecycle.ViewModelStore> = stores.stored()

    /** A rig on [vm] whose craft for song A has landed: a pending render posted and untaken. */
    private fun pendingRig(vm: PlaybackViewModel = PlaybackViewModel()): ShareRig {
        val rig = ShareRig(vm)
        rig.seat(songA)
        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A)))
        awaitTrue(what = "pending posted") { rig.peekPending() != null }
        return rig
    }

    private fun activityScope(): CoroutineScope = CoroutineScope(Dispatchers.IO + Job()).also { scopes += it }

    private fun transparentCard(w: Int = 270, h: Int = 480): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.TRANSPARENT) }

    /**
     * TA1: a pending craft; no finish seam (the production `finishPng`, default backdrop, on `Dispatchers.Default`); the Activity's
     *   collect captures a 64 x 96 transparent card and calls `completeShareRender`; the write is held on a latch; asserts
     *   `completeShareRender` RETURNS while the craft is still in flight, then the Activity's collect is cancelled (the Activity
     *   paused or ended after the capture), then the write is released; asserts exactly one write of a 64 x 96 PNG, the toasts
     *   [CRAFTING, SAVED], the state IDLE, the card recycled.
     *   (The finish SEAM is not used here: it is a plain function the owner calls in its launch body, so under the test's unconfined
     *   main dispatcher it would run on the caller's thread; the production finish is `withContext(Dispatchers.Default)`.)
     * TA2: once the picture has been taken, leaving the app or turning the phone still saves exactly one card and says so once.
     * TA3: G2.1 ("Once the card is captured, it is finished: a pause or the Activity's end after the capture no longer reaches the
     *   craft"; since Amendment B the owner's never-cancelled scope outlives both and the view model itself; "no cancellation
     *   point lies after `captureCard` returns"); G2-I7.
     *   BITE: H1 (the finish or write run inside the caller, so `completeShareRender` does not return while held, or the
     *   Activity's cancellation drops the card), H3.
     */
    @Test
    fun theActivityCancelledAfterTheHandOffStillSavesOneCardWithOneToast() = runBlocking {
        val rig = pendingRig()
        rig.clearFinish()
        val written = CopyOnWriteArrayList<ByteArray>()
        val writeEntered = CountDownLatch(1)
        val releaseWrite = rig.latch()
        rig.setWriter { writeEntered.countDown(); releaseWrite.await(10, TimeUnit.SECONDS); written += it; true }
        val returned = CountDownLatch(1)
        var card: Bitmap? = null

        val activity = rig.activityCollect(activityScope(), afterComplete = { returned.countDown() }) {
            transparentCard(64, 96).also { card = it }
        }

        assertTrue("completeShareRender returned while the craft is in flight", returned.await(10, TimeUnit.SECONDS))
        activity.cancelAndJoin()
        assertTrue("the finish reached the write after the Activity was cancelled", writeEntered.await(15, TimeUnit.SECONDS))
        releaseWrite.countDown()

        assertTrue("the craft ends", rig.awaitCraftIdle())
        awaitTrue(what = "the saved toast") { rig.toasts().size >= 2 }
        assertEquals("exactly one file", 1, written.size)
        val png = BitmapFactory.decodeByteArray(written.single(), 0, written.single().size)
        assertEquals("the file is the finished card", 64 to 96, png.width to png.height)
        assertEquals("exactly one saved toast", listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertTrue("the card is recycled", card!!.isRecycled)
    }

    /**
     * INVERTED BY AMENDMENT B (named; was `theActivityCancelledDuringTheCaptureEndsWithTheFailureToast`, which asserted FAILED,
     *   IDLE and Share enabled).
     * TA1: a pending craft; the Activity's collect is cancelled while its capture is suspended; asserts no toast after CRAFTING,
     *   the state PENDING again holding the SAME request (identity) and the same stamp, Share still greyed, nothing finished
     *   and nothing written; then a second Activity's collect takes it and captures a card: one write, the toasts
     *   [CRAFTING, SAVED], IDLE.
     * TA2: pressing Home in the few frames while the picture is being taken no longer loses the card: it is saved on return.
     * TA3: Amendment B.4 ("A capture stopped by the Activity is re-pended, not failed"; supersedes G2.1's "the capture's own
     *   few-frame window stays G1.3's" and G1.3's failure toast); B-I5. BITE: H2 (a cancelled capture not handed back: the
     *   craft strands in RENDERING); a failure toast for a stopped capture; a re-pend with a fresh request.
     */
    @Test
    fun theActivityCancelledDuringTheCaptureRePendsTheSameRequestAndTheNextActivitySavesIt() = runBlocking {
        val rig = pendingRig()
        val writes = java.util.concurrent.atomic.AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val posted = rig.peekPendingRequest()!!
        val inCapture = CountDownLatch(1)

        val activity = rig.activityCollect(activityScope()) { inCapture.countDown(); awaitCancellation() }

        assertTrue("the capture began", inCapture.await(5, TimeUnit.SECONDS))
        activity.cancelAndJoin()

        awaitTrue(what = "re-pended") { rig.craftState() == SeamCraftState.PENDING }
        val rePended = rig.peekPendingRequest()!!
        assertTrue("the same request by identity", rePended === posted)
        assertEquals("the same stamp", posted.struckAtMillis, rePended.struckAtMillis)
        assertEquals("no toast for a stopped capture", listOf(SeamToast.CRAFTING), rig.toasts())
        assertEquals("nothing finished", 0, rig.finished.size)
        assertEquals("nothing written", 0, writes.get())
        assertTrue("Share stays greyed while the card waits", rig.awaitAvailable(false))

        val next = rig.activityCollect(activityScope()) { seamCard() }
        assertTrue("the craft ends", rig.awaitCraftIdle())
        next.cancelAndJoin()
        awaitTrue(what = "the saved toast") { rig.toasts().size >= 2 }
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals("one file", 1, writes.get())
        assertTrue("the next take was the same request", rig.takenRequests.last() === posted)
    }

    /**
     * TA1: the finish seam runs the REAL `finishPng` with a backdrop that throws; the Activity's step hands a 16 x 16 transparent
     *   card; asserts one write whose bytes decode to a 16 x 16 image of opaque `Ground` (0xFF06070A) everywhere, the toasts
     *   [CRAFTING, SAVED] and one haptic.
     * TA2: if the wheel cannot be drawn the card is still saved, on its plain dark ground, with the usual "saved" message.
     * TA3: G2.6 ("the card is saved on its plain dark ground with the 'saved' toast"); proof "through `completeShareRender`, one
     *   'saved' toast". BITE: a backdrop failure that becomes a failed craft fails the toasts; H3.
     */
    @Test
    fun aThrowingBackdropStillGivesOneSavedToastThroughCompleteShareRender() = runBlocking {
        val rig = pendingRig()
        val written = CopyOnWriteArrayList<ByteArray>()
        rig.setWriter { written += it; true }
        rig.setFinish { card ->
            runBlocking { ShareWitnessRenderer.finishPng(card, null, backdrop = { _, _, _ -> throw IllegalStateException("no wheel") }) }
        }

        rig.activityStep { transparentCard(16, 16) }

        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(1, rig.haptics())
        val png = BitmapFactory.decodeByteArray(written.single(), 0, written.single().size)
        assertEquals(16, png.width)
        for (y in 0 until 16) for (x in 0 until 16) {
            assertEquals("($x, $y) is the opaque Ground", 0xFF06070A.toInt(), png.getPixel(x, y))
        }
    }

    /**
     * TA1: no finish seam (the production `finishPng` with the default backdrop); the Activity hands a 270 x 480 transparent card
     *   with a 256 x 256 cover; asserts the "saved" toast, one PNG of 270 x 480 written, the card recycled, and the cover not
     *   recycled, its pixels unchanged and still drawable after the card is struck.
     * TA2: sharing never breaks the cover art the player is showing.
     * TA3: G2.3 ("The cover is never recycled"; "the cover base only when it is not the cover itself"); G2.1 ("The cover stays
     *   Coil's and is never recycled"; finishPng recycles the card). BITE: H6.
     */
    @Test
    fun a256PxCoverIsStillDrawableAfterTheCardIsStruck() = runBlocking {
        val rig = pendingRig()
        rig.clearFinish()
        val written = CopyOnWriteArrayList<ByteArray>()
        rig.setWriter { written += it; true }
        val cover = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(200, 40, 160)) }
        val request = rig.vm.takeShareRender()!!
        val card = transparentCard()

        rig.vm.completeShareRender(Result.success(card), cover)

        assertTrue("the craft ends", rig.awaitCraftIdle(20_000))
        awaitTrue(what = "the saved toast") { rig.toasts().size >= 2 }
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        val png = BitmapFactory.decodeByteArray(written.single(), 0, written.single().size)
        assertEquals(270, png.width)
        assertEquals(480, png.height)
        assertTrue("the card is recycled", card.isRecycled)
        assertFalse("the cover is never recycled", cover.isRecycled)
        assertEquals("the cover's pixels are untouched", android.graphics.Color.rgb(200, 40, 160), cover.getPixel(17, 211))
        val probe = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        Canvas(probe).drawBitmap(cover, 0f, 0f, null)
        assertEquals("the cover still draws", android.graphics.Color.rgb(200, 40, 160), probe.getPixel(128, 128))
        assertEquals("the request had no cover of its own (the rig's songs have no art)", null, request.snapshot.cover)
    }

    /**
     * INVERTED BY AMENDMENT B (named; was `aViewModelClearedMidFinishEndsSilentlyAndRecyclesTheCard`, which asserted nothing
     *   written and no toast after the clear).
     * TA1: a view model held by its own store; the finish seam is held on a latch (so the clear lands mid-finish without the
     *   real 1080 x 1920 metal render, which no longer stops at a clear and would exceed the 30 s bound); a pending craft is
     *   taken and a card handed back; the store is cleared (the view model's scope cancelled, its DAOs nulled) while the finish
     *   is held; the finish is released; asserts exactly one write of the finish's bytes, the toasts [CRAFTING, SAVED], one
     *   haptic, the card recycled and the state IDLE.
     * TA2: swiping the app away while the card is being finished no longer loses it: it is saved, with its "saved" message.
     * TA3: Amendment B ("Keep the card"; B-I1, B-I2: the craft's job holds no reference to the view model after the tap);
     *   supersedes G1.7 / G2.1's "A view model cleared mid-write ends the craft silently". BITE: H4-inverted (the finish launched
     *   in `viewModelScope`: the clear cancels it, nothing is written, no toast).
     */
    @Test
    fun aViewModelClearedMidFinishStillWritesOneCardAndToastsSavedOnce() = runBlocking {
        val (vm, store) = storedVm()
        val rig = pendingRig(vm)
        val written = CopyOnWriteArrayList<ByteArray>()
        // A suspending write with a real cancellation point (as the production MediaStore write on IO): under the pre-Amendment-B
        // `viewModelScope` launch the clear cancels the job, the dispatch throws, and nothing is written or toasted.
        rig.setSuspendingWriter { bytes -> kotlinx.coroutines.withContext(Dispatchers.IO) { written += bytes } }
        val finishEntered = CountDownLatch(1)
        val releaseFinish = rig.latch()
        rig.setFinish { finishEntered.countDown(); releaseFinish.await(10, TimeUnit.SECONDS); byteArrayOf(7, 7, 7) }
        val request = vm.takeShareRender()!!
        val card = seamCard()

        // The hand-back from a worker thread, as the finish runs where `completeShareRender`'s caller dispatches it (the test's
        // unconfined main), so the clear can land while the finish is held.
        val handBack = Thread { vm.completeShareRender(Result.success(card), request.snapshot.cover) }.apply { start() }
        assertTrue("the finish began", finishEntered.await(5, TimeUnit.SECONDS))
        store.clear()
        releaseFinish.countDown()
        handBack.join(10_000)

        assertTrue("the craft ends", rig.awaitCraftIdle())
        awaitTrue(what = "the saved toast") { rig.toasts().size >= 2 }
        assertEquals("exactly one file, the finish's bytes", listOf(listOf<Byte>(7, 7, 7)), written.map { it.toList() })
        assertEquals("one saved toast after the clear", listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertEquals(1, rig.haptics())
        assertTrue("the card is recycled", card.isRecycled)
    }

    /**
     * INVERTED BY AMENDMENT B (named; was `aCardHandedToAClearedViewModelIsRecycledSilently`, which asserted nothing finished,
     *   nothing written and no toast).
     * TA1: a view model held by its own store; a pending craft is taken; the store is cleared BEFORE the Activity hands the card
     *   back; then `completeShareRender(success(card), cover)` on the cleared view model (the forward); asserts the finish was
     *   handed exactly that card, one write, the toasts [CRAFTING, SAVED], the card recycled and the state IDLE.
     * TA2: a card captured just as the app's state is torn down is still saved, with one "saved" message.
     * TA3: Amendment B build spec 2 (the view model's `completeShareRender` is a forward to the owner; the owner's scope is never
     *   cancelled) and B-I1; supersedes G2.1's "recycles it itself if its `launch` body never runs (the view model already
     *   cleared)". BITE: H5-inverted (a hand-back that still launches in the cleared `viewModelScope` never runs: no file).
     */
    @Test
    fun aCardHandedToAClearedViewModelIsStillSavedOnce() = runBlocking {
        val (vm, store) = storedVm()
        val rig = pendingRig(vm)
        val writes = java.util.concurrent.atomic.AtomicInteger(0)
        rig.setWriter { writes.incrementAndGet(); true }
        val request = vm.takeShareRender()!!
        store.clear()
        val card = seamCard()

        vm.completeShareRender(Result.success(card), request.snapshot.cover)

        assertTrue("the craft ends", rig.awaitCraftIdle())
        awaitTrue(what = "the saved toast") { rig.toasts().size >= 2 }
        assertEquals("the finish was handed exactly the card", listOf(card), rig.finished.toList())
        assertEquals("one file", 1, writes.get())
        assertEquals(listOf(SeamToast.CRAFTING, SeamToast.SAVED), rig.toasts())
        assertTrue("the card is recycled", card.isRecycled)
    }
}
