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

/**
 * User-visible copy for [ServerEnrollmentFacade.EnrollOutcome], the enrollment UI's typed error
 * surface. Mirrors the house idiom set by
 * [com.voxmachinaaudio.player.network.content.BrowseOutcome.userVisibleCopy] —
 * one authored, teaching-register sentence per outcome, exhaustive over the
 * sealed hierarchy, no raw protocol/server text ever reaching glass.
 *
 * [ServerEnrollmentFacade.EnrollOutcome.Success] has no copy of its own —
 * callers close/collapse the form on success rather than displaying a
 * string (same posture as the shipped scrobbling archetypes' Connect/
 * Validate flows, which show nothing on success beyond the authenticated
 * row itself appearing). [ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact]
 * likewise has no single-string copy here — it carries
 * structured data (a fingerprint, not an error sentence) a dialog renders
 * via [com.voxmachinaaudio.player.network.trust.TlsTrustCopy] instead.
 *
 * **[lane]:** [ServerLane.Exhausted]'s
 * bare copy is LADDER-shaped ("any of the ways the Engine knows to sign
 * in") — true for Subsonic's 3-scheme ladder and Jellyfin's negotiate call,
 * but MISLEADING for Plex: that lane checks exactly one token, and the real
 * remedy is the token itself, not "the address." Callers on the Plex lane
 * pass [ServerLane.PLEX] here; every other caller leaves it `null` and gets
 * the unchanged ladder-shaped line.
 */
public fun ServerEnrollmentFacade.EnrollOutcome.userVisibleCopy(lane: ServerLane? = null): String = when (this) {
    is ServerEnrollmentFacade.EnrollOutcome.Success ->
        error("userVisibleCopy() must not be called on EnrollOutcome.Success — it is not an error path")
    is ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact ->
        error("userVisibleCopy() must not be called on EnrollOutcome.TlsFirstContact — render via TlsTrustCopy instead")
    ServerEnrollmentFacade.EnrollOutcome.CredentialRejected ->
        if (lane == ServerLane.PLEX) {
            "The server did not accept this sign-in token. Sign in again, or paste a fresh token if you signed in with one."
        } else {
            "The server did not accept this username and password. Check the credentials and try again."
        }
    ServerEnrollmentFacade.EnrollOutcome.Exhausted ->
        if (lane == ServerLane.PLEX) {
            "The server could not be reached with this sign-in token. Sign in again, or confirm the address if it was entered by hand."
        } else {
            "The server could not be reached with any of the ways the Engine knows to sign in. Confirm the address and try again."
        }
    ServerEnrollmentFacade.EnrollOutcome.VersionIncompatible ->
        "This server speaks an older version of the Subsonic API than the Engine supports. " +
            "Updating the server is the remedy; signing in again will not change the outcome."
    // The operator chose the API-key
    // sign-in method, but the server never advertised support for it. Names the
    // true remedy (a different sign-in method), never "check the address".
    ServerEnrollmentFacade.EnrollOutcome.ApiKeyNotOffered ->
        "This server does not offer API-key sign-in. In the Advanced section, " +
            "choose Token or Legacy password instead."
    ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl ->
        "That address could not be read as a server location. Include the scheme, e.g. https://music.example.com."
    ServerEnrollmentFacade.EnrollOutcome.NotEnrolled ->
        "This server is no longer enrolled. Add it again to continue."
    // The plex.direct fallback ladder found no
    // lawful rung: the direct address rebind-blocked and no candidate address
    // on this network is private-space reachable either. Names the network
    // cause (a rebind-protection ladder exhausted its rungs), never implies
    // the listener mistyped anything or that credentials are at fault.
    ServerEnrollmentFacade.EnrollOutcome.PlexRebindLadderExhausted ->
        "This server's address resolves to a private network address the Engine is not allowed to follow automatically, " +
            "and no other reachable address for it is known. Enter the server's local IP address directly to continue."
}
