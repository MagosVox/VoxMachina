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

package com.voxmachinaaudio.player.network.library

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Checks the shared first-page folder decorator: the folder leads the first page only, the
 * completed count then includes it, a partial result keeps it, and nothing changes when the
 * decorator is not used or before any page has passed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstPageFolderDecoratorTest {

    private val folder = NetworkContainer("playlists", "Server Playlists", null)
    private val album = NetworkContainer("album:1", "Psalms", 5)
    private val other = NetworkContainer("album:2", "Hymns", 4)

    private suspend fun decorate(vararg results: BrowsePageResult): List<BrowsePageResult> {
        val out = mutableListOf<BrowsePageResult>()
        val decorator = FirstPageFolderDecorator(FlowCollector { out += it }, folder)
        results.forEach { decorator.emit(it) }
        return out
    }

    @Test
    fun `the folder leads the first page only`() = runTest {
        val out = decorate(
            BrowsePageResult.Page(emptyList(), listOf(album)),
            BrowsePageResult.Page(emptyList(), listOf(other)),
        )

        assertEquals(listOf(folder, album), (out[0] as BrowsePageResult.Page).containers)
        assertEquals(listOf(other), (out[1] as BrowsePageResult.Page).containers)
    }

    @Test
    fun `completed counts the folder once a page has carried it`() = runTest {
        val out = decorate(
            BrowsePageResult.Page(emptyList(), listOf(album)),
            BrowsePageResult.Completed(0, 1),
        )

        assertEquals(BrowsePageResult.Completed(0, 2), out[1])
    }

    @Test
    fun `completed is unchanged when no page carried the folder`() = runTest {
        assertEquals(listOf<BrowsePageResult>(BrowsePageResult.Completed(0, 0)), decorate(BrowsePageResult.Completed(0, 0)))
    }

    @Test
    fun `a partial result after the first page keeps the folder`() = runTest {
        val out = decorate(
            BrowsePageResult.Page(emptyList(), listOf(album)),
            BrowsePageResult.PartialWithError(emptyList(), listOf(album, other), "cause"),
        )

        assertEquals(listOf(folder, album, other), (out[1] as BrowsePageResult.PartialWithError).containers)
    }

    @Test
    fun `a partial result before any page and an error pass through untouched`() = runTest {
        val partial = BrowsePageResult.PartialWithError(emptyList(), listOf(album), "cause")
        val error = BrowsePageResult.Error("boom", false, null)

        assertEquals(listOf<BrowsePageResult>(partial, error), decorate(partial, error))
    }
}
