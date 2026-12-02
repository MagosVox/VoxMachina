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

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The path-level proof that a sync holds every new file: the real [LibrarySyncManager.sync] over new files
 * on both the MediaStore leg and the folder (SAF) leg makes every one of them a row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncNewFilesBothLegsTest {

    private val h = SyncHarness()

    @Before
    fun setUp() = h.setUp()

    @After
    fun tearDown() = h.tearDown()

    @Test
    fun `a sync with new files on both the MediaStore and folder legs makes every one of them a row`() = runBlocking {
        val ms = spotPool("m", 25, listOf(MS_DIR))
        val folder = spotPool("f", 25, listOf("rootA", "rootA/d1", "rootB"))
        h.grantMediaStoreScope()
        h.grantFolderRoot("rootA")
        h.grantFolderRoot("rootB")
        h.addFiles(ms)
        h.addFiles(folder)
        h.install()

        h.sync()

        val expected = (ms + folder).map(::keyOf).toSet()
        assertEquals(50, expected.size)
        assertEquals("every new file on both legs is a row", expected, h.heldKeys())
        assertEquals(50, h.heldCount())
    }
}
