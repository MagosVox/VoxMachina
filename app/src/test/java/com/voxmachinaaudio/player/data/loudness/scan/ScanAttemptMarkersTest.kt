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

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Released Measure G2, I15: the in-flight marker store. Pure JVM with a recording SharedPreferences.
 *
 * TA1: each test drives [SharedPrefsScanAttemptMarkers] or [guarding] against a recording fake and reads the recorded
 *      calls and the stored map.
 * TA2: the marker survives a native crash only if it was written with commit(); it never lingers after a normal end;
 *      a stale clear never erases a newer attempt's marker.
 * TA3: I15 ("the marker survives a native crash"); campaign section 6c G2 item 4 (commit(), never apply()).
 */
class ScanAttemptMarkersTest {

    /** A SharedPreferences that records whether each write used commit() or apply(). */
    private class RecordingPrefs : SharedPreferences {
        val store = LinkedHashMap<String, Any?>()
        var commits = 0
        var applies = 0

        override fun getAll(): MutableMap<String, *> = HashMap(store)
        override fun getString(key: String?, defValue: String?): String? = store[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = store.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = LinkedHashMap<String, Any?>()
            private val removes = LinkedHashSet<String>()
            private var clear = false
            override fun putString(key: String?, value: String?) = apply { puts[key!!] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { puts[key!!] = values }
            override fun putInt(key: String?, value: Int) = apply { puts[key!!] = value }
            override fun putLong(key: String?, value: Long) = apply { puts[key!!] = value }
            override fun putFloat(key: String?, value: Float) = apply { puts[key!!] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { puts[key!!] = value }
            override fun remove(key: String?) = apply { removes += key!! }
            override fun clear() = apply { clear = true }
            private fun flush() {
                if (clear) store.clear()
                removes.forEach { store.remove(it) }
                store.putAll(puts)
            }
            override fun commit(): Boolean { commits++; flush(); return true }
            override fun apply() { applies++; flush() }
        }
    }

    // TA1: mark then clear on a recording prefs; asserts two commits, zero applies, the entry stored then removed.
    // TA2: a native crash cannot lose the marker, because the write was synchronous.
    // TA3: I15; item 4 (commit(), never apply()).
    @Test
    fun `mark and clear write with commit never apply`() = runBlocking {
        val prefs = RecordingPrefs()
        val markers = SharedPrefsScanAttemptMarkers(prefs) { 1_234L }

        markers.mark(7L)
        assertEquals(mapOf(7L to 1_234L), markers.snapshot())
        markers.clear(7L)

        assertTrue(markers.snapshot().isEmpty())
        assertEquals("one commit per write", 2, prefs.commits)
        assertEquals("apply() can lose a write to a native crash", 0, prefs.applies)
    }

    @Test
    fun `the preference file name is the ruled one`() {
        assertEquals("loudness_inflight_scan", SharedPrefsScanAttemptMarkers.PREFS_NAME)
    }

    @Test
    fun `snapshot reads only numeric keys with long values`() {
        val prefs = RecordingPrefs()
        prefs.store["5"] = 10L
        prefs.store["junk"] = 11L
        prefs.store["6"] = "not a long"
        val markers = SharedPrefsScanAttemptMarkers(prefs) { 0L }
        assertEquals(mapOf(5L to 10L), markers.snapshot())
    }

    @Test
    fun `two marks are independent entries and clearIfWrittenAt removes only a matching write`() = runBlocking {
        val prefs = RecordingPrefs()
        var now = 100L
        val markers = SharedPrefsScanAttemptMarkers(prefs) { now }
        markers.mark(1L)
        now = 200L
        markers.mark(2L)
        assertEquals(mapOf(1L to 100L, 2L to 200L), markers.snapshot())

        // A newer attempt re-marked song 1 at 300; the recovery's stale clear (write 100) must not erase it.
        now = 300L
        markers.mark(1L)
        markers.clearIfWrittenAt(1L, 100L)
        assertEquals(mapOf(1L to 300L, 2L to 200L), markers.snapshot())

        markers.clearIfWrittenAt(1L, 300L)
        markers.clearIfWrittenAt(2L, 200L)
        assertTrue(markers.snapshot().isEmpty())
        markers.clearIfWrittenAt(9L, 1L) // absent: no-op, no throw
    }

    // TA1: guarding around a block that returns, one that throws, and one that is cancelled; asserts the marker is
    //      present inside the block and gone after, in all three.
    // TA2: a decode that ends in any way short of the process dying leaves nothing behind to be charged at next start.
    // TA3: I15 ("removes the id in finally").
    @Test
    fun `guarding marks before the block and clears after a normal end, a throw and a cancellation`() = runBlocking {
        val prefs = RecordingPrefs()
        val markers = SharedPrefsScanAttemptMarkers(prefs) { 42L }

        var seenInside = emptyMap<Long, Long>()
        val value = markers.guarding(3L) { seenInside = markers.snapshot(); "ok" }
        assertEquals("ok", value)
        assertEquals(mapOf(3L to 42L), seenInside)
        assertTrue(markers.snapshot().isEmpty())

        try {
            markers.guarding(4L) { throw IllegalStateException("decode blew up") }
            org.junit.Assert.fail("the exception must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("decode blew up", e.message)
        }
        assertTrue("cleared after a throw", markers.snapshot().isEmpty())

        try {
            markers.guarding(5L) { throw kotlinx.coroutines.CancellationException("cancelled") }
            org.junit.Assert.fail("the cancellation must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // expected
        }
        assertTrue("cleared after a cancellation", markers.snapshot().isEmpty())
        assertFalse(prefs.store.isNotEmpty())
    }

    @Test
    fun `the no-op markers store nothing`() = runBlocking {
        NoOpScanAttemptMarkers.mark(1L)
        assertTrue(NoOpScanAttemptMarkers.snapshot().isEmpty())
        assertEquals(5, NoOpScanAttemptMarkers.guarding(1L) { 5 })
    }
}
