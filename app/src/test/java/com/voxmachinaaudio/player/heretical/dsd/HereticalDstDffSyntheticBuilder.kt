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

// Heretical mirror of audio/dsd/DstDffSyntheticBuilder.kt — package changed only.
// Used by I17 net test (f) to build synthetic FRM8+DST-chunk DFF bodies for the
// heretical DsdByteSource container-shape cross-check.
package com.voxmachinaaudio.player.heretical.dsd

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shared synthetic DST-compressed DSDIFF builder for heretical unit tests.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.dsd.DstDffSyntheticBuilder] exactly
 * (package-only change) so the heretical I17 test can be self-contained — no
 * dependency on the audio package's internal test fixture.
 *
 * Layout produced:
 *   FRM8 → DSD form type → PROP (FS + CHNL + CMPR='DST ') → DST top-level chunk →
 *   FRTE sub-chunk + bogus tail.
 *
 * Toggle [omitCmpr] to produce the CMPR-absent shape that would have "DSD " as the
 * declared compression type while the body is DST-compressed — the discriminator-
 * corruption shape the I17 guard defends against.
 */
internal object HereticalDstDffSyntheticBuilder {

    fun build(
        channelCount: Int = 2,
        sampleRateHz: Long = 2_822_400L,
        numFrames: Long = 8623L,
        frameRate: Int = 75,
        dstPayloadSize: Long = 256L,
        omitCmpr: Boolean = false,
    ): ByteArray {
        val propContent = ByteArrayOutputStream()
        propContent.write("SND ".toByteArray())
        propContent.write("FS  ".toByteArray())
        propContent.write(beBytes8(4L))
        propContent.write(beBytes4(sampleRateHz.toInt()))

        val chnlPayload = ByteBuffer.allocate(2 + channelCount * 4).order(ByteOrder.BIG_ENDIAN)
        chnlPayload.putShort(channelCount.toShort())
        repeat(channelCount) { chnlPayload.putInt(0) }
        val chnlBytes = chnlPayload.array()
        propContent.write("CHNL".toByteArray())
        propContent.write(beBytes8(chnlBytes.size.toLong()))
        propContent.write(chnlBytes)

        if (!omitCmpr) {
            val cmprPayload = "DST ".toByteArray() + byteArrayOf(11) + "DST encoded".toByteArray()
            propContent.write("CMPR".toByteArray())
            propContent.write(beBytes8(cmprPayload.size.toLong()))
            propContent.write(cmprPayload)
            if (cmprPayload.size % 2 != 0) propContent.write(0)
        }

        val propBytes = propContent.toByteArray()

        val dstBody = ByteArrayOutputStream()
        dstBody.write("FRTE".toByteArray())
        dstBody.write(beBytes8(6L))
        dstBody.write(beBytes4(numFrames.toInt()))
        dstBody.write(beBytes2(frameRate))
        dstBody.write(ByteArray(dstPayloadSize.toInt()) { 0x42 })
        val fullDstBody = dstBody.toByteArray()

        val propChunkSize = 12L + propBytes.size
        val dstChunkOnWireSize = 12L + fullDstBody.size
        val totalFormData = propChunkSize + dstChunkOnWireSize + 4L

        val out = ByteArrayOutputStream()
        out.write("FRM8".toByteArray())
        out.write(beBytes8(totalFormData))
        out.write("DSD ".toByteArray())
        out.write("PROP".toByteArray())
        out.write(beBytes8(propBytes.size.toLong()))
        out.write(propBytes)
        out.write("DST ".toByteArray())
        out.write(beBytes8(fullDstBody.size.toLong()))
        out.write(fullDstBody)
        return out.toByteArray()
    }

    private fun beBytes8(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

    private fun beBytes4(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private fun beBytes2(v: Int): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(v.toShort()).array()
}
