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

/**
 * Pure-Kotlin ID3v1 / ID3v1.1 footer decoder.
 *
 * Callers pre-read exactly the last 128 bytes of the file and pass the resulting
 * [ByteArray]. The decoder does no I/O. It returns null on absent magic, wrong-size
 * input, or any structural defect — it never throws.
 *
 * ID3v1.1 detection: when `comment[28] == 0x00 && comment[29] != 0x00`, the final byte of
 * the comment field is reinterpreted as the track number and the comment text is shortened
 * to 28 bytes.
 *
 * Text fields are decoded as ISO-8859-1 per spec (Windows-1252 is a common in-the-wild
 * deviation; ISO-8859-1 is the conservative choice). Trailing 0x00 AND 0x20 padding
 * tolerance both apply. Empty-after-trim fields surface as null on that field.
 *
 * Genre byte indexes into the well-known 192-entry table (148 stock + Winamp extension).
 * Out-of-range bytes surface as null genre.
 */
object Id3v1FooterDecoder {

    private const val FOOTER_SIZE = 128
    private const val MAGIC_LEN = 3
    private const val FIELD_TEXT_LEN = 30
    private const val YEAR_LEN = 4

    private const val TITLE_OFFSET = 3
    private const val ARTIST_OFFSET = 33
    private const val ALBUM_OFFSET = 63
    private const val YEAR_OFFSET = 93
    private const val COMMENT_OFFSET = 97
    private const val GENRE_OFFSET = 127

    /**
     * Decode the trailing ID3v1 footer in [tail]. [tail] MUST be exactly 128 bytes (the
     * last 128 bytes of the file). Returns null on size mismatch, missing "TAG" magic,
     * or any structural defect.
     */
    fun decode(tail: ByteArray): Id3v1Tags? = try {
        decodeInternal(tail)
    } catch (_: Throwable) {
        null
    }

    @Suppress("ReturnCount")
    private fun decodeInternal(tail: ByteArray): Id3v1Tags? {
        if (tail.size != FOOTER_SIZE) return null
        if (tail[0] != 'T'.code.toByte() ||
            tail[1] != 'A'.code.toByte() ||
            tail[2] != 'G'.code.toByte()
        ) return null

        val title = decodeFixed(tail, TITLE_OFFSET, FIELD_TEXT_LEN)
        val artist = decodeFixed(tail, ARTIST_OFFSET, FIELD_TEXT_LEN)
        val album = decodeFixed(tail, ALBUM_OFFSET, FIELD_TEXT_LEN)
        val year = decodeYear(tail, YEAR_OFFSET)

        // ID3v1.1 detection: penultimate comment byte 0x00 + ultimate non-zero → track byte.
        val commentZeroAt28 = tail[COMMENT_OFFSET + 28] == 0.toByte()
        val trailingTrackByte = tail[COMMENT_OFFSET + 29].toInt() and 0xFF
        val isV11 = commentZeroAt28 && trailingTrackByte != 0
        val commentLen = if (isV11) 28 else FIELD_TEXT_LEN
        val trackNumber: Int? = if (isV11) trailingTrackByte else null
        val comment = decodeFixed(tail, COMMENT_OFFSET, commentLen)

        val genreIdx = tail[GENRE_OFFSET].toInt() and 0xFF
        val genre = GENRE_TABLE.getOrNull(genreIdx)

        return Id3v1Tags(
            title = title,
            artist = artist,
            album = album,
            year = year,
            trackNumber = trackNumber,
            genre = genre,
            comment = comment,
        )
    }

    /**
     * Decode a fixed-width ISO-8859-1 text field. Strips trailing 0x00 and 0x20 padding;
     * returns null when the trimmed run is empty.
     */
    private fun decodeFixed(bytes: ByteArray, offset: Int, length: Int): String? {
        var end = offset + length
        while (end > offset) {
            val b = bytes[end - 1]
            if (b == 0.toByte() || b == 0x20.toByte()) {
                end--
            } else {
                break
            }
        }
        if (end <= offset) return null
        return String(bytes, offset, end - offset, Charsets.ISO_8859_1)
    }

