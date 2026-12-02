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

package com.voxmachinaaudio.player.audio

/**
 * Byte-domain transport formatter for the integer bypass pipeline.
 *
 * Replaces [PcmPacker] when [com.voxmachinaaudio.player.audio.source.PipelineDomain.INTEGER_PASSTHROUGH]
 * is active. No quantization, no float conversion, no clipping — the source
 * bytes are already at the correct bit depth.
 *
 * The formatter handles structural formatting only, covering all reachable [PayloadFormat] tokens:
 * - **Direct pass** (sourceBps == transportBps — bypasses [formatWithPadding] entirely):
 *   - S16_LE: 16-bit tight-pack, [b0, b1] wire
 *   - S24_3LE: 24-bit tight-pack, [b0, b1, b2] wire
 *   - S32_LE: 32-bit tight-pack, [b0, b1, b2, b3] wire
 * - **MSB-justified zero-padding** (sourceBps < transportBps; routes through [formatWithPadding]):
 *   - S24_IN_32: 24-bit source → 4-byte subslot, [0x00, b0, b1, b2] (WL-FC1/WL-FC1b, Case A/B)
 *   - S16_IN_S24_3LE: 16-bit source → 3-byte subslot, [0x00, b0, b1] (WL-FC2 Case C)
 *   - S16_IN_4BYTE_SUBSLOT: 16-bit source → 4-byte subslot, [0x00, 0x00, b0, b1] (WL-FC2 Case D)
 * - **LSB-justified padding** (sourceBps < transportBps; routes through [formatWithPadding]):
 *   - S24_IN_32_LSB: 24-bit source at lower positions, sign-extend into MSB byte — [b0, b1, b2, sign]
 * - **Unreachable in [formatWithPadding]** (defensive error arms enforce the contract):
 *   - S16_LE, S24_3LE, S32_LE: tight-pack tokens are direct-pass; sourceBps == transportBps
 *   - DSD_RAW, DOP_24: DSD/DoP sessions do not route through BytePassthroughFormatter
 *
 * The MSB-justified and LSB-justified paths are distinct; they are NOT interchangeable.
 * S16_IN_S24_3LE and S16_IN_4BYTE_SUBSLOT are MSB-justified (UAC2 §2.3.1.7.1).
 *
 * Tokens S16_LE, S24_3LE, S32_LE, DSD_RAW, DOP_24 are unreachable in [formatWithPadding]
 * (sourceBps == transportBps or DSD/DoP session paths never route here). The defensive
 * `error()` arms for those tokens enforce the contract and convert a potential silent
 * mis-format into an immediate detectable failure.
 *
 * ## Thread safety
 *
 * Not thread-safe. Intended for exclusive use on the pacing thread,
 * same as [PcmPacker].
 */
object BytePassthroughFormatter {

