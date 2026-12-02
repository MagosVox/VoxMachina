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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unfolded Descent, G2-A (Juris P2-7): the I3 negative scope, witnessed as far as a plain JVM reaches.
 *
 * WHAT REACHES AND WHAT DOES NOT. The session builders (SessionCreationDispatcher's DSD arms, HereticalSessionFactory.buildAudioSource) need an Android
 * context and the native library, and construct their sources inline; no plain-JVM test can run a native-DSD or DoP session and count decimators. The
 * constructor funnel is reached (DsdToPcmSourceStateMachineTest `the decimator factory is called exactly once per source and never otherwise`). This census
 * pins the other half by source structure: the production sites that construct a [DsdToPcmSource] (the only door to a decimator handle) are exactly the four
 * PCM-conversion arms, and the native-DSD and DoP paths are not among them. The narrowest REAL witness still owed is an androidTest that opens a native-DSD
 * and a DoP session and asserts the JNI handle registry holds no decimator handle (the registry has no public live count today; adding one is a production edit).
 *
 * Idiom: [DsdHeaderProbeCallerCensusSourceGrepTest] (whole-tree census over app/src/main/java, comment lines blanked). Each test carries TA1, TA2, TA3
 * per Doctrine/test_attestation_charter.md.
 */
class DsdDecimatorConstructionCensusSourceGrepTest {

    private val mainRoot: File by lazy {
        listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
    }

    private val pkg = "com/voxmachinaaudio/player"

    private fun code(text: String): String = text.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else line
    }

    private fun relativeOf(file: File): String = file.relativeTo(mainRoot).path.replace('\\', '/').removePrefix("$pkg/")

    private fun census(regex: Regex): Map<String, Int> =
        mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { relativeOf(it) to regex.findAll(code(it.readText())).count() }
            .filterValues { it > 0 }

    private fun source(relative: String): String = code(File(mainRoot, "$pkg/$relative").readText())

    // TA1: censuses `DsdToPcmSource(` constructions over every main Kotlin source (comments blanked; the class declaration is not a construction) and asserts exactly: SessionCreationDispatcher 1 (the DSD
    //      cold-start PCM-fallback arm), QueueEventBridge 1 (the pre-warm of that same fallback), LoudnessMeasurementDecoder 1 (the offline measurement, F-UD-M) and heretical HereticalSessionFactory 1 (the
    //      heretical DSD to PCM transcode); that `DsdDecimatorBridge(` is constructed only in the two `bridgeDecimator` defaults (one per lane); that the dispatcher's one site is preceded within 4000 characters by the
    //      "DSD cold-start fallback" marker and the heretical site by the "DSD→PCM transcode" marker (the two arms that exist to convert DSD to PCM); and that no decimator construction appears in
    //      the native-DSD or DoP files (DsdNativeTransport*, DopPacker*, DopPayloadAssembler*). POSITIVE CONTROL: the census regexp counts a planted construction and ignores a class declaration and a comment.
    // TA2: a bit-perfect listener playing native DSD or DoP never has a decimator (a native handle of up to a mebibyte and a filter running on the DSD bits) stood up behind their back; the decimator exists only on
    //      the paths that convert DSD to PCM.
    // TA3: Rite of the Unfolded Descent I3 (negative scope: native DSD and DoP create no decimator; the BP + DSD + DVC fallback is inside by inheritance), campaign section 9; G2-A Juris P2-7. STRUCTURAL: it holds the
    //      census, not a running session; see the class KDoc for the real witness still owed on a device.
    @Test
    fun `DSD to PCM sources are built at exactly the four conversion arms and never on a native DSD or DoP path`() {
        val construct = Regex("""(?<![\w])DsdToPcmSource\(""")
        val planted = "class DsdToPcmSource internal constructor(\n// DsdToPcmSource(x)\nval s = DsdToPcmSource(a)\nval t = com.x.DsdToPcmSource(b)"
        assertEquals("positive control: a bare and a qualified construction counted, declaration and comment ignored", 2, construct.findAll(code(planted)).count())
        val sites = census(Regex("""(?<![\w])DsdToPcmSource\("""))
        assertEquals(
            mapOf(
                "engine/session/SessionCreationDispatcher.kt" to 1,
                "engine/queue/QueueEventBridge.kt" to 1,
                "data/loudness/LoudnessMeasurementDecoder.kt" to 1,
                "heretical/session/HereticalSessionFactory.kt" to 1,
            ),
            sites.filterKeys { !it.startsWith("audio/dsd/DsdToPcmSource") && !it.startsWith("heretical/dsd/DsdToPcmSource") },
        )

        val bridges = census(Regex("""(?<![\w])DsdDecimatorBridge\(""")).filterKeys { !it.endsWith("DsdDecimatorBridge.kt") }
        assertEquals(mapOf("audio/dsd/DsdToPcmSource.kt" to 1, "heretical/dsd/DsdToPcmSource.kt" to 1), bridges)

        val dispatcher = source("engine/session/SessionCreationDispatcher.kt")
        val dispatcherSite = dispatcher.indexOf("DsdToPcmSource(")
        assertTrue(dispatcherSite > 0)
        assertTrue(
            "the dispatcher's one site sits in the DSD cold-start PCM-fallback arm",
            dispatcher.substring(maxOf(0, dispatcherSite - 4000), dispatcherSite).contains("DSD cold-start fallback"),
        )
        val factory = source("heretical/session/HereticalSessionFactory.kt")
        val factorySite = factory.indexOf("DsdToPcmSource(")
        assertTrue(factorySite > 0)
        assertTrue(
            "the heretical site sits in the DSD to PCM transcode arm",
            factory.substring(maxOf(0, factorySite - 4000), factorySite).contains("DSD→PCM transcode"),
        )

        val nativeOrDop = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> listOf("DsdNativeTransport", "DopPacker", "DopPayloadAssembler", "NativeDopPacking").any { f.name.startsWith(it) } }.toList()
        assertTrue("the native-DSD and DoP files were found", nativeOrDop.isNotEmpty())
        for (f in nativeOrDop) {
            val text = code(f.readText())
            assertFalse("${f.name} must not build a decimator", text.contains("DsdToPcmSource(") || text.contains("DsdDecimatorBridge("))
        }
    }
}
