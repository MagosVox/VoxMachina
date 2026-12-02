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

package com.voxmachinaaudio.player.network.plex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * The bounded PIN-poll loop that [PlexAccountApiClient.pollPinOnce]'s caller owns — this
 * object IS that loop, extracted into a pure, injectable state machine so
 * the enroll UI/ViewModel never re-implements the timing/re-sign logic
 * inline, and so it is unit-testable without real HTTP or real wall-clock
 * time (mirrors [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator]'s
 * own "the negotiation shape lives in `network.*`, never in a ViewModel"
 * posture).
 *
 * **Re-sign-on-expiry (deliberate divergence from the reference).**
 * `pkkid/python-plexapi`'s `MyPlexJWTLogin.run()` builds
 * ONE device-assertion JWT immediately after `_getCode()` succeeds and
 * NEVER rebuilds it across the whole poll window (cached reference
 * `myplex.py` ~:2347-2371) — the assertion's own 5-minute `exp`
 * ([PlexDeviceAssertionJwt.build]'s own `EXP_LIFETIME_SEC`) can therefore
 * outlive itself if a listener takes longer than 5 minutes to approve the
 * PIN in a browser, silently stranding the reference's own poll loop with
 * an expired assertion for the remainder of its run. This class CURES that
 * inherited stranding: [assertionRefreshMs] (default 4 minutes — a safety
 * margin short of the assertion's own 5-minute lifetime) triggers
 * [signFreshAssertion] again mid-loop, with a FRESH nonce
 * ([PlexAccountApiClient.fetchAuthNonce] is itself single-use, per its own
 * KDoc) — the wire SHAPE presented on each poll is unchanged (still exactly
 * the reference's own `deviceJWT` query param), only the CADENCE of
 * re-signing differs from the reference's "sign once" behavior.
 */
object PlexPinFlow {
    /** Real Plex PIN poll cadence — matches the reference's own
     *  `POLLINTERVAL = 1` (cached `myplex.py` ~:2452-2470). */
    const val DEFAULT_POLL_INTERVAL_MS: Long = 1_000L

    /** Re-sign margin — short of [PlexDeviceAssertionJwt.EXP_LIFETIME_SEC]'s
     *  5-minute assertion lifetime, so a fresh assertion is always minted
     *  BEFORE the held one could expire mid-poll, never after. */
    const val DEFAULT_ASSERTION_REFRESH_MS: Long = 4 * 60_000L

    /**
     * Thrown when a poll attempt
     * (or an assertion re-sign) itself FAILS mid-loop (a network fault: the
     * request never got an answer at all), as opposed to the loop simply
     * completing its bounded window without approval. Without this type,
     * such a failure would propagate as a raw, unclassified exception straight
     * through both of [pollUntilApprovedOrTimeout]'s callers' blanket
     * `runCatching` wrappers and collapse to the SAME `null` the genuine
     * "nobody approved it in time" steady state produces — the UI then
     * would render [com.voxmachinaaudio.player.ui.screens.PlexPinUiState.ApprovalExpired]'s
     * "that code expired" copy for what was actually a dropped connection
     * (false self-blame on the listener). This type gives the caller a
     * distinct, catchable signal to classify against instead — see
     * `beginPlexPin`'s own two failure sites in `ServersSectionSettings.kt`.
     */
    class PlexPinNetworkFaultException(cause: Throwable) : Exception(cause)

    /**
     * Polls until [pollOnce] yields a non-null token or [timeoutMs] elapses
     * from the call's own start — returns the auth token on success, `null`
     * on the loop completing its bounded window with nobody ever approving
     * (an expected, non-error steady state; a listener simply never
     * approved the PIN in time — the caller's own UI decides what "gave up"
     * looks like, this function never throws for THAT case).
     *
     * A poll attempt (or a mid-loop assertion re-sign) that itself FAILS —
     * a network fault, not a "still pending" answer — is a genuinely
     * different outcome from the above and is classified distinctly:
     * this function throws [PlexPinNetworkFaultException] immediately rather
     * than either swallowing it into the same `null` the timeout case
     * returns, or silently retrying past it.
     *
     * @param signFreshAssertion Mints a brand-new device-assertion JWT (a
     *   fresh nonce fetch + sign) — called once before the first poll, and
     *   again whenever [assertionRefreshMs] has elapsed since the
     *   currently-held assertion was minted. Production callers bind this
     *   to [PlexAccountApiClient.fetchAuthNonce] + [PlexDeviceAssertionJwt.build].
     * @param pollOnce ONE poll call, given the currently-held signed
     *   assertion, returning the auth token if approved or `null` if still
     *   pending. Production callers bind this to
     *   [PlexAccountApiClient.pollPinOnce].
     */
    suspend fun pollUntilApprovedOrTimeout(
        timeoutMs: Long,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        assertionRefreshMs: Long = DEFAULT_ASSERTION_REFRESH_MS,
        nowMs: () -> Long = System::currentTimeMillis,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        signFreshAssertion: suspend () -> String,
        pollOnce: suspend (deviceJwt: String) -> String?,
    ): String? {
        val deadline = nowMs() + timeoutMs
        var assertion = try {
            signFreshAssertion()
        } catch (e: CancellationException) {
            // A cancelled parent
            // coroutine (screen dismissed mid-sign) must propagate as
            // CancellationException, not get rewrapped into a network-fault
            // type structured concurrency doesn't recognise as cancellation.
            throw e
        } catch (e: Exception) {
            throw PlexPinNetworkFaultException(e)
        }
        var assertionMintedAtMs = nowMs()
        while (nowMs() < deadline) {
            if (nowMs() - assertionMintedAtMs >= assertionRefreshMs) {
                assertion = try {
                    signFreshAssertion()
                } catch (e: CancellationException) {
                    // See the identical guard above this loop.
                    throw e
                } catch (e: Exception) {
                    throw PlexPinNetworkFaultException(e)
                }
                assertionMintedAtMs = nowMs()
            }
            val token = try {
                pollOnce(assertion)
            } catch (e: CancellationException) {
                // See the identical guard above this loop.
                throw e
            } catch (e: Exception) {
                throw PlexPinNetworkFaultException(e)
            }
            if (token != null) return token
            delayFn(pollIntervalMs)
        }
        return null
    }
}
