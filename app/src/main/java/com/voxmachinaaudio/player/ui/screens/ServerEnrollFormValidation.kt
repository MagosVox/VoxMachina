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

package com.voxmachinaaudio.player.ui.screens

/**
 * Submit-enabled predicate for the add-server / edit-credentials form —
 * Pure, Compose-free, unit-testable.
 *
 * Deliberately permissive on [baseUrl] shape (no scheme/host parsing here —
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll]'s
 * own `canonicalAuthorityOrNull` is the single source of truth for what
 * counts as a parseable address; this predicate only blocks the
 * unambiguous "nothing typed" case so Submit isn't tappable on an empty
 * form. A genuinely malformed non-blank address still reaches the facade
 * and returns [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome.InvalidBaseUrl],
 * which the form renders as authored copy — duplicating the parse logic
 * here would only risk the two verdicts drifting apart).
 *
 * [requireBaseUrl] is `false` in Edit-Credentials mode:
 * that mode never renders the address field (the address
 * is fixed at enroll time and the typed value is discarded at the
 * `onEditCredentials` call site), so gating Submit on a field the user
 * cannot see or fill permanently disables it.
 */
fun canSubmitServerForm(
    baseUrl: String,
    username: String,
    password: String,
    requireBaseUrl: Boolean = true,
): Boolean =
    (!requireBaseUrl || baseUrl.isNotBlank()) && username.isNotBlank() && password.isNotBlank()

/**
 * Submit-enabled predicate for the Subsonic lane. Scheme-aware sibling of [canSubmitServerForm]:
 * the [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.ApiKey]
 * scheme authenticates with a SINGLE opaque key (carried in the [password]
 * field, which the adapted form relabels "API key") and NO username —
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider.authQueryParams]
 * maps `ApiKey` to `{"apiKey": secret}`, consulting no username at all. The
 * ApiKey arm therefore gates on address + key only; the adapted form suppresses
 * the username field entirely, so gating Submit on a username the operator can
 * neither see nor fill would permanently disable it (the same failure shape
 * [requireBaseUrl] = false avoids in Edit mode).
 *
 * Every OTHER scheme — [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.TokenSalt],
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.LegacyPassword],
 * and `null` (Auto) — keeps the username+password gate verbatim by delegating
 * to [canSubmitServerForm]: the non-ApiKey Subsonic form IS the base form, so
 * reuse (not a divergent copy) is the truthful shape, and it keeps the two
 * predicates from drifting where they are meant to be identical.
 *
 * Note the deliberate asymmetry with the sibling [canSubmitJellyfinPasswordForm],
 * which COPIES the base gate rather than delegating (its own KDoc explains why:
 * a future Jellyfin-vs-base divergence should not have to silently overload one
 * shared predicate). Both choices are lawful; they differ because this lane's
 * non-ApiKey branch is meant to REMAIN the base form (the ApiKey arm is where
 * Subsonic diverges), whereas the Jellyfin lane reserves room to diverge as a
 * whole. A future fourth credential lane should decide by that same test.
 */
fun canSubmitSubsonicForm(
    baseUrl: String,
    username: String,
    password: String,
    authScheme: com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme?,
    requireBaseUrl: Boolean = true,
): Boolean =
    if (authScheme == com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme.ApiKey) {
        (!requireBaseUrl || baseUrl.isNotBlank()) && password.isNotBlank()
    } else {
        canSubmitServerForm(baseUrl, username, password, requireBaseUrl)
    }

/**
 * Submit-enabled predicate for the Jellyfin password credential archetype.
 * Deliberately the
 * SAME shape as [canSubmitServerForm] (base URL + username + password) —
 * Jellyfin's `AuthenticateByName` rung is the "ListenBrainz-inline flavor of
 * username+password", not a structurally different form. Kept
 * as its own function (rather than reusing [canSubmitServerForm] directly at
 * call sites) so a future divergence between the two lanes' gating rules
 * does not require silently overloading one shared predicate's meaning.
 */
fun canSubmitJellyfinPasswordForm(
    baseUrl: String,
    username: String,
    password: String,
    requireBaseUrl: Boolean = true,
): Boolean =
    (!requireBaseUrl || baseUrl.isNotBlank()) && username.isNotBlank() && password.isNotBlank()

/**
 * Submit-enabled predicate for the Jellyfin Quick Connect alternative — only
 * the base URL is operator-entered (the code/secret are server-minted); Edit
 * mode never offers Quick Connect against a blank address either, since the
 * address is fixed at enroll time exactly as [canSubmitServerForm]'s own
 * `requireBaseUrl` contract documents.
 */
fun canInitiateJellyfinQuickConnect(baseUrl: String, requireBaseUrl: Boolean = true): Boolean =
    !requireBaseUrl || baseUrl.isNotBlank()

/**
 * Jellyfin credential-entry mode for the enroll/edit dialog — the two
 * archetypes inside the SAME dialog surface. Lives here (not in the
 * composable file) so [initialJellyfinCredentialMode] stays pure and
 * unit-testable.
 */
internal enum class JellyfinCredentialMode { PASSWORD, QUICK_CONNECT }

