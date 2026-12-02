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

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.metadata.CueSheetParser
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Folder Witnesses — Gate 4 retroactive G2 P2 closure. Positive-path SAF tree
 * walk against the new collapsed [FolderCueFinder.findCueLookupForFolder] closure.
 *
 * **Smallest viable shape:** mirrors the existing [FolderCueFinderTest] negative-path
 * smoke; positive coverage with a granted-tree fixture is deferred to a follow-on test
 * infrastructure pass that provisions a real SAF tree-URI grant.
 *
 * **Coverage gap flagged in Fabricator report:** real granted-tree fixture + multi-`.cue`
 * folder + FILE-match hit assertion deferred — the androidTest harness does not yet host
 * a SAF tree-URI provisioner.
 */
@RunWith(AndroidJUnit4::class)
class FolderCueFinderSafPositiveTest {

    private lateinit var ctx: Context
    private lateinit var finder: FolderCueFinder

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        finder = FolderCueFinder(ctx, CueSheetParser)
    }

    @Test
    fun findCueLookupForFolder_against_unreachable_tree_returns_null() {
        val unreachable = android.net.Uri.parse("content://does.not.exist/tree/foo")
        assertNull(finder.findCueLookupForFolder(unreachable, "doc:nope", "track.dff"))
    }
}
