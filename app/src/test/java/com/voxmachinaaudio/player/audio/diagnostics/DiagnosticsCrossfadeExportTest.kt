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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** The crossfade's stretch and held frames, from the publisher to the exported report. */
class DiagnosticsCrossfadeExportTest {

    private val exporter = DiagnosticsTextExporter(
        ExportEnvironment(versionName = "9.9.9", versionCode = 999, buildType = "test", androidRelease = "TestOS", androidSdkInt = 99, brand = "Forge", model = "TestModel"),
        Clock.fixed(Instant.parse("2026-04-30T12:00:00Z"), ZoneOffset.UTC),
    )

    private fun section(diag: PlaybackDiagnostics) =
        exporter.build(diag).substringAfter("[CROSSFADE]").substringBefore("\n[")

    /**
     * TA1: publishes a matched boundary and reads the diagnostics and the export; then an unmatched one.
     * TA2: a report states how a matched crossfade was stretched, and nothing stale after an unmatched track change.
     * TA3: local contract: the value is set by the boundary and cleared by the next.
     */
    @Test
    fun `a matched boundary sets the fields and the next unmatched one clears them`() {
        val publisher = EngineDiagnosticsPublisher()
        publisher.updatePassageStretch(CrossfadeStretch(1.05, 28_123))
        val matched = publisher.diagnostics.value
        assertEquals(CrossfadeStretch(1.05, 28_123), matched.passageStretch)
        val text = section(matched)
        assertTrue(text, text.contains("passageStretch") && text.contains("1.05"))
        assertTrue(text, text.contains("passageHeldFrames") && text.contains("28123"))

        publisher.updatePassageStretch(null)
        val unmatched = publisher.diagnostics.value
        assertNull(unmatched.passageStretch)
        val empty = section(unmatched)
        assertTrue(empty, empty.contains("passageStretch") && empty.contains("passageHeldFrames"))
        assertTrue(empty, !empty.contains("1.05") && !empty.contains("28123"))
    }

    /**
     * TA1: with a matched boundary published, each of a session reset, a skip's source clear and a cold start or
     *   stop's clear; asserts the value is null and the report no longer carries the figures.
     * TA2: a report taken after a stop, a skip or a change of output route names no crossfade that is not playing.
     * TA3: local contract: the value lives no longer than the playing transition.
     */
    @Test
    fun `a session reset, a skip and a stop clear the stretch`() {
        val clears = mapOf<String, (EngineDiagnosticsPublisher) -> Unit>(
            "reset" to { it.resetSession() },
            "skip" to { it.clearSourceForTransition() },
            "stop" to { it.clearSourceRenderForTransition() },
        )
        for ((why, clear) in clears) {
            val publisher = EngineDiagnosticsPublisher()
            publisher.updatePassageStretch(CrossfadeStretch(1.05, 28_123))
            clear(publisher)
            assertNull(why, publisher.diagnostics.value.passageStretch)
            val text = section(publisher.diagnostics.value)
            assertTrue(why, !text.contains("1.05") && !text.contains("28123"))
        }
    }
}
