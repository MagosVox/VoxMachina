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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for `pending_enrichment` — the work-queue row tracking one
 * song's progress through the enrichment pipeline.
 *
 * **One row per song admitted to the pipeline (PK = `songId`, same
 * caller-supplied-id convention as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity]).**
 * The fingerprint tap creates the row at [EnrichmentStage.FINGERPRINT]; the
 * network drip advances it through [EnrichmentStage.MBID] /
 * [EnrichmentStage.RELEASE] / [EnrichmentStage.ART]; the matching engine
 * resolves it to a terminal stage.
 *
 * **Distinct from [EnrichmentEntity].** This row is queue/progress
 * bookkeeping — disposable, re-derivable by re-admitting the song to the
 * pipeline (mirrors
 * [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity]'s
 * own "retry state is disposable bookkeeping, not a measured value"
 * posture). [EnrichmentEntity] is the durable backup + applied-overlay
 * record; a song may have a [PendingEnrichmentEntity] row with no
 * [EnrichmentEntity] row yet (still resolving, nothing written), or an
 * [EnrichmentEntity] row with no (or a [EnrichmentStage.DONE]/
 * `deleted`) [PendingEnrichmentEntity] row (already applied and cleared from
 * the queue).
 *
 * **Bounded retry ceiling.** [attemptCount] / [lastAttemptAtMs] are
 * the columns the bounded max-attempts/max-age → [EnrichmentStage.FAILED]
 * transition consults, so that every track reaches a terminal stage. No
 * backoff function lives here — schema-only, mirrors
 * [com.voxmachinaaudio.player.data.loudness.LoudnessRetryBackoff]'s
 * column shape without its logic.
 *
 * **Grain split — this row is RECORDING-scoped only.** The release-scoped
 * fields (`releaseMbid`, `fetchedAlbum`, `fetchedAlbumArtist`, `fetchedYear`,
 * `artLocator`) live on [EnrichmentCandidateEntity] — a release/edition is a
 * property of a CANDIDATE, not of the recording this row tracks (a recording
 * may resolve to many release candidates, the unit the review surface exists
 * to show). [fetchedTitle]/[fetchedArtist] stay here — a recording's own
 * title/artist is invariant across every edition candidate. Release-scoped
 * fields live in EXACTLY ONE place; this class carries none of them, and no
 * reader resolves them from this row.
 */
