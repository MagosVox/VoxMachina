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

package com.voxmachinaaudio.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural (source-text) pin for the Heretical LN toggle's sibling-flip
 * wiring — Rite of the Legible Gain, Gate A §12 REWORK.
 * `memory/proposed/campaign_rite_of_the_legible_gain.md` §12.
 *
 * **The defect this closes.** The first Gate A build wired the Heretical LN
 * toggle through the SHARED `onLoudnessNormalizationToggle: (RgSink) -> Unit`
 * callback, which applies `decision.rgSink` via `settingsVm.setRgSink`
 * (actually `setReplayGainToggle`/`setLoudnessNormalizationToggle` — either
 * way, a live `rgSink` write). The Heretical gain path is `rgSink`-blind
 * (`HereticalGainResolver` / `computeHereticalGain` never read it), so that
 * write was pure cross-transport leak: a listener with RG live on HARDWARE
 * who switches to HERETICAL and taps the Heretical LN toggle would have
 * `rgSink` clobbered HARDWARE -> DIGITAL, firing a spurious HVC `SET_CUR`,
 * and silently losing their RG-on-HARDWARE selection on switching back to a
 * USB policy.
 *
 * **The fix**, mirroring [MainActivityHereticalRgSiblingFlipWiringTest]'s
 * `onReplayGainEnabledChanged` precedent exactly: a DEDICATED
 * `onLoudnessNormalizationHereticalToggle: (Boolean) -> Unit` callback routes
 * through [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideLoudnessToggle],
 * applying ONLY `decision.normalizationSource` — `decision.rgSink` is
 * deliberately discarded, never applied via any sink setter.
 *
 * **Why a source-text test, not an instrumented/Robolectric Activity test** —
 * same rationale as [MainActivityHereticalRgSiblingFlipWiringTest]: the
 * decision CORE itself ([com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlipTest])
 * is already exhaustively covered; what remains untested is that THIS call
 * site actually reuses it (and never applies the sink half), rather than a
 * raw or sink-clobbering write.
 */
class MainActivityHereticalLnSiblingFlipWiringTest {

    private val normalizedSource: String by lazy {
        val file = File("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue(
            "MainActivity.kt not found at expected relative path (test working directory is module root)",
            file.exists(),
        )
        file.readText().replace(Regex("\\s+"), " ")
    }

    @Test
    fun `onLoudnessNormalizationHereticalToggle routes through NormalizationSiblingFlip decideLoudnessToggle`() {
        assertTrue(
            "onLoudnessNormalizationHereticalToggle must call " +
                "NormalizationSiblingFlip.decideLoudnessToggle — a raw or sink-forwarding " +
                "write reintroduces the Heretical LN sink-clobber P0 defect",
            normalizedSource.contains(
                "onLoudnessNormalizationHereticalToggle = { enabled ->",
            ) &&
                normalizedSource.contains(
                    "com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideLoudnessToggle(",
                ),
        )
    }

    @Test
    fun `the decideLoudnessToggle result's normalizationSource is actually written via setNormalizationSource`() {
        assertTrue(
            "the Decision's normalizationSource field must be applied via " +
                "settingsVm.setNormalizationSource — computing the decision without " +
                "writing it is the same as not calling it at all",
            normalizedSource.contains("decision.normalizationSource?.let { settingsVm.setNormalizationSource(it) }"),
        )
    }

    @Test
    fun `decision rgSink is never applied via a sink setter from the Heretical LN callback`() {
        // Extract the onLoudnessNormalizationHereticalToggle lambda body and assert it
        // never references decision.rgSink at all — the sink half of the decision must
        // be wholly discarded, not merely unused-but-present.
        val marker = "onLoudnessNormalizationHereticalToggle = { enabled ->"
        val start = normalizedSource.indexOf(marker)
        assertTrue("onLoudnessNormalizationHereticalToggle callback not found", start >= 0)
        val end = normalizedSource.indexOf("lnConsentAcknowledged", start)
        assertTrue("could not bound the callback body for inspection", end > start)
        val body = normalizedSource.substring(start, end)
        assertFalse(
            "the Heretical LN callback must NEVER reference decision.rgSink — the sink " +
                "write is the P0 cross-transport leak this rework closes",
            body.contains("decision.rgSink"),
        )
        assertFalse(
            "the Heretical LN callback must never call setRgSink/setLoudnessNormalizationToggle " +
                "(both write the global rgSink selector)",
            body.contains("setRgSink(") || body.contains("setLoudnessNormalizationToggle("),
        )
    }

    @Test
    fun `the shared onLoudnessNormalizationToggle sink callback remains wired for DVC-HVC and is unaffected`() {
        assertTrue(
            "the shared sink-aware onLoudnessNormalizationToggle callback (DVC/HVC) must " +
                "remain untouched by this rework",
            normalizedSource.contains(
                "onLoudnessNormalizationToggle = { sink -> settingsVm.setLoudnessNormalizationToggle(sink) }",
            ),
        )
    }
}
