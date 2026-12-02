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

package com.voxmachinaaudio.player.petition

import androidx.activity.ComponentActivity
import com.google.android.play.core.review.ReviewInfo
import com.google.android.play.core.review.testing.FakeReviewManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * The petition's PATH — ticker → SUM → latch → request → launch → commit — driven through
 * [SilentPetition.runOnce] against a HAND-WRITTEN [ControllableReviewManager] (the library's
 * `FakeReviewManager` completes immediately and would make every ordering assertion vacuous).
 * `memory/completed/campaign_rite_of_the_silent_petition.md` §2, §5, §6 I1/I2.
 *
 * Wayward axes note (campaign §5, Reductor P2): heretical/penitent rows close at SESSION END, not
 * at pause. These tests drive the Sanctum through its sum alone and assert no pause-fires for
 * those rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SilentPetitionPathTest {

    private val events = mutableListOf<String>()
    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var sanctum: SanctumDouble
    private lateinit var manager: ControllableReviewManager
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity

    @Before
    fun setUp() {
        SilentPetition.resetLatchForTest()
        events.clear()
        dataStore = InMemoryPreferencesDataStore(events)
        sanctum = SanctumDouble()
        val validInfo: ReviewInfo = FakeReviewManager(RuntimeEnvironment.getApplication())
            .requestReviewFlow().result
        manager = ControllableReviewManager(events, validInfo) { dataStore.isPetitioned }
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity = controller.get()
        events.clear() // the fixture construction above must not pollute the order log
    }

    @After
    fun tearDown() {
        SilentPetition.resetLatchForTest()
    }

    private fun petition(
        store: com.voxmachinaaudio.player.persistence.SilentPetitionStore = dataStore.storeView(),
        sanctumView: SanctumDouble = sanctum,
    ) = SilentPetition(
        store = store,
        audibleMsReader = sanctumView.reader,
        ticker = sanctumView.ticker,
        reviewManagerFactory = { manager },
    )

    private fun TestScope.evaluate(petition: SilentPetition = petition()): Job =
        launch { petition.runOnce(activity) }

    /**
     * TA1 (what tested): Starts one evaluation with an empty store and a zero sum, ticks the
     *   Sanctum to exactly one hour, completes the held request Task, and asserts (i) the global
     *   event order is request → launch → commit, (ii) the persisted flag was still UNSET at the
     *   instant `launchReviewFlow` was called, (iii) the Activity was passed to the launch, (iv)
     *   the flag is set afterwards, (v) the evaluation ended.
     *
     * TA2 (user-observable): Play's card is requested and shown after the first audible hour; and
     *   if the process were killed at the instant of the launch the petition would be asked again
     *   rather than swallowed unseen.
     *
     * TA3 (semantics): Preserves campaign §1.10 / §2 step 7 / §6 I1 — the persisted flag commits
     *   AFTER `launchReviewFlow` has been called, never before (never-swallow outranks never-twice).
     */
    @Test
    fun `an hour of listening requests, then launches, then commits — in that order`() = runTest {
        val job = evaluate()
        runCurrent()
        assertEquals("below the hour nothing happens", emptyList<String>(), events)

        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        assertEquals(listOf(EVENT_REQUEST), events)

        manager.succeedRequest()
        runCurrent()

        assertEquals(listOf(EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events)
        assertEquals("flag must be unset when launch is called", false, manager.petitionedAtLaunch)
        assertSame(activity, manager.launchedWith)
        assertTrue(dataStore.isPetitioned)
        assertTrue("the collector ends after the launch", job.isCompleted)
    }

    /**
     * TA1 (what tested): Fails the request Task (no Play / offline); asserts the evaluation ends,
     *   no launch occurred, the flag is NOT committed; then runs a second evaluation and asserts it
     *   issues a second request and, on success, launches and commits — proving the latch was
     *   released by the failure.
     *
     * TA2 (user-observable): A listener with no Play Store reachable at the hour is not robbed of
     *   the petition: the card still comes later, once Play answers.
     *
     * TA3 (semantics): Preserves campaign §2 step 5 ("request failure → latch released, armed"),
     *   §1.5/§1.10 (the once is never spent without a launch) and §6 I1 mutation (b)/(c).
     */
    @Test
    fun `a failed request releases the latch and spends nothing`() = runTest {
        val first = evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        manager.failRequest()
        runCurrent()

        assertTrue(first.isCompleted)
        assertEquals(listOf(EVENT_REQUEST), events)
        assertEquals(0, manager.launchCount)
        assertFalse("a failed request must not commit the flag", dataStore.isPetitioned)

        val second = evaluate()
        runCurrent()
        assertEquals("the released latch lets a later evaluation request again", 2, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertEquals(listOf(EVENT_REQUEST, EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events)
        assertTrue(second.isCompleted)
    }

    /**
     * TA1 (what tested): Runs two evaluations concurrently (two Activity entries in one process)
     *   past the threshold with the request still pending; asserts exactly ONE request was made;
     *   completes it and asserts exactly one launch; then ticks again and starts another
     *   evaluation and asserts no further request or launch and no Sanctum read.
     *
     * TA2 (user-observable): Opening the app twice quickly, or a locale / dark-mode change that
     *   recreates the Activity at the hour (rotation does not recreate it: `configChanges`), or a
     *   `singleTask` relaunch, never stacks two cards; and after the card, further listening never raises another.
     *
     * TA3 (semantics): Preserves campaign §2 step 4 (the atomic process-static claim at the launch
     *   decision), §6 I1 mutation (c) (drop the latch → double launch) and §1.5 (once ever).
     */
    @Test
    fun `two evaluations at the hour make one request and one launch, and a later tick does nothing`() = runTest {
        evaluate()
        evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        assertEquals("the latch admits one claimant", 1, manager.requestCount)

        manager.succeedRequest()
        runCurrent()
        assertEquals(1, manager.launchCount)

        val readsBefore = sanctum.readerCalls
        sanctum.insertAndTick(2 * ONE_HOUR_MS)
        val late = evaluate()
        runCurrent()
        assertEquals("no second request", 1, manager.requestCount)
        assertEquals("no second launch", 1, manager.launchCount)
        assertEquals("a petitioned install reads no SUM", readsBefore, sanctum.readerCalls)
        assertTrue(late.isCompleted)
    }

    /**
     * TA1 (what tested): After a complete launch + commit, calls `resetLatchForTest()` (a new
     *   process) and starts an evaluation with a FRESH store view over the same persisted data, a
     *   fresh Sanctum double already past three hours and a counted reader; asserts no request, no
     *   launch, and zero reader calls.
     *
     * TA2 (user-observable): After the card has been shown, killing and reopening the app — any
     *   number of times — never shows it again.
     *
     * TA3 (semantics): Preserves campaign §1.5 (once ever), §2 step 1 (a petitioned install
     *   subscribes to nothing) and §6 I1 mutation (a) (delete the commit → a restart launches again).
     */
    @Test
    fun `after the commit a simulated process restart never launches again`() = runTest {
        evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        manager.succeedRequest()
        runCurrent()
        assertEquals(1, manager.launchCount)
        assertTrue(dataStore.isPetitioned)

        SilentPetition.resetLatchForTest()
        val restartedSanctum = SanctumDouble().also { it.sumMs = 3 * ONE_HOUR_MS }
        val restarted = evaluate(petition(store = dataStore.storeView(), sanctumView = restartedSanctum))
        runCurrent()
        restartedSanctum.insertAndTick(4 * ONE_HOUR_MS)
        runCurrent()

        assertTrue(restarted.isCompleted)
        assertEquals("exactly one launch across both processes", 1, manager.launchCount)
        assertEquals(1, manager.requestCount)
        assertEquals(0, restartedSanctum.readerCalls)
        assertEquals(0, restartedSanctum.tickerSubscriptions)
    }

    /**
     * TA1 (what tested): Holds the request pending, moves the Activity to PAUSED, then completes
     *   the request; asserts no launch, no commit, the evaluation ended; then resumes the Activity,
     *   evaluates again, and asserts a second request that launches and commits.
     *
     * TA2 (user-observable): If the listener backgrounds the app while Play is preparing the card,
     *   the card is not thrown up over another app; it waits for the next time the Engine is in
     *   front, and is not lost.
     *
     * TA3 (semantics): Preserves campaign §2 step 6 (below RESUMED at launch time → latch released,
     *   armed, nothing spent), §6 I3 (RESUMED only) and §6 I1 mutation (b).
     */
    @Test
    fun `an Activity that left RESUMED during the request is not launched on and not spent`() = runTest {
        val first = evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        controller.pause()
        manager.succeedRequest()
        runCurrent()

        assertTrue("the skipped evaluation ended", first.isCompleted)
        assertEquals(0, manager.launchCount)
        assertFalse("a skipped launch must not commit", dataStore.isPetitioned)
        assertEquals(listOf(EVENT_REQUEST), events)

        controller.resume()
        val again = evaluate()
        runCurrent()
        assertEquals("the latch was released", 2, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertEquals(listOf(EVENT_REQUEST, EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events)
        assertTrue(again.isCompleted)
    }

    /**
     * TA1 (what tested): Starts with an empty store while the Sanctum already holds 50 h; asserts
     *   the baseline persisted equals 50 h, no request is made on that evaluation, nothing is made
     *   at 50 h + 59 min 59.999 s, and the request/launch/commit happen only when the sum reaches
     *   51 h.
     *
     * TA2 (user-observable): A long-time listener who updates the app is NOT asked on the update-day
     *   open; they are asked only after a fresh hour of listening under this version.
     *
     * TA3 (semantics): Preserves campaign §1.12 (Q2 ruled (ii): fresh hour from a per-version
     *   baseline) and §6 I2 mutation (drop the baseline subtraction → launch at 50 h).
     */
    @Test
    fun `an existing install is baselined at its lifetime sum and asked a fresh hour later`() = runTest {
        sanctum.sumMs = FIFTY_HOURS_MS
        evaluate()
        runCurrent()

        assertEquals(FIFTY_HOURS_MS, dataStore.storeView().readOnce().baselineMs)
        assertEquals("no request on the update-day open", 0, manager.requestCount)

        sanctum.insertAndTick(FIFTY_HOURS_MS + ONE_HOUR_MS - 1)
        runCurrent()
        assertEquals(0, manager.requestCount)

        sanctum.insertAndTick(FIFTY_HOURS_MS + ONE_HOUR_MS)
        runCurrent()
        assertEquals(1, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertEquals(listOf(EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events)
    }

    /**
     * TA1 (what tested): Makes the baseline write throw an IOException on an empty store; asserts
     *   the evaluation ends without a request or a crash and without a persisted baseline.
     *
     * TA2 (user-observable): A disk fault at first open produces silence — no crash, no card, and
     *   no hour counted from a baseline that was never recorded.
     *
     * TA3 (semantics): Preserves campaign §2 step 2 ("a baseline is never assumed"; a failing write
     *   ends the evaluation armed) and the silent-rite failure posture (`ThresholdVerdict`).
     */
    @Test
    fun `a baseline that cannot be written ends the evaluation armed`() = runTest {
        dataStore.writeFailure = IOException("disk full")
        sanctum.sumMs = ONE_HOUR_MS
        val job = evaluate()
        runCurrent()

        assertTrue("the failure is swallowed, not thrown", job.isCompleted && !job.isCancelled)
        assertEquals(0, manager.requestCount)
        assertNull(dataStore.storeView().readOnce().baselineMs)
    }

    /**
     * TA1 (what tested): Lets the request succeed, makes the DATA STORE write throw an IOException
     *   (after the baseline is already stored), and asserts the launch DID happen, the flag is NOT
     *   set, a second evaluation in the same process makes no request (latch held), and after a
     *   simulated restart the petition is asked again.
     *
     * TA2 (user-observable): If the settings write fails right after the card is shown, this
     *   session is not shown a second card; the next launch of the app asks again — the card is
     *   never lost, at the price of a rare repeat.
     *
     * TA3 (semantics): Preserves campaign §2 step 7 + "Failure directions" (edit failure after
     *   launch → flag unset, latch held, re-ask next process) and §1.10 (never-swallow outranks
     *   never-twice).
     */
    @Test
    fun `a commit that fails after the launch re-asks next process and never in this one`() = runTest {
        evaluate()
        runCurrent()
        dataStore.writeFailure = IOException("disk full")
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        manager.succeedRequest()
        runCurrent()

        assertEquals(1, manager.launchCount)
        assertFalse(dataStore.isPetitioned)

        evaluate()
        runCurrent()
        assertEquals("latch held for this process", 1, manager.requestCount)

        SilentPetition.resetLatchForTest()
        dataStore.writeFailure = null
        evaluate()
        runCurrent()
        assertEquals("next process asks again", 2, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertEquals(2, manager.launchCount)
        assertTrue(dataStore.isPetitioned)
    }

    /**
     * TA1 (what tested): Returns an already-CANCELLED Play Task from `requestReviewFlow` (a real
     *   `Tasks.forCanceled()`), crosses the hour; asserts the evaluation ends without a crash, no
     *   launch, no commit, and that a later evaluation requests again (latch released) and then
     *   launches and commits.
     *
     * TA2 (user-observable): A Play request that is cancelled underneath the Engine neither crashes
     *   it nor uses up the one chance at the card; the card comes on a later try.
     *
     * TA3 (semantics): Preserves campaign §2 step 5 ("failure or cancellation: latch released, the
     *   rite stays armed") for the Task-bridge's cancelled branch, and §1.5/§1.10 (never spent
     *   without a launch).
     */
    @Test
    fun `a cancelled Play Task releases the latch and spends nothing`() = runTest {
        manager.cancelNextRequest = true
        val first = evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()

        assertTrue("the cancelled evaluation ended quietly", first.isCompleted && !first.isCancelled)
        assertEquals(0, manager.launchCount)
        assertFalse(dataStore.isPetitioned)

        val second = evaluate()
        runCurrent()
        assertEquals("latch released by the cancelled Task", 2, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertEquals(1, manager.launchCount)
        assertTrue(dataStore.isPetitioned)
        assertTrue(second.isCompleted)
    }

    /**
     * TA1 (what tested): Makes `launchReviewFlow` throw before presenting; asserts the evaluation
     *   ends without a crash, the flag is NOT committed, and a later evaluation requests again
     *   (latch released).
     *
     * TA2 (user-observable): A Play-side fault at launch neither crashes the Engine nor uses up the
     *   one chance at the card.
     *
     * TA3 (semantics): Preserves campaign §1.5/§1.10 (the once is never spent without a launch
     *   having been made) and §6 I1.
     */
    @Test
    fun `a launch that throws is not spent`() = runTest {
        manager.launchFailure = IllegalStateException("play fault")
        evaluate()
        runCurrent()
        sanctum.insertAndTick(ONE_HOUR_MS)
        runCurrent()
        manager.succeedRequest()
        runCurrent()

        assertFalse(dataStore.isPetitioned)
        manager.launchFailure = null
        evaluate()
        runCurrent()
        assertEquals("latch released after the failed launch", 2, manager.requestCount)
        manager.succeedRequest()
        runCurrent()
        assertTrue("the retry launches and commits", dataStore.isPetitioned)
    }

    /**
     * TA1 (what tested): Suspends the commit write on a gate, cancels the evaluation's Job while the
     *   commit is in flight, then opens the gate; asserts the flag still ends up set.
     *
     * TA2 (user-observable): Closing the screen in the instant after the card appears does not cause
     *   the card to be raised again next time.
     *
     * TA3 (semantics): Preserves campaign §2 step 7 ("a `NonCancellable` block, awaited") and §1.5.
     */
    @Test
    fun `a cancellation during the commit does not abandon the commit`() = runTest {
        val job = evaluate()
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        dataStore.writeGate = gate
        try {
            sanctum.insertAndTick(ONE_HOUR_MS)
            runCurrent()
            manager.succeedRequest()
            runCurrent()
            assertEquals(1, manager.launchCount)
            assertFalse("commit is held at the gate", dataStore.isPetitioned)

            job.cancel()
        } finally {
            // Always open the gate, so a failing assertion above fails cleanly instead of
            // leaving a NonCancellable commit parked forever (a hung test is not a failed one).
            gate.complete(Unit)
        }
        runCurrent()
        assertTrue("the commit completes despite the cancellation", dataStore.isPetitioned)
    }
}
