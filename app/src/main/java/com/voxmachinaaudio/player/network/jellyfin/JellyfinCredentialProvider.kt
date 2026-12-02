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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.RefreshOutcome

/**
 * The two Jellyfin credential shapes a [JellyfinCredentialProvider] may
 * hold. Which
 * shape a given provider holds determines [JellyfinCredentialProvider.onAuthRejected]'s
 * ENTIRE branch — see that method's KDoc.
 */
sealed interface JellyfinCredentialShape {
    val kind: JellyfinCredentialShapeKind

    /** Durable username+password — the credential a silent re-auth (a fresh
     *  `AuthenticateByName` call) can be attempted against. */
    data class Password(val username: String, val password: String) : JellyfinCredentialShape {
        override val kind: JellyfinCredentialShapeKind get() = JellyfinCredentialShapeKind.PASSWORD

        /** Mirrors [com.voxmachinaaudio.player.network.credential.NetworkCredential.UsernamePassword]'s
         *  own redaction discipline; never rely on the default `data class`
         *  [toString]. */
        override fun toString(): String = "Password(username=$username, password=<redacted>)"
    }

    /** Durable TOKEN ONLY — minted via Quick Connect, no password ever
     *  obtained. Silent re-auth is structurally impossible: there is
     *  nothing to re-authenticate WITH. */
    data object TokenOnly : JellyfinCredentialShape {
        override val kind: JellyfinCredentialShapeKind = JellyfinCredentialShapeKind.TOKEN_ONLY
    }
}

