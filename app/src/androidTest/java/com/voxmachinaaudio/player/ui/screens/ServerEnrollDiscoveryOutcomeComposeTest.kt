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

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.network.discovery.DiscoveryPrefillOutcome
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint
import com.voxmachinaaudio.player.network.plex.PlexEd25519
import com.voxmachinaaudio.player.network.plex.PlexPinFlow
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * UI-boundary proof — Rite of the Cleared Dockets, G1, F8 (Logis P0). Renders
 * the REAL production [SettingsScreen] → [com.voxmachinaaudio.player.ui.screens.settings.SettingsServersSection] →
 * [ServersSectionSettings] → [ServerEnrollDialog] chain, taps "Add Server"
 * then a lane chip, and asserts the discovery area's third branch
 * ([DiscoveryPrefillOutcome.CouldNotSearch]) renders [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH]
 * while [DiscoveryPrefillOutcome.NoneAnswered] renders that lane's own
 * pre-existing "nothing answered" copy instead — never the other's line.
 *
 * Modelled on [com.voxmachinaaudio.player.ui.screens.OutputDevicePickerWiredRowTest]
 * (same folder): minimal required [SettingsScreen] params, real composable,
 * no mocking framework — [onPlexDiscoverGdm]/[onJellyfinDiscover] (Rite of
 * the Cleared Dockets, G1, F7's injection seam) are the discovery callbacks
 * most tests override beyond the required set, so each test controls exactly
 * one discovery outcome deterministically without any real socket I/O. Rite
 * of the Cleared Dockets, G1 pass 6, Fixup 6 Q2b additionally overrides
 * `onPlexPinInitiate`/`onPlexPinAwaitApproval` on the one test that needs the
 * Plex PIN flow to reach [PlexPinUiState.AwaitingApproval] deterministically
 * (a real [com.voxmachinaaudio.player.network.plex.PlexEd25519]-generated
 * keypair, no `plex.tv` network call).
 */
@RunWith(AndroidJUnit4::class)
class ServerEnrollDiscoveryOutcomeComposeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun openAddDialogAndSelectLane(laneChipText: String) {
        composeTestRule.onNodeWithText("Add Server").performScrollTo().performClick()
        composeTestRule.onNodeWithText(laneChipText).performScrollTo().performClick()
    }

    // -------------------------------------------------------------------
    // Plex lane
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to return [DiscoveryPrefillOutcome.CouldNotSearch];
     *   asserts [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] renders in the
     *   composed tree.
     *
     * TA2 (user-observable): A listener whose device could not even reach the
     *   network to search for a Plex server sees the exact "the search could
     *   not reach your network from this device" sentence in the Add Server
     *   dialog — not a blank area, not a generic error, not the "nothing
     *   answered" line meant for a different failure mode.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3/4
     *   contract end-to-end through the real production composable chain —
     *   [DiscoveryPrefillOutcome.CouldNotSearch] reaches [PlexDiscoveryArea]'s
     *   third branch and renders the shared copy constant.
     */
    @Test
    fun plexLane_couldNotSearch_showsDiscoveryCouldNotSearchCopy() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.CouldNotSearch(null) },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to return [DiscoveryPrefillOutcome.NoneAnswered];
     *   `onPlexPinInitiate` is left at [SettingsScreen]'s own default (`{ null }`),
     *   so `beginPlexPin()` (`ServersSectionSettings.kt`) lands the PIN in
     *   [PlexPinUiState.InitiateFailed] — one of the five pre-approval
     *   substates that reach [PlexDiscoveryArea]'s pointer-free `else` arm
     *   (Rite of the Cleared Dockets, G1 pass 6, Fixup 6 Q1/Q2a). Asserts the
     *   lane's own pointer-free "Nothing on your network has answered. Enter
     *   the server's address directly." line renders, "Approve the code" does
     *   NOT exist anywhere in the tree (a code was never shown for this
     *   substate), and [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] does
     *   NOT.
     *
     * TA2 (user-observable): A listener whose search left the device but
     *   drew no reply (GDM disabled server-side, an ordinary condition), and
     *   whose PIN mint itself also failed, never sees the local-fault "could
     *   not reach your network" sentence, and is never pointed at a PIN code
     *   that was never actually minted or shown.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3/4
     *   distinction between [DiscoveryPrefillOutcome.NoneAnswered] and
     *   [DiscoveryPrefillOutcome.CouldNotSearch] through the real production
     *   composable chain, and locks the G1 pass 6, Fixup 6 Q1 cure: the
     *   pointer line renders ONLY under [PlexPinUiState.AwaitingApproval], not
     *   under [PlexPinUiState.InitiateFailed] (the pass-6 wound this test used
     *   to falsely pass under).
     */
    @Test
    fun plexLane_noneAnswered_pinInitiateFailed_showsPointerFreeLine_notApproveTheCode_notDiscoveryCouldNotSearch() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.NoneAnswered },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")

        // Default Plex vessel is PIN mode (GT-D1); `onPlexPinInitiate` stays
        // at SettingsScreen's own default (`{ null }`), so the PIN flow lands
        // in InitiateFailed -- no code was ever shown, so the pointer-free
        // line is the one that must render.
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "Nothing on your network has answered. Enter the server's address directly.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(
            "Nothing on your network has answered. Enter the server's address directly.",
            substring = true,
        ).assertIsDisplayed()
        composeTestRule.onNodeWithText("Approve the code", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to return [DiscoveryPrefillOutcome.NoneAnswered],
     *   `onPlexPinInitiate` wired to return a real [PlexPinInitiation] (code
     *   `"ABCD"`, a [PlexEd25519]-generated keypair -- no `plex.tv` network
     *   call), and `onPlexPinAwaitApproval` wired to suspend on an
     *   uncompleted [CompletableDeferred] so the poll never resolves and
     *   `beginPlexPin()` (`ServersSectionSettings.kt`) parks the PIN in
     *   [PlexPinUiState.AwaitingApproval] for the rest of the test. Asserts
     *   BOTH the code text `"ABCD"` and the "Approve the code below" line are
     *   displayed together.
     *
     * TA2 (user-observable): A listener who opens the Plex lane and
     *   successfully mints a PIN sees the 4-char code to approve at
     *   plex.tv/link AND the discovery area's own "approve the code below"
     *   pointer at the same time -- the pointer is never withheld while a
     *   code IS actually on screen (Rite of the Cleared Dockets, G1 pass 6,
     *   Fixup 6 Q1's cure, positive half).
     *
     * TA3 (semantics): The four other Plex-lane tests in this file lock the
     *   Fixup 6 Q1 cure's NEGATIVE space (the pointer line's absence outside
     *   [PlexPinUiState.AwaitingApproval]); this is the one proof that the
     *   pointer line still renders when it is actually TRUE -- a code really
     *   is on screen. DEVIATION disclosed: reaching [PlexPinUiState.AwaitingApproval]
     *   at this dialog boundary requires a real device keypair
     *   ([PlexEd25519.generate], no network I-O) rather than a bare stub,
     *   since [PlexPinInitiation.keyPair] is a concrete, non-nullable
     *   [com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair] the
     *   composable never inspects but the data class still requires.
     */
    @Test
    fun plexLane_noneAnswered_awaitingApproval_showsApproveTheCodeLine_andTheCode() {
        val pollDeferred = CompletableDeferred<String?>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.NoneAnswered },
                    onPlexPinInitiate = {
                        PlexPinInitiation(code = "ABCD", pinId = 1L, keyPair = PlexEd25519.generate())
                    },
                    // Never completes -- the poll parks in AwaitingApproval
                    // for the rest of the test (mirrors the CompletableDeferred
                    // idiom the discovery tests below use for onPlexDiscoverGdm).
                    onPlexPinAwaitApproval = { pollDeferred.await() },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("ABCD", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("ABCD", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Approve the code below", substring = true).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to suspend on a [CompletableDeferred];
     *   asserts "Searching…" renders, switches to the Jellyfin lane then back
     *   to Plex, asserts "Searching…" renders AGAIN (a fresh probe, not a
     *   frozen readout), then completes the deferred and asserts the
     *   [DiscoveryPrefillOutcome.CouldNotSearch] copy renders.
     *
     * TA2 (user-observable): A listener who taps the Plex lane, changes their
     *   mind and taps Jellyfin, then taps back to Plex sees the search
     *   actually running again ("Searching…") rather than a permanently
     *   stuck "Searching…" readout that never resolves for the rest of the
     *   dialog's life — the H2 defect this test locks against.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, H2
     *   (Ergonomicus P1) cure — the ran-latch sets only after an outcome
     *   lands under the job that minted it, so a lane switch that cancels
     *   that job mid-probe re-probes on return to the lane. **Cleared
     *   Dockets II, Gate B retrue (call 5, E1):** the probe no longer lives
     *   inside `LaunchedEffect(lane, showBaseUrlField)`'s own coroutine (the
     *   G1-era shape this KDoc used to describe) — it lives in
     *   `beginPlexGdmDiscovery()`/`plexGdmDiscoveryJob`, launched on the
     *   dialog's `coroutineScope`; the lane-away cancellation that shape
     *   used to get for free from the keyed effect is now explicit
     *   (`cancelPlexGdmDiscoveryJob()`, called from the Jellyfin/Subsonic
     *   lane chips' own `onClick`). **Fixup 3, K5 retrue:** the racing
     *   `plexGdmProbing` boolean this KDoc used to name (set/cleared in a
     *   `finally`) is REMOVED — [PlexDiscoveryArea]'s `searching` argument is
     *   still derived as `!plexGdmRan` at the call site, with no separate
     *   flag to clear.
     *
     * **Evidentiary discipline (Rite of the Cleared Dockets III, D-CD-33; G3
     * precedent [[feedback_first_run_failure_on_touched_seam_is_the_finding]]).**
     * This test's three `waitUntil(5_000)` gates idle a REAL dispatcher —
     * `beginPlexGdmDiscovery()` launches on the dialog's
     * `rememberCoroutineScope()` (`ServersSectionSettings.kt`), bound to the
     * Compose recomposer's `AndroidUiDispatcher.Main`, with no injectable
     * dispatcher seam. A `StandardTestDispatcher` virtual-time PIN of that
     * scope is therefore NOT wireable from this on-device Compose test without
     * adding a production dispatcher parameter to the dialog — a change out of
     * proportion to this seam's risk, and one that would itself require its
     * own gate. The real-idle wait is thus the correct (only) shape here, but
     * it carries the OB-3 first-run-flake profile (Cleared Dockets II, Gate B):
     * a first-run failure on THIS lane-switch seam is the finding and must be
     * reported raw — a passing re-run replaces nothing and never discharges a
     * first-run red. Do not "stabilize" a flake here by re-running; capture the
     * first-run output and diagnose the seam.
     */
    @Test
    fun plexLane_switchAwayAndBack_reProbes_notFrozenSearching() {
        val deferred = CompletableDeferred<DiscoveryPrefillOutcome<PlexAddressCandidate>>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { deferred.await() },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Plex Media Servers", substring = true).assertIsDisplayed()

        // Switch away then back -- cancels the first LaunchedEffect mid-probe.
        composeTestRule.onNodeWithText("Jellyfin").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Plex").performScrollTo().performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Plex Media Servers", substring = true).assertIsDisplayed()

        deferred.complete(DiscoveryPrefillOutcome.CouldNotSearch(null))

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to await a FIRST [CompletableDeferred]
     *   on its first call and a SECOND, independent [CompletableDeferred] on
     *   every call thereafter; `onPlexPinInitiate` is left at
     *   [SettingsScreen]'s own default (`{ null }`), so the PIN lands in
     *   [PlexPinUiState.InitiateFailed] and the lane's own NoneAnswered
     *   readout is the pointer-free "Nothing on your network has answered.
     *   Enter the server's address directly." line (Rite of the Cleared
     *   Dockets, G1 pass 6, Fixup 6 Q1/Q2a — not "Approve the code below",
     *   which now renders ONLY under [PlexPinUiState.AwaitingApproval]).
     *   Switches away then back to Plex (cancelling the first probe's
     *   `LaunchedEffect` and launching a second), THEN completes the FIRST
     *   deferred (the superseded, already-cancelled probe) with
     *   [DiscoveryPrefillOutcome.NoneAnswered]; asserts "Searching…" is
     *   STILL displayed and the pointer-free line is NOT displayed — only
     *   after the SECOND deferred completes does that line appear.
     *
     * TA2 (user-observable): A listener who switches away from the Plex lane
     *   and back while the first search is still in flight, where that
     *   stranded first search happens to resolve LATE (after the second
     *   search has already started), never sees the dialog flash or freeze
     *   on a stale "nothing answered" verdict belonging to a search the
     *   listener already abandoned by switching lanes — only the CURRENT
     *   (second) search's outcome is ever shown.
     *
     * TA3 (semantics): Locks the Fixup 3, K5 cure structurally, not just
     *   behaviourally — the superseded job is fully CANCELLED on a lane-away
     *   tap (not merely a `probing` flag it used to clear), so a late
     *   completion of that dead coroutine's awaited deferred can never
     *   resume it and can never write `plexGdmOutcome`/`plexGdmRan`. There is
     *   structurally no window in which a superseded outcome can land after
     *   a fresh probe has started — the prior `probing`-boolean shape
     *   (Scrutator's G1 pass 3 P1) had exactly this window; this shape has
     *   none. **Cleared Dockets II, Gate B retrue (call 5, E1):** the
     *   cancellation this KDoc locks is no longer `LaunchedEffect(lane,
     *   showBaseUrlField)`'s own free key-change cancellation — it is the
     *   explicit `cancelPlexGdmDiscoveryJob()` cancel of `plexGdmDiscoveryJob`,
     *   called from the Jellyfin/Subsonic lane chips' `onClick` in the same
     *   tap this test performs ("Jellyfin" then "Plex"); the deferred, the
     *   `isActive` guard inside `beginPlexGdmDiscovery()`, and this test's
     *   own assertions are unchanged by the move.
     */
    @Test
    fun plexLane_switchAwayAndBack_lateFirstProbeCompletion_doesNotFreezeOrOverwriteSecondProbe() {
        val firstDeferred = CompletableDeferred<DiscoveryPrefillOutcome<PlexAddressCandidate>>()
        val secondDeferred = CompletableDeferred<DiscoveryPrefillOutcome<PlexAddressCandidate>>()
        var callCount = 0
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = {
                        callCount++
                        if (callCount == 1) firstDeferred.await() else secondDeferred.await()
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Switch away then back -- cancels the first LaunchedEffect (still
        // awaiting firstDeferred) and launches a fresh one (awaiting
        // secondDeferred).
        composeTestRule.onNodeWithText("Jellyfin").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Plex").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // The FIRST (superseded, cancelled) probe's deferred completes late.
        // Its coroutine is dead -- this can never write `plexGdmOutcome`.
        // "Searching…" must still be showing (the SECOND probe is still in
        // flight) and the pointer-free NoneAnswered line must NOT have
        // appeared.
        firstDeferred.complete(DiscoveryPrefillOutcome.NoneAnswered)
        composeTestRule.onNodeWithText("Searching your network for Plex Media Servers", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "Nothing on your network has answered. Enter the server's address directly.",
            substring = true,
        ).assertDoesNotExist()

        // Only the SECOND (live) probe's completion actually lands.
        secondDeferred.complete(DiscoveryPrefillOutcome.NoneAnswered)
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "Nothing on your network has answered. Enter the server's address directly.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(
            "Nothing on your network has answered. Enter the server's address directly.",
            substring = true,
        ).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexPinInitiate` wired to suspend on an uncompleted
     *   [CompletableDeferred] so `beginPlexPin()` (`ServersSectionSettings.kt`)
     *   parks in [PlexPinUiState.Initiating] indefinitely (the "Requesting a
     *   code…" line renders). Taps the Jellyfin lane chip, which routes
     *   through `resetPlexPinStatePreservingApproval()` and actively cancels
     *   `plexPinJob` (the same lane-away cancellation the existing
     *   `plexLane_switchAwayAndBack_*` tests exercise for the discovery
     *   probe, here exercised against the PIN-initiate job instead) —
     *   cancelling the coroutine while it is suspended inside the
     *   `onPlexPinInitiate` stub's own `await()`. Asserts the
     *   [PlexPinUiState.InitiateFailed] copy ("The Engine could not reach
     *   plex.tv to request a code.") never appears.
     *
     * TA2 (user-observable): A listener who opens the Plex PIN lane and then
     *   backs out (switches to another lane) WHILE the code mint is still in
     *   flight never sees a false "could not reach plex.tv" failure message
     *   for a request that was never actually refused by the network —
     *   only abandoned by the listener's own navigation.
     *
     * TA3 (semantics, Cleared Dockets II Gate A Fixup 1 — Logis P0 + OI-2):
     *   Fixes the path-level gap the seal candidate's I4 pin left open — the
     *   prior pin was source-shape only (reading the `catch(CancellationException)`
     *   arm's text), with no live coroutine ever actually cancelled through
     *   it. This test drives a REAL job cancellation through
     *   `beginPlexPin()`'s own `catch(CancellationException){throw e}` arm
     *   (`ServersSectionSettings.kt:~1329`). **D-CD-29 KDoc-softening (post-
     *   seal Errant, folded into Gate B per the parent rite doc §7):** this
     *   test cancels the LANE job (`resetPlexPinStatePreservingApproval`,
     *   `plexPinJob.value?.cancel()`), so the resulting `CancellationException`
     *   lands with `isActive == false` — the `if (!isActive) return@launch`
     *   guard immediately below the arm ALREADY suppresses `InitiateFailed`
     *   on that path regardless of the arm's own rethrow, and deleting the
     *   arm would still pass this assertion. This test proves the I4 OUTCOME
     *   (no `InitiateFailed` on a cancel-mid-initiate) — which the `isActive`
     *   guard already delivers — NOT that the arm's own rethrow is what does
     *   the discriminating; no live job-independent cancellation that would
     *   isolate the arm has been found on this seam (D-CD-29, carried).
     *   Companion to the source-shape `ServerEnrollFormValidationTest` pin,
     *   which stays as the arm-ordering guard.
     */
    @Test
    fun plexLane_cancelledMidInitiate_neverLandsInitiateFailed() {
        val initiateDeferred = CompletableDeferred<PlexPinInitiation?>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    // Never completes -- the initiate parks in Initiating for
                    // the rest of the test, mirroring the
                    // `onPlexPinAwaitApproval` CompletableDeferred idiom above.
                    onPlexPinInitiate = { initiateDeferred.await() },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Requesting a code", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Requesting a code", substring = true).assertIsDisplayed()

        // Switch lanes away from Plex mid-initiate -- actively cancels
        // plexPinJob (resetPlexPinStatePreservingApproval), cancelling the
        // coroutine while it is suspended inside the onPlexPinInitiate stub.
        composeTestRule.onNodeWithText("Jellyfin").performScrollTo().performClick()

        // No false InitiateFailed for a cancellation, ever.
        composeTestRule.onNodeWithText(
            "The Engine could not reach plex.tv to request a code.",
            substring = true,
        ).assertDoesNotExist()
    }

    // -------------------------------------------------------------------
    // Jellyfin lane
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to return
     *   [DiscoveryPrefillOutcome.CouldNotSearch]; asserts
     *   [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] renders.
     *
     * TA2 (user-observable): A listener whose device could not even reach the
     *   network to search for a Jellyfin server sees the exact "the search
     *   could not reach your network from this device" sentence, not the
     *   "servers in some container setups do not announce themselves" line
     *   meant for a different failure mode.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3/4
     *   contract end-to-end through the real production composable chain for
     *   the Jellyfin lane, mirroring the Plex lane's own proof.
     */
    @Test
    fun jellyfinLane_couldNotSearch_showsDiscoveryCouldNotSearchCopy() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = { DiscoveryPrefillOutcome.CouldNotSearch(null) },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to return
     *   [DiscoveryPrefillOutcome.NoneAnswered]; asserts the lane's own
     *   "do not announce themselves" line renders, and
     *   [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] does NOT.
     *
     * TA2 (user-observable): A listener whose search left the device but
     *   drew no reply (a container-networked or simply offline server) never
     *   sees the local-fault "could not reach your network" sentence.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, call 3/4
     *   distinction between [DiscoveryPrefillOutcome.NoneAnswered] and
     *   [DiscoveryPrefillOutcome.CouldNotSearch] for the Jellyfin lane.
     */
    @Test
    fun jellyfinLane_noneAnswered_showsLaneOwnNoneAnsweredLine_notDiscoveryCouldNotSearch() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = { DiscoveryPrefillOutcome.NoneAnswered },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("do not announce themselves", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("do not announce themselves", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to suspend on a
     *   [CompletableDeferred]; asserts "Searching…" renders, switches to the
     *   Plex lane then back to Jellyfin, asserts "Searching…" renders AGAIN,
     *   then completes the deferred and asserts the
     *   [DiscoveryPrefillOutcome.CouldNotSearch] copy renders.
     *
     * TA2 (user-observable): A listener who taps the Jellyfin lane, changes
     *   their mind and taps Plex, then taps back to Jellyfin sees the search
     *   actually running again rather than a permanently stuck "Searching…"
     *   readout — the H2 defect this test locks against, mirrored for the
     *   Jellyfin lane's own probe.
     *
     * TA3 (semantics): Preserves the Rite of the Cleared Dockets, G1, H2
     *   (Ergonomicus P1) cure — the ran-latch sets only after an outcome
     *   lands under the job that minted it. **Cleared Dockets II, Gate B
     *   retrue (call 5, E1):** the probe no longer lives inside
     *   `LaunchedEffect(lane, showBaseUrlField)`'s own coroutine (the G1-era
     *   shape this KDoc used to describe) — it lives in
     *   `beginJellyfinDiscovery()`/`jellyfinDiscoveryJob`, launched on the
     *   dialog's `coroutineScope`; the lane-away cancellation is now explicit
     *   (`cancelJellyfinDiscoveryJob()`, called from the Plex/Subsonic lane
     *   chips' own `onClick`). **Fixup 3, K5 retrue:** the racing
     *   `discoveryProbing` boolean this KDoc used to name (cleared in a
     *   `finally`) is REMOVED — [JellyfinDiscoveryArea]'s `searching`
     *   argument is still derived as `!discoveryRan` at the call site, with
     *   no separate flag to clear.
     */
    @Test
    fun jellyfinLane_switchAwayAndBack_reProbes_notFrozenSearching() {
        val deferred = CompletableDeferred<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = { deferred.await() },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Jellyfin servers", substring = true).assertIsDisplayed()

        // Switch away then back -- cancels the first LaunchedEffect mid-probe.
        composeTestRule.onNodeWithText("Plex").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Jellyfin").performScrollTo().performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Jellyfin servers", substring = true).assertIsDisplayed()

        deferred.complete(DiscoveryPrefillOutcome.CouldNotSearch(null))

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to await a FIRST [CompletableDeferred]
     *   on its first call and a SECOND, independent [CompletableDeferred] on
     *   every call thereafter; switches away then back to Jellyfin
     *   (cancelling the first probe's `LaunchedEffect` and launching a
     *   second), THEN completes the FIRST deferred (the superseded,
     *   already-cancelled probe) with [DiscoveryPrefillOutcome.NoneAnswered];
     *   asserts "Searching…" is STILL displayed and the lane's own
     *   NoneAnswered line ("do not announce themselves") is NOT displayed —
     *   only after the SECOND deferred completes does that line appear.
     *
     * TA2 (user-observable): A listener who switches away from the Jellyfin
     *   lane and back while the first search is still in flight, where that
     *   stranded first search happens to resolve LATE (after the second
     *   search has already started), never sees the dialog flash or freeze
     *   on a stale "nothing answered" verdict belonging to a search the
     *   listener already abandoned by switching lanes — only the CURRENT
     *   (second) search's outcome is ever shown.
     *
     * TA3 (semantics): Mirrors the Plex lane's own
     *   `plexLane_switchAwayAndBack_lateFirstProbeCompletion_doesNotFreezeOrOverwriteSecondProbe`
     *   proof for the Jellyfin lane — locks the Fixup 3, K5 cure
     *   structurally: the superseded job is fully cancelled on a lane-away
     *   tap, so its late deferred completion can never resume it or write
     *   `discoveryOutcome`/`discoveryRan`. **Cleared Dockets II, Gate B
     *   retrue (call 5, E1):** the cancellation is the explicit
     *   `cancelJellyfinDiscoveryJob()` cancel of `jellyfinDiscoveryJob`
     *   (called from the Plex/Subsonic lane chips' `onClick`), not
     *   `LaunchedEffect`'s own free key-change cancellation — see the Plex
     *   sibling proof's own retrue for the shared rationale.
     */
    @Test
    fun jellyfinLane_switchAwayAndBack_lateFirstProbeCompletion_doesNotFreezeOrOverwriteSecondProbe() {
        val firstDeferred = CompletableDeferred<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>()
        val secondDeferred = CompletableDeferred<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>()
        var callCount = 0
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = {
                        callCount++
                        if (callCount == 1) firstDeferred.await() else secondDeferred.await()
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // Switch away then back -- cancels the first LaunchedEffect (still
        // awaiting firstDeferred) and launches a fresh one (awaiting
        // secondDeferred).
        composeTestRule.onNodeWithText("Plex").performScrollTo().performClick()
        composeTestRule.onNodeWithText("Jellyfin").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        // The FIRST (superseded, cancelled) probe's deferred completes late.
        // Its coroutine is dead -- this can never write `discoveryOutcome`.
        // "Searching…" must still be showing (the SECOND probe is still in
        // flight) and the "do not announce themselves" NoneAnswered line
        // must NOT have appeared.
        firstDeferred.complete(DiscoveryPrefillOutcome.NoneAnswered)
        composeTestRule.onNodeWithText("Searching your network for Jellyfin servers", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("do not announce themselves", substring = true).assertDoesNotExist()

        // Only the SECOND (live) probe's completion actually lands.
        secondDeferred.complete(DiscoveryPrefillOutcome.NoneAnswered)
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("do not announce themselves", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("do not announce themselves", substring = true).assertIsDisplayed()
    }

    // -------------------------------------------------------------------
    // Rite of the Cleared Dockets II, Gate B — F-CD-1 "Search again" (E2),
    // D-CD-9 Subsonic no-discovery line (E3). Calls 5/6/8, invariants I6-I9.
    // -------------------------------------------------------------------

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to return
     *   [DiscoveryPrefillOutcome.NoneAnswered] on its first call and suspend
     *   on a [CompletableDeferred] on every call thereafter. Waits for the
     *   lane's own NoneAnswered line and "Search again" to render, taps
     *   "Search again", asserts "Searching…" renders again, then completes
     *   the deferred with [DiscoveryPrefillOutcome.CouldNotSearch] and
     *   asserts that copy renders.
     *
     * TA2 (user-observable): A listener whose first Jellyfin search drew no
     *   reply can tap "Search again" in place, without leaving the lane, and
     *   sees the search actually run again — the F-CD-1 control this rite
     *   adds.
     *
     * TA3 (semantics): Locks Gate B calls 5/6 (E1/E2) end-to-end through the
     *   real production chain: `beginJellyfinDiscovery()` is the SAME named
     *   function both the auto-run effect and the "Search again"
     *   `TextButton`'s onClick call — this test exercises the explicit-tap
     *   path (cancel-and-relaunch) through to a fresh outcome landing.
     */
    @Test
    fun jellyfinLane_searchAgain_tap_reProbes_landsSecondOutcome() {
        var callCount = 0
        val secondDeferred = CompletableDeferred<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = {
                        callCount++
                        if (callCount == 1) DiscoveryPrefillOutcome.NoneAnswered else secondDeferred.await()
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Search again").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("do not announce themselves", substring = true).assertIsDisplayed()

        composeTestRule.onNodeWithText("Search again").performScrollTo().performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Jellyfin servers", substring = true).assertIsDisplayed()

        secondDeferred.complete(DiscoveryPrefillOutcome.CouldNotSearch(null))

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to return
     *   [DiscoveryPrefillOutcome.NoneAnswered] on its first call and suspend
     *   on a [CompletableDeferred] thereafter; `onPlexPinInitiate` suspends
     *   on an uncompleted [CompletableDeferred] so `plexPinState` parks in
     *   [PlexPinUiState.Initiating] — the Idle/Initiating half of the split
     *   `else` arm (design-stage Ergonomicus A1), where "Search again"
     *   renders. Taps "Search again", asserts "Searching…" renders again,
     *   then completes the second deferred and asserts the new outcome
     *   lands.
     *
     * TA2 (user-observable): A listener on the Plex lane whose first GDM
     *   search drew no reply, and whose PIN mint is still pending, can tap
     *   "Search again" to re-run GDM discovery WITHOUT disturbing the PIN
     *   flow already in progress.
     *
     * TA3 (semantics): Locks Gate B calls 5/6/A1 — "Search again" here calls
     *   `beginPlexGdmDiscovery()` only (never `beginPlexPin`/`onRetryPin`);
     *   the PIN mint (`onPlexPinInitiate`'s uncompleted deferred) is
     *   untouched by the tap, proving the two flows are independently
     *   retried.
     */
    @Test
    fun plexLane_searchAgain_tap_reProbesGdmOnly_landsSecondOutcome() {
        var callCount = 0
        val secondDeferred = CompletableDeferred<DiscoveryPrefillOutcome<PlexAddressCandidate>>()
        val initiateDeferred = CompletableDeferred<PlexPinInitiation?>()
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = {
                        callCount++
                        if (callCount == 1) DiscoveryPrefillOutcome.NoneAnswered else secondDeferred.await()
                    },
                    onPlexPinInitiate = { initiateDeferred.await() },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Search again").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(
            "Nothing on your network has answered. Enter the server's address directly.",
            substring = true,
        ).assertIsDisplayed()

        composeTestRule.onNodeWithText("Search again").performScrollTo().performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Searching your network for Plex Media Servers", substring = true).assertIsDisplayed()

        secondDeferred.complete(DiscoveryPrefillOutcome.CouldNotSearch(null))

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertIsDisplayed()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` suspended indefinitely; asserts
     *   "Search again" never renders while "Searching…" is displayed.
     *
     * TA2 (user-observable): A listener never sees a "Search again" control
     *   while a search is actually in progress — I7's negative half.
     *
     * TA3 (semantics): Locks call 6's terminal-empty-state-only render rule
     *   for the `searching` branch (checked first in the `when`, ahead of
     *   both empty-state arms that DO render the button).
     */
    @Test
    fun jellyfinLane_searchAgainButton_absentWhileSearching() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = { CompletableDeferred<DiscoveryPrefillOutcome<JellyfinDiscoveryHint>>().await() },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Jellyfin servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Jellyfin
     *   lane with `onJellyfinDiscover` wired to return
     *   [DiscoveryPrefillOutcome.Found] with one candidate; asserts
     *   "Search again" never renders once candidates are listed.
     *
     * TA2 (user-observable): A listener who already sees server candidates
     *   is never offered a redundant "search again" control alongside them.
     *
     * TA3 (semantics): Locks call 6's terminal-empty-state-only render rule
     *   for the [DiscoveryPrefillOutcome.Found] branch (the FIRST arm in the
     *   `when`, checked ahead of every empty-state arm).
     */
    @Test
    fun jellyfinLane_searchAgainButton_absentWhenFound() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onJellyfinDiscover = {
                        DiscoveryPrefillOutcome.Found(
                            listOf(JellyfinDiscoveryHint(address = "http://10.0.0.5:8096", name = "Den Jellyfin", id = null)),
                        )
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Jellyfin")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Den Jellyfin", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` suspended indefinitely; asserts "Search
     *   again" never renders while "Searching…" is displayed.
     *
     * TA2/TA3: Mirrors `jellyfinLane_searchAgainButton_absentWhileSearching`
     *   for the Plex lane.
     */
    @Test
    fun plexLane_searchAgainButton_absentWhileSearching() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { CompletableDeferred<DiscoveryPrefillOutcome<PlexAddressCandidate>>().await() },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Searching your network for Plex Media Servers", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to return [DiscoveryPrefillOutcome.Found]
     *   with one candidate; asserts "Search again" never renders once
     *   candidates are listed.
     *
     * TA2/TA3: Mirrors `jellyfinLane_searchAgainButton_absentWhenFound` for
     *   the Plex lane's `candidates.isNotEmpty()` arm (the FIRST arm in the
     *   `when`, checked ahead of every empty-state arm including the three
     *   PIN-substate ones the button also renders on).
     */
    @Test
    fun plexLane_searchAgainButton_absentWhenCandidatesListed() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = {
                        DiscoveryPrefillOutcome.Found(
                            listOf(PlexAddressCandidate(label = "Den PMS", address = "http://10.0.0.6:32400", source = PlexAddressCandidateSource.GDM)),
                        )
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Den PMS", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.NoneAnswered]
     *   and `onPlexPinInitiate` left at its default (`{ null }`), landing
     *   [PlexPinUiState.InitiateFailed]; asserts "Search again" is absent
     *   (only [PlexCredentialFields]'s own "Try again" `onRetryPin` renders).
     *
     * TA2 (user-observable): A listener whose PIN mint itself failed sees
     *   exactly ONE retry control for that fault ("Try again"), never a
     *   second "Search again" control that would answer nothing this
     *   substate needs.
     *
     * TA3 (semantics): Locks design-stage Ergonomicus A1 — the split `else`
     *   arm excludes `InitiateFailed` from "Search again" because
     *   [PlexCredentialFields] already renders its own fault-scoped retry
     *   here.
     */
    @Test
    fun plexLane_searchAgainButton_absentUnderInitiateFailed() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.NoneAnswered },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "The Engine could not reach plex.tv to request a code.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.CouldNotSearch]
     *   (the local GDM fault, NOT [DiscoveryPrefillOutcome.NoneAnswered]) AND
     *   `onPlexPinInitiate` left at its default (`{ null }`), landing
     *   [PlexPinUiState.InitiateFailed] — the reachable JOINT no-network state
     *   (Rite of the Cleared Dockets II, Gate B, Fixup 1): asserts the
     *   [PlexDiscoveryArea] "Search again" control is ABSENT while
     *   [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] still renders, and
     *   [PlexCredentialFields]'s own "Try again" `onRetryPin` control IS
     *   present.
     *
     * TA2 (user-observable): A listener with no network reachability at all
     *   (airplane mode / Wi-Fi off, the ordinary case both faults share one
     *   cause) — GDM discovery faults locally AND the PIN mint's HTTPS
     *   `createPin` faults independently — sees exactly ONE accent retry
     *   control ("Try again"), never two co-rendered controls answering the
     *   same underlying no-network condition with no cue distinguishing
     *   which fault each answers.
     *
     * TA3 (semantics): Locks the Gate B Fixup 1 amendment to A1 (NAMED) — the
     *   `pinState` exclusion that already governed the split `else` arm now
     *   governs the [DiscoveryPrefillOutcome.CouldNotSearch] arm's BUTTON
     *   too (its text stays unconditional; only the button is gated). Prior
     *   to this fixup, [DiscoveryPrefillOutcome.CouldNotSearch] rendered its
     *   "Search again" unconditionally, ahead of and independent of every
     *   `pinState` branch — this exact joint state is what would have
     *   convicted the pre-fixup arm (two accent retry controls co-rendered).
     */
    @Test
    fun plexLane_couldNotSearch_pinInitiateFailed_searchAgainAbsent_tryAgainPresent() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.CouldNotSearch(null) },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "The Engine could not reach plex.tv to request a code.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertExists()
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
        composeTestRule.onNodeWithText("Try again").assertExists()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.CouldNotSearch]
     *   (the local GDM fault, NOT [DiscoveryPrefillOutcome.NoneAnswered]),
     *   `onPlexPinInitiate` wired to a real [PlexPinInitiation], and
     *   `onPlexPinAwaitApproval` wired to return `null` (bounded window
     *   elapsed), landing [PlexPinUiState.ApprovalExpired] — the reachable
     *   JOINT no-network state: asserts the [PlexDiscoveryArea] "Search again"
     *   control is ABSENT while [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH]
     *   still renders, and [PlexCredentialFields]'s own "Get a new code"
     *   `onRetryPin` control IS present.
     *
     * TA2 (user-observable): A listener with no network reachability at all —
     *   GDM discovery faults locally AND the approval wait times out — sees
     *   exactly ONE accent retry control ("Get a new code"), never a second
     *   "Search again" co-rendered beneath the same no-network fault.
     *
     * TA3 (semantics): Locks the Gate B Fixup 1 amendment to A1 (NAMED) for
     *   the `ApprovalExpired` substate — the `pinState` exclusion now gates the
     *   [DiscoveryPrefillOutcome.CouldNotSearch] arm's BUTTON. Unlike the
     *   [DiscoveryPrefillOutcome.NoneAnswered] sibling above (which renders no
     *   "Search again" button in ANY pinState, so a gate-narrowing mutation
     *   cannot redden it), THIS fixture wires `CouldNotSearch` so the button
     *   WOULD render but for the exclusion — dropping `ApprovalExpired` from
     *   the guard (`ServersSectionSettings.kt`) reddens this test. Rite of the
     *   Cleared Dockets III, D-CD-31 (the InitiateFailed joint sibling already
     *   crossed this gate; ApprovalExpired/PollInterrupted did not until now).
     */
    @Test
    fun plexLane_couldNotSearch_approvalExpired_searchAgainAbsent_getNewCodePresent() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.CouldNotSearch(null) },
                    onPlexPinInitiate = {
                        PlexPinInitiation(code = "WXYZ", pinId = 1L, keyPair = PlexEd25519.generate())
                    },
                    onPlexPinAwaitApproval = { null },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "That code expired before it was approved.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertExists()
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
        composeTestRule.onNodeWithText("Get a new code").assertExists()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.CouldNotSearch]
     *   (the local GDM fault, NOT [DiscoveryPrefillOutcome.NoneAnswered]),
     *   `onPlexPinInitiate` wired to a real [PlexPinInitiation], and
     *   `onPlexPinAwaitApproval` wired to throw
     *   [PlexPinFlow.PlexPinNetworkFaultException], landing
     *   [PlexPinUiState.PollInterrupted] — the reachable JOINT no-network
     *   state: asserts the [PlexDiscoveryArea] "Search again" control is ABSENT
     *   while [ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH] still renders, and
     *   [PlexCredentialFields]'s own "Get a new code" `onRetryPin` control IS
     *   present.
     *
     * TA2 (user-observable): A listener with no network reachability at all —
     *   GDM discovery faults locally AND the approval wait is interrupted by a
     *   network fault — sees exactly ONE accent retry control ("Get a new
     *   code"), never a second "Search again" answering the same condition.
     *
     * TA3 (semantics): Locks the Gate B Fixup 1 amendment to A1 (NAMED) for
     *   the `PollInterrupted` substate — the `pinState` exclusion now gates the
     *   [DiscoveryPrefillOutcome.CouldNotSearch] arm's BUTTON. As with the
     *   `ApprovalExpired` joint fixture above, wiring `CouldNotSearch` makes the
     *   button eligible to render, so dropping `PollInterrupted` from the guard
     *   (`ServersSectionSettings.kt`) reddens this test — where the
     *   [DiscoveryPrefillOutcome.NoneAnswered] sibling could not. Rite of the
     *   Cleared Dockets III, D-CD-31 (the third and last of the three excluded
     *   substates to cross the amended gate).
     */
    @Test
    fun plexLane_couldNotSearch_pollInterrupted_searchAgainAbsent_getNewCodePresent() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.CouldNotSearch(null) },
                    onPlexPinInitiate = {
                        PlexPinInitiation(code = "PQRS", pinId = 1L, keyPair = PlexEd25519.generate())
                    },
                    onPlexPinAwaitApproval = {
                        throw PlexPinFlow.PlexPinNetworkFaultException(java.io.IOException("test fault"))
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "The Engine lost its connection while waiting for approval.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.DISCOVERY_COULD_NOT_SEARCH).assertExists()
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
        composeTestRule.onNodeWithText("Get a new code").assertExists()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.NoneAnswered],
     *   `onPlexPinInitiate` wired to a real [PlexPinInitiation], and
     *   `onPlexPinAwaitApproval` wired to return `null` (bounded window
     *   elapsed), landing [PlexPinUiState.ApprovalExpired]; asserts "Search
     *   again" is absent (only [PlexCredentialFields]'s own "Get a new code"
     *   `onRetryPin` renders).
     *
     * TA2 (user-observable): A listener whose code expired unapproved sees
     *   exactly ONE retry control ("Get a new code"), not a second,
     *   redundant "Search again".
     *
     * TA3 (semantics): Locks design-stage Ergonomicus A1 for the
     *   `ApprovalExpired` substate under the [DiscoveryPrefillOutcome.NoneAnswered]
     *   GDM outcome (the weaker sibling of the `CouldNotSearch` joint fixture
     *   above — this one confirms NoneAnswered renders no "Search again"
     *   button, which the amended gate does not govern; the joint fixture
     *   above is what actually crosses the amended `pinState` exclusion).
     */
    @Test
    fun plexLane_searchAgainButton_absentUnderApprovalExpired() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.NoneAnswered },
                    onPlexPinInitiate = {
                        PlexPinInitiation(code = "WXYZ", pinId = 1L, keyPair = PlexEd25519.generate())
                    },
                    onPlexPinAwaitApproval = { null },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "That code expired before it was approved.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog, selects the Plex lane
     *   with `onPlexDiscoverGdm` wired to [DiscoveryPrefillOutcome.NoneAnswered],
     *   `onPlexPinInitiate` wired to a real [PlexPinInitiation], and
     *   `onPlexPinAwaitApproval` wired to throw
     *   [PlexPinFlow.PlexPinNetworkFaultException], landing
     *   [PlexPinUiState.PollInterrupted]; asserts "Search again" is absent
     *   (only [PlexCredentialFields]'s own "Get a new code" `onRetryPin`
     *   renders).
     *
     * TA2 (user-observable): A listener whose approval wait was interrupted
     *   by a network fault sees exactly ONE retry control, not a second,
     *   redundant "Search again".
     *
     * TA3 (semantics): Locks design-stage Ergonomicus A1 for the
     *   `PollInterrupted` substate under the [DiscoveryPrefillOutcome.NoneAnswered]
     *   GDM outcome (the weaker sibling of the `CouldNotSearch` joint fixture
     *   above — NoneAnswered renders no "Search again" button, which the
     *   amended gate does not govern; the joint fixture is what crosses the
     *   amended `pinState` exclusion).
     */
    @Test
    fun plexLane_searchAgainButton_absentUnderPollInterrupted() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                    onPlexDiscoverGdm = { DiscoveryPrefillOutcome.NoneAnswered },
                    onPlexPinInitiate = {
                        PlexPinInitiation(code = "PQRS", pinId = 1L, keyPair = PlexEd25519.generate())
                    },
                    onPlexPinAwaitApproval = {
                        throw PlexPinFlow.PlexPinNetworkFaultException(java.io.IOException("test fault"))
                    },
                )
            }
        }

        openAddDialogAndSelectLane("Plex")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(
                "The Engine lost its connection while waiting for approval.",
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Search again").assertDoesNotExist()
    }

    /**
     * TA1 (what tested): Opens the Add Server dialog (default lane is
     *   Subsonic — no chip tap needed); asserts
     *   [ServersSectionCopy.SUBSONIC_NO_DISCOVERY] renders in the dialog.
     *
     * TA2 (user-observable): A listener adding a Subsonic server sees a
     *   stated fact ("Subsonic servers do not announce themselves on the
     *   network") in the same slot the Jellyfin/Plex lanes show their
     *   discovery areas, rather than an unexplained absence.
     *
     * TA3 (semantics): Locks Gate B call 8/D-CD-9 through the real
     *   production chain.
     */
    @Test
    fun subsonicLane_rendersSubsonicNoDiscoveryLine() {
        composeTestRule.setContent {
            VoxMachinaSecundusTheme {
                SettingsScreen(
                    sessionPolicy = null,
                    currentPolicy = FidelityPolicy.WIDE,
                    onPolicyChanged = {},
                    keepScreenOn = false,
                    onKeepScreenOnChanged = null,
                    onAdvancedDiagnosticsTap = {},
                    onArtificersAnnexTap = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Add Server").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText(ServersSectionCopy.SUBSONIC_NO_DISCOVERY)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText(ServersSectionCopy.SUBSONIC_NO_DISCOVERY).assertIsDisplayed()
    }
}
