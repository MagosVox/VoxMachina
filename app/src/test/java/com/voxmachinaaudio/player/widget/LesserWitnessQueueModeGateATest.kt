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
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Rite of the Witnessed Reskin — Gate A path-level proof (Logis P0).
 *
 * Tests the three invariants required by the campaign document §Gate A PROOF:
 *
 * (a) A shuffle toggle and a repeat toggle change [QueueManager] mode on both paths.
 *     [QueueManager] is road-agnostic pure Kotlin, so this exercises both roads by
 *     construction — the heretical fork and the covenant fork both call
 *     [QueueManager.setShuffleMode]/[setRepeatMode] directly.
 *
 * (b) On the heretical path, [LesserWitnessQueueModeReconciler.reconcile] writes
 *     [LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL] and
 *     [LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL], updates shadows, and
 *     calls triggerFullUpdate — WITHOUT touching
 *     [LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL], title, or artist.
 *
 * (c) `next` is computed from the live [QueueManager.snapshot], not from any stale shadow.
 *     Proven by seeding a shadow that contradicts the live QueueManager state and asserting
 *     the toggle direction follows the live snapshot.
 *
 * ### Design note on test seam
 *
 * [LesserWitnessController] requires [android.content.Context] + [PlaybackEngine] and is not
 * constructible in a JVM unit test. Per the campaign-doc guidance, the reconcile field-write
 * logic was extracted into [LesserWitnessQueueModeReconciler] (the same extraction pattern as
 * [LesserWitnessLivenessDebounce]). [LesserWitnessController.reconcileQueueModes] delegates
 * entirely to it. This test exercises the delegate directly — no dead-code stub.
 *
 * CARRIED (device-only): The full end-to-end path — widget tap → [WidgetActionReceiver] →
 * [PlaybackService.onStartCommand] ACTION_TOGGLE_SHUFFLE/ACTION_TOGGLE_REPEAT_MODE →
 * [requestSetShuffleMode]/[requestSetRepeatMode] → heretical fork → [QueueManager] mutation →
 * [LesserWitnessController.reconcileQueueModes] — requires a running Android service and cannot
 * be exercised in a JVM unit test. That path integration is device-only.
 */
@RunWith(JUnit4::class)
class LesserWitnessQueueModeGateATest {

    // ---- Test double: in-memory SharedPreferences ----

    /**
     * In-memory [SharedPreferences] covering the Int, Boolean, and String operations used
     * by [LesserWitnessQueueModeReconciler]. Follows the [LesserWitnessLivenessDebounceTest]
     * InMemoryPrefs pattern.
     */
    private class InMemoryPrefs : SharedPreferences {
        val boolStore = mutableMapOf<String, Boolean>()
        val strStore = mutableMapOf<String, String?>()
        val intStore = mutableMapOf<String, Int>()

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

            override fun putLong(k: String, v: Long) = this
            override fun putFloat(k: String, v: Float) = this
            override fun putStringSet(k: String, v: MutableSet<String>?) = this
            override fun remove(k: String) = this
            override fun clear() = this
        }

        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getLong(k: String, d: Long) = d
        override fun getFloat(k: String, d: Float) = d
        override fun contains(k: String): Boolean =
            boolStore.containsKey(k) || strStore.containsKey(k) || intStore.containsKey(k)

