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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.petition.InMemoryPreferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * [SilentPetitionStore] — Rite of the Silent Petition, G1. Real file-backed DataStore round-trips
 * (JVM, no Robolectric — the same `PreferenceDataStoreFactory.create` route the tree's
 * `LibraryUpgradeStateStoreTest` uses) plus the injected-failure path for the fail-closed read.
 * `memory/completed/campaign_rite_of_the_silent_petition.md` §2 step 1, §5.
 */
class SilentPetitionStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var file: File
    private var scopeJob: Job? = null

    @Before
    fun setUp() {
        file = File(tmp.newFolder(), "silent_petition_prefs.preferences_pb")
    }

    @After
    fun tearDown() {
        scopeJob?.cancel()
    }

    /** Opens the store over [file]; a previous open is closed first — the simulated restart. */
    private fun openStore(): SilentPetitionStore {
        scopeJob?.cancel()
        val job = SupervisorJob()
        scopeJob = job
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { file },
        )
        return SilentPetitionStore(dataStore)
    }

    /**
     * TA1 (what tested): Opens a store over an empty file; asserts `readOnce()` returns
     *   `State(petitioned = false, baselineMs = null)`.
     *
     * TA2 (user-observable): A fresh install is neither marked as already asked nor given a
     *   baseline before its first evaluation — the listener's first hour has not been mis-counted.
     *
     * TA3 (semantics): Preserves campaign §2 step 1 (the store returns `(petitioned, baselineMs?)`
     *   hydrated by construction) and §1.5 (once ever — the default must be "not yet").
     */
    @Test
    fun `fresh install reads not-petitioned with no baseline`() = runBlocking {
        assertEquals(SilentPetitionStore.State(petitioned = false, baselineMs = null), openStore().readOnce())
    }

    /**
     * TA1 (what tested): Calls `writeBaseline(180_000_000)` then reads twice, then reopens the
     *   file in a second store instance and reads again; asserts the baseline is stable at the
     *   written value across all three reads and the petitioned flag stays false.
     *
     * TA2 (user-observable): The hour a long-time listener earns "under this version" is counted
     *   from one fixed starting point that survives app restarts — it does not drift or restart.
     *
     * TA3 (semantics): Preserves campaign §1.12 / §2 step 2 (the baseline is persisted and reads
     *   back stable across a restart) and §6 I2 (the hour is counted from the stored baseline).
     *   Write-once-ness is asserted by the next test.
     */
    @Test
    fun `writeBaseline persists and re-reads stable across a restart`() = runBlocking {
        val first = openStore()
        first.writeBaseline(180_000_000L)
        assertEquals(180_000_000L, first.readOnce().baselineMs)
        assertEquals(180_000_000L, first.readOnce().baselineMs)

        val afterRestart = openStore().readOnce()
        assertEquals(180_000_000L, afterRestart.baselineMs)
        assertFalse(afterRestart.petitioned)
    }

    /**
     * TA1 (what tested): Calls `writeBaseline(100)` then `writeBaseline(999)` (and once more after a
     *   restart); asserts the stored baseline is still 100 each time.
     *
     * TA2 (user-observable): The fresh hour a listener earns under this version can never be
     *   restarted or pushed later by a second baseline write; the card cannot be postponed again
     *   and again by repeated evaluations.
     *
     * TA3 (semantics): Preserves campaign §1.12 / §2 step 2 ("one write, once per install") and
     *   §6 I2 (baseline written once from the same reader).
     */
    @Test
    fun `a second writeBaseline with a different value leaves the first`() = runBlocking {
        val first = openStore()
        first.writeBaseline(100L)
        first.writeBaseline(999L)
        assertEquals(100L, first.readOnce().baselineMs)

        val afterRestart = openStore()
        afterRestart.writeBaseline(5_000L)
        assertEquals(100L, afterRestart.readOnce().baselineMs)
    }

    /**
     * TA1 (what tested): Calls `markPetitioned()` twice, reads, reopens the file in a second store
     *   and reads; asserts `petitioned == true` each time and that a previously written baseline is
     *   untouched by the marks.
     *
     * TA2 (user-observable): Once the card has been launched the listener is never asked again,
     *   not even after the app is killed and reopened; a repeated mark changes nothing.
     *
     * TA3 (semantics): Preserves campaign §1.5 (once, then done), §2 step 7 (idempotent awaited
     *   commit) and §6 I1 (the flag, once committed, persists).
     */
    @Test
    fun `markPetitioned is idempotent and survives a restart`() = runBlocking {
        val first = openStore()
        first.writeBaseline(42L)
        first.markPetitioned()
        first.markPetitioned()
        assertTrue(first.readOnce().petitioned)

        val afterRestart = openStore().readOnce()
        assertTrue(afterRestart.petitioned)
        assertEquals(42L, afterRestart.baselineMs)
    }

    /**
     * TA1 (what tested): Writes garbage bytes into the preferences file, then calls `readOnce()`
     *   (a real `CorruptionException` from DataStore); asserts it returns `petitioned == true`
     *   instead of throwing.
     *
     * TA2 (user-observable): A damaged settings file can never crash the Engine from the silent
     *   rite and can never cause the card to appear repeatedly; at worst the listener is not asked.
     *
     * TA3 (semantics): Preserves campaign §2 "Failure directions" (unreadable store → treated as
     *   petitioned, fail-closed, logged at debug) and §1.5 (never twice).
     */
    @Test
    fun `a corrupt preferences file reads as petitioned — fail closed`() = runBlocking {
        file.writeBytes(byteArrayOf(0x7F, 0x00, 0x13, 0x37, 0x42, 0x42, 0x42, 0x42, 0x42))
        val state = openStore().readOnce()
        assertTrue("an unreadable store must fail closed", state.petitioned)
    }

    /**
     * TA1 (what tested): Backs the store with an in-memory DataStore whose `data` flow throws a
     *   plain `IOException`; asserts `readOnce()` returns `petitioned == true`, and that a
     *   non-IO failure is NOT swallowed (an `IllegalStateException` propagates).
     *
     * TA2 (user-observable): A disk read failure produces silence, not a crash and not a card;
     *   a programming error is not hidden behind the same silence.
     *
     * TA3 (semantics): Preserves campaign §2 failure directions — `.catch` covers the I/O class
     *   only, fail-closed.
     */
    @Test
    fun `an IOException on read is fail-closed and other exceptions propagate`() = runBlocking {
        val failing = InMemoryPreferencesDataStore().apply { readFailure = IOException("disk") }
        assertTrue(failing.storeView().readOnce().petitioned)

        val bug = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> {
                throw IllegalStateException("bug")
            }

            override suspend fun updateData(
                transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ) = error("unused")
        }
        val thrown = runCatching { SilentPetitionStore(bug).readOnce() }.exceptionOrNull()
        assertTrue("non-IO failure must propagate, was $thrown", thrown is IllegalStateException)
    }

    /**
     * TA1 (what tested): Marks and baselines a store, calls `clearAllForTest()`, reads; asserts
     *   `(false, null)`.
     *
     * TA2 (user-observable): None — this is test isolation, not a listener-visible behaviour: it
     *   guarantees the other petition tests start from the fresh-install state, and that the
     *   reset seam really clears both keys.
     *
     * TA3 (semantics): Preserves the `clearAllForTest` convention of the sibling one-shot stores
     *   (`QuietSurfacePreferenceStore`, `LoudnessAcquisitionPreferenceStore`).
     */
    @Test
    fun `clearAllForTest returns the store to a fresh install`() = runBlocking {
        val store = openStore()
        store.writeBaseline(7L)
        store.markPetitioned()
        store.clearAllForTest()
        assertEquals(SilentPetitionStore.State(petitioned = false, baselineMs = null), store.readOnce())
        assertNull(store.readOnce().baselineMs)
    }
}
