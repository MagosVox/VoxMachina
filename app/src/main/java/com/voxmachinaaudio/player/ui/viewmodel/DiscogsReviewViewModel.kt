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

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsConfidenceTier
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRow
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildFieldComparisons
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsSelectedCandidate
import com.voxmachinaaudio.player.data.enrichment.discogs.softOnly
import com.voxmachinaaudio.player.data.enrichment.discogs.sortDiscogsReviewRows
import com.voxmachinaaudio.player.data.enrichment.discogs.withCandidateSelection
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson
import com.voxmachinaaudio.player.data.enrichment.review.defaultReviewSortCollator
import com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import com.voxmachinaaudio.player.data.enrichment.writeback.FieldMergeSpec
import com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest
import com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/**
 * ViewModel for the Discogs review queue, at full parity with [EnrichmentReviewViewModel].
 *
 * **Shape.** Mirrors [EnrichmentReviewViewModel]'s own field-toggle / candidate-picker / sort /
 * batch-accept shape (`_fieldAcceptState`, `_selectedCandidateRank`, `_sortMode`/`sortedQueueRows`,
 * shared-batchId bulk accept), minus the one piece that does not apply here: any cover-art WRITE leg.
 *
 * **Write policy.** A listener-ratified, never-silent, edition-gated CONFLICT-overwrite toggle exists for the
 * six read-back fields (ALBUM/ALBUM_ARTIST/YEAR/LABEL/CATALOG_NUMBER/GENRE + the four confident track-level
 * fields); see [defaultFieldAcceptState]'s own KDoc. The nine blind-write fields (RELEASE_DATE/STYLE/COUNTRY/
 * BARCODE/MEDIA/COMPOSER/PRODUCER/ENGINEER/MIXER) stay fill-only: none has a
 * [com.voxmachinaaudio.player.data.db.SongEntity] readback column, so [DiscogsFieldComparison.isConflict]
 * is structurally unreachable for them.
 *
 * **Art.** The ACCEPT/WRITE path carries no art leg of any kind (`art = null` at [performAccept]'s own
 * `applyEncoder.encode` call): a cover image is never embedded and never persisted. Only a TRANSIENT,
 * display-only thumbnail preview is permitted
 * ([com.voxmachinaaudio.player.ui.components.DiscogsRemoteThumbnail]'s own class KDoc), and art-on-accept
 * for AcoustID's own candidates stays exclusively Cover Art Archive, untouched by this class.
 *
 * **Tiers.** There is no verdict-tier ladder (the relevance score is continuous, not a
 * FILL/CONFLICT/CONTESTED/SILENT ladder); [defaultFieldAcceptState] forks fillable-on/conflict-off, the SAME
 * FILL-on/CONFLICT-off shape AcoustID's own default carries (minus ART's own extra always-OFF carve-out, no
 * Discogs analog). [DiscogsConfidenceTier] (the [discogsConfidenceTier]-derived three-band confidence tier)
 * drives BOTH a tier-filter chip row ([com.voxmachinaaudio.player.ui.components.DiscogsTierChipRow]) AND
 * [fillAll]'s own `tier`-scoped bulk-write, gated behind
 * [com.voxmachinaaudio.player.ui.components.EnrichmentManifestDialog] (reused verbatim) at the Screen
 * layer; see [fillAll]'s own KDoc.
 *
 * **Zero egress at accept.** Unlike AcoustID's `performAccept` (which re-fetches full-resolution art from
 * Cover Art Archive at dispatch time), [accept] performs NO network call of any kind: every value it writes
 * was already persisted locally by the read pipeline. This is also why [accept] needs no
 * `activation`/egress-consent recheck at dispatch time the way [EnrichmentReviewViewModel.performAccept] must
 * for its own ART leg: there is nothing here for a revoked consent to refuse.
 *
 * **Re-derive BOTH the effective candidate AND the fillable field set against LIVE state, INSIDE the
 * dispatch coroutine, never a render-time snapshot.** [performAccept] re-reads [SongDao.findSongById] and
 * [DiscogsCandidateDao.findBySongId] fresh at accept time (STRONGER than AcoustID's own `performAccept`, which
 * re-sources the picked candidate from the in-memory [DiscogsReviewCandidate] object the caller already has,
 * not a fresh DB read), while layering the candidate-RANK resolution and TOGGLE-INTERSECTION grammar on top
 * (mirroring [EnrichmentReviewViewModel.performAccept]'s own :617-622 effective-candidate sourcing + the
 * `.filter { toggled[it] == true }` intersection at :354). [performAccept]'s own KDoc documents the exact
 * sequencing this guard requires.
 *
 * **Shared write path.** Routes through the SAME shared [EnrichmentDao]/[TagWriteBackOrchestrator] AcoustID
 * uses. No parallel backup table; [buildAppliedProvenanceJson]'s [EnrichmentProvenance.FETCHED_DISCOGS]
 * argument is the only thing that distinguishes a Discogs-sourced field from an AcoustID one on the shared
 * row.
 */
