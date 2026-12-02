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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Witnessed Channel Order — Gate 1 proof: [DffContainerParser] witnesses the
 * CHNL chunk's declared `numChannels × 4CC` channel-ID list per DSDIFF Philips 1.5 §3.2.2.
 *
 * Covers the parser's own witnessing half of Gate 1 (distinct from resolver correctness,
 * covered by `DsdiffChannelOrderResolverTest`):
 *  - a well-sized CHNL body (count + full 4CC list) yields the declared ID list.
 *  - a short/malformed body (fewer bytes than `numChannels × 4` demands) FAIL-SOFTS to
 *    `null` rather than throwing — Gate 1 is strictly additive to the data model; a hard
 *    reject here would be a live-admission regression (see the CHNL-branch KDoc).
 */
class DffContainerParserChannelIdTest {

    private fun beLong(n: Long): ByteArray = ByteBuffer.allocate(8)
        .order(ByteOrder.BIG_ENDIAN).putLong(n).array()

    private fun beShort(n: Int): ByteArray = ByteBuffer.allocate(2)
        .order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()

    /**
     * Build a minimal valid DFF whose CHNL chunk body is [chnlBody] verbatim (count +
     * however many/few ID bytes the caller supplies — lets counterexamples under- or
     * over-supply ID bytes relative to the declared count).
     */
    private fun buildDffWithChnlBody(
        chnlBody: ByteArray,
        sampleRateHz: Int = 2_822_400,
        dataPayload: ByteArray = ByteArray(64),
    ): ByteArray {
        val propType = "SND ".toByteArray(Charsets.US_ASCII)
        val fsChunk = "FS  ".toByteArray(Charsets.US_ASCII) + beLong(4L) +
            ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(sampleRateHz).array()
        val chnlChunk = "CHNL".toByteArray(Charsets.US_ASCII) + beLong(chnlBody.size.toLong()) + chnlBody
        val cmprChunkBody = "DSD ".toByteArray(Charsets.US_ASCII)
        val cmprChunk = "CMPR".toByteArray(Charsets.US_ASCII) + beLong(cmprChunkBody.size.toLong()) +
            cmprChunkBody
        val propBody = propType + fsChunk + chnlChunk + cmprChunk
        val propChunk = "PROP".toByteArray(Charsets.US_ASCII) + beLong(propBody.size.toLong()) + propBody
        val dsdDataChunk = "DSD ".toByteArray(Charsets.US_ASCII) + beLong(dataPayload.size.toLong()) +
            dataPayload
        val formBody = "DSD ".toByteArray(Charsets.US_ASCII) + propChunk + dsdDataChunk
        return "FRM8".toByteArray(Charsets.US_ASCII) + beLong(formBody.size.toLong()) + formBody
    }

    @Test
    fun `well-sized CHNL body yields the declared 4CC list in file order`() {
        val ids = listOf("MLFT", "MRGT", "LS  ", "RS  ", "C   ", "LFE ")
        val chnlBody = beShort(ids.size) + ids.joinToString("") { it }.toByteArray(Charsets.US_ASCII)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())

