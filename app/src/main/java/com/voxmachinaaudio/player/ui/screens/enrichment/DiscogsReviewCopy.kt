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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.ui.graphics.Color
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsApplyMode
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFetchStage
import com.voxmachinaaudio.player.data.enrichment.discogs.discogsConfidenceTier
import com.voxmachinaaudio.player.ui.theme.TierConfirmed
import com.voxmachinaaudio.player.ui.theme.TierNoMatch
import com.voxmachinaaudio.player.ui.theme.TierPossibleMatch
import com.voxmachinaaudio.player.ui.theme.TierWeakMatch

/**
 * User-facing copy for the Discogs spoke.
 *
 * **Mirrors [EnrichmentReviewCopy]'s own discipline:** no internal/doctrine
 * term ("enrichment / candidate / stage / provenance / CL-INV") ever reaches
 * a string literal here; "Discogs" is the one public source name this file
 * exists to speak plainly ("Discogs" is a real third-party service name and
 * stays literal).
 */
object DiscogsReviewCopy {
    const val SETTINGS_PAGE_TITLE = "DISCOGS"

    /**
     * Feature summary: what the Discogs (text-tag) path does, the database
     * it draws on (named explicitly, mirroring
     * [EnrichmentReviewCopy.FEATURE_SUMMARY_HEADER]'s own "name the
     * database" directive), and an unambiguous privacy declaration. Renders
     * ABOVE the egress-consent toggle, mirroring
     * [EnrichmentReviewCopy.FEATURE_SUMMARY_HEADER]'s own placement on the
     * AcoustID spoke (both spokes read
     * header → full feature description → fenced-format disclosure →
     * toggle(s) → trimmed inline consent line beneath the toggle). The one
     * difference on this spoke: [ACOUSTID_FIRST_ADVICE] sits between the
     * fenced-format disclosure and the toggle.
     *
     * "Label, catalog number, country,
     * year, and more" names a representative, non-exhaustive slice of
     * [fieldLabel]'s own full field set (ALBUM/ALBUM_ARTIST/YEAR/LABEL/
     * CATALOG_NUMBER/GENRE plus everything [EnrichmentReviewCopy.fieldLabel]
     * carries via delegation: RELEASE_DATE/STYLE/COUNTRY/BARCODE/MEDIA/
     * COMPOSER/PRODUCER/ENGINEER/MIXER, and TITLE/ARTIST/TRACK/DISC on a
     * confident track match).
     */
    const val FEATURE_SUMMARY_HEADER =
        "The Engine matches each song by its existing tags and fills in missing release " +
            "details — label, catalog number, country, year, and more — from the Discogs " +
            "release database. Only the artist and album already in your tags are ever sent; " +
            "no audio, no acoustic signature, and nothing else about you is collected or " +
            "transmitted. Every match is reviewed before it touches a file, and every one of " +
            "these changes can be undone."

    /**
     * Advice line shown in bold on the Discogs settings screen between the
     * fenced-format disclosure and the consent toggle, whether or not consent
     * is on. "Identify" here names the AcoustID identification action, not a
     * claim Discogs makes. [NO_MATCH_CAUSE_EXPLANATION] gives related advice
     * reactively, after a lookup finds no match.
     */
    const val ACOUSTID_FIRST_ADVICE =
        "Discogs matches only as well as your tags. For the best results, identify your songs " +
            "with AcoustID first, then fill in release details from Discogs."

    /** The dedicated Discogs egress-consent toggle + its INLINE
     *  disclosure (structural requirement: reachable directly beside the
     *  toggle, mirrors [EnrichmentReviewCopy.EGRESS_CONSENT_TOGGLE_TITLE]/
     *  `EGRESS_CONSENT_DISCLOSURE`'s own placement discipline).
     *
     *  **Trimmed:** the full "what/why/reviewed/undo"
     *  story lives above the toggle in [FEATURE_SUMMARY_HEADER]; this
     *  inline line stays load-bearing on its own (still names what leaves
     *  the device, standalone, without requiring the summary above to be
     *  read first) but does not repeat the review/undo sentence the
     *  summary already carries. */
    const val EGRESS_CONSENT_TOGGLE_TITLE = "Look up releases on Discogs"
    const val EGRESS_CONSENT_DISCLOSURE =
        "The Engine sends only the artist and album already in your tags to Discogs — never " +
            "audio, never an acoustic signature. Cover art shown for reference is never saved " +
            "to your library."

    const val REVIEW_QUEUE_ENTRY_TITLE = "Review Discogs matches"
    const val REVIEW_QUEUE_ENTRY_SUBTITLE = "See what Discogs returned for each song and rule what to keep."
    const val REVIEW_QUEUE_SCREEN_TITLE = "DISCOGS MATCHES"