/**
 * [CredentialProvider] for the Jellyfin lane.
 * Unlike [com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider]
 * (stateless — mints a fresh salt/token query-param pair on every single
 * call via its own [CredentialProvider.decorateUrl] override), this
 * provider is genuinely STATEFUL: [currentHeaders] returns the SAME held
 * [token] until
 * [onAuthRejected] successfully rotates it. [decorateUrl] is left at its
 * interface default (identity) — Jellyfin auth is header-carried only,
 * never query-carried (the sole other override,
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider],
 * remains the ONLY lane with a header-free auth surface; this class does
 * not add a second `decorateUrl` override).
 *
 * **Reverse-proxy Authorization stripping — ONE failure mode spanning
 * enrollment confirm AND streaming .**
 * Because this lane's auth is header-carried, a reverse proxy that strips
 * or fails to forward the `Authorization` header produces a distinctive
 * split-brain: enrollment SUCCEEDS (the unauthenticated
 * `/System/Info/Public` confirm needs no header, and `AuthenticateByName`'s
 * credential rides the request body), yet every LATER authenticated
 * browse/stream request 401s at the proxy. Under that topology this
 * provider's silent-renewal machine re-authenticates SUCCESSFULLY on every
 * 401 and is still refused on the next data request — which is precisely
 * the renewal-succeeds-then-prompt-401 cycle case 5 below eventually
 * latches as a positive rejection. That latch is the correct bounded
 * behavior for what this provider can witness, but consumers of the verdict
 * must NOT flatly present it as "wrong password": the recourse copy on
 * stream-time credential surfaces teaches the proxy cause alongside
 * credential re-entry (see
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason]'s
 * `userVisibleCopy` and the Jellyfin-shaped
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll]
 * overload's own KDoc).
 *
 * **Two-shape [onAuthRejected] branch.**
 * - [JellyfinCredentialShape.TokenOnly]: EVERY rejection is immediately
 *   positive — [hasPositivelyRejected] flips `true` on the very first call,
 *   ZERO network calls, [RefreshOutcome.NotRefreshable] returned
 *   immediately (there is no password to re-auth with; silent renewal is
 *   structurally impossible).
 * - [JellyfinCredentialShape.Password]: a one-shot latch (any
 *   SECOND call to this instance, ever, treated as an unconditional positive
 *   rejection) would be WRONG under [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]'s
 *   actual register-ONCE-at-enrollment lifecycle (see "Lifecycle" below):
 *   a SECOND, routine, weekly token-TTL 401 — an EXPECTED event
 *   under Jellyfin's default 168h token lifetime, arriving days after the
 *   first — would misfire as a permanent positive rejection with zero
 *   renewal attempted (silent renewal is weekly and
 *   invisible, not nagging), and a single transient ops failure
 *   (`IOException`/5xx) during ANY renewal attempt would latch this
 *   instance positively-rejected forever (ops
 *   failure is NEVER a credential verdict). The state machine:
 *
 *   1. **Every 401 event gets ONE silent `AuthenticateByName` attempt**,
 *      single-flight under [stateLock] (see "Single-flight" below) —
 *      UNLESS one of the two exceptions below already applies, in which
 *      case no network call is made for that event.
 *   2. **Renewal SUCCEEDS** → [token] rotates, [RefreshOutcome.Refreshed]
 *      returned, [lastSuccessfulRenewalAtMs] stamped, and this instance
 *      RE-ARMS: a LATER 401 (outside the prompt-rejection window below)
 *      gets its own fresh attempt — the one-shot latch is gone entirely.
 *   3. **Renewal FAILS with a positive rejection** (the `AuthenticateByName`
 *      call ITSELF comes back 401/[com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.AuthRejected]
 *      — the credential is genuinely bad) → [hasPositivelyRejected] flips
 *      `true`, TERMINAL for this instance's lifetime (see "Lifecycle").
 *   4. **Renewal FAILS with a transient ops error** (`IOException`/5xx/
 *      [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.OpsFailure]/
 *      [com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.MalformedEnvelope])
 *      → [RefreshOutcome.NotRefreshable] for THIS cycle,
 *      [hasPositivelyRejected] stays `false` — an ops failure is never a
 *      credential verdict  — and [lastTransientFailureAtMs] is
 *      stamped so this instance re-arms after [transientFailureBackoffMs]:
 *      a 401 arriving BEFORE that backoff elapses gets no fresh attempt
 *      (avoids hammering a server that just failed to answer at all); one
 *      arriving after does.
 *   5. **Prompt re-rejection after a successful renewal — bounded-cycle
 *      verification, NOT a zero-verification latch
 *      .** A 401 arriving within [renewalPromptRejectionWindowMs]
 *      of [lastSuccessfulRenewalAtMs] does NOT latch immediately on its
 *      first occurrence. **Motivating counter-case :** a shared
 *      Jellyfin account near the server's own ~10-token LRU session cap
 *      routinely EVICTS a just-minted token within seconds of issuing it —
 *      a VALID credential racing its own token's eviction, not a rejected
 *      one. Latching that race permanently (unrecoverable short of
 *      re-enrollment) would misdiagnose a healthy-but-crowded account as a
 *      bad password, exactly as a one-shot latch would.
 *      So this instance instead counts
 *      CONSECUTIVE prompt-rejection cycles
 *      ([consecutivePromptRejectionCycles], a "cycle" = one successful
 *      renewal immediately followed by another prompt 401): a 401 landing
 *      inside the window still earns ONE more single-flight
 *      `AuthenticateByName` attempt — the LRU-eviction case renews again
 *      cleanly here and, so long as no FURTHER prompt 401 follows, never
 *      latches. Only when the cycle count reaches
 *      [MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES] (2 — i.e.
 *      renew-succeeds → prompt 401 → renew-succeeds → prompt 401 AGAIN) does
 *      this latch [hasPositivelyRejected] `true`, TERMINAL like case 3 — a
 *      genuine renewal-succeeds-but-server-still-rejects loop is caught
 *      within two cycles (a matter of seconds), while the LRU race gets its
 *      one legitimate retry. [consecutivePromptRejectionCycles] resets to
 *      zero the moment a 401 arrives OUTSIDE the prompt window (routine TTL
 *      cadence resuming is evidence the credential is fine) — it is
 *      deliberately NOT reset by a transient ops failure (case 4's backoff
 *      path is unchanged and orthogonal to this counter).
 *
 *      **Declared residual .**
 *      Two INDEPENDENT LRU-eviction races landing within
 *      [renewalPromptRejectionWindowMs] of two SUCCESSIVE renewals are
 *      wire-indistinguishable from one genuine renew-succeeds-but-still-
 *      rejected loop — both present the identical observable sequence
 *      (renew-succeeds → prompt-401 → renew-succeeds → prompt-401) — and
 *      both latch [hasPositivelyRejected] `true` at cycle 2. This is an
 *      EPISTEMIC limit of this seam, not an oversight: the alternative
 *      (resetting [consecutivePromptRejectionCycles] on every successful
 *      renewal, so a same-shaped genuine loop could never accumulate past
 *      one cycle) would make the genuine reject-loop NEVER latch at all,
 *      defeating the duty to eventually surface a bad credential.
 *      Keep the 2-cycle bound; declare the residual rather than
 *      chase an unattainable distinction. **Bounded harm:** a false latch
 *      from this residual surfaces through the ordinary credential-edit /
 *      re-enrollment re-entry path (see "Lifecycle" below) — no data loss,
 *      no silent failure, just an earlier-than-ideal prompt for the user to
 *      re-confirm a credential that was in fact fine — and the trigger
 *      itself requires a DOUBLE-eviction cadence (two separate LRU
 *      evictions, each inside [renewalPromptRejectionWindowMs] of the
 *      renewal that preceded it) within roughly the window's own span
 *      (~60s at the production default), a narrow and infrequent shape
 *      even on a heavily-shared account.
 *
 *      **The machine's asymmetric failure direction is the safe
 *      one.** A credential whose genuine rejections are spaced consistently
 *      FARTHER APART than [renewalPromptRejectionWindowMs] (i.e. every 401
 *      lands outside the window) never reaches [MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES]
 *      and therefore never latches — this instance retries forever,
 *      silently, rather than ever surfacing a positive rejection. Named
 *      explicitly: this machine fails toward "never nags" rather than
 *      "nags too eagerly," which is the correct default for a renewal that is
 *      invisible, not nagging, but it is a real asymmetry a future
 *      reader should know is intentional, not an omission.
 *
 *   [renewalPromptRejectionWindowMs], [transientFailureBackoffMs], and
 *   [MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES] (the last a `const`, not
 *   constructor-injected — the cycle CAP is a classification rule, not a
 *   timing seam) are constructor/companion-configurable (production
 *   defaults [DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS] = 60s,
 *   [DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS] = 30s) purely so
 *   [com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProviderTest]
 *   can pin both windows against small values rather than waiting out the
 *   real durations — mirrors [JellyfinPlaySessionReporter]'s own
 *   `progressCadenceMs`/[clock] injection idiom.
 *
 * **Lifecycle.** This provider is
 * REGISTER-ONCE at enrollment: [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * constructs exactly one instance per enrolled server and
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.register]s
 * it once; the SAME instance then serves every open/seek/reconnect/browse/
 * report call for that server's entire enrolled lifetime.
 * The ONLY way a fresh instance replaces this one is a credential edit or
 * re-enrollment ([com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.register]
 * documents "a second `register` call for the same serverId replaces the
 * prior entry"), mirroring
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * own "credential-edit re-registration ... replaces the prior entry" idiom
 * for the Subsonic lane. Given that lifetime, a state machine that treats
 * "any second call, ever" as terminal is provably wrong — a genuinely
 * healthy server produces MANY 401s over an instance's real lifetime (one
 * per ~168h token TTL), every one of which is a routine, silently-renewable
 * event, not a rejection.
 *
 * **Single-flight — never CONCURRENT, bounded (not zero) SEQUENTIAL retries
 * (concurrent 401s must not stampede `AuthenticateByName`).**
 * The
 * [JellyfinCredentialShape.Password] branch runs entirely inside a
 * `synchronized(stateLock)` block — the JVM intrinsic lock, not a
 * `kotlinx.coroutines.sync.Mutex`, because [onAuthRejected] is a PLAIN
 * (non-`suspend`) interface method invoked from whatever thread
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream]'s own
 * blocking I/O runs on — a coroutine `Mutex` has no blocking `lock()`
 * counterpart safe to call outside a coroutine. Two threads racing into
 * [onAuthRejected] serialize on [stateLock] — this is the invariant that
 * never changes: no two `AuthenticateByName` calls ever execute
 * CONCURRENTLY on the wire for this instance. What DOES change under case
 * 5's bounded-cycle verification: the first thread to enter performs an
 * attempt and updates the timestamp/cycle state before releasing the lock;
 * the second thread, entering after, re-evaluates the SAME classification
 * ladder against the now-updated state — if the first thread just
 * succeeded, the second lands in the prompt-rejection window and, per case
 * 5, gets its OWN (still serialized, still sequential — never concurrent)
 * single-flight attempt rather than an immediate positive verdict, UNLESS
 * [consecutivePromptRejectionCycles] has already reached
 * [MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES]. A rejection storm therefore
 * costs at most [MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES] sequential
 * `AuthenticateByName` calls, never an unbounded stampede and never a
 * concurrent one — the LRU-eviction case is the reason this bound is
 * 2, not 1.
 *
 * **Cheap construction .** The constructor performs no
 * I/O and holds no lazily-resolved state — safe for the registry to
 * construct freely.
 *
 *  [toString] never surfaces [token] or (for
 * [JellyfinCredentialShape.Password]) the held password —
 * [JellyfinCredentialShape.Password] itself overrides its own [toString]
 * to the same discipline, so even a direct `shape.toString()` call by a
 * future caller stays redacted.
 */
