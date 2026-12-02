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
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.SyltLines
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Decoded text/picture tags from an ID3v2 chunk.
 *
 * [picture] is null if no APIC/PIC frame was present. [hasUsableTags] returns true when
 * at least one of title/artist/album is non-blank — useful for deciding whether to fall
 * back to the file-name heuristic.
 */
data class Id3v2Tags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val trackNumber: Int?,
    /**
     * Disc number. Parsed from the TPOS (v2.3/v2.4) or TPA (v2.2) frame.
     * Supports denominator format: `"2/3"` → 2 (substringBefore('/') discipline,
     * mirrors TRCK parsing). Null when absent, empty, or non-numeric.
     *
     * Append-only after [trackNumber]: the constructor is positional.
     */
    val discNumber: Int? = null,
    /** Release year. Parsed from TYER (v2.3), TDRC (v2.4), or TYE (v2.2). */
    val year: Int? = null,
    val picture: Id3v2Picture?,
    /**
     * True iff ID3v2.3 tag-level unsynchronization was applied to the chunk body
     * before frame walk. When true, [Id3v2Picture.offsetWithinChunk] is an offset
     * into the de-unsync'd in-memory buffer, NOT the raw file bytes — RAF-seek
     * consumers (e.g. resolveArt) MUST refuse the RAF-APIC path on this tag and
     * fall back to MMR.
     */
    val tagLevelUnsyncApplied: Boolean = false,
    /**
     * True iff ID3v2.4 per-frame unsynchronization was applied to the APIC frame's
     * body. When true, [Id3v2Picture.offsetWithinChunk] is an offset into the
     * de-unsync'd frame buffer rather than raw file bytes — RAF-seek consumers
     * (e.g. resolveArt) MUST refuse the RAF-APIC path on this tag and fall back
     * to MMR.
     *
     * This is the v2.4-per-frame analogue of [tagLevelUnsyncApplied] (which covers
     * v2.3 tag-level unsync). Either being true means the APIC offset is unsafe for
     * raw-file consumption.
     *
     * Note: per-frame unsync on non-APIC frames (e.g. TPE1) does NOT set this flag —
     * the field is APIC-specific and only signals when the APIC frame's own body was
     * de-unsync'd in place.
     */
    val perFrameUnsyncOnApic: Boolean = false,
    /**
     * True when at least one APIC/PIC frame of picture-type 4 (Back Cover) was
     * observed during the frame walk — independent of which picture (if any) won
     * the [picture] selection. A type-4 frame is NEVER selected as [picture]
     * (a back cover is not a front). Consumed by the nullify decision
     * ("a back is present and no valid front art landed").
     */
    val sawBackCoverApic: Boolean = false,
    /**
     * Back-cover (type 4) attached picture — the back-slot twin of [picture]. Kept
     * INDEPENDENTLY of the front-cover selection above: [picture] prefers type 3 with
     * first-seen fallback (unchanged byte-identity discipline); this field accepts
     * ONLY pictureType == 4, first-seen wins. A file whose sole embedded picture is
     * type 4 therefore surfaces it here AND leaves [picture] to whatever the front
     * cascade's first-seen fallback picks (excluding type-4).
     *
     * **Taint contract:**
     * [tagLevelUnsyncApplied] is a whole-TAG property and disqualifies BOTH offsets.
     * Per-frame unsync is NOT shared, however — [perFrameUnsyncOnApic] tracks ONLY the
     * winning FRONT frame's own flag; [perFrameUnsyncOnBackApic] tracks the winning
     * BACK frame's own flag independently. A v2.4 file can carry a clean front APIC
     * alongside a per-frame-unsync'd back APIC (or the inverse) — callers MUST consult
     * the per-slot flag, never assume [perFrameUnsyncOnApic] covers [pictureBack] too.
     */
    val pictureBack: Id3v2Picture? = null,
    /**
     * True iff ID3v2.4 per-frame unsynchronization was applied to the WINNING
     * back-cover (type 4) APIC frame's body — the back-slot twin of
     * [perFrameUnsyncOnApic], tracked INDEPENDENTLY (see [pictureBack]'s
     * taint-contract KDoc). PIC (ID3v2.2) carries no per-frame flags — always false
     * when [pictureBack] was captured via the PIC arm.
     */
    val perFrameUnsyncOnBackApic: Boolean = false,
    /**
     * Album-level artist from the TPE2 (ID3v2.3/v2.4) or TP2 (ID3v2.2) frame.
     * Null when the frame is absent, blank, or carries a known placeholder sentinel
     * (see [PlaceholderSentinels.KNOWN_ALBUM_ARTIST]).
     */
    val albumArtist: String? = null,
    /**
     * Genre from the TCON (v2.3/v2.4) or TCO (v2.2) frame. Sentinel-defended via
     * [WatermarkSentinels.genreOrNull] + [PlaceholderSentinels.albumArtistOrNull]
     * (cross-axis). Parenthesized-legacy form (e.g. `"(17)"` → "Rock") and `\0`-split
     * multi-value form are normalized to the first textual genre via
     * [Id3v2FrameDecoder.normalizeId3v2Genre]. Null when absent / blank / sentinel-filtered.
     */
    val genre: String? = null,
    /**
     * Composer from the TCOM (v2.3/v2.4) or TCM (v2.2) frame. Null when absent.
     */
    val composer: String? = null,
    /**
     * Compilation flag from the TCMP (v2.3/v2.4) or TCP (v2.2) iTunes-extension frame.
     * Accepts `"1"` / `"true"` (case-insensitive) → true; other values → null.
     */
    val compilation: Boolean? = null,
    /**
     * BPM (beats-per-minute) from the TBPM (v2.3/v2.4) or TBP (v2.2) frame. Parsed
     * from the first numeric segment before `.` (handles decimal form like `"128.5"`).
     * Domain-restricted to 1..999.
     */
    val bpm: Int? = null,
    /**
     * Initial musical key from the TKEY (v2.3/v2.4) or TKE (v2.2) frame. Null when absent.
     */
    val initialKey: String? = null,
    /**
     * MusicBrainz release (album-level) id — rank 1 of the
     * discriminator cascade. Sourced from a `TXXX`/`TXX` (v2.2 sibling) frame whose
     * description matches `MusicBrainz Album Id` or `MUSICBRAINZ_ALBUMID`
     * (case-tolerant). Null when absent.
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator (e.g. `"CD"`, `"Vinyl"`, `"SACD"`) — rank 2 of the
     * discriminator cascade. Sourced from the `TMED` (v2.3/v2.4) or `TMT` (v2.2 3-char
     * sibling) frame — direct frame-id branch, unlike the other three discriminators
     * which ride `TXXX`/`TXX`. Null when absent.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator — rank 3 of the discriminator cascade.
     * Sourced from a `TXXX`/`TXX` (v2.2 sibling) frame whose description matches
     * `VERSION` or `SUBTITLE` (case-tolerant). Null when absent.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator — rank 4 (weakest rung) of the discriminator cascade.
     * Sourced from a `TXXX`/`TXX` (v2.2 sibling) frame whose description matches
     * `CATALOGNUMBER` (case-tolerant). Null when absent.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode — rank 2 of the discriminator
     * cascade. Sourced from a `TXXX`/`TXX` (v2.2 sibling) frame whose description matches
     * `BARCODE` (case-tolerant). Null when absent.
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher, display-only (never enters the identity path). Sourced
     * from the `TPUB` (v2.3/v2.4) direct frame — unlike the other discriminator-table
     * axes, which ride `TXXX`/`TXX` — with a `TXXX:LABEL` alias, first-wins. Null when
     * absent.
     */
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) — track-level identity witness.
     * Sourced from the `TSRC` (v2.3/v2.4) or `TRC` (v2.2 3-char sibling) direct frame
     * — unlike the discriminator-table axes, which ride `TXXX`/`TXX`. Null when absent.
     */
    val isrc: String? = null,
    /**
     * Original-release date witness. Sourced from the `TDOR` (v2.3/v2.4) direct
     * frame or the legacy `TORY` frame — DISTINCT from [year], which reads the
     * recording `TYER`/`TDRC`/`TYE` family. Null when absent.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag. Sourced from a `TXXX`/`TXX`
     * (v2.2 sibling) frame whose description matches `STYLE` (case-tolerant).
     * Null when absent.
     */
    val style: String? = null,
    /**
     * Release-country witness. Sourced from a `TXXX`/`TXX` (v2.2 sibling) frame
     * whose description matches `RELEASECOUNTRY` (case-tolerant). Null when absent.
     */
    val country: String? = null,
    /**
     * Producer credit, display-only. Sourced from a FLAT `TXXX`/`TXX` (v2.2
     * sibling) frame whose description matches `PRODUCER` (case-tolerant) —
     * deliberately NOT `TIPL`/`IPLS`. Null when absent.
     */
    val producer: String? = null,
    /**
     * Engineer credit, display-only. Sourced from a FLAT `TXXX`/`TXX` (v2.2
     * sibling) frame whose description matches `ENGINEER` (case-tolerant) —
     * deliberately NOT `TIPL`/`IPLS`. Null when absent.
     */
    val engineer: String? = null,
    /**
     * Mixer credit, display-only. Sourced from a FLAT `TXXX`/`TXX` (v2.2
     * sibling) frame whose description matches `MIXER` (case-tolerant) —
     * deliberately NOT `TIPL`/`IPLS`. Null when absent.
     */
    val mixer: String? = null,
    /**
     * Every lyric text the tag carries, verbatim, in frame order: one candidate per `USLT`
     * (v2.2 `ULT`) frame and one per readable `SYLT` (v2.2 `SLT`) frame (timestamp format 2
     * or 1, content type 1 only). Empty when the tag holds none. **A passthrough** — never
     * merged or normalised, never read at scan time.
     */
    val lyricCandidates: List<LyricCandidate> = emptyList(),
) {
    /** True when at least one text tag is non-blank. */
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !album.isNullOrBlank()
}