    /**
     * The Discogs folder-scope copy. Mirrors
     * [EnrichmentReviewCopy.FINGERPRINT_SCOPE_ENTRY_ROW_TITLE]/
     * `fingerprintScopeEntrySubtext`/`FINGERPRINT_SCOPE_SCREEN_TITLE`/
     * `fingerprintScopeSummaryLine`/`FINGERPRINT_SCOPE_BLOCKLIST_DISCLOSURE`/
     * `FINGERPRINT_SCOPE_REINCLUDE_SWEEPBACK_DISCLOSURE`: the SAME shapes,
     * reworded for the Discogs LOOKUP framing (the folder-scope copy never
     * says "listened to"/"identify", which is the AcoustID audio-fingerprint
     * voice; Discogs looks up existing TEXT tags, never audio. The one
     * exception is [ACOUSTID_FIRST_ADVICE], which uses "identify" only to
     * name the AcoustID action). Passed as
     * [FingerprintScopeScreen][com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen]'s
     * own optional copy parameters (that composable's own class KDoc "Reused
     * verbatim for the Discogs folder-scope" section).
     */
    const val FOLDER_SCOPE_ENTRY_ROW_TITLE = "Folders to look up"
    const val FOLDER_SCOPE_ENTRY_SUBTEXT_ALL = "All library folders"
    fun folderScopeEntrySubtext(inScope: Int, total: Int): String =
        if (inScope >= total) FOLDER_SCOPE_ENTRY_SUBTEXT_ALL else "$inScope of $total folders"

    const val FOLDER_SCOPE_SCREEN_TITLE = "FOLDERS TO LOOK UP"
    fun folderScopeSummaryLine(inScope: Int, total: Int): String =
        "Looking up $inScope of $total folder${if (total == 1) "" else "s"}"

    const val FOLDER_SCOPE_BLOCKLIST_DISCLOSURE =
        "New folders are looked up by default. Uncheck one to exclude it."
    const val FOLDER_SCOPE_REINCLUDE_SWEEPBACK_DISCLOSURE =
        "Turning a folder back on can also turn on loose files stored directly in a folder further up the tree."

    /** The Discogs-voice equivalent of
     *  [FingerprintScopeScreen][com.voxmachinaaudio.player.ui.screens.enrichment.FingerprintScopeScreen]'s
     *  own `FINGERPRINT_SCOPE_OPAQUE_SUBTITLE`, which reads "Always listened to",
     *  the audio-fingerprint voice this file's own class KDoc already bans
     *  ("never 'listened to'... Discogs looks up existing TEXT tags, never
     *  audio"). For the SAME opaque
     *  "Other Sources" node (files this pass never surfaces because it
     *  needs BOTH artist and album, not because a listener excluded them). */
    const val FOLDER_SCOPE_OPAQUE_SUBTITLE = "Always looked up"

    /** Discogs review queue ONLY, per
     *  Discogs' own API Terms of Service (attribution). Split into a plain-text prefix and
     *  a tappable link label, mirroring [AcoustIdSubmissionScreen][com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionScreen]'s
     *  own "acoustid.org" `TextButton`/`LocalUriHandler` link affordance. */
    const val DATA_PROVIDED_BY_PREFIX = "Data provided by"
    const val DISCOGS_LINK_LABEL = "Discogs"
    const val DISCOGS_URL = "https://www.discogs.com"

    /**
     * **The attribution must link
     * to the specific page holding the data, not the homepage.** The
     * detail screen (exactly ONE release in scope) links its own
     * attribution here instead of [DISCOGS_URL]. The review QUEUE has no
     * single release in scope (many rows, many candidates); its own
     * top-banner attribution stays [DISCOGS_URL] (the source's own home,
     * an honest "many items, no one page" disclosure); a per-release link
     * belongs where exactly one release is actually shown, which is the
     * detail screen this function serves.
     */
    fun releaseUrl(discogsReleaseId: Long): String = "https://www.discogs.com/release/$discogsReleaseId"

    const val EMPTY_QUEUE_MESSAGE = "No Discogs matches yet."

    /** The right-pane placeholder,
     *  mirrors
     *  [EnrichmentReviewCopy.SELECT_SONG_PLACEHOLDER]/`RIGHT_PANE_RESOLVING`/
     *  `RIGHT_PANE_NO_QUEUE`'s own three-way split (selectable / still
     *  resolving / genuinely none). A two-way split would read
     *  "No Discogs matches yet" even while the left pane had rows still
     *  in flight (a false-zero). */
    const val SELECT_SONG_PLACEHOLDER = "Select a song from the list to see its Discogs match."
    const val RIGHT_PANE_RESOLVING = "Still searching Discogs…"
    const val RIGHT_PANE_NO_QUEUE = "Nothing to review right now."
    const val JOINT_REQUIREMENT_HINT =
        "No matches yet — turn on \"$EGRESS_CONSENT_TOGGLE_TITLE\" above to let the Engine look."

    const val EXACT_MATCH_LABEL = "Exact match"
    const val POSSIBLE_MATCH_LABEL = "Possible match"
    const val ACCEPT_LABEL = "Fill in"
    const val NOTHING_TO_FILL_LABEL = "Already complete"

    /** The tap acknowledgment for
     *  [com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Idle]
     *  after an Accept dispatch (the live re-derive found nothing
     *  left to fill, e.g. AcoustID already filled the same field between
     *  this row's last render and the tap). Rendering NOTHING would make
     *  the tap look like a dropped touch; mirrors the OTHER
     *  [WriteVisibleState] branches' own always-render-something posture.
     *
     *  Vocabulary unified with
     *  [NOTHING_TO_FILL_LABEL] ("Already complete"): repeating "filled" twice
     *  would diverge from its sibling state's own "complete" framing for the
     *  SAME underlying condition (nothing left to fill). */
    const val NOTHING_LEFT_TO_FILL_MESSAGE = "Already complete — nothing to change."