    /**
     * Format source PCM bytes for the transport wire format.
     *
     * @param input Source bytes: interleaved, LE, at [sourceBytesPerSample].
     * @param sourceBytesPerSample Bytes per sample in the source (2, 3, or 4).
     * @param frameCount Number of frames in [input].
     * @param streamSpec The governing transport stream contract.
     * @param output Caller-provided byte array. Must be at least
     *   `frameCount * streamSpec.channelCount * streamSpec.subslotSize` bytes.
     * @return A [PackedAudioBuffer] referencing [output]. [PackedAudioBuffer.clippedSamples]
     *   is always 0 — no quantization occurs.
     */
    fun formatInto(
        input: ByteArray,
        sourceBytesPerSample: Int,
        frameCount: Int,
        streamSpec: StreamSpec,
        output: ByteArray,
    ): PackedAudioBuffer {
        val channels = streamSpec.channelCount
        val transportBps = streamSpec.subslotSize
        val totalSamples = frameCount * channels
        val requiredInput = totalSamples * sourceBytesPerSample
        val requiredOutput = totalSamples * transportBps

        require(input.size >= requiredInput) {
            "Input too small: need $requiredInput, have ${input.size}"
        }
        require(output.size >= requiredOutput) {
            "Output too small: need $requiredOutput, have ${output.size}"
        }

        if (sourceBytesPerSample == transportBps) {
            // Direct pass — source format matches transport container exactly.
            // No transformation. Copy bytes straight through.
            System.arraycopy(input, 0, output, 0, requiredInput)
        } else if (sourceBytesPerSample < transportBps) {
            // Zero-padding — source needs containerization.
            // E.g., 24-bit (3 bytes) → S24_IN_32 (4 bytes): pad with zero byte.
            formatWithPadding(
                input, sourceBytesPerSample,
                output, transportBps,
                totalSamples, streamSpec.payloadFormat,
            )
        } else {
            // Source wider than transport container — should never happen if
            // session assembly validated correctly. Truncate to transport width
            // as a safety measure (preserves lower bytes).
            formatWithTruncation(
                input, sourceBytesPerSample,
                output, transportBps,
                totalSamples,
            )
        }

        return PackedAudioBuffer(
            bytes = output,
            frameCount = frameCount,
            clippedSamples = 0L,
        )
    }

