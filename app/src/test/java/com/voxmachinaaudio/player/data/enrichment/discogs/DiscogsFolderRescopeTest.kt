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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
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
 * [DiscogsFolderRescope] — Rite of the Wakeful Witness, Gate 2. Proves WW-INV-6
 * against real Room `excluded_discogs_folders` SQL: a re-inclusion (`toRemove`)
 * wakes the driver; an exclusion-only edit does not. This is the corrected
 * gate — the original design gated on `toAdd`, inverted (Gate 1 Veritas
 * architect P0).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsFolderRescopeTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun currentExclusions(): Set<String> =
        runBlocking { db.excludedDiscogsFolderDao().all().map { it.folderPath }.toSet() }

    @Test
    fun `re-including a folder (toRemove) wakes the driver and clears the exclusion`() = runBlocking {
        db.excludedDiscogsFolderDao().exclude(ExcludedDiscogsFolderEntity("/music/A"))
        var woke = false

        DiscogsFolderRescope.apply(
            dao = db.excludedDiscogsFolderDao(),
            currentExclusions = setOf("/music/A"),
            newExclusions = emptySet(),
        ) { woke = true }

        assertTrue("re-inclusion widens scope — the driver must be woken", woke)
        assertEquals("the exclusion row must be cleared", emptySet<String>(), currentExclusions())
    }

    @Test
    fun `an exclusion-only edit does NOT wake the driver`() = runBlocking {
        var woke = false

        DiscogsFolderRescope.apply(
            dao = db.excludedDiscogsFolderDao(),
            currentExclusions = emptySet(),
            newExclusions = setOf("/music/B"),
        ) { woke = true }

        assertFalse("newly excluding a folder only shrinks scope — no driver wake", woke)
        assertEquals("the folder must be excluded", setOf("/music/B"), currentExclusions())
    }

    @Test
    fun `a mixed edit with at least one re-inclusion wakes the driver`() = runBlocking {
        db.excludedDiscogsFolderDao().exclude(ExcludedDiscogsFolderEntity("/music/A"))
        var woke = false

        DiscogsFolderRescope.apply(
            dao = db.excludedDiscogsFolderDao(),
            currentExclusions = setOf("/music/A"),
            newExclusions = setOf("/music/B"),
        ) { woke = true }

        assertTrue("a re-inclusion present in the diff must wake the driver", woke)
        assertEquals("A re-included, B excluded", setOf("/music/B"), currentExclusions())
    }
}
