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

/**
 * User-facing copy for the AcoustID contribution surface (the submission
 * screen and its consent, attestation and disclosure text).
 *
 * **Sibling of [EnrichmentReviewCopy], not a merge into it.** This is a
 * distinct feature (an outbound public write under the listener's OWN
 * account) with its own consent tier and its own disclosure; the
 * two files stay separate so the vocabulary-leak sweep of [EnrichmentReviewCopy]
 * and this file's own sweep can each be audited without wading through the
 * other's constants.
 *
 * **Register: elevated disclosure voice.** Disclosure copy is written in full,
 * uncontracted sentences throughout (no "you're/you've/don't/it's/can't/won't/hasn't",
 * spelled out in full instead), with load-bearing warnings ("permanent and
 * public", "cannot be recalled") kept bare and unsoftened. This surface
 * standardizes on "fingerprint(s)", plainly, throughout, deliberately. The
 * artifact this screen is about is literally being PUBLISHED (a permanent,
 * public write under the listener's own account), so naming it plainly is the
 * correct register HERE, in contrast to the passive local-listening surfaces
 * ([EnrichmentReviewCopy] and its siblings) which describe the SAME artifact
 * with softer verbs like "identify" / "listen" because those surfaces only
 * ever read, never publish. "index / batch / tuple / dormancy / INV" (the
 * internal plumbing vocabulary) never reach a string literal here.
 *
 * The disclosure text ([DISCLOSURE_BODY]) is rendered in three places: folded
 * into [com.voxmachinaaudio.player.ui.components.AcoustIdAttestationDialog]'s
 * pre-submit confirmation, reachable in full on demand via this screen's own
 * expandable "Learn more" disclosure block, and reflected as its own section
 * in [com.voxmachinaaudio.player.ui.screens.PrivacyPolicyScreen]. The
 * wording is a plain-language disclosure, not a final legal instrument.
 */
object AcoustIdSubmissionCopy {

    // ---- Consent tier (MetadataArtworkScreen) ----

    /** The NEW, third, default-DENY toggle — distinct from the lookup/egress
     *  toggle above it. Named as an ACT the listener takes ("give
     *  back"), mirroring the egress toggle's own "Consult the open music
     *  archives" verb-first shape. */
    const val SUBMISSION_CONSENT_TOGGLE_TITLE = "Give fingerprints back to AcoustID"

    /** Inline, structural disclosure beneath the toggle, reachable without
     *  leaving this screen, mirroring [EnrichmentReviewCopy.EGRESS_CONSENT_DISCLOSURE]'s
     *  own load-bearing placement. Names what a submission IS (permanent,
     *  public, attributed) plainly, without a promise of incorporation. */
    const val SUBMISSION_CONSENT_DISCLOSURE =
        "With this enabled, you may offer fingerprints the archive does not yet recognize " +
            "back to AcoustID, under your own account — never the Engine's. Each contribution " +
            "is permanent and public, entered into AcoustID's shared archive; AcoustID " +
            "reviews what it receives, and not everything offered is necessarily kept."

    /** Entry row, reached from Metadata & Artwork, in the egress tier (down
     *  with the network-facing controls). Visible only once
     *  [SUBMISSION_CONSENT_TOGGLE_TITLE] is on. */
    const val CONTRIBUTE_ENTRY_ROW_TITLE = "Contribute to AcoustID"
    const val CONTRIBUTE_ENTRY_ROW_SUBTITLE = "Offer what the archive does not yet recognize, under your own account."

    // ---- Screen ----

    const val SCREEN_TITLE = "CONTRIBUTE TO ACOUSTID"

    // ---- Key entry (no personal key stored yet) ----

    const val KEY_ENTRY_HEADER = "This uses your own AcoustID account, never the Engine's."
    const val KEY_ENTRY_BODY =
        "Sign in (or create a free account) at acoustid.org, then paste your personal API key " +
            "below. The Engine never sees or stores anyone else's key — only what you enter here, " +
            "on this device."
    const val KEY_ENTRY_FIELD_LABEL = "Your AcoustID API key"
    const val KEY_ENTRY_SAVE_ACTION = "Save key"
    const val KEY_SAVED_CHANGE_ACTION = "Change key"
    const val KEY_SAVED_REMOVE_ACTION = "Remove key"
    const val KEY_SAVED_HINT = "Your key is stored on this device only."

    // ---- Candidate list ----

    const val EMPTY_LIST_BODY = "Nothing to send right now — every checked song has either found a match or has not been checked yet."

    /** Mirrors [EnrichmentReviewCopy.JOINT_REQUIREMENT_HINT]'s
     *  own idiom: a NEVER-populated candidate list because a required
     *  upstream toggle is still off reads very differently from the genuine
     *  "everything already matched" empty case ([EMPTY_LIST_BODY]); this
     *  names the required toggles explicitly rather than leaving the
     *  listener to guess why the list is empty. */
    const val EMPTY_LIST_UPSTREAM_OFF_HINT =
        "Nothing to send yet — this list only fills once \"${EnrichmentReviewCopy.ENRICHMENT_ENABLED_TOGGLE_TITLE}\" " +
            "and \"${EnrichmentReviewCopy.EGRESS_CONSENT_TOGGLE_TITLE}\" are both turned on, back in Metadata & Artwork."

