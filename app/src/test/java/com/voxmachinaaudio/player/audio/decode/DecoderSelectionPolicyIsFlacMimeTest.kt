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

package com.voxmachinaaudio.player.audio.decode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [DecoderSelectionPolicy.isFlacMime] — extracted from
 * [DecoderSelectionPolicy.select]'s own inline check (Rite of the Sightless Decoder,
 * Gate 2) so [com.voxmachinaaudio.player.engine.workflow.shouldRouteNetworkStreamToFlac]
 * can consult the MIME-classification half without `select`'s bundled (and, in the JVM
 * test runner, always-false) native-availability consult.
 *
 * BD-I5 (local lane untouched): this extraction is a pure relocation of `select`'s own
 * `isFlacMime` local — the MIME set and comparison are byte-for-byte identical to the
 * pre-Gate-2 inline check, so `select`'s own observable behavior is unchanged.
 */
class DecoderSelectionPolicyIsFlacMimeTest {

    /**
     * TA1 (what tested): Calls `DecoderSelectionPolicy.isFlacMime("audio/flac")` and
     *   `isFlacMime("audio/x-flac")`; asserts both `true`.
     *
     * TA2 (user-observable): The registered FLAC MIME and its legacy `x-` alias are
     *   both recognized as FLAC for decoder-routing purposes — a user's FLAC library
     *   is classified consistently regardless of which MIME form the server or local
     *   MIME ladder surfaced.
     *
     * TA3 (semantics): Preserves BD-I5 — the exact MIME set [DecoderSelectionPolicy.select]
     *   already classified as FLAC before Gate 2's extraction.
     */
    @Test
    fun `recognizes both flac mime forms`() {
        assertTrue(DecoderSelectionPolicy.isFlacMime("audio/flac"))
        assertTrue(DecoderSelectionPolicy.isFlacMime("audio/x-flac"))
    }

    /**
     * TA1 (what tested): Calls `DecoderSelectionPolicy.isFlacMime("audio/mpeg")` and
     *   `isFlacMime("audio/ogg")`; asserts both `false`.
     *
     * TA2 (user-observable): Non-FLAC formats (including the Ogg container, which can
     *   lawfully carry FLAC but is not native-FLAC-framed) are never misclassified as
     *   FLAC — no wrongly-routed decoder attempt a user would experience as a failed
     *   or corrupted playback attempt.
     *
     * TA3 (semantics): Preserves BD-I6 (non-native-FLAC unchanged) at the classification
     *   layer this predicate feeds.
     */
    @Test
    fun `does not recognize non-flac mimes`() {
        assertFalse(DecoderSelectionPolicy.isFlacMime("audio/mpeg"))
        assertFalse(DecoderSelectionPolicy.isFlacMime("audio/ogg"))
    }
}
