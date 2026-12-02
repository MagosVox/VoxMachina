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

package com.voxmachinaaudio.player.audio.flac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Front-preference / back-cover-exclusion tests for [FlacMetadataBlockWalker] —
 * Rite of the Trued Obverse, Gate 1 (TO-1).
 *
 * Prior to this rite the walker was first-PICTURE-block-wins, type bytes read but
 * never consulted for a selection decision (see the retired [FlacMetadataBlockWalkerTest]
 * `flac_picture_walker_two_picture_blocks_type3_upgrades_type0` case, updated by this same
 * rite). Post-rite selection: type-3 (Front Cover) always wins over any other capture;
 * absent a type-3, the first-seen non-type-4 block wins (pre-rite fallback shape);
 * type-4 (Back Cover) is NEVER captured — [FlacMetadataBlockWalker.FlacWalkResult.backPicturePresent]
 * records its presence for the GV-19 nullify decision instead.
 *
 * Fixture-building idioms mirror [FlacExtractorLeadingId3Test] / [FlacMetadataBlockWalkerTest].
 */
class FlacMetadataBlockWalkerFrontPreferenceTest {

    // -------------------------------------------------------------------------
    // FLAC container fixture helpers
    // -------------------------------------------------------------------------

    private fun encodeStreamInfo(sampleRate: Int = 44100): ByteArray {
        val b = ByteArray(34)
        val sr = sampleRate.toLong(); val ch = 1L; val bm1 = 15L; val ts = 44100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (ts shr 32)).toByte()
        b[14] = ((ts shr 24) and 0xFF).toByte()
        b[15] = ((ts shr 16) and 0xFF).toByte()
        b[16] = ((ts shr 8) and 0xFF).toByte()
        b[17] = (ts and 0xFF).toByte()
        return b
    }

    private fun be4(n: Int): ByteArray = byteArrayOf(
        ((n shr 24) and 0xFF).toByte(),
        ((n shr 16) and 0xFF).toByte(),
        ((n shr 8) and 0xFF).toByte(),
        (n and 0xFF).toByte(),
    )

    private fun blockHeader(type: Int, bodyLen: Int, isLast: Boolean): ByteArray {
        val hdr = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
        return byteArrayOf(
            hdr,
            ((bodyLen shr 16) and 0xFF).toByte(),
            ((bodyLen shr 8) and 0xFF).toByte(),
            (bodyLen and 0xFF).toByte(),
        )
    }

    /** Builds a FLAC §7.3.7 structured PICTURE block BODY (type + mime + desc + dims + image). */
    private fun buildPictureBody(imageBytes: ByteArray, mime: String = "image/jpeg", pictureType: Int): ByteArray {
        val mimeB = mime.toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(be4(pictureType))
        out.write(be4(mimeB.size)); out.write(mimeB)
        out.write(be4(0))  // no description
        out.write(ByteArray(16))  // width+height+depth+colors, all zero
        out.write(be4(imageBytes.size)); out.write(imageBytes)
        return out.toByteArray()
    }

    /**
     * Builds a malformed PICTURE block body: valid pictureType, but a mimeLen field
     * declaring far more bytes than remain in the block — the walker's mime-overflow
     * guard rejects the block and preserves any prior capture (used by case g).
     */
    private fun buildMalformedPictureBody(pictureType: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(pictureType))
        out.write(be4(Int.MAX_VALUE))  // mimeLen — clearly out of bounds
        out.write("image/jpeg".toByteArray(Charsets.US_ASCII))
        out.write(be4(0))
        out.write(ByteArray(16))
        out.write(be4(32))
        out.write(ByteArray(32))
        return out.toByteArray()
    }

    /** Builds STREAMINFO(not last) + PICTURE block(s). [pictures] appended in order, last one sealed. */
    private fun buildContainer(vararg pictures: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val si = encodeStreamInfo()
        out.write(blockHeader(0, si.size, isLast = pictures.isEmpty()))
        out.write(si)
        pictures.forEachIndexed { idx, body ->
            val isLast = idx == pictures.lastIndex
            out.write(blockHeader(6, body.size, isLast))
            out.write(body)
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // (a) back(4)-before-front(3): front's offset captured + backPicturePresent=true
    // -------------------------------------------------------------------------

    @Test
    fun `back before front — front offset captured, backPicturePresent true`() {
        val backImg = ByteArray(20) { 0x11.toByte() }
        val frontImg = ByteArray(30) { 0x22.toByte() }
        val bytes = buildContainer(
            buildPictureBody(backImg, pictureType = 4),
            buildPictureBody(frontImg, pictureType = 3),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals("front (type 3) must be captured despite arriving second", 30, result!!.pictureBodySize)
        assertTrue("backPicturePresent must be true — a type-4 block was observed", result.backPicturePresent)

        // Verify the captured bytes are actually the front image, not the back.
        val offset = result.pictureFileOffset!!.toInt()
        assertEquals(0x22.toByte(), bytes[offset])
    }

    // -------------------------------------------------------------------------
    // (b) front-before-back: front captured + backPicturePresent=true
    // -------------------------------------------------------------------------

    @Test
    fun `front before back — front captured, backPicturePresent true`() {
        val frontImg = ByteArray(30) { 0x33.toByte() }
        val backImg = ByteArray(20) { 0x44.toByte() }
        val bytes = buildContainer(
            buildPictureBody(frontImg, pictureType = 3),
            buildPictureBody(backImg, pictureType = 4),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals("front (type 3) must remain captured — a later type-4 must not overwrite it", 30, result!!.pictureBodySize)
        assertTrue(result.backPicturePresent)
        val offset = result.pictureFileOffset!!.toInt()
        assertEquals(0x33.toByte(), bytes[offset])
    }

    // -------------------------------------------------------------------------
    // (c) back-only: pictureFileOffset=null + backPicturePresent=true
    // -------------------------------------------------------------------------

    @Test
    fun `back only — pictureFileOffset null, backPicturePresent true`() {
        val backImg = ByteArray(20) { 0x55.toByte() }
        val bytes = buildContainer(buildPictureBody(backImg, pictureType = 4))

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertNull("a type-4-only file must never yield a captured front", result!!.pictureFileOffset)
        assertNull(result.pictureBodySize)
        assertTrue(result.backPicturePresent)
    }

    // -------------------------------------------------------------------------
    // (d) front-only: captured, backPicturePresent=false (byte-identical to pre-rite)
    // -------------------------------------------------------------------------

    @Test
    fun `front only — captured, backPicturePresent false, byte-identical to pre-rite offset`() {
        val frontImg = ByteArray(32) { it.toByte() }
        val bytes = buildContainer(buildPictureBody(frontImg, pictureType = 3))

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes), fileOffset = 0L)
        assertNotNull(result)
        // Same golden offset as the pre-rite single-PICTURE-block tests (magic 4 + STREAMINFO
        // 4+34 + PICTURE-header 4 = 46 bodyStartPos; cursor 42 for mime="image/jpeg") = 88.
        assertEquals(88L, result!!.pictureFileOffset)
        assertEquals(32, result.pictureBodySize)
        assertEquals(false, result.backPicturePresent)
    }

    // -------------------------------------------------------------------------
    // (e) type-0-only: first-seen fallback captured
    // -------------------------------------------------------------------------

    @Test
    fun `type-0 only — first-seen fallback captured`() {
        val img = ByteArray(16) { 0x66.toByte() }
        val bytes = buildContainer(buildPictureBody(img, pictureType = 0))

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(16, result!!.pictureBodySize)
        assertNotNull(result.pictureFileOffset)
        assertEquals(false, result.backPicturePresent)
    }

    // -------------------------------------------------------------------------
    // (f) type-0 then type-3: type-3 upgrades
    // -------------------------------------------------------------------------

    @Test
    fun `type-0 then type-3 — type-3 upgrades the earlier capture`() {
        val img0 = ByteArray(16) { 0x77.toByte() }
        val img3 = ByteArray(24) { 0x88.toByte() }
        val bytes = buildContainer(
            buildPictureBody(img0, pictureType = 0),
            buildPictureBody(img3, pictureType = 3),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals("type-3 must upgrade the earlier type-0 capture", 24, result!!.pictureBodySize)
        val offset = result.pictureFileOffset!!.toInt()
        assertEquals(0x88.toByte(), bytes[offset])
    }

    // -------------------------------------------------------------------------
    // (g) malformed later type-3 (bad bounds) after a valid type-0 capture: type-0 retained
    // -------------------------------------------------------------------------

    @Test
    fun `malformed later type-3 leaves the earlier valid type-0 capture intact`() {
        val img0 = ByteArray(16) { 0x99.toByte() }
        val bytes = buildContainer(
            buildPictureBody(img0, pictureType = 0),
            buildMalformedPictureBody(pictureType = 3),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(
            "the whole walk must still succeed — a malformed PICTURE block is skipped, not fatal",
            result,
        )
        assertEquals(
            "a failed upgrade attempt (malformed type-3) must leave the prior type-0 capture intact",
            16,
            result!!.pictureBodySize,
        )
        val offset = result.pictureFileOffset!!.toInt()
        assertEquals(0x99.toByte(), bytes[offset])
    }

    // -------------------------------------------------------------------------
    // (h) PHYSICAL stream truncation mid-header of a NON-FIRST PICTURE block
    //     (Gate-1 Veritas, Juris P2)
    // -------------------------------------------------------------------------

    /**
     * Distinct from case (g): case (g)'s mimeLen-overflow is a DECLARED-LENGTH LIE —
     * the block's own `bodyLen` is honest, only an inner field lies, and the walker's
     * bounds guard contains the damage to that one block (prior capture survives, the
     * whole walk still succeeds). This case is genuine PHYSICAL stream exhaustion —
     * `readExact(4)` for the PICTURE block's pictureType field
     * (`FlacMetadataBlockWalker.kt`'s `BLOCK_PICTURE` arm, `val typeHeader = stream
     * .readExact(4) ?: run { skipRemainder(); return null }`) returns null because the
     * stream simply ends. That `return null` aborts `walkInternal` entirely — a wider
     * blast radius than case (g)'s contained skip. This is the KNOWN, intended shape:
     * [FlacExtractor] never propagates a null walk result to a crash — it degrades to
     * its own null-armed [com.voxmachinaaudio.player.data.TrackMetadata] fallback
     * (Honor-or-fallthrough I3a) — so pinning this hard-abort here guards against a
     * future change silently widening or narrowing that contained blast radius.
     *
     * Gate-1 Veritas, Juris P2 — contained by FlacExtractor's never-null fallback contract.
     */
    @Test
    fun `physical stream truncation mid-header of a non-first PICTURE block hard-aborts the whole walk`() {
        val img0 = ByteArray(16) { 0x11.toByte() }
        val body1 = buildPictureBody(img0, pictureType = 0)
        // Declares the FULL body2 (>= 32 bytes, entering the structured-PICTURE-parse
        // path) but only its first 2 bytes are actually written before EOF.
        val declaredBody2 = buildPictureBody(ByteArray(40) { 0x22.toByte() }, pictureType = 3)

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val si = encodeStreamInfo()
        out.write(blockHeader(0, si.size, isLast = false))
        out.write(si)
        out.write(blockHeader(6, body1.size, isLast = false))
        out.write(body1)
        out.write(blockHeader(6, declaredBody2.size, isLast = true))
        out.write(declaredBody2.copyOfRange(0, 2))  // genuine physical truncation
        val bytes = out.toByteArray()

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        // Gate-1 Veritas, Juris P2 — contained by FlacExtractor's never-null fallback contract.
        assertNull(
            "physical mid-header truncation of a non-first PICTURE block is a hard abort " +
                "(walk returns null), NOT a contained per-block skip like case (g) — the " +
                "earlier valid type-0 capture is lost too. Pinned so a regression doesn't " +
                "silently change this blast radius.",
            result,
        )
    }

    // -------------------------------------------------------------------------
    // Pass-timing sanity (Gate-1 Veritas, Logis P2 — §6.4 ninth named case)
    // -------------------------------------------------------------------------

    /**
     * Structural cost-bound proxy for "pass-timing sanity" — deliberately NOT
     * wall-clock (inherently flaky in CI). Proves the walk over a multi-picture FLAC
     * (both a back AND a front PICTURE block, forcing the walker to visit and parse
     * BOTH blocks' structured headers to resolve front-preference) reads only the
     * metadata-CHAIN bytes — header fields (type/mimeLen/mime/descLen/dims/
     * imageDataLen) — and never materializes either 4 MiB image payload via
     * individual [java.io.InputStream.read] calls. Image bytes are advanced via
     * [java.io.InputStream.skip] instead, tracked separately by [CountingInputStream].
     *
     * Mirrors [FlacMetadataBlockWalkerTest]'s `flac_picture_walker_no_full_body_read_
     * on_large_payload` Assertion C, widened to the two-block front-preference walk
     * this rite introduced (that pre-existing test only proves the single-block case).
     */
    @Test
    fun `pass-timing sanity — two-picture walk never materializes either image payload`() {
        val backImg = ByteArray(4 * 1024 * 1024) { 0x11.toByte() }   // 4 MiB
        val frontImg = ByteArray(4 * 1024 * 1024) { 0x22.toByte() }  // 4 MiB
        val bytes = buildContainer(
            buildPictureBody(backImg, pictureType = 4),
            buildPictureBody(frontImg, pictureType = 3),
        )

        val counter = CountingInputStream(ByteArrayInputStream(bytes))
        val result = FlacMetadataBlockWalker.walk(counter, fileOffset = 0L)

        assertNotNull("walk must succeed over the full 8 MiB two-picture container", result)
        assertEquals(
            "front must still be correctly resolved across both blocks",
            frontImg.size,
            result!!.pictureBodySize,
        )
        assertTrue(result.backPicturePresent)

        // The load-bearing bound: total bytes delivered via individual read() calls
        // (header parsing only) must stay well under 1 KiB, even though the walker
        // inspected two ~4 MiB PICTURE blocks' worth of structure (8 MiB total body).
        // A regression that materializes either image body via a bulk readExact(N)
        // call would push this well past the 1 KiB ceiling.
        assertTrue(
            "individual read() calls must total < 1 KiB (header-only parsing across " +
                "BOTH picture blocks); got ${counter.readCallBytes} bytes — an image " +
                "payload may have been materialized",
            counter.readCallBytes < 1024L,
        )
    }

    /**
     * Counting [java.io.InputStream] wrapper — tracks bytes delivered via [read] calls
     * separately from bytes advanced via [skip], so a caller can prove a "header walk,
     * body skipped" claim. Mirrors [FlacMetadataBlockWalkerTest]'s `CountingInputStream`.
     */
    // -------------------------------------------------------------------------
    // Rite of the Trued Obverse, Gate 2 — back-slot (pictureFileOffsetBack /
    // pictureBodySizeBack) capture tests.
    // -------------------------------------------------------------------------

    @Test
    fun `gate 2 — back before front, both slots captured independently`() {
        val backImg = ByteArray(20) { 0x11.toByte() }
        val frontImg = ByteArray(30) { 0x22.toByte() }
        val bytes = buildContainer(
            buildPictureBody(backImg, pictureType = 4),
            buildPictureBody(frontImg, pictureType = 3),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(30, result!!.pictureBodySize)
        assertEquals(20, result.pictureBodySizeBack)
        assertNotNull(result.pictureFileOffsetBack)
        val backOffset = result.pictureFileOffsetBack!!.toInt()
        assertEquals(0x11.toByte(), bytes[backOffset])
        val frontOffset = result.pictureFileOffset!!.toInt()
        assertEquals(0x22.toByte(), bytes[frontOffset])
    }

    @Test
    fun `gate 2 — front before back, both slots captured independently`() {
        val frontImg = ByteArray(30) { 0x33.toByte() }
        val backImg = ByteArray(20) { 0x44.toByte() }
        val bytes = buildContainer(
            buildPictureBody(frontImg, pictureType = 3),
            buildPictureBody(backImg, pictureType = 4),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals(30, result!!.pictureBodySize)
        assertEquals(20, result.pictureBodySizeBack)
        val backOffset = result.pictureFileOffsetBack!!.toInt()
        assertEquals(0x44.toByte(), bytes[backOffset])
    }

    @Test
    fun `gate 2 — back-only, back captured and front stays null`() {
        val backImg = ByteArray(20) { 0x55.toByte() }
        val bytes = buildContainer(buildPictureBody(backImg, pictureType = 4))

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertNull(result!!.pictureFileOffset)
        assertNull(result.pictureBodySize)
        assertEquals(20, result.pictureBodySizeBack)
        val backOffset = result.pictureFileOffsetBack!!.toInt()
        assertEquals(0x55.toByte(), bytes[backOffset])
    }

    @Test
    fun `gate 2 — malformed back block leaves back slot null without disturbing front`() {
        val frontImg = ByteArray(16) { 0x66.toByte() }
        val bytes = buildContainer(
            buildPictureBody(frontImg, pictureType = 3),
            buildMalformedPictureBody(pictureType = 4),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(
            "the whole walk must still succeed — a malformed back PICTURE block is skipped, not fatal",
            result,
        )
        assertEquals(16, result!!.pictureBodySize)
        assertNull("a malformed back block must never yield a captured back offset", result.pictureFileOffsetBack)
        assertNull(result.pictureBodySizeBack)
        // backPicturePresent still fires — the type byte itself parsed fine before the
        // structured body failed the bounds guard.
        assertTrue(result.backPicturePresent)
    }

    // -------------------------------------------------------------------------
    // Gate 2 Veritas cure round, Logis [P2] — back-slot variant of case (g): a
    // malformed FIRST back block, followed by a LATER VALID back block, must let
    // the later one capture (the malformed attempt never sets pictureFileOffsetBack,
    // so the back slot stays eligible for the next type-4 block — unlike case (g)'s
    // front-slot semantics, where a valid EARLIER capture is preserved against a
    // LATER malformed attempt).
    // -------------------------------------------------------------------------

    @Test
    fun `gate 2 — malformed back block followed by a later VALID back block — the later one captures`() {
        val frontImg = ByteArray(16) { 0x22.toByte() }
        val validBackImg = ByteArray(24) { 0xAA.toByte() }
        val bytes = buildContainer(
            buildPictureBody(frontImg, pictureType = 3),
            buildMalformedPictureBody(pictureType = 4),
            buildPictureBody(validBackImg, pictureType = 4),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals("front is unaffected by the back-slot back-and-forth", 16, result!!.pictureBodySize)
        assertEquals(
            "the malformed first back block must never capture — the LATER valid back " +
                "block must, since the back slot stayed eligible (unlike the front's " +
                "preserve-earlier-valid-capture semantics)",
            24,
            result.pictureBodySizeBack,
        )
        val backOffset = result.pictureFileOffsetBack!!.toInt()
        assertEquals(0xAA.toByte(), bytes[backOffset])
        assertTrue(result.backPicturePresent)
    }

    @Test
    fun `gate 2 — second back block does not upgrade the first (first-seen wins)`() {
        val back1 = ByteArray(20) { 0x77.toByte() }
        val back2 = ByteArray(24) { 0x88.toByte() }
        val bytes = buildContainer(
            buildPictureBody(back1, pictureType = 4),
            buildPictureBody(back2, pictureType = 4),
        )

        val result = FlacMetadataBlockWalker.walk(ByteArrayInputStream(bytes))
        assertNotNull(result)
        assertEquals("first-seen back block wins, mirrors front's first-seen fallback", 20, result!!.pictureBodySizeBack)
        val backOffset = result.pictureFileOffsetBack!!.toInt()
        assertEquals(0x77.toByte(), bytes[backOffset])
    }

    private class CountingInputStream(private val delegate: java.io.InputStream) : java.io.InputStream() {
        var readCallBytes: Long = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) readCallBytes++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) readCallBytes += n
            return n
        }

        override fun skip(n: Long): Long = delegate.skip(n)
    }
}
