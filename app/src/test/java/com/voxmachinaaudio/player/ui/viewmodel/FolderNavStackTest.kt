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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.FolderNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for folder navigation stack logic: navigate functions,
 * [PlaybackViewModel.currentFolderNode] derivation, and stack pruning on
 * library rescan.
 *
 * ViewModel navigation mutations are tested directly on [PlaybackViewModel]
 * with a test Main dispatcher (required for [viewModelScope] initialization).
 * [currentFolderNode] derivation and stack pruning are also tested as
 * isolated pure functions that mirror the combine/collect lambdas — this
 * avoids requiring [bindService] (which needs an Android [Context] and live
 * [PlaybackEngine]) while fully verifying the algorithm.
 *
 * Rite of the Winding Stair — Gate 4.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FolderNavStackTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // -------------------------------------------------------------------------
    // navigateIntoFolder — push path onto stack
    // -------------------------------------------------------------------------

    @Test
    fun `navigateIntoFolder - appends path to empty stack`() {
        val vm = PlaybackViewModel()
        vm.navigateIntoFolder("/storage/emulated/0/Music")
        assertEquals(listOf("/storage/emulated/0/Music"), vm.folderNavStack.value)
    }

    @Test
    fun `navigateIntoFolder - appends successive paths in order`() {
        val vm = PlaybackViewModel()
        vm.navigateIntoFolder("/storage/emulated/0/Music")
        vm.navigateIntoFolder("/storage/emulated/0/Music/Rock")
        assertEquals(
            listOf("/storage/emulated/0/Music", "/storage/emulated/0/Music/Rock"),
            vm.folderNavStack.value,
        )
    }

    @Test
    fun `navigateIntoFolder - three levels deep accumulates correctly`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        val b = "$a/Rock"
        val c = "$b/Classic"
        vm.navigateIntoFolder(a)
        vm.navigateIntoFolder(b)
        vm.navigateIntoFolder(c)
        assertEquals(listOf(a, b, c), vm.folderNavStack.value)
    }

    // -------------------------------------------------------------------------
    // navigateFolderUp — pop from stack
    // -------------------------------------------------------------------------

    @Test
    fun `navigateFolderUp - removes last entry from two-entry stack`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        val b = "$a/Rock"
        vm.navigateIntoFolder(a)
        vm.navigateIntoFolder(b)
        vm.navigateFolderUp()
        assertEquals(listOf(a), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderUp - on single entry returns empty stack`() {
        val vm = PlaybackViewModel()
        vm.navigateIntoFolder("/storage/emulated/0/Music")
        vm.navigateFolderUp()
        assertEquals(emptyList<String>(), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderUp - on empty stack is a no-op`() {
        val vm = PlaybackViewModel()
        vm.navigateFolderUp()
        assertEquals(emptyList<String>(), vm.folderNavStack.value)
    }

    // -------------------------------------------------------------------------
    // navigateFolderToRoot — reset to empty
    // -------------------------------------------------------------------------

    @Test
    fun `navigateFolderToRoot - clears a non-empty stack`() {
        val vm = PlaybackViewModel()
        vm.navigateIntoFolder("/storage/emulated/0/Music")
        vm.navigateIntoFolder("/storage/emulated/0/Music/Rock")
        vm.navigateFolderToRoot()
        assertEquals(emptyList<String>(), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderToRoot - on empty stack is a no-op`() {
        val vm = PlaybackViewModel()
        vm.navigateFolderToRoot()
        assertEquals(emptyList<String>(), vm.folderNavStack.value)
    }

    // -------------------------------------------------------------------------
    // navigateFolderTo — truncate stack to target path (take semantics)
    // -------------------------------------------------------------------------

    @Test
    fun `navigateFolderTo - truncates to mid-stack path`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        val b = "$a/Rock"
        val c = "$b/Classic"
        vm.navigateIntoFolder(a)
        vm.navigateIntoFolder(b)
        vm.navigateIntoFolder(c)
        vm.navigateFolderTo(b)
        assertEquals(listOf(a, b), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderTo - navigating to top of stack leaves stack unchanged`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        val b = "$a/Rock"
        vm.navigateIntoFolder(a)
        vm.navigateIntoFolder(b)
        vm.navigateFolderTo(b)
        assertEquals(listOf(a, b), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderTo - navigating to bottom of stack leaves only that entry`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        val b = "$a/Rock"
        val c = "$b/Classic"
        vm.navigateIntoFolder(a)
        vm.navigateIntoFolder(b)
        vm.navigateIntoFolder(c)
        vm.navigateFolderTo(a)
        assertEquals(listOf(a), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderTo - path not in stack leaves stack unchanged`() {
        val vm = PlaybackViewModel()
        val a = "/storage/emulated/0/Music"
        vm.navigateIntoFolder(a)
        vm.navigateFolderTo("/storage/emulated/0/Other")
        assertEquals(listOf(a), vm.folderNavStack.value)
    }

    @Test
    fun `navigateFolderTo - on empty stack with unknown path leaves stack empty`() {
        val vm = PlaybackViewModel()
        vm.navigateFolderTo("/storage/emulated/0/Music")
        assertEquals(emptyList<String>(), vm.folderNavStack.value)
    }

    // -------------------------------------------------------------------------
    // currentFolderNode derivation — pure-function mirror of combine lambda
    // -------------------------------------------------------------------------

    /**
     * Direct mirror of the [PlaybackViewModel.currentFolderNode] combine lambda.
     *
     * Tested here as a pure function because [PlaybackViewModel._allSongs] is
     * inaccessible without [bindService]; this verifies the traversal algorithm
     * in isolation without requiring Android infrastructure.
     */
    private fun resolveCurrentNode(tree: List<FolderNode>, stack: List<String>): FolderNode? {
        if (stack.isEmpty()) return null
        var nodes: List<FolderNode> = tree
        var current: FolderNode? = null
        for (path in stack) {
            val next = nodes.find { it.path == path } ?: return current
            current = next
            nodes = next.subfolders
        }
        return current
    }

    private fun leaf(path: String, name: String = path.substringAfterLast('/')) =
        FolderNode(path = path, name = name, subfolders = emptyList(), tracks = emptyList())

    @Test
    fun `resolveCurrentNode - empty stack returns null`() {
        assertNull(resolveCurrentNode(listOf(leaf("/music")), emptyList()))
    }

    @Test
    fun `resolveCurrentNode - single-level stack returns matching node`() {
        val node = leaf("/music")
        assertEquals(node, resolveCurrentNode(listOf(node), listOf("/music")))
    }

    @Test
    fun `resolveCurrentNode - two-level stack returns leaf node`() {
        val child = leaf("/music/rock")
        val parent = FolderNode("/music", "music", listOf(child), emptyList())
        assertEquals(child, resolveCurrentNode(listOf(parent), listOf("/music", "/music/rock")))
    }

    @Test
    fun `resolveCurrentNode - stack path not found at root returns null`() {
        assertNull(resolveCurrentNode(listOf(leaf("/music")), listOf("/other")))
    }

    @Test
    fun `resolveCurrentNode - stack deeper than tree returns deepest valid node`() {
        // Stack references a non-existent subfolder — returns last node that resolved.
        val parent = leaf("/music")
        val tree = listOf(parent)
        // parent has no subfolders, so /music/nonexistent won't resolve
        assertEquals(parent, resolveCurrentNode(tree, listOf("/music", "/music/nonexistent")))
    }

    @Test
    fun `resolveCurrentNode - selects correct sibling at each depth`() {
        val jazzChild = leaf("/music/jazz")
        val rockChild = leaf("/music/rock")
        val musicNode = FolderNode("/music", "music", listOf(jazzChild, rockChild), emptyList())
        assertEquals(rockChild, resolveCurrentNode(listOf(musicNode), listOf("/music", "/music/rock")))
        assertEquals(jazzChild, resolveCurrentNode(listOf(musicNode), listOf("/music", "/music/jazz")))
    }

    // -------------------------------------------------------------------------
    // Stack pruning logic — pure-function mirror of bindService pruning coroutine
    // -------------------------------------------------------------------------

    /**
     * Direct mirror of the stack pruning coroutine in [PlaybackViewModel.bindService].
     *
     * After a library rescan, [folderTree] may change (folders deleted/renamed).
     * This logic truncates the nav stack to the deepest path that still exists
     * in the new tree, preventing stale-path display.
     */
    private fun pruneStack(tree: List<FolderNode>, stack: List<String>): List<String> {
        if (stack.isEmpty()) return stack
        val validStack = mutableListOf<String>()
        var nodes = tree
        for (path in stack) {
            val node = nodes.find { it.path == path } ?: break
            validStack.add(path)
            nodes = node.subfolders
        }
        return validStack
    }

    @Test
    fun `pruneStack - fully valid stack is returned unchanged`() {
        val child = leaf("/music/rock")
        val parent = FolderNode("/music", "music", listOf(child), emptyList())
        val stack = listOf("/music", "/music/rock")
        assertEquals(stack, pruneStack(listOf(parent), stack))
    }

    @Test
    fun `pruneStack - deleted leaf folder truncates to valid parent`() {
        // After rescan /music/rock is gone; stack should prune to [/music]
        val parent = leaf("/music")
        val stack = listOf("/music", "/music/rock")
        assertEquals(listOf("/music"), pruneStack(listOf(parent), stack))
    }

    @Test
    fun `pruneStack - deleted root folder clears entire stack`() {
        val stack = listOf("/music", "/music/rock")
        assertEquals(emptyList<String>(), pruneStack(emptyList(), stack))
    }

    @Test
    fun `pruneStack - empty stack is returned unchanged`() {
        assertEquals(emptyList<String>(), pruneStack(listOf(leaf("/music")), emptyList()))
    }

    @Test
    fun `pruneStack - single-entry valid stack is unchanged`() {
        val stack = listOf("/music")
        assertEquals(stack, pruneStack(listOf(leaf("/music")), stack))
    }

    @Test
    fun `pruneStack - three-level stack with middle node deleted truncates to grandparent`() {
        // Tree: /music (no subfolders — /music/rock was deleted)
        // Stack: [/music, /music/rock, /music/rock/classic]
        val parent = leaf("/music")
        val stack = listOf("/music", "/music/rock", "/music/rock/classic")
        assertEquals(listOf("/music"), pruneStack(listOf(parent), stack))
    }
}
