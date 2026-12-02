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

package com.voxmachinaaudio.player.audio.mp4

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Pure-Kotlin MP4 / M4A / 3GP / mov atom-tree walker.
 *
 * Reads `[u32 BE size][4CC type]` atom headers from a [FileChannel]. When
 * `size == 1`, the next 8 bytes carry an extended `u64 BE` size. The
 * extended value is read as JVM `Long` — `0xFFFFFFFFFFFFFFFF` sign-extends to
 * `-1L` and is rejected via the explicit negative-guard BEFORE the
 * magnitude check against parent remaining.
 *
 * **Top-level `moov` location:** the walker scans top-level atoms by
 * header-enumeration (read 8B, advance by size) until `moov` is found. `moov`
 * may appear before OR after `mdat` (Apple ships tail-moov by default;
 * iTunes-faststart hoists to head). Header-only top-level scan; no body reads
 * until `moov` is reached.
 *
 * **`mdat` / `free` / `skip` / `stbl` sub-tables:** walker recurses ONLY
 * into container 4CCs ([CONTAINER_ATOMS]); all other atoms are header-only.
 * `mdat` bodies are commonly 10s–GBs of compressed audio — reading would stall
 * library scans on every MP4.
 *
 * **Captures for the extractor:**
 *  - [ilstBody] — raw body of `moov.udta.meta.ilst` for [Mp4IlstDecoder] re-walk.
 *  - [stsdBody] — raw body of `moov.trak.mdia.minf.stbl.stsd` for [Mp4StsdDecoder].
 *  - [mdhdBody] — raw body of `moov.trak.mdia.mdhd` (duration + timescale).
 *  - [covrPayloadAbsoluteFileOffset] / [covrPayloadSize] — absolute file offset
 *    of first payload byte inside `covr → data`.
 *  - [covrTypeIndicator] — `data` atom type-indicator byte for MIME hint.
 *
 * Never throws — outer try/catch returns null on any structural defect.
 */
object Mp4AtomWalker {

    private const val MAX_DEPTH = 32                                    // I11
    private const val COVR_DATA_MAX_BYTES = 32L * 1024 * 1024           // I10
    private const val TEXT_LEAF_MAX_BYTES = 1L * 1024 * 1024            // I10
    private const val ILST_AGGREGATE_MAX_BYTES = 8L * 1024 * 1024       // I10

