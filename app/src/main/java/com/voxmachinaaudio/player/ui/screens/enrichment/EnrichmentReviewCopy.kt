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
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentVerdictTier
import com.voxmachinaaudio.player.ui.theme.TierConfirmed
import com.voxmachinaaudio.player.ui.theme.TierNeedsDecision
import com.voxmachinaaudio.player.ui.theme.TierNoMatch
import com.voxmachinaaudio.player.ui.theme.TierPossibleMatch
import kotlin.math.roundToInt

/**
 * User-facing copy for the enrichment review surfaces.
 *
 * **A1: every internal/doctrine term is banned from this file's own
 * string literals.** "enrichment / verdict / provenance / witnessed /
 * fetched / attested / overlay / manifest / tier / scope" never reach a
 * user-visible string here; only the enum NAMES ([EnrichmentVerdictTier],
 * [EnrichmentField]) carry those words, and enum names are never rendered
 * directly (every lookup below maps an enum to plain-English copy).
 */
object EnrichmentReviewCopy {

    /** A2 — screen/entry title. Never "Enrichment" (A1). */
    const val ENTRY_ROW_TITLE = "Review the findings"
    const val ENTRY_ROW_SUBTITLE = "See what the archives returned for each song and rule what to keep."
    const val SCREEN_TITLE = "REVIEW THE FINDINGS"
    const val METADATA_ARTWORK_PAGE_TITLE = "METADATA & ARTWORK"
    const val RECENT_UPDATES_TITLE = "RECENT UPDATES"

    /**
     * The [MetadataArtworkScreen] hub's own two source-option entry rows.
     * "AcoustID"/"Discogs" are the public source names.
     */
    const val ACOUSTID_SOURCE_ENTRY_TITLE = "AcoustID"
    const val ACOUSTID_SOURCE_ENTRY_SUBTITLE = "Identify songs by their sound — matches titles, artists, albums, and cover art."
    const val ACOUSTID_SETTINGS_PAGE_TITLE = "ACOUSTID"
    const val DISCOGS_SOURCE_ENTRY_TITLE = "Discogs"
    const val DISCOGS_SOURCE_ENTRY_SUBTITLE = "Match your existing tags against Discogs releases — no audio ever leaves your device."

    /**
     * The bare status word only (no glue punctuation), rendered by
     * [MetadataArtworkScreen]'s own `HubSourceRow` as its OWN, visually distinct
     * trailing element, never string-concatenated onto a subtitle string
     * (`" — On"`/`" — Off"` glued onto "...and cover art." reads as a broken
     * sentence fragment, a period immediately followed by an em-dash
     * mid-thought). Mirrors
     * the "N of M folders" live-value pattern the folder-scope/review-queue
     * rows one level deeper already use.
     *
     * **Why this lives in [EnrichmentReviewCopy], not `DiscogsReviewCopy`:**
     * precedent, not a rule. [EnrichmentReviewCopy] ALREADY owns BOTH
     * source rows' hub copy: [ACOUSTID_SOURCE_ENTRY_TITLE]/
     * [ACOUSTID_SOURCE_ENTRY_SUBTITLE] and [DISCOGS_SOURCE_ENTRY_TITLE]/
     * [DISCOGS_SOURCE_ENTRY_SUBTITLE] are co-located here, so a hub-level status label naturally joins its own co-located
     * siblings rather than splitting hub copy across two files.
     */
    fun hubSourceStatusLabel(egressConsentEnabled: Boolean): String =
        if (egressConsentEnabled) "On" else "Off"

    /** Feature summary: what the AcoustID (audio-fingerprint) path does,
     *  the databases it draws on (named explicitly), and an
     *  unambiguous privacy declaration.
     *
     *  **Scoped to the AcoustID spoke.** This text describes ONLY the AcoustID
     *  (audio-fingerprint) path ("identifies a song by its SOUND... AcoustID,
     *  MusicBrainz, CAA"), so on the hub above BOTH option rows a first-timer
     *  would form the WRONG mental model (Discogs is a
     *  TEXT-tag lookup, never audio; [DiscogsReviewCopy]'s own class KDoc
     *  bans the audio-fingerprint voice for that reason). It renders exclusively on
     *  [AcoustIdSettingsScreen] (the AcoustID spoke), one tap below
     *  the hub. The hub's AcoustID row carries only its own one-line
     *  [ACOUSTID_SOURCE_ENTRY_SUBTITLE], mirroring the Discogs row's own,
     *  separate, one-line [DISCOGS_SOURCE_ENTRY_SUBTITLE]; neither row
     *  inherits this paragraph.
     *
     *  **"every change can be undone" is scoped to the READ/APPLY path this
     *  summary is actually describing** (fills in tags/artwork, reviewed before it touches a
     *  file, reversible via Recent Updates). The AcoustID settings screen
     *  ALSO hosts the contribution feature's OWN, separate,
     *  permanent-public-write consent tier
     *  ([com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionCopy.SUBMISSION_CONSENT_TOGGLE_TITLE])
     *  further down that SAME screen; that tier's own inline disclosure
     *  ([com.voxmachinaaudio.player.ui.screens.enrichment.AcoustIdSubmissionCopy.SUBMISSION_CONSENT_DISCLOSURE])
     *  says plainly that a submission is permanent; this header's blanket
     *  "every change can be undone" must not be read as contradicting that,
     *  so it is scoped explicitly to what it actually describes. */
    const val FEATURE_SUMMARY_HEADER =
        "The Engine identifies a song by its sound and fills in missing titles, artists, albums, " +
            "and cover art — matched against three open music databases: AcoustID, MusicBrainz, and " +
            "the Cover Art Archive. Only a short acoustic signature is ever sent; no device " +
            "identifier, no account, and nothing personal is collected or transmitted. Every match is " +
            "reviewed before it touches a file, and every one of these changes can be undone " +
            "(separate from the optional AcoustID contribution below, which is permanent)."

