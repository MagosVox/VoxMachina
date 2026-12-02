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

package com.voxmachinaaudio.player.data.enrichment.submission

import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow
import kotlinx.coroutines.flow.Flow

/**
 * Candidate-load + attestation-write orchestration: loading the candidate
 * list for display, and writing the attestation marker the moment the
 * listener confirms the dialog. All network egress for the actual submission
 * lives in [AcoustIdSubmissionClient] (used directly by [ContributionPass],
 * not through this repository) and [ContributionWorker]/[ContributionPass].
 */
class AcoustIdSubmissionRepository(
    private val dao: PendingEnrichmentDao,
) {

    /** Loads the current submittable candidate set for display (selection
     *  list). This
     *  delegates to [PendingEnrichmentDao.submittableFingerprintCandidates]'s
     *  own unlimited, drain-aware (`submittedAtMs IS NULL`) query — no row
     *  cap applies here, and an already-contributed song does not reappear
     *  in this list. */
    suspend fun loadSubmittableCandidates(): List<SubmittableFingerprintCandidate> =
        dao.submittableFingerprintCandidates()

    /**
     * **Unsubmitted tab's own live source.**
     * Thin [Flow] delegate
     * over [PendingEnrichmentDao.observeUnsubmittedCandidates] — the SAME
     * predicate [loadSubmittableCandidates] reads one-shot, now reactive: a
     * row leaves this stream the instant [attest] stamps it (a row leaves the
     * Unsubmitted pool at ATTESTATION, not at send), with no
     * caller-side polling/refresh needed.
     */
    fun observeUnsubmittedCandidates(): Flow<List<SubmittableFingerprintCandidate>> =
        dao.observeUnsubmittedCandidates()

    /**
     * **Submitted tab's own live source.**
     * Thin [Flow] delegate over [PendingEnrichmentDao.observeSubmittedRows] —
     * a row appears here the instant [ContributionWorker]/[ContributionPass]
     * acks it ([PendingEnrichmentDao.recordSubmissionAck]) and updates live as
     * [ContributionPass] Phase B resolves its [SubmittedContributionRow.submissionStatus]
     * (`pending -> imported`).
     */
    fun observeSubmittedRows(): Flow<List<SubmittedContributionRow>> =
        dao.observeSubmittedRows()

    /**
     * **The attestation write — the sole gate to any submission.** Stamps every
     * song in [selectedSongIds] that is CURRENTLY submittable and not yet
     * submitted with [attestedAtMs] via
     * [PendingEnrichmentDao.recordAttested]'s own set-based, guarded,
     * single-statement `UPDATE`. This repository issues NO network call and
     * enqueues no worker itself (Contribute ENQUEUES only) —
     * the caller
     * ([com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submit])
     * is responsible for calling [ContributionWorker.enqueueOnce] immediately
     * after this suspends, keeping the "write the attestation, then kick the
     * worker" sequence visible at the ViewModel layer rather than buried
     * inside this data-layer method. An empty [selectedSongIds] is a no-op —
     * no DAO call issued. A [selectedSongIds] entry that is NOT currently
     * submittable (already sent, already matched, never fingerprinted, or
     * excluded by folder scope) is silently NOT stamped — [recordAttested]'s
     * own guarded `WHERE` clause, never a caller-side filter here — so this
     * method can never attest a song the attestation guard would not
     * otherwise vouch for.
     */
    suspend fun attest(selectedSongIds: Set<Long>, attestedAtMs: Long) {
        if (selectedSongIds.isEmpty()) return
        dao.recordAttested(selectedSongIds.toList(), attestedAtMs)
    }
}

/**
 * Pre-enqueue guard outcomes surfaced by
 * [com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submit].
 * Narrower than a completed HTTP round trip (no `Submitted`/`Failed`/`Suspended`
 * — the actual submission happens later, inside
 * [ContributionWorker], and its outcome is observed via the Submitted ledger,
 * not through this sealed type). What remains are the two
 * BOUNDARY guards that stop an enqueue from ever happening at all.
 */
sealed class AcoustIdSubmissionOutcome {
    /** Blank/missing personal AcoustID key at the moment of dispatch — no
     *  attestation was written, no worker was enqueued (the user's own key
     *  only — a submission with no key to authenticate
     *  it can never legally proceed). [reason] is diagnostic-only. */
    data class FeatureFatal(val reason: String) : AcoustIdSubmissionOutcome()

    /** The boundary-level re-check of
     *  [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.submissionConsentEnabled]
     *  (performed by [com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submit]
     *  immediately before dispatch, mirroring [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchWorker.doWork]'s
     *  own boundary re-check idiom) found consent OFF — a listener flipped
     *  the toggle off in another tab mid-flow. No attestation was written,
     *  no worker was enqueued. */
    data object ConsentRevoked : AcoustIdSubmissionOutcome()

    /**
     * **Fault-isolation for
     * [com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submit]'s
     * dispatch body.** Without it, a throw from [AcoustIdSubmissionRepository.attest]
     * or the caller's own `enqueueContribution` lambda would leave `submitState`
     * permanently at `InFlight` — a spinner with no dismiss. [submit] catches
     * any such throw and resolves here instead.
     *
     * **Partial-effect honesty.** [AcoustIdSubmissionRepository.attest]
     * is a single guarded `UPDATE` — cheap to re-run, and idempotent against
     * a repeat call with the SAME `songIds` (`recordAttested`'s own guarded
     * `WHERE submittedAtMs IS NULL` clause never double-attests or errors on
     * a row already stamped). A throw could therefore land AFTER `attest`
     * has already committed but BEFORE `enqueueContribution` ran (e.g. the
     * `WorkManager` enqueue call itself throwing) — in that window the
     * selected rows ARE durably marked ready-to-send even though this
     * dispatch reports failure. [reason] is diagnostic-only, never shown
     * verbatim to the listener; the user-facing message
     * ([com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionCopy.SUBMIT_UNEXPECTED_FAILURE_MESSAGE])
     * is worded to be honest about that possibility rather than claiming
     * nothing happened. `submit` itself does NOT clear `selectedSongIds` on
     * this outcome (only the `Queued` success path does) — the listener can
     * simply retry, and a re-attested row already marked ready is a
     * harmless no-op re-stamp, never a double-send (retry is safe either
     * way: [ContributionWorker][com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]
     * is enqueued with `ExistingWorkPolicy.KEEP`, so a repeat
     * `enqueueContribution` call never stacks a duplicate worker).
     */
    data class UnexpectedFailure(val reason: String) : AcoustIdSubmissionOutcome()
}
