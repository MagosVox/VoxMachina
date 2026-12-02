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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Validates [PlaybackViewModel.StaticDiagnostics] equality semantics introduced by the
 * SNC stability fix (id=0L track-keying collision on network-track transitions).
 *
 * Root cause: two consecutive network tracks in the same FLAC album produce structurally
 * equal [source] and [render] fields (same codec/rate/bitDepth). Without a track identity
 * anchor, `distinctUntilChanged()` would suppress the second emission — the pipeline card
 * would receive stale/null source data and hide (via `if (source == null) return`).
 *
 * The fix adds [PlaybackViewModel.StaticDiagnostics.trackUri] populated from
 * `PlaybackDiagnostics.queue?.currentTrack?.uriString`. When [trackUri] differs,
 * `distinctUntilChanged` emits even if all other fields are identical.
 *
 * These tests are pure data-class equality checks — no coroutines, no Android SDK.
 */
class StaticDiagnosticsDistinctTest {

    // -------------------------------------------------------------------------
    // Baseline equality — identical instances with no trackUri
    // -------------------------------------------------------------------------

    @Test
    fun `two StaticDiagnostics with all-null fields are equal`() {
        val a = PlaybackViewModel.StaticDiagnostics()
        val b = PlaybackViewModel.StaticDiagnostics()

        assertEquals("Default instances must be equal", a, b)
    }

    // -------------------------------------------------------------------------
    // trackUri as the differentiating field
    // -------------------------------------------------------------------------

    @Test
    fun `StaticDiagnostics with different trackUri are not equal`() {
        val a = PlaybackViewModel.StaticDiagnostics(
            source = null,
            render = null,
            trackUri = "http://nas/album/01.flac",
        )
        val b = PlaybackViewModel.StaticDiagnostics(
            source = null,
            render = null,
            trackUri = "http://nas/album/02.flac",
        )

        assertNotEquals(
            "StaticDiagnostics with different trackUri must not be equal — " +
                "distinctUntilChanged must emit for the second track",
            a,
            b,
        )
    }

    @Test
    fun `StaticDiagnostics with identical trackUri are equal when all other fields match`() {
        val a = PlaybackViewModel.StaticDiagnostics(
            source = null,
            render = null,
            trackUri = "http://nas/album/01.flac",
        )
        val b = PlaybackViewModel.StaticDiagnostics(
            source = null,
            render = null,
            trackUri = "http://nas/album/01.flac",
        )

        assertEquals(
            "Same trackUri + same source/render must be equal " +
                "(mid-session diagnostic update for the same track must not re-emit needlessly)",
            a,
            b,
        )
    }

    // -------------------------------------------------------------------------
    // Primary defect scenario: same-format album, two consecutive network tracks
    // -------------------------------------------------------------------------

    @Test
    fun `two consecutive same-format tracks produce non-equal StaticDiagnostics via trackUri`() {
        // Simulates: FLAC 44.1 kHz/24-bit track 1 → track 2. source and render would be
        // structurally equal (same codec/rate/bitDepth). Without trackUri, distinctUntilChanged
        // suppresses the second emission. With trackUri, equality is broken.
        val track1Diag = PlaybackViewModel.StaticDiagnostics(
            source = null, // null simulates identical-source scenario cleanly
            render = null,
            trackUri = "http://nas/album/01-dawn.flac",
        )
        val track2Diag = PlaybackViewModel.StaticDiagnostics(
            source = null,
            render = null,
            trackUri = "http://nas/album/02-noon.flac",
        )

        assertNotEquals(
            "Two same-format tracks must produce non-equal StaticDiagnostics " +
                "so the pipeline card source refreshes on every track transition",
            track1Diag,
            track2Diag,
        )
    }

    @Test
    fun `null trackUri StaticDiagnostics equal each other pre-session`() {
        // Before the first queue snapshot arrives, trackUri is null for both emissions.
        // These must be equal so we don't spam the subscriber before any session opens.
        val preSess1 = PlaybackViewModel.StaticDiagnostics(trackUri = null)
        val preSess2 = PlaybackViewModel.StaticDiagnostics(trackUri = null)

        assertEquals("Two null-trackUri instances must be equal (pre-session window)", preSess1, preSess2)
    }

    @Test
    fun `trackUri null to non-null transition is detected as inequality`() {
        // First emission after session open: trackUri transitions from null → uri.
        val preSess = PlaybackViewModel.StaticDiagnostics(trackUri = null)
        val firstTrack = PlaybackViewModel.StaticDiagnostics(trackUri = "http://nas/track1.flac")

        assertNotEquals(
            "null → non-null trackUri transition must produce non-equal StaticDiagnostics",
            preSess,
            firstTrack,
        )
    }
}
