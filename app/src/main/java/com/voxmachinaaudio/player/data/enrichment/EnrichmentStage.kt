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
 * Work-queue stage for one song's enrichment pipeline progress.
 *
 * Linear pipeline: fingerprint-on-decode → AcoustID
 * lookup + MusicBrainz/CAA resolution → matching/verdict →
 * review-ready. [PendingEnrichmentEntity.stage] names where a song currently
 * sits in that pipeline.
 *
 * **Terminal states.** A song reaches a terminal stage via [DONE] (resolved
 * through ART) or [FAILED] — but [FAILED] is reached
 * ONLY by a genuinely PERMANENT, deterministic outcome (a real no-match,
 * a malformed request, a not-found lookup, an orphaned song, a missing
 * fingerprint) — never by an operational failure
 * (429/5xx/timeout/IO/RuntimeException). An operational failure records an
 * attempt + self-widening backoff and leaves the row at its CURRENT stage
 * indefinitely, for as long as consent keeps the owning pass alive; there is
 * no attempt-count or wall-clock-age ceiling that forces it terminal.
 * With no ceiling, no false terminal is ever manufactured, so a [FAILED] row
 * is never re-admitted. [DONE] has no re-entry path of any kind.
 * [PendingEnrichmentEntity.attemptCount] / [PendingEnrichmentEntity.lastAttemptAtMs]
 * carry the self-widening backoff bookkeeping [EnrichmentBackoff] consults.
 */
enum class EnrichmentStage {
    /** Awaiting (or mid-) the native audio fingerprint (Chromaprint) —
     *  the pipeline's entry stage. Every [PendingEnrichmentEntity] row starts
     *  here. Admission itself is gated by the local `enrichment-enabled`
     *  toggle, [EnrichmentPreferenceStore]. */
    FINGERPRINT,
    /** Fingerprint computed; awaiting (or mid-) the AcoustID `/v2/lookup`
     *  network call to resolve candidate MusicBrainz recording ids. */
    MBID,
    /** Recording id resolved; awaiting (or mid-) MusicBrainz release
     *  resolution — album/artist/track metadata. */
    RELEASE,
    /** Release resolved; awaiting (or mid-) Cover Art Archive art fetch.
     *  The last network-bound stage before the matching engine's
     *  verdict can present a reviewable result. */
    ART,
    /** Terminal — pipeline resolved through every stage (whether the
     *  resulting verdict is Attested/Surmised/Contested/Silent is a
     *  presentation concern, not this stage's). */
    DONE,
    /** Terminal — a genuinely PERMANENT, deterministic outcome only (a real
     *  no-match, a malformed request, a not-found lookup, an orphaned song,
     *  a missing fingerprint). An operational failure (429/5xx/timeout/IO/
     *  RuntimeException) NEVER reaches [FAILED]; no ceiling
     *  exists to force one terminal. */
    FAILED,
}