        assertEquals(ids.size, metadata.channelCount)
        assertEquals(ids, metadata.declaredChannelIds)
    }

    @Test
    fun `short CHNL body -- fewer ID bytes than declared count -- fail-softs to null`() {
        // Declares 6 channels but only supplies 2 full 4CC IDs (8 bytes) worth of body.
        val chnlBody = beShort(6) +
            "SLFT".toByteArray(Charsets.US_ASCII) + "SRGT".toByteArray(Charsets.US_ASCII)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())

        // Parser must NOT throw -- fail-soft, not fail-closed (Gate 1 zero-regression).
        assertEquals(6, metadata.channelCount)
        assertNull(metadata.declaredChannelIds)
    }

    @Test
    fun `CHNL body with count-only (no ID bytes at all) fail-softs to null`() {
        val chnlBody = beShort(2)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())

        assertEquals(2, metadata.channelCount)
        assertNull(metadata.declaredChannelIds)
    }

    @Test
    fun `stereo CHNL with well-formed 2-channel ID list yields the declared list`() {
        val ids = listOf("SLFT", "SRGT")
        val chnlBody = beShort(ids.size) + ids.joinToString("") { it }.toByteArray(Charsets.US_ASCII)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())

        assertEquals(2, metadata.channelCount)
        assertEquals(ids, metadata.declaredChannelIds)
    }

    /**
     * P0 REOPENED FIX end-to-end proof (Magos Errant find, Senioris-verified
     * 2026-07-30): a spec-conformant STEREO DSDIFF CHNL body (`SLFT`,`SRGT` — legal
     * per DSDIFF Philips 1.5 §3.2.2) parses cleanly to `declaredChannelIds=["SLFT",
     * "SRGT"]` (proven above), and — the seam this fix closes — resolving THAT
     * exact parsed list must yield `null`, never `Refused`. Before the count-gate
     * fix, this resolve call returned `Refused(LAYOUT_DECLARED_NONCANONICAL)`
     * because [RECOGNIZED_LAYOUTS][com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver]
     * has no 2-channel entry, which threw
     * [com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderRefusedException]
     * at the reorder-wrap site and refused to play EVERY stereo DSDIFF file whose
     * CHNL declares its roles — the production regression this test proves fixed.
     */
    @Test
    fun `stereo CHNL parses then resolves to null -- the P0 regression, fixed`() {
        val ids = listOf("SLFT", "SRGT")
        val chnlBody = beShort(ids.size) + ids.joinToString("") { it }.toByteArray(Charsets.US_ASCII)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertEquals(listOf("SLFT", "SRGT"), metadata.declaredChannelIds)

        val resolution = com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver
            .resolve(metadata.declaredChannelIds)
        assertNull(
            "a spec-conformant stereo CHNL declaration must resolve to null, never Refused " +
                "-- there is no 2-channel layout for this resolver to witness or refuse",
            resolution,
        )
    }

    /**
     * Gate 3 hardening: a WELL-FORMED CHNL body (correct byte count, no truncation) whose
     * 4CC bytes simply don't spell a recognized speaker-position identifier -- e.g. a
     * hand-authored or non-conformant ripper emitting `"ZZZZ"`. [DffContainerParser] only
     * WITNESSES the raw 4CC bytes (it has no 4CC vocabulary of its own — that lives in
     * [com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver]), so this
     * parses cleanly to a full 6-entry list. The genuine hardening proof is downstream: the
     * resolver must REFUSE this list rather than silently drop the unrecognized channel or
     * fall back to a WAVEX guess (campaign §III.2). This is the "parser witnesses, resolver
     * refuses" seam named by campaign §IV Gate 3 item 4.
     */
    @Test
    fun `well-formed CHNL body with an unrecognized 4CC parses cleanly, then the resolver refuses it`() {
        val ids = listOf("SLFT", "SRGT", "C   ", "LFE ", "LS  ", "ZZZZ")
        val chnlBody = beShort(ids.size) + ids.joinToString("") { it }.toByteArray(Charsets.US_ASCII)
        val bytes = buildDffWithChnlBody(chnlBody)

        val metadata = DffContainerParser.parse(ByteArrayInputStream(bytes), bytes.size.toLong())

        // The parser witnesses the raw bytes verbatim -- it does not validate 4CC semantics.
        assertEquals(6, metadata.channelCount)
        assertEquals(ids, metadata.declaredChannelIds)

        // The resolver is the layer that actually refuses an unrecognized 4CC.
        val resolution = com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolver
            .resolve(metadata.declaredChannelIds)
        assertTrue(resolution is com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Refused)
        assertEquals(
            com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            (resolution as com.voxmachinaaudio.player.audio.transform.DsdiffChannelOrderResolution.Refused).cause,
        )
    }
}
