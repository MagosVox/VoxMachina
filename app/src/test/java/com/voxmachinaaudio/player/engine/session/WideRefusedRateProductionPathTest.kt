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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second Coda of the Wide Measure, W4 / I4 / P-C / P-D: a UAC2 provisional clock write at the Wide rate that the DAC
 * refuses. The test drives the REAL `SessionCreationDispatcher.executeCreateSession` ([WideDispatcherShell]): the
 * caller-thread preamble, the real provisional probe (`SetCurHelper` against a `UsbDevice` with no interface, so the clock
 * write fails exactly as a refusing DAC's does), the real `!setCurOk` branch, the baseline re-classify, the
 * BASELINE_LOCKED re-entry (the explicit capture parameter), and the first, in-lock part of `runLaunch` up to the build.
 * No primitive helper stands in for the path. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideRefusedRateProductionPathTest {

    // A 16-bit and a 24-bit alternate, both at 48 and 96 kHz: the chosen depth is a real filter, not the only choice.
    private val profiles: List<DescriptorProfile> = listOf(
        TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000)),
        TestProfiles.alt2S24().copy(sampleRates = setOf(48_000, 96_000)),
    )
    private val sourceFormat = SourceFormat(48_000, 2, 24)
    private val sourceMeta = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 48_000, bitDepth = 24, channelCount = 2,
        durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private val chosen = WideOutputTarget(96_000, 16)
    private var shell: WideDispatcherShell? = null

    @After fun tearDown() { shell?.scope?.cancel() }

    private fun classify(target: WideOutputTarget): RegimeSelection.Selected =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = sourceFormat, codecClass = CodecClass.LOSSLESS,
            wideOutputTarget = target,
        ) as RegimeSelection.Selected

    /** The shell at the moment the engine hands the dispatcher a Wide-selected spec for a track. */
    private fun armed(target: WideOutputTarget): WideDispatcherShell {
        val baseline = classify(WideOutputTarget.AUTO).streamSpec
        val selection = classify(target)
        return WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = true),
            baselineSpec = baseline,
            live = target,
            sourceMeta = sourceMeta,
        ).also {
            it.regime = selection
            it.overrideSpec = selection.streamSpec
            shell = it
        }
    }

    /**
     * TA1 (what tested): Hands the real dispatcher a 96 kHz / 16-bit Wide spec on a UAC2 DAC whose scan baseline is
     *   48 kHz, with the real provisional probe set to fail; runs `executeCreateSession` through the refused SET_CUR, the
     *   baseline re-classify, the BASELINE_LOCKED re-entry and the in-lock revalidation. Requires one probe at 96,000 Hz,
     *   96,000 recorded as refused for the connection, exactly one spec opened (the baseline: 48 kHz at the chosen
     *   16-bit depth), no 96 kHz spec ever opened, the published selection at the baseline, no aborted launch, and the
     *   structural latch cleared once (the live pair equals the un-neutralised capture).
     * TA2 (user-observable): When a DAC refuses the output rate the listener chose, the track still plays, at the DAC's
     *   baseline rate and the chosen bit depth: the Engine never opens a rate the DAC just rejected, and does not keep
     *   rebuilding the pipeline for a choice it has already substituted.
     * TA3 (semantics): Second Coda I4 and P-D (a refused Wide rate is never opened; the substitution is disclosed by the
     *   picker line and the fidelity readout; the depth axis is kept); I3/I4 (the latch compares against the
     *   un-neutralised capture, passed to the re-entry by the explicit `wideTargetCapture` parameter) and Wide Measure I3.
     */
    @Test
    fun `a refused wide rate reopens at the baseline and never at the refused rate`() {
        val s = armed(chosen)
        assertTrue("the launched body reached its stopping seam", s.createSession())

        assertEquals("the connection's refused set", setOf(96_000), s.usb.provisionalRejectedRates)
        assertTrue(s.usb.currentProvisionalSetCurAttempted)
        assertEquals("the probe was made at the Wide rate, once", 96_000, s.usb.currentProvisionalRequestedRateHz)
        assertEquals("exactly one spec was opened", 1, s.opened.size)
        val opened: StreamSpec = s.opened.single()
        assertEquals("the baseline rate", 48_000, opened.sampleRateHz)
        assertEquals("the chosen depth survives the substitution", 16, opened.bitResolution)
        assertTrue("no 96 kHz spec was ever opened", s.opened.none { it.sampleRateHz == 96_000 })
        assertEquals("the published selection is the baseline", 48_000, (s.regime as RegimeSelection.Selected).streamSpec.sampleRateHz)
        assertFalse("the launch was not aborted", s.terminals.contains("COMPLETED"))
        assertEquals("the latch compares the live pair against the un-neutralised capture", 1, s.latchCleared.get())
    }

    /**
     * TA1 (what tested): After the refusal flow above has left 96,000 in the connection's refused set, classifies a later
     *   48 kHz track through the real classifier with the dispatcher's own refused set and the same Wide choice, then the
     *   same choice on a connection with no refusal.
     * TA2 (user-observable): Every track after a refusal on this connection plays at the baseline rate without asking the
     *   DAC again; on a fresh connection the chosen rate is tried again.
     * TA3 (semantics): Second Coda I4 ("Wide resolves Auto on the current track and every later track"; the set is
     *   connection-scoped, `UsbConnectionManager.provisionalRejectedRates`).
     */
    @Test
    fun `a later track on the same connection resolves auto while a fresh connection tries the choice again`() {
        val s = armed(chosen)
        assertTrue(s.createSession())
        val refused = s.usb.provisionalRejectedRates
        val later = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = sourceFormat, codecClass = CodecClass.LOSSLESS,
            wideOutputTarget = chosen, refusedRatesHz = refused,
        ) as RegimeSelection.Selected
        assertEquals(48_000, later.streamSpec.sampleRateHz)
        assertEquals(16, later.streamSpec.bitResolution)
        assertEquals("the snapshot still carries the un-neutralised choice", chosen, later.wideOutputTargetSnapshot)
        val fresh = classify(chosen)
        assertEquals("a fresh connection has no refusal", 96_000, fresh.streamSpec.sampleRateHz)
    }

    // Chosen Measure Campaign I G1 (I-4, CI-5): `the bellows pin keeps its ratified behaviour beside a refused wide
    // rate` is DELETED with the Bellows. Its invariant (the pin is not neutralised by the refused set; Second Coda
    // P-C) is retired because no pin survives; the hazard it declared (known issue
    // `wide_bellows_refused_rate_hazard`) is closed by the retirement.

    /**
     * TA1 (what tested): The real flow with a Wide choice that carries only a depth (no rate), so there is nothing to
     *   refuse: the probe is made at the source/baseline rate and no refusal is recorded against any Wide rate.
     * TA2 (user-observable): A depth-only Wide choice never produces a "refused rate" substitution; the track plays at its
     *   usual rate.
     * TA3 (semantics): Second Coda I4 / Wide Measure I1 (the rate-resolution consult applies to a chosen rate only).
     */
    @Test
    fun `a depth only choice has no rate to refuse`() {
        val s = armed(WideOutputTarget(depthBits = 16))
        assertTrue(s.createSession())
        assertTrue("no probe is made at a rate other than the baseline", s.usb.provisionalRejectedRates.isEmpty())
        assertEquals(48_000, s.opened.single().sampleRateHz)
        assertEquals(16, s.opened.single().bitResolution)
        assertNull("no SET_CUR was attempted at a Wide rate", s.usb.currentProvisionalRequestedRateHz.takeIf { it == 96_000 })
    }

    /**
     * TA1 (what tested): Runs the real refusal flow, but cancels the launch (the dispatcher's own
     *   `cancelSessionCreationJob`, the path executeInvalidateSession and engine teardown take) at the moment the
     *   dispatcher reads the refused set for the baseline re-classify, i.e. after the refusal and before the
     *   BASELINE_LOCKED re-entry. Requires no spec to be opened (no re-entry), exactly one CANCELLED coordinator terminal,
     *   that terminal dispatched with the install lock NOT held, and the per-track override spec already cleared when
     *   the terminal fired. A control run with no cancel opens the baseline spec and reports no CANCELLED.
     * TA2 (user-observable): A track the listener abandoned (stopped, skipped, DAC unplugged) while the DAC was refusing
     *   its rate is not resurrected: the device is not opened for it, the player settles, and the next track is not
     *   handed the abandoned track's format.
     * TA3 (semantics): Single Lifecycle nuclear fold N3.2 (the re-entry consults the launch guard) and N1-fixup F4 (the
     *   override is consumed-and-cleared before CANCELLED is reported), A4 (never publish under the lock); behavioural
     *   replacement of source-text pins (s) and the third-consult census, which asserted the re-entry's literal text.
     */
    @Test
    fun `a launch cancelled before the baseline re-entry is not resurrected and reports cancelled outside the lock`() {
        val s = armed(chosen)
        s.onRefusedRatesRead = { s.dispatcher.cancelSessionCreationJob() }
        assertTrue("the terminal was dispatched", s.createSession())
        assertTrue("no re-entry opened a spec: ${s.opened}", s.opened.isEmpty())
        assertEquals(listOf("CANCELLED"), s.terminals.toList())
        assertEquals("the terminal was published outside the install lock", listOf(false), s.terminalLockHeld.toList())
        assertEquals("the override was cleared before CANCELLED was reported", listOf<StreamSpec?>(null), s.overrideAtTerminal.toList())

        val control = armed(chosen)
        assertTrue(control.createSession())
        assertEquals(48_000, control.opened.single().sampleRateHz)
        assertTrue(control.terminals.none { it == "CANCELLED" })
    }
}