    /**
     * Container 4CCs the walker recurses into (I6). Everything else (mdat / free / skip /
     * wide / ftyp / mvhd / tkhd / hdlr / dref / stts / stsc / stsz / stco / co64 / ctts):
     * header-only — body never read.
     *
     * `meta` is NOT in this set — it is a FullBox with a 4-byte version+flags prefix that
     * the dedicated `meta` arm in `descend` strips before recursing (ISO 14496-12 §8.11.1).
     */
    private val CONTAINER_ATOMS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "udta", "ilst",
        "dinf", "covr",
    )

    data class Mp4WalkResult(
        val ilstBody: ByteArray?,
        val stsdBody: ByteArray?,
        val mdhdBody: ByteArray?,
        val covrPayloadAbsoluteFileOffset: Long?,
        val covrPayloadSize: Int?,
        val covrTypeIndicator: Int?,
        /**
         * Absolute file byte offset of the SECOND `data` atom inside `covr` (entry[1])
         * — the back-cover positional convention. MP4 `covr` has
         * no picture-type field; the SECOND entry IS the back cover by convention,
         * ordered front[0]/back[1] (stable through TagLib `renderCovr`/`parseCovr`
         * roundtrip). Null when `covr` holds fewer than two
         * `data` entries.
         */
        val covrPayloadAbsoluteFileOffsetBack: Long?,
        val covrPayloadSizeBack: Int?,
    )

    fun walk(channel: FileChannel, fileSize: Long): Mp4WalkResult? = try {
        walkInternal(channel, fileSize)
    } catch (_: Throwable) {
        null
    }

    private class WalkState {
        var ilstBody: ByteArray? = null
        var stsdBody: ByteArray? = null
        var mdhdBody: ByteArray? = null
        var covrAbsOff: Long? = null
        var covrSize: Int? = null
        var covrType: Int? = null
        // Second `data` atom inside `covr` (back cover).
        var covrAbsOffBack: Long? = null
        var covrSizeBack: Int? = null
    }

    private fun walkInternal(channel: FileChannel, fileSize: Long): Mp4WalkResult? {
        if (fileSize < 8L) return null

        val state = WalkState()

        // I6.5: top-level header-enumeration scan to locate moov.
        // `parentRemaining` seeded from channel-size param (I2), never from a size
        // field read out of the file.
        var pos = 0L
        var sawMoov = false
        while (pos + 8 <= fileSize) {
            val hdr = readAtomHeader(channel, pos, fileSize - pos) ?: return if (sawMoov) state.toResult() else null
            if (hdr.type == "moov") {
                sawMoov = true
                val bodyStart = pos + hdr.headerSize
                val bodyEnd = pos + hdr.totalSize
                if (bodyEnd > fileSize) return null
                descend(channel, bodyStart, bodyEnd - bodyStart, depth = 1, state = state)
            }
            pos += hdr.totalSize
        }
        return if (sawMoov) state.toResult() else null
    }

    /**
     * Recurse into a container atom body, reading children atom-by-atom. Stops
     * cleanly when [remaining] is exhausted or a child overflows it (I2/I4).
     */
    private fun descend(
        channel: FileChannel,
        start: Long,
        remaining: Long,
        depth: Int,
        state: WalkState,
    ) {
        if (depth > MAX_DEPTH) return                                   // I11
        var pos = start
        val end = start + remaining
        while (pos + 8 <= end) {
            val parentRem = end - pos
            val hdr = readAtomHeader(channel, pos, parentRem) ?: return
            val bodyStart = pos + hdr.headerSize
            val bodyEnd = pos + hdr.totalSize
            val bodyLen = bodyEnd - bodyStart

            when {
                hdr.type == "ilst" -> {
                    if (bodyLen in 0L..ILST_AGGREGATE_MAX_BYTES && state.ilstBody == null) {
                        state.ilstBody = readBody(channel, bodyStart, bodyLen.toInt())
                    }
                    // Still recurse so `covr` absolute-offset capture works.
                    descend(channel, bodyStart, bodyLen, depth + 1, state)
                }
                hdr.type == "stsd" -> {
                    if (bodyLen in 0L..TEXT_LEAF_MAX_BYTES && state.stsdBody == null) {
                        state.stsdBody = readBody(channel, bodyStart, bodyLen.toInt())
                    }
                }
                hdr.type == "mdhd" -> {
                    if (bodyLen in 0L..TEXT_LEAF_MAX_BYTES && state.mdhdBody == null) {
                        state.mdhdBody = readBody(channel, bodyStart, bodyLen.toInt())
                    }
                }
                hdr.type == "covr" -> {
                    // covr is a container holding one-or-more `data` leaf atoms.
                    captureCovrData(channel, bodyStart, bodyLen, state)
                }
                hdr.type == "meta" -> {
                    // `meta` is a full-box: skip its 4-byte version+flags prefix before
                    // recursing into the child atom tree (ISO/IEC 14496-12 §8.11.1).
                    if (bodyLen >= 4L) {
                        descend(channel, bodyStart + 4L, bodyLen - 4L, depth + 1, state)
                    }
                }
                hdr.type in CONTAINER_ATOMS -> {
                    descend(channel, bodyStart, bodyLen, depth + 1, state)
                }
                // else: header-only (I6) — mdat/free/skip/wide/ftyp/mvhd/tkhd/hdlr/
                // dref/url /stts/stsc/stsz/stco/co64/ctts. Body not read.
            }
            pos = bodyEnd
        }
    }

    /**
     * Capture up to the first TWO `data` atoms inside `covr`. Entry[0] (front) writes:
     *  - [WalkState.covrAbsOff] = absolute file offset of `data` payload byte 0
     *  - [WalkState.covrSize]   = `data.size - 16` (header + type + locale)
     *  - [WalkState.covrType]   = type-indicator byte (13/14/27 → MIME)
     *
     * Entry[1] (back — positional convention) writes the back-slot twins:
     *  - [WalkState.covrAbsOffBack] / [WalkState.covrSizeBack]
     *
     * `data` atom layout: `[u32 size][4CC "data"][u32 type-indicator][u32 locale]<payload>`
     * — payload begins 16 bytes into the data atom.
     *
     * A malformed or oversized entry[0] returns before ANY state is written (front
     * stays null). A malformed/oversized/absent entry[1] leaves the back-slot fields
     * null (literal absence) without disturbing an already-captured entry[0].
     */
    private fun captureCovrData(
        channel: FileChannel,
        start: Long,
        remaining: Long,
        state: WalkState,
    ) {
        if (state.covrAbsOff != null) return
        var pos = start
        val end = start + remaining
        var entryIndex = 0
        while (pos + 16 <= end && entryIndex < 2) {
            val hdr = readAtomHeader(channel, pos, end - pos) ?: return
            if (hdr.type == "data") {
                val payloadLen = hdr.totalSize - hdr.headerSize - 8L      // -8 for type+locale
                // Apply 32 MiB cap (I10) — above-cap leaves this entry's covr offsets null.
                if (payloadLen < 0L || payloadLen > COVR_DATA_MAX_BYTES) return
                val typeBuf = ByteBuffer.allocate(4)
                channel.position(pos + hdr.headerSize)
                if (!readFully(channel, typeBuf)) return
                val typeIndicator = ByteBuffer.wrap(typeBuf.array()).order(ByteOrder.BIG_ENDIAN).int
                // LOAD-BEARING:
                // `data` atom layout = [u32 size][4CC "data"][u32 type-indicator][u32 locale]<payload>.
                // Payload begins at (atom start) + headerSize + 8 (4B type + 4B locale).
                val absOff = pos + hdr.headerSize + 8L
                if (entryIndex == 0) {
                    state.covrAbsOff = absOff
                    state.covrSize = payloadLen.toInt()
                    state.covrType = typeIndicator
                } else {
                    state.covrAbsOffBack = absOff
                    state.covrSizeBack = payloadLen.toInt()
                }
                entryIndex++
            }
            pos += hdr.totalSize
        }
    }

    private data class AtomHeader(val type: String, val headerSize: Int, val totalSize: Long)

    /**
     * Read an 8-byte (or 16-byte for `size==1`) atom header at [pos]. Returns null on
     * truncation, malformed size, or size > [parentRemaining]. Implements I1 + I2 + I4.
     */
    private fun readAtomHeader(channel: FileChannel, pos: Long, parentRemaining: Long): AtomHeader? {
        if (parentRemaining < 8L) return null
        channel.position(pos)
        val hdr8 = ByteBuffer.allocate(8)
        if (!readFully(channel, hdr8)) return null
        val arr = hdr8.array()
        val size32 = (((arr[0].toInt() and 0xFF) shl 24) or
            ((arr[1].toInt() and 0xFF) shl 16) or
            ((arr[2].toInt() and 0xFF) shl 8) or
            (arr[3].toInt() and 0xFF))
        val type = String(arr, 4, 4, Charsets.US_ASCII)

        val totalSize: Long
        val headerSize: Int
        when (size32) {
            0 -> {
                // size==0 means "extends to end of parent" (rare). Honor as parentRemaining.
                totalSize = parentRemaining
                headerSize = 8
            }
            1 -> {
                // I1: 64-bit extended size in next 8 bytes.
                if (parentRemaining < 16L) return null
                val ext = ByteBuffer.allocate(8)
                if (!readFully(channel, ext)) return null
                val extendedSize = ByteBuffer.wrap(ext.array()).order(ByteOrder.BIG_ENDIAN).long
                // I4: explicit negative-guard BEFORE magnitude check. `0xFFFFFFFFFFFFFFFF`
                // sign-extends to -1L on JVM and would otherwise pass an unsigned-style
                // `<= parentRemaining` test if the cast was wrong.
                if (extendedSize < 0L || extendedSize > parentRemaining) return null
                if (extendedSize < 16L) return null
                totalSize = extendedSize
                headerSize = 16
            }
            else -> {
                val sizeUnsigned = size32.toLong() and 0xFFFF_FFFFL
                if (sizeUnsigned < 8L || sizeUnsigned > parentRemaining) return null
                totalSize = sizeUnsigned
                headerSize = 8
            }
        }
        return AtomHeader(type = type, headerSize = headerSize, totalSize = totalSize)
    }

    private fun readBody(channel: FileChannel, start: Long, len: Int): ByteArray? {
        if (len < 0) return null
        if (len == 0) return ByteArray(0)
        channel.position(start)
        val buf = ByteBuffer.allocate(len)
        return if (readFully(channel, buf)) buf.array() else null
    }

    private fun readFully(channel: FileChannel, buf: ByteBuffer): Boolean {
        while (buf.hasRemaining()) {
            val n = channel.read(buf)
            if (n < 0) return false
        }
        return true
    }

    private fun WalkState.toResult() = Mp4WalkResult(
        ilstBody = ilstBody,
        stsdBody = stsdBody,
        mdhdBody = mdhdBody,
        covrPayloadAbsoluteFileOffset = covrAbsOff,
        covrPayloadSize = covrSize,
        covrTypeIndicator = covrType,
        covrPayloadAbsoluteFileOffsetBack = covrAbsOffBack,
        covrPayloadSizeBack = covrSizeBack,
    )
}
