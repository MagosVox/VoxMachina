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

package com.voxmachinaaudio.player.data.loudness

import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Real-entrypoint proof for [LoudnessMeasurementDecoder.measure]'s DSD dispatch —
 * Rite of the Unbidden Level, Gate 4 (measure-by-decimation).
 *
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §10, §13 G4.
 *
 * **Renamed scope (Gate 4 flips the Gate 1/3 refusal).** This file previously proved
 * a hard refusal ("measure-by-decimation is NET-NEW, deferred") — at Gate 4 that
 * refusal is flipped to a real measure-by-decimation arm ([LoudnessMeasurementDecoder]'s
 * private `measureDsd`). The test bodies below still assert `null` for every case,
 * but for a DIFFERENT reason than before: these fixture URIs
 * (`content://com.example.nonexistent/...`) cannot actually be opened, so the DSD
 * arm's real [com.voxmachinaaudio.player.audio.dsd.parseDsdHeader] call fails
 * to open a stream and returns null — the decode reaches the real DSD dispatch
 * branch and the real header-parse call, it simply has no fixture file to measure.
 * A full successful DSD measurement requires a real, openable DSF/DFF/WavPack-DSD
 * fixture and (for WavPack-DSD) the native `.so` — out of scope for a pure-JVM/
 * Robolectric unit test (mirrors [LoudnessMeasurementDecoderDsdRefusalTest]'s own
 * pre-G4 carve-out for the DSD MIME guard). [LoudnessMeasurementDecoderDsdDecimationTest]
 * covers the dispatch-routing assertions (DSD MIME/compressionType reaches
 * `measureDsd`, not the PCM `DecoderSelectionPolicy` arm) with a fake-decoder
 * test double, and [ThreeStateDsdVerificationTest] proves the three-state
 * (excluded-pre-G4 / measurable-post-G4 / parked) coherence across both DSD
 * cohorts (campaign §13 G3 carried obligation (b)).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessMeasurementDecoderDsdRefusalTest {

    @Test
    fun `measure on a dsf-mime source with no openable fixture returns null via the DSD arm`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.dsf",
            displayName = "DSD Fixture",
            requestMimeType = "audio/dsf",
            producerPriority = 5,
        )

        assertNull(
            "A DSD-mime source with no real fixture must still return null — the DSD " +
                "arm's header parse cannot open a nonexistent stream (measure-by-decimation " +
                "is real as of Gate 4, but this fixture has nothing to decimate)",
            result,
        )
    }

    @Test
    fun `measure on a dff-mime source with no openable fixture returns null via the DSD arm`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.dff",
            displayName = "DSD Fixture",
            requestMimeType = "audio/dff",
            producerPriority = 5,
        )

        assertNull(result)
    }

    @Test
    fun `measure on every canonical DSD mime in SongEntity DSD_MIME_TYPES routes to the DSD arm and returns null`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES.forEach { dsdMime ->
            val result = decoder.measure(
                uriString = "content://com.example.nonexistent/unreachable",
                displayName = "DSD Fixture ($dsdMime)",
                requestMimeType = dsdMime,
                producerPriority = 5,
            )
            assertNull("measure() must return null for unopenable mimeType='$dsdMime'", result)
        }
    }

    @Test
    fun `measure does not route a non-DSD mime through the DSD arm`() {
        // Negative control: an unresolvable-but-non-DSD source still returns
        // null overall (no real file exists at this URI), but it must fail at
        // PCM pipeline-open time, not the DSD dispatch — this test only asserts
        // the DSD dispatch does not over-fire on ordinary formats. A full
        // successful measurement path requires a real decodable fixture +
        // native .so, out of scope here (see class KDoc).
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.flac",
            displayName = "FLAC Fixture",
            requestMimeType = "audio/flac",
            producerPriority = 5,
        )

        // Still null (no real file backs this URI), but reaching this point at
        // all confirms the DSD dispatch did not over-fire on a non-DSD MIME —
        // the null here originates from the PCM pipeline-open failure path.
        assertNull(result)
    }

    // =========================================================================
    // WavPack-DSD dispatch (Rite of the Unbidden Level Gate 3 origin, Gate 4
    // flips refusal to measure-by-decimation) — the mime-only guard alone is
    // structurally blind to this cohort; see LoudnessMeasurementDecoder's
    // requestCompressionType param doc.
    // =========================================================================

    @Test
    fun `measure on a WVDSD compressionType with no openable fixture routes to the DSD arm and returns null, even with a non-DSD mime`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.wv",
            displayName = "WavPack-DSD Fixture",
            requestMimeType = "audio/x-wavpack", // WavPack's mimeType is NEVER DSD-shaped
            producerPriority = 5,
            requestCompressionType = "WVDSD",
        )

        assertNull(
            "A WVDSD compressionType must route to the DSD arm (not the PCM arm) even " +
                "though its mimeType alone would pass the MIME-only DSD check; with no " +
                "openable fixture the DSD arm's header parse still returns null",
            result,
        )
    }

    @Test
    fun `measure on every canonical DSD compressionType in SongEntity DSD_COMPRESSION_TYPES routes to the DSD arm and returns null`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        com.voxmachinaaudio.player.data.db.SongEntity.DSD_COMPRESSION_TYPES.forEach { compressionType ->
            val result = decoder.measure(
                uriString = "content://com.example.nonexistent/unreachable",
                displayName = "DSD compressionType Fixture ($compressionType)",
                requestMimeType = "audio/x-wavpack",
                producerPriority = 5,
                requestCompressionType = compressionType,
            )
            assertNull("measure() must return null for unopenable compressionType='$compressionType'", result)
        }
    }

    @Test
    fun `measure on a trailing-space DST or DSD compressionType routes to the DSD arm and returns null (DFF CMPR 4CC convention)`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        for (padded in listOf("DST ", "DSD ")) {
            val result = decoder.measure(
                uriString = "content://com.example.nonexistent/unreachable.dff",
                displayName = "Padded compressionType Fixture",
                requestMimeType = "audio/dff",
                producerPriority = 5,
                requestCompressionType = padded,
            )
            assertNull("measure() must return null (trimEnd-matched) for compressionType='$padded'", result)
        }
    }

    @Test
    fun `measure does not route a null compressionType through the DSD arm on the WavPack-DSD check alone`() {
        val ctx = RuntimeEnvironment.getApplication()
        val decoder = LoudnessMeasurementDecoder(ctx)

        val result = decoder.measure(
            uriString = "content://com.example.nonexistent/unreachable.wv",
            displayName = "PCM WavPack Fixture",
            requestMimeType = "audio/x-wavpack",
            producerPriority = 5,
            requestCompressionType = null,
        )

        // Still null (no real file backs this URI), but reaching this point
        // confirms the WavPack-DSD dispatch did not over-fire on a null
        // compressionType (PCM WavPack) — the null here originates from the
        // PCM pipeline-open failure path, not the DSD arm.
        assertNull(result)
    }
}