    /** Stage-specific in-pipeline progress label — mirrors
     *  [EnrichmentReviewCopy.resolvingLabel]'s own per-stage shape. */
    fun resolvingLabel(stage: DiscogsFetchStage): String = when (stage) {
        DiscogsFetchStage.SEARCH -> "Searching Discogs…"
        DiscogsFetchStage.RESOLVE -> "Fetching details…"
        DiscogsFetchStage.DONE, DiscogsFetchStage.FAILED -> "Checking…"
    }

    /**
     * Plain-English label for [EnrichmentField], the fields Discogs'
     * review surface covers (ALBUM/ALBUM_ARTIST/YEAR, LABEL/CATALOG_NUMBER/GENRE,
     * TITLE/ARTIST/TRACK/DISC on a confident track match, and
     * RELEASE_DATE/STYLE/COUNTRY/BARCODE/MEDIA/COMPOSER/PRODUCER/ENGINEER/MIXER).
     * The six explicit cases above stay the local
     * override (this file's own class KDoc: Discogs review voice, not the
     * AcoustID one); every field NOT explicitly overridden here, including
     * all nine later additions, delegates to
     * [EnrichmentReviewCopy.fieldLabel], the single canonical label lookup
     * that hub function's own KDoc already claims to be ("any future
     * surface would use, never duplicated").
     *
     * A raw `field.name.lowercase().replaceFirstChar(titlecase)` fallback would
     * render `EnrichmentField.RELEASE_DATE` as
     * the ungainly literal "Release_date". Delegating
     * to [EnrichmentReviewCopy.fieldLabel], which already carries explicit,
     * human-legible cases for all nine, avoids
     * duplicating the label text a second time in this file.
     */
    fun fieldLabel(field: EnrichmentField): String = when (field) {
        EnrichmentField.ALBUM -> "Album"
        EnrichmentField.ALBUM_ARTIST -> "Album Artist"
        EnrichmentField.YEAR -> "Year"
        EnrichmentField.LABEL -> "Label"
        EnrichmentField.CATALOG_NUMBER -> "Catalog Number"
        EnrichmentField.GENRE -> "Genre"
        else -> EnrichmentReviewCopy.fieldLabel(field)
    }

    const val WEAK_MATCH_LABEL = "Weak match"

    /** **The No-Match
     *  bucket's own label**, mirroring [EnrichmentReviewCopy.tierCopy]'s own
     *  `SILENT -> "No match"` verbatim (this file's own class KDoc register
     *  discipline). */
    const val NO_MATCH_LABEL = "No match"

    /** Relevance confidence label (CL-INV-9: "the review UI MUST surface a
     *  match-quality signal... never present a bare candidate as if identity
     *  were certain"). Derives via [discogsConfidenceTier], the SINGLE
     *  source of truth for the `isExactMatch`-first / `relevance >= 0.6`
     *  banding; the 0.6 threshold literal lives in exactly ONE place
     *  ([discogsConfidenceTier]'s own body), not repeated here and again in
     *  [confidenceColor].
     *
     *  **[hasCandidates].** Defaults `true`;
     *  `false` (a genuine no-match row) reads
     *  [NO_MATCH_LABEL] instead. */
    fun confidenceLabel(relevance: Double, isExactMatch: Boolean, hasCandidates: Boolean = true): String =
        when (discogsConfidenceTier(relevance, isExactMatch, hasCandidates)) {
            DiscogsConfidenceTier.EXACT -> EXACT_MATCH_LABEL
            DiscogsConfidenceTier.POSSIBLE -> POSSIBLE_MATCH_LABEL
            DiscogsConfidenceTier.WEAK -> WEAK_MATCH_LABEL
            DiscogsConfidenceTier.NO_MATCH -> NO_MATCH_LABEL
        }

    /**
     * The confidence pill's own color, three-way
     * distinct so the tiers read apart at a glance, not only by label text.
     * Derives via
     * [discogsConfidenceTier], the SAME single source of truth
     * [confidenceLabel] derives through, so a label and a color that
     * disagree on which tier a candidate falls in are structurally
     * impossible (both key off the ONE banding function).
     *
     * **[hasCandidates]**, same default/behavior as [confidenceLabel];
     * `false` reads [TierNoMatch] (the AcoustID sibling's own no-match color,
     * reused verbatim).
     */
    fun confidenceColor(relevance: Double, isExactMatch: Boolean, hasCandidates: Boolean = true): Color =
        when (discogsConfidenceTier(relevance, isExactMatch, hasCandidates)) {
            DiscogsConfidenceTier.EXACT -> TierConfirmed
            DiscogsConfidenceTier.POSSIBLE -> TierPossibleMatch
            DiscogsConfidenceTier.WEAK -> TierWeakMatch
            DiscogsConfidenceTier.NO_MATCH -> TierNoMatch
        }

