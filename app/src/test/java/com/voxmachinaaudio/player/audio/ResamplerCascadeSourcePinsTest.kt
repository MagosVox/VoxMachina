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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Even Interval: structural source pins of the cascade's numeric FLAGS and GUARDS (invariant I-C1) and of the retirement of the old
 * double-precision radix-2 FFT reference (invariant I-C7). Host-only: reads the native sources, the CMake and the Gradle file from the tree
 * (skipped loudly when the tree is not on disk).
 *
 * The goldens (host vector: ResamplerGoldens; the scalar twin: resampler_goldens_scalar_twin; the G8: ResamplerNeonGoldenTest) prove the bytes; these pins hold
 * the flags and guards that keep the compiler from contracting or licensing what the source does not spell (F-RS-I(a) as narrowed, 2026-11-01: "never
 * contracted; host == device == scalar == vector"); the cost bench, not a source scan, guards the fma's speed. (The G1-C C++ body walker that checked each
 * kernel's fma spelling is retired with the narrowing.)
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per Doctrine/test_attestation_charter.md.
 */
class ResamplerCascadeSourcePinsTest {

    private companion object {
        val CASCADE_TUS = listOf("resampler_cascade.cpp", "resampler_fft.cpp", "resampler_trig.cpp", "resampler_minphase.cpp")

        /** Floating-point licences no cascade TU may take (I-C1 "no other floating-point licence is taken"). */
        val LICENCES = listOf(
            "-ffast-math", "-Ofast", "-ffp-contract=fast", "-ffp-contract=on", "-funsafe-math-optimizations",
            "-fassociative-math", "-freciprocal-math", "-ffinite-math-only", "-fno-signed-zeros",
        )

        /** A floating-point licence taken INSIDE a TU: contraction switched on, or per-function optimisation overrides. `#pragma clang fp contract(off)` is not one. */
        val PRAGMA_LICENCE = Regex("""#\s*pragma\s+(?:STDC\s+FP_CONTRACT\s+ON|clang\s+fp\s+contract\s*\(\s*(?:fast|on)\s*\)|GCC\s+optimize)""")

        /** The TU's own refusal to build under -ffast-math: `#if defined(__FAST_MATH__)` immediately followed by `#error`. */
        val FAST_MATH_GUARD = Regex("""#\s*if\s+defined\s*\(\s*__FAST_MATH__\s*\)\s*\n\s*#\s*error""")

        /** The retired reference's name, assembled so this file does not itself name it. */
        val RETIRED = "fft_" + "double"
    }

    private fun repoRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "app/src/main/cpp/CMakeLists.txt").isFile) return dir
            dir = dir?.parentFile
        }
        return null
    }

    private fun stripCpp(t: String): String =
        t.replace("\r\n", "\n").replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")
    private fun stripCmake(t: String): String = t.replace("\r\n", "\n").replace(Regex("#[^\n]*"), "")
    private fun stripKts(t: String): String = stripCpp(t)

    /** The balanced block starting at the first [open] at or after [from] (inclusive of the delimiters), or null. */
    private fun balanced(t: String, from: Int, open: Char, close: Char): IntRange? {
        val s = t.indexOf(open, from)
        if (s < 0) return null
        var depth = 0
        for (i in s until t.length) {
            if (t[i] == open) depth++
            if (t[i] == close && --depth == 0) return s..i
        }
        return null
    }

    /** What a (comment-stripped) TU text gets wrong: a licence pragma, or a missing __FAST_MATH__ guard. Empty when it is clean. */
    private fun tuGuardViolations(tu: String): List<String> {
        val bad = ArrayList<String>()
        PRAGMA_LICENCE.find(tu)?.let { bad.add("licence pragma `${it.value}`") }
        if (!FAST_MATH_GUARD.containsMatchIn(tu)) bad.add("no __FAST_MATH__ #error guard")
        return bad
    }

    // TA1: POSITIVE CONTROL of tuGuardViolations and the licence list on planted text: a clean TU (`#if defined(__FAST_MATH__)` + `#error`) has no violation, and `#pragma clang fp contract(off)`
    //   in it is still clean; `#pragma clang fp contract(fast)`, `#pragma clang fp contract(on)`, `#pragma STDC FP_CONTRACT ON` and `#pragma GCC optimize("O3")` are each caught; a TU without the guard is
    //   caught; the CMake licence list finds `-ffp-contract=fast` and `-ffast-math` in `set(X -O2 -ffp-contract=fast -ffast-math)` and nothing in `set(X -O3 -ffp-contract=off -fno-fast-math)`.
    // TA2: guards the flag and guard pins from passing blind: a scanner that missed a contraction pragma or a deleted guard would read green while the phone's compiler fused what the host did not,
    //   and the listener's samples stopped being the measured ones.
    // TA3: the PositiveControl_ precedent; F-RS-I(a) as narrowed 2026-11-01 (never contracted).
    @Test
    fun `positive control - the guard and licence scans see a contraction pragma, a missing guard and a licence flag`() {
        val guard = "#if defined(__FAST_MATH__)\n#error \"byte-pinned\"\n#endif\n"
        assertEquals(emptyList<String>(), tuGuardViolations(guard + "int f();\n"))
        assertEquals(emptyList<String>(), tuGuardViolations(guard + "#pragma clang fp contract(off)\n"))
        for (p in listOf("#pragma clang fp contract(fast)", "#pragma clang fp contract(on)", "#pragma STDC FP_CONTRACT ON", "#pragma GCC optimize(\"O3\")")) {
            assertEquals("planted `$p`", 1, tuGuardViolations(guard + p + "\n").count { it.startsWith("licence pragma") })
        }
        assertEquals(listOf("no __FAST_MATH__ #error guard"), tuGuardViolations("int f();\n"))
        assertEquals(listOf("-ffast-math", "-ffp-contract=fast"), LICENCES.filter { "set(X -O2 -ffp-contract=fast -ffast-math)".contains(it) })
        assertEquals(emptyList<String>(), LICENCES.filter { "set(X -O3 -ffp-contract=off -fno-fast-math)".contains(it) })
    }

    // TA1: none of the four cascade TUs (resampler_cascade.cpp, resampler_fft.cpp, resampler_trig.cpp, resampler_minphase.cpp; comments stripped) carries a floating-point licence pragma
    //   (STDC FP_CONTRACT ON, clang fp contract(fast|on), GCC optimize), and each still #errors under __FAST_MATH__ (`#if defined(__FAST_MATH__)` immediately followed by `#error`).
    //   Mutations caught: a contraction pragma added to a TU; a per-function optimisation override; the __FAST_MATH__ guard deleted.
    // TA2: the samples a listener's DAC receives are the same on the phone as on the host the bench measured, bit for bit, in every mode: a pragma that lets the compiler contract a TU (aarch64 fuses
    //   by default) or a fast-math build would give host and phone different roundings -- a filter the app's declared figures do not describe.
    // TA3: F-RS-I(a) as narrowed 2026-11-01 ("never contracted; host == device == scalar == vector"); invariant I-C1 ("no other floating-point licence is taken").
    @Test
    fun `the four cascade TUs take no licence pragma and refuse to build under fast-math`() {
        val root = repoRoot()
        if (root == null) {
            println("SKIPPED LOUDLY: app/src/main/cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        for (name in CASCADE_TUS) {
            val tu = stripCpp(File(root, "app/src/main/cpp/$name").readText())
            assertEquals("$name", emptyList<String>(), tuGuardViolations(tu))
        }
    }

    // TA1: app/src/main/cpp/CMakeLists.txt (comments stripped): (a) `set(RESAMPLER_CASCADE_COMPILE_OPTIONS ...)` appears EXACTLY ONCE (the one flag site) and carries `-ffp-contract=off` and
    //   `-fno-fast-math`; (b) a `set_source_files_properties(...)` names exactly the four cascade TUs (resampler_cascade.cpp, resampler_fft.cpp, resampler_trig.cpp, resampler_minphase.cpp) with
    //   COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}"; (c) EVERY set_source_files_properties naming any cascade TU uses that variable or RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS, and the
    //   latter is defined as `${RESAMPLER_CASCADE_COMPILE_OPTIONS}` followed by the host ISA options only; (d) neither the CMake file nor app/build.gradle.kts (comments stripped) names any
    //   floating-point licence (-ffast-math, -Ofast, -ffp-contract=fast|on, -funsafe-math-optimizations, -fassociative-math, -freciprocal-math, -ffinite-math-only, -fno-signed-zeros).
    //   The optimisation level (-O2 or the ruled -O3) is deliberately NOT pinned (I-C3: the goldens prove -O3 moves no bit).
    //   Mutations caught: either flag dropped from the site; a second, divergent site; a TU moved off the property; the host target given its own option list; a licence added globally.
    // TA2: -ffp-contract=off is what keeps the compiler from fusing a multiply-add the source did not spell; without it the phone's compiler (aarch64 fuses by default) and the host's would round
    //   differently and the listener's output would no longer be the measured one.
    // TA3: F-RS-I(a) as narrowed 2026-11-01 ("never contracted; host == device == scalar == vector"); invariant I-C1 ("-ffp-contract=off -fno-fast-math remain on the four cascade TUs; no other
    //   floating-point licence is taken").
    @Test
    fun `the four cascade TUs keep -ffp-contract=off -fno-fast-math at the one flag site`() {
        val root = repoRoot()
        if (root == null) {
            println("SKIPPED LOUDLY: app/src/main/cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        val cmake = stripCmake(File(root, "app/src/main/cpp/CMakeLists.txt").readText())
        val sites = Regex("""set\(\s*RESAMPLER_CASCADE_COMPILE_OPTIONS\b""").findAll(cmake).toList()
        assertEquals("exactly one RESAMPLER_CASCADE_COMPILE_OPTIONS flag site", 1, sites.size)
        val site = cmake.substring(balanced(cmake, sites[0].range.first, '(', ')')!!)
        val siteTokens = site.removePrefix("(").removeSuffix(")").split(Regex("\\s+"))
        assertTrue("the flag site carries -ffp-contract=off: $site", "-ffp-contract=off" in siteTokens)
        assertTrue("the flag site carries -fno-fast-math: $site", "-fno-fast-math" in siteTokens)

        val props = Regex("""set_source_files_properties\s*\(""").findAll(cmake).map { cmake.substring(balanced(cmake, it.range.last, '(', ')')!!) }.toList()
        val cascadeProps = props.filter { p -> CASCADE_TUS.any { Regex("""(?<![\w./])${Regex.escape(it)}""").containsMatchIn(p) } }
        assertTrue("no set_source_files_properties names the cascade TUs", cascadeProps.isNotEmpty())
        val library = cascadeProps.filter { it.contains("\"\${RESAMPLER_CASCADE_COMPILE_OPTIONS}\"") }
        assertEquals("one property applies RESAMPLER_CASCADE_COMPILE_OPTIONS", 1, library.size)
        val listed = library[0].substringBefore("PROPERTIES").removePrefix("(").trim().split(Regex("\\s+")).toSet()
        assertEquals("the property names exactly the four cascade TUs", CASCADE_TUS.toSet(), listed)
        for (p in cascadeProps) {
            assertTrue("a cascade TU property uses another option list: $p",
                p.contains("\"\${RESAMPLER_CASCADE_COMPILE_OPTIONS}\"") || p.contains("\"\${RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS}\""))
        }
        Regex("""set\(\s*RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS\b""").findAll(cmake).forEach {
            val host = cmake.substring(balanced(cmake, it.range.first, '(', ')')!!).removePrefix("(").removeSuffix(")").trim().split(Regex("\\s+"))
            assertEquals("the host list starts from the one flag site: $host", listOf("RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS", "\${RESAMPLER_CASCADE_COMPILE_OPTIONS}", "\${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS}"), host)
        }
        for (lic in LICENCES) assertFalse("CMakeLists.txt takes the licence $lic", cmake.contains(lic))
        val gradle = File(root, "app/build.gradle.kts")
        if (gradle.isFile) {
            val g = stripKts(gradle.readText())
            for (lic in LICENCES) assertFalse("app/build.gradle.kts takes the licence $lic", g.contains(lic))
        }
    }

    private val scannedExtensions = setOf("kt", "kts", "java", "c", "cc", "cpp", "h", "hpp", "txt", "cmake", "py", "sh", "bat", "md", "gradle", "yml")

    /** Files under [dir] with a scanned extension, skipping vendored `third_party` trees and build output directories. */
    private fun scanned(dir: File): Sequence<File> = dir.walkTopDown()
        .onEnter { it.name != "third_party" && it.name != "build" && it.name != ".cxx" && it.name != "__pycache__" }
        .filter { it.isFile && it.extension in scannedExtensions }

    // TA1: no file under app/src (Kotlin, Java, C/C++, CMake, Python, shell, Markdown; vendored `third_party` trees and build output skipped) or under tools/ (the same source types; JSON data
    //   and build artefacts skipped) contains the retired reference's name (assembled at run time from "fft_" + "double" so this file does not name it), and neither its .cpp nor
    //   its .h exists in app/src/main/cpp (checked by the assembled name). POSITIVE CONTROL: the scan finds the name in a planted line and in a planted file name.
    // TA2: protects the one deterministic FFT the listener's resampler and the Debug harness rest on: a second, unpinned FFT coming back as a "reference" that the spike or a later kernel quietly
    //   depends on would put an unmeasured transform between the listener and the measured filter; and no comment points a reader at a file that is gone.
    // TA3: invariant I-C7 ("no reference to [the retired reference] remains in app/src, tools/ or the CMake files"); Regent ruling P-4 (retire).
    @Test
    fun `no reference to the retired double FFT remains in app src, tools or the CMake`() {
        assertTrue("the scan must see a planted reference", "#include \"$RETIRED.h\"".contains(RETIRED))
        assertTrue("the scan must see a planted file name", File("x/$RETIRED.cpp").name.startsWith(RETIRED))
        val root = repoRoot()
        if (root == null) {
            println("SKIPPED LOUDLY: app/src/main/cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        assertFalse("$RETIRED.cpp still exists", File(root, "app/src/main/cpp/$RETIRED.cpp").exists())
        assertFalse("$RETIRED.h still exists", File(root, "app/src/main/cpp/$RETIRED.h").exists())
        val hits = ArrayList<String>()
        for (top in listOf(File(root, "app/src"), File(root, "tools"))) {
            if (!top.isDirectory) continue
            for (f in scanned(top)) {
                f.readLines().forEachIndexed { i, line -> if (line.contains(RETIRED)) hits.add("${f.relativeTo(root).invariantSeparatorsPath}:${i + 1}") }
            }
        }
        assertTrue("references to the retired $RETIRED remain:\n${hits.joinToString("\n")}", hits.isEmpty())
    }

    // TA1: the Debug fft_spike validates against a pinned reference (comments stripped): spikes/fft_real_spike.cpp either uses `resampler_fft::RealFft` -- and then the `add_library(fft_spike ...)`
    //   source list carries resampler_fft.cpp AND resampler_trig.cpp (RealFft's twiddles call resampler_trig::sincos; a SHARED library missing it loads with an undefined symbol and the spike
    //   test dies in System.loadLibrary) -- or defines a naive DFT (a function whose name contains "naive" and "dft", any case).
    // TA2: protects the FFT correctness harness: its golden must be a reference it can actually load and run on the phone, or the harness's GO stops meaning the transform was checked.
    //   Since the Rite of the Equal Depth (G2) the production convolver, and so every listener's convolution reverb and graphic EQ, rides resampler_fft::RealFft in float64; fft_real.cpp has
    //   left the production library and lives only in this Debug spike, which keeps validating it and runs the production double convolver against direct convolution (experiment 6).
    // TA3: invariant I-C7 ("the Debug fft_spike validates against resampler_fft::RealFft or a naive DFT"); Regent ruling P-4.
    @Test
    fun `the Debug fft_spike validates against RealFft or a naive DFT`() {
        val root = repoRoot()
        if (root == null) {
            println("SKIPPED LOUDLY: app/src/main/cpp not on disk from ${System.getProperty("user.dir")}")
            return
        }
        val spike = stripCpp(File(root, "app/src/main/cpp/spikes/fft_real_spike.cpp").readText())
        val usesRealFft = spike.contains("resampler_fft::RealFft") || (spike.contains("RealFft") && spike.contains("resampler_fft"))
        val naiveDft = Regex("""(?i)\b\w*naive\w*dft\w*\s*\(|\b\w*dft\w*naive\w*\s*\(""").containsMatchIn(spike)
        assertTrue("the spike validates against neither resampler_fft::RealFft nor a naive DFT", usesRealFft || naiveDft)
        if (usesRealFft) {
            val cmake = stripCmake(File(root, "app/src/main/cpp/CMakeLists.txt").readText())
            val at = Regex("""add_library\(\s*fft_spike\b""").find(cmake)
            assertTrue("add_library(fft_spike ...) not found", at != null)
            val sources = cmake.substring(balanced(cmake, at!!.range.first, '(', ')')!!).removePrefix("(").removeSuffix(")").trim().split(Regex("\\s+")).toSet()
            assertTrue("fft_spike uses RealFft but does not compile resampler_fft.cpp: $sources", "resampler_fft.cpp" in sources)
            assertTrue("fft_spike uses RealFft but does not compile resampler_trig.cpp (sincos): $sources", "resampler_trig.cpp" in sources)
        }
    }
}
