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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** `Doctrine/test_attestation_charter.md`-declared beat used across this
 *  suite — short enough that [ComposeContentTestRule]'s `waitUntil` timeout
 *  comfortably covers it, long enough that the negative-outcome tests'
 *  [SETTLE_MARGIN_MS] wait is a genuine "it never showed up," not a race. */
private const val TEST_BEAT_MS = 250L

/** Real wall-clock margin the negative-outcome tests wait past [TEST_BEAT_MS]
 *  before asserting absence — `QuietSurfaceTriggerHost`'s `delay(beatMs)`
 *  runs on a real coroutine dispatcher on-device (unlike Robolectric,
 *  `ComposeTestRule.mainClock` does not virtualize plain `delay()` here —
 *  only frame-based `withFrameNanos` animation work), so these tests wait
 *  real milliseconds rather than relying on the test clock. */
private const val SETTLE_MARGIN_MS = 800L

/**
 * Test-hoisted mirror of [QuietSurfaceTriggerHost]'s five gating booleans.
 * Mutating these properties AFTER `setContent` drives a genuine recomposition
 * of the SAME composition — [ComposeContentTestRule.setContent] can only be
 * called once per test, so this is how the "Activity recreation lands,
 * `shownThisProcess` already true, `seen` still false" scenarios (COND-5a)
 * and the cold-launch hydration-race scenarios (Scrutator gate-close P1
 * fixup) are modeled: the host's own `remember { mutableStateOf(false) }`
 * for `showDialog` is already `false` after a real dismiss in both a genuine
 * Activity recreate and a mere recomposition, so driving the same booleans
 * via recomposition here is behaviorally equivalent to the real
 * config-change/process-restore/hydration-landing event for this
 * composable's purposes.
 */
private class HostState(
    playerOnScreen: Boolean,
    sessionActive: Boolean,
    seen: Boolean,
    seenHydrated: Boolean,
    shownThisProcess: Boolean,
) {
    var playerOnScreen by mutableStateOf(playerOnScreen)
    var sessionActive by mutableStateOf(sessionActive)
    var seen by mutableStateOf(seen)
    var seenHydrated by mutableStateOf(seenHydrated)
    var shownThisProcess by mutableStateOf(shownThisProcess)
}

