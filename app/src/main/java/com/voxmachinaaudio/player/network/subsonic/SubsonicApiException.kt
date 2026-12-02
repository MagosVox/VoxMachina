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

package com.voxmachinaaudio.player.network.subsonic

/**
 * Named `<subsonic-response status="failed"><error code="...">` values, per
 * the Subsonic REST API spec plus the OpenSubsonic API-key extension codes
 * (43/44). Plain `Int` constants, not a closed enum — [SubsonicApiException.code]
 * must round-trip a code this catalogue does not yet name (a future spec
 * revision, a server-specific extension) without the envelope parser
 * refusing to construct the exception at all.
 */
object SubsonicErrorCode {
    const val GENERIC = 0
    const val REQUIRED_PARAM_MISSING = 10
    const val CLIENT_MUST_UPGRADE = 20
    const val SERVER_MUST_UPGRADE = 30
    const val WRONG_CREDENTIALS = 40
    const val TOKEN_AUTH_NOT_SUPPORTED_FOR_LDAP = 41
    const val AUTH_MECHANISM_NOT_SUPPORTED = 42
    const val MULTIPLE_CONFLICTING_AUTH_MECHANISMS = 43
    const val INVALID_API_KEY = 44
    const val NOT_AUTHORIZED = 50
    const val TRIAL_PERIOD_OVER = 60
    const val DATA_NOT_FOUND = 70
}

/**
 * Typed Subsonic/OpenSubsonic API error, thrown at [SubsonicApiClient]'s
 * single envelope-parsing choke point — mirrors the house idiom
 * ([com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiException],
 * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzAuthException]):
 * one exception type, thrown from one place, rather than each endpoint
 * method inventing its own error handling.
 *
 * [code] is a bare `Int`, not [SubsonicErrorCode]-typed — see that object's
 * KDoc for why an unrecognized code must still parse and propagate.
 */
class SubsonicApiException(val code: Int, message: String) :
    Exception("Subsonic error $code: $message")
