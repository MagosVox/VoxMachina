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

import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.common.normalizeTagText
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Pure-Kotlin APEv2 footer-tag decoder.
 *
 * Spec reference: APEv2 specification (Monkey's Audio / WavPack / Musepack).
 *
 * # Two entry points
 *
 * This decoder exposes two structurally non-equivalent
 * entry points with distinct I/O contracts:
 *
 * **[decodeWalker]** — `(FileChannel, fileSize: Long) -> ApeV2Tags?`. **Production entry.**
 * Streaming sliding-window iterator. Reads a 672 B footer probe, parses
 * `tagSize`/`itemCount`, then per-item iterates via a 4 KB sliding window refilled on
 * cache-miss. Text/locator values are read into memory bounded by [MAX_TEXT_VALUE_BYTES];
 * binary cover-art values get a 256 B sniff for MIME-sniff + description-null-term scan,
 * with payload bytes skip-advanced via channel arithmetic (never enter process memory).
 * Walker handles arbitrary item ordering (cover-first / cover-middle / cover-last /
 * large-cuesheet-interleaved).
 *
 * **[decode]** — `(ByteArray, tailFileOffset: Long) -> ApeV2Tags?`. **Annotated
 * `@Deprecated(WARNING)` for production callers.** Retained for (a) the walker's
 * whole-tag fast path (when `tagSize <= ITEMS_WINDOW_BYTES`, walker bulk-reads
 * items + footer and delegates here for byte-identity), and (b) in-memory test
 * fixtures that pre-date the walker. Production paths should call [decodeWalker]
 * directly so the cover-art payload bytes never enter process memory.
 *
 * **Walker-vs-bulk byte-identity:** both entries emit
 * field-equal `ApeV2Tags` on any fixture where both complete without null —
 * enforced by `ApeV2FrameDecoderWalkerTest.byte_identity_walker_vs_bulk_large`.
 *
 * # Footer layout (32 bytes at end-of-tag)
 *
 *   0..7    "APETAGEX" magic
 *   8..11   version (u32 LE) — typically 2000
 *   12..15  tag size (u32 LE) — bytes from first item to end of footer
 *   16..19  item count (u32 LE)
 *   20..23  flags (u32 LE) — bit 31 = is-header, bit 30 = has-header, bit 29 = has-footer
 *   24..31  reserved (8 zero bytes)
 *
 * # Item walk (forward from `tagStart = footerEnd - tagSize`)
 *
 *   [value size: u32 LE][flags: u32 LE][key: null-terminated ASCII][value: <size> bytes]
 *   item flags bits 1..2: 0 = UTF-8 text, 1 = binary, 2 = locator, 3 = reserved
 *
 * # Hard rejects
 *
 *   - Preamble missing in last 64 KiB scan ([decode]) or within 512 B backward scan
 *     of expected footer position ([decodeWalker]).
 *   - tagSize > [MAX_TAG_SIZE] (16 MiB).
 *   - itemCount > [MAX_ITEM_COUNT] (64).
 *   - Truncated item header / value.
 *
 * # Recognition scope
 *
 * Footer-form only — the in-the-wild convention. Files using the leading-header
 * form (APEv2 placed at offset 0 rather than at end-of-file) are not currently
 * recognized; surface a follow-up if such files appear.
 */
object ApeV2FrameDecoder {

    private const val PREAMBLE = "APETAGEX"
    private const val FOOTER_SIZE = 32

    /**
     * Maximum APEv2 tag size (whole tag including footer). 16 MiB matches
     * [com.voxmachinaaudio.player.data.Id3v2FrameDecoder.MAX_TAG_BODY_BYTES]
     * — both tag-format readers agree on what "too big" means. Tags larger than
     * this are pathological / hostile and clean-rejected.
     */
    private const val MAX_TAG_SIZE = 16 * 1024 * 1024  // 16 MiB hard limit

    private const val MAX_ITEM_COUNT = 64
    private const val ID3V1_FOOTER_SIZE = 128
    private const val ID3V1_MAGIC = "TAG"

    private const val ITEM_TYPE_MASK = 0x6           // bits 1..2 of item flags
    private const val ITEM_TYPE_UTF8 = 0x0
    private const val ITEM_TYPE_BINARY = 0x2
    private const val ITEM_TYPE_LOCATOR = 0x4

    /** Sliding-window read size for the streaming walker. Headers + small text values
     *  fit in one window; large values trigger separate ranged reads. */
    private const val ITEMS_WINDOW_BYTES = 4 * 1024

    /** Bytes read for binary cover-art MIME-sniff + description-null-term scan. */
    private const val MAX_DESCRIPTION_SCAN_LEN = 256

    /** Bounded backward scan from the expected footer position within the 672 B
     *  footer probe. Preserves tolerance for non-standard trailing bytes after the
     *  APEv2 footer (today's [decode]-path bulk scan tolerates up to 64 KiB; walker
     *  reduces this to 512 B — anything beyond is encoder pathology). */
    private const val BACKWARD_PREAMBLE_SCAN = 512

    /** Maximum text/locator value size accepted by the walker. 1 MiB covers any
     *  plausible real-world cuesheet (single-CD ~3-8 KiB; 2-CD ~8-16 KiB;
     *  4-CD box-set verbose CUE with per-track PERFORMER+SONGWRITER+multi-language
     *  TITLE+EAC REM ~50-100 KiB; degenerate hand-edited ~500 KiB). Items exceeding
     *  this are pathological — either malformed or hostile (DoS surface). Per
     *  walker invariant I12 exception (a), oversized text items are skip-advanced
     *  silently; picture witness + other text items remain valid. */
    private const val MAX_TEXT_VALUE_BYTES = 1 * 1024 * 1024  // 1 MiB

    /** APEv2 keys are 2-255 ASCII bytes per spec. `MAX_KEY_LEN = 256` is the
     *  walker's scan-window allocation budget — it accommodates the maximum
     *  spec-legal 255-byte key plus the trailing null terminator in a single
     *  read. The walker's `indexOfNull` scan limit (`keyScanLimit`) effectively
     *  enforces a 255-byte ceiling on the key bytes themselves: a 256-byte
     *  super-spec key cannot fit within the scan-range arithmetic and triggers
     *  whole-tag reject. Keys spanning
     *  multiple sliding windows are not constructable under this budget — the
     *  walker pre-reads `8 + MAX_KEY_LEN = 264` bytes per item header read,
     *  guaranteeing any spec-legal key is in-window. */
    private const val MAX_KEY_LEN = 256

    /** Footer probe size: 32 B (footer) + 128 B (potential ID3v1) + 512 B (backward
     *  preamble scan window) = 672 B. */
    private const val FOOTER_PROBE_BYTES = FOOTER_SIZE + ID3V1_FOOTER_SIZE + BACKWARD_PREAMBLE_SCAN


    /**
     * **Production entry.** Streaming sliding-window iterator over the APEv2 footer
     * at the tail of [channel] (file size [fileSize]). Returns null on absent /
     * malformed footer or on pathological inputs (see § Hard rejects in class KDoc).
     *
     * Cover-art payload bytes never enter process memory — the walker reads 256 B
     * for MIME-sniff + description-null-term scan, records `(absoluteOffset, size)`,
     * and advances past the payload via channel arithmetic.
     */
    fun decodeWalker(channel: FileChannel, fileSize: Long): ApeV2Tags? =
        decodeWalkerInternal(channel, fileSize)?.tags

    /**
     * Diagnostic walker entry — returns both the decoded tags and the count of
     * sliding-window refills. Used by `T-walker-14` to assert the streaming
     * behavior structurally (two-sided bound `5..8` on the multi-window worst case).
     *
     * Production callers should use [decodeWalker] (refill count is internal detail).
     */
    @VisibleForTesting
    internal fun decodeWalkerWithDiagnostics(channel: FileChannel, fileSize: Long): WalkerResult? =
        decodeWalkerInternal(channel, fileSize)

    /**
     * **Bulk-buffer entry.** Decode the APEv2 footer present in [tail]. [tail] is the
     * last N bytes of the file (recommended 64 KiB; min [FOOTER_SIZE]).
     * [tailFileOffset] is the absolute file offset of `tail[0]` — added into
     * [ApeV2Picture.offsetWithinChunk] so the resulting offset is absolute-file-position.
     * Returns null on absent/malformed APEv2.
     *
     * **Deprecated for production callers.** Use
     * [decodeWalker] instead — the bulk entry loads cover-art payload bytes into
     * memory whereas the walker skip-advances past them via channel arithmetic.
     * Retained for (a) the walker's whole-tag fast path delegation when
     * `tagSize <= ITEMS_WINDOW_BYTES`, and (b) in-memory test fixtures that
     * pre-date the walker.
     */
    @Deprecated(
        message = "Production callers should use decodeWalker(FileChannel, Long); " +
            "retained for fast-path delegation and test fixtures.",
        level = DeprecationLevel.WARNING,
    )
    fun decode(tail: ByteArray, tailFileOffset: Long = 0L): ApeV2Tags? = try {
        decodeInternal(tail, tailFileOffset)
    } catch (_: Throwable) {
        null
    }

    /** Walker result with diagnostic counters. */
    @VisibleForTesting
    internal data class WalkerResult(
        val tags: ApeV2Tags,
        val windowRefillCount: Int,
    )

    // ─────────────────────────────────────────────────────────────────────────
    // Bulk-buffer decoder (legacy; backs the walker's whole-tag fast path)
    // ─────────────────────────────────────────────────────────────────────────

    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private fun decodeInternal(tail: ByteArray, tailFileOffset: Long): ApeV2Tags? {
        if (tail.size < FOOTER_SIZE) return null

        // Skip ID3v1 footer (128 bytes) if present at the end before searching for APEv2.
        var searchEnd = tail.size
        if (searchEnd >= ID3V1_FOOTER_SIZE) {
            val id3Off = searchEnd - ID3V1_FOOTER_SIZE
            if (tail[id3Off] == 'T'.code.toByte() &&
                tail[id3Off + 1] == 'A'.code.toByte() &&
                tail[id3Off + 2] == 'G'.code.toByte()
            ) {
                searchEnd = id3Off
            }
        }
        if (searchEnd < FOOTER_SIZE) return null

        val footerStart = locatePreamble(tail, searchEnd) ?: return null

        val tagSize = readU32Le(tail, footerStart + 12)
        val itemCount = readU32Le(tail, footerStart + 16)

        if (tagSize <= 0 || tagSize > MAX_TAG_SIZE) return null
        if (itemCount <= 0 || itemCount > MAX_ITEM_COUNT) return null
        if (tagSize < FOOTER_SIZE) return null
        if (tagSize == FOOTER_SIZE && itemCount > 0) return null
        val itemsStart = footerStart + FOOTER_SIZE - tagSize
        if (itemsStart < 0) return null

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var year: Int? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var genre: String? = null
        var albumArtist: String? = null
        var picture: ApeV2Picture? = null
        // Independent back-cover slot.
        var pictureBack: ApeV2Picture? = null
        var cueSheetRaw: String? = null
        // Item order; see ApeV2Tags.lyricCandidates.
        val lyricCandidates = ArrayList<LyricCandidate>(0)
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

        var pos = itemsStart
        val itemsEnd = footerStart  // items must not extend into footer

        var i = 0
        while (i < itemCount) {
            if (pos + 8 > itemsEnd) return null  // truncated item header
            val valueSize = readU32Le(tail, pos)
            val itemFlags = readU32Le(tail, pos + 4)
            if (valueSize < 0 || valueSize > MAX_TAG_SIZE) return null

            // Key: null-terminated ASCII starting at pos+8. Max-scan bounded by itemsEnd.
            val keyStart = pos + 8
            val keyEnd = indexOfNull(tail, keyStart, itemsEnd) ?: return null
            val key = String(tail, keyStart, keyEnd - keyStart, Charsets.US_ASCII)

            val valueStart = keyEnd + 1
            if (valueStart + valueSize > itemsEnd) return null
            val itemType = itemFlags and ITEM_TYPE_MASK
            val canonKey = canonicalKey(key)

            when (itemType) {
                ITEM_TYPE_UTF8, ITEM_TYPE_LOCATOR -> {
                    val text = decodeUtf8(tail, valueStart, valueSize)
                    // Identity-text fields route through normalizeTagText (splitFirstNonBlank + control-byte strip) BEFORE the
                    // Placeholder/Watermark sentinel wrappers. `cuesheet` is exempt (multi-line
                    // sidecar payload, not an identity-text field) and keeps `text.ifBlank { null }`.
                    val normalizedText = normalizeTagText(text)
                    when (canonKey) {
                        "title" -> if (title == null) title = normalizedText
                        "artist" -> if (artist == null) artist = normalizedText
                        "album" -> if (album == null) album = normalizedText
                        "year", "date" -> if (year == null) year = extractYear(text)
                        "track" -> if (trackNumber == null) trackNumber = parseTrackOrDisc(text)
                        "disc", "disk" -> if (discNumber == null) discNumber = parseTrackOrDisc(text)
                        // Genre is sentinel-defended: WatermarkSentinels.genreOrNull strips DJ-pool
                        // watermarks; PlaceholderSentinels are applied as well.
                        "genre" -> if (genre == null) genre = WatermarkSentinels.genreOrNull(
                            PlaceholderSentinels.albumArtistOrNull(normalizedText)
                        )
                        // albumartist / album artist: album-level artist key. Sentinel-defended via PlaceholderSentinels and
                        // WatermarkSentinels. Composition order: normalizeTagText, then placeholder, then watermark.
                        "albumartist", "album artist" -> if (albumArtist == null) albumArtist = WatermarkSentinels.albumArtistOrNull(
                            PlaceholderSentinels.albumArtistOrNull(normalizedText)
                        )
                        // cuesheet exempt from normalizeTagText — multi-line sidecar payload.
                        "cuesheet" -> if (cueSheetRaw == null) cueSheetRaw = text.ifBlank { null }
                        // Lyrics: unsynchronised lyric text, verbatim (a multi-line payload like cuesheet, so exempt from
                        // normalizeTagText). This arm exists at BOTH decode walks.
                        "lyrics" -> if (text.isNotBlank()) lyricCandidates += LyricCandidate(LyricCarrier.APE_LYRICS, text)
                        "composer" -> if (composer == null) composer = normalizedText
                        // C-I8: narrow accept-set for compilation — "1" or "true" (case-insensitive).
                        "compilation" -> if (compilation == null) {
                            val v = text.trim().lowercase()
                            if (v == "1" || v == "true") compilation = true
                        }
                        // C-I9: BPM domain 1..999; tolerate decimal form via substringBefore('.').
                        "bpm" -> if (bpm == null) bpm = text.substringBefore('.').trim()
                            .toIntOrNull()?.takeIf { it in 1..999 }
                        // Both INITIALKEY and KEY surface here.
                        "initialkey", "key" -> if (initialKey == null) initialKey = normalizedText
                        // Discriminator cascade, flat keys — NO space-fold branches (unlike albumartist):
                        // these four keys have no real-world space-variant spelling convention.
                        "musicbrainz_albumid" -> if (albumMbid == null) albumMbid = normalizedText
                        "media" -> if (albumMedia == null) albumMedia = normalizedText
                        "version", "subtitle" -> if (albumVersion == null) albumVersion = normalizedText
                        "catalognumber" -> if (albumCatalogNumber == null) albumCatalogNumber = normalizedText
                        // Flat key, no space-fold discipline, as for the four discriminators above.
                        "barcode" -> if (albumBarcode == null) albumBarcode = normalizedText
                        "label", "publisher" -> if (recordLabel == null) recordLabel = normalizedText
                        // Flat key, no space-fold variant, same discipline as the discriminator axes above.
                        "isrc" -> if (isrc == null) isrc = normalizedText
                        // Flat keys, no space-fold variants. "original date" is DISTINCT from the "year"/"date" recording-year
                        // arm above — never truncated to 4 digits.
                        "original date" -> if (releaseDate == null) releaseDate = normalizedText
                        "style" -> if (style == null) style = normalizedText
                        "release country" -> if (country == null) country = normalizedText
                        "producer" -> if (producer == null) producer = normalizedText
                        "engineer" -> if (engineer == null) engineer = normalizedText
                        "mixer" -> if (mixer == null) mixer = normalizedText
                    }
                }
                ITEM_TYPE_BINARY -> {
                    if (canonKey == "cover art (front)" && picture == null) {
                        picture = decodeCoverArtFront(tail, valueStart, valueSize, tailFileOffset)
                    }
                    // `Cover Art (Back)` is a DISTINCT item key (not a shared type field) — reuses [decodeCoverArtFront]'s
                    // generic description+image-bytes layout parser (key-agnostic despite the function name), first-wins,
                    // independent of the front branch above.
                    if (canonKey == "cover art (back)" && pictureBack == null) {
                        pictureBack = decodeCoverArtFront(tail, valueStart, valueSize, tailFileOffset)
                    }
                }
                else -> Unit
            }

            pos = valueStart + valueSize
            i++
        }

        return ApeV2Tags(
            title = title,
            artist = artist,
            album = album,
            year = year,
            trackNumber = trackNumber,
            discNumber = discNumber,
            genre = genre,
            albumArtist = albumArtist,
            picture = picture,
            pictureBack = pictureBack,
            cueSheetRaw = cueSheetRaw,
            lyricCandidates = lyricCandidates,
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
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Streaming sliding-window walker
    // ─────────────────────────────────────────────────────────────────────────

    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private fun decodeWalkerInternal(channel: FileChannel, fileSize: Long): WalkerResult? {
        if (fileSize < FOOTER_SIZE) return null

        val probeLen = minOf(fileSize, FOOTER_PROBE_BYTES.toLong()).toInt()
        val probe = readChannelAt(channel, fileSize - probeLen, probeLen) ?: return null

        var searchEnd = probe.size
        if (searchEnd >= ID3V1_FOOTER_SIZE) {
            val id3Off = searchEnd - ID3V1_FOOTER_SIZE
            if (probe[id3Off] == 'T'.code.toByte() &&
                probe[id3Off + 1] == 'A'.code.toByte() &&
                probe[id3Off + 2] == 'G'.code.toByte()
            ) {
                searchEnd = id3Off
            }
        }
        if (searchEnd < FOOTER_SIZE) return null

        val footerStart = locatePreambleInProbe(probe, searchEnd) ?: return null
        val tagSize = readU32Le(probe, footerStart + 12)
        val itemCount = readU32Le(probe, footerStart + 16)

        if (tagSize < FOOTER_SIZE || tagSize > MAX_TAG_SIZE) return null
        if (tagSize == FOOTER_SIZE && itemCount > 0) return null  // I3 tightening
        if (itemCount <= 0 || itemCount > MAX_ITEM_COUNT) return null

        val absoluteFooterStart = fileSize - probeLen + footerStart
        val itemsAbsoluteStart = absoluteFooterStart + FOOTER_SIZE - tagSize
        if (itemsAbsoluteStart < 0L) return null
        val absoluteItemsEnd = absoluteFooterStart  // items must not extend into footer

        // Fast path: entire tag fits in one window. Bulk-read items + footer and
        // delegate to the bulk decoder for byte-identity with the legacy path (I11).
        if (tagSize <= ITEMS_WINDOW_BYTES) {
            val bulk = readChannelAt(channel, itemsAbsoluteStart, tagSize) ?: return null
            @Suppress("DEPRECATION")
            val tags = decodeInternal(bulk, tailFileOffset = itemsAbsoluteStart) ?: return null
            return WalkerResult(tags, windowRefillCount = 0)
        }

        return streamingWalk(channel, itemsAbsoluteStart, absoluteItemsEnd, itemCount)
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private fun streamingWalk(
        channel: FileChannel,
        itemsAbsoluteStart: Long,
        absoluteItemsEnd: Long,
        itemCount: Int,
    ): WalkerResult? {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var year: Int? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var genre: String? = null
        var albumArtist: String? = null
        var picture: ApeV2Picture? = null
        // Independent back-cover slot (symmetric with bulk path).
        var pictureBack: ApeV2Picture? = null
        var cueSheetRaw: String? = null
        // Item order; see ApeV2Tags.lyricCandidates.
        val lyricCandidates = ArrayList<LyricCandidate>(0)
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

        var window: ByteArray? = null
        var windowStart: Long = -1L
        var refillCount = 0
        var pos: Long = itemsAbsoluteStart

        // Returns true when the window contains [pos, pos + minBytes); refills from pos
        // if needed. Returns false if not enough room remains in the items region.
        fun ensureWindow(minBytes: Int): Boolean {
            val win = window
            if (win != null && pos >= windowStart && pos + minBytes <= windowStart + win.size) {
                return true
            }
            val available = (absoluteItemsEnd - pos).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (available < minBytes) return false
            val readSize = minOf(ITEMS_WINDOW_BYTES, available)
            val newBytes = readChannelAt(channel, pos, readSize) ?: return false
            window = newBytes
            windowStart = pos
            refillCount++
            return true
        }

        for (i in 0 until itemCount) {
            // Ensure header + max-key bytes are in window (so key null-term scan never
            // spans a window boundary). 8 + 256 = 264, comfortably under ITEMS_WINDOW_BYTES.
            val headerPlusMaxKey = 8 + MAX_KEY_LEN
            val availableRoom = (absoluteItemsEnd - pos).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val needed = minOf(headerPlusMaxKey, availableRoom)
            if (needed < 8) return null  // truncated — can't even hold a header
            if (!ensureWindow(needed)) return null

            val win = window ?: return null
            val off = (pos - windowStart).toInt()
            val valueSize = readU32Le(win, off)
            val itemFlags = readU32Le(win, off + 4)
            if (valueSize < 0 || valueSize > MAX_TAG_SIZE) return null

            // Scan key null-terminator. Bounded by MAX_KEY_LEN within window.
            val keyStart = off + 8
            val keyScanLimit = minOf(win.size, keyStart + MAX_KEY_LEN + 1, off + needed)
            val keyEnd = indexOfNull(win, keyStart, keyScanLimit) ?: return null
            val keyLen = keyEnd - keyStart
            if (keyLen < 2 || keyLen > MAX_KEY_LEN) return null
            val key = String(win, keyStart, keyLen, Charsets.US_ASCII)
            val canonKey = canonicalKey(key)
            val itemType = itemFlags and ITEM_TYPE_MASK
            val valueStartAbs = pos + (keyEnd - off + 1L)

            if (valueStartAbs + valueSize.toLong() > absoluteItemsEnd) return null  // truncated value

            when (itemType) {
                ITEM_TYPE_UTF8, ITEM_TYPE_LOCATOR -> {
                    // I12 exception (a): oversized text items are skip-advanced silently;
                    // picture witness + other text items remain valid. Under the 1 MiB cap
                    // this fires only on pathological / hostile inputs.
                    if (valueSize <= MAX_TEXT_VALUE_BYTES) {
                        val valueBytes = readValueBytes(channel, window, windowStart, valueStartAbs, valueSize)
                        // I12 exception (c): text-value ranged-read IO failure on an
                        // in-bounds value is skip-advanced silently — symmetric with
                        // exception (b) for binary sniffs. The range is already validated
                        // against absoluteItemsEnd above; null here means transient IO
                        // failure (channel.read returned short or threw), not malformed
                        // data. Losing all other tag fields when one text-value read
                        // transiently fails would over-penalize IO pressure, same as (b).
                        if (valueBytes != null) {
                            val text = decodeUtf8(valueBytes, 0, valueBytes.size)
                            // Identity-text fields: symmetric with the bulk path (decodeInternal) above. `cuesheet` exempt — see bulk-path comment.
                            val normalizedText = normalizeTagText(text)
                            when (canonKey) {
                                "title" -> if (title == null) title = normalizedText
                                "artist" -> if (artist == null) artist = normalizedText
                                "album" -> if (album == null) album = normalizedText
                                "year", "date" -> if (year == null) year = extractYear(text)
                                "track" -> if (trackNumber == null) trackNumber = parseTrackOrDisc(text)
                                "disc", "disk" -> if (discNumber == null) discNumber = parseTrackOrDisc(text)
                                // Genre sentinel-defended; symmetric with bulk path.
                                "genre" -> if (genre == null) genre = WatermarkSentinels.genreOrNull(
                                    PlaceholderSentinels.albumArtistOrNull(normalizedText)
                                )
                                // albumartist / album artist: sentinel-defended via PlaceholderSentinels and WatermarkSentinels.
                                // Composition: normalizeTagText, then placeholder, then watermark.
                                "albumartist", "album artist" ->
                                    if (albumArtist == null) albumArtist = WatermarkSentinels.albumArtistOrNull(
                                        PlaceholderSentinels.albumArtistOrNull(normalizedText)
                                    )
                                // cuesheet exempt from normalizeTagText — multi-line sidecar payload.
                                "cuesheet" -> if (cueSheetRaw == null) cueSheetRaw = text.ifBlank { null }
                                // Lyrics — the walker-path twin of the bulk-path arm above (PL-4).
                                "lyrics" -> if (text.isNotBlank()) lyricCandidates += LyricCandidate(LyricCarrier.APE_LYRICS, text)
                                "composer" -> if (composer == null) composer = normalizedText
                                "compilation" -> if (compilation == null) {
                                    val v = text.trim().lowercase()
                                    if (v == "1" || v == "true") compilation = true
                                }
                                "bpm" -> if (bpm == null) bpm = text.substringBefore('.').trim()
                                    .toIntOrNull()?.takeIf { it in 1..999 }
                                "initialkey", "key" -> if (initialKey == null) initialKey = normalizedText
                                // NO space-fold branches for these four keys.
                                "musicbrainz_albumid" -> if (albumMbid == null) albumMbid = normalizedText
                                "media" -> if (albumMedia == null) albumMedia = normalizedText
                                "version", "subtitle" -> if (albumVersion == null) albumVersion = normalizedText
                                "catalognumber" -> if (albumCatalogNumber == null) albumCatalogNumber = normalizedText
                                "barcode" -> if (albumBarcode == null) albumBarcode = normalizedText
                                "label", "publisher" -> if (recordLabel == null) recordLabel = normalizedText
                                "isrc" -> if (isrc == null) isrc = normalizedText
                                "original date" -> if (releaseDate == null) releaseDate = normalizedText
                                "style" -> if (style == null) style = normalizedText
                                "release country" -> if (country == null) country = normalizedText
                                "producer" -> if (producer == null) producer = normalizedText
                                "engineer" -> if (engineer == null) engineer = normalizedText
                                "mixer" -> if (mixer == null) mixer = normalizedText
                            }
                        }
                    }
                }
                ITEM_TYPE_BINARY -> {
                    if (canonKey == "cover art (front)" && picture == null && valueSize > 0) {
                        val sniffLen = minOf(valueSize, MAX_DESCRIPTION_SCAN_LEN)
                        val sniff = readChannelAt(channel, valueStartAbs, sniffLen)
                        // I12 exception (b): binary sniff IO failure is skip-advanced
                        // silently; losing all text fields when only the cover sniff
                        // transiently fails would over-penalize IO pressure.
                        if (sniff != null) {
                            picture = decodeCoverArtFrontFromSniff(
                                sniff = sniff,
                                sniffAbsoluteStart = valueStartAbs,
                                valueSize = valueSize,
                            )
                        }
                    }
                    // `Cover Art (Back)` — distinct item key, same sniff-and-skip-advance shape as front, independent
                    // first-wins slot, reuses the key-agnostic sniff decoder.
                    if (canonKey == "cover art (back)" && pictureBack == null && valueSize > 0) {
                        val sniffLenBack = minOf(valueSize, MAX_DESCRIPTION_SCAN_LEN)
                        val sniffBack = readChannelAt(channel, valueStartAbs, sniffLenBack)
                        if (sniffBack != null) {
                            pictureBack = decodeCoverArtFrontFromSniff(
                                sniff = sniffBack,
                                sniffAbsoluteStart = valueStartAbs,
                                valueSize = valueSize,
                            )
                        }
                    }
                }
                // Reserved item type — skip silently (matches decodeInternal).
                else -> Unit
            }

            pos = valueStartAbs + valueSize.toLong()
            if (pos > absoluteItemsEnd) return null  // overflow / malformed
        }

        val tags = ApeV2Tags(
            title = title,
            artist = artist,
            album = album,
            year = year,
            trackNumber = trackNumber,
            discNumber = discNumber,
            genre = genre,
            albumArtist = albumArtist,
            picture = picture,
            pictureBack = pictureBack,
            cueSheetRaw = cueSheetRaw,
            lyricCandidates = lyricCandidates,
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
        )
        return WalkerResult(tags, refillCount)
    }

    /**
     * Read [valueSize] bytes at absolute [valueStartAbs]. Uses the cached [window] when
     * the requested range is fully contained; otherwise issues a fresh ranged read.
     * The cached window is NOT updated by this call — subsequent header reads still
     * operate against the existing window cache.
     */
    private fun readValueBytes(
        channel: FileChannel,
        window: ByteArray?,
        windowStart: Long,
        valueStartAbs: Long,
        valueSize: Int,
    ): ByteArray? {
        if (valueSize == 0) return ByteArray(0)
        val win = window
        if (win != null && valueStartAbs >= windowStart &&
            valueStartAbs + valueSize <= windowStart + win.size
        ) {
            val o = (valueStartAbs - windowStart).toInt()
            return win.copyOfRange(o, o + valueSize)
        }
        return readChannelAt(channel, valueStartAbs, valueSize)
    }

    /**
     * Locate APEv2 preamble within the footer probe. Tries the expected position
     * (`searchEnd - FOOTER_SIZE`) first, then bounded backward scan up to
     * [BACKWARD_PREAMBLE_SCAN] bytes (preserves today's `decode()` tolerance for
     * non-standard trailing bytes after the footer).
     */
    private fun locatePreambleInProbe(probe: ByteArray, searchEnd: Int): Int? {
        val expected = searchEnd - FOOTER_SIZE
        if (expected >= 0 && matchesPreamble(probe, expected)) return expected
        var i = expected - 1
        val floor = maxOf(0, expected - BACKWARD_PREAMBLE_SCAN)
        while (i >= floor) {
            if (matchesPreamble(probe, i)) return i
            i--
        }
        return null
    }

    /**
     * Channel-backed ranged read. Reads exactly [size] bytes at absolute file offset
     * [offset], or returns null on short read / IO failure. Uses positional read
     * (does not mutate channel position).
     */
    private fun readChannelAt(channel: FileChannel, offset: Long, size: Int): ByteArray? {
        // Split the size guard so a negative size (only reachable via a future-caller bug) returns null rather than
        // silently emitting an empty array indistinguishable from a legitimate zero-byte read.
        if (size < 0) return null
        if (size == 0) return ByteArray(0)
        if (offset < 0L) return null
        val buf = ByteBuffer.allocate(size)
        var totalRead = 0
        try {
            while (totalRead < size) {
                val n = channel.read(buf, offset + totalRead)
                if (n < 0) break
                totalRead += n
            }
        } catch (_: Throwable) {
            return null
        }
        if (totalRead < size) return null
        buf.flip()
        return ByteArray(totalRead).also { buf.get(it) }
    }

    /**
     * Sniff-based variant of [decodeCoverArtFront]. [sniff] contains the first
     * `min(valueSize, MAX_DESCRIPTION_SCAN_LEN)` bytes of the binary item's value;
     * the full payload is NOT in memory. Records absolute offset/size; the actual
     * image bytes are lazy-loaded at NowPlaying via [SongEntity.apicOffset] +
     * [SongEntity.apicSize].
     */
    @Suppress("ReturnCount")
    private fun decodeCoverArtFrontFromSniff(
        sniff: ByteArray,
        sniffAbsoluteStart: Long,
        valueSize: Int,
    ): ApeV2Picture? {
        if (valueSize <= 0) return null
        val descEnd = indexOfNull(sniff, 0, sniff.size) ?: return null
        val description = if (descEnd > 0) {
            String(sniff, 0, descEnd, Charsets.UTF_8)
        } else {
            null
        }
        val imageOffsetInSniff = descEnd + 1
        val imageSize = valueSize - imageOffsetInSniff
        if (imageSize <= 0) return null
        val sniffImageBytes = sniff.size - imageOffsetInSniff
        val mime = if (sniffImageBytes >= 4) {
            sniffImageMime(sniff, imageOffsetInSniff, sniffImageBytes)
        } else {
            null
        }
        return ApeV2Picture(
            mime = mime,
            description = description,
            offsetWithinChunk = sniffAbsoluteStart + imageOffsetInSniff.toLong(),
            size = imageSize,
        )
    }


    /**
     * Backward linear scan within [bytes] for the [PREAMBLE]. Used by the legacy
     * bulk-buffer decoder ([decode] path). Scans up to 64 KiB backward from
     * `searchEnd - FOOTER_SIZE`.
     */
    private fun locatePreamble(bytes: ByteArray, searchEnd: Int): Int? {
        val expected = searchEnd - FOOTER_SIZE
        if (expected >= 0 && matchesPreamble(bytes, expected)) return expected

        var i = expected - 1
        val floor = maxOf(0, searchEnd - 64 * 1024)
        while (i >= floor) {
            if (matchesPreamble(bytes, i)) return i
            i--
        }
        return null
    }

    private fun matchesPreamble(bytes: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 8 > bytes.size) return false
        for (k in 0 until 8) {
            if (bytes[offset + k] != PREAMBLE[k].code.toByte()) return false
        }
        return true
    }

    /** Read unsigned 32-bit little-endian into Int.
     *  Under our 16 MiB MAX_TAG_SIZE cap, valid sizes always fit in positive Int range;
     *  any value declaring size >= 2 GiB sign-extends to negative and is caught by the
     *  `< FOOTER_SIZE` / `< 0` guards in the callers. */
    private fun readU32Le(b: ByteArray, o: Int): Int {
        return (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
    }

    private fun indexOfNull(b: ByteArray, from: Int, until: Int): Int? {
        var i = from
        val end = minOf(until, b.size)
        while (i < end) {
            if (b[i] == 0.toByte()) return i
            i++
        }
        return null
    }

    private fun decodeUtf8(b: ByteArray, offset: Int, length: Int): String {
        // Strip a single trailing null if present (some encoders pad; spec-legal either way).
        var len = length
        if (len > 0 && b[offset + len - 1] == 0.toByte()) len--
        return String(b, offset, len, Charsets.UTF_8)
    }

    /**
     * Lowercase ASCII. Space-fold applies only to the albumartist key family
     * ("Album Artist" / "AlbumArtist" / "album artist") — all other keys retain
     * internal whitespace.
     */
    private fun canonicalKey(key: String): String {
        val lower = key.lowercase()
        return if (lower.replace(" ", "") == "albumartist") "albumartist" else lower
    }

    private fun parseTrackOrDisc(text: String): Int? =
        text.substringBefore('/').trim().toIntOrNull()

    /**
     * Scans [text] for the first 4-digit run whose value is a plausible year, per-candidate
     * inside the scan loop ([asValidYear] is the single derivation point for the `1000..9999` range, applied to each
     * candidate as it is found — not deferred to this function's return, so a later in-range candidate can still be found
     * after an earlier out-of-range 4-digit run is rejected).
     */
    private fun extractYear(text: String): Int? {
        var i = 0
        while (i + 4 <= text.length) {
            val slice = text.substring(i, i + 4)
            if (slice.all { it in '0'..'9' }) {
                slice.toInt().asValidYear()?.let { return it }
            }
            i++
        }
        return null
    }

    /**
     * APEv2 `Cover Art (Front)` binary-item layout:
     *   description (UTF-8, null-terminated) + raw image bytes
     *
     * Used by the legacy [decode] path. Walker uses [decodeCoverArtFrontFromSniff].
     */
    @Suppress("ReturnCount")
    private fun decodeCoverArtFront(
        bytes: ByteArray,
        valueStart: Int,
        valueSize: Int,
        tailFileOffset: Long,
    ): ApeV2Picture? {
        if (valueSize <= 0) return null
        val valueEnd = valueStart + valueSize
        val descEnd = indexOfNull(bytes, valueStart, valueEnd) ?: return null
        val description = if (descEnd > valueStart) {
            String(bytes, valueStart, descEnd - valueStart, Charsets.UTF_8)
        } else {
            null
        }
        val imageStart = descEnd + 1
        val imageSize = valueEnd - imageStart
        if (imageSize <= 0) return null
        val mime = sniffImageMime(bytes, imageStart, imageSize)
        return ApeV2Picture(
            mime = mime,
            description = description,
            offsetWithinChunk = tailFileOffset + imageStart.toLong(),
            size = imageSize,
        )
    }

    /**
     * Best-effort image-magic sniffer. Returns `null` when format unrecognized
     * (a typed absence rather than an empty-MIME picture).
     */
    private fun sniffImageMime(bytes: ByteArray, offset: Int, size: Int): String? {
        if (size < 4) return null
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        val b3 = bytes[offset + 3].toInt() and 0xFF
        return when {
            b0 == 0xFF && b1 == 0xD8 -> "image/jpeg"
            b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47 -> "image/png"
            b0 == 0x47 && b1 == 0x49 && b2 == 0x46 -> "image/gif"
            else -> null
        }
    }
}