    /**
     * Fenced-format disclosure, shared VERBATIM across
     * BOTH the AcoustID and Discogs settings spokes, since the underlying
     * refusal is shared (`TagWriteBackOrchestrator`'s fenced-format guard
     * applies identically to a fingerprint match and a text-tag match). DSD
     * (DSF/DFF/native), WAV, AIFF, and WavPack files can still be matched;
     * the honest scope of this disclosure is narrower: their tags are never
     * WRITTEN, so a match found for one of them can never be saved to the
     * file. Named plainly, no internal vocabulary ("fence"/"MIME"/"write-
     * back"/"tag container" never appear here; this file's own class KDoc,
     * A1, bans internal terms from every string literal in this object).
     */
    const val FENCED_FORMAT_DISCLOSURE =
        "DSD, WAV, AIFF, and WavPack files are read but never written to — a match found for " +
            "one of these songs cannot be saved into the file itself."

    /** Stage-specific in-pipeline progress label (a single opaque
     *  "Checking…" would collapse FINGERPRINT/MBID/RELEASE/ART into
     *  one, hiding WHERE a song is stalled). Keyed by [EnrichmentStage]; the
     *  two terminal stages ([EnrichmentStage.DONE]/[EnrichmentStage.FAILED])
     *  never render a resolving row (they present a verdict instead), so this
     *  falls back to the generic [CHECKING_LABEL] for them defensively. */
    fun resolvingLabel(stage: EnrichmentStage): String = when (stage) {
        EnrichmentStage.FINGERPRINT -> "Fingerprinting…"
        EnrichmentStage.MBID -> "Identifying…"
        EnrichmentStage.RELEASE -> "Fetching details…"
        EnrichmentStage.ART -> "Fetching art…"
        EnrichmentStage.DONE, EnrichmentStage.FAILED -> CHECKING_LABEL
    }

    /** Title-case sibling of [RECENT_UPDATES_TITLE] for inline leaf-row use
     *  (e.g. [MetadataArtworkScreen]'s "Recent Updates ›" row), a distinct
     *  constant rather than a `.let { "Recent Updates" }` discard-and-
     *  hardcode of the ALL-CAPS screen-title constant. */
    const val RECENT_UPDATES_ENTRY_ROW_TITLE = "Recent Updates"

    /** [MetadataArtworkScreen]'s "Recent Updates ›" row subtitle. */
    const val RECENT_UPDATES_ENTRY_ROW_SUBTEXT = "See what has been applied, from either source, and undo it if needed."


    const val RECENT_UPDATES_EMPTY_MESSAGE = "Nothing applied yet — accepted matches will appear here, ready to undo."
    const val RECENT_UPDATES_WHOLE_SONG_REVERT_DIALOG_TITLE = "Revert this song?"

    /** Whole-song revert confirm body, interpolating [fieldCount]; the `$`-interpolation stays at the call
     *  site, so this is a function
     *  rather than a bare `const val`. */
    fun recentUpdatesWholeSongRevertConfirmBody(fieldCount: Int): String =
        "This restores $fieldCount field${if (fieldCount == 1) "" else "s"} to your original saved info and re-writes the file."

    /** The hardcoded row-level pill label; never a per-source badge. See
     *  [EnrichmentRecentUpdatesScreen]'s own class KDoc for why this stays
     *  source-agnostic. */
    const val RECENT_UPDATES_FROM_WEB_LABEL = "From the web"

    /** Per-row and per-field revert action label — distinct from
     *  [REVERT_CONFIRM_LABEL] (the confirm-dialog button of the SAME word);
     *  this is the row-level trigger that OPENS that dialog. */
    const val RECENT_UPDATES_REVERT_ROW_LABEL = "Revert"

    /** [EnrichmentRecentUpdatesScreen]'s own post-revert acknowledgment —
     *  see that screen's own class KDoc for why [WriteVisibleState.Applied]
     *  renders this word here rather than [APPLIED_LABEL] (this screen's own
     *  context: every dispatch it makes IS a revert). */
    const val RECENT_UPDATES_REVERTED_LABEL = "Reverted"

    /** The per-field revert confirm dialog's title, used at
     *  [EnrichmentRecentUpdatesScreen]'s call site. Interpolates
     *  [fieldLabel], so a function rather than a bare `const val`. */
    fun recentUpdatesPerFieldRevertTitle(fieldLabel: String): String = "Revert $fieldLabel?"

    /** The per-row field-count line (with its pluralization logic) used at
     *  [EnrichmentRecentUpdatesScreen]'s call site. */
    fun recentUpdatesFieldCountLabel(count: Int): String = "$count field${if (count == 1) "" else "s"} updated"

    /** A2: tier label + meaning-cue, keyed by [EnrichmentVerdictTier].
     *
     *  **Consistent match-outcome frame.** All
     *  four labels name the SAME axis, the strength of the match, so no two
     *  tiers are described on different axes (mixing a correctness label, "High confidence",
     *  with a completeness one, "Partial
     *  match", is not allowed: a label speaks to how
     *  strong the match is, and the cue carries the correctness/completeness
     *  nuance). The raw AcoustID confidence percentage is surfaced separately
     *  and uniformly for every non-silent tier ([acoustIdMatchLine]);
     *  match confidence is orthogonal to the tier and is never folded into
     *  these fixed cues. */
    data class TierCopy(val label: String, val cue: String, val color: Color)

