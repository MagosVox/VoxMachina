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
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin decoder for MP4 `moov.udta.meta.ilst` (iTunes-style metadata).
 *
 * The decoder walks `ilst` leaf atoms; each iTunes leaf atom contains exactly one
 * `data` child whose layout is `[u32 size][4CC "data"][u32 type-indicator][u32 locale]<payload>`.
 * Payload starts 16 bytes into the data atom; payload length = `data.size - 16`.
 *
 * **Atom map (decoded today):** `©nam`/`©ART`/`©alb`/`©day`/`©cmt`/`©gen`/`aART`/`©wrt`
 * → UTF-8 text; `trkn`/`disk` → padded BE u16 pairs; `gnre` → ID3v1 genre index
 * + 1; `cpil` → boolean compilation flag; `tmpo` → BE u16 BPM. `covr` is captured
 * by [com.voxmachinaaudio.player.audio.mp4.Mp4AtomWalker] via absolute-offset
 * arithmetic — never decoded here.
 *
 * **Not decoded** (no `TrackMetadata` slot exists today): `sonm`/`soar`/`soal`
 * (sort keys), `©too` (encoder). Walker reads their atom headers but bodies are skipped.
 *
 * Never throws — returns null on missing/empty `ilst`; the extractor
 * wraps this in blank-guard synthesis.
 */
object Mp4IlstDecoder {

    /**
     * Apple reverse-DNS `mean` constant for iTunes `----` freeform atoms. Compared EXACT
     * (not case-tolerant) — this is a fixed protocol constant, not a tagger-string
     * convention. Contrast with `name`, which IS case-tolerant (tagger casing drifts).
     */
    private const val APPLE_ITUNES_MEAN = "com.apple.iTunes"

