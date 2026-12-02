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

import com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure [canSubmitServerForm] coverage — Native Tongues G1 Gate C
 * ("The Opened Door") add-server / edit-credentials Submit-enabled gate.
 */
class ServerEnrollFormValidationTest {

    @Test
    fun `all three fields populated enables submit`() {
        assertTrue(canSubmitServerForm("https://music.example.com", "alice", "s3cret"))
    }

    @Test
    fun `blank base URL disables submit`() {
        assertFalse(canSubmitServerForm("", "alice", "s3cret"))
    }

    @Test
    fun `whitespace-only base URL disables submit`() {
        assertFalse(canSubmitServerForm("   ", "alice", "s3cret"))
    }

    @Test
    fun `blank username disables submit`() {
        assertFalse(canSubmitServerForm("https://music.example.com", "", "s3cret"))
    }

    @Test
    fun `blank password disables submit`() {
        assertFalse(canSubmitServerForm("https://music.example.com", "alice", ""))
    }

    @Test
    fun `all fields blank disables submit`() {
        assertFalse(canSubmitServerForm("", "", ""))
    }

    // Cure Clave W-3 (Ergonomicus P0): edit-credentials mode never renders
    // the base URL field, so requireBaseUrl = false must not gate Submit on
    // a blank baseUrl in that mode.

    @Test
    fun `edit mode blank base URL with valid user and password enables submit`() {
        assertTrue(canSubmitServerForm("", "alice", "s3cret", requireBaseUrl = false))
    }

    @Test
    fun `edit mode blank username still disables submit`() {
        assertFalse(canSubmitServerForm("", "", "s3cret", requireBaseUrl = false))
    }

    @Test
    fun `edit mode blank password still disables submit`() {
        assertFalse(canSubmitServerForm("", "alice", "", requireBaseUrl = false))
    }

    @Test
    fun `add mode default requireBaseUrl unaffected by new parameter`() {
        assertTrue(canSubmitServerForm("https://music.example.com", "alice", "s3cret"))
        assertFalse(canSubmitServerForm("", "alice", "s3cret"))
    }

    // ---- canSubmitSubsonicForm — Rite of the Legible Choice fold-in ------
    // The ApiKey scheme has no username (the key rides the password field);
    // every other scheme keeps the base username+password gate by delegation.

    @Test
    fun `subsonic non-ApiKey schemes keep the base username and password gate`() {
        for (scheme in listOf(null, SubsonicAuthScheme.TokenSalt, SubsonicAuthScheme.LegacyPassword)) {
            assertTrue(canSubmitSubsonicForm("https://music.example.com", "alice", "s3cret", scheme))
            assertFalse(canSubmitSubsonicForm("https://music.example.com", "", "s3cret", scheme))
            assertFalse(canSubmitSubsonicForm("https://music.example.com", "alice", "", scheme))
            assertFalse(canSubmitSubsonicForm("", "alice", "s3cret", scheme))
        }
    }

    @Test
    fun `subsonic ApiKey scheme submits with a blank username`() {
        assertTrue(canSubmitSubsonicForm("https://music.example.com", "", "key-abc", SubsonicAuthScheme.ApiKey))
    }

    @Test
    fun `subsonic ApiKey scheme still requires a non-blank key`() {
        assertFalse(canSubmitSubsonicForm("https://music.example.com", "", "", SubsonicAuthScheme.ApiKey))
        assertFalse(canSubmitSubsonicForm("https://music.example.com", "alice", "", SubsonicAuthScheme.ApiKey))
    }

    @Test
    fun `subsonic ApiKey scheme still requires an address in add mode`() {
        assertFalse(canSubmitSubsonicForm("", "", "key-abc", SubsonicAuthScheme.ApiKey))
    }

    @Test
    fun `subsonic ApiKey scheme edit mode ignores blank address`() {
        assertTrue(canSubmitSubsonicForm("", "", "key-abc", SubsonicAuthScheme.ApiKey, requireBaseUrl = false))
    }

    // ---- canSubmitJellyfinPasswordForm — Native Tongues G2 Gate C ------

    @Test
    fun `jellyfin all three fields populated enables submit`() {
        assertTrue(canSubmitJellyfinPasswordForm("https://jelly.example.com", "alice", "s3cret"))
    }

    @Test
    fun `jellyfin blank base URL disables submit`() {
        assertFalse(canSubmitJellyfinPasswordForm("", "alice", "s3cret"))
    }

    @Test
    fun `jellyfin blank username disables submit`() {
        assertFalse(canSubmitJellyfinPasswordForm("https://jelly.example.com", "", "s3cret"))
    }

    @Test
    fun `jellyfin blank password disables submit`() {
        assertFalse(canSubmitJellyfinPasswordForm("https://jelly.example.com", "alice", ""))
    }

    @Test
    fun `jellyfin edit mode blank base URL with valid user and password enables submit`() {
        assertTrue(canSubmitJellyfinPasswordForm("", "alice", "s3cret", requireBaseUrl = false))
    }

