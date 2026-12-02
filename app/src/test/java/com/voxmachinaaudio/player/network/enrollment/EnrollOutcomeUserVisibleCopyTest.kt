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

package com.voxmachinaaudio.player.network.enrollment

import com.voxmachinaaudio.player.data.db.ServerLane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Exhaustive coverage of [ServerEnrollmentFacade.EnrollOutcome.userVisibleCopy] —
 * Native Tongues G1 Gate C ("The Opened Door"). Mirrors the house locked-copy
 * idiom of `BrowseOutcomeUserVisibleCopyTest`.
 */
class EnrollOutcomeUserVisibleCopyTest {

    @Test
    fun `Success throws IllegalStateException`() {
        val outcome = ServerEnrollmentFacade.EnrollOutcome.Success(serverId = "s1")
        assertThrows(IllegalStateException::class.java) {
            outcome.userVisibleCopy()
        }
    }

    @Test
    fun `CredentialRejected returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.CredentialRejected.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "The server did not accept this username and password. Check the credentials and try again.",
            copy,
        )
    }

    @Test
    fun `Exhausted returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.Exhausted.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "The server could not be reached with any of the ways the Engine knows to sign in. Confirm the address and try again.",
            copy,
        )
    }

    @Test
    fun `VersionIncompatible returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.VersionIncompatible.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "This server speaks an older version of the Subsonic API than the Engine supports. " +
                "Updating the server is the remedy; signing in again will not change the outcome.",
            copy,
        )
    }

    @Test
    fun `ApiKeyNotOffered returns authored non-empty copy naming the true remedy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.ApiKeyNotOffered.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "This server does not offer API-key sign-in. In the Advanced section, " +
                "choose Token or Legacy password instead.",
            copy,
        )
    }

    @Test
    fun `InvalidBaseUrl returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "That address could not be read as a server location. Include the scheme, e.g. https://music.example.com.",
            copy,
        )
    }

    @Test
    fun `NotEnrolled returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.NotEnrolled.userVisibleCopy()
        assertFalse(copy.isEmpty())
        assertEquals(
            "This server is no longer enrolled. Add it again to continue.",
            copy,
        )
    }

    // -- Gate C cure wave W-C15(c) (Linguistica) -- verbatim pins for the
    // three lane-aware Plex strings [userVisibleCopy] carries (W-C4). Prior
    // to this cure, these three Plex arms had ZERO coverage in this file --
    // only the default/non-Plex branches were pinned.

    @Test
    fun `CredentialRejected on the Plex lane returns the lane-aware authored copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.CredentialRejected.userVisibleCopy(ServerLane.PLEX)
        assertFalse(copy.isEmpty())
        assertEquals(
            "The server did not accept this sign-in token. Sign in again, or paste a fresh token if you signed in with one.",
            copy,
        )
    }

    @Test
    fun `Exhausted on the Plex lane returns the lane-aware authored copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.Exhausted.userVisibleCopy(ServerLane.PLEX)
        assertFalse(copy.isEmpty())
        assertEquals(
            "The server could not be reached with this sign-in token. Sign in again, or confirm the address if it was entered by hand.",
            copy,
        )
    }

    @Test
    fun `PlexRebindLadderExhausted returns authored non-empty copy`() {
        val copy = ServerEnrollmentFacade.EnrollOutcome.PlexRebindLadderExhausted.userVisibleCopy(ServerLane.PLEX)
        assertFalse(copy.isEmpty())
        assertEquals(
            "This server's address resolves to a private network address the Engine is not allowed to follow automatically, " +
                "and no other reachable address for it is known. Enter the server's local IP address directly to continue.",
            copy,
        )
    }

    @Test
    fun `no authored copy leaks raw protocol vocabulary`() {
        val outcomes = listOf(
            ServerEnrollmentFacade.EnrollOutcome.CredentialRejected,
            ServerEnrollmentFacade.EnrollOutcome.Exhausted,
            ServerEnrollmentFacade.EnrollOutcome.VersionIncompatible,
            ServerEnrollmentFacade.EnrollOutcome.ApiKeyNotOffered,
            ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl,
            ServerEnrollmentFacade.EnrollOutcome.NotEnrolled,
        )
        // "http" itself is not banned — InvalidBaseUrl's copy legitimately shows
        // "https://music.example.com" as a worked example of the expected shape.
        val bannedTerms = listOf("error.code", "ladder", "rung", "negotiat", "salt", "apikey=")
        outcomes.forEach { outcome ->
            val copy = outcome.userVisibleCopy().lowercase()
            bannedTerms.forEach { term ->
                assertFalse(
                    "copy for $outcome leaked protocol term '$term': $copy",
                    copy.contains(term.lowercase()),
                )
            }
        }
    }
}