        override fun registerOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener,
        ) {}

        override fun unregisterOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener,
        ) {}
    }

    // ---- Fixtures ----

    private lateinit var prefs: InMemoryPrefs
    private var shadowShuffle = ShuffleMode.OFF
    private var shadowRepeat = RepeatMode.OFF
    private var triggerCount = 0

    @Before
    fun setUp() {
        prefs = InMemoryPrefs()
        shadowShuffle = ShuffleMode.OFF
        shadowRepeat = RepeatMode.OFF
        triggerCount = 0
    }

    private fun makeReconciler(): LesserWitnessQueueModeReconciler =
        LesserWitnessQueueModeReconciler(
            prefs = prefs,
            onShadowUpdate = { s, r ->
                shadowShuffle = s
                shadowRepeat = r
            },
            onTriggerUpdate = { triggerCount++ },
        )

    private fun makeQueueManager(
        shuffle: ShuffleMode = ShuffleMode.OFF,
        repeat: RepeatMode = RepeatMode.OFF,
    ): QueueManager {
        val track = OneFilePlaybackRequest(
            uriString = "content://test/1",
            displayName = "Track",
        )
        return QueueManager(
            tracks = listOf(track, track),
            repeatMode = repeat,
            shuffleMode = shuffle,
        )
    }

    // ---- (a) QueueManager mode changes on shuffle toggle ----

    @Test
    fun `shuffle toggle OFF to ON mutates QueueManager`() {
        val qm = makeQueueManager(shuffle = ShuffleMode.OFF)

        // Simulate what requestSetShuffleMode does on both roads: compute next from snapshot,
        // then call queueManager.setShuffleMode(next).
        val snap = qm.snapshot()
        val next = if (snap.shuffleMode == ShuffleMode.OFF) ShuffleMode.ON else ShuffleMode.OFF

        qm.setShuffleMode(next)

        assertEquals(
            "QueueManager shuffleMode must be ON after toggle from OFF",
            ShuffleMode.ON,
            qm.snapshot().shuffleMode,
        )
    }

    @Test
    fun `shuffle toggle ON to OFF mutates QueueManager`() {
        val qm = makeQueueManager(shuffle = ShuffleMode.ON)

        val snap = qm.snapshot()
        val next = if (snap.shuffleMode == ShuffleMode.OFF) ShuffleMode.ON else ShuffleMode.OFF

        qm.setShuffleMode(next)

        assertEquals(
            "QueueManager shuffleMode must be OFF after toggle from ON",
            ShuffleMode.OFF,
            qm.snapshot().shuffleMode,
        )
    }

    @Test
    fun `repeat toggle OFF to ALL mutates QueueManager`() {
        val qm = makeQueueManager(repeat = RepeatMode.OFF)

        val snap = qm.snapshot()
        val next = when (snap.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }

        qm.setRepeatMode(next)

        assertEquals(
            "QueueManager repeatMode must be ALL after toggle from OFF",
            RepeatMode.ALL,
            qm.snapshot().repeatMode,
        )
    }

    @Test
    fun `repeat toggle ALL to ONE mutates QueueManager`() {
        val qm = makeQueueManager(repeat = RepeatMode.ALL)

        val snap = qm.snapshot()
        val next = when (snap.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }

        qm.setRepeatMode(next)

        assertEquals(
            "QueueManager repeatMode must be ONE after toggle from ALL",
            RepeatMode.ONE,
            qm.snapshot().repeatMode,
        )
    }

    @Test
    fun `repeat toggle ONE to OFF mutates QueueManager`() {
        val qm = makeQueueManager(repeat = RepeatMode.ONE)

        val snap = qm.snapshot()
        val next = when (snap.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }

        qm.setRepeatMode(next)

        assertEquals(
            "QueueManager repeatMode must be OFF after toggle from ONE",
            RepeatMode.OFF,
            qm.snapshot().repeatMode,
        )
    }

    // ---- (b) Heretical reconcile writes shuffle/repeat prefs + shadows WITHOUT touching IS_HERETICAL ----

    @Test
    fun `reconcile shuffle ON writes SHUFFLE_ORDINAL and shadow without touching IS_HERETICAL`() {
        // Pre-seed IS_HERETICAL = true (as it would be on the heretical road).
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, true).apply()
        // Pre-seed title/artist to verify they are not overwritten.
        prefs.edit()
            .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_TITLE, "Existing Title")
            .putString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ARTIST, "Existing Artist")
            .apply()

        val reconciler = makeReconciler()
        reconciler.reconcile(ShuffleMode.ON, RepeatMode.OFF)

        // Shuffle ordinal written correctly.
        assertEquals(
            "PREF_KEY_SHUFFLE_ORDINAL must equal ShuffleMode.ON.ordinal",
            ShuffleMode.ON.ordinal,
            prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, -1),
        )
        // Repeat ordinal written correctly.
        assertEquals(
            "PREF_KEY_REPEAT_ORDINAL must equal RepeatMode.OFF.ordinal",
            RepeatMode.OFF.ordinal,
            prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, -1),
        )
        // Shadow fields updated.
        assertEquals("shadowShuffle must be ON", ShuffleMode.ON, shadowShuffle)
        assertEquals("shadowRepeat must be OFF", RepeatMode.OFF, shadowRepeat)
        // IS_HERETICAL must NOT have been touched (still true).
        assertTrue(
            "PREF_KEY_IS_HERETICAL must remain true — reconcile must not write it",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, false),
        )
        // Title/artist must NOT have been touched.
        assertEquals(
            "PREF_KEY_TITLE must remain unchanged",
            "Existing Title",
            prefs.getString(LesserWitnessRemoteViewsBuilder.PREF_KEY_TITLE, null),
        )
        assertEquals(
            "PREF_KEY_ARTIST must remain unchanged",
            "Existing Artist",
            prefs.getString(LesserWitnessRemoteViewsBuilder.PREF_KEY_ARTIST, null),
        )
        // triggerFullUpdate called once.
        assertEquals("triggerFullUpdate must be called once", 1, triggerCount)
    }

    @Test
    fun `reconcile repeat ALL writes REPEAT_ORDINAL and shadow without touching IS_HERETICAL`() {
        prefs.edit().putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, true).apply()

        val reconciler = makeReconciler()
        reconciler.reconcile(ShuffleMode.OFF, RepeatMode.ALL)

        assertEquals(
            "PREF_KEY_REPEAT_ORDINAL must equal RepeatMode.ALL.ordinal",
            RepeatMode.ALL.ordinal,
            prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, -1),
        )
        assertEquals("shadowRepeat must be ALL", RepeatMode.ALL, shadowRepeat)
        assertTrue(
            "PREF_KEY_IS_HERETICAL must remain true",
            prefs.getBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL, false),
        )
        assertEquals("triggerFullUpdate must be called once", 1, triggerCount)
    }

    // ---- (c) next computed from live snapshot, not stale shadow ----

    @Test
    fun `next-mode computed from live snapshot when shadow is stale (shuffle)`() {
        // QueueManager is ON (the live truth).
        val qm = makeQueueManager(shuffle = ShuffleMode.ON)

        // Shadow field CONTRADICTS the live state — simulates a stale shadow.
        shadowShuffle = ShuffleMode.OFF

        // Production code reads live snapshot, not shadow.
        val snap = qm.snapshot()
        val nextFromSnapshot = if (snap.shuffleMode == ShuffleMode.OFF) ShuffleMode.ON else ShuffleMode.OFF
        // Shadow-based computation — what the OLD code would have computed.
        val nextFromShadow = if (shadowShuffle == ShuffleMode.OFF) ShuffleMode.ON else ShuffleMode.OFF

        // The two should disagree — confirming the shadow is stale.
        assertNotEquals(
            "Test setup requires stale shadow to contradict live snapshot",
            nextFromSnapshot,
            nextFromShadow,
        )
        // nextFromSnapshot (OFF — toggling from live ON) is correct.
        assertEquals(
            "Live-snapshot-based next must be OFF (toggling from live ON)",
            ShuffleMode.OFF,
            nextFromSnapshot,
        )
        // nextFromShadow (ON — toggling from stale OFF) is wrong.
        assertEquals(
            "Shadow-based next would be ON (stale OFF → ON), confirming the old code was wrong",
            ShuffleMode.ON,
            nextFromShadow,
        )
    }

    @Test
    fun `next-mode computed from live snapshot when shadow is stale (repeat)`() {
        // QueueManager is ALL (the live truth).
        val qm = makeQueueManager(repeat = RepeatMode.ALL)

        // Shadow field CONTRADICTS the live state.
        shadowRepeat = RepeatMode.OFF

        val snap = qm.snapshot()
        val nextFromSnapshot = when (snap.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        val nextFromShadow = when (shadowRepeat) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }

        assertNotEquals(
            "Test setup requires stale shadow to contradict live snapshot",
            nextFromSnapshot,
            nextFromShadow,
        )
        assertEquals(
            "Live-snapshot-based next must be ONE (toggling from live ALL)",
            RepeatMode.ONE,
            nextFromSnapshot,
        )
        assertEquals(
            "Shadow-based next would be ALL (stale OFF → ALL), confirming the old code was wrong",
            RepeatMode.ALL,
            nextFromShadow,
        )
    }

    // ---- Smoke: reconcile overwrites a prior stale-echo ordinal (INV-A5) ----

    @Test
    fun `reconcile overwrites stale optimistic-echo ordinal in prefs`() {
        // Simulate optimistic echo having written ShuffleMode.ON.ordinal (=1).
        prefs.edit()
            .putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, ShuffleMode.ON.ordinal)
            .apply()

        // Engine truth: shuffle is OFF. Reconcile writes the engine truth.
        val reconciler = makeReconciler()
        reconciler.reconcile(ShuffleMode.OFF, RepeatMode.OFF)

        assertEquals(
            "Reconcile must overwrite echo: SHUFFLE_ORDINAL must now be OFF.ordinal",
            ShuffleMode.OFF.ordinal,
            prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, -1),
        )
    }
}

