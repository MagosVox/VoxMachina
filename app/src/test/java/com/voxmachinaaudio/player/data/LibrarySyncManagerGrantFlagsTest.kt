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

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.saf.RecordingGrantResolver
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * [LibrarySyncManager]: removing a music folder gives back both of its system
 * grants, and a folder granted after a screen opened is seen by the next save.
 *
 * TA1 (mechanical): [LibrarySyncManager.revokeLibraryRoot] releases the read
 *   and the write flag of the folder's persisted grant (and does not fail on a
 *   folder that only ever held read); [LibrarySyncManager.clearGrantSnapshot]
 *   drops the cached folder list so [LibrarySyncManager.resolveTreeUriFor]
 *   reads the current one.
 * TA2 (user-observable): removing a folder from the library leaves no saved
 *   access to it behind, including the access that lets the app save tags; and
 *   after the listener adds a folder while a review screen is open, the next
 *   save to a song in that folder finds the folder instead of reporting that
 *   the file can't be reached.
 * TA3 (semantics preserved): the revoke cascade for a read-only grant is
 *   unchanged; the cached folder list still serves repeat lookups until it is
 *   cleared (the stale-first assertion pins that the cache exists, so the
 *   after-clear assertion can fail).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerGrantFlagsTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private lateinit var resolver: RecordingGrantResolver

    private val authority = "com.android.externalstorage.documents"
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    @Before
    fun setUp() = runBlocking {
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("grant_flags_test")
        resolver = RecordingGrantResolver(RuntimeEnvironment.getApplication())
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
            LibraryRootEntity(
                treeUri = treeUriFor(docId),
                displayName = docId,
                authority = authority,
                grantedAt = 0L,
            ),
        )
    }

    /** A context whose content resolver is the recording one; everything else is the real app. */
    private fun contextWithResolver(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getContentResolver(): ContentResolver = resolver
    }

    private fun buildManager(ctx: Context = RuntimeEnvironment.getApplication()): LibrarySyncManager {
        val storeFile = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        val store = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { storeFile }))
        return LibrarySyncManager(ctx = ctx, songDao = db.songDao(), upgradeStateStore = store)
    }

    @Test
    fun `revoking a folder releases both its read and its write grant`() = runBlocking {
        val tree = treeUriFor("primary:Music")
        addRoot("primary:Music")
        resolver.seed(Uri.parse(tree), read or write)

        buildManager(contextWithResolver()).revokeLibraryRoot(tree)

        assertEquals(
            "no access of any kind is left persisted for the removed folder",
            0,
            resolver.persistedFlags(Uri.parse(tree)),
        )
        val released = resolver.releaseCalls.filter { it.first == Uri.parse(tree) }.fold(0) { acc, c -> acc or c.second }
        assertEquals("both flags were handed back", read or write, released)
    }

    @Test
    fun `revoking a folder that only ever held read access completes and leaves nothing persisted`() = runBlocking {
        val tree = treeUriFor("primary:Music")
        addRoot("primary:Music")
        resolver.seed(Uri.parse(tree), read)

        buildManager(contextWithResolver()).revokeLibraryRoot(tree)

        assertEquals(0, resolver.persistedFlags(Uri.parse(tree)))
        assertNull("the library row is removed too", runBlocking { db.libraryRootDao().all().firstOrNull() })
    }

    @Test
    fun `a folder granted after a lookup is seen once the grant snapshot is cleared`() = runBlocking {
        addRoot("primary:Music")
        val manager = buildManager()
        assertNotNull(
            "first lookup resolves the folder that already exists",
            manager.resolveTreeUriFor(authority, "primary:Music/a.flac"),
        )

        addRoot("1234-ABCD:Albums")

        assertNull(
            "the cached folder list is still served before it is cleared",
            manager.resolveTreeUriFor(authority, "1234-ABCD:Albums/b.flac"),
        )
        manager.clearGrantSnapshot()
        assertEquals(
            "after the clear the newly granted folder is found",
            treeUriFor("1234-ABCD:Albums"),
            manager.resolveTreeUriFor(authority, "1234-ABCD:Albums/b.flac").toString(),
        )
    }
}
