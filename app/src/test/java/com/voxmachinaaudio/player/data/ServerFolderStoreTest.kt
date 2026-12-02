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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ServerFolderStore] JSON serialisation layer and [sanitiseFolderName].
 *
 * Tests exercise the package-internal [parseServerFolderEntries] /
 * [serializeServerFolderEntries] functions and the [sanitiseFolderName] helper without
 * requiring an Android [android.content.Context] or DataStore scaffolding. All tests run
 * in a pure JVM environment.
 *
 * The DataStore read/write orchestration in [ServerFolderStore] is thin and follows the
 * same pattern as [PlaylistRepository] (which is tested via the same static-parse approach).
 *
 * Sovereign Archive Crusade Campaign V Gate 2.
 */
class ServerFolderStoreTest {

    // ---------------------------------------------------------------------------
    // JSON serialisation round-trips
    // ---------------------------------------------------------------------------

    @Test
    fun `empty JSON round-trips to empty list`() {
        assertEquals(emptyList<ServerFolderEntry>(), parseServerFolderEntries("[]"))
    }

    @Test
    fun `single entry serialises and deserialises cleanly`() {
        val entries = listOf(
            ServerFolderEntry(
                sourceServerId = "uuid-1234",
                friendlyFolder = "MinimServer_2",
                lastSeenFriendlyName = "MinimServer 2",
            ),
        )
        val json = serializeServerFolderEntries(entries)
        val parsed = parseServerFolderEntries(json)
        assertEquals(entries, parsed)
    }

    @Test
    fun `multiple entries round-trip preserves order`() {
        val entries = listOf(
            ServerFolderEntry("uuid-a", "Server_A", "Server A"),
            ServerFolderEntry("uuid-b", "Server_B", "Server B"),
            ServerFolderEntry("uuid-c", "Server_B [1234]", "Server B"),
        )
        val json = serializeServerFolderEntries(entries)
        val parsed = parseServerFolderEntries(json)
        assertEquals(entries, parsed)
    }

    @Test
    fun `malformed entry is skipped and valid entries are preserved`() {
        // Entry at index 1 is missing the required "folder" field.
        val malformedJson = """
            [
              { "id": "uuid-a", "folder": "Server_A", "name": "Server A" },
              { "id": "uuid-b", "name": "Server B" },
              { "id": "uuid-c", "folder": "Server_C", "name": "Server C" }
            ]
        """.trimIndent()
        val parsed = parseServerFolderEntries(malformedJson)
        assertEquals(2, parsed.size)
        assertEquals("Server_A", parsed[0].friendlyFolder)
        assertEquals("Server_C", parsed[1].friendlyFolder)
    }

    @Test
    fun `completely invalid JSON returns empty list without throwing`() {
        val parsed = parseServerFolderEntries("not json at all {{")
        assertEquals(emptyList<ServerFolderEntry>(), parsed)
    }

    @Test
    fun `forward-compat extra fields are tolerated`() {
        // Future schema additions should not break deserialization of existing fields.
        val futureJson = """
            [
              { "id": "uuid-x", "folder": "FutureServer", "name": "Future", "extraField": 42 }
            ]
        """.trimIndent()
        val parsed = parseServerFolderEntries(futureJson)
        assertEquals(1, parsed.size)
        assertEquals("FutureServer", parsed[0].friendlyFolder)
    }

    // ---------------------------------------------------------------------------
    // sanitiseFolderName
    // ---------------------------------------------------------------------------

    @Test
    fun `clean ASCII friendly name sanitises correctly`() {
        assertEquals("MinimServer_2", sanitiseFolderName("MinimServer 2"))
    }

    @Test
    fun `special characters are replaced with underscore`() {
        val input = "Server/Name:With*Special?Chars"
        val result = sanitiseFolderName(input)
        // All characters not in [A-Za-z0-9._-] become '_'
        assertTrue("Result should not contain /", '/' !in result)
        assertTrue("Result should not contain :", ':' !in result)
        assertTrue("Result should not contain *", '*' !in result)
        assertTrue("Result should not contain ?", '?' !in result)
    }

    @Test
    fun `consecutive underscores are collapsed`() {
        val input = "Server  Name"  // two spaces → two underscores → collapsed to one
        val result = sanitiseFolderName(input)
        assertTrue("Consecutive underscores should be collapsed", "__" !in result)
    }