    // ---- canInitiateJellyfinQuickConnect --------------------------------

    @Test
    fun `quick connect initiate requires base URL when required`() {
        assertFalse(canInitiateJellyfinQuickConnect("", requireBaseUrl = true))
        assertTrue(canInitiateJellyfinQuickConnect("https://jelly.example.com", requireBaseUrl = true))
    }

    @Test
    fun `quick connect initiate ignores base URL in edit mode`() {
        assertTrue(canInitiateJellyfinQuickConnect("", requireBaseUrl = false))
    }

    // ---- initialJellyfinCredentialMode — Cure Wave W-C1b item 1 ---------

    @Test
    fun `quick connect originated row opens the edit dialog in QUICK_CONNECT mode`() {
        assertEquals(
            JellyfinCredentialMode.QUICK_CONNECT,
            initialJellyfinCredentialMode(quickConnectOriginated = true),
        )
    }

    @Test
    fun `password originated or credential-less row opens in PASSWORD mode`() {
        assertEquals(
            JellyfinCredentialMode.PASSWORD,
            initialJellyfinCredentialMode(quickConnectOriginated = false),
        )
    }

    // ---- shouldApplyQuickConnectResult — Cure Wave W-C1b-2 --------------
    // An asynchronous Quick Connect completion (initiate round trip or an
    // APPROVED poll tick) may only be applied while Quick Connect mode still
    // holds AT WRITE TIME — the operator may have switched to the password
    // fields mid-flight, and a late result must be discarded, never written
    // behind the Password form (and never silently submitted).

    @Test
    fun `async quick connect result applies while QUICK_CONNECT mode still holds`() {
        assertTrue(shouldApplyQuickConnectResult(JellyfinCredentialMode.QUICK_CONNECT))
    }

    @Test
    fun `async quick connect result is discarded once the operator switched to PASSWORD mode`() {
        assertFalse(shouldApplyQuickConnectResult(JellyfinCredentialMode.PASSWORD))
    }

    // ---- decideQuickConnectPoll — pure poll-tick ladder -----------------