@Entity(
    tableName = "pending_enrichment",
    indices = [
        // The album-atomic readiness check and the chip-count
        // queries both filter/group by stage — an unindexed full-table scan
        // for "how many songs are still MBID/RELEASE/ART" would degrade as
        // the pending queue grows toward library scale.
        Index(value = ["stage"]),
    ],
)
data class PendingEnrichmentEntity(
    /** The `songs.id` this work-queue row tracks. Volatile — a re-key
     *  orphans this row exactly as
     *  [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity]
     *  orphans on re-key (class KDoc): disposable, the re-keyed song simply
     *  re-enters the pipeline fresh. No anchor-stamp remap is built for this
     *  table (contrast [EnrichmentEntity], whose backup/applied state IS
     *  worth re-anchoring). */
    @PrimaryKey val songId: Long,
    /** Where this song currently sits in the pipeline — see
     *  [EnrichmentStage]. */
    val stage: EnrichmentStage,
    /**
         * The compact base64 AcoustID/Chromaprint fingerprint string.
         * Written by
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintRecorder.recordOutcome]
         * at the FINGERPRINT -> MBID terminal transition (the value
         * [com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter.fingerprint]
         * held after a tapped decode completed). Null before that stage
         * resolves, or if the row never advances past FINGERPRINT (a failed
         * compute transitions to [EnrichmentStage.FAILED] with this left null —
         * [EnrichmentFingerprintRecorder]'s own KDoc). AcoustID's `/v2/lookup`
         * reads this back rather than re-decoding the file — the entire point of
         * tapping the decode once. */
    val fingerprint: String? = null,
    /** AcoustID's resolved candidate recording id (MusicBrainz recording
         *  MBID), once [stage] has advanced past [EnrichmentStage.MBID]. Null
         *  before that stage resolves. */
    val recordingMbid: String? = null,
    /**
         * AcoustID's match-confidence score for [recordingMbid]
         * ([com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.Matched.score]),
         * in `[0.0, 1.0]`. Null before the MBID stage resolves, or if the row
         * never advances past MBID. Written with the MBID-stage advance
         * ([com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.recordRecordingMbidAndAdvance]).
         * [EnrichmentVerdictClassifier] reads this back to
         * derive a truthful match-confidence tier (a score-blind completeness
         * ladder would let a shaky match read as a confident one). */
    val score: Double? = null,
    /**
         * The recording's own MusicBrainz `title`. Null before the
         * RELEASE stage resolves, or if MusicBrainz's recording carried no
         * title (an honest absence, not a failure). Written by
         * [PendingEnrichmentDao.recordReleaseMbidAndAdvance] in the SAME
         * statement as [fetchedArtist] — both are RECORDING-scoped (grain-split
         * class KDoc) and resolved at the RELEASE→ART transition from the
         * SAME MusicBrainz response
         * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.lookupRecording]
         * (no second network call). The release-scoped fields live on
         * [EnrichmentCandidateEntity] — see this class's own KDoc "Grain
         * split" section. [EnrichmentVerdictClassifier] reads this back as
         * [EnrichmentVerdictClassifier.FieldComparison.fetchedValue] for
         * [EnrichmentVerdictClassifier.EnrichmentField.TITLE].
         */
    val fetchedTitle: String? = null,
    /** The recording's MusicBrainz `artist-credit`, joined into one display
         *  string (same provenance as [fetchedTitle],
         *  RECORDING-scoped — grain-split class KDoc). Null before the RELEASE
         *  stage resolves, or on an honest absence.
         *  [EnrichmentVerdictClassifier.EnrichmentField.ARTIST]'s fetched-side
         *  input. */
    val fetchedArtist: String? = null,
    /** Recorded attempt count at the CURRENT [stage] since it last advanced
         *  or last reset — the retry-ceiling input (class KDoc). Starts at
         *  0 on row creation; incremented by the fetch-attempt call site. */
    val attemptCount: Int = 0,
    /** Wall-clock instant of the most recent attempt (epoch ms), or null if
         *  no attempt has yet been made at the current [stage]. The
         *  backoff-eligibility check's reference point (class KDoc). */
    val lastAttemptAtMs: Long? = null,
    /** Free-text reason the row landed at [EnrichmentStage.FAILED] (a
         *  transient-exhausted ceiling, an unreadable file, a genuinely-no-match
         *  verdict, etc.), null unless [stage] is [EnrichmentStage.FAILED] —
         *  ALSO cleared back to null on every successful stage advance (
         *  [PendingEnrichmentDao.recordFingerprintAndAdvance]/
         *  [PendingEnrichmentDao.recordRecordingMbidAndAdvance]/
         *  [PendingEnrichmentDao.recordReleaseMbidAndAdvance] — a resolved row
         *  must never carry a stale reason from an EARLIER stage's own transient
         *  failure).
         *  Diagnostic-only for every reader except two.
         *
         *  ONE live content-branch exists:
         *  [PendingEnrichmentDao.submittableFingerprintCandidates]/
         *  [PendingEnrichmentDao.recordAttested] branch on
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH]
         *  (the submission pool's own eligibility). No terminal write stamps the
         *  transient-exhausted reason as a re-admit trigger. Not a general
         *  precedent for treating this field as structured data beyond this one
         *  named exception. */
    val failureReason: String? = null,
    /** Wall-clock instant this row was first created (epoch ms) — the
     *  admission timestamp, for queue-age diagnostics. */
    val createdAtMs: Long,
    /** Wall-clock instant this row was last written (epoch ms) — refreshed
     *  on every stage transition / attempt record. */
    val updatedAtMs: Long,
    /**
         * **Firewall — the user confirmed THIS row in the AcoustID
         * attestation dialog.**
         * Null until [com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submit]
         * writes it transactionally via
         * [PendingEnrichmentDao.recordAttested] at the moment the listener
         * confirms the attestation dialog — the SOLE gate to any submission
         * (no silent submission). Write-once: [PendingEnrichmentDao.recordAttested] never
         * re-stamps a row whose [submittedAtMs] is already set (never re-attest
         * an already-sent row). [ContributionWorker][com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]'s
         * drain query reads `attestedAtMs IS NOT NULL AND submittedAtMs IS NULL`
         * — a row that becomes submittable again after a later reset has
         * [attestedAtMs] still `NULL` (or, if previously attested-then-sent,
         * permanently ineligible per the write-once posture) and is NEVER sent
         * without a fresh tap + fresh dialog confirm.
         *
         * Added by a bare `ALTER TABLE ADD COLUMN`
         * ([com.voxmachinaaudio.player.data.db.AppDatabase]'s own
         * `addRetiredOfferingColumns`, called from `MIGRATION_33_34`), no
         * default; every pre-existing row reads `NULL`.
         */
    val attestedAtMs: Long? = null,
    /**
         * Wall-clock instant [ContributionPass][com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]'s
         * Phase A durably committed this row's AcoustID acknowledgement — the
         * DRAIN marker ("actually sent + accepted by AcoustID") and
         * the Submitted ledger's own display date. Null until
         * [PendingEnrichmentDao.recordSubmissionAck] writes it in the SAME
         * atomic `UPDATE` as [submissionId]/[submissionStatus] — a crash between
         * "AcoustID acked the wire request" and "this column committed" is the
         * accepted at-least-once delivery window (a re-drain
         * on resume re-sends that one chunk; AcoustID's own crowdsourcing model
         * already tolerates duplicate submissions of the same fingerprint).
         * Write-once — no writer ever clears or re-stamps a set value.
         * [ContributionWorker]'s drain query's `submittedAtMs IS NULL` half is
         * this column's own read side — once set, a row never reappears in the
         * drain.
         */
    val submittedAtMs: Long? = null,
    /**
         * AcoustID's per-tuple submission id from `/v2/submit`'s ack
         * ([com.voxmachinaaudio.player.data.enrichment.submission.SubmissionAck.id]) —
         * the Phase B poll key. **Nullable even after [submittedAtMs] is set**
         * — AcoustID's own async-ack protocol can return a
         * `null` id on an accepted tuple, which [ContributionPass] treats as
         * TERMINAL ("sent") rather than pollable: see [submissionStatus]'s own
         * `"sent"` value. A non-null value here is exactly the set Phase B's
         * poll query (`submissionId IS NOT NULL AND submissionStatus = 'pending'`)
         * targets.
         */
    val submissionId: String? = null,
    /**
         * `pending` / `imported` / `sent` (the null-id terminal case) —
         * AcoustID's own raw per-tuple status string,
         * carried through opaquely (same "no exhaustive enum" posture
         * [com.voxmachinaaudio.player.data.enrichment.submission.SubmissionAck.status]'s
         * own KDoc documents), plus the two values the local state
         * model adds. Written by [PendingEnrichmentDao.recordSubmissionAck] at
         * the drain ack (Phase A) and advanced by
         * [PendingEnrichmentDao.recordSubmissionStatus] as Phase B resolves it
         * (`pending -> imported`, bounded by
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentBackoff]'s
         * poll give-up — an exhausted poll leaves this at `pending` forever,
         * honestly, rather than fabricating a terminal state). Null until
         * [submittedAtMs] is set (the two are always written together at the
         * drain ack).
         */
    val submissionStatus: String? = null,
    /**
         * The recording's single highest vote-count MusicBrainz genre — RECORDING-
         * scoped, same grain as [fetchedTitle]/[fetchedArtist] (never gated on a
         * resolved release). Written by
         * [PendingEnrichmentDao.recordReleaseMbidAndAdvance] in the SAME statement
         * as [fetchedTitle]/[fetchedArtist], from the SAME MusicBrainz response
         * (no second network call —
         * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient]'s
         * own class KDoc). Null before the RELEASE stage resolves, or on
         * an honest MusicBrainz absence (soft/opportunistic, never a
         * gate blocker). Feeds the EXISTING `EnrichmentField.GENRE`
         * machinery (shared with the Discogs GENRE path).
         */
    val fetchedGenre: String? = null,
    /**
         * The recording's primary MusicBrainz ISRC (`TSRC`-shaped) — RECORDING-scoped,
         * same write site/provenance as [fetchedGenre]. Null before the RELEASE
         * stage resolves, or on an honest absence. ISRC's own
         * [EnrichmentField]/[FieldRevertCodes]/native `KeyTableForField`
         * wiring must land together (codes + native are never split).
         */
    val fetchedIsrc: String? = null,
    /**
         * The recording's composer(s), resolved via MusicBrainz's
         * work-rels/artist-rels/work-level-rels walk
         * ([com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseComposer]'s
         * own KDoc) — RECORDING-scoped, same write site/provenance as
         * [fetchedGenre]. Null before the RELEASE stage resolves, or on an honest
         * absence (coverage sparse by design). **COMPOSER is shared with the
         * Discogs `extraartists` leg** (no merge/reconciliation is
         * built; the SAME `EnrichmentField.COMPOSER`/native row/code is fed by
         * both sources).
         */
    val fetchedComposer: String? = null,
    /**
         * **The three recording-grain credit columns (producer, mixer,
         * engineer).** Producer credit(s), resolved via MusicBrainz's
         * recording-level `artist-rels` walk
         * ([com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         * own KDoc) — RECORDING-scoped, same write site/provenance as
         * [fetchedComposer] (written by
         * [PendingEnrichmentDao.recordReleaseMbidAndAdvance] in the SAME
         * statement, from the SAME MusicBrainz response, unconditionally — even
         * when the recording resolves to an empty `releases[]`). **Deliberately
         * on THIS entity, not [EnrichmentCandidateEntity]** — a release-scoped
         * carrier would silently DROP these three fields whenever a resolve
         * finds no release, since [EnrichmentCandidateEntity] writes zero rows
         * for that recording (that class's own class KDoc, "no release resolved
         * -> ZERO rows"). Null before the RELEASE stage resolves, or on an
         * honest absence. Comparison wiring lives in
         * [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons],
         * read straight off this row like [fetchedGenre]/[fetchedIsrc]/
         * [fetchedComposer], excluded from
         * [com.voxmachinaaudio.player.data.enrichment.review.withCandidateSelection]'s
         * per-candidate re-derive (that function's own KDoc).
         */
    val fetchedProducer: String? = null,
    /** **Recording-grain.** MusicBrainz's `mix`
         *  relation type (`relations[].type == "mix"`, NOT `"mixer"` — see
         *  [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         *  own KDoc for the exact-string load-bearing note). Same
         *  provenance/write-site/grain-split rationale as [fetchedProducer]. */
    val fetchedMixer: String? = null,
    /** **Recording-grain.** MusicBrainz's engineer
         *  umbrella (`relations[].type` in
         *  `{engineer, recording, editor, balance, programming, sound, audio}` —
         *  MB has no single engineer type;
         *  [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         *  own KDoc). Same provenance/write-site/grain-split rationale as
         *  [fetchedProducer]. `mastering-engineer` is deliberately OUT (MB-
         *  deprecated at recording level — never populates this field). */
    val fetchedEngineer: String? = null,
    /**
         * The lifetime re-admit counter. Starts at `0` on row creation.
         * Historically incremented by
         * ONE every time an automatic re-admission moved this row from
         * [EnrichmentStage.FAILED] back to [EnrichmentStage.MBID], consulted by
         * a lifetime cap and a reduced per-cycle attempt budget.
         *
         * That mechanism is retired: no production writer increments this
         * column any more — it reads `0` for every row indefinitely. The
         * idempotent stage-skip branches in
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
         * that key on `readmitCount > 0` are therefore presently unreachable,
         * kept defensively should a future re-admission mechanism populate this
         * column again.
         * Never reset by [PendingEnrichmentDao.advanceStage]/
         * [PendingEnrichmentDao.recordReleaseMbidAndAdvance]/etc — this is a
         * LIFETIME count across the whole row's history, not a per-stage budget
         * like [attemptCount].
         */
    val readmitCount: Int = 0,
    /**
         * Wall-clock instant the listener took a TERMINAL action on this row —
         * any of [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.acceptToggledFields]/
         * `singleVerdictAccept`/`acceptTier` reaching [com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Applied],
         * or [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.keepAsIs]
         * ("Retain Current" — a terminal "I'm done, keep mine" gesture in its own
         * right, no dispatch needed). Null until a terminal action lands, or
         * cleared back to null on re-admission (see below) — never set on a
         * merely-toggled, not-yet-accepted row.
         *
         * **The queue-leave mechanism.** [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository.observeQueueRows]
         * drops a [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready]
         * row whose [reviewedAtMs] is set, so an applied/declined/multi-candidate-picked
         * row leaves the queue (a purely-derived visibility filter is not buildable).
         * Never deletes the row — soft, reversible hide.
         *
         * **Reversibility — cleared, not compared, on re-admission.** A write
         * that re-admitted a transiently-failed row from [EnrichmentStage.FAILED]
         * back into the pipeline would clear this column back to `NULL` in the
         * SAME atomic statement — the ONLY write site in this DAO that could
         * revisit an already-terminal (and therefore possibly-reviewed) row and
         * drive it toward a FRESH verdict. No production writer currently clears
         * this column that way.
         * (Every other stage-advance write —
         * [PendingEnrichmentDao.recordFingerprintAndAdvance]/`recordRecordingMbidAndAdvance`/
         * `recordReleaseMbidAndAdvance` — only ever runs on a row still mid-
         * pipeline, which never carries a set [reviewedAtMs] in the first place,
         * since only a terminal [EnrichmentStage.DONE]/[EnrichmentStage.FAILED]
         * row is ever reviewable.) Clearing here (rather than a fetch-timestamp
         * comparison in the filter) means the row surfaces honestly as
         * [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Resolving]
         * the moment it re-enters the pipeline, and — critically — carries no
         * stale marker to immediately re-hide it the next time it resolves to a
         * fresh [com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow.Ready]
         * verdict.
         */
    val reviewedAtMs: Long? = null,
)
