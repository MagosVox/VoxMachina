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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

/**
 * Rite of the Native Measure, lock §3 I4: the tripwire over the native meter's equality.
 *
 * The native accumulator is proven raw-bit identical to the Kotlin meter only by a run on the G8 (arm64, ART), the
 * harness `tools/native_measure/run_g8.sh`. This test freezes a comment-normalised digest of exactly the lock's I4
 * set: the Kotlin meter files (LoudnessAccumulator, LowBandScanSeries, AssayFilters, SubOctaveSynthesiser,
 * PunchFollower), TemperedConstants, the bridge, the three native sources, deep_simd.h, the CMake statements whose
 * flags apply to the meter's translation units, the module's ndkVersion, and the proof's own harness and runner. Any
 * change to any of them, beyond comments and whitespace, fails here until the G8 equality proof is re-run. The stamp is
 * read from `tools/native_measure/i4_witness.txt` alone, which only the runner writes, on an equality PASS (with the
 * device, the date and the SHA-256 of the run's raw-bit figures); a missing witness fails.
 *
 * Normalisation: Kotlin and C++ lose block and line comments (the runner script keeps its comments), CMake loses `#` comments, and every run of whitespace
 * becomes one space; package, import and include lines are kept (an import can change which function a name binds).
 * The CMake statements are found by pattern, and each must match exactly as often as stated, so a moved or split
 * statement fails as loudly as an edited one.
 */
class NativeMeasureTripwireTest {

    private val sourceRel = "src/main/java/com/voxmachinaaudio/player"

