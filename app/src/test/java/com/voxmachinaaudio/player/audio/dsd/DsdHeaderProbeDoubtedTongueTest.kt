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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Doubted Tongue, Gate 2 — the probe's two new opt-in seams:
 * `trustPositiveLabels` (Cure A, provenance-aware label trust) and
 * `rethrowStructuralReject` (Cure B, the typed structural-reject signal).
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`.
 * Attestation standard: `Doctrine/test_attestation_charter.md` — every test below
 * carries its own TA1/TA2/TA3 block.
 *
 * The default of both parameters is the pre-rite behaviour, byte-identical
 * (INV-DT-1); the tests pin the default AND the opt-in on the SAME bytes so a
 * regression of either side is visible.
 */
class DsdHeaderProbeDoubtedTongueTest {

    // ---- Synthetic containers ----

    /** A DSF whose header fields can be bent to violate one structural rule at a time. */
    private fun dsf(
        formatVersion: Int = 1,
        blockSize: Int = 4096,
        metadataOffset: Long = 0L,
        sampleRateHz: Int = 2_822_400,
        payloadBytes: Int = 4096 * 2,
    ): ByteArray {
        val dataChunkSize = payloadBytes.toLong() + 12L
        val totalFileSize = 92L + dataChunkSize
        val buf = ByteBuffer.allocate(92 + payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L); buf.putLong(totalFileSize); buf.putLong(metadataOffset)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(formatVersion); buf.putInt(0); buf.putInt(2); buf.putInt(2)
        buf.putInt(sampleRateHz)
        buf.putInt(1)
        buf.putLong(sampleRateHz.toLong())
        buf.putInt(blockSize); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        repeat(payloadBytes) { buf.put(0x00.toByte()) }
        return buf.array()
    }

    private fun be64(n: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    /**
     * A DSDIFF. [formType] other than `"DSD "` is a structural violation; [junkBytes] pads a
     * chunk BEFORE the data chunk so a header-only capture can end before the data chunk.
     */
    private fun dff(formType: String = "DSD ", junkBytes: Int = 0): ByteArray {
        val fs = "FS  ".toByteArray(Charsets.US_ASCII) + be64(4L) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2_822_400).array()
        val chnl = "CHNL".toByteArray(Charsets.US_ASCII) + be64(2L) +
            ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(2.toShort()).array()
        val cmprBody = "DSD ".toByteArray(Charsets.US_ASCII)
        val cmpr = "CMPR".toByteArray(Charsets.US_ASCII) + be64(cmprBody.size.toLong()) + cmprBody
        val propBody = "SND ".toByteArray(Charsets.US_ASCII) + fs + chnl + cmpr
        val prop = "PROP".toByteArray(Charsets.US_ASCII) + be64(propBody.size.toLong()) + propBody
        val junk = if (junkBytes > 0) {
            "JUNK".toByteArray(Charsets.US_ASCII) + be64(junkBytes.toLong()) + ByteArray(junkBytes)
        } else {
            ByteArray(0)
        }
        val data = "DSD ".toByteArray(Charsets.US_ASCII) + be64(64L) + ByteArray(64)
        val formBody = formType.toByteArray(Charsets.US_ASCII) + prop + junk + data
        return "FRM8".toByteArray(Charsets.US_ASCII) + be64(formBody.size.toLong()) + formBody
    }

    private class Counting(private val payload: ByteArray) {
        val opens = AtomicInteger(0)
        fun lambda(): (String) -> InputStream? = {
            opens.incrementAndGet()
            ByteArrayInputStream(payload)
        }
    }

    /** The shape a server-sourced track presents: extensionless URI, title as name. */
    private val extensionlessHttpUri = "http://server.example:4533/rest/download.view?id=7"
    private val title = "Goldberg Variations"

    // =========================================================================
    // Cure A — provenance-aware label trust
    // =========================================================================

    /**
     * TA1 (what tested): Feeds DSF bytes to the probe with MIME `audio/mpeg`, an
     *   extensionless `http` URI and a title-only display name. Once with the default
     *   `trustPositiveLabels` (true), once with it `false`; asserts the default returns null
     *   without opening any stream and the `false` run returns DSD64 stream info.
     * TA2 (user-observable): A DSD album served by a Subsonic or Jellyfin server that
     *   labels it `audio/mpeg` is recognised as DSD from its own bytes and plays through
     *   the DSD path; on a local file whose label the Engine itself witnessed, nothing
     *   changes.
     * TA3 (semantics): INV-DT-2 (a server-claimed MIME never suppresses the DSD byte sniff)
     *   and INV-DT-1 (the default stays byte-identical for local callers) of
     *   `campaign_rite_of_the_doubted_tongue.md`; Charter §XI.1 (witness the received bytes).
     */
    @Test
    fun `a positive non-DSD label hides DSD bytes by default but not when label trust is withdrawn`() {
        val trusted = Counting(dsf())
        val byDefault = parseDsdHeader(
            uriString = extensionlessHttpUri,
            displayName = title,
            mimeType = "audio/mpeg",
            openStream = trusted.lambda(),
        )
        assertNull("INV-DT-1: the default keeps the trust-positive short-circuit", byDefault)
        assertEquals("the default short-circuit performs no IO", 0, trusted.opens.get())

        val doubted = Counting(dsf())
        val sniffed = parseDsdHeader(
            uriString = extensionlessHttpUri,
            displayName = title,
            mimeType = "audio/mpeg",
            openStream = doubted.lambda(),
            trustPositiveLabels = false,
        )
        assertNotNull("INV-DT-2: the byte sniff must run despite the server's MIME", sniffed)
        assertEquals(DsdRate.DSD64, sniffed!!.dsdRate)
        assertEquals("sniff open + parse re-open", 2, doubted.opens.get())
    }

    /**
     * TA1 (what tested): With `trustPositiveLabels = false`, feeds DSF bytes under each of
     *   `application/x-dsf`, `binary/octet-stream`, `audio/flac` and no MIME at all, each
     *   with an extensionless URI; asserts each is recognised as DSD64. The same four
     *   labels under the default return null (except the null MIME, which was always
     *   sniffed).
     * TA2 (user-observable): Whatever odd or wrong content type a home server attaches to
     *   a DSD file, the album is still recognised as DSD rather than quietly converted to
     *   ordinary audio.
     * TA3 (semantics): INV-DT-2 and INV-DT-1 of `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `unmodelled and wrong server labels do not hide DSD bytes once label trust is withdrawn`() {
        for (label in listOf("application/x-dsf", "binary/octet-stream", "audio/flac")) {
            val byDefault = parseDsdHeader(
                uriString = extensionlessHttpUri, displayName = title, mimeType = label,
                openStream = Counting(dsf()).lambda(),
            )
            assertNull("default must stay byte-identical for '$label'", byDefault)
            val doubted = parseDsdHeader(
                uriString = extensionlessHttpUri, displayName = title, mimeType = label,
                openStream = Counting(dsf()).lambda(),
                trustPositiveLabels = false,
            )
            assertEquals("'$label' + DSD bytes must be recognised", DsdRate.DSD64, doubted?.dsdRate)
        }
        val noMime = parseDsdHeader(
            uriString = extensionlessHttpUri, displayName = title, mimeType = null,
            openStream = Counting(dsf()).lambda(),
        )
        assertEquals("a null MIME was always sniffed", DsdRate.DSD64, noMime?.dsdRate)
    }

    /**
     * TA1 (what tested): Passes the parameterised spelling `audio/x-dsf; charset=binary`
     *   (and an upper-case, padded variant) with DSF bytes under the DEFAULT trust; asserts
     *   it is matched as the DSF label and parsed with exactly one stream open (the
     *   label-positive path, no sniff).
     * TA2 (user-observable): A DSD file whose content type carries extra parameters is
     *   still played as DSD instead of being misread as an unknown format.
     * TA3 (semantics): INV-DT-2 of `campaign_rite_of_the_doubted_tongue.md` (media-type
     *   normalisation before the modelled-set lookup).
     */
    @Test
    fun `a parameterised DSD content type is matched on its bare media type`() {
        for (spelling in listOf("audio/x-dsf; charset=binary", "  AUDIO/X-DSF ;q=1 ")) {
            val counting = Counting(dsf())
            val info = parseDsdHeader(
                uriString = extensionlessHttpUri, displayName = title, mimeType = spelling,
                openStream = counting.lambda(),
            )
            assertEquals("'$spelling' must resolve to the DSF label", DsdRate.DSD64, info?.dsdRate)
            assertEquals("label-positive path: one open, no sniff", 1, counting.opens.get())
        }
    }

    /**
     * TA1 (what tested): Feeds a RIFF/WAVE byte stream (not DSD) under `audio/mpeg` with
     *   label trust withdrawn; asserts null and a clean return (no exception, even with
     *   the structural signal also opted in).
     * TA2 (user-observable): An ordinary non-DSD track served by a network server plays
     *   exactly as before; the stricter DSD witness never invents a DSD track.
     * TA3 (semantics): INV-DT-5/6 of `campaign_rite_of_the_doubted_tongue.md` (no identity
     *   heuristics; the witness is stricter-or-equal, never fabricating) and R4 (a magic
     *   mismatch is NOT a structural refusal).
     */
    @Test
    fun `non-DSD bytes under a doubted label stay null and raise no structural signal`() {
        val riff = "RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(60)
        val info = parseDsdHeader(
            uriString = extensionlessHttpUri, displayName = title, mimeType = "audio/mpeg",
            openStream = Counting(riff).lambda(),
            trustPositiveLabels = false,
            rethrowStructuralReject = true,
        )
        assertNull(info)
    }

    // =========================================================================
    // Cure B — the typed structural-reject signal
    // =========================================================================

    /**
     * TA1 (what tested): Feeds a `.dsf` whose magic is valid but whose block size is 8192
     *   (not 4096). Default call: asserts null. Opt-in call: asserts it throws the typed
     *   structural-reject marker whose cause is the DSF parser's own structural exception.
     * TA2 (user-observable): A local DSD file whose container the Engine finds malformed is
     *   refused with a visible reason instead of being silently played down-converted by
     *   another decoder; the format badge and loudness measurement behave as they always did.
     * TA3 (semantics): INV-DT-3 (a structural reject is a typed refusal, never a silent
     *   null) and INV-DT-1 (default byte-identical) of `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `a DSF with a wrong block size is null by default and a typed structural reject on opt-in`() {
        val bytes = dsf(blockSize = 8192)
        val byDefault = parseDsdHeader(
            uriString = "file:///music/a.dsf", displayName = "a.dsf", mimeType = "audio/x-dsf",
            openStream = Counting(bytes).lambda(),
        )
        assertNull("INV-DT-1: the default still swallows to null", byDefault)

        try {
            parseDsdHeader(
                uriString = "file:///music/a.dsf", displayName = "a.dsf", mimeType = "audio/x-dsf",
                openStream = Counting(bytes).lambda(),
                rethrowStructuralReject = true,
            )
            fail("opt-in must raise the typed structural reject")
        } catch (e: DsdStructuralRejectException) {
            val cause = e.cause
            assertTrue("cause is the DSF parser's own exception", cause is DsfParseException)
            assertTrue("and it is the structural kind", (cause as DsfParseException).structural)
        }
    }

    /**
     * TA1 (what tested): Feeds three valid-magic DSFs, each violating one rule (format
     *   version 2; a metadata offset inside the audio body; a DFF with form type `WAVE`),
     *   under the opt-in; asserts each throws the typed structural reject.
     * TA2 (user-observable): Each kind of malformed DSD container is refused with a visible
     *   reason, not played down-converted by a fallback decoder.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md`; DSF rules
     *   (version, Rule-3 metadata overlap) and the DSDIFF form-type rule.
     */
    @Test
    fun `version, metadata-overlap and form-type violations are each a structural reject`() {
        val cases = mapOf(
            "version 2" to Pair("a.dsf", dsf(formatVersion = 2)),
            "metadata overlaps audio" to Pair("b.dsf", dsf(metadataOffset = 100L)),
            "DSDIFF form type" to Pair("c.dff", dff(formType = "WAVE")),
        )
        for ((name, fixture) in cases) {
            val (fileName, bytes) = fixture
            try {
                parseDsdHeader(
                    uriString = "file:///music/$fileName", displayName = fileName, mimeType = null,
                    openStream = Counting(bytes).lambda(),
                    rethrowStructuralReject = true,
                )
                fail("$name: expected a structural reject")
            } catch (e: DsdStructuralRejectException) {
                // expected
            }
        }
    }

    /**
     * TA1 (what tested): Feeds a `.dsf`-named stream whose first bytes are not the DSF
     *   magic, and a `.dsf` whose valid header is cut off mid-way, each under the opt-in;
     *   asserts both return null and neither raises the structural signal.
     * TA2 (user-observable): A file that is simply not DSD, or a header that was cut short,
     *   is never reported as a malformed DSD container; it is handled exactly as before.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` (magic mismatch and
     *   truncation EOF are NOT structural refusals) and INV-DT-1.
     */
    @Test
    fun `not-DSD magic and a truncated header raise no structural signal`() {
        val notDsf = "RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(120)
        assertNull(
            parseDsdHeader(
                uriString = "file:///music/x.dsf", displayName = "x.dsf", mimeType = null,
                openStream = Counting(notDsf).lambda(),
                rethrowStructuralReject = true,
            ),
        )
        val truncated = dsf().copyOf(60)
        assertNull(
            parseDsdHeader(
                uriString = "file:///music/y.dsf", displayName = "y.dsf", mimeType = null,
                openStream = Counting(truncated).lambda(),
                rethrowStructuralReject = true,
            ),
        )
    }

    /**
     * TA1 (what tested): Builds a valid DSDIFF whose data chunk begins beyond byte 512,
     *   cuts it at 512 bytes (the network header capture) and probes it through the same
     *   forward-minimal data-chunk walk the network probe uses, under the opt-in; asserts
     *   null and no structural signal.
     * TA2 (user-observable): A well-formed DSDIFF served over the network is never refused
     *   merely because the Engine's short header fetch ended before the audio began.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` — a header longer than
     *   the 512-byte capture must not become a refusal.
     */
    @Test
    fun `a valid DSDIFF cut off at the 512-byte network capture is not refused`() {
        val capture = dff(junkBytes = 700).copyOf(512)
        val info = parseDsdHeader(
            uriString = "http://server.example/stream/9", displayName = title, mimeType = "audio/mpeg",
            openStream = Counting(capture).lambda(),
            dffClassify = { s -> DffContainerParser.locateDataChunk(s).toStreamInfo() },
            trustPositiveLabels = false,
            rethrowStructuralReject = true,
        )
        assertNull("truncation is the existing re-open/EOF path, not a refusal", info)
    }

    /**
     * TA1 (what tested): Feeds a structurally malformed DSF to the probe with the default
     *   parameters across both label routes (extension label and magic sniff); asserts every
     *   call returns null and none throws.
     * TA2 (user-observable): A malformed DSD file stays in the library and its loudness
     *   measurement and assay readout behave exactly as before (those callers never opted
     *   in); the bit-perfect list leaves the file out, and playback refuses it with a plain
     *   reason — those are the callers that opted in.
     * TA3 (semantics): INV-DT-1 (the default is byte-identical — Assay, Loudness and
     *   PlaybackService are untouched) and INV-DT-3 / R2 (the bit-perfect scan and both
     *   playback arms opt in separately) of `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `the default call never throws on a structural reject, on either label route`() {
        val bad = dsf(blockSize = 8192)
        for (uri in listOf("file:///m/a.dsf", "content://media/external/audio/media/42")) {
            val info = parseDsdHeader(
                uriString = uri, displayName = "a", mimeType = null,
                openStream = Counting(bad).lambda(),
            )
            assertNull(uri, info)
        }
        assertFalse(
            "sanity: the fixture really is a DSF the strict parser refuses",
            runCatching { DsfContainerParser.parse(ByteArrayInputStream(bad)) }.isSuccess,
        )
    }

    // =========================================================================
    // R4 as amended (G2 correction, S-R2) — a sibling DSD magic routes by the bytes
    // =========================================================================

    /**
     * TA1 (what tested): Feeds a valid minimal DSDIFF (`FRM8`) under the `audio/x-dsf` MIME
     *   with the structural signal opted in; asserts the probe returns DFF-shaped stream info
     *   (DFF container, byte-interleaved, DSD64) and opened the stream exactly once.
     * TA2 (user-observable): A DSDIFF file whose tags or server mislabel it as DSF plays as
     *   DSD from its real bytes instead of being handed to a general-purpose decoder that
     *   would quietly play it down-converted.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` as amended at G2 — a
     *   magic mismatch against a SIBLING DSD magic routes by the real magic on the same single
     *   open (INV-DT-1: no second witness, no extra open); Charter §XI.1.
     */
    @Test
    fun `a DSF label on DSDIFF bytes routes to the DFF parser on the same single open`() {
        val counting = Counting(dff())
        val info = parseDsdHeader(
            uriString = "file:///music/x.dsf", displayName = "x.dsf", mimeType = "audio/x-dsf",
            openStream = counting.lambda(),
            rethrowStructuralReject = true,
        )
        assertNotNull("the FRM8 bytes must be witnessed despite the DSF label", info)
        assertEquals(SourceEnvelope.DFF, info!!.dsdContainer)
        assertEquals(DsdInterleaveMode.BYTE_INTERLEAVED, info.interleaveMode)
        assertEquals(DsdRate.DSD64, info.dsdRate)
        assertEquals("INV-DT-1: one open, no second witness", 1, counting.opens.get())
    }

    /**
     * TA1 (what tested): Feeds valid DSF bytes under a `.dff` display name (no MIME, numeric
     *   content URI) with the structural signal opted in; asserts DSF-shaped stream info (DSF
     *   container, block-per-channel, 4096-byte blocks, DSD64) and exactly one stream open.
     * TA2 (user-observable): A DSF file saved with the wrong `.dff` extension plays as DSD
     *   from its real bytes rather than being refused or played down-converted.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` as amended at G2 (sibling
     *   magic routes by the bytes) and INV-DT-1 (single open on the label path).
     */
    @Test
    fun `a DFF name on DSF bytes routes to the DSF parser on the same single open`() {
        val counting = Counting(dsf())
        val info = parseDsdHeader(
            uriString = "content://media/external/audio/media/42", displayName = "x.dff", mimeType = null,
            openStream = counting.lambda(),
            rethrowStructuralReject = true,
        )
        assertNotNull("the DSD magic must be witnessed despite the .dff name", info)
        assertEquals(SourceEnvelope.DSF, info!!.dsdContainer)
        assertEquals(DsdInterleaveMode.BLOCK_PER_CHANNEL, info.interleaveMode)
        assertEquals(4096, info.blockSizePerChannel)
        assertEquals(DsdRate.DSD64, info.dsdRate)
        assertEquals("INV-DT-1: one open, no second witness", 1, counting.opens.get())
    }

    /**
     * TA1 (what tested): Feeds `RIFF` bytes under a `.dsf` name with the structural signal
     *   opted in; asserts null and no exception. Then feeds a correctly labelled DSF under
     *   `audio/x-dsf`; asserts DSD64 and exactly one stream open.
     * TA2 (user-observable): A file that is simply not DSD, however it is named, is never
     *   reported as a malformed DSD container; a correctly labelled DSD file is read once and
     *   plays as it always did.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` as amended at G2 — a
     *   non-DSD magic under a DSD label stays plain null (it means "not DSD"), never
     *   structural; INV-DT-1 for a label that matches its bytes.
     */
    @Test
    fun `a non-DSD magic under a DSD label stays plain null, and a true label still takes one open`() {
        val riff = "RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(120)
        assertNull(
            "RIFF under .dsf is not DSD, not a refusal",
            parseDsdHeader(
                uriString = "file:///music/x.dsf", displayName = "x.dsf", mimeType = null,
                openStream = Counting(riff).lambda(),
                rethrowStructuralReject = true,
            ),
        )
        val counting = Counting(dsf())
        val info = parseDsdHeader(
            uriString = "file:///music/x.dsf", displayName = "x.dsf", mimeType = "audio/x-dsf",
            openStream = counting.lambda(),
        )
        assertEquals(DsdRate.DSD64, info?.dsdRate)
        assertEquals("a label that matches its bytes still takes exactly one open", 1, counting.opens.get())
    }

    // =========================================================================
    // N1 — a correctly labelled network PCM track is untouched (G2 correction, W8a)
    // =========================================================================

    /**
     * TA1 (what tested): Feeds `fLaC` bytes under `audio/flac` and `ID3` bytes under
     *   `audio/mpeg`, each with an extensionless HTTP URI, label trust withdrawn and the
     *   structural signal opted in; asserts null for both with exactly one stream open each
     *   (the sniff open only).
     * TA2 (user-observable): Ordinary FLAC and MP3 tracks streamed from a home server play
     *   exactly as before — the stricter DSD witness neither refuses them nor reads them twice.
     * TA3 (semantics): N1 of the G2 Veritas (Noosphericus) and INV-DT-5/6 of
     *   `campaign_rite_of_the_doubted_tongue.md` — the witness never fabricates DSD and costs a
     *   non-DSD network track one sniff read.
     */
    @Test
    fun `correctly labelled network FLAC and MP3 bytes stay null after a single sniff open`() {
        for ((label, magic) in listOf("audio/flac" to "fLaC", "audio/mpeg" to "ID3\u0003")) {
            val counting = Counting(magic.toByteArray(Charsets.ISO_8859_1) + ByteArray(120))
            val info = parseDsdHeader(
                uriString = extensionlessHttpUri, displayName = title, mimeType = label,
                openStream = counting.lambda(),
                trustPositiveLabels = false,
                rethrowStructuralReject = true,
            )
            assertNull("'$label' bytes are not DSD", info)
            assertEquals("'$label': the sniff open only", 1, counting.opens.get())
        }
    }

    // =========================================================================
    // Valid DST under opt-in (G2 correction, W11 — Conductus C2)
    // =========================================================================

    /**
     * TA1 (what tested): Builds a valid DST-compressed DSDIFF (CMPR `DST `, a DST chunk whose
     *   first sub-chunk is FRTE of size 6 with 100 frames at 75 frames/s) and probes it under
     *   a `.dff` label with the structural signal opted in; asserts non-null info whose
     *   compression type is `DST ` and container is DFF-DST, with no exception.
     * TA2 (user-observable): A well-formed DST-compressed DSDIFF album on the listener's device
     *   is recognised and plays through the Engine's DST decoder; the stricter witness does
     *   not mistake valid DST for a malformed container.
     * TA3 (semantics): INV-DT-5/6 of `campaign_rite_of_the_doubted_tongue.md` (stricter-or-equal,
     *   never refusing what is valid); DSDIFF 1.5 §5.4 (FRTE first in DST).
     */
    @Test
    fun `a valid DST-compressed DSDIFF under opt-in is admitted with its compression type, not refused`() {
        val bytes = DstDffSyntheticBuilder.build(numFrames = 100L, frameRate = 75)
        val info = parseDsdHeader(
            uriString = "file:///music/d.dff", displayName = "d.dff", mimeType = null,
            openStream = Counting(bytes).lambda(),
            rethrowStructuralReject = true,
        )
        assertNotNull("valid DST must be admitted, not refused", info)
        assertEquals("DST ", info!!.compressionType)
        assertEquals(SourceEnvelope.DFF_DST, info.dsdContainer)
        assertEquals(DsdRate.DSD64, info.dsdRate)
    }

    // =========================================================================
    // G2B (c) — implicit post-magic failures are structural
    // =========================================================================

    private fun subChunk(id: String, declaredSize: Long, body: ByteArray): ByteArray =
        id.toByteArray(Charsets.US_ASCII) + be64(declaredSize) + body

    private val validChnl: ByteArray by lazy {
        subChunk("CHNL", 2L, ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(2.toShort()).array())
    }
    private val validCmpr: ByteArray by lazy { subChunk("CMPR", 4L, "DSD ".toByteArray(Charsets.US_ASCII)) }
    private val validFs: ByteArray by lazy {
        subChunk("FS  ", 4L, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2_822_400).array())
    }

    /** A DSDIFF whose PROP chunk carries exactly the given sub-chunk byte runs, bent to violate one rule. */
    private fun dffWithProp(vararg subChunks: ByteArray): ByteArray {
        val propBody = "SND ".toByteArray(Charsets.US_ASCII) +
            subChunks.fold(ByteArray(0)) { acc, next -> acc + next }
        val prop = "PROP".toByteArray(Charsets.US_ASCII) + be64(propBody.size.toLong()) + propBody
        val data = "DSD ".toByteArray(Charsets.US_ASCII) + be64(64L) + ByteArray(64)
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + prop + data
        return "FRM8".toByteArray(Charsets.US_ASCII) + be64(formBody.size.toLong()) + formBody
    }

    private fun assertNullByDefaultAndStructuralOnOptIn(label: String, bytes: ByteArray) {
        assertNull(
            "$label: INV-DT-1, the default call still swallows to null",
            parseDsdHeader(
                uriString = "file:///music/a.dff", displayName = "a.dff", mimeType = null,
                openStream = Counting(bytes).lambda(),
            ),
        )
        try {
            parseDsdHeader(
                uriString = "file:///music/a.dff", displayName = "a.dff", mimeType = null,
                openStream = Counting(bytes).lambda(),
                rethrowStructuralReject = true,
            )
            fail("$label: opt-in must raise the typed structural reject, not a plain null")
        } catch (e: DsdStructuralRejectException) {
            val cause = e.cause
            assertTrue("$label: cause is the DSDIFF parser's own exception", cause is DffParseException)
            assertTrue("$label: and it is the structural kind", (cause as DffParseException).structural)
        }
    }

    /**
     * TA1 (what tested): Feeds a DSDIFF whose FS (sample-rate) property declares a 2-byte body
     *   instead of 4, under the structural opt-in; asserts the typed structural reject, and that
     *   the default call still returns null.
     * TA2 (user-observable): A DSD album whose container is damaged in its sample-rate field is
     *   refused with a visible reason instead of being silently handed to a general-purpose
     *   decoder that would play it down-converted.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` (a post-magic
     *   defect is a typed refusal, never a silent null) at G2B item (c); Charter section XI.1;
     *   INV-DT-1 for the default.
     */
    @Test
    fun `a DSDIFF whose FS property is shorter than four bytes is a structural reject`() {
        val bytes = dffWithProp(subChunk("FS  ", 2L, ByteArray(2)), validChnl, validCmpr)
        assertNullByDefaultAndStructuralOnOptIn("FS subSize=2", bytes)
    }

    /**
     * TA1 (what tested): Feeds a DSDIFF whose CHNL (channel-count) property declares a 1-byte
     *   body instead of at least 2 (plus its pad byte), under the structural opt-in; asserts the
     *   typed structural reject, and that the default call still returns null.
     * TA2 (user-observable): A DSD album damaged in its channel-count field is refused with a
     *   visible reason rather than quietly played down-converted by a fallback decoder.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B item (c);
     *   Charter section XI.1; INV-DT-1 for the default.
     */
    @Test
    fun `a DSDIFF whose CHNL property is shorter than two bytes is a structural reject`() {
        // subSize 1 is odd: the body is followed by one pad byte (DSDIFF even alignment).
        val bytes = dffWithProp(validFs, subChunk("CHNL", 1L, ByteArray(2)), validCmpr)
        assertNullByDefaultAndStructuralOnOptIn("CHNL subSize=1", bytes)
    }

    /**
     * TA1 (what tested): Feeds a DSDIFF whose FS property declares a negative size (-1) and
     *   another whose CMPR property declares a 3-byte body, under the structural opt-in;
     *   asserts each is the typed structural reject, and that the default call returns null.
     * TA2 (user-observable): A DSD album whose property sizes are nonsense is refused with a
     *   visible reason instead of being silently decoded to ordinary audio by a fallback.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B item (c);
     *   Charter section XI.1; INV-DT-1 for the default.
     */
    @Test
    fun `a DSDIFF with a negative or undersized property size is a structural reject`() {
        assertNullByDefaultAndStructuralOnOptIn(
            "FS subSize=-1",
            dffWithProp(subChunk("FS  ", -1L, ByteArray(0)), validChnl, validCmpr),
        )
        assertNullByDefaultAndStructuralOnOptIn(
            "CMPR subSize=3",
            dffWithProp(validFs, validChnl, subChunk("CMPR", 3L, ByteArray(4))),
        )
    }

    // =========================================================================
    // G2B (e) — the BufferedInputStream mark must not change what a local DFF yields
    // =========================================================================

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * A DSDIFF well under 8 KiB whose data chunk DECLARES far more audio than the file holds
     * (a truncated or still-downloading local file). The header chunks are intact.
     */
    private fun truncatedDataDff(declaredDataBytes: Long): ByteArray {
        val propBody = "SND ".toByteArray(Charsets.US_ASCII) + validFs + validChnl + validCmpr
        val prop = "PROP".toByteArray(Charsets.US_ASCII) + be64(propBody.size.toLong()) + propBody
        val data = "DSD ".toByteArray(Charsets.US_ASCII) + be64(declaredDataBytes) + ByteArray(64)
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + prop + data
        return "FRM8".toByteArray(Charsets.US_ASCII) + be64(formBody.size.toLong()) + formBody
    }

    /**
     * TA1 (what tested): Writes a sub-8-KiB DSDIFF whose data chunk declares 4 MB but holds 64
     *   bytes to a real file; probes it through the label-positive route with a plain
     *   file-input-stream opener, and probes the same file by handing the raw stream straight to
     *   the container parser; asserts both yield the same non-null stream info (sample rate,
     *   rate class, data size) and that the route-by-magic wrapper changed nothing.
     * TA2 (user-observable): A short or partly-copied local DSD file is still read and played
     *   the same way it always was; the new refusal of mislabelled or malformed DSD does not
     *   turn it away.
     * TA3 (semantics): INV-DT-1 of `campaign_rite_of_the_doubted_tongue.md` (the default
     *   path is byte-identical for local callers) at G2B item (e): the label route's single-open
     *   magic peek must add no buffering behaviour to the stream the parser reads.
     */
    @Test
    fun `a short local DSDIFF with an over-declared data chunk yields the same info through the label route as the raw stream`() {
        val file = tempFolder.newFile("short.dff")
        file.writeBytes(truncatedDataDff(declaredDataBytes = 4_000_000L))
        assertTrue("the fixture must sit under the 8 KiB buffer the peek once used", file.length() < 8192)

        val raw = java.io.FileInputStream(file).use { DffContainerParser.parse(it, fileSize = -1L).toStreamInfo() }
        val viaLabel = parseDsdHeader(
            uriString = "file:///music/short.dff", displayName = "short.dff", mimeType = null,
            openStream = { java.io.FileInputStream(file) },
        )
        assertNotNull("the label route must yield the info the raw stream yields", viaLabel)
        assertEquals(raw.sampleRateHz, viaLabel!!.sampleRateHz)
        assertEquals(raw.dsdRate, viaLabel.dsdRate)
        assertEquals(raw.dataSize, viaLabel.dataSize)
        assertEquals(raw.dataOffset, viaLabel.dataOffset)
    }

    // =========================================================================
    // G2B (f) — a WavPack-DSD header under a DSF label routes by its magic
    // =========================================================================

    /** A minimal WavPack 5 DSD64 block: 32-byte header plus ID_SAMPLE_RATE and ID_DSD_BLOCK sub-blocks. */
    private fun wavpackDsd64(): ByteArray {
        val srBlock = byteArrayOf(0x67, 0x02, (352800 and 0xFF).toByte(), ((352800 ushr 8) and 0xFF).toByte(),
            ((352800 ushr 16) and 0xFF).toByte(), 0)
        val dsdBlock = byteArrayOf(0x4E, 0x01, 0x00, 0)
        val body = srBlock + dsdBlock
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        header.put("wvpk".toByteArray(Charsets.US_ASCII))
        header.putInt(32 + body.size - 8)          // ck_size
        header.putShort(0x0410.toShort())          // version
        header.put(0); header.put(0)               // block_index / total_samples high bytes
        header.putInt((88_200L * 60L).toInt())     // total_samples low
        header.putInt(0)                           // block_index low
        header.putInt(1)                           // block_samples
        header.putInt((-0x80000000) or (15 shl 23)) // DSD flag + non-standard SRATE sentinel
        header.putInt(0)                           // crc
        return header.array() + body
    }

    /**
     * TA1 (what tested): Feeds a WavPack-DSD header (`wvpk` magic) under an `audio/x-dsf`
     *   label with the structural opt-in; asserts the returned info is the WavPack-DSD info
     *   (compression type `WVDSD`, DSD64) and that exactly one stream open occurred.
     * TA2 (user-observable): A WavPack DSD album whose tags or server call it DSF plays as the
     *   DSD it is, from its real bytes, instead of being refused by the wrong parser or handed
     *   to a general-purpose decoder that would play it down-converted.
     * TA3 (semantics): INV-DT-2 of `campaign_rite_of_the_doubted_tongue.md` (the bytes, not
     *   the label, name the container) and R4 as amended at G2 (a sibling DSD magic routes by
     *   the real magic on the same single open; no extra open); Charter section XI.1.
     */
    @Test
    fun `a WavPack-DSD header under a DSF label routes to the WavPack probe on the same single open`() {
        val counting = Counting(wavpackDsd64())
        val info = parseDsdHeader(
            uriString = "file:///music/x.dsf", displayName = "x.dsf", mimeType = "audio/x-dsf",
            openStream = counting.lambda(),
            rethrowStructuralReject = true,
        )
        assertNotNull("the wvpk bytes must be witnessed despite the DSF label", info)
        assertEquals("WVDSD", info!!.compressionType)
        assertEquals(DsdRate.DSD64, info.dsdRate)
        assertEquals("INV-DT-1: one open, no second witness", 1, counting.opens.get())
    }
}
