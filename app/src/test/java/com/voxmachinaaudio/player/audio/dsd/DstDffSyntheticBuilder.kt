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

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shared synthetic DST-compressed DSDIFF builder for unit tests.
 *
 * Extracted as L-P2 closure of Gate 1 of the Crusade of the DST-Compressed Source —
 * previously duplicated between [DffContainerParserTest] and
 * [com.voxmachinaaudio.player.data.MediaAnnalistFidelityProbeTest]. Shared shape so
 * any future spec-truth correction lands once.
 *
 * Layout produced:
 *   FRM8 → DSD form type → PROP (FS + CHNL + CMPR='DST ') → DST top-level chunk →
 *   FRTE sub-chunk + bogus tail (G1 only reads FRTE; decoder land is G4).
 *
 * Toggles cover the spec-violation surfaces exercised by [DffContainerParserTest]:
 *   - [frteSizeOverride] — override declared FRTE chunkSize field (≠ 6 → rejected)
 *   - [putBogusBeforeFrte] / [bogusChunkId] — inject a non-FRTE chunk before FRTE
 *   - [dstBodyTruncatedToBytes] — truncate the DST body chunk size on wire
 *   - [dstBeforeProp] — emit DST top-level chunk before PROP (chunk-order regression)
 *   - [omitCmpr] — omit the CMPR sub-chunk from PROP entirely (G3 target shape:
 *     CMPR absent → compressionType defaults to "DSD " at parser init → G3 post-walk
 *     reclassify corrects to "DST "). When true, PROP contains only FS + CHNL.
 */
internal object DstDffSyntheticBuilder {

    fun build(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        numFrames: Long = 8623L,
        frameRate: Int = 75,
        dstPayloadSize: Long = 256L,
        frteSizeOverride: Long? = null,
        putBogusBeforeFrte: Boolean = false,
        bogusChunkId: String = "DSTC",
        dstBodyTruncatedToBytes: Long? = null,
        dstBeforeProp: Boolean = false,
        /**
         * When true, omits the CMPR sub-chunk from PROP entirely.
         *
         * Models the G3 defect shape: an encoder that writes FS + CHNL inside PROP but
         * never writes CMPR, leaving the parser default `compressionType = "DSD "` as
         * the only declared type — even though the file body is DST-compressed. The G3
         * post-walk reclassify in [DffContainerParser.parse] is what corrects this.
         */
        omitCmpr: Boolean = false,
    ): ByteArray {
        // PROP content (FS + CHNL + optionally CMPR='DST ')
        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray()); propContent.write(beBytes8(4L)); propContent.write(beBytes4(sampleRateHz.toInt()))

        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray()); propContent.write(beBytes8(chnlBytes.size.toLong())); propContent.write(chnlBytes)

        if (!omitCmpr) {
            val cmprPayload = "DST ".toByteArray() + byteArrayOf(11) + "DST encoded".toByteArray()
            propContent.write("CMPR".toByteArray()); propContent.write(beBytes8(cmprPayload.size.toLong())); propContent.write(cmprPayload)
            if (cmprPayload.size % 2 != 0) propContent.write(0)
        }

        val propBytes = propContent.toByteArray()

        // DST body assembly.
        val dstBody = ByteArrayOutputStream()
        if (putBogusBeforeFrte) {
            dstBody.write(bogusChunkId.toByteArray())
            dstBody.write(beBytes8(4L))
            dstBody.write(ByteArray(4) { 0xAA.toByte() })
        }
        dstBody.write("FRTE".toByteArray())
        dstBody.write(beBytes8(frteSizeOverride ?: 6L))
        dstBody.write(beBytes4(numFrames.toInt()))
        dstBody.write(beBytes2(frameRate))
        dstBody.write(ByteArray(dstPayloadSize.toInt()) { 0x42 })

        val fullDstBody = dstBody.toByteArray()
        val dstChunkSize: Long = dstBodyTruncatedToBytes ?: fullDstBody.size.toLong()
        val dstBytesEmitted: ByteArray = if (dstBodyTruncatedToBytes != null) {
            ByteArray(dstBodyTruncatedToBytes.toInt()) { 0 }
        } else fullDstBody

        val propChunkSize = 12L + propBytes.size
        val dstChunkOnWireSize = 12L + dstBytesEmitted.size
        val totalFormData = propChunkSize + dstChunkOnWireSize + 4L // +4 for DSD form type

        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray()); out.write(beBytes8(totalFormData)); out.write("DSD ".toByteArray())
        if (dstBeforeProp) {
            out.write("DST ".toByteArray())
            out.write(beBytes8(dstChunkSize))
            out.write(dstBytesEmitted)
            out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
        } else {
            out.write("PROP".toByteArray()); out.write(beBytes8(propBytes.size.toLong())); out.write(propBytes)
            out.write("DST ".toByteArray())
            out.write(beBytes8(dstChunkSize))
            out.write(dstBytesEmitted)
        }
        return out.toByteArray()
    }

    private fun beBytes8(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

    private fun beBytes4(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private fun beBytes2(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(v.toShort()).array()
}