class JellyfinCredentialProvider(
    private val apiClient: JellyfinApiClient,
    private val identity: JellyfinDeviceIdentity,
    private val shape: JellyfinCredentialShape,
    initialToken: String,
    /** See class KDoc case 5. Injectable for testing only — production
     *  default is [DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS]. */
    private val renewalPromptRejectionWindowMs: Long = DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS,
    /** See class KDoc case 4. Injectable for testing only — production
     *  default is [DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS]. */
    private val transientFailureBackoffMs: Long = DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS,
    /** Injectable for testing — production default is the real wall clock.
     *  Mirrors [JellyfinPlaySessionReporter]'s own `clock` constructor
     *  parameter idiom. */
    private val clock: () -> Long = System::currentTimeMillis,
) : CredentialProvider {

    companion object {
        /** See class KDoc case 5 ("Prompt re-rejection after a successful
         *  renewal"). */
        const val DEFAULT_RENEWAL_PROMPT_REJECTION_WINDOW_MS: Long = 60_000L

        /** See class KDoc case 4 ("transient ops error re-arm backoff"). */
        const val DEFAULT_TRANSIENT_FAILURE_BACKOFF_MS: Long = 30_000L

        /** See class KDoc case 5's bounded-cycle verification — the
         *  LRU-eviction counter-case gets exactly one extra retry cycle
         *  before a repeating prompt-401 loop is treated as a genuine
         *  positive rejection. Not constructor-injectable: this is a
         *  classification RULE, not a timing seam a test needs to shrink. */
        const val MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES: Int = 2
    }

    @Volatile
    private var token: String = initialToken

    private val stateLock = Any()

    /** Wall-clock time (per [clock]) of this instance's most recent
     *  SUCCESSFUL `AuthenticateByName` renewal, or `null` if none has ever
     *  succeeded. Guarded by [stateLock]. See class KDoc case 5. */
    private var lastSuccessfulRenewalAtMs: Long? = null

    /** Wall-clock time (per [clock]) of this instance's most recent
     *  TRANSIENT (ops-failure) renewal attempt, or `null` if none has ever
     *  occurred (or the most recent attempt was not transient). Guarded by
     *  [stateLock]. See class KDoc case 4. */
    private var lastTransientFailureAtMs: Long? = null

    /** Count of CONSECUTIVE (renewal-succeeds → prompt-401) cycles — case
     *  5's bounded-cycle verification, guarded by [stateLock]. Incremented
     *  on every prompt-window 401; reset to zero on any 401 arriving
     *  OUTSIDE the prompt window (routine cadence); left untouched by a
     *  transient ops failure. See class KDoc case 5. */
    private var consecutivePromptRejectionCycles = 0

    @Volatile
    private var positivelyRejected = false

    /** Headers for the NEXT outbound request — always the currently-held
     *  [token] (rotated in place by [onAuthRejected], never by a caller
     *  writing to this class directly). */
    override fun currentHeaders(): Map<String, String> =
        mapOf("Authorization" to JellyfinAuthHeader.build(identity, token))

    override fun onAuthRejected(): RefreshOutcome = when (shape) {
        JellyfinCredentialShape.TokenOnly -> {
            positivelyRejected = true
            RefreshOutcome.NotRefreshable
        }
        is JellyfinCredentialShape.Password -> synchronized(stateLock) {
            // Local shadow — a member-property smart cast does not survive
            // into the runCatching {} lambda capture below.
            val shape: JellyfinCredentialShape.Password = shape
            val now = clock()

            if (positivelyRejected) {
                // Already terminal — see class KDoc case 3/5.
                return@synchronized RefreshOutcome.NotRefreshable
            }

            val successAt = lastSuccessfulRenewalAtMs
            if (successAt != null && now - successAt < renewalPromptRejectionWindowMs) {
                // Case 5, bounded-cycle verification (LRU-eviction
                // counter-case — class KDoc): a prompt 401 no longer latches
                // on its first occurrence. It earns ONE more attempt UNLESS
                // this is already the second consecutive prompt-rejection
                // cycle, in which case the loop is genuine and terminal.
                consecutivePromptRejectionCycles++
                if (consecutivePromptRejectionCycles >= MAX_CONSECUTIVE_PROMPT_REJECTION_CYCLES) {
                    positivelyRejected = true
                    return@synchronized RefreshOutcome.NotRefreshable
                }
                // Falls through to the single-flight attempt below — this
                // cycle still gets its retry.
            } else {
                // Outside the prompt window — routine TTL cadence resuming
                // is evidence the credential is fine; the cycle count resets.
                consecutivePromptRejectionCycles = 0
            }

            val transientAt = lastTransientFailureAtMs
            if (transientAt != null && now - transientAt < transientFailureBackoffMs) {
                // Case 4's backoff window: a prior renewal attempt failed
                // for ops reasons very recently — decline to hammer the
                // server again until the backoff elapses. Not a credential
                // verdict : positivelyRejected stays false.
                return@synchronized RefreshOutcome.NotRefreshable
            }

            // Case 1: this 401 event earns exactly one silent attempt.
            val outcome = runCatching {
                apiClient.authenticateByNameBlocking(identity, shape.username, shape.password)
            }
            val result = outcome.getOrNull()
            if (result != null) {
                // Case 2.
                token = result.accessToken
                lastSuccessfulRenewalAtMs = now
                lastTransientFailureAtMs = null
                RefreshOutcome.Refreshed
            } else {
                val failure = outcome.exceptionOrNull()
                if (failure is JellyfinApiException.AuthRejected) {
                    // Case 3: the renewal call itself was rejected — the
                    // credential is genuinely bad, not merely stale.
                    positivelyRejected = true
                } else {
                    // Case 4: transient ops failure (network IOException,
                    // OpsFailure, MalformedEnvelope) — never a credential
                    // verdict. Re-arm after transientFailureBackoffMs.
                    lastTransientFailureAtMs = now
                }
                RefreshOutcome.NotRefreshable
            }
        }
    }

    /**
     * Observability hook for the
     * positive-rejection machine — mirrors
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.handlePositiveCredentialRejection]'s
     * caller-facing verdict for the Subsonic lane, but sourced from this
     * provider's own latched state rather than a fresh ladder re-run (the
     * Jellyfin lane has no ladder to re-run — a single rung, password or
     * token, per [JellyfinCredentialShape]). A caller reads
     * this after observing a stream-level [com.voxmachinaaudio.player.network.stream.NetworkInputStream.StreamAuthRejectedException]
     * to decide whether to flip
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.credentialRejected].
     */
    fun hasPositivelyRejected(): Boolean = positivelyRejected

    /** Never surfaces [token] or the held credential. */
    override fun toString(): String =
        "JellyfinCredentialProvider(shape=${shape.kind}, token=<redacted>)"
}
