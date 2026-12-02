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
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Chosen Measure Campaign I, Gate 1: CI-6 on a real DataStore under Robolectric (the harness of
 * [PlaybackStateStoreModulatedDsdTest]): the Source Matching default, the corrupt-value fallback, and the one-time
 * migration of a stored WIDE ([PlaybackStateStore.migrateStoredWideToSourceMatching]).
 *
 * The raw DataStore the store itself reads is reached by reflection on its file-private `Context.dataStore`
 * accessor (name-agnostic: any private static `(Context) -> DataStore` in `PlaybackStateStoreKt`), so a corrupt value can
 * be planted and the marker's atomicity observed without naming the marker key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStateStoreChosenMeasureTest {

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    private fun newStore(): PlaybackStateStore = PlaybackStateStore(RuntimeEnvironment.getApplication())

    @Suppress("UNCHECKED_CAST")
    private fun rawStore(): DataStore<Preferences> {
        val clazz = Class.forName("com.voxmachinaaudio.player.persistence.PlaybackStateStoreKt")
        val m = clazz.declaredMethods.first {
            DataStore::class.java.isAssignableFrom(it.returnType) &&
                it.parameterTypes.contentEquals(arrayOf<Class<*>>(Context::class.java))
        }
        m.isAccessible = true
        return m.invoke(null, RuntimeEnvironment.getApplication()) as DataStore<Preferences>
    }

    private val policyKey = stringPreferencesKey("fidelity_policy")

    /**
     * TA1 (what tested): [PlaybackStateStore.loadFidelityPolicy] on a fresh store (no stored policy key).
     * TA2 (user-observable): a listener who has never chosen a policy starts on Source Matching, the posture that keeps
     *   native DSD and follows the source rate, not on the converting Wide.
     * TA3 (semantics): CI-6 / I-5 (absent key resolves to the default, which is now SOURCE_MATCHING; the Measured Idle
     *   `?: DEFAULT` precedent).
     */
    @Test
    fun `an absent key loads as source matching`() = runBlocking {
        assertEquals(FidelityPolicy.SOURCE_MATCHING, newStore().loadFidelityPolicy())
    }

    /**
     * TA1 (what tested): an unrecognised stored string ("NOT_A_POLICY") and an empty string planted into the very
     *   DataStore the store reads; [PlaybackStateStore.loadFidelityPolicy] must not throw and must yield SOURCE_MATCHING.
     * TA2 (user-observable): a stored policy that a later or earlier build renamed or corrupted never crashes the app and
     *   never lands the listener on Wide; they get the default posture.
     * TA3 (semantics): CI-6 / I-5 (the existing corrupt-value fallback re-aimed at the new default; `charter.VI.1`, a
     *   defined fallback, not a throw). No test existed for this fallback before this campaign.
     */
    @Test
    fun `a corrupt stored value loads as source matching`() = runBlocking {
        val raw = rawStore()
        for (bad in listOf("NOT_A_POLICY", "")) {
            raw.edit { it[policyKey] = bad }
            assertEquals("stored '$bad'", FidelityPolicy.SOURCE_MATCHING, newStore().loadFidelityPolicy())
        }
    }

    /**
     * TA1 (what tested): for each stored policy other than WIDE (SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD, HERETICAL,
     *   PENITENT), save it, run the migration, and load; the migration must report false and the policy must be
     *   unchanged, also across a second store instance.
     * TA2 (user-observable): the update moves nobody who chose Bit Perfect, Source Matching, Modulated DSD, Heretical
     *   or Penitent.
     * TA3 (semantics): CI-6 ("every other stored policy is kept").
     */
    @Test
    fun `the migration keeps every stored policy except wide`() = runBlocking {
        for (p in FidelityPolicy.entries.filter { it != FidelityPolicy.WIDE }) {
            PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication())
            val store = newStore()
            store.saveFidelityPolicy(p)
            assertFalse("$p: nothing rewritten", store.migrateStoredWideToSourceMatching())
            assertEquals("$p kept", p, store.loadFidelityPolicy())
            assertEquals("$p kept across instances", p, newStore().loadFidelityPolicy())
        }
    }

    /**
     * TA1 (what tested): a stored WIDE; the migration returns true and the policy loads as SOURCE_MATCHING (also on a new
     *   store instance); a second and third run return false and change nothing.
     * TA2 (user-observable): a listener who is on Wide at the update is moved to Source Matching exactly once, and is not
     *   moved again at any later start.
     * TA3 (semantics): CI-6 ("a stored WIDE becomes Source Matching exactly once"), F-I-3 (b) RULED, idempotence.
     */
    @Test
    fun `a stored wide is moved to source matching exactly once`() = runBlocking {
        val store = newStore()
        store.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertEquals(FidelityPolicy.WIDE, store.loadFidelityPolicy())
        assertTrue("rewrote", store.migrateStoredWideToSourceMatching())
        assertEquals(FidelityPolicy.SOURCE_MATCHING, store.loadFidelityPolicy())
        assertEquals(FidelityPolicy.SOURCE_MATCHING, newStore().loadFidelityPolicy())
        assertFalse(store.migrateStoredWideToSourceMatching())
        assertFalse(newStore().migrateStoredWideToSourceMatching())
        assertEquals(FidelityPolicy.SOURCE_MATCHING, newStore().loadFidelityPolicy())
    }

    /**
     * TA1 (what tested): after the migration has rewritten a stored WIDE, the listener chooses WIDE again
     *   (`saveFidelityPolicy(WIDE)`); a later migration run (same and new store instance) returns false and WIDE loads.
     *   The same on a store that never held a policy (absent key): migrate (false), then choose WIDE, migrate again:
     *   WIDE is kept.
     * TA2 (user-observable): a listener who chooses Wide after the update keeps it across every restart; the update's
     *   one-time move never fires on a deliberate choice.
     * TA3 (semantics): CI-6 ("a Wide chosen after the update is kept"), F-I-3 (b) (the marker makes the move once-only,
     *   including for a store whose first migration run found nothing to rewrite).
     */
    @Test
    fun `a wide chosen after the migration is kept`() = runBlocking {
        val store = newStore()
        store.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertTrue(store.migrateStoredWideToSourceMatching())
        store.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertFalse(store.migrateStoredWideToSourceMatching())
        assertEquals(FidelityPolicy.WIDE, store.loadFidelityPolicy())
        assertFalse(newStore().migrateStoredWideToSourceMatching())
        assertEquals(FidelityPolicy.WIDE, newStore().loadFidelityPolicy())

        PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication())
        val fresh = newStore()
        assertFalse("absent key: nothing to rewrite", fresh.migrateStoredWideToSourceMatching())
        fresh.saveFidelityPolicy(FidelityPolicy.WIDE)
        assertFalse(fresh.migrateStoredWideToSourceMatching())
        assertEquals("a first-run Wide choice is kept", FidelityPolicy.WIDE, fresh.loadFidelityPolicy())
    }

    /**
     * TA1 (what tested): the raw DataStore snapshot before and after the migration of a stored WIDE: the policy key
     *   changes and, in the SAME snapshot, at least one further key (the migration-done marker, name-agnostic) has
     *   appeared (the snapshot read after the rewrite already carries the marker).
     * TA2 (user-observable): a crash during the update cannot leave a listener moved off Wide yet marked "not migrated"
     *   (which would move their next deliberate Wide choice), nor marked migrated yet still on Wide.
     * TA3 (semantics): scope I-5 ("a migration-done marker in the same edit"). True process death between two edits is the
     *   device leg; one `edit {}` makes the pair indivisible (`PlaybackStateStore.saveFidelityPolicy`'s own single-edit
     *   precedent, G3 R2).
     */
    @Test
    fun `the marker lands in the same snapshot as the rewrite`() = runBlocking {
        val store = newStore()
        store.saveFidelityPolicy(FidelityPolicy.WIDE)
        val raw = rawStore()
        val before = raw.data.first()
        assertEquals("WIDE", before[policyKey])
        assertTrue(store.migrateStoredWideToSourceMatching())
        val after = raw.data.first()
        assertEquals("SOURCE_MATCHING", after[policyKey])
        val added = after.asMap().keys.map { it.name } - before.asMap().keys.map { it.name }.toSet()
        assertTrue("the marker rides the same snapshot as the rewrite: added=$added", added.isNotEmpty())
    }
}
