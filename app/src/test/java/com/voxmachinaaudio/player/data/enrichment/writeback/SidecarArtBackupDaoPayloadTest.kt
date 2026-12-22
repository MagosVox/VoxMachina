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

import com.voxmachinaaudio.player.data.db.PagedReadTestBase
import com.voxmachinaaudio.player.data.enrichment.payloadBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [SidecarArtBackupDao]'s existence read and piece read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SidecarArtBackupDaoPayloadTest : PagedReadTestBase() {

    private val piece = 1024 * 1024

    private val dao get() = db.sidecarArtBackupDao()

    private suspend fun store(name: String, bytes: ByteArray) =
        dao.upsert(SidecarArtBackupEntity("auth", "parent", bytes, name, 1L))

    /**
     * TA1 (what tested): Stores an empty and a multi-piece image under different names; each read returns
     *   its own bytes.
     *
     * TA2 (user-observable): Undoing a cover change restores the replaced folder image whole.
     *
     * TA3 (semantics): Local contract: stored bytes and read bytes are equal.
     */
    @Test
    fun `readBackupArt returns the named file whole, empty or in several pieces`() = runBlocking {
        val sizes = listOf(0, 5 * piece + 7)
        sizes.forEachIndexed { i, size -> store("$i.jpg", payloadBytes(size, i)) }
        sizes.forEachIndexed { i, size ->
            val read = dao.readBackupArt("auth", "parent", "$i.jpg")
            assertArrayEquals("size $size", payloadBytes(size, i), read)
        }
    }

    /**
     * TA1 (what tested): Varies each part of the folder key; existence is false and the read null.
     *
     * TA2 (user-observable): A cover revert never puts another folder's or file's image in place.
     *
     * TA3 (semantics): Local contract: a backup is keyed by authority, folder and file name.
     */
    @Test
    fun `existence and the piece read match the whole folder key`() = runBlocking {
        store("cover.jpg", ByteArray(0))
        assertTrue(dao.existsByFolderKey("auth", "parent", "cover.jpg"))
        for ((a, p, n) in listOf(
            Triple("other", "parent", "cover.jpg"),
            Triple("auth", "other", "cover.jpg"),
            Triple("auth", "parent", "other.jpg"),
        )) {
            assertFalse(dao.existsByFolderKey(a, p, n))
            assertNull(dao.readBackupArt(a, p, n))
        }
    }
}
