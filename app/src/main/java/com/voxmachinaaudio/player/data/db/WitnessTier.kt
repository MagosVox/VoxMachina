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

package com.voxmachinaaudio.player.data.db

/**
 * Witness-quality tier for a [NetworkTrackWitnessEntity] row.
 *
 * Ordered strictest-first (declaration order below IS the cascade order the
 * resolver consults — [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver]
 * tries [MBID_ANCHORED] first, then [SERVER_METADATA], then [LOCATOR_ONLY]):
 * [MBID_ANCHORED] survives even a full server rebuild (the MBID originates
 * outside the server entirely); [SERVER_METADATA] survives a
 * server-native-id churn (rescan/re-index) but not a retag that changes the
 * shadow tuple itself; [LOCATOR_ONLY] is exactly as fragile as the
 * server-native id it is paired with and is the floor tier assigned
 * when neither an MBID nor a complete metadata tuple was witnessed. It does
 * NOT itself guarantee locator evidence is present — a row may sit at this
 * tier with null `locatorPath`/`locatorBasename`, simply unmatchable at
 * resolve time and safely orphaned rather than mismatched.
 *
 * Room persists this as its [Enum.name] TEXT value — same native Room 2.6+
 * enum column support as [ServerLane], no [androidx.room.TypeConverter]
 * needed.
 *
 * **Tier honesty:** a row never silently promotes; promotion happens
 * only on a witnessed higher-tier match (mutual healing) — see
 * [com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver.healedTier].
 * Lower tiers are never load-bearing for cross-reference merge decisions.
 */
enum class WitnessTier {
    MBID_ANCHORED,
    SERVER_METADATA,
    LOCATOR_ONLY,
}