/**
 * Edit-dialog defaults for a Jellyfin row.
 * Carries the credential SHAPE alongside the username so
 * the Edit dialog does not collapse a Quick-Connect-originated
 * [com.voxmachinaaudio.player.network.credential.NetworkCredential.TokenWithUsername]
 * row and a credential-less row into the same blank-Password starting state.
 *
 * - [username] — the stored credential's username half (BOTH shapes carry
 *   one; the password/token half never round-trips to glass), or
 *   `""` for a missing/[com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.needsCredentials]
 *   row.
 * - [quickConnectOriginated] — `true` exactly when the stored credential is
 *   `TokenWithUsername`-shaped, which for the Jellyfin lane is minted ONLY
 *   by the Quick Connect enroll path
 *   ([com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 *   own `credentialToStoreFor`: `Password` → `UsernamePassword`,
 *   `QuickConnectSecret` → `TokenWithUsername`).
 */
data class JellyfinEditDefaults(
    val username: String,
    val quickConnectOriginated: Boolean,
)

/**
 * Which [JellyfinCredentialMode] the edit dialog opens in — pure, Compose-
 * free. A Quick-Connect-originated row re-opens
 * straight into the Quick Connect flow (its stored credential has no
 * password half a Password-mode form could re-enter); everything else —
 * password-originated or credential-less — opens in Password mode.
 */
internal fun initialJellyfinCredentialMode(quickConnectOriginated: Boolean): JellyfinCredentialMode =
    if (quickConnectOriginated) JellyfinCredentialMode.QUICK_CONNECT else JellyfinCredentialMode.PASSWORD

/**
 * Whether an ASYNCHRONOUS Quick Connect result may still be applied — pure,
 * Compose-free. The initiate round trip
 * and the poll loop both complete on the dialog-lifetime scope; by the time
 * either completes, the operator may have tapped "Use password instead" and
 * begun typing. Callers MUST read the CURRENT mode state at the point of
 * write (never the mode captured at launch) and discard the result — never
 * write `quickConnectState`, never submit — unless Quick Connect mode still
 * holds. This is the belt to the in-flight-job cancellation's braces: a
 * cancel can race a completion, but this write-time re-check cannot.
 */
internal fun shouldApplyQuickConnectResult(mode: JellyfinCredentialMode): Boolean =
    mode == JellyfinCredentialMode.QUICK_CONNECT

/**
 * Pure decision ladder for ONE Quick Connect poll tick; the UI layer owns the
 * loop. Compose-free, unit-testable in isolation from
 * [JellyfinAuthNegotiator.pollQuickConnectOnce][com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.pollQuickConnectOnce]'s
 * own suspend call.
 *
 * **Advisory, degrade-on-any-failure.** [QuickConnectPollDecision.GIVE_UP]
 * covers BOTH a single [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed]
 * tick AND the bounded window elapsing — this ladder never distinguishes "a
 * transient blip, keep trying" from "genuinely gone", because the
 * rule is that ANY Quick Connect failure degrades silently to the password
 * fields, never a retry-vs-abort judgment call surfaced to the operator.
 */
enum class QuickConnectPollDecision { KEEP_POLLING, APPROVED, GIVE_UP }

fun decideQuickConnectPoll(
    outcome: com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome,
    elapsedMs: Long,
    windowMs: Long,
): QuickConnectPollDecision = when {
    outcome is com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome.Approved ->
        QuickConnectPollDecision.APPROVED
    outcome is com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed ->
        QuickConnectPollDecision.GIVE_UP
    elapsedMs >= windowMs -> QuickConnectPollDecision.GIVE_UP
    else -> QuickConnectPollDecision.KEEP_POLLING
}

// =============================================================================
// Plex lane
// =============================================================================

/**
 * Plex credential-entry mode: both vessels, PIN primary.
 * Unlike [JellyfinCredentialMode] (where Password is
 * the primary vessel and Quick Connect the alternative), [PIN] is the mode
 * the dialog opens into by default ([initialPlexCredentialMode]) — it is the
 * flow plex.tv itself steers users toward, and never requires a listener to
 * excavate a token from their account settings. [TOKEN_PASTE] is the
 * universal fallback for air-gapped/advanced setups; either alone
 * weakens the door.
 */
internal enum class PlexCredentialMode { PIN, TOKEN_PASTE }

/** Add mode always opens PIN-primary (GT-D1). Edit mode does too — a fresh
 *  PIN re-link is the primary re-entry path for THIS lane exactly as it is
 *  the primary enroll path; there is no Plex analogue of Jellyfin's
 *  Quick-Connect-originated-row special-case; because a Plex credential
 *  refresh (§ R-NT-3) is silent and automatic, Edit mode is only ever
 *  reached for a genuinely dead credential, where a fresh link is always
 *  the correct default regardless of how the row was first enrolled. */
internal fun initialPlexCredentialMode(): PlexCredentialMode = PlexCredentialMode.PIN

