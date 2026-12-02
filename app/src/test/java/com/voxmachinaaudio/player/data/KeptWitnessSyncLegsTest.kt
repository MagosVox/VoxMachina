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

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.toSong
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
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
 * The write legs of [LibrarySyncManager.sync] for the Rite of the Kept Witness — G1, driven end
 * to end on the harness of [LibrarySyncManagerSteadfastCensusG1Test]: the real `AppDatabase`
 * singleton, a granted root at `/storage/emulated/0/Music` (the changed and new legs admit only
 * rows inside a granted scope), and the existing `internal open` MediaStore seams:
 *  (a) a new MediaStore row MediaStore cannot describe (no duration: incapable) goes to the
 *      Annalist; the real MP4 reader reads a real ALAC file and [MediaAnnalist.arbitrateMsSeed]
 *      writes `alac`;
 *  (c) at `sdkInt = 30`, a new capable WMA row with no depth goes to the Tier-2 probe, whose
 *      decoder name (`wmalossless`) is written;
 *  (e) a changed MediaStore row is rebuilt from the cursor (no codec) and keeps its stored
 *      codec by the carry-over (F4) through to [com.voxmachinaaudio.player.data.db.SongDao.availableSongs];
 *      a changed incapable row whose Annalist re-read yields no codec keeps its stored one.
 *
 * TA1: the codec each leg stores. TA2: a leg that drops the codec leaves ALAC and WMA Lossless
 * rows filed as Lossy. TA3: exact codecs and classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeptWitnessSyncLegsTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private val musicPrefix = "/storage/emulated/0/Music"

    @Suppress("DEPRECATION")
    @Before
    fun setUp() = runBlocking {
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("kept_witness_legs")
        db.libraryRootDao().add(
            LibraryRootEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AMusic",
                displayName = "Music",
                authority = CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY,
                grantedAt = 0L,
            ),
        )
        if (!FirstCriticalPhase.complete.isCompleted) FirstCriticalPhase.complete.complete(Unit)
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    /** Probe double standing in for the FFmpeg wrapper. */
    private class FixedProbe(private val result: FidelityProbeResult?) : SourceFidelityProbe(null) {
        override suspend fun probe(uri: Uri?, mimeType: String?): FidelityProbeResult? = result
    }

    private fun makeContext(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    private fun manager(
        idModified: Map<Long, Long>,
        msEntities: List<SongEntity>,
        sdk: Int = 33,
        tier2Probe: SourceFidelityProbe? = null,
    ): LibrarySyncManager {
        val runtime = LibrarySyncRuntimeStore(
            PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "rt_${System.nanoTime()}.preferences_pb") }),
        )
        runBlocking { runtime.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) }
        return object : LibrarySyncManager(
            ctx = makeContext(),
            songDao = db.songDao(),
            sourceFidelityProbe = tier2Probe,
            mediaAnnalist = MediaAnnalist(context = RuntimeEnvironment.getApplication(), sourceFidelityProbe = FixedProbe(null)),
            upgradeStateStore = LibraryUpgradeStateStore(
                PreferenceDataStoreFactory.create(produceFile = { File(tempDir, "up_${System.nanoTime()}.preferences_pb") }),
            ),
            librarySyncRuntimeStore = runtime,
            sdkInt = sdk,
        ) {
            override fun queryMediaStoreIdModified(): Map<Long, Long> = idModified
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> = msEntities.filter { it.id in ids }
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
                VersionAcquisition(mapOf("external" to "stable"), false)
        }
    }

    private fun seed(
        id: Long,
        fileName: String,
        mimeType: String,
        dateModified: Long,
        uri: String = "content://media/external/audio/media/$id",
        durationMs: Long = 180_000L,
        bitDepth: Int? = 16,
        codec: String? = null,
    ) = SongEntity(
        id = id,
        title = "Title_$id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = durationMs,
        uri = uri,
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = true,
        canonicalLocation = musicPrefix,
        fileName = fileName,
        dateAdded = 0L,
        dateModified = dateModified,
        bitDepth = bitDepth,
        sampleRate = 44_100,
        mimeType = mimeType,
        sourceType = SongEntity.SOURCE_MEDIASTORE,
        codec = codec,
    )

    private fun be4(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()

    private fun atom(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(be4(8 + body.size))
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    /** A minimal ALAC `.m4a`: ftyp + moov/trak/mdia/{mdhd, minf/stbl/stsd(alac)}. */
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
        return File(tempDir, "t.m4a").also { it.writeBytes(ftyp + moov) }
    }

    @Test
    fun `a - an incapable new row is arbitrated by the Annalist and its codec written`() = runBlocking {
        // `File.toURI()`, not `Uri.fromFile`: the latter does not round-trip a Windows path.
        val row = seed(1L, "t.m4a", "audio/mp4", 1_000L, uri = alacM4a().toURI().toString(), durationMs = 0L)
        manager(mapOf(1L to 1_000L), listOf(row)).sync()

        val stored = db.songDao().findSongById(1L)!!
        assertEquals("alac", stored.codec)
        assertEquals(CodecClass.LOSSLESS, stored.toSong().codecClass)
    }

    @Test
    fun `c - at sdkInt 30 the Tier-2 probe writes its decoder name`() = runBlocking {
        val row = seed(2L, "t.wma", "audio/x-ms-wma", 1_000L, bitDepth = null)
        val probe = FixedProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, codecName = "wmalossless"))
        manager(mapOf(2L to 1_000L), listOf(row), sdk = 30, tier2Probe = probe).sync()

        val stored = db.songDao().findSongById(2L)!!
        assertEquals("wmalossless", stored.codec)
        assertEquals(16, stored.bitDepth)
        assertEquals(CodecClass.LOSSLESS, stored.toSong().codecClass)
    }

    @Test
    fun `c - at sdkInt 30 a changed Tier-2 row whose probe names nothing keeps its stored codec`() = runBlocking {
        db.songDao().upsert(listOf(seed(5L, "t.wma", "audio/x-ms-wma", 1_000L, bitDepth = null, codec = "wmalossless")))
        val probe = FixedProbe(FidelityProbeResult(sampleRateHz = 44_100, bitDepth = 16, codecName = null))
        manager(mapOf(5L to 2_000L), listOf(seed(5L, "t.wma", "audio/x-ms-wma", 2_000L, bitDepth = null)), sdk = 30, tier2Probe = probe).sync()

        val stored = db.songDao().findSongById(5L)!!
        assertEquals("the changed leg ran", 2_000L, stored.dateModified)
        assertEquals("the probe filled the depth (Tier 2 ran)", 16, stored.bitDepth)
        assertEquals("probeOnlyIngest's cascade keeps the carried codec", "wmalossless", stored.codec)
    }

    @Test
    fun `e - changed rows keep their stored codec through the cursor rebuild and a silent re-read`() = runBlocking {
        db.songDao().upsert(
            listOf(
                seed(3L, "a.m4a", "audio/mp4", 1_000L, bitDepth = 24, codec = "alac"),
                seed(4L, "w.wma", "audio/x-ms-wma", 1_000L, durationMs = 0L, codec = "wmalossless"),
            ),
        )
        // The cursor rebuilds both with a newer dateModified and no codec. Row 3 is capable
        // (Tier 1 direct); row 4 is incapable, so the Annalist re-reads it, and its FFmpeg
        // probe (FixedProbe(null)) yields nothing.
        manager(
            mapOf(3L to 2_000L, 4L to 2_000L),
            listOf(
                seed(3L, "a.m4a", "audio/mp4", 2_000L, bitDepth = 24),
                seed(4L, "w.wma", "audio/x-ms-wma", 2_000L, durationMs = 0L),
            ),
        ).sync()

        val r3 = db.songDao().findSongById(3L)!!
        assertEquals("the changed leg ran", 2_000L, r3.dateModified)
        assertEquals("F4: carried over the rebuild", "alac", r3.codec)
        val r4 = db.songDao().findSongById(4L)!!
        assertEquals(2_000L, r4.dateModified)
        assertEquals("a silent re-read keeps the stored codec", "wmalossless", r4.codec)
        val published = db.songDao().availableSongs().first().associateBy { it.id }
        assertEquals(CodecClass.LOSSLESS, published.getValue(3L).toSong().codecClass)
        assertEquals(24, published.getValue(3L).toSong().bitDepth)
        assertEquals(CodecClass.LOSSLESS, published.getValue(4L).toSong().codecClass)
    }

    @Test
    fun `e - a changed row whose fileName or mimeType differs from the stored row gets no carried codec`() = runBlocking {
        db.songDao().upsert(
            listOf(
                seed(6L, "a6.m4a", "audio/mp4", 1_000L, bitDepth = 24, codec = "alac"),
                seed(7L, "a7.m4a", "audio/mp4", 1_000L, bitDepth = 24, codec = "alac"),
            ),
        )
        // MediaStore _ID reuse: the same _IDs now name another file (6) or the same name under
        // another MIME (7). Row 3 of the test above covers same name + same MIME (carried).
        manager(
            mapOf(6L to 2_000L, 7L to 2_000L),
            listOf(
                seed(6L, "b6.mp3", "audio/mp4", 2_000L, bitDepth = 24),
                seed(7L, "a7.m4a", "audio/mpeg", 2_000L, bitDepth = 24),
            ),
        ).sync()

        val r6 = db.songDao().findSongById(6L)!!
        assertEquals("the changed leg ran", 2_000L, r6.dateModified)
        assertEquals("b6.mp3", r6.fileName)
        assertEquals("same _ID, different fileName: no carry", null, r6.codec)
        val r7 = db.songDao().findSongById(7L)!!
        assertEquals("the changed leg ran", 2_000L, r7.dateModified)
        assertEquals("audio/mpeg", r7.mimeType)
        assertEquals("same _ID, same fileName, different mimeType: no carry", null, r7.codec)
    }
}