    // Cue register: dignified and precise, not flat/colloquial
    // ("Differs from what your file already has" would merely restate the
    // "Conflicting match" pill and truncate poorly on a narrow
    // row). The four LABELS stay the match-strength frame;
    // the CONTESTED cue names the listener's task instead of restating its
    // pill.
    fun tierCopy(tier: EnrichmentVerdictTier): TierCopy = when (tier) {
        EnrichmentVerdictTier.ATTESTED -> TierCopy("Strong match", "Firm and complete", TierConfirmed)
        EnrichmentVerdictTier.SURMISED -> TierCopy("Partial match", "Plausible or incomplete", TierPossibleMatch)
        EnrichmentVerdictTier.CONTESTED -> TierCopy("Conflicting match", "Yours to resolve", TierNeedsDecision)
        EnrichmentVerdictTier.SILENT -> TierCopy("No match", "No record found", TierNoMatch)
    }

    /** The raw AcoustID match percentage line for the Verdict Detail header
     *  — [score] is [EnrichmentVerdictClassifier.ClassifierInput.score] /
     *  [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.matchScore],
     *  rendered rounded to the nearest whole percent (e.g. `0.92 -> "AcoustID
     *  match: 92%"`). Never called for a null score ([EnrichmentVerdictTier.SILENT]
     *  — nothing to show); callers gate on `matchScore != null` first. */
    fun acoustIdMatchLine(score: Double): String = "AcoustID match: ${(score * 100).roundToInt()}%"

    /** A7 — canonical field labels, reused verbatim from `LibraryScreen.kt`'s
     *  own sort-mode label idiom (`"Title"` / `"Artist"` / `"Album"` /
     *  `"Album Artist"`) rather than reinvented. "Year"/"Disc"/"Track"/
     *  "Cover Art" extend the same plain-English register for the four
     *  fields that idiom did not need a label for. */
    fun fieldLabel(field: EnrichmentField): String = when (field) {
        EnrichmentField.TITLE -> "Title"
        EnrichmentField.ARTIST -> "Artist"
        EnrichmentField.ALBUM -> "Album"
        EnrichmentField.ALBUM_ARTIST -> "Album Artist"
        EnrichmentField.YEAR -> "Year"
        EnrichmentField.DISC -> "Disc"
        EnrichmentField.TRACK -> "Track"
        EnrichmentField.ART -> "Cover Art"
        // Discogs-exclusive in practice (EnrichmentField.LABEL's own KDoc),
        // labeled here anyway since this hub function is the single
        // canonical label lookup any AcoustID-pipeline surface (Recent
        // Updates, this row's own origin-agnostic history) would use if one
        // ever showed a NO_DATA row for these, never duplicated into a
        // second table.
        EnrichmentField.LABEL -> "Label"
        EnrichmentField.CATALOG_NUMBER -> "Catalog Number"
        EnrichmentField.GENRE -> "Genre"
        // Plain-English labels for the
        // two MusicBrainz-harvested soft fields.
        EnrichmentField.ISRC -> "ISRC"
        EnrichmentField.COMPOSER -> "Composer"
        // Plain-English labels for the remaining fields; this hub function is
        // the single canonical label lookup any future surface would use,
        // never duplicated.
        EnrichmentField.RELEASE_DATE -> "Release Date"
        EnrichmentField.STYLE -> "Style"
        EnrichmentField.COUNTRY -> "Country"
        EnrichmentField.BARCODE -> "Barcode"
        EnrichmentField.MEDIA -> "Media"
        EnrichmentField.PRODUCER -> "Producer"
        EnrichmentField.ENGINEER -> "Engineer"
        EnrichmentField.MIXER -> "Mixer"
    }

    /** A8 — toggle content-descriptions. */
    fun toggleContentDescription(field: EnrichmentField, checked: Boolean): String {
        val label = fieldLabel(field)
        return if (checked) "Use the new $label value" else "Keep your current $label value"
    }

    /** A4 — CONFLICT inline copy, next to the default-off toggle. */
    const val CONFLICT_EXPLANATION = "Your file already has this — turning this on replaces it with what was found online."

    /**
     * The ART field's own standing destructive disclosure,
     * parallel to [CONFLICT_EXPLANATION] but shown for EVERY actionable ART
     * row, not gated on `isConflict` (ART can never classify CONFLICT for an
     * art-LESS song, since
     * [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]'s
     * `existingFileValue` is `null` there, so the ordinary CONFLICT warning never has a chance to fire
     * for it, even though accepting embedded cover art on an art-HAVING song
     * replaces the file's ENTIRE picture section, including any
     * back-cover/booklet images the listener already has).
     *
     * **Split into two disclosures, this one narrowed to the genuine offered-SWAP
     * case only.** ART's `existingFileValue` carries the song's
     * real current cover path, so this row can tell an art-LESS ADD
     * (nothing on disk to overwrite) apart from an art-HAVING offered SWAP
     * ([com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.isArtOffered]).
     * This string is accurate ONLY for the swap case; claiming a "replace"
     * on a track with no existing cover would be dishonest confirm copy.
     * Use [ART_ADD_EXPLANATION] for the art-less case; see
     * [com.voxmachinaaudio.player.ui.components.EnrichmentFieldComparisonRow]'s
     * own branch on whether `currentValue` is blank.
     */
    const val ART_REPLACE_EXPLANATION = "Accepting replaces all cover art already embedded in this file, including any back cover or booklet images."

    /**
     * The art-LESS sibling of
     * [ART_REPLACE_EXPLANATION]. Shown when the file carries no cover art of
     * its own yet ([com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.isArtOffered]
     * is `false` for this candidate's ART field, i.e. it is an ordinary FILL,
     * not an offered swap): nothing is being overwritten, so the disclosure
     * says so plainly rather than borrowing the swap case's "replaces"
     * framing.
     */
    const val ART_ADD_EXPLANATION = "This file has no cover art yet — accepting simply adds this cover."

