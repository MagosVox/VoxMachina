package com.voxmachinaaudio.player.data.db

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tripwire over every Room `@Query` that returns a collection.
 *
 * A list read made outside a transaction, whose result spans more than one cursor window (about
 * 2 MB), refills the window as it is consumed; if a concurrent write shrinks the result between
 * refills, the read can crash. Each such read is therefore paged by key (see `drainKeyset` in
 * `KeysetDrain.kt`), and every other collection read is either `LIMIT`ed or listed below in
 * [CLEARED_READS] with the reason its result can never outgrow one window or never shrink mid-read.
 *
 * Adding a collection `@Query` without a `LIMIT` fails this test until it is paged or cleared; an
 * allowlist entry whose function is gone, or now has a `LIMIT`, also fails so the list cannot rot.
 * A `LIMIT` inside a subquery (song- or group-counted keyset pages) is accepted and trusted to review.
 */
class UnboundedListQueryTripwireTest {

    /** One `@Query`-annotated function found in a source text. */
    private data class QueryRead(
        val file: String,
        val dao: String,
        val function: String,
        val returnType: String,
        val sql: String,
    ) {
        val key: String get() = "$dao.$function"
        val isCollection: Boolean get() = COLLECTION_TYPE.containsMatchIn(returnType)
        val hasLimit: Boolean get() = LIMIT_WORD.containsMatchIn(sql)
    }

