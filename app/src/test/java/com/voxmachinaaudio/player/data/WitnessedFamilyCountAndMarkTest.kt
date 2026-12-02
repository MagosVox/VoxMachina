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
import com.voxmachinaaudio.player.common.classifyMime
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.scan.ScanItem
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Witnessed Family G3: the raw TrueHD/MLP count at scan (§3.4.2, I8), with its closing cure's raw DTS-HD
 * (`dts`, `dts_hd_ma`), the class of the two new MIMEs, and
 * the parked loudness mark cleared at the first store of `truehd`/`mlp` (§3.5, "Clear the mark once").
 *
 * DECLARED SEAMS: the Robolectric sdk-33 runner; a real in-memory Room database with its real loudness failure DAO; a
 * real [MediaAnnalist] and a real [LibrarySyncManager.enrichTagsParallel]; the FFmpeg probe and the native count are
 * doubles (the count's own figures are proven natively by `G3CutStreamCount`, `G3TruncatedRawStreamCount`, the forged
 * vectors and the `DtsHdCount*` and `DtsHdInMatroskaIsNotCounted` tests). I8's "nowhere
 * else" is a source read of the main tree.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WitnessedFamilyCountAndMarkTest {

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

    /** Probe double: [result] for every open; [count] for every count, which it tallies. */
    private class CountingProbe(
        private val result: FidelityProbeResult?,
        private val count: Long?,
    ) : SourceFidelityProbe(null) {
        private val counts = AtomicInteger(0)
        val countCalls: Int get() = counts.get()
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = result
        override suspend fun countRawStreamSamples(uri: Uri): Long? {
            counts.incrementAndGet()
            return count
        }
    }

    private fun temp(suffix: String): File =
        File.createTempFile("witnessed_family_g3_", suffix).also {
            it.writeBytes(ByteArray(64))
            tempFiles += it
        }

    private fun result(codec: String, durationMs: Long) = FidelityProbeResult(
        sampleRateHz = 48_000, bitDepth = 24, durationMs = durationMs, codecName = codec,
    )

    /**
     * TA1 (what tested): [MediaAnnalist.countsStreamLength] over codec × stated length × rate: true only for
     *   `truehd`, `mlp`, `dts` and `dts_hd_ma` (the codec table's names) with no stated length (the native open
     *   reports none for a bit-rate estimate; FFmpeg estimates none for a raw DTS-HD) and a rate to divide by; false
     *   for each of the four with a stated length or no rate, for FFmpeg's raw decoder name `dca`, and for every
     *   other codec.
     * TA2 (user-observable): only a raw TrueHD, MLP or DTS file that states no length is counted; every other file's
     *   length is as before.
     * TA3 (semantics): I8 gate, as the closing cure (DTS-HD count) widened it.
     */
    @Test
    fun `only a TrueHD, MLP or DTS stream with no length and a rate is counted`() {
        for (counted in listOf("truehd", "mlp", "dts", "dts_hd_ma")) {
            assertTrue(counted, MediaAnnalist.countsStreamLength(result(counted, 0L)))
            assertFalse("$counted: a stated length", MediaAnnalist.countsStreamLength(result(counted, 9_000L)))
            assertFalse("$counted: no rate", MediaAnnalist.countsStreamLength(result(counted, 0L).copy(sampleRateHz = 0)))
        }
        for (other in listOf("ac3", "eac3", "dca", "aac", "mp3float", "flac", "pcm_s24le")) {
            assertFalse(other, MediaAnnalist.countsStreamLength(result(other, 0L)))
        }
        assertFalse("no codec", MediaAnnalist.countsStreamLength(result("truehd", 0L).copy(codecName = null)))
    }

    /**
     * TA1 (what tested): the real scan read ([MediaAnnalist.extractMetadata]) of a `.thd`/`.mlp`/`.mka`/`.ac3` file
     *   (and a raw `.dts` named `dts_hd_ma` or `dts`) with a probe double: a raw stream with no length stores the
     *   count over the rate (480,000 at 48 kHz = 10,000 ms); a failed count stores no length (0); a stated container
     *   length, a stated DTS length and an AC-3 length are stored as before with no count.
     * TA2 (user-observable): a raw TrueHD, MLP or DTS-HD file shows its true length in the library; nothing else
     *   changes.
     * TA3 (semantics): I8, §3.4.2 ("a read error is a failure, never a partial figure").
     */
    @Test
    fun `the scan read stores the count for a raw stream and nothing else changes`() = runBlocking {
        data class Case(val file: String, val r: FidelityProbeResult, val count: Long?, val wantMs: Long, val wantCalls: Int)
        val cases = listOf(
            Case(".thd", result("truehd", 0L), 480_000L, 10_000L, 1),
            Case(".mlp", result("mlp", 0L), 480_000L, 10_000L, 1),
            Case(".mlp", result("mlp", 0L), null, 0L, 1),
            Case(".dts", result("dts_hd_ma", 0L), 480_000L, 10_000L, 1),
            Case(".dts", result("dts", 0L), 480_000L, 10_000L, 1),
            Case(".dts", result("dts_hd_ma", 0L), null, 0L, 1),
            Case(".dts", result("dts", 9_000L), 480_000L, 9_000L, 0),
            Case(".mka", result("truehd", 9_000L), 480_000L, 9_000L, 0),
            Case(".ac3", result("ac3", 9_000L), 480_000L, 9_000L, 0),
        )
        for (c in cases) {
            val probe = CountingProbe(c.r, c.count)
            val annalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe)
            val file = temp(c.file)
            val meta = annalist.extractMetadata(Uri.fromFile(file), file.name, "audio/x")
            assertEquals("${c.r.codecName} ${c.file}", c.wantMs, meta.durationMs)
            assertEquals("${c.r.codecName} ${c.file} count calls", c.wantCalls, probe.countCalls)
            assertEquals(c.r.codecName, meta.codec)
        }
    }

    private val main = File(System.getProperty("user.dir")!!).let { dir ->
        listOf(File(dir, "src/main"), File(dir, "app/src/main")).first { it.isDirectory }
    }

    /**
     * TA1 (what tested): across every Kotlin file of the main tree, `countRawStreamSamples(` is called in
     *   MediaAnnalist's `extractViaFfmpegUri` alone (besides its own definition in SourceFidelityProbe and the bridge's).
     * TA2 (user-observable): the count's file read runs at scan only, never at playback.
     * TA3 (semantics): I8 ("called from `extractViaFfmpegUri` alone").
     */
    @Test
    fun `the count is called from extractViaFfmpegUri alone`() {
        val calls = main.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                if ("countRawStreamSamples(" in line && "fun countRawStreamSamples(" !in line) f.name to i else null
            }
        }.toList()
        val annalist = File(main, "java/com/voxmachinaaudio/player/data/MediaAnnalist.kt").readLines()
        val outside = calls.filterNot { (name, line) ->
            when (name) {
                // SourceFidelityProbe's body hands its fd to the bridge: the one native call.
                "SourceFidelityProbe.kt" -> true
                "FfmpegNativeBridge.kt" -> true
                "MediaAnnalist.kt" -> {
                    val fn = annalist.subList(0, line + 1).last { it.contains("fun ") && !it.trimStart().startsWith("*") }
                    "fun extractViaFfmpegUri(" in fn
                }
                else -> false
            }
        }
        assertTrue("calls outside extractViaFfmpegUri: $outside", outside.isEmpty())
        assertEquals("one call in MediaAnnalist", 1, calls.count { it.first == "MediaAnnalist.kt" })
        val probeCalls = File(main, "java/com/voxmachinaaudio/player/data/SourceFidelityProbe.kt").readText()
        assertEquals("the probe's one call is the bridge's", 1, Regex("""FfmpegNativeBridge\.countRawStreamSamples\(""").findAll(probeCalls).count())
    }

    /**
     * TA1 (what tested): both class tables put `audio/true-hd` and `audio/x-mlp` under LOSSLESS.
     * TA2 (user-observable): a raw .thd/.mlp files under Lossless before its codec is stored.
     * TA3 (semantics): the door (G3 item 1), every map arm.
     */
    @Test
    fun `the two new MIMEs classify lossless on both lanes`() {
        for (mime in listOf("audio/true-hd", "audio/x-mlp")) {
            assertEquals(mime, CodecClass.LOSSLESS, classifyMime(mime, isDsd = false))
            assertEquals(mime, HereticalCodecClass.LOSSLESS, HereticalCodecOracle.classifyMime(mime, isDsd = false))
        }
    }

    private fun row(id: Long, file: File, codec: String?) = SongEntity(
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
        fileName = file.name,
        dateAdded = 0L,
        bitDepth = 24,
        sampleRate = 48_000,
        dateModified = 2_000L,
        mimeType = "audio/true-hd",
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        lastEnrichedDateModified = null,
        codec = codec,
    )

    private fun parked(id: Long) = LoudnessScanFailureEntity(songId = id, failCount = 3, lastFailedAtMs = 1L, parked = true)

    private fun manager(probe: SourceFidelityProbe): LibrarySyncManager {
        val f = File.createTempFile("witnessed_family_g3_", ".preferences_pb").also { tempFiles += it }
        return LibrarySyncManager(
            ctx = null,
            songDao = dao,
            mediaAnnalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = probe),
            upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
            loudnessScanFailureDaoOverride = db.loudnessScanFailureDao(),
        )
    }

    /**
     * TA1 (what tested): for each answer `truehd` and `mlp`, three parked rows run through the real background pass
     *   with a probe naming that codec: a `.thd` row with no codec (the 2.4 upgrade: MIGRATION_41_42 stores none), a
     *   `.thd` row already storing the answer, a `.thd` row storing `ac3`. The first and third lose their failure row
     *   and store the answer; the second keeps it (once per row). A fourth, an `.ac3` row the probe names `ac3`
     *   (separate pass), keeps its row. No failure row is flipped: the cleared rows are gone, not unparked.
     * TA2 (user-observable): a TrueHD or MLP track the loudness scan had set aside as unreadable is measured again
     *   after the update, once.
     * TA3 (semantics): §3.5 "Clear the mark once", at the write where the pass first stores the codec.
     */
    @Test
    fun `the pass clears the parked mark at the first store of truehd or mlp only`() = runBlocking {
        val failures = db.loudnessScanFailureDao()
        for (answer in listOf("truehd", "mlp")) {
            db.clearAllTables()
            dao.upsert(listOf(row(1L, temp(".thd"), null), row(2L, temp(".thd"), answer), row(3L, temp(".thd"), "ac3")))
            for (id in 1L..3L) failures.upsert(parked(id))

            manager(CountingProbe(result(answer, 0L), null)).enrichTagsParallel(dao.tagEnrichmentCandidates())

            assertEquals(answer, dao.findSongById(1L)!!.codec)
            assertNull("$answer: first store clears", failures.findBySongId(1L))
            assertEquals(answer, dao.findSongById(2L)!!.codec)
            assertEquals("$answer: already stored, kept", parked(2L), failures.findBySongId(2L))
            assertEquals(answer, dao.findSongById(3L)!!.codec)
            assertNull("$answer: ac3 to $answer is a first store", failures.findBySongId(3L))
        }
        db.clearAllTables()
        dao.upsert(listOf(row(4L, temp(".ac3"), null)))
        failures.upsert(parked(4L))
        manager(CountingProbe(result("ac3", 0L), null)).enrichTagsParallel(dao.tagEnrichmentCandidates())
        assertEquals("ac3", dao.findSongById(4L)!!.codec)
        assertNotNull("another codec keeps its mark", failures.findBySongId(4L))
    }

    /**
     * TA1 (what tested): [LibrarySyncManager.firstStoresReleasedLoudnessCodec] over previous × stored; and in the
     *   production source, the one rule is applied at the SAF batch (the Force Rescan write) right before its upsert,
     *   and nowhere else besides the background pass and the write-back re-read (both tested behaviourally). The SAF
     *   batch stays a source pin: `syncFilesystem` builds its `SafFilesystemScanner(ctx)` inline, so no existing fake
     *   reaches that write.
     * TA2 (user-observable): a TrueHD/MLP file whose codec is first stored by a Force Rescan is measured again rather
     *   than staying set aside; nothing else is re-admitted.
     * TA3 (semantics): §3.5 "Clear the mark once", one rule.
     */
    @Test
    fun `the one first-store rule sits at the Force Rescan write`() {
        assertTrue(LibrarySyncManager.firstStoresReleasedLoudnessCodec(null, "truehd"))
        assertTrue(LibrarySyncManager.firstStoresReleasedLoudnessCodec("ac3", "mlp"))
        assertFalse(LibrarySyncManager.firstStoresReleasedLoudnessCodec("truehd", "truehd"))
        assertFalse(LibrarySyncManager.firstStoresReleasedLoudnessCodec("mlp", "truehd"))
        assertFalse(LibrarySyncManager.firstStoresReleasedLoudnessCodec(null, "ac3"))
        assertFalse(LibrarySyncManager.firstStoresReleasedLoudnessCodec(null, null))
        val lsm = File(main, "java/com/voxmachinaaudio/player/data/LibrarySyncManager.kt").readText()
        val safSite = Regex(
            """readmitChangedSongs\(\s*toUpsert\.filter \{\s*it\.codec in RELEASED_LOUDNESS_CODECS &&\s*""" +
                """firstStoresReleasedLoudnessCodec\(songDao\.findSongById\(it\.id\)\?\.codec, it\.codec\)\s*""" +
                """\}\.map \{ it\.id \},\s*\)\s*songDao\.upsert\(toUpsert\)""",
        )
        assertEquals("SAF: one clear, right before its upsert", 1, safSite.findAll(lsm).count())
        // The pass, the SAF batch and the re-read: three uses of the rule in the source, no more.
        assertEquals(3, Regex("""firstStoresReleasedLoudnessCodec\(""").findAll(lsm).count() - 1)
        assertFalse("no per-site helper", lsm.contains("readmitIfFirstReleasedLoudnessStore"))
    }
    /**
     * TA1 (what tested): the real [LibrarySyncManager.reReadSingleDocument] over a real in-memory Room database and
     *   its real loudness failure DAO (the scanner and [MediaAnnalist.buildEntity] are doubles that return the re-read
     *   row): a parked row storing no codec re-read as `truehd` loses its failure row and stores `truehd`; a parked row
     *   already storing `truehd` keeps it; a parked `ac3` row re-read as `ac3` keeps it; an `ac3` row re-read as `mlp`
     *   loses it. The first case proves the stored codec is read before the write (read after, it would be `truehd`).
     * TA2 (user-observable): a TrueHD/MLP track whose codec a tag write-back's re-read first stores is measured again
     *   rather than staying set aside; nothing else is re-admitted.
     * TA3 (semantics): §3.5 "Clear the mark once", at the write-back re-read.
     */
    @Test
    fun `the write-back re-read clears the parked mark at the first store of truehd or mlp only`() = runBlocking {
        val failures = db.loudnessScanFailureDao()
        val ctx = RuntimeEnvironment.getApplication()
        val documentUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2Ft.thd")
        val scanItem = ScanItem(
            documentUri = documentUri, displayName = "t.thd", size = 64L, mimeType = "audio/true-hd",
            lastModified = 2_000L, parentDocId = "primary:Music", treeAuthority = "com.android.externalstorage.documents",
        )
        val scanner = object : SafFilesystemScanner(ctx) {
            override suspend fun discoverSingleDocument(documentUri: Uri): ScanItem = scanItem
        }
        data class Case(val stored: String?, val reRead: String, val cleared: Boolean)
        val cases = listOf(
            Case(null, "truehd", true),
            Case("truehd", "truehd", false),
            Case("ac3", "ac3", false),
            Case("ac3", "mlp", true),
        )
        for (c in cases) {
            db.clearAllTables()
            val existing = row(1L, temp(".thd"), c.stored)
            dao.upsert(listOf(existing))
            failures.upsert(parked(1L))
            val annalist = object : MediaAnnalist(context = ctx) {
                override suspend fun buildEntity(scanItem: ScanItem, existingDateAdded: Long?): SongEntity =
                    existing.copy(codec = c.reRead)
            }
            val f = File.createTempFile("witnessed_family_g3_", ".preferences_pb").also { tempFiles += it }
            val lsm = LibrarySyncManager(
                ctx = ctx,
                songDao = dao,
                mediaAnnalist = annalist,
                upgradeStateStore = LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f })),
                loudnessScanFailureDaoOverride = failures,
                singleDocumentScannerOverride = scanner,
            )
            val label = "${c.stored} -> ${c.reRead}"
            assertNotNull("$label: re-read", lsm.reReadSingleDocument(documentUri))
            assertEquals(label, c.reRead, dao.findSongById(1L)!!.codec)
            if (c.cleared) {
                assertNull("$label: first store clears", failures.findBySongId(1L))
            } else {
                assertEquals("$label: kept", parked(1L), failures.findBySongId(1L))
            }
        }
    }
}
