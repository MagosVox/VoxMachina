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
 * The three native-protocol lanes a server can be enrolled under: Subsonic,
 * Jellyfin, Plex. A server is enrolled per lane, never per host: a dual-mouth
 * server (one box exposing BOTH a Subsonic API and a Jellyfin API) surfaces as
 * TWO separate [ServerEnrollmentEntity] rows, one per lane, labeled by lane — no
 * coalescence heuristic. DLNA is deliberately absent from this enum: DLNA servers
 * are SSDP-discovered, not enrolled, and never populate
 * `enrolled_server`/`server_endpoint_dossier`.
 *
 * Room persists this as its [Enum.name] TEXT value — native Room 2.6+ enum
 * column support, no [androidx.room.TypeConverter] needed. Same posture as
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentStage].
 */
enum class ServerLane {
    SUBSONIC,
    JELLYFIN,
    PLEX,
}