    /**
     * The confidence filter-chip label. Reuses [EXACT_MATCH_LABEL]/[POSSIBLE_MATCH_LABEL]/
     * [WEAK_MATCH_LABEL] verbatim, the SAME full "Exact match"/"Possible
     * match"/"Weak match" text [confidenceLabel]'s own per-row pill already
     * speaks, so the chip and the pill it filters never diverge in wording.
     * The short bare-noun forms ("Exact"/"Possible"/"Weak") would read out of
     * register against the AcoustID sibling's own tier chips (`"Strong
     * match · N"`,
     * [com.voxmachinaaudio.player.ui.components.EnrichmentTierChipRow]'s
     * own class KDoc). `null` = the "All" chip.
     */
    fun confidenceTierChipLabel(tier: DiscogsConfidenceTier?): String = when (tier) {
        null -> "All"
        DiscogsConfidenceTier.EXACT -> EXACT_MATCH_LABEL
        DiscogsConfidenceTier.POSSIBLE -> POSSIBLE_MATCH_LABEL
        DiscogsConfidenceTier.WEAK -> WEAK_MATCH_LABEL
        // FC-6/FC-4 — the "No Match" filter chip, same [NO_MATCH_LABEL] the
        // per-row pill speaks (confidenceLabel), so the chip and the pill it
        // filters never diverge in wording, same discipline as the other
        // three tiers above.
        DiscogsConfidenceTier.NO_MATCH -> NO_MATCH_LABEL
    }

    // Master→detail copy. Mirrors EnrichmentReviewCopy's own
    // vocabulary for the shared concepts (Accept/Retain/Checking/edition
    // picker) so the two review surfaces read as one consistent voice, per
    // this file's own class KDoc discipline.

    /**
     * Detail screen: mirrors [EnrichmentReviewCopy.KEEP_AS_IS_LABEL]/
     * `CHECKING_LABEL`'s own SHAPE (structurally the same "Retain Current" /
     * "Checking…" states), but [acceptLabel]/[DETAIL_APPLIED_LABEL]/[APPLIED_LABEL]/
     * [RETRY_ACTION_LABEL] are an INTENTIONAL fill-vocabulary divergence, not
     * a verbatim mirror. This surface
     * speaks the queue row's own "fill in" verb by default, never AcoustID's
     * "Applied"/"Replacement(s)" vocabulary wholesale.
     *
     * **A toggled-ON conflict field genuinely IS a replace.** The six read-back
     * fields have a listener-ratified, edition-gated CONFLICT-overwrite toggle
     * (class KDoc on [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate.conflictFields]),
     * and understating a replace
     * as a plain "fill in" mislabels a destructive action. [acceptLabel] (the
     * live CTA the listener reads and consents to BEFORE tapping) takes an
     * explicit `conflictCount`, derived at the ONE call site that knows the
     * live toggle state
     * ([com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen],
     * `effectiveCandidate.conflictFields.count { fieldAcceptState[it] ==
     * true }`), and names the replace whenever that count is non-zero: "Fill
     * in N, replace M" (mixed), "Replace N" (conflict-only), or the
     * plain "Fill in N" (no conflicts toggled on, the common case).
     *
     * **The POST-write acknowledgment
     * is a CONSTANT ([DETAIL_APPLIED_LABEL]), NOT a recomputed count.** Naming
     * the replace belongs at the decision (the CTA above), not after the fact:
     * a recomputed post-write count goes stale the instant a toggle, repick,
     * or Retain tap changes the map, silently rewriting the acknowledgment of
     * an already-landed write (that function's own KDoc). The queue row's own
     * quick-accept ([ACCEPT_LABEL]/[APPLIED_LABEL]) never
     * dispatches a conflict field at all (its default toggle map is
     * fillable-on/conflict-off with no per-field toggle UI), so its plain
     * "Fill in"/"Filled in" stays honest without a count.
     */
    const val KEEP_AS_IS_LABEL = "Retain Current"

    /** The "Fill in N field(s)" shape
     *  for a purely-fillable dispatch.
     *  [conflictCount] (0 default) is the subset of [count] that is a
     *  toggled-ON CONFLICT-overwrite field, not merely a fill; non-zero
     *  names the replace explicitly rather than folding it into "fill in"
     *  silently (class KDoc above). */
    fun acceptLabel(count: Int, conflictCount: Int = 0): String {
        if (count <= 0) return "Fill in"
        val fillCount = count - conflictCount
        return when {
            conflictCount <= 0 -> "Fill in $count field${if (count == 1) "" else "s"}"
            fillCount <= 0 -> "Replace $conflictCount field${if (conflictCount == 1) "" else "s"}"
            else -> "Fill in $fillCount, replace $conflictCount"
        }
    }
    const val CHECKING_LABEL = "Checking…"

    /** State-true label for the WRITE in-flight state (tags are
     *  being written to the file), distinct from the read-path [CHECKING_LABEL].
     *  The Discogs leg has no revert screen, so there is no RESTORING_LABEL sibling. */
    const val WRITING_LABEL = "Writing"
    const val APPLIED_LABEL = "Filled in"

    /**
     * Mirrors [EnrichmentReviewCopy.SELECT_ALL_FIELDS_LABEL]/
     * `CLEAR_ALL_FIELDS_LABEL` exactly, same shape, same wording (both-legs
     * parity: "select everything" applies to this
     * arm identically).
     */
    const val SELECT_ALL_FIELDS_LABEL = "Select all"
    const val CLEAR_ALL_FIELDS_LABEL = "Clear all"

