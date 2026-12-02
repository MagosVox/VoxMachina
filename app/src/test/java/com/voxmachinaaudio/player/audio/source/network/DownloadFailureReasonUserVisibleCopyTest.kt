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

package com.voxmachinaaudio.player.audio.source.network

import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive [DownloadFailureReason.userVisibleCopy] coverage test.
 *
 * Ensures every sealed variant produces a non-blank string and that key
 * variant-specific copy fragments are present. Serves as a compile-time
 * exhaustiveness guard: if a new variant is added to [DownloadFailureReason]
 * without a branch in [userVisibleCopy], the `when` expression will fail to
 * compile (no `else` branch), preventing silent omissions.
 *
 * Sovereign Archive Crusade Campaign V Gate 1.
 */
class DownloadFailureReasonUserVisibleCopyTest {

    // ---------------------------------------------------------------------------
    // NetworkOpenFailed — three sub-cases
    // ---------------------------------------------------------------------------

    @Test
    fun `NetworkOpenFailed with SSRF refusal message returns LAN-specific copy`() {
        val reason = DownloadFailureReason.NetworkOpenFailed(
            httpCode = 403,
            message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "SSRF copy should mention 'local network': $copy",
            copy.contains("local network", ignoreCase = true),
        )
    }

    @Test
    fun `NetworkOpenFailed with httpCode 401 returns auth-not-supported copy`() {
        val reason = DownloadFailureReason.NetworkOpenFailed(
            httpCode = 401,
            message = "Unauthorized",
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "401 copy should mention 'authentication': $copy",
            copy.contains("authentication", ignoreCase = true),
        )
    }

    @Test
    fun `NetworkOpenFailed with generic error code returns HTTP code copy`() {
        val reason = DownloadFailureReason.NetworkOpenFailed(
            httpCode = 503,
            message = "Service Unavailable",
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Generic error copy should mention HTTP code 503: $copy",
            copy.contains("503"),
        )
    }

    // ---------------------------------------------------------------------------
    // NetworkAuthRequired — with and without realm
    // ---------------------------------------------------------------------------

