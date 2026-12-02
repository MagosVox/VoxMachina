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

package com.voxmachinaaudio.player.audio.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin of the Named Sink's diagnostic-only law --- Rite of the Reported Rate, G2
 * (INV-RR-2.1): the sink terminal type, the Pitch Control bit and the identity rows have no
 * consumer in admission, ranking, policy or copy.
 *
 * Campaign document: `memory/completed/campaign_rite_of_the_reported_rate.md` (the INV-RR ids in the
 * TA3 lines are its section 6 invariants).
 *
 * LIMITS (declared, not cured): the pin is a text match over comment-stripped main sources, so a
 * consumer that reaches the field through a renamed alias, a reflection string or a destructuring
 * of the whole profile is not caught; it catches the straightforward use of the four names.
 */
class NamedSinkSourceGrepTest {

    /** Directories (relative to the main package root, forward slashes) whose files may name the fields. */
    private val allowedPrefixes = listOf("audio/diagnostics/", "ui/")

    /** Individual files that may name the fields: the scanner that transcribes them, the profile that carries them, and the builder. */
    private val allowedFiles = setOf(
        "audio/DescriptorScanner.kt",
        "audio/DescriptorProfile.kt",
        "engine/usb/UsbConnectionManager.kt",
    )

    /**
     * The two HVC files read a terminal's type for their own speaker-terminal classification
     * (Rite of the Disclosed Faculty, older than this rite; INV-RR-2.2 forbids editing them). The bare word
     * `terminalType` is tolerated there as that older local name; the other three names are not.
     */
    private val hvcFiles = setOf("audio/hvc/FeatureUnitParser.kt", "audio/hvc/HvcClassifier.kt")

    private val allFour = Regex("""\bterminalType\b|\bpitchControl\b|\bduplicateAltNumbers\b|\bboundTerminalType\b""")
    private val threeOfFour = Regex("""\bpitchControl\b|\bduplicateAltNumbers\b|\bboundTerminalType\b""")

    /**
     * TA1: walks every Kotlin file under the main package root, comment lines stripped, and
     *   collects the files that name `terminalType`, `pitchControl`, `duplicateAltNumbers` or
     *   `boundTerminalType`; asserts each is the scanner, the profile, the connection manager's
     *   builder, a file under `audio/diagnostics/` or `ui/` (the two HVC files are held to the
     *   other three names only), and that none lies under `engine/regime`, `engine/session`,
     *   `engine/coordinator`, `audio/UsbIsoMath.kt` or `audio/device/DeviceQuirkRegistry.kt`.
     *   Also asserts the walk is not vacuous: it saw the scanner and the exporter, and that the
     *   scanner's profile assembly carries the two assignments `terminalType =
     *   resolveSinkTerminalType(` and `pitchControl = format.endpointPitchControl`.
     * TA2: the format the Engine picks for a listener's DAC, and whether a track plays at all, never
     *   depend on what kind of output connector the DAC declares or on a control bit the Engine
     *   only records: two DACs that differ only in those declarations get the same selection, and
     *   no track is refused, re-rated or altered because of them.
     *   The assembly assertion guards the report: were those two assignments deleted every other
     *   test would stay green, and the exported report would print an absent output kind and a
     *   clear pitch bit for every DAC, whatever the DAC declares.
     * TA3: INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`, diagnostic-only,
     *   zero consumers in admission, ranking, policy or copy), INV-RR-2.2 (`:147`, the HVC path
     *   untouched) and `diag.X1` (`Doctrine/diagnostic_surface_charter.md:158`, the dossier names the
     *   rows).
     */
    @Test
    fun `the sink terminal type, pitch bit and identity rows are named only by the scanner, the profile, the builder, diagnostics and ui`() {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val offenders = mutableListOf<String>()
        val seen = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
            seen += rel
            val code = stripCommentLines(file.readText())
            val pattern = if (rel in hvcFiles) threeOfFour else allFour
            if (!pattern.containsMatchIn(code)) return@forEach
            val allowed = rel in allowedFiles || allowedPrefixes.any { rel.startsWith(it) }
            if (!allowed) offenders += rel
        }
        assertTrue("walk saw the scanner", "audio/DescriptorScanner.kt" in seen)
        assertTrue("walk saw the exporter", "audio/diagnostics/DiagnosticsTextExporter.kt" in seen)
        val scanner = stripCommentLines(File(root, "audio/DescriptorScanner.kt").readText())
        val assembleStart = scanner.indexOf("private fun assemble(")
        require(assembleStart >= 0) { "assemble() not found in the scanner" }
        val assembleEnd = scanner.indexOf("private fun querySampleRateRange(", assembleStart)
        require(assembleEnd > assembleStart) { "end of assemble() not found in the scanner" }
        val assembly = scanner.substring(assembleStart, assembleEnd)
        assertTrue(
            "assemble() must set terminalType from resolveSinkTerminalType(",
            assembly.contains("terminalType = resolveSinkTerminalType("),
        )
        assertTrue(
            "assemble() must set pitchControl from format.endpointPitchControl",
            assembly.contains("pitchControl = format.endpointPitchControl"),
        )
        assertEquals(
            "files outside the allowed set name the diagnostic-only fields (a consumer in admission, ranking, policy or copy)",
            emptyList<String>(),
            offenders,
        )
        val forbiddenZones = listOf("engine/regime/", "engine/session/", "engine/coordinator/")
        val forbiddenFiles = setOf("audio/UsbIsoMath.kt", "audio/device/DeviceQuirkRegistry.kt")
        val zoneHits = seen.filter { rel ->
            (forbiddenZones.any { rel.startsWith(it) } || rel in forbiddenFiles) &&
                allFour.containsMatchIn(stripCommentLines(File(root, rel).readText()))
        }
        assertEquals("nothing in the decision zones names the fields", emptyList<String>(), zoneHits)
    }

    // -----------------------------------------------------------------------

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
