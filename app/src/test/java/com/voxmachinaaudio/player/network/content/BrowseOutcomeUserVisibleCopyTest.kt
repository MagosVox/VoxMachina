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

package com.voxmachinaaudio.player.network.content

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import java.io.File
import org.junit.Test
import org.junit.Assert.assertThrows

/**
 * Exhaustive coverage of [BrowseOutcome.userVisibleCopy].
 *
 * One test per variant to enforce that:
 * - Every error variant returns a non-empty string.
 * - [BrowseOutcome.Success] throws [IllegalStateException] (callers must not invoke on success).
 * - Auth copy matches [BrowseOutcome.AUTH_REQUIRED_USER_COPY] canonical constant.
 * - Network error codes are mapped correctly.
 *
 * Network UX Gate 1 — 1E acceptance criteria.
 */
class BrowseOutcomeUserVisibleCopyTest {

    // -------------------------------------------------------------------------
    // Success — must throw (not an error path; calling userVisibleCopy is a caller bug)
    // -------------------------------------------------------------------------

    @Test
    fun `Success throws IllegalStateException`() {
        val outcome = BrowseOutcome.Success(
            result = BrowseResult(items = emptyList(), containers = emptyList(), totalMatches = 0, numberReturned = 0),
        )
        assertThrows(
            "userVisibleCopy on Success must throw IllegalStateException",
            IllegalStateException::class.java,
        ) {
            outcome.userVisibleCopy()
        }
    }

    // -------------------------------------------------------------------------
    // AuthRequired — must match canonical constant
    // -------------------------------------------------------------------------

    @Test
    fun `AuthRequired returns AUTH_REQUIRED_USER_COPY`() {
        val outcome = BrowseOutcome.AuthRequired(realm = null)
        assertEquals(BrowseOutcome.AUTH_REQUIRED_USER_COPY, outcome.userVisibleCopy())
    }

    @Test
    fun `AuthRequired with realm still returns AUTH_REQUIRED_USER_COPY`() {
        val outcome = BrowseOutcome.AuthRequired(realm = "MyRealm")
        assertEquals(BrowseOutcome.AUTH_REQUIRED_USER_COPY, outcome.userVisibleCopy())
    }

