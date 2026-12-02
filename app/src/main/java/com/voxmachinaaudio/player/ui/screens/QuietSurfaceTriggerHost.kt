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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import com.voxmachinaaudio.player.ui.dialogs.QuietSurfaceDialog
import kotlinx.coroutines.delay

/** The beat — a short delay after the fire condition first
 *  holds, so the copy subverts the "minimal" impression rather than covering
 *  the screen instantly. Default ~1-2s. */
public const val QUIET_SURFACE_BEAT_MS: Long = 1400L

/**
 * Quiet Surface trigger effect + two-layer guard + dialog
 * mount, extracted from `MainActivity` into its own composable so it can be
 * driven directly by an instrumented test with fully-controlled booleans —
 * `PlaybackViewModel` has no fake-`bindService` seam (see
 * `PlaybackViewModelReseatCollectorGuardTest`'s own KDoc for the same
 * constraint on a sibling feature), so testing the trigger/guard/dialog shape
 * in isolation from the ViewModel is the correct seam, not a compromise.
 *
 * **Caller contract (`MainActivity`'s single stable host):**
 * all four booleans below must be derived from the ONE shared `playbackVm`,
 * evaluated at a point in the composition ABOVE both `NowPlayingScreen` mount
 * sites (embedded two-pane + `ShellOverlay.NowPlaying`), so this composable
 * itself only ever mounts once, seeing the true union of "is the player
 * on-screen" across either mount shape.
 *
 * @param playerOnScreen `ShellOverlay.NowPlaying` shown, OR the two-pane
 *   embedded player composed and visible on the Library tab (landscape).
 * @param sessionActive `PlaybackViewModel.isSessionActive` — Playing OR
 * Paused (charter.§I.1; NOT `isPlaying`: the
 *   concealed surfaces respond whenever a track is loaded, paused or
 *   playing).
 * @param seen `PlaybackViewModel.quietSurfaceSeen` — the DataStore-persisted,
 *   cross-launch one-shot guard. **MUST NOT be consulted until
 *   [seenHydrated] is `true`** — see that parameter's KDoc for the
 * cold-launch race this closes.
 * @param seenHydrated `PlaybackViewModel.quietSurfaceSeenHydrated` — `true`
 *   once the async DataStore disk read behind [seen] has landed at least
 *   once. Gates the entire trigger: on a cold/second launch, `seen.value`
 *   is seeded `false` and only asynchronously catches up to a persisted
 *   `true` once the read resolves — a returning listener who already
 *   dismissed the dialog can otherwise be shown it again if a widget
 *   `now_playing` deep-link (`MainActivity.kt`'s `widgetDest` handler) auto-
 *   reconnects a session and evaluates this gate before the read lands. The
 *   beat alone does not close this: if hydration outlasts the beat, the
 *   stale read still fires. Gating on [seenHydrated] instead is
 *   deterministic — no delay-length guesswork.
 * @param shownThisProcess `PlaybackViewModel.quietSurfaceShownThisProcess` —
 *   the synchronous in-memory, within-process one-shot guard. Must
 *   be ViewModel-scoped (or otherwise survive Activity recreation) at the
 *   call site for the rotation race this guards against to actually close.
 * @param beatMs the beat — a delay after the fire condition first holds.
 * @param onShowLatch called the instant the dialog is scheduled to display —
 *   BEFORE the dialog actually renders and BEFORE any persisted write. Caller
 *   wires this to the synchronous in-memory latch flip
 *   (`PlaybackViewModel.markQuietSurfaceShownThisProcess`), never to the
 *   persisted write.
 * @param onDismiss called on EVERY dialog-exit path (button tap AND
 *   `onDismissRequest` — scrim-tap, system back — both funnel through
 *   [QuietSurfaceDialog]'s own single `onDismiss` callback). Caller wires
 *   this to the persisted write (`PlaybackViewModel.markQuietSurfaceSeen`).
 */
@Composable
public fun QuietSurfaceTriggerHost(
    playerOnScreen: Boolean,
    sessionActive: Boolean,
    seen: Boolean,
    seenHydrated: Boolean,
    shownThisProcess: Boolean,
    beatMs: Long = QUIET_SURFACE_BEAT_MS,
    onShowLatch: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }

    // Two-layer one-shot guard + hydration gate: keying on all five booleans means ANY of them
    // changing cancels the in-flight beat and re-evaluates fresh — the
    // "cancels cleanly if the user navigates away / the session ends during
    // the beat" requirement falls directly out of LaunchedEffect's own
    // key-restart semantics. No separate recheck-after-delay is needed: if
    // any key had changed, this coroutine would already have been cancelled
    // before `delay` returned. `seenHydrated` must be checked BEFORE `seen`
    // is trusted at all — until the persisted disk read has landed at least
    // once, `seen` may be a stale seeded `false` for a returning listener
    // whose real persisted value is `true` (see `seenHydrated`'s KDoc on
    // `QuietSurfacePreferenceStore`/`PlaybackViewModel` for the cold-launch
    // widget-deep-link race this closes). The beat does not even start
    // until hydration has landed.
    //
    // Closure is by timing margin, not by construction:
    // `seen` and `seenHydrated` are independent StateFlows with no atomic-
    // update guarantee between them — a split-frame window where
    // `seenHydrated` is observed `true` for a recomposition while `seen` is
    // still catching up (stale `false`) is possible. It is absorbed because
    // `seen` is itself a LaunchedEffect key: a lagging `seen` catch-up
    // cancels an incorrectly-started beat, and does so from far inside this
    // beat's beatMs margin (default 1400ms) since both flows share one
    // DataStore read and land within microseconds of each other in
    // practice. Only a main-thread stall exceeding beatMs — itself an
    // ANR-class failure — could widen that window enough to bite. See
    // `QuietSurfacePreferenceStore.seenHydrated`'s KDoc for the full note.
    LaunchedEffect(playerOnScreen, sessionActive, seen, seenHydrated, shownThisProcess) {
        if (playerOnScreen && sessionActive && seenHydrated && !seen && !shownThisProcess) {
            delay(beatMs)
            // Show-time latch (COND-2a) — flipped BEFORE the dialog actually
            // renders and BEFORE any persisted write is issued.
            onShowLatch()
            showDialog = true
        }
    }

    if (showDialog) {
        QuietSurfaceDialog(
            onDismiss = {
                // COND-3 funnel: this lambda is the ONE path both
                // `onDismissRequest` (scrim-tap, system back) and the
                // dialog's own confirm button route through internally.
                showDialog = false
                onDismiss()
            },
        )
    }
}
