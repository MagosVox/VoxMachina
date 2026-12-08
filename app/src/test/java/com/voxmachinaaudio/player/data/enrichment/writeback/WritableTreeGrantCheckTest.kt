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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.content.Intent
import android.net.Uri
import com.voxmachinaaudio.player.data.saf.RecordingGrantResolver
import com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [SharedApplyDispatch.livePersistedWriteGrantCheck] and
 * [SharedApplyDispatch.checkWriteGrant]: does the folder holding a song allow
 * saving tags right now.
 *
 * TA1 (mechanical): the check answers true only when the live persisted grants
 *   hold the song's tree (same provider, same tree id) with write permission;
 *   a read-only grant, no covering grant, a grant on another tree and a parent
 *   that is not inside any tree all answer false; the answer follows the grants
 *   as they are at each call.
 * TA2 (user-observable): a listener whose folder was allowed for reading only
 *   (or whose folder is no longer granted) is told so before a save is tried,
 *   instead of seeing "Couldn't reach the file. Try again." forever; a listener
 *   whose folder allows writing is never held back.
 * TA3 (semantics preserved): the check reads the platform's grants, not a
 *   cached list; a refusal carries the exact read-only wording and no other
 *   state; an admission yields no state (the caller proceeds).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WritableTreeGrantCheckTest {

    private val authority = "com.android.externalstorage.documents"
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private val musicTree = Uri.parse("content://$authority/tree/primary%3AMusic")
    private val podcastTree = Uri.parse("content://$authority/tree/primary%3APodcasts")
    private val otherProviderTree = Uri.parse("content://com.example.documents/tree/primary%3AMusic")

    /** The song's folder as the review screens hand it over: the tree root itself. */
    private val parentIsTreeRoot = musicTree

    /** The song's folder as a document inside the granted tree. */
    private val parentInsideTree =
        Uri.parse("content://$authority/tree/primary%3AMusic/document/primary%3AMusic%2FArtist")

    private fun resolver() = RecordingGrantResolver(RuntimeEnvironment.getApplication())

    private fun admits(resolver: RecordingGrantResolver, parent: Uri): Boolean = runBlocking {
        SharedApplyDispatch.livePersistedWriteGrantCheck(resolver)(parent)
    }

    @Test
    fun `a read and write grant on the songs tree admits`() {
        val r = resolver().apply { seed(musicTree, read or write) }

        assertTrue(admits(r, parentIsTreeRoot))
        assertTrue("a folder inside the granted tree is covered too", admits(r, parentInsideTree))
    }

    @Test
    fun `a read-only grant on the songs tree is refused`() {
        val r = resolver().apply { seed(musicTree, read) }

        assertFalse(admits(r, parentIsTreeRoot))
        assertFalse(admits(r, parentInsideTree))
    }

    @Test
    fun `no persisted grant at all is refused`() {
        assertFalse(admits(resolver(), parentIsTreeRoot))
    }

    @Test
    fun `a write grant on a different tree is refused`() {
        val r = resolver().apply { seed(podcastTree, read or write) }

        assertFalse(admits(r, parentIsTreeRoot))
    }

    @Test
    fun `a write grant with the same tree id from a different provider is refused`() {
        val r = resolver().apply { seed(otherProviderTree, read or write) }

        assertFalse(admits(r, parentIsTreeRoot))
    }

    @Test
    fun `a parent that is not inside any tree is refused even with a write grant held`() {
        val r = resolver().apply { seed(musicTree, read or write) }

        assertFalse(admits(r, Uri.parse("content://$authority/document/primary%3AMusic%2FArtist")))
    }

    @Test
    fun `a read-only grant beside a write grant on another tree does not admit the read-only one`() {
        val r = resolver().apply {
            seed(musicTree, read)
            seed(podcastTree, read or write)
        }

        assertFalse(admits(r, parentIsTreeRoot))
        assertTrue(admits(r, podcastTree))
    }

    @Test
    fun `the check follows the live grants at each call`() {
        val r = resolver().apply { seed(musicTree, read) }
        val check = SharedApplyDispatch.livePersistedWriteGrantCheck(r)

        assertFalse("read-only now", runBlocking { check(parentIsTreeRoot) })

        r.seed(musicTree, read or write)
        assertTrue("the folder was allowed again: the same check instance sees it", runBlocking { check(parentIsTreeRoot) })

        r.releasePersistableUriPermission(musicTree, read or write)
        assertFalse("the grant was removed: refused again", runBlocking { check(parentIsTreeRoot) })
    }

    @Test
    fun `a refusing check yields the read-only state with the exact wording`() = runBlocking {
        val state = SharedApplyDispatch.checkWriteGrant({ false }, parentIsTreeRoot, "test")

        assertEquals(
            WriteVisibleState.GrantReadOnly("This folder was allowed for reading only. Allow it again to save tags."),
            state,
        )
    }

    @Test
    fun `an admitting check yields no state and receives the parent it was asked about`() = runBlocking {
        var asked: Uri? = null

        val state = SharedApplyDispatch.checkWriteGrant({ uri -> asked = uri; true }, parentInsideTree, "test")

        assertNull(state)
        assertEquals(parentInsideTree, asked)
    }
}
