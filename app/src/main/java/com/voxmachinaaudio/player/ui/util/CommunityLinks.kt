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

package com.voxmachinaaudio.player.ui.util

/**
 * Single source of truth for community / forge channel URIs.
 *
 * If a link ever rotates, edit here and nowhere else. Verified by grep: each URI string
 * appears in exactly one file in `app/src/main`.
 *
 * Discord invite is set to never-expire.
 *
 * Email channels are split per surface:
 * each Settings surface routes to its own inbox so incoming mail is pre-sorted by
 * the surface the listener tapped. [EMAIL_PRIVACY] backs the Data Sanctity Covenant
 * contact row; [EMAIL_LEGAL] backs the Legal subpage contact row; [EMAIL_FORGE]
 * backs the Connect-with-the-Forge channel row.
 */
internal object CommunityLinks {
    const val WEBSITE = "https://voxmachina.audio"
    const val FACEBOOK_PAGE = "https://www.facebook.com/profile.php?id=61568864993039"
    const val FACEBOOK_GROUP = "https://www.facebook.com/groups/2384790932042256"
    const val DISCORD = "https://discord.gg/kRG9QtxJeW"
    const val EMAIL_PRIVACY_ADDRESS = "privacy@voxmachina.audio"
    const val EMAIL_LEGAL_ADDRESS = "legal@voxmachina.audio"
    const val EMAIL_FORGE_ADDRESS = "forge@voxmachina.audio"
    const val EMAIL_PRIVACY = "mailto:$EMAIL_PRIVACY_ADDRESS"
    const val EMAIL_LEGAL = "mailto:$EMAIL_LEGAL_ADDRESS"
    const val EMAIL_FORGE = "mailto:$EMAIL_FORGE_ADDRESS"
}
