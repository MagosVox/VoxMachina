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

package com.voxmachinaaudio.player.data.enrichment.discogs

/**
 * Work-queue stage for one song's Discogs enrichment pipeline progress.
 *
 * **Two-stage pipeline, deliberately shorter than
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentStage]'s
 * four-stage FINGERPRINT→MBID→RELEASE→ART chain** — the Discogs path has no
 * fingerprint stage (text keys only, no audio decode of any kind)
 * and no separate ART stage (bounded_egress_paths.md Path V: art continues to flow through the
 * existing AcoustID/Cover-Art-Archive leg; Discogs' own images are out of
 * scope). [SEARCH] resolves candidate releases via
 * [com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient.search];
 * [RESOLVE] fetches the top-scored candidate's full resource record
 * (`/releases/{id}`) for fields the search summary omits.
 */
enum class DiscogsFetchStage {
    /** Awaiting (or mid-) the `/database/search` call. Every
     *  [PendingDiscogsEnrichmentEntity] row starts here. */
    SEARCH,
    /** Candidates resolved; awaiting (or mid-) the top-scored candidate's
     *  `/releases/{id}` resource fetch (label/catalog/genre/style
     *  confirmation beyond the search summary's own fields). */
    RESOLVE,
    /** Terminal — pipeline resolved through RESOLVE. */
    DONE,
    /** Terminal — a genuine deterministic no-match, OR a permanent
     *  malformed/not-found/song-missing outcome ONLY (an operational failure,
     *  429/5xx/timeout/IO/RuntimeException, NEVER reaches [FAILED]; no ceiling
     *  exists to force one). Re-admitted on tag staleness by
     *  [DiscogsFetchPass]'s own stale-terminal-row sweep — see
     *  [PendingDiscogsEnrichmentEntity.admittedAtGeneration]'s own KDoc. */
    FAILED,
}