    /**
     * **The detail-screen Applied
     * acknowledgment is a CONSTANT, not a recomputed count.** A count
     * recomputed live off
     * [DiscogsVerdictDetailScreen][com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsVerdictDetailScreen]'s
     * own toggle state every recomposition would let a post-Applied toggle (or a
     * repick, or a "Retain Current" tap) silently rewrite the acknowledgment
     * of an ALREADY-COMPLETED write: "Filled in 3, replaced 1" could quietly
     * become "Filled in 3," hiding a real overwrite that already touched the
     * file. A constant cannot go stale: the replace is named where it is
     * DECIDED (the live [acceptLabel] CTA the listener consents to before
     * tapping), and this post-write line simply confirms the write landed.
     * Mirrors the AcoustID sibling's own constant
     * [EnrichmentReviewCopy.APPLIED_LABEL] for the identical reason. Neutral
     * between a pure fill and a fill-with-replace, since a completed dispatch
     * may have been either and this line does not count.
     */
    const val DETAIL_APPLIED_LABEL = "Changes applied"
    const val RETRY_ACTION_LABEL = "Retry"

    /** The disabled-Accept hint when
     *  every fillable field has been toggled off (as opposed to [needsPick]/
     *  [NOTHING_TO_FILL_LABEL]'s own DISTINCT disabled-reasons); a listener
     *  who toggles everything off otherwise sees a dead button with no
     *  explanation. */
    const val NEEDS_SELECTION_HINT = "Select at least one field to fill in."

    /** Edition picker — mirrors [EnrichmentReviewCopy.CHOOSE_EDITION_LABEL]/
     *  `CHOOSE_EDITION_EXPLANATION`'s own shape, reworded for Discogs' own
     *  TEXT-row picker (no art tile — [DiscogsEditionPicker][com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker]'s
     *  own class KDoc, "no EnrichmentCoverArt"). */
    const val CHOOSE_EDITION_LABEL = "Multiple releases found"
    const val CHOOSE_EDITION_EXPLANATION = "Choose a release above before accepting."

    /**
     * **The pre-pick "why is
     * everything greyed out" hint, anchored at the TOP of the field list.**
     * Every field toggle is held non-interactive until a multi-candidate
     * song's edition is pinned (the pre-pick lock); the
     * only other explanation lives at the very BOTTOM of the list
     * ([CHOOSE_EDITION_EXPLANATION], beside the disabled Accept button), so without
     * this hint a listener meets a wall of 9-19 disabled rows reading as a broken/inert
     * screen with no reason given until they scroll past all of it. This
     * renders immediately under the edition picker, before the first field
     * section, so the reason precedes the greyed rows it explains. The bottom
     * [CHOOSE_EDITION_EXPLANATION] stays (it explains the disabled Accept
     * specifically); the two are complementary, not duplicative.
     *
     * **Wording.** "Choose a release above" reuses the fixed
     * phrase this file already speaks in [CHOOSE_EDITION_EXPLANATION] /
     * [CONFLICT_NEEDS_PICK_EXPLANATION], rather than a synonym for the identical
     * referent. It avoids "unlock",
     * whose only other tree precedent is the Sanctum easter-egg's gamified
     * achievement vocabulary (off-register for this fidelity-truth surface).
     * The bottom [CHOOSE_EDITION_EXPLANATION] ("...before accepting.")
     * reads as a narrower complement (choose to SEE vs choose before ACCEPT),
     * same verb, no near-duplicate clash. Rendered [DimWhite] (not
     * [WarmWhiteAccent]) for parity with that sibling caption's own weight.
     */
    const val CHOOSE_EDITION_ROWS_LOCKED_HINT =
        "Choose a release above to see its details below."

    /**
     * **The repick-reset
     * confirmation.** Switching editions resets the listener's per-field choices;
     * a SILENT reset would let a deliberately-toggled overwrite
     * vanish and the listener walk away believing their correction
     * landed. This dialog names the toggle-reset-on-repick behavior
     * in the user-facing sense, shown ONLY when the listener has
     * actually touched a field choice AND is switching to a different release
     * (no friction on the common untouched-repick path). Shell mirrors the
     * canonical [com.voxmachinaaudio.player.ui.dialogs.HvcAbsentDialog]
     * pattern (AlertDialog + auramiteBorder + VoxDialogTitle).
     */
    const val REPICK_RESET_DIALOG_TITLE = "SWITCH RELEASE?"
    const val REPICK_RESET_DIALOG_BODY =
        "Switching to a different release clears the field choices you have made " +
            "for this song. You can set them again for the new release."
    const val REPICK_RESET_CONFIRM_LABEL = "Switch release"
    const val REPICK_RESET_CANCEL_LABEL = "Keep current"

    /** No raw `›` glyph
     *  baked into the rendered button text. The row is already a drill-in affordance on its own (tap
     *  anywhere opens detail); a chevron, if ever wanted here, belongs as a
     *  real `Icon` widget the way the app's other drill-in rows render one,
     *  never a literal character inside the string. */
    const val CHOOSE_EDITION_QUEUE_ROW_LABEL = "Choose a release"
    const val SELECTED_MARKER_LABEL = "SELECTED"

