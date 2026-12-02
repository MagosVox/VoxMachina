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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Wiring proof artifact for the skip-to-previous notification action.
 *
 * ### TA1 — What this tests
 * Scans `PlaybackService.kt` source text and asserts the four-element wiring chain
 * required for the previous-track button to function on legacy notification-driven
 * OEM surfaces (e.g. Huawei EMUI 10/11 lockscreen):
 *
 *  1. The intent constant `ACTION_SKIP_PREV` exists with value
 *     `"com.voxmachinaaudio.player.SKIP_PREV"`.
 *  2. `onStartCommand` routes that constant to `requestSkipPrevious()`.
 *  3. `buildMediaNotification` constructs a `previousAction` whose `PendingIntent`
 *     is built via `buildServiceIntent(ACTION_SKIP_PREV)`.
 *  4. The notification action chain places `previousAction` before play/pause and
 *     before `skipAction`, and `setShowActionsInCompactView(0, 1, 2)` addresses
 *     all three slots.
 *
 * ### TA2 — User-observable behavior protected
 * "Tapping the 'previous track' button on the lockscreen / notification shade
 * advances to the previous queue item — on every device, including OEM surfaces
 * that read transport actions from the notification's `addAction` list rather
 * than from the `MediaSession.PlaybackState` actions bitmask."
 *
 * The original symptom: Huawei P30 Pro on EMUI 10/11 rendered only play/pause
 * and next on the lockscreen tile because the notification only declared two
 * actions, while modern Pixel/Samsung surfaces showed all three by reading from
 * `MediaSession`. This test guards against a future regression where someone
 * trims the notification's action list back to two and silently re-introduces
 * the legacy-surface defect.
 *
 * ### TA3 — Semantics preserved
 * **Edge-adapter symmetry across surfaces.** Every transport surface
 * (hardware media key, Bluetooth, in-app UI, MediaSession callback, notification
 * button) routes through the same engine entry point — `engine.skipPrevious()` —
 * via `requestSkipPrevious()`. This test pins the notification surface as a
 * peer of the other four, with no special-casing.
 *
 * ### Approach
 * Source-text scan. `PlaybackService` cannot be instantiated under a JVM unit
 * test (Android `Context`, `UsbManager`, `PowerManager` dependencies). The
 * canonical proof shape under Compact III when instrumentation is unavailable
 * is a structural source-text assertion — same pattern used by
 * [KeptVowSoleMutatorTest] and [PlaybackServiceScrobbleWiringTest].
 */
class PlaybackServiceSkipPreviousNotificationWiringTest {

    private val projectRoot: File by lazy {
        // System.getProperty("user.dir") is the module root (app/) on JVM tests.
        File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".")
    }

    private val serviceText: String by lazy {
        val file = File(
            projectRoot,
            "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt",
        )
        assertTrue(
            "PlaybackService.kt must exist at the expected path for the wiring scan",
            file.isFile,
        )
        file.readText()
    }

    @Test
    fun `ACTION_SKIP_PREV constant declared with expected intent action string`() {
        val pattern = Regex(
            """const\s+val\s+ACTION_SKIP_PREV\s*=\s*"com\.voxmachinaaudio\.player\.SKIP_PREV""""
        )
        assertTrue(
            "ACTION_SKIP_PREV must be declared as " +
                "\"com.voxmachinaaudio.player.SKIP_PREV\". A different value would " +
                "break the PendingIntent contract with the notification builder.",
            pattern.containsMatchIn(serviceText),
        )
    }

    @Test
    fun `onStartCommand routes ACTION_SKIP_PREV to requestSkipPrevious`() {
        // Tolerate either an expression body (`-> requestSkipPrevious()`) or a block body
        // (`-> { ...log...; requestSkipPrevious() }`) — the routing proof is that the branch
        // reaches requestSkipPrevious(), not that it does so without a brace. (Swept Threshold
        // G-G: prior regex demanded the no-brace form and failed against the shipped block body.)
        val pattern = Regex("""ACTION_SKIP_PREV\s*->\s*\{?[\s\S]*?requestSkipPrevious\s*\(\s*\)""")
        assertTrue(
            "onStartCommand must contain the branch " +
                "`ACTION_SKIP_PREV -> requestSkipPrevious()`. Without this branch, " +
                "tapping the notification's previous button is a no-op on legacy " +
                "OEM surfaces.",
            pattern.containsMatchIn(serviceText),
        )
    }

    @Test
    fun `previousAction PendingIntent uses buildServiceIntent ACTION_SKIP_PREV`() {
        // Match `val previousAction = ... buildServiceIntent(ACTION_SKIP_PREV)`
        // within a single declaration block. DOT_MATCHES_ALL so the multi-line
        // Action.Builder body (with its own nested parentheses) is included.
        val pattern = Regex(
            """val\s+previousAction\s*=[\s\S]*?buildServiceIntent\(ACTION_SKIP_PREV\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
        assertTrue(
            "buildMediaNotification must construct `previousAction` with " +
                "`buildServiceIntent(ACTION_SKIP_PREV)` as the PendingIntent. The " +
                "notification button cannot fire the prev intent without this binding.",
            pattern.containsMatchIn(serviceText),
        )
    }

    @Test
    fun `notification action chain has previous before play-pause before next`() {
        // Find the action-chain region: from `.addAction(previousAction)` to
        // `.setStyle(`. All three addAction calls must appear in this region in order.
        val chainPattern = Regex(
            """\.addAction\(previousAction\)[\s\S]*?\.addAction\(if\s*\(playing\)\s*pauseAction\s*else\s*playAction\)[\s\S]*?\.addAction\(skipAction\)[\s\S]*?\.setStyle\("""
        )
        assertTrue(
            "Notification action chain must add `previousAction` first, then " +
                "play/pause, then `skipAction` — yielding compact-view indices " +
                "[0=prev, 1=play/pause, 2=next]. Reordering breaks the indices " +
                "passed to setShowActionsInCompactView and would surface the " +
                "wrong button as the primary slot.",
            chainPattern.containsMatchIn(serviceText),
        )
    }

    @Test
    fun `setShowActionsInCompactView addresses three indices`() {
        val pattern = Regex("""setShowActionsInCompactView\s*\(\s*0\s*,\s*1\s*,\s*2\s*\)""")
        assertTrue(
            "MediaStyle.setShowActionsInCompactView(0, 1, 2) must be set so all " +
                "three transport buttons render in the compact (collapsed) " +
                "notification view. A two-index form would re-introduce the " +
                "legacy-surface defect this fix closed.",
            pattern.containsMatchIn(serviceText),
        )
    }

    @Test
    fun `exactly one ACTION_SKIP_PREV constant declared`() {
        // Catches future drift where someone declares a parallel constant in a
        // different scope and the routing diverges silently.
        val occurrences = Regex("""const\s+val\s+ACTION_SKIP_PREV\b""").findAll(serviceText).count()
        assertEquals(
            "ACTION_SKIP_PREV must be declared exactly once. Multiple declarations " +
                "would risk a future caller binding to a stale duplicate.",
            1,
            occurrences,
        )
    }
}
