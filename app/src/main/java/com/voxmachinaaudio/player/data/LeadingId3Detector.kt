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

import java.io.PushbackInputStream

/**
 * Shared leading-ID3v2-tag peek/skip for the Vorbis family (FLAC/OGG/Opus).
 *
 * The Vorbis container formats have no ID3v2 slot of their own, but files are
 * sometimes shipped with a leading ID3v2 tag prepended ahead of the container
 * magic (`fLaC` / `OggS`) by taggers that default to ID3v2 regardless of
 * container. Without this peek, a Vorbis extractor's container walker rejects such
 * a file outright — `ID3` at byte 0 never matches `fLaC`/`OggS`, so the walk
 * returns null before any overlay can be built.
 *
 * [detectAndConsume] runs BEFORE the container walk: it peeks the leading 10
 * bytes, and if they carry a valid `ID3` header, consumes the whole tag
 * (`10 + tagBodySize` bytes) and decodes it via [Id3v2FrameDecoder.decode] —
 * leaving the stream positioned exactly at the container magic. If no valid
 * leading tag is present (or the size field is hostile), the peeked
 * bytes are pushed back and the stream is left as if nothing had been read
 * — the container walk proceeds unaffected from offset 0.
 *
 * **Never allocates unbounded.** The synchsafe tag-body size is bounds-checked
 * against [Id3v2FrameDecoder.MAX_TAG_BODY_BYTES] BEFORE any body-sized
 * allocation, mirroring [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor]'s
 * two-phase head-read discipline (`readHeadAndTail` Phase 1).
 *
 * **Never throws.** Any I/O failure encountered while probing surfaces as a
 * declined tag (null result) — callers see the same "no leading tag" outcome
 * as if the header had simply been absent.
 */
internal object LeadingId3Detector {

    /** Fixed size of the ID3v2 header: `"ID3"` + version(2) + flags(1) + synchsafe size(4). */
    private const val HEADER_BYTES = 10

    /**
     * Minimum [PushbackInputStream] buffer capacity required by [detectAndConsume] to
     * restore a declined/absent leading tag. Callers construct their
     * `PushbackInputStream(stream, PUSHBACK_BUFFER_BYTES)` with this constant so the
     * decline path can always unread the full 10-byte peek.
     */
    const val PUSHBACK_BUFFER_BYTES = HEADER_BYTES

    /**
     * Outcome of a successful leading-tag detection — the stream has been advanced
     * past the tag.
     *
     * @param tags        decoded [Id3v2Tags], or null when the header/size were valid
     *                     but the frame walk yielded no usable tags (a legitimate,
     *                     still-consumed tag — the container walk must still resume
     *                     after it, not at offset 0).
     * @param skippedBytes total bytes consumed from the stream for this tag
     *                     (`10 + tagBodySize`) — the [fileOffset][com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker.walk]
     *                     the caller threads into its container walk.
     */
    data class LeadingId3Result(
        val tags: Id3v2Tags?,
        val skippedBytes: Long,
    )

    /**
     * Peek the leading 10 bytes of [stream]. If they carry a valid ID3v2 header with a
     * bounds-safe synchsafe size, consume the whole tag and decode it — returning a
     * non-null [LeadingId3Result] with the stream now positioned at the container magic.
     *
     * Returns null (tag absent, truncated peek, or hostile/oversized synchsafe size)
     * with the stream restored via [PushbackInputStream.unread] to exactly the
     * state it was in on entry — the container walk proceeds from offset 0
     * unaffected.
     *
     * [stream] MUST be a [PushbackInputStream] with pushback buffer capacity of at
     * least [PUSHBACK_BUFFER_BYTES] (10) — the caller owns wrapping the raw stream.
     */
    fun detectAndConsume(
        stream: PushbackInputStream,
        mode: Id3WalkMode = Id3WalkMode.IDENTITY,
    ): LeadingId3Result? = try {
        detectAndConsumeInternal(stream, mode)
    } catch (_: Exception) {
        null
    }

    private fun detectAndConsumeInternal(stream: PushbackInputStream, mode: Id3WalkMode): LeadingId3Result? {
        val header = ByteArray(HEADER_BYTES)
        var headerRead = 0
        while (headerRead < HEADER_BYTES) {
            val n = stream.read(header, headerRead, HEADER_BYTES - headerRead)
            if (n < 0) break
            headerRead += n
        }

        val hasId3Magic = headerRead >= 3 &&
            header[0] == 'I'.code.toByte() &&
            header[1] == 'D'.code.toByte() &&
            header[2] == '3'.code.toByte()

        if (!hasId3Magic || headerRead < HEADER_BYTES) {
            // Absent or truncated-before-header — decline. Restore whatever was peeked.
            if (headerRead > 0) stream.unread(header, 0, headerRead)
            return null
        }

        // Synchsafe tag-body size at header bytes [6..9] (bounds-checked BEFORE any
        // body-sized allocation).
        val b0 = header[6].toInt() and 0xFF
        val b1 = header[7].toInt() and 0xFF
        val b2 = header[8].toInt() and 0xFF
        val b3 = header[9].toInt() and 0xFF
        val synchsafeValid = ((b0 or b1 or b2 or b3) and 0x80) == 0
        val tagBodySize = (b0 shl 21) or (b1 shl 14) or (b2 shl 7) or b3

        if (!synchsafeValid || tagBodySize < 0 || tagBodySize > Id3v2FrameDecoder.MAX_TAG_BODY_BYTES) {
            // Hostile/malformed size — decline the tag entirely; container walk proceeds
            // from offset 0 unchanged.
            stream.unread(header, 0, HEADER_BYTES)
            return null
        }

        val body = ByteArray(tagBodySize)
        var bodyRead = 0
        while (bodyRead < tagBodySize) {
            val n = stream.read(body, bodyRead, tagBodySize - bodyRead)
            if (n < 0) break
            bodyRead += n
        }

        if (bodyRead < tagBodySize) {
            // Truncated tag body — the file is corrupt/short past the header. No
            // consistent restore is possible for an up-to-16-MiB body; decline without
            // pushback. The container walk will find nothing (or garbage) and returns
            // null on its own terms — same observable outcome as declining cleanly.
            return null
        }

        val chunk = ByteArray(HEADER_BYTES + tagBodySize)
        header.copyInto(chunk, 0)
        body.copyInto(chunk, HEADER_BYTES)

        val tags = Id3v2FrameDecoder.decode(chunk, mode)
        return LeadingId3Result(tags = tags, skippedBytes = (HEADER_BYTES + tagBodySize).toLong())
    }
}