    @Test
    fun `AuthRequired returns non-empty string`() {
        val outcome = BrowseOutcome.AuthRequired(realm = null)
        assertFalse(outcome.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // NetworkError — HTTP code mapping
    // -------------------------------------------------------------------------

    @Test
    fun `NetworkError 416 returns range-request copy`() {
        val outcome = BrowseOutcome.NetworkError(message = "Range not satisfiable", httpCode = 416)
        assertEquals("Server can't fulfill this range request.", outcome.userVisibleCopy())
    }

    @Test
    fun `NetworkError 500 returns server error copy`() {
        val outcome = BrowseOutcome.NetworkError(message = "Internal Server Error", httpCode = 500)
        assertEquals("Server returned an error (500).", outcome.userVisibleCopy())
    }

    @Test
    fun `NetworkError 503 returns server error copy`() {
        val outcome = BrowseOutcome.NetworkError(message = "Service Unavailable", httpCode = 503)
        assertEquals("Server returned an error (503).", outcome.userVisibleCopy())
    }

    @Test
    fun `NetworkError null httpCode returns unreachable copy`() {
        val outcome = BrowseOutcome.NetworkError(message = "connection refused", httpCode = null)
        assertEquals("Network error — server unreachable or timed out.", outcome.userVisibleCopy())
    }

    @Test
    fun `NetworkError 404 returns generic error copy`() {
        val outcome = BrowseOutcome.NetworkError(message = "Not Found", httpCode = 404)
        assertEquals("Server returned an error (404).", outcome.userVisibleCopy())
    }

    @Test
    fun `NetworkError returns non-empty string`() {
        val outcome = BrowseOutcome.NetworkError(message = "x", httpCode = 404)
        assertFalse(outcome.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // Fault — delegates to userMessage()
    // -------------------------------------------------------------------------

    @Test
    fun `Fault returns non-empty string`() {
        val outcome = BrowseOutcome.Fault(
            faultString = "Action failed",
            faultCode = "s:Client",
            upnpErrorCode = 501,
        )
        assertFalse(outcome.userVisibleCopy().isEmpty())
    }

    @Test
    fun `Fault with known upnpErrorCode delegates to userMessage`() {
        val outcome = BrowseOutcome.Fault(
            faultString = "some fault",
            faultCode = null,
            upnpErrorCode = 501,
        )
        assertEquals(outcome.userMessage(), outcome.userVisibleCopy())
    }

    @Test
    fun `Fault with no upnpErrorCode returns authored fallback -- raw faultString never reaches glass`() {
        val outcome = BrowseOutcome.Fault(
            faultString = "custom fault text",
            faultCode = null,
            upnpErrorCode = null,
        )
        val copy = outcome.userVisibleCopy()
        assertEquals("The server reported an error it could not recover from.", copy)
        assertFalse(
            "raw faultString is protocol text — Log-only, never on glass",
            copy.contains("custom fault text"),
        )
    }

    // -------------------------------------------------------------------------
    // Truncated
    // -------------------------------------------------------------------------

    @Test
    fun `Truncated returns locked copy`() {
        val outcome = BrowseOutcome.Truncated(
            result = BrowseResult(items = emptyList(), containers = emptyList(), totalMatches = 0, numberReturned = 0),
            cause = "SAX parse error at line 42",
        )
        assertEquals("Some entries couldn't be loaded.", outcome.userVisibleCopy())
    }

    @Test
    fun `Truncated returns non-empty string`() {
        val outcome = BrowseOutcome.Truncated(
            result = BrowseResult(items = emptyList(), containers = emptyList(), totalMatches = 0, numberReturned = 0),
            cause = "error",
        )
        assertFalse(outcome.userVisibleCopy().isEmpty())
    }

    // -------------------------------------------------------------------------
    // AUTH_REQUIRED_USER_COPY canonical constant
    // -------------------------------------------------------------------------

    @Test
    fun `AUTH_REQUIRED_USER_COPY constant matches expanded locked form`() {
        // Native Tongues G1 Gate C: credential entry now exists (Settings ->
        // Servers, for enrolled Subsonic servers) — the prior "Vox does not
        // yet support credential entry" copy was retired as false. Cure
        // Clave W-2 (Gate C Veritas convergent Juris+Linguistica P0):
        // narrowed off the Jellyfin/Plex overclaim — only Subsonic is
        // buildable this gate. Native Tongues G2 Gate C (Cure Wave W-C1b
        // item 5): the Jellyfin lane is now built, so the copy names both
        // live lanes; Plex stayed unnamed until G4 made it true.
        // Rite of the Rightful Places (F1, the Regent's "Name Plex"): G4 has shipped and a Plex server can be met
        // through its DLNA face, so the copy now names all three lanes (constant, strings.xml and this pin together).
        // Locked-copy discipline: changed deliberately, together with the
        // constant and the strings.xml resource, in the same wave.
        assertEquals(
            "This server requires credentials. If it speaks Subsonic, Jellyfin or Plex, enroll it in Settings under Servers. Otherwise, configure the server to allow anonymous access on the LAN.",
            BrowseOutcome.AUTH_REQUIRED_USER_COPY,
        )
    }

    /**
     * Rite of the Rightful Places (Veritas P1-b).
     *
     * TA1: the credentials line the listener sees (`R.string.network_browse_auth_required`)
     * is the same text as the locked constant [BrowseOutcome.AUTH_REQUIRED_USER_COPY].
     * TA2: fails if strings.xml drifts from the constant (e.g. reverts to "Subsonic or
     * Jellyfin"), or if the resource cannot be found (guard, never vacuous).
     * TA3: limit - compares source text after XML/Android un-escaping; it does not
     * prove rendering or that the UI calls stringResource with this id.
     */
    @Test
    fun `strings xml network_browse_auth_required equals AUTH_REQUIRED_USER_COPY`() {
        val file = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
        ).firstOrNull { it.isFile }
        assertNotNull("strings.xml not found from ${File(".").absolutePath}", file)
        val xml = file!!.readText(Charsets.UTF_8)
        val match = Regex(
            """<string\s+name="network_browse_auth_required"[^>]*>(.*?)</string>""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(xml)
        assertNotNull("network_browse_auth_required not found in strings.xml", match)
        val value = match!!.groupValues[1]
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
        assertEquals(BrowseOutcome.AUTH_REQUIRED_USER_COPY, value)
    }
}