/**
 * Metadata about an attached picture (APIC / PIC) frame extracted by [Id3v2FrameDecoder].
 *
 * The image bytes themselves are NOT copied into this object. Instead, [offsetWithinChunk]
 * and [size] describe the slice of the original chunk byte array that contains the raw image
 * bytes. The caller adds the chunk's absolute file position to [offsetWithinChunk] to obtain
 * the absolute file offset for [com.voxmachinaaudio.player.data.db.SongEntity.apicOffset].
 *
 * @param mime              MIME type string (e.g. `"image/jpeg"`, `"image/png"`).
 * @param pictureType       ID3v2 picture type byte (3 = front cover, 0 = other, etc.).
 * @param description       Picture description string (often empty).
 * @param offsetWithinChunk Offset of the image bytes WITHIN the chunk byte array.
 *                          **CAVEAT:** when [Id3v2Tags.tagLevelUnsyncApplied] is `true` (v2.3
 *                          tag-level unsync) OR [Id3v2Tags.perFrameUnsyncOnApic] is `true`
 *                          (v2.4 per-frame unsync on the APIC frame), this offset is into a
 *                          de-unsync'd in-memory buffer rather than the raw file bytes.
 *                          RAF-seek consumers MUST check BOTH signals and refuse the RAF-APIC
 *                          path when either is true, falling back to MediaMetadataRetriever.
 * @param size              Number of image bytes.
 */
data class Id3v2Picture(
    val mime: String,
    val pictureType: Int,
    val description: String,
    val offsetWithinChunk: Int,
    val size: Int,
)

/**
 * How [Id3v2FrameDecoder] walks a tag's frames.
 *
 * Not a capture flag: lyric candidates are collected in **every** mode (the decoders always
 * collect). The mode only decides what the walker does with frame *bodies* it has no use for.
 */
enum class Id3WalkMode {
    /** The scan walk: every frame body is copied before its arm runs. The default. */
    IDENTITY,

    /**
     * The play-time lyric read: the bodies of picture frames (`APIC` / `PIC`) are **skipped
     * by frame id before the body copy**, and (when the tag needs no de-unsync) the frames
     * are walked in place in the caller's chunk with no tag-body copy at all, so a tag
     * carrying a multi-megabyte cover is not copied again on every track change. A
     * structural skip — the walker never materialises those bytes — and therefore
     * [Id3v2Tags.picture] and its siblings stay `null` in this mode. (The caller's own read of
     * the tag chunk into [Id3v2FrameDecoder.decode]'s argument is outside the walker.)
     */
    LYRIC_READ,
}

/**
 * Pure-Kotlin ID3v2.2 / 2.3 / 2.4 frame walker.
 *
 * Callers pre-read the desired chunk (e.g. the first 64 KB of a file) and pass the
 * resulting [ByteArray]. This decoder does no file I/O. It returns null on any
 * truncated, corrupt, or unsupported input — it never throws.
 *
 * Spec compliance:
 * - ID3v2.2 (3-byte frame IDs, 3-byte big-endian size, no flags)
 * - ID3v2.3 (4-byte IDs, 4-byte big-endian size, 2-byte flags)
 * - ID3v2.4 (4-byte IDs, synchsafe 4-byte size, 2-byte flags)
 * - Tag-level unsynchronization (ID3v2.3 only — de-unsync entire tag body).
 *   A 2.4 tag with tag-level unsync set is REJECTED (deprecated per spec).
 * - Per-frame unsynchronization (ID3v2.4 only — de-unsync that frame's body).
 * - Text encodings: ISO-8859-1 (0x00), UTF-16 with BOM (0x01),
 *   UTF-16BE (0x02, 2.4 only), UTF-8 (0x03, 2.4 only).
 * - APIC priority: picture-type 3 (front cover) preferred; first-seen non-back
 *   fallback. Picture-type 4 (Back Cover) is NEVER selected — its presence is
 *   surfaced on [Id3v2Tags.sawBackCoverApic] instead.
 *
 * Hard rejects:
 * - Chunk < 10 bytes (header minimum)
 * - Magic != "ID3"
 * - Synchsafe-decoded tag size > 16 MiB
 * - 2.4 tag with tag-level unsync flag set
 */
object Id3v2FrameDecoder {

    /**
     * Maximum permitted ID3v2 tag body size, in bytes. Synchsafe-decoded `tagBodySize`
     * values exceeding this cap cause [decode] to return null (guards against malformed
     * or hostile size fields). Exposed as `internal` so two-phase head readers can clamp
     * their Phase-2 allocation to the same ceiling.
     */
    internal const val MAX_TAG_BODY_BYTES = 16 * 1024 * 1024  // 16 MiB hard limit

    // ID3v2 tag-level flag bits (byte at header offset 5)
    private const val FLAG_UNSYNC_V3 = 0x80       // tag-level unsync (ID3v2.3 and earlier)
    private const val FLAG_UNSYNC_V4 = 0x80       // same bit — but 2.4 tags must not use it

    // ID3v2.4 per-frame flag bits (in the second flags byte, offset 9 within frame header)
    private const val FRAME_FLAG_UNSYNC_V4 = 0x02 // bit 1 of the second flags byte
    private const val FRAME_FLAG_DLI_V4 = 0x01    // bit 0: a 4-byte synchsafe data length indicator leads the body
    private const val FRAME_FLAG_ENCRYPTED_V4 = 0x04
    private const val FRAME_FLAG_COMPRESSED_V4 = 0x08
    private const val FRAME_FLAG_GROUPING_V4 = 0x40 // a 1-byte group identity leads the body