    @Test
    fun `NetworkAuthRequired with realm mentions realm name`() {
        val reason = DownloadFailureReason.NetworkAuthRequired(realm = "MediaVault")
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy should contain the realm name 'MediaVault': $copy",
            copy.contains("MediaVault"),
        )
    }

    @Test
    fun `NetworkAuthRequired without realm returns auth-not-supported copy`() {
        val reason = DownloadFailureReason.NetworkAuthRequired(realm = null)
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy should mention 'authentication': $copy",
            copy.contains("authentication", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // NetworkError
    // ---------------------------------------------------------------------------

    @Test
    fun `NetworkError returns network-error copy`() {
        val reason = DownloadFailureReason.NetworkError(cause = java.io.IOException("timeout"))
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy should mention 'Network error' or 'connection': $copy",
            copy.contains("Network error", ignoreCase = true) ||
                copy.contains("connection", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // ContentLengthUnknown
    // ---------------------------------------------------------------------------

    @Test
    fun `ContentLengthUnknown returns chunked-stream copy`() {
        val reason = DownloadFailureReason.ContentLengthUnknown
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        // Must mention transcoded, chunked, or archived
        assertTrue(
            "Copy should mention stream type restriction: $copy",
            copy.contains("transcoded", ignoreCase = true) ||
                copy.contains("chunked", ignoreCase = true) ||
                copy.contains("archived", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // TranscodingRejected
    // ---------------------------------------------------------------------------

    @Test
    fun `TranscodingRejected includes both advertised and observed MIME in copy`() {
        val reason = DownloadFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy must include the observed MIME 'audio/mpeg': $copy",
            copy.contains("audio/mpeg"),
        )
        assertTrue(
            "Copy must include the advertised MIME 'audio/flac': $copy",
            copy.contains("audio/flac"),
        )
    }

    @Test
    fun `TranscodingRejected copy obeys the ratified law -- no quoted values, Engine self-name, no Vox`() {
        // Rite of the Unbrokered Byte Gate C cure wave W-C6 (Linguistica P1): pin
        // rigor parity with TranscodingRefusalEnforcementTest — the pin asserts the
        // LAW, not just substrings. §1.6: evidence in plain words, never quoted
        // key='value' pairs; W-C3 (Regent ruling 2026-09-01): the in-app self-name
        // is "The Engine", never "Vox"; the SERVER is named as the transformer.
        val copy = DownloadFailureReason.TranscodingRejected(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        ).userVisibleCopy()
        assertFalse("Evidence reads as plain words, never quoted values (§1.6)", copy.contains("'audio/flac'"))
        assertFalse("Evidence reads as plain words, never quoted values (§1.6)", copy.contains("'audio/mpeg'"))
        assertTrue("Self-name is 'The Engine' (Regent ruling 2026-09-01)", copy.contains("The Engine"))
        assertFalse("'Vox' never appears in in-app copy (Regent ruling 2026-09-01)", copy.contains("Vox"))
        assertTrue("Copy must name the SERVER as the transformer", copy.contains("server", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------
    // MimeUnverifiable — Charitable Wire H3 (E16)
    // ---------------------------------------------------------------------------

    @Test
    fun `MimeUnverifiable with friendlyName names the server and octet-stream in copy`() {
        val reason = DownloadFailureReason.MimeUnverifiable(
            advertised = "audio/flac",
            serverFriendlyName = "Music Vault",
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue("Copy must name the server 'Music Vault': $copy", copy.contains("Music Vault"))
        assertTrue(
            "Copy must name application/octet-stream: $copy",
            copy.contains("application/octet-stream"),
        )
        assertTrue(
            "Copy must state the refusal (unverifiable fidelity): $copy",
            copy.contains("unverifiable fidelity", ignoreCase = true),
        )
    }

    @Test
    fun `MimeUnverifiable without friendlyName still produces refusal copy`() {
        val reason = DownloadFailureReason.MimeUnverifiable(
            advertised = "audio/flac",
            serverFriendlyName = null,
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy must name application/octet-stream: $copy",
            copy.contains("application/octet-stream"),
        )
    }

    // ---------------------------------------------------------------------------
    // isOctetStream — the H3 cohort discriminator
    // ---------------------------------------------------------------------------

    @Test
    fun `isOctetStream matches octet-stream in raw, parameterized, and mixed-case forms`() {
        assertTrue(DownloadFailureReason.isOctetStream("application/octet-stream"))
        assertTrue(DownloadFailureReason.isOctetStream("Application/Octet-Stream"))
        assertTrue(DownloadFailureReason.isOctetStream("application/octet-stream; charset=binary"))
        assertTrue(DownloadFailureReason.isOctetStream("  application/octet-stream  "))
    }

    @Test
    fun `isOctetStream refuses to match any declared audio MIME`() {
        assertFalse(DownloadFailureReason.isOctetStream("audio/mpeg"))
        assertFalse(DownloadFailureReason.isOctetStream("audio/flac"))
        assertFalse(DownloadFailureReason.isOctetStream("application/octet"))
        assertFalse(DownloadFailureReason.isOctetStream(""))
    }

    // ---------------------------------------------------------------------------
    // ResUriExpired
    // ---------------------------------------------------------------------------

    @Test
    fun `ResUriExpired returns expiry copy`() {
        val reason = DownloadFailureReason.ResUriExpired
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy should mention expiry or re-browsing: $copy",
            copy.contains("expired", ignoreCase = true) ||
                copy.contains("Re-browsing", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // StorageInsufficient
    // ---------------------------------------------------------------------------

    @Test
    fun `StorageInsufficient returns storage copy`() {
        val reason = DownloadFailureReason.StorageInsufficient(
            remainingBytes = 1_000_000L,
            requiredBytes = 50_000_000L,
        )
        val copy = reason.userVisibleCopy()
        assertNonBlank(copy)
        assertTrue(
            "Copy should mention storage: $copy",
            copy.contains("storage", ignoreCase = true),
        )
    }

    // ---------------------------------------------------------------------------
    // displayMessage — smoke test each variant
    // ---------------------------------------------------------------------------

    @Test
    fun `displayMessage returns non-blank string for every variant`() {
        val variants: List<DownloadFailureReason> = listOf(
            DownloadFailureReason.NetworkOpenFailed(404, "Not Found"),
            DownloadFailureReason.NetworkAuthRequired(realm = "TestRealm"),
            DownloadFailureReason.NetworkAuthRequired(realm = null),
            DownloadFailureReason.NetworkError(cause = java.io.IOException("test")),
            DownloadFailureReason.ContentLengthUnknown,
            DownloadFailureReason.TranscodingRejected("audio/flac", "audio/mpeg"),
            DownloadFailureReason.MimeUnverifiable("audio/flac", "Music Vault"),
            DownloadFailureReason.MimeUnverifiable("audio/flac", serverFriendlyName = null),
            DownloadFailureReason.ResUriExpired,
            DownloadFailureReason.StorageInsufficient(100L, 200L),
        )
        variants.forEach { variant ->
            assertNonBlank(variant.displayMessage())
        }
    }

    // ---------------------------------------------------------------------------
    // Helper
    // ---------------------------------------------------------------------------

    private fun assertNonBlank(value: String) {
        assertFalse("Expected non-blank string but was blank or empty", value.isBlank())
    }
}
