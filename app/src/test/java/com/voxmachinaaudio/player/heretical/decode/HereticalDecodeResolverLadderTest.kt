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

// Wayward Rite gate V.7 [P0] coverage — ladder logic tests for HereticalDecodeResolver.
// MIME-parity extension: resolveMime rung ordering + mimeToCodecLabel("audio/x-flac") coverage.
// Rite of the Doubted Tongue G3-M: the decoded-DSD refusal arm of openWith.
// Zero engine.* or audio.* imports — Hard Seal.
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * JVM unit tests for the [HereticalDecodeResolver] fallback ladder.
 *
 * Coverage target: the sovereign→fallback ladder logic in [HereticalDecodeResolver.openWith].
 * This is the [P0] gap surfaced at Gate V.7 close-Veritas — the path that matters most for
 * fidelity truth is the one that confesses a fallback occurred; that confession MUST be tested.
 *
 * Strategy: drive [openWith] with injected fake lambdas.  All three rungs (probe, sovereign,
 * fallback) are replaced by in-test closures so no MediaCodec, MediaExtractor, libFLAC, or
 * FFmpeg is touched.  The injected lambdas ignore the [Context], but [openWith] itself calls
 * `Uri.parse` / `Log` before the rungs run, so a real application [Context] (and Robolectric's
 * Android shadows) are supplied via [RobolectricTestRunner] rather than a null cast.
 *
 * Test cases:
 * 1. Sovereign succeeds (libFLAC) → result non-null, source identity, labels correct.
 * 1b. Sovereign succeeds (FFmpeg) → decoderLabel == "FFmpeg".
 * 2. Sovereign fails → fallback succeeds → "(fallback)" marker mandatory — the [P0] path.
 * 3. Both rungs fail → result is null.
 * 4. Blank MIME from probe → sovereign lambda is NOT invoked, fallback is attempted.
 * 5. (Rite of the Doubted Tongue G3-M) A sovereign source reporting a DSD codec is refused
 *    with the heretical marker, the source is closed and the MediaCodec fallback never runs.
 * 6. A sovereign source reporting a non-DSD codec is returned unchanged.
 * 7. A sovereign source reporting no codec name (the libFLAC source) is returned unchanged.
 *
 * Further sections pin the `resolveMime` rung ordering and `mimeToCodecLabel("audio/x-flac")`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric 4.13 caps at SDK 34; the app targets 36. Pin to the supported max.
class HereticalDecodeResolverLadderTest {

    // Real application Context from Robolectric. The injected rung lambdas ignore it; it
    // exists only so openWith's pre-rung `Uri.parse` / `Log` calls run against Android shadows
    // rather than throwing (a non-null Context is required by the signature).
    private val roboContext: Context = RuntimeEnvironment.getApplication()

    private val TEST_URI = "content://com.example.test/audio/1"

    // ── Fake SeekablePcmSource ────────────────────────────────────────────────────────────

    /**
     * Minimal [SeekablePcmSource] stub.  Only [sampleRateHz], [channelCount],
     * [sourceBitDepth], [isExhausted], [readInterleaved], [seekTo], and [close] are
     * required by the interface chain; all are no-op / safe-default.
     */
    private class FakeSeekableSource(
        override val sampleRateHz: Int = 48_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
    ) : SeekablePcmSource {
        var closed = false
            private set

        override val isExhausted: Boolean get() = false

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0

        override fun seekTo(framePosition: Long) = Unit

        override fun close() {
            closed = true
        }
    }

    // ── Test 1a: sovereign succeeds — libFLAC ─────────────────────────────────────────────

    @Test
    fun `sovereign libFLAC succeeds - result fields are correct`() {
        val fakeSource = FakeSeekableSource()

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/flac" to 1234L },
            sovereign = { _, _, _ -> fakeSource to "libFLAC" },
            fallback = { _, _ -> error("fallback must NOT be reached when sovereign succeeds") },
        )

