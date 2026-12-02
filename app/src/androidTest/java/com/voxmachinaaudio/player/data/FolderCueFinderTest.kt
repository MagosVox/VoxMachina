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
 * Instrumented smoke tests for [FolderCueFinder].
 *
 * **Scope minimum.** The SAF directory-walking surface — [android.provider.DocumentsContract]
 * + tree-URI `query` — requires a granted tree-URI fixture that the Vox androidTest harness
 * does not yet provision. These tests verify the cache-shape + null-path discipline that
 * does NOT require a real granted tree:
 *
 *  - Construction with a real [Context] succeeds.
 *  - [FolderCueFinder.clearCache] is a no-op on a fresh instance.
 *  - Lookup against a non-SAF / non-grantable URI returns null without throwing.
 *
 * Full SAF-walker coverage (multi-CUE folder, FILE-match hit/miss, cache-hit count,
 * broken-CUE fall-through) is deferred to a follow-on test pass that wires a
 * `DocumentsContract.buildTreeDocumentUri` fixture against the test app's external storage.
 *
 * Rite of the Folder Witnesses — Gate 2.
 */
@RunWith(AndroidJUnit4::class)
class FolderCueFinderTest {

    private lateinit var ctx: Context
    private lateinit var finder: FolderCueFinder

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        finder = FolderCueFinder(ctx, CueSheetParser)
    }

    @Test
    fun clearCache_on_fresh_instance_is_a_noop() {
        finder.clearCache()
        finder.clearCache()
    }

    @Test
    fun findCueLookupForFolder_against_unreachable_tree_returns_null() {
        // A synthetic tree URI without a corresponding grant is treated as
        // "no children" by ContentResolver.query — the walker returns the empty
        // sentinel and the lookup yields null without throwing.
        val unreachable = android.net.Uri.parse("content://does.not.exist/tree/foo")
        assertNull(finder.findCueLookupForFolder(unreachable, "doc:nope", "anyfile.dff"))
    }

}
