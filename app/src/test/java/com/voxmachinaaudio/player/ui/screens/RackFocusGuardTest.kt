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
 * Rite of the Racked Lens — Gate 1 ([P0→closing it] test-artifact fixup) unit tests for
 * [shouldFireRackFocus].
 *
 * Kept pure (no Compose, no Robolectric) — the guard is a plain-JVM predicate extracted from
 * the center-page art-transition fire decision in `NowPlayingScreen.kt`, mirroring
 * `ChartaDismissGuardTest`'s extraction shape (see that file's KDoc for the rationale: this
 * lets the identity-change decision run in the framework-free JVM unit tier, without needing
 * a device/emulator for what is a pure predicate).
 *
 * **Correcting prior KDoc here and in `ChartaDismissGuardTest`:** the earlier claim that the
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
class RackFocusGuardTest {

    @Test
    fun `same non-null URI is a no-op`() {
        assertFalse(
            shouldFireRackFocus(
                newArtworkUri = "content://art/1",
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = false,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `null to null is a no-op`() {
        assertFalse(
            shouldFireRackFocus(
                newArtworkUri = null,
                lastCommittedArtworkUri = null,
                advanceWasManual = false,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `cover to placeholder fires`() {
        assertTrue(
            shouldFireRackFocus(
                newArtworkUri = null,
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = false,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `placeholder to cover fires`() {
        assertTrue(
            shouldFireRackFocus(
                newArtworkUri = "content://art/2",
                lastCommittedArtworkUri = null,
                advanceWasManual = false,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `manual skip is inert even on identity change`() {
        assertFalse(
            shouldFireRackFocus(
                newArtworkUri = "content://art/2",
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = true,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `natural advance with different cover fires`() {
        assertTrue(
            shouldFireRackFocus(
                newArtworkUri = "content://art/2",
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = false,
                canBlur = true,
            ),
        )
    }

    @Test
    fun `below API 31 never fires even on natural advance`() {
        assertFalse(
            shouldFireRackFocus(
                newArtworkUri = "content://art/2",
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = false,
                canBlur = false,
            ),
        )
    }

    @Test
    fun `below API 31 manual skip is also inert (both gates closed)`() {
        assertFalse(
            shouldFireRackFocus(
                newArtworkUri = "content://art/2",
                lastCommittedArtworkUri = "content://art/1",
                advanceWasManual = true,
                canBlur = false,
            ),
        )
    }

    /**
     * State-machine test for the rapid-re-advance key-replacement sequence (I7): a natural
     * advance fires, and — mirroring the real caller's unconditional-latch semantics (the
     * `lastCommittedArtworkUri` commit happens on ANY identity change, independent of whether
     * the predicate fired) — a second natural advance arriving before the first's ramp settles
     * evaluates against the ALREADY-ADVANCED baseline, not the pre-first-advance baseline. Both
     * advances fire (both are natural, both are identity changes); the caller is responsible
     * for [RackFocusArt]'s `committedKey`-based cancel-restart (I7), which this predicate does
     * not itself model — this test only proves the guard doesn't suppress the second fire.
     */
    @Test
    fun `rapid re-advance - second natural advance still fires against the new baseline`() {
        var lastCommitted: String? = "content://art/1"

        val firstFires = shouldFireRackFocus(
            newArtworkUri = "content://art/2",
            lastCommittedArtworkUri = lastCommitted,
            advanceWasManual = false,
            canBlur = true,
        )
        assertTrue(firstFires)
        // Unconditional latch: commits regardless of fire result (mirrors the call site).
        lastCommitted = "content://art/2"

        val secondFires = shouldFireRackFocus(
            newArtworkUri = "content://art/3",
            lastCommittedArtworkUri = lastCommitted,
            advanceWasManual = false,
            canBlur = true,
        )
        assertTrue(secondFires)
    }
}
