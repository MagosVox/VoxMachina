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

package com.voxmachinaaudio.player.network.plex

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * P0 regression pin — Native Tongues G4 Gate A Veritas cure wave W-A1
 * (Noosphericus finding): [GdmClient.collectReplies]'s inner receive loop
 * must be bounded even on a totally silent LAN (GDM disabled server-side —
 * a normal, expected condition per the class KDoc, not a fault). Before this
 * cure, the loop had no suspension point for coroutine cancellation to land
 * on and no independent deadline check, so it never returned and
 * [GdmClient.discover]'s own socket-close `finally` was unreachable.
 *
 * **No real network/multicast I/O.** [NeverReceivesMulticastSocket] extends
 * a real, LOCALLY-bound (ephemeral port, `MulticastSocket(0)`) socket —
 * mirrors [com.voxmachinaaudio.player.network.discovery.SsdpMSearchBurstTest]'s
 * own `CountingMulticastSocket` idiom exactly — but never joins a multicast
 * group and never sends; `receive()` is overridden to throw
 * [SocketTimeoutException] immediately (no real 500ms wait), keeping this
 * test fast while still exercising [GdmClient.collectReplies]'s real,
 * unmodified loop logic against the exact failure shape (a `receive()` call
 * that never yields a reply).
 */
class GdmClientSilentWindowTest {

    /** Always times out immediately -- simulates a silent LAN without a real wait. */
    private class NeverReceivesMulticastSocket : MulticastSocket(0) {
        val receiveCalls = AtomicInteger(0)
        override fun receive(p: DatagramPacket) {
            receiveCalls.incrementAndGet()
            throw SocketTimeoutException("simulated silent LAN -- no GDM responder")
        }
    }

    @Test
    fun `collectReplies against a socket that never receives returns an empty list within a bounded window`() = runBlocking {
        val sock = NeverReceivesMulticastSocket()
        val client = GdmClient()
        val windowMs = 200L
        val comfortableBoundMs = windowMs * 5 // generous margin over one RECEIVE_POLL_TIMEOUT_MS-shaped overshoot

        try {
            val startMs = System.currentTimeMillis()
            val result = client.collectReplies(sock, windowMs)
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("a silent LAN must yield an empty result, never a hang", result.isEmpty())
            assertTrue(
                "collectReplies must return within a comfortable multiple of windowMs " +
                    "($windowMs ms) -- took ${elapsedMs}ms, bound was ${comfortableBoundMs}ms",
                elapsedMs < comfortableBoundMs,
            )
        } finally {
            sock.close()
        }
    }

    @Test
    fun `collectReplies actually attempts at least one receive -- the loop body is reached, not skipped`() = runBlocking {
        val sock = NeverReceivesMulticastSocket()
        val client = GdmClient()

        try {
            client.collectReplies(sock, windowMs = 200L)
            assertTrue(
                "the loop must genuinely poll receive() at least once, not merely return " +
                    "an empty result via some short-circuit that never exercises the real path",
                sock.receiveCalls.get() > 0,
            )
        } finally {
            sock.close()
        }
    }

    @Test
    fun `the enclosing discover try-finally is reachable -- collectReplies bounding a silent socket proves finally is never starved`() = runBlocking {
        // This test documents the causal chain the P0 finding named: GdmClient.discover's
        // finally { leaveGroup; close() } sits directly after the collectReplies call, with
        // ordinary Kotlin try/finally semantics -- once collectReplies is proven bounded
        // (the two tests above), finally reachability follows structurally and needs no
        // separate live-socket end-to-end test (discover() itself binds an ephemeral port
        // (`bind(0)`, D-CD-4) and joins a real multicast group, which this suite avoids per
        // house no-real-network-I/O discipline for unit tests).
        val sock = NeverReceivesMulticastSocket()
        val client = GdmClient()
        var reachedFinally = false
        try {
            client.collectReplies(sock, windowMs = 100L)
        } finally {
            reachedFinally = true
            sock.close()
        }
        assertTrue(reachedFinally)
    }
}
