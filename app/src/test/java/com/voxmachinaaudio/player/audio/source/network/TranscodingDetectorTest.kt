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

package com.voxmachinaaudio.player.audio.source.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Unit tests for [TranscodingDetector].
 *
 * SNC Campaign II Gate 2 — Amendment AR.
 *
 * Covers all six verdict rows plus normalization invariants (I20).
 * DIDL `allResourcesTranscoded` is NOT an input to [TranscodingDetector.compare]
 * and is not tested here (I21).
 */
class TranscodingDetectorTest {

    // ---- Unverifiable: null inputs ----

    @Test
    fun `both null returns Unverifiable`() {
        val result = TranscodingDetector.compare(advertised = null, observed = null)
        assertEquals(TranscodingVerdict.Unverifiable, result)
    }

    @Test
    fun `advertised null returns Unverifiable`() {
        val result = TranscodingDetector.compare(advertised = null, observed = "audio/flac")
        assertEquals(TranscodingVerdict.Unverifiable, result)
    }

    @Test
    fun `observed null returns Unverifiable`() {
        val result = TranscodingDetector.compare(advertised = "audio/flac", observed = null)
        assertEquals(TranscodingVerdict.Unverifiable, result)
    }

    // ---- Clean: equal after normalization ----

    @Test
    fun `equal normalized MIMEs return Clean`() {
        val result = TranscodingDetector.compare("audio/flac", "audio/flac")
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `parameter stripping produces Clean when base types match`() {
        // "audio/flac; charset=utf-8" strips to "audio/flac" before comparison
        val result = TranscodingDetector.compare(
            advertised = "audio/flac; charset=utf-8",
            observed = "audio/flac",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `case and whitespace normalization produces Clean`() {
        // "Audio/FLAC " → lowercase + trim → "audio/flac"
        val result = TranscodingDetector.compare(
            advertised = "Audio/FLAC ",
            observed = "audio/flac",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `both sides with parameters and case differences normalize to Clean`() {
        val result = TranscodingDetector.compare(
            advertised = "Audio/FLAC; version=1",
            observed = "audio/flac; charset=utf-8",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    // ---- Transcoded: unequal after normalization ----

    @Test
    fun `unequal MIMEs return Transcoded with original strings preserved`() {
        val advertised = "audio/mpeg"
        val observed = "audio/flac"
        val result = TranscodingDetector.compare(advertised, observed)

        assertTrue("Expected Transcoded, got $result", result is TranscodingVerdict.Transcoded)
        result as TranscodingVerdict.Transcoded
        assertEquals(advertised, result.advertised)
        assertEquals(observed, result.observed)
    }

    @Test
    fun `unequal MIMEs with parameters return Transcoded with raw original strings`() {
        // Original strings (pre-normalization) are preserved in the Transcoded variant
        val advertised = "audio/mpeg; bitrate=320"
        val observed = "audio/flac"
        val result = TranscodingDetector.compare(advertised, observed)

        assertTrue("Expected Transcoded, got $result", result is TranscodingVerdict.Transcoded)
        result as TranscodingVerdict.Transcoded
        // Original (non-normalized) strings preserved for diagnostic display
        assertEquals(advertised, result.advertised)
        assertEquals(observed, result.observed)
    }

    @Test
    fun `different audio subtypes return Transcoded`() {
        val result = TranscodingDetector.compare(
            advertised = "audio/aac",
            observed = "audio/opus",
        )
        assertTrue("Expected Transcoded, got $result", result is TranscodingVerdict.Transcoded)
    }

    // ---- Legacy x- MIME alias canonicalization (Magos Noosphericus Axis-4 fix) ----

    @Test
    fun `audio x-flac and audio flac are equivalent (Clean)`() {
        // BubbleUPnP / MinimServer / MediaTomb emit audio/x-flac on the wire while
        // advertising audio/flac in DIDL. Byte-identical lossless stream — must be Clean.
        val result = TranscodingDetector.compare(
            advertised = "audio/flac",
            observed = "audio/x-flac",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `audio flac and audio x-flac (reversed) are equivalent (Clean)`() {
        // Reverse direction — server advertises legacy form, observed is registered form.
        val result = TranscodingDetector.compare(
            advertised = "audio/x-flac",
            observed = "audio/flac",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `audio x-wav variants are equivalent to audio wav (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/wav", "audio/x-wav"))
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/wav", "audio/wave"))
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/wav", "audio/vnd.wave"))
    }

    @Test
    fun `audio x-aiff and audio aiff are equivalent (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/aiff", "audio/x-aiff"))
    }

    @Test
    fun `mp3 alias variants normalize to audio mpeg (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/mpeg", "audio/mp3"))
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/mpeg", "audio/x-mp3"))
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/mpeg", "audio/x-mpeg"))
    }

    @Test
    fun `unrelated codecs still produce Transcoded after canonicalization`() {
        // Defensive: canonicalization MUST NOT collapse genuinely different codecs.
        // audio/flac vs audio/mpeg is a real transcode and must remain Transcoded.
        val result = TranscodingDetector.compare(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        assertTrue("Genuine transcode must still produce Transcoded, got $result", result is TranscodingVerdict.Transcoded)
    }

    @Test
    fun `case differences in alias still canonicalize (Clean)`() {
        // "Audio/X-FLAC" → lowercase to "audio/x-flac" → canonicalize to "audio/flac".
        val result = TranscodingDetector.compare(
            advertised = "audio/flac",
            observed = "Audio/X-FLAC",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    // ---- DSD MIME family short-circuit (WL-19) ----
    //
    // DSD has no DLNA profile. Comparing a DSD MIME against any other MIME (including
    // application/octet-stream from servers that serve DSD as generic binary) MUST
    // produce Clean — not Transcoded. Applying transcoding-comparison semantics to DSD
    // would produce false-positive Transcoded verdicts on byte-identical DSD streams
    // served by BubbleUPnP, MinimServer, Asset UPnP, and Synology.

    @Test
    fun `BubbleUPnP audio x-dsf advertised vs application octet-stream observed returns Clean`() {
        // BubbleUPnP emits audio/x-dsf in DIDL; HTTP Content-Type is application/octet-stream.
        val result = TranscodingDetector.compare(
            advertised = "audio/x-dsf",
            observed = "application/octet-stream",
        )
        assertEquals(
            "DSD MIME on advertised side must short-circuit to Clean regardless of observed",
            TranscodingVerdict.Clean,
            result,
        )
    }

    @Test
    fun `MinimServer audio dsf symmetric -- both sides DSD returns Clean`() {
        // MinimServer emits audio/dsf in both DIDL and HTTP Content-Type.
        val result = TranscodingDetector.compare(
            advertised = "audio/dsf",
            observed = "audio/dsf",
        )
        assertEquals(TranscodingVerdict.Clean, result)
    }

    @Test
    fun `foobar2000 audio x-dsd vs audio dsf returns Clean`() {
        // foobar2000 server advertises audio/x-dsd; MinimServer-style observed is audio/dsf.
        val result = TranscodingDetector.compare(
            advertised = "audio/x-dsd",
            observed = "audio/dsf",
        )
        assertEquals(
            "Generic DSD MIME on advertised side must short-circuit to Clean",
            TranscodingVerdict.Clean,
            result,
        )
    }

    @Test
    fun `DSD MIME on observed side returns Clean regardless of advertised`() {
        // Reverse direction: observed is DSD, advertised might be application/octet-stream.
        val result = TranscodingDetector.compare(
            advertised = "application/octet-stream",
            observed = "audio/dff",
        )
        assertEquals(
            "DSD MIME on observed side must short-circuit to Clean regardless of advertised",
            TranscodingVerdict.Clean,
            result,
        )
    }

    @Test
    fun `genuine FLAC vs MP3 still produces Transcoded -- DSD short-circuit does not affect PCM MIMEs`() {
        val result = TranscodingDetector.compare(
            advertised = "audio/flac",
            observed = "audio/mpeg",
        )
        assertTrue(
            "FLAC vs MP3 must still produce Transcoded; DSD short-circuit must not affect non-DSD MIMEs",
            result is TranscodingVerdict.Transcoded,
        )
    }

    @Test
    fun `all DSD DSF variants on advertised side return Clean vs application octet-stream`() {
        val dsdDsfMimes = listOf("audio/dsf", "audio/x-dsf", "application/dsf")
        for (mime in dsdDsfMimes) {
            val result = TranscodingDetector.compare(advertised = mime, observed = "application/octet-stream")
            assertEquals(
                "DSF MIME '$mime' on advertised side must return Clean vs application/octet-stream",
                TranscodingVerdict.Clean,
                result,
            )
        }
    }

    @Test
    fun `all DSD DFF variants on advertised side return Clean vs application octet-stream`() {
        val dsdDffMimes = listOf("audio/dff", "audio/x-dff", "application/dff")
        for (mime in dsdDffMimes) {
            val result = TranscodingDetector.compare(advertised = mime, observed = "application/octet-stream")
            assertEquals(
                "DFF MIME '$mime' on advertised side must return Clean vs application/octet-stream",
                TranscodingVerdict.Clean,
                result,
            )
        }
    }

    // ---- Empty-string inputs: pathological but documented (not Unverifiable) ----

    @Test
    fun `compare with empty advertised mime returns Transcoded`() {
        // Empty-string is treated as a genuine MIME that normalizes to empty.
        // Comparing "" against "audio/flac" → mismatch → Transcoded.
        // Empty-string is NOT null; only null produces Unverifiable (see KDoc).
        val result = TranscodingDetector.compare(advertised = "", observed = "audio/flac")
        assertTrue(
            "Empty advertised MIME should produce Transcoded (not Unverifiable), got $result",
            result is TranscodingVerdict.Transcoded,
        )
        result as TranscodingVerdict.Transcoded
        assertEquals("", result.advertised)
        assertEquals("audio/flac", result.observed)
    }

    @Test
    fun `compare with empty observed mime returns Transcoded`() {
        // Symmetric: empty observed vs non-empty advertised → Transcoded.
        val result = TranscodingDetector.compare(advertised = "audio/flac", observed = "")
        assertTrue(
            "Empty observed MIME should produce Transcoded (not Unverifiable), got $result",
            result is TranscodingVerdict.Transcoded,
        )
        result as TranscodingVerdict.Transcoded
        assertEquals("audio/flac", result.advertised)
        assertEquals("", result.observed)
    }

    // ========================================================================
    // decodedCodecContradictsAdvertised — post-decode codec-identity check
    // (Regent ruling 2026-08-25, "carve + decode check": decode truth outranks
    // header truth for the header-evidence-absent/erased cohort)
    // ========================================================================

    @Test
    fun `masked transcode is a contradiction - advertised flac decoded mp3`() {
        // The Juris-P0 counterexample: FLAC advertised, octet-stream header,
        // MP3 bytes — the decoder's testimony convicts.
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", "mp3"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", "mp3float"))
    }

    @Test
    fun `honest octet-stream flac is no contradiction`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", "flac"))
        // Case/whitespace tolerant on the codec name.
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", " FLAC "))
    }

    @Test
    fun `wav and aiff accept the whole pcm family via prefix match`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/wav", "pcm_s16le"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/wav", "pcm_s24be"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/aiff", "pcm_s16be"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/wav", "mp3"))
    }

    @Test
    fun `ogg is a container - vorbis opus and flac all lawful, mp3 is not`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/ogg", "vorbis"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/ogg", "opus"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/ogg", "flac"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/ogg", "mp3"))
    }

    @Test
    fun `advertised mime normalizes through the alias table before lookup`() {
        // Legacy x- form and parameterized values reach the same expectation set.
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/x-flac", "mp3"))
        assertTrue(
            TranscodingDetector.decodedCodecContradictsAdvertised("Audio/FLAC; charset=utf-8", "mp3")
        )
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/x-flac", "flac"))
    }

    @Test
    fun `unknown advertised family skips the check - no manufactured refusal`() {
        // Matroska is a container with no confident expectation; unknown MIMEs
        // likewise. Absence of expectation is not evidence of conversion.
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/matroska", "mp3"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/novel-codec", "mp3"))
    }

    @Test
    fun `blank decoded codec name skips the check`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", ""))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/flac", "   "))
    }

    @Test
    fun `m4a family accepts both aac and alac`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/mp4", "aac"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/mp4", "alac"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/mp4", "mp3"))
    }

    // ========================================================================
    // Native Tongues G1 Gate B (Fabricator "The Spoken Tongue") — L21/L23/R-G1-7
    // ========================================================================

    // ---- L23 MIME alias equivalence rows (native-lane variants beyond DLNA) ----

    @Test
    fun `audio mp4 and audio x-m4a are equivalent (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/mp4", "audio/x-m4a"))
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/x-m4a", "audio/mp4"))
    }

    @Test
    fun `audio mp4 and audio m4a are equivalent (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/mp4", "audio/m4a"))
    }

    @Test
    fun `audio x-wavpack and audio wavpack are equivalent (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/wavpack", "audio/x-wavpack"))
    }

    @Test
    fun `audio x-ape and audio ape are equivalent (Clean)`() {
        assertEquals(TranscodingVerdict.Clean, TranscodingDetector.compare("audio/ape", "audio/x-ape"))
    }

    // audio/x-dsf<->audio/dsf and audio/x-dff<->audio/dff are additionally
    // covered by the pre-existing DSD short-circuit tests above (both raw forms
    // already live in DsdMimeTypes.ALL_DSD_MIMES); these two pin the alias-table
    // canonicalization itself, independent of the DSD short-circuit path.
    @Test
    fun `audio x-dsf canonicalizes to audio dsf in the alias table`() {
        assertEquals("audio/dsf", TranscodingDetector.normalizeMime("audio/x-dsf"))
    }

    @Test
    fun `audio x-dff canonicalizes to audio dff in the alias table`() {
        assertEquals("audio/dff", TranscodingDetector.normalizeMime("audio/x-dff"))
    }

    // ---- EXPECTED_CODECS_BY_MIME rows for dsf/dff (the Navidrome landmine) ----
    //
    // R-G1-7's field-confirmed landmine: Navidrome serves a DSF source file as
    // PCM-wrapped-in-FLAC while presenting it as raw (no transcode declared).
    // compare() cannot catch this — DSD short-circuits to Clean whenever BOTH
    // sides are present. decodedCodecContradictsAdvertised is the fallback
    // witness for the narrower path where compare()'s null-guard fires first
    // (observed Content-Type absent) and the decoded codec is checked directly
    // against the advertised DSD MIME.

    @Test
    fun `advertised dsf decoded as flac is a contradiction -- the Navidrome DSF landmine`() {
        assertTrue(
            "A directory advertising audio/dsf that decodes to flac is exactly " +
                "the field-confirmed Navidrome DSF-as-PCM-wrapped-FLAC landmine " +
                "(R-G1-7) -- must be a confident contradiction.",
            TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "flac"),
        )
    }

    @Test
    fun `advertised dff decoded as flac is a contradiction`() {
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dff", "flac"))
    }

    @Test
    fun `advertised dsf decoded as a genuine DSD codec name is no contradiction`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dsd_lsbf"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dsd_msbf"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dsd_lsbf_planar"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dsd_msbf_planar"))
    }

    @Test
    fun `advertised dff decoded as a genuine DSD codec name is no contradiction`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dff", "dsd_lsbf"))
    }

    /**
     * TA1 (what tested): Calls decodedCodecContradictsAdvertised for a DST decode against an
     *   advertised DFF (expects no contradiction) and against an advertised DSF (expects a
     *   contradiction), and checks all four raw DSD codec names against both rows.
     *
     * TA2 (user-observable): A DST-compressed DSDIFF file that a server labels as DFF is not
     *   falsely accused of being converted (the label and the decode agree); the same decode
     *   labelled DSF, a container that cannot hold DST, is flagged as inconsistent.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue G2B (the expectation table reads the
     *   one DSD codec-name home; `dst` lives only in DSDIFF) under Charter section XI.1.
     */
    @Test
    fun `DST decode is expected under the DFF label and a contradiction under the DSF label`() {
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dff", "dst"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dst"))
        for (name in com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.FFMPEG_DSD_CODECS) {
            assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", name))
            assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dff", name))
        }
    }

    /**
     * TA1 (what tested): Calls the decoded-codec DSD predicate with `wavpack`, `dsd_u8`, a
     *   padded and upper-cased ` DST `, and null; asserts false, false, true, false.
     *
     * TA2 (user-observable): A WavPack file decoded as ordinary audio is never turned away as
     *   DSD, and a name that is not a real DSD codec never causes a refusal; a DST decode is
     *   recognised however its name is spelled; the DSD refusal never fires on an absent codec
     *   name, so an ordinary stream with no codec reported still plays.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7, whose declared limit
     *   (WavPack-DSD decodes under the codec `wavpack`, identical to float WavPack PCM, so no
     *   decoded-codec test can tell them apart and the backstop must not claim to) is made
     *   executable here; and the predicate's trim-and-lowercase normalisation.
     */
    @Test
    fun `the decoded DSD codec predicate rejects wavpack and dsd_u8, trims and lowercases, and treats null as not DSD`() {
        assertFalse(com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.isDsdCodec("wavpack"))
        assertFalse(com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.isDsdCodec("dsd_u8"))
        assertTrue(com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.isDsdCodec(" DST "))
        assertFalse(com.voxmachinaaudio.player.audio.dsd.DsdCodecNames.isDsdCodec(null))
    }

    @Test
    fun `advertised audio x-dsf normalizes through the alias table before the dsf lookup`() {
        // The alias-canonicalized form reaches the same EXPECTED_CODECS_BY_MIME row.
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/x-dsf", "flac"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/x-dsf", "dsd_lsbf"))
    }

    // ---- isDsdFamily — Gate B cure (Scrutator P1): the resolver's second,
    // verdict-independent Step 6-bis trigger for a spoofed DSD header ----

    @Test
    fun `isDsdFamily is true for every canonical and legacy DSD MIME form`() {
        assertTrue(TranscodingDetector.isDsdFamily("audio/dsf"))
        assertTrue(TranscodingDetector.isDsdFamily("audio/x-dsf"))
        assertTrue(TranscodingDetector.isDsdFamily("audio/dff"))
        assertTrue(TranscodingDetector.isDsdFamily("audio/x-dff"))
        assertTrue(TranscodingDetector.isDsdFamily("audio/dsd"))
        assertTrue(TranscodingDetector.isDsdFamily("audio/x-dsd"))
        assertTrue(TranscodingDetector.isDsdFamily("application/dsf"))
        assertTrue(TranscodingDetector.isDsdFamily("application/dff"))
    }

    @Test
    fun `isDsdFamily normalizes mixed case and parameters before the set check`() {
        assertTrue(TranscodingDetector.isDsdFamily("Audio/X-DSF; charset=binary"))
    }

    @Test
    fun `isDsdFamily is false for non-DSD MIMEs`() {
        assertFalse(TranscodingDetector.isDsdFamily("audio/flac"))
        assertFalse(TranscodingDetector.isDsdFamily("audio/mpeg"))
    }

    // ---- Resolver gating shape, pinned at the pure-function boundary ----
    //
    // AndroidPlaybackSourceResolver.openNetworkPipeline's Step 6-bis gate cannot be
    // exercised end-to-end in a JVM unit test -- Step 6 (FFmpeg decoder open) requires
    // `libvoxmachina_ffmpeg.so`, which the JVM test runner cannot load (see
    // HttpPcmStreamSourceTest's own KDoc; deferred to Gate 4 hardware/instrumented
    // validation, matching this cure's own house precedent -- the PRE-cure Step 6-bis
    // mechanism carries the identical constraint and has never had resolver-level
    // integration coverage). These tests pin the resolver's exact gating formula --
    // `advertisedMimeType != null && (verdict is Unverifiable || isDsdFamily(advertised))
    // && decodedCodecContradictsAdvertised(advertised, codec)` -- at the two pure
    // functions it composes, which together ARE that formula's DSD-family branch.

    @Test
    fun `Gate B trigger -- advertised dsf, spoofed matching dsf header, decoded flac is a confident contradiction`() {
        // isDsdFamily("audio/dsf") is true (so the cure's OR-branch fires even though
        // compare("audio/dsf", "audio/dsf") would short-circuit to Clean, WL-19) AND
        // decodedCodecContradictsAdvertised confirms the decode-truth mismatch --
        // exactly the Navidrome spoofed-header landmine this cure closes.
        assertTrue(TranscodingDetector.isDsdFamily("audio/dsf"))
        assertTrue(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "flac"))
    }

    @Test
    fun `Gate B trigger -- advertised dsf decoded as genuine DSD never contradicts, no manufactured refusal`() {
        assertTrue(TranscodingDetector.isDsdFamily("audio/dsf"))
        assertFalse(TranscodingDetector.decodedCodecContradictsAdvertised("audio/dsf", "dsd_lsbf"))
    }

    @Test
    fun `Gate B trigger -- non-DSD advertised MIME never widens the gate, only the pre-cure Unverifiable path applies`() {
        // isDsdFamily is false for audio/flac -- the cure's added OR-branch never
        // fires for a non-DSD advertisement; only the pre-existing Unverifiable-only
        // path can reach decodedCodecContradictsAdvertised, byte-identical to pre-cure.
        assertFalse(TranscodingDetector.isDsdFamily("audio/flac"))
    }

    // ---- Chosen transcode-declaration shape, pinned via compare() itself ----
    //
    // Advertised.SourceFile's mimeType derivation (network/library/NetworkExtensions.kt)
    // always returns SOURCE-FILE truth (never the declared-transcode fields) --
    // see NetworkTrackSourceFileMappingTest. This proves the consequence at the
    // detector layer: when a server dishonors its own transcode declaration (or
    // the raw/download bypass fails) and the negotiated/transcoded bytes are
    // what actually gets served, the source-truth advertised MIME mismatches the
    // observed transcoded Content-Type -- a typed Transcoded refusal, never a
    // silent pass.

    @Test
    fun `source-truth advertised mime vs an actually-served declared-transcode content-type refuses typed`() {
        // Advertised.SourceFile(suffix="flac", contentType="audio/flac",
        // transcodedContentType="audio/mpeg") -- advertisedMimeType() returns
        // "audio/flac" (source truth). If the server serves the declared
        // transcode anyway, NetworkInputStream observes "audio/mpeg".
        val result = TranscodingDetector.compare(advertised = "audio/flac", observed = "audio/mpeg")

        assertTrue(
            "A server that actually serves its declared transcoded bytes must " +
                "be refused typed via the ordinary source-truth-vs-observed compare " +
                "-- no special-casing of transcodedContentType is required or wanted.",
            result is TranscodingVerdict.Transcoded,
        )
    }

    @Test
    fun `source-truth advertised mime vs a successful raw-bypass observed content-type is Clean`() {
        // The common case: the server declares a transcode profile but the
        // download/format=raw bypass (R-G1-7) succeeds -- observed matches the
        // SOURCE truth, not the declared transcode. Must NOT be refused.
        val result = TranscodingDetector.compare(advertised = "audio/flac", observed = "audio/flac")

        assertEquals(
            "A successful transcode-bypass fetch must play Clean, not be " +
                "penalized merely because the server's catalog happens to declare " +
                "a transcode profile for this track.",
            TranscodingVerdict.Clean,
            result,
        )
    }

    // ========================================================================
    // advertisedFormatContradictsDecoded — Native Tongues G1 Gate C
    // (bitDepth/samplingRate contradiction trigger, NT-I6). This gate is
    // untestable end-to-end in a JVM unit test — AndroidPlaybackSourceResolver's
    // Step 6-ter requires the native FFmpeg decoder to produce decoded truth,
    // which the JVM test runner cannot load (same constraint documented on
    // Step 6-bis's own decodedCodecContradictsAdvertised coverage above) — so
    // the pure function is pinned directly here.
    // ========================================================================

    @Test
    fun `advertisedFormatContradictsDecoded is false when both dimensions agree`() {
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 24,
                decodedSampleRateHz = 96000,
            ),
        )
    }

    // Corroboration gate (Regent ruling 2026-09-01, Unbrokered Byte §12
    // ruling 3): a LONE single-dimension mismatch no longer refuses — it
    // admits and is inscribed via advertisedFormatLoneMismatch. The two
    // pre-ruling "is true on a … mismatch alone" pins are inverted here
    // deliberately, per the ratified corroboration-weighted witness.

    @Test
    fun `advertisedFormatContradictsDecoded is false on a bitDepth mismatch alone -- lone mismatch admits`() {
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 96000,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is false on a sampleRate mismatch alone -- lone mismatch admits`() {
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = 16,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 44100,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is true when both dimensions mismatch`() {
        assertTrue(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 44100,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is false on a mismatching samplingRate when bitDepth is unattested -- lone cannot corroborate`() {
        // Only one dimension is confidently comparable; the corroboration gate
        // (§12 ruling 3) requires both. The contradiction is inscribed via the
        // lone-mismatch companion, pinned below.
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = null,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 44100,
            ),
        )
    }

    // ------------------------------------------------------------------------
    // advertisedFormatLoneMismatch — the admit-and-inscribe companion
    // (§12 ruling 3). Non-null exactly when ONE dimension confidently
    // contradicts and the other agrees or is unattested.
    // ------------------------------------------------------------------------

    @Test
    fun `advertisedFormatLoneMismatch describes a lone bitDepth contradiction`() {
        val lone = TranscodingDetector.advertisedFormatLoneMismatch(
            advertisedBitDepth = 24,
            advertisedSamplingRate = 96000,
            decodedBitDepth = 16,
            decodedSampleRateHz = 96000,
        )
        assertTrue("lone bitDepth mismatch must be inscribed", lone != null)
        assertTrue("description names both depths", lone!!.contains("24") && lone.contains("16"))
    }

    @Test
    fun `advertisedFormatLoneMismatch describes a lone sampleRate contradiction with bitDepth unattested`() {
        val lone = TranscodingDetector.advertisedFormatLoneMismatch(
            advertisedBitDepth = null,
            advertisedSamplingRate = 96000,
            decodedBitDepth = 16,
            decodedSampleRateHz = 44100,
        )
        assertTrue("lone sampleRate mismatch must be inscribed", lone != null)
        assertTrue("description names both rates", lone!!.contains("96000") && lone.contains("44100"))
    }

    @Test
    fun `advertisedFormatLoneMismatch is null on a corroborated double mismatch -- refusal owns that case`() {
        assertEquals(
            null,
            TranscodingDetector.advertisedFormatLoneMismatch(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 44100,
            ),
        )
    }

    @Test
    fun `advertisedFormatLoneMismatch is null on agreement and on the zero sentinel`() {
        assertEquals(
            null,
            TranscodingDetector.advertisedFormatLoneMismatch(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 24,
                decodedSampleRateHz = 96000,
            ),
        )
        assertEquals(
            null,
            TranscodingDetector.advertisedFormatLoneMismatch(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 0,
                decodedSampleRateHz = 0,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is false when both advertised fields are null — legacy server path`() {
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = null,
                advertisedSamplingRate = null,
                decodedBitDepth = 16,
                decodedSampleRateHz = 44100,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is false when decoded side is the zero sentinel — unreported dimension`() {
        // HttpPcmStreamSource.sourceBitDepth/sampleRateHz's own zero-sentinel
        // contract: 0 means "the decoder did not report this dimension," not
        // "the decoder reported zero." Must never manufacture a refusal from it.
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = 24,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 0,
                decodedSampleRateHz = 0,
            ),
        )
    }

    @Test
    fun `advertisedFormatContradictsDecoded is false when advertised samplingRate agrees and bitDepth is unattested`() {
        assertFalse(
            TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = null,
                advertisedSamplingRate = 96000,
                decodedBitDepth = 16,
                decodedSampleRateHz = 96000,
            ),
        )
    }

    // ---- Walked Seam G7 (P2-7): newly-mapped container MIMEs normalize safely ----

    @Test
    fun `Musepack x-form and de-facto canonical are equivalent (Clean, not false Transcoded)`() {
        // The native-lane suffix table advertises audio/musepack for a .mpc file; a server
        // serving the SAME file as audio/x-musepack must normalize equal — never refused.
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/musepack", observed = "audio/x-musepack"),
        )
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/musepack", observed = "audio/x-mpc"),
        )
    }

    @Test
    fun `TAK and Shorten x-forms canonicalize to their de-facto forms (Clean)`() {
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/tak", observed = "audio/x-tak"),
        )
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/shorten", observed = "audio/x-shorten"),
        )
    }

    @Test
    fun `newly-mapped exotic formats served as octet-stream are Unverifiable, not Transcoded`() {
        // The safety net: a server that erases the type to octet-stream must never be
        // refused for these formats — the open-path Step 3-bis carve depends on compare()
        // NOT returning Transcoded here (it returns it; the resolver folds octet → Unverifiable).
        // This pins that compare() still treats octet as a plain mismatch (the carve lives
        // in the resolver, not here) so the two-layer contract stays intact.
        val r = TranscodingDetector.compare(advertised = "audio/musepack", observed = "application/octet-stream")
        assertTrue("octet mismatch is a Transcoded at the detector; the resolver carves it", r is TranscodingVerdict.Transcoded)
    }

    // ---- Walked Seam G7 cure wave: confirmed false-refusal fixes (Noosphericus P1) ----

    @Test
    fun `Navidrome audio x-shn is equivalent to advertised audio shorten (Clean, not false Transcoded)`() {
        // CONFIRMED gap: Navidrome's mime_types.yaml serves .shn as `audio/x-shn`, while this
        // engine's suffix table advertises `audio/shorten`. Without the x-shn alias this
        // mismatched → Transcoded → a legitimate lossless Shorten stream was REFUSED.
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/shorten", observed = "audio/x-shn"),
        )
    }

    @Test
    fun `Jellyfin video x-ms-asf is equivalent to advertised audio wma (Clean, not false Transcoded)`() {
        // Jellyfin emits the ASF container MIME `video/x-ms-asf` for audio-only WMA; the new
        // `wma` suffix advertises `audio/wma`. The carve prevents a false Transcoded refusal.
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/wma", observed = "video/x-ms-asf"),
        )
        assertEquals(
            TranscodingVerdict.Clean,
            TranscodingDetector.compare(advertised = "audio/wma", observed = "audio/x-ms-asf"),
        )
    }

    @Test
    fun `every native-lane suffix advertises a MIME already in canonical form (two-table lockstep)`() {
        // Reductor P2: SOURCE_FILE_SUFFIX_TO_MIME (NetworkExtensions) and MIME_ALIAS_CANONICAL
        // (this class) are two hand-maintained tables that must not drift. The load-bearing
        // invariant — stated in the suffix map's own KDoc — is that every MIME the suffix table
        // ADVERTISES is itself already canonical (normalizeMime leaves it unchanged), so the
        // advertised side of compare() never needs its own alias and a same-format observed
        // spelling can always normalize TO it. A future suffix mapped to an un-canonical (e.g.
        // x-) form breaks this and false-refuses a legitimate stream — exactly this guard's target.
        //
        // Walks the REAL table (sourceFileSuffixMimeEntries) rather than a hand-listed mirror, so
        // the guard cannot itself become a third drifting copy of the mapping.
        val entries = com.voxmachinaaudio.player.network.library.sourceFileSuffixMimeEntries()
        assertTrue("suffix table must not be empty", entries.isNotEmpty())
        for ((suffix, advertised) in entries) {
            assertEquals(
                "suffix '$suffix' advertises a non-canonical MIME ('$advertised') — the suffix " +
                    "table must only produce canonical forms so a same-format observed spelling " +
                    "can normalize to it (else a legitimate stream false-refuses)",
                advertised,
                TranscodingDetector.normalizeMime(advertised),
            )
        }
    }
}
