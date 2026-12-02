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
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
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
 * Rite of the Witnessed Family — G1, cure (B): I2 on MediaStore Tier-1 rows, through the
 * Patient Witness's existing codec-only FFmpeg read (Kept Witness ruling F2). On a real
 * in-memory Room database, a real [LibrarySyncManager.enrichTagsParallel] and a real
 * [MediaAnnalist] reading real files; the FFmpeg probe is a counting double.
 *
 * [MediaAnnalist.extractTagsOnly] opens FFmpeg once for a `.wav` whose reader named no codec or
 * `pcm_s16le` (ruling "Ask FFmpeg") and for an `.m4a`/`.mp4` whose reader named none (ruling
 * "Keep the read"). A codec of the witnessed family ([FilesystemScanPolicy.isWitnessedFamilyCodec])
 * is kept; otherwise a `.wav` keeps `pcm_s16le`, or with no reader codec FFmpeg's name as the
 * scan stores it, and an `.m4a`/`.mp4` gets null. Every other reader codec makes no FFmpeg call.
 * The last two tests run the real scan-side readers ([MediaAnnalist.extractMetadata] into
 * WavExtractor / Mp4Extractor `extract`) with a non-null probe.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WitnessedFamilyPatientWitnessTest {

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

    /**
     * Probe double: returns a result naming [codec] (null result when [codec] is null). The pass
     * fans out in parallel, so the count is atomic.
     */
    private class CountingProbe(private val codec: String?) : SourceFidelityProbe(null) {
        private val count = java.util.concurrent.atomic.AtomicInteger(0)
        val calls: Int get() = count.get()
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? {
            count.incrementAndGet()
            return codec?.let { FidelityProbeResult(sampleRateHz = 48_000, bitDepth = null, codecName = it) }
        }
    }

    private fun manager(probe: SourceFidelityProbe?): LibrarySyncManager {
        val f = File.createTempFile("witnessed_family_pw_", ".preferences_pb").also { tempFiles += it }
        return LibrarySyncManager(
            ctx = null,
            songDao = dao,
            mediaAnnalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
        )
    }

    /** A Tier-1 row as a changed MediaStore row lands: sentinel cleared, the given codec. */
    private fun row(id: Long, file: File, fileName: String, mimeType: String, codec: String?) = SongEntity(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        albumId = 1L,
        durationMs = 180_000L,
        uri = file.toURI().toString(),
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = "/music",
        fileName = fileName,
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 48_000,
        dateModified = 2_000L,
        mimeType = mimeType,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        lastEnrichedDateModified = null,
        codec = codec,
        albumArtist = "AA",
        composer = "c",
    )

    private fun temp(suffix: String, bytes: ByteArray): File =
        File.createTempFile("witnessed_family_pw_", suffix).also {
            it.writeBytes(bytes)
            tempFiles += it
        }

    // ── WAV fixtures ─────────────────────────────────────────────────────────────────────────

    private fun le4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun wav(fmt: ByteArray, dataHead: ByteArray): File {
        val data = dataHead + ByteArray(1_024)
        val body = "WAVE".toByteArray(Charsets.US_ASCII) +
            "fmt ".toByteArray(Charsets.US_ASCII) + le4(fmt.size) + fmt +
            "data".toByteArray(Charsets.US_ASCII) + le4(data.size) + data
        return temp(".wav", "RIFF".toByteArray(Charsets.US_ASCII) + le4(body.size) + body)
    }

    private fun fmt16(tag: Int, bits: Int = 16): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(tag.toShort()).putShort(2).putInt(48_000).putInt(48_000 * bits / 4)
        .putShort((bits / 4).toShort()).putShort(bits.toShort()).array()

    /** WAVE_FORMAT_EXTENSIBLE with the KSDATAFORMAT sub-format GUID for [subTag]. */
    private fun fmtExtensible(subTag: Int): ByteArray = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(0xFFFE.toShort()).putShort(2).putInt(48_000).putInt(192_000).putShort(4).putShort(16)
        .putShort(22).putShort(16).putInt(3)
        .putShort(subTag.toShort()).put(byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71))
        .array()

    /** A raw ADTS AAC header: no MP4 atoms. */
    private val adts = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte(), 0x02, 0x1F, 0xFC.toByte()) + ByteArray(256)

    private val dtsSync = byteArrayOf(0x7F, 0xFE.toByte(), 0x80.toByte(), 0x01)
    private val silence = ByteArray(4)

    private fun dtsCdWav() = wav(fmt16(0x0001), dtsSync)
    private fun extensibleDtsWav() = wav(fmtExtensible(0x0008), silence)
    private fun extensibleMp3Wav() = wav(fmtExtensible(0x0055), silence)
    private fun pcm24Wav() = wav(fmt16(0x0001, 24), silence)
    private fun floatWav() = wav(fmt16(0x0003, 32), silence)

    // ── MP4 fixtures: ftyp + moov/trak/mdia/{mdhd, minf/stbl/stsd(entry)} ─────────────────

    private fun be4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun m4a(entry: String, suffix: String = ".m4a"): File {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
            .put(ByteArray(6)).putShort(1).put(ByteArray(8)).putShort(2).putShort(16)
            .put(ByteArray(4)).putShort(48_000.toShort()).putShort(0).array()
        val stsd = byteArrayOf(0, 0, 0, 0) + be4(1) + atom(entry, ase)
        val mdhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(0, 0, 0, 0)).putInt(0).putInt(0).putInt(48_000).putInt(48_000 * 3)
            .putShort(0).putShort(0).array()
        val minf = atom("minf", atom("stbl", atom("stsd", stsd)))
        val moov = atom("moov", atom("trak", atom("mdia", atom("mdhd", mdhd) + minf)))
        val ftyp = atom("ftyp", "M4A ".toByteArray(Charsets.US_ASCII) + be4(0) + "M4A mp42isom".toByteArray(Charsets.US_ASCII))
        return temp(suffix, ftyp + moov)
    }

    private suspend fun classOf(id: Long): CodecClass =
        dao.allSongs().first().single { it.id == id }.toSong().codecClass

    /**
     * TA1 (what tested): for each FFmpeg answer `dts` and `ac3`, seeds three Tier-1 WAV rows (a
     *   16-bit PCM-tagged file with no codec, an EXTENSIBLE file with a DTS sub-format and no codec,
     *   a 16-bit PCM-tagged file already storing `pcm_s16le`), runs the real Patient Witness pass;
     *   asserts each stores the answer, classifies LOSSY, made one FFmpeg call, and that the tag
     *   axes are written as at base (the reader's albumArtist wholesale, composer by cascade).
     * TA2 (user-observable): a DTS-CD or AC-3 WAV (or an S/PDIF-wrapped one) that FFmpeg plays as
     *   DTS/AC-3 files under Lossy as "DTS"/"AC-3" after the background pass, including one the
     *   library had shown as 16-bit PCM under Lossless.
     * TA3 (semantics): I2 on Tier-1; ruling "Ask FFmpeg"; tags unchanged.
     */
    @Test
    fun `a WAV FFmpeg names a family codec stores that codec`() = runBlocking {
        for (answer in listOf("dts", "ac3")) {
            db.clearAllTables()
            dao.upsert(
                listOf(
                    row(1L, dtsCdWav(), "a.wav", "audio/wav", codec = null),
                    row(2L, extensibleDtsWav(), "b.wav", "audio/wav", codec = null),
                    row(3L, dtsCdWav(), "c.wav", "audio/wav", codec = "pcm_s16le"),
                ),
            )
            assertEquals(CodecClass.UNCOMPRESSED, classOf(3L))
            val probe = CountingProbe(answer)

            manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())

            assertEquals(3, probe.calls)
            for (id in 1L..3L) {
                val stored = dao.findSongById(id)!!
                assertEquals("$answer row $id", answer, stored.codec)
                assertEquals("$answer row $id", CodecClass.LOSSY, classOf(id))
                assertNull("row $id: the reader's albumArtist, wholesale, as at base", stored.albumArtist)
                assertEquals("row $id: composer by cascade, as at base", "c", stored.composer)
                assertEquals(2_000L, stored.lastEnrichedDateModified)
            }
        }
    }

    /**
     * TA1 (what tested): a 16-bit PCM WAV row with no codec and one storing `pcm_s16le`, the pass
     *   run with a probe answering `pcm_s16le`; then an EXTENSIBLE WAV with an MP3 sub-format (the
     *   reader names no codec) with a probe answering `mp3`; asserts the first two store
     *   `pcm_s16le`, one call each, and the third stores `mp3`, the same codec the real scan-side
     *   read ([MediaAnnalist.extractMetadata]) stores with that probe.
     * TA2 (user-observable): an ordinary 16-bit WAV stays "16-bit" PCM under Lossless; a WAV with a
     *   compressed EXTENSIBLE sub-format is filed the same way by the scan and the background pass.
     * TA3 (semantics): ruling "Ask FFmpeg": a non-family answer leaves `pcm_s16le` standing; with
     *   no reader codec the pass keeps FFmpeg's name as the scan's probe branch stores it.
     */
    @Test
    fun `a WAV FFmpeg names otherwise keeps the reader's or the scan's codec`() = runBlocking {
        dao.upsert(
            listOf(
                row(16L, dtsCdWav(), "n.wav", "audio/wav", codec = null),
                row(17L, dtsCdWav(), "o.wav", "audio/wav", codec = "pcm_s16le"),
            ),
        )
        val pcm = CountingProbe("pcm_s16le")
        manager(pcm).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(2, pcm.calls)
        assertEquals("pcm_s16le", dao.findSongById(16L)!!.codec)
        assertEquals("pcm_s16le", dao.findSongById(17L)!!.codec)
        assertEquals(CodecClass.UNCOMPRESSED, classOf(16L))

        val file = extensibleMp3Wav()
        dao.upsert(listOf(row(18L, file, "p.wav", "audio/wav", codec = null)))
        val mp3 = CountingProbe("mp3")
        manager(mp3).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(1, mp3.calls)
        val scan = scanRead(file, "p.wav", "audio/wav", CountingProbe("mp3"))
        assertEquals("mp3", scan.codec)
        assertEquals(scan.codec, dao.findSongById(18L)!!.codec)
    }

    /**
     * TA1 (what tested): seeds `.m4a` and `.mp4` rows whose entry the reader does not name
     *   (`dtsc`), runs the pass with a probe naming `dts`; then a fresh Opus `.m4a` row with one
     *   naming `opus`; asserts `dts` is stored in the first two and a null codec in the last, one
     *   FFmpeg call per row.
     * TA2 (user-observable): a DTS `.m4a` MediaStore indexed files as "DTS" under Lossy after the
     *   background pass; an Opus `.m4a` stays exactly as at base.
     * TA3 (semantics): I2 on Tier-1 for MP4 (cure B); I3 for non-family codecs (cure A's rule).
     */
    @Test
    fun `an unmapped MP4 entry keeps a family codec only`() = runBlocking {
        dao.upsert(
            listOf(
                row(4L, m4a("dtsc"), "d.m4a", "audio/mp4", codec = null),
                row(14L, m4a("dtsc", ".mp4"), "d.mp4", "video/mp4", codec = null),
            ),
        )
        val dts = CountingProbe("dts")
        manager(dts).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(2, dts.calls)
        assertEquals("dts", dao.findSongById(4L)!!.codec)
        assertEquals("dts", dao.findSongById(14L)!!.codec)

        dao.upsert(listOf(row(5L, m4a("Opus"), "e.m4a", "audio/mp4", codec = null)))
        val opus = CountingProbe("opus")
        manager(opus).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(1, opus.calls)
        assertNull("a non-family FFmpeg codec is not kept: base", dao.findSongById(5L)!!.codec)

    }

    /**
     * TA1 (what tested): reads `MediaAnnalist.kt` and asserts the dispatcher's WAV and MP4 arms
     *   are exactly `"wav"` and `"m4a", "mp4", "aac"`; asserts [MediaAnnalist.wouldAskFfmpeg] with no reader codec
     *   holds for `wav`, `m4a`, `mp4` (any case) and for no other extension, `aac` included.
     * TA2 (user-observable): none directly; a reader added under another extension cannot silently
     *   fall outside (or inside) the family read and the serial library load.
     * TA3 (semantics): the rule's extensions are the dispatcher's WAV and MP4 arms less `aac` (a raw
     *   ADTS stream never holds this family).
     */
    @Test
    fun `the family read's extensions are the dispatcher's WAV and MP4 arms`() {
        val src = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
            .resolve("java/com/voxmachinaaudio/player/data/MediaAnnalist.kt").readText()
        val arms = Regex("""^\s*(".*?)\s*->\s*(\w+)Extractor\.extract\(""", RegexOption.MULTILINE)
            .findAll(src).associate { it.groupValues[2] to it.groupValues[1] }
        assertEquals("\"wav\"", arms["Wav"])
        assertEquals("\"m4a\", \"mp4\", \"aac\"", arms["Mp4"])
        for (ext in listOf("wav", "m4a", "mp4", "WAV", "M4A")) {
            assertTrue(ext, MediaAnnalist.wouldAskFfmpeg("t.$ext", null))
        }
        for (ext in listOf("aac", "flac", "aif", "aiff", "ogg", "oga", "opus", "mp3", "wv", "dsf", "dff", "wma", "mka", "webm", "ac3", "dts")) {
            assertFalse(ext, MediaAnnalist.wouldAskFfmpeg("t.$ext", null))
        }
    }

    /**
     * TA1 (what tested): seeds a 24-bit PCM WAV, a 32-bit float WAV, an AAC (`mp4a`), an ALAC and
     *   an `ac-3` `.m4a`, and a raw ADTS `.aac`, all with no codec, runs the pass with a probe that
     *   would name `dts`; asserts zero FFmpeg calls and that each stores its reader's name
     *   (`pcm_s24le`, `pcm_f32le`, `aac`, `alac`, `ac3`; null for the raw `.aac`, as at base).
     * TA2 (user-observable): the background pass costs no extra FFmpeg open on 24-bit or float
     *   WAVs, ordinary MP4s or raw AAC files.
     * TA3 (semantics): the read fires only for a `.wav` naming none or `pcm_s16le` and an
     *   `.m4a`/`.mp4` naming none.
     */
    @Test
    fun `readers that name a codec make no FFmpeg call`() = runBlocking {
        dao.upsert(
            listOf(
                row(6L, pcm24Wav(), "f.wav", "audio/wav", codec = null),
                row(13L, floatWav(), "q.wav", "audio/wav", codec = null),
                row(7L, m4a("mp4a"), "g.m4a", "audio/mp4", codec = null),
                row(8L, m4a("alac"), "h.m4a", "audio/mp4", codec = null),
                row(9L, m4a("ac-3"), "i.m4a", "audio/mp4", codec = null),
                row(15L, temp(".aac", adts), "m.aac", "audio/aac", codec = null),
            ),
        )
        val probe = CountingProbe("dts")

        manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())

        assertEquals(0, probe.calls)
        assertEquals("pcm_s24le", dao.findSongById(6L)!!.codec)
        assertEquals("pcm_f32le", dao.findSongById(13L)!!.codec)
        assertEquals("aac", dao.findSongById(7L)!!.codec)
        assertEquals("alac", dao.findSongById(8L)!!.codec)
        assertEquals("ac3", dao.findSongById(9L)!!.codec)
        assertNull(dao.findSongById(15L)!!.codec)
    }

    /**
     * TA1 (what tested): seeds a DTS-CD WAV row storing `pcm_s16le` and an unmapped-entry MP4 row
     *   storing `dts`; runs the pass with a probe that fails (null result), then (rows reset) with
     *   no probe at all; asserts both stored codecs are unchanged each time.
     * TA2 (user-observable): a failed FFmpeg open never changes how a track is filed.
     * TA3 (semantics): the Kept Witness cascade (`result.codec ?: candidate.codec`) over cure B.
     */
    @Test
    fun `a failed or absent probe leaves the stored codec as it was`() = runBlocking {
        val wavRow = row(10L, dtsCdWav(), "j.wav", "audio/wav", codec = "pcm_s16le")
        val mp4Row = row(11L, m4a("dtsc"), "k.m4a", "audio/mp4", codec = "dts")
        dao.upsert(listOf(wavRow, mp4Row))
        val failed = CountingProbe(null)
        manager(failed).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(2, failed.calls)
        assertEquals("pcm_s16le", dao.findSongById(10L)!!.codec)
        assertEquals("dts", dao.findSongById(11L)!!.codec)

        dao.upsert(listOf(wavRow, mp4Row))
        manager(null).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals("pcm_s16le", dao.findSongById(10L)!!.codec)
        assertEquals("dts", dao.findSongById(11L)!!.codec)
    }

    /**
     * TA1 (what tested): seeds `.wma`, `.mka` and `.webm` rows with no codec, runs the pass with
     *   a probe naming a non-family codec (`wmalossless`, `vorbis`, `opus`); asserts one call per
     *   row and that each stores the FFmpeg name unfiltered, every stored tag axis kept.
     * TA2 (user-observable): WMA, Matroska and WebM tracks are filed as before this gate.
     * TA3 (semantics): Kept Witness ruling F2 unchanged; the family filter applies only to WAV and
     *   MP4 readers.
     */
    @Test
    fun `the F2 read for wma, mka and webm is unchanged`() = runBlocking {
        for ((ext, codec) in listOf("wma" to "wmalossless", "mka" to "vorbis", "webm" to "opus")) {
            db.clearAllTables()
            dao.upsert(listOf(row(12L, temp(".$ext", ByteArray(64)), "l.$ext", "audio/x-$ext", codec = null)))
            val probe = CountingProbe(codec)
            manager(probe).enrichTagsParallel(dao.tagEnrichmentCandidates())
            assertEquals(ext, 1, probe.calls)
            val stored = dao.findSongById(12L)!!
            assertEquals(ext, codec, stored.codec)
            assertEquals("$ext: no reader ran, stored tags kept", "AA", stored.albumArtist)
        }
    }

    private fun scanRead(file: File, name: String, mime: String, probe: CountingProbe): TrackMetadata =
        runBlocking {
            MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe)
                .extractMetadata(Uri.parse(file.toURI().toString()), name, mime)
        }

    /**
     * TA1 (what tested): the real scan-side WAV read ([MediaAnnalist.extractMetadata] into
     *   `WavExtractor.extract`) with a non-null probe naming `dts`: an EXTENSIBLE WAV with a DTS
     *   sub-format stores `dts` and no depth, the probe consulted; a 16-bit PCM-tagged WAV whose
     *   data begins with a DTS sync word stores `pcm_s16le` and depth 16, the probe not consulted.
     * TA2 (user-observable): the folder scan files a DTS-EXTENSIBLE WAV as DTS and reads every PCM
     *   WAV exactly as before this rite (the background pass asks FFmpeg about it).
     * TA3 (semantics): §3.2.2 (a) on the real reader; the deleted 4-byte check leaves PCM at base.
     */
    @Test
    fun `the real WAV scan read with a probe`() {
        val extensible = CountingProbe("dts")
        val ext = scanRead(extensibleDtsWav(), "b.wav", "audio/wav", extensible)
        assertEquals("dts", ext.codec)
        assertNull(ext.bitDepth)
        assertTrue(extensible.calls >= 1)

        val pcmProbe = CountingProbe("dts")
        val pcm = scanRead(dtsCdWav(), "a.wav", "audio/wav", pcmProbe)
        assertEquals("pcm_s16le", pcm.codec)
        assertEquals(16, pcm.bitDepth)
        assertEquals(0, pcmProbe.calls)
    }

    /**
     * TA1 (what tested): the real scan-side MP4 read ([MediaAnnalist.extractMetadata] into
     *   `Mp4Extractor.extract`) with a non-null probe: a `dtsc` entry with a probe naming `dts`
     *   stores `dts`; an `Opus` entry with one naming `opus` stores null (base); an `ac-3` entry
     *   stores `ac3`; an `mp4a` entry stores `aac` with the probe not consulted.
     * TA2 (user-observable): a DTS `.m4a` found by the folder scan files as DTS; an Opus `.m4a` is
     *   filed as before this rite.
     * TA3 (semantics): cure A on the real reader (`codecName` keeps only a family probe codec).
     */
    @Test
    fun `the real MP4 scan read with a probe`() {
        assertEquals("dts", scanRead(m4a("dtsc"), "d.m4a", "audio/mp4", CountingProbe("dts")).codec)
        assertNull(scanRead(m4a("Opus"), "e.m4a", "audio/mp4", CountingProbe("opus")).codec)
        assertEquals("ac3", scanRead(m4a("ac-3"), "i.m4a", "audio/mp4", CountingProbe("ac3")).codec)
        val aacProbe = CountingProbe("dts")
        assertEquals("aac", scanRead(m4a("mp4a"), "g.m4a", "audio/mp4", aacProbe).codec)
        assertEquals(0, aacProbe.calls)
    }

    // ── Every ingest path converges (folder walk leaves the row to the pass; Tier 3 asks) ─────

    private fun annalist(probe: SourceFidelityProbe?) =
        MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe)

    private fun walk(annalist: MediaAnnalist, file: File, name: String, mime: String): SongEntity = runBlocking {
        annalist.buildEntity(
            ScanItem(
                documentUri = Uri.fromFile(file), displayName = name, size = file.length(), mimeType = mime,
                lastModified = 1_000L, parentDocId = "primary:Music", treeAuthority = "vm.test.docs",
            ),
            existingDateAdded = 1L,
        )!!
    }

    /** A minimal FLAC file: the marker and one STREAMINFO block (44.1 kHz, 2 ch, 16-bit). */
    private fun flac(): File {
        val info = ByteBuffer.allocate(34).order(ByteOrder.BIG_ENDIAN)
            .putShort(4096).putShort(4096).put(ByteArray(6))
            .putLong((44_100L shl 44) or (1L shl 41) or (15L shl 36) or 44_100L)
            .put(ByteArray(16)).array()
        return temp(".flac", "fLaC".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x80.toByte(), 0, 0, 34) + info)
    }

    /**
     * TA1 (what tested): a 16-bit PCM-tagged WAV through the real folder walk
     *   ([MediaAnnalist.buildEntity]): asserts it stores `pcm_s16le`, makes no FFmpeg call at scan
     *   and is left unstamped; upserted, it is a Patient Witness candidate; the pass with FFmpeg
     *   answering `dts` stores `dts`, stamps it, and it is no candidate after. A second row whose
     *   answer is `pcm_s16le` keeps `pcm_s16le`, is stamped and is not asked again.
     * TA2 (user-observable): a DTS-CD found by the folder scan is filed under Lossy as "DTS" after
     *   the background pass, as playback names it; an ordinary 16-bit WAV stays 16-bit PCM.
     * TA3 (semantics): ruling "Ask FFmpeg" on the folder walk; [MediaAnnalist.wouldAskFfmpeg] read
     *   by the stamp; the pass stamps every row it reads.
     */
    @Test
    fun `a folder-walk 16-bit WAV is left to the pass, which asks once and stamps`() = runBlocking {
        val scanProbe = CountingProbe("dts")
        val dtsRow = walk(annalist(scanProbe), dtsCdWav(), "a.wav", "audio/wav")
        val pcmRow = walk(annalist(scanProbe), dtsCdWav(), "b.wav", "audio/wav")
        assertEquals(0, scanProbe.calls)
        assertEquals("pcm_s16le", dtsRow.codec)
        assertNull(dtsRow.lastEnrichedDateModified)
        assertNull(pcmRow.lastEnrichedDateModified)
        dao.upsert(listOf(dtsRow))
        assertEquals(listOf(dtsRow.id), dao.tagEnrichmentCandidates().map { it.id })

        manager(CountingProbe("dts")).enrichTagsParallel(dao.tagEnrichmentCandidates())

        val stored = dao.findSongById(dtsRow.id)!!
        assertEquals("dts", stored.codec)
        assertEquals(CodecClass.LOSSY, classOf(dtsRow.id))
        assertEquals(stored.dateModified, stored.lastEnrichedDateModified)
        assertTrue(dao.tagEnrichmentCandidates().isEmpty())

        dao.upsert(listOf(pcmRow))
        val pcm = CountingProbe("pcm_s16le")
        manager(pcm).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals(1, pcm.calls)
        val pcmStored = dao.findSongById(pcmRow.id)!!
        assertEquals("pcm_s16le", pcmStored.codec)
        assertEquals(pcmStored.dateModified, pcmStored.lastEnrichedDateModified)
        assertTrue("not asked again until the file changes", dao.tagEnrichmentCandidates().isEmpty())
    }

    /**
     * TA1 (what tested): a 24-bit PCM WAV and a FLAC through the real folder walk; asserts each is
     *   stamped with the scan's `lastModified` exactly as at base, with no FFmpeg call.
     * TA2 (user-observable): no extra background read for 24-bit WAVs or FLACs.
     * TA3 (semantics): the stamp rule changes only for rows [MediaAnnalist.wouldAskFfmpeg] names.
     */
    @Test
    fun `folder-walk rows the library does not ask about are stamped as at base`() {
        val probe = CountingProbe("dts")
        val wav24 = walk(annalist(probe), pcm24Wav(), "c.wav", "audio/wav")
        val flacRow = walk(annalist(probe), flac(), "d.flac", "audio/flac")
        assertEquals("pcm_s24le", wav24.codec)
        assertEquals(1_000L, wav24.lastEnrichedDateModified)
        assertEquals(1_000L, flacRow.lastEnrichedDateModified)
        assertEquals(0, probe.calls)
    }

    /**
     * TA1 (what tested): a Tier-3 seed ([MediaAnnalist.buildFromMediaStoreSeed]) of a 16-bit
     *   PCM-tagged WAV whose MediaStore row carries album artist and genre the file lacks, with
     *   FFmpeg answering `dts`; asserts the row stores `dts` (one FFmpeg call), keeps the seed
     *   cascade's album artist and genre and the reader's depth, and is stamped with its
     *   `dateModified`. With an answer of `pcm_s16le` it stores `pcm_s16le`. A 24-bit WAV seed makes
     *   no FFmpeg call. (The fixture's `file://` URI takes the seed's file branch; the ask follows
     *   both branches.)
     * TA2 (user-observable): a DTS-CD MediaStore indexes on an older phone files as "DTS" at scan,
     *   with its album artist and genre unchanged.
     * TA3 (semantics): ruling "Ask FFmpeg" on Tier 3: the stamp and both write rules unchanged,
     *   only the codec; the shared [MediaAnnalist.resolveFfmpegCodec].
     */
    @Test
    fun `a Tier-3 seed WAV asks at scan and keeps its seed tags`() = runBlocking {
        val seed = row(20L, dtsCdWav(), "s.wav", "audio/wav", codec = null)
            .copy(albumArtist = "MS AA", genre = "MS G", lastEnrichedDateModified = null)
        val probe = CountingProbe("dts")
        val built = annalist(probe).buildFromMediaStoreSeed(seed)
        assertEquals(1, probe.calls)
        assertEquals("dts", built.codec)
        assertEquals("MS AA", built.albumArtist)
        assertEquals("MS G", built.genre)
        assertEquals("c", built.composer)
        assertEquals(16, built.bitDepth)
        assertEquals(seed.dateModified, built.lastEnrichedDateModified)

        assertEquals("pcm_s16le", annalist(CountingProbe("pcm_s16le")).buildFromMediaStoreSeed(seed).codec)
        val none = CountingProbe("dts")
        val wav24 = annalist(none).buildFromMediaStoreSeed(row(21L, pcm24Wav(), "t.wav", "audio/wav", codec = null))
        assertEquals("pcm_s24le", wav24.codec)
        assertEquals(0, none.calls)
    }

    /**
     * TA1 (what tested): [MediaAnnalist.wouldAskFfmpeg]'s table, and
     *   [MediaAnnalist.resolveFfmpegCodec] for each case with a counting probe (calls and stored
     *   codec); then reads `MediaAnnalist.kt` and asserts the folder-walk stamp, the Tier-3 seed and
     *   the pass each read the shared rule (the stamp and the seed call `wouldAskFfmpeg`, the pass
     *   and the seed call `resolveFfmpegCodec`).
     * TA2 (user-observable): none directly; the scan, the seed and the pass cannot drift apart on
     *   which file the library asks about or what it stores.
     * TA3 (semantics): one rule, one resolution (rulings "Ask FFmpeg", "Keep the read").
     */
    @Test
    fun `the shared ask rule and resolution are one`() = runBlocking {
        val ask = mapOf(
            ("a.wav" to null) to true, ("a.wav" to "pcm_s16le") to true, ("A.WAV" to "pcm_s16le") to true,
            ("a.wav" to "pcm_s24le") to false, ("a.wav" to "pcm_f32le") to false, ("a.wav" to "dts") to false,
            ("a.m4a" to null) to true, ("a.mp4" to null) to true, ("a.m4a" to "aac") to false,
            ("a.aac" to null) to false, ("a.flac" to null) to false, ("a.wma" to null) to false,
        )
        for ((k, v) in ask) assertEquals("$k", v, MediaAnnalist.wouldAskFfmpeg(k.first, k.second))

        val uri = Uri.parse(dtsCdWav().toURI().toString())
        suspend fun resolve(name: String, reader: String?, answer: String?): Pair<String?, Int> {
            val probe = CountingProbe(answer)
            return annalist(probe).resolveFfmpegCodec(uri, name, "audio/x", reader) to probe.calls
        }
        assertEquals("dts" to 1, resolve("a.wav", "pcm_s16le", "dts"))
        assertEquals("ac3" to 1, resolve("a.wav", null, "ac3"))
        assertEquals("pcm_s16le" to 1, resolve("a.wav", "pcm_s16le", "pcm_s16le"))
        assertEquals("pcm_s16le" to 1, resolve("a.wav", "pcm_s16le", null))
        assertEquals("mp3" to 1, resolve("a.wav", null, "mp3"))
        assertEquals(null to 1, resolve("a.wav", null, null))
        assertEquals("pcm_s24le" to 0, resolve("a.wav", "pcm_s24le", "dts"))
        assertEquals("dts" to 1, resolve("a.m4a", null, "dts"))
        assertEquals(null to 1, resolve("a.mp4", null, "opus"))
        assertEquals("aac" to 0, resolve("a.m4a", "aac", "dts"))
        assertEquals(null to 0, resolve("a.flac", null, "dts"))

        val src = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
            .resolve("java/com/voxmachinaaudio/player/data/MediaAnnalist.kt").readText()
        assertTrue(src.contains("!readFailed && wouldAskFfmpeg(scanItem.displayName, meta.codec)"))
        assertTrue(src.contains("if (wouldAskFfmpeg(entity.fileName, meta.codec))"))
        assertTrue(src.contains("resolveFfmpegCodec(Uri.parse(entity.uri), entity.fileName, mimeType, meta.codec)"))
        assertTrue(src.contains("val codec = resolveFfmpegCodec(uri, displayName, mimeType, metadata.codec)"))
    }
}
