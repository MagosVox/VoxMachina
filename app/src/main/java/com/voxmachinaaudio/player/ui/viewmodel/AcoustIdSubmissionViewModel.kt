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

package com.voxmachinaaudio.player.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow
import com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome
import com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Contribution-surface ViewModel.
 *
 * **No [android.content.Context]/`AndroidViewModel` coupling — deliberately.**
 * [AcoustIdKeystore][com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdKeystore]
 * needs a `Context`, but this class takes the three key operations as
 * suspend lambdas ([loadKey]/[storeKey]/[clearKey]) pre-bound to a `Context`
 * by its production caller (the Route composable, which already has one) —
 * keeps this ViewModel a plain [ViewModel], directly constructible and
 * testable at JVM level with fakes, the same seam shape
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort]
 * and [AcoustIdSubmissionRepository] already use for their
 * own I/O boundaries. Each lambda is invoked directly inside
 * `viewModelScope.launch` (no extra `Dispatchers.IO` hop here) — the
 * underlying `EncryptedSharedPreferences` read/write this class's production
 * caller binds these lambdas to is a small, fast, synchronous local prefs
 * access, the same "no dedicated dispatcher hop for a small local prefs op"
 * posture [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore]'s
 * own setters already take one layer over (DataStore dispatches its own I/O
 * internally).
 *
 * **Consent reachability is NOT this class's concern — but [submit] performs
 * its own defense-in-depth BOUNDARY re-check, in addition to that gate, not
 * instead of it.** The default-DENY submission-consent
 * flag lives in [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore]
 * (sibling of the egress/enrichment flags it already holds) and is read by
 * the Route layer to decide whether this screen/ViewModel is even reachable
 * — mirrors [MetadataArtworkScreen][com.voxmachinaaudio.player.ui.screens.enrichment.MetadataArtworkScreen]'s
 * own "the screen never re-derives a consent flag its Route already owns"
 * posture for REACHABILITY. Separately, [submit] itself re-reads
 * [submissionConsentEnabled] at the moment of dispatch — a listener could
 * flip the toggle off in another tab between opening this screen and tapping
 * Send, and this class does not trust that its own reachability was checked
 * a moment ago still holds now. See [submit]'s own KDoc for the mechanism.
 *
 * **Two-tab reactivity — [unsubmittedCandidates]
 * and [submittedRows] are the SCREEN'S render source.** Both are [StateFlow]s over
 * [AcoustIdSubmissionRepository]'s own [Flow][kotlinx.coroutines.flow.Flow]-returning
 * reads, `stateIn`'d with `SharingStarted.WhileSubscribed(5000)` — the SAME
 * sharing posture [EnrichmentReviewViewModel][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
 * own `queueRows`/`appliedHistory` already establish for a reactive Room
 * `Flow` surfaced to Compose. A row leaving the Unsubmitted set at attestation, or
 * appearing in the Submitted ledger at ack, is observed LIVE by any
 * active collector — no explicit `refresh()` call is needed after [submit]
 * (the DAO write alone triggers Room's invalidation tracker, which re-runs
 * both queries). [selectedSongIds] remains this ViewModel's own plain
 * [MutableStateFlow]-backed selection set — [selectAll] reads the CURRENT
 * [unsubmittedCandidates] value at the moment it is invoked (a UI-only
 * action, always invoked from a screen that is already actively collecting
 * that [StateFlow], per its own `WhileSubscribed` contract).
 */
class AcoustIdSubmissionViewModel(
    private val repository: AcoustIdSubmissionRepository,
    private val loadKey: suspend () -> String?,
    private val storeKey: suspend (String) -> Unit,
    private val clearKey: suspend () -> Unit,
    // Boundary-level consent backstop — a suspend lambda,
    // the SAME "pre-bound to a Context by the production caller" seam shape
    // loadKey/storeKey/clearKey already use (class KDoc above), rather than
    // this ViewModel taking a Context of its own. Production binds this to
    // EnrichmentPreferenceStore.readSubmissionConsentEnabledOnce — the same
    // one-shot read EnrichmentFetchWorker.doWork's own boundary re-check of
    // egressConsentEnabled already uses for the sibling consent flag.
    private val submissionConsentEnabled: suspend () -> Boolean = { true },
    // Contribute ENQUEUES only.
    // The SAME Context-free lambda seam as loadKey/storeKey/clearKey
    // above; production binds this to
    // com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.enqueueOnce.
    // Defaults to a no-op so every test construction
    // site (any that does not care about the enqueue side effect) stays
    // source-compatible.
    private val enqueueContribution: () -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(AcoustIdSubmissionUiState())
    val uiState: StateFlow<AcoustIdSubmissionUiState> = _uiState.asStateFlow()

    /** Unsubmitted tab's own live row source (rows move tab live); see class
     *  KDoc for the `WhileSubscribed` sharing rationale. */
    val unsubmittedCandidates: StateFlow<List<SubmittableFingerprintCandidate>> =
        repository.observeUnsubmittedCandidates()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Submitted tab's own live ledger source; see class KDoc. */
    val submittedRows: StateFlow<List<SubmittedContributionRow>> =
        repository.observeSubmittedRows()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedTab = MutableStateFlow(AcoustIdSubmissionTab.UNSUBMITTED)

    /** Which of the two tabs is currently showing. Default [AcoustIdSubmissionTab.UNSUBMITTED]. */
    val selectedTab: StateFlow<AcoustIdSubmissionTab> = _selectedTab.asStateFlow()

    /** Switches the visible tab — pure UI-state change, no data reload (both
     *  [unsubmittedCandidates] and [submittedRows] are already live regardless
     *  of which tab is showing). */
    fun selectTab(tab: AcoustIdSubmissionTab) {
        _selectedTab.value = tab
    }

    init {
        viewModelScope.launch {
            val key = loadKey()
            _uiState.update { it.copy(userKeyPresent = !key.isNullOrBlank()) }
        }
    }

    fun setSelected(songId: Long, selected: Boolean) {
        _uiState.update { current ->
            val next = if (selected) current.selectedSongIds + songId else current.selectedSongIds - songId
            current.copy(selectedSongIds = next)
        }
    }

    /** Selects every song currently in [unsubmittedCandidates]'s live value —
     *  see class KDoc "[selectAll] reads the CURRENT... value". */
    fun selectAll() {
        _uiState.update { it.copy(selectedSongIds = unsubmittedCandidates.value.map { c -> c.songId }.toSet()) }
    }

    fun selectNone() {
        _uiState.update { it.copy(selectedSongIds = emptySet()) }
    }

    /** User-entered key. The app never enters this value; only this call site, driven by the
     *  listener's own text-field submission, ever calls [storeKey]. */
    fun saveKey(key: String): Job =
        viewModelScope.launch {
            storeKey(key)
            _uiState.update { it.copy(userKeyPresent = key.isNotBlank()) }
        }

    fun removeKey(): Job =
        viewModelScope.launch {
            clearKey()
            _uiState.update {
                it.copy(userKeyPresent = false, selectedSongIds = emptySet())
            }
        }

    /**
     * **Contribute writes `attestedAtMs` transactionally and enqueues a durable worker.**
     *
     * The caller (Screen) is responsible for having already shown the
     * attestation dialog and received an explicit confirm ("no
     * silent submission") — this function performs no attestation UI of its
     * own; it is the ACT the attestation authorizes. The attestation dialog
     * remains the SOLE gate to any submission: [repository]`.attest`'s own
     * guarded `UPDATE` is the firewall the worker later trusts, and
     * this function is the only call site that ever invokes it.
     *
     * **Boundary-level consent backstop (gating the ENQUEUE).** Re-checks
     * [submissionConsentEnabled] here, immediately before dispatch — a
     * `false` reading resolves to
     * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome.ConsentRevoked]
     * and calls neither [repository]`.attest` nor [enqueueContribution] —
     * NO attestation is written, NO worker is enqueued.
     *
     * **Key presence checked HERE, before attesting anything.**
     * Because [repository]`.attest` durably marks rows BEFORE any network attempt
     * ever happens (the worker resolves the key on its OWN later run), a
     * blank key at THIS point would otherwise attest rows the worker could
     * then never send (no key to authenticate with) until the listener
     * happens to re-run it — checking here instead keeps [attestedAtMs]
     * write-once meaningful: an attested row is always immediately eligible
     * to drain, never silently parked behind a missing key.
     *
     * **Selection-clear gated on outcome.**
     * [ConsentRevoked][com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome.ConsentRevoked]/
     * [FeatureFatal][com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome.FeatureFatal] —
     * nothing was attested or enqueued, so the selection survives for a
     * retry. Only a genuine [AcoustIdSubmitUiState.Queued] outcome clears
     * the selection — those rows are now attested and belong to the worker.
     *
     * **No explicit `refresh()` on success — [unsubmittedCandidates]
     * drops the just-attested rows on its own** the instant [repository]`.attest`'s
     * `UPDATE` commits (Room's invalidation tracker re-runs the live query).
     *
     * Returns `null` for the no-op "nothing selected" case (nothing to
     * await); otherwise the launched [Job] (test-await idiom).
     *
     * **Fault isolation — the dispatch body is wrapped in a try/catch.**
     * A throw from [repository]`.attest` or [enqueueContribution] would
     * otherwise leave `submitState` stranded at [AcoustIdSubmitUiState.InFlight] forever — a
     * spinner with no dismiss ([com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen]'s
     * own `InFlight` render branch has none, unlike `Queued`/`Done`). A
     * caught throw resolves to
     * [AcoustIdSubmitUiState.Done]`(`[AcoustIdSubmissionOutcome.UnexpectedFailure]`)` —
     * the EXISTING terminal shape, which DOES carry a dismiss, rather than a
     * new ad hoc state. [kotlinx.coroutines.CancellationException] is
     * re-thrown, never swallowed — a cancelled coroutine (e.g. this
     * ViewModel's own scope tearing down) must stay cancelled, not resolve
     * to a fabricated failure outcome.
     *
     * **`selectedSongIds` is NOT cleared on this path ** Only the success branch below clears it — a listener
     * whose dispatch failed keeps their selection intact and can simply
     * retry by re-tapping Send. See [AcoustIdSubmissionOutcome.UnexpectedFailure]'s
     * own KDoc for why a retry after this outcome is safe even when
     * [repository]`.attest` already committed before the throw. */
    fun submit(): Job? {
        val selected = _uiState.value.selectedSongIds
        if (selected.isEmpty()) return null
        _uiState.update { it.copy(submitState = AcoustIdSubmitUiState.InFlight) }
        return viewModelScope.launch {
            try {
                if (!submissionConsentEnabled()) {
                    _uiState.update {
                        it.copy(submitState = AcoustIdSubmitUiState.Done(AcoustIdSubmissionOutcome.ConsentRevoked))
                    }
                    return@launch
                }
                val key = loadKey()
                if (key.isNullOrBlank()) {
                    _uiState.update {
                        it.copy(
                            submitState = AcoustIdSubmitUiState.Done(
                                AcoustIdSubmissionOutcome.FeatureFatal(reason = FEATURE_FATAL_BLANK_USER_KEY),
                            ),
                        )
                    }
                    return@launch
                }
                repository.attest(selected, attestedAtMs = System.currentTimeMillis())
                enqueueContribution()
                _uiState.update { current ->
                    current.copy(submitState = AcoustIdSubmitUiState.Queued, selectedSongIds = emptySet())
                }
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        submitState = AcoustIdSubmitUiState.Done(
                            AcoustIdSubmissionOutcome.UnexpectedFailure(reason = t.message ?: t::class.java.simpleName),
                        ),
                    )
                }
            }
        }
    }

    fun dismissSubmitResult() {
        _uiState.update { it.copy(submitState = AcoustIdSubmitUiState.Idle) }
    }

    companion object {
        /** [AcoustIdSubmissionOutcome.FeatureFatal.reason] for the pre-enqueue
         *  blank/missing personal key guard [submit] itself performs.
         *  Distinct from
         *  [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionClient.FEATURE_FATAL_BLANK_USER_KEY]
         *  (that one is never reached now — this guard runs strictly before
         *  any network client is even constructed for this dispatch). */
        internal const val FEATURE_FATAL_BLANK_USER_KEY = "acoustid_submit_blank_user_key"
    }
}

/** The two selectable tabs ("two selectable tab controls up top;
 *  not a filter-chip row, not a wholesale `TabRow`"). */
enum class AcoustIdSubmissionTab {
    UNSUBMITTED,
    SUBMITTED,
}

data class AcoustIdSubmissionUiState(
    val selectedSongIds: Set<Long> = emptySet(),
    val userKeyPresent: Boolean = false,
    val submitState: AcoustIdSubmitUiState = AcoustIdSubmitUiState.Idle,
)

sealed class AcoustIdSubmitUiState {
    data object Idle : AcoustIdSubmitUiState()
    data object InFlight : AcoustIdSubmitUiState()

    /** The attested batch has been
     *  durably marked and [com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]
     *  has been enqueued to send it in the background; no synchronous
     *  outcome to report ("Contribute ENQUEUES only").
     *  [Done] is used ONLY for the two pre-enqueue guard outcomes
     *  ([AcoustIdSubmissionOutcome.ConsentRevoked]/[AcoustIdSubmissionOutcome.FeatureFatal]). */
    data object Queued : AcoustIdSubmitUiState()
    data class Done(val outcome: AcoustIdSubmissionOutcome) : AcoustIdSubmitUiState()
}