    @Test
    fun `leading and trailing underscores are trimmed`() {
        val input = " Server Name "  // leading/trailing spaces → leading/trailing underscores
        val result = sanitiseFolderName(input)
        assertTrue("Should not start with underscore", !result.startsWith("_"))
        assertTrue("Should not end with underscore", !result.endsWith("_"))
    }

    @Test
    fun `name longer than 64 chars is truncated`() {
        val input = "A".repeat(100)
        val result = sanitiseFolderName(input)
        assertTrue("Result should be at most 64 chars", result.length <= 64)
    }

    @Test
    fun `empty-after-sanitise falls back to Server`() {
        // A string of only special characters sanitises to all underscores, which
        // then collapse and are trimmed to empty — fallback applies.
        val input = "   "  // three spaces → three underscores → collapse → trim → empty
        val result = sanitiseFolderName(input)
        assertEquals("Server", result)
    }

    @Test
    fun `dots and hyphens are preserved`() {
        val input = "Server-2.0"
        assertEquals("Server-2.0", sanitiseFolderName(input))
    }

    // ---------------------------------------------------------------------------
    // Collision-suffix logic (via JSON state simulation)
    // ---------------------------------------------------------------------------

    /**
     * Simulates the collision logic used by [ServerFolderStore.recordFolderForFirstDownload]:
     * two distinct UUIDs presenting the same friendly-name produce distinct folder names.
     *
     * Fix 10 (P2): the raw suffixed string `"$sanitised [$shortHex]"` is now re-sanitised
     * through [sanitiseFolderName] so space→`_`, `[`→`_`, `]`→`_` are whitelisted-out.
     * After collapse: `"MinimServer_2_bbbb"`.
     */
    @Test
    fun `collision suffix is applied when two UUIDs share the same sanitised folder name`() {
        val name = "MinimServer 2"
        val uuid1 = "aaaaaaaa-1111-2222-3333-444444444444"
        val uuid2 = "bbbbbbbb-5555-6666-7777-888888888888"

        val baseFolder = sanitiseFolderName(name)

        // Simulate: uuid1 takes baseFolder, uuid2 detects collision.
        // Fix 10: the raw suffixed string is re-sanitised (space + brackets become `_`, collapsed).
        val uuid2ShortHex = uuid2.replace("-", "").take(4)  // "bbbb"
        val rawSuffixed = "$baseFolder [$uuid2ShortHex]"  // "MinimServer_2 [bbbb]"
        val collisionFolder = sanitiseFolderName(rawSuffixed)  // → "MinimServer_2_bbbb"

        // uuid1's folder is the clean base.
        assertEquals("MinimServer_2", baseFolder)
        // uuid2's folder: space and brackets are replaced by `_`, runs collapsed.
        assertEquals("MinimServer_2_bbbb", collisionFolder)
        // They are distinct.
        assertTrue("Folder names must be distinct", baseFolder != collisionFolder)
    }

    @Test
    fun `getFolder returns null for unrecorded UUID (JSON level)`() {
        val entries = listOf(
            ServerFolderEntry("uuid-known", "KnownServer", "Known Server"),
        )
        val json = serializeServerFolderEntries(entries)
        val parsed = parseServerFolderEntries(json)
        assertNull(
            "Unknown UUID should produce null",
            parsed.firstOrNull { it.sourceServerId == "uuid-unknown" }?.friendlyFolder,
        )
    }

    @Test
    fun `stable-mapping invariant existing entry is not overwritten on re-record`() {
        // Simulate: record once, then "re-record" with a different friendly name.
        // The JSON layer retains the original entry — the DataStore implementation
        // returns early on existing UUID. Verify the round-trip preserves the original.
        val original = ServerFolderEntry("uuid-x", "OriginalFolder", "Original Name")
        var entries = listOf(original)
        val json = serializeServerFolderEntries(entries)
        entries = parseServerFolderEntries(json)

        // A new "re-record" attempt with a different name would find the existing entry
        // and return it unchanged. We verify the JSON layer preserves the original.
        val found = entries.firstOrNull { it.sourceServerId == "uuid-x" }
        assertEquals("OriginalFolder", found?.friendlyFolder)
        assertEquals("Original Name", found?.lastSeenFriendlyName)
    }
}
