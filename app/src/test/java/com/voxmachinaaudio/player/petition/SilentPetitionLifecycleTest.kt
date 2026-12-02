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

import android.os.Looper
import androidx.activity.ComponentActivity
import com.google.android.play.core.review.testing.FakeReviewManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * [SilentPetition.install] against a real Robolectric Activity lifecycle — the RESUMED-only seat.
 * `memory/completed/campaign_rite_of_the_silent_petition.md` §2 (the collector pattern), §5, §6 I3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SilentPetitionLifecycleTest {

    private val events = mutableListOf<String>()
    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var sanctum: SanctumDouble
    private lateinit var manager: ControllableReviewManager
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity

    @Before
    fun setUp() {
        SilentPetition.resetLatchForTest()
        dataStore = InMemoryPreferencesDataStore(events)
        sanctum = SanctumDouble()
        val info = FakeReviewManager(RuntimeEnvironment.getApplication())
            .requestReviewFlow().result
        manager = ControllableReviewManager(events, info) { dataStore.isPetitioned }
        // Created and STARTED only — not RESUMED.
        controller = Robolectric.buildActivity(ComponentActivity::class.java).create().start()
        activity = controller.get()
        events.clear()
    }

    @After
    fun tearDown() {
        runCatching { controller.pause().stop().destroy() }
        SilentPetition.resetLatchForTest()
    }

    private fun installOnActivity() {
        SilentPetition(
            store = dataStore.storeView(),
            audibleMsReader = sanctum.reader,
            ticker = sanctum.ticker,
            reviewManagerFactory = { manager },
        ).install(activity)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /**
     * TA1 (what tested): Installs the petition on an Activity that is STARTED but not RESUMED;
     *   asserts zero store reads, zero Sanctum SUM reads and zero ticker subscriptions; resumes it
     *   and asserts the evaluation begins (a store read, one ticker subscription, the baseline
     *   persisted); pauses it, ticks the Sanctum past the hour while paused, and asserts NO request
     *   is made; resumes again and asserts the request is made only then.
     *
     * TA2 (user-observable): Play's card is never requested or raised while the Engine is in the
     *   background or unfocused; it can only appear over the Engine's own screen, once the listener
     *   is back in it.
     *
     * TA3 (semantics): Preserves campaign §1.3 ("the Engine's Activity foregrounded"), §2 (RESUMED
     *   per `repeatOnLifecycle`) and §6 I3 (no evaluation, request or launch outside RESUMED;
     *   mutation: a plain `launch` instead of `repeatOnLifecycle(RESUMED)` evaluates below RESUMED).
     */
    @Test
    fun `nothing is evaluated, requested or launched below RESUMED`() {
        installOnActivity()
        assertEquals("no store read below RESUMED", 0, dataStore.readCount)
        assertEquals(0, sanctum.readerCalls)
        assertEquals(0, sanctum.tickerSubscriptions)

        controller.resume()
        idle()
        assertTrue("evaluation begins at RESUMED", dataStore.readCount >= 1)
        assertEquals(1, sanctum.tickerSubscriptions)
        assertEquals(0L, dataStore.storeView().let { runBlocking { it.readOnce().baselineMs } })

        controller.pause()
        idle()
        sanctum.insertAndTick(ONE_HOUR_MS)
        idle()
        assertEquals("no request while paused", 0, manager.requestCount)

        controller.resume()
        idle()
        assertEquals("request only once RESUMED again", 1, manager.requestCount)
    }

    /**
     * TA1 (what tested): With the Activity RESUMED and the hour crossed, holds the request Task
     *   pending, pauses the Activity (cancelling the evaluation mid-await), resumes it, and asserts
     *   a SECOND request is issued (the latch had been released by the cancellation); then completes
     *   that request and asserts exactly one launch and the commit.
     *
     * TA2 (user-observable): Leaving and re-entering the app while Play is still preparing the card
     *   does not forfeit the card; it is raised once, when ready, over the Engine.
     *
     * TA3 (semantics): Preserves campaign §2 step 5 ("failure or cancellation: latch released, the
     *   rite stays armed") and §6 I1/I3.
     */
    @Test
    fun `a cancellation during the awaited request releases the latch`() {
        controller.resume()
        installOnActivity()
        sanctum.insertAndTick(ONE_HOUR_MS)
        idle()
        assertEquals(1, manager.requestCount)

        controller.pause()
        idle()
        controller.resume()
        idle()
        assertEquals("the cancelled claim was released; a new RESUMED re-requests", 2, manager.requestCount)

        manager.succeedRequest()
        idle()
        assertEquals(1, manager.launchCount)
        assertEquals(listOf(EVENT_REQUEST, EVENT_REQUEST, EVENT_LAUNCH, EVENT_COMMIT), events)
    }

    /**
     * TA1 (what tested): With the store already petitioned, installs on an Activity, resumes,
     *   pauses and resumes again, ticks the Sanctum well past the hour; asserts zero ticker
     *   subscriptions and zero SUM reads throughout, and no request.
     *
     * TA2 (user-observable): After the card has been raised once, the Engine does no petition work
     *   at all — no database reads while listening, no second card, for the life of the install.
     *
     * TA3 (semantics): Preserves campaign §2 step 1 / Reductor Q5 ("a petitioned install subscribes
     *   to nothing and reads no SUM") and §1.5 (once ever).
     */
    @Test
    fun `a petitioned install subscribes to no ticker and issues no SUM`() {
        runBlocking { dataStore.storeView().markPetitioned() }
        events.clear()
        controller.resume()
        installOnActivity()
        controller.pause()
        idle()
        controller.resume()
        idle()
        sanctum.insertAndTick(5 * ONE_HOUR_MS)
        idle()

        assertTrue("the flag is read at each RESUMED entry", dataStore.readCount >= 2)
        assertEquals(0, sanctum.tickerSubscriptions)
        assertEquals(0, sanctum.readerCalls)
        assertEquals(0, manager.requestCount)
        assertFalse(events.contains(EVENT_LAUNCH))
    }
}