    // ID3v2.3 frame format flags (second flags byte, `%ijk00000`; ID3v2.3.0 §3.3.1) —
    // read by the lyric arms only.
    private const val FRAME_FLAG_COMPRESSED_V3 = 0x80 // i: zlib; 4 bytes 'decompressed size' lead the body
    private const val FRAME_FLAG_ENCRYPTED_V3 = 0x40  // j: one encryption-method byte leads the body
    private const val FRAME_FLAG_GROUPING_V3 = 0x20   // k: one group-identifier byte leads the body

    /** The most a compressed lyric frame may inflate to (1 MiB of ACTUAL output; over it, no candidate). */
    private const val MAX_INFLATED_LYRIC_BYTES = 1 * 1024 * 1024

    /**
     * Decode an ID3v2 chunk. Returns null on truncated/corrupt chunk, bad magic,
     * oversized chunk (> 16 MiB), or any unhandled spec edge. Never throws.
     */
    fun decode(chunk: ByteArray, mode: Id3WalkMode = Id3WalkMode.IDENTITY): Id3v2Tags? = try {
        decodeInternal(chunk, mode)
    } catch (_: Throwable) {
        null
    }

    @Suppress("ReturnCount")
    private fun decodeInternal(chunk: ByteArray, mode: Id3WalkMode): Id3v2Tags? {
        // Minimum header: "ID3" + version(2) + flags(1) + size(4) = 10 bytes
        if (chunk.size < 10) return null
        if (chunk[0] != 'I'.code.toByte() ||
            chunk[1] != 'D'.code.toByte() ||
            chunk[2] != '3'.code.toByte()
        ) return null

        val majorVersion = chunk[3].toInt() and 0xFF  // 2, 3, or 4
        // chunk[4] = minor version (revision) — not needed for frame parsing
        val flags = chunk[5].toInt() and 0xFF

        // Synchsafe tag size (bytes 6-9)
        val tagBodySize = decodeSynchsafe4(chunk, 6)
        if (tagBodySize < 0 || tagBodySize > MAX_TAG_BODY_BYTES) return null
        if (chunk.size < 10 + tagBodySize) return null

        when (majorVersion) {
            2 -> {
                // ID3v2.2: no tag-level unsync in the spec (flag byte defined as all-zero).
                // We tolerate it silently (don't apply de-unsync on v2.2) — edge case.
            }
            3 -> {
                // ID3v2.3: tag-level unsync (applied to the whole body below).
            }
            4 -> {
                // ID3v2.4: tag-level unsync is deprecated. Reject.
                if (flags and FLAG_UNSYNC_V4 != 0) return null
            }
            else -> return null  // Unknown major version — reject.
        }
        val tagLevelUnsyncApplied = majorVersion == 3 && flags and FLAG_UNSYNC_V3 != 0

        // Body, start, end and base offset are computed once. The lyric read walks the frames IN PLACE
        // in [chunk] (start 10, end 10 + tagBodySize, base offset 0 — frame offsets come out identical)
        // unless the body needs the v2.3 tag-level de-unsync, so a tag carrying a multi-megabyte cover
        // is never copied here either. Every IDENTITY walk takes the copy (body = the tag body after
        // the 10-byte header, base offset 10).
        val body: ByteArray
        val start: Int
        val end: Int
        val base: Int
        if (mode == Id3WalkMode.LYRIC_READ && !tagLevelUnsyncApplied) {
            body = chunk
            start = 10
            end = 10 + tagBodySize
            base = 0
        } else {
            val copy = chunk.copyOfRange(10, 10 + tagBodySize)
            body = if (tagLevelUnsyncApplied) deUnsync(copy) else copy
            start = 0
            end = body.size
            base = 10
        }

        return walkFrames(
            body, majorVersion, baseOffset = base, tagLevelUnsyncApplied = tagLevelUnsyncApplied,
            mode = mode, frameStart = start, frameEnd = end,
        )
    }