    private fun appDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return listOf(cwd, File(cwd, "app")).firstOrNull { File(it, sourceRel).isDirectory }
            ?: error("source root not found from ${cwd.path}")
    }

    /** The lock's I4 source files, relative to the app module. */
    private val sourceFiles = listOf(
        "$sourceRel/audio/assay/LoudnessAccumulator.kt",
        "$sourceRel/audio/assay/LowBandScanSeries.kt",
        "$sourceRel/audio/assay/AssayFilters.kt",
        "$sourceRel/audio/tempered/SubOctaveSynthesiser.kt",
        "$sourceRel/audio/tempered/PunchFollower.kt",
        "$sourceRel/audio/tempered/TemperedConstants.kt",
        "$sourceRel/audio/assay/NativeLoudnessScanMeter.kt",
        "src/main/cpp/loudness_scan_meter.h",
        "src/main/cpp/loudness_scan_meter.cpp",
        "src/main/cpp/loudness_scan_meter_jni.cpp",
        "src/main/cpp/deep_simd.h",
        "src/androidTest/java/com/voxmachinaaudio/player/audio/assay/NativeMeasureDeviceHarness.kt",
        "src/androidTest/java/com/voxmachinaaudio/player/audio/assay/NativeMeasureDeviceSignals.kt",
    )

    /** The G8 runner, relative to the repository; digested whole, its comments included (whitespace collapsed only). */
    private val runnerScript = "tools/native_measure/run_g8.sh"

    /** The witness file, relative to the repository: written only by [runnerScript] on an equality PASS. */
    private val witnessFile = "tools/native_measure/i4_witness.txt"

    // ── Normalisation ──────────────────────────────────────────────────────────────────

    /** Kotlin and C++: block and line comments removed, whitespace collapsed. */
    fun normalisedSource(text: String): String = text.replace("\r\n", "\n")
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\n]*"), "")
        .replace(Regex("\\s+"), " ").trim()

    /** CMake: `#` comments removed, whitespace collapsed. */
    fun cmakeWithoutComments(text: String): String = text.replace("\r\n", "\n")
        .replace(Regex("#[^\n]*"), "")

    /** Every CMake command invocation `name(...)` in [text] (comments already removed), whitespace collapsed. */
    fun cmakeStatements(text: String): List<String> {
        val out = mutableListOf<String>()
        val head = Regex("\\b([A-Za-z_][A-Za-z0-9_]*)\\s*\\(")
        var at = 0
        while (true) {
            val m = head.find(text, at) ?: break
            var depth = 0
            var end = -1
            for (i in m.range.last until text.length) {
                if (text[i] == '(') depth++
                if (text[i] == ')') { depth--; if (depth == 0) { end = i; break } }
            }
            require(end >= 0) { "unbalanced CMake statement at ${m.range.first}" }
            out += text.substring(m.range.first, end + 1).replace(Regex("\\s+"), " ").trim()
            at = end + 1
        }
        return out
    }

    /**
     * The CMake statements whose flags apply to the meter's translation units: the C++ standard, the flag set the
     * meter sources take, the transport target's own options, and every per-source property statement naming a
     * meter source. Fails when one is missing or (for the singletons) duplicated.
     */
    fun cmakeFlagPieces(cmake: String): Map<String, String> {
        val statements = cmakeStatements(cmakeWithoutComments(cmake))
        fun single(name: String, pattern: Regex): Pair<String, String> {
            val hits = statements.filter { pattern.containsMatchIn(it) }
            require(hits.size == 1) { "I4: CMake statement '$name' matched ${hits.size} times, expected once: $hits" }
            return name to hits.single()
        }
        val pieces = linkedMapOf(
            single("cmake:CMAKE_CXX_STANDARD", Regex("^set\\( ?CMAKE_CXX_STANDARD ")),
            single("cmake:RESAMPLER_CASCADE_COMPILE_OPTIONS", Regex("^set\\( ?RESAMPLER_CASCADE_COMPILE_OPTIONS ")),
            single("cmake:transport compile options", Regex("^target_compile_options\\( ?voxmachina_secundus_transport ")),
        )
        val perSource = statements.filter { it.startsWith("set_source_files_properties") && "loudness_scan_meter" in it }
        for (tu in listOf("loudness_scan_meter.cpp", "loudness_scan_meter_jni.cpp")) {
            val naming = perSource.filter { Regex("(^|[ (/])" + Regex.escape(tu) + "([ )]|$)").containsMatchIn(it) }
            require(naming.size == 1) { "I4: $tu is named by ${naming.size} set_source_files_properties statements, expected one" }
            require("RESAMPLER_CASCADE_COMPILE_OPTIONS" in naming.single()) {
                "I4: $tu does not take RESAMPLER_CASCADE_COMPILE_OPTIONS: ${naming.single()}"
            }
        }
        perSource.forEachIndexed { i, s -> pieces["cmake:meter source properties #$i"] = s }
        return pieces
    }

    /** The module's single `ndkVersion = "..."` line. */
    fun ndkVersionPiece(gradle: String): String {
        val hits = Regex("^\\s*ndkVersion\\s*=\\s*\"[^\"]*\"", RegexOption.MULTILINE).findAll(gradle).map { it.value.trim() }.toList()
        require(hits.size == 1) { "I4: ndkVersion matched ${hits.size} times in app/build.gradle.kts, expected once" }
        return hits.single()
    }

    fun digest(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(16)

    /** Every I4 piece's current digest, in a fixed order. */
    private fun currentDigests(): LinkedHashMap<String, String> {
        val app = appDir()
        val out = linkedMapOf<String, String>()
        for (rel in sourceFiles) {
            val f = File(app, rel)
            require(f.isFile) { "I4: ${f.path} does not exist" }
            out[rel.removePrefix("$sourceRel/")] = digest(normalisedSource(f.readText(Charsets.UTF_8)))
        }
        val cmake = File(app, "src/main/cpp/CMakeLists.txt").readText(Charsets.UTF_8)
        for ((name, statement) in cmakeFlagPieces(cmake)) out[name] = digest(statement)
        out["gradle:ndkVersion"] = digest(ndkVersionPiece(File(app, "build.gradle.kts").readText(Charsets.UTF_8)))
        val runner = File(app.parentFile, runnerScript)
        require(runner.isFile) { "I4: ${runner.path} does not exist" }
        out[runnerScript] = digest(runner.readText(Charsets.UTF_8).replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim())
        return out
    }

    // ── The tripwire ───────────────────────────────────────────────────────────────────

    /** The digest lines of a witness file (`"<piece>" to "<digest>",`), in order; every other line is its record. */
    fun witnessDigests(text: String): LinkedHashMap<String, String> {
        val line = Regex("^\\s*\"([^\"]+)\" to \"([0-9a-f]{16})\",\\s*$")
        val out = linkedMapOf<String, String>()
        for (l in text.replace("\r\n", "\n").lines()) {
            val m = line.find(l) ?: continue
            require(out.put(m.groupValues[1], m.groupValues[2]) == null) { "I4 witness names ${m.groupValues[1]} twice" }
        }
        return out
    }

    @Test
    fun `the I4 set is unchanged since the last G8 equality proof`() {
        val now = currentDigests()
        // The current table goes to a build artefact for the runner's own before/after check; the tripwire never reads it.
        val artefact = File(appDir(), DIGEST_ARTEFACT)
        artefact.parentFile.mkdirs()
        artefact.writeText(now.entries.joinToString("\n", postfix = "\n") { (k, v) -> "        \"$k\" to \"$v\"," }, Charsets.UTF_8)
        val rerun = "Run the G8 equality proof on this tree (tools/native_measure/run_g8.sh <serial> equality, arm64 only); " +
            "on PASS it writes $witnessFile, the only source of this stamp."
        val witness = File(appDir().parentFile, witnessFile)
        if (!witness.isFile) throw AssertionError("I4 TRIPWIRE: no G8 witness ($witnessFile is missing). $rerun")
        val stamp = witnessDigests(witness.readText(Charsets.UTF_8))
        val moved = (now.keys + stamp.keys).distinct().filter { now[it] != stamp[it] }
        if (moved.isNotEmpty()) {
            throw AssertionError("I4 TRIPWIRE: the native loudness meter's equality set changed since the G8 witness: ${moved.joinToString(", ")}. $rerun")
        }
    }

    @Test
    fun `the witness reader takes only well-formed digest lines and refuses a piece named twice`() {
        val text = "serial: X\nmodel: G8\n        \"a.kt\" to \"0123456789abcdef\",\n        \"b\" to \"short\",\n"
        assertEquals(linkedMapOf("a.kt" to "0123456789abcdef"), witnessDigests(text))
        val twice = "        \"a.kt\" to \"0123456789abcdef\",\n        \"a.kt\" to \"0123456789abcdef\",\n"
        val refused = try { witnessDigests(twice); false } catch (e: IllegalArgumentException) { true }
        if (!refused) throw AssertionError("a piece named twice must be refused")
    }

    companion object {
        /** Where the current digest table is written for the G8 runner, relative to the app module. */
        const val DIGEST_ARTEFACT = "build/native_measure/i4_digests.txt"
    }

    // ── Bite: the normalisation keeps tokens and drops only comments ───────────────────

    @Test
    fun `a comment edit leaves a source digest unchanged and a token edit moves it`() {
        val base = "// head\nval y = a * b + c /* why */\n"
        assertEquals(digest(normalisedSource(base)), digest(normalisedSource("// other head\nval y = a * b + c /* changed */\n\n")))
        assertNotEquals(digest(normalisedSource(base)), digest(normalisedSource("// head\nval y = a * (b + c) /* why */\n")))
    }

    @Test
    fun `a CMake comment edit leaves the flag pieces unchanged and a flag edit moves them`() {
        fun cmake(flags: String, note: String) = """
            # $note
            set(CMAKE_CXX_STANDARD 20)
            set(RESAMPLER_CASCADE_COMPILE_OPTIONS
                -Wall -O3   # $note
                $flags
            )
            target_compile_options(voxmachina_secundus_transport PRIVATE -fvisibility=hidden)
            set_source_files_properties(loudness_scan_meter.cpp loudness_scan_meter_jni.cpp PROPERTIES
                COMPILE_OPTIONS "${'$'}{RESAMPLER_CASCADE_COMPILE_OPTIONS}"
            )
        """.trimIndent()
        val base = cmakeFlagPieces(cmake("-ffp-contract=off -fno-fast-math", "one"))
        assertEquals(base, cmakeFlagPieces(cmake("-ffp-contract=off   -fno-fast-math", "two")))
        assertNotEquals(base, cmakeFlagPieces(cmake("-ffp-contract=fast -fno-fast-math", "one")))
    }

    @Test
    fun `a meter source without the house flags or named twice fails the extraction`() {
        val withoutFlags = """
            set(CMAKE_CXX_STANDARD 20)
            set(RESAMPLER_CASCADE_COMPILE_OPTIONS -O3)
            target_compile_options(voxmachina_secundus_transport PRIVATE -fvisibility=hidden)
            set_source_files_properties(loudness_scan_meter.cpp loudness_scan_meter_jni.cpp PROPERTIES COMPILE_OPTIONS "-O2")
        """.trimIndent()
        assertFailsWith { cmakeFlagPieces(withoutFlags) }
        val twice = """
            set(CMAKE_CXX_STANDARD 20)
            set(RESAMPLER_CASCADE_COMPILE_OPTIONS -O3)
            target_compile_options(voxmachina_secundus_transport PRIVATE -fvisibility=hidden)
            set_source_files_properties(loudness_scan_meter.cpp loudness_scan_meter_jni.cpp PROPERTIES COMPILE_OPTIONS "${'$'}{RESAMPLER_CASCADE_COMPILE_OPTIONS}")
            set_source_files_properties(loudness_scan_meter.cpp PROPERTIES COMPILE_OPTIONS "-O2")
        """.trimIndent()
        assertFailsWith { cmakeFlagPieces(twice) }
        assertFailsWith { ndkVersionPiece("android {\n    ndkVersion = \"1\"\n    ndkVersion = \"2\"\n}") }
    }

    private fun assertFailsWith(block: () -> Unit) {
        val failed = try { block(); false } catch (e: IllegalArgumentException) { true }
        if (!failed) throw AssertionError("expected the extraction to refuse")
    }
}