    fun decode(ilstBody: ByteArray?): Mp4IlstTags? {
        if (ilstBody == null || ilstBody.size < 8) return null
        return try {
            decodeInternal(ilstBody)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeInternal(body: ByteArray): Mp4IlstTags? {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        // Distinct alias slot for the `----` freeform ALBUMARTIST arm (added below) — kept
        // separate from the `aART` direct slot above and resolved once, after the walk, in
        // aggregate(), mirroring the ©gen/gnre genre precedence. Direct beats alias
        // regardless of atom order.
        var albumArtistAlias: String? = null
        var year: Int? = null
        var comment: String? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var gnreFromGnre: String? = null
        var genreFromText: String? = null
        var composer: String? = null
        var compilation: Boolean? = null
        var bpm: Int? = null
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
        // `©lyr`, verbatim (never normalizeTagText'd).
        var lyric: String? = null

        var pos = 0
        while (pos + 8 <= body.size) {
            val size = beU32AsInt(body, pos) ?: return aggregate(
                title = title, artist = artist, album = album, albumArtist = albumArtist,
                albumArtistAlias = albumArtistAlias, year = year, comment = comment,
                trackNumber = trackNumber, discNumber = discNumber,
                gnreFromGnre = gnreFromGnre, genreFromText = genreFromText,
                composer = composer, compilation = compilation, bpm = bpm,
                albumMbid = albumMbid, albumMedia = albumMedia, albumVersion = albumVersion,
                albumCatalogNumber = albumCatalogNumber,
                albumBarcode = albumBarcode, recordLabel = recordLabel,
                isrc = isrc,
                releaseDate = releaseDate, style = style, country = country,
                producer = producer, engineer = engineer, mixer = mixer, lyric = lyric,
            )
            if (size < 8 || pos + size > body.size) break
            // ISO-8859-1 so 0xA9 (©) round-trips as the leaf-4CC prefix used by iTunes atoms.
            val key = String(body, pos + 4, 4, Charsets.ISO_8859_1)
            val leafStart = pos + 8
            val leafLen = size - 8

            when (key) {
                "©nam" -> title = title ?: readTextLeaf(body, leafStart, leafLen)
                "©ART" -> artist = artist ?: readTextLeaf(body, leafStart, leafLen)
                "©alb" -> album = album ?: readTextLeaf(body, leafStart, leafLen)
                // aART: iTunes album-artist atom. Sentinel-defended via PlaceholderSentinels
                // and watermark-defended via WatermarkSentinels. Composition order:
                // placeholder first, then watermark.
                // Shape is `if (albumArtist == null) albumArtist = ...` rather than `?:` because
                // either sentinel may return null even when the input is non-null — a `?:` would
                // silently loop on a second aART atom.
                "aART"      -> if (albumArtist == null) albumArtist = WatermarkSentinels.albumArtistOrNull(
                    PlaceholderSentinels.albumArtistOrNull(readTextLeaf(body, leafStart, leafLen))
                )
                "©day" -> year = year ?: parseYear(readTextLeaf(body, leafStart, leafLen))
                "©cmt" -> comment = comment ?: readTextLeaf(body, leafStart, leafLen)
                // ©gen: sentinel-defended on the genre axis. WatermarkSentinels
                // strips DJ-pool watermarks; PlaceholderSentinels (cross-axis) strips placeholder strings. genreFromText
                // wins over `gnre` per existing precedence — preserved by `aggregate`.
                "©gen" -> if (genreFromText == null) genreFromText = WatermarkSentinels.genreOrNull(
                    PlaceholderSentinels.albumArtistOrNull(readTextLeaf(body, leafStart, leafLen))
                )
                "gnre"      -> gnreFromGnre = gnreFromGnre ?: readGnreLeaf(body, leafStart, leafLen)
                "trkn"      -> trackNumber = trackNumber ?: readTrkDiskLeaf(body, leafStart, leafLen)
                "disk"      -> discNumber = discNumber ?: readTrkDiskLeaf(body, leafStart, leafLen)
                // ©wrt = iTunes composer atom.
                "©wrt" -> composer = composer ?: readTextLeaf(body, leafStart, leafLen)
                // ©lyr = iTunes lyrics atom: a UTF-8 text
                // leaf read VERBATIM (readTextLeaf's normalizeTagText would strip the newlines
                // a verse is made of). First atom wins, like the other text leaves.
                "©lyr" -> if (lyric == null) lyric = readVerbatimTextLeaf(body, leafStart, leafLen)
                // cpil = compilation flag (boolean leaf).
                "cpil" -> if (compilation == null) compilation = readBooleanLeaf(body, leafStart, leafLen)
                // tmpo = BPM (BE u16 leaf).
                // BPM domain restriction (1..999) applied here; 16-bit unsigned 0 or > 999
                // are filtered to null.
                "tmpo" -> if (bpm == null) bpm = readUInt16Leaf(body, leafStart, leafLen)?.takeIf { it in 1..999 }
                // `----` freeform atom. Walks the nested `mean`/`name`/`data`
                // children and sub-dispatches on `name` (case-tolerant); `mean` must match
                // the Apple reverse-DNS constant EXACT.
                "----" -> {
                    val freeform = readFreeformLeaf(body, leafStart, leafLen)
                    if (freeform != null) {
                        val (mean, name, value) = freeform
                        // `value` is already normalizeTagText'd inside readFreeformLeaf
                        // — the discriminator VALUE is
                        // an identity-text field (feeds syntheticAlbumId identically to ID3
                        // TXXX); `mean`/`name` are dispatch keys, left as-is.
                        if (mean == APPLE_ITUNES_MEAN && name != null && value != null) {
                            when (name.trim().uppercase()) {
                                "MUSICBRAINZ ALBUM ID", "MUSICBRAINZ_ALBUMID" ->
                                    if (albumMbid == null) albumMbid = value
                                "MEDIA" ->
                                    if (albumMedia == null) albumMedia = value
                                "VERSION", "SUBTITLE" ->
                                    if (albumVersion == null) albumVersion = value
                                "CATALOGNUMBER" ->
                                    if (albumCatalogNumber == null) albumCatalogNumber = value
                                // BARCODE/LABEL ride
                                // the same `----` freeform-atom carrier as the four
                                // discriminators above (mean=com.apple.iTunes exact,
                                // name case-tolerant).
                                "BARCODE" ->
                                    if (albumBarcode == null) albumBarcode = value
                                "LABEL" ->
                                    if (recordLabel == null) recordLabel = value
                                // ISRC rides the same `----` freeform-atom carrier as the
                                // BARCODE/LABEL axes above (mean=com.apple.iTunes exact,
                                // name case-tolerant).
                                "ISRC" ->
                                    if (isrc == null) isrc = value
                                // ORIGINALDATE rides the same `----` freeform-atom carrier —
                                // DISTINCT from the ©day recording-year arm above, never
                                // truncated to 4 digits.
                                "ORIGINALDATE" ->
                                    if (releaseDate == null) releaseDate = value
                                "STYLE" ->
                                    if (style == null) style = value
                                // Country's freeform `name` is the CANONICAL taglib atom
                                // "MusicBrainz Album Release Country" (WITH spaces) — a
                                // different shape from the flat RELEASECOUNTRY key ID3v2/
                                // Vorbis use. Mirror per-format, do not unify.
                                "MUSICBRAINZ ALBUM RELEASE COUNTRY" ->
                                    if (country == null) country = value
                                "PRODUCER" ->
                                    if (producer == null) producer = value
                                "ENGINEER" ->
                                    if (engineer == null) engineer = value
                                "MIXER" ->
                                    if (mixer == null) mixer = value
                                // `----:...:ALBUMARTIST`
                                // freeform alias for the `aART` direct atom above. Sentinel-defended
                                // the SAME way `aART` is — NOT bare like the
                                // BARCODE/LABEL/MEDIA discriminator arms in this same table, which
                                // are deliberately outside the sentinel defense. Distinct
                                // `albumArtistAlias` slot, resolved once after the walk in
                                // aggregate() — direct (`aART`) always outranks this alias,
                                // regardless of atom order.
                                "ALBUMARTIST", "ALBUM ARTIST" ->
                                    if (albumArtistAlias == null) {
                                        albumArtistAlias = WatermarkSentinels.albumArtistOrNull(
                                            PlaceholderSentinels.albumArtistOrNull(value)
                                        )
                                    }
                            }
                        }
                    }
                }
                else -> Unit
            }
            pos += size
        }

        return aggregate(
            title = title, artist = artist, album = album, albumArtist = albumArtist,
            albumArtistAlias = albumArtistAlias, year = year, comment = comment,
            trackNumber = trackNumber, discNumber = discNumber,
            gnreFromGnre = gnreFromGnre, genreFromText = genreFromText,
            composer = composer, compilation = compilation, bpm = bpm,
            albumMbid = albumMbid, albumMedia = albumMedia, albumVersion = albumVersion,
            albumCatalogNumber = albumCatalogNumber,
            albumBarcode = albumBarcode, recordLabel = recordLabel,
            isrc = isrc,
            releaseDate = releaseDate, style = style, country = country,
            producer = producer, engineer = engineer, mixer = mixer, lyric = lyric,
        )
    }

    // Named arguments: a long run of bare positional String?/Int?/Boolean? args would
    // compile clean with a one-position slip silently swapping two fields.
    @Suppress("LongParameterList")
    private fun aggregate(
        title: String?, artist: String?, album: String?, albumArtist: String?,
        albumArtistAlias: String?,
        year: Int?, comment: String?,
        trackNumber: Int?, discNumber: Int?,
        gnreFromGnre: String?, genreFromText: String?,
        composer: String?, compilation: Boolean?, bpm: Int?,
        albumMbid: String?, albumMedia: String?, albumVersion: String?, albumCatalogNumber: String?,
        albumBarcode: String?, recordLabel: String?,
        isrc: String?,
        releaseDate: String?, style: String?, country: String?,
        producer: String?, engineer: String?, mixer: String?,
        lyric: String?,
    ): Mp4IlstTags? {
        // ©gen wins when both present.
        val genre = genreFromText?.takeUnless { it.isBlank() } ?: gnreFromGnre
        // Direct `aART` beats the `----`
        // freeform alias regardless of atom order — resolved ONCE here, after the walk,
        // mirroring the ©gen/gnre idiom directly above. `takeUnless { it.isBlank() }`
        // collapses a raw-blank direct value so the alias can still speak.
        val resolvedAlbumArtist = albumArtist?.takeUnless { it.isBlank() } ?: albumArtistAlias
        if (title == null && artist == null && album == null && resolvedAlbumArtist == null &&
            year == null && comment == null && trackNumber == null && discNumber == null &&
            genre == null && composer == null && compilation == null && bpm == null &&
            albumMbid == null && albumMedia == null && albumVersion == null && albumCatalogNumber == null &&
            albumBarcode == null && recordLabel == null && isrc == null &&
            releaseDate == null && style == null && country == null &&
            producer == null && engineer == null && mixer == null && lyric == null
        ) {
            return null
        }
        return Mp4IlstTags(
            title = title?.takeUnless { it.isBlank() },
            artist = artist?.takeUnless { it.isBlank() },
            album = album?.takeUnless { it.isBlank() },
            albumArtist = resolvedAlbumArtist?.takeUnless { it.isBlank() },
            year = year,
            comment = comment?.takeUnless { it.isBlank() },
            trackNumber = trackNumber,
            discNumber = discNumber,
            genre = genre,
            composer = composer?.takeUnless { it.isBlank() },
            compilation = compilation,
            bpm = bpm,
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
            lyricCandidates = listOfNotNull(
                lyric?.takeUnless { it.isBlank() }?.let { LyricCandidate(LyricCarrier.MP4_LYR, it) },
            ),
        )
    }

    /**
     * Read a UTF-8 text leaf. iTunes leaf wraps payload in a `data` atom; we walk
     * the first `data` child whose type-indicator is 1 (UTF-8 text).
     *
     * Single per-field application point for
     * [normalizeTagText] (`splitFirstNonBlank` + control-byte strip) across every MP4
     * identity-text atom (`©nam`/`©ART`/`©alb`/`aART`/`©cmt`/`©wrt`/`©gen`/`©day`-raw) —
     * every call site routes through this one function.
     */
    private fun readTextLeaf(body: ByteArray, start: Int, len: Int): String? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        return normalizeTagText(String(bytes, Charsets.UTF_8))
    }

    /**
     * Read a UTF-8 text leaf **verbatim** — the lyric twin of [readTextLeaf], with no
     * [normalizeTagText]: line breaks, control bytes and blank lines are the payload.
     */
    private fun readVerbatimTextLeaf(body: ByteArray, start: Int, len: Int): String? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * `gnre` body after 16B data-atom header is `[u16 BE genre-index+1]`.
     * Index 0–191 → ID3v1 genre table; out-of-table → null.
     */
    private fun readGnreLeaf(body: ByteArray, start: Int, len: Int): String? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        if (bytes.size < 2) return null
        val raw = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        val index = raw - 1
        return if (index in ID3V1_GENRES.indices) ID3V1_GENRES[index] else null
    }