    /**
     * Walk the frame sequence in [body] and accumulate decoded tag fields.
     *
     * [baseOffset] is the number of bytes before [body] in the original chunk
     * (always 10 for the standard 10-byte header). It is added to the intra-body
     * frame-data offsets so that [Id3v2Picture.offsetWithinChunk] refers to the
     * original chunk, not the (possibly de-unsync'd) body slice.
     *
     * [tagLevelUnsyncApplied] is propagated directly into [Id3v2Tags.tagLevelUnsyncApplied].
     * When true, [body] is a de-unsync'd copy and [Id3v2Picture.offsetWithinChunk] is an offset
     * into that buffer, NOT the raw file bytes. RAF-seek consumers (e.g. resolveArt) must refuse
     * the RAF path on these tags and fall back to MMR.
     *
     * Tag-level unsync (ID3v2.3): when applied, frame offsets are into the de-unsync'd buffer,
     * not raw file bytes. The signal is propagated to callers via [Id3v2Tags.tagLevelUnsyncApplied];
     * RAF-seek consumers (e.g. resolveArt) must refuse the RAF path on these tags and fall back
     * to MMR.
     *
     * Per-frame unsync (ID3v2.4) on the APIC frame: when the APIC frame carries the per-frame
     * unsync flag AND the de-unsync transform actually removed bytes, [frameDataBaseOffset] is a
     * raw-chunk position but [cursor] walks the de-unsync'd frame buffer — adding them yields a
     * meaningless offset (short by N bytes for each stuffing pair in the MIME/description prelude).
     * This case is signaled via [Id3v2Tags.perFrameUnsyncOnApic]. Consumers must check both
     * [Id3v2Tags.tagLevelUnsyncApplied] (v2.3) and [Id3v2Tags.perFrameUnsyncOnApic] (v2.4) to
     * safely use the offset for raw-file (RAF) seeks.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
    private fun walkFrames(
        body: ByteArray,
        majorVersion: Int,
        baseOffset: Int,
        tagLevelUnsyncApplied: Boolean = false,
        mode: Id3WalkMode = Id3WalkMode.IDENTITY,
        frameStart: Int = 0,
        frameEnd: Int = body.size,
    ): Id3v2Tags {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var year: Int? = null
        // Direct carrier (TPE2/TP2) and TXXX alias carrier are kept in DISTINCT slots and resolved
        // once, after the walk (see the resolution just before Id3v2Tags(...) below) — never merged
        // in-walk, so a trailing unconditional TPE2 write can never wipe an earlier-recovered
        // TXXX:ALBUMARTIST alias, regardless of frame order.
        var albumArtistDirect: String? = null
        var albumArtistAlias: String? = null
        var genre: String? = null
        var composer: String? = null
        var compilation: Boolean? = null
        var bpm: Int? = null
        var initialKey: String? = null
        var albumMbid: String? = null
        var albumMedia: String? = null
        var albumVersion: String? = null
        var albumCatalogNumber: String? = null
        var albumBarcode: String? = null
        var recordLabel: String? = null
        var isrc: String? = null
        var releaseDate: String? = null
        var style: String? = null
        var country: String? = null
        var producer: String? = null
        var engineer: String? = null
        var mixer: String? = null
        // Front-cover (type 3) preferred; first-seen NON-back fallback. A type-4
        // (Back Cover) frame is never selected.
        var picture: Id3v2Picture? = null
        // True when the selected APIC frame had the ID3v2.4 per-frame unsync flag set AND
        // the de-unsync transform was applied. When true the APIC offset is unsafe for RAF seeks.
        var perFrameUnsyncOnApic = false
        // True when ANY APIC/PIC frame of type 4 (Back Cover) was observed (GV-19 input).
        var sawBackCoverApic = false
        // Back-cover (type 4) ONLY, first-seen wins, kept independent of the front cascade above.
        var pictureBack: Id3v2Picture? = null
        // Per-frame unsync flag on the WINNING back frame, independent of perFrameUnsyncOnApic
        // (front-scoped). PIC (v2.2) has no per-frame flags — stays false for that arm.
        var perFrameUnsyncOnBackApic = false
        // Frame order; see Id3v2Tags.lyricCandidates.
        val lyricCandidates = ArrayList<LyricCandidate>(0)

        var pos = frameStart

        while (true) {
            // Padding (0x00 bytes) signals end of frames.
            if (pos >= frameEnd || body[pos] == 0.toByte()) break

            val frameId: String
            val frameSize: Int
            val frameFlagsB2: Int   // second flags byte (frame-level, ID3v2.3/2.4 only)

            when (majorVersion) {
                2 -> {
                    // ID3v2.2: 3-byte ID, 3-byte big-endian size, no flags.
                    if (pos + 6 > frameEnd) break
                    frameId = String(body, pos, 3, Charsets.ISO_8859_1)
                    frameSize = ((body[pos + 3].toInt() and 0xFF) shl 16) or
                        ((body[pos + 4].toInt() and 0xFF) shl 8) or
                        (body[pos + 5].toInt() and 0xFF)
                    frameFlagsB2 = 0
                    pos += 6
                }
                3 -> {
                    // ID3v2.3: 4-byte ID, 4-byte big-endian size, 2-byte flags.
                    if (pos + 10 > frameEnd) break
                    frameId = String(body, pos, 4, Charsets.ISO_8859_1)
                    frameSize = ((body[pos + 4].toInt() and 0xFF) shl 24) or
                        ((body[pos + 5].toInt() and 0xFF) shl 16) or
                        ((body[pos + 6].toInt() and 0xFF) shl 8) or
                        (body[pos + 7].toInt() and 0xFF)
                    frameFlagsB2 = body[pos + 9].toInt() and 0xFF
                    pos += 10
                }
                4 -> {
                    // ID3v2.4: 4-byte ID, synchsafe 4-byte size, 2-byte flags.
                    if (pos + 10 > frameEnd) break
                    frameId = String(body, pos, 4, Charsets.ISO_8859_1)
                    frameSize = decodeSynchsafe4(body, pos + 4)
                    frameFlagsB2 = body[pos + 9].toInt() and 0xFF
                    pos += 10
                }
                else -> break
            }

            if (frameSize <= 0 || pos + frameSize > frameEnd) break

            // The lyric read has no use for a cover: skip a picture frame's body by id BEFORE the copy
            // below, so its bytes are never materialised. (Position arithmetic only; nothing about the
            // frame is decoded.)
            if (mode == Id3WalkMode.LYRIC_READ && (frameId == "APIC" || frameId == "PIC")) {
                pos += frameSize
                continue
            }

            // Extract frame data — apply per-frame de-unsync for ID3v2.4 if flagged.
            var frameData: ByteArray = body.copyOfRange(pos, pos + frameSize)
            val frameDataBaseOffset = baseOffset + pos  // offset within original chunk

            if (majorVersion == 4 && (frameFlagsB2 and FRAME_FLAG_UNSYNC_V4 != 0)) {
                frameData = deUnsync(frameData)
            }

            pos += frameSize

            when (frameId) {
                "TIT2", "TT2" -> title = decodeTextFrame(frameData, majorVersion)
                "TPE1", "TP1" -> artist = decodeTextFrame(frameData, majorVersion)
                // TPE2 (ID3v2.3/v2.4) / TP2 (ID3v2.2): Band / Orchestra / Accompaniment —
                // the canonical album-artist carrier. Sentinel-defended via PlaceholderSentinels, then
                // watermark-defended via WatermarkSentinels (composition order: placeholder first, then
                // watermark). Independent of TPE1/TP1. Assigns UNCONDITIONALLY on every occurrence (last-wins
                // on repeated TPE2, unlike the TXXX alias arm's `== null` first-wins guard below) — this
                // asymmetry is why the direct/alias resolution must happen AFTER the walk, not in-walk (see
                // the alias arm and the resolution before Id3v2Tags(...) below).
                "TPE2", "TP2" -> {
                    val decoded = decodeTextFrame(frameData, majorVersion)
                    albumArtistDirect = WatermarkSentinels.albumArtistOrNull(
                        PlaceholderSentinels.albumArtistOrNull(decoded)
                    )
                }
                // TCON / TCO: genre. Sentinel-defended on the genre axis; normalizeId3v2Genre handles
                // parenthesized-legacy form (e.g. "(17)" → "Rock"). decodeTextFrame already NUL-split and
                // control-stripped the raw text.
                // NOTE: TCON is guarded by an `if (genre == null)` first-wins check; the TPE2 arm just above
                // is NOT — it assigns unconditionally (last tag wins). This asymmetry is intentional; do not
                // "fix" it into an inconsistency.
                "TCON", "TCO" -> {
                    if (genre == null) {
                        val raw = decodeTextFrame(frameData, majorVersion)
                        val normalized = normalizeId3v2Genre(raw)
                        genre = WatermarkSentinels.genreOrNull(
                            PlaceholderSentinels.albumArtistOrNull(normalized)
                        )
                    }
                }
                // TCOM / TCM: composer.
                "TCOM", "TCM" -> {
                    if (composer == null) composer = decodeTextFrame(frameData, majorVersion)
                }
                // TCMP / TCP: iTunes compilation extension. C-I8 narrow accept-set.
                "TCMP", "TCP" -> {
                    if (compilation == null) {
                        val raw = decodeTextFrame(frameData, majorVersion)
                        if (raw != null) {
                            val v = raw.trim().lowercase()
                            if (v == "1" || v == "true") compilation = true
                        }
                    }
                }
                // TBPM / TBP: BPM. C-I9 domain 1..999; tolerate decimal form.
                "TBPM", "TBP" -> {
                    if (bpm == null) {
                        val raw = decodeTextFrame(frameData, majorVersion)
                        bpm = raw?.substringBefore('.')?.trim()
                            ?.toIntOrNull()?.takeIf { it in 1..999 }
                    }
                }
                // TKEY / TKE: initial musical key.
                "TKEY", "TKE" -> {
                    if (initialKey == null) initialKey = decodeTextFrame(frameData, majorVersion)
                }
                // TMED: release-media discriminator (rank 2 of the cascade). Direct frame-id branch (unlike
                // the other three discriminators, which ride TXXX). TMT is the ID3v2.2 3-char sibling
                // ("Media type" in the ID3v2.2 frame table — NOT TME); the decoder is tri-version by house
                // convention, every frame pairs v2.3/2.4 with its v2.2 sibling.
                "TMED", "TMT" -> {
                    if (albumMedia == null) albumMedia = decodeTextFrame(frameData, majorVersion)
                }
                // TPUB: record label / publisher — direct frame-id branch (unlike the discriminator TXXX
                // axes; mirrors the TMED direct-frame shape above). No ID3v2.2 3-char sibling exists for TPUB
                // in the v2.2 frame table (publisher has no v2.2 slot); v2.2 files rely on the TXXX:LABEL
                // alias below instead.
                "TPUB" -> {
                    if (recordLabel == null) recordLabel = decodeTextFrame(frameData, majorVersion)
                }
                // TSRC: ID3v2.3/v2.4 International Standard Recording Code — direct frame-id branch
                // (unlike the TXXX discriminator axes; mirrors the TMED/TPUB direct-frame shape above).
                // TRC is the ID3v2.2 3-char sibling ("ISRC" in the ID3v2.2 frame table).
                "TSRC", "TRC" -> {
                    if (isrc == null) isrc = decodeTextFrame(frameData, majorVersion)
                }
                // TDOR: ID3v2.3/v2.4 "Date of Original Release" — direct frame-id branch (unlike the TXXX
                // discriminator axes below; mirrors the TMED/TPUB/TSRC direct-frame shape above). TORY is the
                // legacy ID3v2.3 sibling (renamed to TDOR at v2.4) — read as a fallback, same first-wins
                // discipline. DELIBERATELY separate from the TYER/TDRC/TYE recording-year arm above — no shared
                // var, no truncation to 4 digits.
                "TDOR", "TORY" -> {
                    if (releaseDate == null) releaseDate = decodeTextFrame(frameData, majorVersion)
                }
                // TXXX: user-defined text frame. Sub-dispatch on the description string (case-tolerant
                // match) for the remaining discriminator axes. TXX is the ID3v2.2 3-char sibling (same
                // [encoding][description]\0[value] body shape, reached via the v2.2 frame path —
                // decodeTxxxFrame is version-agnostic, so no separate parse logic is needed for the v2.2
                // sibling).
                "TXXX", "TXX" -> {
                    val (description, value) = decodeTxxxFrame(frameData, majorVersion) ?: (null to null)
                    if (description != null) {
                        when (description.trim().uppercase()) {
                            "MUSICBRAINZ ALBUM ID", "MUSICBRAINZ_ALBUMID" ->
                                if (albumMbid == null) albumMbid = value?.takeUnless { it.isBlank() }
                            "VERSION", "SUBTITLE" ->
                                if (albumVersion == null) albumVersion = value?.takeUnless { it.isBlank() }
                            "CATALOGNUMBER" ->
                                if (albumCatalogNumber == null) albumCatalogNumber = value?.takeUnless { it.isBlank() }
                            // BARCODE has no direct ID3v2 frame-id (unlike TPUB/TMED); TXXX:BARCODE is its sole carrier.
                            // TXXX:LABEL is the alias for the TPUB direct frame above — first-wins is enforced by TPUB
                            // being dispatched at its own frame-id case (may run before or after this TXXX frame
                            // depending on tag order) and this arm's own `== null` guard; whichever the walker
                            // encounters first wins, mirroring the VERSION/SUBTITLE alias discipline.
                            "BARCODE" ->
                                if (albumBarcode == null) albumBarcode = value?.takeUnless { it.isBlank() }
                            "LABEL" ->
                                if (recordLabel == null) recordLabel = value?.takeUnless { it.isBlank() }
                            // STYLE/RELEASECOUNTRY/PRODUCER/ENGINEER/MIXER have no direct ID3v2 frame-id — TXXX is
                            // their sole carrier, same discipline as BARCODE above. PRODUCER/ENGINEER/MIXER deliberately
                            // do NOT ride TIPL/IPLS (a real involved-people-list frame) — flat TXXX only.
                            "STYLE" ->
                                if (style == null) style = value?.takeUnless { it.isBlank() }
                            "RELEASECOUNTRY" ->
                                if (country == null) country = value?.takeUnless { it.isBlank() }
                            "PRODUCER" ->
                                if (producer == null) producer = value?.takeUnless { it.isBlank() }
                            "ENGINEER" ->
                                if (engineer == null) engineer = value?.takeUnless { it.isBlank() }
                            "MIXER" ->
                                if (mixer == null) mixer = value?.takeUnless { it.isBlank() }
                            // TXXX:ALBUMARTIST alias for the TPE2/TP2 direct carrier above. Sentinel-defended with the
                            // SAME composition as the canonical TPE2 arm — NOT left bare like the BARCODE/LABEL
                            // discriminator arms above, which are deliberately outside the sentinel scope. First-wins
                            // guard (`albumArtistAlias == null`) mirrors the other TXXX aliases in this table; the
                            // direct-vs-alias PRECEDENCE (not just first-wins within the alias) is resolved once, after
                            // the walk, below.
                            "ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST" ->
                                if (albumArtistAlias == null) {
                                    albumArtistAlias = WatermarkSentinels.albumArtistOrNull(
                                        PlaceholderSentinels.albumArtistOrNull(value?.takeUnless { it.isBlank() })
                                    )
                                }
                        }
                    }
                }
                "TALB", "TAL" -> album = decodeTextFrame(frameData, majorVersion)
                "TRCK", "TRK" -> {
                    val raw = decodeTextFrame(frameData, majorVersion)
                    trackNumber = raw?.substringBefore('/')?.trim()?.toIntOrNull()
                }
                // TPOS: ID3v2.3/v2.4 disc number (e.g. "2" or "2/3" → 2).
                // TPA:  ID3v2.2 equivalent.
                // Parsing mirrors TRCK: substringBefore('/') + trim + toIntOrNull.
                "TPOS", "TPA" -> {
                    val raw = decodeTextFrame(frameData, majorVersion)
                    discNumber = raw?.substringBefore('/')?.trim()?.toIntOrNull()
                }
                // TYER: ID3v2.3 recording year (4-digit string, e.g. "1985")
                // TDRC: ID3v2.4 recording time (ISO-8601; first 4 chars are the year)
                // TYE:  ID3v2.2 year equivalent
                "TYER", "TDRC", "TYE" -> {
                    val raw = decodeTextFrame(frameData, majorVersion)
                    if (year == null && raw != null) {
                        // Extract leading 4-digit year from strings like "1985" or "1985-03-12"
                        year = raw.take(4).toIntOrNull().asValidYear()
                    }
                }
                // USLT (v2.3/v2.4) / ULT (v2.2): unsynchronised lyrics — verbatim, one
                // candidate per frame, in frame order. A blank text is no candidate.
                "USLT", "ULT" -> lyricFrameBody(frameData, majorVersion, frameFlagsB2, mode)
                    ?.let { decodeUsltFrame(it, majorVersion) }
                    ?.let { lyricCandidates += LyricCandidate(LyricCarrier.ID3_USLT, it) }
                // SYLT (v2.3/v2.4) / SLT (v2.2): synchronised lyrics — see decodeSyltFrame
                // for the format / content-type refusals.
                "SYLT", "SLT" -> lyricFrameBody(frameData, majorVersion, frameFlagsB2, mode)
                    ?.let { decodeSyltFrame(it) }
                    ?.let { lyricCandidates += it }
                "APIC" -> {
                    val thisFrameHadPerFrameUnsync =
                        majorVersion == 4 && (frameFlagsB2 and FRAME_FLAG_UNSYNC_V4 != 0)
                    val pic = decodeApicFrame(frameData, frameDataBaseOffset, majorVersion)
                    if (pic != null) {
                        if (pic.pictureType == 4) {
                            // Back Cover — recorded as present, never selected as the front. Independent
                            // back-slot capture, first-seen wins.
                            sawBackCoverApic = true
                            if (pictureBack == null) {
                                pictureBack = pic
                                // The back frame's OWN per-frame-unsync flag is independent of the front's — a v2.4 file can
                                // carry a clean front APIC and a per-frame-unsync'd back APIC (or vice versa). Carried
                                // alongside the winning BACK picture, mirroring perFrameUnsyncOnApic's front-scoped carry below.
                                perFrameUnsyncOnBackApic = thisFrameHadPerFrameUnsync
                            }
                        } else if (picture == null || (pic.pictureType == 3 && picture!!.pictureType != 3)) {
                            // Prefer front cover (type 3); accept first-seen non-back otherwise.
                            picture = pic
                            // Carry the per-frame-unsync signal alongside the winning picture.
                            // If a later APIC (type 3) supersedes this one, we update the flag too.
                            perFrameUnsyncOnApic = thisFrameHadPerFrameUnsync
                        }
                    }
                }
                "PIC" -> {
                    // ID3v2.2 attached picture: encoding(1) + format(3 ASCII) + type(1) + desc + img
                    val pic = decodePicFrame(frameData, frameDataBaseOffset)
                    if (pic != null) {
                        if (pic.pictureType == 4) {
                            // Back Cover — recorded as present, never selected as the front. Independent
                            // back-slot capture, first-seen wins.
                            sawBackCoverApic = true
                            if (pictureBack == null) {
                                pictureBack = pic
                            }
                        } else if (picture == null || (pic.pictureType == 3 && picture!!.pictureType != 3)) {
                            picture = pic
                        }
                    }
                }
            }
        }

        // Resolve direct-vs-alias precedence ONCE, after the walk — never with an in-walk `?:` (a naive
        // in-walk merge would let a trailing unconditional TPE2 wipe an earlier-recovered TXXX alias).
        // `takeUnless { it.isBlank() }` is load-bearing: a blank direct value passes both sentinel sets
        // untouched, so only this collapses it to null and lets the alias speak.
        val albumArtist = albumArtistDirect?.takeUnless { it.isBlank() } ?: albumArtistAlias

        return Id3v2Tags(
            title = title,
            artist = artist,
            album = album,
            trackNumber = trackNumber,
            discNumber = discNumber,
            year = year,
            picture = picture,
            tagLevelUnsyncApplied = tagLevelUnsyncApplied,
            perFrameUnsyncOnApic = perFrameUnsyncOnApic,
            sawBackCoverApic = sawBackCoverApic,
            pictureBack = pictureBack,
            perFrameUnsyncOnBackApic = perFrameUnsyncOnBackApic,
            albumArtist = albumArtist,
            genre = genre,
            composer = composer,
            compilation = compilation,
            bpm = bpm,
            initialKey = initialKey,
            albumMbid = albumMbid,
            albumMedia = albumMedia,
            albumVersion = albumVersion,
            albumCatalogNumber = albumCatalogNumber,
            albumBarcode = albumBarcode,
            recordLabel = recordLabel,
            isrc = isrc,
            releaseDate = releaseDate,
            style = style,
            country = country,
            producer = producer,
            engineer = engineer,
            mixer = mixer,
            lyricCandidates = lyricCandidates,
        )
    }

    /**
     * Normalize an ID3v2 TCON/TCO genre frame body to a single textual genre.
     *
     * Handles two input shapes per the ID3v2 spec:
     *  - Plain text (`"Rock"`) → returned as-is (trimmed).
     *  - Parenthesized-legacy form (`"(17)"`, `"(17)Rock"`) → resolves the numeric
     *    index against the shared [ID3V1_GENRES] table. If `"(N)Text"` form is used,
     *    the resolved numeric label wins; if the index is out of range, falls back to
     *    the trailing text (if any).
     *
     * The NUL-split multi-value case (v2.4 multi-string convention) is retired from this
     * function: [raw] arrives already NUL-split and
     * control-byte-stripped by [decodeTextFrame]'s `normalizeTagText` call at the frame's
     * single derivation point, so `raw` here never contains an embedded NUL. The
     * parenthesized-legacy `(N)→Rock` resolution runs after that primitive.
     *
     * Returns null on empty input. Blank-after-normalization → null.
     */
    @Suppress("ReturnCount")
    internal fun normalizeId3v2Genre(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // Parenthesized-legacy form: "(17)" or "(17)Rock".
        if (trimmed.startsWith('(')) {
            val closeIdx = trimmed.indexOf(')')
            if (closeIdx > 1) {
                val indexStr = trimmed.substring(1, closeIdx)
                val idx = indexStr.toIntOrNull()
                if (idx != null && idx in ID3V1_GENRES.indices) {
                    return ID3V1_GENRES[idx]
                }
                // Fallback: trailing text after `)` if present.
                val trailing = trimmed.substring(closeIdx + 1).trim()
                if (trailing.isNotEmpty()) return trailing
                return null
            }
        }
        return trimmed
    }


