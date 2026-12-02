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

package com.voxmachinaaudio.player.data.enrichment

/**
 * Provenance of one enriched tag field.
 *
 * Mirrors [com.voxmachinaaudio.player.data.loudness.LoudnessProvenance]'s
 * enum shape exactly. Badges every fetched field by origin (a FILE-witnessed
 * field is never overwritten except via a consented conflict) and
 * distinguishes the two data sources the pipeline ever writes from (single
 * ecosystem: AcoustID feeds the fingerprint match, MusicBrainz supplies the
 * recording/release/artist facts).
 *
 * **Declared ahead of its producers.** [FETCHED_ACOUSTID] and [FETCHED_MUSICBRAINZ]
 * are declared so the store schema does not change again when the network
 * drip and matching engine land — same "declare early, wire later" posture as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessProvenance.ASSAY_HARVEST]
 * / `RESTORED`.
 */
enum class EnrichmentProvenance {
    /** The field's value came from the file's own embedded tags — never
     *  overwritten by a fetched value except via a consented conflict. The
     *  baseline/no-op provenance for a field enrichment has not (yet, or ever)
     *  touched. */
    FILE,
    /** The field's value was fetched via an AcoustID `/v2/lookup` response
     *  (no call site produces this value yet). AcoustID resolves audio
     *  fingerprint → candidate MusicBrainz recording ids; it does not itself
     *  carry display metadata, so in practice this provenance names the
     *  fingerprint-match step rather than a display-field origin — reserved
     *  for whatever per-field attribution granularity the matching engine
     *  settles on. */
    FETCHED_ACOUSTID,
    /** The field's value was fetched from MusicBrainz (recording/release/
     *  artist metadata) or, transitively, Cover Art Archive (art, resolved
     *  via a MusicBrainz release id) — no call site produces this value yet. */
    FETCHED_MUSICBRAINZ,

    /**
     * The field's value was fetched from Discogs. Written by
     * [com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson]'s
     * `provenance` parameter, Discogs' own accept dispatch
     * ([com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.accept]),
     * onto [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedProvenanceJson] —
     * the SAME shared row [FETCHED_MUSICBRAINZ] already lives on, since Discogs'
     * apply goes through the identical `EnrichmentEntity` row/backup rather than
     * a parallel one.
     *
     * **Written, but NEVER DISPLAYED.** The listener never sees which source
     * touched a field. This enum value (and the `provenance` parameter that
     * writes it) are structural, non-display bookkeeping:
     * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]'s
     * own key-pruning depends on `appliedProvenanceJson` carrying the SAME key
     * set as `appliedFieldsJson` regardless of source, and every accept dispatch
     * (AcoustID and Discogs alike) still stamps it honestly. Nothing in the
     * shipped UI reads this value back for display —
     * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentRecentUpdatesScreen]'s
     * own pill is the hardcoded, source-agnostic "From the web."
     */
    FETCHED_DISCOGS,
}
