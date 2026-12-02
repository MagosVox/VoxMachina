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

package com.voxmachinaaudio.player.engine.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-4 (I-DIAG-COHERENT-SNAPSHOT) structural attestation for
 * [UsbConnectionManager.buildDeviceDiagnostics].
 *
 * ## Why structural, not behavioural
 *
 * [UsbConnectionManager] requires `android.hardware.usb.UsbManager` and
 * `android.content.Context` — Android framework finals that cannot be constructed
 * in a JVM unit test without Robolectric or Mockito-inline (neither is in the test
 * dependencies). Constructing a live [UsbConnectionManager], setting its `@Volatile`
 * fields via reflection, and calling `buildDeviceDiagnostics` would exercise the
 * full class construction graph (USB receivers, coroutine scope, BroadcastReceiver
 * registration) far beyond the coherent-snapshot axis.
 *
 * ## What the test pins
 *
 * The invariant I-DIAG-COHERENT-SNAPSHOT requires that `buildDeviceDiagnostics`
 * snapshots ALL four `@Volatile` device-state fields into locals at builder entry
 * and uses ONLY those locals in the returned [com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics].
 * If a subsequent read of any `current*` field appears after the snapshot block,
 * a concurrent USB detach can produce a mixed-epoch diagnostic row.
 *
 * The structural scan:
 *  1. Locates the body of `buildDeviceDiagnostics`.
 *  2. Asserts that `val device = currentDevice`, `val scanResult = currentScannerResult`,
 *     `val profiles = currentProfiles`, and `val dsdProfile = currentDsdProfile` all appear
 *     BEFORE the `return DeviceDiagnostics(` builder call.
 *  3. Asserts that `currentDevice`, `currentScannerResult`, `currentProfiles`, and
 *     `currentDsdProfile` do NOT appear AFTER the snapshot block (i.e., the builder body
 *     uses only locals).
 */
class UsbConnectionManagerDiagSnapshotTest {

    private fun loadSource(): String {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/engine/usb/UsbConnectionManager.kt"),
            File("app/src/main/java/com/voxmachinaaudio/player/engine/usb/UsbConnectionManager.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }
            ?: error("UsbConnectionManager.kt not found; cwd=${File(".").absolutePath}")
        return src.readText()
    }

    /** Extract the body of `buildDeviceDiagnostics` as a string. */
    private fun extractBuildBody(src: String): String {
        val funStart = src.indexOf("fun buildDeviceDiagnostics(")
        check(funStart >= 0) { "buildDeviceDiagnostics not found in source" }
        // Walk forward to the opening brace of the function body.
        val braceStart = src.indexOf('{', funStart)
        check(braceStart >= 0) { "Opening brace for buildDeviceDiagnostics not found" }
        // Walk forward counting braces to find the matching close.
        var depth = 0
        var i = braceStart
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceStart, i + 1)
                }
            }
            i++
        }
        error("Unbalanced braces in buildDeviceDiagnostics")
    }

    @Test
    fun `buildDeviceDiagnostics snapshots currentDevice into local val before builder`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val preamble = body.substring(0, returnIdx)
        assertTrue(
            "val device = currentDevice must appear before 'return DeviceDiagnostics(' " +
                "to guarantee coherent snapshot (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "val\\s+device\\s*=\\s*currentDevice".toRegex().containsMatchIn(preamble),
        )
    }

    @Test
    fun `buildDeviceDiagnostics snapshots currentScannerResult into local val before builder`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val preamble = body.substring(0, returnIdx)
        assertTrue(
            "val scanResult = currentScannerResult must appear before 'return DeviceDiagnostics(' " +
                "to guarantee coherent snapshot (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "val\\s+scanResult\\s*=\\s*currentScannerResult".toRegex().containsMatchIn(preamble),
        )
    }

    @Test
    fun `buildDeviceDiagnostics snapshots currentProfiles into local val before builder`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val preamble = body.substring(0, returnIdx)
        assertTrue(
            "val profiles = currentProfiles must appear before 'return DeviceDiagnostics(' " +
                "to guarantee coherent snapshot (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "val\\s+profiles\\s*=\\s*currentProfiles".toRegex().containsMatchIn(preamble),
        )
    }

    @Test
    fun `buildDeviceDiagnostics snapshots currentDsdProfile into local val before builder`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val preamble = body.substring(0, returnIdx)
        assertTrue(
            "val dsdProfile = currentDsdProfile must appear before 'return DeviceDiagnostics(' " +
                "to guarantee coherent snapshot (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "val\\s+dsdProfile\\s*=\\s*currentDsdProfile".toRegex().containsMatchIn(preamble),
        )
    }

    @Test
    fun `buildDeviceDiagnostics builder body does not re-read currentDevice after snapshot`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val builderBody = body.substring(returnIdx)
        assertFalse(
            "currentDevice must NOT be read inside 'return DeviceDiagnostics(...)' body — " +
                "all reads must use the snapshotted 'device' local (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "\\bcurrentDevice\\b".toRegex().containsMatchIn(builderBody),
        )
    }

    @Test
    fun `buildDeviceDiagnostics builder body does not re-read currentScannerResult after snapshot`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val builderBody = body.substring(returnIdx)
        assertFalse(
            "currentScannerResult must NOT be read inside 'return DeviceDiagnostics(...)' body — " +
                "all reads must use the snapshotted 'scanResult' local (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "\\bcurrentScannerResult\\b".toRegex().containsMatchIn(builderBody),
        )
    }

    @Test
    fun `buildDeviceDiagnostics builder body does not re-read currentProfiles after snapshot`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val builderBody = body.substring(returnIdx)
        assertFalse(
            "currentProfiles must NOT be read inside 'return DeviceDiagnostics(...)' body — " +
                "all reads must use the snapshotted 'profiles' local (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "\\bcurrentProfiles\\b".toRegex().containsMatchIn(builderBody),
        )
    }

    @Test
    fun `buildDeviceDiagnostics builder body does not re-read currentDsdProfile after snapshot`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val builderBody = body.substring(returnIdx)
        assertFalse(
            "currentDsdProfile must NOT be read inside 'return DeviceDiagnostics(...)' body — " +
                "all reads must use the snapshotted 'dsdProfile' local (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            "\\bcurrentDsdProfile\\b".toRegex().containsMatchIn(builderBody),
        )
    }

    @Test
    fun `buildDeviceDiagnostics snapshot count is exactly four fields`() {
        val body = extractBuildBody(loadSource())
        val returnIdx = body.indexOf("return DeviceDiagnostics(")
        check(returnIdx >= 0) { "return DeviceDiagnostics( not found in body" }
        val preamble = body.substring(0, returnIdx)
        val snapshotCount = "val\\s+\\w+\\s*=\\s*current(Device|ScannerResult|Profiles|DsdProfile)"
            .toRegex().findAll(preamble).count()
        assertEquals(
            "Expected exactly four current* field snapshots in preamble (device, scanResult, " +
                "profiles, dsdProfile). Missing snapshot = coherent-row gap; extra = unexpected " +
                "new current* read (I-DIAG-COHERENT-SNAPSHOT P1-4).",
            4,
            snapshotCount,
        )
    }
}
