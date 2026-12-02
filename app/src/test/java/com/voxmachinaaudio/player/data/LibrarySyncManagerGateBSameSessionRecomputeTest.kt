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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 * END-TO-END proof of Rite of the Unfurled Banner — Gate B (Same-Session Delivery).
 *
 * **The seam under test:** [LibrarySyncManager.fireEnrichmentIfCandidates] re-invokes
 * [LibrarySyncManager.recomputeAlbumIdentities] (mutex-guarded) AFTER
 * [LibrarySyncManager.enrichTagsParallel] lands its writes — so a cohort whose album
 * artist is recovered by tag enrichment re-keys in the SAME session, not on a future
 * sync. Drives the REAL production sequence: real Room DB, real
 * [LibrarySyncManager.syncAndResolveArt] entry point, real [MediaAnnalist.extractTagsOnly]
 * decoding a REAL on-disk FLAC fixture (precedent:
 * [MediaAnnalistExtractTagsOnlyRealInvocationTest]) — not a fake/stubbed enrichment
 * result. This is the closest reachable forcer for I-UB-5 short of a full filesystem-scan
 * harness (the campaign doc's fallback instruction if the full seam were undrivable —
 * it IS drivable, so this exercises it for real).
 *
 * **Context split (deliberate, mirrors `LibrarySyncManagerGate1Test.buildSyncManager`):**
 * `sync()` calls [LibrarySyncManager.queryMediaStoreIdModified] UNCONDITIONALLY (it is not
 * itself null-context-guarded — only [LibrarySyncManager.syncFilesystem]'s SAF leg is), so a
 * bare `ctx = null` NPEs at `context!!.contentResolver` before this seam is ever reached. The
 * manager under test is therefore a thin subclass with a minimal
 * [android.content.ContextWrapper] `ctx` (real `cacheDir`, stub `ContentResolver`) PLUS the
 * three MediaStore seams ([LibrarySyncManager.queryMediaStoreIdModified],
 * [LibrarySyncManager.queryMediaStoreSongs], [LibrarySyncManager.acquireMediaStoreVersionMap])
 * overridden to stubbed empty/stable results — mirroring `LibrarySyncManagerGate1Test`
 * `buildSyncManager` exactly, so the MediaStore diff leg is inert and cannot mutate or delete
 * the seeded rows. [MediaAnnalist] is wired SEPARATELY with a REAL Robolectric
 * [android.content.Context] (via constructor override), so `enrichTagsParallel` ->
 * `extractTagsOnly` reaches the real `ContentResolver.openFileDescriptor` decode boundary
 * against the on-disk fixture. `artResolved = true` on every seeded row keeps `resolveArt()`
 * a no-op.
 *
 * Rite of the Unfurled Banner — Gate B.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerGateBSameSessionRecomputeTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SongDao
    private lateinit var tempDir: File
    private val fixtureFiles = mutableListOf<File>()

    @Suppress("DEPRECATION")
    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        dao = db.songDao()
        tempDir = createTempDir("gate_b_test_cache")
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        fixtureFiles.forEach { if (it.exists()) it.delete() }
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    // ── FLAC fixture builder (mirrors MediaAnnalistExtractTagsOnlyRealInvocationTest's
    // FlacBuilder — real on-disk bytes, real `fLaC` magic, real VORBIS_COMMENT block) ──

    private fun leU32(n: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

    private fun beU24(n: Int): ByteArray =
        byteArrayOf(((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())

    /** Minimal 34-byte STREAMINFO body — fixed valid audio properties, not under test here. */
    private fun encodeStreamInfo(): ByteArray {
        val b = ByteArray(34)
        val sr = 44_100L
        val ch = 1L // channels-1 (2 channels)
        val bm1 = 15L // bitsPerSample-1 (16 bits)
        val totalSamples = 44_100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte()
        b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte()
        b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    private fun buildVorbisCommentBody(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test-encoder".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size))
        out.write(vendor)
        out.write(leU32(entries.size))
        for (e in entries) {
            val eb = e.toByteArray(Charsets.UTF_8)
            out.write(leU32(eb.size))
            out.write(eb)
        }
        return out.toByteArray()
    }

    /** Build a real on-disk FLAC file: STREAMINFO + VORBIS_COMMENT (last block), magic `fLaC`. */
    private fun buildFlacFile(vararg vorbisEntries: String): File {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val si = encodeStreamInfo()
        out.write(0x00) // isLast=0, type=0 (STREAMINFO)
        out.write(beU24(si.size))
        out.write(si)
        val vc = buildVorbisCommentBody(*vorbisEntries)
        out.write(0x80 or 4) // isLast=1, type=4 (VORBIS_COMMENT)
        out.write(beU24(vc.size))
        out.write(vc)

        val f = File.createTempFile("unfurled-banner-gate-b-fixture", ".flac")
        f.writeBytes(out.toByteArray())
        fixtureFiles += f
        return f
    }

    /**
     * A second on-disk copy of [source]'s bytes under a DISTINCT file name.
     *
     * `songs` carries a UNIQUE index on `(canonicalLocation, fileName)`
     * ([com.voxmachinaaudio.player.data.db.SongEntity] — "one row per physical file").
     * Two test rows sharing the SAME [canonicalLocation]/`fileName` collide on that index
     * and [SongDao.upsert] silently drops one — this test's two-row fractured cohort needs
     * two DISTINCT `fileName`s, each independently readable by the real decode boundary.
     */
    private fun copyFixture(source: File): File {
        val f = File.createTempFile("unfurled-banner-gate-b-fixture-copy", ".flac")
        f.writeBytes(source.readBytes())
        fixtureFiles += f
        return f
    }

    private fun skipSentinelStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("gate_b_test_upgrade", ".preferences_pb")
        f.deleteOnExit()
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    /**
     * Wraps a real [SongDao] to count [SongDao.batchUpdateAlbumIds] invocations without
     * altering its behavior — lets the test observe WHICH of the (up to) two
     * `recomputeAlbumIdentities()` calls in one `syncAndResolveArt()` cycle actually wrote,
     * without needing a fake candidate-list DAO (this test drives the REAL SQL admission
     * gates end-to-end, so a `NoopSongDao`-style fake is not applicable here).
     */
    private class CountingDao(private val delegate: SongDao) : SongDao by delegate {
        var batchUpdateAlbumIdsCallCount = 0
            private set

        override suspend fun batchUpdateAlbumIds(updates: Map<Long, Long>) {
            batchUpdateAlbumIdsCallCount++
            delegate.batchUpdateAlbumIds(updates)
        }
    }

    /**
     * Minimal context fake — real `cacheDir` (unused; every seeded row is
     * `artResolved = true`), stub `ContentResolver` so any incidental touch does not reach
     * a real content provider. Mirrors `LibrarySyncManagerGate1Test.makeContext`.
     */
    private fun makeStubContext(): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        // ContextWrapper(null) delegates to a null mBase for every other Context method —
        // under RobolectricTestRunner (real ContextWrapper bytecode, unlike the
        // isReturnDefaultValues-stubbed jar LibrarySyncManagerGate1Test's plain-JVM tests
        // run against) that NPEs. isLowRamDevice/computeIngestCap call
        // ctx?.getSystemService(ACTIVITY_SERVICE) unconditionally — caught silently by
        // enrichTagsParallel's per-candidate catch-all Exception arm, which was masking
        // every enrichment result as a failed candidate. Stub it inert.
        override fun getSystemService(name: String): Any? = null
    }

    /**
     * Empty [com.voxmachinaaudio.player.data.db.LibraryRootDao] fake, injected via
     * [LibrarySyncManager]'s `libraryRootDaoOverride` test seam — [reconcileVolumeUuids]
     * would otherwise call [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance]
     * against the stub `ctx`, which NPEs (`ContextWrapper(null).getApplicationContext()`).
     * Zero rows means zero UUID-reconcile work, matching the "no SAF roots granted" test
     * posture the rest of this manager's stubbing already assumes.
     */
    private class EmptyLibraryRootDao : com.voxmachinaaudio.player.data.db.LibraryRootDao {
        override fun observeAll() = kotlinx.coroutines.flow.emptyFlow<List<com.voxmachinaaudio.player.data.db.LibraryRootEntity>>()
        override suspend fun all(): List<com.voxmachinaaudio.player.data.db.LibraryRootEntity> = emptyList()
        override suspend fun add(entity: com.voxmachinaaudio.player.data.db.LibraryRootEntity): Long = -1L
        override suspend fun remove(treeUri: String): Int = 0
        override suspend fun touchLastScan(treeUri: String, timestamp: Long) = Unit
        override suspend fun updateVolumeUuid(treeUri: String, uuid: String) = Unit
    }

    private fun buildManager(songDao: SongDao): LibrarySyncManager = object : LibrarySyncManager(
        ctx = makeStubContext(),
        songDao = songDao,
        mediaAnnalist = MediaAnnalist(context = RuntimeEnvironment.getApplication()),
        upgradeStateStore = skipSentinelStore(),
        libraryRootDaoOverride = EmptyLibraryRootDao(),
    ) {
        // Stubbed inert — mirrors LibrarySyncManagerGate1Test.buildSyncManager. No real
        // MediaStore content exists under Robolectric; these seams keep the diff leg from
        // ever touching a live ContentResolver, so it cannot mutate/delete the seeded rows.
        override fun queryMediaStoreIdModified(): Map<Long, Long>? = emptyMap()
        override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> = emptyList()
        override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
            VersionAcquisition(mapOf("external" to "stable"), false)
    }

    /**
     * [uri] is derived from `file.toURI().toString()`, NOT `Uri.fromFile(file).toString()` —
     * on Windows, `Uri.fromFile` percent-encodes the raw backslash-separated path verbatim
     * (`file://C%3A%5CUsers%5C...`), which `Uri.parse`/`ContentResolver.openFileDescriptor`
     * cannot resolve back to the real file. `java.io.File.toURI()` normalizes to
     * forward-slash form (`file:/C:/Users/...`), which both Robolectric's real-file-URI
     * shadow AND `Uri.parse` handle correctly cross-platform.
     */
    private fun song(
        id: Long,
        album: String,
        artist: String,
        albumId: Long,
        file: File,
    ) = SongEntity(
        id = id,
        title = "Track $id",
        artist = artist,
        album = album,
        albumId = albumId,
        durationMs = 180_000L,
        uri = file.toURI().toString(),
        albumArtUri = null,
        embeddedArtPath = null,
        // Skips resolveArt() entirely (unresolvedArtWithApicLocator filters on
        // artResolved = 0) — irrelevant to the recompute seam under test.
        artResolved = true,
        canonicalLocation = "/music",
        fileName = file.name,
        dateAdded = 0L,
        bitDepth = null,
        sampleRate = null,
        dateModified = 1000L,
        sourceType = SongEntity.SOURCE_FILESYSTEM,
        albumArtist = null,
        lastEnrichedDateModified = null,
        mimeType = "audio/flac",
    )

    @Test
    fun `I-UB-5 - a fractured cohort re-keys to the recovered album artist after ONE syncAndResolveArt cycle`() = runBlocking {
        val album = "Testament"
        val trackArtistA = "Track Artist A"
        val trackArtistB = "Track Artist B"
        val recoveredAlbumArtist = "Recovered Album Artist"
        val fileA = buildFlacFile("TITLE=Track", "ALBUMARTIST=$recoveredAlbumArtist")
        val fileB = copyFixture(fileA)

        // Pre-enrichment: albumArtist null, per-track artist DIFFERS between the two rows
        // -> the identity cascade (albumArtist?.takeUnless{blank} ?: artist) resolves to
        // TWO DIFFERENT identity artists -> the fractured shape the campaign doc names.
        // Seed a garbage stale albumId (neither row's fractured hash nor the recovered
        // hash) so any post-cycle match is unambiguous proof of a real re-key.
        val staleAlbumId = -424_242L
        dao.upsert(
            listOf(
                song(id = 1L, album = album, artist = trackArtistA, albumId = staleAlbumId, file = fileA),
                song(id = 2L, album = album, artist = trackArtistB, albumId = staleAlbumId, file = fileB),
            )
        )

        val countingDao = CountingDao(dao)
        buildManager(countingDao).syncAndResolveArt()

        val expectedAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, recoveredAlbumArtist)
        val a1 = dao.findSongById(1L)?.albumId
        val a2 = dao.findSongById(2L)?.albumId

        assertEquals(
            "Row 1 must carry the RE-KEYED albumId (hashed off the recovered album artist), " +
                "not the stale pre-enrichment id, after a SINGLE syncAndResolveArt cycle",
            expectedAlbumId,
            a1,
        )
        assertEquals(
            "Row 2 must carry the SAME re-keyed albumId — the recovered album artist " +
                "reunifies what was a per-track-artist fracture",
            expectedAlbumId,
            a2,
        )
        assertNotEquals("Row 1 must have actually moved off the stale id", staleAlbumId, a1)

        // Precision check on WHEN the write happened. The in-sync sweep (inside sync(),
        // BEFORE enrichment lands) sees an incomplete cohort — lastEnrichedDateModified is
        // still null pre-enrichment — so identityRecomputeCandidates' completeness gate
        // excludes it entirely: zero candidates, no DAO call. Only the Gate B
        // post-enrichment call (inside fireEnrichmentIfCandidates, AFTER
        // enrichTagsParallel's write lands) sees the now-100%-enriched cohort and writes.
        // Exactly ONE call proves the in-sync sweep really was a no-op here, not merely
        // "harmless because it happened to agree."
        assertEquals(
            "batchUpdateAlbumIds must fire EXACTLY ONCE — proving the in-sync recompute " +
                "was a genuine no-op on the not-yet-enriched cohort and only the Gate B " +
                "post-enrichment recompute performed the re-key",
            1,
            countingDao.batchUpdateAlbumIdsCallCount,
        )
    }

    @Test
    fun `no-thrash - a second identical syncAndResolveArt cycle does not move the converged albumId again`() = runBlocking {
        val album = "Kind of Nowhere"
        val trackArtistA = "Solo Artist A"
        val trackArtistB = "Solo Artist B"
        val recoveredAlbumArtist = "Reunified Artist"
        val fileA = buildFlacFile("TITLE=Track", "ALBUMARTIST=$recoveredAlbumArtist")
        val fileB = copyFixture(fileA)
        val staleAlbumId = -515_151L
        dao.upsert(
            listOf(
                song(id = 10L, album = album, artist = trackArtistA, albumId = staleAlbumId, file = fileA),
                song(id = 11L, album = album, artist = trackArtistB, albumId = staleAlbumId, file = fileB),
            )
        )

        buildManager(dao).syncAndResolveArt() // cycle 1 — converges (I-UB-5, proven above)

        val expectedAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, recoveredAlbumArtist)
        val convergedA1 = dao.findSongById(10L)?.albumId
        val convergedA2 = dao.findSongById(11L)?.albumId
        assertEquals("Precondition: cycle 1 converges row 10", expectedAlbumId, convergedA1)
        assertEquals("Precondition: cycle 1 converges row 11", expectedAlbumId, convergedA2)

        val countingDao2 = CountingDao(dao)
        buildManager(countingDao2).syncAndResolveArt() // cycle 2 — identical inputs, already converged

        val a1 = dao.findSongById(10L)?.albumId
        val a2 = dao.findSongById(11L)?.albumId
        assertEquals("Row 10's albumId must not move on a second identical cycle", convergedA1, a1)
        assertEquals("Row 11's albumId must not move on a second identical cycle", convergedA2, a2)
        assertEquals(
            "A second cycle against an already-converged, already-100%-enriched cohort " +
                "must write NOTHING further through batchUpdateAlbumIds — both the in-sync " +
                "sweep and the Gate B post-enrichment sweep recompute the SAME id as already " +
                "stored, so the diff-guard (newAlbumId != row.albumId) keeps updates empty " +
                "and the DAO call never fires",
            0,
            countingDao2.batchUpdateAlbumIdsCallCount,
        )
    }
}
