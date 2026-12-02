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

import android.util.Log
import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.common.normalizeTagText
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * Pure-Kotlin Vorbis Comment block decoder.
 *
 * Parses the key=value vector per Vorbis I specification §5.2.1. Handles both
 * FLAC-embedded VORBIS_COMMENT metadata blocks and OGG/Opus tag packets.
 * Encoding is always UTF-8 per spec; ISO-8859-1 is not accepted.
 *
 * **Spec:** The comment vector is a sequence of `length-prefixed` UTF-8 strings
 * where each string is `KEY=value`. Keys are case-insensitive ASCII. Multiple
 * entries with the same key are permitted — only the first occurrence is used
 * for the fields returned here (first-wins, matching common player convention).
 *
 * **METADATA_BLOCK_PICTURE base64:** When a `METADATA_BLOCK_PICTURE=` comment is
 * present, it is decoded to a [DecodedPicture] containing the picture type,
 * MIME type, and raw image bytes. Only the first `pictureType==3` (front cover)
 * entry is used. If no base64-encoded cover is present, [VorbisCommentResult.picture]
 * is null.
 *
 * **Never throws.** Returns null on malformed input (too short, length prefix beyond
 * remaining bytes, invalid UTF-8 discards the block rather than corrupting fields).
 */
object VorbisCommentDecoder {

    private const val TAG = "VorbisCommentDecoder"

    /**
     * Decoded result of a Vorbis Comment block.
     *
     * @param title      TAG: `TITLE`
     * @param artist     TAG: `ARTIST`
     * @param album      TAG: `ALBUM`
     * @param year       TAG: `DATE` (first 4 digits parsed as Int); also checks `YEAR`
     * @param trackNumber TAG: `TRACKNUMBER`
     * @param discNumber  TAG: `DISCNUMBER`
     * @param picture    First front-cover picture (type 3) found in `METADATA_BLOCK_PICTURE`
     *                   entries, or null if none.
     * @param cueSheetRaw Raw CUE-sheet text from `CUESHEET=` tag, or null if absent.
     * @param raw        All key=value pairs in order (lowercased keys), for consumers
     *                   needing fields not explicitly decoded above.
     */
    data class VorbisCommentResult(
        val title: String?,
        val artist: String?,
        val album: String?,
        /**
         * Album-level artist from the `ALBUMARTIST`, `ALBUM ARTIST`, or `ALBUM_ARTIST` tag
         * (Vorbis Comment keys are case-insensitive per spec; the decoder normalises via
         * [String.uppercase] before matching). Null when absent, blank, or a known placeholder
         * sentinel (see [PlaceholderSentinels.KNOWN_ALBUM_ARTIST]).
         *
         * **Note on [raw]:** ALBUMARTIST entries appear in [raw] with lowercased keys
         * (`"albumartist"` / `"album artist"` / `"album_artist"`) regardless of whether
         * the value was sentinel-filtered out of this typed field (raw preserves what the
         * file said). Sentinel-defended via [PlaceholderSentinels.albumArtistOrNull].
         */
        val albumArtist: String? = null,
        val year: Int?,
        val trackNumber: Int?,
        val discNumber: Int?,
        val picture: DecodedPicture?,
        val cueSheetRaw: String?,
        val raw: List<Pair<String, String>>,
        /**
         * Genre from the `GENRE` tag. Sentinel-defended via [WatermarkSentinels.genreOrNull]
         * + [PlaceholderSentinels.albumArtistOrNull] cross-axis. First-non-blank-wins.
         */
        val genre: String? = null,
        /**
         * Composer from the `COMPOSER` tag. First-non-blank-wins.
         */
        val composer: String? = null,
        /**
         * Compilation flag from `COMPILATION` tag. Narrow accept-set:
         * `"1"` / `"true"` (case-insensitive) → true; other values → null.
         */
        val compilation: Boolean? = null,
        /**
         * BPM (beats-per-minute) from `BPM` or `TEMPO` tag. Domain 1..999.
         * Tolerates decimal form.
         */
        val bpm: Int? = null,
        /**
         * Initial musical key from `INITIALKEY` or `KEY` tag. Null when absent.
         */
        val initialKey: String? = null,
        /**
         * MusicBrainz release (album-level) id from `MUSICBRAINZ_ALBUMID` tag — rank 1 of
         * the album-discriminator cascade. Null when absent.
         */
        val albumMbid: String? = null,
        /**
         * Release-media discriminator from `MEDIA` tag — rank 2 of the cascade. Null when
         * absent.
         */
        val albumMedia: String? = null,
        /**
         * Release-version / subtitle discriminator from `VERSION` or `SUBTITLE` tag — rank
         * 3 of the cascade. Null when absent.
         */
        val albumVersion: String? = null,
        /**
         * Catalog-number discriminator from `CATALOGNUMBER` tag — rank 4 (weakest rung) of
         * the cascade. Null when absent.
         */
        val albumCatalogNumber: String? = null,
        /**
         * Release UPC/EAN barcode from `BARCODE` tag — rank 2 of the album-discriminator
         * cascade (between `albumMbid` and `albumMedia`). Null when absent.
         */
        val albumBarcode: String? = null,
        /**
         * Record label / publisher, display-only (never enters the identity path). From
         * `LABEL` tag (primary) or `ORGANIZATION` tag (alias, first-wins). Null when absent.
         */
        val recordLabel: String? = null,
        /**
         * International Standard Recording Code (ISRC) from the `ISRC` tag — track-level
         * identity witness. Null when absent.
         */
        val isrc: String? = null,
        /**
         * Original-release date witness from the `ORIGINALDATE` tag — DISTINCT from
         * [year], which reads `DATE`/`YEAR`. Null when absent.
         */
        val releaseDate: String? = null,
        /**
         * Discogs-style musical style/subgenre tag from the `STYLE` tag. Null when absent.
         */
        val style: String? = null,
        /**
         * Release-country witness from the `RELEASECOUNTRY` tag. Null when absent.
         */
        val country: String? = null,
        /**
         * Producer credit, display-only, from the `PRODUCER` tag. Null when absent.
         */
        val producer: String? = null,
        /**
         * Engineer credit, display-only, from the `ENGINEER` tag. Null when absent.
         */
        val engineer: String? = null,
        /**
         * Mixer credit, display-only, from the `MIXER` tag. Null when absent.
         */
        val mixer: String? = null,
        /**
         * Back-cover (type 4) picture from a base64-encoded `METADATA_BLOCK_PICTURE`
         * entry — the back-slot twin of [picture]. Kept INDEPENDENTLY of the
         * front-cover selection: [picture] accepts ONLY type 3, first-seen wins; this
         * field accepts ONLY type 4, first-seen wins. Null when no type-4 entry is
         * present.
         */
        val pictureBack: DecodedPicture? = null,
    )

