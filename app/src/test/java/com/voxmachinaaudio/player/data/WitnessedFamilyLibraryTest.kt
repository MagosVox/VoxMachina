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

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.mp4.Mp4Extractor
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.normalizeMime
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.formatKeyOf
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import com.voxmachinaaudio.player.ui.components.formatFidelityValue
import com.voxmachinaaudio.player.ui.util.formatLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.voxmachinaaudio.player.common.classifyMime as classifyMimeCommon

/**
 * Rite of the Witnessed Family — G1, invariants I2 and I3, on the library side.
 *
 * - The four `classifyMime` copies, `formatLabel`, `formatKeyOf` and the Lossy stamp's key.
 * - Each carrier of campaign §3.2.1 (MP4) and §3.2.2 (WAV) as the reader stores it, carried
 *   through the real `toSong` mapper to the row's class, shown depth, Format row and stamp.
 * - The stamp key of every lossy track outside the family is byte-identical to base.
 */
class WitnessedFamilyLibraryTest {

    // ── classifyMime, four copies ────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls `common.classifyMime`, `LosslessContainerOracle.classifyMime`,
     *   `SourceMetadataFactory.classifyMime` and `HereticalCodecOracle.classifyMime` on
     *   `audio/ac3`, `audio/eac3`, `audio/vnd.dts` (and a case/whitespace variant of each); asserts
     *   LOSSY from all four. Asserts `audio/true-hd` and `audio/x-mlp` LOSSLESS from all four (G3's door) and
     *   `audio/vnd.dts.hd` UNKNOWN.
     * TA2 (user-observable): a raw AC-3, E-AC-3 or DTS file is counted under Lossy in the Library
     *   filter and is never offered as lossless, on the library side and on Heretical alike.
     * TA3 (semantics): campaign §3.1 ("each new MIME gets its arm in every map that reads one");
     *   the Heretical mirror's lock-step rule (`HereticalCodecOracle` MIRRORED-AT header); the
     *   TrueHD/MLP arms arrive at G3; DTS-HD has none.
     */
    @Test
    fun `the three family MIMEs classify LOSSY in all four copies`() {
        for (mime in listOf("audio/ac3", "audio/eac3", "audio/vnd.dts", "Audio/AC3", " audio/vnd.dts\t")) {
            assertEquals(mime, CodecClass.LOSSY, classifyMimeCommon(mime, false))
            assertEquals(mime, CodecClass.LOSSY, LosslessContainerOracle.classifyMime(mime, false))
            assertEquals(mime, CodecClass.LOSSY, SourceMetadataFactory.classifyMime(mime))
            assertEquals(mime, HereticalCodecClass.LOSSY, HereticalCodecOracle.classifyMime(mime, false))
        }
        for (mime in listOf("audio/true-hd", "audio/x-mlp")) {
            assertEquals(mime, CodecClass.LOSSLESS, classifyMimeCommon(mime, false))
            assertEquals(mime, CodecClass.LOSSLESS, LosslessContainerOracle.classifyMime(mime, false))
            assertEquals(mime, CodecClass.LOSSLESS, SourceMetadataFactory.classifyMime(mime))
            assertEquals(mime, HereticalCodecClass.LOSSLESS, HereticalCodecOracle.classifyMime(mime, false))
        }
        assertEquals(CodecClass.UNKNOWN, classifyMimeCommon("audio/vnd.dts.hd", false))
        assertEquals(HereticalCodecClass.UNKNOWN, HereticalCodecOracle.classifyMime("audio/vnd.dts.hd", false))
    }

    // ── formatLabel ──────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls `formatLabel` on the five family keys; asserts "AC-3", "E-AC-3",
     *   "DTS", "TrueHD", "MLP" exactly.
     * TA2 (user-observable): the Library Format filter and the Lossy stamp read "AC-3" (in place
     *   of today's "AC3"), "E-AC-3", "DTS", "TrueHD", "MLP"; never "Dolby", "Atmos" or "DTS:X".
     * TA3 (semantics): campaign §3.1 table, §3.2 ("Surfaces say..."); True Name I5 (every key
     *   resolves through a named arm).
     */
    @Test
    fun `formatLabel names the family by codec`() {
        assertEquals("AC-3", formatLabel("audio/ac3"))
        assertEquals("E-AC-3", formatLabel("audio/eac3"))
        assertEquals("DTS", formatLabel("audio/vnd.dts"))
        assertEquals("TrueHD", formatLabel("audio/true-hd"))
        assertEquals("MLP", formatLabel("audio/x-mlp"))
    }

    // ── formatKeyOf ──────────────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): calls `formatKeyOf` with each of `truehd`, `mlp`, `ac3`, `eac3`, `dts`
     *   (case/whitespace variants included) under MP4, Matroska, WAV, MPEG and the raw MIMEs;
     *   asserts the codec's key and that each key resolves through a named `formatLabel` arm.
     *   Asserts `dts_hd_ma` (G2) and a null codec key by the MIME.
     * TA2 (user-observable): a TrueHD, MLP, AC-3, E-AC-3 or DTS track sits under its codec's Format
     *   row whatever its file type (an AC-3 `.m4a` leaves "AAC", a DTS `.mka` leaves "MKA").
     * TA3 (semantics): campaign §3.2.5 (ruling L1, "Name by codec"); True Name I5.
     */
    @Test
    fun `formatKeyOf keys the family by codec whatever the container`() {
        val expected = mapOf(
            "truehd" to ("audio/true-hd" to "TrueHD"),
            "mlp" to ("audio/x-mlp" to "MLP"),
            "ac3" to ("audio/ac3" to "AC-3"),
            "eac3" to ("audio/eac3" to "E-AC-3"),
            "dts" to ("audio/vnd.dts" to "DTS"),
        )
        val containers = listOf("audio/mp4", "audio/x-matroska", "audio/wav", "audio/mpeg", "audio/ac3", "audio/vnd.dts")
        for ((codec, keyAndLabel) in expected) {
            val (key, label) = keyAndLabel
            for (mime in containers) {
                assertEquals("$codec in $mime", key, formatKeyOf(mime, codec))
                assertEquals("$codec in $mime", key, formatKeyOf(mime, " ${codec.uppercase()}\n"))
            }
            assertEquals(label, formatLabel(key))
        }
        assertEquals("dts_hd_ma joins the family at G2", "audio/x-dts-hd-ma", formatKeyOf("audio/x-matroska", "dts_hd_ma"))
        assertEquals("audio/mp4", formatKeyOf("audio/mp4", null))
        assertNull(formatKeyOf(null, "ac3"))
    }

    // ── Each carrier through toSong ─────────────────────────────────────────────────────────

    private fun row(mime: String?, codec: String?, bitDepth: Int?, sampleRate: Int? = 48_000) = SongEntity(
        id = 1L,
        title = "t",
        artist = "a",
        album = "b",
        albumId = 1L,
        durationMs = 1_000L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/music",
        fileName = "t",
        dateAdded = 1L,
        dateModified = 1L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mime,
        fileSize = 1L,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        codec = codec,
    ).toSong()

    private data class Facts(val codecClass: CodecClass, val shownDepth: Int?, val formatRow: String?, val stamp: String?)

    private fun facts(song: Song) = Facts(
        codecClass = song.codecClass,
        shownDepth = song.bitDepth,
        formatRow = song.formatKey?.let(::formatLabel),
        stamp = AlbumFidelityClassifier.trackFidelity(song)?.value?.let(::formatFidelityValue),
    )

    /**
     * TA1 (what tested): for each MP4 sample entry, takes the codec [Mp4Extractor.codecName]
     *   stores (with the probe's codec the reader has in hand, and with none, as on the Patient
     *   Witness pass), builds a row with the depth the reader stores (the probe's) and maps it
     *   through `SongEntity.toSong`; asserts class, shown depth, Format row label and stamp text.
     * TA2 (user-observable): an AC-3 or E-AC-3 `.m4a` shows "AC-3"/"E-AC-3" and no "32-bit"; a
     *   TrueHD `.m4a` that Android types `audio/mpeg` files under Lossless with its true depth and
     *   a "TrueHD" row; a DTS `.m4a` scanned on a path that runs the FFmpeg probe (the folder walk,
     *   the MediaStore incapable and Tier-2 paths) is named DTS by the decoder; `mp4a`, `alac`,
     *   `fLaC` as before; an Opus or PCM `.m4a` is unchanged from base, with or without a probe.
     * TA3 (semantics): I2 for the carriers of §3.2.1; I3 (the MP4 entries are a listed exception;
     *   no entry, `mp4a` and every non-family probe codec keep base; the probe's codec is kept
     *   only when [FilesystemScanPolicy.isWitnessedFamilyCodec] holds).
     */
    @Test
    fun `MP4 sample entries carry their codec to class, depth, row and stamp`() {
        fun mp4(entry: String?, probeCodec: String?, depth: Int?, mime: String = "audio/mp4") =
            facts(row(mime, Mp4Extractor.codecName(entry, probeCodec), depth))

        for (probe in listOf("ac3", null)) {
            assertEquals(Facts(CodecClass.LOSSY, null, "AC-3", "AC-3"), mp4("ac-3", probe, 32))
            assertEquals(Facts(CodecClass.LOSSY, null, "E-AC-3", "E-AC-3"), mp4("ec-3", probe, 32))
            assertEquals(Facts(CodecClass.LOSSLESS, 24, "TrueHD", "24-bit · 48 kHz"), mp4("mlpa", probe, 24, mime = "audio/mpeg"))
        }
        for (entry in listOf("dtsc", "dtsh", "dtsl", "dtse")) {
            assertEquals(entry, "dts", Mp4Extractor.codecName(entry, "dts"))
            assertNull("no probe, no codec from the reader: the Patient Witness asks FFmpeg itself", Mp4Extractor.codecName(entry, null))
            assertEquals(Facts(CodecClass.LOSSY, null, "DTS", "DTS"), mp4(entry, "dts", 32))
        }
        // Unchanged entries and no entry.
        assertEquals("aac", Mp4Extractor.codecName("mp4a", "dts"))
        assertEquals("alac", Mp4Extractor.codecName("alac", "aac"))
        assertEquals("flac", Mp4Extractor.codecName("fLaC", null))
        assertNull("no entry: the probe's codec is not taken", Mp4Extractor.codecName(null, "alac"))
        assertEquals(Facts(CodecClass.LOSSY, null, "AAC", "AAC"), mp4("mp4a", null, null))
        // Any other entry keeps the probe's codec only for a family codec: Opus and PCM in MP4
        // store no codec, with or without a probe, exactly as at base (class LOSSY by `audio/mp4`,
        // the probe's depth shown, a Lossless-tier stamp).
        for (probe in listOf("opus", null)) {
            assertNull(Mp4Extractor.codecName("Opus", probe))
            assertEquals(Facts(CodecClass.LOSSY, 32, "AAC", "32-bit · 48 kHz"), mp4("Opus", probe, 32))
        }
        for ((entry, pcm) in listOf("lpcm" to "pcm_s16le", "sowt" to "pcm_s16le", "twos" to "pcm_s16be", "ipcm" to "pcm_s24le")) {
            for (probe in listOf(pcm, null)) {
                assertNull("$entry/$probe", Mp4Extractor.codecName(entry, probe))
                assertEquals(Facts(CodecClass.LOSSY, 16, "AAC", "16-bit · 48 kHz"), mp4(entry, probe, 16))
            }
        }
        for (family in listOf("dts", "ac3", "eac3", "truehd", "mlp")) {
            assertEquals(family, Mp4Extractor.codecName("dtsc", family))
        }
        assertEquals("dts_hd_ma joins the family at G2", "dts_hd_ma", Mp4Extractor.codecName("dtsc", "dts_hd_ma"))
    }

    /**
     * TA1 (what tested): builds the rows a raw stream, a Matroska file, a DTS-CD WAV and an
     *   EXTENSIBLE-DTS WAV store (MIME and FFmpeg's codec, depth as stored) and
     *   maps them through `toSong`; asserts class, shown depth, Format row and stamp.
     * TA2 (user-observable): once the probe has named them (a scan path that runs it), raw
     *   `.ac3`/`.eac3`/`.dts`, DTS and AC-3 in `.mka`, and a DTS-CD or a DTS-declaring WAV show
     *   "AC-3"/"E-AC-3"/"DTS" under Lossy with no bit depth; TrueHD and MLP in `.mka` show
     *   "TrueHD"/"MLP" under Lossless with their depth.
     * TA3 (semantics): I2 (row facts follow the stored codec; a DTS-CD is named on the background
     *   pass by FFmpeg's verdict, ruling "Ask FFmpeg");
     *   I3 (only rows storing a family codec change).
     */
    @Test
    fun `raw streams, Matroska and DTS WAVs carry their codec to class, depth, row and stamp`() {
        assertEquals(Facts(CodecClass.LOSSY, null, "AC-3", "AC-3"), facts(row("audio/ac3", "ac3", 32)))
        assertEquals(Facts(CodecClass.LOSSY, null, "E-AC-3", "E-AC-3"), facts(row("audio/eac3", "eac3", 32)))
        assertEquals(Facts(CodecClass.LOSSY, null, "DTS", "DTS"), facts(row("audio/vnd.dts", "dts", null)))
        assertEquals(Facts(CodecClass.LOSSY, null, "DTS", "DTS"), facts(row("audio/x-matroska", "dts", 32)))
        assertEquals(Facts(CodecClass.LOSSY, null, "AC-3", "AC-3"), facts(row("audio/x-matroska", "ac3", 32)))
        assertEquals(Facts(CodecClass.LOSSLESS, 24, "TrueHD", "24-bit · 48 kHz"), facts(row("audio/x-matroska", "truehd", 24)))
        assertEquals(Facts(CodecClass.LOSSLESS, 24, "MLP", "24-bit · 48 kHz"), facts(row("audio/x-matroska", "mlp", 24)))
        // A DTS-CD (named on the pass, its 16-bit depth kept) and an EXTENSIBLE-DTS WAV (no depth).
        assertEquals(Facts(CodecClass.LOSSY, null, "DTS", "DTS"), facts(row("audio/wav", "dts", 16, 44_100)))
        assertEquals(Facts(CodecClass.LOSSY, null, "DTS", "DTS"), facts(row("audio/x-wav", "dts", null, 44_100)))
        // A plain PCM WAV is untouched.
        assertEquals(Facts(CodecClass.UNCOMPRESSED, 16, "WAV", "16-bit · 44.1 kHz"), facts(row("audio/wav", "pcm_s16le", 16, 44_100)))
    }

    // ── The Lossy stamp key ──────────────────────────────────────────────────────────────────

    private fun lossySong(mime: String?, codec: String?) = Song(
        id = 1L,
        title = "t",
        artist = "a",
        album = "b",
        albumId = 1L,
        durationMs = 1L,
        uri = "content://media/1",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = 44_100,
        mimeType = mime,
        codecClass = CodecClass.LOSSY,
        codec = codec,
    )

    private fun stampKey(song: Song): String =
        (AlbumFidelityClassifier.classifyTrack(song)!!.value as FidelityValue.Lossy).mimeType

    /**
     * TA1 (what tested): for each family codec under several containers (noisy MIME casing
     *   included), asserts the stamp key is the codec's Format key ([AlbumFidelityClassifier.classifyTrack]).
     * TA2 (user-observable): an AC-3/E-AC-3/DTS track's album stamp reads "AC-3"/"E-AC-3"/"DTS"
     *   whatever its file type; an album mixing AC-3 and AAC `.m4a` tracks shows two groups.
     * TA3 (semantics): campaign §3.2.5 (L1; "Row and stamp agree for this family").
     */
    @Test
    fun `a family track keys the stamp by its codec`() {
        val expected = mapOf("ac3" to "audio/ac3", "eac3" to "audio/eac3", "dts" to "audio/vnd.dts")
        for ((codec, key) in expected) {
            for (mime in listOf("audio/mp4", "Audio/MP4", "audio/x-matroska", "audio/wav", "audio/ac3", "audio/vnd.dts")) {
                assertEquals("$codec in $mime", key, stampKey(lossySong(mime, codec)))
            }
        }
        assertEquals(expected.values.toSet(), AlbumFidelityClassifier.CODEC_NAMED_LOSSY_KEYS)
    }

    /**
     * TA1 (what tested): for every lossy MIME of the MIME table outside the family (and casing,
     *   whitespace, blank and null variants) crossed with every codec outside the family (`null`,
     *   lossy names, `dts_hd_ma`, an unknown name), asserts the stamp key equals
     *   `normalizeMime(mime) ?: ""`, the base expression, byte for byte. The family MIMEs with a
     *   null codec (a raw file whose probe failed) also key exactly as base.
     * TA2 (user-observable): no album outside this family regroups and no other Lossy stamp
     *   changes its text.
     * TA3 (semantics): I3; the stamp's declared rule (G1 brief, deliverable 6: "for EVERY other
     *   track the key is built exactly as today").
     */
    @Test
    fun `every other lossy track keys the stamp exactly as base`() {
        val mimes = listOf(
            "audio/mpeg", "audio/mp3", "audio/aac", "audio/mp4a-latm", "audio/mp4", "audio/m4a", "audio/x-m4a",
            "audio/vorbis", "audio/ogg", "audio/opus", "audio/x-ms-wma", "audio/x-matroska", "audio/webm",
            "Audio/MPEG", " audio/mp4 ", "audio/ogg\t", "", "  ", null,
        )
        val codecs = listOf(null, "aac", "mp3", "vorbis", "opus", "wmav2", "mp2", "pcm_mulaw", "dts_hd_ma", "atrac3", "some_future_decoder")
        for (mime in mimes) {
            for (codec in codecs) {
                assertEquals("$mime / $codec", normalizeMime(mime) ?: "", stampKey(lossySong(mime, codec)))
            }
        }
        for (mime in listOf("audio/ac3", "Audio/AC3", " audio/eac3 ", "audio/vnd.dts\n", "AUDIO/VND.DTS")) {
            assertEquals(mime, normalizeMime(mime) ?: "", stampKey(lossySong(mime, null)))
        }
    }
}