    /**
     * The master row's own drill-in cue, MIRRORING
     * [EnrichmentReviewQueueScreen]'s `ReadyQueueRow` `countDetail` shape in
     * full (conflict count takes PRIORITY when non-zero, since a real per-field
     * overwrite decision is more urgent than "N to fill"; then
     * the fill count; [NOTHING_TO_FILL_LABEL] only when both
     * are genuinely zero). Keying on [fillCount]
     * alone would render a conflict-only candidate ([fillCount] `== 0`,
     * [conflictCount] `> 0`) with the SAME "Already complete" text as a
     * genuinely-done one, a false "nothing left to do" signal for a
     * candidate that still has a listener-ratified decision pending.
     *
     * **[hasCandidates], and a nullable return.** A genuine
     * NO_MATCH row ([hasCandidates] `false`) must not fall through to
     * [NOTHING_TO_FILL_LABEL] ("Already complete"), the
     * exact OPPOSITE of the truth ("checked, found nothing" read as
     * "verified fine"). Mirrors the AcoustID sibling's own
     * `ReadyQueueRow` `countDetail` shape
     * (`EnrichmentReviewQueueScreen.kt:733-734`): a zero-count row with
     * nothing genuinely fillable AND nothing genuinely to match against
     * renders `null` here so the caller omits the cue text entirely; the
     * confidence pill (already reading "No match") carries the whole
     * meaning alone. [NOTHING_TO_FILL_LABEL] is reserved for the
     * genuinely-different case: a candidate WITH real Discogs data
     * ([hasCandidates] `true`) whose every field already matches. Defaults
     * `true`. */
    fun rowCueLine(fillCount: Int, conflictCount: Int, hasCandidates: Boolean = true): String? = when {
        conflictCount > 0 -> "$conflictCount conflict${if (conflictCount == 1) "" else "s"}"
        fillCount > 0 -> "$fillCount field${if (fillCount == 1) "" else "s"} to fill"
        !hasCandidates -> null
        else -> NOTHING_TO_FILL_LABEL
    }

    /** The conflict-only queue-row
     *  affordance: routes to the detail screen (the toggle's only home)
     *  rather than a quick-fill that would dispatch nothing (a
     *  conflict field defaults OFF, so a bare quick-accept tap on a
     *  conflict-only row would silently resolve to
     *  [WriteVisibleState.Idle][com.voxmachinaaudio.player.ui.viewmodel.WriteVisibleState.Idle]
     *  with no explanation). */
    const val CONFLICT_REVIEW_LABEL = "Review needed"

    /** Sort dropdown: mirrors [EnrichmentReviewCopy.sortModeLabel] exactly
     *  (same [com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode]
     *  enum, reused verbatim). */
    fun sortModeLabel(mode: com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode): String = when (mode) {
        com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.TITLE -> "Title"
        com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ARTIST -> "Artist"
        com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM -> "Album"
        com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM_ARTIST -> "Album Artist"
        com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.STATUS -> "Status"
    }

    /** Bulk accept — mirrors [EnrichmentReviewCopy.ACCEPT_TIER_LABEL], but
     *  Discogs has no tier to name (class KDoc "no verdict-TIER concept") —
     *  "Fill all shown" names the has-fillable filter [DiscogsReviewViewModel.fillAll][com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]
     *  applies instead of a tier. */
    const val FILL_ALL_LABEL = "Fill all shown"

    /**
     * Even with the `fillAll` pick-awareness, an
     * UNPICKED multi-candidate row is still (correctly) excluded from the
     * sweep. A listener tapping [FILL_ALL_LABEL] with no feedback on scope
     * could believe every visible row was filled when some genuinely
     * weren't; this is the lightweight status line
     * [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.fillAll]
     * sets after dispatch, naming both counts honestly. [skippedNeedsPick]
     * `<= 0` renders the plain "Filling N songs…" form, with no dangling "— 0
     * need a release picked first" clause for the common, nothing-skipped
     * case.
     */
    fun fillAllSummary(dispatched: Int, skippedNeedsPick: Int, mode: DiscogsApplyMode = DiscogsApplyMode.FILL_ONLY): String {
        val verb = if (mode == DiscogsApplyMode.FILL_AND_REPLACE) "Filling and replacing" else "Filling"
        val base = "$verb $dispatched song${if (dispatched == 1) "" else "s"}…"
        return if (skippedNeedsPick <= 0) {
            base
        } else {
            "$base $skippedNeedsPick more need${if (skippedNeedsPick == 1) "s" else ""} a release picked first."
        }
    }

    // The pinned two-mode
    // apply row ("Discogs-ONLY," "labor never reaches the
    // listener," the hard/soft partition).

    /** The pinned row's two mode labels. Short, plain mode names — never a
     *  sentence — mirroring how [confidenceTierChipLabel] keeps its own
     *  filter-chip text terse. */
    const val APPLY_MODE_FILL_ONLY_LABEL = "Fill Only"
    const val APPLY_MODE_FILL_AND_REPLACE_LABEL = "Fill & Replace"

    /** The pinned row's own Apply trigger — mode-aware. [FILL_ALL_LABEL]
     *  ("Fill all shown") is unchanged for [DiscogsApplyMode.FILL_ONLY]; the
     *  Replace form names the act plainly rather than folding it into "fill." */
    fun applyAllLabel(mode: DiscogsApplyMode): String = when (mode) {
        DiscogsApplyMode.FILL_ONLY -> FILL_ALL_LABEL
        DiscogsApplyMode.FILL_AND_REPLACE -> "Fill & replace shown"
    }

