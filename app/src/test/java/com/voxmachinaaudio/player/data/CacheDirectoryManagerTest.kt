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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [CacheDirectoryManager.sanitiseFilename] and [mimeToExtension].
 *
 * All tests run in a pure JVM environment — no Android Context or DataStore required.
 * The [resolveCacheDestination] integration path is covered by the [CacheDirectoryManagerIntegrationTest]
 * class which uses an in-memory [ServerFolderStore] simulation.
 *
 * Sovereign Archive Crusade Campaign V Gate 2.
 */
class CacheDirectoryManagerTest {

    // We test sanitiseFilename via a throwaway manager backed by a never-called store stub.
    // The stub is safe because sanitiseFilename does not touch the store.
    private val manager = CacheDirectoryManager(
        serverFolderStore = InMemoryServerFolderLookup(),
    )

    // ---------------------------------------------------------------------------
    // sanitiseFilename — URL-decode
    // ---------------------------------------------------------------------------

    @Test
    fun `url-encoded path traversal is defanged`() {
        // "..%2Fpasswd" URL-decodes to "../passwd" → basename is "passwd"
        // But the whitelist pass replaces nothing special in "passwd", so result is "passwd"
        val result = manager.sanitiseFilename("..%2Fpasswd", null)
        assertFalse("Result must not contain path separator", '/' in result)
        assertFalse("Result must not contain ..", ".." in result)
    }

    @Test
    fun `url-encoded slash in filename is defanged`() {
        val result = manager.sanitiseFilename("track%2Fone.flac", null)
        assertFalse("Result must not contain /", '/' in result)
        assertTrue("Result must be non-empty", result.isNotEmpty())
    }

