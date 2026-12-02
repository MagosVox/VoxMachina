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
 * Owns the terminal-transition responsibility of the [EnrichmentStage.FINGERPRINT] stage.
 *
 * Given a fingerprint COMPUTE outcome for a song (already produced by a
 * tapped decode this class never triggers itself), records the
 * [EnrichmentStage.FINGERPRINT] stage's one terminal transition: ->
 * [EnrichmentStage.MBID] on a successful compute, -> [EnrichmentStage.FAILED]
 * otherwise. Never advances past [EnrichmentStage.MBID] itself — release/art
 * resolution and the album-atomic chip-admission check belong to later stages.
 *
 * **No decode logic here, deliberately (ride the EXISTING loudness decode
 * pass; no second decode pass).** This class does not own or construct a
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]
 * — the tapped decode call (`decoder.measure(..., fingerprintTap =
 * `[com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter]`))`
 * happens at [EnrichmentFingerprintTapWiring], the shared wrapper around
 * the call sites that ALREADY run the loudness decode for a song
 * ([com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner.measureOne],
 * [com.voxmachinaaudio.player.data.loudness.scan.BackfillPass]'s
 * `measureOneBackfillTrack`), adding zero decode passes. This class stays
 * decode-free by construction regardless — [EnrichmentFingerprintTapWiring]
 * is the one place that both decodes AND records, so a future caller of THIS
 * class alone can never accidentally trigger a second, independent decode.
 *
 * **Durable fingerprint storage.**
 * [PendingEnrichmentEntity.fingerprint] (added in `MIGRATION_30_31`) is where
 * [recordOutcome] persists the computed base64 string, via
 * [PendingEnrichmentDao.recordFingerprintAndAdvance] — the SAME statement
 * that advances the stage, so a crash between "computed" and "advanced"
 * cannot strand a fingerprint-less MBID-stage row. The AcoustID
 * `/v2/lookup` stage reads it back from there rather than re-decoding the
 * file — the entire point of tapping the decode once.
 *
 * **No up-front row — [recordOutcome] is the ONLY writer.** A row created
 * at [EnrichmentStage.FINGERPRINT] BEFORE the decode ran would be left
 * permanently stranded there by a cancelled decode (invisible to
 * [FingerprintCandidateDao.fingerprintCandidates]'s `pe.songId IS NULL`
 * re-selection and to every re-admission path). The row is therefore born
 * at [recordOutcome] itself — MBID on success, FAILED on a genuine decode
 * failure — via [PendingEnrichmentDao.recordFingerprintAndAdvance]/
 * [PendingEnrichmentDao.recordFingerprintFailureAndAdvance], both
 * INSERT-OR-UPDATE. A cancelled decode leaves NO row at all, and the song
 * self-heals through the SAME `fingerprintCandidates()` query on the next
 * pass — no reaper, no threshold, no cadence.
 */
internal class EnrichmentFingerprintRecorder(
    private val pendingEnrichmentDao: PendingEnrichmentDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        /** [PendingEnrichmentEntity.failureReason] value recorded when a
         *  fingerprint compute attempt yields no usable fingerprint — enum-
         *  shaped free text, mirrors the diagnostic-only posture
         *  [PendingEnrichmentEntity.failureReason]'s own KDoc states (no
         *  UI/logic branches on its content). */
        const val FAILURE_REASON_FINGERPRINT_COMPUTE_FAILED = "fingerprint_compute_failed"
    }

    /**
     * Record the terminal FINGERPRINT-stage outcome for [songId] — the row's
     * BIRTH, not merely its advance (see class KDoc). No row need exist yet;
     * both DAO writes below are INSERT-OR-UPDATE.
     *
     * @param fingerprint The value
     *   [com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter.fingerprint]
     *   read after a tapped decode completed. Non-null inserts/advances to
     *   [EnrichmentStage.MBID]. Null — decode failed
     *   or produced no measurable fingerprint — inserts/advances a failed
     *   attempt straight to [EnrichmentStage.FAILED]. **Cancellation never
     *   reaches this function at all** — [EnrichmentFingerprintTapWiring]
     *   rethrows a [kotlinx.coroutines.CancellationException] before ever
     *   calling [recordOutcome], per structured-concurrency law, leaving no
     *   row for a cancelled decode.
     *   **This stage has no retry-ceiling schedule of its own to consult** —
     *   the bounded max-attempts/max-age ceiling governs the NETWORK stages,
     *   where repeated attempts against a flaky remote host are meaningful;
     *   a local decode either produces a fingerprint or it doesn't, and
     *   there is nothing transient to back off from at THIS stage —
     *   re-attempting a fingerprint compute is simply a future scan pass
     *   re-selecting the song via [FingerprintCandidateDao.fingerprintCandidates]'s
     *   own `pe.songId IS NULL` admission (once the song has no row —
     *   never fingerprinted, or its prior decode was cancelled), not a
     *   retry loop this class owns.
     *   On success, [fingerprint] is ALSO durably stored into
     *   [PendingEnrichmentEntity.fingerprint] (same statement as the stage
     *   advance/insert — [PendingEnrichmentDao.recordFingerprintAndAdvance]).
     *   **Failure path is likewise single-statement:** a two-call
     *   `recordAttemptFailure` THEN `advanceStage(FAILED)` shape would leave
     *   a crash window where a row could strand at
     *   [EnrichmentStage.FINGERPRINT] with a recorded failure but no
     *   terminal stage, a starvation risk;
     *   [PendingEnrichmentDao.recordFingerprintFailureAndAdvance] performs
     *   both writes atomically as ONE `INSERT ... ON CONFLICT DO UPDATE`.
     *   **Load-bearing anti-livelock:** this insert must
     *   land even against an absent row — otherwise a genuine decode failure
     *   with no pre-existing row would no-op, leaving the song forever
     *   re-selected by `fingerprintCandidates()` and re-decoded every tick.
     */
    suspend fun recordOutcome(songId: Long, fingerprint: String?) {
        val now = clock()
        if (fingerprint != null) {
            pendingEnrichmentDao.recordFingerprintAndAdvance(songId, fingerprint, EnrichmentStage.MBID, now)
        } else {
            pendingEnrichmentDao.recordFingerprintFailureAndAdvance(
                songId = songId,
                attemptAtMs = now,
                failureReason = FAILURE_REASON_FINGERPRINT_COMPUTE_FAILED,
                newStage = EnrichmentStage.FAILED,
                updatedAtMs = now,
            )
        }
    }
}
