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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PC-I1/PC-I4 unit tests for [shouldDismissCharta] (Rite of the Parting Charta).
 *
 * Kept pure (no Compose, no Robolectric) — the guard is a plain-JVM predicate extracted
 * from the Charta's track-change auto-dismiss `LaunchedEffect` in `NowPlayingScreen.kt` so
 * the identity-change decision is unit-testable in the framework-free JVM tier, without
 * needing a device/emulator for what is a pure predicate. Behavior is byte-identical to the
 * inline `if (chartaOpen) chartaOpen = false` guard it replaced, now keyed on an explicit
 * remembered previous-id rather than the implicit `LaunchedEffect` re-key.
 *
 * **Correcting prior KDoc here and in `RackFocusGuardTest`:** the earlier claim that the
 * project-wide `createComposeRule` harness is "broken repo-wide" is FALSE and was actively
 * steering engineers away from writing Compose UI tests. Verified by direct execution
 * (2026-07-14): ~15 `androidTest` files under
 * `app/src/androidTest/.../ui/` use `createComposeRule` and DO run — e.g.
 * `VoxCheckboxComposeTest` passed 6/6 on the `VoxTablet` emulator via
 * `:app:connectedDebugAndroidTest`. Requirement: pin `ANDROID_SERIAL` to the target
 * emulator/device before invoking Gradle (e.g. `emulator-5554`), or the connected-test task
 * picks an ambiguous/wrong target. What genuinely does not exist is a JVM-side
 * (Robolectric) Compose *interaction* harness in `app/src/test` — that is why this predicate
 * stays extracted and pure rather than driven through a composable directly, not because
 * `createComposeRule` itself is broken.
 */
class ChartaDismissGuardTest {

    // SNC Resurrection II, Gate 5: the identity key is now the trackKey (uriString),
    // not the numeric id — every network track shares sentinel id 0L, so an id-keyed
    // predicate was blind to network→network advances. Library semantics are
    // unchanged (distinct id ⇔ distinct uri); these cases carry over verbatim with
    // uri-shaped keys.

    @Test
    fun `track change while open dismisses`() {
        assertTrue(
            shouldDismissCharta(
                currentTrackKey = "content://media/2",
                previousTrackKey = "content://media/1",
                chartaOpen = true,
            )
        )
    }

    @Test
    fun `same-track seek does not dismiss`() {
        assertFalse(
            shouldDismissCharta(
                currentTrackKey = "content://media/1",
                previousTrackKey = "content://media/1",
                chartaOpen = true,
            )
        )
    }

    @Test
    fun `closed Charta is a no-op even on track change`() {
        assertFalse(
            shouldDismissCharta(
                currentTrackKey = "content://media/2",
                previousTrackKey = "content://media/1",
                chartaOpen = false,
            )
        )
    }

    @Test
    fun `playback stop while open dismisses`() {
        assertTrue(
            shouldDismissCharta(
                currentTrackKey = null,
                previousTrackKey = "content://media/1",
                chartaOpen = true,
            )
        )
    }

    @Test
    fun `startup with no prior track and Charta closed is a no-op`() {
        assertFalse(
            shouldDismissCharta(
                currentTrackKey = "content://media/1",
                previousTrackKey = null,
                chartaOpen = false,
            )
        )
    }

    @Test
    fun `network to network advance dismisses despite shared sentinel id`() {
        // Both tracks carry id 0L in the queue — the uri-shaped key is what
        // makes the advance visible to the per-track-document dismiss.
        assertTrue(
            shouldDismissCharta(
                currentTrackKey = "http://192.168.1.10:8200/track/2.flac",
                previousTrackKey = "http://192.168.1.10:8200/track/1.flac",
                chartaOpen = true,
            )
        )
    }

    @Test
    fun `network same-track seek does not dismiss`() {
        assertFalse(
            shouldDismissCharta(
                currentTrackKey = "http://192.168.1.10:8200/track/1.flac",
                previousTrackKey = "http://192.168.1.10:8200/track/1.flac",
                chartaOpen = true,
            )
        )
    }
}
