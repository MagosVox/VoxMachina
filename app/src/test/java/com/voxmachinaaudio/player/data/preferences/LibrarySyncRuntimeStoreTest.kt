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

package com.voxmachinaaudio.player.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Unit tests for [LibrarySyncRuntimeStore].
 *
 * Uses [PreferenceDataStoreFactory.create] with a uniquely named temp file injected
 * via the internal secondary constructor — no Android Context required.
 *
 * ## R1 — Round-trip canary for [serializeVersionMap] / [parseVersionMap]
 *
 * Tests that `parseVersionMap(serializeVersionMap(map)) == map` for edge-case inputs.
 * The serialization contract uses pipe-delimited `vol=version` entries; the split on
 * first `=` means values containing `=` survive correctly (debugger Finding 1 withdrawal
 * confirmed the implementation is already robust, but the test pins it to catch regression).
 *
 * Round-trip is exercised through the public
 * [LibrarySyncRuntimeStore.setLastSeenMediaStoreVersionMap] /
 * [LibrarySyncRuntimeStore.lastSeenMediaStoreVersionMap] surface — [serializeVersionMap]
 * and [parseVersionMap] are private and not directly invocable, but the public API
 * exercises both in sequence.
 *
 * TA3 (governing law): Rite of the Anchored Storehouse — Gate 2 §"Per-volume version map
 * structure" serialization contract (Polish #3, Errant P2-E-4).
 */
class LibrarySyncRuntimeStoreTest {

    private fun makeStore(): LibrarySyncRuntimeStore {
        val storeFile = File(
            System.getProperty("java.io.tmpdir")!!,
            "runtime_store_test_${System.nanoTime()}.preferences_pb",
        )
        val ds = PreferenceDataStoreFactory.create(produceFile = { storeFile })
        return LibrarySyncRuntimeStore(ds)
    }

    // =========================================================================
    // R1 — round-trip canary: serialize → persist → read → parse round-trips correctly
    // =========================================================================

    /**
     * R1a — single-volume map: simplest non-empty case.
     */
    @Test
    fun `R1a round-trip single volume map`() {
        val store = makeStore()
        val input = mapOf("external_primary" to "12345")

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals("R1a: single-volume map must round-trip correctly", input, output)
        }
    }

    /**
     * R1b — multi-volume map: multiple volumes with distinct tokens.
     */
    @Test
    fun `R1b round-trip multi-volume map`() {
        val store = makeStore()
        val input = mapOf(
            "external_primary" to "v1",
            "external_sd" to "v2",
        )

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals("R1b: multi-volume map must round-trip correctly", input, output)
        }
    }

    /**
     * R1c — value containing `=`: the serialization splits on the FIRST `=` only,
     * so values like `"abc=def"` must survive the round-trip intact.
     * This pins the debugger Finding 1 withdrawal (implementation already correct).
     */
    @Test
    fun `R1c round-trip value containing equals sign`() {
        val store = makeStore()
        val input = mapOf("external_primary" to "token=with=equals")

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals(
                "R1c: value containing '=' must survive round-trip (split on first '=' only)",
                input,
                output,
            )
        }
    }

    /**
     * R1d — single-char key: minimal key length.
     */
    @Test
    fun `R1d round-trip single-char key`() {
        val store = makeStore()
        val input = mapOf("e" to "v1")

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals("R1d: single-char key must round-trip correctly", input, output)
        }
    }

    /**
     * R1e — empty value string: volume present but version token is empty string.
     * The serialization produces `"vol="` — on parse, `indexOf('=')` finds position 3;
     * `substring(eqIdx + 1)` returns `""`. Key is non-blank so entry is included.
     */
    @Test
    fun `R1e round-trip empty value string`() {
        val store = makeStore()
        val input = mapOf("external_primary" to "")

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals(
                "R1e: empty value string must round-trip correctly",
                input,
                output,
            )
        }
    }

    /**
     * R1f — empty map: write empty map, read back empty map.
     */
    @Test
    fun `R1f round-trip empty map`() {
        val store = makeStore()
        val input = emptyMap<String, String>()

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(input)
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals("R1f: empty map must round-trip as empty map", input, output)
        }
    }

    /**
     * R1g — clearLastSeenMediaStoreVersionMap: after clear, read returns empty map.
     */
    @Test
    fun `R1g clear returns empty map on next read`() {
        val store = makeStore()

        runBlocking {
            store.setLastSeenMediaStoreVersionMap(mapOf("external_primary" to "v1"))
            store.clearLastSeenMediaStoreVersionMap()
            val output = store.lastSeenMediaStoreVersionMap()
            assertEquals("R1g: after clear, read must return empty map", emptyMap<String, String>(), output)
        }
    }
}
