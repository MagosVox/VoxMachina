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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unfolded Descent, G4 close: structural source pins of the Sovereign Decimator's ARITHMETIC CONTRACT, mirroring
 * [ResamplerCascadeSourcePinsTest] (the cascade's flag site) for the decimator's own flag site.
 *
 * The contract (the Regent's ruling "the Furnace's FMA lever", 2026-11-07): the decimator's multibit FIR stages fuse each tap into its accumulator by a SPELLED fused
 * multiply-add (`vfma`, one rounding), never by the compiler's choice; contraction is OFF at the one CMake flag site
 * (`VOX_DSD_DECIMATOR_COMPILE_OPTIONS`: `-ffp-contract=off -fno-fast-math`, plus the level) and by a pragma that travels with the code; the TU refuses to build
 * under `-ffast-math`. The host bit-exactness tests prove the bytes; these pins hold the flags and the spelling that keep a compiler (aarch64 fuses by default) from
 * contracting, reassociating or licensing what the source does not say.
 *
 * Unlike the cascade pins these FAIL (never skip) when the tree is not on disk: the decimator is the unit a bit-perfect listener's DSD passes through.
 * Every test carries TA1/TA2/TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdDecimatorSourcePinsTest {

    private companion object {
        const val TU = "dsd_decimator.cpp"
        const val SITE = "VOX_DSD_DECIMATOR_COMPILE_OPTIONS"

        /** Floating-point licences no decimator flag site may take. */
        val LICENCES = listOf(
            "-ffast-math", "-Ofast", "-ffp-contract=fast", "-ffp-contract=on", "-funsafe-math-optimizations",
            "-fassociative-math", "-freciprocal-math", "-ffinite-math-only", "-fno-signed-zeros",
        )

        /** A licence taken INSIDE the TU: contraction switched on, or per-function optimisation overrides. */
        val PRAGMA_LICENCE = Regex("""#\s*pragma\s+(?:STDC\s+FP_CONTRACT\s+ON|clang\s+fp\s+contract\s*\(\s*(?:fast|on)\s*\)|GCC\s+optimize)""")

        /** The pragma that travels with the code: contraction off for the TU. */
        val CONTRACT_OFF = Regex("""#\s*pragma\s+clang\s+fp\s+contract\s*\(\s*off\s*\)""")

        /** The TU's refusal to build under -ffast-math (the condition may also name __FINITE_MATH_ONLY__): an `#if defined(__FAST_MATH__)...` line immediately followed by `#error`. */
        val FAST_MATH_GUARD = Regex("""#\s*if([^\n]*)\n\s*#\s*error""")

        /** What the guard's condition must name, all on the one `#if` line: -ffast-math, -ffinite-math-only (clang defines it alone) and, on arm, -funsafe-math-optimizations. */
        val GUARD_TOKENS = listOf("__FAST_MATH__", "__FINITE_MATH_ONLY__", "__ARM_FP_FAST")

        /** A bare accumulation in a kernel: `acc += ...` or `acc = acc + ...` (a, b, a0..a3, b0..b3 are firRun's accumulators). */
        val BARE_ACCUMULATION = Regex("""\b([ab][0-3]?)\s*(?:\+=|=\s*\1\s*\+)""")

        /** The FMA spellings in the firRun body: 4 outputs x 2 vectors in the unrolled loop, 2 in the tail loop. */
        const val EXPECTED_VFMA_IN_FIRRUN = 10
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "app/src/main/cpp/CMakeLists.txt").isFile) return dir!!
            dir = dir?.parentFile
        }
        throw AssertionError("app/src/main/cpp/CMakeLists.txt not found from ${System.getProperty("user.dir")}")
    }

    private fun stripCpp(t: String): String =
        t.replace("\r\n", "\n").replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    private fun stripCmake(t: String): String = t.replace("\r\n", "\n").replace(Regex("#[^\n]*"), "")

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

    /** The CMake flag-site and property violations of a comment-stripped CMakeLists text. Empty when the contract holds. */
    private fun cmakeViolations(cmake: String): List<String> {
        val bad = ArrayList<String>()
        val sites = Regex("""set\(\s*$SITE\b""").findAll(cmake).toList()
        if (sites.size != 1) {
            bad.add("expected exactly one $SITE flag site, found ${sites.size}")
        } else {
            val tokens = cmake.substring(balanced(cmake, sites[0].range.first, '(', ')')!!).removePrefix("(").removeSuffix(")").trim().split(Regex("\\s+"))
            if ("-ffp-contract=off" !in tokens) bad.add("the flag site lacks -ffp-contract=off")
            if ("-fno-fast-math" !in tokens) bad.add("the flag site lacks -fno-fast-math")
            LICENCES.filter { it in tokens }.forEach { bad.add("the flag site takes the licence $it") }
        }
        val props = Regex("""set_source_files_properties\s*\(""").findAll(cmake).map { cmake.substring(balanced(cmake, it.range.last, '(', ')')!!) }.toList()
        val naming = props.filter { Regex("""(?<![\w./])${Regex.escape(TU)}""").containsMatchIn(it) }
        if (naming.isEmpty()) {
            bad.add("no set_source_files_properties names $TU")
        }
        naming.forEach { p ->
            if (!p.contains("COMPILE_OPTIONS \"\${$SITE}\"")) bad.add("a property naming $TU does not apply \${$SITE}: $p")
            val listed = p.substringBefore("PROPERTIES").removePrefix("(").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (listed != listOf(TU)) bad.add("the $TU property names other files too: $listed")
        }
        return bad
    }

    /** The source violations of a comment-stripped dsd_decimator.cpp text. Empty when the contract holds. */
    private fun tuViolations(tu: String): List<String> {
        val bad = ArrayList<String>()
        if (!CONTRACT_OFF.containsMatchIn(tu)) bad.add("no `#pragma clang fp contract(off)`")
        PRAGMA_LICENCE.find(tu)?.let { bad.add("licence pragma `${it.value}`") }
        // The guard: an `#if` line followed by `#error` whose condition names every token of GUARD_TOKENS (the fast-math, finite-math and arm-fast-fp macros).
        val conditions = FAST_MATH_GUARD.findAll(tu).map { it.groupValues[1] }.toList()
        for (token in GUARD_TOKENS) {
            if (conditions.none { it.contains(token) }) bad.add("no `#if ... $token ...` + `#error` guard")
        }
        val sig = Regex("""void\s+firRun\s*\(""").find(tu)
        if (sig == null) {
            bad.add("firRun not found")
            return bad
        }
        val body = tu.substring(balanced(tu, tu.indexOf(')', sig.range.last), '{', '}')!!)
        val spelled = Regex("""=\s*vfma\s*\(""").findAll(body).count()
        if (spelled != EXPECTED_VFMA_IN_FIRRUN) bad.add("firRun spells $spelled vfma accumulations, expected $EXPECTED_VFMA_IN_FIRRUN")
        BARE_ACCUMULATION.find(body)?.let { bad.add("firRun has a bare accumulation `${it.value}`") }
        val vfma = Regex("""inline\s+v4d\s+vfma\s*\(""").find(tu)
        if (vfma == null) {
            bad.add("vfma not found")
        } else {
            val vb = tu.substring(balanced(tu, tu.indexOf(')', vfma.range.last), '{', '}')!!)
            if (!vb.contains("__builtin_elementwise_fma(a, b, acc)")) bad.add("vfma no longer lowers to __builtin_elementwise_fma(a, b, acc)")
            if (!vb.contains("std::fma(a[0], b[0], acc[0])")) bad.add("vfma's non-clang branch no longer spells std::fma lane by lane")
        }
        return bad
    }

    private fun cleanCmake(): String = stripCmake(File(repoRoot(), "app/src/main/cpp/CMakeLists.txt").readText())
    private fun cleanTu(): String = stripCpp(File(repoRoot(), "app/src/main/cpp/$TU").readText())

    // TA1: app/src/main/cpp/CMakeLists.txt (comments stripped): `set(VOX_DSD_DECIMATOR_COMPILE_OPTIONS ...)` appears EXACTLY ONCE (the one flag site) and carries `-ffp-contract=off`
    //   and `-fno-fast-math` and no floating-point licence (-ffast-math, -Ofast, -ffp-contract=fast|on, -funsafe-math-optimizations, -fassociative-math, -freciprocal-math,
    //   -ffinite-math-only, -fno-signed-zeros); every `set_source_files_properties(...)` naming dsd_decimator.cpp names ONLY that file and applies COMPILE_OPTIONS "${VOX_DSD_DECIMATOR_COMPILE_OPTIONS}"
    //   (and at least one such property exists). The optimisation level (-O3) is deliberately NOT pinned.
    //   Mutations caught: either flag dropped; a second, divergent site; a licence added to the site; the property moved off the variable or broadened to other files.
    // TA2: -ffp-contract=off keeps the compiler from fusing a multiply-add the source did not spell; without it the phone's compiler (aarch64 fuses by default) and the host's would round
    //   differently and the DSD a listener's DAC receives, decimated to PCM, would no longer be the measured, golden-pinned stream.
    // TA3: the Regent's ruling "the Furnace's FMA lever" (2026-11-07); G4 docket (the decimator's own flag site); I1 / I12 (no output bit moves); mirrors ResamplerCascadeSourcePinsTest I-C1.
    @Test
    fun `the decimator keeps -ffp-contract=off -fno-fast-math at its one flag site and applies it to its one TU`() {
        assertEquals(emptyList<String>(), cmakeViolations(cleanCmake()))
    }

    // TA1: dsd_decimator.cpp (comments stripped): carries `#pragma clang fp contract(off)`; carries no licence pragma (STDC FP_CONTRACT ON, clang fp contract(fast|on), GCC optimize);
    //   refuses to build under -ffast-math, -ffinite-math-only or an arm fast-fp build (ONE `#if` line naming __FAST_MATH__, __FINITE_MATH_ONLY__ and __ARM_FP_FAST, immediately followed by `#error`);
    //   `vfma` lowers to `__builtin_elementwise_fma(a, b, acc)` (clang) with the `std::fma` lane-by-lane twin elsewhere; and `firRun` spells EXACTLY ten `= vfma(` accumulations
    //   (the unrolled loop's eight and the tail loop's two) and contains no bare accumulation (`acc += ...` or `acc = acc + ...`).
    //   Mutations caught: the pragma deleted; a contraction-on pragma; the guard deleted; an accumulation reverted to `a + h * x`; one vfma dropped; the fma builtin replaced.
    // TA2: the decimator's FIR sums are the bits a bit-perfect listener's PCM path carries; a build that fused or reassociated them differently on the phone than on the host would deliver a
    //   stream the golden-pinned, bench-measured design does not describe, and a bare `a + h * x` would leave the fusing to whichever compiler happened to build it.
    // TA3: the Regent's ruling "the Furnace's FMA lever" (2026-11-07); G4 docket (flag-site pin); I1 / I12; mirrors ResamplerCascadeSourcePinsTest (never contracted; the spelled fma).
    @Test
    fun `the decimator TU spells its fused multiply-adds, turns contraction off and refuses fast-math`() {
        assertEquals(emptyList<String>(), tuViolations(cleanTu()))
    }

    // TA1: POSITIVE CONTROL of cmakeViolations and tuViolations on planted text, built by in-memory MUTATION OF THE REAL SOURCES (the files on disk are never touched): each of the following is
    //   caught by exactly the named violation and the unmutated text is clean: CMake - `-ffp-contract=off` dropped; `-fno-fast-math` dropped; `-ffast-math` added; the property pointed at another
    //   variable; the flag site duplicated. TU - `#pragma clang fp contract(off)` deleted; `#pragma clang fp contract(fast)` added; the `#error` line deleted; a firRun accumulation reverted to
    //   `a0 = a0 + ha * ld4(x0 + t)`; a firRun accumulation reverted to `a0 += ...`; one vfma call dropped from firRun; the builtin renamed; one of the three guard macros dropped from the `#if` line.
    // TA2: guards the two pins above from passing blind: a scanner that missed a deleted pragma or a reverted accumulation would read green while the phone fused or reordered the sums the host did not.
    // TA3: the PositiveControl_ precedent (ResamplerCascadeSourcePinsTest); the Regent's ruling "the Furnace's FMA lever" (2026-11-07).
    @Test
    fun `positive control - the pins see each planted mutation of the real flag site and kernel`() {
        val cmake = cleanCmake()
        val tu = cleanTu()
        assertEquals(emptyList<String>(), cmakeViolations(cmake))
        assertEquals(emptyList<String>(), tuViolations(tu))

        fun mutate(text: String, from: String, to: String): String {
            assertTrue("the mutation anchor is present once: $from", text.indexOf(from) >= 0 && text.indexOf(from) == text.lastIndexOf(from))
            return text.replace(from, to)
        }
        fun assertCaught(label: String, found: List<String>, needle: String) {
            assertTrue("$label: expected a violation containing '$needle', got $found", found.any { it.contains(needle) })
        }

        val site = Regex("""set\(\s*$SITE\b""").find(cmake)!!
        val siteText = cmake.substring(balanced(cmake, site.range.first, '(', ')')!!)
        assertCaught("-ffp-contract=off dropped", cmakeViolations(cmake.replace(siteText, siteText.replace("-ffp-contract=off", ""))), "lacks -ffp-contract=off")
        assertCaught("-fno-fast-math dropped", cmakeViolations(cmake.replace(siteText, siteText.replace("-fno-fast-math", ""))), "lacks -fno-fast-math")
        assertCaught("-ffast-math added", cmakeViolations(cmake.replace(siteText, siteText.replace("-fno-fast-math", "-fno-fast-math -ffast-math"))), "takes the licence -ffast-math")
        assertCaught("property off the variable", cmakeViolations(mutate(cmake, "COMPILE_OPTIONS \"\${$SITE}\"", "COMPILE_OPTIONS \"\${OTHER_OPTIONS}\"")), "does not apply")
        assertCaught("flag site duplicated", cmakeViolations(cmake + "\nset($SITE -O2)\n"), "exactly one")

        assertCaught("pragma deleted", tuViolations(mutate(tu, "#pragma clang fp contract(off)", "")), "no `#pragma clang fp contract(off)`")
        assertCaught("contract(fast) added", tuViolations(tu + "\n#pragma clang fp contract(fast)\n"), "licence pragma")
        assertCaught("guard #error deleted", tuViolations(Regex("""(#\s*if[^\n]*__FAST_MATH__[^\n]*\n)\s*#\s*error[^\n]*""").replace(tu, "$1")), "__FAST_MATH__")
        assertCaught("accumulation reverted to a + h * x", tuViolations(mutate(tu, "a0 = vfma(ha, ld4(x0 + t), a0);", "a0 = a0 + ha * ld4(x0 + t);")), "bare accumulation")
        assertCaught("accumulation reverted to +=", tuViolations(mutate(tu, "b3 = vfma(hb, ld4(x3 + t + 4), b3);", "b3 += hb * ld4(x3 + t + 4);")), "bare accumulation")
        assertCaught("one vfma dropped", tuViolations(mutate(tu, "b0 = vfma(hb, ld4(x0 + t + 4), b0);", "")), "spells 9 vfma")
        assertCaught("builtin renamed", tuViolations(mutate(tu, "__builtin_elementwise_fma(a, b, acc)", "(a * b + acc)")), "vfma no longer lowers")
        assertCaught("__FINITE_MATH_ONLY__ dropped from the guard", tuViolations(mutate(tu, " || (defined(__FINITE_MATH_ONLY__) && __FINITE_MATH_ONLY__)", "")), "__FINITE_MATH_ONLY__")
        assertCaught("__ARM_FP_FAST dropped from the guard", tuViolations(mutate(tu, " || defined(__ARM_FP_FAST)", "")), "__ARM_FP_FAST")
        assertCaught("__FAST_MATH__ dropped from the guard", tuViolations(mutate(tu, "#if defined(__FAST_MATH__) || ", "#if ")), "__FAST_MATH__")
    }
}
