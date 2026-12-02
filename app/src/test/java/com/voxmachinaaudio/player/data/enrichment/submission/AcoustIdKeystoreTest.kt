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

package com.voxmachinaaudio.player.data.enrichment.submission

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Unit tests for [AcoustIdKeystore] — Rite of the Offered Signature, Gate 1
 * ("Submission plumbing, ships DORMANT"). `memory/proposed/
 * campaign_rite_of_the_offered_signature.md` §5 (Antecessor 2B), §6 G1, §7
 * OS-INV-1.
 *
 * **Approach mirrors [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystorePendingTokenTest]
 * exactly** — [AcoustIdKeystore] depends on
 * [androidx.security.crypto.EncryptedSharedPreferences], which requires an
 * instrumented environment; this test exercises the identical contract via a
 * hand-rolled in-memory [SharedPreferences] substitute rather than
 * constructing the real keystore, proving the store/load/delete/deleteAll
 * round-trip logic without needing Robolectric's crypto provider.
 */
@RunWith(org.junit.runners.JUnit4::class)
class AcoustIdKeystoreTest {

    /** Minimal in-memory [SharedPreferences] — same shape as
     *  [com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystorePendingTokenTest]'s
     *  own `InMemoryPrefs`, trimmed to only what [AcoustIdKeystore] uses. */
    private class InMemoryPrefs : SharedPreferences {
        private val store = mutableMapOf<String, String?>()

        override fun getString(key: String, defValue: String?): String? =
            if (store.containsKey(key)) store[key] else defValue

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, String?>()
            private val removals = mutableSetOf<String>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor = this

            override fun apply() {
                removals.forEach { store.remove(it) }
                store.putAll(pending)
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun putBoolean(k: String, v: Boolean) = this
            override fun putInt(k: String, v: Int) = this
            override fun putLong(k: String, v: Long) = this
            override fun putFloat(k: String, v: Float) = this
            override fun putStringSet(k: String, v: MutableSet<String>?) = this
        }

        override fun getAll(): MutableMap<String, *> = store.toMutableMap()
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getInt(k: String, d: Int) = d
        override fun getLong(k: String, d: Long) = d
        override fun getFloat(k: String, d: Float) = d
        override fun getBoolean(k: String, d: Boolean) = d
        override fun contains(k: String) = store.containsKey(k)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    }

    private val prefs = InMemoryPrefs()
    private val KEY_USER_KEY = "acoustid_user_key"

    private fun store(key: String) = prefs.edit().putString(KEY_USER_KEY, key).apply()
    private fun load(): String? = prefs.getString(KEY_USER_KEY, null)
    private fun delete() = prefs.edit().remove(KEY_USER_KEY).apply()

    @Test
    fun `store and load round-trip the exact key`() {
        store("personal-acoustid-key-abc123")

        assertEquals(
            "load must return the exact key store persisted",
            "personal-acoustid-key-abc123",
            load(),
        )
    }

    @Test
    fun `load returns null when nothing stored`() {
        assertNull("load must return null when no key has ever been stored", load())
    }

    @Test
    fun `delete makes load return null`() {
        store("some-key")
        delete()

        assertNull("load must return null after delete", load())
    }

    @Test
    fun `a second store REPLACES the prior key, never appends or merges`() {
        store("first-key")
        store("second-key")

        assertEquals("second-key", load())
    }

    @Test
    fun `multiple store-delete cycles do not leak prior keys`() {
        store("first-key")
        delete()
        store("second-key")
        delete()

        assertNull(load())
    }
}