    /**
     * Decode an ID3v2 text frame body.
     *
     * Structure: encoding byte (1) + encoded string (rest, null-terminated optional).
     * Strips trailing null terminators. Returns null on empty or malformed frame.
     *
     * This is the per-text-field application point for [normalizeTagText] (`splitFirstNonBlank` +
     * control-byte strip) — every caller of this function (title/artist/album/composer/genre-raw/etc.)
     * rides the single derivation point. Blank-after-normalization → null.
     */
    private fun decodeTextFrame(data: ByteArray, majorVersion: Int): String? {
        if (data.isEmpty()) return null
        val encoding = data[0].toInt() and 0xFF
        if (data.size < 2) return null
        val textBytes = data.copyOfRange(1, data.size)
        return normalizeTagText(decodeString(textBytes, encoding, majorVersion))
    }


    /**
     * Decode a TXXX (user-defined text information) frame body.
     *
     * Structure: `[encoding byte][description]\0[value]` — description is
     * null-terminated (single null for 8-bit encodings, double null for UTF-16
     * encodings), same shape as the APIC description field. Reuses [decodeString] +
     * [findDoubleNull] (the file's existing string-decoding primitives) — no new
     * decoding logic.
     *
     * Returns `(description, value)` or null on truncated/malformed input. Either
     * component of the pair may itself be null after [decodeString] blank-collapse.
     *
     * [normalizeTagText] applies to the **value**
     * only — the description is a TXXX label (dispatch key, matched case-insensitively by
     * callers), not an identity-text field, and is explicitly exempt.
     */
    @Suppress("ReturnCount")
    private fun decodeTxxxFrame(data: ByteArray, majorVersion: Int): Pair<String?, String?>? {
        if (data.isEmpty()) return null
        var cursor = 0
        val encoding = data[cursor++].toInt() and 0xFF

        val isWide = encoding == 1 || encoding == 2
        val descEnd = if (isWide) {
            findDoubleNull(data, cursor) ?: return null
        } else {
            data.indexOf(0.toByte(), cursor) ?: return null
        }
        val descBytes = data.copyOfRange(cursor, descEnd)
        val description = decodeString(descBytes, encoding, majorVersion)
        cursor = descEnd + if (isWide) 2 else 1

        if (cursor > data.size) return null
        val valueBytes = data.copyOfRange(cursor, data.size)
        val value = normalizeTagText(decodeString(valueBytes, encoding, majorVersion))
        return description to value
    }


