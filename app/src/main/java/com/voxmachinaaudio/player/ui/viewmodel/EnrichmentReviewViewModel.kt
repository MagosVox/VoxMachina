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

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge
import com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchAdmission
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.data.enrichment.network.ArtDownloadResult
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtArchiveClient
import com.voxmachinaaudio.player.data.enrichment.network.CoverArtResult
import com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository
import com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode
import com.voxmachinaaudio.player.data.enrichment.review.ReviewQueueRow
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson
import com.voxmachinaaudio.player.data.enrichment.review.buildAppliedProvenanceJson
import com.voxmachinaaudio.player.data.enrichment.review.defaultReviewSortCollator
import com.voxmachinaaudio.player.data.enrichment.review.isArtOffered
import com.voxmachinaaudio.player.data.enrichment.review.mergeAppliedJson
import com.voxmachinaaudio.player.data.enrichment.review.selectedCandidate
import com.voxmachinaaudio.player.data.enrichment.review.sortReviewQueueRows
import com.voxmachinaaudio.player.data.enrichment.review.withCandidateSelection
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOutcome
import com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector
import com.voxmachinaaudio.player.data.enrichment.writeback.ExistingSidecar
import com.voxmachinaaudio.player.data.enrichment.writeback.FieldMergeSpec
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtLocator
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarRevertOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch
import com.voxmachinaaudio.player.data.enrichment.writeback.SidecarWriteOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest
import com.voxmachinaaudio.player.ui.screens.enrichment.parseAppliedFields
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/**
 * ViewModel for the enrichment Review UI.
 *
 * **First production caller of [TagWriteBackOrchestrator], [RevertOrchestrator],
 * and [FieldRevertOrchestrator]**, constructed with real ports by
 * `MainActivity`'s ViewModel factory:
 *  1. **Egress admission, not UI reachability.** [activation] (the consent flag,
 *     `EnrichmentPreferenceStore.egressConsentEnabled`) does NOT hide the queue
 *     in the caller's screen composition: the review queue and its entry row are
 *     always reachable. [activation] gates ONLY the accept-time network egress
 *     (`EnrichmentFetchAdmission.isFetchAdmitted`, see [performAccept]);
 *     rendering already-fetched local rows is not a network action and needs no
 *     gate.
 *  2. **Fail-closed pipeline.** [EnrichmentApplyEncoder.Real] is functional for
 *     TEXT fields (native `SynthesizeDonorBlob` primitive; see that interface's
 *     KDoc for the still-carried ART exception),
 *     [com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real]
 *     is functional (FFmpeg demux-payload-checksum hook,
 *     `ffmpeg_payload_witness.cpp`), and
 *     [com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort.Real]
 *     is wired with a real caller, so real successful writes land through this
 *     ViewModel given consent and a non-ART field selection. The one remaining
 *     fail-closed seam is [EnrichmentApplyEncoder]'s ART exception: an ART-only
 *     accept still refuses before any dispatch (that class's KDoc).
 *
 * **`appliedFieldsJson` key contract.** Every accept dispatch emits keys via
 * [EnrichmentField.name] lowercased
 * ([com.voxmachinaaudio.player.data.enrichment.review.buildAppliedFieldsJson]),
 * the exact convention [FieldRevertOrchestrator]'s KDoc names as mandatory;
 * history/revert readback silently misses on any other shape.
 */