    /**
     * Field not yet checked (never "available"). The per-field-only
     * [NO_MATCH_FOUND_FIELD]/[EnrichmentVerdictClassifier.FieldOutcome.NO_DATA]
     * derivation has no song-tier gate (see that constant's own
     * KDoc); this string is therefore, in practice, effectively unreachable
     * on this screen today (every rendered candidate has already been
     * classified, and [EnrichmentVerdictClassifier.classifyField] is
     * exhaustive over FILL/CONFLICT/KEEP_MINE/MATCH/NO_DATA, leaving
     * nothing for a genuine "never checked" state at THIS layer). Retained
     * as the honest reservation for a genuinely-unprocessed row
     * (enrichment never ran at all); a DONE-vs-FAILED terminal-state
     * distinction that would give this string a real trigger again is
     * not built.
     */
    const val NOT_CHECKED = "Not checked yet"

    /** The explicit MATCH row's own caption:
     *  the file already carries the fetched value. Distinct from
     *  [NOT_CHECKED] on purpose — a MATCH field WAS checked and confirmed
     *  correct, never lumped with a genuinely-uncompared field. */
    const val ALREADY_MATCHES = "Already matches what was found online"

    /**
     * **KEEP_MINE's own honest
     * caption.** A soft field where BOTH the file's own value and a
     * genuinely-fetched value exist and DIFFER resolves
     * [EnrichmentVerdictClassifier.FieldOutcome.KEEP_MINE]: it WAS checked
     * and compared, the file's value silently wins (INV-2: never a fill,
     * never a conflict), and it must never fall to [NOT_CHECKED] (a lie).
     * Mirrors the Discogs arm's own [DiscogsReviewCopy.KEEP_MINE_CAPTION]
     * distinction (MATCH vs KEEP_MINE differ), rendered via [ALREADY_MATCHES]'s own `matched` branch
     * (`EnrichmentVerdictDetailScreen.kt`'s `FieldRow`), with THIS caption
     * substituted in place of [ALREADY_MATCHES] specifically for KEEP_MINE.
     * Wording mirrors
     * the Discogs pool's own register (a plain, factual "we found something
     * different, yours stands").
     */
    const val KEEP_MINE_CAPTION = "Found a different value online — your value stands"

    /**
     * A field that resolved
     * [EnrichmentVerdictClassifier.FieldOutcome.NO_DATA] (genuinely nothing
     * was fetched for it) was still genuinely CHECKED; there was simply no
     * match to compare it against. **Pure per-field derivation, no song-tier
     * gate**, mirroring the Discogs arm's own per-field
     * `outcome == DiscogsFieldOutcome.NO_DATA` derivation
     * (`DiscogsVerdictDetailScreen.kt`) exactly, including on a SILENT-tier
     * song (no AcoustID candidate resolved at all): every field there is
     * ALSO genuinely NO_DATA, so it ALSO renders this caption. The DONE-vs-FAILED terminal-state
     * distinction that would let a genuinely-never-processed row read
     * [NOT_CHECKED] instead is not built.
     */
    const val NO_MATCH_FOUND_FIELD = "Checked — nothing found online"

    /** The per-track edition picker's own section label + the
     *  disabled-Accept explanation shown until a pick exists (a visible reason,
     *  never a silent no-op). */
    const val CHOOSE_EDITION_LABEL = "Multiple editions found — choose one"
    const val CHOOSE_EDITION_EXPLANATION = "Choose an edition above before accepting."
    const val CHOOSE_EDITION_QUEUE_ROW_LABEL = "Choose edition"

    /**
     * The queue row's own
     * affordance when a candidate carries an unresolved hard-key conflict:
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.defaultFieldAcceptState]'s
     * identity-suspect gate defaults EVERY field off on such a row, so the
     * quick-accept checkbox would dispatch nothing, a silent no-op.
     * Mirrors [CHOOSE_EDITION_QUEUE_ROW_LABEL]'s shape: a visible, tappable
     * prompt that routes to detail, where the conflict is shown and can be
     * resolved.
     */
    const val RESOLVE_IDENTITY_QUEUE_ROW_LABEL = "Resolve match"

    /**
     * **The queue row's own cue for an art-only OFFERED
     * swap.** A
     * candidate whose title/artist/album/year all MATCH but whose cover
     * differs classifies `fills=0, conflicts=0,`
     * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.isArtOffered]`=true`
     * and the row's own `fillCount`/`conflictCount`-gated count/checkbox
     * (`ReadyQueueRow`'s own `countDetail`) is blind to that signal by
     * design (neither count ever includes ART), so without a cue the row would render with no
     * count and no cue; a
     * first-timer reads that as "already done," and it never visibly
     * empties. Mirrors [CHOOSE_EDITION_QUEUE_ROW_LABEL]/
     * [RESOLVE_IDENTITY_QUEUE_ROW_LABEL]'s own shape: a visible, tappable
     * prompt that routes to detail, where the swap can be reviewed and
     * opted into; ART itself stays opt-in (this label never arms the
     * quick-accept checkbox; [defaultFieldAcceptState][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.defaultFieldAcceptState]
     * still defaults ART OFF). An imperative verb+noun matching the
     * sibling cues' own register, and short: a 24-char label would starve the row's
     * `weight(1f)` title column at Compact (320dp) + font-scale 2.0.
     */
    const val NEW_COVER_ART_QUEUE_ROW_LABEL = "Review cover"

    /**
     * The field-level caption
     * for a soft FILL field defaulted off because ITS candidate carries an
     * unresolved hard-key conflict (identity-suspect), distinct from
     * [CONFLICT_EXPLANATION] (shown for the conflicting hard-key field
     * itself). Without this caption the field reads as an unexplained bug:
     * an ordinary fillable field, unchecked, with nothing said about why.
     */
    const val IDENTITY_SUSPECT_FILL_EXPLANATION = "Resolve the conflicting match above to enable this field."

