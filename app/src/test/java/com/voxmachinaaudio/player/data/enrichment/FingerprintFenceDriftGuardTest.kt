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
 * reflection). The DAOs restate it as one shared SQL constant, `WRITABLE_FORMAT_FENCE_SQL`,
 * used by five statements (two AcoustID queries; three Discogs: admission, count and
 * withdrawal), because a Room `@Query` cannot read a Kotlin map.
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

    private fun source(relative: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
        return File(root, "com/voxmachinaaudio/player/data/enrichment/$relative").readText()
    }

    private val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** String literals of [text] joined, `//` comment lines dropped. */
    private fun joinLiterals(text: String): String =
        literal.findAll(text.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n"))
            .joinToString("") { it.groupValues[1] }

    /** Every `const val NAME = "..." + "..."` in [text], as joined SQL, by name. */
    private fun sqlConstants(text: String): Map<String, String> =
        Regex("""const val (\w+)\s*=""").findAll(text).associate { m ->
            val start = m.range.last + 1
            val end = Regex("""\r?\n[ \t]*\r?\n""").find(text, start)?.range?.first ?: text.length
            m.groupValues[1] to joinLiterals(text.substring(start, end))
        }

    /** The SQL of every `@Query` in [text], a named SQL constant from [constants] substituted where used. */
    private fun querySqls(text: String, constants: Map<String, String>): List<String> {
        val sqls = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = text.indexOf("@Query(", from)
            if (start < 0) break
            val end = text.indexOf("fun ", start)
            check(end > start) { "no function after @Query at $start" }
            var body = text.substring(start, end).lines()
                .filterNot { it.trimStart().startsWith("//") }
                .joinToString("\n")
            for ((name, sql) in constants) body = body.replace(Regex("""\b$name\b"""), "\"" + sql + "\"")
            sqls += joinLiterals(body)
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

    /**
     * The admission list of every statement that applies the write fence: the two AcoustID queries
     * and the Discogs admission, count and withdrawal, whether the list is written in the query or
     * comes from a shared SQL constant.
     */
    private fun fenceStatementLists(): List<Set<String>> {
        val files = listOf(
            "FingerprintCandidateDao.kt",
            "discogs/DiscogsAdmissionCandidateDao.kt",
            "discogs/PendingDiscogsEnrichmentDao.kt",
        ).map { source(it) }
        val constants = files.fold(emptyMap<String, String>()) { acc, text -> acc + sqlConstants(text) }
            .filterValues { "LOWER(songs.mimeType) IN" in it }
        return files.flatMap { querySqls(it, constants) }
            .filter { "LOWER(songs.mimeType) IN" in it }
            .map { sql ->
                val lists = mimeLists(sql)
                assertEquals("one admission IN list per fenced statement", 1, lists.admission.size)
                assertEquals("one WavPack-guard IN list per fenced statement", 1, lists.wavpackGuard.size)
                lists.admission.single()
            }
    }

    /** Every way [sqlLists] drifts from the map's keys minus [policy]; empty when whole. */
    private fun fenceDrift(keys: Set<String>, policy: Set<String>, sqlLists: List<Set<String>>, expectedCopies: Int): List<String> {
        val problems = mutableListOf<String>()
        val overlap = keys intersect policy
        if (overlap.isNotEmpty()) problems += "map keys and policy set share $overlap"
        if (sqlLists.size != expectedCopies) problems += "expected $expectedCopies fenced statements, found ${sqlLists.size}"
        val admitted = keys - policy
        for ((i, list) in sqlLists.withIndex()) {
            val missing = admitted - list
            val extra = list - admitted
            if (missing.isNotEmpty()) problems += "statement $i is missing $missing"
            if (extra.isNotEmpty()) problems += "statement $i carries extra $extra"
        }
        return problems
    }

    @Test
    fun `every fenced statement's admission list equals the map keys minus the policy set, and the two sets are disjoint`() {
        // Two AcoustID queries (candidates, count) and three Discogs statements (admission, count, withdrawal).
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys
        assertEquals(emptyList<String>(), fenceDrift(keys, policyMimes(), fenceStatementLists(), expectedCopies = 5))
    }

    @Test
    fun `the guard bites - a missing key, an extra MIME, a policy MIME and a wrong statement count are detected`() {
        val keys = TaglibTagKind.KIND_BY_MIME_TYPE.keys
        val policy = policyMimes()
        val whole = keys - policy
        val lists = List(5) { whole }
        assertEquals(emptyList<String>(), fenceDrift(keys, policy, lists, 5))
        assertEquals(listOf("statement 1 is missing [audio/ape]"), fenceDrift(keys, policy, lists.toMutableList().also { it[1] = whole - "audio/ape" }, 5))
        assertEquals(listOf("statement 0 carries extra [audio/x-matroska]"), fenceDrift(keys, policy, lists.toMutableList().also { it[0] = whole + "audio/x-matroska" }, 5))
        assertEquals(listOf("statement 4 carries extra [audio/wav]"), fenceDrift(keys, policy, lists.toMutableList().also { it[4] = whole + "audio/wav" }, 5))
        assertEquals(listOf("expected 5 fenced statements, found 4"), fenceDrift(keys, policy, lists.drop(1), 5))
        assertEquals(listOf("map keys and policy set share [audio/wav]"), fenceDrift(keys + "audio/wav", policy, lists, 5).take(1))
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
