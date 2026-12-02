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

package com.voxmachinaaudio.player.data.loudness.scan

/**
 * The speculative work classes the governor admits independently.
 */
enum class ScanWorkClass {
/** Imminent listening — the live queue, fanned out from the playhead.
     *  Admitted on-battery above the floor (politeness gates
     *  apply). */
    QUEUE_SCAN,

/** Long-tail library backfill. Charging + idle by default. */
    BACKFILL,

    /**
     * AcoustID/MusicBrainz/CAA network fetch (the enrichment pipeline).
     * **Admission-shape-only** — it keeps [ScanGovernor]'s decision table
     * exhaustive. The live network-fetch producer
     * (`EnrichmentFetchWorker`, per-host serialized rate limiter) owns this class;
     * no call site in the fingerprint-tap machinery
     * ([com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter],
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintRecorder])
     * ever requests this class's verdict — the native fingerprint COMPUTE
     * step is gated by [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintGate]
     * (a local-compute toggle) instead, an entirely separate
     * admission axis from THIS work class's device-state governor verdict.
     */
    ENRICHMENT_FETCH,

    /**
     * The independent, guaranteed-coverage fingerprint-decode work class:
     * a NEW `ScanWorkClass` sibling alongside `BACKFILL`/`QUEUE_SCAN`,
     * independently consent-gated, independently `ScanGovernor`-classed.
     * Do NOT hard-couple to the loudness pass: riding *inside* the loudness scan
     * would tie enrichment coverage to whether the listener enabled Loudness
     * Normalization.
     *
     * **Why a separate class.** The fingerprint decode reuses
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]'s
     * decode loop via [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring] —
     * no second decode stack. A tap wired ONLY inside [ScanWorkClass.QUEUE_SCAN]
     * ([QueueDomainScanner]) and [ScanWorkClass.BACKFILL] ([BackfillWorker]) would
     * be cache-first on `loudness_measurements` ([BackfillPass]'s own
     * `measureOneBackfillTrack`: "val existing = loudnessDao.findBySongId(songId);
     * if (existing != null && !existing.carriesSamplePeak()) return false"), so an
     * already-loudness-measured library would produce ZERO fingerprints. This class is
     * gated on [EnrichmentStage]/`pending_enrichment` coverage, never on whether
     * loudness has already been measured.
     *
     * **Gated like [BACKFILL], not [QUEUE_SCAN] ([ScanGovernor.workerCeiling]'s
     * own ceiling arm) — a WHOLE-FILE decode per song (a few SECONDS each) is
     * BACKFILL's own device-politeness risk profile (serial,
     * thermally significant), not QUEUE_SCAN's light imminent-listening
     * ride-along. NOTE: unlike BACKFILL, fingerprint carries NO charging
     * requirement (Samsung "Protect Battery" reports
     * NOT_CHARGING while plugged in); it remains gated on thermal / battery-saver
     * / low-battery / assay-in-flight.** See
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker]
     * for the live producer this class admits.
     */
    ENRICHMENT_FINGERPRINT,
}
