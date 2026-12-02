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

import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.voxmachinaaudio.player.audio.ogg.OggFlacFixtures
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.codecClassOf
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.ui.components.LossyLossless
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * End to end, the Rite of the Kept Witness — G1 (§8 "two paths"), on a real in-memory v42 Room
 * database, a real [LibrarySyncManager.enrichTagsParallel] and a real [MediaAnnalist]:
 *  (a) a capable ALAC `.m4a` row, stored the way a changed MediaStore row lands (no codec,
 *      sentinel cleared), is a Patient Witness candidate; the real MP4 reader reads its `stsd`
 *      from a real file, the write stores `alac`, and the published row
 *      ([SongDao.allSongs] → `SongListRow.toSong`) classifies LOSSLESS and files under the
 *      Lossless filter, its stored depth kept;
 *  (b) a WMA Lossless row whose codec an earlier read stored keeps it through a later sentinel
 *      reset whose FFmpeg open fails (the probe returns null): the cascade writes the stored
 *      codec back alone (no tag axis touched) and the sentinel is stamped, so the row stays
 *      Lossless and is not read again. Its twins: a stale stored codec is overwritten by the
 *      FFmpeg name; a codec-less WMA whose open fails keeps a null codec; one whose probe names
 *      the decoder stores that name.
 *  (D2) a WAV whose non-PCM tag the name table does not list takes the name of the probe it
 *      already opened, as the probe's sanitizer left it.
 *  (C4) a row no reader reads keeps every stored tag axis; a row a reader read is written as
 *      at base (the reader's tags, wholesale).
 *  (C2) a μ-law row re-read as PCM ends UNCOMPRESSED: the PCM name overwrites the stale codec.
 *  (G2, F5) an Ogg-FLAC `.oga` row with no codec stores `flac` and the sentinel, every stored
 *      tag axis kept.
 *
 * Rows are seeded as the write legs would store them; the legs are driven in
 * `KeptWitnessSyncLegsTest`.
 *
 * TA1: each path's observable class after the real write. TA2: a wholesale codec write would
 * erase (b)'s codec (the row turns Lossy); a codec never written would leave (a) classified AAC;
 * a no-reader write of the empty carrier would erase stored tags. TA3: exact codec, sentinel,
 * depth, tags and filter class.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeptWitnessEndToEndTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SongDao
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.songDao()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        tempFiles.forEach { it.delete() }
    }

    /** Probe double: returns [result] for every open, standing in for the FFmpeg wrapper. */
    private class FixedProbe(private val result: FidelityProbeResult?) : SourceFidelityProbe(null) {
        var calls = 0
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? {
            calls++
            return result
        }
    }

    private fun manager(probe: SourceFidelityProbe): LibrarySyncManager {
        val f = File.createTempFile("kept_witness_e2e_", ".preferences_pb").also { tempFiles += it }
        return LibrarySyncManager(
            ctx = null,
            songDao = dao,
            mediaAnnalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
        )
    }

    private fun row(id: Long, uri: String, fileName: String, mimeType: String, codec: String?, bitDepth: Int?) =
        SongEntity(
            id = id,
            title = "Track $id",
            artist = "Artist",
            album = "Album",
            albumId = 1L,
            durationMs = 180_000L,
            uri = uri,
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = true,
            canonicalLocation = "/music",
            fileName = fileName,
            dateAdded = 0L,
            bitDepth = bitDepth,
            sampleRate = 44_100,
            dateModified = 2_000L,
            mimeType = mimeType,
            sourceType = SongEntity.SOURCE_MEDIASTORE,
            lastEnrichedDateModified = null,
            codec = codec,
        )

    // ── a minimal ALAC .m4a: ftyp + moov/trak/mdia/{mdhd, minf/stbl/stsd(alac)} ──────────

    private fun be4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun alacM4a(): File {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
            .put(ByteArray(6)).putShort(1).put(ByteArray(8)).putShort(2).putShort(16)
            .put(ByteArray(4)).putShort(44_100.toShort()).putShort(0).array()
        val stsd = byteArrayOf(0, 0, 0, 0) + be4(1) + atom("alac", ase)
        val mdhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(0, 0, 0, 0)).putInt(0).putInt(0).putInt(44_100).putInt(44_100 * 3)
            .putShort(0).putShort(0).array()
        val minf = atom("minf", atom("stbl", atom("stsd", stsd)))
        val moov = atom("moov", atom("trak", atom("mdia", atom("mdhd", mdhd) + minf)))
        val ftyp = atom("ftyp", "M4A ".toByteArray(Charsets.US_ASCII) + be4(0) + "M4A mp42isom".toByteArray(Charsets.US_ASCII))
        return File.createTempFile("kept_witness_alac_", ".m4a").also {
            it.writeBytes(ftyp + moov)
            tempFiles += it
        }
    }

    @Test
    fun `a changed ALAC row is read by the Patient Witness and files under Lossless`() = runBlocking {
        val file = alacM4a()
        // `File.toURI()`, not `Uri.fromFile`: the latter does not round-trip a Windows path
        // (precedent: LibrarySyncManagerGateBSameSessionRecomputeTest).
        dao.upsert(
            listOf(row(1L, file.toURI().toString(), "t.m4a", "audio/mp4", codec = null, bitDepth = 24).copy(albumArtist = "Stale", genre = "g")),
        )
        assertEquals(
            "before the read the row classifies by MIME alone (base: AAC)",
            CodecClass.LOSSY,
            dao.allSongs().first().single().toSong().codecClass,
        )
        val candidates = dao.tagEnrichmentCandidates()
        assertEquals(listOf(1L), candidates.map { it.id })

        manager(FixedProbe(null)).enrichTagsParallel(candidates)

        val stored = dao.findSongById(1L)!!
        assertEquals("alac", stored.codec)
        assertEquals(2_000L, stored.lastEnrichedDateModified)
        assertEquals("I1: stored depth untouched", 24, stored.bitDepth)
        assertEquals("C4: a reader ran, so its tags are written wholesale as at base", null, stored.albumArtist)
        assertEquals(null, stored.genre)
        val song = dao.allSongs().first().single().toSong()
        assertEquals(CodecClass.LOSSLESS, song.codecClass)
        assertEquals(24, song.bitDepth)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
        assertTrue("read once: not a candidate again", dao.tagEnrichmentCandidates().isEmpty())
    }

    @Test
    fun `a WMA Lossless row keeps its codec through a reset whose FFmpeg open fails`() = runBlocking {
        dao.upsert(
            listOf(
                row(2L, "content://media/external/audio/media/2", "t.wma", "audio/x-ms-wma", codec = "wmalossless", bitDepth = 16)
                    .copy(albumArtist = "AA", genre = "g", composer = "c"),
            ),
        )
        val candidates = dao.tagEnrichmentCandidates()
        assertEquals("a reset sentinel admits it though its codec is stored", listOf(2L), candidates.map { it.id })
        val probe = FixedProbe(null)

        manager(probe).enrichTagsParallel(candidates)

        assertEquals("the FFmpeg open runs though a codec is stored", 1, probe.calls)
        val stored = dao.findSongById(2L)!!
        assertEquals("cascade: the failed open does not erase the stored codec", "wmalossless", stored.codec)
        assertEquals(2_000L, stored.lastEnrichedDateModified)
        assertEquals("C4: no reader ran, so the stored tags stay", "AA", stored.albumArtist)
        assertEquals("g", stored.genre)
        assertEquals("c", stored.composer)
        val song = dao.allSongs().first().single().toSong()
        assertEquals(CodecClass.LOSSLESS, song.codecClass)
        assertEquals(16, song.bitDepth)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
        assertTrue(dao.tagEnrichmentCandidates().isEmpty())
    }

    @Test
    fun `a stale stored codec is overwritten by the FFmpeg name`() = runBlocking {
        dao.upsert(listOf(row(9L, "content://media/external/audio/media/9", "t.wma", "audio/x-ms-wma", codec = "wmav2", bitDepth = 16)))
        assertEquals(CodecClass.LOSSY, dao.allSongs().first().single().toSong().codecClass)
        val probe = FixedProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, codecName = "wmalossless"))

        manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())

        assertEquals(1, probe.calls)
        assertEquals("wmalossless", dao.findSongById(9L)!!.codec)
        assertEquals(CodecClass.LOSSLESS, dao.allSongs().first().single().toSong().codecClass)
    }

    /** A RIFF/WAVE file with a `fmt ` of the given non-PCM tag and a short `data` chunk. */
    private fun compressedWav(tag: Int): File {
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(tag.toShort()).putShort(2).putInt(48_000).putInt(192_000).putShort(4).putShort(16).array()
        val data = ByteArray(1_024)
        val le = { n: Int -> ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array() }
        val body = "WAVE".toByteArray(Charsets.US_ASCII) +
            "fmt ".toByteArray(Charsets.US_ASCII) + le(16) + fmt +
            "data".toByteArray(Charsets.US_ASCII) + le(data.size) + data
        return File.createTempFile("kept_witness_dts_", ".wav").also {
            it.writeBytes("RIFF".toByteArray(Charsets.US_ASCII) + le(body.size) + body)
            tempFiles += it
        }
    }

    @Test
    fun `D2 - an unlisted non-PCM WAV takes the probe's sanitized decoder name`() = runBlocking {
        val uri = Uri.parse(compressedWav(0x2001).toURI().toString()) // WAVE_FORMAT_DTS, not in the name table
        // What the real probe hands back: FFmpeg's DTS decoder is named "dca" (n7.1
        // libavcodec/dcadec.c); the probe names it by its profile first (Rite of the Witnessed
        // Family G2: a core-only stream is the table's "dts", LOSSY) and drops a name the table lacks.
        val kept = SourceFidelityProbe.sanitizeFfmpegCodecName(
            com.voxmachinaaudio.player.common.ffmpegTableCodecName("dca", -99),
        )
        assertEquals("dts", kept)
        val withName = MediaAnnalist(
            context = RuntimeEnvironment.getApplication(),
            sourceFidelityProbe = FixedProbe(FidelityProbeResult(sampleRateHz = 48_000, bitDepth = null, codecName = kept)),
        ).extractMetadata(uri, "t.wav", "audio/wav")
        assertEquals("dts", withName.codec)
        assertEquals(CodecClass.LOSSY, codecClassOf("audio/wav", withName.codec, null))

        val dropped = SourceFidelityProbe.sanitizeFfmpegCodecName("some_future_decoder")
        val withoutName = MediaAnnalist(
            context = RuntimeEnvironment.getApplication(),
            sourceFidelityProbe = FixedProbe(FidelityProbeResult(sampleRateHz = 48_000, bitDepth = null, codecName = dropped)),
        ).extractMetadata(uri, "t.wav", "audio/wav")
        assertEquals("a name the table lacks lands as null: the row classifies by MIME", null, withoutName.codec)
    }

    @Test
    fun `a codec-less WMA whose FFmpeg open fails keeps a null codec and its stored tags`() = runBlocking {
        dao.upsert(listOf(row(6L, "content://media/external/audio/media/6", "t.wma", "audio/x-ms-wma", codec = null, bitDepth = 16).copy(albumArtist = "AA")))
        val probe = FixedProbe(null)
        manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(1, probe.calls)
        val stored = dao.findSongById(6L)!!
        assertEquals(null, stored.codec)
        assertEquals("AA", stored.albumArtist)
        assertEquals(2_000L, stored.lastEnrichedDateModified)
    }

    @Test
    fun `C4 - a row no reader reads keeps every stored tag axis`() = runBlocking {
        dao.upsert(
            listOf(
                row(7L, "content://media/external/audio/media/7", "t.xyz", "audio/x-foo", codec = null, bitDepth = 16)
                    .copy(albumArtist = "AA", genre = "g", composer = "c", bpm = 120, isrc = "isrc", mixer = "m"),
            ),
        )
        val probe = FixedProbe(null)
        manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals("no FFmpeg open for a reader-less extension outside .wma/.mka/.webm", 0, probe.calls)
        val stored = dao.findSongById(7L)!!
        assertEquals("AA", stored.albumArtist)
        assertEquals("g", stored.genre)
        assertEquals("c", stored.composer)
        assertEquals(120, stored.bpm)
        assertEquals("isrc", stored.isrc)
        assertEquals("m", stored.mixer)
        assertEquals(null, stored.codec)
        assertEquals(2_000L, stored.lastEnrichedDateModified)
    }

    @Test
    fun `G2 F5 - an Ogg-FLAC row stores the flac codec and keeps its stored tags`() = runBlocking {
        val file = File.createTempFile("kept_witness_oggflac_", ".oga").also {
            it.writeBytes(OggFlacFixtures.oggFlac())
            tempFiles += it
        }
        dao.upsert(
            listOf(
                row(10L, file.toURI().toString(), "t.oga", "audio/ogg", codec = null, bitDepth = 24)
                    .copy(albumArtist = "AA", genre = "g"),
            ),
        )
        val candidates = dao.tagEnrichmentCandidates()
        assertEquals(listOf(10L), candidates.map { it.id })

        manager(FixedProbe(null)).enrichTagsParallel(candidates)

        val stored = dao.findSongById(10L)!!
        assertEquals("flac", stored.codec)
        assertEquals("F5: the file's album artist does not overwrite the stored one", "AA", stored.albumArtist)
        assertEquals("g", stored.genre)
        assertEquals(2_000L, stored.lastEnrichedDateModified)
    }

    /** A minimal 16-bit stereo PCM WAV: RIFF/WAVE, `fmt ` (tag 1), one second of silence. */
    private fun pcmWav(): File {
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1).putShort(2).putInt(44_100).putInt(176_400).putShort(4).putShort(16).array()
        val data = ByteArray(176_400)
        val le = { n: Int -> ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array() }
        val body = "WAVE".toByteArray(Charsets.US_ASCII) +
            "fmt ".toByteArray(Charsets.US_ASCII) + le(16) + fmt +
            "data".toByteArray(Charsets.US_ASCII) + le(data.size) + data
        return File.createTempFile("kept_witness_pcm_", ".wav").also {
            it.writeBytes("RIFF".toByteArray(Charsets.US_ASCII) + le(body.size) + body)
            tempFiles += it
        }
    }

    @Test
    fun `C2 - a mu-law row re-read as PCM ends UNCOMPRESSED`() = runBlocking {
        dao.upsert(listOf(row(8L, pcmWav().toURI().toString(), "t.wav", "audio/wav", codec = "pcm_mulaw", bitDepth = 16)))
        assertEquals(CodecClass.LOSSY, dao.allSongs().first().single().toSong().codecClass)

        manager(FixedProbe(null)).enrichTagsParallel(dao.tagEnrichmentCandidates())

        assertEquals("pcm_s16le", dao.findSongById(8L)!!.codec)
        val song = dao.allSongs().first().single().toSong()
        assertEquals(CodecClass.UNCOMPRESSED, song.codecClass)
        assertEquals(16, song.bitDepth)
        assertEquals(LossyLossless.LOSSLESS, classifyLossyLossless(song))
    }

    @Test
    fun `arbitrateMsSeed takes the reader's codec and otherwise keeps the seed's`() {
        val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication())
        val seed = row(5L, "content://media/external/audio/media/5", "t.m4a", "audio/mp4", codec = "alac", bitDepth = 16)
        val read = TrackMetadata(title = null, artist = null, album = null, durationMs = 0L, mimeType = "audio/mp4", bitDepth = null, sampleRate = null, codec = "aac")
        assertEquals("aac", annalist.arbitrateMsSeed(seed, read).codec)
        assertEquals("alac", annalist.arbitrateMsSeed(seed, read.copy(codec = null)).codec)
        assertEquals(null, annalist.arbitrateMsSeed(seed.copy(codec = null), read.copy(codec = null)).codec)
    }

    @Test
    fun `the FFmpeg codec name is what the Patient Witness stores for a WMA`() = runBlocking {
        dao.upsert(listOf(row(3L, "content://media/external/audio/media/3", "t.wma", "audio/x-ms-wma", codec = null, bitDepth = 16)))
        assertEquals(CodecClass.LOSSY, dao.allSongs().first().single().toSong().codecClass)

        manager(FixedProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, codecName = "wmalossless")))
            .enrichTagsParallel(dao.tagEnrichmentCandidates())

        assertEquals("wmalossless", dao.findSongById(3L)!!.codec)
        assertEquals(CodecClass.LOSSLESS, dao.allSongs().first().single().toSong().codecClass)
    }
}
