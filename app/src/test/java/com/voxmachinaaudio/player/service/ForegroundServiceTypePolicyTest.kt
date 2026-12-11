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

package com.voxmachinaaudio.player.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit pins for [ForegroundServiceTypePolicy] — SNC Resurrection II Gate 5
 * build item 2 (dataSync narrowing, Regent ruling 2026-08-24) + Gate 5 Veritas
 * cure (Noosphericus P1: live browse session is a third dataSync predicate)
 * + Rite of the First Tongue Gate A (R-G1-5: transfer-work is a fourth
 * dataSync predicate — CONSTRUCTION-ONLY here, see the class-level note below).
 *
 * Pure JVM: [ServiceInfo] foreground-type constants are compile-time
 * `static final int`s (MEDIA_PLAYBACK = 0x2, DATA_SYNC = 0x1), inlined at
 * compile time — no Android runtime required.
 *
 * Pinned truth table:
 *  - local-only playback, no browse session, no transfer work → mediaPlayback
 *    alone (the narrowing this item exists for)
 *  - network session active  → mediaPlayback|dataSync
 *  - download work active    → mediaPlayback|dataSync
 *  - browse session live     → mediaPlayback|dataSync
 *  - transfer work active    → mediaPlayback|dataSync
 *  - any combination         → mediaPlayback|dataSync
 * plus the plain-inequality type-difference decision and the dataSync fallback.
 *
 * **Rite of the First Tongue Gate A note.** These `transferWorkActive` cases
 * pin [ForegroundServiceTypePolicy.computeTypes]'s pure boolean logic only —
 * they say nothing about whether any production signal ever drives that
 * parameter true. [NetworkBrowseSession.transferActive] has zero acquirers
 * as of Gate A (see that flow's own KDoc); end-to-end proof that native-lane
 * transfer work reaches this predicate lands at Gate B Veritas.
 */
class ForegroundServiceTypePolicyTest {

    private val media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    private val mediaAndSync = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    // ---- computeTypes ----

    @Test
    fun `local-only playback with no browse session and no transfer work promotes with mediaPlayback alone`() {
        assertEquals(
            "Pure local playback must NOT declare dataSync — the honest narrow type",
            media,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = false,
                downloadWorkActive = false,
                browseSessionActive = false,
                transferWorkActive = false,
            ),
        )
    }

    @Test
    fun `active network session adds dataSync`() {
        assertEquals(
            mediaAndSync,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = true,
                downloadWorkActive = false,
                browseSessionActive = false,
                transferWorkActive = false,
            ),
        )
    }

    @Test
    fun `active download work adds dataSync even without a network session`() {
        assertEquals(
            mediaAndSync,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = false,
                downloadWorkActive = true,
                browseSessionActive = false,
                transferWorkActive = false,
            ),
        )
    }

    @Test
    fun `live browse session adds dataSync even while playback is local or idle`() {
        // Gate 5 Veritas cure (Noosphericus P1): SSDP discovery + ContentDirectory
        // browse traffic is genuine network-transfer work — the declaration must
        // not omit dataSync while the browse worker runs, regardless of what is
        // playing.
        assertEquals(
            mediaAndSync,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = false,
                downloadWorkActive = false,
                browseSessionActive = true,
                transferWorkActive = false,
            ),
        )
    }

    @Test
    fun `active transfer work adds dataSync even while playback, download, and browse session are all idle`() {
        // Rite of the First Tongue Gate A (R-G1-5): a single-request-scoped
        // native-lane network op (browseTracks page fetch / enrollment probe,
        // Gate B) is genuine network-transfer work in its own right,
        // independent of the browse-session tier.
        assertEquals(
            mediaAndSync,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = false,
                downloadWorkActive = false,
                browseSessionActive = false,
                transferWorkActive = true,
            ),
        )
    }

    @Test
    fun `all predicates together still declare the same superset`() {
        assertEquals(
            mediaAndSync,
            ForegroundServiceTypePolicy.computeTypes(
                networkPlaybackActive = true,
                downloadWorkActive = true,
                browseSessionActive = true,
                transferWorkActive = true,
            ),
        )
    }

    @Test
    fun `mediaPlayback is declared in every computed bitmask`() {
        for (network in listOf(false, true)) {
            for (download in listOf(false, true)) {
                for (browse in listOf(false, true)) {
                    for (transfer in listOf(false, true)) {
                        val types = ForegroundServiceTypePolicy.computeTypes(network, download, browse, transfer)
                        assertTrue(
                            "mediaPlayback must be present for " +
                                "(network=$network, download=$download, browse=$browse, transfer=$transfer)",
                            types and media != 0,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `dataSync is declared iff at least one predicate is true`() {
        for (network in listOf(false, true)) {
            for (download in listOf(false, true)) {
                for (browse in listOf(false, true)) {
                    for (transfer in listOf(false, true)) {
                        val types = ForegroundServiceTypePolicy.computeTypes(network, download, browse, transfer)
                        val expectSync = network || download || browse || transfer
                        assertEquals(
                            "dataSync presence must equal (network||download||browse||transfer) for " +
                                "(network=$network, download=$download, browse=$browse, transfer=$transfer)",
                            expectSync,
                            types and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0,
                        )
                    }
                }
            }
        }
    }

    // ---- typesDiffer (plain inequality) ----

    @Test
    fun `narrow current with wide desired differs`() {
        assertTrue(ForegroundServiceTypePolicy.typesDiffer(current = media, desired = mediaAndSync))
    }

    @Test
    fun `equal current and desired do not differ`() {
        assertFalse(ForegroundServiceTypePolicy.typesDiffer(current = media, desired = media))
        assertFalse(ForegroundServiceTypePolicy.typesDiffer(current = mediaAndSync, desired = mediaAndSync))
    }

    @Test
    fun `narrowing now differs mid-span`() {
        // Reverses the pre-settler pin: a falling edge is a difference the settler acts on.
        assertTrue(ForegroundServiceTypePolicy.typesDiffer(current = mediaAndSync, desired = media))
    }

    @Test
    fun `unpromoted current 0 with any desired differs`() {
        assertTrue(ForegroundServiceTypePolicy.typesDiffer(current = 0, desired = media))
    }

    // ---- withoutDataSync ----

    @Test
    fun `withoutDataSync strips only the dataSync bit`() {
        assertEquals(media, ForegroundServiceTypePolicy.withoutDataSync(mediaAndSync))
        assertEquals(media, ForegroundServiceTypePolicy.withoutDataSync(media))
        assertEquals(0, ForegroundServiceTypePolicy.withoutDataSync(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        assertEquals(0, ForegroundServiceTypePolicy.withoutDataSync(0))
    }

    // ---- promoteWithDataSyncFallback ----

    @Test
    fun `fallback returns the mask when promote succeeds`() {
        val calls = mutableListOf<Int>()
        val result = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(mediaAndSync) { calls += it }
        assertEquals(mediaAndSync, result)
        assertEquals(listOf(mediaAndSync), calls)
    }

    @Test
    fun `fallback retries without dataSync when the first promote throws and mask has dataSync`() {
        val calls = mutableListOf<Int>()
        val result = ForegroundServiceTypePolicy.promoteWithDataSyncFallback(mediaAndSync) {
            calls += it
            if (calls.size == 1) throw IllegalStateException("dataSync refused")
        }
        assertEquals("returns the mask actually promoted", media, result)
        assertEquals("full mask first, then narrowed", listOf(mediaAndSync, media), calls)
    }

    @Test
    fun `fallback propagates a throw when the mask has no dataSync`() {
        val calls = mutableListOf<Int>()
        try {
            ForegroundServiceTypePolicy.promoteWithDataSyncFallback(media) {
                calls += it
                throw IllegalStateException("refused")
            }
            org.junit.Assert.fail("expected propagation")
        } catch (e: IllegalStateException) {
            assertEquals("refused", e.message)
        }
        assertEquals("no retry without a dataSync bit", listOf(media), calls)
    }

    @Test
    fun `onFallback is called once with the first exception on fallback`() {
        val seen = mutableListOf<Exception>()
        val first = IllegalStateException("dataSync refused")
        var n = 0
        ForegroundServiceTypePolicy.promoteWithDataSyncFallback(mediaAndSync, { seen += it }) {
            if (++n == 1) throw first
        }
        assertEquals(1, seen.size)
        assertTrue("the first exception is passed through", seen[0] === first)
    }

    @Test
    fun `onFallback is never called when promote succeeds`() {
        var called = 0
        ForegroundServiceTypePolicy.promoteWithDataSyncFallback(mediaAndSync, { called++ }) { }
        assertEquals(0, called)
    }

    @Test
    fun `fallback propagates the second throw`() {
        val calls = mutableListOf<Int>()
        try {
            ForegroundServiceTypePolicy.promoteWithDataSyncFallback(mediaAndSync) {
                calls += it
                throw IllegalStateException("throw #${calls.size}")
            }
            org.junit.Assert.fail("expected propagation")
        } catch (e: IllegalStateException) {
            assertEquals("throw #2", e.message)
        }
        assertEquals(listOf(mediaAndSync, media), calls)
    }
}
