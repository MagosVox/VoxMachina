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

package com.voxmachinaaudio.player.persistence

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.engine.dsp.CrossfeedConfiguration
import com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset
import com.voxmachinaaudio.player.engine.dsp.CrossfeedVoicing
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The crossfeed store's defaults, round trip and bounded read, in the real DataStore under Robolectric.
 * The store's file-level DataStore is reached by reflection only to empty it before each test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CrossfeedConfigStoreTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Suppress("UNCHECKED_CAST")
    private fun dataStore(): DataStore<Preferences> {
        val m = Class.forName("com.voxmachinaaudio.player.persistence.CrossfeedConfigStoreKt")
            .getDeclaredMethod("getCrossfeedDataStore", Context::class.java)
        m.isAccessible = true
        return m.invoke(null, ctx) as DataStore<Preferences>
    }

    @Before
    fun setUp() {
        runBlocking { dataStore().edit { it.clear() } }
    }

    private fun read() = runBlocking { CrossfeedConfigStore(ctx).configuration.first() }

    /**
     * TA1 (what tested): With the store empty, reads the configuration and asserts disabled, MEDIUM and a
     *   custom voicing of 700 Hz / 6.0 dB; then with only the enabled flag and the preset name present (as an
     *   install from before Custom stores them; preset HIGH) asserts the read keeps both and again supplies
     *   700 Hz / 6.0 dB for the absent number keys; a corrupt preset name reads as MEDIUM.
     *
     * TA2 (user-observable): A listener updating from a version without Custom keeps their crossfeed switch
     *   and preset, and finds Custom starting at Natural's numbers; a fresh install starts at Natural.
     *
     * TA3 (semantics): Preserves the store's defaults (absent keys read as Natural's numbers) with no
     *   migration.
     */
    @Test
    fun `absent keys read as Natural's numbers and old stores keep their switch and preset`() = runBlocking {
        assertEquals(CrossfeedConfiguration(false, CrossfeedPreset.MEDIUM, CrossfeedVoicing.of(700, 60)), read())
        dataStore().edit {
            it[booleanPreferencesKey("crossfeed_enabled")] = true
            it[stringPreferencesKey("crossfeed_preset")] = "HIGH"
        }
        assertEquals(CrossfeedConfiguration(true, CrossfeedPreset.HIGH, CrossfeedVoicing.of(700, 60)), read())
        dataStore().edit { it[stringPreferencesKey("crossfeed_preset")] = "NOT_A_PRESET" }
        assertEquals(CrossfeedPreset.MEDIUM, read().preset)
    }

    /**
     * TA1 (what tested): Saves CUSTOM at 1450 Hz / 8.5 dB enabled, reads it back and asserts equality; saves
     *   HIGH with a custom voicing of 300 Hz / 15.0 dB and asserts both the preset and the kept voicing
     *   return; saves the range's four corners under CUSTOM and asserts each returns; asserts exactly two
     *   integer keys exist, named crossfeed_custom_cut_hz and crossfeed_custom_level_tenths_db, holding the
     *   Hz and the tenths.
     *
     * TA2 (user-observable): A Custom cut and separation survive a restart, and the numbers dialled into
     *   Custom are kept while a named preset is chosen, ready when the listener returns to Custom.
     *
     * TA3 (semantics): Preserves the store writing preset and voicing together in one edit, and reading
     *   exactly what was written.
     */
    @Test
    fun `save and read round trip the preset and the custom voicing`() = runBlocking {
        val store = CrossfeedConfigStore(ctx)
        val a = CrossfeedConfiguration(true, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1450, 85))
        store.save(a)
        assertEquals(a, read())
        val ints = dataStore().data.first().asMap().filter { it.value is Int }.mapKeys { it.key.name }
        assertEquals(mapOf("crossfeed_custom_cut_hz" to 1450, "crossfeed_custom_level_tenths_db" to 85), ints)
        val b = CrossfeedConfiguration(true, CrossfeedPreset.HIGH, CrossfeedVoicing.of(300, 150))
        store.save(b)
        assertEquals(b, read())
        for ((cut, tenths) in listOf(300 to 10, 300 to 150, 2000 to 10, 2000 to 150)) {
            val c = CrossfeedConfiguration(false, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(cut, tenths))
            store.save(c)
            assertEquals(c, read())
        }
    }

    /**
     * TA1 (what tested): Saves a Custom configuration, then overwrites every integer key in the store with
     *   Int.MAX_VALUE, and then with -7, and reads: asserts the voicing is 2000 Hz / 15.0 dB and then
     *   300 Hz / 1.0 dB.
     *
     * TA2 (user-observable): A damaged or hand-edited stored value can never put the filter outside its
     *   range; the listener gets the nearest valid Custom, not a broken or silent crossfeed.
     *
     * TA3 (semantics): Preserves that the store's read passes through the voicing factory, the only clamp, so
     *   that no voicing outside 300..2000 Hz and 1.0..15.0 dB exists.
     */
    @Test
    fun `stored numbers outside the range are read through the factory`() = runBlocking {
        CrossfeedConfigStore(ctx).save(CrossfeedConfiguration(true, CrossfeedPreset.CUSTOM, CrossfeedVoicing.of(1000, 50)))
        for ((stored, expected) in listOf(Int.MAX_VALUE to (2000 to 150), -7 to (300 to 10))) {
            dataStore().edit { prefs ->
                prefs.asMap().filter { it.value is Int }.keys.forEach { prefs[intPreferencesKey(it.name)] = stored }
            }
            val v = read().custom
            assertEquals("stored $stored cut", expected.first, v.cutHz)
            assertEquals("stored $stored level", expected.second, v.levelTenthsDb)
        }
    }
}