/**
 * Instrumented Compose UI tests for [QuietSurfaceTriggerHost] — Rite of the
 * Quiet Surface, campaign §4 G2 (`memory/proposed/campaign_rite_of_the_quiet_surface.md`).
 *
 * ## TA1 (what is tested)
 * [QuietSurfaceTriggerHost] — the trigger `LaunchedEffect` + two-layer
 * one-shot guard (COND-2) + dismiss funnel (COND-3) + [com.voxmachinaaudio.player.ui.dialogs.QuietSurfaceDialog]
 * mount, exercised directly with fully-controlled booleans standing in for
 * `PlaybackViewModel.isSessionActive` / `quietSurfaceSeen` /
 * `quietSurfaceShownThisProcess`. `PlaybackViewModel` has no fake-
 * `bindService` seam (the same constraint `PlaybackViewModelReseatCollectorGuardTest`
 * documents for a sibling feature) — driving this host's own booleans
 * directly is the correct boundary for this test, not a compromise.
 *
 * ## TA2 (user-observable behavior protected)
 * - A first-time listener who arrives at the player with a session loaded
 *   sees the invitation dialog exactly once, after a short beat.
 * - Dismissing it (button, or system-back/scrim) never shows it again in
 *   this session — including across a simulated Activity recreation
 *   (config-change or process-restore) that lands mid-write.
 * - A listener at an idle/empty player is never shown the dialog.
 * - A listener who navigates away before the beat completes is not shown
 *   the dialog over an empty/backgrounded player.
 * - A RETURNING listener on a cold/second launch, whose persisted `seen`
 *   flag has not yet hydrated from disk, is never shown the dialog even if
 *   a widget deep-link races ahead of the DataStore read landing
 *   (Scrutator gate-close P1 fixup — the `seenHydrated` gate).
 *
 * ## TA3 (semantics preserved)
 * - COND-2 two-layer guard: `shownThisProcess` (in-memory — modeled here as
 *   surviving a recomposition, mirroring the real ViewModel-scoped latch
 *   surviving Activity recreation) independently prevents re-fire even while
 *   `seen` (persisted) is still `false` (an in-flight write that has not
 *   landed).
 * - COND-3 dismiss funnel: both the confirm button and `onDismissRequest`
 *   (system-back) route through [QuietSurfaceDialog]'s ONE `onDismiss`
 *   callback — proven by exercising both paths independently and observing
 *   identical `onDismiss` call counts.
 * - Gated on `sessionActive` (`isSessionActive` — Playing OR Paused), never
 *   on `isPlaying` — an idle/no-session state never fires (campaign §3).
 * - Gated on `seenHydrated`: `seen` is never trusted until the persisted
 *   disk read has landed at least once — the trigger neither fires nor
 *   even starts its beat while un-hydrated (Scrutator gate-close P1 fixup).
 * - `LaunchedEffect`'s key-restart semantics correctly cancel a pending beat
 *   when any gating boolean changes before `delay` completes.
 *
 * `Doctrine/test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
@RunWith(AndroidJUnit4::class)
class QuietSurfaceTriggerHostComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun mountHost(
        playerOnScreen: Boolean,
        sessionActive: Boolean,
        seen: Boolean,
        seenHydrated: Boolean = true,
        shownThisProcess: Boolean,
        beatMs: Long = TEST_BEAT_MS,
        onShowLatch: () -> Unit,
        onDismiss: () -> Unit,
    ): HostState {
        val state = HostState(playerOnScreen, sessionActive, seen, seenHydrated, shownThisProcess)
        composeRule.setContent {
            VoxMachinaSecundusTheme {
                QuietSurfaceTriggerHost(
                    playerOnScreen = state.playerOnScreen,
                    sessionActive = state.sessionActive,
                    seen = state.seen,
                    seenHydrated = state.seenHydrated,
                    shownThisProcess = state.shownThisProcess,
                    beatMs = beatMs,
                    onShowLatch = onShowLatch,
                    onDismiss = onDismiss,
                )
            }
        }
        return state
    }

    private fun ComposeContentTestRule.quietSurfaceDialogVisible(): Boolean =
        onAllNodesWithText("The Quiet Surface", substring = true).fetchSemanticsNodes().isNotEmpty()

    /** Polls (real wall-clock, via `waitUntil`) for the dialog to appear —
     *  `delay(beatMs)` runs on a real dispatcher on-device, so a bare
     *  `waitForIdle()` immediately after `setContent` does not wait for it. */
    private fun ComposeContentTestRule.waitUntilQuietSurfaceShown(timeoutMillis: Long = 5_000L) {
        waitUntil(timeoutMillis) { quietSurfaceDialogVisible() }
    }

    /** For negative-outcome assertions: waits a real margin past the beat,
     *  then asserts the dialog never appeared. */
    private fun settleAndAssertNeverShown() {
        Thread.sleep(TEST_BEAT_MS + SETTLE_MARGIN_MS)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertDoesNotExist()
    }

    // ── Fresh state + session loaded → fires exactly once ──────────────────

    /**
     * TA1: fresh state (`seen=false`, `shownThisProcess=false`) with the
     *      player on-screen and a session loaded fires the dialog after the
     *      beat.
     * TA2: a first-time listener who arrives at the player with music loaded
     *      sees the invitation.
     * TA3: campaign §3 fire condition — `playerOnScreen && sessionActive &&
     *      !seen && !shownThisProcess`.
     */
    @Test
    fun freshState_sessionLoaded_playerOnScreen_firesOnce() {
        var latchCalls = 0
        mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )

        composeRule.waitUntilQuietSurfaceShown()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertIsDisplayed()
        assertEquals("onShowLatch must fire exactly once", 1, latchCalls)
    }

    /**
     * TA1: session NOT loaded (idle/empty player) never fires the dialog,
     *      even with the player nominally on-screen.
     * TA2: an idle player (nothing loaded) does not interrupt the listener
     *      with an invitation whose advertised surfaces (Pipeline Peek,
     *      Queue, etc.) would not respond yet.
     * TA3: campaign §3 — `sessionActive` (`isSessionActive`, Playing OR
     *      Paused) is the correct gating boolean; idle correctly suppresses.
     */
    @Test
    fun sessionNotLoaded_neverFires() {
        var latchCalls = 0
        mountHost(
            playerOnScreen = true,
            sessionActive = false,
            seen = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )

        settleAndAssertNeverShown()
        assertEquals("onShowLatch must never fire while no session is loaded", 0, latchCalls)
    }

    // ── Hydration gate (Scrutator gate-close P1 fixup) ──────────────────────

    /**
     * TA1: `seenHydrated = false` never fires the dialog, regardless of
     *      `playerOnScreen`/`sessionActive`/`seen` — the beat window passes
     *      with no show.
     * TA2: a listener whose persisted `seen` flag has not yet loaded from
     *      disk is never shown the dialog while that read is still
     *      in-flight — closes the cold-launch widget-deep-link race where
     *      an un-hydrated `seen` could be mistaken for a genuine `false`.
     * TA3: campaign §3/G2 fix — the trigger must not even START the beat
     *      until `seenHydrated` is `true`.
     */
    @Test
    fun notHydrated_neverFires() {
        var latchCalls = 0
        mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            seenHydrated = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )

        settleAndAssertNeverShown()
        assertEquals("onShowLatch must never fire before hydration lands", 0, latchCalls)
    }

    /**
     * TA1: models a RETURNING listener's cold launch — `seenHydrated` starts
     *      `false` (disk read in flight) with `seen` also `false` (the
     *      stale seeded value); the disk read then lands, flipping BOTH
     *      `seenHydrated` and `seen` to `true` together (the real persisted
     *      `true` this listener actually has on disk). The dialog must
     *      NEVER fire across this transition.
     * TA2: this is the exact bug Scrutator found at gate close — without
     *      the hydration gate, a widget `now_playing` deep-link landing
     *      before the disk read resolves would read stale `seen == false`
     *      and re-show the invitation to someone who already dismissed it.
     * TA3: the key-change re-evaluates the `LaunchedEffect` fresh on the
     *      `seenHydrated`/`seen` flip; the gate holds because `seen` is
     *      `true` by the time `seenHydrated` becomes `true`.
     */
    @Test
    fun hydratedThenSeenTrue_neverFires() {
        var latchCalls = 0
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            seenHydrated = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )
        composeRule.waitForIdle()
        assertEquals(0, latchCalls)

        // The disk read lands: seenHydrated flips true, and the real
        // persisted value (this listener already dismissed) comes with it.
        state.seenHydrated = true
        state.seen = true
        settleAndAssertNeverShown()
        assertEquals(
            "A returning listener whose persisted seen=true lands with hydration must never see the dialog",
            0,
            latchCalls,
        )
    }

    /**
     * TA1: models the REAL staggered arrival, not the same-statement flip
     *      `hydratedThenSeenTrue_neverFires` uses — `seenHydrated` is set
     *      `true` ALONE first, `waitForIdle()` forces a genuine intervening
     *      recomposition with `seenHydrated=true, seen=false` (the exact
     *      split-frame window the closure note on `QuietSurfacePreferenceStore
     *      .seenHydrated` and `QuietSurfaceTriggerHost`'s gate comment
     *      describe), and only THEN does `seen` catch up to `true` in a
     *      LATER recomposition. The dialog must never appear across either
     *      recomposition.
     * TA2: proves the Regent-ratified "closed by timing margin, not by
     *      construction" decision on the real mechanism it rests on — the
     *      `LaunchedEffect` re-keys on the intervening `seenHydrated=true,
     *      seen=false` frame (which WOULD start the beat, since `seen` reads
     *      false there), and then re-keys AGAIN the instant `seen` catches
     *      up to `true`, cancelling that just-started beat before
     *      `beatMs` can elapse — the split-frame window is real but absorbed,
     *      never reaching the user.
     * TA3: `LaunchedEffect`'s key-restart semantics — `seen` is itself a key,
     *      so its lagging catch-up cancels an incorrectly-started beat from
     *      inside the margin, exactly as the closure documentation claims.
     */
    @Test
    fun hydratedThenSeenTrue_staggered_neverFires() {
        var latchCalls = 0
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            seenHydrated = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )
        composeRule.waitForIdle()
        assertEquals(0, latchCalls)

        // Split-frame window: seenHydrated flips true ALONE — seen has not
        // caught up yet. A real intervening recomposition is forced here,
        // landing on exactly the split-frame frame the closure note
        // describes (this WOULD start the beat, since seen still reads
        // false at this instant).
        state.seenHydrated = true
        composeRule.waitForIdle()
        assertEquals(
            "The split-frame recomposition itself must not fire the latch synchronously",
            0,
            latchCalls,
        )

        // The lagging catch-up: seen lands true in a LATER recomposition,
        // well inside the beat's margin — this must cancel the just-started
        // beat via LaunchedEffect's own key-restart semantics.
        state.seen = true
        settleAndAssertNeverShown()
        assertEquals(
            "A staggered seenHydrated-then-seen arrival must never fire — the lagging seen catch-up " +
                "must cancel the beat the split-frame window incorrectly started",
            0,
            latchCalls,
        )
    }

    /**
     * TA1: a genuine new user — `seenHydrated = true` (the disk read has
     *      already resolved, correctly reporting no prior dismissal) and
     *      `seen = false` — fires the dialog exactly once after the beat,
     *      same as the pre-existing fresh-state case.
     * TA2: the hydration gate does not suppress the legitimate first-run
     *      invitation once the persisted state is genuinely known and
     *      genuinely `false`.
     * TA3: the hydration gate is additive — it only ever narrows the
     *      fire condition when un-hydrated, never blocks a hydrated,
     *      genuinely-unseen state.
     */
    @Test
    fun hydratedSeenFalse_firesOnce() {
        var latchCalls = 0
        mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            seenHydrated = true,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )

        composeRule.waitUntilQuietSurfaceShown()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertIsDisplayed()
        assertEquals("onShowLatch must fire exactly once once hydrated with seen=false", 1, latchCalls)
    }

    // ── Dismiss (button) → never re-fires on replay ─────────────────────────

    /**
     * TA1: dismissing via the confirm button clears the dialog and calls
     *      `onDismiss` exactly once; flipping `shownThisProcess` to `true`
     *      afterward (mirroring the ViewModel latch survival) never re-fires
     *      even though `seen` is still `false` (mirrors an in-flight
     *      persisted write that has not landed yet).
     * TA2: a listener who dismisses the invitation is not shown it again
     *      later in the same session, even if the ViewModel's persisted
     *      write to DataStore hasn't completed yet.
     * TA3: COND-2's within-process latch (`shownThisProcess`) is
     *      independently sufficient to suppress re-fire — the persisted
     *      `seen` flag is the CROSS-launch guard, not required here.
     */
    @Test
    fun dismissButton_thenReplay_neverRefires() {
        var latchCalls = 0
        var dismissCalls = 0
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = { dismissCalls++ },
        )

        composeRule.waitUntilQuietSurfaceShown()
        composeRule.onNodeWithText("Understood").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertDoesNotExist()
        assertEquals(1, latchCalls)
        assertEquals("Explicit dismiss must call onDismiss exactly once", 1, dismissCalls)

        // Replay: shownThisProcess now true (as the real ViewModel latch would
        // report after markQuietSurfaceShownThisProcess()); seen still false
        // (persisted write not modeled as landed). Must NOT re-fire.
        state.shownThisProcess = true
        settleAndAssertNeverShown()
        assertEquals("Replay after dismiss must not re-fire the latch", 1, latchCalls)
    }

    // ── Rotation/config-recreate immediately after dismiss (COND-5a) ────────

    /**
     * TA1: simulating an Activity rotation/config-recreate that lands
     *      WITHIN the async persisted-write flight window (`shownThisProcess`
     *      flips to `true` — survived, ViewModel-scoped — while `seen` stays
     *      `false` — the DataStore write from `markQuietSurfaceSeen()` has
     *      not landed yet) produces NO second fire.
     * TA2: a listener who dismisses the dialog and immediately rotates the
     *      device (or the config changes for any other reason) is not shown
     *      the invitation a second time in the same beat.
     * TA3: COND-2a — the in-memory latch (not the persisted flag) is the
     *      guard that closes this exact race; this is the race the
     *      campaign doc's Logis P0 finding was written against.
     */
    @Test
    fun rotationImmediatelyAfterDismiss_withinAsyncWriteWindow_noSecondFire() {
        var latchCalls = 0
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )
        composeRule.waitUntilQuietSurfaceShown()
        composeRule.onNodeWithText("Understood").performClick()
        composeRule.waitForIdle()
        assertEquals(1, latchCalls)

        // Simulate the rotation race window: shownThisProcess=true (survived
        // the recreate), seen=false (persisted write still in flight — the
        // exact race COND-2a exists to close).
        state.shownThisProcess = true
        settleAndAssertNeverShown()
        assertEquals("The in-memory latch must prevent a second fire across the rotation race", 1, latchCalls)
    }

    // ── System-back / scrim-tap dismiss (COND-5b) ────────────────────────────

    /**
     * TA1: dismissing via `onDismissRequest` (system-back exercises the same
     *      callback `AlertDialog`'s scrim-tap does; [QuietSurfaceDialog]
     *      wires both to its own single `onDismiss`) calls `onDismiss`
     *      exactly once, same as the button path, and flipping
     *      `shownThisProcess` afterward does not re-fire.
     * TA2: a listener who backs out of the dialog (or taps outside it)
     *      instead of tapping the button is still recorded as having seen
     *      it — no exit path leaves the flag unwritten.
     * TA3: COND-3 — the funnel is the dialog's own `onDismiss` callback;
     *      `QuietSurfaceDialog`'s `onDismissRequest = onDismiss` wiring
     *      means this path and the button path are byte-identical at the
     *      callback level.
     */
    @Test
    fun systemBackDismiss_writesFlagAndDoesNotRefire() {
        var latchCalls = 0
        var dismissCalls = 0
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            shownThisProcess = false,
            onShowLatch = { latchCalls++ },
            onDismiss = { dismissCalls++ },
        )
        composeRule.waitUntilQuietSurfaceShown()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertIsDisplayed()

        // System back triggers AlertDialog's onDismissRequest, which
        // QuietSurfaceDialog wires straight to the same onDismiss the
        // confirm button uses (COND-3 funnel).
        Espresso.pressBack()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertDoesNotExist()
        assertEquals("System-back must route through the one dismiss funnel", 1, dismissCalls)

        // Replay with shownThisProcess now true — no re-fire.
        state.shownThisProcess = true
        settleAndAssertNeverShown()
        assertEquals(1, latchCalls)
    }

    // ── Navigate-away during the beat cancels cleanly ────────────────────────

    /**
     * TA1: the fire condition becoming false DURING the beat (user navigates
     *      away / session ends) cancels the pending show — no latch call, no
     *      dialog.
     * TA2: a listener who backs out of the player before the beat completes
     *      is not shown the invitation over an empty/backgrounded surface.
     * TA3: `LaunchedEffect`'s own key-restart semantics — keying on all four
     *      booleans means the coroutine is cancelled the instant any of them
     *      changes, before `delay` can complete.
     */
    @Test
    fun conditionFalseDuringBeat_cancelsCleanly() {
        var latchCalls = 0
        // A long beat gives the test a comfortable real-time window to flip
        // the condition well before it would otherwise complete.
        val longBeatMs = TEST_BEAT_MS + SETTLE_MARGIN_MS * 4
        val state = mountHost(
            playerOnScreen = true,
            sessionActive = true,
            seen = false,
            shownThisProcess = false,
            beatMs = longBeatMs,
            onShowLatch = { latchCalls++ },
            onDismiss = {},
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertDoesNotExist()
        assertEquals(0, latchCalls)

        // Flip the condition false well before the (long) beat completes —
        // this cancels the pending LaunchedEffect coroutine (key-restart
        // semantics), standing in for "user navigates away mid-beat."
        state.playerOnScreen = false
        composeRule.waitForIdle()

        // Wait past the ORIGINAL beat's deadline. If the coroutine had NOT
        // been cancelled, the latch would fire here.
        Thread.sleep(longBeatMs + SETTLE_MARGIN_MS)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The Quiet Surface", substring = true).assertDoesNotExist()
        assertEquals("Condition-false before the beat completes must cancel — no latch call", 0, latchCalls)
    }
}
