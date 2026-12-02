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

package com.voxmachinaaudio.player.widget

import android.content.SharedPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Rite of the Witnessed Heretic — Gate A path-level test.
 *
 * Tests [LesserWitnessLivenessDebounce]: the extracted liveness debounce that is the sole
 * owner of [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE]. The debounce was
 * extracted from [LesserWitnessController.onLivenessChanged] precisely to make this
 * path-level proof possible without constructing the full controller (which requires
 * Android [Context] + [PlaybackEngine]).
 *
 * ### Assertions per campaign §Gate A TEST (Logis P0):
 *
 * (a) [LesserWitnessLivenessDebounce.onLivenessChanged]`(true)` writes
 *     [LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE] = true immediately (before
 *     any test clock advancement).
 *
 * (b) [LesserWitnessLivenessDebounce.onLivenessChanged]`(false)` does NOT write false until
 *     [SESSION_INACTIVE_DEBOUNCE_MS] elapses; then writes false + picks an aphorism string.
 *
 * (c) `onLivenessChanged(false)` then `onLivenessChanged(true)` before the debounce elapses
 *     leaves the pref TRUE — the pending inactive job is cancelled and the false write
 *     never lands. This is the critical PCM→DSD / track-advance recovery path.
 *
 * ### Design note on test seam
 *
 * [LesserWitnessController] requires [PlaybackEngine] (which takes Android [Context]) and
 * [MediaSessionManager] (which needs a live [android.media.session.MediaSession]) — both
 * block JVM unit construction. Per campaign §Gate A TEST guidance ("report the blocker and
 * propose the minimal seam"), the liveness debounce logic was extracted into
 * [LesserWitnessLivenessDebounce]. [LesserWitnessController.onLivenessChanged] delegates
 * to it; this test exercises the delegate directly. The test exercises the same code path
 * that production runs — no dead-code stub, no fake controller.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(JUnit4::class)
class LesserWitnessLivenessDebounceTest {

    companion object {
        // Match the production constant so tests are sensitive to changes.
        private const val DEBOUNCE_MS = 600L
    }

    // ---- Test doubles ----

    /**
     * In-memory [SharedPreferences] covering the Boolean and String operations used
     * by [LesserWitnessLivenessDebounce] and [LesserWitnessAphorismPool].
     * Follows the [LastFmKeystorePendingTokenTest.InMemoryPrefs] pattern.
     */
    private class InMemoryPrefs : SharedPreferences {
        private val boolStore = mutableMapOf<String, Boolean>()
        private val strStore = mutableMapOf<String, String?>()
        private val intStore = mutableMapOf<String, Int>()

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            boolStore.getOrDefault(key, defValue)

        override fun getString(key: String, defValue: String?): String? =
            if (strStore.containsKey(key)) strStore[key] else defValue

        override fun getInt(key: String, defValue: Int): Int =
            intStore.getOrDefault(key, defValue)

        override fun edit(): SharedPreferences.Editor = EditorImpl()

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pendingBool = mutableMapOf<String, Boolean>()
            private val pendingStr = mutableMapOf<String, String?>()
            private val pendingInt = mutableMapOf<String, Int>()

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                pendingBool[key] = value; return this
            }

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pendingStr[key] = value; return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                pendingInt[key] = value; return this
            }

            override fun apply() {
                boolStore.putAll(pendingBool)
                strStore.putAll(pendingStr)
                intStore.putAll(pendingInt)
            }

            override fun commit(): Boolean { apply(); return true }

            // Unused by liveness debounce
            override fun putLong(k: String, v: Long) = this
            override fun putFloat(k: String, v: Float) = this
            override fun putStringSet(k: String, v: MutableSet<String>?) = this
            override fun remove(k: String) = this
            override fun clear() = this
        }

        // Unused by liveness debounce / aphorism pool
        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getLong(k: String, d: Long) = d
        override fun getFloat(k: String, d: Float) = d
        override fun contains(k: String): Boolean = boolStore.containsKey(k) || strStore.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    // ---- Fixtures ----

    private val dispatcher = StandardTestDispatcher()
    private lateinit var testScope: TestScope
    private lateinit var prefs: InMemoryPrefs
    private val cancelFlickerCalls = mutableListOf<String>()
    private var triggerUpdateCount = 0

    @Before
    fun setUp() {
        testScope = TestScope(dispatcher + SupervisorJob())
        prefs = InMemoryPrefs()
        cancelFlickerCalls.clear()
        triggerUpdateCount = 0
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    private fun makeDebounce(): LesserWitnessLivenessDebounce = LesserWitnessLivenessDebounce(
        prefs = prefs,
        scope = testScope,
        debounceMs = DEBOUNCE_MS,
        onCancelFlicker = { reason -> cancelFlickerCalls.add(reason) },  // suspend lambda OK in coroutine body
        onTriggerUpdate = { triggerUpdateCount++ },
    )

    // ---- (a) live=true writes SESSION_ACTIVE=true immediately ----

    @Test
    fun `onLivenessChanged true writes SESSION_ACTIVE true immediately`() = testScope.runTest {
        val debounce = makeDebounce()

        debounce.onLivenessChanged(true)

        // No clock advancement needed — write is synchronous.
        assertTrue(
            "SESSION_ACTIVE must be true immediately after onLivenessChanged(true)",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, false),
        )
        assertEquals(
            "triggerFullUpdate must be called once for live=true",
            1,
            triggerUpdateCount,
        )
        assertNull(
            "pendingInactiveJob must be null after live=true",
            debounce.pendingInactiveJob,
        )
    }

    // ---- (b) live=false does NOT write until debounce elapses, then writes false + aphorism ----

    @Test
    fun `onLivenessChanged false does not write immediately`() = testScope.runTest {
        // Pre-seed session_active = true so we can check it doesn't flip early.
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true).apply()
        val debounce = makeDebounce()

        debounce.onLivenessChanged(false)

        // No clock advancement — pref must still be true.
        assertTrue(
            "SESSION_ACTIVE must NOT flip false immediately after onLivenessChanged(false)",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true),
        )
        assertNotNull(
            "pendingInactiveJob must be non-null after live=false",
            debounce.pendingInactiveJob,
        )
        // Update has NOT been triggered yet (the job is pending).
        assertEquals("triggerFullUpdate must not fire before debounce elapses", 0, triggerUpdateCount)
    }

    @Test
    fun `onLivenessChanged false writes false after debounce elapses`() = testScope.runTest {
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true).apply()
        val debounce = makeDebounce()

        debounce.onLivenessChanged(false)
        advanceTimeBy(DEBOUNCE_MS + 1)

        assertFalse(
            "SESSION_ACTIVE must be false after debounce elapses",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true),
        )
        assertNotNull(
            "CURRENT_APHORISM must be written after inactive debounce",
            prefs.getString(LesserWitnessRemoteViewsBuilder.PREF_KEY_CURRENT_APHORISM, null),
        )
        assertEquals(
            "triggerFullUpdate must be called exactly once after debounce elapses",
            1,
            triggerUpdateCount,
        )
        assertEquals(
            "cancelFlicker must be called once with the inactive reason",
            1,
            cancelFlickerCalls.size,
        )
    }

    // ---- (c) false then true before debounce elapses leaves pref TRUE (cancel recovery) ----

    @Test
    fun `onLivenessChanged false then true before debounce cancels the inactive job`() = testScope.runTest {
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true).apply()
        val debounce = makeDebounce()

        // Start the inactive debounce.
        debounce.onLivenessChanged(false)
        // Advance partially — debounce is still in flight.
        advanceTimeBy(DEBOUNCE_MS / 2)
        // Recovery: live=true arrives before the debounce completes.
        debounce.onLivenessChanged(true)
        // Advance past what would have been the original debounce deadline.
        advanceTimeBy(DEBOUNCE_MS + 1)

        assertTrue(
            "SESSION_ACTIVE must remain true after recovery cancels the inactive job",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, false),
        )
        assertNull(
            "pendingInactiveJob must be null after recovery",
            debounce.pendingInactiveJob,
        )
        // cancelFlicker must NOT have been called from the debounce (it was cancelled before firing).
        assertTrue(
            "cancelFlicker must not have been called from the debounce path (job was cancelled)",
            cancelFlickerCalls.isEmpty(),
        )
        // Only the triggerFullUpdate from the live=true branch should have fired.
        assertEquals(
            "triggerFullUpdate called exactly once (from live=true recovery, not from the cancelled job)",
            1,
            triggerUpdateCount,
        )
    }

    // ---- Bonus: consecutive false calls reset the debounce (new job, old job cancelled) ----

    @Test
    fun `consecutive onLivenessChanged false calls reset the debounce window`() = testScope.runTest {
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true).apply()
        val debounce = makeDebounce()

        // First false — starts debounce.
        debounce.onLivenessChanged(false)
        advanceTimeBy(DEBOUNCE_MS / 2)

        // Second false — resets the debounce (cancels first job, starts new one).
        debounce.onLivenessChanged(false)
        advanceTimeBy(DEBOUNCE_MS / 2)
        // Still within the second debounce window — pref must still be true.
        assertTrue(
            "SESSION_ACTIVE must not flip false mid-second-debounce",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true),
        )

        // Advance past the second debounce deadline.
        advanceTimeBy(DEBOUNCE_MS / 2 + 1)
        assertFalse(
            "SESSION_ACTIVE must be false after second debounce elapses",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_SESSION_ACTIVE, true),
        )
    }
}