    /**
     * **"Inform, never burden": the standing caption shown only
     * while [DiscogsApplyMode.FILL_AND_REPLACE] is the pinned row's live
     * selection**, ahead of the Apply tap (not buried inside the confirm
     * dialog alone). Names the hard/soft boundary in plain terms,
     * "title, artist, and album" rather than the internal `isHardKey` term,
     * so a listener understands, before ever opening the confirm dialog, that
     * those four fields are never part of this sweep and stay a per-song
     * decision.
     *
     * **Scope of the mode selector.** The per-row [ACCEPT_LABEL] ("Fill
     * in") quick-accept ALWAYS stays fill-only; only the bulk
     * [applyAllLabel]`(FILL_AND_REPLACE)` ("Fill & replace shown") honors the
     * pinned mode, and only for the currently-selected tier's own rows. Left
     * unstated, a listener could
     * reasonably read the selected mode as governing every "Fill in" tap on
     * the screen, not just the one bulk button below it. The caption names both:
     * which button the mode governs, and that a per-row tap never overwrites
     * regardless of the pinned selection.
     */
    const val FILL_AND_REPLACE_CAPTION =
        "Tapping \"Fill & replace shown\" below overwrites differing details already in your " +
            "tags, for the songs currently shown. Title, artist, album, and album artist stay " +
            "yours to confirm — those are decided one song at a time. A song's own \"Fill in\" " +
            "tap never overwrites, in either mode."

    /**
     * **The "left for per-file review" signal, named for the
     * listener.** Shown on a queue row (mirrors [MarkerPill][com.voxmachinaaudio.player.ui.components.MarkerPill])
     * whenever [DiscogsReviewCandidate.hardKeyConflictFields][com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate.hardKeyConflictFields]
     * is non-empty AND the pinned row's mode is [DiscogsApplyMode.FILL_AND_REPLACE]
     * — under [DiscogsApplyMode.FILL_ONLY] the hard/soft split carries no
     * extra meaning (nothing in either subset is bulk-touched), so the marker
     * would be noise there. Never names "hard-key" — describes the effect
     * (excluded from the sweep, stays the listener's own per-song call).
     */
    const val HARD_KEY_PER_FILE_MARKER_LABEL = "Kept for individual review"

    // Section grouping,
    // the conflict/overwrite affordance, and the
    // mismatch marker.

    /** The in-list section labels splitting the 15-19-row detail
     *  list into Tier-1 (release facts) / Tier-2 (credits), never a flat
     *  wall. */
    const val RELEASE_SECTION_LABEL = "RELEASE DETAILS"
    const val CREDITS_SECTION_LABEL = "CREDITS"

    /** The pressing/recording-year mismatch marker's own label +
     *  standing explanation, rendered on its OWN row (never inline;
     *  [MarkerPill][com.voxmachinaaudio.player.ui.components.MarkerPill],
     *  registry.M2). */
    const val MISMATCH_MARKER_LABEL = "Pressing may differ"
    const val MISMATCH_MARKER_EXPLANATION =
        "Discogs' matched release year does not match what your file already has — barcode, " +
            "catalog, and credit fields below may reflect a different pressing."

    /** Marker↔conflict-field link: the
     *  visible tie a pressing-locked CONFLICT row carries when
     *  [MISMATCH_MARKER_LABEL] is active for the same candidate, so the two
     *  affordances never read as two independent, silently-stacking hints. */
    const val MISMATCH_LINKED_FIELD_NOTE = "May belong to a different pressing — see the marker above."

    /**
     * **Double-touch disclosure, Discogs' own voice.** Deliberately
     * NOT a verbatim reuse of [EnrichmentReviewCopy.CONFLICT_EXPLANATION]:
     * that copy is silent on the double-touch case (reverting an overwrite
     * ALWAYS restores the file's TRUE
     * pre-enrichment original, even when an earlier AcoustID fill touched
     * this same field first, never that intermediate value). Stated
     * unconditionally (true whether or not this PARTICULAR field was ever
     * double-touched) rather than gated on a live double-touch check, so an
     * always-true disclosure needs no extra plumbing to detect
     * which case it is.
     */
    const val CONFLICT_EXPLANATION =
        "Your file already has this — turning this on replaces it with what Discogs found. " +
            "Reverting always brings back your file's original tag, even if another lookup " +
            "already changed it once before."

    /** §2.7b edition-gating — the conflict toggle's own suppressed-state
     *  caption, shown INSTEAD OF [CONFLICT_EXPLANATION] until a
     *  multi-candidate song's edition is pinned (never silently hidden —
     *  the row itself, and its amber tint, still render; only the decision
     *  is deferred). */
    const val CONFLICT_NEEDS_PICK_EXPLANATION = "Choose a release above before deciding whether to replace this."

    /**
     * **MATCH-vs-KEEP_MINE differentiation.** Both are
     * inert display states; MATCH ("the file already carries the
     * fetched value") and KEEP_MINE ("Found nothing new on Discogs — your
     * value stands") are genuinely different outcomes and read
     * differently, never folded into one caption.
     */
    const val KEEP_MINE_CAPTION = "Found nothing new on Discogs — your value stands"

