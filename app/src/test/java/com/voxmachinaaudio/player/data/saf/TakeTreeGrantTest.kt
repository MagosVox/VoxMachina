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

package com.voxmachinaaudio.player.data.saf

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [takeTreeGrant]: what a picked music folder keeps from the system.
 *
 * TA1 (mechanical): the helper asks the system to keep read and write access
 *   for the picked folder together; if the system refuses that pair it keeps
 *   read access alone; if it refuses that too it reports failure and keeps
 *   nothing.
 * TA2 (user-observable): a folder picked now still allows saving tags after
 *   the app restarts, and a folder whose provider offers no write access is
 *   still readable (the library still plays) instead of vanishing from the
 *   listener's library.
 * TA3 (semantics preserved): a refused write flag never loses the read grant;
 *   a total refusal leaves no half-grant behind. The fake resolver refuses by
 *   flag set exactly as the platform does (all-or-nothing per call), so each
 *   test can fail if the helper asks for the wrong flags.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TakeTreeGrantTest {

    private val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val both = read or write

    private fun resolver() = RecordingGrantResolver(RuntimeEnvironment.getApplication())

    @Test
    fun `a provider that accepts the pair keeps read and write`() {
        val resolver = resolver()

        val taken = takeTreeGrant(resolver, tree)

        assertEquals(TreeGrantResult.READ_WRITE, taken)
        assertEquals("read and write are both persisted", both, resolver.persistedFlags(tree))
        assertEquals("one request, for the pair, no needless fallback", listOf(tree to both), resolver.takeCalls)
    }

    @Test
    fun `a refused write flag falls back to read alone and the read grant survives`() {
        val resolver = resolver().apply { refuseTake = { flags -> flags and write != 0 } }

        val taken = takeTreeGrant(resolver, tree)

        assertEquals("read alone is reported as read-only, not as a failure", TreeGrantResult.READ_ONLY, taken)
        assertEquals("only read is persisted", read, resolver.persistedFlags(tree))
        assertEquals(
            "the pair is tried first, then read alone",
            listOf(tree to both, tree to read),
            resolver.takeCalls,
        )
    }

    @Test
    fun `a provider that refuses everything reports failure and persists nothing`() {
        val resolver = resolver().apply { refuseTake = { true } }

        val taken = takeTreeGrant(resolver, tree)

        assertEquals("a total refusal must be reported", TreeGrantResult.FAILED, taken)
        assertEquals("no half-grant is left behind", 0, resolver.persistedFlags(tree))
        assertEquals(
            "both the pair and the read-alone fallback were attempted",
            listOf(tree to both, tree to read),
            resolver.takeCalls,
        )
    }
}