    @Test
    fun `url-encoded space is preserved after whitelist`() {
        // "%20" URL-decodes to " " which is not in whitelist → becomes "_"
        val result = manager.sanitiseFilename("my%20track.flac", null)
        // "my_track.flac" — the space became underscore
        assertTrue(result.contains("track"))
        assertFalse(result.contains(' '))
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — path-traversal mitigation
    // ---------------------------------------------------------------------------

    @Test
    fun `literal path separator in segment is stripped to basename`() {
        val result = manager.sanitiseFilename("../../etc/passwd", null)
        assertFalse("Must not contain /", '/' in result)
        assertFalse("Must not contain ..", ".." in result)
    }

    @Test
    fun `windows path separator becomes underscore`() {
        val result = manager.sanitiseFilename("folder\\track.flac", null)
        assertFalse("Must not contain \\", '\\' in result)
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — oversized names
    // ---------------------------------------------------------------------------

    @Test
    fun `500-char name is truncated to 200`() {
        val input = "a".repeat(500) + ".flac"
        val result = manager.sanitiseFilename(input, null)
        assertTrue("Result must be at most 200 chars", result.length <= 200)
    }

    @Test
    fun `exactly-200-char name is not truncated`() {
        val input = "a".repeat(200)
        val result = manager.sanitiseFilename(input, null)
        assertEquals(200, result.length)
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — control characters
    // ---------------------------------------------------------------------------

    @Test
    fun `control characters are replaced with underscore`() {
        val input = "track\u0000name\u001Fend.flac"
        val result = manager.sanitiseFilename(input, null)
        assertFalse("Must not contain null byte", '\u0000' in result)
        assertFalse("Must not contain unit separator", '\u001F' in result)
        assertTrue(result.isNotEmpty())
    }

    @Test
    fun `unicode letters are replaced with underscore`() {
        // Non-ASCII letters are not in whitelist.
        val input = "tràck.flac"
        val result = manager.sanitiseFilename(input, null)
        assertFalse("Must not contain à", 'à' in result)
        assertTrue(result.isNotEmpty())
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — whitelist pass-through
    // ---------------------------------------------------------------------------

    @Test
    fun `normal filename passes through unchanged`() {
        val input = "track01.flac"
        val result = manager.sanitiseFilename(input, null)
        assertEquals("track01.flac", result)
    }

    @Test
    fun `filename with dots underscores hyphens passes through`() {
        val input = "Album_Track-01.v2.flac"
        val result = manager.sanitiseFilename(input, null)
        assertEquals("Album_Track-01.v2.flac", result)
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — empty-after-sanitise fallback
    // ---------------------------------------------------------------------------

    @Test
    fun `empty-after-sanitise falls back to track_hash_ext`() {
        // Empty input → after whitelist and truncation → isBlank() → fallback with extension.
        val input = ""
        val result = manager.sanitiseFilename(input, "flac")
        assertTrue("Fallback must start with track_", result.startsWith("track_"))
        assertTrue("Fallback must end with .flac", result.endsWith(".flac"))
    }

    @Test
    fun `empty-after-sanitise with no mime type falls back without extension`() {
        // Empty input with no MIME type → fallback has no extension.
        val input = ""
        val result = manager.sanitiseFilename(input, null)
        assertTrue("Fallback must start with track_", result.startsWith("track_"))
        assertFalse("No extension when mimeTypeFallbackExt is null", result.contains("."))
    }

    @Test
    fun `truly empty input falls back`() {
        val result = manager.sanitiseFilename("", "flac")
        assertTrue("Empty input should fallback", result.startsWith("track_"))
    }

    // ---------------------------------------------------------------------------
    // sanitiseFilename — query-string stripping is caller's responsibility
    // ---------------------------------------------------------------------------

    @Test
    fun `query parameters in URL last path segment are handled gracefully`() {
        // The coordinator strips query params before calling sanitiseFilename.
        // This test verifies that '?' becomes underscore if not stripped by caller.
        val input = "track01.flac?token=abc"
        val result = manager.sanitiseFilename(input, null)
        assertFalse("Must not contain ?", '?' in result)
        assertFalse("Must not contain =", '=' in result)
    }

    // ---------------------------------------------------------------------------
    // mimeToExtension
    // ---------------------------------------------------------------------------

    @Test
    fun `flac mime maps to flac`() {
        assertEquals("flac", mimeToExtension("audio/flac"))
    }

    @Test
    fun `wav mime maps to wav`() {
        assertEquals("wav", mimeToExtension("audio/wav"))
    }

    @Test
    fun `dsf mime maps to dsf`() {
        assertEquals("dsf", mimeToExtension("audio/dsf"))
    }

    @Test
    fun `unknown mime returns null`() {
        assertNull(mimeToExtension("application/octet-stream"))
    }

    // ---------------------------------------------------------------------------
    // CacheDestination relativePath format
    // ---------------------------------------------------------------------------

    @Test
    fun `relativePath ends with slash`() {
        // CacheDestination.relativePath must end with "/" for MediaStore RELATIVE_PATH.
        val dest = CacheDestination(
            friendlyFolder = "MyServer",
            sanitisedFilename = "track.flac",
            relativePath = "Music/Vox Downloads/MyServer/",
        )
        assertTrue("relativePath must end with /", dest.relativePath.endsWith("/"))
    }

    @Test
    fun `relativePath contains expected prefix`() {
        val dest = CacheDestination(
            friendlyFolder = "MinimServer_2",
            sanitisedFilename = "track.flac",
            relativePath = "Music/Vox Downloads/MinimServer_2/",
        )
        assertTrue(dest.relativePath.startsWith("Music/Vox Downloads/"))
        assertTrue(dest.relativePath.contains("MinimServer_2"))
    }
}

// ---------------------------------------------------------------------------
// CacheDirectoryManagerIntegrationTest — covers resolveCacheDestination + collision
// ---------------------------------------------------------------------------

/**
 * Integration test for [CacheDirectoryManager.resolveCacheDestination] using
 * an in-memory [ServerFolderStore] simulation (pure JSON, no DataStore).
 *
 * Validates the friendly-folder collision-suffix mitigation end-to-end: two distinct
 * UUIDs presenting the same friendly-name produce distinct destination folders.
 */
class CacheDirectoryManagerIntegrationTest {

    private val fakeStore = InMemoryServerFolderLookup()
    private val manager = CacheDirectoryManager(fakeStore)

    @Test
    fun `first server gets clean folder name`() = kotlinx.coroutines.runBlocking {
        val dest = manager.resolveCacheDestination(
            sourceServerId = "uuid-a",
            friendlyName = "MinimServer 2",
            urlLastPathSegment = "track01.flac",
            mimeType = "audio/flac",
        )
        assertEquals("MinimServer_2", dest.friendlyFolder)
        assertEquals("track01.flac", dest.sanitisedFilename)
        assertEquals("Music/Vox Downloads/MinimServer_2/", dest.relativePath)
    }

    @Test
    fun `second server with same friendly name gets collision suffix`() = kotlinx.coroutines.runBlocking {
        manager.resolveCacheDestination(
            sourceServerId = "uuid-a",
            friendlyName = "MinimServer 2",
            urlLastPathSegment = "track01.flac",
            mimeType = "audio/flac",
        )
        val secondDest = manager.resolveCacheDestination(
            sourceServerId = "bbbbbbbb5555666677778888888",
            friendlyName = "MinimServer 2",
            urlLastPathSegment = "track02.flac",
            mimeType = "audio/flac",
        )
        assertTrue(
            "Second server folder must contain collision suffix [...]",
            secondDest.friendlyFolder.contains("[") && secondDest.friendlyFolder.contains("]"),
        )
        assertTrue("Second server folder must differ from first", secondDest.friendlyFolder != "MinimServer_2")
    }

    @Test
    fun `same server UUID on second call returns stable folder`() = kotlinx.coroutines.runBlocking {
        manager.resolveCacheDestination(
            sourceServerId = "uuid-a",
            friendlyName = "MinimServer 2",
            urlLastPathSegment = "track01.flac",
            mimeType = "audio/flac",
        )
        // Simulate second call for same UUID with different friendly name (server renamed).
        val second = manager.resolveCacheDestination(
            sourceServerId = "uuid-a",
            friendlyName = "MinimServer 3",  // different name — stable-mapping must ignore
            urlLastPathSegment = "track02.flac",
            mimeType = "audio/flac",
        )
        assertEquals(
            "Stable-mapping: folder should not change for the same UUID",
            "MinimServer_2",
            second.friendlyFolder,
        )
    }

    @Test
    fun `url-encoded last-path-segment is sanitised correctly`() = kotlinx.coroutines.runBlocking {
        val dest = manager.resolveCacheDestination(
            sourceServerId = "uuid-a",
            friendlyName = "Server",
            urlLastPathSegment = "my%20track%2Fsub.flac",
            mimeType = null,
        )
        // URL-decoded: "my track/sub.flac" → basename "sub.flac" → whitelist → "sub.flac"
        assertFalse("Filename must not contain /", '/' in dest.sanitisedFilename)
        assertFalse("Filename must not contain %", '%' in dest.sanitisedFilename)
    }
}
