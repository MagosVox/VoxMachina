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

package com.voxmachinaaudio.player.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * JVM parametrized tests for [formatLabel] — Rite of the True Sigil Gate 1.
 *
 * **TA1 (what is tested):** pure MIME-type → human-readable label mapping. Every
 * arm of the `when` expression returns its declared label string; the `else`
 * branch produces the documented uppercase-after-slash fallback.
 *
 * **TA2 (what user-observable behavior is protected):** the Library Format
 * filter chip renders human-readable labels for every niche format the engine
 * admits — WavPack, APE, WSD, AIFF, DSD family — instead of leaking raw MIME
 * suffixes like "X-WAVPACK" or "OCTET-STREAM". Genuinely-novel MIMEs continue
 * to render *something* via the `else` branch rather than crashing.
 *
 * **TA3 (what semantics are preserved):** the explicit-arm pattern is the
 * doctrinal shape of `formatLabel` — every label change requires an explicit
 * arm addition; the `else` is a last-resort fallback, not a load-bearing
 * formatter. `internal` visibility keeps the helper module-scoped; engine code
 * routes through `SourceMetadataFactory.codecNameFromMime` for diagnostic
 * surfaces (intentional twin-table separation).
 */
@RunWith(Parameterized::class)
class UiFormattersFormatLabelTest(
    private val mimeType: String,
    private val expectedLabel: String,
) {

    @Test
    fun formatLabel_returns_expected_display_label() {
        assertEquals(expectedLabel, formatLabel(mimeType))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} -> {1}")
        fun data(): Collection<Array<Any>> = listOf(
            // New arms (Rite of the True Sigil)
            arrayOf("audio/x-wavpack", "WavPack"),
            arrayOf("audio/wavpack", "WavPack"),
            arrayOf("audio/x-ape", "APE"),
            arrayOf("audio/ape", "APE"),
            arrayOf("audio/x-wsd", "WSD"),
            arrayOf("audio/wsd", "WSD"),

            // Rite of the Kept Witness — G1, ruling F7 ("Rename both").
            arrayOf("audio/x-ms-wma", "WMA"),
            arrayOf("audio/x-matroska", "MKA"),
            arrayOf("Audio/X-MS-WMA", "WMA"),

            // Pre-existing arms — regression anchors guarding the rev5 fold
            // from LibraryScreen.kt into UiFormatters.kt (I8 behavior-preserving
            // relocation invariant).
            arrayOf("audio/flac", "FLAC"),
            arrayOf("audio/alac", "ALAC"),
            arrayOf("audio/x-alac", "ALAC"),
            arrayOf("audio/mpeg", "MP3"),
            arrayOf("audio/aac", "AAC"),
            arrayOf("audio/mp4", "AAC"),
            arrayOf("audio/mp4a-latm", "AAC"),
            arrayOf("audio/ogg", "OGG"),
            arrayOf("audio/vorbis", "OGG"),
            arrayOf("audio/opus", "OPUS"),
            arrayOf("audio/wav", "WAV"),
            arrayOf("audio/x-wav", "WAV"),
            arrayOf("audio/aiff", "AIFF"),
            arrayOf("audio/x-aiff", "AIFF"),

            // DSD family — Charter B3 single-MIME doctrine (Triune Witness ring 5).
            // Representative pair anchors the eight-arm collapse.
            arrayOf("audio/x-dsd", "DSD"),
            arrayOf("audio/dsd", "DSD"),
            arrayOf("audio/dsf", "DSD"),
            arrayOf("audio/x-dsf", "DSD"),
            arrayOf("application/dsf", "DSD"),
            arrayOf("audio/dff", "DSD"),
            arrayOf("audio/x-dff", "DSD"),
            arrayOf("application/dff", "DSD"),

            // `else` branch — genuinely-novel MIMEs render the
            // uppercase-after-slash fallback. The sentinel class
            // ({blank, application/octet-stream, MIME wildcard}) is filtered
            // upstream at MediaAnnalist's storage layer (Rite of the True
            // Sigil) so it should never reach `formatLabel` for stored rows
            // — Errant E4 rev6→rev7 closure struck the octet-stream test
            // case to avoid locking in a defect contract for an unreachable
            // input.
            arrayOf("application/x-unknown", "X-UNKNOWN"),
            arrayOf("audio/some-future-codec", "SOME-FUTURE-CODEC"),
            arrayOf("application/x-foo-not-audio", "X-FOO-NOT-AUDIO"),

            // Case-variant MIME casing (Rite of the Cloven Shelf — Gate 1 Veritas close
            // P1 fixup): formatLabel now normalizes before matching, so ingest casing
            // noise resolves to the declared label instead of falling through to the
            // generic `else` fallback (e.g. "MPEG" instead of "MP3").
            arrayOf("Audio/MPEG", "MP3"),
            arrayOf("AUDIO/FLAC", "FLAC"),
        )
    }
}
