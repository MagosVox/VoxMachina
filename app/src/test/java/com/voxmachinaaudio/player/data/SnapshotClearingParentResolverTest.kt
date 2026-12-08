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

package com.voxmachinaaudio.player.data

import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.enrichment.writeback.snapshotClearingParentResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * [snapshotClearingParentResolver]: the folder lookup the review screens use
 * to find the folder of a song being saved.
 *
 * TA1 (mechanical): the wrapper calls its clear action exactly once before
 *   each lookup, in order, and returns the lookup's result unchanged (the
 *   same instance, and null stays null); with a real [LibrarySyncManager], a
 *   folder granted between two lookups through the wrapper is found by the
 *   second.
 * TA2 (user-observable): a listener who allows a folder while a review
 *   screen is open, then taps Accept, has the song's folder found instead of
 *   being told the file can't be reached.
 * TA3 (semantics preserved): the lookup itself is untouched (result passes
 *   through); the real-manager case first shows the cached list is stale
 *   without the wrapper, so the wrapper is what makes the difference.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SnapshotClearingParentResolverTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private val authority = "com.android.externalstorage.documents"

    @Before
    fun setUp() = runBlocking {
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("snapshot_resolver_test")
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        AppDatabase.resetForTest()
    }

    private fun treeUriFor(docId: String): String = "content://$authority/tree/${Uri.encode(docId)}"

    private fun addRoot(docId: String) = runBlocking {
        db.libraryRootDao().add(
            LibraryRootEntity(treeUri = treeUriFor(docId), displayName = docId, authority = authority, grantedAt = 0L),
        )
    }

    private fun buildManager(): LibrarySyncManager {
        val storeFile = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        val store = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { storeFile }))
        return LibrarySyncManager(ctx = RuntimeEnvironment.getApplication(), songDao = db.songDao(), upgradeStateStore = store)
    }

    @Test
    fun `the snapshot is cleared once before each lookup and the result passes through unchanged`() = runBlocking {
        val events = mutableListOf<String>()
        val first = Uri.parse("content://fake/first")
        val results = ArrayDeque<Uri?>(listOf(first, null))
        val resolver = snapshotClearingParentResolver(
            clearSnapshot = { events += "clear" },
            resolve = { id -> events += "resolve:$id"; results.removeFirst() },
        )

        val a = resolver(7L)
        val b = resolver(8L)

        assertEquals(listOf("clear", "resolve:7", "clear", "resolve:8"), events)
        assertSame("the lookup's own result is returned", first, a)
        assertNull("an unfound folder stays unfound", b)
    }

    @Test
    fun `a folder granted between two lookups through the wrapper is found by the second`() = runBlocking {
        addRoot("primary:Music")
        val manager = buildManager()
        val bare: suspend (Long) -> Uri? = { manager.resolveTreeUriFor(authority, "1234-ABCD:Albums/b.flac") }
        val wrapped = snapshotClearingParentResolver(clearSnapshot = manager::clearGrantSnapshot, resolve = bare)

        assertNull("before the grant nothing is found", wrapped(1L))

        addRoot("1234-ABCD:Albums")

        assertNull("without the wrapper the cached list is still served", bare(1L))
        val found = wrapped(1L)
        assertNotNull("through the wrapper the new folder is found", found)
        assertEquals(treeUriFor("1234-ABCD:Albums"), found.toString())
    }
}