    /** A single edition tile's own
     *  content description, built from the SAME caption text the tile
     *  visually renders ([album] · [subCaption], `subCaption` already
     *  "artist · year"-joined by the caller), the same
     *  "content-description mirrors the visible caption" discipline
     *  [toggleContentDescription] already applies to the field-row toggle.
     *  Appends ", selected" when [selected] so a screen-reader user can tell
     *  which edition currently holds the pick without visual inspection of
     *  the border/[MarkerPill][com.voxmachinaaudio.player.ui.components.MarkerPill]. */
    fun editionTileContentDescription(album: String, subCaption: String?, selected: Boolean): String {
        val base = if (subCaption != null) "$album, $subCaption" else album
        return if (selected) "$base, selected" else base
    }

    /** Before/after cover-art section captions. */
    const val CURRENT_ART_LABEL = "Current"
    const val FOUND_ART_LABEL = "Found online"

    /** The sort chip's own mode labels, reusing
     *  `ManageDuplicatesScreen`'s own duplicate-sort-label idiom (and, for
     *  [MetadataSortMode.ALBUM]/[MetadataSortMode.ALBUM_ARTIST], the SAME
     *  "Album"/"Album Artist" text `LibraryScreen`'s own sort-mode label
     *  idiom already uses; [fieldLabel]'s own KDoc names this same reuse).
     *  There is no [MetadataSortMode.TIER] label: "Needs attention" read as meaningless. */
    fun sortModeLabel(mode: com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode): String =
        when (mode) {
            com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.TITLE -> "Title"
            com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ARTIST -> "Artist"
            com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM -> "Album"
            com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.ALBUM_ARTIST -> "Album Artist"
            com.voxmachinaaudio.player.data.enrichment.review.MetadataSortMode.STATUS -> "Status"
        }

    /** A3 — the FAILED / retry-able copy. */
    const val RETRY_ACTION_LABEL = "Try again"

    /** A6: footer / status copy.
     *
     *  **In-character footer verbs.** The pair
     *  reads as the Engine's own register, not generic-app warmth: "Retain
     *  Current" keeps the file's existing values untouched; [acceptLabel] writes
     *  the toggled-on fetched values, pluralized by how many will actually be
     *  written ("Accept Replacement/s"). */
    const val KEEP_AS_IS_LABEL = "Retain Current"
    fun acceptLabel(replacementCount: Int): String =
        if (replacementCount == 1) "Accept Replacement" else "Accept Replacements"
    const val CHECKING_LABEL = "Checking…"

    /** State-true label for the WRITE in-flight state (tags are
     *  being written to the file), distinct from the read-path [CHECKING_LABEL]. */
    const val WRITING_LABEL = "Writing…"

    /** State-true label for the REVERT in-flight state (a prior
     *  write is being undone), distinct from the read-path [CHECKING_LABEL].
     *  Named [REVERTING_LABEL], not "Restoring", so the identifier matches its own value
     *  ("Reverting…") and nobody "corrects" the string to "Restoring…". */
    const val REVERTING_LABEL = "Reverting…"
    const val APPLIED_LABEL = "Applied"

    /**
     * The detail screen's per-song
     * select-all/clear-all header pair (`EnrichmentReviewViewModel.selectAll`/
     * `keepAsIs`). Distinct from [SELECT_ALL_IN_FOLDER]/[SELECT_NONE_IN_FOLDER]
     * above, which govern the unrelated fingerprint-scope folder picker, not
     * this field-toggle map. "Select all" covers fills ∪ conflicts ("select
     * everything" arms conflict overwrites too;
     * conflict fields stay individually badged, and the apply-side manifest guard
     * already protects the write).
     */
    const val SELECT_ALL_FIELDS_LABEL = "Select all"
    const val CLEAR_ALL_FIELDS_LABEL = "Clear all"

    /** A9 — manifest dialog copy. */
    fun manifestTitle(songCount: Int): String = "Apply to $songCount song${if (songCount == 1) "" else "s"}?"

    /**
     * **Honest mode-aware
     * confirm copy.** An UNCONDITIONAL "K of them replace
     * info your files already have" would be
     * FALSE on a fill-only dispatch (Discogs' own Fill-Only bulk sweep;
     * AcoustID's own bulk-fill path, whose conflict fields default OFF and
     * stay off unless a listener explicitly toggled one ON in detail
     * first): those songs' differing fields are being named as a heads-up,
     * not a claim they are about to be written over.
     *
     * [isOverwrite] forks the second sentence: `true` (a genuine overwrite
     * dispatch: Discogs' own Fill & Replace; an AcoustID bulk dispatch that
     * genuinely carries at least one toggled-ON conflict/ART-replace field)
     * keeps the "replace" claim, honestly true of what
     * Apply will do; `false` (the common, safe-path case) reframes
     * [conflictSongCount] as a disclosure of songs whose differing details
     * are being LEFT UNTOUCHED, only blanks are filled. Defaults to the
     * SAFE (heads-up) framing at every call site unless a caller can prove
     * the dispatch overwrites (mirrors the Discogs "never pre-selected"
     * discipline applied to a confirm string, not just a toggle).
     *
     * **[isWeakTier]: tier-aware apply friction.** A bulk sweep
     * scoped to a WEAK confidence tier (Discogs' own
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsConfidenceTier.WEAK],
     * gated on the TIER itself, a semantic signal, never a numeric count
     * threshold, which would just be a second silent cliff) carries an
     * additional caveat sentence, appended after the [isOverwrite]
     * fork; the two are independent axes (a weak-tier sweep can be either a
     * fill-only or a genuine overwrite dispatch) rather than a third
     * mutually-exclusive branch. Defaults `false`, so every
     * AcoustID caller (which carries no tier-scoped bulk
     * sweep of this shape) stays unworded.
     */
    fun manifestBody(fieldCount: Int, songCount: Int, conflictSongCount: Int, isOverwrite: Boolean = false, isWeakTier: Boolean = false): String {
        val songNoun = if (songCount == 1) "song" else "songs"
        val fieldNoun = if (fieldCount == 1) "field" else "fields"
        val base = if (isOverwrite) {
            "This updates $fieldCount $fieldNoun across $songCount $songNoun. " +
                "$conflictSongCount of them replace info your files already have — the rest fill in what was missing."
        } else if (conflictSongCount > 0) {
            "This fills in $fieldCount $fieldNoun across $songCount $songNoun — nothing already in " +
                "your tags is touched. $conflictSongCount of them also carry differing details, left as they are."
        } else {
            "This fills in $fieldCount $fieldNoun across $songCount $songNoun — nothing already in your tags is touched."
        }
        return if (isWeakTier) "$base $WEAK_TIER_MANIFEST_CAVEAT" else base
    }

