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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.SampleEncoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Rite of the Sightless Decoder, Gate 2 §11.1 — prewarm-label-truth test.
 *
 * Pins [SessionCreationDispatcher.selectPrewarmIntegerMeta] — the P0-mislabel-cure
 * label-selection decision extracted from
 * [SessionCreationDispatcher.tryBuildIntegerSessionFromPrewarm] specifically so this
 * DECISION is unit-testable without the genuinely-infeasible full
 * `SessionFactory.createIntegerSession` hardware/native assembly the enclosing
 * function requires (matching this class's own pre-existing JVM-testability
 * precedent — see [SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest]'s
 * "Documented carry" section for the same constraint on a sibling arm).
 *
 * The function is pure (reads no instance fields), so a bare `Unsafe`-allocated
 * [SessionCreationDispatcher] — never constructed via its full constructor — is a
 * safe, honest receiver.
 */
class SessionCreationDispatcherPrewarmIntegerLabelTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun bareDispatcher(): SessionCreationDispatcher =
        unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher

    private val selectPrewarmIntegerMetaMethod: Method by lazy {
        SessionCreationDispatcher::class.java.getDeclaredMethod(
            "selectPrewarmIntegerMeta",
            DecoderPath::class.java,
            SourceMetadata::class.java,
            SourceFormat::class.java,
            java.lang.Long::class.java,
        ).also { it.isAccessible = true }
    }

    private fun invoke(
        effectiveDecoderPath: DecoderPath?,
        existingMeta: SourceMetadata?,
        fmt: SourceFormat,
        fileDurationMs: Long?,
    ): SourceMetadata =
        selectPrewarmIntegerMetaMethod.invoke(
            bareDispatcher(), effectiveDecoderPath, existingMeta, fmt, fileDurationMs,
        ) as SourceMetadata

    private fun fmt() = SourceFormat(sampleRateHz = 96_000, channelCount = 2, sourceBitDepth = 24, description = "track")

    private fun ffmpegExistingMeta() = SourceMetadata(
        codec = "ALAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 96_000,
        bitDepth = 24,
        channelCount = 2,
        durationMs = null,
        decoderPath = DecoderPath.SOFTWARE_FFMPEG,
        bitrateKbps = null,
        replayGain = ReplayGainTags(trackGainDb = -3f, albumGainDb = null, trackPeakLinear = null, albumPeakLinear = null),
    )

    private fun flacExistingMeta() = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 96_000,
        bitDepth = 24,
        channelCount = 2,
        durationMs = null,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
    )

    /**
     * TA1 (what tested): [DecoderPath.SOFTWARE_FLAC] as `effectiveDecoderPath` (the
     *   value `prewarmIntegerDecoderPath()` supplies when the HTTP prewarm branch
     *   actually built [com.voxmachinaaudio.player.audio.source.network.HttpFlacIntegerStreamSource])
     *   labels via `SourceMetadataFactory.forFlac` regardless of `existingMeta`'s OWN
     *   `decoderPath` (here deliberately SOFTWARE_FFMPEG, simulating the float probe
     *   having landed the ffmpeg arm while the integer prewarm independently landed
     *   libFLAC — the exact divergence the campaign doc's P0 describes).
     * TA2 (user-observable): the Pipeline Card decoder attestation reads "libFLAC"
     *   only when libFLAC actually produced the bytes on the DAC.
     * TA3 (semantics): `existingMeta.decoderPath` is NEVER consulted when
     *   `effectiveDecoderPath` is non-null — pinning the cure's core invariant.
     */
    @Test
    fun `libFLAC effectiveDecoderPath labels forFlac even when existingMeta disagrees`() {
        val meta = invoke(DecoderPath.SOFTWARE_FLAC, ffmpegExistingMeta(), fmt(), 5_000L)

        assertEquals("FLAC", meta.codec)
        assertEquals(DecoderPath.SOFTWARE_FLAC, meta.decoderPath)
        assertEquals(96_000, meta.sampleRateHz)
        assertEquals(24, meta.bitDepth)
        assertEquals(5_000L, meta.durationMs)
        // forFlac carries existingMeta?.replayGain through — the RG scalar is
        // decoder-independent (Vorbis-comment/tag truth, not codec truth).
        assertEquals(ffmpegExistingMeta().replayGain, meta.replayGain)
    }

    /**
     * TA1 (what tested): [DecoderPath.SOFTWARE_FFMPEG] as `effectiveDecoderPath`
     *   labels via `SourceMetadataFactory.forFfmpeg`, carrying `existingMeta.codec`/
     *   `codecClass` (ffmpeg's own codec-name mapping needs the probe's family, unlike
     *   the FLAC arm which hardcodes "FLAC").
     * TA2 (user-observable): the Pipeline Card decoder attestation reads "ffmpeg"
     *   (via its mapped codec name) when ffmpeg actually produced the bytes — the
     *   fallback arm of the libFLAC-first/ffmpeg-fallback reopen.
     * TA3 (semantics): mirrors the FLAC-arm test with the opposite decoder — both
     *   directions of the P0 mislabel are pinned.
     */
    @Test
    fun `ffmpeg effectiveDecoderPath labels forFfmpeg using existingMeta codec truth`() {
        val meta = invoke(DecoderPath.SOFTWARE_FFMPEG, flacExistingMeta(), fmt(), 5_000L)

        assertEquals("FLAC", meta.codec) // existingMeta.codec carried through forFfmpeg's codecName param
        assertEquals(DecoderPath.SOFTWARE_FFMPEG, meta.decoderPath)
    }

    /**
     * TA1 (what tested): a `null` `effectiveDecoderPath` with a `null` `existingMeta`
     *   (neither `prewarmIntegerDecoderPath()` nor `prewarmSourceMetadata()` supplied
     *   a value — the genuine both-null invariant-violation shape) now labels via the
     *   NON-ATTESTING `forFfmpeg` construction (`codecName = "Unknown"`,
     *   `codecClass = UNKNOWN`, `decoderPath = SOFTWARE_FFMPEG`) rather than the
     *   pre-cure `forFlac` default (Gate 2 §11.1 cure-wave fix, Logis P1: `forFlac`
     *   asserted a libFLAC attestation with no decoder to back it — the exact
     *   false-"libFLAC" shape this whole gate exists to abolish).
     * TA2 (user-observable): an entirely metadata-less prewarm (should not occur in
     *   practice, but a defensive fallback) still produces SOME lawful label rather
     *   than throwing — and that label never claims a decoder (libFLAC) the Engine
     *   cannot actually attest to; the Pipeline Card would read an honest "Unknown"
     *   rather than a fabricated "libFLAC".
     * TA3 (semantics): an undeterminable decoder must never assert libFLAC —
     *   fail-safe-toward-truth. `codecClass == UNKNOWN` also correctly nulls
     *   `bitDepth` per `forFfmpeg`'s own Law SR5 `when` (cannot prove provenance),
     *   so this fallback never fabricates a bit-depth claim either.
     */
    @Test
    fun `both-null effectiveDecoderPath and existingMeta fall back to forFfmpeg Unknown, never forFlac`() {
        val meta = invoke(null, null, fmt(), null)

        assertEquals("Unknown", meta.codec)
        assertEquals(CodecClass.UNKNOWN, meta.codecClass)
        assertEquals(DecoderPath.SOFTWARE_FFMPEG, meta.decoderPath)
        assertNull(meta.bitDepth)
        assertNull(meta.replayGain)
        assertNull(meta.durationMs)
    }

    /**
     * TA1 (what tested): defense-in-depth pure-function testing of a combination that is
     *   PROVABLY UNREACHABLE from a production listener through the real call site.
     *   `SourceMetadata.decoderPath` is non-nullable, so at the caller
     *   (`effectiveDecoderPath = prewarmIntegerDecoderPath() ?: existingMeta?.decoderPath`)
     *   a non-null `existingMeta` forces a non-null `effectiveDecoderPath` — this function
     *   can never actually be invoked with `effectiveDecoderPath == null` AND
     *   `existingMeta != null` in the field. This test instead calls the function directly
     *   with that combination to pin its ISOLATED null-branch semantics: `existingMeta`
     *   present with `decoderPath = SOFTWARE_FFMPEG` (`codec = "ALAC"`, `codecClass =
     *   LOSSLESS`). Post-cure, this branch's `forFfmpeg` construction DOES read
     *   `existingMeta?.codec` / `existingMeta?.codecClass` for its `codecName`/`codecClass`
     *   params (so `codec == "ALAC"`, `codecClass == LOSSLESS`, `bitDepth ==
     *   fmt().sourceBitDepth` per Law SR5's non-LOSSY/UNKNOWN arm) — but `decoderPath` is
     *   NOT derived from `existingMeta.decoderPath`; it is `forFfmpeg`'s own hardcoded
     *   `SOFTWARE_FFMPEG`, so the resulting label happens to agree with
     *   `existingMeta.decoderPath` here by coincidence of the fixture, not by
     *   consultation.
     * TA2 (user-observable): this input combination is caller-unreachable, so it has no
     *   direct production analog — no listener can trigger it through this path. What it
     *   pins is the function's fail-safe shape in isolation: IF this branch were ever
     *   reached, it would read the probed codec name ("ALAC") rather than fabricate
     *   "Unknown", and would never override it with a false "FLAC" claim the way the
     *   pre-cure `forFlac` default did — a guarantee about the function's own logic, not
     *   an observable behavior of the shipped caller path.
     * TA3 (semantics): fail-safe-toward-truth — an undeterminable decoder must never
     *   assert libFLAC, even when other probe metadata happens to be available; this
     *   function's own null-branch performs NO existingMeta-decoderPath consultation
     *   (the local-file coincidence the campaign doc names is entirely the caller's
     *   `?:` responsibility) — only codecName/codecClass/bitDepth ride through.
     */
    @Test
    fun `null effectiveDecoderPath with non-null existingMeta falls back to forFfmpeg using existingMeta codec truth, never forFlac`() {
        val meta = invoke(null, ffmpegExistingMeta(), fmt(), null)

        // This function's own null-branch does NOT consult existingMeta.decoderPath
        // for the decoderPath label itself — forFfmpeg hardcodes SOFTWARE_FFMPEG.
        // codecName/codecClass DO ride through existingMeta, per forFfmpeg's params.
        assertEquals("ALAC", meta.codec)
        assertEquals(CodecClass.LOSSLESS, meta.codecClass)
        assertEquals(DecoderPath.SOFTWARE_FFMPEG, meta.decoderPath)
        assertEquals(24, meta.bitDepth)
        assertNull(meta.replayGain)
    }

    /**
     * TA1: an FFmpeg-labelled prewarm whose `existingMeta` carries FLOAT (then INTEGER) comes out
     *   carrying the same value; `existingMeta = null` with an FFmpeg path comes out null.
     * TA2: the Pipeline Peek keeps its "float"/"int" word for a prewarm-adopted integer session.
     * TA3: Rite of the Stated Encoding I-SE-3 (carriage) and I-SE-1 (null stays null).
     * Mutation: `sampleEncoding = existingMeta?.sampleEncoding` (selectPrewarmIntegerMeta,
     *   `effectiveDecoderPath != null` arm) replaced by `null` fails the FLOAT and INTEGER assertions;
     *   replaced by a constant fails the null assertion.
     */
    @Test
    fun `ffmpeg effectiveDecoderPath carries existingMeta sampleEncoding, null stays null`() {
        val float = ffmpegExistingMeta().copy(sampleEncoding = SampleEncoding.FLOAT)
        assertEquals(SampleEncoding.FLOAT, invoke(DecoderPath.SOFTWARE_FFMPEG, float, fmt(), 5_000L).sampleEncoding)
        val int = ffmpegExistingMeta().copy(sampleEncoding = SampleEncoding.INTEGER)
        assertEquals(SampleEncoding.INTEGER, invoke(DecoderPath.SOFTWARE_FFMPEG, int, fmt(), 5_000L).sampleEncoding)
        assertNull(invoke(DecoderPath.SOFTWARE_FFMPEG, null, fmt(), 5_000L).sampleEncoding)
    }

    /**
     * TA1: the invariant-violation branch (`effectiveDecoderPath == null`) yields a null
     *   `sampleEncoding` even when `existingMeta` carries FLOAT.
     * TA2: an undeterminable decoder states no encoding word.
     * TA3: ruled - the decoder is unknown there, so nothing is witnessed (I-SE-1).
     * Mutation: changing that branch's `sampleEncoding = null` to `existingMeta?.sampleEncoding` fails.
     */
    @Test
    fun `null effectiveDecoderPath yields null sampleEncoding even when existingMeta carries one`() {
        val float = ffmpegExistingMeta().copy(sampleEncoding = SampleEncoding.FLOAT)
        assertNull(invoke(null, float, fmt(), null).sampleEncoding)
    }
}
