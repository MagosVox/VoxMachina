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
 * The three Subsonic/OpenSubsonic auth-carriage shapes the ladder
 * negotiates between.
 *
 * Declaration order matches ladder priority (highest-trust/most-modern
 * first): [SubsonicAuthNegotiator.rungsFor] relies on this enum's declared
 * order for its rung sequencing.
 */
enum class SubsonicAuthScheme {

    /**
     * OpenSubsonic `apiKey=` extension query parameter. Only ever selected
     * when the server has attested `apiKeyAuthentication` support via
     * [SubsonicApiClient.getOpenSubsonicExtensions] — never sent alongside
     * `u=` ([SubsonicCredentialProvider.authQueryParams] never includes
     * `u=` for this scheme, avoiding the error-43 "multiple conflicting
     * auth mechanisms" class by construction, not by server-side luck).
     */
    ApiKey,

    /**
     * The universal Subsonic default: `u=` plus a salted-MD5 `t=` and a
     * fresh `s=` minted on every single outbound request.
     */
    TokenSalt,

    /**
     * Legacy `p=enc:<hex>` clear-ish password carriage. MANUAL OVERRIDE
     * ONLY — never auto-probed by [SubsonicAuthNegotiator]'s
     * default ladder walk, reachable exclusively when an explicit override
     * names this scheme.
     */
    LegacyPassword,
}