    /** The [manifestBody] `isWeakTier` caveat sentence — appended, never
     *  swapped in, so the base disclosure (what/how many/overwrite-or-not)
     *  is always spoken in full first. */
    const val WEAK_TIER_MANIFEST_CAVEAT = "These are low-confidence matches. Review each one individually before applying them all."

    const val MANIFEST_APPLY = "Apply"
    const val MANIFEST_CANCEL = "Cancel"

    /** The named-songs
     *  list's own section header, forked the SAME way [manifestBody] is.
     *  `true` (overwrite) keeps the pre-existing claim; `false` (heads-up,
     *  the default/safe framing) names the list as differing-but-untouched
     *  rather than implying every named song is about to be overwritten. */
    fun manifestConflictListHeader(isOverwrite: Boolean): String =
        if (isOverwrite) MANIFEST_OVERWRITE_LIST_HEADER else MANIFEST_HEADS_UP_LIST_HEADER
    const val MANIFEST_OVERWRITE_LIST_HEADER = "Replaces existing info on:"
    const val MANIFEST_HEADS_UP_LIST_HEADER = "Also differs from your tags (left untouched):"

    /** Per-field revert lightweight confirm. */
    fun fieldRevertConfirmBody(field: EnrichmentField): String =
        "Revert ${fieldLabel(field)} to your original? This re-writes the file."

    /** Whole-song / wide revert count-manifest confirm. */
    fun revertManifestBody(songCount: Int): String {
        val songNoun = if (songCount == 1) "song" else "songs"
        return "This restores $songCount $songNoun to their original saved info and re-writes the file${if (songCount == 1) "" else "s"}."
    }

    const val REVERT_CONFIRM_LABEL = "Revert"
    const val REVERT_CANCEL_LABEL = "Cancel"

    /** B6: first-view explainer. Echoes [tierCopy]'s label+cue for each
     *  tier verbatim (explainer-mirrors-cues pattern), preceded by one basis
     *  line naming WHERE confidence comes from. Deliberately
     *  stops at that one honest sentence: it names the signal (AcoustID's
     *  acoustic-fingerprint match score) without claiming to explain
     *  AcoustID's internal matching algorithm, which this codebase has no
     *  visibility into. */
    const val EXPLAINER_LINK_LABEL = "What do these mean?"
    // Cues kept in lock-step with [tierCopy]:
    // this body's own KDoc promises it echoes tierCopy verbatim, and both
    // render on the same review screen (a drift here reads
    // as two contradictory rule-sets one tap apart).
    const val EXPLAINER_BODY =
        "Confidence comes from AcoustID's acoustic-fingerprint match score.\n" +
            "Strong match — firm and complete.\n" +
            "Partial match — plausible or incomplete.\n" +
            "Conflicting match — yours to resolve.\n" +
            "No match — no record found."

    /**
     * Consent surface.
     *
     * **[EGRESS_CONSENT_TOGGLE_TITLE] + [EGRESS_CONSENT_DISCLOSURE] are the
     * INLINE, structural network-egress disclosure (LOAD-BEARING), reachable
     * without leaving this screen or opening the Privacy Policy.** The
     * STRUCTURE (an inline sentence living directly beside the toggle it
     * describes, never solely behind a separate policy link) is the requirement.
     */
    const val EGRESS_CONSENT_TOGGLE_TITLE = "Consult the open music archives"

    /** Wording avoids a self-contradiction: "acoustic fingerprint of your music"
     *  followed immediately by "never a recording" would use "recording" in two
     *  different senses in the same sentence (the audio FILE vs. the noun
     *  "a recording" for the fingerprint act itself), genuinely confusing
     *  on a first read, exactly the surface this disclosure exists to make
     *  legible.
     *
     *  **Trimmed (mirrors
     *  [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.EGRESS_CONSENT_DISCLOSURE]'s
     *  own trim):** the full "what it does / databases / reviewed / undo"
     *  story lives above the toggle in [FEATURE_SUMMARY_HEADER]; this
     *  inline line stays load-bearing on its own (still names what leaves
     *  the device, standalone) but does not repeat the "returns with
     *  matching titles, artists, albums, and cover art" clause the summary
     *  already carries. */
    const val EGRESS_CONSENT_DISCLOSURE =
        "To name a song, the Engine carries only its short acoustic signature — never the " +
            "audio itself, and nothing of you — to the open archives."

    /** The independent local fingerprint-compute toggle. Distinct
     *  axis from [EGRESS_CONSENT_TOGGLE_TITLE] (network) — see
     *  [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore]
     *  class KDoc for why the two are stored independently. */
    const val ENRICHMENT_ENABLED_TOGGLE_TITLE = "Take each song's acoustic signature"