    @Test
    fun `approved outcome decides APPROVED regardless of elapsed time`() {
        assertEquals(
            QuickConnectPollDecision.APPROVED,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Approved, elapsedMs = 0L, windowMs = 300_000L),
        )
    }

    @Test
    fun `failed outcome decides GIVE_UP even well inside the window`() {
        assertEquals(
            QuickConnectPollDecision.GIVE_UP,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Failed, elapsedMs = 1_000L, windowMs = 300_000L),
        )
    }

    @Test
    fun `pending outcome inside the window keeps polling`() {
        assertEquals(
            QuickConnectPollDecision.KEEP_POLLING,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Pending, elapsedMs = 1_000L, windowMs = 300_000L),
        )
    }

    @Test
    fun `pending outcome at or past the window gives up`() {
        assertEquals(
            QuickConnectPollDecision.GIVE_UP,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Pending, elapsedMs = 300_000L, windowMs = 300_000L),
        )
        assertEquals(
            QuickConnectPollDecision.GIVE_UP,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Pending, elapsedMs = 400_000L, windowMs = 300_000L),
        )
    }

    @Test
    fun `pending outcome just under the window still keeps polling`() {
        assertEquals(
            QuickConnectPollDecision.KEEP_POLLING,
            decideQuickConnectPoll(JellyfinAuthNegotiator.QuickConnectPollOutcome.Pending, elapsedMs = 299_999L, windowMs = 300_000L),
        )
    }

    // ---- Plex lane -- Native Tongues G4 Gate C ("The Honest Door") ------

    @Test
    fun `initialPlexCredentialMode is always PIN (GT-D1 -- PIN primary)`() {
        assertEquals(PlexCredentialMode.PIN, initialPlexCredentialMode())
    }

    // ---- canSubmitPlexPinForm --------------------------------------------

    @Test
    fun `PIN form disabled while Idle, Initiating, AwaitingApproval, InitiateFailed, ApprovalExpired, or PollInterrupted`() {
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.Idle))
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.Initiating))
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.AwaitingApproval("ABCD")))
        // W-C6 -- the single TimedOut case split into two truthful states.
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.InitiateFailed))
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.ApprovalExpired))
        // W-C13 -- the third truthful state (a network fault interrupted the wait).
        assertFalse(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.PollInterrupted))
    }

    @Test
    fun `PIN form enabled once Approved and base URL is present`() {
        assertTrue(canSubmitPlexPinForm("https://plex.example.com", PlexPinUiState.Approved("tok-1")))
    }

    @Test
    fun `PIN form disabled when Approved but base URL is blank`() {
        assertFalse(canSubmitPlexPinForm("", PlexPinUiState.Approved("tok-1")))
    }

    @Test
    fun `PIN form edit mode ignores blank base URL once Approved`() {
        assertTrue(canSubmitPlexPinForm("", PlexPinUiState.Approved("tok-1"), requireBaseUrl = false))
    }

    // ---- canSubmitPlexTokenPasteForm -------------------------------------

    @Test
    fun `token paste form enabled with a base URL and a non-blank token`() {
        assertTrue(canSubmitPlexTokenPasteForm("https://plex.example.com", "pasted-token"))
    }

    @Test
    fun `token paste form disabled with a blank token`() {
        assertFalse(canSubmitPlexTokenPasteForm("https://plex.example.com", ""))
    }

    @Test
    fun `token paste form disabled with a blank base URL`() {
        assertFalse(canSubmitPlexTokenPasteForm("", "pasted-token"))
    }

    @Test
    fun `token paste form edit mode ignores blank base URL`() {
        assertTrue(canSubmitPlexTokenPasteForm("", "pasted-token", requireBaseUrl = false))
    }

    // ---- beginPlexPin initiate-phase cancellation rethrow (D-CD-7) ------
    // beginPlexPin() is a Compose-composition-local function inside
    // ServersSectionSettings.kt with no plain-JVM entry point (no Compose
    // render harness exists here) -- source-shape pin idiom, same house
    // precedent GdmClientTest's own "discover() socket lifecycle" pins use
    // (`mainSourceFile`, textual/structural assertion in place of exercising
    // the behaviour directly) per that shared helper's own KDoc: "for
    // behaviour that cannot be exercised through a real socket/IO failure
    // in this module without a static-mocking dependency it does not
    // carry" -- a Compose-local closure is the analogous case here.

    /**
     * TA1 (what tested): Source-shape pin -- asserts `beginPlexPin()`'s
     *   initiate-phase `try { onPlexPinInitiate() }` catches
     *   `CancellationException` and rethrows it (`throw e`) textually AHEAD
     *   of the generic `catch (e: Exception)` arm that follows, within the
     *   bounded window from the initiate-phase `try` to the
     *   `AwaitingApproval` state write that closes it (so the poll phase's
     *   own identical-shape catch arms further down the same function
     *   cannot satisfy this pin by accident).
     *
     * TA2 (user-observable): A listener who dismisses/backgrounds the
     *   Servers dialog WHILE the Plex PIN flow's `createPin` call is still
     *   in flight never sees the dialog (were it still open) flash
     *   "InitiateFailed" for an ordinary cancellation -- only a REAL
     *   initiate failure (the call returned without throwing but produced
     *   no usable result) renders that state, mirroring the poll phase's
     *   own W-C13/CURE-WAVE-1 Cure 5 guarantee that a torn-down screen is
     *   never mistaken for a wire fault.
     *
     * TA3 (semantics): I4 (Rite of the Cleared Dockets II, Gate A,
     *   D-CD-7) -- `runCatching` alone would swallow a
     *   `CancellationException` here and misreport it as
     *   `initiation == null` -> `InitiateFailed`; the explicit catch-and-
     *   rethrow ahead of the generic arm is the cure, mirroring the poll
     *   phase's own identical guard (`onPlexPinAwaitApproval`'s own
     *   `catch (e: kotlinx.coroutines.CancellationException) { throw e }`
     *   arm) verbatim.
     */
    @Test
    fun `beginPlexPin's initiate phase rethrows cancellation ahead of the generic catch -- D-CD-7, mirrors the poll phase`() {
        val file = com.voxmachinaaudio.player.network.mainSourceFile(
            "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt",
        )
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = file.readText()

        val fnIndex = src.indexOf("fun beginPlexPin()")
        assertTrue("beginPlexPin signature not found -- pin's anchor moved", fnIndex >= 0)
        val initiateTryIndex = src.indexOf("val initiation = try {", fnIndex)
        assertTrue("initiate-phase try not found", initiateTryIndex >= 0)
        // Bound the search window to the initiate phase alone -- the poll
        // phase's own identical-shape catch arms follow later in the same
        // function and must not satisfy this pin by accident.
        val windowEnd = src.indexOf(
            "plexPinState = PlexPinUiState.AwaitingApproval(initiation.code)",
            initiateTryIndex,
        )
        assertTrue("initiate-phase window end anchor not found", windowEnd > initiateTryIndex)

        val cancellationIndex = src.indexOf(
            "catch (e: kotlinx.coroutines.CancellationException) {",
            initiateTryIndex,
        )
        val genericCatchIndex = src.indexOf("catch (e: Exception) {", initiateTryIndex)

        assertTrue(
            "CancellationException rethrow arm not found in the initiate-phase window",
            cancellationIndex in initiateTryIndex..windowEnd,
        )
        assertTrue(
            "generic catch arm not found in the initiate-phase window",
            genericCatchIndex in initiateTryIndex..windowEnd,
        )
        assertTrue(
            "CancellationException must be caught (and rethrown) AHEAD of the generic catch -- D-CD-7",
            cancellationIndex < genericCatchIndex,
        )

        val throwIndex = src.indexOf("throw e", cancellationIndex)
        assertTrue(
            "rethrow (throw e) not found between the CancellationException catch and the generic catch",
            throwIndex in cancellationIndex..genericCatchIndex,
        )
    }
}