/**
 * The Plex PIN sub-flow's own state — pure, Compose-free (mirrors
 * [QuickConnectUiState]'s own shape/rationale one file up, sibling file
 * split only because [PlexPinFlow] itself is a `network.plex` type and this
 * file already hosts every OTHER lane's pure UI-adjacent state, per the
 * existing house pattern of collecting per-lane pure helpers here rather
 * than scattering enum/sealed-state declarations across composable files).
 * [AwaitingApproval] carries only the operator-facing 4-char code — unlike
 * [QuickConnectUiState.AwaitingApproval], the bounded-window/re-sign timing
 * itself lives inside [PlexPinFlow.pollUntilApprovedOrTimeout] (a single
 * suspend call the dialog awaits), not a per-tick Compose loop this state
 * machine would need to re-key on.
 */
internal sealed interface PlexPinUiState {
    data object Idle : PlexPinUiState
    data object Initiating : PlexPinUiState
    data class AwaitingApproval(val code: String) : PlexPinUiState

    /**
     * The single [TimedOut] case
     * this splits FROM conflated two genuinely different failures under one
     * "switch back" copy: (1) the `createPin` call itself never landed (no
     * code was ever shown — a network-reachability failure against plex.tv,
     * never the listener's fault) and (2) a code WAS shown but the bounded
     * approval window elapsed with nobody approving it (a listener-timing
     * outcome, not a network one). Truthful copy differs by which happened —
     * see [beginPlexPin]'s own two failure sites in `ServersSectionSettings.kt`.
     */
    data object InitiateFailed : PlexPinUiState

    /** See [InitiateFailed]'s own KDoc — the approval-window-elapsed case. */
    data object ApprovalExpired : PlexPinUiState

    /**
     * A THIRD truthful case,
     * distinct from both [InitiateFailed] (no code was ever shown) and
     * [ApprovalExpired] (the window genuinely elapsed unapproved): a code
     * WAS shown and the wait was interrupted by a network fault mid-poll
     * (see [com.voxmachinaaudio.player.network.plex.PlexPinFlow.PlexPinNetworkFaultException]) —
     * the listener may still be mid-approval when the connection dropped,
     * so this is never framed as "that code expired" (false self-blame).
     */
    data object PollInterrupted : PlexPinUiState
    data class Approved(val token: String) : PlexPinUiState
}

/**
 * Submit-enabled predicate for the Plex PIN vessel — Submit is only ever
 * live once [PlexPinUiState.Approved] has actually landed (the poll's own
 * bounded window is what gates approval; there is no "submit early" path,
 * since [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted]
 * requires the approved token up front). [requireBaseUrl] mirrors every
 * sibling predicate's Edit-mode contract.
 */
internal fun canSubmitPlexPinForm(
    baseUrl: String,
    pinState: PlexPinUiState,
    requireBaseUrl: Boolean = true,
): Boolean = (!requireBaseUrl || baseUrl.isNotBlank()) && pinState is PlexPinUiState.Approved

/**
 * Submit-enabled predicate for the Plex token-paste fallback vessel — GT-D1's
 * "universal fallback for air-gapped/advanced setups": only a non-blank
 * address and a non-blank pasted token are required, no PIN machinery
 * involved at all.
 */
fun canSubmitPlexTokenPasteForm(
    baseUrl: String,
    token: String,
    requireBaseUrl: Boolean = true,
): Boolean = (!requireBaseUrl || baseUrl.isNotBlank()) && token.isNotBlank()

/**
 * One tri-source (GT-6/GT-6-bis) address candidate for the Plex discovery
 * area — [PlexAddressCandidateSource.GDM] rows are unauthenticated LAN-local
 * hints ([com.voxmachinaaudio.player.network.plex.GdmClient], available
 * from the dialog's first frame, no account link required);
 * [PlexAddressCandidateSource.ACCOUNT] rows are `/resources`-resolved,
 * GT-3-excluded-of-relay server connections (only populated once a PIN/token
 * has actually authenticated — GT-6-bis: "`/resources` is queried in
 * PARALLEL with GDM... whenever an account link exists"). Both are
 * PREFILL-ONLY (mirrors [JellyfinDiscoveryHint]'s own contract) — selecting
 * one only writes [address] into the shared base-URL field; the real
 * confirm-before-persist `/identity` probe still runs at Submit time exactly
 * as manual entry does.
 */
internal enum class PlexAddressCandidateSource { GDM, ACCOUNT }

internal data class PlexAddressCandidate(
    val label: String,
    val address: String,
    val source: PlexAddressCandidateSource,
)

/**
 * The result of [ServersSectionSettings]'s `onPlexPinInitiate` callback — the
 * operator-facing 4-char [code] plus the [pinId]/[keyPair] the SUBSEQUENT
 * `onPlexPinAwaitApproval` call and, on approval,
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.PlexEnrollCredentials.PinCompleted]
 * itself both need. [keyPair] is
 * [com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair] (a
 * PUBLIC type — only the [com.voxmachinaaudio.player.network.plex.PlexEd25519]
 * crypto-primitives OBJECT that mints it is `internal`), so this data class
 * carries no visibility-leak risk despite living in the `internal`-typed UI
 * layer here.
 */
internal data class PlexPinInitiation(
    val code: String,
    val pinId: Long,
    val keyPair: com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair,
)
