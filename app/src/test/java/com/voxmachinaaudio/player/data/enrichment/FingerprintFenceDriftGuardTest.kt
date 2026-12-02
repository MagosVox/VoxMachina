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
import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestratorClosedFenceTest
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
import java.io.File

/**
 * Fence drift guard (Rite of the Closed Fence G1, reshaped by the Rite of the Whole Fence,
 * `memory/completed/campaign_rite_of_the_whole_fence.md` §2, §5, §6 I1-I3).
 *
 * The fingerprint fence is the tagger's map ([TaglibTagKind.KIND_BY_MIME_TYPE]) minus the
 * write-back policy set (`TagWriteBackOrchestrator.FENCED_WRITE_MIME_TYPES`, private, read by
 * reflection). [FingerprintCandidateDao] restates it as a SQL `IN` list twice (candidate query
 * and count), because a Room `@Query` cannot read a Kotlin map.
 *
 * Textually: each `@Query`'s string literals are joined (comment lines dropped) into its SQL,
 * and every `LOWER(songs.mimeType) IN (...)` list in it is read to its first `)`. The WavPack
 * third guard's list is the one followed by `AND songs.compressionType IS NULL`; the other is
 * the admission list. Both admission lists must equal the map's keys minus the policy set, in
 * both directions, and the map and the policy set must be disjoint. [fenceDrift] holds the
 * comparison; the bite tests feed it drifted inputs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FingerprintFenceDriftGuardTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun policyMimes(): Set<String> {
        val field = TagWriteBackOrchestrator::class.java.getDeclaredField("FENCED_WRITE_MIME_TYPES")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(null) as Set<String>
    }

    private fun song(id: Long, mimeType: String?, compressionType: String? = null): SongEntity = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist",
        album = "Album",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = mimeType,
        fileSize = 40_000_000L,
        compressionType = compressionType,
    )

    // ---- Behavioural (Room in-memory) ----

    @Test
    fun `both queries admit exactly the probed MIMEs the Kotlin predicate admits`() = runBlocking {
        // "PCM" is SYNTHETIC (WavpackExtractor writes only "WVDSD"; WavPack-PCM rows are null and
        // fenced by the third guard): it clears that guard so the IN list itself is what is tested.
        val probes: List<String?> = TagWriteBackOrchestratorClosedFenceTest.PROBE_MIMES + listOf<String?>(null)
        val rows = probes.mapIndexed { i, mime -> song(1_000L + i, mime, compressionType = "PCM") }
        db.songDao().upsert(rows)
        val dao = db.fingerprintCandidateDao()

        val expected = rows.filter { TagWriteBackOrchestrator.isFingerprintableFormat(it.mimeType) }.map { it.id }.toSet()
        val candidates = dao.fingerprintCandidates(limit = 1_000).map { it.id }.toSet()
        for (row in rows) {
            assertEquals("${row.mimeType}: SQL and Kotlin predicate must agree", row.id in expected, row.id in candidates)
        }
        assertEquals("the count query must agree", expected.size, dao.countFingerprintCandidates())
        assertEquals("every map key and its uppercase is admitted", 2 * TaglibTagKind.KIND_BY_MIME_TYPE.size, expected.size)
    }

    // ---- Textual ----

    private fun daoSource(): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
        return File(root, "com/voxmachinaaudio/player/data/enrichment/FingerprintCandidateDao.kt").readText()
    }

    /** One `@Query`'s SQL: its string literals joined, `//` comment lines dropped. */
    private fun querySqls(source: String): List<String> {
        val sqls = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = source.indexOf("@Query(", from)
            if (start < 0) break
            val end = source.indexOf("fun ", start)
            check(end > start) { "no function after @Query at $start" }
            val body = source.substring(start, end).lines()
                .filterNot { it.trimStart().startsWith("//") }
                .joinToString("\n")
            sqls += Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(body).joinToString("") { it.groupValues[1] }
            from = end
        }
        return sqls
    }

    private class MimeLists(val admission: List<Set<String>>, val wavpackGuard: List<Set<String>>)

    /** Every `LOWER(songs.mimeType) IN (` list in [sql], each read to its first `)`, split by role. */
    private fun mimeLists(sql: String): MimeLists {
        val opener = Regex("""LOWER\(songs\.mimeType\)\s+IN\s*\(""")
        val admission = mutableListOf<Set<String>>()
        val wavpack = mutableListOf<Set<String>>()
        for (m in opener.findAll(sql)) {
            val open = m.range.last + 1
            val close = sql.indexOf(')', open)
            check(close >= open) { "unterminated IN list at $open" }
            val members = Regex("'([^']*)'").findAll(sql.substring(open, close)).map { it.groupValues[1] }.toSet()
            if (sql.substring(close + 1).trimStart().startsWith("AND songs.compressionType IS NULL")) {
                wavpack += members
            } else {
                admission += members
            }
        }
        return MimeLists(admission, wavpack)
    }

    /** Admission lists of the DAO's queries, one per query, in source order. */
    private fun admissionLists(source: String): List<Set<String>> = querySqls(source).map { sql ->
        val lists = mimeLists(sql)
        assertEquals("one admission IN list per query", 1, lists.admission.size)
        assertEquals("one WavPack-guard IN list per query", 1, lists.wavpackGuard.size)
        lists.admission.single()
    }

    /** Every way [sqlLists] drifts from the map's keys minus [policy]; empty when whole. */
    private fun fenceDrift(keys: Set<String>, policy: Set<String>, sqlLists: List<Set<String>>): List<String> {
        val problems = mutableListOf<String>()
        val overlap = keys intersect policy
        if (overlap.isNotEmpty()) problems += "map keys and policy set share $overlap"
        if (sqlLists.size != 2) problems += "expected 2 SQL copies, found ${sqlLists.size}"
        val admitted = keys - policy
        for ((i, list) in sqlLists.withIndex()) {
            val missing = admitted - list
            val extra = list - admitted
            if (missing.isNotEmpty()) problems += "copy $i is missing $missing"
            if (extra.isNotEmpty()) problems += "copy $i carries extra $extra"
        }
        return problems
    }

    @Test
    fun `the SQL of both queries is parsed and each WavPack guard list is the two WavPack MIMEs`() {
        val sqls = querySqls(daoSource())
        assertEquals("FingerprintCandidateDao carries two queries (candidates + count)", 2, sqls.size)
        assertTrue(sqls[0].startsWith("SELECT songs.*"))
        assertTrue(sqls[1].startsWith("SELECT COUNT(*)"))
        for (sql in sqls) {
            assertEquals(listOf(setOf("audio/x-wavpack", "audio/wavpack")), mimeLists(sql).wavpackGuard)
        }
    }

    @Test
    fun `both SQL admission lists equal the map keys minus the policy set, and the two sets are disjoint`() {
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys
        assertEquals(emptyList<String>(), fenceDrift(keys, policyMimes(), admissionLists(daoSource())))
    }

    @Test
    fun `the guard bites - a copy missing a key or carrying an extra MIME is detected, in either copy`() {
        val source = daoSource()
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys
        val policy = policyMimes()
        val opener = "LOWER(songs.mimeType) IN (\" +"
        val first = source.indexOf(opener)
        val second = source.indexOf(opener, first + 1)
        assertTrue("two admission lists located", first > 0 && second > first)

        // In memory only: drop the list's last member (the one before the single `)`) from the count copy.
        val missing = source.substring(0, second) +
            source.substring(second).replaceFirst(",'audio/ape'\"", "\"")
        val missingProblems = fenceDrift(keys, policy, admissionLists(missing))
        assertEquals(listOf("copy 1 is missing [audio/ape]"), missingProblems)

        // In memory only: add an unwritable member to the candidate copy.
        val extra = source.substring(0, first + opener.length) + "\"'audio/x-matroska',\" + " +
            source.substring(first + opener.length)
        assertEquals(listOf("copy 0 carries extra [audio/x-matroska]"), fenceDrift(keys, policy, admissionLists(extra)))

        // In memory only: add a policy member to the count copy.
        val policyExtra = source.substring(0, second + opener.length) + "\"'audio/wav',\" + " +
            source.substring(second + opener.length)
        assertEquals(listOf("copy 1 carries extra [audio/wav]"), fenceDrift(keys, policy, admissionLists(policyExtra)))

        // In memory only: drop a member from the candidate copy.
        val firstMissing = source.substring(0, first) + source.substring(first).replaceFirst("'audio/mpeg',", "")
        assertEquals(listOf("copy 0 is missing [audio/mpeg]"), fenceDrift(keys, policy, admissionLists(firstMissing)))
    }

    @Test
    fun `the guard bites - a map key that is also a policy MIME is detected`() {
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys + "audio/wav"
        val policy = policyMimes()
        val problems = fenceDrift(keys, policy, admissionLists(daoSource()))
        assertEquals(listOf("map keys and policy set share [audio/wav]"), problems)
    }

    @Test
    fun `the parser does not take the WavPack guard's IN list for an admission list`() {
        // In memory only: an admission list ending in a single `)` with the WavPack guard right after.
        val sql = "WHERE LOWER(songs.mimeType) IN ('audio/flac') " +
            "AND NOT (songs.mimeType IS NOT NULL AND LOWER(songs.mimeType) IN " +
            "('audio/x-wavpack','audio/wavpack') AND songs.compressionType IS NULL)"
        val lists = mimeLists(sql)
        assertEquals(listOf(setOf("audio/flac")), lists.admission)
        assertEquals(listOf(setOf("audio/x-wavpack", "audio/wavpack")), lists.wavpackGuard)
    }
}