    /**
     * The body of a lyric frame with its format-flag prefix removed and, when compressed,
     * inflated — for the **lyric arms only**: the shared walker
     * hands every other frame its raw bytes and stays as it was.
     * Left in place, a prefix would be read as the encoding and the language
     * and the listener shown the wrong words.
     *
     * **The layouts (verified against the specifications):**
     *  - **ID3v2.4** (`id3.org/id3v2.4.0-structure` §4.1 / §4.1.2): second flag byte
     *    `%0h00kmnp` — `h` grouping `0x40`, `k` compression `0x08`, `m` encryption `0x04`,
     *    `n` unsynchronisation `0x02`, `p` data length indicator `0x01`. The additional header
     *    fields follow the frame header "in the same order as the flags that indicates them"
     *    (§4.1): the group-identifier byte (`h`), the encryption-method byte (`m`), then the
     *    4-byte synchsafe data length indicator (`p`). Compression "requires the 'Data Length
     *    Indicator' bit to be set as well" (§4.1.2). Per-frame de-unsync has already run (the
     *    walker applies it first, as the spec orders).
     *  - **ID3v2.3** (`id3.org/id3v2.3.0` §3.3.1): second flag byte `%ijk00000` — `i`
     *    compression `0x80` (zlib, "4 bytes for 'decompressed size' appended to the frame
     *    header"), `j` encryption `0x40` (one method byte), `k` grouping `0x20` (one group
     *    byte), the additions in the order of the flags: decompressed size, then encryption
     *    method, then group identifier; "not subject to encryption or compression".
     *
     * **Compressed -> INFLATED, never refused** (`java.util.zip.Inflater`).
     * The declared size (the v2.3 decompressed size, the v2.4 data length indicator) is a
     * HINT, not an authority: it is skipped, never trusted to size a buffer or to reject a
     * frame; the bound is on the ACTUAL inflated output ([MAX_INFLATED_LYRIC_BYTES], 1 MiB;
     * over it, or a truncated or corrupt stream, no candidate — never a truncated text). **The
     * inflate runs only when [mode] is [Id3WalkMode.LYRIC_READ]**: the scan discards lyrics, so
     * it never pays an inflate for them — in [Id3WalkMode.IDENTITY] a compressed
     * lyric frame yields no candidate, as it always has. An **encrypted** frame is unreadable
     * by anyone without the registered method: no candidate.
     *
     * Returns `null` for those and for a prefix longer than the body; [frameData] itself for
     * v2.2 and for a v2.3 / v2.4 frame with no prefix flag.
     */
    private fun lyricFrameBody(frameData: ByteArray, majorVersion: Int, formatFlags: Int, mode: Id3WalkMode): ByteArray? {
        val compressed: Boolean
        var skip = 0
        when (majorVersion) {
            3 -> {
                if (formatFlags and FRAME_FLAG_ENCRYPTED_V3 != 0) return null
                compressed = formatFlags and FRAME_FLAG_COMPRESSED_V3 != 0
                if (compressed) skip += 4 // decompressed size (a hint)
                if (formatFlags and FRAME_FLAG_GROUPING_V3 != 0) skip += 1
            }
            4 -> {
                if (formatFlags and FRAME_FLAG_ENCRYPTED_V4 != 0) return null
                compressed = formatFlags and FRAME_FLAG_COMPRESSED_V4 != 0
                if (formatFlags and FRAME_FLAG_GROUPING_V4 != 0) skip += 1
                if (formatFlags and FRAME_FLAG_DLI_V4 != 0) skip += 4 // data length indicator (a hint)
            }
            else -> return frameData
        }
        if (compressed && mode != Id3WalkMode.LYRIC_READ) return null
        val payload = when {
            skip == 0 -> frameData
            skip >= frameData.size -> return null
            else -> frameData.copyOfRange(skip, frameData.size)
        }
        return if (compressed) inflateLyricBody(payload) else payload
    }