    @Test
    fun everyCollectionQueryIsLimitedOrCleared() {
        val reads = scanTree(mainSourceRoot())
        assertTrue("scanner found no @Query functions; the source root is wrong", reads.size > 350)
        val problems = problemsFor(reads, CLEARED_READS)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun tripwireFlagsAnUnpagedListRead() {
        val fake = """
            package fake

            @Dao
            interface FakeSongDao {
                @Query("SELECT * FROM songs")
                fun all(): List<SongEntity>

                @Query(
                    ${"\"\"\""}
                    SELECT id FROM songs
                    WHERE id > :afterId
                    ${"\"\"\""}
                )
                suspend fun ids(afterId: Long): Flow<List<Long>>
            }
        """.trimIndent()
        val problems = problemsFor(scanText("Fake.kt", fake), emptySet())
        assertEquals(problems.joinToString("\n"), 2, problems.size)
        assertTrue(problems[0], "Fake.kt" in problems[0] && "FakeSongDao.all" in problems[0])
        assertTrue(problems[0], "drainKeyset" in problems[0] && "allowlist" in problems[0])
        assertTrue(problems[1], "FakeSongDao.ids" in problems[1])
    }

    @Test
    fun tripwireFlagsSameLineAnnotationBindNamedLimitAndMultiLineReturn() {
        val fake = """
            interface FakeDao {
                @Transaction @Query("SELECT * FROM songs")
                fun a(): List<SongEntity>

                @Query("SELECT * FROM songs WHERE id > :limit")
                fun b(limit: Int): List<SongEntity>

                @Query("SELECT * FROM songs")
                fun c(): Flow<
                    List<SongEntity>>
            }
        """.trimIndent()
        val reads = scanText("Fake.kt", fake)
        assertEquals(3, reads.size)
        val problems = problemsFor(reads, emptySet())
        assertEquals(problems.joinToString("\n"), 3, problems.size)
    }

    @Test
    fun tripwireFlagsOverloadedKeys() {
        val fake = """
            interface FakeDao {
                @Query("SELECT * FROM songs")
                fun a(): List<SongEntity>

                @Query("SELECT * FROM songs WHERE id = :id")
                fun a(id: Long): List<SongEntity>
            }
        """.trimIndent()
        val problems = problemsFor(scanText("Fake.kt", fake), setOf("FakeDao.a"))
        assertEquals(problems.joinToString("\n"), 1, problems.size)
        assertTrue(problems[0], "Overloaded" in problems[0])
    }

    @Test
    fun tripwirePassesLimitedScalarAndAllowlistedReads() {
        val fake = """
            interface FakeDao {
                @Query("SELECT * FROM songs WHERE id > :a ORDER BY id limit :n")
                fun page(a: Long, n: Int): List<SongEntity>

                @Query("SELECT COUNT(*) FROM songs")
                fun count(): Int

                @Query("SELECT * FROM songs WHERE id = :id")
                fun one(id: Long): SongEntity?

                @Query("SELECT * FROM roots")
                fun roots(): List<RootEntity>
            }
        """.trimIndent()
        val reads = scanText("Fake.kt", fake)
        assertEquals(4, reads.size)
        assertTrue(problemsFor(reads, setOf("FakeDao.roots")).isEmpty())
    }

    @Test
    fun tripwireFlagsStaleAllowlistEntries() {
        val fake = """
            interface FakeDao {
                @Query("SELECT * FROM roots LIMIT 5")
                fun roots(): List<RootEntity>
            }
        """.trimIndent()
        val problems = problemsFor(scanText("Fake.kt", fake), setOf("FakeDao.roots", "FakeDao.gone"))
        assertEquals(problems.joinToString("\n"), 2, problems.size)
        assertTrue(problems.any { "FakeDao.roots" in it && "LIMIT" in it })
        assertTrue(problems.any { "FakeDao.gone" in it && "no longer exists" in it })
    }

    /**
     * TA1 (what tested): Scans every @Query in main source; no query on enrichment_records or
     *   sidecar_art_backup selects * or the bare payload column.
     *
     * TA2 (user-observable): The app does not close after a library scan or on opening a song with a large
     *   backup.
     *
     * TA3 (semantics): Local contract: a row with a payload can exceed one CursorWindow, so no row read
     *   carries it.
     */
    @Test
    fun noQueryOnAPayloadTableSelectsThePayload() {
        val reads = scanTree(mainSourceRoot())
        val onTables = reads.filter { PAYLOAD_TABLE.containsMatchIn(sqlTextOf(it)) }
        assertTrue("scanner found no queries on the payload tables", onTables.size > 10)
        val problems = payloadProblemsFor(reads)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /**
     * TA1 (what tested): Feeds the rule queries that select * or a payload column, the former single-row
     *   read among them; each is flagged.
     *
     * TA2 (user-observable): A change that would bring the crash back fails the build before a listener
     *   meets it.
     *
     * TA3 (semantics): Local contract: the rule must be able to fail.
     */
    @Test
    fun payloadRuleFlagsStarAndBarePayloadColumn() {
        val rejected = listOf(
            "SELECT * FROM enrichment_records WHERE songId = :songId",
            "SELECT * FROM sidecar_art_backup WHERE parentDocId = :parentDocId",
            "SELECT backupTagBlob FROM enrichment_records WHERE songId = :songId",
            "SELECT songId, backupTagBlob AS blob FROM enrichment_records LIMIT 1",
            "SELECT backupArtBytes FROM sidecar_art_backup LIMIT 1",
            "SELECT er.* FROM enrichment_records er INNER JOIN songs s ON s.id = er.songId",
            "SELECT er.backupTagBlob FROM enrichment_records er",
            "SELECT songId, * FROM enrichment_records",
            "SELECT s.id FROM songs s WHERE s.id IN (SELECT backupTagBlob FROM enrichment_records)",
        )
        for (sql in rejected) assertEquals(sql, 1, payloadProblemsFor(scanText("Fake.kt", fakeDao(sql))).size)
    }

    /**
     * TA1 (what tested): Feeds the rule counts, length, substr, IS NULL tests, writes and other tables;
     *   none is flagged.
     *
     * TA2 (user-observable): None directly; it keeps the guard from blocking the reads and writes that
     *   revert and history need.
     *
     * TA3 (semantics): Local contract: bounded uses of a payload column are lawful.
     */
    @Test
    fun payloadRuleAcceptsMetadataAndPieceForms() {
        val accepted = listOf(
            "SELECT COUNT(*) FROM enrichment_records",
            "SELECT length(backupTagBlob) FROM enrichment_records WHERE songId = :songId",
            "SELECT substr(backupTagBlob, :start, :count) FROM enrichment_records WHERE songId = :songId LIMIT 1",
            "SELECT substr(backupArtBytes, :start, :count) FROM sidecar_art_backup LIMIT 1",
            "SELECT songId, (backupTagBlob IS NOT NULL) AS hasBackup FROM enrichment_records",
            "SELECT songId FROM enrichment_records WHERE backupTagBlob IS NULL",
            "UPDATE enrichment_records SET backupTagBlob = :blob WHERE songId = :songId",
            "DELETE FROM enrichment_records WHERE songId = :songId",
            "SELECT * FROM songs",
        )
        for (sql in accepted) {
            val reads = scanText("Fake.kt", fakeDao(sql))
            assertEquals(sql, 1, reads.size)
            assertEquals(sql, emptyList<String>(), payloadProblemsFor(reads))
        }
    }

    private fun fakeDao(sql: String) = "interface FakeDao {\n    @Query(\"$sql\")\n    suspend fun read(): Long?\n}\n"

    /** The SQL of a read: its annotation's string literals, joined. */
    private fun sqlTextOf(read: QueryRead): String =
        STRING_LITERAL.findAll(read.sql).joinToString("") { it.groupValues[1].ifEmpty { it.groupValues[2] } }

    /**
     * Queries on a table holding an unbounded payload that would put it in a row: a selected `*`, or
     * the payload column other than through `length`, `substr` or an `IS [NOT] NULL` test.
     */
    private fun payloadProblemsFor(reads: List<QueryRead>): List<String> = reads.mapNotNull { read ->
        val sql = sqlTextOf(read)
        if (!PAYLOAD_TABLE.containsMatchIn(sql)) return@mapNotNull null
        val bad = SELECT_LIST.findAll(sql).map { it.groupValues[1] }.any { list ->
            val rest = list.replace(BOUNDED_USE, " ")
            PAYLOAD_COLUMN.containsMatchIn(rest) || STAR_ITEM.containsMatchIn(rest)
        }
        if (!bad) null else "${read.file}: ${read.key} selects a payload into a row: $sql"
    }

    private fun problemsFor(reads: List<QueryRead>, allowlist: Set<String>): List<String> {
        val out = mutableListOf<String>()
        for (read in reads) {
            if (!read.isCollection || read.hasLimit || read.key in allowlist) continue
            out += "${read.file}: ${read.key} returns ${read.returnType} with no LIMIT. " +
                "Fix: page it through drainKeyset, or add it to the allowlist with its reason."
        }
        val collections = reads.filter { it.isCollection }
        for ((key, group) in collections.groupBy { it.key }) {
            if (group.size > 1) {
                out += "Overloaded read $key appears ${group.size} times (${group.joinToString { it.file }}): " +
                    "the allowlist keys on DaoName.functionName. Fix: rename one overload."
            }
        }
        val byKey = collections.associateBy { it.key }
        for (entry in allowlist.sorted()) {
            val read = byKey[entry]
            if (read == null) {
                out += "Stale allowlist entry $entry: the function no longer exists or no longer " +
                    "returns a collection. Fix: remove the entry."
            } else if (read.hasLimit) {
                out += "Stale allowlist entry $entry (${read.file}): the query now has a LIMIT. " +
                    "Fix: remove the entry."
            }
        }
        return out
    }

    private fun mainSourceRoot(): File =
        listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private fun scanTree(root: File): List<QueryRead> {
        val base = root.canonicalFile
        val reads = mutableListOf<QueryRead>()
        for (file in root.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val rel = file.canonicalFile.relativeTo(base).path.replace('\\', '/')
            val text = file.readText(Charsets.UTF_8)
            val parsed = scanText(rel, text)
            val codeLines = text.lines().count { line ->
                val s = line.trimStart()
                val at = s.indexOf("@Query(")
                at >= 0 && !s.startsWith("*") && !s.startsWith("//") && !s.startsWith("/*") &&
                    !s.substring(0, at).contains("//") && !s.substring(0, at).contains("\"")
            }
            assertEquals("$rel: lines containing @Query( do not match the reads the scanner parsed", codeLines, parsed.size)
            reads += parsed
        }
        return reads
    }

    /** Finds every line-leading `@Query(...)` and the function that follows it. */
    private fun scanText(path: String, text: String): List<QueryRead> {
        val reads = mutableListOf<QueryRead>()
        for (m in QUERY_START.findAll(text)) {
            val annEnd = skipBalanced(text, m.range.last + 1)
            val sql = text.substring(m.range.first, annEnd)
            val fn = FUN_HEAD.find(text, annEnd) ?: continue
            val paramsEnd = skipBalanced(text, fn.range.last + 1)
            val returnType = parseReturnType(text, paramsEnd)
            val dao = DAO_HEAD.findAll(text.substring(0, m.range.first)).lastOrNull()
                ?.groupValues?.get(1) ?: "?"
            reads += QueryRead(path, dao, fn.groupValues[1], returnType, sql)
        }
        return reads
    }

    /** Text of the `: Type` after the parameter list, spanning line breaks inside generic brackets. */
    private fun parseReturnType(text: String, start: Int): String {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != ':') return ""
        i++
        val sb = StringBuilder()
        var depth = 0
        while (i < text.length) {
            val c = text[i]
            if (depth == 0 && (c == '\n' || c == '{' || c == '=') && (sb.isNotBlank() || c != '\n')) break
            if (c == '<') depth++ else if (c == '>') depth--
            sb.append(if (c == '\n') ' ' else c)
            i++
        }
        return sb.toString().trim()
    }

    /** Index just past the paren that closes the one already open at [start], skipping strings. */
    private fun skipBalanced(text: String, start: Int): Int {
        var i = start
        var depth = 1
        while (depth > 0 && i < text.length) {
            when {
                text.startsWith("\"\"\"", i) -> i = text.indexOf("\"\"\"", i + 3) + 3
                text[i] == '"' -> {
                    i++
                    while (text[i] != '"') { if (text[i] == '\\') i++; i++ }
                    i++
                }
                text[i] == '(' -> { depth++; i++ }
                text[i] == ')' -> { depth--; i++ }
                else -> i++
            }
        }
        return i
    }

    private companion object {
        val STRING_LITERAL = Regex("""(?s)\""\"(.*?)\""\"|"((?:[^"\\\n]|\\.)*)\"""")
        val PAYLOAD_TABLE = Regex("""\b(?:enrichment_records|sidecar_art_backup)\b""", RegexOption.IGNORE_CASE)
        val SELECT_LIST = Regex("""(?is)\bSELECT\b(.*?)\bFROM\b""")
        val PAYLOAD_COLUMN = Regex("""\b(?:backupTagBlob|backupArtBytes)\b""", RegexOption.IGNORE_CASE)
        val BOUNDED_USE = Regex(
            """(?i)\bCOUNT\s*\(\s*\*\s*\)|\b(?:length|substr)\s*\(\s*(?:\w+\.)?(?:backupTagBlob|backupArtBytes)\b[^()]*\)|""" +
                """(?:\b\w+\.)?\b(?:backupTagBlob|backupArtBytes)\s+IS\s+(?:NOT\s+)?NULL\b""",
        )
        val STAR_ITEM = Regex("""(?:^|,)\s*(?:DISTINCT\s+)?(?:\w+\.)?\*""")
        val QUERY_START = Regex("""(?m)^[ \t]*(?:@\w+(?:\([^)]*\))?[ \t]+)*@Query\(""")
        val FUN_HEAD = Regex("""fun\s+(?:<[^>]*>\s*)?(\w+)\s*\(""")
        val DAO_HEAD = Regex(
            """(?m)^[ \t]*(?:(?:public|internal|private|abstract|sealed)\s+)*(?:interface|abstract\s+class)\s+(\w+)""",
        )
        val COLLECTION_TYPE = Regex("""\b(?:Mutable)?(?:List|Set|Map|Collection|Array|ArrayList)<|\b(?:Long|Int|Float|Double|Byte|Short|Boolean|Char)Array\b|\bCursor\b|\bPagingSource<""")
        val LIMIT_WORD = Regex("""\bLIMIT\s+(?::\w+|\d+)""", RegexOption.IGNORE_CASE)

        /**
         * Collection reads that carry no `LIMIT`, each with why it cannot reach the window race:
         * the result is bounded by a key, an enumeration, an aggregate or a user-sized table, no
         * writer can shrink it mid-read, or it has no production caller.
         */
        val CLEARED_READS: Set<String> = mapOf(
            // Scrobble queue
            "ScrobbleDao.getAll" to "only deleter is the single submission pass, which reads before it deletes",
            "ScrobbleDao.getByServiceId" to "no production caller (test-only)",
            "ScrobbleDao.getDeadLettered" to "no production caller (test-only)",
            // User-sized and per-server tables
            "AbandonedServerIdentityDao.byHostAuthority" to "rows are per server the user enrolled",
            "AbandonedServerIdentityDao.byFingerprintAndLane" to "rows are per server the user enrolled",
            "ExcludedDiscogsFolderDao.allFlow" to "one row per folder the user excluded",
            "ExcludedDiscogsFolderDao.all" to "one row per folder the user excluded",
            "ExcludedFingerprintFolderDao.allFlow" to "one row per folder the user excluded",
            "ExcludedFingerprintFolderDao.all" to "one row per folder the user excluded",
            "LibraryRootDao.observeAll" to "one row per library root the user chose",
            "LibraryRootDao.all" to "one row per library root the user chose",
            "ServerEndpointDossierDao.allForServer" to "a handful of endpoint rows per server",
            "ServerEnrollmentDao.observeAll" to "one row per server the user enrolled",
            "ServerEnrollmentDao.all" to "one row per server the user enrolled",
            "ServerEnrollmentDao.byHostAuthorityAndLaneBlocking" to "one row per server the user enrolled",
            // Logical-song overrides and grouping
            "LogicalSongDao.allUserDedupOverridesFlow" to "rows are authored by the user, one per override",
            "LogicalSongDao.allSplitOverridesFlow" to "rows are authored by the user, one per override",
            "LogicalSongDao.allSplitOverrides" to "rows are authored by the user, one per override",
            "LogicalSongDao.allUserDedupOverrides" to "rows are authored by the user, one per override",
            "LogicalSongDao.orphanLogicalSongs" to "no production caller (test-only)",
            "LogicalSongDao.allSongsForGrouping" to "read inside the membership rebuild, under the write lock, after its deletes",
            // Network track witnesses
            "NetworkTrackWitnessDao.candidatesByMbid" to "bounded by one recording id",
            "NetworkTrackWitnessDao.candidatesByShadowTuple" to "bounded by one shadow tuple",
            "NetworkTrackWitnessDao.observeGhostCounts" to "one row per server",
            "NetworkTrackWitnessDao.byServerAndNativeIds" to "its only caller passes one chunk of at most WITNESS_STAMP_CHUNK ids, and (serverId, nativeId) is a unique index, so at most one row per id",
            // Songs
            "SongDao.apicLocatorsByIds" to "one chunk of at most 999 ids",
            "SongDao.losslessCensusRows" to "GROUP BY codec: one row per codec",
            "SongDao.albumChartaProvenance" to "bounded by one album",
            "SongDao.songIdsByAlbum" to "one album's ids, far under one window",
            "SongDao.songIdsByNormalizedArtist" to "one artist's ids, far under one window",
            "SongDao.songIdsByCanonicalLocation" to "one folder's ids, far under one window",
            // Sanctum events: enumerations, histograms and fixed catalogues
            "SanctumEventDao.durationHistogramByAxis" to "histogram: one row per bucket",
            "SanctumEventDao.distinctDeviceKeys" to "one row per DAC",
            "SanctumEventDao.codecHistogramForDeviceKey" to "histogram: one row per codec for one DAC",
            "SanctumEventDao.selectAllConferralKeysForAxis" to "fixed catalogue of conferrals, plus one set per DAC",
            "SanctumEventDao.selectAllConferralsForAxis" to "fixed catalogue of conferrals, plus one set per DAC",
            "SanctumEventDao.distinctAudibleDayKeysDescUnion" to "one row per calendar day",
            "SanctumEventDao.distinctPenitentGrantStates" to "enumeration of grant states",
            "SanctumEventDao.firstCrossingPerCodec" to "GROUP BY value: one row per codec",
            "SanctumEventDao.findOverlappingAxisRowVictims" to "one race's row pairs; the caller deletes them",
            "SanctumEventDao.sessionStartDisplayStampForSong" to "no production caller (test-only projection)",
            // Sanctum ledgers
            "SanctumLossLedgerDao.selectAllFingerprints" to "insert-only table, no deleter exists, so no writer can shrink it",
            "SanctumLossLedgerDao.selectAll" to "insert-only table, no deleter exists, so no writer can shrink it",
            "SanctumLossLedgerDao.observeAll" to "insert-only table, no deleter exists, so no writer can shrink it",
            "SanctumReconcilerMemoDao.selectAllFingerprints" to "written only by the single reconcile loop, which reads before it deletes",
            "SanctumRelicArtDao.selectAll" to "one row per relic slot; one slot (first_song_whole) is in use, one small thumbnail",
            // Enrichment, loudness
            "EnrichmentCandidateDao.findBySongId" to "at most 6 rows for one song",
            "DiscogsCandidateDao.findBySongId" to "at most 5 rows for one song",
            "LoudnessMeasurementDao.anchorCandidatesByFingerprint" to "bounded by one fingerprint",
            "LoudnessMeasurementDao.tempoRows" to "bounded by the caller's id list, at most 501",
            // Rediscovery
            "RediscoveryDao.getVisibleMaterializations" to "rows are per shelf per day",
            "RediscoveryDao.getRecentAppearanceDayKeys" to "rows are per shelf, song and day over a 7-day window (one shelf and one song here); no production caller",
            "RediscoveryDao.getAllMaterializationsForDay" to "rows are per shelf per day",
            "RediscoveryDao.getAppearancesSince" to "rows are per shelf, song and day over a 7-day window",
            "RediscoveryDebugDao.getTraces" to "no production caller; trace rows are written only in debug builds",
        ).keys
    }
}