    /**
     * `trkn`/`disk` payload after 16B data-atom header is 8 bytes:
     * `[u16 padding][u16 BE number][u16 BE total][u16 padding]`. Number = `BE_u16(offset 2)`.
     */
    private fun readTrkDiskLeaf(body: ByteArray, start: Int, len: Int): Int? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        if (bytes.size < 4) return null
        val n = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        return if (n > 0) n else null
    }

    /**
     * `cpil` payload is a single-byte boolean
     * (iTunes convention: 0x01 = compilation, 0x00 = not). Returns null on absent /
     * empty payload.
     */
    private fun readBooleanLeaf(body: ByteArray, start: Int, len: Int): Boolean? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        if (bytes.isEmpty()) return null
        return bytes[0].toInt() != 0
    }

    /**
     * `tmpo` payload is a 16-bit big-endian
     * unsigned integer (iTunes BPM convention). Returns null on absent / truncated
     * payload. The domain restriction (1..999) is applied by the caller.
     */
    private fun readUInt16Leaf(body: ByteArray, start: Int, len: Int): Int? {
        val payload = firstDataPayload(body, start, len) ?: return null
        val (_, bytes) = payload
        if (bytes.size < 2) return null
        return ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
    }

    /**
     * Walk leaf body looking for the first `data` child atom; return
     * `(type-indicator, payload bytes)` or null if none found.
     */
    private fun firstDataPayload(body: ByteArray, start: Int, len: Int): Pair<Int, ByteArray>? {
        var pos = start
        val end = start + len
        while (pos + 16 <= end) {
            val atomSize = beU32AsInt(body, pos) ?: return null
            if (atomSize < 16 || pos + atomSize > end) return null
            val type = String(body, pos + 4, 4, Charsets.ISO_8859_1)
            if (type == "data") {
                val typeIndicator = beU32AsInt(body, pos + 8) ?: 0
                val payloadLen = atomSize - 16
                if (payloadLen < 0) return null
                val out = ByteArray(payloadLen)
                System.arraycopy(body, pos + 16, out, 0, payloadLen)
                return typeIndicator to out
            }
            pos += atomSize
        }
        return null
    }

    /**
     * Walk a `----` freeform-atom leaf body, returning `(mean, name, value)` from its
     * `mean`/`name`/`data` children, or null if the leaf is malformed / has no children.
     *
     * **NOTE (generalize past [firstDataPayload]):** a `----` atom has THREE children
     * (`mean`, `name`, `data`) — unlike every other leaf atom this decoder handles, which
     * carries exactly one `data` child. [firstDataPayload] (single `data`-child seek)
     * cannot be reused verbatim here; this walker iterates children by 4CC instead.
     *
     * **Child atom shapes differ from the standard `data` atom:** `mean` and `name` use
     * the flat iTunes freeform layout `[u32 size][4CC "mean"/"name"][u32 flags=0]<UTF-8
     * text>` — a 4-byte flags field directly followed by text, NOT a nested `data` child
     * (unlike every other leaf atom `©nam`/`aART`/etc. wrap their text in). `data` itself
     * keeps the standard `[u32 size][4CC "data"][u32 type][u32 locale]<payload>` shape.
     */
    private fun readFreeformLeaf(body: ByteArray, start: Int, len: Int): Triple<String?, String?, String?>? {
        var pos = start
        val end = start + len
        var mean: String? = null
        var name: String? = null
        var value: String? = null
        while (pos + 8 <= end) {
            val atomSize = beU32AsInt(body, pos) ?: return null
            if (atomSize < 8 || pos + atomSize > end) return null
            val type = String(body, pos + 4, 4, Charsets.ISO_8859_1)
            when (type) {
                "mean" -> {
                    // Flat layout: [u32 size]["mean"][u32 flags]<text>. Text starts 12
                    // bytes into the atom (8-byte header + 4-byte flags).
                    val textLen = atomSize - 12
                    if (textLen >= 0) {
                        mean = String(body, pos + 12, textLen, Charsets.UTF_8).trim()
                    }
                }
                "name" -> {
                    val textLen = atomSize - 12
                    if (textLen >= 0) {
                        name = String(body, pos + 12, textLen, Charsets.UTF_8).trim()
                    }
                }
                "data" -> {
                    // The `data` child keeps the standard nested-data-atom shape —
                    // payload starts 16 bytes into it, per
                    // `[u32 size][4CC "data"][u32 type][u32 locale]<payload>`.
                    // `value` is the discriminator
                    // identity-text field (feeds syntheticAlbumId identically to ID3 TXXX) —
                    // normalizeTagText applies here. `mean`/`name` above are dispatch keys,
                    // not identity text, and stay on plain `.trim()`.
                    val payloadLen = atomSize - 16
                    if (payloadLen >= 0) {
                        value = normalizeTagText(String(body, pos + 16, payloadLen, Charsets.UTF_8))
                    }
                }
            }
            pos += atomSize
        }
        if (mean == null && name == null && value == null) return null
        return Triple(mean, name, value)
    }

    /**
     * `©day` leading 4-digit year.
     *
     * Range-guarded via [asValidYear], rejecting `0000` and
     * out-of-plausible-range values.
     */
    private fun parseYear(text: String?): Int? {
        if (text == null) return null
        return text.take(4).toIntOrNull().asValidYear()
    }

    private fun beU32AsInt(b: ByteArray, off: Int): Int? {
        if (off + 4 > b.size) return null
        val v = ByteBuffer.wrap(b, off, 4).order(ByteOrder.BIG_ENDIAN).int
        return if (v < 0) null else v
    }

    // ID3v1 genre table (0..191) — shared top-level `ID3V1_GENRES` in
    // `Id3GenreTable.kt`. Both `Mp4IlstDecoder`
    // (`readGnreLeaf`) and `Id3v2FrameDecoder` (TCON parenthesized-legacy form)
    // resolve `ID3V1_GENRES` to the shared list.
}