    /**
     * Inflates a zlib stream [source], bounded on its ACTUAL output at
     * [MAX_INFLATED_LYRIC_BYTES]: `null` over the cap, for a truncated or corrupt stream, and
     * for one that wants a preset dictionary. Memory held is at most the cap plus one 8 KiB
     * chunk, whatever the stream (and whatever size it declared) — a bomb is abandoned the
     * moment its output passes the cap.
     */
    private fun inflateLyricBody(source: ByteArray): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(source)
            val out = ByteArrayOutputStream(source.size.coerceIn(64, 64 * 1024))
            val chunk = ByteArray(8 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(chunk)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
                if (out.size() + n > MAX_INFLATED_LYRIC_BYTES) return null
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    /**
     * Decode a `USLT` (v2.2 `ULT`) body: encoding(1) + language(3) + content descriptor
     * (encoding-aware terminator) + lyrics text (the rest) — ID3v2.3 §4.9 / ID3v2.4 §4.8,
     * templated on [decodeTxxxFrame]. The text is **verbatim**: no [normalizeTagText] (it
     * strips the newlines a verse is made of), each string carrying its own UTF-16 BOM
     * through [decodeString]. Returns `null` for a malformed body or a blank text.
     */
    @Suppress("ReturnCount")
    private fun decodeUsltFrame(data: ByteArray, majorVersion: Int): String? {
        if (data.size < 5) return null
        val encoding = data[0].toInt() and 0xFF
        val isWide = encoding == 1 || encoding == 2
        val descEnd = if (isWide) {
            findDoubleNull(data, 4) ?: return null
        } else {
            data.indexOf(0.toByte(), 4) ?: return null
        }
        val textStart = descEnd + if (isWide) 2 else 1
        if (textStart > data.size) return null
        val text = decodeString(data.copyOfRange(textStart, data.size), encoding, majorVersion)
        return text?.takeUnless { it.isBlank() }
    }

    /**
     * Decode a `SYLT` (v2.2 `SLT`) body: encoding(1) + language(3) + **timestamp format**(1)
     * + **content type**(1) + content descriptor, then `(text, terminator, 4-byte big-endian
     * unsigned time)` entries — ID3v2.3 §4.10 / ID3v2.4 §4.9 (PL-28).
     *
     * Refusals (no candidate, never a guess): a content type other than `1` (lyrics) —
     * transcriptions, chords, events and URLs are not verse; a timestamp format other than
     * `1` or `2`; a body with no entry.
     *
     * - **Format 2** (absolute milliseconds): the candidate carries the raw units as
     *   `preSplit` and their line-joined text.
     * - **Format 1** (MPEG frames): the times are not milliseconds the decoder can read, so the
     *   candidate arrives as [LyricCarrier.ID3_SYLT] with `preSplit = null` and the text
     *   joined — the classifier shows it static.
     *
     * Every text unit is decoded on its own, with the byte order of the last UTF-16 BOM seen
     * remembered for units that omit one (writers differ on whether each syllable carries a
     * BOM; the spec default without one is big-endian).
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun decodeSyltFrame(data: ByteArray): LyricCandidate? {
        if (data.size < 7) return null
        val encoding = data[0].toInt() and 0xFF
        val timestampFormat = data[4].toInt() and 0xFF
        val contentType = data[5].toInt() and 0xFF
        if (contentType != 1) return null
        if (timestampFormat != 1 && timestampFormat != 2) return null

        val isWide = encoding == 1 || encoding == 2
        val terminatorLen = if (isWide) 2 else 1
        fun terminatorAt(from: Int): Int? =
            if (isWide) findDoubleNull(data, from) else data.indexOf(0.toByte(), from)

        var cursor = (terminatorAt(6) ?: return null) + terminatorLen
        var utf16Order: java.nio.charset.Charset = Charsets.UTF_16BE
        val units = ArrayList<Pair<Long, String>>()
        while (cursor < data.size) {
            val textEnd = terminatorAt(cursor) ?: break
            var textStart = cursor
            val charset = when (encoding) {
                1 -> {
                    if (textEnd - textStart >= 2) {
                        val b0 = data[textStart].toInt() and 0xFF
                        val b1 = data[textStart + 1].toInt() and 0xFF
                        if (b0 == 0xFF && b1 == 0xFE) { utf16Order = Charsets.UTF_16LE; textStart += 2 }
                        else if (b0 == 0xFE && b1 == 0xFF) { utf16Order = Charsets.UTF_16BE; textStart += 2 }
                    }
                    utf16Order
                }
                2 -> Charsets.UTF_16BE
                3 -> Charsets.UTF_8
                else -> Charsets.ISO_8859_1
            }
            val text = String(data, textStart, textEnd - textStart, charset)
            cursor = textEnd + terminatorLen
            if (cursor + 4 > data.size) break
            val time = ((data[cursor].toLong() and 0xFF) shl 24) or
                ((data[cursor + 1].toLong() and 0xFF) shl 16) or
                ((data[cursor + 2].toLong() and 0xFF) shl 8) or
                (data[cursor + 3].toLong() and 0xFF)
            cursor += 4
            units += time to text
        }
        if (units.isEmpty()) return null
        val text = SyltLines.toText(units)
        if (text.isBlank()) return null
        return LyricCandidate(
            carrier = LyricCarrier.ID3_SYLT,
            text = text,
            preSplit = if (timestampFormat == 2) units else null,
        )
    }

    // -------------------------------------------------------------------------
    // APIC frame decoding (ID3v2.3 / 2.4)
    // -------------------------------------------------------------------------

    /**
     * Decode an APIC frame body.
     *
     * Structure: encoding(1) + MIME(ISO-8859-1 null-terminated) + type(1) +
     *            description(null-terminated, encoding-aware) + image bytes.
     *
     * [baseOffset] is the offset of [data[0]] within the original chunk.
     */
    @Suppress("ReturnCount")
    private fun decodeApicFrame(
        data: ByteArray,
        baseOffset: Int,
        majorVersion: Int,
    ): Id3v2Picture? {
        if (data.size < 4) return null
        var cursor = 0

        val encoding = data[cursor++].toInt() and 0xFF

        // MIME type: ISO-8859-1, null-terminated.
        val mimeEnd = data.indexOf(0.toByte(), cursor) ?: return null
        val mime = String(data, cursor, mimeEnd - cursor, Charsets.ISO_8859_1)
        cursor = mimeEnd + 1

        if (cursor >= data.size) return null
        val pictureType = data[cursor++].toInt() and 0xFF

        // Description: null-terminated, encoding-aware (single null for 8-bit, double null for 16-bit).
        val isWide = encoding == 1 || encoding == 2
        val descEnd = if (isWide) {
            findDoubleNull(data, cursor) ?: return null
        } else {
            data.indexOf(0.toByte(), cursor) ?: return null
        }
        val descBytes = data.copyOfRange(cursor, descEnd)
        val description = decodeString(descBytes, encoding, majorVersion) ?: ""
        cursor = descEnd + if (isWide) 2 else 1

        if (cursor > data.size) return null
        val imageSize = data.size - cursor
        if (imageSize <= 0) return null

        return Id3v2Picture(
            mime = mime.ifBlank { "image/jpeg" },
            pictureType = pictureType,
            description = description,
            offsetWithinChunk = baseOffset + cursor,
            size = imageSize,
        )
    }

    // -------------------------------------------------------------------------
    // PIC frame decoding (ID3v2.2)
    // -------------------------------------------------------------------------

    /**
     * Decode a PIC frame body (ID3v2.2).
     *
     * Structure: encoding(1) + image-format(3 ASCII, e.g. "JPG") + type(1) +
     *            description(null-terminated, encoding-aware) + image bytes.
     */
    @Suppress("ReturnCount")
    private fun decodePicFrame(data: ByteArray, baseOffset: Int): Id3v2Picture? {
        if (data.size < 6) return null
        var cursor = 0

        val encoding = data[cursor++].toInt() and 0xFF

        // 3-byte image format (e.g. "JPG", "PNG").
        val formatStr = String(data, cursor, 3, Charsets.ISO_8859_1).trim()
        val mime = when (formatStr.uppercase()) {
            "JPG" -> "image/jpeg"
            "PNG" -> "image/png"
            "GIF" -> "image/gif"
            else -> "image/${formatStr.lowercase()}"
        }
        cursor += 3

        if (cursor >= data.size) return null
        val pictureType = data[cursor++].toInt() and 0xFF

        // Description: null-terminated, encoding-aware.
        val isWide = encoding == 1 || encoding == 2
        val descEnd = if (isWide) {
            findDoubleNull(data, cursor) ?: return null
        } else {
            data.indexOf(0.toByte(), cursor) ?: return null
        }
        cursor = descEnd + if (isWide) 2 else 1

        if (cursor > data.size) return null
        val imageSize = data.size - cursor
        if (imageSize <= 0) return null

        return Id3v2Picture(
            mime = mime,
            pictureType = pictureType,
            description = "",
            offsetWithinChunk = baseOffset + cursor,
            size = imageSize,
        )
    }


    /**
     * Decode a byte sequence using the ID3v2 encoding byte convention.
     *
     * - 0x00 — ISO-8859-1
     * - 0x01 — UTF-16 with BOM (little-endian or big-endian based on BOM)
     * - 0x02 — UTF-16BE (ID3v2.4 only; treated as UTF-16BE regardless of version)
     * - 0x03 — UTF-8 (ID3v2.4 only; treated as UTF-8 regardless of version)
     *
     * Strips trailing null terminators. Returns null if the bytes are empty.
     */
    private fun decodeString(bytes: ByteArray, encoding: Int, @Suppress("UNUSED_PARAMETER") majorVersion: Int): String? {
        if (bytes.isEmpty()) return null
        // Strip trailing null bytes (single or paired depending on encoding).
        val trimmed = when (encoding) {
            1, 2 -> trimTrailingDoubleNulls(bytes)
            else -> trimTrailingNulls(bytes)
        }
        if (trimmed.isEmpty()) return null
        return when (encoding) {
            0x00 -> String(trimmed, Charsets.ISO_8859_1)
            0x01 -> String(trimmed, Charsets.UTF_16)    // Java's UTF_16 reads BOM automatically
            0x02 -> String(trimmed, Charsets.UTF_16BE)
            0x03 -> String(trimmed, Charsets.UTF_8)
            else -> String(trimmed, Charsets.ISO_8859_1) // unknown encoding — best effort
        }
    }


    /**
     * Apply the ID3v2 de-unsynchronization transform: replace every 0xFF 0x00 pair
     * with a single 0xFF, and every 0xFF 0x00 0x00 with 0xFF 0x00.
     * This is the inverse of the "unsynchronization" that was applied when writing.
     */
    private fun deUnsync(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var w = 0
        var i = 0
        while (i < data.size) {
            val b = data[i]
            out[w++] = b
            if (b == 0xFF.toByte() && i + 1 < data.size && data[i + 1] == 0x00.toByte()) {
                i += 2  // consume the stuffed 0x00
            } else {
                i++
            }
        }
        return out.copyOf(w)
    }


    /**
     * Decode a 4-byte synchsafe integer at [offset] in [data].
     * Each byte contributes 7 bits; the MSB of each byte is always 0.
     * Returns -1 if any byte has its MSB set (malformed).
     */
    private fun decodeSynchsafe4(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return -1
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        val b3 = data[offset + 3].toInt() and 0xFF
        if (b0 or b1 or b2 or b3 and 0x80 != 0) return -1
        return (b0 shl 21) or (b1 shl 14) or (b2 shl 7) or b3
    }


    /** Find the first occurrence of [target] in [data] at or after [from]. Returns null if absent. */
    private fun ByteArray.indexOf(target: Byte, from: Int): Int? {
        for (i in from until size) if (this[i] == target) return i
        return null
    }

    /** Find the first even-aligned double-null (0x00 0x00) at or after [from]. Returns null if absent. */
    private fun findDoubleNull(data: ByteArray, from: Int): Int? {
        // Align to even boundary relative to [from] so we don't split a character.
        var i = from
        while (i + 1 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) return i
            i += 2
        }
        return null
    }

    private fun trimTrailingNulls(bytes: ByteArray): ByteArray {
        var end = bytes.size
        while (end > 0 && bytes[end - 1] == 0.toByte()) end--
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }

    private fun trimTrailingDoubleNulls(bytes: ByteArray): ByteArray {
        var end = bytes.size
        while (end >= 2 && bytes[end - 1] == 0.toByte() && bytes[end - 2] == 0.toByte()) end -= 2
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }
}
