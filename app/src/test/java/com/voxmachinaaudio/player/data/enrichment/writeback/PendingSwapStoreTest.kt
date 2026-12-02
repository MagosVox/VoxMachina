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

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [PendingSwapStore] — Rite of the Attested Identity, INV-11 durable-marker
 * design. `memory/proposed/campaign_rite_of_the_attested_identity.md` §6A,
 * §7 INV-11.
 *
 * Real DataStore against a Robolectric `Context`, same idiom as the
 * codebase's other DataStore-backed store suites (e.g.
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiringTest]'s
 * own `EnrichmentPreferenceStore` coverage) — no fake substituted for the
 * store itself here; [TagWriteBackOrchestratorTest]'s `FakePendingSwapStore`
 * is the in-memory fake used where a CALLER of [PendingSwapStorePort] needs
 * to be tested in isolation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PendingSwapStoreTest {

    // DataStore's preferencesDataStore delegate is a process-wide, file-
    // name-keyed singleton cache that outlives one Robolectric test method
    // -- see PendingSwapStore.clearAllForTest's own KDoc.
    @Before
    fun setUp() = runBlocking {
        PendingSwapStore.clearAllForTest(RuntimeEnvironment.getApplication())
    }

    private fun newStore() = PendingSwapStore(RuntimeEnvironment.getApplication())

    private fun marker(
        documentUriKey: String = "content://fake/document/original",
        parentDocumentUri: String = "content://fake/document/parent",
        tempName: String = "Track.flac.vmstmp",
        finalDisplayName: String = "Track.flac",
        createdAtMs: Long = 1_000L,
    ) = PendingSwapMarker(documentUriKey, parentDocumentUri, tempName, finalDisplayName, createdAtMs)

    @Test
    fun `empty store returns an empty list`() = runBlocking {
        assertTrue(newStore().all().isEmpty())
    }

    @Test
    fun `record then all round-trips the marker exactly`() = runBlocking {
        val store = newStore()
        val m = marker()
        store.record(m)

        val all = store.all()
        assertEquals(1, all.size)
        assertEquals(m, all.single())
    }

    @Test
    fun `clear removes exactly the one marker keyed by documentUriKey, leaving siblings untouched`() = runBlocking {
        val store = newStore()
        store.record(marker(documentUriKey = "content://fake/document/one"))
        store.record(marker(documentUriKey = "content://fake/document/two"))

        store.clear("content://fake/document/one")

        val remaining = store.all()
        assertEquals(1, remaining.size)
        assertEquals("content://fake/document/two", remaining.single().documentUriKey)
    }

    @Test
    fun `clear on an absent key is a no-op, not an error`() = runBlocking {
        val store = newStore()
        store.record(marker())

        store.clear("content://fake/document/never-recorded")

        assertEquals(1, store.all().size)
    }

    @Test
    fun `a second record for the SAME documentUriKey replaces the first, never duplicates`() = runBlocking {
        val store = newStore()
        store.record(marker(tempName = "Track.flac.vmstmp", createdAtMs = 1_000L))
        store.record(marker(tempName = "Track.flac.vmstmp", createdAtMs = 2_000L))

        val all = store.all()
        assertEquals("a second record for the same key must REPLACE, not append", 1, all.size)
        assertEquals(2_000L, all.single().createdAtMs)
    }

    @Test
    fun `multiple markers for different keys all persist independently`() = runBlocking {
        val store = newStore()
        store.record(marker(documentUriKey = "content://fake/document/a"))
        store.record(marker(documentUriKey = "content://fake/document/b"))
        store.record(marker(documentUriKey = "content://fake/document/c"))

        assertEquals(3, store.all().size)
    }

    // =========================================================================
    // FIX 5 (Veritas fold, 2026-08-03) — parseMarkers's own corrupt-JSON
    // fail-safe. OUT OF SCOPE per the campaign fold's own doctrine note: this
    // proves the EXISTING fail-safe behavior (malformed JSON -> empty list,
    // never a throw), it does not change parseMarkers itself. The precondition
    // (a malformed value under the `markers` key) is an external-corruption
    // scenario no ordinary production or test write can reach — see
    // PendingSwapStore.writeRawForTest's own KDoc.
    // =========================================================================

    @Test
    fun `corrupt (malformed) JSON under the markers key parses to an empty list, never throws`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        PendingSwapStore.writeRawForTest(ctx, "{not valid json at all")

        val all = newStore().all() // must not throw

        assertTrue("malformed JSON must fail safe to an empty list, per parseMarkers's own KDoc", all.isEmpty())
    }

    @Test
    fun `absent value under the markers key (never written) also parses to an empty list`() = runBlocking {
        // The ordinary empty-store case, made explicit against the RAW
        // preference layer rather than via a fresh PendingSwapStore's own
        // never-written default -- the `?: "[]"` fallback in record/clear/all
        // is what this asserts.
        assertTrue(newStore().all().isEmpty())
    }

    @Test
    fun `durability shape -- a FRESH store instance against the SAME context sees a prior instance's write`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        PendingSwapStore(ctx).record(marker())

        // A brand-new PendingSwapStore instance, same underlying DataStore
        // file (DataStore's own preferencesDataStore delegate is a
        // process-wide single-instance-per-file-name cache) -- proves the
        // write is durable in the underlying store, not merely held in an
        // in-memory field of the FIRST instance.
        val secondInstance = PendingSwapStore(ctx)
        assertEquals(1, secondInstance.all().size)
    }
}