        assertNotNull("result must be non-null when sovereign succeeds", result)
        assertSame("source identity — same instance returned by sovereign", fakeSource, result!!.source)
        assertEquals("decoderLabel must be the sovereign's returned label", "libFLAC", result.decoderLabel)
        assertEquals("sourceCodecLabel derived from probed MIME audio/flac → FLAC", "FLAC", result.sourceCodecLabel)
        assertEquals("probedDurationMs carries the probe result", 1234L, result.probedDurationMs)
    }

    // ── Test 1b: sovereign succeeds — FFmpeg ──────────────────────────────────────────────

    @Test
    fun `sovereign FFmpeg succeeds - decoderLabel is FFmpeg`() {
        val fakeSource = FakeSeekableSource()

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/mpeg" to 9000L },
            sovereign = { _, _, _ -> fakeSource to "FFmpeg" },
            fallback = { _, _ -> error("fallback must NOT be reached when sovereign succeeds") },
        )

        assertNotNull("result must be non-null when sovereign succeeds", result)
        assertEquals("decoderLabel is FFmpeg when sovereign says so", "FFmpeg", result!!.decoderLabel)
        assertEquals("sourceCodecLabel derived from probed MIME audio/mpeg → MP3", "MP3", result.sourceCodecLabel)
        assertEquals("probedDurationMs carries the probe result", 9000L, result.probedDurationMs)
    }

    // ── Test 2: sovereign fails → fallback — the [P0] critical path ───────────────────────
    //
    // This is the test the close-Veritas flagged as missing.  The "(fallback)" marker on
    // decoderLabel is mandatory fidelity-truth doctrine — the Pipeline Card must confess
    // when the engine's own decoder was not used.  Assert its presence explicitly.

    @Test
    fun `sovereign fails then fallback succeeds - fallback marker is present - P0 safety net`() {
        val fakeFallbackSource = FakeSeekableSource()

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/mp4a-latm" to 5678L },
            sovereign = { _, _, _ -> null }, // sovereign fails
            fallback = { _, _ -> Triple(fakeFallbackSource, "AAC", 5678L) },
        )

        assertNotNull("result must be non-null when fallback succeeds", result)
        assertSame("source identity — same instance returned by fallback", fakeFallbackSource, result!!.source)
        // The "(fallback)" marker is the key invariant: fidelity-truth doctrine §fallback.
        assertTrue(
            "decoderLabel must contain '(fallback)' marker — doctrine §fallback confession",
            result.decoderLabel.contains("(fallback)"),
        )
        assertEquals(
            "decoderLabel must be the canonical MediaCodec · <FMT> (fallback) form",
            "MediaCodec · AAC (fallback)",
            result.decoderLabel,
        )
        assertEquals("sourceCodecLabel sourced from fallback triple", "AAC", result.sourceCodecLabel)
        assertEquals("probedDurationMs sourced from fallback triple", 5678L, result.probedDurationMs)
    }

    // ── Test 3: both rungs fail → null ───────────────────────────────────────────────────

    @Test
    fun `sovereign and fallback both fail - result is null`() {
        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/flac" to 1000L },
            sovereign = { _, _, _ -> null },
            fallback = { _, _ -> null },
        )

        assertNull("result must be null when all decode paths are exhausted", result)
    }

    // ── resolveMime rung ordering (JVM-pure via Robolectric — Uri.parse available) ──────

    // Rung 1 wins over all lower rungs — key regression: audio/raw from extractor must NOT
    // override the forge-witnessed audio/flac.
    @Test
    fun `resolveMime rung1 wins over all other rungs`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = "audio/flac",
            uriString = "content://com.example/audio/track.flac",
            contentResolverMime = null,
            extractorMime = "audio/raw",
        )
        assertEquals("rung 1 forge-witnessed MIME must beat extractor audio/raw", "audio/flac", result)
    }

    // The canonical regression from the brief: FLAC file whose extractor reports audio/raw.
    @Test
    fun `resolveMime regression - flac requestMimeType beats audio-raw extractorMime`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = "audio/flac",
            uriString = "content://x",
            contentResolverMime = null,
            extractorMime = "audio/raw",
        )
        assertEquals("audio/flac", result)
    }

    // Rung 2 when rung 1 is null.
    @Test
    fun `resolveMime rung2 ContentResolver wins when rung1 is null`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = null,
            uriString = "content://com.example/audio/track.mp3",
            contentResolverMime = "audio/mpeg",
            extractorMime = "audio/raw",
        )
        assertEquals("rung 2 ContentResolver MIME must be used when rung 1 is null", "audio/mpeg", result)
    }

    // Rung 3 extension when rungs 1 and 2 are null — .flac extension maps to audio/flac.
    @Test
    fun `resolveMime rung3 extension wins when rungs 1 and 2 are null`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = null,
            uriString = "content://com.example/audio/track.flac",
            contentResolverMime = null,
            extractorMime = null,
        )
        assertEquals("rung 3 .flac extension must resolve to audio/flac", "audio/flac", result)
    }

    // Rung 4 extractor when rungs 1-3 are null/non-matching.
    @Test
    fun `resolveMime rung4 extractor wins when rungs 1-3 are null`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = null,
            uriString = "content://com.example/audio/track.m4a",
            contentResolverMime = null,
            extractorMime = "audio/mp4a-latm",
        )
        assertEquals("rung 4 extractor MIME used when rungs 1-3 are null", "audio/mp4a-latm", result)
    }

    // All rungs null/blank → null.
    @Test
    fun `resolveMime returns null when all rungs are null`() {
        val result = HereticalDecodeResolver.resolveMime(
            requestMimeType = null,
            uriString = "content://com.example/audio/track.xyz",
            contentResolverMime = null,
            extractorMime = null,
        )
        assertNull("null expected when all MIME rungs are blank", result)
    }

    // ── mimeToCodecLabel: audio/x-flac coverage ─────────────────────────────────────────

    @Test
    fun `mimeToCodecLabel audio-x-flac maps to FLAC`() {
        assertEquals("FLAC", HereticalDecodeResolver.mimeToCodecLabel("audio/x-flac"))
    }

    // ── Test 4: blank MIME → sovereign is skipped, fallback is attempted ─────────────────
    //
    // Documented blank-MIME behaviour: when the probe returns a blank MIME the sovereign rung
    // is bypassed entirely (the ladder's `if (mime.isNotBlank())` guard).  Verify with a
    // counter that the sovereign lambda is genuinely not invoked.

    @Test
    fun `blank MIME from probe skips sovereign - fallback is attempted directly`() {
        val fakeFallbackSource = FakeSeekableSource()
        var sovereignInvoked = false

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "" to -1L }, // blank MIME
            sovereign = { _, _, _ ->
                sovereignInvoked = true
                error("sovereign must NOT be invoked when MIME is blank")
            },
            fallback = { _, _ -> Triple(fakeFallbackSource, "PCM", 4321L) },
        )

        assertTrue("sovereign lambda must not be invoked when MIME is blank", !sovereignInvoked)
        assertNotNull("fallback is still attempted even when MIME is blank", result)
        assertSame("source identity from fallback", fakeFallbackSource, result!!.source)
        assertTrue(
            "decoderLabel carries the (fallback) marker even on blank-MIME path",
            result.decoderLabel.contains("(fallback)"),
        )
        assertEquals(
            "sourceCodecLabel sourced from fallback triple",
            "PCM",
            result.sourceCodecLabel,
        )
        assertEquals("probedDurationMs sourced from fallback triple", 4321L, result.probedDurationMs)
    }

    // ── Rite of the Doubted Tongue, G3-M - Site C: a decoder-reported DSD is refused ──────

    /**
     * TA1 (what tested): Drives the ladder with a sovereign rung that yields a fake source and
     *   a codec reader reporting `dsd_lsbf_planar`; asserts the ladder throws the heretical
     *   decoded-DSD marker naming that codec, that the injected MediaCodec fallback rung was
     *   never invoked (counter stays zero), and that the sovereign source was closed.
     *
     * TA2 (user-observable): With processing active, a track that only the decoder reveals to be
     *   DSD is refused with the DSD explanation rather than being quietly handed to the phone's
     *   own decoder and played as converted PCM under a different format name.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (a DSD decode is a conversion in fact),
     *   Rite of the Doubted Tongue INV-DT-7 (a decoder-reported DSD codec is refused loud, with
     *   no fall-through) and ruling F-G3-1.
     */
    @Test
    fun `sovereign source reporting a DSD codec is refused and the MediaCodec fallback never runs`() {
        val fakeSource = FakeSeekableSource()
        var fallbackInvocations = 0

        val thrown = try {
            HereticalDecodeResolver.openWith(
                context = roboContext,
                uriString = TEST_URI,
                probe = { _, _ -> "audio/x-dsf" to 1000L },
                sovereign = { _, _, _ -> fakeSource to "FFmpeg" },
                fallback = { _, _ ->
                    fallbackInvocations++
                    Triple(FakeSeekableSource(), "PCM", 1000L)
                },
                codecNameOf = { "dsd_lsbf_planar" },
            )
            null
        } catch (e: HereticalDecodedDsdRefusedException) {
            e
        }

        assertNotNull("a DSD-reporting decode must be refused, not returned", thrown)
        assertEquals("dsd_lsbf_planar", thrown!!.codecName)
        assertEquals("the MediaCodec fallback must never run for a decoder-reported DSD", 0, fallbackInvocations)
        assertTrue("the refused sovereign source must be closed", fakeSource.closed)
    }

    /**
     * TA1 (what tested): Drives the ladder with a codec reader reporting `flac`; asserts the
     *   sovereign result is returned unchanged (same source instance, FFmpeg label), the source is
     *   not closed, and the fallback rung is not invoked.
     *
     * TA2 (user-observable): An ordinary lossless or lossy file still plays through the Engine's
     *   own decoder exactly as before; the new refusal does not touch tracks that are not DSD.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 precision (the refusal is
     *   keyed on the DSD codec names alone) and the sovereign-first ladder order.
     */
    @Test
    fun `sovereign source reporting a non-DSD codec is returned unchanged`() {
        val fakeSource = FakeSeekableSource()

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/flac" to 1234L },
            sovereign = { _, _, _ -> fakeSource to "FFmpeg" },
            fallback = { _, _ -> error("fallback must NOT be reached when sovereign succeeds") },
            codecNameOf = { "flac" },
        )

        assertNotNull("a non-DSD decode must be returned", result)
        assertSame("same source instance", fakeSource, result!!.source)
        assertEquals("FFmpeg", result.decoderLabel)
        assertTrue("a passing source must not be closed", !fakeSource.closed)
    }

    /**
     * TA1 (what tested): Drives the ladder with a codec reader returning null (a source that is
     *   not the FFmpeg decoder); asserts the sovereign result is returned unchanged and not closed.
     *
     * TA2 (user-observable): A track served by the Engine's FLAC decoder, which reports no codec
     *   name, plays as before; the DSD refusal never blocks it.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 (null or blank is not DSD,
     *   as in the production predicate) and the sovereign-first ladder order.
     */
    @Test
    fun `sovereign source with no codec name is returned unchanged`() {
        val fakeSource = FakeSeekableSource()

        val result = HereticalDecodeResolver.openWith(
            context = roboContext,
            uriString = TEST_URI,
            probe = { _, _ -> "audio/flac" to 1234L },
            sovereign = { _, _, _ -> fakeSource to "libFLAC" },
            fallback = { _, _ -> error("fallback must NOT be reached when sovereign succeeds") },
            codecNameOf = { null },
        )

        assertNotNull("a source without a codec name must be returned", result)
        assertSame("same source instance", fakeSource, result!!.source)
        assertTrue("a passing source must not be closed", !fakeSource.closed)
    }
}
