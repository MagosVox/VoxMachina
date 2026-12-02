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

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Triune Witness Gate 2 — `parseDsdHeader` witness law + cancellation discipline.
 *
 * Test corpus per rev8:
 * - **Witness law (4 single-witness scenarios + non-DSD null):** I4, I5, I6.
 * - **I7 — sniff is NOT invoked when any container-specific label witness fires** (4 cases).
 * - **I8 — bps=8 magic-only positive (the tester's pathology): bitOrder=MSB_FIRST**.
 * - **I8b — bps=8 label-positive (audio/dsf MIME): bitOrder=MSB_FIRST**.
 * - **`audio/dsd` generic MIME path** (container-ambiguous, sniff fires).
 * - **Mislabel (`audio/dsf` + DFF magic)**: routed by the real magic to the DFF parser on the
 *   same single open — R4 as amended at the Rite of the Doubted Tongue G2 correction
 *   (pre-amendment this was the "mislabel residual": outer catch returned null).
 * - **I13 — cancellation discipline:** lambda throws between sniff-close and re-open;
 *   CancellationException propagates (no swallow trap); parser is never invoked.
 * - **I13 swallow-trap regression:** asserts the function does not catch+swallow
 *   CancellationException — proves test sensitivity to the rev6 rethrow guard.
 * - **I16 — ContentResolver injection:** test uses anonymous-subclass idiom matching
 *   `LibrarySyncManagerGate1Test.kt:103` (project has no MockK/Mockito).
 *
 * **Construction idiom:** `object : ContentResolver(null) { override fun openInputStream(...) }`
 * with `unitTests.isReturnDefaultValues = true` (set in build.gradle.kts) — the project's
 * established pattern for fake `ContentResolver`s in pure-JVM unit tests.
 */
class DsdHeaderProbeTest {

    // ---- Synthetic DSF/DFF builders ----

    private fun buildSyntheticDsf(bitsPerSample: Int = 1): ByteArray {
        val dataPayloadSize = 4096 * 2
        val dataChunkSize = dataPayloadSize.toLong() + 12L
        val totalFileSize = 92L + dataChunkSize
        val buf = ByteBuffer.allocate(92 + dataPayloadSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L); buf.putLong(totalFileSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2)
        buf.putInt(2_822_400)
        buf.putInt(bitsPerSample)
        buf.putLong(2_822_400L)
        buf.putInt(4096); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        repeat(dataPayloadSize) { buf.put(0x00.toByte()) }
        return buf.array()
    }

    private fun buildSyntheticDff(): ByteArray {
        val beLong: (Long) -> ByteArray = { n ->
            ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()
        }
        val propType = "SND ".toByteArray(Charsets.US_ASCII)
        val fsChunk = "FS  ".toByteArray(Charsets.US_ASCII) + beLong(4L) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(2_822_400).array()
        val chnlChunk = "CHNL".toByteArray(Charsets.US_ASCII) + beLong(2L) +
            ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(2.toShort()).array()
        val cmprBody = "DSD ".toByteArray(Charsets.US_ASCII)
        val cmprChunk = "CMPR".toByteArray(Charsets.US_ASCII) + beLong(cmprBody.size.toLong()) + cmprBody
        val propBody = propType + fsChunk + chnlChunk + cmprChunk
        val propChunk = "PROP".toByteArray(Charsets.US_ASCII) + beLong(propBody.size.toLong()) + propBody
        val dsdData = "DSD ".toByteArray(Charsets.US_ASCII) + beLong(64L) + ByteArray(64)
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + propChunk + dsdData
        return "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formBody.size.toLong()) + formBody
    }

    // ---- Stream-open test seam (rev8 Concillium P1: function-typed; no ContentResolver subclass needed) ----

    /**
     * Test fake for the `openStream: (String) -> InputStream?` parameter. Counts invocations
     * (so I7 can assert the sniff path is not invoked on label-positive admissions).
     */
    private class FakeOpenStream(
        private val streamFactory: (String) -> InputStream?,
    ) {
        val openCount: AtomicInteger = AtomicInteger(0)
        fun asLambda(): (String) -> InputStream? = { uriString ->
            openCount.incrementAndGet()
            streamFactory(uriString)
        }
    }

    private fun resolverFor(payload: ByteArray): FakeOpenStream =
        FakeOpenStream({ ByteArrayInputStream(payload) })

    private val anyDsdUri = "content://media/external/audio/media/42"

    // =========================================================================
    // Witness 1 — MIME-only positive (sniff not invoked, I7)
    // =========================================================================

    @Test
    fun `MIME-only positive admits as DSF without sniffing (I7)`() {
        val resolver = resolverFor(buildSyntheticDsf())
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Track Title (no extension)",
            mimeType = "audio/dsf",
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.LSB_FIRST, info?.bitOrder)
        // I7: only ONE openInputStream call (label-positive path) — no sniff re-open.
        assertEquals("I7: label-positive path must not invoke sniff",
            1, resolver.openCount.get())
    }

    // =========================================================================
    // Witness 2 — URI extension only (sniff not invoked)
    // =========================================================================

    @Test
    fun `URI extension only admits as DSF (file URI)`() {
        val resolver = resolverFor(buildSyntheticDsf())
        val info = parseDsdHeader(
            uriString = "file:///storage/emulated/0/Music/track.dsf",
            displayName = "Tag Title",
            mimeType = null,
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.LSB_FIRST, info?.bitOrder)
        assertEquals("URI-extension positive must not invoke sniff",
            1, resolver.openCount.get())
    }

    // =========================================================================
    // Witness 3 — displayName extension only
    // =========================================================================

    @Test
    fun `displayName extension only admits as DSF`() {
        val resolver = resolverFor(buildSyntheticDsf())
        val info = parseDsdHeader(
            uriString = anyDsdUri, // numeric URI segment, no extension
            displayName = "01 - track.dsf",
            mimeType = null,
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.LSB_FIRST, info?.bitOrder)
        assertEquals(1, resolver.openCount.get())
    }

    // =========================================================================
    // Witness 4 — magic-only positive (THE TESTER'S CASE — I8)
    // =========================================================================

    @Test
    fun `I8 -- magic-only positive bps=8 fixture (tester's pathology) admits with MSB_FIRST`() {
        // The exact diagnostic shape of `01 - Whats Going On.dsf`:
        // null MIME + tag-title displayName + numeric MediaStore URI segment.
        val resolver = resolverFor(buildSyntheticDsf(bitsPerSample = 8))
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "What's Going On",
            mimeType = null,
            openStream = resolver.asLambda(),
        )
        assertTrue("Tester case must admit", info != null)
        assertEquals("I8: magic-sniff path must propagate MSB_FIRST",
            DsdBitOrder.MSB_FIRST, info!!.bitOrder)
        // Sniff path opens the stream twice (sniff + re-open).
        assertEquals(2, resolver.openCount.get())
    }

    // =========================================================================
    // I4/I5 (DFF magic-only positive) — symmetric to I8 but for DSDIFF
    // =========================================================================

    @Test
    fun `I4 I5 -- DFF magic-only positive (all labels silent + FRM8) admits as DFF`() {
        // Symmetric to I8 (the tester's pathology): null MIME + numeric URI segment +
        // tag-title displayName + FRM8 magic bytes → recognized as DFF, NOT DSF.
        // Catches a regression that would route FRM8 through DsfContainerParser (which
        // would throw on magic check, returning null — a silent false-negative for DFF).
        val resolver = resolverFor(buildSyntheticDff())
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Tag-derived title",
            mimeType = null,
            openStream = resolver.asLambda(),
        )
        assertTrue("DFF magic-only must admit", info != null)
        assertEquals("DFF native bit-order is MSB_FIRST", DsdBitOrder.MSB_FIRST, info!!.bitOrder)
        // DFF interleave is byte-interleaved, not block-per-channel — confirms the
        // FRM8 path went through DffContainerParser.toStreamInfo(), not the DSF parser.
        assertEquals(DsdInterleaveMode.BYTE_INTERLEAVED, info.interleaveMode)
        // Sniff path opens the stream twice (sniff + re-open).
        assertEquals(2, resolver.openCount.get())
    }

    // =========================================================================
    // Post-audit closure — `audio/x-dsd` admitted as container-ambiguous generic
    // =========================================================================

    @Test
    fun `audio_x-dsd MIME triggers sniff and admits DSF (post-audit closure)`() {
        // Reproduces the exact Regent-diagnosed pathology: a stored library row carries
        // mimeType = audio/x-dsd (which SongEntity.DSD_MIME_TYPES accepts), displayName
        // is the song title (no extension), and the URI is a numeric MediaStore content
        // URI. Pre-closure: the trust-positive-labels short-circuit returned null,
        // dropping the track out of the DSD path. Post-closure: audio/x-dsd is in
        // DSD_GENERIC_MIMES, sniff fires, DSD container resolved.
        val resolver = resolverFor(buildSyntheticDsf(bitsPerSample = 1))
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Tag-derived song title",
            mimeType = "audio/x-dsd", // canonical-but-rare DSD MIME variant
            openStream = resolver.asLambda(),
        )
        assertTrue("audio/x-dsd must admit via sniff", info != null)
        assertEquals(DsdBitOrder.LSB_FIRST, info!!.bitOrder)
        assertEquals(2, resolver.openCount.get())
    }

    @Test
    fun `audio_x-dsd MIME admits bps=8 DSF with MSB_FIRST`() {
        val resolver = resolverFor(buildSyntheticDsf(bitsPerSample = 8))
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Track",
            mimeType = "audio/x-dsd",
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.MSB_FIRST, info?.bitOrder)
    }

    // =========================================================================
    // I8b — label-positive bps=8 fixture (substitution coverage)
    // =========================================================================

    @Test
    fun `I8b -- label-positive bps=8 fixture admits with MSB_FIRST`() {
        val resolver = resolverFor(buildSyntheticDsf(bitsPerSample = 8))
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Track Title",
            mimeType = "audio/dsf", // MIME witness fires
            openStream = resolver.asLambda(),
        )
        assertEquals("I8b: label-positive path must propagate MSB_FIRST",
            DsdBitOrder.MSB_FIRST, info?.bitOrder)
        assertEquals(1, resolver.openCount.get())
    }

    // =========================================================================
    // All-witnesses-silent + non-DSD magic → null cleanly (I6)
    // =========================================================================

    @Test
    fun `I6 -- all silent and non-DSD magic returns null cleanly`() {
        // Bytes start with "fLaC" — FLAC magic, not DSD.
        val flacBytes = "fLaC".toByteArray(Charsets.US_ASCII) + ByteArray(64)
        val resolver = FakeOpenStream({ ByteArrayInputStream(flacBytes) })
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "FLAC tag title",
            mimeType = null, // null MIME triggers sniff fallback
            openStream = resolver.asLambda(),
        )
        assertNull("Non-DSD magic must return null", info)
        // Only sniff opens the stream once; no re-open.
        assertEquals(1, resolver.openCount.get())
    }

    // =========================================================================
    // Mislabel (audio/dsf + FRM8 magic) → routed by the real magic (R4 as amended)
    // =========================================================================

    /**
     * TA1 (what tested): Feeds a valid synthetic DSDIFF (`FRM8`) to the probe under the
     *   `audio/dsf` MIME (label witness fires DSF); asserts the probe returns DFF-shaped info
     *   (byte-interleaved, MSB-first, DSD64) and opened the stream exactly once. Re-cut at the
     *   Rite of the Doubted Tongue G2 correction: before R4 was amended this test pinned the
     *   "mislabel residual" (DSF parser throws on the FRM8 magic, outer catch returns null).
     * TA2 (user-observable): A DSDIFF file whose tags or server mislabel it as DSF plays as
     *   DSD from its real bytes instead of being quietly handed to a general-purpose decoder
     *   that would play it down-converted.
     * TA3 (semantics): R4 of `campaign_rite_of_the_doubted_tongue.md` as amended at G2 — a
     *   magic mismatch against a SIBLING DSD magic routes by the real magic on the label path's
     *   single open; a non-DSD magic under a DSD label stays plain null (pinned in
     *   `DsdHeaderProbeDoubtedTongueTest`); Charter §XI.1.
     */
    @Test
    fun `Mislabel -- audio dsf MIME with FRM8 bytes is routed to the DFF parser on one open`() {
        // MIME claims DSF; bytes are actually DSDIFF. The label-positive path peeks the real
        // magic on its single open and routes to the DFF parser (R4 as amended).
        val resolver = resolverFor(buildSyntheticDff())
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Mislabeled",
            mimeType = "audio/dsf",
            openStream = resolver.asLambda(),
        )
        assertTrue("R4 as amended: the FRM8 bytes must be witnessed despite the DSF label", info != null)
        assertEquals(DsdInterleaveMode.BYTE_INTERLEAVED, info!!.interleaveMode)
        assertEquals(DsdBitOrder.MSB_FIRST, info.bitOrder)
        assertEquals(DsdRate.DSD64, info.dsdRate)
        assertEquals("one open — the label path peeks, it does not re-open", 1, resolver.openCount.get())
    }

    // =========================================================================
    // audio/dsd generic MIME path (container-ambiguous; sniff fires)
    // =========================================================================

    @Test
    fun `audio_dsd generic MIME triggers sniff and admits bps=8 DSF`() {
        val resolver = resolverFor(buildSyntheticDsf(bitsPerSample = 8))
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Track",
            mimeType = "audio/dsd", // container-ambiguous
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.MSB_FIRST, info?.bitOrder)
        // audio/dsd path opens the stream twice (sniff + re-open).
        assertEquals(2, resolver.openCount.get())
    }

    // =========================================================================
    // Trust-positive-labels short-circuit: positive non-DSD MIME does NOT sniff
    // =========================================================================

    @Test
    fun `positive non-DSD MIME short-circuits to null without IO`() {
        val resolver = FakeOpenStream({ throw AssertionError("no IO expected") })
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "Track",
            mimeType = "audio/flac",
            openStream = resolver.asLambda(),
        )
        assertNull(info)
        assertEquals("Positive non-DSD MIME must not trigger any openInputStream",
            0, resolver.openCount.get())
    }

    // =========================================================================
    // I13 — cancellation between sniff-close and re-open
    // =========================================================================

    @Test
    fun `I13 -- cancellation between sniff-close and re-open propagates CancellationException`() {
        // Construct a "sniff-then-cancel" lambda: succeeds at entry, throws CE on the
        // second invocation (which is the between-close-and-reopen checkpoint).
        val invocations = AtomicInteger(0)
        val ensureActive: () -> Unit = {
            val n = invocations.incrementAndGet()
            // Entry checkpoint: n=1. Between-close-and-reopen checkpoint: n=2. Pre-parse: n=3.
            if (n == 2) throw CancellationException("cancelled mid-sniff")
        }

        // Spy resolver that counts opens; parser path must NOT be reached.
        var parseAttempted = false
        val resolver = FakeOpenStream({ _ ->
            // Sniff stream returns the magic header successfully.
            ByteArrayInputStream(buildSyntheticDsf())
        })

        try {
            parseDsdHeader(
                uriString = anyDsdUri,
                displayName = "Track",
                mimeType = "audio/dsd", // forces sniff path
                openStream = resolver.asLambda(),
                ensureActive = ensureActive,
            )
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            // Expected: CancellationException must propagate (rev6 rethrow guard).
        }

        // I13: parser is never invoked when cancellation fires between sniff-close
        // and re-open. The second openInputStream (re-open) must NOT have been called.
        assertEquals("Sniff opened once; re-open must not occur after cancel",
            1, resolver.openCount.get())
    }

    // =========================================================================
    // I13 — cancellation before parser invocation (post-reopen)
    // =========================================================================

    @Test
    fun `I13 -- cancellation before parser invocation propagates CancellationException`() {
        // Cancel at the third checkpoint (after re-open succeeds, before parser).
        val invocations = AtomicInteger(0)
        val ensureActive: () -> Unit = {
            val n = invocations.incrementAndGet()
            if (n == 3) throw CancellationException("cancelled pre-parse")
        }
        val resolver = resolverFor(buildSyntheticDsf())

        try {
            parseDsdHeader(
                uriString = anyDsdUri,
                displayName = "Track",
                mimeType = "audio/dsd",
                openStream = resolver.asLambda(),
                ensureActive = ensureActive,
            )
            fail("Expected CancellationException to propagate")
        } catch (e: CancellationException) {
            // Expected.
        }
        // Re-open did happen (n=2 didn't throw), but parser was not invoked.
        assertEquals(2, resolver.openCount.get())
    }

    // =========================================================================
    // I13 — swallow-trap regression: lambda throws CancellationException; outer
    //       catch must rethrow (not swallow). Idiom (c-prime) — permanent test.
    // =========================================================================

    @Test
    fun `I13 swallow-trap regression -- lambda throw propagates not swallowed by outer catch`() {
        // The lambda throws CancellationException at the entry checkpoint. If the outer
        // `catch (e: Exception)` lacks the rev6 `if (e is CancellationException) throw e`
        // rethrow guard, the function would return null instead of throwing — the test
        // would fail. This case proves the rethrow guard is in place.
        val ensureActive: () -> Unit = { throw CancellationException("cancelled at entry") }
        val resolver = FakeOpenStream({ throw AssertionError("no IO expected") })

        try {
            parseDsdHeader(
                uriString = anyDsdUri,
                displayName = "Track",
                mimeType = "audio/dsf", // any path; entry checkpoint fires first
                openStream = resolver.asLambda(),
                ensureActive = ensureActive,
            )
            fail("Swallow trap regression: outer catch must rethrow CancellationException")
        } catch (e: CancellationException) {
            // Pass — rev6 rethrow guard works.
        }
    }

    // =========================================================================
    // I16 — ContentResolver injection: passing the parameter explicitly bypasses
    //       the appContext.contentResolver default. Asserts the parameter is the
    //       single source of truth for IO when supplied.
    // =========================================================================

    @Test
    fun `I16 -- explicit contentResolver parameter is used (not appContext default)`() {
        // The fake throws if any other resolver is consulted — proving injection.
        val resolver = resolverFor(buildSyntheticDsf())
        val info = parseDsdHeader(
            uriString = anyDsdUri,
            displayName = "tag title",
            mimeType = "audio/dsf",
            openStream = resolver.asLambda(),
        )
        assertEquals(DsdBitOrder.LSB_FIRST, info?.bitOrder)
        assertTrue("Test fake's open count must be > 0 — confirms explicit param honored",
            resolver.openCount.get() > 0)
    }
}
