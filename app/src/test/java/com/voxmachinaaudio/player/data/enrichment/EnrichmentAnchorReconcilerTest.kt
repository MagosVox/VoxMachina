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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Composition proof for [EnrichmentAnchorReconciler] — Rite of the Abiding
 * Ledger, Gate 2. `memory/proposed/campaign_rite_of_the_abiding_ledger.md`
 * §4 G2, §7 INV-AL-1..5.
 *
 * Real in-memory Room (same house pattern as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconcilerTest],
 * which this suite mirrors structurally) — [EnrichmentAnchorReconciler.runReconcile]
 * runs against a REAL `songs` table and a REAL `enrichment_records` table,
 * calling the REAL [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve]
 * cascade, never a mocked resolver.
 *
 * Cases (a)-(d) mirror the loudness suite's own matching-algorithm coverage
 * (re-key remap, metadata-retag tier, reverse-ambiguity, genuinely-dead
 * orphan) but assert the ONE divergence this campaign specifies: an orphan
 * is never immediately deleted — it is clocked ([EnrichmentEntity.orphanedSinceMs])
 * and RETAINED. Cases (e1)-(e3) cover the time-based eviction lifecycle this
 * clock exists for. Case (f) mirrors the loudness suite's own `.drop(1)`
 * subscription-discipline test.
 *
 * **Cases (gc1)-(gc5) — Rite of the Settled Ledger, Gate C (defect C
 * remediation).** `memory/proposed/campaign_rite_of_the_settled_ledger.md`
 * §11, INV-C1..C4. Prove the PATH tier (ahead of the fingerprint cascade):
 * (gc1) re-anchors an enrichment-RENAMED orphan the fingerprint tier
 * structurally cannot match; (gc2) is exempt from the reverse-ambiguity
 * guard for two live songs at distinct paths; (gc3)/(gc4) preserve the
 * fingerprint fallback byte-for-byte for a null-stored-path or genuinely
 * moved-file orphan; (gc5) confirms the pre-existing reverse-ambiguity guard
 * is untouched for a null-path orphan.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrichmentAnchorReconcilerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        // Pairs @Before's Dispatchers.setMain() — an unpaired setMain leaks
        // the UnconfinedTestDispatcher as the global Main delegate into
        // whichever test class runs next (see QueueDomainScannerTest for the
        // full writeup; LoudnessAnchorReconcilerTest carries the same note).
        Dispatchers.resetMain()
    }

    private fun songEntity(
        id: Long,
        title: String = "Song",
        artist: String = "Artist",
        durationMs: Long = 180_000L,
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        canonicalLocation: String = "loc/$id",
        fileName: String = "track$id.flac",
    ) = SongEntity(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://song/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        dateAdded = 0L,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
    )

    private fun enrichmentRow(
        songId: Long,
        fingerprint: String = "song|artist|180000",
        bitDepth: Int? = 16,
        sampleRate: Int? = 44_100,
        mimeType: String? = "audio/flac",
        fileSize: Long? = 40_000_000L,
        // Rite of the Settled Ledger, Gate C — null by default (every
        // pre-Gate-C test case stays exactly as it was, exercising the
        // fingerprint fallback tier via the null-path fallthrough, INV-C4).
        canonicalLocation: String? = null,
        fileName: String? = null,
        backupTagBlob: ByteArray? = "backup-bytes".toByteArray(),
        orphanedSinceMs: Long? = null,
    ) = EnrichmentEntity(
        songId = songId,
        fingerprint = fingerprint,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        mimeType = mimeType,
        fileSize = fileSize,
        canonicalLocation = canonicalLocation,
        fileName = fileName,
        backupTagBlob = backupTagBlob,
        backupCapturedAtMs = 1_000L,
        appliedFieldsJson = """{"title":"Applied"}""",
        appliedProvenanceJson = """{"title":"FETCHED_MUSICBRAINZ"}""",
        appliedAtMs = 1_000L,
        orphanedSinceMs = orphanedSinceMs,
    )

    private fun reconciler(
        scanFlow: MutableStateFlow<Long> = MutableStateFlow(0L),
        now: () -> Long = { 10_000_000L },
    ) = EnrichmentAnchorReconciler(
        scanGeneration = scanFlow,
        songDao = db.songDao(),
        enrichmentDao = db.enrichmentDao(),
        now = now,
    )

    // =========================================================================
    // (a) Re-key scenario.
    // =========================================================================

    @Test
    fun `(a) a re-keyed live song remaps its orphaned enrichment row to the new songId, backup survives`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L))
        db.songDao().upsert(listOf(songEntity(id = 900L))) // the re-keyed live row only

        reconciler().runReconcile()

        assertNull("the stale songId=500 row must be remapped away", db.enrichmentDao().findBySongId(500L))
        val remapped = db.enrichmentDao().findBySongId(900L)
        assertNotNull("the enrichment row must now be keyed to the live songId=900", remapped)
        assertEquals("backup-bytes", String(remapped!!.backupTagBlob!!))
        assertNull("a successfully re-anchored row's orphan clock must be clear", remapped.orphanedSinceMs)
    }

    // =========================================================================
    // (b) Metadata-only retag — tier 2.
    // =========================================================================

    @Test
    fun `(b) a metadata-only retag accepts at tier 2 and remaps`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, fileSize = 40_000_000L))
        // Re-keyed live row: same anchor except fileSize (tag-block rewrite).
        db.songDao().upsert(listOf(songEntity(id = 900L, fileSize = 40_006_144L)))

        reconciler().runReconcile()

        val remapped = db.enrichmentDao().findBySongId(900L)
        assertNotNull(remapped)
        assertNull(remapped!!.orphanedSinceMs)
        // [P2 fix] Veritas Gate 2 — mirror the LoudnessMeasurementDao.remapOne
        // precedent: a tier-2 (METADATA_RETAG) match refreshes the row's
        // stored anchor fileSize to the live song's CURRENT value, so it can
        // return to STRICT-tier matching on a later pass instead of being
        // stuck at tier-2 with a stale pre-retag fileSize forever.
        assertEquals(
            "a tier-2 match must refresh the stored anchor fileSize to the LIVE song's current value",
            40_006_144L,
            remapped.fileSize,
        )
    }

    // =========================================================================
    // Gate C — Rite of the Settled Ledger, path-stable re-anchor tier.
    // `memory/proposed/campaign_rite_of_the_settled_ledger.md` §11, INV-C1..C4.
    // =========================================================================

    @Test
    fun `(gc1) an enrichment-RENAMED orphan re-anchors via its stored path even though its stored fingerprint can never match`() = runBlocking {
        // The exact device defect: the orphan's stored fingerprint is the
        // PRE-enrichment identity ("Old Title|Old Artist|180000"); the live
        // song now carries the POST-enrichment identity ("New Title|New
        // Artist|180000") -- fingerprints can never match. But the file's
        // PATH never moved: both stored and live share canonicalLocation
        // "/Music/track.flac".
        db.enrichmentDao().upsert(
            enrichmentRow(
                songId = 500L,
                fingerprint = "old title|old artist|180000",
                canonicalLocation = "/Music/track.flac",
                fileName = "track.flac",
            ),
        )
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 900L,
                    title = "New Title",
                    artist = "New Artist",
                    canonicalLocation = "/Music/track.flac",
                    fileName = "track.flac",
                ),
            ),
        )

        // Prove the fingerprint tier truly could not have matched this pair
        // on its own: the live song's OWN fingerprint is "new title|new
        // artist|180000", disjoint from the orphan's stored
        // "old title|old artist|180000" -- if the path tier were disabled,
        // this row would fall to case (d)'s genuinely-dead-orphan outcome
        // (retained, clocked, never remapped). The path tier is what makes
        // this case remap instead.
        reconciler().runReconcile()

        assertNull("the stale songId=500 row must be remapped away", db.enrichmentDao().findBySongId(500L))
        val remapped = db.enrichmentDao().findBySongId(900L)
        assertNotNull(
            "the path tier must re-anchor an enrichment-renamed orphan the fingerprint tier " +
                "structurally cannot -- this is defect C's own cure",
            remapped,
        )
        assertEquals("backup-bytes", String(remapped!!.backupTagBlob!!))
        assertNull("a successfully re-anchored row's orphan clock must be clear", remapped.orphanedSinceMs)
    }

    @Test
    fun `(gc2) the path tier is exempt from the reverse-ambiguity guard -- two live songs at DIFFERENT paths each resolve by their own unique path`() = runBlocking {
        // Mirrors the "adore" duplicate-track device case: two live copies
        // of conceptually the same song at different folders, each paired
        // with its own orphan sharing that exact path. Unlike the
        // fingerprint tier (case (c) below), a shared fingerprint across the
        // two live songs would trip the reverse-ambiguity guard -- the path
        // tier never even reaches that guard because each (canonicalLocation,
        // fileName) key is unique by construction.
        db.enrichmentDao().upsert(
            enrichmentRow(
                songId = 601L,
                fingerprint = "adore|jasmine thompson|189840",
                canonicalLocation = "/Music/House/adore.flac",
                fileName = "adore.flac",
            ),
        )
        db.enrichmentDao().upsert(
            enrichmentRow(
                songId = 602L,
                fingerprint = "adore|jasmine thompson|189840",
                canonicalLocation = "/Music/After Midnight/adore.flac",
                fileName = "adore.flac",
            ),
        )
        db.songDao().upsert(
            listOf(
                songEntity(
                    id = 991L,
                    title = "Adore",
                    artist = "Jasmine Thompson",
                    canonicalLocation = "/Music/House/adore.flac",
                    fileName = "adore.flac",
                ),
                songEntity(
                    id = 992L,
                    title = "Adore",
                    artist = "Jasmine Thompson",
                    canonicalLocation = "/Music/After Midnight/adore.flac",
                    fileName = "adore.flac",
                ),
            ),
        )

        reconciler().runReconcile()

        assertNotNull(
            "orphan 601 must resolve to the live song at ITS OWN path, no ambiguity block",
            db.enrichmentDao().findBySongId(991L),
        )
        assertNotNull(
            "orphan 602 must resolve to the live song at ITS OWN path, no ambiguity block",
            db.enrichmentDao().findBySongId(992L),
        )
        assertNull(db.enrichmentDao().findBySongId(601L))
        assertNull(db.enrichmentDao().findBySongId(602L))
    }

    @Test
    fun `(gc3) a NULL stored path falls through unchanged to the fingerprint tier`() = runBlocking {
        // No stored canonicalLocation/fileName (a row predating Gate C, or
        // already-orphaned at the schema backfill, INV-C3) -- the path tier
        // must be a complete no-op for this row; it resolves exactly as it
        // did before Gate C, via the fingerprint match (INV-C4).
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, canonicalLocation = null, fileName = null))
        db.songDao().upsert(listOf(songEntity(id = 900L)))

        reconciler().runReconcile()

        assertNull("the null-path orphan must still remap via the fingerprint tier", db.enrichmentDao().findBySongId(500L))
        val remapped = db.enrichmentDao().findBySongId(900L)
        assertNotNull("fingerprint-tier fallback must be preserved byte-for-byte (INV-C4)", remapped)
        assertNull(remapped!!.orphanedSinceMs)
    }

    @Test
    fun `(gc4) a stored path matching no live song (a genuinely MOVED file) falls through to the fingerprint tier`() = runBlocking {
        // The orphan's stored path names a file that no longer exists at
        // that path (moved/renamed on disk, not merely re-tagged) -- the
        // path tier must not guess; it falls through, and the fingerprint
        // tier (title/artist/duration still match) picks it up instead.
        db.enrichmentDao().upsert(
            enrichmentRow(
                songId = 500L,
                canonicalLocation = "/Music/OldFolder/song.flac",
                fileName = "song.flac",
            ),
        )
        db.songDao().upsert(
            listOf(
                songEntity(id = 900L, canonicalLocation = "/Music/NewFolder/song.flac", fileName = "song.flac"),
            ),
        )

        reconciler().runReconcile()

        assertNull(
            "a moved file with no live song at its stored path must still remap via the fingerprint tier",
            db.enrichmentDao().findBySongId(500L),
        )
        val remapped = db.enrichmentDao().findBySongId(900L)
        assertNotNull(remapped)
        assertNull(remapped!!.orphanedSinceMs)
    }

    @Test
    fun `(gc5) the fingerprint tier's reverse-ambiguity guard still fires for null-path orphans -- unchanged by Gate C`() = runBlocking {
        // Identical to case (c) below except explicit about the Gate C
        // no-op: both the orphan and both live songs carry no stored path,
        // so the path tier is a complete pass-through and the existing
        // reverse-ambiguity guard is the ONLY thing deciding this case,
        // exactly as before Gate C.
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, canonicalLocation = null, fileName = null))
        db.songDao().upsert(
            listOf(
                songEntity(id = 901L),
                songEntity(id = 902L),
            ),
        )

        reconciler(now = { 10_000_000L }).runReconcile()

        assertNull(db.enrichmentDao().findBySongId(901L))
        assertNull(db.enrichmentDao().findBySongId(902L))
        val stillOrphaned = db.enrichmentDao().findBySongId(500L)
        assertNotNull(
            "Gate C must not disturb the pre-existing reverse-ambiguity guard for a null-path orphan",
            stillOrphaned,
        )
        assertEquals(10_000_000L, stillOrphaned!!.orphanedSinceMs)
    }

    // =========================================================================
    // (c) Reverse-ambiguity — two live songs share the fingerprint — the
    // orphan is NOT remapped, its clock IS SET, and (the key divergence from
    // loudness) the row is RETAINED, never deleted.
    // =========================================================================

    @Test
    fun `(c) reverse-ambiguity (two live songs sharing the fingerprint) -- orphan stays orphaned, clocked, RETAINED not deleted`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L))
        db.songDao().upsert(
            listOf(
                songEntity(id = 901L),
                songEntity(id = 902L),
            ),
        )

        reconciler(now = { 10_000_000L }).runReconcile()

        assertNull(db.enrichmentDao().findBySongId(901L))
        assertNull(db.enrichmentDao().findBySongId(902L))
        val stillOrphaned = db.enrichmentDao().findBySongId(500L)
        assertNotNull(
            "unlike LoudnessAnchorReconciler, an ambiguous orphan must be RETAINED (only clocked), " +
                "never deleted -- the backup blob is irreplaceable (INV-AL-2)",
            stillOrphaned,
        )
        assertEquals(10_000_000L, stillOrphaned!!.orphanedSinceMs)
        assertEquals("backup-bytes", String(stillOrphaned.backupTagBlob!!))
    }

    // =========================================================================
    // (d) Genuinely-dead orphan — no live song shares its fingerprint at all
    // — retained + clocked on first pass, NOT deleted (the loudness
    // reconciler's own equivalent test deletes here; this is the divergence).
    // =========================================================================

    @Test
    fun `(d) an orphan matching no live song at all is RETAINED with its clock set on the first pass -- never deleted on first sight`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, fingerprint = "deleted song|artist|180000"))
        db.songDao().upsert(listOf(songEntity(id = 1L, title = "Unrelated Song")))

        reconciler(now = { 10_000_000L }).runReconcile()

        val row = db.enrichmentDao().findBySongId(500L)
        assertNotNull("a genuinely-dead orphan must survive its first reconcile pass", row)
        assertEquals(10_000_000L, row!!.orphanedSinceMs)
    }

    // =========================================================================
    // Sync with no orphans is a no-op.
    // =========================================================================

    @Test
    fun `an already-correctly-keyed row is untouched, no orphan clock, no eviction`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L)))
        db.enrichmentDao().upsert(enrichmentRow(songId = 1L))

        reconciler().runReconcile()

        val row = db.enrichmentDao().findBySongId(1L)
        assertNotNull(row)
        assertNull(row!!.orphanedSinceMs)
    }

    @Test
    fun `an empty library (no live songs yet) is a no-op -- never wipes or clocks the store`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L))

        reconciler().runReconcile()

        val row = db.enrichmentDao().findBySongId(500L)
        assertNotNull("an empty live-song snapshot must never touch existing enrichment rows", row)
        assertNull("must not even be clocked against an empty snapshot", row!!.orphanedSinceMs)
    }

    // =========================================================================
    // (e1)/(e2)/(e3) — time-based eviction lifecycle (INV-AL-2).
    // =========================================================================

    @Test
    fun `(e1) an orphan clocked less than 5 days ago is retained by a later eviction pass`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, fingerprint = "dead|song|180000"))
        db.songDao().upsert(listOf(songEntity(id = 1L, title = "Unrelated")))

        val clockStart = 10_000_000_000L
        val oneDayMs = 24L * 60 * 60 * 1000
        // First pass clocks the orphan.
        reconciler(now = { clockStart }).runReconcile()
        assertEquals(clockStart, db.enrichmentDao().findBySongId(500L)!!.orphanedSinceMs)

        // A later pass, only 1 day after the clock started -- well inside the
        // 5-day grace window.
        reconciler(now = { clockStart + oneDayMs }).runReconcile()

        assertNotNull(
            "an orphan clocked under 5 days ago must survive a later eviction pass",
            db.enrichmentDao().findBySongId(500L),
        )
    }

    @Test
    fun `(e2) an orphan clocked more than 5 days ago is evicted`() = runBlocking {
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, fingerprint = "dead|song|180000"))
        db.songDao().upsert(listOf(songEntity(id = 1L, title = "Unrelated")))

        val clockStart = 10_000_000_000L
        val sixDaysMs = 6L * 24 * 60 * 60 * 1000
        reconciler(now = { clockStart }).runReconcile()
        assertNotNull(db.enrichmentDao().findBySongId(500L))

        // A later pass, 6 days after the clock started -- past the 5-day
        // grace window, and the song is STILL not live.
        reconciler(now = { clockStart + sixDaysMs }).runReconcile()

        assertNull(
            "an orphan clocked over 5 days ago, still not live, must be evicted",
            db.enrichmentDao().findBySongId(500L),
        )
    }

    @Test
    fun `(e3) a re-attach clears the clock -- a later re-orphan gets a FRESH window, not the stale one`() = runBlocking {
        // First: the orphan re-attaches to a live song (clock cleared). An
        // UNRELATED live song (id=1L) stays present throughout so the
        // reconciler's own empty-snapshot early-return never fires below.
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L))
        db.songDao().upsert(listOf(songEntity(id = 900L), songEntity(id = 1L, title = "Unrelated")))
        val clockStart = 10_000_000_000L
        reconciler(now = { clockStart }).runReconcile()
        val reattached = db.enrichmentDao().findBySongId(900L)!!
        assertNull("re-attach must clear the clock", reattached.orphanedSinceMs)

        // Now the live song vanishes again (a second, later churn event) --
        // remove ONLY the songs row that owns the enrichment row under test,
        // re-running at a MUCH later time. If the clock were somehow still
        // the OLD clockStart value, it would already read as aged past 5
        // days at this later time and evict immediately; a FRESH clock must
        // not.
        db.songDao().deleteMediaStoreById(900L)
        val muchLater = clockStart + (6L * 24 * 60 * 60 * 1000)
        reconciler(now = { muchLater }).runReconcile()

        val reorphaned = db.enrichmentDao().findBySongId(900L)
        assertNotNull(
            "a freshly re-orphaned row must survive an eviction pass at a time that would have " +
                "evicted it under the STALE (pre-re-attach) clock -- proving the window truly restarted",
            reorphaned,
        )
        assertEquals(muchLater, reorphaned!!.orphanedSinceMs)
    }

    // =========================================================================
    // Veritas Gate 2 [P0] fix — clearOrphanedSinceForLiveRows. A row's stale
    // orphan clock must clear via ANY re-attach path (this reconciler's own
    // remap, TagWriteBackOrchestrator.rebind's re-key, or a same-songId
    // resurrection), not only this reconciler's own remap step 4.
    // =========================================================================

    @Test
    fun `(P0 fix) a stale orphan clock on a row CURRENTLY live at its songId is cleared by the next reconcile pass`() = runBlocking {
        db.songDao().upsert(listOf(songEntity(id = 1L)))
        // A row already keyed at the SAME songId as the live song, carrying
        // a stale clock left behind by some OTHER re-attach path (e.g.
        // TagWriteBackOrchestrator.rebind's re-key) that never went through
        // this reconciler's own remap step at all.
        db.enrichmentDao().upsert(enrichmentRow(songId = 1L, orphanedSinceMs = 5_000L))

        reconciler().runReconcile()

        val row = db.enrichmentDao().findBySongId(1L)
        assertNotNull(row)
        assertNull(
            "a row currently live at its songId must never carry a stale orphan clock -- " +
                "clearOrphanedSinceForLiveRows must clear it even though this reconciler's own " +
                "remap step never touched this row",
            row!!.orphanedSinceMs,
        )
    }

    @Test
    fun `(P0 fix) full sequence -- orphaned+clocked at T0, resurrected at the same songId clears the clock, later genuinely re-orphaned gets a FRESH clock and is not prematurely evicted`() = runBlocking {
        val clockT0 = 10_000_000_000L
        val oneDayMs = 24L * 60 * 60 * 1000
        val fourDaysMs = 4L * oneDayMs

        // T0: songId=500 orphaned (no live song shares its fingerprint); an
        // unrelated live song stays present throughout so the empty-snapshot
        // early-return never fires.
        db.enrichmentDao().upsert(enrichmentRow(songId = 500L, fingerprint = "dead|song|180000"))
        db.songDao().upsert(listOf(songEntity(id = 1L, title = "Unrelated Song")))
        reconciler(now = { clockT0 }).runReconcile()
        assertEquals(clockT0, db.enrichmentDao().findBySongId(500L)!!.orphanedSinceMs)

        // Resurrection: songId 500 becomes live again WITHOUT going through
        // this reconciler's own remap path -- inserted directly at the SAME
        // id the enrichment row is already keyed to (a rebind/re-key that
        // landed the song back at its old id, or a plain re-scan
        // resurrection).
        db.songDao().upsert(listOf(songEntity(id = 500L, title = "Resurrected", fileSize = 40_000_000L)))
        reconciler(now = { clockT0 + oneDayMs }).runReconcile()
        val resurrected = db.enrichmentDao().findBySongId(500L)
        assertNotNull(resurrected)
        assertNull("resurrection at the same songId must clear the stale clock", resurrected!!.orphanedSinceMs)

        // Genuinely re-orphaned later, at T_new -- 8 days after T0 (well past
        // the 5-day window measured from T0), but this must NOT be evicted
        // this same pass because the clock restarts fresh at T_new.
        db.songDao().deleteMediaStoreById(500L)
        val tNew = clockT0 + fourDaysMs + fourDaysMs
        reconciler(now = { tNew }).runReconcile()

        val reorphaned = db.enrichmentDao().findBySongId(500L)
        assertNotNull(
            "must survive the SAME pass that re-orphans it -- eviction only fires against rows " +
                "already clocked BEFORE this pass began",
            reorphaned,
        )
        assertEquals(
            "the re-orphan clock must be FRESH (tNew), never the stale T0 value",
            tNew,
            reorphaned!!.orphanedSinceMs,
        )

        // One more pass, still within 5 days of the FRESH clock (tNew) --
        // proves no premature eviction under the new clock, even though it
        // is now well past 5 days since the ORIGINAL T0 episode.
        reconciler(now = { tNew + fourDaysMs }).runReconcile()
        assertNotNull(
            "under the stale T0 clock this would already be long evicted; under the correct " +
                "FRESH tNew clock it is still within the 5-day grace window",
            db.enrichmentDao().findBySongId(500L),
        )
    }

    // =========================================================================
    // (f) .drop(1) subscription discipline — mirrors
    // LoudnessAnchorReconcilerTest's own test (f) exactly.
    // =========================================================================

    @Test
    fun `(f) scanGeneration does not fire on subscription and fires once per increment`() =
        runTest(UnconfinedTestDispatcher()) {
            val scanFlow = MutableStateFlow(0L)
            var reconcileCallCount = 0

            val reconciler = object : EnrichmentAnchorReconciler(
                scanGeneration = scanFlow,
                songDao = db.songDao(),
                enrichmentDao = db.enrichmentDao(),
                reconcilerScope = backgroundScope,
            ) {
                override suspend fun runReconcile() {
                    reconcileCallCount++
                }
            }

            reconciler.start()
            advanceUntilIdle()

            assertEquals(
                "Subscription alone must NOT trigger runReconcile (.drop(1) regression guard)",
                0,
                reconcileCallCount,
            )

            scanFlow.value = 1L
            advanceUntilIdle()

            assertEquals(
                "First scanGeneration increment must trigger exactly one runReconcile call",
                1,
                reconcileCallCount,
            )

            scanFlow.value = 2L
            advanceUntilIdle()

            assertEquals(
                "Second scanGeneration increment must trigger exactly one additional call",
                2,
                reconcileCallCount,
            )
        }
}
