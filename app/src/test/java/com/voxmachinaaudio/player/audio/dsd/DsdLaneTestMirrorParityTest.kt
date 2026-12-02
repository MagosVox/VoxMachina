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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unfolded Descent, campaign close (Reductor docket: "heretical test copies of text-identical code"): the two DSD lanes' tests that are the SAME FILE with the package line changed
 * are kept as mirrors (a shared test cannot span the lanes: the two classes under test are distinct types in separate packages, and the heretical lane is segregated by law, so neither a common
 * supertype nor a cross-lane import exists to fold them into), and their sameness is now ENFORCED instead of merely claimed in a "MIRROR:" comment. A change to one that is not made to the other
 * fails here.
 *
 * Mirrors held: `ClampedDsdByteReaderTest.kt`, `DsdToPcmSourceStateMachineTest.kt`. Not held here, by design: `DsdByteReaderStrideContractTest.kt` (the engine's has the Swappable arm, the
 * heretical lane has no swappable reader) and the DST tests (each lane's own builder and fixtures).
 *
 * Every test carries TA1/TA2/TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdLaneTestMirrorParityTest {

    private val mirrors = listOf("ClampedDsdByteReaderTest", "DsdToPcmSourceStateMachineTest")

    private fun repoFile(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir?.parentFile
        }
        return null
    }

    /** The file with comments removed (the MIRROR note differs by construction), the package line removed, and whitespace collapsed. */
    private fun normalised(text: String): String = text.replace("\r\n", "\n")
        .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        .replace(Regex("//[^\n]*"), "")
        .lines().filter { !it.trim().startsWith("package ") }
        .joinToString("\n").replace(Regex("\\s+"), " ").trim()

    private fun pair(name: String): Pair<String, String> {
        val base = "app/src/test/java/com/voxmachinaaudio/player"
        val e = repoFile("$base/audio/dsd/$name.kt") ?: throw AssertionError("engine mirror $name.kt not found from ${System.getProperty("user.dir")}")
        val h = repoFile("$base/heretical/dsd/$name.kt") ?: throw AssertionError("heretical mirror $name.kt not found from ${System.getProperty("user.dir")}")
        return e.readText() to h.readText()
    }

    // TA1: for ClampedDsdByteReaderTest.kt and DsdToPcmSourceStateMachineTest.kt, the engine file (audio/dsd) and the heretical file (heretical/dsd), with comments, the package line and whitespace
    //   removed, are EQUAL; each normalised text is non-trivial (> 2000 chars), so an empty pair cannot pass. Mutations caught: a test edited, added or deleted in one lane only.
    // TA2: the heretical lane (processing-active sessions) decodes DSD with the same clamp and the same state machine as the engine lane, and each lane's tests say so identically; a divergence
    //   between the two copies would let one lane's behaviour drift from the other's under a green suite.
    // TA3: Rite of the Unfolded Descent I8 (lane parity: equal by test or each divergence a committed row); the Reductor docket item "heretical test copies of text-identical code".
    @Test
    fun `the mirrored lane tests are the same file with the package line changed`() {
        for (name in mirrors) {
            val (engine, heretical) = pair(name)
            val e = normalised(engine)
            val h = normalised(heretical)
            assertEquals("$name: the engine and heretical copies diverge (edit both, or commit a divergence row)", e, h)
            assertTrue("$name: the normalised mirror is almost empty (${e.length} chars)", e.length > 2000)
        }
    }

    // TA1: POSITIVE CONTROL of [normalised]: a copy with its package line changed and its comments differing is equal to the original; a copy with one assertion line altered is NOT equal, and a copy
    //   with a test method deleted is NOT equal (the real ClampedDsdByteReaderTest.kt text is the base; the files on disk are never touched).
    // TA2: guards the parity test above from passing blind (a normaliser that erased everything would call any two files equal and a lane could drift under a green suite).
    // TA3: the TA2 charter requirement that a guard be proven to bite; I8.
    @Test
    fun `positive control - the mirror normaliser equates a package change and sees a real edit`() {
        val (engine, _) = pair("ClampedDsdByteReaderTest")
        val repackaged = engine.replace("package com.voxmachinaaudio.player.audio.dsd", "package com.voxmachinaaudio.player.heretical.dsd") + "\n// a trailing comment\n"
        assertEquals(normalised(engine), normalised(repackaged))
        val lines = engine.lines().toMutableList()
        val at = lines.indexOfFirst { l -> l.trim().let { !it.startsWith("*") && !it.startsWith("/") && it.contains("assert") && it.contains("(") } }
        assertTrue("an assertion line was found in the code of the base", at >= 0)
        lines[at] = lines[at].replaceFirst("assert", "assume")
        val edited = lines.joinToString("\n")
        assertNotEquals("one altered assertion call must register", normalised(engine), normalised(edited))
        val firstTest = engine.indexOf("@Test")
        val dropped = engine.removeRange(firstTest, firstTest + "@Test".length)
        assertNotEquals("one deleted @Test annotation must register", normalised(engine), normalised(dropped))
    }
}