    /** [upstreamTogglesOn] = the local fingerprint-compute toggle AND the
     *  network-egress toggle are BOTH on (the joint precondition for any
     *  candidate ever reaching this list at all). Branches between the
     *  genuine "all caught up" empty state and the "you haven't turned the
     *  feature on yet" empty state. */
    fun emptyListBody(upstreamTogglesOn: Boolean): String =
        if (upstreamTogglesOn) EMPTY_LIST_BODY else EMPTY_LIST_UPSTREAM_OFF_HINT

    const val SELECT_ALL_LABEL = "Select all"
    const val SELECT_NONE_LABEL = "Select none"

    fun submitButtonLabel(count: Int): String =
        if (count == 1) "Contribute 1 fingerprint" else "Contribute $count fingerprints"

    // Attestation dialog (pre-submit).

    const val ATTESTATION_TITLE = "Contribute to AcoustID"

    /** [count] = the real, live selection count. Register = invitation to a
     *  shared work, not an indemnity form: asks for good-faith accuracy, not
     *  perfection.
     *
     *  Folds the load-bearing stakes from [DISCLOSURE_BODY]
     *  directly into this dialog's own text: permanent, public, published
     *  under CC-BY-SA (reusable by anyone including other software), and
     *  cannot be undone. This is the pre-submit confirmation; a listener must
     *  not be able to reach the real submit call without having read these
     *  stakes in THIS dialog, not merely somewhere else reachable in
     *  principle. */
    fun attestationBody(count: Int): String {
        val plural = if (count == 1) "fingerprint" else "fingerprints"
        return "You are about to offer $count $plural to the AcoustID archive under your own " +
            "name — never the Engine's. Offer only what you have made true: whatever titles, " +
            "artists, and albums you attach travel with each fingerprint into the archive, " +
            "credited to you. This is a permanent and public act. Once given, each fingerprint " +
            "joins AcoustID's public archive under a Creative Commons Attribution-ShareAlike " +
            "license — free for anyone, and any software, to reuse. It cannot be recalled."
    }

    const val ATTESTATION_CONFIRM_ACTION = "Send"
    const val ATTESTATION_CANCEL_ACTION = "Not yet"


    /** The full disclosure: public, permanent, redistributable under CC-BY-SA,
     *  attributed to the listener's own key, no promise of incorporation. Plain
     *  language, not a final legal instrument.
     *
     *  **Rendered in three places:** its stakes are folded into
     *  [attestationBody]'s own pre-submit dialog text; the FULL text below is
     *  reachable on demand via [AcoustIdSubmissionScreen]'s own "Learn more"
     *  dialog ([DISCLOSURE_LEARN_MORE_ACTION]); and a matching section is
     *  reflected in [com.voxmachinaaudio.player.ui.screens.PrivacyPolicyScreen]. */
    const val DISCLOSURE_BODY =
        "Anything you offer becomes part of AcoustID's public archive. It is published in " +
            "their daily open-data releases under a Creative Commons Attribution-ShareAlike " +
            "license, attributed to your AcoustID account — free for anyone, and any software, " +
            "to reuse. Once given, it cannot be recalled. AcoustID reviews each contribution on " +
            "its own terms; the Engine cannot promise that what you offer will be kept, or " +
            "matched to any particular recording."

    const val DISCLOSURE_LEARN_MORE_ACTION = "Learn more about what happens to your fingerprints"

    // ---- Submit outcome feedback ----

    const val SUBMIT_IN_FLIGHT_LABEL = "Sending…"

    /** The durable-enqueue success message
     *  ([com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmitUiState.Queued]).
     *  Contributions are enqueued, not sent synchronously per song: there is
     *  no wait and no per-tap outcome. */
    const val SUBMIT_QUEUED_MESSAGE =
        "Queued — the Engine will contribute these fingerprints in the background."

    const val SUBMIT_FEATURE_FATAL_MESSAGE = "Your AcoustID key looks incomplete — please re-enter it."

    /** [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome.ConsentRevoked]:
     *  the boundary-level re-check of [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.submissionConsentEnabled]
     *  found consent OFF at the moment of dispatch (e.g. turned off in
     *  another tab mid-flow) — nothing was sent. */
    const val SUBMIT_CONSENT_REVOKED_MESSAGE = "Submission consent was turned off — nothing was sent."

    /** The fault-isolation
     *  outcome ([com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome.UnexpectedFailure]).
     *  Deliberately does NOT claim "nothing was sent" the way
     *  [SUBMIT_CONSENT_REVOKED_MESSAGE] does — the attestation write and the
     *  worker enqueue are two separate steps, and a throw can land between
     *  them (that outcome's own KDoc). Names the honest possibility instead
     *  of a false all-or-nothing claim, and points at the safe recovery. */
    const val SUBMIT_UNEXPECTED_FAILURE_MESSAGE =
        "An unexpected error interrupted this contribution. Some of the selected songs may " +
            "already be marked ready and will still be sent in the background; others may not " +
            "have been. Select what you intend to contribute and try again."