    /**
     * **The no-candidate detail screen's own explicit "we
     * checked" state.** Mirrors [EnrichmentVerdictDetailScreen][com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen]'s
     * own SILENT-tier per-field [EnrichmentReviewCopy.NO_MATCH_FOUND_FIELD]
     * pattern ("checked, nothing found") in SPIRIT, but at SCREEN level, not
     * per-field: a genuine no-match [DiscogsReviewCandidate][com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewCandidate]
     * carries an EMPTY `comparisons` list (there was no release to compare
     * against at all, `discogsBuildCandidate`'s own null-primary shape),
     * never a populated list of per-field NO_DATA outcomes the way an
     * AcoustID SILENT-tier song does, so there is no field row for a
     * per-field caption to attach to. Shown BOTH as the field list's own
     * content (replacing what would otherwise be a bare empty list) and
     * beside the disabled "Fill in" button (the SAME "why is this
     * disabled" placement [CHOOSE_EDITION_EXPLANATION]/[NEEDS_SELECTION_HINT]
     * already use): one honest fact, spoken where the listener is looking
     * in either case, never a silent, unexplained dead end.
     */
    const val NO_MATCH_DETAIL_EXPLANATION = "Discogs searched for this song and found no match. There is nothing to fill in."

    /** Tap-to-expand
     *  info affordance beside [NO_MATCH_DETAIL_EXPLANATION] naming WHY the
     *  song has no Discogs release to match against (artist+album keying,
     *  never a hidden failure). Reuses the canon-governed
     *  `registry.B2` default-48dp `IconButton(Icons.Outlined.Info)` +
     *  `AlertDialog` idiom (`Doctrine/ui_canonical_registry.md`, `registry.D1`),
     *  mirroring `EqControlHeader.kt`'s own shipped AutoEQ-profile info
     *  button/dialog instance of the SAME idiom. `AssayReveal.kt` and
     *  `RenderPipelineCard.kt` are NOT peer instances of it:
     *  `AssayReveal.kt` is
     *  `registry.B2a` (whole-row-tap via `Modifier.clickable`, a decorative
     *  non-interactive `Icon`, never an `IconButton`), and
     *  `RenderPipelineCard.kt` uses `registry.B2` Exception 2 (an 18dp
     *  shrunk `IconButton` for its dense inline data rows). A new local
     *  dialog-state flag on the No-Match surface, no new shared composable. */
    const val NO_MATCH_INFO_DIALOG_TITLE = "No Match on Discogs"

    /** The dialog's confirm label, routed through a named constant.
     *  Wording matches the SAME dismiss
     *  label the `registry.B2` precedent this dialog itself mirrors already
     *  ships ([com.voxmachinaaudio.player.ui.components.AssayReveal]'s
     *  own info dialogs, `"I understand"`). */
    const val NO_MATCH_INFO_DIALOG_DISMISS = "I understand"
    const val NO_MATCH_CAUSE_EXPLANATION =
        "The Engine matches songs on Discogs by artist and album. When a recording carries no " +
            "album — or the album is a kind Discogs does not treat as a release of its own, such as " +
            "a single, a compilation, or a greatest-hits collection — there is nothing on Discogs to " +
            "match against. This reflects what is written in the tag, not the recording itself. " +
            "Turning on AcoustID can supply a missing album first; once the tag carries one, Discogs " +
            "may resolve the song on a later pass."

    /**
     * The
     * Discogs spoke's own explanatory line under the shared
     * [EnrichmentReviewCopy.RESTART_IDENTIFICATION_PILL_LABEL] pill. Names
     * what a restart re-runs for THIS leg (a text-tag Discogs lookup, never
     * audio; this file's own class KDoc voice), distinct from
     * [EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION]'s own
     * audio-fingerprint framing.
     *
     * Parallel copy with
     * [EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION]. Names
     * what/when/cost: (a)
     * what a restart does (re-matches anew, this leg's own
     * text-tag lookup, never audio), (b) when a listener would want it
     * (after correcting tags, or should a match prove wrong), (c) its cost
     * (already-reviewed songs return to the queue; prior matches are
     * cleared). No network jargon.
     *
     * **Cost-clause wording.**
     * "Songs ... reviewed will reappear for review" would repeat the root
     * "review" twice; "return to the queue" is used instead, applied
     * symmetrically to
     * [EnrichmentReviewCopy.RESTART_IDENTIFICATION_EXPLANATION]'s own
     * suffix.
     */
    const val RESTART_IDENTIFICATION_EXPLANATION =
        "Re-matches every song against Discogs anew — worthwhile after correcting tags, or " +
            "should a match prove wrong. Songs you have already reviewed return to the queue, and " +
            "their prior matches are cleared."

    /** **The caption shown under the
     *  pill when it is disabled** (Discogs egress consent is off, so a
     *  restart would have nothing to re-run; [DiscogsSettingsScreen]'s own
     *  `discogsEgressConsentEnabled` toggle gates this). Quotes the REAL
     *  toggle title ([EGRESS_CONSENT_TOGGLE_TITLE]) rather than a paraphrased
     *  control name. Mirrors
     *  [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewCopy.RESTART_IDENTIFICATION_DISABLED_CAPTION]'s
     *  own shape. */
    const val RESTART_IDENTIFICATION_DISABLED_CAPTION =
        "Turn on \"$EGRESS_CONSENT_TOGGLE_TITLE\" above to use this."
}