    /** The "recognize songs" wording would overstate what this toggle alone
     *  does: this toggle gates the LOCAL fingerprint COMPUTE only; recognizing a
     *  song (matching that fingerprint against anything) still requires
     *  [EGRESS_CONSENT_TOGGLE_TITLE] too (see [JOINT_REQUIREMENT_HINT];
     *  this toggle in isolation "prepares," it does not "recognize"). */
    const val ENRICHMENT_ENABLED_TOGGLE_SUBTITLE =
        "The Engine listens to each song on the device and reduces it to a compact acoustic signature. This work stays local and draws on the battery; it remains idle until online lookups are also turned on."

    /**
     * **Both toggles are REQUIRED before anything is ever found.**
     * [EGRESS_CONSENT_TOGGLE_TITLE] gates the network fetch;
     * [ENRICHMENT_ENABLED_TOGGLE_TITLE] gates the on-device
     * fingerprint compute that fetch depends on. A listener who enables
     * ONLY the egress toggle gets a feature that silently never produces a
     * result: every step along the way (the toggle write, the WorkManager
     * enqueue, the pass itself) reports success, because there is nothing
     * WRONG, only nothing TO DO (zero fingerprinted rows exist to fetch
     * against). This hint, shown in the review queue's own empty state
     * ([EnrichmentReviewQueueScreen]), makes the joint requirement visible
     * rather than silently true. (The review entry is always reachable, so
     * there is no entry-row "Turned off" guidance.)
     */
    const val JOINT_REQUIREMENT_HINT =
        "No findings yet — the Engine still requires \"$ENRICHMENT_ENABLED_TOGGLE_TITLE\" activated before it can find matches to review."

    /** Right-pane placeholder for the tablet-landscape two-pane review layout
     *  shown when no song is selected yet, or when a
     *  selected song has left the live queue (accepted / reverted / removed).
     *  The left pane carries the real "why is this empty" story (empty-queue or
     *  joint-requirement hint); this stays a neutral prompt to pick a row. */
    const val SELECT_SONG_PLACEHOLDER = "Select a song from the list to see what was found online."

    /** Right-pane line when the queue has NO selectable songs (all caught up /
     *  lookup turned off / fingerprint-compute off), shown INSTEAD of
     *  [SELECT_SONG_PLACEHOLDER] so the right pane never says "select a song
     *  from the list" while the left pane shows no list to select from.
     *  The left pane still carries the
     *  actionable "why" (turn a toggle on / nothing pending). */
    const val RIGHT_PANE_NO_QUEUE = "Nothing to review right now."

    /** Right-pane line when the queue has songs mid-pipeline (fingerprinting /
     *  identifying) but none ready to review yet, distinct from
     *  [RIGHT_PANE_NO_QUEUE] so a right pane next to a left pane showing live
     *  progress does not read as "nothing is happening". */
    const val RIGHT_PANE_RESOLVING = "Still checking your library…"

    /** The genuine "all caught up" empty-queue state, distinct from
     *  [JOINT_REQUIREMENT_HINT] (a NEVER-populated queue because a required
     *  toggle is still off). */
    const val EMPTY_QUEUE_ALL_CAUGHT_UP = "Nothing awaiting review."

    /** Bulk-tier "accept all" trigger label: opens the manifest
     *  dialog rather than dispatching directly (no destructive
     *  multi-song write without a review step first). */
    const val ACCEPT_TIER_LABEL = "Apply to all shown"

    /** The manifest dialog's own
     *  reversibility note (every accept it dispatches is undoable from
     *  Recent Updates; see [EnrichmentRecentUpdatesScreen]'s own revert
     *  affordances). Appended to [manifestBody], never a separate dialog
     *  section, keeping the `registry.D3` body a single flowing paragraph
     *  set rather than adding new structure for one sentence. */
    const val MANIFEST_REVERSIBILITY_NOTE = "Undoable afterward from Recent Updates."


    /** Entry row on [MetadataArtworkScreen], directly beneath the fingerprint
     *  (local compute) toggle: scope refines THAT stage, so it sits in the
     *  fingerprint tier, above the egress toggle.
     *
     *  **The engine's own voice.**
     *  Title-case sibling of the picker screen title
     *  [FINGERPRINT_SCOPE_SCREEN_TITLE] ("FOLDERS TO IDENTIFY"). Uses the
     *  engine's warm register ("identify" / "listen"), matching the feature
     *  summary and the fingerprint toggle's own "acoustic signature" framing
     *  rather than the cold "fingerprint" verb. */
    const val FINGERPRINT_SCOPE_ENTRY_ROW_TITLE = "Folders to identify"

    /** Live entry-row subtext — default state ("All" makes
     *  total-coverage-by-default legible) vs. a narrowed count. */
    const val FINGERPRINT_SCOPE_ENTRY_SUBTEXT_ALL = "All library folders"
    fun fingerprintScopeEntrySubtext(inScope: Int, total: Int): String =
        if (inScope >= total) FINGERPRINT_SCOPE_ENTRY_SUBTEXT_ALL else "$inScope of $total folders"

    const val FINGERPRINT_SCOPE_SCREEN_TITLE = "FOLDERS TO IDENTIFY"

    /** Top summary line inside the picker itself — same count, sentence form. */
    fun fingerprintScopeSummaryLine(inScope: Int, total: Int): String =
        "Listening in $inScope of $total folder${if (total == 1) "" else "s"}"

    /** Blocklist-semantics disclosure — a folder added later joins
     *  scope automatically; only explicitly unchecked folders stay out. */
    const val FINGERPRINT_SCOPE_BLOCKLIST_DISCLOSURE =
        "New folders are listened to by default. Uncheck one to exclude it."

    const val SELECT_ALL_IN_FOLDER = "Include all here"
    const val SELECT_NONE_IN_FOLDER = "Skip all here"