    /**
     * A decoded picture from a base64-encoded `METADATA_BLOCK_PICTURE` tag.
     */
    data class DecodedPicture(
        val pictureType: Int,
        val mimeType: String,
        val imageBytes: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedPicture) return false
            return pictureType == other.pictureType
                && mimeType == other.mimeType
                && imageBytes.contentEquals(other.imageBytes)
        }
        override fun hashCode(): Int {
            var result = pictureType
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + imageBytes.contentHashCode()
            return result
        }
    }

    /**
     * Decode a Vorbis Comment block from raw bytes.
     *
     * The [bytes] buffer must start at the beginning of the comment vector
     * (after the block-type byte in FLAC, or after the packet-type byte in Ogg).
     * For FLAC VORBIS_COMMENT blocks, pass the metadata block body starting at
     * offset 0 (block body, not including the 4-byte metadata block header).
     * For Ogg/Opus, pass the comment header bytes starting after the packet-type
     * and (for Vorbis) the 6-byte `vorbis` magic or (for Opus) the 8-byte
     * `OpusTags` magic — i.e. pass the bytes STARTING at the vendor-string length.
     *
     * @return [VorbisCommentResult] or null on malformed input.
     */
    fun decode(bytes: ByteArray, offset: Int = 0): VorbisCommentResult? {
        return try {
            decodeInternal(bytes, offset)
        } catch (e: Exception) {
            Log.w(TAG, "VorbisCommentDecoder.decode: parse error — returning null", e)
            null
        }
    }

    private fun decodeInternal(bytes: ByteArray, startOffset: Int): VorbisCommentResult? {
        var pos = startOffset
        val len = bytes.size

        // Vendor string: LE uint32 length + UTF-8 bytes
        if (pos + 4 > len) return null
        val vendorLen = leUInt32(bytes, pos).toInt()
        pos += 4
        if (vendorLen < 0 || pos + vendorLen > len) return null
        pos += vendorLen  // skip vendor string

        // Comment count: LE uint32
        if (pos + 4 > len) return null
        val commentCount = leUInt32(bytes, pos).toInt()
        pos += 4
        if (commentCount < 0) return null

        val raw = mutableListOf<Pair<String, String>>()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        var year: Int? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var picture: DecodedPicture? = null
        // Back-cover (type 4) ONLY, first-seen wins,
        // kept independent of the front slot above.
        var pictureBack: DecodedPicture? = null
        var cueSheetRaw: String? = null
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

        repeat(commentCount) {
            if (pos + 4 > len) return null
            val commentLen = leUInt32(bytes, pos).toInt()
            pos += 4
            if (commentLen < 0 || pos + commentLen > len) return null
            val commentStr = bytes.toString(pos, pos + commentLen, Charsets.UTF_8)
            pos += commentLen

            val eqIdx = commentStr.indexOf('=')
            if (eqIdx <= 0) return@repeat  // malformed entry — skip
            val key = commentStr.substring(0, eqIdx).uppercase()
            val value = commentStr.substring(eqIdx + 1)

            raw.add(Pair(key.lowercase(), value))

            // Identity-text fields route through
            // normalizeTagText (splitFirstNonBlank + control-byte strip) BEFORE the
            // Placeholder/Watermark sentinel wrappers. CUESHEET is exempt (multi-line sidecar
            // payload, not an identity-text field) and keeps its raw `value.isNotBlank()` guard.
            val normalizedValue = normalizeTagText(value)

            when (key) {
                "TITLE"  -> if (title == null) title = normalizedValue
                "ARTIST" -> if (artist == null) artist = normalizedValue
                "ALBUM"  -> if (album == null) album = normalizedValue
                // ALBUMARTIST / ALBUM ARTIST / ALBUM_ARTIST: album-level artist tag.
                // Vorbis Comment keys are case-insensitive; key is already .uppercase() here.
                // First-wins (scalar witness).
                // Sentinel-defended via PlaceholderSentinels.
                // Watermark-defended via WatermarkSentinels.
                // Composition order: normalizeTagText, then placeholder, then watermark.
                // Raw list preserves the entry with lowercased key regardless of sentinel
                // filtering (raw stores what the file said).
                "ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST" -> {
                    if (albumArtist == null) {
                        albumArtist = WatermarkSentinels.albumArtistOrNull(
                            PlaceholderSentinels.albumArtistOrNull(normalizedValue)
                        )
                    }
                }
                "DATE", "YEAR" -> {
                    if (year == null) {
                        // DATE may be "2003", "2003-04-15", "2003-04"; take first 4 digits
                        year = value.take(4).toIntOrNull().asValidYear()
                    }
                }
                "TRACKNUMBER" -> if (trackNumber == null) {
                    // May be "5" or "5/12"; take before slash
                    trackNumber = value.substringBefore('/').trim().toIntOrNull()
                }
                "DISCNUMBER" -> if (discNumber == null) {
                    discNumber = value.substringBefore('/').trim().toIntOrNull()
                }
                "METADATA_BLOCK_PICTURE" -> {
                    // [decodeBase64Picture] yields
                    // type 3 (front) OR type 4 (back) — never both from one entry. Route
                    // by the decoded type into the matching independent slot; any other
                    // picture type decodes to null.
                    if (picture == null || pictureBack == null) {
                        val decodedPic = decodeBase64Picture(value)
                        if (decodedPic != null) {
                            if (decodedPic.pictureType == 3 && picture == null) {
                                picture = decodedPic
                            } else if (decodedPic.pictureType == 4 && pictureBack == null) {
                                pictureBack = decodedPic
                            }
                        }
                    }
                }
                // CUESHEET exempt from normalizeTagText — multi-line sidecar payload.
                "CUESHEET" -> {
                    if (cueSheetRaw == null && value.isNotBlank()) {
                        cueSheetRaw = value
                    }
                }
                // First-non-blank-wins for each axis.
                "GENRE" -> if (genre == null) {
                    genre = WatermarkSentinels.genreOrNull(
                        PlaceholderSentinels.albumArtistOrNull(normalizedValue)
                    )
                }
                "COMPOSER" -> if (composer == null) composer = normalizedValue
                // Narrow accept-set "1" / "true".
                "COMPILATION" -> if (compilation == null) {
                    val v = value.trim().lowercase()
                    if (v == "1" || v == "true") compilation = true
                }
                // Domain 1..999; both BPM and TEMPO are accepted.
                "BPM", "TEMPO" -> if (bpm == null) {
                    bpm = value.substringBefore('.').trim()
                        .toIntOrNull()?.takeIf { it in 1..999 }
                }
                // Both INITIALKEY and KEY are accepted.
                "INITIALKEY", "KEY" -> if (initialKey == null) initialKey = normalizedValue
                // Discriminator cascade, flat keys —
                // NO space-fold branches (unlike ALBUMARTIST): these four keys have no
                // real-world space-variant spelling convention.
                "MUSICBRAINZ_ALBUMID" -> if (albumMbid == null) albumMbid = normalizedValue
                "MEDIA" -> if (albumMedia == null) albumMedia = normalizedValue
                // VERSION / SUBTITLE alias per the discriminator cascade table.
                "VERSION", "SUBTITLE" -> if (albumVersion == null) albumVersion = normalizedValue
                "CATALOGNUMBER" -> if (albumCatalogNumber == null) albumCatalogNumber = normalizedValue
                // BARCODE is a flat key (no
                // space-fold variant, same discipline as the four discriminator keys
                // above). LABEL/ORGANIZATION: LABEL primary, ORGANIZATION alias,
                // first-wins across BOTH keys (checking albumMbid-style `== null` guard
                // on the shared recordLabel var covers both).
                "BARCODE" -> if (albumBarcode == null) albumBarcode = normalizedValue
                "LABEL", "ORGANIZATION" -> if (recordLabel == null) recordLabel = normalizedValue
                // Flat key,
                // no space-fold variant, same discipline as the discriminator axes above.
                "ISRC" -> if (isrc == null) isrc = normalizedValue
                // Flat keys,
                // no space-fold variants. ORIGINALDATE is DISTINCT from the DATE/YEAR
                // recording-year arm above — never truncated to 4 digits.
                "ORIGINALDATE" -> if (releaseDate == null) releaseDate = normalizedValue
                "STYLE" -> if (style == null) style = normalizedValue
                "RELEASECOUNTRY" -> if (country == null) country = normalizedValue
                "PRODUCER" -> if (producer == null) producer = normalizedValue
                "ENGINEER" -> if (engineer == null) engineer = normalizedValue
                "MIXER" -> if (mixer == null) mixer = normalizedValue
            }
        }

        return VorbisCommentResult(
            title = title,
            artist = artist,
            album = album,
            albumArtist = albumArtist,
            year = year,
            trackNumber = trackNumber,
            discNumber = discNumber,
            picture = picture,
            cueSheetRaw = cueSheetRaw,
            raw = raw,
            pictureBack = pictureBack,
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
        )
    }

    /**
     * Decode a base64-encoded `METADATA_BLOCK_PICTURE` value to [DecodedPicture].
     *
     * The base64 value is the standard PICTURE block structure per FLAC spec §11:
     *   - pictureType (u32 BE)
     *   - mimeLength (u32 BE) + mimeString (UTF-8)
     *   - descriptionLength (u32 BE) + descriptionString (UTF-8)
     *   - width (u32 BE), height (u32 BE), colorDepth (u32 BE), indexedColorCount (u32 BE)
     *   - dataLength (u32 BE) + data[dataLength] bytes
     *
     * Returns null if base64 decoding fails, the buffer is too short, or the picture
     * type is neither 3 (front cover) nor 4 (back cover — so the caller can route a
     * type-4 entry into the independent [VorbisCommentResult.pictureBack] slot
     * instead of discarding it).
     * The caller is responsible for routing by [DecodedPicture.pictureType] — this
     * function itself makes no front/back preference.
     */
    private fun decodeBase64Picture(base64Value: String): DecodedPicture? {
        return try {
            val decoded = android.util.Base64.decode(base64Value.trim(), android.util.Base64.DEFAULT)
            val buf = ByteBuffer.wrap(decoded).order(ByteOrder.BIG_ENDIAN)

            // Front cover (3) or back cover (4) only — any other type discards.
            val pictureType = buf.int.also { if (it != 3 && it != 4) return null }
            val mimeLen = buf.int
            if (mimeLen < 0 || mimeLen > 512) return null
            val mimeBytes = ByteArray(mimeLen)
            buf.get(mimeBytes)
            val mimeType = String(mimeBytes, Charsets.US_ASCII)

            val descLen = buf.int
            if (descLen < 0) return null
            buf.position(buf.position() + descLen)  // skip description

            buf.position(buf.position() + 16)  // skip width(4) + height(4) + colorDepth(4) + indexedColorCount(4)

            val dataLen = buf.int
            if (dataLen <= 0 || dataLen > 16_000_000) return null
            val imageBytes = ByteArray(dataLen)
            buf.get(imageBytes)

            DecodedPicture(pictureType = pictureType, mimeType = mimeType, imageBytes = imageBytes)
        } catch (_: Exception) {
            null
        }
    }

    private fun leUInt32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF)
            or ((buf[offset + 1].toLong() and 0xFF) shl 8)
            or ((buf[offset + 2].toLong() and 0xFF) shl 16)
            or ((buf[offset + 3].toLong() and 0xFF) shl 24))

    private fun ByteArray.toString(start: Int, end: Int, charset: Charset): String =
        String(this, start, end - start, charset)
}