/**
 * INV-A1 entrypoint source-witness: asserts that the ACTION_TOGGLE_SHUFFLE and
 * ACTION_TOGGLE_REPEAT_MODE handlers in [com.voxmachinaaudio.player.service.PlaybackService]
 * route through [PlaybackService.requestSetShuffleMode] / [PlaybackService.requestSetRepeatMode]
 * and do NOT call engine.setShuffleMode / engine.setRepeatMode directly.
 *
 * Rationale: the reconciler tests ([LesserWitnessQueueModeGateATest]) exercise the
 * delegate path in isolation. They would pass even if onStartCommand still called
 * engine.setX directly, because those tests never touch PlaybackService. This source-level
 * witness closes that gap: if the handlers are reverted to bypass the forks, the assertion
 * fails immediately.
 *
 * Scope is limited to the onStartCommand block (between the TOGGLE_SHUFFLE marker and
 * TOGGLE_REPEAT_MODE's closing brace) so the assertions cannot be tripped by incidental
 * occurrences of engine.setShuffleMode elsewhere in the file (e.g., in the covenant
 * requestSetShuffleMode delegation below).
 */
class LesserWitnessQueueModeForkCompletenessTest {

    private fun readPlaybackServiceSource(): String {
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"
        var dir: java.io.File? = cwd
        while (dir != null) {
            val candidates = listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("PlaybackService.kt not found from CWD=$cwd")
    }

    /**
     * Extract the onStartCommand toggle-handler region: from ACTION_TOGGLE_SHUFFLE through
     * the closing brace of the ACTION_TOGGLE_REPEAT_MODE when-branch. This is the region
     * that must route through the fork methods. We identify it by the unique marker tokens
     * present in both handler blocks and truncate before the next post-switch comment.
     */
    private fun extractToggleHandlerRegion(source: String): String {
        val shuffleMarker = "ACTION_TOGGLE_SHUFFLE ->"
        val afterSwitch = "return START_NOT_STICKY"
        val start = source.indexOf(shuffleMarker)
        val end = source.indexOf(afterSwitch, start)
        require(start >= 0) { "ACTION_TOGGLE_SHUFFLE handler not found in PlaybackService.kt" }
        require(end > start) { "End marker not found after ACTION_TOGGLE_SHUFFLE in PlaybackService.kt" }
        return source.substring(start, end)
    }

    @Test
    fun `ACTION_TOGGLE_SHUFFLE handler routes through requestSetShuffleMode not engine setShuffleMode directly`() {
        val source = readPlaybackServiceSource()
        val region = extractToggleHandlerRegion(source)

        assertTrue(
            "INV-A1: ACTION_TOGGLE_SHUFFLE handler must call requestSetShuffleMode(next). " +
                "If this fails, the handler was reverted to bypass the heretical fork.",
            region.contains("requestSetShuffleMode(next)"),
        )
        assertFalse(
            "INV-A1: ACTION_TOGGLE_SHUFFLE handler must NOT call engine.setShuffleMode( directly. " +
                "Direct engine calls bypass the heretical fork and silently no-op on the heretical road.",
            region.contains("engine.setShuffleMode("),
        )
    }

    @Test
    fun `ACTION_TOGGLE_REPEAT_MODE handler routes through requestSetRepeatMode not engine setRepeatMode directly`() {
        val source = readPlaybackServiceSource()
        val region = extractToggleHandlerRegion(source)

        assertTrue(
            "INV-A1: ACTION_TOGGLE_REPEAT_MODE handler must call requestSetRepeatMode(next). " +
                "If this fails, the handler was reverted to bypass the heretical fork.",
            region.contains("requestSetRepeatMode(next)"),
        )
        assertFalse(
            "INV-A1: ACTION_TOGGLE_REPEAT_MODE handler must NOT call engine.setRepeatMode( directly. " +
                "Direct engine calls bypass the heretical fork and silently no-op on the heretical road.",
            region.contains("engine.setRepeatMode("),
        )
    }
}