class EnrichmentReviewViewModel(
    private val repository: EnrichmentReviewRepository,
    private val enrichmentDao: EnrichmentDao,
    private val songDao: SongDao,
    private val writeBackOrchestrator: TagWriteBackOrchestrator,
    /** Retained but UNCALLED within this class: [revertWholeSong] routes
     *  exclusively through [fieldRevertOrchestrator] instead (see that method's
     *  KDoc). Kept in the constructor rather than removed to avoid rippling the
     *  signature change into `MainActivity`'s ViewModel factory and every test
     *  that constructs this class directly. It may be dropped (and
     *  [RevertOrchestrator] possibly retired, since
     *  [revertTrack][RevertOrchestrator.revertTrack] would then have zero
     *  production callers) once that ripple is reviewed. */
    private val revertOrchestrator: RevertOrchestrator,
    private val fieldRevertOrchestrator: FieldRevertOrchestrator,
    private val applyEncoder: EnrichmentApplyEncoder,
    /** Per-file ART carrier decision (embedded vs. sidecar); see
     *  [ArtCarrierDetector]'s class KDoc. */
    private val artCarrierDetector: ArtCarrierDetector,
    /** Full-resolution fetch at accept when no stored original exists: the same
     *  governed client used for locator resolution, reused here for its
     *  `downloadArt` byte-fetch (never the [EnrichmentField.ART] display cache). */
    private val coverArtArchiveClient: CoverArtArchiveClient,
    /** The sidecar art write leg (the SIDECAR carrier). */
    private val sidecarArtWritePort: SidecarArtWritePort,
    /** Existing-sidecar detection: resolves FILL vs. CONFLICT for
     *  [sidecarArtWritePort]. */
    private val sidecarArtLocator: SidecarArtLocator,
    /** The [RevertOrchestrator]/write-path file-locator-gap resolver, taken
     *  verbatim as a caller-supplied parameter — same shape every sealed
     *  orchestrator this ViewModel wraps already requires (class KDocs on
     *  [RevertOrchestrator] and [FieldRevertOrchestrator]: "no existing
     *  mechanism in this codebase persists [the parent document URI]
     *  per-song"). Resolving it for real is Route-layer SAF-tree scope, out
     *  of this ViewModel's own concern. */
    private val parentDocumentUriFor: suspend (Long) -> Uri?,
    /** Whether the tree inside a resolved parent document URI is held with WRITE
     *  permission in the live persisted grants. Consulted before any accept or
     *  revert dispatch ([SharedApplyDispatch.checkWriteGrant]). */
    private val hasWritableTreeGrant: suspend (Uri) -> Boolean,
    /** Egress-admission flag: `EnrichmentPreferenceStore.egressConsentEnabled`.
     *  The Route layer supplies the live flag; [performAccept] reads it at
     *  dispatch time to admit or refuse network egress. It does not gate queue
     *  reachability (the review queue and its entry row are always reachable;
     *  see class KDoc). */
    val activation: StateFlow<Boolean>,
    /**
     * Data-safety guard: returns the `songId` of whatever track playback is
     * CURRENTLY decoding, or `null` if nothing is playing or that state genuinely
     * could not be determined. [performAccept] consults this immediately before
     * dispatching a destructive write for a song (see that method's
     * "playback-active deferral" note): a file that is currently being played is
     * never swapped.
     *
     * **Deliberately a plain lambda over `.value`, not a [StateFlow] itself.**
     * This ViewModel needs a POINT-IN-TIME read at dispatch time, never a
     * collected stream; this mirrors [clock]'s "just call it" shape immediately
     * below. The Route layer supplies `{ playbackViewModel.currentSong.value?.id }`
     * (that ViewModel's `currentSong: StateFlow<Song?>`, derived from
     * `queueSnapshot?.currentTrack?.id`, the same identity the playback engine
     * is actively decoding).
     *
     * **Fail-open: defer ONLY on a POSITIVE match, never on missing/unknown
     * state.** The default `{ null }` (every existing test, and any caller that
     * never wires playback state) means "nothing is confirmed playing";
     * [performAccept] proceeds normally. This is NOT the claim that "playback is
     * definitely idle": if playback state is unavailable, defer only when the same
     * file can be positively confirmed, and do not block all writes on missing
     * state. Blocking every write pending a playback subsystem that has not bound
     * yet would be a worse regression than the narrow same-file race this closes.
     */
    private val activePlaybackSongId: () -> Long? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    /** The fetch pass's local art cache: [fetchFullResArt] reads the stored
     *  original of the candidate's own release from it before asking the archive.
     *  The default stores and reads nothing. */
    private val artCache: EnrichmentArtCache = object : EnrichmentArtCache {
        override suspend fun store(key: String, bytes: ByteArray): String? = null
        override fun pathFor(key: String): String? = null
    },
) : ViewModel() {

    /** Every row the review queue renders — [ReviewQueueRow.Ready] (terminal,
     *  classified) or [ReviewQueueRow.Resolving] (mid-pipeline skeleton). */
    val queueRows: StateFlow<List<ReviewQueueRow>> = repository.observeQueueRows()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _sortMode = MutableStateFlow(MetadataSortMode.TITLE)

    /** The review queue's current in-memory sort mode. Screen-hoisted rather than
     *  Compose-`remember`-local (unlike `ManageDuplicatesScreen`'s screen-local
     *  `sortMode`) so it survives navigation to the two-pane detail pane and
     *  back, matching [selectedSongId]'s hoisting rationale. */
    val sortMode: StateFlow<MetadataSortMode> = _sortMode.asStateFlow()

    /** Sets [sortMode]. Idempotent (re-setting the current mode is a no-op
     *  observable-wise — [combine] below only re-emits on an actual change,
     *  same posture [selectSong] documents for [selectedSongId]). */
    fun setSortMode(mode: MetadataSortMode) {
        _sortMode.value = mode
    }

    // A single cached collator, not a fresh one per [sortReviewQueueRows]
    // call — `java.text.Collator.getInstance` is the expensive part of
    // that construction (locale data load); this ViewModel outlives every
    // sort-mode change and every `queueRows` emission, so building it once
    // here is strictly cheaper than `ManageDuplicatesScreen`'s own
    // Compose-`remember`-scoped equivalent without changing behavior.
    private val reviewSortCollator = defaultReviewSortCollator()

    /** [queueRows], sorted per [sortMode]. Recomputes on either upstream
     *  changing (a fresh queue emission, or a sort-mode flip); see
     *  [sortReviewQueueRows]'s KDoc for the in-memory scale argument and its
     *  sibling benchmark test for the measured whole-library shape. */
    val sortedQueueRows: StateFlow<List<ReviewQueueRow>> = combine(queueRows, sortMode) { rows, mode ->
        sortReviewQueueRows(rows, mode, reviewSortCollator)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Applied-history stream (`Recent Updates`). */
    val appliedHistory: StateFlow<List<EnrichmentEntity>> = enrichmentDao.appliedHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _rowStates = MutableStateFlow<Map<Long, WriteVisibleState>>(emptyMap())
    /** Per-song visible write-outcome state. Absent key =
     *  [WriteVisibleState.Idle] (never attempted). */
    val rowStates: StateFlow<Map<Long, WriteVisibleState>> = _rowStates.asStateFlow()

    private val _notices = MutableSharedFlow<String>(replay = 0, extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** One-shot toast lines for the Activity root to show when an accept's tags landed. A single
     *  accept emits [TAGS_SAVED_MESSAGE], or [TAGS_SAVED_COVER_KEPT_MESSAGE] when the cover did
     *  not land ([WriteVisibleState.AppliedWithNote]), or [COVER_SAVED_MESSAGE] when only a folder
     *  cover image was replaced; a batch emits one summary line ([batchSavedToast]). */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    /** Song ids (as dispatched) whose latest accept landed tag text. A cover-only accept that
     *  replaced a folder sidecar is [WriteVisibleState.Applied] without being in this set.
     *  Updated atomically, like [_rowStates]. */
    private val tagsLandedSongIds = MutableStateFlow<Set<Long>>(emptySet())

    /** The revert a song last attempted, when it failed retryably: [fields] null is a whole-song
     *  revert, otherwise exactly that field set. Set when [revertWholeSong] or [revertFields] lands
     *  [WriteVisibleState.RetryableFailure]; cleared when the song's next dispatch (revert or accept)
     *  starts. Updated atomically, like [_rowStates]. */
    private data class FailedRevert(val fields: Set<EnrichmentField>?)

    private val failedReverts = MutableStateFlow<Map<Long, FailedRevert>>(emptyMap())

    /** Songs whose latest revert failed retryably and can be re-issued with [retryRevert]. */
    val retryableRevertSongIds: StateFlow<Set<Long>> = failedReverts
        .map { it.keys }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _fieldAcceptState = MutableStateFlow<Map<Long, Map<EnrichmentField, Boolean>>>(emptyMap())
    /** Per-song, per-field accept-toggle state (the
     *  [VoxCheckbox][com.voxmachinaaudio.player.ui.components.VoxCheckbox]
     *  state). A song absent from this map has never been touched by the user;
     *  [fieldAcceptStateFor] resolves the DEFAULT lazily rather than pre-seeding
     *  every candidate eagerly: ordinarily FILL on, CONFLICT off, **except when
     *  the candidate itself carries an unresolved hard-key conflict
     *  (`verdict.conflicts.isNotEmpty()`), in which case EVERY field defaults
     *  off, FILL included** (the identity-suspect gate; see
     *  [defaultFieldAcceptState]'s KDoc for the full rationale). */
    val fieldAcceptState: StateFlow<Map<Long, Map<EnrichmentField, Boolean>>> = _fieldAcceptState.asStateFlow()

    private val _selectedSongId = MutableStateFlow<Long?>(null)
    /** The song currently open in the tablet-landscape two-pane detail pane.
     *  Hoisted HERE (not into Compose `rememberSaveable` inside the pane host) so
     *  it survives navigation between the queue and the pushed detail destination
     *  AND an orientation change: the Activity is not recreated on rotation
     *  (`configChanges`), and this Activity-scoped VM outlives every composition,
     *  so it is the single source of truth the narrow push-nav path writes through
     *  to (on tap) and the wide two-pane path reads. A portrait push-nav detail,
     *  rotated to a two-pane-qualifying width, bounces back to the queue host
     *  which reads this and renders the same song in the right pane, rather than
     *  dropping the selection.
     *
     *  **Two consumers, both TWO-PANE-only:** (1) the right pane renders the
     *  detail for this song; (2) the left queue's matching row carries a
     *  selected-state highlight. The narrow/single-pane path WRITES this (on
     *  tap, for rotation-adopt) but does NOT pass it back as the row-highlight
     *  source (no detail pane to correlate with; the pane host passes `null`
     *  there), so a lone portrait list is never tinted. `null` = nothing
     *  selected (right pane shows its placeholder). */
    val selectedSongId: StateFlow<Long?> = _selectedSongId.asStateFlow()

    /** Set (or clear, with `null`) the two-pane detail selection. Idempotent. */
    fun selectSong(songId: Long?) {
        _selectedSongId.value = songId
    }

    private val _selectedCandidateRank = MutableStateFlow<Map<Long, Int>>(emptyMap())

    /**
     * The picker's own state spine: song id -> the
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity.rank]
     * the listener picked in [com.voxmachinaaudio.player.ui.components.EnrichmentEditionPicker].
     * Absent key = no pick yet; [requiresPick] reads that as `true` for any
     * `candidateCount > 1` row, which keeps a multi-candidate row unwritable until
     * a real pick exists. Never cleared on accept: a successfully-accepted row's
     * pick staying resident is harmless (the row is not re-editable post-accept in
     * this screen), and clearing would only complicate [retry]'s re-read below for
     * no safety benefit.
     */
    val selectedCandidateRank: StateFlow<Map<Long, Int>> = _selectedCandidateRank.asStateFlow()

    /** Records [songId]'s picked [rank] — the picker's sole mutator of
     *  [selectedCandidateRank]. Every accept call site (queue quick-accept,
     *  detail Accept, [retry]) reads this map at DISPATCH time so a listener
     *  who changes their pick between opening detail and tapping Accept gets
     *  the pick they last made, not a stale one captured earlier. */
    fun setSelectedCandidate(songId: Long, rank: Int) {
        _selectedCandidateRank.update { it + (songId to rank) }
    }

    /** Resolves [songId]'s current field-accept toggle map, defaulting any
     *  untouched field per [defaultFieldAcceptState]. Pure read — never
     *  mutates [fieldAcceptState] itself (mutation only happens on an
     *  explicit [toggleField] call, so an unopened detail screen's song
     *  stays absent from the map, per class KDoc). */
    fun fieldAcceptStateFor(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> {
        val touched = _fieldAcceptState.value[candidate.songId]
        val defaults = defaultFieldAcceptState(candidate)
        return if (touched == null) defaults else defaults + touched
    }

    /**
     * Flips one field's accept toggle for [candidate]'s song; the sole mutator of
     * [fieldAcceptState].
     *
     * **[selectedRank]-aware, mirroring the detail screen's own display.**
     * Resolves the CURRENT toggle state off the EFFECTIVE (picked) candidate
     * ([EnrichmentCandidate.withCandidateSelection]) rather than the raw rank-0
     * [candidate], the same [selectedRank] the detail screen threads into
     * [EnrichmentVerdictDetailScreen][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen]'s
     * `effectiveCandidate` derivation. `null` (single-candidate rows) preserves
     * the rank-0 reading ([withCandidateSelection]'s no-op contract).
     */
    fun toggleField(candidate: EnrichmentCandidate, field: EnrichmentField, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val current = fieldAcceptStateFor(effective)
        val next = current + (field to !(current[field] ?: false))
        _fieldAcceptState.update { it + (candidate.songId to next) }
    }

    /**
     * "Accept selected" and "Accept all" (the footer actions) are the SAME call:
     * both dispatch exactly the fields CURRENTLY toggled on for this song,
     * restricted to [actionableFields]. There is no separate "force every
     * actionable field on" code path; "Accept all" must NEVER force-enable a
     * CONFLICT toggle the user left off, and the only way to guarantee that by
     * construction (not by a second, easy-to-drift check) is for both buttons to
     * funnel through this one method. [batchId] is null for a per-song accept
     * (single-track); bulk tier/scope accepts pass a shared batch id via
     * [acceptTier].
     *
     * **[selectedRank] (pick gate).** When [candidate] carries more than one
     * surviving release ([EnrichmentCandidate.verdict]`.candidateCount > 1`) and
     * [selectedRank] is `null` (no per-candidate pick; the picker is the only
     * lawful source of one), this is a **guarded no-op**: it returns `null`
     * immediately, the same shape an empty [fields] set returns below, never a
     * silent rank-0 write. See [requiresPick].
     *
     * **The field-SET is sourced from the EFFECTIVE (picked) candidate, not the
     * raw rank-0 [candidate].** [performAccept] re-sources field VALUES from the
     * picked candidate and the detail screen displays it via
     * [withCandidateSelection], so the field set must come from the same row: if
     * per-field classification diverges across editions (e.g. a field is MATCH
     * under rank-0 but FILL under the picked rank), reading rank 0 would write a
     * DIFFERENT field-set than the one the user saw and toggled, dropping a field
     * the user checked (under-write) or smuggling in a stale FILL default-on field
     * the picked edition shows no control for, up to a `null ?: ""`
     * blank-overwrite of a genuine existing tag (silence never overwrites). Both
     * [actionableFields] and the toggle-state lookup read [effective]
     * ([EnrichmentCandidate.withCandidateSelection]); a `null` [selectedRank]
     * (single-candidate rows) is a no-op there.
     */
    fun acceptToggledFields(candidate: EnrichmentCandidate, batchId: String? = null, selectedRank: Int? = null): kotlinx.coroutines.Job? {
        if (requiresPick(candidate, selectedRank)) return null
        val effective = candidate.withCandidateSelection(selectedRank)
        val toggled = fieldAcceptStateFor(effective)
        val fields = actionableFields(effective).filter { toggled[it] == true }.toSet()
        if (fields.isEmpty()) return null
        return dispatchAccept(candidate, fields, batchId, selectedRank)
    }

    /**
     * "Keep everything as-is": declines every field. No orchestrator dispatch and
     * no tag/file write (there is nothing to write to the file), but it DOES
     * write the DB-local reviewed marker, per the reviewed-marker paragraph below.
     *
     * **[selectedRank]: the field set is sourced from the effective candidate**,
     * as in [acceptToggledFields]/[singleVerdictAccept]. Reading the raw rank-0
     * [candidate] would decline the WRONG field set after a repick (e.g. leaving
     * a toggle stale/on that the picked edition doesn't offer a control for).
     * `null` (single-candidate rows) is a no-op there
     * ([EnrichmentCandidate.withCandidateSelection]'s no-op contract).
     *
     * **Stamps [reviewedAtMs][com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.reviewedAtMs]
     * IMMEDIATELY, no dispatch gate.** "Retain Current" IS the terminal "I'm
     * done, keep mine" gesture and there is nothing to write to the file first,
     * so the queue-leave stamp fires unconditionally rather than gated on a
     * [WriteVisibleState.Applied] outcome the way [dispatchAccept]'s stamp is.
     * The row leaves the queue.
     */
    fun keepAsIs(candidate: EnrichmentCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val allOff = actionableFields(effective).associateWith { false }
        _fieldAcceptState.update { it + (candidate.songId to allOff) }
        viewModelScope.launch { repository.markReviewed(candidate.songId, clock()) }
    }

    /**
     * "Select all" for the detail screen's field-toggle map. The exact inverse of
     * [keepAsIs] immediately above: same [withCandidateSelection]-keyed effective
     * candidate, same [actionableFields] set (fills ∪ conflicts ∪ ART-when-offered;
     * arming conflict overwrites too is deliberate "select everything" behavior,
     * and conflict fields stay individually badged in the detail screen while the
     * apply-side manifest guard already protects the write), `true` in place of
     * `false`. **Deliberately does NOT stamp `reviewedAtMs`**: unlike [keepAsIs]
     * (a terminal "I'm done, keep mine" gesture), "select all" only arms the
     * toggle map; the listener still taps Accept to dispatch. It adds no
     * dispatch/write path (`_fieldAcceptState.update` only).
     */
    fun selectAll(candidate: EnrichmentCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val allOn = actionableFields(effective).associateWith { true }
        _fieldAcceptState.update { it + (candidate.songId to allOn) }
    }

    /**
     * "Clear all" for the detail screen's field-toggle map. The exact inverse of
     * [selectAll] immediately above, and structurally [keepAsIs]'s body MINUS the
     * `markReviewed` call: it is PURELY local state (no dispatch, no DB write),
     * and must NOT be wired to [keepAsIs], which also stamps `reviewedAtMs` and
     * drops the song from the review queue
     * (`EnrichmentReviewRepository.markReviewed`'s contract). A listener reading
     * "Clear all" as a local checkbox reset must not get a silent queue
     * eviction. The bottom "Retain Current" footer action calls [keepAsIs]; that
     * IS the terminal "I'm done, keep mine" gesture, while this method only
     * resets the toggle map.
     */
    fun clearAll(candidate: EnrichmentCandidate, selectedRank: Int? = null) {
        val effective = candidate.withCandidateSelection(selectedRank)
        val allOff = actionableFields(effective).associateWith { false }
        _fieldAcceptState.update { it + (candidate.songId to allOff) }
    }

    /**
     * Queue-row "single-verdict-accept": accepts a song's whole verdict WITHOUT
     * the user having opened the detail first, using the DEFAULT toggle state
     * (FILL on, CONFLICT off) rather than whatever (possibly untouched)
     * [fieldAcceptState] holds.
     *
     * **[selectedRank]:** the same guarded no-op as [acceptToggledFields]: `null`
     * on a `candidateCount > 1` row with no pick, never a silent rank-0 write.
     * See [requiresPick].
     *
     * The field-SET is sourced from the EFFECTIVE (picked) candidate, as in
     * [acceptToggledFields]: `actionableFields`/`defaultFieldAcceptState` read
     * [effective] ([EnrichmentCandidate.withCandidateSelection]), never the raw
     * rank-0 [candidate].
     */
    fun singleVerdictAccept(candidate: EnrichmentCandidate, selectedRank: Int? = null): kotlinx.coroutines.Job? {
        if (requiresPick(candidate, selectedRank)) return null
        val effective = candidate.withCandidateSelection(selectedRank)
        val fields = actionableFields(effective).filter { defaultFieldAcceptState(effective)[it] == true }.toSet()
        if (fields.isEmpty()) return null
        return dispatchAccept(candidate, fields, batchId = null, selectedRank)
    }

    /**
     * Bulk tier accept: every [ReviewQueueRow.Ready] candidate currently at
     * [tier] is accepted using ITS OWN current toggle state (never forced),
     * sharing one fresh [batchId] so [RevertOrchestrator.revertBatch] can undo the
     * whole gesture as one unit.
     *
     * **`candidateCount > 1` rows are EXCLUDED from this tier sweep.** A bulk tier
     * accept has no per-candidate pick to offer, so [requiresPick] filters those
     * rows out BEFORE this method attempts them ([acceptToggledFields]'s own
     * guarded no-op would also catch a survivor, but filtering here means the
     * returned job list never even dispatches one). **The REST of the tier is NOT
     * blocked**: [tier] == [EnrichmentVerdictTier.CONTESTED] still dispatches
     * every SINGLE-candidate hard-key-conflict row at that tier (those remain
     * user-resolvable via their own field toggles); only the multi-candidate
     * subset is held back, pending the picker.
     *
     * **One summary toast per batch.** Each row's dispatch suppresses its own toast (its
     * `batchId` is non-null). One extra coroutine joins the dispatched rows, then reads each
     * row's final entry in `rowStates`, under the id the row was dispatched under. It counts the
     * rows whose tags landed and the rows that landed [WriteVisibleState.AppliedWithNote], and
     * emits [batchSavedToast]'s line once if any row's tags landed. A row that threw or was
     * cancelled stays [WriteVisibleState.InFlight], so it counts toward neither figure, and its
     * exception propagates as for any single accept.
     * A row that only replaced a folder cover image (no tag text written) stays out of the tag
     * count. When no row's tags landed and such rows did, the batch emits [coversSavedToast]'s
     * line instead; when any row's tags landed, [batchSavedToast]'s line stands alone.
     */
    fun acceptTier(tier: EnrichmentVerdictTier): List<kotlinx.coroutines.Job> {
        val batchId = UUID.randomUUID().toString()
        val dispatched = queueRows.value
            .filterIsInstance<ReviewQueueRow.Ready>()
            .map { it.candidate }
            .filter { it.verdict.tier == tier }
            .filter { !requiresPick(it) }
            .mapNotNull { row -> acceptToggledFields(row, batchId)?.let { row.songId to it } }
        viewModelScope.launch {
            dispatched.map { it.second }.joinAll()
            val states = dispatched
                .filter { it.first in tagsLandedSongIds.value }
                .mapNotNull { _rowStates.value[it.first] }
            val kept = states.count { it is WriteVisibleState.AppliedWithNote }
            val total = kept + states.count { it == WriteVisibleState.Applied }
            val coverOnly = dispatched.count {
                it.first !in tagsLandedSongIds.value && _rowStates.value[it.first] == WriteVisibleState.Applied
            }
            (batchSavedToast(total, kept) ?: coversSavedToast(coverOnly))?.let { _notices.tryEmit(it) }
        }
        return dispatched.map { it.second }
    }

    /**
     * Returns the launched [kotlinx.coroutines.Job], or `null` if [candidate]'s
     * songId is ALREADY [WriteVisibleState.InFlight] (see the single-flight guard
     * below). Normal UI callers ignore a non-null return (fire-and-forget,
     * `rowStates` is the observable outcome channel); tests `.join()` it to await
     * completion past any real background dispatch (e.g. Room's own query
     * executor, which is NOT [viewModelScope]'s dispatcher, so a bare
     * `Dispatchers.setMain` swap does not make Room's suspend DAO calls
     * synchronous).
     *
     * **Single-flight guard.** [ArtCarrierDetector.detect] (in [performAccept])
     * captures a file's embedded-vs-sidecar carrier decision OUTSIDE
     * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock];
     * [TagWriteBackOrchestrator.writeBack] re-captures the same document INSIDE
     * that lock moments later. A genuinely concurrent SECOND accept dispatch for
     * the SAME `songId` landing in that gap could make the carrier decision stale
     * by the time the write lands ([ArtCarrierDetector]'s "TOCTOU window" KDoc
     * section names the caller-side single-flight guard as the remedy). The
     * per-song [WriteVisibleState.InFlight] marking in [rowStates] must therefore
     * be CHECKED, not just set: otherwise a second dispatch for the same songId
     * would silently overwrite the marker and launch a second concurrent
     * [performAccept] coroutine. The check runs SYNCHRONOUSLY, on the same
     * (Main/UI) thread every caller of this non-`suspend` function runs on, with
     * no suspension point between the read and the [WriteVisibleState.InFlight]
     * write immediately below, so no interleaving second call can observe a stale
     * "not in flight" read. This ViewModel needs only an in-process guarantee, not
     * a cross-process/durable one. Nesting
     * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock]
     * around this dispatch would deadlock: that lock is NOT reentrant for the same
     * key ([TagWriteBackOrchestrator]'s `writeBack` immediately re-acquires it),
     * so this stays a lightweight, ViewModel-owned single-flight check.
     *
     * **Stamps [reviewedAtMs][com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.reviewedAtMs]
     * once [performAccept] lands [WriteVisibleState.Applied] or [WriteVisibleState.AppliedWithNote],
     * at the song row's id after the write ([AcceptResult.songRowId]), which a re-key may have
     * changed.** A single accept (`batchId == null`) also emits on [notices]:
     * [TAGS_SAVED_MESSAGE] for [WriteVisibleState.Applied] with tags landed,
     * [COVER_SAVED_MESSAGE] for [WriteVisibleState.Applied] with no tag text written (a folder
     * cover replaced), the note's message for [WriteVisibleState.AppliedWithNote]; a batch row does not (see [acceptTier]). This is the one
     * call site every accept dispatch funnels through
     * ([acceptToggledFields]/[singleVerdictAccept]/[acceptTier], the latter once
     * per dispatched row via its own per-row [acceptToggledFields] call), so
     * stamping here covers all three without duplicating the write at each
     * caller. It is gated on those two states specifically (never `RetryableFailure`/
     * `DoNotRetryFailure`/`Idle`): a failed or refused dispatch leaves nothing
     * "resolved," and the row must stay visible so the listener can retry.
     */
    private fun dispatchAccept(candidate: EnrichmentCandidate, fields: Set<EnrichmentField>, batchId: String?, selectedRank: Int? = null): kotlinx.coroutines.Job? {
        if (_rowStates.value[candidate.songId] == WriteVisibleState.InFlight) {
            Log.w(TAG, "dispatchAccept: songId=${candidate.songId} is already InFlight — refusing a concurrent second dispatch")
            return null
        }
        _rowStates.update { it + (candidate.songId to WriteVisibleState.InFlight) }
        failedReverts.update { it - candidate.songId }
        return viewModelScope.launch {
            val result = performAccept(candidate, fields, batchId, selectedRank)
            _rowStates.update { it + (candidate.songId to result.state) }
            tagsLandedSongIds.update { if (result.tagsWritten) it + candidate.songId else it - candidate.songId }
            if (result.state == WriteVisibleState.Applied || result.state is WriteVisibleState.AppliedWithNote) {
                repository.markReviewed(result.songRowId, clock())
            }
            // A batch folds its rows' results into one toast (see [acceptTier]).
            if (batchId == null) {
                when {
                    result.state is WriteVisibleState.AppliedWithNote -> _notices.tryEmit(result.state.message)
                    result.state == WriteVisibleState.Applied ->
                        _notices.tryEmit(if (result.tagsWritten) TAGS_SAVED_MESSAGE else COVER_SAVED_MESSAGE)
                }
            }
        }
    }

    /**
     * Dispatches the accept for [candidate]'s [fields]. This is the one place
     * every accept path funnels into.
     *
     * **Two independent legs.** [EnrichmentField.ART], when present in [fields],
     * is routed by [artCarrierDetector]'s per-FILE (not per-album) decision:
     *  - [ArtCarrierDetector.ArtCarrier.Embedded]: ART rides IN the same text-tag
     *    write as every other accepted field (one [WriteBackRequest], one outcome
     *    covers both).
     *  - [ArtCarrierDetector.ArtCarrier.Sidecar]: EXCLUDED from the tag write
     *    entirely (a file that never carried embedded art is never mutated to
     *    carry one) and dispatched as its own independent [sidecarArtWritePort]
     *    call (a separate SAF op). One leg failing does NOT abort the other;
     *    [combineArtAndTextOutcomes] documents how the two are folded into one
     *    [WriteVisibleState].
     *  - [ArtCarrierDetector.ArtCarrier.CaptureFailed]: the carrier itself could
     *    not be determined; ART is excluded from the tag write (never guessed) and
     *    reported as its own retryable failure, while any OTHER accepted field
     *    still proceeds.
     *
     * **Last-line pick-gate backstop.** Every known caller
     * ([acceptToggledFields], [singleVerdictAccept], [acceptTier]'s own row
     * filter) already excludes a `candidateCount > 1` row lacking [selectedRank]
     * before reaching here; this repeats the same check as the unconditional
     * final gate, so a future caller that bypasses those entry points (or a
     * refactor that drops one of their guards) cannot silently re-open the rank-0
     * auto-pick.
     *
     * **[selectedRank]: VALUES only, not the field-SET.** Release-scoped field
     * VALUES ([EnrichmentField.ALBUM]/[EnrichmentField.ALBUM_ARTIST]/
     * [EnrichmentField.YEAR]/[EnrichmentField.ART]'s locator) written this
     * dispatch are re-sourced from [candidate]`.candidates` ([selectedCandidate]
     * resolves it, by the same rank-selection rule
     * [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]
     * applies read-side), NOT from [candidate]`.comparisons` verbatim, which was
     * built against whichever candidate was primary when the read-side
     * [EnrichmentCandidate] was constructed (rank 0, absent a pick). The values
     * are sourced from the object already in hand rather than a fresh DAO read at
     * accept time (see [selectedCandidate]'s KDoc). A `null` [selectedRank]
     * preserves the rank-0-sourced write.
     *
     * **The field-SET is decided UPSTREAM of this method.** [fields] arrives
     * already computed by the caller ([acceptToggledFields]/[singleVerdictAccept])
     * against the same effective (picked) candidate this method re-sources VALUES
     * from, so it is exactly the fields the user-picked candidate is actionable
     * on. The fields written for a track are exactly the user-picked candidate's:
     * the SET is decided upstream against the effective candidate, the VALUES are
     * re-sourced here against the same one.
     */
    private suspend fun performAccept(
        candidate: EnrichmentCandidate,
        fields: Set<EnrichmentField>,
        batchId: String?,
        selectedRank: Int? = null,
    ): AcceptResult {
        if (requiresPick(candidate, selectedRank)) {
            Log.w(TAG, "performAccept: BLOCKED songId=${candidate.songId} — candidateCount=${candidate.verdict.candidateCount} > 1 with no selectedRank (INV-R1(b))")
            return AcceptResult(WriteVisibleState.Idle, candidate.songId)
        }
        val song = songDao.findSongById(candidate.songId) ?: return AcceptResult(WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE), candidate.songId)
        val mimeType = song.mimeType ?: return AcceptResult(WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE), candidate.songId)
        val parentDocumentUri = parentDocumentUriFor(candidate.songId)
            ?: return AcceptResult(WriteVisibleState.RetryableFailure(RETRY_MESSAGE), candidate.songId)

        // Refuse before any work when the folder was granted for reading only:
        // the write would fail at the provider on every attempt.
        SharedApplyDispatch.checkWriteGrant(hasWritableTreeGrant, parentDocumentUri, TAG)?.let { return AcceptResult(it, candidate.songId) }

        // The swap's delete/rename (SafDocumentWritePort) cannot address a
        // `content://media` URI: DocumentsContract refuses it. A document-shaped
        // `song.uri` (the SAF-origin cohort) already IS the file's own document
        // URI. A MediaStore-origin row keeps `content://media` for playback, so
        // the file's own document URI is derived as the child of
        // [parentDocumentUri] (`buildDocumentUriUsingTree` extracts the tree id
        // from any document-shaped URI, so no second grant-tree resolution is
        // needed). The child docId is `"$parentDocId/$fileName"` (the separator
        // is `/` for hierarchical authorities); the encoding itself is always
        // done by `buildDocumentUriUsingTree`, never by manual percent-encoding.
        // The derivation is SharedApplyDispatch.deriveDocumentUri, shared by both
        // arms.
        val documentUri = SharedApplyDispatch.deriveDocumentUri(
            songUri = song.uri,
            parentDocId = song.parentDocId,
            fileName = song.fileName,
            parentDocumentUri = parentDocumentUri,
            songId = candidate.songId,
            logTag = TAG,
        ) ?: return AcceptResult(WriteVisibleState.RetryableFailure(RETRY_MESSAGE), candidate.songId)

        // Refuse before any further work (carrier detection, art re-fetch, the
        // tag write) when the file is currently being played: a playing file is
        // never swapped. The guard is SharedApplyDispatch.checkNotActivelyPlaying,
        // shared with the Discogs sibling.
        SharedApplyDispatch.checkNotActivelyPlaying(activePlaybackSongId, candidate.songId, TAG)?.let { return AcceptResult(it, candidate.songId) }

        // The candidate row every release-scoped field written this dispatch
        // (ALBUM/ALBUM_ARTIST/YEAR, and ART's locator/releaseMbid below) is
        // sourced from, read once here, never re-derived per field. See this
        // method's KDoc "[selectedRank]" section.
        val effectiveCandidate = selectedCandidate(candidate.candidates, selectedRank)

        val artRequested = EnrichmentField.ART in fields
        var carrier: ArtCarrierDetector.ArtCarrier? = null
        var fetchedArt: FetchedArt? = null
        var artLeg: ArtLegOutcome = ArtLegOutcome.NotRequested
        var fieldsForTagWrite = fields
        // Resolved once, before the front fetch (below, only when the detected
        // carrier is Sidecar), so the fetch knows the final carrier; threaded into
        // [dispatchSidecarArtLeg] rather than re-queried there: a second `find()`
        // call would reopen a TOCTOU window.
        var existingSidecar: ExistingSidecar? = null

        if (artRequested) {
            // Accept-time consent re-check. `activation` is eagerly and
            // continuously collected off the preference store's DataStore flow, so
            // `.value` read here at dispatch time is a fresh consent read, not a
            // snapshot from when the queue was composed: a listener who revokes
            // consent after opening the queue must not reach the live
            // CoverArtArchive egress. Admission goes through
            // [EnrichmentFetchAdmission], the single named derivation point.
            if (!EnrichmentFetchAdmission.isFetchAdmitted(activation.value)) {
                Log.w(TAG, "performAccept: INV-10 egress consent OFF at accept time for songId=${candidate.songId} — refusing the stored original and the CoverArtArchive fetch, ART excluded from this dispatch")
                artLeg = ArtLegOutcome.ConsentRevoked
                fieldsForTagWrite = fields - EnrichmentField.ART
            } else {
                // This capture runs OUTSIDE the write-back lock the dispatch below
                // re-acquires; see ArtCarrierDetector's class KDoc "TOCTOU window"
                // section for the bounded residual gap and why widening a lock
                // around both calls would deadlock.
                carrier = artCarrierDetector.detect(Uri.parse(song.uri))
                if (carrier == ArtCarrierDetector.ArtCarrier.CaptureFailed) {
                    Log.w(TAG, "performAccept: ART carrier detection failed for songId=${candidate.songId} — excluding ART, routing NOTHING (no guess)")
                    artLeg = ArtLegOutcome.Failed(retryable = true)
                    fieldsForTagWrite = fields - EnrichmentField.ART
                } else {
                    if (carrier == ArtCarrierDetector.ArtCarrier.Sidecar) {
                        // The no-embedded-picture carrier decision alone is not
                        // enough: an unconditional Sidecar route would FILL a
                        // folder-level `folder.jpg` even for an art-less track in a
                        // flat, multi-album folder, poisoning every other art-less
                        // track in it. Resolved once here and reused, never
                        // re-queried in [dispatchSidecarArtLeg] (a second `find()`
                        // would reopen the I/O-bound TOCTOU window for a concurrent
                        // sibling accept). It runs before the front fetch so the
                        // fetch is sized for the final carrier.
                        existingSidecar = sidecarArtLocator.find(parentDocumentUri)
                        if (existingSidecar == null) {
                            // No existing sidecar to replace: embed instead of
                            // fabricating a new `folder.jpg`. Reassigning [carrier]
                            // itself (not a parallel flag) is load-bearing: it is
                            // read again below (embeddedArtPayload) and at the
                            // sidecar-leg dispatch site, and a flag that left
                            // `carrier == Sidecar` there would fire BOTH the embed
                            // and the fabricated sidecar.
                            carrier = ArtCarrierDetector.ArtCarrier.Embedded
                        }
                    }
                    // releaseMbid is sourced from [effectiveCandidate], the same row
                    // every other release-scoped field this dispatch writes reads
                    // from, never a second independent rank-0 lookup.
                    val releaseMbid = effectiveCandidate?.releaseMbid
                    // An embedded picture must fit the tag budget, so the fetch is
                    // told the final carrier; a sidecar file has no such budget.
                    fetchedArt = releaseMbid?.let {
                        fetchFullResArt(it, effectiveCandidate?.releaseGroupMbid, embedded = carrier == ArtCarrierDetector.ArtCarrier.Embedded)
                    }
                    if (fetchedArt == null) {
                        Log.w(TAG, "performAccept: front art unavailable (no usable stored original, archive fetch failed, or no derivative that fits) for songId=${candidate.songId} (releaseMbid=$releaseMbid)")
                        artLeg = ArtLegOutcome.Failed(retryable = true)
                        fieldsForTagWrite = fields - EnrichmentField.ART
                    } else if (existingSidecar != null) {
                        // An existing sidecar is present: CONFLICT-replace at the
                        // detected name. It never rides the tag write;
                        // SidecarArtWritePort dispatches it independently below,
                        // after the tag leg.
                        fieldsForTagWrite = fields - EnrichmentField.ART
                    }
                    // Embedded + fetchedArt != null: ART stays in fieldsForTagWrite,
                    // rides the SAME write dispatched below. This also covers
                    // the no-existing-sidecar reroute above.
                }
            }
        }
        // An embedded front is within [CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES]
        // by construction: [fetchFullResArt] reads no stored original over it and
        // takes the archive's 1200px derivative of the same image in place of an
        // oversize original. [fetchedArt] therefore is the picture written, for the
        // payload, the back-leg pairing and the dimension witness alike.
        val embeddedArtPayload = if (carrier == ArtCarrierDetector.ArtCarrier.Embedded && fetchedArt != null) {
            EnrichmentApplyEncoder.ArtPayload(fetchedArt.bytes, fetchedArt.mimeType)
        } else {
            null
        }

        // Back-cover leg: attempted only under the same conditions the front leg
        // settled: carrier resolved Embedded (Sidecar never touches embedded
        // pictures) AND the front fetch succeeded (a back cover with no front to
        // pair it against is never written alone). The gating is done through the
        // side-effect variables that the consent-admitted `else` path above alone
        // can set, not through control flow: every consent-off or failure exit
        // (the `if` branch, `CaptureFailed`, a null `fetchedArt` re-fetch) leaves
        // `carrier` or `fetchedArt` at its default, so this condition reads false
        // and the back leg never fires. A refactor must preserve this
        // variable-state gate, not assume structural nesting that isn't there.
        //
        // The back is re-fetched on every accept (never "reuse the file's
        // existing back"): a re-accept commonly lands a different release, and
        // keeping an old back with a new front would pair two different pressings
        // as one record.
        //
        // The back leg targets the release the FRONT cover was actually pulled
        // from ([FetchedArt.effectiveReleaseMbid]: recovered from the front's
        // resolved locator when it was downloaded, see
        // [resolveFrontCoverLocatorWithFallback], or the key release itself when
        // the front is the stored original), not unconditionally
        // [effectiveCandidate]'s `releaseMbid`. The two diverge when the front
        // fell back to a release-group cover owned by a different release R':
        // fetching the back from the candidate's own release R would embed a
        // cross-pressing front(R') + back(R) pair. It falls back to
        // `effectiveCandidate?.releaseMbid` only when no effective release is
        // known (the locator carried no recoverable MBID).
        //
        // The back is downloaded with only what the front leaves of the
        // embedded-picture budget as its ceiling; a back that would take the
        // front-plus-back sum over it is not read, and is left out (the scalar
        // front-only encode path writes the front); the front is never dropped for
        // the back.
        val fetchedBackArt = if (carrier == ArtCarrierDetector.ArtCarrier.Embedded && fetchedArt != null) {
            (fetchedArt.effectiveReleaseMbid ?: effectiveCandidate?.releaseMbid)
                ?.let { fetchBackCoverArt(it, frontBytes = fetchedArt.bytes.size) }
        } else {
            null
        }

        var textOutcome: WriteVisibleState? = null
        var finalSongId = candidate.songId
        var songRowId = candidate.songId
        if (fieldsForTagWrite.isNotEmpty()) {
            // Fetched-value map for the accepted fields: the donor-blob encode
            // input (see EnrichmentApplyEncoder KDoc). ART's placeholder entry
            // (when embedded) rides the same map; its string value is never read
            // by the encoder.
            //
            // The release-scoped fields ALBUM/ALBUM_ARTIST/YEAR/ART and
            // DISC/TRACK/MEDIA/BARCODE/COUNTRY/RELEASE_DATE are re-sourced from
            // [effectiveCandidate], NOT taken from [candidate].comparisons'
            // fetchedValue, which reflects whichever candidate was primary when
            // the read-side [candidate] was built (rank 0, absent a pick). Taking
            // the stale snapshot would write the wrong release's value (or a
            // null-to-"" blank overwrite) on a non-default pick. The
            // recording-scoped fields (TITLE/ARTIST/GENRE/ISRC/COMPOSER and
            // PRODUCER/MIXER/ENGINEER) are invariant across candidate picks (read
            // straight off `pending`; see
            // [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]),
            // so their comparisons value is correctly used via the `else` branch;
            // do not move them here.
            val fetchedByField = candidate.comparisons
                .filter { it.field in fieldsForTagWrite }
                .associate { comparison ->
                    val value = when (comparison.field) {
                        EnrichmentField.ALBUM -> effectiveCandidate?.fetchedAlbum
                        EnrichmentField.ALBUM_ARTIST -> effectiveCandidate?.fetchedAlbumArtist
                        EnrichmentField.YEAR -> effectiveCandidate?.fetchedYear
                        EnrichmentField.ART -> effectiveCandidate?.artLocator
                        EnrichmentField.DISC -> effectiveCandidate?.fetchedDiscNumber?.toString()
                        EnrichmentField.TRACK -> effectiveCandidate?.fetchedTrackNumber?.toString()
                        EnrichmentField.MEDIA -> effectiveCandidate?.fetchedMediaFormat
                        EnrichmentField.BARCODE -> effectiveCandidate?.fetchedBarcode
                        EnrichmentField.COUNTRY -> effectiveCandidate?.fetchedCountry
                        EnrichmentField.RELEASE_DATE -> effectiveCandidate?.fetchedReleaseDate
                        // TITLE/ARTIST/GENRE/ISRC/COMPOSER/PRODUCER/MIXER/
                        // ENGINEER — recording-scoped, candidate-pick-invariant
                        // (this block's own KDoc above).
                        else -> comparison.fetchedValue
                    }
                    comparison.field to (value ?: "")
                }

            // A coherent pair rides one N-picture donor when the back fetch also
            // succeeded; otherwise the scalar [EnrichmentApplyEncoder.encode] path
            // is taken unchanged (the widened native primitive is never invoked
            // for a front-only accept). The scalar path's whole-picture-section
            // replace already clears any stale back cover the file carried, which
            // is the required behavior when the accepted release has no back scan.
            val donorBlob = if (embeddedArtPayload != null && fetchedBackArt != null) {
                applyEncoder.encodeWithPictures(
                    mimeType,
                    fetchedByField,
                    listOf(
                        TaglibNativeBridge.ArtPicture(
                            typeCode = TaglibNativeBridge.ART_TYPE_FRONT_COVER,
                            mimeType = embeddedArtPayload.mimeType,
                            description = "cover",
                            bytes = embeddedArtPayload.bytes,
                        ),
                        TaglibNativeBridge.ArtPicture(
                            typeCode = TaglibNativeBridge.ART_TYPE_BACK_COVER,
                            mimeType = fetchedBackArt.mimeType,
                            description = "back cover",
                            bytes = fetchedBackArt.bytes,
                        ),
                    ),
                )
            } else {
                applyEncoder.encode(mimeType, fetchedByField, embeddedArtPayload)
            } ?: return AcceptResult(WriteVisibleState.DoNotRetryFailure(ENCODER_UNAVAILABLE_MESSAGE), candidate.songId)

            // Merge THIS dispatch's keys onto the song's existing tracked
            // applied-JSON (union, this dispatch wins on collision) rather than
            // replacing it wholesale. writeBack's rebind() step does a bare
            // REPLACE with whatever it is handed, so merging is this caller's job,
            // as FieldRevertOrchestrator.pruneJsonKeys does on the revert side.
            // Read fresh, not cached: a concurrent accept on a sibling field must
            // never be raced against a stale in-memory copy.
            val existingRow = enrichmentDao.findBySongId(candidate.songId)
            val appliedFieldsJson = mergeAppliedJson(existingRow?.appliedFieldsJson, buildAppliedFieldsJson(fetchedByField))
            val appliedProvenanceJson = mergeAppliedJson(existingRow?.appliedProvenanceJson, buildAppliedProvenanceJson(fieldsForTagWrite))

            val request = WriteBackRequest(
                songId = candidate.songId,
                documentUri = documentUri,
                parentDocumentUri = parentDocumentUri,
                displayName = song.fileName,
                mimeType = mimeType,
                compressionType = song.compressionType,
                intendedTagBlob = null,
                fieldMergeSpec = FieldMergeSpec(
                    backupBlob = donorBlob,
                    fieldCodes = FieldRevertCodes.codesOf(fieldsForTagWrite),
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
                batchId = batchId,
                // The applied-JSON above is a pre-lock merge; re-merge once more
                // inside the lock onto whatever is freshest there, so a
                // near-simultaneous Discogs accept on the same song is never
                // erased from bookkeeping by this dispatch's wholesale write. See
                // WriteBackRequest.mergeAppliedJsonOntoCurrent.
                mergeAppliedJsonOntoCurrent = true,
            )

            val outcome = writeBackOrchestrator.writeBack(request)
            textOutcome = classifyWriteOutcome(outcome)
            if (outcome is WriteBackOutcome.Success) {
                finalSongId = outcome.songId
                songRowId = outcome.songRowId
                // Art-write readback witness (embedded carrier only): the written
                // picture's dimensions must equal the fetched picture's (the
                // original, or its 1200px derivative when the original is over
                // the embedded-pictures budget). A
                // mismatch downgrades the otherwise-successful text outcome to a
                // non-retryable failure, the same "possible corruption, never
                // blind-retry" posture as WriteBackOutcome.AbortedWitnessFailed.
                // The physical write already landed (a post-hoc witness, not a
                // rollback), so surfacing failure is honest disclosure.
                if (embeddedArtPayload != null && !verifyEmbeddedArtDimensions(documentUri, fetchedArt!!)) {
                    Log.e(TAG, "performAccept: INV-4 art dimension witness FAILED for songId=$finalSongId — possible corruption")
                    // The swap already landed by this point.
                    // NO_RETRY_MESSAGE's "the file was left untouched" would be false
                    // here; CHANGED_UNVERIFIED_MESSAGE is the honest text for "the
                    // change was made but couldn't be verified."
                    textOutcome = WriteVisibleState.DoNotRetryFailure(CHANGED_UNVERIFIED_MESSAGE)
                }
            }
            // The post-write art re-bake lives at the tail of
            // TagWriteBackOrchestrator.writeBack, so every writeBack caller gets it;
            // nothing is needed here.
        }

        // Sidecar art leg (independent SAF op, never touches the tag).
        // `carrier` here reflects the possibly reassigned routing decision
        // above: a no-existing-sidecar art-less accept was already reassigned to
        // Embedded and rode the tag write, so this only fires for the
        // CONFLICT-replace-existing-sidecar case.
        if (artRequested && carrier == ArtCarrierDetector.ArtCarrier.Sidecar && fetchedArt != null) {
            artLeg = dispatchSidecarArtLeg(candidate.songId, parentDocumentUri, fetchedArt, existingSidecar)
            if (artLeg == ArtLegOutcome.Success) {
                recordSidecarArtAppliedHistory(finalSongId, song, documentUri)
            }
        }

        return AcceptResult(combineArtAndTextOutcomes(textOutcome, artLeg), songRowId, tagsWritten = textOutcome is WriteVisibleState.Applied)
    }

    /** The real, fetched art bytes (full-resolution, or the 1200px archive
     *  derivative when an embedded original is over the embedded-pictures budget) +
     *  MIME + decoded bounds: [fetchFullResArt]'s (which may be [fetchFrontDerivative]'s)
     *  or [fetchBackCoverArt]'s result. [width]/[height] feed the
     *  written-picture dimension witness.
     *
     *  [effectiveReleaseMbid] is the release MBID the FRONT cover was actually
     *  pulled from. For a downloaded cover it is recovered from the resolved
     *  locator ([CoverArtArchiveClient.extractMbidFromLocator]); a stored
     *  original carries the release it is keyed by, with no locator. Populated
     *  only by [fetchFullResArt] (the front leg) and carried forward unchanged, with
     *  [leg], into [fetchFrontDerivative]'s result; `null` on [fetchBackCoverArt]'s own
     *  [FetchedArt] (unread there). It lives on this class rather than being
     *  returned in parallel by [fetchFullResArt] because [performAccept] already
     *  carries `fetchedArt` as its single front-leg-outcome variable past the
     *  point the back leg reads it, so one variable is the smaller change. */
    private data class FetchedArt(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val effectiveReleaseMbid: String? = null,
        /** The archive leg that served this front cover, so a sized derivative of
         *  the same image can be asked of it ([fetchFrontDerivative]); `null` on
         *  the back cover. */
        val leg: FrontLeg? = null,
    )

    /** The archive entity (a release or a release group) and its id that served a
     *  front cover. */
    private data class FrontLeg(val releaseGroup: Boolean, val mbid: String)

    /**
     * Obtains the front art for [releaseMbid] at accept: the ORIGINAL
     * full-resolution bytes, NEVER the 512px [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache]
     * display copy, which does not carry enough resolution to be a faithful
     * write. First the original the fetch pass stored for [releaseMbid]
     * ([readStoredOriginal]; no network); a missing, undecodable or (when
     * [embedded]) over-budget file falls through to one archive fetch
     * (locator resolve, with a release to release-group
     * fallback via [resolveFrontCoverLocatorWithFallback], then byte download;
     * both governed/rate-limited via [coverArtArchiveClient]'s own discipline).
     * Only the consent-admitted branch of [performAccept] calls this. Decodes
     * BOUNDS ONLY (`BitmapFactory.Options.inJustDecodeBounds`) to recover
     * the MIME type ([android.graphics.BitmapFactory.Options.outMimeType]) and
     * dimensions in ONE pass, and never re-encodes/re-compresses the bytes (the
     * WRITTEN picture must be the exact fetched bytes, untouched).
     *
     * [embedded] says the picture will ride the tag write, whose pictures must
     * stay within [CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES] together: the
     * download ceiling is then that budget, and an original over it is not read
     * past the ceiling; the same release's (or release group's) 1200px archive
     * derivative from the leg that resolved it is returned instead
     * ([fetchFrontDerivative], never a local re-encode). When not [embedded] (a
     * folder image file has no tag budget) the ceiling is
     * [CoverArtArchiveClient.MAX_ART_BYTES] and an original over it is a failure,
     * never replaced by a derivative. `null` on any failure (no locator on either
     * leg, download failure, an undecodable payload, or no derivative within the
     * embedded-pictures budget): fails closed, and the caller treats `null` as a
     * retryable failure.
     *
     * [releaseGroupMbid] is the same field
     * [EnrichmentCandidateEntity.releaseGroupMbid] the fetch-time leg
     * ([com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.resolveCandidateArt])
     * already falls back to, so a cover the review preview sourced from that
     * release-group leg is reproducible here too (the preview shows what is
     * written).
     *
     * [ArtDownloadResult.TooLarge] takes the derivative path above when
     * [embedded]; it and [ArtDownloadResult.FeatureFatal] /
     * [ArtDownloadResult.RateLimited] / [ArtDownloadResult.Failed] otherwise map
     * to a `null` return, which the caller records as a retryable failure: this
     * accept path has no row-level Retry-After hint sink to fold into (that is a
     * fetch-pass-only concern); only [ArtDownloadResult.Bytes] proceeds to the
     * decode.
     */
    private suspend fun fetchFullResArt(releaseMbid: String, releaseGroupMbid: String?, embedded: Boolean): FetchedArt? {
        readStoredOriginal(releaseMbid, embedded)?.let { return it }
        val resolved = resolveFrontCoverLocatorWithFallback(releaseMbid, releaseGroupMbid) ?: return null
        val ceiling = if (embedded) CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES.toLong() else CoverArtArchiveClient.MAX_ART_BYTES
        return when (val downloadResult = coverArtArchiveClient.downloadArt(resolved.locator, ceiling)) {
            is ArtDownloadResult.Bytes -> decodeArtBounds(downloadResult.bytes, resolved.effectiveReleaseMbid, resolved.leg)
            ArtDownloadResult.TooLarge ->
                if (embedded) fetchFrontDerivative(resolved.leg, resolved.effectiveReleaseMbid, FIT_FRONT_SIZE) else null
            is ArtDownloadResult.FeatureFatal, is ArtDownloadResult.RateLimited, ArtDownloadResult.Failed -> null
        }
    }

    /** The original [artCache] holds for [releaseMbid], bounds-decoded by
     *  [decodeArtBounds] and served by the release leg of [releaseMbid]
     *  itself (the leg the fetch pass stored it from). `null` when no file is
     *  stored, it cannot be read or decoded, or [embedded] and the file is larger
     *  than [CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES] (its length is
     *  checked before it is read), so an embedded front never exceeds the budget. */
    private suspend fun readStoredOriginal(releaseMbid: String, embedded: Boolean): FetchedArt? {
        val bytes = withContext(Dispatchers.IO) {
            try {
                artCache.originalPathFor(releaseMbid)
                    ?.let { File(it) }
                    ?.takeUnless { embedded && it.length() > CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES }
                    ?.readBytes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } ?: return null
        return decodeArtBounds(bytes, releaseMbid, FrontLeg(releaseGroup = false, mbid = releaseMbid))
    }

    /**
     * The [size]px archive derivative of the front cover served by [leg], asked of
     * that SAME leg (never re-resolved, so it is the same image and the back leg
     * still pairs to the same release). Same host
     * etiquette as [resolveFrontCoverLocatorWithFallback]: a suspended host
     * returns `null` with no request, a fresh rate-limit reading feeds back into
     * the shared limiter. It is downloaded with
     * [CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES] as its ceiling, so a
     * derivative that returns is within the embedded-picture budget. The
     * derivative's [FetchedArt] carries its OWN decoded dimensions and MIME,
     * [leg], and [effectiveReleaseMbid] forward. `null` on any failure, an
     * over-budget derivative included.
     */
    private suspend fun fetchFrontDerivative(leg: FrontLeg, effectiveReleaseMbid: String?, size: Int): FetchedArt? {
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
            return null
        }
        val result = if (leg.releaseGroup) {
            coverArtArchiveClient.fetchReleaseGroupFrontCoverLocator(leg.mbid, size)
        } else {
            coverArtArchiveClient.fetchFrontCoverLocator(leg.mbid, size)
        }
        val locator = when (result) {
            is CoverArtResult.Found -> result.locator
            CoverArtResult.NoArt, is CoverArtResult.Silent, is CoverArtResult.FeatureFatal -> return null
            is CoverArtResult.RateLimited -> {
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, result.retryAfterMs)
                return null
            }
        }
        val bytes = when (
            val downloadResult = coverArtArchiveClient.downloadArt(locator, CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES.toLong())
        ) {
            is ArtDownloadResult.Bytes -> downloadResult.bytes
            is ArtDownloadResult.FeatureFatal, is ArtDownloadResult.RateLimited,
            ArtDownloadResult.TooLarge, ArtDownloadResult.Failed,
            -> return null
        }
        return decodeArtBounds(bytes, effectiveReleaseMbid, leg)
    }

    /** Decodes [bytes]' bounds (MIME and dimensions in one pass, no re-encode) into
     *  a [FetchedArt]: the shared tail of every front and back fetch. `null` when
     *  the bytes are not a decodable image. */
    private fun decodeArtBounds(bytes: ByteArray, effectiveReleaseMbid: String?, leg: FrontLeg?): FetchedArt? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val mime = bounds.outMimeType ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return FetchedArt(bytes, mime, bounds.outWidth, bounds.outHeight, effectiveReleaseMbid, leg)
    }

    /**
     * [resolveFrontCoverLocatorWithFallback]'s return shape: the resolved
     * front-cover [locator] paired with [leg] (the release or release-group
     * entity that served it) and [effectiveReleaseMbid], the release MBID
     * that locator was ACTUALLY pulled from (recovered from the locator itself via
     * [CoverArtArchiveClient.extractMbidFromLocator], no new network round-trip).
     * On the release leg this is ordinarily the same id as the `releaseMbid`
     * argument; on the release-group fallback leg it is commonly a DIFFERENT
     * release, whichever member release the CAA/IA release-group "canonical
     * cover" pointer references. `null` when the locator carries no recoverable
     * `mbid-{uuid}` segment (fails closed; [fetchBackCoverArt]'s caller then falls
     * back to the candidate's own `releaseMbid`). Mirrors the dual
     * release/release-group id shape carried by
     * [com.voxmachinaaudio.player.data.enrichment.network.ReleaseCandidate]
     * rather than returning a bare locator `String`.
     */
    private data class ResolvedFrontCover(val locator: String, val effectiveReleaseMbid: String?, val leg: FrontLeg)

    /**
     * Resolve a front-cover locator, release leg first, falling back to the
     * release-group leg ONLY on a durable [CoverArtResult.NoArt] from the release
     * leg. It mirrors the control flow of
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.resolveCandidateArt],
     * stripped of that method's DAO-write /
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchCache] /
     * `CandidateArtOutcome` entanglement (accept is a bare one-shot resolve
     * returning a locator string or `null`) but NOT of its host-etiquette:
     *
     * - [EnrichmentHostRateLimiter.isSuspended] is checked BEFORE each leg's
     *   network call, as the fetch-time path's guards and
     *   [com.voxmachinaaudio.player.data.enrichment.network.DiscogsImageFetcher]'s
     *   pre-dispatch guard do: a suspended host short-circuits to `null` with NO
     *   HTTP attempt fired during a back-off window.
     * - A [CoverArtResult.RateLimited] reading from EITHER leg calls
     *   [EnrichmentHostRateLimiter.recordSuspension] before returning `null`
     *   (as `DiscogsImageFetcher.recordSuspensionAndFail` does): a fresh 429/503
     *   feeds back into the shared limiter instead of being silently swallowed.
     *
     * `NoArt`/`Silent`/`FeatureFatal`/`RateLimited` on the release leg are all
     * "any failure, fails closed" for this one-shot resolve (there is no
     * pass-level abandon concept to mirror), but ONLY a durable `NoArt` proceeds
     * to the release-group fallback; `Silent`/`FeatureFatal`/`RateLimited` return
     * without consulting the release-group.
     *
     * Returns [ResolvedFrontCover] rather than a bare locator `String`: the
     * effective release MBID the returned locator resolved to
     * ([CoverArtArchiveClient.extractMbidFromLocator], no new round-trip) is
     * threaded out alongside it, so [fetchFullResArt]'s caller can point the back
     * leg at the release the front cover was ACTUALLY pulled from rather than
     * always the candidate row's own `releaseMbid`.
     */
    private suspend fun resolveFrontCoverLocatorWithFallback(releaseMbid: String, releaseGroupMbid: String?): ResolvedFrontCover? {
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
            return null
        }
        when (val result = coverArtArchiveClient.fetchFrontCoverLocator(releaseMbid)) {
            is CoverArtResult.Found ->
                return ResolvedFrontCover(result.locator, CoverArtArchiveClient.extractMbidFromLocator(result.locator), FrontLeg(releaseGroup = false, mbid = releaseMbid))
            CoverArtResult.NoArt -> {
                // Proceed to the release-group fallback leg below.
            }
            is CoverArtResult.Silent, is CoverArtResult.FeatureFatal -> return null
            is CoverArtResult.RateLimited -> {
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, result.retryAfterMs)
                return null
            }
        }
        if (releaseGroupMbid == null) return null
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
            return null
        }
        return when (val rgResult = coverArtArchiveClient.fetchReleaseGroupFrontCoverLocator(releaseGroupMbid)) {
            is CoverArtResult.Found ->
                ResolvedFrontCover(rgResult.locator, CoverArtArchiveClient.extractMbidFromLocator(rgResult.locator), FrontLeg(releaseGroup = true, mbid = releaseGroupMbid))
            CoverArtResult.NoArt, is CoverArtResult.Silent, is CoverArtResult.FeatureFatal -> null
            is CoverArtResult.RateLimited -> {
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, rgResult.retryAfterMs)
                null
            }
        }
    }

    /**
     * Re-fetches the BACK cover for [releaseMbid], mirroring [fetchFullResArt]'s
     * shape but against [CoverArtArchiveClient.fetchBackCoverLocator]
     * (**release-only, no release-group fallback leg**, unlike [fetchFullResArt]'s
     * [resolveFrontCoverLocatorWithFallback]) and WITHOUT that function's
     * fallback-leg host-etiquette guards (there is only ever one leg here).
     * The download ceiling is what the embedded-picture budget leaves after the
     * written front ([frontBytes]), so a back that would take the pictures over
     * the budget is not read and is a failure here. `null` on ANY failure (no back
     * scan at all, the common [CoverArtResult.NoArt] reading; a download failure;
     * an over-ceiling back; or an undecodable payload) is the caller's signal to write front-only (the caller folds that
     * into the scalar [EnrichmentApplyEncoder.encode] path, which clears any stale
     * back).
     *
     * Same [EnrichmentHostRateLimiter] host-etiquette as
     * [resolveFrontCoverLocatorWithFallback]'s single-leg guards: a suspended host
     * short-circuits to `null` with no HTTP attempt; a fresh
     * [CoverArtResult.RateLimited]/[ArtDownloadResult.RateLimited] reading feeds
     * back into the shared limiter before returning `null`.
     */
    private suspend fun fetchBackCoverArt(releaseMbid: String, frontBytes: Int): FetchedArt? {
        if (EnrichmentHostRateLimiter.isSuspended(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE)) {
            return null
        }
        val locator = when (val result = coverArtArchiveClient.fetchBackCoverLocator(releaseMbid)) {
            is CoverArtResult.Found -> result.locator
            CoverArtResult.NoArt -> return null
            is CoverArtResult.Silent, is CoverArtResult.FeatureFatal -> return null
            is CoverArtResult.RateLimited -> {
                EnrichmentHostRateLimiter.recordSuspension(EnrichmentHostRateLimiter.Host.COVER_ART_ARCHIVE, result.retryAfterMs)
                return null
            }
        }
        // Mirrors [fetchFullResArt]'s download-leg posture: the suspension
        // recording for [ArtDownloadResult.RateLimited] has ALREADY happened inside
        // [CoverArtArchiveClient.downloadArt] (`recordSuspensionAndFail`), so a
        // second explicit record here (unlike the locator leg above, whose
        // [CoverArtResult.RateLimited] is NOT auto-recorded) would double up.
        val bytes = when (val downloadResult = coverArtArchiveClient.downloadArt(locator, (CoverArtArchiveClient.MAX_EMBEDDED_PICTURES_BYTES - frontBytes).toLong())) {
            is ArtDownloadResult.Bytes -> downloadResult.bytes
            is ArtDownloadResult.FeatureFatal, is ArtDownloadResult.RateLimited,
            ArtDownloadResult.TooLarge, ArtDownloadResult.Failed,
            -> return null
        }
        return decodeArtBounds(bytes, null, null)
    }

    /**
     * Art-write readback witness: re-captures the just-swapped file and
     * dimension-compares its FIRST embedded picture against [fetched]. `false` on
     * any failure to compare (capture failure, no picture found post-write,
     * undecodable extracted bytes, or a dimension mismatch): fail-closed, never
     * silently "assume it landed."
     *
     * Reads back via the same SAF `documentUri` [performAccept] already resolved
     * and handed to [writeBackOrchestrator]'s `writeBack()` dispatch, never a
     * re-derived MediaStore `content://media/...` URI, which can serve
     * stale/mismatched content post-write. This mirrors
     * [com.voxmachinaaudio.player.data.enrichment.writeback.AudioPayloadWitness.Real]'s
     * `documentUri` read-back discipline.
     *
     * **Per-sub-step logging.** Names WHICH of {captureBlob-null,
     * extractFirstEmbeddedPicture-null, dims-mismatch} produced a `false`,
     * including the written-vs-fetched dimensions on a mismatch, so a device run
     * can pin the true cause of a `CHANGED_UNVERIFIED_MESSAGE` instead of a single
     * undifferentiated "couldn't verify."
     */
    private suspend fun verifyEmbeddedArtDimensions(documentUri: Uri, fetched: FetchedArt): Boolean {
        val blob = artCarrierDetector.captureBlob(documentUri) ?: run {
            Log.w(TAG, "verifyEmbeddedArtDimensions: captureBlob-null for documentUri=$documentUri")
            return false
        }
        val extracted = TaglibNativeBridge.extractFirstEmbeddedPicture(blob) ?: run {
            Log.w(TAG, "verifyEmbeddedArtDimensions: extractFirstEmbeddedPicture-null for documentUri=$documentUri")
            return false
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(extracted.data, 0, extracted.data.size, bounds)
        val matches = bounds.outWidth == fetched.width && bounds.outHeight == fetched.height
        if (!matches) {
            Log.w(
                TAG,
                "verifyEmbeddedArtDimensions: dims-mismatch for documentUri=$documentUri — " +
                    "written=${bounds.outWidth}x${bounds.outHeight} fetched=${fetched.width}x${fetched.height}",
            )
        }
        return matches
    }

    /** The SIDECAR carrier's own leg: [ExistingSidecar] absent -> FILL
     *  (`folder.<ext>`, no pre-existing file at risk); present -> CONFLICT at
     *  the DETECTED name (never a blind `folder.jpg` guess when e.g. `cover.png`
     *  is what's actually there).
     *
     * **[existing] is a caller-resolved value, not a fresh lookup.** The caller
     * ([performAccept]) is the only place that fires the no-existing-sidecar FILL
     * branch that can fabricate a `folder.jpg`: a no-existing-sidecar art-less
     * accept is reassigned to `ArtCarrier.Embedded` upstream and never reaches
     * this function. This leg therefore only runs the CONFLICT-replace path in
     * practice. [existing] is threaded in (rather than re-queried with a second
     * `sidecarArtLocator.find(parentDocumentUri)`) so the one resolution the
     * caller already made is what this leg acts on; a second, later `find()` could
     * observe a different filesystem state (a concurrent sibling accept in the
     * same shared sidecar folder) and re-manufacture a fabricated sidecar. */
    private suspend fun dispatchSidecarArtLeg(
        songId: Long,
        parentDocumentUri: Uri,
        fetched: FetchedArt,
        existing: ExistingSidecar?,
    ): ArtLegOutcome {
        val outcome = if (existing == null) {
            sidecarArtWritePort.writeFill(
                parentDocumentUri = parentDocumentUri,
                displayName = "folder.${extensionForMime(fetched.mimeType)}",
                mimeType = fetched.mimeType,
                bytes = fetched.bytes,
            )
        } else {
            sidecarArtWritePort.writeConflict(
                parentDocumentUri = parentDocumentUri,
                existingSidecarUri = existing.uri,
                existingSidecarDisplayName = existing.displayName,
                mimeType = fetched.mimeType,
                newBytes = fetched.bytes,
            )
        }
        return when (outcome) {
            is SidecarWriteOutcome.FillSuccess, is SidecarWriteOutcome.ReplaceSuccess -> ArtLegOutcome.Success
            SidecarWriteOutcome.AbortedCreateOrWriteFailed,
            SidecarWriteOutcome.AbortedBackupCaptureFailed,
            SidecarWriteOutcome.AbortedSwapFailed,
            // Both [writeFill] outcomes below fold into the same retryable bucket as
            // the Aborted* siblings above: nothing was written by THIS call either
            // way (a lost race, or an unresolvable existence check), and a later
            // retry gets a fresh read of whatever is actually there by then.
            SidecarWriteOutcome.AbortedTargetAlreadyExists,
            SidecarWriteOutcome.AbortedTargetExistenceUndetermined,
            -> ArtLegOutcome.Failed(retryable = true)
            // SwapOrphaned means the ORIGINAL sidecar WAS removed and a temp
            // survives (the file DID change; SwapMarkerRecovery resolves it on next
            // startup). It is its OWN ArtLegOutcome case, never folded into the
            // generic non-retryable Failed(false), which maps to NO_RETRY_MESSAGE's
            // "left untouched" and would be false here.
            is SidecarWriteOutcome.SwapOrphaned -> ArtLegOutcome.Orphaned
        }
    }

    /**
     * Records the SIDECAR carrier's own applied-history entry, the leg
     * [TagWriteBackOrchestrator.writeBack]'s `rebind()` step never sees (a
     * sidecar write never dispatches through it). Merges ART's key
     * ([EnrichmentField.ART]) onto [songId]'s [EnrichmentEntity] row, with the
     * same [mergeAppliedJson] union discipline the text leg uses.
     *
     * **Mints a MINIMAL anchoring row when none exists.** When no
     * [EnrichmentEntity] row exists yet for [songId] (the song never took a
     * text-tag write), dropping the record would leave the accept invisible to
     * Recent Updates and unreachable by any revert affordance, breaking "always
     * revertable". [EnrichmentEntity.backupTagBlob] is nullable so this method
     * can mint an anchoring row with `backupTagBlob = null` /
     * `backupCapturedAtMs = null`, naming "no text-tag backup was ever captured
     * for this row" rather than fabricating one. [song] is the pre-write
     * [com.voxmachinaaudio.player.data.db.SongEntity] the caller already
     * holds. This branch is reached only when NO text-tag write ran alongside the
     * sidecar leg (a text-tag write's `rebind()` would already have created or
     * updated the row, taking the [existingRow] != null branch below), so
     * [songId] and [song.id][com.voxmachinaaudio.player.data.db.SongEntity.id]
     * are the same pre-write id and no rebind consideration applies.
     *
     * **Unlocked read-modify-write: safe only under the single-flight-per-song
     * assumption.** The findBySongId -> copy/construct -> upsert sequence does NOT
     * run under [WriteBackLock] (unlike the backup-commit in
     * [TagWriteBackOrchestrator], which holds the per-document lock). A concurrent
     * write to the same songId between the read and the upsert could lose an
     * update; this is safe only because [performAccept] (the sole caller) is
     * dispatched once per song at a time (the per-song InFlight marking in
     * [rowStates] is the de facto single-flight gate, not a mutex). A caller that
     * dispatches concurrent accepts for one song must move this read-modify-write
     * under the same lock.
     */
    /**
     * Same per-documentUri [WriteBackLock.shared] this song's tag-write leg
     * serializes through, keyed on [documentUri] (the same key
     * [TagWriteBackOrchestrator.writeBack] uses for this file), with the
     * read-merge-write done fresh INSIDE the held lock rather than from a pre-lock
     * capture. A concurrent accept on the same song (Discogs, or a second
     * AcoustID dispatch) racing a pre-lock `existingRow` read could land its own
     * write in the gap, and a wholesale `existingRow?.copy(...)` would silently
     * erase it ([WriteBackRequest.mergeAppliedJsonOntoCurrent] fixes the same race
     * for the tag-write leg). Single-writer behavior is unchanged: the lock is
     * uncontended.
     */
    private suspend fun recordSidecarArtAppliedHistory(songId: Long, song: com.voxmachinaaudio.player.data.db.SongEntity, documentUri: Uri) {
        WriteBackLock.shared.withLock(documentUri.toString()) {
            val existingRow = enrichmentDao.findBySongId(songId)
            val appliedFieldsJson = mergeAppliedJson(
                existingRow?.appliedFieldsJson,
                buildAppliedFieldsJson(mapOf(EnrichmentField.ART to SIDECAR_ART_APPLIED_MARKER)),
            )
            val appliedProvenanceJson = mergeAppliedJson(
                existingRow?.appliedProvenanceJson,
                buildAppliedProvenanceJson(setOf(EnrichmentField.ART)),
            )
            val row = existingRow?.copy(
                appliedFieldsJson = appliedFieldsJson,
                appliedProvenanceJson = appliedProvenanceJson,
                appliedAtMs = clock(),
            ) ?: EnrichmentEntity(
                songId = songId,
                fingerprint = fingerprintOf(song.title, song.artist, song.durationMs),
                bitDepth = song.bitDepth,
                sampleRate = song.sampleRate,
                mimeType = song.mimeType,
                fileSize = song.fileSize,
                // Same path-stable anchor capture as the tag-write leg
                // (EnrichmentEntity.canonicalLocation KDoc): this minimal
                // sidecar-anchoring row is just as reachable by
                // EnrichmentAnchorReconciler's orphan sweep as an ordinary
                // tag-backup row, so it gets the same anchor.
                canonicalLocation = song.canonicalLocation,
                fileName = song.fileName,
                backupTagBlob = null,
                backupCapturedAtMs = null,
                appliedFieldsJson = appliedFieldsJson,
                appliedProvenanceJson = appliedProvenanceJson,
                appliedAtMs = clock(),
            )
            enrichmentDao.upsert(row)
        }
    }

    /** [performAccept]'s result: the visible [state], and the id of the song's row after the
     *  write ([songRowId]; the request's id when no tag write landed). */
    private data class AcceptResult(
        val state: WriteVisibleState,
        val songRowId: Long,
        /** The tag write ran and landed; false for a cover-only sidecar accept. */
        val tagsWritten: Boolean = false,
    )

    /** ART leg outcome — [performAccept]'s own tracking for whichever
     *  carrier ART routed through, folded with [textOutcome] by
     *  [combineArtAndTextOutcomes]. */
    private sealed class ArtLegOutcome {
        /** ART was not among the accepted fields for this dispatch. */
        data object NotRequested : ArtLegOutcome()
        data object Success : ArtLegOutcome()
        data class Failed(val retryable: Boolean) : ArtLegOutcome()

        /** The sidecar SwapOrphaned case: the file DID change (original removed,
         *  temp survives recovery); never reported via the generic non-retryable
         *  [Failed], whose message claims "left untouched." */
        data object Orphaned : ArtLegOutcome()

        /** Egress consent was OFF at accept-dispatch time (re-checked in
         *  [performAccept], never a guessed/generic failure). Distinct from
         *  [Failed] so the surfaced message names the true cause
         *  ([EGRESS_CONSENT_REVOKED_MESSAGE]) rather than [RETRY_MESSAGE]'s generic
         *  "couldn't save this change": nothing was attempted, no I/O hiccup
         *  occurred. */
        data object ConsentRevoked : ArtLegOutcome()
    }

    /**
     * Folds the (possibly absent) text-tag leg outcome and the (possibly
     * [ArtLegOutcome.NotRequested]) ART leg outcome into ONE [WriteVisibleState].
     * One leg failing does not abort the other. A text leg that
     * landed with a failed art leg is the one partial-success case
     * ([WriteVisibleState.AppliedWithNote], below); otherwise this folds toward the
     * WORST outcome present: [WriteVisibleState.Applied] only if every leg that RAN
     * succeeded; a
     * non-retryable failure on either leg outranks a retryable one on the other
     * (the listener needs to know something needs attention, not just "try
     * again" when a retry cannot fix the non-retryable half).
     *
     * **Tie-message fold (as in [combineRevertLegs]).** When BOTH legs land as
     * [WriteVisibleState.DoNotRetryFailure], never let [textOutcome]'s "left
     * untouched" message ([NO_RETRY_MESSAGE]) win over [artState]'s
     * [CHANGED_UNVERIFIED_MESSAGE] (e.g. the sidecar leg's
     * [ArtLegOutcome.Orphaned]): the file DID change on the ART leg even though
     * the text leg's message claims nothing did.
     *
     * **Landed text, failed cover.** A text leg that landed ([WriteVisibleState.Applied]) with an
     * [ArtLegOutcome.Failed] art leg (fetch or write, retryable or not) folds to
     * [WriteVisibleState.AppliedWithNote]; the tags are saved, so it is never a failure. A
     * [ArtLegOutcome.ConsentRevoked] art leg keeps its retryable state.
     */
    private fun combineArtAndTextOutcomes(textOutcome: WriteVisibleState?, artLeg: ArtLegOutcome): WriteVisibleState {
        val artState: WriteVisibleState? = when (artLeg) {
            ArtLegOutcome.NotRequested -> null
            ArtLegOutcome.Success -> WriteVisibleState.Applied
            is ArtLegOutcome.Failed -> if (artLeg.retryable) {
                WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
            } else {
                WriteVisibleState.DoNotRetryFailure(NO_RETRY_MESSAGE)
            }
            // The file DID change; never NO_RETRY_MESSAGE's "left untouched."
            ArtLegOutcome.Orphaned -> WriteVisibleState.DoNotRetryFailure(CHANGED_UNVERIFIED_MESSAGE)
            // Consent OFF at accept time. RETRYABLE (not [DoNotRetryFailure]):
            // nothing was touched, so re-enabling consent and retrying is the lawful
            // path forward, the same "nothing to roll back, retries cleanly" posture
            // [SharedApplyDispatch.DEFERRED_PLAYBACK_MESSAGE] documents for its own
            // defer case.
            ArtLegOutcome.ConsentRevoked -> WriteVisibleState.RetryableFailure(EGRESS_CONSENT_REVOKED_MESSAGE)
        }
        return when {
            textOutcome == null && artState == null -> WriteVisibleState.Idle // nothing actually dispatched
            textOutcome == null -> artState!!
            artState == null -> textOutcome
            textOutcome is WriteVisibleState.Applied && artState is WriteVisibleState.Applied -> WriteVisibleState.Applied
            // The tags landed; only the cover did not. Never a failure or "left untouched".
            textOutcome is WriteVisibleState.Applied && artLeg is ArtLegOutcome.Failed ->
                WriteVisibleState.AppliedWithNote(TAGS_SAVED_COVER_KEPT_MESSAGE)
            textOutcome is WriteVisibleState.DoNotRetryFailure && artState is WriteVisibleState.DoNotRetryFailure ->
                if (textOutcome.message != CHANGED_UNVERIFIED_MESSAGE && artState.message == CHANGED_UNVERIFIED_MESSAGE) {
                    artState
                } else {
                    textOutcome
                }
            textOutcome is WriteVisibleState.DoNotRetryFailure -> textOutcome
            artState is WriteVisibleState.DoNotRetryFailure -> artState
            textOutcome is WriteVisibleState.RetryableFailure -> textOutcome
            else -> artState
        }
    }

    /** Cover-art file extension for a FILL sidecar's display name
     *  (`"folder.<ext>"`) — derived from the fetched, decode-BOUNDS-verified
     *  MIME ([FetchedArt.mimeType]), never guessed independently of it.
     *  Unrecognized MIME falls back to `"jpg"` (CAA's own overwhelmingly
     *  common format) rather than refusing the whole FILL over an exotic
     *  MIME string. */
    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/jpeg", "image/jpg" -> "jpg"
        else -> "jpg"
    }

    /** Retry a previously [WriteVisibleState.RetryableFailure] song with the
     *  same toggle state it was last dispatched with (re-reads current
     *  [fieldAcceptStateFor]; a listener may have adjusted toggles between
     *  attempts, which is fine, and there is no stale-request replay).
     *
     *  Re-reads [selectedCandidateRank], never a bare `null`: calling
     *  `acceptToggledFields(candidate)` with no [selectedRank][acceptToggledFields]
     *  would default it to `null`, and for a `candidateCount > 1` row that was
     *  already picked once (the first dispatch failed retryably AFTER the pick
     *  was made and consumed) [requiresPick] would see `selectedRank == null`
     *  forever and every retry would silently no-op (fails closed, but a dead
     *  button). Re-reading the picker's live state replays the retry with that
     *  pick, exactly as the original dispatch had it. */
    fun retry(candidate: EnrichmentCandidate) =
        acceptToggledFields(candidate, selectedRank = _selectedCandidateRank.value[candidate.songId])

    /**
     * Whole-song revert: destructive-adjacent, so the caller confirms with a
     * count manifest before invoking this.
     *
     * **Routed through the FIELD-SELECTIVE mechanism, never a whole-blob
     * restore.** Once AcoustID and Discogs share one [EnrichmentEntity] row, a
     * whole-blob restore of a row touched by both sources (or by any out-of-band
     * tag edit made after the backup was captured) would wipe every field the
     * backup blob carries, not just the fields the confirm dialog's "restores N
     * fields" count named. [fields] below is enumerated from the row's own
     * `appliedFieldsJson` via [parseAppliedFields], the same function
     * [EnrichmentRecentUpdatesScreen][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentRecentUpdatesScreen]'s
     * confirm-dialog count calls, so the number the listener confirmed and the
     * field set actually dispatched cannot drift apart. That set goes to the same
     * [dispatchFieldRevert] core [revertFields] uses ([fieldRevertOrchestrator]'s
     * field-selective merge: backup ONLY for the named fields, spliced onto LIVE
     * current state), which restores every currently-applied field to its backup
     * value and leaves any other (non-applied, out-of-band) field on the file
     * untouched.
     *
     * **Post-state.** [fields] holds EVERY key [parseAppliedFields] finds, so
     * [FieldRevertOrchestrator.revertFields]'s `pruneJsonKeys` removes all of
     * them and the empty residual collapses to `null`: both `appliedFieldsJson`
     * and `appliedProvenanceJson` end `null`. `backupTagBlob` is read-only to
     * [FieldRevertOrchestrator] (the backup stays pristine) and
     * [EnrichmentDao.stampReverted] is called on success. A fully-reverted song
     * leaves Recent Updates with an empty applied overlay, row retained, backup
     * intact.
     *
     * **Mixed carrier (sidecar ART + tag).** [dispatchFieldRevert]'s shared
     * carrier split routes ART fields through [revertMixedFields], whose tag leg
     * prunes only the keys it actually reverted and never touches the `art` key
     * when ART is not among its tag-field subset, so the `"art":"sidecar"` marker
     * survives by construction and a failed sidecar leg stays retryable.
     *
     * **[fields] empty (row missing, or `appliedFieldsJson` null/empty) is an
     * honest no-op**: [WriteVisibleState.Idle]. This short-circuits BEFORE
     * resolving `parentDocumentUriFor(songId)`, so an already-clean row returns
     * Idle even when SAF permission is transiently unresolvable; nothing is
     * written either way.
     */
    fun revertWholeSong(songId: Long): kotlinx.coroutines.Job {
        _rowStates.update { it + (songId to WriteVisibleState.InFlight) }
        failedReverts.update { it - songId }
        return viewModelScope.launch {
            val row = enrichmentDao.findBySongId(songId)
            val fields = parseAppliedFields(row?.appliedFieldsJson)
            val state = if (fields.isEmpty()) {
                WriteVisibleState.Idle
            } else {
                dispatchFieldRevert(songId, fields, row)
            }
            if (state is WriteVisibleState.RetryableFailure) failedReverts.update { it + (songId to FailedRevert(null)) }
            _rowStates.update { it + (songId to state) }
        }
    }

    /** Per-field revert: a lightweight confirm, not the whole-song
     *  count-manifest ceremony (the caller still shows a compact confirm dialog
     *  before invoking this). Routing lives in [dispatchFieldRevert] (see that
     *  function's KDoc for the three-way carrier split); [revertWholeSong]
     *  shares the same core. */
    fun revertFields(songId: Long, fields: Set<EnrichmentField>): kotlinx.coroutines.Job? {
        if (fields.isEmpty()) return null
        _rowStates.update { it + (songId to WriteVisibleState.InFlight) }
        failedReverts.update { it - songId }
        return viewModelScope.launch {
            val row = enrichmentDao.findBySongId(songId)
            val state = dispatchFieldRevert(songId, fields, row)
            if (state is WriteVisibleState.RetryableFailure) failedReverts.update { it + (songId to FailedRevert(fields)) }
            _rowStates.update { it + (songId to state) }
        }
    }

    /** Re-issues the revert that last failed retryably for [songId]: the whole song, or exactly the
     *  field set it named. Recent Updates offers the retry only for songs in [retryableRevertSongIds],
     *  so a record is always present; with none (never offered) this does nothing. */
    fun retryRevert(songId: Long): kotlinx.coroutines.Job? {
        val failed = failedReverts.value[songId] ?: return null
        return if (failed.fields == null) revertWholeSong(songId) else revertFields(songId, failed.fields)
    }

    /**
     * Shared dispatch core for [revertFields] AND [revertWholeSong]: routes
     * [fields] through the same three-way carrier split whether the caller is
     * reverting one field or every currently-applied field on the row:
     *  - `backupTagBlob == null`: a pure sidecar-only anchoring row
     *    ([recordSidecarArtAppliedHistory] minted it with no tag leg at all),
     *    routed through [revertSidecarArtOnly] alone (such a row only carries
     *    [EnrichmentField.ART], so [fields] is expected to be exactly `{ART}`).
     *  - [EnrichmentField.ART] is IN [fields] AND
     *    [EnrichmentEntity.artIsSidecarCarried] is true (a MIXED row:
     *    `backupTagBlob != null`, so the gate above alone would misroute ART to
     *    [fieldRevertOrchestrator], which tries to restore a picture from a tag
     *    backup that never held one): [revertMixedFields] splits ART off to the
     *    sidecar leg and any OTHER requested fields to the ordinary tag-field
     *    leg.
     *  - Neither of the above: the ordinary tag-only path via
     *    [fieldRevertOrchestrator] directly.
     *
     * [row] is read ONCE by the caller and passed in rather than re-read here.
     *
     * **The writable document URI is derived HERE, once, as [performAccept]
     * does.** The ordinary tag-only leg (and [revertMixedFields]'s tag leg,
     * which shares this derivation) must not dispatch to `song.uri`: for a
     * MediaStore-origin row that stays `content://media` for playback and is not
     * itself tag-writable, so every such revert would fail closed with
     * [WriteBackOutcome.AbortedWriteFailed]. The song is loaded and the writable
     * SAF tree document URI derived via
     * [com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch.deriveDocumentUri]
     * and threaded into [fieldRevertOrchestrator]. A `null` derivation (missing
     * `(parentDocId, fileName)` coordinates, or `buildDocumentUriUsingTree`
     * failing) fails closed as [performAccept] does:
     * [WriteVisibleState.RetryableFailure]([RETRY_MESSAGE]). A missing song row
     * maps to [SONG_MISSING_MESSAGE], the same disposition the tag-leg
     * orchestrator's [FieldRevertOutcome.SongMissing] produces.
     *
     * **Write-grant refusal before any leg runs.** When the folder grant cannot
     * carry a write, [WriteVisibleState.GrantReadOnly] is returned before either
     * leg is dispatched, so nothing is touched.
     */
    private suspend fun dispatchFieldRevert(songId: Long, fields: Set<EnrichmentField>, row: EnrichmentEntity?): WriteVisibleState {
        val parentDocumentUri = parentDocumentUriFor(songId)
        if (parentDocumentUri != null) {
            SharedApplyDispatch.checkWriteGrant(hasWritableTreeGrant, parentDocumentUri, TAG)?.let { return it }
        }
        return when {
            parentDocumentUri == null -> WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
            row != null && row.backupTagBlob == null -> revertSidecarArtOnly(songId, parentDocumentUri)
            row != null && EnrichmentField.ART in fields && row.artIsSidecarCarried() ->
                revertMixedFields(songId, fields, parentDocumentUri)
            else -> {
                val song = songDao.findSongById(songId)
                    ?: return WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
                val documentUri = SharedApplyDispatch.deriveDocumentUri(
                    songUri = song.uri,
                    parentDocId = song.parentDocId,
                    fileName = song.fileName,
                    parentDocumentUri = parentDocumentUri,
                    songId = songId,
                    logTag = TAG,
                ) ?: return WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
                when (
                    val outcome =
                        fieldRevertOrchestrator.revertFields(songId, fields, parentDocumentUri, documentUri, song)
                ) {
                    is FieldRevertOutcome.Reverted -> WriteVisibleState.Applied
                    FieldRevertOutcome.NothingToRevert -> WriteVisibleState.Idle
                    FieldRevertOutcome.SongMissing -> WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
                    FieldRevertOutcome.MergeFailed -> WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
                    is FieldRevertOutcome.WriteBackFailed -> classifyWriteOutcome(outcome.outcome)
                }
            }
        }
    }

    /**
     * The MIXED-carrier leg both [revertFields] and [revertWholeSong] reach via
     * [dispatchFieldRevert]: ART is among [fields] AND
     * [EnrichmentEntity.artIsSidecarCarried] for this row. Splits [fields] into
     * `fields - ART` (the ordinary tag-field leg, run FIRST: a field revert
     * touching TITLE/ARTIST can still re-key `songId`, so the sidecar leg below
     * must operate at whatever id the tag leg landed at) and `{ART}` (the sidecar
     * leg). If `fields - ART` is empty (a pure `{ART}` request against a mixed
     * row), the tag leg is skipped and this is exactly the sidecar-only outcome.
     * [combineRevertLegs] folds the two legs toward the worse outcome.
     *
     * The tag leg derives its own writable document URI the same way
     * [dispatchFieldRevert]'s ordinary leg does, rather than dispatching
     * `song.uri` directly. The [com.voxmachinaaudio.player.data.db.SongEntity]
     * this leg reads to derive
     * [documentUri][com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch.deriveDocumentUri]
     * is threaded straight into [FieldRevertOrchestrator.revertFields] below, so
     * that orchestrator does not re-read it.
     */
    private suspend fun revertMixedFields(songId: Long, fields: Set<EnrichmentField>, parentDocumentUri: Uri): WriteVisibleState {
        val tagFields = fields - EnrichmentField.ART
        var finalSongId = songId
        val tagState: WriteVisibleState? = if (tagFields.isEmpty()) {
            null
        } else {
            val song = songDao.findSongById(songId)
            val documentUri = song?.let {
                SharedApplyDispatch.deriveDocumentUri(
                    songUri = it.uri,
                    parentDocId = it.parentDocId,
                    fileName = it.fileName,
                    parentDocumentUri = parentDocumentUri,
                    songId = songId,
                    logTag = TAG,
                )
            }
            if (song == null) {
                WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
            } else if (documentUri == null) {
                WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
            } else {
                when (val outcome = fieldRevertOrchestrator.revertFields(songId, tagFields, parentDocumentUri, documentUri, song)) {
                    is FieldRevertOutcome.Reverted -> {
                        finalSongId = outcome.outcome.songId
                        WriteVisibleState.Applied
                    }
                    FieldRevertOutcome.NothingToRevert -> WriteVisibleState.Idle
                    FieldRevertOutcome.SongMissing -> WriteVisibleState.DoNotRetryFailure(SONG_MISSING_MESSAGE)
                    FieldRevertOutcome.MergeFailed -> WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
                    is FieldRevertOutcome.WriteBackFailed -> classifyWriteOutcome(outcome.outcome)
                }
            }
        }
        val sidecarState = revertSidecarArtOnly(finalSongId, parentDocumentUri)
        return if (tagState == null) sidecarState else combineRevertLegs(tagState, sidecarState)
    }

    /**
     * The mixed-carrier CARRIER discriminator for the ART leg, independent of
     * whether a text-tag leg was also written on this row.
     * [EnrichmentEntity.backupTagBlob] `== null` names only "no tag leg to
     * revert"; it says nothing about whether ART was accepted through the SIDECAR
     * carrier ([ArtCarrierDetector.ArtCarrier.Sidecar]) or the EMBEDDED one. This
     * reads the same marker [recordSidecarArtAppliedHistory] stamps at accept
     * time: [EnrichmentEntity.appliedFieldsJson]'s ART key
     * ([EnrichmentField.ART.name.lowercase]) holding exactly
     * [SIDECAR_ART_APPLIED_MARKER], rather than re-deriving the carrier from disk
     * (which [artCarrierDetector] answers at accept time only).
     *
     * Fails CLOSED (`false`) on a missing or unparseable
     * [EnrichmentEntity.appliedFieldsJson]: an ambiguous/corrupt overlay routes
     * to the ordinary tag-only path, which fails honestly on its own terms,
     * rather than guessing a carrier from bad data.
     */
    private fun EnrichmentEntity.artIsSidecarCarried(): Boolean {
        val json = appliedFieldsJson ?: return false
        return try {
            JSONObject(json).optString(EnrichmentField.ART.name.lowercase(), "") == SIDECAR_ART_APPLIED_MARKER
        } catch (e: JSONException) {
            false
        }
    }

    /**
     * Folds two independently-run revert legs' [WriteVisibleState]s toward
     * whichever is WORSE, the same "worst outcome wins, `Idle`/absent never masks
     * a real result" discipline as [combineArtAndTextOutcomes] on the accept side.
     * Ranking, most severe first: [WriteVisibleState.DoNotRetryFailure] >
     * [WriteVisibleState.RetryableFailure] > [WriteVisibleState.Applied] >
     * [WriteVisibleState.Idle]. Ties keep [a]. [WriteVisibleState.InFlight] never
     * reaches here (both callers pass a leg's own terminal outcome); it is ranked
     * lowest defensively, so an accidental call degrades to "picks the other
     * leg" instead of throwing.
     *
     * **Tie-message fold.** On a tie between two [WriteVisibleState.DoNotRetryFailure]
     * legs where [a] (the tag leg) carries [NO_RETRY_MESSAGE]/[SONG_MISSING_MESSAGE]
     * ("the file was left untouched") while [b] (the sidecar leg) carries
     * [CHANGED_UNVERIFIED_MESSAGE] (e.g. its [SidecarRevertOutcome.SwapOrphaned]),
     * the leg reporting a real change wins: "left untouched" must never surface
     * over a sibling leg that changed a file.
     *
     * **Write-grant refusal.** A [WriteVisibleState.GrantReadOnly] refusal is
     * returned before any leg runs, so it never reaches this fold.
     */
    private fun combineRevertLegs(a: WriteVisibleState, b: WriteVisibleState): WriteVisibleState {
        val severityA = revertLegSeverity(a)
        val severityB = revertLegSeverity(b)
        return when {
            severityA > severityB -> a
            severityB > severityA -> b
            a is WriteVisibleState.DoNotRetryFailure && b is WriteVisibleState.DoNotRetryFailure &&
                a.message != CHANGED_UNVERIFIED_MESSAGE && b.message == CHANGED_UNVERIFIED_MESSAGE -> b
            else -> a
        }
    }

    private fun revertLegSeverity(state: WriteVisibleState): Int = when (state) {
        is WriteVisibleState.DoNotRetryFailure, is WriteVisibleState.GrantReadOnly -> 3
        is WriteVisibleState.RetryableFailure -> 2
        WriteVisibleState.Applied, is WriteVisibleState.AppliedWithNote -> 1
        WriteVisibleState.Idle, WriteVisibleState.InFlight -> 0
    }

    /**
     * Reverts a sidecar-only anchoring row (no text-tag backup exists; see
     * [recordSidecarArtAppliedHistory] and [EnrichmentEntity.backupTagBlob]).
     * Locates the currently-written sidecar via [sidecarArtLocator], then:
     *  - If a [com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity]
     *    exists at the sidecar's folder location (the accept was a
     *    CONFLICT-replace over a pre-existing sidecar), [sidecarArtWritePort]'s
     *    [SidecarArtWritePort.revert] restores the original bytes.
     *  - If [SidecarArtWritePort.revert] reports [SidecarRevertOutcome.NoBackupAvailable]
     *    (the accept was a FILL, so no pre-existing file was ever at risk), the
     *    revert deletes the sidecar this accept created
     *    ([SidecarArtWritePort.deleteFill]).
     *
     * On a successful undo, prunes this leg's own ART key out of the row's
     * applied overlay ([clearSidecarArtAppliedRecord]); a MIXED row means this
     * cannot be an unconditional whole-overlay null.
     */
    private suspend fun revertSidecarArtOnly(songId: Long, parentDocumentUri: Uri): WriteVisibleState {
        val existing = sidecarArtLocator.find(parentDocumentUri)
            ?: run {
                Log.w(TAG, "revertSidecarArtOnly: no sidecar file found for songId=$songId at $parentDocumentUri — nothing on disk to revert")
                return WriteVisibleState.Idle
            }
        val state = when (
            val outcome = sidecarArtWritePort.revert(parentDocumentUri, existing.uri, existing.displayName, existing.mimeType)
        ) {
            is SidecarRevertOutcome.Success -> WriteVisibleState.Applied
            SidecarRevertOutcome.NoBackupAvailable -> {
                // FILL case: nothing was ever backed up; the revert is deleting the
                // file this accept created (SidecarArtWritePort.deleteFill).
                if (sidecarArtWritePort.deleteFill(existing.uri)) {
                    WriteVisibleState.Applied
                } else {
                    WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
                }
            }
            SidecarRevertOutcome.AbortedWriteFailed -> WriteVisibleState.RetryableFailure(RETRY_MESSAGE)
            // The original sidecar WAS removed and a temp survives — the file
            // DID change; never the "left untouched" message.
            is SidecarRevertOutcome.SwapOrphaned -> WriteVisibleState.DoNotRetryFailure(CHANGED_UNVERIFIED_MESSAGE)
        }
        if (state == WriteVisibleState.Applied) {
            clearSidecarArtAppliedRecord(songId)
        }
        return state
    }

    /**
     * Prunes ONLY [EnrichmentField.ART]'s own key out of [songId]'s applied
     * overlay after a successful [revertSidecarArtOnly]. The row is KEPT
     * (backup-anchor stamp, if any, survives), the same "keeps the row" posture
     * [RevertOrchestrator.revertRow] documents for the tag-write path.
     *
     * **Prune, not an unconditional whole-overlay null.** This method is also
     * the sidecar leg of a MIXED row's [revertFields]
     * ([EnrichmentEntity.artIsSidecarCarried]), whose overlay carries other,
     * untouched tag-field keys (e.g. `"title"`) this leg must not erase. On a
     * pure sidecar-only row ART is the only key, so pruning it leaves the object
     * empty, which [pruneArtKey] collapses to `null`. When this runs as part of a
     * whole-song mixed revert, the tag leg has typically already nulled the
     * overlay first; pruning a key out of an already-`null` JSON is a safe no-op
     * ([pruneArtKey]'s contract), so the whole-song case still ends at the same
     * fully-cleared overlay.
     */
    private suspend fun clearSidecarArtAppliedRecord(songId: Long) {
        val row = enrichmentDao.findBySongId(songId) ?: return
        val artKey = EnrichmentField.ART.name.lowercase()
        enrichmentDao.upsert(
            row.copy(
                appliedFieldsJson = pruneArtKey(row.appliedFieldsJson, artKey),
                appliedProvenanceJson = pruneArtKey(row.appliedProvenanceJson, artKey),
            ),
        )
        enrichmentDao.stampReverted(songId, clock())
    }

    /** Removes [key] from the JSON object string [json], returning the
     *  residual JSON, or `null` if [json] is `null`/blank/unparseable, OR if
     *  removing [key] leaves the object empty — same small prune convention
     *  [FieldRevertOrchestrator.pruneJsonKeys] uses (flat JSON object keyed
     *  by [EnrichmentField.name] lowercased), kept as its own local copy
     *  here (that function is `private` to its own class) rather than
     *  promoted to shared visibility for this one caller. */
    private fun pruneArtKey(json: String?, key: String): String? {
        if (json.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(json)
            obj.remove(key)
            if (obj.length() == 0) null else obj.toString()
        } catch (e: JSONException) {
            null
        }
    }

    companion object {
        private const val TAG = "EnrichmentReviewViewModel"

        /** Pixel size of the archive front-cover derivative that replaces an
         *  original front over the embedded-picture budget. */
        private const val FIT_FRONT_SIZE = 1200

        const val RETRY_MESSAGE = "Couldn't save this change."
        const val NO_RETRY_MESSAGE = "Couldn't save this safely — the file was left untouched."
        const val SONG_MISSING_MESSAGE = "Couldn't save this safely — the file was left untouched."
        const val ENCODER_UNAVAILABLE_MESSAGE = "Couldn't save this safely — the file was left untouched."

        /** The note on [WriteVisibleState.AppliedWithNote], and the single-accept toast: the tags landed, the cover art leg failed. */
        const val TAGS_SAVED_COVER_KEPT_MESSAGE = "Tags saved. The cover stays as it was."

        /** The toast for a save whose tags all landed. */
        const val TAGS_SAVED_MESSAGE = "Tags saved."

        /** The single-accept toast for a save that only replaced a folder cover image (no tag text written). */
        const val COVER_SAVED_MESSAGE = "Cover saved."

        /** The batch line for [count] songs whose saves only replaced a folder cover image: [COVER_SAVED_MESSAGE] for one, else a count. `null` for none. */
        internal fun coversSavedToast(count: Int): String? = when {
            count <= 0 -> null
            count == 1 -> COVER_SAVED_MESSAGE
            else -> "Covers saved for $count songs."
        }

        /**
         * The one toast line for a batch accept. [total] is the rows whose tags landed
         * ([WriteVisibleState.Applied] or [WriteVisibleState.AppliedWithNote]); [kept] is the
         * rows that landed [WriteVisibleState.AppliedWithNote]. `null` when no row landed; a
         * one-row batch uses the single-accept line for its case.
         */
        internal fun batchSavedToast(total: Int, kept: Int): String? = when {
            total <= 0 -> null
            total == 1 -> if (kept == 1) TAGS_SAVED_COVER_KEPT_MESSAGE else TAGS_SAVED_MESSAGE
            kept <= 0 -> "Tags saved for $total songs."
            kept == total -> "Tags saved for $total songs. Their covers stay as they were."
            kept == 1 -> "Tags saved for $total songs. 1 cover stays as it was."
            else -> "Tags saved for $total songs. $kept covers stay as they were."
        }

        /** Surfaced when a listener's network-egress consent was revoked between
         *  opening the review queue and tapping Accept on an ART row: the
         *  CoverArtArchive re-fetch is refused, never issued with consent OFF, and
         *  the stored original is not read either
         *  ([performAccept]'s ART-block comment). */
        const val EGRESS_CONSENT_REVOKED_MESSAGE = "Couldn't save artwork — network consent is off. Re-enable it to fetch artwork."

        /**
         * [NO_RETRY_MESSAGE]'s "the file was left untouched" is wrong for two
         * outcomes where the file WAS modified: a sidecar SwapOrphaned (the
         * original was removed, a temp survives recovery) and an embedded-art
         * dimension-witness failure (a post-hoc check on an already-landed swap).
         * This is the honest text for that shape: the change happened, it could
         * not be fully verified/completed, and the engine's own
         * crash/mismatch-recovery machinery
         * ([com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort.recoverOrphanedTemps]
         * on the orphan path) resolves it without a listener-initiated retry.
         */
        const val CHANGED_UNVERIFIED_MESSAGE =
            "This change landed but couldn't be fully verified — the app will recover it automatically."

        /** [EnrichmentEntity.appliedFieldsJson]'s value for a SIDECAR-carrier
         *  ART accept — [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity.artLocator]'s
         *  own local-cache path is meaningless once the sidecar file (not a tag
         *  field) is what actually landed; this marker names WHAT happened
         *  distinctly from a text-field's own fetched-string value, for anyone
         *  reading the raw JSON (diagnostics, a future revert-UI surface). */
        internal const val SIDECAR_ART_APPLIED_MARKER = "sidecar"

        /**
         * The guard predicate every accept/batch path filters or guards against.
         * `true` when [candidate] carries more than one surviving release candidate
         * ([EnrichmentVerdictClassifier.EnrichmentVerdict.candidateCount] > 1, the
         * same field [EnrichmentVerdictClassifier.classify] step 2 forces into
         * [EnrichmentVerdictTier.CONTESTED]) AND no [selectedRank] names which
         * candidate the user picked. The per-track picker is the only lawful
         * source of a non-null [selectedRank], so a `candidateCount > 1` row with
         * no pick is never written. Pure, JVM-testable: no I/O, no DAO read (it
         * does not resolve WHICH candidate [selectedRank] names; that is
         * [selectedCandidate]'s job at accept time).
         */
        fun requiresPick(candidate: EnrichmentCandidate, selectedRank: Int? = null): Boolean =
            SharedApplyDispatch.requiresPick(candidate.verdict.candidateCount, selectedRank)

        /**
         * The fields an [EnrichmentCandidate] can actually be accepted on:
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict.fills]
         * ∪ [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdict.conflicts],
         * **∪ ART when [EnrichmentCandidate.isArtOffered].** An art-HAVING song
         * whose fetched cover differs from its own classifies ART as KEEP_MINE
         * (soft field, excluded from both [fills]/[conflicts] by design, never a
         * fork through the CONTESTED tier machinery); this is the ONE function
         * every consumer (this one, the detail screen's toggle render at
         * [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen],
         * and [performAccept]'s field-set upstream callers) reads to decide "is
         * ART actionable": a shared derivation, never independently recomputed at
         * each site.
         *
         * KEEP_MINE/NO_OP fields (other than the ART-offered case above) are never
         * actionable; the Verdict Detail screen renders them "not checked" or
         * "checked, nothing found". **DISC/TRACK are not unconditionally in this
         * set**: they carry a live MusicBrainz producer
         * ([com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons])
         * and classify FILL (hence actionable) like any other soft field whenever
         * a confident position was fetched.
         */
        fun actionableFields(candidate: EnrichmentCandidate): Set<EnrichmentField> {
            val fillsAndConflicts = (candidate.verdict.fills + candidate.verdict.conflicts).toSet()
            return if (candidate.isArtOffered) fillsAndConflicts + EnrichmentField.ART else fillsAndConflicts
        }

        /**
         * FILL fields default ON; CONFLICT fields default OFF. Pure,
         * JVM-testable.
         *
         * **ART is ALWAYS default-OFF, even when classified FILL.** Accepting an
         * EMBEDDED-carrier ART field replaces the file's ENTIRE picture section
         * (any back-cover/booklet pictures included), not a single tag value, a
         * materially more destructive action than any other field this classifier
         * marks FILL. [EnrichmentVerdictClassifier.classifyField]'s ART comparison
         * can never resolve to CONFLICT (ART is a soft field,
         * [EnrichmentField.ART]`.isHardKey == false`); a differing, art-having
         * candidate resolves to KEEP_MINE, surfaced as an OFFERED opt-in swap via
         * [EnrichmentCandidate.isArtOffered] rather than FILL. Either way ART
         * would otherwise be the one field in this review surface able to silently
         * discard curated art a listener already has if it defaulted ON, so an
         * explicit opt-in tap is required. The field-comparison row's standing
         * disclosure
         * ([com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.ART_REPLACE_EXPLANATION])
         * explains why the toggle starts off.
         *
         * **Identity-coherent FILL: every soft field also defaults OFF when this
         * candidate carries an UNRESOLVED hard-key conflict
         * (`verdict.conflicts.isNotEmpty()`).** AcoustID resolves to exactly ONE
         * recording identity per candidate; [EnrichmentCandidate.candidates] is
         * release-scoped, title/artist invariant across editions. When the file's
         * own hard-key title/artist DIFFER from that identity's (a hard-key
         * CONFLICT; [classifyField][com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.classifyField]
         * only ever produces CONFLICT on a hard key), the candidate's SOFT fills
         * (genre/isrc/composer/etc.) are identity-suspect: they belong to the
         * matched identity, not the file's kept one, and filling them by default
         * would graft the matched identity's soft data onto the file's kept
         * hard keys. The [identitySuspect] gate below sets EVERY field's default
         * (soft AND hard) to OFF on such a row, so a hard-key-conflicted row fills
         * nothing by default. **The fields stay fully TOGGLE-ABLE**: [toggleField]
         * never consults this function's default once a song is `touched`
         * ([fieldAcceptStateFor]'s `touched == null` branch), so a listener who
         * resolves the identity or explicitly opts a soft field in, with the
         * conflict visible in the detail screen, can still do so. A non-conflict
         * row (`conflicts.isEmpty()`) is unaffected: `identitySuspect` is `false`
         * and every FILL field defaults ON.
         */
        fun defaultFieldAcceptState(candidate: EnrichmentCandidate): Map<EnrichmentField, Boolean> {
            val fills = candidate.verdict.fills.toSet()
            val conflicts = candidate.verdict.conflicts.toSet()
            val identitySuspect = conflicts.isNotEmpty()
            // The ART-offered case joins the same key set actionableFields()
            // computes, so fieldAcceptStateFor's `defaults + touched` merge always
            // has a key to default OFF for it; the `field != ART` clause below
            // already forces it OFF regardless of `fills` membership (ART is never
            // in `fills` for the offered case: it is KEEP_MINE, not FILL).
            val artOffered = if (candidate.isArtOffered) setOf(EnrichmentField.ART) else emptySet()
            return (fills + conflicts + artOffered).associateWith { field ->
                field != EnrichmentField.ART && field in fills && !identitySuspect
            }
        }

        /**
         * The two-bucket outcome taxonomy, bounded to exactly two buckets.
         *
         * Retry-able (transient, a second attempt has a real chance of landing):
         * [WriteBackOutcome.WitnessUnavailable] (witness not wired: "not verified"
         * is not "verified corrupt"), [WriteBackOutcome.AbortedWriteFailed]
         * (temp-write failure, original untouched), and
         * [WriteBackOutcome.AbortedFieldMergeFailed] (a merge failure's causes
         * span the same transient territory).
         *
         * Do-NOT-blind-retry (a bare retry cannot be trusted not to compound the
         * problem): [WriteBackOutcome.AbortedWitnessFailed] (possible corruption),
         * [WriteBackOutcome.SwapOrphaned] (orphaned temp; needs
         * [com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort.recoverOrphanedTemps],
         * not a naive re-dispatch), [WriteBackOutcome.AbortedFencedFormat]
         * (a structural refusal; retrying the same request can never succeed), and
         * [WriteBackOutcome.WriteLandedRebindIncomplete] (the swap physically
         * landed and only the post-swap re-key failed; re-running [performAccept]
         * would write the same change a second time onto an already-changed
         * file). The last two are both "the file DID change" outcomes, grouped
         * with [WriteBackOutcome.SwapOrphaned] as the Discogs sibling
         * ([DiscogsReviewViewModel.classifyWriteOutcome]) groups them.
         */
        // The two arms' outcome-to-type mapping is identical; it lives in
        // [SharedApplyDispatch.classifyWriteOutcome] and this arm delegates with
        // its own message constants.
        fun classifyWriteOutcome(outcome: WriteBackOutcome): WriteVisibleState =
            SharedApplyDispatch.classifyWriteOutcome(
                outcome = outcome,
                retryMessage = RETRY_MESSAGE,
                noRetryMessage = NO_RETRY_MESSAGE,
                changedUnverifiedMessage = CHANGED_UNVERIFIED_MESSAGE,
            )
    }
}

/** Per-row visible write-outcome state (a write is never silently
 *  indistinguishable from not-attempted). [Idle] and [InFlight] are
 *  never persisted, purely in-memory UI state; [Applied]/[AppliedWithNote]/[RetryableFailure]/
 *  [DoNotRetryFailure]/[GrantReadOnly] are the five terminal states a listener can see. */
sealed class WriteVisibleState {
    data object Idle : WriteVisibleState()
    data object InFlight : WriteVisibleState()
    data object Applied : WriteVisibleState()

    /** The tags were saved but one part (the cover) was not; [message] says so.
     *  Leaves the queue as [Applied] does, and is toasted: once for a single accept, once per
     *  batch (see [EnrichmentReviewViewModel.notices]). */
    data class AppliedWithNote(val message: String) : WriteVisibleState()
    data class RetryableFailure(val message: String) : WriteVisibleState()
    data class DoNotRetryFailure(val message: String) : WriteVisibleState()

    /** The folder holding the file was granted for reading only; nothing was
     *  attempted. The row shows [message] with the folder-picker action. */
    data class GrantReadOnly(val message: String) : WriteVisibleState()
}