    /**
     * Pad each sample from [sourceBps] bytes to [transportBps] bytes.
     *
     * Padding position and justification depend strictly on [payloadFormat]:
     * - **S24_IN_32** (MSB-justified, UAC2 §2.3.1.6): pad byte at position 0 (LSB end),
     *   source at positions 1-3. Wire: [0x00, b0, b1, b2]. WL-FC1/WL-FC1b Case A/B.
     * - **S16_IN_S24_3LE** (MSB-justified, UAC2 §2.3.1.7.1): pad byte at position 0,
     *   source at positions 1-2. Wire: [0x00, b0, b1]. WL-FC2 Case C.
     * - **S16_IN_4BYTE_SUBSLOT** (MSB-justified, UAC2 §2.3.1.7.1): two pad bytes at
     *   positions 0-1 (LSB end), source at positions 2-3. Wire: [0x00, 0x00, b0, b1].
     *   WL-FC2 Case D. Wire bytes are identical regardless of descriptor bitResolution.
     * - **S24_IN_32_LSB** (LSB-justified): source at lower positions, sign-extend at MSB.
     *   Wire: [b0, b1, b2, sign]. usb_iso_transport.cpp:1306 applies symmetric truncation.
     * - All other tokens ([S16_LE], [S24_3LE], [S32_LE], [DSD_RAW], [DOP_24]) are
     *   unreachable here (sourceBps == transportBps for S16_LE/S24_3LE/S32_LE; DSD/DoP
     *   sessions never route through BytePassthroughFormatter). Defensive [error] converts
     *   silent mis-format into an immediate detectable failure.
     */
    private fun formatWithPadding(
        input: ByteArray,
        sourceBps: Int,
        output: ByteArray,
        transportBps: Int,
        totalSamples: Int,
        payloadFormat: PayloadFormat,
    ) {
        val padBytes = transportBps - sourceBps

        when (payloadFormat) {
            PayloadFormat.S24_IN_32 -> {
                // MSB-justified: [0x00, b0, b1, b2] — pad at byte 0 (LSB position).
                // Source bytes are LE: b0=LSB, b2=MSB. sourceBps=3, transportBps=4. WL-FC1/WL-FC1b.
                for (i in 0 until totalSamples) {
                    val srcOff = i * sourceBps
                    val dstOff = i * transportBps
                    output[dstOff] = 0 // LSB pad
                    System.arraycopy(input, srcOff, output, dstOff + 1, sourceBps)
                }
            }

            PayloadFormat.S16_IN_S24_3LE -> {
                // MSB-justified: [0x00, b0, b1] — pad at byte 0 (LSB position).
                // Source bytes are LE: b0=LSB, b1=MSB. sourceBps=2, transportBps=3. WL-FC2 Case C.
                for (i in 0 until totalSamples) {
                    val srcOff = i * sourceBps
                    val dstOff = i * transportBps
                    output[dstOff] = 0 // LSB pad
                    System.arraycopy(input, srcOff, output, dstOff + 1, sourceBps)
                }
            }

            PayloadFormat.S16_IN_4BYTE_SUBSLOT -> {
                // MSB-justified: [0x00, 0x00, b0, b1] — two pad bytes at positions 0-1 (LSB end).
                // Source bytes are LE: b0=LSB, b1=MSB. sourceBps=2, transportBps=4. WL-FC2 Case D.
                // Wire bytes are identical regardless of descriptor bitResolution (24 or 32) —
                // both Case D variants produce [0x00, 0x00, lo, hi]. UAC2 §2.3.1.7.1.
                for (i in 0 until totalSamples) {
                    val srcOff = i * sourceBps
                    val dstOff = i * transportBps
                    output[dstOff] = 0     // LSB pad byte 0
                    output[dstOff + 1] = 0 // LSB pad byte 1
                    System.arraycopy(input, srcOff, output, dstOff + 2, sourceBps)
                }
            }

            PayloadFormat.S24_IN_32_LSB -> {
                // LSB-justified: [b0, b1, b2, sign] — source at lower positions, sign-extend MSB.
                // usb_iso_transport.cpp:1306 applies symmetric sign-aware truncation on the
                // receive side; this formatter mirrors that contract on the send side.
                for (i in 0 until totalSamples) {
                    val srcOff = i * sourceBps
                    val dstOff = i * transportBps
                    System.arraycopy(input, srcOff, output, dstOff, sourceBps)
                    val signByte = input[srcOff + sourceBps - 1]
                    val pad = if (signByte < 0) 0xFF.toByte() else 0x00.toByte()
                    for (p in 0 until padBytes) {
                        output[dstOff + sourceBps + p] = pad
                    }
                }
            }

            // Unreachable tokens — defensive error arms.
            PayloadFormat.S16_LE ->
                error("BytePassthroughFormatter: S16_LE unreachable in formatWithPadding " +
                    "(sourceBps==transportBps==2; direct-pass branch handles it)")
            PayloadFormat.S24_3LE ->
                error("BytePassthroughFormatter: S24_3LE unreachable in formatWithPadding " +
                    "(sourceBps==transportBps==3; direct-pass branch handles it)")
            PayloadFormat.S32_LE ->
                error("BytePassthroughFormatter: S32_LE unreachable in formatWithPadding " +
                    "(sourceBps==transportBps==4; direct-pass branch handles it)")
            PayloadFormat.DSD_RAW ->
                error("BytePassthroughFormatter: DSD_RAW unreachable in formatWithPadding " +
                    "(DSD-RAW sessions do not route through BytePassthroughFormatter)")
            PayloadFormat.DOP_24 ->
                error("BytePassthroughFormatter: DOP_24 unreachable in formatWithPadding " +
                    "(DoP sessions do not route through BytePassthroughFormatter)")
        }
    }

    /**
     * Truncate each sample from [sourceBps] bytes to [transportBps] bytes.
     * Preserves lower bytes (LE convention). Safety path only.
     *
     * Audit note: truncation path is format-agnostic; payloadFormat is consumed only
     * on the padding path (formatWithPadding).
     * If a future format admits source>transport tokens, this site needs a payloadFormat `when`
     * analogous to formatWithPadding's.
     */
    private fun formatWithTruncation(
        input: ByteArray,
        sourceBps: Int,
        output: ByteArray,
        transportBps: Int,
        totalSamples: Int,
    ) {
        for (i in 0 until totalSamples) {
            val srcOff = i * sourceBps
            val dstOff = i * transportBps
            System.arraycopy(input, srcOff, output, dstOff, transportBps)
        }
    }
}
