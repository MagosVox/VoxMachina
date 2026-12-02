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

package com.voxmachinaaudio.player.audio.report

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [PlaySessionReporterRegistry] — Native Tongues G2 Gate C.
 * House lesson: process-wide `object` singleton, `resetForTest()` in BOTH
 * `@Before` and `@After` (`memory/MEMORY.md`).
 */
class PlaySessionReporterRegistryTest {

    private class FakeReporter(
        override val serverId: String,
    ) : PlaySessionReporter {
        val playingCalls = mutableListOf<PlaySessionContext>()
        val progressCalls = mutableListOf<PlaySessionContext>()
        val stoppedCalls = mutableListOf<PlaySessionContext>()

        override fun playing(context: PlaySessionContext) {
            playingCalls.add(context)
        }

        override fun progress(context: PlaySessionContext) {
            progressCalls.add(context)
        }

        override fun stopped(context: PlaySessionContext) {
            stoppedCalls.add(context)
        }
    }

    private fun context(serverId: String, positionMs: Long? = 0L) = PlaySessionContext(
        nativeSongId = "song-1",
        sourceServerId = serverId,
        positionMs = positionMs,
    )

    @Before
    @After
    fun resetRegistry() {
        PlaySessionReporterRegistry.resetForTest()
    }

    @Test
    fun `dispatchPlaying reaches only the interested reporter`() {
        val jf = FakeReporter("jf-1")
        val other = FakeReporter("sub-1")
        PlaySessionReporterRegistry.register(jf)
        PlaySessionReporterRegistry.register(other)

        PlaySessionReporterRegistry.dispatchPlaying(context("jf-1"))

        assertEquals(1, jf.playingCalls.size)
        assertTrue(other.playingCalls.isEmpty())
    }

    @Test
    fun `dispatchProgress and dispatchStopped route the same way as dispatchPlaying`() {
        val jf = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(jf)

        PlaySessionReporterRegistry.dispatchProgress(context("jf-1"))
        PlaySessionReporterRegistry.dispatchStopped(context("jf-1"))

        assertEquals(1, jf.progressCalls.size)
        assertEquals(1, jf.stoppedCalls.size)
    }

    @Test
    fun `unregister removes every instance for the given serverId`() {
        val jf = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(jf)
        PlaySessionReporterRegistry.unregister("jf-1")

        PlaySessionReporterRegistry.dispatchPlaying(context("jf-1"))

        assertTrue(jf.playingCalls.isEmpty())
    }

    @Test
    fun `no reporters registered -- dispatch is a silent no-op (NT-I5)`() {
        // Must not throw with zero registrations.
        PlaySessionReporterRegistry.dispatchPlaying(context("jf-1"))
        PlaySessionReporterRegistry.dispatchProgress(context("jf-1"))
        PlaySessionReporterRegistry.dispatchStopped(context("jf-1"))
        assertTrue(true)
    }

    @Test
    fun `hasReporters reflects registration state`() {
        assertTrue(!PlaySessionReporterRegistry.hasReporters())
        val jf = FakeReporter("jf-1")
        PlaySessionReporterRegistry.register(jf)
        assertTrue(PlaySessionReporterRegistry.hasReporters())
    }

    @Test
    fun `multiple registered reporters for different servers each receive only their own dispatch`() {
        val jf = FakeReporter("jf-1")
        val jf2 = FakeReporter("jf-2")
        PlaySessionReporterRegistry.register(jf)
        PlaySessionReporterRegistry.register(jf2)

        PlaySessionReporterRegistry.dispatchPlaying(context("jf-2"))

        assertTrue(jf.playingCalls.isEmpty())
        assertEquals(1, jf2.playingCalls.size)
    }
}
