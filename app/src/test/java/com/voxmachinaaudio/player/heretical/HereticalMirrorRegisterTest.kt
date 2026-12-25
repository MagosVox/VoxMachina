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

package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Heretical Mirror Register (Rite of the Concordant Postures G4, D7).
 *
 * Pairs are DERIVED from the `// MIRROR:` headers under `heretical/`, never hand-latched. Pairs the normaliser finds equal need no
 * register row; every pair that is not equal must be a DIVERGENT row of `Doctrine/heretical_mirror_register.md`, whose declared
 * signature (tokens present or absent, named declarations normalised-equal) must hold and whose `pinnedBy` test class must exist.
 * Related pins, referenced and not folded: [DspParityTest] (golden-vector DSP parity) and the engine/heretical DsdLaneSeamsTest rows.
 *
 * The normaliser follows the DsdLaneTestMirrorParityTest idiom: comments removed (the MIRROR note differs by construction), the
 * package line removed, whitespace collapsed; this test also removes `import` lines (the lane's imports differ by construction).
 * Known limit, shared with that idiom: a string literal that contains a double slash or a slash-star is cut as if it began a comment, on both sides alike.
 *
 * The check logic is a set of pure functions over an in-memory [Tree], so the controls can inject sources and the real tree never
 * has to be mutated to prove a check bites.
 */
class HereticalMirrorRegisterTest {

    // ── Model ──────────────────────────────────────────────────────────────────────────

    /** Source files keyed by path relative to the player source root, '/'-separated. */
    class Tree(val files: Map<String, String>)

    data class MirrorPair(val heretical: String, val engine: String, val strict: Boolean)

    data class Row(
        val heretical: String,
        val engine: String,
        val status: String,
        val divergence: String,
        val reason: String,
        val citation: String,
        val signature: String,
        val pinnedBy: String,
    )

    data class Derived(val pairs: List<MirrorPair>, val nonFileHeaders: List<String>, val problems: List<String>)

    // ── Real tree and register ─────────────────────────────────────────────────────────

    private val sourceRel = "src/main/java/com/voxmachinaaudio/player"

    private fun appDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return listOf(cwd, File(cwd, "app")).firstOrNull { File(it, sourceRel).isDirectory }
            ?: error("source root not found from ${cwd.path}")
    }

    private fun realTree(): Tree {
        val root = File(appDir(), sourceRel)
        val map = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).path.replace('\\', '/') to it.readText() }
        return Tree(map)
    }

    private fun registerText(): String {
        val repo = appDir().parentFile
        val f = File(repo, "Doctrine/heretical_mirror_register.md")
        require(f.isFile) { "register not found at ${f.path}" }
        return f.readText()
    }

    private fun testClassExists(name: String): Boolean {
        val testRoot = File(appDir(), "src/test/java")
        return testRoot.walkTopDown().any { it.isFile && it.name == "$name.kt" }
    }

    // ── Normalisation ──────────────────────────────────────────────────────────────────

    private fun stripComments(text: String): String = text.replace("\r\n", "\n")
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\n]*"), "")

    /** Comments, the package line, import lines and whitespace removed. */
    fun normalised(text: String): String = stripComments(text).lines()
        .filter { val t = it.trim(); !t.startsWith("package ") && !t.startsWith("import ") }
        .joinToString("\n").replace(Regex("\\s+"), " ").trim()

    /** Comments removed and whitespace collapsed: the form a signature token is matched against. */
    fun collapsed(text: String): String = stripComments(text).replace(Regex("\\s+"), " ").trim()

    // ── Header derivation ──────────────────────────────────────────────────────────────

    private val headerLine = Regex("^// MIRROR:(.*)$", RegexOption.MULTILINE)
    private val ktPath = Regex("[A-Za-z0-9_]+(?:/[A-Za-z0-9_]+)*\\.kt")
    private val topMention = Regex("(?i)^\\s*//\\s*(mirror(?!ed)|copied from|transcribed from|extracted from)")

    /**
     * Headers recognised: the strict `// MIRROR: copied from <path>` and the variant `// MIRROR: <verb> <path>` forms. The path is
     * the first whitespace-delimited `.kt` token that shares the heretical file's name, else the first `.kt` token. A `// MIRROR:`
     * line naming no `.kt` file is a non-file header (it must be listed in [NON_FILE_HEADERS]). A file whose first 15 lines open a
     * comment with "mirror", "copied from", "transcribed from" or "extracted from" yet carries no `// MIRROR:` line is a header written
     * in an unrecognised form, and a problem. Prose that merely mentions a mirror ("NOT a mirror", "heretical-internal mirror of") is not.
     */
    fun derive(tree: Tree): Derived {
        val pairs = mutableListOf<MirrorPair>()
        val nonFile = mutableListOf<String>()
        val problems = mutableListOf<String>()
        for ((path, text) in tree.files.toSortedMap()) {
            if (!path.startsWith("heretical/")) continue
            val m = headerLine.find(text)
            if (m == null) {
                val top = text.lines().take(15)
                if (top.any { topMention.containsMatchIn(it) }) {
                    problems += "$path mentions MIRROR in its first lines but has no '// MIRROR:' header line (unrecognised header form)"
                }
                continue
            }
            val line = m.groupValues[1]
            val candidates = ktPath.findAll(line).map { it.value }.toList()
            if (candidates.isEmpty()) {
                nonFile += path
                continue
            }
            val base = path.substringAfterLast('/')
            val chosen = candidates.firstOrNull { it.substringAfterLast('/') == base } ?: candidates.first()
            pairs += MirrorPair(path, chosen, strict = line.trimStart().startsWith("copied from"))
        }
        return Derived(pairs, nonFile, problems)
    }

    // ── Register parsing ───────────────────────────────────────────────────────────────

    /** Rows are table lines whose first cell ends in `.kt`; a '|' line with a `.kt` first cell and the wrong cell count is malformed. */
    fun parseRegister(md: String): Pair<List<Row>, List<String>> {
        val rows = mutableListOf<Row>()
        val problems = mutableListOf<String>()
        for ((i, raw) in md.lines().withIndex()) {
            val line = raw.trim()
            if (!line.startsWith("|")) continue
            val cells = line.removePrefix("|").removeSuffix("|").split("|").map { it.trim().trim('`') }
            if (!cells.first().endsWith(".kt")) continue
            if (cells.size != 8) {
                problems += "register line ${i + 1}: ${cells.size} cells, expected 8"
                continue
            }
            rows += Row(cells[0], cells[1], cells[2], cells[3], cells[4], cells[5], raw.trim().removePrefix("|").removeSuffix("|").split("|")[6].trim(), cells[7])
        }
        return rows to problems
    }

    // ── The checks (pure) ──────────────────────────────────────────────────────────────

    /** (a) two-way registration: every row names a pair that carries a header; no row twice. */
    fun twoWayProblems(pairs: List<MirrorPair>, rows: List<Row>): List<String> {
        val out = mutableListOf<String>()
        val byHeretical = pairs.associateBy { it.heretical }
        rows.groupBy { it.heretical }.filter { it.value.size > 1 }.keys.forEach { out += "register lists $it more than once" }
        for (r in rows) {
            val p = byHeretical[r.heretical]
            if (p == null) out += "register row ${r.heretical} names a heretical file that carries no MIRROR header"
            else if (p.engine != r.engine) out += "register row ${r.heretical}: engine path ${r.engine} is not the header's ${p.engine}"
        }
        return out
    }

    /** (b) counterpart existence. */
    fun counterpartProblems(pairs: List<MirrorPair>, tree: Tree): List<String> =
        pairs.filter { it.engine !in tree.files }.map { "${it.heretical}: header names ${it.engine}, which does not exist" }

    /** (c) identity: every pair with no register row is normalised-equal. */
    fun identityProblems(pairs: List<MirrorPair>, rows: List<Row>, tree: Tree): List<String> {
        val declared = rows.map { it.heretical }.toSet()
        return pairs.filter { it.heretical !in declared && it.engine in tree.files }.mapNotNull { p ->
            if (normalised(tree.files.getValue(p.heretical)) == normalised(tree.files.getValue(p.engine))) null
            else "UNDECLARED DIVERGENCE: ${p.heretical} <- ${p.engine} is not normalised-equal and has no register row"
        }
    }

    private val clauseSplit = Regex(";\\s*(?=(?:present|absent|engine-present|engine-absent|equal|frozen-lane|frozen):)")
    private val backticked = Regex("`([^`]*)`")

    /** Extracts a declaration (`fun x`, `interface Y`, `enum class Z`) with its brace body, or null. [bodyOnly] drops the name and header. */
    fun declaration(text: String, spec: String, bodyOnly: Boolean): String? {
        val t = collapsed(text)
        val m = Regex("\\b" + Regex.escape(spec) + "\\b").find(t) ?: return null
        val open = t.indexOf('{', m.range.first)
        if (open < 0) return null
        var depth = 0
        for (i in open until t.length) {
            if (t[i] == '{') depth++
            if (t[i] == '}') { depth--; if (depth == 0) return t.substring(if (bodyOnly) open else m.range.first, i + 1) }
        }
        return null
    }

    /** SHA-256 (first 16 hex) of the two normalised files; a DRIFT row freezes today's divergence with it. */
    fun fingerprint(heretical: String, engine: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest((normalised(heretical) + "\u0000" + normalised(engine)).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    /** As [fingerprint] over the heretical text alone: for a lane file that is an extract of a larger engine file. */
    fun fingerprintLane(heretical: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalised(heretical).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    /** (d) one row's signature against the tree; returns the clauses that fail. */
    fun signatureProblems(row: Row, tree: Tree): List<String> {
        val h = tree.files[row.heretical]
        val e = tree.files[row.engine]
        if (h == null || e == null) return listOf("${row.heretical}: pair file missing")
        val hc = collapsed(h)
        val ec = collapsed(e)
        val out = mutableListOf<String>()
        val clauses = row.signature.split(clauseSplit).map { it.trim() }.filter { it.isNotEmpty() }
        if (clauses.isEmpty()) out += "${row.heretical}: empty signature"
        for (c in clauses) {
            val kind = c.substringBefore(':').trim()
            val tokens = backticked.findAll(c.substringAfter(':')).map { it.groupValues[1] }.toList()
            if (tokens.isEmpty()) out += "${row.heretical}: clause '$kind' has no backticked token"
            for (tok in tokens) {
                when (kind) {
                    "present" -> if (tok !in hc) out += "${row.heretical}: heretical lacks declared token `$tok`"
                    "absent" -> if (tok in hc) out += "${row.heretical}: heretical carries token `$tok` declared absent"
                    "engine-present" -> if (tok !in ec) out += "${row.heretical}: engine lacks declared token `$tok`"
                    "engine-absent" -> if (tok in ec) out += "${row.heretical}: engine carries token `$tok` declared absent"
                    "frozen", "frozen-lane" -> {
                        val actual = if (kind == "frozen") fingerprint(h, e) else fingerprintLane(h)
                        if (tok != actual) out += "${row.heretical}: frozen fingerprint `$tok` no longer matches (now `$actual`); the pair changed. READ THE DIFF, decide lawful or drift, write that into the row, and only then re-hash"
                    }
                    "equal" -> {
                        val renamed = '=' in tok
                        val hs = if (renamed) tok.substringBefore('=') else tok
                        val es = if (renamed) tok.substringAfter('=') else tok
                        val hd = declaration(h, hs, renamed)
                        val ed = declaration(e, es, renamed)
                        when {
                            hd == null -> out += "${row.heretical}: declaration `$hs` not found in the heretical file"
                            ed == null -> out += "${row.heretical}: declaration `$es` not found in the engine file"
                            hd != ed -> out += "${row.heretical}: declaration `$tok` is not normalised-equal across the lanes"
                        }
                    }
                    else -> out += "${row.heretical}: unknown clause '$kind'"
                }
            }
        }
        return out
    }

    /** (d) all rows; a row on a pair that is in fact normalised-equal is stale. */
    fun divergenceProblems(rows: List<Row>, tree: Tree): List<String> = rows.flatMap { r ->
        val sig = signatureProblems(r, tree)
        val h = tree.files[r.heretical]
        val e = tree.files[r.engine]
        val stale = if (h != null && e != null && normalised(h) == normalised(e)) {
            listOf("${r.heretical}: row declares a divergence but the pair is normalised-equal (delete the stale row)")
        } else emptyList()
        val blank = listOf(r.divergence to "divergence", r.reason to "reason", r.citation to "rite or law")
            .filter { it.first.isBlank() }.map { "${r.heretical}: ${it.second} cell is blank" }
        sig + stale + blank
    }

    /** (e) a headerless heretical file must have no same-named engine file, unless exempted with a reason. */
    fun unlabelledProblems(pairs: List<MirrorPair>, tree: Tree, exempt: Map<String, String>): List<String> {
        val headered = tree.files.filter { it.key.startsWith("heretical/") && headerLine.containsMatchIn(it.value) }.keys + pairs.map { it.heretical }
        val engineByName = tree.files.keys.filter { !it.startsWith("heretical/") }.groupBy { it.substringAfterLast('/') }
        val out = mutableListOf<String>()
        for (path in tree.files.keys.filter { it.startsWith("heretical/") && it !in headered }) {
            val twins = engineByName[path.substringAfterLast('/')].orEmpty()
            if (twins.isNotEmpty() && path !in exempt) out += "UNLABELLED COPY: $path has no MIRROR header but ${twins.joinToString()} shares its name"
        }
        for ((p, reason) in exempt) {
            if (reason.isBlank()) out += "exemption $p has no reason"
            if (p in headered) out += "exemption $p is stale (the file now carries a header)"
        }
        return out
    }

    private val reopenRe = Regex("reopen:\\s*(\\S+\\.md)")

    private val frozenClause = Regex("frozen(-lane)?:\\s*`")

    /**
     * Status is LAWFUL or DRIFT. EVERY row carries a frozen fingerprint (a row without one is an unruled residual and stays red);
     * a DRIFT row also carries a reopen pointer to an existing file and is pinned by this test.
     */
    fun statusProblems(rows: List<Row>, fileExists: (String) -> Boolean): List<String> = rows.flatMap { r ->
        val frozen = if (!frozenClause.containsMatchIn(r.signature)) {
            listOf("${r.heretical}: row has no frozen fingerprint (a registered pair is frozen; a row left unfrozen is an unruled residual and stays red until the Regent rules)")
        } else emptyList()
        frozen + when (r.status) {
            "LAWFUL" -> emptyList()
            "DRIFT" -> {
                val reopen = reopenRe.find(r.citation)?.groupValues?.get(1)
                listOfNotNull(
                    if (reopen == null) "${r.heretical}: DRIFT row has no 'reopen: <file>.md' pointer" else if (!fileExists(reopen)) "${r.heretical}: DRIFT reopen pointer $reopen names no existing file" else null,
                    if (r.pinnedBy != "HereticalMirrorRegisterTest") "${r.heretical}: DRIFT row must be pinned by HereticalMirrorRegisterTest" else null,
                )
            }
            else -> listOf("${r.heretical}: status '${r.status}' is neither LAWFUL nor DRIFT")
        }
    }

    /** `pinnedBy` must name an existing test class. */
    fun pinProblems(rows: List<Row>, exists: (String) -> Boolean): List<String> = rows.flatMap { r ->
        r.pinnedBy.split(",").map { it.trim() }.filter { !exists(it) }.map { "${r.heretical}: pinnedBy `$it` is not a test class on disk" }
    }

    // ── Declared, reasoned lists ───────────────────────────────────────────────────────

    /** Heretical files whose `// MIRROR:` line names no `.kt` file (it mirrors a function, not a file). Each needs a reason. */
    private val NON_FILE_HEADERS = mapOf(
        "heretical/session/HereticalSeekMath.kt" to
            "mirrors the test-side function SeekFrameConversionTest.seekOutputToSource, not an engine file; pinned by HereticalSeekMathTest",
    )

    /** Headerless heretical files allowed a same-named engine file. One today; a same name is a copy until proven otherwise. */
    private val UNLABELLED_EXEMPT: Map<String, String> = mapOf(
        "heretical/native/NativeLuminousBridge.kt" to
            "Not a copy of audio/NativeLuminousBridge.kt: the two bridges serve opposite ends of the Luminous ring (the heretical one is the " +
            "producer's, the audio one the reader's), have different JNI entry points and share no body; a rename of either would move the " +
            "native symbols. Rite of the Luminous Immersion, G5.",
    )

    // ── Tests ──────────────────────────────────────────────────────────────────────────

    // TA1: Derives the mirror pairs from the real heretical/ headers and asserts the derivation found the whole population: at least 70 pairs (64 strict `copied from` headers plus the 6 variant-form `// MIRROR:` headers), at least 64 strict, the non-file headers equal the reasoned list, and no file opens a comment with mirror/copied from/transcribed from/extracted from without a `// MIRROR:` line. Mutations caught: a parser that finds nothing, a header written in a recognised-but-new form, a header deleted.
    // TA2: A mirror whose header is lost drops out of every other check, so the engine lane and the heretical lane (the path a listener's phone-routed playback takes) could decode or pack differently with no check comparing them; the sweep keeps every claimed copy in the comparison.
    // TA3: Doctrine/heretical_mirror_register.md (derive pairs from headers); Rite of the Concordant Postures G4 (D7); Doctrine/test_attestation_charter.md.
    @Test
    fun `the headers derive the whole mirror population`() {
        val d = derive(realTree())
        assertTrue("header-form problems:\n" + d.problems.joinToString("\n"), d.problems.isEmpty())
        assertTrue("derived only ${d.pairs.size} pairs (floor 70)", d.pairs.size >= 70)
        assertTrue("only ${d.pairs.count { it.strict }} strict headers (floor 64)", d.pairs.count { it.strict } >= 64)
        assertEquals("non-file MIRROR headers must equal the reasoned list", NON_FILE_HEADERS.keys.sorted(), d.nonFileHeaders.sorted())
        assertTrue("every non-file header needs a reason", NON_FILE_HEADERS.values.all { it.isNotBlank() })
    }

    // TA1: (a) Every register row names a heretical file that carries a header and the header's own engine path; no row appears twice; the register parses with no malformed row. Mutations caught: a row for a file that lost its header, a stale engine path, a row that fails to parse.
    // TA2: The register is the record of how the two playback lanes are allowed to differ; a row for a file that no longer claims to be a copy, or naming the wrong engine file, would let the listener-facing claim 'these lanes agree except here' be read against the wrong code.
    // TA3: Doctrine/heretical_mirror_register.md (rows are pairs derived from headers); Rite of the Concordant Postures G4 (two-way registration).
    @Test
    fun `two-way registration - every row has a header`() {
        val pairs = derive(realTree()).pairs
        val (rows, parse) = parseRegister(registerText())
        assertTrue("register parse problems:\n" + parse.joinToString("\n"), parse.isEmpty())
        val p = twoWayProblems(pairs, rows)
        assertTrue(p.joinToString("\n"), p.isEmpty())
    }

    // TA1: (b) Every header's engine path resolves to a file under the source root. Mutations caught: a header pointing at a renamed or deleted engine file.
    // TA2: A mirror of an engine file that no longer exists promises parity with nothing; the heretical lane's decoding or conversion for the listener could then change with no counterpart to compare against.
    // TA3: Doctrine/heretical_mirror_register.md (counterpart existence); Rite of the Concordant Postures G4.
    @Test
    fun `counterparts exist`() {
        val tree = realTree()
        val p = counterpartProblems(derive(tree).pairs, tree)
        assertTrue(p.joinToString("\n"), p.isEmpty())
    }

    // TA1: (c) Every derived pair with no register row is normalised-equal (comments, package, imports, whitespace removed). A failure lists each pair that differs and has no row. Mutations caught: an edit made to one lane's copy only, an engine edit never carried across.
    // TA2: A listener on a processing-active session hears the heretical lane's copy, not the engine's; a copy that differs from its engine original with no recorded decision means what they hear can differ from what the engine lane would have played, unnoticed.
    // TA3: Doctrine/heretical_mirror_register.md (IDENTICAL pairs are derived, not listed); Rite of the Unfolded Descent I8 (lane parity equal by test or a committed row).
    @Test
    fun `undeclared pairs are normalised-equal`() {
        val tree = realTree()
        val (rows, _) = parseRegister(registerText())
        val p = identityProblems(derive(tree).pairs, rows, tree)
        assertTrue("${p.size} undeclared divergence(s):\n" + p.joinToString("\n"), p.isEmpty())
    }

    // TA1: (d) Each registered row's signature holds on the real files: tokens declared present or absent are so, named declarations declared equal are normalised-equal, every `frozen:`/`frozen-lane:` fingerprint matches today's text, and a row on a pair that is in fact equal is stale. Mutations caught: a declared divergence that closed or widened, ANY edit to either side of a registered pair.
    // TA2: A divergence between the lanes changes what a listener hears on one lane only; the signature names the declared difference and the freeze makes every other change to a registered pair visible, so a pair cannot drift by a change that sits outside the declared tokens.
    // TA3: Doctrine/heretical_mirror_register.md (every registered pair is frozen; a red freeze is a reading, not a re-hash); Rite of the Concordant Postures G4; DsdLaneSeamsTest row idiom.
    @Test
    fun `declared divergences hold their signatures`() {
        val tree = realTree()
        val (rows, _) = parseRegister(registerText())
        val p = divergenceProblems(rows, tree)
        assertTrue(p.joinToString("\n"), p.isEmpty())
    }

    // TA1: Every register row's status is LAWFUL or DRIFT; every row (lawful or drift) carries a frozen fingerprint, so a row left unfrozen, an unruled residual, is red; every DRIFT row names, in a 'reopen:' pointer, a file that exists, is pinned by this test, and the ten DRIFT rows the ruling of 2026-11-09 filed are all present. Mutations caught: a row without a freeze, a DRIFT row with a dead pointer, a DRIFT row deleted.
    // TA2: A known drift between the lanes must stay visible and bounded: it may neither grow silently nor lose the record of the campaign that will cure it, or the listener's two playback paths diverge with nobody holding the cure.
    // TA3: Doctrine/heretical_mirror_register.md (status, freeze, DRIFT is never a licence); the Regent's ruling of 2026-11-09, G4.
    @Test
    fun `every registered pair is frozen and drift rows name their reopen file`() {
        val (rows, _) = parseRegister(registerText())
        val repo = appDir().parentFile
        val p = statusProblems(rows, { File(repo, it).isFile })
        assertTrue(p.joinToString("\n"), p.isEmpty())
        assertEquals("the ruling of 2026-11-09 filed ten DRIFT rows", 10, rows.count { it.status == "DRIFT" })
    }

    // TA1: Every class named in a row's pinnedBy (comma-separated) exists as a test file under app/src/test. Mutations caught: a pin citing a deleted or misspelled class.
    // TA2: A divergence whose named guard does not exist is declared but unguarded; the lane could change what the listener hears while the register still claims a test watches it.
    // TA3: Doctrine/heretical_mirror_register.md (pinnedBy must name a test that exists); Rite of the Concordant Postures G4.
    @Test
    fun `pinnedBy names a test that exists`() {
        val (rows, _) = parseRegister(registerText())
        val p = pinProblems(rows, ::testClassExists)
        assertTrue(p.joinToString("\n"), p.isEmpty())
    }

    // TA1: (e) Every heretical .kt file without a header has no same-named engine file (outside an empty, reasoned exemption list). Mutations caught: a copy made without its MIRROR header. Known gap: a renamed headerless copy is not seen.
    // TA2: An unlabelled copy is a mirror nobody checks; the heretical lane's playback could drift from the engine's with no record that it was ever a copy.
    // TA3: Doctrine/heretical_mirror_register.md (scope: check (e) catches same-named copies only); Rite of the Concordant Postures G4.
    @Test
    fun `no unlabelled copies`() {
        val tree = realTree()
        val p = unlabelledProblems(derive(tree).pairs, tree, UNLABELLED_EXEMPT)
        assertTrue(p.joinToString("\n"), p.isEmpty())
    }

    // TA1: (f) POSITIVE CONTROLS of the normaliser on injected text: a package change, import differences and a comment difference leave two copies equal; a one-token body change and a deleted member each break equality.
    // TA2: Guards the identity check from passing blind: a normaliser that erased everything would call any two files equal, and the lane a listener hears could differ from the engine's under a green suite.
    // TA3: Doctrine/test_attestation_charter.md (a guard must be proven to bite); Rite of the Concordant Postures G4 (positive controls); the DsdLaneTestMirrorParityTest control idiom.
    @Test
    fun `controls - the normaliser equates noise and sees a real edit`() {
        val base = "package a.engine\nimport a.engine.X\n// note one\nclass C {\n  fun f(x: Int): Int = x + 1\n}\n"
        val noise = "package b.heretical\nimport b.other.Y\nimport b.other.Z\n/* a different\n comment */\nclass   C {\n fun f(x: Int): Int = x + 1 // tail\n}\n"
        val edited = base.replace("x + 1", "x + 2")
        val deleted = base.replace("  fun f(x: Int): Int = x + 1\n", "")
        assertEquals("package, import, comment and whitespace differences must not break equality", normalised(base), normalised(noise))
        assertNotEquals("a one-token body edit must break equality", normalised(base), normalised(edited))
        assertNotEquals("a deleted member must break equality", normalised(base), normalised(deleted))
        assertTrue(normalised(base).length > 20)
    }

    // TA1: (f) POSITIVE CONTROLS of the header parser on injected files: the strict form, the parenthetical form (GainController.kt), the variant form choosing the same-named path, a non-file header, an unrecognised 'Mirror of' form reported, and MIRRORED-AT left alone.
    // TA2: A parser that silently skipped a header form would drop that copy from every check, leaving the listener's heretical-lane behaviour unwatched.
    // TA3: Doctrine/heretical_mirror_register.md (pairs are derived from headers; MIRRORED-AT is out of scope); Rite of the Concordant Postures G4.
    @Test
    fun `controls - header forms parse and an unknown form is reported`() {
        fun d(vararg f: Pair<String, String>) = derive(Tree(mapOf(*f)))
        val strict = d("heretical/a/A.kt" to "// MIRROR: copied from audio/a/A.kt per Rite\npackage p\n", "audio/a/A.kt" to "package q\n")
        assertEquals(listOf(MirrorPair("heretical/a/A.kt", "audio/a/A.kt", true)), strict.pairs)
        val paren = d("heretical/g/N.kt" to "// MIRROR: copied from engine/gain/GainController.kt (NormalizationSource enum) per\n")
        assertEquals("engine/gain/GainController.kt", paren.pairs.single().engine)
        val variant = d("heretical/a/B.kt" to "// MIRROR: mirrors audio/a/P.kt + audio/a/B.kt\n")
        assertEquals("the same-named path is chosen", MirrorPair("heretical/a/B.kt", "audio/a/B.kt", false), variant.pairs.single())
        val nonFile = d("heretical/s/S.kt" to "// MIRROR: audio SeekFrameConversionTest.seekOutputToSource\n")
        assertEquals(listOf("heretical/s/S.kt"), nonFile.nonFileHeaders)
        val odd = d("heretical/a/C.kt" to "// Mirror of audio/a/C.kt, kept in sync\npackage p\n")
        assertEquals("an unrecognised header form must be reported, not skipped", 1, odd.problems.size)
        val bare = d("heretical/a/D.kt" to "// MIRRORED-AT: crusade/x/D.kt\npackage p\n")
        assertTrue("MIRRORED-AT is a different construct and is not a MIRROR header", bare.problems.isEmpty() && bare.pairs.isEmpty())
    }

    // TA1: (f) Each check is given an injected defect and must report it: an unequal pair with no row, a row with no header or a wrong engine path, a header at a missing path, each broken signature clause, a changed shared function, a stale row, a changed side breaking a freeze, an unframed status, an unlabelled copy and a stale exemption, a missing pin, a malformed register row.
    // TA2: Each check guards what the listener hears on the heretical lane; a check that cannot fail guards nothing.
    // TA3: Doctrine/test_attestation_charter.md (a guard must be proven to bite); Doctrine/heretical_mirror_register.md; Rite of the Concordant Postures G4.
    @Test
    fun `controls - each check bites on injected defects`() {
        val eng = "package e\nclass A { fun keep() { 1 } fun shared() { 2 } }\n"
        val her = "// MIRROR: copied from audio/A.kt\npackage h\nclass A { fun shared() { 2 } fun extra() { 3 } }\n"
        val tree = Tree(mapOf("heretical/A.kt" to her, "audio/A.kt" to eng, "heretical/Lone.kt" to "package h\n", "audio/Lone.kt" to "package e\n"))
        val pair = MirrorPair("heretical/A.kt", "audio/A.kt", true)
        val row = Row("heretical/A.kt", "audio/A.kt", "LAWFUL", "d", "r", "c", "present: `fun extra`; absent: `fun keep`; engine-present: `fun keep`; equal: `fun shared`", "T")
        // (c) identity: unequal pair with no row is reported; with a row it is not.
        assertEquals(1, identityProblems(listOf(pair), emptyList(), tree).size)
        assertEquals(0, identityProblems(listOf(pair), listOf(row), tree).size)
        // (a) two-way: a row without a header, and a row with the wrong engine path.
        assertEquals(1, twoWayProblems(emptyList(), listOf(row)).size)
        assertEquals(1, twoWayProblems(listOf(pair.copy(engine = "audio/Z.kt")), listOf(row)).size)
        assertEquals(0, twoWayProblems(listOf(pair), listOf(row)).size)
        // (b) counterpart: a header pointing at a missing path.
        assertEquals(1, counterpartProblems(listOf(pair.copy(engine = "audio/Missing.kt")), tree).size)
        assertEquals(0, counterpartProblems(listOf(pair), tree).size)
        // (d) signature: a holding row is clean; each broken clause is reported; a stale row on an equal pair is reported.
        assertEquals(emptyList<String>(), divergenceProblems(listOf(row), tree))
        assertEquals(1, signatureProblems(row.copy(signature = "present: `fun absentToken`"), tree).size)
        assertEquals(1, signatureProblems(row.copy(signature = "absent: `fun extra`"), tree).size)
        assertEquals(1, signatureProblems(row.copy(signature = "equal: `fun keep`"), tree).size)
        val changedShared = Tree(tree.files + ("heretical/A.kt" to her.replace("{ 2 }", "{ 9 }")))
        assertEquals("a changed shared function must break its equal clause", 1, signatureProblems(row, changedShared).size)
        val equalTree = Tree(mapOf("heretical/A.kt" to eng, "audio/A.kt" to eng))
        assertTrue(divergenceProblems(listOf(row.copy(signature = "engine-present: `fun keep`")), equalTree).any { "stale" in it })
        // rename clause compares bodies only.
        val ren = Tree(mapOf("heretical/E.kt" to "enum class HE { A, B }", "audio/E.kt" to "enum class E { A, B }"))
        assertEquals(0, signatureProblems(row.copy(heretical = "heretical/E.kt", engine = "audio/E.kt", signature = "equal: `enum class HE=enum class E`"), ren).size)
        // (e) unlabelled: a headerless file with an engine twin is reported; an exemption silences it; a stale exemption is reported.
        assertEquals(1, unlabelledProblems(listOf(pair), tree, emptyMap()).size)
        assertEquals(0, unlabelledProblems(listOf(pair), tree, mapOf("heretical/Lone.kt" to "a reason")).size)
        assertEquals(1, unlabelledProblems(listOf(pair), tree, mapOf("heretical/Lone.kt" to "")).size)
        // pinnedBy
        assertEquals(1, pinProblems(listOf(row), { false }).size)
        assertEquals(0, pinProblems(listOf(row), { true }).size)
        // DRIFT: the frozen fingerprint holds, then bites when either side changes; status rules.
        val fp = fingerprint(her, eng)
        val drift = row.copy(status = "DRIFT", citation = "x reopen: memory/x.md", signature = "frozen: `$fp`", pinnedBy = "HereticalMirrorRegisterTest")
        assertEquals(emptyList<String>(), signatureProblems(drift, tree))
        assertEquals("an engine edit must break the freeze", 1, signatureProblems(drift, Tree(tree.files + ("audio/A.kt" to eng.replace("{ 1 }", "{ 7 }")))).size)
        assertEquals("a heretical edit must break the freeze", 1, signatureProblems(drift, changedShared).size)
        assertEquals(emptyList<String>(), statusProblems(listOf(drift), { true }))
        assertEquals("missing reopen file", 1, statusProblems(listOf(drift), { false }).size)
        assertEquals("no reopen pointer", 1, statusProblems(listOf(drift.copy(citation = "none")), { true }).size)
        assertEquals("unknown status", 1, statusProblems(listOf(drift.copy(status = "MAYBE")), { true }).size)
        assertEquals("a LAWFUL row without a freeze is red", 1, statusProblems(listOf(row), { true }).size)
        val lawfulFrozen = row.copy(signature = "absent: `fun keep`; frozen: `$fp`")
        assertEquals(emptyList<String>(), statusProblems(listOf(lawfulFrozen), { true }))
        val lane = row.copy(signature = "frozen-lane: `${fingerprintLane(her)}`")
        assertEquals(emptyList<String>(), statusProblems(listOf(lane), { true }))
        assertEquals(emptyList<String>(), signatureProblems(lane, tree))
        assertEquals("a lane-only freeze ignores the engine side", emptyList<String>(), signatureProblems(lane, Tree(tree.files + ("audio/A.kt" to eng.replace("{ 1 }", "{ 7 }")))))
        assertEquals("a lane-only freeze sees the lane side", 1, signatureProblems(lane, changedShared).size)
        assertEquals("a comma-separated pin list is checked entry by entry", 1, pinProblems(listOf(row.copy(pinnedBy = "A, B")), { it == "A" }).size)
        // register parser: a malformed row is reported, not skipped.
        val (ok, bad) = parseRegister("| heretical path | x |\n|---|---|\n| heretical/A.kt | audio/A.kt | LAWFUL | d | r | c | present: `x` | T |\n| heretical/B.kt | only | three |\n")
        assertEquals(1, ok.size)
        assertEquals(1, bad.size)
        assertFalse(ok.single().signature.isBlank())
    }

    /**
     * Changes one CODE token of [src] (the first `val ` at the start of a code line becomes `var `), never a comment, and only a change the normaliser
     * can see; returns null when no such line exists.
     */
    private fun mutateOneCodeToken(src: String): String? {
        val lines = src.split("\n")
        for ((i, line) in lines.withIndex()) {
            val tr = line.trimStart()
            if (tr.startsWith("*") || tr.startsWith("//") || tr.startsWith("/*")) continue
            val idx = Regex("^\\s+(?:private |internal |protected |public )?val ").find(line)?.let { line.indexOf("val ", it.range.first) } ?: continue
            val mutated = lines.toMutableList().also { it[i] = line.substring(0, idx) + "var " + line.substring(idx + 4) }.joinToString("\n")
            if (normalised(mutated) != normalised(src)) return mutated
        }
        return null
    }

    // TA1: RED PROOFS on the real population, in memory (no file is touched): (1) one code token of a real identical heretical file is changed and the identity check names exactly that pair; (2) one real register row is deleted and the identity check names exactly that pair as undeclared; (3) one real header is re-pointed at a missing path and the counterpart check names it; (4) one code token of a real DRIFT pair is changed and only its freeze breaks; (5) one code token of a real LAWFUL pair is changed outside every token of its signature and only its freeze breaks.
    // TA2: Proves each check bites on the shipped files, not only on toy text: the engine and heretical lanes cannot drift, a declaration cannot vanish, and a header cannot rot, without the suite going red.
    // TA3: Doctrine/heretical_mirror_register.md (every registered pair is frozen); Rite of the Concordant Postures G4 (red proofs by injected source).
    @Test
    fun `controls - red proofs on the real population`() {
        val tree = realTree()
        val pairs = derive(tree).pairs
        val (rows, _) = parseRegister(registerText())
        val declared = rows.map { it.heretical }.toSet()
        val baseline = identityProblems(pairs, rows, tree).toSet()
        // (1) a one-token body edit to a real identical pair
        val ident = pairs.first { it.heretical !in declared && mutateOneCodeToken(tree.files.getValue(it.heretical)) != null }
        val mutated = Tree(tree.files + (ident.heretical to mutateOneCodeToken(tree.files.getValue(ident.heretical))!!))
        val after = identityProblems(pairs, rows, mutated).toSet()
        assertEquals("exactly the mutated pair must newly fail", setOf("UNDECLARED DIVERGENCE: ${ident.heretical} <- ${ident.engine} is not normalised-equal and has no register row"), after - baseline)
        // (2) a deleted register row
        val victim = rows.first()
        val without = identityProblems(pairs, rows - victim, tree).toSet() - baseline
        assertEquals(1, without.size)
        assertTrue(victim.heretical in without.single())
        assertTrue("removing a row leaves the header population intact, so two-way registration stays clean", twoWayProblems(pairs, rows - victim).isEmpty())
        // (4) a DRIFT pair: the real rows hold; one token changed in the heretical file breaks only that row's freeze
        val driftRow = rows.first { it.status == "DRIFT" }
        assertEquals(emptyList<String>(), signatureProblems(driftRow, tree))
        val dsrc = mutateOneCodeToken(tree.files.getValue(driftRow.heretical))!!
        val drifted = Tree(tree.files + (driftRow.heretical to dsrc))
        val frozenHits = signatureProblems(driftRow, drifted).filter { "frozen fingerprint" in it }
        assertEquals("one changed token must break the freeze", 1, frozenHits.size)
        assertTrue(frozenHits.single().startsWith(driftRow.heretical))
        // (5) a LAWFUL pair: a code token changed outside every token of its signature breaks only its freeze (a token-only signature would miss it)
        val lawful = rows.filter { it.status == "LAWFUL" && frozenClause.containsMatchIn(it.signature) && mutateOneCodeToken(tree.files.getValue(it.heretical)) != null }
        assertTrue("the register has frozen LAWFUL rows", lawful.size >= 10)
        val lrow = lawful.first()
        assertEquals("the real LAWFUL row holds", emptyList<String>(), signatureProblems(lrow, tree))
        val lmut = Tree(tree.files + (lrow.heretical to mutateOneCodeToken(tree.files.getValue(lrow.heretical))!!))
        val lhits = signatureProblems(lrow, lmut)
        assertEquals("only the freeze may break", 1, lhits.size)
        assertTrue(lhits.single().contains("frozen fingerprint"))
        val tokenOnly = lrow.copy(signature = lrow.signature.replace(Regex(";\\s*frozen(-lane)?:\\s*`[^`]*`"), ""))
        assertEquals("without the freeze the same edit is invisible", emptyList<String>(), signatureProblems(tokenOnly, lmut))
        // (3) a header re-pointed at a missing path
        val broken = pairs.first().copy(engine = "audio/DoesNotExistAnywhere.kt")
        val missing = counterpartProblems(listOf(broken), tree)
        assertEquals(1, missing.size)
        assertTrue(missing.single().contains(broken.heretical))
        assertEquals("the real headers all resolve", emptyList<String>(), counterpartProblems(pairs, tree))
    }

    /**
     * TA1 (what tested): in the Heretical tree every `HotSwappableResamplerSource(` construction (the class's own declaration file
     *   excluded) lives in `heretical/session/HereticalSessionFactory.kt` and there are exactly 2; one passes `inner = chainSource`, the other `inner = swappable` over that chain;
     *   `buildOutputChain` declares `chainSource: HereticalDspChainSource`; the other site's `chainSource` is the first component of
     *   `val (chainSource, dspWarnings, dspState) = HereticalDspChainBuilder.build(`; and `HereticalDspChainBuilder.build` returns
     *   `Triple<HereticalDspChainSource, ...>`.
     * TA2 (user-observable): A Heretical listener's lane never has its resampler wrapped around a conform wrapper, so the lane's
     *   `clearBufferEos` (which casts `inner as? BufferedPcmFloatSource`) reaches the same source the engine's unwrapping cast would,
     *   and a seek or flush clears end-of-stream the same way on both paths; no track ends early or stays stuck after a seek.
     * TA3 (semantics): `Doctrine/heretical_mirror_register.md`, the `HotSwappableResamplerSource` row: the `clearBufferEos` divergence
     *   (lane casts `inner`, engine casts `inner.unwrapConformWrappers()`) was ruled "Lawful" by the Regent on 2026-11-09. That ruling
     *   rests on a premise OUTSIDE the frozen pair (the factory only ever hands the resampler the DSP chain source); this pin guards that
     *   premise, so the freeze of the pair itself cannot notice it break. A source pin: it proves what is handed in, not runtime
     *   behaviour. ASSUMPTION: `HereticalDspChainSource` is never a conform wrapper (the register ruling's own reading of the class);
     *   not pinned here. ASSUMPTION: the local keeps the name `chainSource` and the arguments are named; a rename must move this pin.
     */
    @Test
    fun `the resampler is only ever built over the DSP chain source - the clearBufferEos ruling's premise`() {
        val tree = realTree()
        val declFile = "heretical/transform/HotSwappableResamplerSource.kt"
        val factoryFile = "heretical/session/HereticalSessionFactory.kt"
        val ctor = Regex("""\bHotSwappableResamplerSource\(""")
        val sites = tree.files.filter { it.key.startsWith("heretical/") && it.key != declFile }
            .mapValues { collapsed(it.value) }
            .filter { ctor.containsMatchIn(it.value) }
        assertEquals("constructions live only in the session factory", setOf(factoryFile), sites.keys)
        val factory = sites.getValue(factoryFile)
        assertEquals("exactly two constructions", 2, ctor.findAll(factory).count())
        val inners = Regex("""\bHotSwappableResamplerSource\(\s*inner\s*=\s*([^,]+),""").findAll(factory).map { it.groupValues[1].trim() }.toList()
        assertEquals("both constructions name their inner argument first", listOf("chainSource", "swappable"), inners)
        // The second wraps the chain in the source a next song is swapped under; clearBufferEos reaches through it.
        assertEquals(1, Regex("""SwappablePcmSource\(chainSource\)""").findAll(factory).count())
        assertEquals(1, Regex("""\(inner as\? SwappablePcmSource\)\?\.clearBufferEos\(\)""").findAll(collapsed(tree.files.getValue(declFile))).count())
        assertEquals(
            "buildOutputChain takes the chain source typed",
            1, Regex("""fun buildOutputChain\(\s*chainSource: HereticalDspChainSource,""").findAll(factory).count(),
        )
        assertEquals(
            "the other site's chainSource is the builder's first component",
            1, Regex("""val \(chainSource, dspWarnings, dspState\) = HereticalDspChainBuilder\.build\(""").findAll(factory).count(),
        )
        val builder = collapsed(tree.files.getValue("heretical/session/HereticalDspChainBuilder.kt"))
        assertEquals(
            "the builder returns the chain source first",
            1, Regex("""\): Triple<HereticalDspChainSource, List<String>, HereticalDspChainState> \{ """).findAll(builder).count(),
        )
    }
}
