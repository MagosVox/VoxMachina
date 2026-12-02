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
 * Direct proof for [LibrarySyncManager.resolveTreeUriFor] (and the FIX 3
 * volume-UUID-case-insensitive comparator it delegates to,
 * [LibrarySyncManager.docIdEqualsOrIsUnderRoot]) — Rite of the Reachable
 * File remediation (Veritas Logis P0 / Juris P1): the changed, shared
 * method had zero direct test coverage — every prior [LibrarySyncManager]
 * test that touches grant resolution injects a fake lambda
 * ([MediaAnnalist.resolveTreeUri]) rather than driving the real resolver.
 *
 * This file drives the REAL [LibrarySyncManager.resolveTreeUriFor] against a
 * real (Robolectric-hosted, process-singleton) [AppDatabase] seeded with real
 * [LibraryRootEntity] grants — the same cross-class discipline as
 * [LibrarySyncManagerSteadfastCensusG1Test] — so the actual
 * `DocumentsContract.getTreeDocumentId` parse + `docIdEqualsOrIsUnderRoot`
 * comparison run exactly as they would on-device, not through a stub.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): [LibrarySyncManager.resolveTreeUriFor] resolves a
 *   persisted grant whose root docId volume-UUID segment matches the queried
 *   `parentDocId`'s segment case-insensitively (FIX 3), rejects a genuinely
 *   different volume, rejects a sibling-prefix docId (relpath stays
 *   exact-case), and resolves an identical-case exact match.
 * TA2 (user-observable): a listener on an OEM SD-card whose SAF provider
 *   hands back a differently-cased volume-UUID docId than the one the OS's
 *   own path-derived `parentDocId` carries no longer has cover-art writes
 *   (and sidecar lookups) perpetually fail-closed for that volume.
 * TA3 (invariant): the fix cannot cross-match a sibling directory that
 *   merely shares a volume-UUID and a path prefix (`Music` vs
 *   `MusicVideos`) — the relpath portion of the docId stays exact-case.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerResolveTreeUriForTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("resolve_tree_uri_for_test")
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        // Cross-class Robolectric harness discipline — see AppDatabase.resetForTest KDoc
        // (LibrarySyncManagerSteadfastCensusG1Test precedent).
        AppDatabase.resetForTest()
    }

    private val authority = "com.android.externalstorage.documents"

    /** Builds a syntactically real SAF tree URI for [docId] under the externalstorage authority. */
    private fun treeUriFor(docId: String): String =
        "content://$authority/tree/${Uri.encode(docId)}"

    private fun grant(docId: String) = runBlocking {
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = treeUriFor(docId),
                displayName = docId,
                authority = authority,
                grantedAt = 0L,
            ),
        )
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val storeFile = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibraryUpgradeStateStore(ds)
    }

    private fun buildManager(): LibrarySyncManager = LibrarySyncManager(
        ctx = RuntimeEnvironment.getApplication(),
        songDao = db.songDao(),
        upgradeStateStore = makeUpgradeStateStore(),
    )

    // =========================================================================
    // FIX 3 target — case-divergent volume-UUID segment: the grant IS resolved.
    // =========================================================================

    @Test
    fun `resolveTreeUriFor matches a grant whose volume-UUID segment differs only in case`() = runBlocking {
        grant("9016-4EF8:Music")

        val resolved = buildManager().resolveTreeUriFor(authority, "9016-4ef8:Music/Track.flac")

        assertNotNull(
            "a grant differing only in the volume-UUID segment's CASE must still resolve — " +
                "this is the OEM SD-card defect FIX 3 cures",
            resolved,
        )
        assertEquals(treeUriFor("9016-4EF8:Music"), resolved.toString())
    }

    // =========================================================================
    // Genuine different-volume rejection — no cross-volume leakage.
    // =========================================================================

    @Test
    fun `resolveTreeUriFor returns null when the only grant covers a different volume entirely`() = runBlocking {
        grant("BBBB-2222:Music")

        val resolved = buildManager().resolveTreeUriFor(authority, "AAAA-1111:Music/Track.flac")

        assertNull(
            "a grant on a genuinely different volume-UUID must never resolve, case-fold or not",
            resolved,
        )
    }

    // =========================================================================
    // Sibling-prefix rejection — relpath stays exact-case, `Music` must not swallow `MusicVideos`.
    // =========================================================================

    @Test
    fun `resolveTreeUriFor returns null for a sibling-prefix directory sharing only a path prefix`() = runBlocking {
        grant("9016-4EF8:Music")

        val resolved = buildManager().resolveTreeUriFor(authority, "9016-4EF8:MusicVideos/x")

        assertNull(
            "the relpath comparison must stay exact — `MusicVideos` is a SIBLING of `Music`, " +
                "not a descendant, and must not be swallowed by a loosened prefix check",
            resolved,
        )
    }

    // =========================================================================
    // Baseline — identical-case exact match still resolves (no regression from FIX 3).
    // =========================================================================

    @Test
    fun `resolveTreeUriFor resolves an identical-case exact match`() = runBlocking {
        grant("9016-4EF8:Music")

        val resolved = buildManager().resolveTreeUriFor(authority, "9016-4EF8:Music")

        assertNotNull("an identical-case exact match must resolve", resolved)
        assertEquals(treeUriFor("9016-4EF8:Music"), resolved.toString())
    }
}