class DiscogsReviewViewModel(
    private val repository: DiscogsReviewRepository,
    private val enrichmentDao: EnrichmentDao,
    private val songDao: SongDao,
    private val discogsCandidateDao: DiscogsCandidateDao,
    private val writeBackOrchestrator: TagWriteBackOrchestrator,
    private val applyEncoder: EnrichmentApplyEncoder,
    /** Same file-locator-gap seam every sealed orchestrator in this codebase
     *  takes as a caller-supplied argument — see
     *  [EnrichmentReviewViewModel]'s own `parentDocumentUriFor` KDoc. */
    private val parentDocumentUriFor: suspend (Long) -> Uri?,
    /** Whether the tree inside a resolved parent document URI is held with WRITE
     *  permission in the live persisted grants; see
     *  [SharedApplyDispatch.checkWriteGrant]. */
    private val hasWritableTreeGrant: suspend (Uri) -> Boolean,
    /**
     * Same seam as [EnrichmentReviewViewModel]'s own `activePlaybackSongId`
     * field — a POINT-IN-TIME `() -> Long?` read at accept-dispatch time
     * (never a collected stream), consulted via the shared
     * [SharedApplyDispatch.checkNotActivelyPlaying] predicate immediately
     * before [performAccept] dispatches a destructive write. The Route layer
     * supplies `{ playbackVm.currentSong.value?.id }`, the SAME provider
     * wired into the AcoustID factory. Default `{ null }` (every existing
     * test, and any caller that never wires playback state) fails OPEN —
     * "nothing is confirmed playing," [performAccept] proceeds normally —
     * legitimate per-VM DI (own class, own wiring), even though the comparison
     * logic itself lives once on [SharedApplyDispatch].
     */
    private val activePlaybackSongId: () -> Long? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    val queueRows: StateFlow<List<DiscogsReviewRow>> = repository.observeQueueRows()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _rowStates = MutableStateFlow<Map<Long, WriteVisibleState>>(emptyMap())
    val rowStates: StateFlow<Map<Long, WriteVisibleState>> = _rowStates.asStateFlow()

    private val _notices = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** One-shot toast lines for the Activity root: a single accept that lands emits
     *  [EnrichmentReviewViewModel.TAGS_SAVED_MESSAGE]; a [fillAll] batch emits one summary line
     *  ([EnrichmentReviewViewModel.batchSavedToast]). Nothing is emitted for a failure. */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    /**
     * Mirrors [EnrichmentReviewViewModel.selectedSongId]/`selectSong` exactly (see that field's own KDoc for the
     * full rotation-adopt/two-consumers rationale): the Discogs spoke's own hoisted two-pane detail selection,
     * surviving navigation + rotation the same way.
     */
    private val _selectedSongId = MutableStateFlow<Long?>(null)
    val selectedSongId: StateFlow<Long?> = _selectedSongId.asStateFlow()

    /** Set (or clear, with `null`) the two-pane detail selection. Idempotent. */
    fun selectSong(songId: Long?) {
        _selectedSongId.value = songId
    }

    /**
     * Mirrors [EnrichmentReviewViewModel._fieldAcceptState] shape exactly. Forks
     * FILL-on/CONFLICT-off, same as the AcoustID sibling; see [defaultFieldAcceptState]'s own KDoc.
     */
    private val _fieldAcceptState = MutableStateFlow<Map<Long, Map<EnrichmentField, Boolean>>>(emptyMap())
    val fieldAcceptState: StateFlow<Map<Long, Map<EnrichmentField, Boolean>>> = _fieldAcceptState.asStateFlow()

    /**
     * Mirrors [EnrichmentReviewViewModel._selectedCandidateRank] exactly: song id -> the
     * [DiscogsCandidateEntity.rank] the listener picked in
     * [com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker]. Absent key = no pick yet;
     * [requiresPick] reads that as `true` for any `candidates.size > 1` row.
     */
    private val _selectedCandidateRank = MutableStateFlow<Map<Long, Int>>(emptyMap())
    val selectedCandidateRank: StateFlow<Map<Long, Int>> = _selectedCandidateRank.asStateFlow()

    /**
     * Records [songId]'s picked [rank] — the picker's sole mutator.
     *
     * Also CLEARS every touched [_fieldAcceptState] entry for [songId]. Repicking an edition can
     * structurally change the WHOLE comparison set — not just which fields
     * are actionable, but which fields classify FILL vs CONFLICT at all
     * ([DiscogsReviewCandidate.song]'s own KDoc already establishes this for
     * `matchedTrackIsConfident`; the conflict classification is the SAME
     * per-candidate axis). Rather than surgically clearing ONLY the
     * conflict-classified touched keys (which would require re-deriving
     * comparisons here just to know which ones those were), this clears the
     * WHOLE touched map — the strictly SAFER superset: no stale toggle, fill
     * or conflict, survives an edition change. A CONFLICT toggle in
     * particular can never carry an "I meant to overwrite this" intent from
     * one edition's own review onto a structurally different edition's own
     * fields.
     *
     * Also clears [songId]'s own TERMINAL [WriteVisibleState]. A repick is a fresh review of a different
     * edition; leaving a prior edition's own terminal
     * [WriteVisibleState.Applied] in place would strand the detail screen's
     * own "changes applied" acknowledgment on-screen while the listener is
     * now looking at a DIFFERENT, unwritten edition — the same
     * stale-acknowledgment class the constant applied label
     * ([DiscogsReviewCopy.DETAIL_APPLIED_LABEL]) already closes for the
     * toggle path. Clearing the row state here closes it for the picker path
     * too (the acknowledgment re-appears only after a genuine re-accept of
     * the newly-picked edition).
     *
     * An [WriteVisibleState.InFlight] marker is PRESERVED, never cleared. [accept]'s single-flight guard
     * (:accept below) refuses a concurrent second dispatch by reading
     * `_rowStates[songId] == InFlight`. Unconditionally clearing the marker
     * here (the naive form of the terminal-state clear above) would defeat that guard
     * for a repick-during-write: on the two-pane host both panes share this
     * ViewModel, so a repick can land while a write is in flight, and a
     * cleared marker would then admit a second concurrent [performAccept] for
     * the same song (two writes racing across two picked editions;
     * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock]
     * — keyed by document URI — still prevents file corruption, but the
     * visible outcome could stomp). Only a TERMINAL state (Applied/Idle/
     * Failure) is stale-after-repick and safe to clear; an in-flight write's
     * marker must survive so its own dispatch coroutine remains the sole one.
     *
     * A SAME-rank re-tap is a true no-op. Re-tapping the already-selected edition (the picker leaves every
     * row tappable) must NOT clear anything: it is not a repick, there is
     * nothing to reset. Without this guard the detail screen's confirm-before-
     * reset intercept (which correctly skips the dialog when `newRank ==
     * selectedCandidateRank`) would fall straight through to here and silently
     * discard the listener's toggled choices — defeating the "confirm
     * before reset" dialog ([DiscogsReviewCopy.REPICK_RESET_DIALOG_TITLE]).
     * Guarding at the mutator closes the hole regardless of any UI intercept.
     */
    fun setSelectedCandidate(songId: Long, rank: Int) {
        if (_selectedCandidateRank.value[songId] == rank) return
        _selectedCandidateRank.update { it + (songId to rank) }
        _fieldAcceptState.update { it - songId }
        _rowStates.update { current ->
            if (current[songId] == WriteVisibleState.InFlight) current else current - songId
        }
    }

    /** Resolves [songId]'s current field-accept toggle map, defaulting any
     *  untouched field per [defaultFieldAcceptState]. Pure read — never
     *  mutates [fieldAcceptState] itself, mirrors [EnrichmentReviewViewModel.fieldAcceptStateFor]
     *  exactly. */
    fun fieldAcceptStateFor(candidate: DiscogsReviewCandidate): Map<EnrichmentField, Boolean> {
        val touched = _fieldAcceptState.value[candidate.songId]
        val defaults = defaultFieldAcceptState(candidate)
        return if (touched == null) defaults else defaults + touched
    }

    /** Flips one field's accept toggle for [candidate]'s song — the sole
     *  mutator of [fieldAcceptState]. [selectedRank]-aware, mirrors
     *  [EnrichmentReviewViewModel.toggleField] exactly: resolves the CURRENT
     *  toggle state off the EFFECTIVE (picked) candidate rather than the raw
     *  primary [candidate]. */
    fun toggleField(candidate: DiscogsReviewCandidate, field: EnrichmentField, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val current = fieldAcceptStateFor(effective)
        val next = current + (field to !(current[field] ?: false))
        _fieldAcceptState.update { it + (candidate.songId to next) }
    }

    /** "Keep everything as-is" — declines every field. Pure local state, no
     *  orchestrator dispatch. Mirrors [EnrichmentReviewViewModel.keepAsIs]. */
    fun keepAsIs(candidate: DiscogsReviewCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        // Declines every ACTIONABLE field (fillable ∪ conflict,
        // DiscogsReviewCandidate.actionableFields), not just the fillable ones;
        // a conflict field is already OFF by default but an explicit "keep
        // everything as-is" tap should decline it too, mirroring
        // EnrichmentReviewViewModel.keepAsIs's own actionableFields(effective)
        // shape exactly.
        val allOff = effective.actionableFields.associateWith { false }
        _fieldAcceptState.update { it + (candidate.songId to allOff) }
    }

    /**
     * "Select all", the exact inverse of [keepAsIs] immediately above.
     * Mirrors [EnrichmentReviewViewModel.selectAll] exactly: same
     * [withCandidateSelection]-keyed effective candidate, same
     * `effective.actionableFields` set (fillable ∪ conflict: arming
     * conflict overwrites too is what "select everything" means),
     * `true` in place of `false`. Does NOT mark the row reviewed —
     * only arms the toggle map (`_fieldAcceptState.update` only, no
     * new dispatch/write path).
     */
    fun selectAll(candidate: DiscogsReviewCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val allOn = effective.actionableFields.associateWith { true }
        _fieldAcceptState.update { it + (candidate.songId to allOn) }
    }

    /**
     * "Clear all", the exact inverse of [selectAll] immediately above.
     * Mirrors [EnrichmentReviewViewModel.clearAll] exactly: structurally
     * [keepAsIs]'s body MINUS its markReviewed call. PURELY local state —
     * `_fieldAcceptState.update` only, no dispatch, no DB write.
     */
    fun clearAll(candidate: DiscogsReviewCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val allOff = effective.actionableFields.associateWith { false }
        _fieldAcceptState.update { it + (candidate.songId to allOff) }
    }

    /**
     * Mirrors [EnrichmentReviewViewModel._sortMode]/`sortedQueueRows` exactly, reusing [MetadataSortMode] +
     * [defaultReviewSortCollator] VERBATIM (both are source-agnostic).
     */
    private val _sortMode = MutableStateFlow(MetadataSortMode.TITLE)
    val sortMode: StateFlow<MetadataSortMode> = _sortMode.asStateFlow()
    fun setSortMode(mode: MetadataSortMode) {
        _sortMode.value = mode
    }

    private val sortCollator = defaultReviewSortCollator()
    val sortedQueueRows: StateFlow<List<DiscogsReviewRow>> = combine(queueRows, _sortMode) { rows, mode ->
        sortDiscogsReviewRows(rows, mode, sortCollator)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Mirrors AcoustID's own `selectedTier` `rememberSaveable` idiom
     * ([com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]),
     * but HOISTED to the ViewModel (not a screen-local `rememberSaveable`) —
     * consistent with every other piece of this ViewModel's own filter/sort
     * state ([sortMode], [selectedCandidateRank]) already living here rather
     * than in the composable, so it survives the SAME navigation/rotation
     * events those do. `null` = "All" (no filter).
     */
    private val _selectedConfidenceTier = MutableStateFlow<DiscogsConfidenceTier?>(null)
    val selectedConfidenceTier: StateFlow<DiscogsConfidenceTier?> = _selectedConfidenceTier.asStateFlow()

    /**
     * Sets (or clears, with `null`) the confidence-tier filter — the tier
     * chip row's sole mutator.
     *
     * Also resets [_applyMode] back to [DiscogsApplyMode.FILL_ONLY]: a mode
     * elected on one tier must not stay live after switching to a DIFFERENT
     * tier the listener never elected it for — a pre-armed overwrite mode
     * surviving an unrelated navigation action would break the "never
     * pre-selected" promise (a mode the listener sees selected without having
     * chosen it FOR THIS TIER is, functionally, pre-selected). The confirm
     * dialog still gates every dispatch, so this is never a silent-overwrite
     * risk, but a pinned control silently outliving the scope it was set for
     * is its own discoverability defect.
     */
    fun setSelectedConfidenceTier(tier: DiscogsConfidenceTier?) {
        _selectedConfidenceTier.value = tier
        _applyMode.value = DiscogsApplyMode.FILL_ONLY
    }

    /**
     * The pinned row's own live mode selection, hoisted here (not a
     * screen-local `rememberSaveable`) for the same rotation/navigation-survival
     * reason [selectedConfidenceTier]/[sortMode] are (that field's own
     * KDoc). Defaults [DiscogsApplyMode.FILL_ONLY]: the default apply never
     * overwrites, and Replace is never pre-selected.
     */
    private val _applyMode = MutableStateFlow(DiscogsApplyMode.FILL_ONLY)
    val applyMode: StateFlow<DiscogsApplyMode> = _applyMode.asStateFlow()

    /** Sets the pinned row's live apply-mode selection — its sole mutator. */
    fun setApplyMode(mode: DiscogsApplyMode) {
        _applyMode.value = mode
    }

    /**
     * Dispatches Accept for [songId] — returns the launched [kotlinx.coroutines.Job],
     * or `null` if [songId] is already [WriteVisibleState.InFlight] (same
     * single-flight guard as [EnrichmentReviewViewModel.dispatchAccept]).
     *
     * **[batchId]** — null for a per-song accept (both
     * the queue row's own Accept-all-fillable action and the detail
     * screen's footer Accept button call this with `batchId = null`); a
     * SHARED id from [fillAll] so [RevertOrchestrator][com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertBatch]
     * can undo the whole bulk gesture as one unit, mirroring
     * [EnrichmentReviewViewModel.acceptTier]'s own shared-batchId mechanism.
     *
     * **THE ONE dispatcher this ViewModel needs — deliberately leaner than
     * AcoustID's `acceptToggledFields`/`singleVerdictAccept`/`dispatchAccept`
     * chain.** [performAccept] itself re-sources the picked candidate AND
     * the current toggle map fresh, from live state, at dispatch time
     * (see the class KDoc) — there is no render-time [candidate]
     * object this function needs to be handed at all, unlike AcoustID's own
     * chain (which exists partly to thread a specific in-memory candidate
     * through). Both the queue row's quick-accept AND the detail screen's
     * Accept button call this SAME [songId]-only entry point.
     *
     * **[honorToggles]** forks the fill-only paths from the explicit per-field
     * consent path, the same split AcoustID draws between `singleVerdictAccept`
     * (quick, DEFAULT toggle state) and `acceptToggledFields` (detail, honors the touch map).
     *  - `true` (default — the detail screen's own Accept button): the
     *    listener's persisted [fieldAcceptState] is honored, so a
     *    deliberately-toggled-ON CONFLICT overwrite is written. This is the
     *    ONE surface that carries the per-field conflict toggle.
     *  - `false` (the queue row's "Fill in" quick-accept and [fillAll]'s bulk
     *    sweep): the persisted toggle map is IGNORED and the fill-only default
     *    is used. A CONFLICT the listener toggled ON in the detail screen can
     *    therefore never ride a bare "Fill in" tap into a SILENT overwrite
     *    (the quick/bulk paths never force, and never even inherit, a conflict).
     *    See [performAccept]'s own fork below.
     *
     * **[applyMode]** — consulted ONLY when [honorToggles] is `false` (the
     * bulk/quick paths; the detail screen's explicit per-field consent,
     * `honorToggles = true`, is unaffected by the tier's own mode).
     * [DiscogsApplyMode.FILL_ONLY] (default) is fill-only.
     * [DiscogsApplyMode.FILL_AND_REPLACE] additionally force-enables the
     * SOFT subset of a freshly re-derived conflict set — never the hard-key
     * subset, which stays excluded from every bulk path by construction.
     */
    fun accept(
        songId: Long,
        batchId: String? = null,
        honorToggles: Boolean = true,
        applyMode: DiscogsApplyMode = DiscogsApplyMode.FILL_ONLY,
    ): kotlinx.coroutines.Job? {
        if (_rowStates.value[songId] == WriteVisibleState.InFlight) {
            Log.w(TAG, "accept: songId=$songId is already InFlight — refusing a concurrent second dispatch")
            return null
        }
        _rowStates.update { it + (songId to WriteVisibleState.InFlight) }
        return viewModelScope.launch {
            val outcome = performAccept(songId, batchId, honorToggles, applyMode)
            _rowStates.update { it + (songId to outcome) }
            // A batch folds its rows' results into one toast (see [fillAll]).
            if (batchId == null && outcome == WriteVisibleState.Applied) {
                _notices.tryEmit(EnrichmentReviewViewModel.TAGS_SAVED_MESSAGE)
            }
        }
    }

    /**
     * The lightweight scope feedback [fillAll] sets after every
     * dispatch, so a listener who taps [DiscogsReviewCopy.FILL_ALL_LABEL]
     * is told what actually happened (some multi-candidate rows may be
     * unpicked and therefore excluded, class KDoc on [fillAll]) rather than
     * silently believing every visible row was filled. `null` = no fill-all
     * has run yet, [dismissFillAllSummary] was called, or the batch that set
     * it has finished ([fillAll] clears it then) — the screen's own render guard.
     */
    private val _fillAllSummary = MutableStateFlow<String?>(null)
    val fillAllSummary: StateFlow<String?> = _fillAllSummary.asStateFlow()

    /** The batch id of the [fillAll] whose line [fillAllSummary] currently holds; main-thread only. */
    private var summaryBatchId: String? = null

    /** Clears [fillAllSummary] — the status line's own dismiss gesture. */
    fun dismissFillAllSummary() {
        _fillAllSummary.value = null
    }

    /**
     * Bulk "Fill all" — every [DiscogsReviewRow.Ready]
     * candidate that currently HAS a fillable field, sharing one fresh
     * [batchId] so [RevertOrchestrator][com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertBatch]
     * can undo the whole gesture as one unit.
     *
     * This ONE method (an optional [tier]
     * parameter, not a dedicated second entry point) is Discogs' own analog
     * of [EnrichmentReviewViewModel.acceptTier], not a verbatim shape-mirror
     * of it — AcoustID carries no equivalent of this method's own `tier ==
     * null` queue-wide sweep (`acceptTier` always takes a real tier); the
     * `tier == null || discogsConfidenceTier(...) == tier` filter below is
     * this function's own signature-overload behavior, layered onto the
     * base has-fillable filter.
     *
     * **Pick-aware.** A `candidates.size >
     * 1` row the listener has ALREADY PICKED (present in
     * [_selectedCandidateRank]) is INCLUDED: the filter calls
     * [requiresPick] with the row's own live pick, not the default
     * `selectedRank = null`, because [DiscogsReviewCopy.FILL_ALL_LABEL]'s own visibility guard
     * (`hasFillableRow` in [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewQueueScreen])
     * IS pick-aware, so a button that visibly offers to fill a row must not
     * then silently skip it. Only a row still genuinely UNPICKED is
     * excluded from the sweep (same [requiresPick] gate [acceptTier]
     * applies, evaluated with THIS row's own live pick) —
     * [performAccept]'s own unconditional re-check remains the backstop;
     * this filtering just means this method's own returned job list never
     * even dispatches for an unpicked row.
     *
     * **[tier]-scoped.** `null` (default) fills
     * every eligible row queue-wide. Non-null scopes the sweep to
     * ONLY that [DiscogsConfidenceTier]'s own Ready rows — mirrors
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.acceptTier]'s
     * own tier-scoped shape; the Route layer passes the queue screen's own
     * live `selectedConfidenceTier` through here.
     *
     * **The summary line is transient.** [fillAllSummary] is set when the batch dispatches and
     * cleared once every dispatched row has settled, unless a newer [fillAll] has replaced it or nothing was
     * dispatched (the line then stays, as it is the only account of why nothing ran).
     *
     * **[mode]** — the pinned row's own live [applyMode]. Eligibility reads
     * [DiscogsReviewCandidate.bulkDispatchFields] instead of the raw
     * [DiscogsReviewCandidate.fillableFields] check, so under
     * [DiscogsApplyMode.FILL_AND_REPLACE] a row whose ONLY actionable field
     * is a soft conflict (no independent fill) is correctly eligible too —
     * under fill-only it would be excluded. [accept]'s own `applyMode` fork (only consulted when
     * `honorToggles = false`, which every call here is) does the actual
     * per-song soft/hard partition fresh at dispatch time; this
     * eligibility filter is a render-time screening pass only, mirroring the
     * `fillableFields.isNotEmpty()` posture.
     */
    fun fillAll(tier: DiscogsConfidenceTier? = null, mode: DiscogsApplyMode = DiscogsApplyMode.FILL_ONLY): List<kotlinx.coroutines.Job> {
        val batchId = UUID.randomUUID().toString()
        val selectedRanks = _selectedCandidateRank.value
        // The dispatchable-then-tier filter order below is order-independent
        // (two pure, independent predicates over the SAME candidate — neither
        // depends on the other's outcome); it could run tier-then-dispatchable
        // and select the identical set. Ordered dispatchable-first only because
        // that condition is cheaper/more likely to short-circuit the common
        // case, not because either filter has a correctness dependency on
        // running before the other.
        val eligible = queueRows.value
            .filterIsInstance<DiscogsReviewRow.Ready>()
            .map { it.candidate }
            .filter { it.bulkDispatchFields(mode).isNotEmpty() }
            // Passes the `hasCandidates` arg every OTHER discogsConfidenceTier call
            // site carries, so a no-match row (candidates empty) classifies as
            // NO_MATCH rather than WEAK by relevance-0.0 coincidence. Currently
            // masked by the bulkDispatchFields filter above (a no-match row's
            // comparisons are always empty, so bulkDispatchFields is always empty
            // too); this keeps a future change that gave a no-match row dispatchable
            // fields from resurrecting the WEAK misclassification here.
            .filter { tier == null || discogsConfidenceTier(it.relevance, it.isExactMatch, it.hasCandidates) == tier }
        val dispatchable = eligible.filter { !requiresPick(it, selectedRanks[it.songId]) }
        val skippedNeedsPick = eligible.size - dispatchable.size
        _fillAllSummary.value = DiscogsReviewCopy.fillAllSummary(dispatchable.size, skippedNeedsPick, mode)
        summaryBatchId = batchId
        // The bulk sweep dispatches `honorToggles = false` always, never honoring
        // a per-song CONFLICT toggle a listener may have left ON in some row's
        // detail screen; [mode] is the ONLY lever that can add a conflict
        // overwrite to a bulk dispatch, and even then only the SOFT subset. This
        // keeps the manifest's own conflictSongTitles disclosure exactly true
        // for [DiscogsApplyMode.FILL_ONLY] ("these songs also carry a conflict
        // field" — a heads-up, NOT a claim the bulk fill will overwrite them)
        // while making it a genuine "will be overwritten" disclosure for
        // [DiscogsApplyMode.FILL_AND_REPLACE] (the Screen layer computes that
        // list off [DiscogsReviewCandidate.softConflictFields]).
        val dispatched = dispatchable.mapNotNull { row ->
            accept(row.songId, batchId, honorToggles = false, applyMode = mode)?.let { row.songId to it }
        }
        // One toast per batch: each row's own toast is suppressed (its batchId is non-null);
        // once every row has settled, count the rows that landed and emit the summary once.
        viewModelScope.launch {
            dispatched.map { it.second }.joinAll()
            val landed = dispatched.count { _rowStates.value[it.first] == WriteVisibleState.Applied }
            EnrichmentReviewViewModel.batchSavedToast(landed, kept = 0)?.let { _notices.tryEmit(it) }
            // The batch is done: clear its summary line, but never a newer batch's, and keep it when nothing was dispatched.
            if (dispatched.isNotEmpty() && summaryBatchId == batchId) _fillAllSummary.value = null
        }
        return dispatched.map { it.second }
    }

    /**
     * **Live-state guard, honored in full — see class KDoc.** Both
     * (a) the EFFECTIVE candidate (resolved via [selectedRankFor] against a
     * FRESH [DiscogsCandidateDao.findBySongId] read, never the render-time
     * [DiscogsReviewRow] snapshot) and (b) the fillable field set (re-derived
     * via [discogsBuildFieldComparisons] against that SAME fresh read, plus a
     * fresh [SongDao.findSongById]) are sourced live, INSIDE this coroutine.
     * The listener's TOGGLE INTENT ([_fieldAcceptState]) is then intersected
     * against that freshly-derived fillable set — never the other way
     * around, and never against a fillable set computed before this function
     * was entered (`fields` is a LOCAL derived from `fillableFields`, which
     * is itself derived from the fresh `comparisons` computed two lines
     * above it — there is no path from a stale set into the write).
     */
    private suspend fun performAccept(
        songId: Long,
        batchId: String?,
        honorToggles: Boolean,
        applyMode: DiscogsApplyMode = DiscogsApplyMode.FILL_ONLY,
    ): WriteVisibleState {
        val selectedRank = _selectedCandidateRank.value[songId]
        val song = songDao.findSongById(songId) ?: return WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
        val mimeType = song.mimeType ?: return WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
        val candidates = discogsCandidateDao.findBySongId(songId)
        if (candidates.isEmpty()) return WriteVisibleState.DoNotRetryFailure(NO_CANDIDATE_MESSAGE)

        // A multi-candidate row with no pick is a GUARDED NO-OP, never a silent
        // default-pick write. Idle (not a failure) — mirrors
        // EnrichmentReviewViewModel.performAccept's own requiresPick
        // early-return exactly.
        if (candidates.size > 1 && selectedRank == null) {
            Log.w(TAG, "performAccept: BLOCKED songId=$songId — ${candidates.size} candidates, no selectedRank")
            return WriteVisibleState.Idle
        }
        val effective = discogsSelectedCandidate(candidates, selectedRank)
            ?: return WriteVisibleState.DoNotRetryFailure(NO_CANDIDATE_MESSAGE)

        // Fresh comparisons and a fresh actionable set, computed from THIS
        // dispatch's own live reads only.
        val comparisons = discogsBuildFieldComparisons(song, effective)
        val fillableFields = comparisons.filter { it.isFillable }.mapTo(mutableSetOf()) { it.field }
        // The actionable set is fillable ∪ conflict, the SAME shape
        // DiscogsReviewCandidate.actionableFields / defaultFieldAcceptState
        // (companion, below) use. The TOCTOU re-derive is satisfied by
        // construction — `comparisons` above is built against
        // THIS dispatch's own fresh `song`/`effective` reads, so a conflict
        // classification here can never be stale.
        val conflictFields = comparisons.filter { it.isConflict }.mapTo(mutableSetOf()) { it.field }
        val actionableFieldsNow = fillableFields + conflictFields

        // The fill-only default is FORKED fillable-on/conflict-off
        // (`it in fillableFields`), exactly as EnrichmentReviewViewModel's own
        // FILL-on/CONFLICT-off default is; an untouched conflict field can
        // never land in `fields` below.
        val defaults = actionableFieldsNow.associateWith { it in fillableFields }
        // honorToggles forks the two dispatch grammars (accept's own KDoc):
        //  - honorToggles: the listener's persisted per-field toggle INTENT
        //    ([_fieldAcceptState]) is read fresh here (a StateFlow.value read
        //    INSIDE the dispatch coroutine, not a value captured before this
        //    function was entered) and merged over the fill-only default —
        //    the detail screen's explicit consent path, the ONLY one that can
        //    dispatch a CONFLICT overwrite.
        //  - !honorToggles: the persisted map is IGNORED and the fill-only
        //    default stands alone — the queue quick-accept / bulk sweep can
        //    never inherit a conflict toggle a detail visit left ON.
        // Either way the resolved map is intersected against the
        // freshly-derived actionable set above, never the reverse.
        //
        // When `!honorToggles` AND [applyMode] is
        // [DiscogsApplyMode.FILL_AND_REPLACE] (the pinned row's own bulk
        // Fill & Replace), the fill-only default is widened by force-enabling
        // the SOFT subset of [conflictFields] — re-derived FRESH from this
        // dispatch's own `comparisons` two lines above, never trusted from a
        // render-time candidate. The hard-key subset is EXCLUDED
        // by construction (`.filterNot { it.isHardKey }`) — a
        // "partition, don't exclude-all" split: a blanket "exclude every
        // conflict field from bulk" would also drop this soft one, making
        // Fill & Replace do nothing beyond plain Fill.
        // [DiscogsFieldComparison.outcome] itself is never touched (sealed) —
        // this only widens which ALREADY-CLASSIFIED conflict fields the toggle
        // map turns on.
        val toggled = if (honorToggles) {
            val touched = _fieldAcceptState.value[songId]
            if (touched == null) defaults else defaults + touched
        } else if (applyMode == DiscogsApplyMode.FILL_AND_REPLACE) {
            // The hard-key EXCLUSION rule comes from the SAME
            // Set<EnrichmentField>.softOnly() extension
            // DiscogsReviewCandidate.softConflictFields calls, rather than
            // an independently re-typed `filterNot { it.isHardKey }`. The
            // INPUT is still this dispatch's own fresh `conflictFields`
            // (two lines above) — only the rule is shared,
            // never a render-time set.
            val softConflictFieldsNow = conflictFields.softOnly()
            defaults + softConflictFieldsNow.associateWith { true }
        } else {
            defaults
        }
        val fields = actionableFieldsNow.filter { toggled[it] == true }.toSet()
        if (fields.isEmpty()) {
            // Nothing left to fill or nothing
            // toggled on — Idle, not a failure, nothing was attempted.
            return WriteVisibleState.Idle
        }

        val parentDocumentUri = parentDocumentUriFor(songId)
            ?: return WriteVisibleState.RetryableFailure(RETRY_MESSAGE)

        // Refuse before any further work when the folder was granted for
        // reading only (the same shared check the AcoustID sibling runs).
        SharedApplyDispatch.checkWriteGrant(hasWritableTreeGrant, parentDocumentUri, TAG)?.let { return it }

        // Shared dispatch spine: this derivation is
        // SharedApplyDispatch.deriveDocumentUri,
        // reused verbatim by both arms (see that function's own KDoc).
        val documentUri = SharedApplyDispatch.deriveDocumentUri(
            songUri = song.uri,
            parentDocId = song.parentDocId,
            fileName = song.fileName,
            parentDocumentUri = parentDocumentUri,
            songId = songId,
            logTag = TAG,
        ) ?: return WriteVisibleState.RetryableFailure(RETRY_MESSAGE)

        // Checked before ANY further work for this dispatch begins, same
        // placement as the AcoustID sibling's own guard (immediately after
        // document-URI derivation, before the destructive write dispatch). See
        // [SharedApplyDispatch.checkNotActivelyPlaying]'s own KDoc for the
        // fail-open rationale and [activePlaybackSongId]'s own KDoc above
        // for this arm's wiring. NOTE songId here is the bare caller-supplied
        // key this method receives (not re-derived), exactly equivalent to
        // the AcoustID sibling's `candidate.songId` comparison.
        SharedApplyDispatch.checkNotActivelyPlaying(activePlaybackSongId, songId, TAG)?.let { return it }

        val fetchedByField: Map<EnrichmentField, String> = comparisons
            .filter { it.field in fields }
            .associate { it.field to (it.fetchedValue ?: "") }

        val donorBlob = applyEncoder.encode(mimeType, fetchedByField, art = null)
            ?: return WriteVisibleState.DoNotRetryFailure(ENCODER_UNAVAILABLE_MESSAGE)

        // Merge onto the row's EXISTING applied JSON (union, this dispatch
        // wins on collision) — the SAME shared EnrichmentEntity row an
        // AcoustID accept may already have touched.
        val existingRow = enrichmentDao.findBySongId(songId)
        val appliedFieldsJson = mergeAppliedJson(existingRow?.appliedFieldsJson, buildAppliedFieldsJson(fetchedByField))
        val appliedProvenanceJson = mergeAppliedJson(
            existingRow?.appliedProvenanceJson,
            buildAppliedProvenanceJson(fields, EnrichmentProvenance.FETCHED_DISCOGS),
        )

        val request = WriteBackRequest(
            songId = songId,
            documentUri = documentUri,
            parentDocumentUri = parentDocumentUri,
            displayName = song.fileName,
            mimeType = mimeType,
            compressionType = song.compressionType,
            intendedTagBlob = null,
            fieldMergeSpec = FieldMergeSpec(
                backupBlob = donorBlob,
                fieldCodes = FieldRevertCodes.codesOf(fields),
            ),
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
            bitDepth = song.bitDepth,
            sampleRate = song.sampleRate,
            fileSize = song.fileSize,
            canonicalLocation = song.canonicalLocation,
            fileName = song.fileName,
            appliedFieldsJson = appliedFieldsJson,
            appliedProvenanceJson = appliedProvenanceJson,
            // Threaded through from the caller
            // ([fillAll]'s shared id, or null for a per-song accept),
            // mirroring EnrichmentReviewViewModel.dispatchAccept's own
            // batchId plumbing.
            batchId = batchId,
            // This dispatch's own appliedFieldsJson/
            // appliedProvenanceJson above are already a pre-lock merge
            // (comment above); re-merge one more time inside the lock, onto
            // whatever's freshest there, so a near-simultaneous AcoustID
            // accept on the SAME song never gets silently erased from
            // bookkeeping by this dispatch's own wholesale write. See
            // WriteBackRequest.mergeAppliedJsonOntoCurrent's own KDoc.
            mergeAppliedJsonOntoCurrent = true,
        )

        val outcome = writeBackOrchestrator.writeBack(request)

        // The post-write art re-bake lives in
        // TagWriteBackOrchestrator.writeBack's own tail, so it covers every
        // writeBack() caller. See that orchestrator's own artResolvePort KDoc.

        return classifyWriteOutcome(outcome)
    }

    /**
     * Delegates to the shared
     * [SharedApplyDispatch.classifyWriteOutcome] extraction (this arm's
     * own mapping is byte-identical to
     * [EnrichmentReviewViewModel.classifyWriteOutcome]'s TYPE mapping;
     * only the message constants differ, passed here), rather than
     * hand-maintaining a second copy of the same outcome taxonomy.
     */
    private fun classifyWriteOutcome(outcome: WriteBackOutcome): WriteVisibleState =
        SharedApplyDispatch.classifyWriteOutcome(
            outcome = outcome,
            retryMessage = RETRY_MESSAGE,
            noRetryMessage = NO_RETRY_MESSAGE,
            changedUnverifiedMessage = CHANGED_UNVERIFIED_MESSAGE,
        )

    companion object {
        /**
         * Mirrors [EnrichmentReviewViewModel.requiresPick]'s
         * own predicate, trimmed to Discogs' single gate (no
         * hard-key-conflict axis to also guard on).
         */
        fun requiresPick(candidate: DiscogsReviewCandidate, selectedRank: Int? = null): Boolean =
            SharedApplyDispatch.requiresPick(candidate.candidates.size, selectedRank)

        /**
         * FORKED fillable-on/conflict-off, mirroring
         * [EnrichmentReviewViewModel.defaultFieldAcceptState]'s own FILL-on/
         * CONFLICT-off split exactly (that function's own class KDoc). A
         * CONFLICT field defaults OFF; a FILL field defaults ON — the SAME
         * `(fills + conflicts).associateWith { field -> field in fills }`
         * shape the AcoustID sibling uses (minus ART's own extra always-OFF
         * carve-out, which has no Discogs analog — Discogs carries no
         * cover-art leg at all, class KDoc on [DiscogsReviewCandidate]).
         */
        fun defaultFieldAcceptState(candidate: DiscogsReviewCandidate): Map<EnrichmentField, Boolean> =
            candidate.actionableFields.associateWith { it in candidate.fillableFields }

        private const val TAG = "DiscogsReviewViewModel"
        private const val SONG_MISSING_MESSAGE = "This song is no longer in your library."
        private const val NO_CANDIDATE_MESSAGE = "No Discogs match found for this song anymore."
        private const val RETRY_MESSAGE = "Couldn't reach the file. Try again."
        private const val NO_RETRY_MESSAGE = "The change couldn't be verified. The file was left untouched."
        private const val CHANGED_UNVERIFIED_MESSAGE = "The change was made but couldn't be fully verified."
        private const val ENCODER_UNAVAILABLE_MESSAGE = "Couldn't prepare the update. Try again."
    }
}
