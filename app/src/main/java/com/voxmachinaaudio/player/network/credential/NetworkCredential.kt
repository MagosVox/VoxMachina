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

package com.voxmachinaaudio.player.network.credential

/**
 * A native-tongue server's stored credential — username+password (Subsonic/
 * Jellyfin's manual-override path, Funkwhale's own separate Subsonic
 * password) OR a bare token (a Subsonic API key, a Plex token pasted at
 * enrollment). Plex enrollment is token-paste only, no plex.tv PIN flow.
 *
 * **Credentials never appear in logs/diagnostics/error surfaces.**
 * Both variants override [toString] to redact the secret material; only
 * [UsernamePassword.username] (an identifier, not a secret) prints in the
 * clear. Never rely on the default `data class` [toString] for either
 * variant — the override below IS the invariant's enforcement point, not
 * documentation of it.
 */
sealed class NetworkCredential {

    /** Subsonic/Jellyfin manual username+password login. */
    data class UsernamePassword(val username: String, val password: String) : NetworkCredential() {
        override fun toString(): String = "UsernamePassword(username=$username, password=<redacted>)"
    }

    /** A bare bearer credential — Subsonic API key or a pasted Plex token
     *  (Plex enrollment is token-paste only). */
    data class Token(val token: String) : NetworkCredential() {
        override fun toString(): String = "Token(<redacted>)"
    }

    /**
     * Durable TOKEN-ONLY credential carrying a display identifier alongside
     * the secret — the Jellyfin Quick-Connect
     * credential shape: durable token only — no password is ever obtained.
     * Distinct from
     * [Token] (which carries no identifier at all — the Subsonic API-key/Plex
     * shape) precisely because a Quick-Connect-enrolled Jellyfin credential
     * has a server-reported user identity worth round-tripping to an edit
     * surface (mirrors [UsernamePassword.username]'s own "identifier, not a
     * secret" posture) even though, unlike [UsernamePassword], there is
     * structurally NO password half to ever store or silently re-auth with —
     * see [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialShape.TokenOnly]'s
     * own KDoc.
     */
    data class TokenWithUsername(val token: String, val username: String) : NetworkCredential() {
        override fun toString(): String = "TokenWithUsername(username=$username, token=<redacted>)"
    }
}
