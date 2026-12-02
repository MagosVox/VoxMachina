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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.common.normalizeTagText
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin decoder for AIFF/AIFF-C container-native metadata.
 *
 * Decodes the `COMM` chunk for fidelity (sample rate via 80-bit IEEE-754
 * extended-float, sample size, channels, frame count, optional AIFC compression
 * 4CC), plus the four native text chunks (`NAME`, `AUTH`, `(c) `, `ANNO`).
 *
 * Never throws — returns null on structural defect.
 */
object AiffMetadataDecoder {

    private val FOUR_DIGIT_YEAR = Regex("""\d{4}""")

    /**
     * Decode an AIFF/AIFC tag bundle from the walker outputs.
     *
     * **Two-source independence:** COMM and the
     * native-text chunks decode independently. A malformed COMM does NOT discard
     * NAME/AUTH/(c) /ANNO — those text fields still surface as far as Charter A1
     * witness output goes. Mirrors `RiffInfoDecoder` discipline (RIFF INFO survives
     * `fmt ` truncation). Returns null only when every input is null/unparseable.
     *
     * [formType] is `"AIFF"` or `"AIFC"` and selects the COMM minimum-size contract.
     */
    fun decode(
        formType: String,
        commBody: ByteArray?,
        nameBody: ByteArray?,
        authBody: ByteArray?,
        copyBody: ByteArray?,
        annoBody: ByteArray?,
    ): AiffTags? = try {
        val comm = commBody?.let { decodeComm(formType, it) }
        // NAME/AUTH are identity-text fields, routed through normalizeTagText (splitFirstNonBlank + control-byte
        // strip). ANNO (comment) is exempt — a free-text annotation displayed verbatim, same class as cuesheet/APIC
        // description. (c) is consumed only as a year source below, never itself surfaced.
        val title = nameBody?.let { decodeIso(it) }?.let { normalizeTagText(it) }
        val artist = authBody?.let { decodeIso(it) }?.let { normalizeTagText(it) }
        val copyright = copyBody?.let { decodeIso(it) }
        val comment = annoBody?.let { decodeIso(it) }?.takeIf { it.isNotEmpty() }
        val year = copyright?.let { parseYear(it) }
        // Charter A1: when every source is null/unparseable the decoder has nothing
        // to say. Otherwise emit a partial bundle so downstream cascades can still
        // pick up at least the text or at least the fidelity.
        if (comm == null && title == null && artist == null && year == null && comment == null) {
            null
        } else {
            AiffTags(
                title = title,
                artist = artist,
                year = year,
                comment = comment,
                commFidelity = comm,
            )
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * AIFF-C compressed `COMM` compression 4CCs → FFmpeg codec names (as FFmpeg's `aiff.h`
     * pairs them), the codec [com.voxmachinaaudio.player.audio.aiff.AiffExtractor] records
     * for a compressed AIFF-C. Only names the
     * codec table classifies are listed (a closure test pins each one inside
     * `LosslessContainerOracle.classifyCodec`). An unlisted 4CC records no codec, so it
     * classifies by MIME exactly as before. Plain AIFF and the PCM-equivalent 4CCs
     * ([decodeComm]'s `isPcmEquivalent`) are named by [pcmCodecName].
     */
    internal val AIFC_CODEC_NAMES: Map<String, String> = mapOf(
        "ulaw" to "pcm_mulaw",
        "ULAW" to "pcm_mulaw",
        "alaw" to "pcm_alaw",
        "ALAW" to "pcm_alaw",
        "ima4" to "adpcm_ima_qt",
        "MAC3" to "mace3",
        "MAC6" to "mace6",
        "GSM " to "gsm",
        "QDMC" to "qdmc",
        "QDM2" to "qdm2",
    )

    /**
     * The codec a decoded `COMM` names: for plain AIFF and a
     * PCM-equivalent 4CC, [pcmCodecName]; otherwise the FFmpeg name of a listed compressed
     * AIFF-C 4CC ([AIFC_CODEC_NAMES]). Null for an unlisted 4CC, a PCM width with no FFmpeg
     * name, and no chunk. A PCM read thus names PCM, so the Patient Witness cascade overwrites
     * a stale lossy codec.
     */
    internal fun codecName(comm: AiffCommFidelity?): String? = when {
        comm == null -> null
        comm.isPcmEquivalent -> pcmCodecName(comm)
        else -> comm.aifcCompressionType?.let { AIFC_CODEC_NAMES[it] }
    }

    /**
     * FFmpeg's name for a PCM AIFF / AIFF-C, chosen as FFmpeg's `aiffdec.c` chooses it: by the
     * container width (`sampleSize` rounded up to whole bytes, not the valid bits) and the
     * compression type. Plain AIFF, `NONE` and `twos` are big-endian signed (one byte:
     * `pcm_s8`); `sowt` is little-endian signed; `fl32` / `fl64` are big-endian float; `raw `
     * is one-byte unsigned (`pcm_u8`). Null for a width with no name in the lossless container oracle's
     * codec table, or no witnessed sample size.
     */
    internal fun pcmCodecName(comm: AiffCommFidelity): String? {
        val bytes = ((comm.bitDepth ?: return null) + 7) / 8
        return when (comm.aifcCompressionType) {
            null, "NONE", "twos" -> when (bytes) {
                1 -> "pcm_s8"
                2 -> "pcm_s16be"
                3 -> "pcm_s24be"
                4 -> "pcm_s32be"
                8 -> "pcm_s64be"
                else -> null
            }
            "sowt" -> when (bytes) {
                1 -> "pcm_s8"
                2 -> "pcm_s16le"
                3 -> "pcm_s24le"
                4 -> "pcm_s32le"
                else -> null
            }
            "fl32" -> "pcm_f32be"
            "fl64" -> "pcm_f64be"
            "raw " -> if (bytes == 1) "pcm_u8" else null
            else -> null
        }
    }


    /**
     * Parse a `COMM` chunk body. Returns null on truncation.
     *
     * Minimum body size: 18 bytes for AIFF; 22 bytes for AIFC (18 + 4-byte
     * compression-type 4CC; trailing Pascal compression-name string may be
     * empty per AIFF-C 1.3 §3) — I4.
     *
     * Layout (BE throughout):
     *  - i16 numChannels
     *  - u32 numSampleFrames
     *  - i16 sampleSize
     *  - 10 bytes sampleRate (80-bit IEEE-754 extended; see [decode80BitExtended])
     *  - [AIFC only] 4CC compressionType
     *  - [AIFC only] Pascal compressionName (length-prefixed; ignored)
     */
    internal fun decodeComm(formType: String, body: ByteArray): AiffCommFidelity? {
        val minSize = if (formType == "AIFC") 22 else 18
        if (body.size < minSize) return null
        val buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        val numChannels = buf.short.toInt()
        if (numChannels <= 0) return null
        val numSampleFrames = buf.int.toLong() and 0xFFFF_FFFFL
        val sampleSize = buf.short.toInt()
        val sampleRateBytes = ByteArray(10).also { buf.get(it) }
        val sampleRate = decode80BitExtended(sampleRateBytes) ?: return null
        if (sampleRate <= 0) return null

        val (aifcType, isPcmEq) = if (formType == "AIFC") {
            val type4cc = String(body, 18, 4, Charsets.US_ASCII)
            val pcmLike = type4cc == "NONE" || type4cc == "sowt" || type4cc == "fl32" ||
                type4cc == "fl64" || type4cc == "twos" || type4cc == "raw "
            type4cc to pcmLike
        } else {
            null to true
        }

        // For non-PCM AIFC variants, bitDepth is honestly null (lossy/compressed).
        val bitDepth = if (isPcmEq && sampleSize > 0) sampleSize else null

        return AiffCommFidelity(
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            numSampleFrames = numSampleFrames,
            numChannels = numChannels,
            aifcCompressionType = aifcType,
            isPcmEquivalent = isPcmEq,
        )
    }

    /**
     * Decode a 10-byte 80-bit IEEE-754 extended-float (Apple/x87 format).
     *
     * Bit layout per I4: `[1 sign][15 biased exponent][64 integer mantissa with EXPLICIT
     * leading 1]`. Exponent bias = 16383. Mantissa includes the explicit leading 1
     * (NOT the IEEE-754 pseudo-encoding with implicit leading bit).
     *
     * `value = (mantissa as Double) * 2^(exponent - 16383 - 63)`
     *
     * Rejects (returns null) on:
     *  - exponent == 0x7FFF (inf / NaN)
     *  - mantissa MSB == 0 (denormal; should not occur for valid sample rates)
     *
     * Returns the value rounded to nearest Int (sample rates are integers in practice).
     */
    internal fun decode80BitExtended(bytes: ByteArray): Int? {
        if (bytes.size < 10) return null
        val signAndExp = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val exponent = signAndExp and 0x7FFF
        if (exponent == 0x7FFF) return null

        var mantissa = 0L
        for (i in 0 until 8) {
            mantissa = (mantissa shl 8) or (bytes[2 + i].toLong() and 0xFFL)
        }
        // Mantissa MSB must be set for a normalized extended value — denormals rejected.
        if (mantissa ushr 63 == 0L) return null

        // Treat mantissa as unsigned: Long.toDouble() is signed, so if bit 63 is set the
        // Long value is negative — add 2^64 to recover the unsigned magnitude.
        val mantissaUnsigned: Double = if (mantissa < 0L) {
            mantissa.toDouble() + 1.8446744073709552E19  // 2^64
        } else {
            mantissa.toDouble()
        }

        val scale = exponent - 16383 - 63
        val value = mantissaUnsigned * Math.pow(2.0, scale.toDouble())
        if (value.isNaN() || value.isInfinite() || value <= 0.0) return null
        return Math.round(value).toInt()
    }


    /** Decode AIFF native-text chunk body as ISO-8859-1; trim trailing whitespace + NULs. */
    private fun decodeIso(bytes: ByteArray): String {
        var end = bytes.size
        while (end > 0) {
            val b = bytes[end - 1]
            if (b == 0.toByte() || b == ' '.code.toByte() || b == '\t'.code.toByte() ||
                b == '\n'.code.toByte() || b == '\r'.code.toByte()
            ) {
                end--
            } else break
        }
        // Also stop at the first internal NUL (defensive — spec says no terminator, but
        // some taggers add one).
        var firstNul = end
        for (i in 0 until end) {
            if (bytes[i] == 0.toByte()) { firstNul = i; break }
        }
        return String(bytes, 0, firstNul, Charsets.ISO_8859_1)
    }

    /**
     * Range-guarded via [asValidYear]: a 4-digit run is accepted only if it is a plausible year.
     */
    private fun parseYear(text: String): Int? =
        FOUR_DIGIT_YEAR.find(text)?.value?.toIntOrNull().asValidYear()
}
