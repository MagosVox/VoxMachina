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

package com.voxmachinaaudio.player.engine.workflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [shouldRouteNetworkStreamToFlac] — the Rite of the Sightless Decoder
 * Gate 2 seekability pre-gate.
 *
 * **Why a package-level pure function instead of exercising
 * [AndroidPlaybackSourceResolver.openNetworkPipeline] directly:** that method's Step 6
 * requires either native bridge to be loaded (see
 * [AndroidPlaybackSourceResolverRangeWitnessSinkTest]'s own KDoc for the identical
 * constraint pre-Gate-2), so it cannot be exercised end-to-end in the JVM test runner.
 * [shouldRouteNetworkStreamToFlac] takes native availability as an INJECTED parameter
 * specifically so the routing DECISION can be pinned in isolation — see that function's
 * own "Verify-point note" for why it consults [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy.isFlacMime]
 * rather than `.select(...)` (the latter bundles a non-injectable native consult that
 * would make the injected parameter dead in-process).
 */
class ShouldRouteNetworkStreamToFlacTest {

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/flac", flacNativeAvailable = true,
     *   contentLength = 12345L)`; asserts `true`.
     *
     * TA2 (user-observable): A network FLAC track from a server that declares a
     *   `Content-Length`, on a device where the native libFLAC library loaded, is
     *   routed through the SAME decoder the local-file lane uses — decoder consistency,
     *   this rite's whole reason for being.
     *
     * TA3 (semantics): Preserves §3 Gate 2's seekability pre-gate — "route to libFLAC
     *   iff all hold: FLAC MIME, native available, contentLength > 0."
     */
    @Test
    fun `flac mime with native available and known content-length routes to flac`() {
        assertTrue(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/flac",
                flacNativeAvailable = true,
                contentLength = 12_345L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/x-flac", flacNativeAvailable = true,
     *   contentLength = 1L)`; asserts `true`.
     *
     * TA2 (user-observable): A server that emits the legacy `audio/x-flac` alias (real
     *   DLNA/UPnP servers routinely do — see [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]'s
     *   own alias-canonicalization KDoc) is routed to the native decoder exactly as the
     *   registered `audio/flac` form is — no server-quirk-dependent inconsistency in
     *   which decoder a user's FLAC library plays through.
     *
     * TA3 (semantics): Preserves [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy.isFlacMime]'s
     *   legacy-alias coverage, reused unchanged by this predicate (Gate 2 does not
     *   fork FLAC-MIME classification).
     */
    @Test
    fun `legacy x-flac alias also routes to flac`() {
        assertTrue(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/x-flac",
                flacNativeAvailable = true,
                contentLength = 1L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/flac", flacNativeAvailable = false,
     *   contentLength = 12345L)`; asserts `false`.
     *
     * TA2 (user-observable): On a device/APK variant where the native libFLAC library
     *   failed to load, a network FLAC track still plays — it falls to the ffmpeg
     *   decoder (BD-I4) rather than the app refusing playback or crashing.
     *
     * TA3 (semantics): Preserves BD-I4 (libFLAC-first, ffmpeg-fallback) — "playback is
     *   never lost to this rite."
     */
    @Test
    fun `flac mime with native unavailable does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/flac",
                flacNativeAvailable = false,
                contentLength = 12_345L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/flac", flacNativeAvailable = true,
     *   contentLength = -1L)` (the [com.voxmachinaaudio.player.network.stream.NetworkInputStream.contentLength]
     *   unknown-length sentinel — chunked transfer, no `Content-Length` header); asserts
     *   `false`.
     *
     * TA2 (user-observable): A FLAC track served by a server that uses chunked transfer
     *   encoding (no declared length) still plays AND still seeks correctly — it falls
     *   to ffmpeg's own unknown-size seek handling instead of a silently un-seekable
     *   libFLAC session where the user's seek-bar drags would appear to do nothing.
     *
     * TA3 (semantics): Preserves §6 residual "Chunked / no-Content-Length servers":
     *   libFLAC's `seek_absolute` hard-requires `LENGTH_STATUS_OK`; a `-1L` content
     *   length is routed away from libFLAC pre-emptively, before any bytes are consumed
     *   by a doomed-to-refuse-seeks libFLAC init.
     */
    @Test
    fun `flac mime with unknown content-length does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/flac",
                flacNativeAvailable = true,
                contentLength = -1L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/flac", flacNativeAvailable = true,
     *   contentLength = 0L)`; asserts `false`.
     *
     * TA2 (user-observable): A pathological zero-length response never routes to the
     *   native decoder — matches the "known, positive value" contract, no divide-by-
     *   zero or degenerate-seek surface reaching a user's device.
     *
     * TA3 (semantics): Preserves the `contentLength > 0` (strictly positive, not merely
     *   non-negative) clause of §3 Gate 2's seekability pre-gate.
     */
    @Test
    fun `flac mime with zero content-length does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/flac",
                flacNativeAvailable = true,
                contentLength = 0L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/mpeg", flacNativeAvailable = true,
     *   contentLength = 12345L)`; asserts `false`.
     *
     * TA2 (user-observable): A non-FLAC network track (MP3 in this case) is never
     *   handed to the FLAC-only native decoder — every other format continues through
     *   ffmpeg exactly as before this rite (BD-I6).
     *
     * TA3 (semantics): Preserves BD-I6 (non-native-FLAC unchanged).
     */
    @Test
    fun `non-flac mime does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/mpeg",
                flacNativeAvailable = true,
                contentLength = 12_345L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac("audio/ogg", flacNativeAvailable = true,
     *   contentLength = 12345L)`; asserts `false`.
     *
     * TA2 (user-observable): Ogg-encapsulated FLAC (`audio/ogg` container MIME) keeps
     *   playing through ffmpeg exactly as before — this rite does not wire
     *   `init_ogg_stream`, so an Ogg-FLAC track routed to the native decoder would fail
     *   to open; excluding it here means the user never sees that failure.
     *
     * TA3 (semantics): Preserves §6 residual "Ogg-FLAC over the network → ffmpeg" and
     *   BD-I6 — `audio/ogg` is not in [com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy.isFlacMime]'s
     *   MIME set (native-FLAC framing only, not Ogg container framing).
     */
    @Test
    fun `ogg container mime does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = "audio/ogg",
                flacNativeAvailable = true,
                contentLength = 12_345L,
            )
        )
    }

    /**
     * TA1 (what tested): Calls `shouldRouteNetworkStreamToFlac(null, flacNativeAvailable = true,
     *   contentLength = 12345L)`; asserts `false`.
     *
     * TA2 (user-observable): A track whose server supplied neither a catalog-advertised
     *   MIME nor an observed `Content-Type` header still plays — it falls to ffmpeg's
     *   own format-agnostic probe rather than the app refusing to route it anywhere.
     *
     * TA3 (semantics): Preserves "absence of evidence is not evidence of FLAC" —
     *   mirrors the house's [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
     *   null-vs-empty-string doctrine (null MIME never manufactures a FLAC classification).
     */
    @Test
    fun `null routing mime does not route to flac`() {
        assertFalse(
            shouldRouteNetworkStreamToFlac(
                routingMimeType = null,
                flacNativeAvailable = true,
                contentLength = 12_345L,
            )
        )
    }
}