    /** The opaque "Other Sources" row's own
     *  honest label: never a working-looking checkbox, always fingerprinted.
     *  Leads with the disposition ("Always listened to") rather than the
     *  constraint, matching the warm/teaching register the sibling rows'
     *  subtitles use (the engine's own voice). */
    const val FINGERPRINT_SCOPE_OPAQUE_SUBTITLE =
        "Always listened to — this source cannot be narrowed to folders."

    /**
     * Sweep-back disclosure,
     * disclosure-and-accept for [com.voxmachinaaudio.player.data.FolderScopeFold]'s
     * own documented "intermediate ancestor's own direct tracks" residual
     * (see that class's KDoc): re-including a nested folder can also sweep
     * loose files sitting directly in a folder ABOVE it back into scope,
     * because a single exclusion row can only cover a whole subfolder, never
     * "this folder's own files only." Placed in the picker itself (near the
     * blocklist-semantics disclosure) rather than built as a live per-tap
     * signal: disclose-and-accept, not fix-the-primitive.
     */
    const val FINGERPRINT_SCOPE_REINCLUDE_SWEEPBACK_DISCLOSURE =
        "Turning a folder back on can also turn on loose files stored directly in a folder further up the tree."


    /** The pill label — shared literally across both spokes (the confirm
     *  dialog's own title echoes it); see
     *  [com.voxmachinaaudio.player.ui.components.RestartIdentificationDialog]
     *  for the confirm-gate copy this pill opens. */
    const val RESTART_IDENTIFICATION_PILL_LABEL = "Restart Identification"

    /** The AcoustID spoke's own explanatory line under the pill: names what
     *  a restart actually re-runs for THIS leg (audio fingerprint + lookup),
     *  distinct from [com.voxmachinaaudio.player.ui.screens.enrichment.DiscogsReviewCopy.RESTART_IDENTIFICATION_EXPLANATION]'s
     *  own text-match framing.
     *
     *  **Names all
     *  three of what/when/cost:** (a) what a
     *  restart does (re-examines the acoustic signature and identifies each
     *  song anew), (b) when a listener would want it (after
     *  correcting tags, or should a match prove wrong), (c) its cost
     *  (already-reviewed songs return to the queue; prior matches are
     *  cleared). No network jargon (no "pass"/"429"/"Retry-After"/"host");
     *  [RestartIdentificationCopyTest] asserts both.
     *
     *  **"fingerprint" is retired as a verb.**
     *  The opening does not apply the cold "fingerprint" verb to the
     *  listener's own songs; matches this file's own
     *  [FINGERPRINT_SCOPE_ENTRY_ROW_TITLE] precedent, which already retired that verb in favor of "acoustic
     *  signature" / "identify" framing. */
    const val RESTART_IDENTIFICATION_EXPLANATION =
        "Re-examines every song's acoustic signature and identifies each one anew — worthwhile " +
            "after correcting tags, or should a match prove wrong. Songs you have already reviewed " +
            "return to the queue, and their prior matches are cleared."

    /** **The caption shown under the
     *  pill when it is disabled** (fingerprint compute consent is off, so a
     *  restart would have nothing to re-run; [AcoustIdSettingsScreen]'s own
     *  `enrichmentEnabled` toggle gates this). Quotes the REAL toggle title
     *  ([ENRICHMENT_ENABLED_TOGGLE_TITLE]) rather than a paraphrased control
     *  name that names no control that actually exists on the screen; same
     *  interpolation shape [JOINT_REQUIREMENT_HINT] already proves compiles
     *  as a `const val`. */
    const val RESTART_IDENTIFICATION_DISABLED_CAPTION =
        "Turn on \"$ENRICHMENT_ENABLED_TOGGLE_TITLE\" above to use this."

    /** **The post-confirm Toast.**
     *  Vox canon has no `SnackbarHost` (see
     *  [com.voxmachinaaudio.player.ui.components.StoragePermissionGateDialog]'s
     *  own class KDoc, "refusal feedback via Toast at call site"), shared
     *  literally across both legs, since a restart's async-worker latency is
     *  identical regardless of which leg fired it. */
    const val RESTART_IDENTIFICATION_CONFIRMED_TOAST =
        "Restarting — songs will re-enter the review queue shortly."

    /** **The folder-re-inclusion confirmation.** Mirrors
     *  [RESTART_IDENTIFICATION_CONFIRMED_TOAST]'s register and async-latency
     *  framing: re-including a folder widens the leg's scope and wakes its
     *  driver, but the lookup is a bounded-latency background pass, so the
     *  listener needs the SAME "something started, look here shortly"
     *  confirmation the restart action already gives, so the twin actions
     *  give symmetric feedback. Shared across both legs
     *  (identical latency regardless of which leg re-included). Fired ONLY on a
     *  re-inclusion (`toRemove` non-empty), never on an exclusion-only edit. */
    const val RESCOPE_REINCLUDE_CONFIRMED_TOAST =
        "Identifying — songs in the newly included folders will appear in the review queue shortly."

    // The reassurance caption.
    // Shared across both spokes (EnrichmentSourceProgressSection is the ONE
    // shared composable); the hazard and the fix are identical on
    // either leg. Shown only on the paced/paused states adjacent to the
    // "Restart Identification" footer; names Restart's REAL purpose (tag or
    // folder changes made elsewhere) rather than the false "restart never
    // helps".

    /** The single reassurance wording, shown at every screen-class × font-scale
     *  combination — its `Text` call site (`EnrichmentSourceProgressSection`)
     *  wraps rather than truncating, so no shortened variant is needed. */
    const val ENRICHMENT_PROGRESS_REASSURANCE =
        "This resolves on its own — restart only after tag or folder changes elsewhere."
}