    const val DISMISS_RESULT_ACTION = "OK"
    const val UNTITLED_SONG_LABEL = "Untitled"

    /** [RemoveKeyConfirmDialog][com.voxmachinaaudio.player.ui.screens.enrichment.RemoveKeyConfirmDialog]'s
     *  title/body/cancel, centralized here matching the [DISMISS_RESULT_ACTION]/[UNTITLED_SONG_LABEL]
     *  precedent above, rather than staying as inline literals in the Screen
     *  file. [KEY_SAVED_REMOVE_ACTION] above is already reused as this
     *  dialog's confirm-button label. */
    const val REMOVE_KEY_DIALOG_TITLE = "Remove AcoustID Key"
    const val REMOVE_KEY_DIALOG_BODY =
        "Remove your stored AcoustID key from this device? You can re-enter it at any time."
    const val REMOVE_KEY_DIALOG_CANCEL_ACTION = "Cancel"

    // Two-tab surface.

    /** Tab titles, folded with a live count via [tabLabel]. Elevated register
     *  (class KDoc) — plain nouns naming what each tab holds, not a verb
     *  phrase. */
    const val TAB_UNSUBMITTED_TITLE = "Unsubmitted"
    const val TAB_SUBMITTED_TITLE = "Submitted"

    /** [base] = [TAB_UNSUBMITTED_TITLE] or [TAB_SUBMITTED_TITLE]; [count] =
     *  that tab's own live row count ([com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.unsubmittedCandidates]/[com.voxmachinaaudio.player.ui.viewmodel.AcoustIdSubmissionViewModel.submittedRows]
     *  size). Parenthetical count, matching the app's own filter-chip count
     *  idiom (`LibraryScreen`'s "Filters · N"; digits only, no separate
     *  plural form needed for a bare count). */
    fun tabLabel(base: String, count: Int): String = "$base ($count)"

    /** Submitted ledger, read-only, no actions. The body
     *  string itself uses no "fingerprint" vocabulary (a plain "contributed"
     *  reads cleanly here without it); this file's elevated register is
     *  carried by the disclosure/attestation strings above, not by every
     *  string uniformly. */
    const val SUBMITTED_EMPTY_BODY = "You have not contributed anything yet."

    /** [PendingEnrichmentEntity.submissionStatus][com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.submissionStatus]
     *  raw values (`pending`/`imported`/`sent`) — internal plumbing strings,
     *  never rendered directly; see [submissionStatusLabel] for the user-facing
     *  mapping. [SUBMISSION_STATUS_QUEUED_LABEL] is NOT one of these raw
     *  values — it is a display-only status derived at the UI layer from
     *  [com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow.submittedAtMs]
     *  being null (see
     *  [PendingEnrichmentDao.observeSubmittedRows]'s own KDoc for the
     *  amendment this covers). */
    const val SUBMISSION_STATUS_QUEUED_LABEL = "Queued"

    /** Disambiguates WHO reviews a `pending` contribution:
     *  AcoustID's own backend
     *  resolution, not the Engine and not a human curator the listener might
     *  otherwise imagine. Elevated, uncontracted register matching this
     *  file's disclosure copy. */
    const val SUBMISSION_STATUS_PENDING_LABEL = "Pending at AcoustID"
    const val SUBMISSION_STATUS_IMPORTED_LABEL = "In the archive"
    const val SUBMISSION_STATUS_SENT_LABEL = "Sent"

    /** Maps a display status to its Submitted-ledger label. `queued` is a
     *  UI-derived status (see [SUBMISSION_STATUS_QUEUED_LABEL]'s own KDoc),
     *  never a raw [PendingEnrichmentEntity.submissionStatus] value — callers
     *  pass it in explicitly once they have already determined
     *  [com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow.submittedAtMs]
     *  is null, NOT by passing the (also-null, for a queued row) raw
     *  `submissionStatus` through unchanged. `pending` = AcoustID has not yet
     *  resolved the contribution; `imported` = AcoustID accepted it into the
     *  archive; `sent` = the terminal null-id ack (
     *  "unverifiable", never polled further) — sent and accounted for, even
     *  though its own resolution is never separately confirmed. An
     *  unrecognized or null status (defensive only — [PendingEnrichmentDao.recordSubmissionAck]
     *  always writes a status together with [PendingEnrichmentEntity.submittedAtMs]
     *  in practice, and every genuinely queued row is now routed through the
     *  explicit `"queued"` branch before it ever reaches this function) falls
     *  back to [SUBMISSION_STATUS_SENT_LABEL] — the least presumptuous
     *  reading available once the queued case has already been ruled out. */
    fun submissionStatusLabel(status: String?): String = when (status) {
        "queued" -> SUBMISSION_STATUS_QUEUED_LABEL
        "pending" -> SUBMISSION_STATUS_PENDING_LABEL
        "imported" -> SUBMISSION_STATUS_IMPORTED_LABEL
        "sent" -> SUBMISSION_STATUS_SENT_LABEL
        else -> SUBMISSION_STATUS_SENT_LABEL
    }
}