    /**
     * Decode the 4-byte ASCII year field. Returns null when the run is non-numeric or
     * outside the plausible year range ([asValidYear] is the single derivation point for that range).
     */
    private fun decodeYear(bytes: ByteArray, offset: Int): Int? {
        // Tolerate trailing 0x00 / 0x20 padding inside the 4-byte slot.
        val raw = decodeFixed(bytes, offset, YEAR_LEN) ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) return null
        return trimmed.toIntOrNull().asValidYear()
    }

    // -------------------------------------------------------------------------
    // ID3v1 genre table (Winamp-extended; 192 entries).
    // -------------------------------------------------------------------------
    //
    // Entries 0..79 are the original ID3v1 set; 80..147 are the standard Winamp
    // extension; 148..191 are later Winamp additions. Lookups outside this range
    // surface as null genre.
    private val GENRE_TABLE: Array<String> = arrayOf(
        "Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge", "Hip-Hop",
        "Jazz", "Metal", "New Age", "Oldies", "Other", "Pop", "R&B", "Rap",
        "Reggae", "Rock", "Techno", "Industrial", "Alternative", "Ska", "Death Metal", "Pranks",
        "Soundtrack", "Euro-Techno", "Ambient", "Trip-Hop", "Vocal", "Jazz+Funk", "Fusion", "Trance",
        "Classical", "Instrumental", "Acid", "House", "Game", "Sound Clip", "Gospel", "Noise",
        "Alternative Rock", "Bass", "Soul", "Punk", "Space", "Meditative", "Instrumental Pop", "Instrumental Rock",
        "Ethnic", "Gothic", "Darkwave", "Techno-Industrial", "Electronic", "Pop-Folk", "Eurodance", "Dream",
        "Southern Rock", "Comedy", "Cult", "Gangsta", "Top 40", "Christian Rap", "Pop/Funk", "Jungle",
        "Native American", "Cabaret", "New Wave", "Psychedelic", "Rave", "Showtunes", "Trailer", "Lo-Fi",
        "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro", "Musical", "Rock & Roll", "Hard Rock",
        // Winamp extensions begin at index 80
        "Folk", "Folk-Rock", "National Folk", "Swing", "Fast Fusion", "Bebop", "Latin", "Revival",
        "Celtic", "Bluegrass", "Avantgarde", "Gothic Rock", "Progressive Rock", "Psychedelic Rock", "Symphonic Rock", "Slow Rock",
        "Big Band", "Chorus", "Easy Listening", "Acoustic", "Humour", "Speech", "Chanson", "Opera",
        "Chamber Music", "Sonata", "Symphony", "Booty Bass", "Primus", "Porn Groove", "Satire", "Slow Jam",
        "Club", "Tango", "Samba", "Folklore", "Ballad", "Power Ballad", "Rhythmic Soul", "Freestyle",
        "Duet", "Punk Rock", "Drum Solo", "A Cappella", "Euro-House", "Dance Hall", "Goa", "Drum & Bass",
        "Club-House", "Hardcore", "Terror", "Indie", "BritPop", "Negerpunk", "Polsk Punk", "Beat",
        "Christian Gangsta Rap", "Heavy Metal", "Black Metal", "Crossover", "Contemporary Christian", "Christian Rock", "Merengue", "Salsa",
        // Index 148+
        "Thrash Metal", "Anime", "Jpop", "Synthpop", "Abstract", "Art Rock", "Baroque", "Bhangra",
        "Big Beat", "Breakbeat", "Chillout", "Downtempo", "Dub", "EBM", "Eclectic", "Electro",
        "Electroclash", "Emo", "Experimental", "Garage", "Global", "IDM", "Illbient", "Industro-Goth",
        "Jam Band", "Krautrock", "Leftfield", "Lounge", "Math Rock", "New Romantic", "Nu-Breakz", "Post-Punk",
        "Post-Rock", "Psytrance", "Shoegaze", "Space Rock", "Trop Rock", "World Music", "Neoclassical", "Audiobook",
        "Audio Theatre", "Neue Deutsche Welle", "Podcast", "Indie Rock", "G-Funk", "Dubstep", "Garage Rock", "Psybient",
    )
}
