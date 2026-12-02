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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.ui.diagnostics.ModulationStageDerivation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Shaped Bit, Gate 2-A fixup R1 - the per-track truth republish of a modulated session.
 *
 * A modulated-to-modulated drain-swap between tracks of differing source rate, depth or family is the
 * SAME regime (the wire facts are track-independent), so the swap is seamless - but the render's
 * source and the modulator's chain are PER TRACK. These tests drive the REAL Phase B publish site
 * (`QueueEventBridge.applyBoundaryTransition`, through the Unsafe harness the Reconcile test uses)
 * against a REAL [EngineDiagnosticsPublisher] and read the format line through the REAL
 * [ModulationStageDerivation]. The T14 immediate-cut publish site lives inside the nested commit
 * coroutine (harness-infeasible, the same constraint the Reconcile test documents) and is pinned
 * structurally. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedTrackRepublishTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private val applyBoundaryTransition: Method by lazy {
        QueueEventBridge::class.java.getDeclaredMethod("applyBoundaryTransition", QueueEventBridge.PendingTransition::class.java)
            .also { it.isAccessible = true }
    }

    private fun setField(bridge: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
    }

    private fun description(rational: Boolean, stages: Int) = DsdModulatorBridge.Description(
        headroomDb = -6.02, loopOrder = 7, rationalFrontEnd = rational, rationalP = if (rational) 147 else 0,
        rationalQ = if (rational) 80 else 0, stageCount = stages, groupDelayFrames = 55.0, groupDelayMs = 1.2,
        leadingDelayTrimmed = true, tailFlushFrames = 0,
    )

    /** 44.1 kHz into DSD256: 11 289 600 / 44 100 = 256 = 2^8, so eight halfband stages, no rational front end: "x256". */
    private val specA = ModulatedStreamSpec(44_100, DsdRate.DSD256, description(rational = false, stages = 8))

    /** 96 kHz into DSD256: 96 000 x 147/80 = 176 400; 11 289 600 / 176 400 = 64 = 2^6: "147/80 -> x64". */
    private val specB = ModulatedStreamSpec(96_000, DsdRate.DSD256, description(rational = true, stages = 6))

    private val sourceA = ModulatedRenderFixtures.source(sampleRateHz = 44_100, bitDepth = 16)
    private val sourceB = ModulatedRenderFixtures.source(sampleRateHz = 96_000, bitDepth = 24)

    private fun pending(source: com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata?, spec: ModulatedStreamSpec?) =
        QueueEventBridge.PendingTransition(
            generation = 1L, newTrackOffsetFrames = 0L, newDurationFrames = 1_000L, trackName = "B",
            request = OneFilePlaybackRequest(uriString = "file:///b.flac", displayName = "B"),
            sourceMetadata = source, fileDurationMs = null, fromTrack = null, epoch = 0,
            displayCommands = emptyList(), decoderPath = null, modulatedSpec = spec,
        )

    /** Same minimal Phase B wiring as `QueueEventBridgeReconcileIntegerDecoderLabelTest.bridgeForBoundaryPublish`. */
    private fun bridge(publisher: EngineDiagnosticsPublisher): QueueEventBridge {
        val b = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        setField(b, "diagnosticsPublisher", publisher)
        setField(b, "passagePublishLock", Any())
        // The audible-boundary phase reads the live policy (Wide Measure: it publishes the boundary's Wide snapshot only
        // under WIDE); a modulated session is the creed, so that branch is not taken.
        setField(b, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.MODULATED_DSD })
        setField(b, "queueSessionGeneration", AtomicLong(-1L))
        setField(b, "setTrackOffsetFrames", { _: Long -> })
        setField(b, "setCurrentTrackDurationFrames", { _: Long -> })
        setField(b, "getActiveSession", { null })
        setField(b, "getScrobbleListener", { null })
        setField(b, "setScrobbleEndedViaTransition", { _: Boolean -> })
        setField(b, "setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
        return b
    }

    private fun publisherWithTrackA(): EngineDiagnosticsPublisher {
        val publisher = EngineDiagnosticsPublisher()
        val render = ModulatedRenderFixtures.modulated(
            rate = DsdRate.DSD256, source = sourceA, headroomDb = specA.headroomDb,
            oversampleStage = specA.oversampleLabel, loopOrder = specA.description.loopOrder,
        )
        publisher.setStaticTier(source = sourceA, render = render, device = null, resamplerConfig = null, transportConfig = null)
        return publisher
    }

    private fun renderOf(publisher: EngineDiagnosticsPublisher) =
        publisher.diagnostics.value.render as RenderTruth.ModulatedDsdRender

    /**
     * TA1 (what tested): With a modulated session that adopted track A (FLAC 44.1 kHz / 16, chain "x256"),
     *   runs the real Phase B publish for a committed track B (FLAC 96 kHz / 24, chain "147/80 -> x64",
     *   same DSD256 wire) and asserts that the PUBLISHED render's source is B's, its oversample stage is
     *   "147/80 -> x64" (was "x256"), its headroom, loop order and delay posture are B's spec values, and
     *   that the real `ModulationStageDerivation.formatLine` of the published render changes from
     *   "FLAC 44.1 kHz / 16 -> DSD256" to "FLAC 96 kHz / 24 -> DSD256"; the wire half (rate, channels,
     *   output rate, tier, domain) is the SAME instance as before.
     * TA2 (user-observable): When the second track of a modulated queue starts at a different sample
     *   rate or depth, the Now Playing format line, the Signal Path card's oversampling row and the
     *   diagnostics screens name the track that is playing, never the one that just ended; the badge
     *   does not flicker (tier unchanged).
     * TA3 (semantics): Preserves the Phase B contract (`diag.T1`: display truth advances at the audible
     *   boundary, in one publish) and the render-truth law that a render describes the stream on the
     *   wire; the modulated exception to "render never republished on same-regime swaps"
     *   (`EngineDiagnosticsPublisher.updateModulatedTrackMetadata` KDoc). Real seam: the bridge's own
     *   `applyBoundaryTransition`, the real publisher and the real derivation; the only fake is the
     *   Unsafe-allocated bridge shell (no Android Context), DECLARED.
     */
    @Test
    fun `a modulated drain-swap republishes the committed track's source and chain at Phase B`() {
        val publisher = publisherWithTrackA()
        val before = renderOf(publisher)
        assertEquals("FLAC 44.1 kHz / 16 → DSD256", ModulationStageDerivation.formatLine(before))
        assertEquals("x256", before.oversampleStage)

        applyBoundaryTransition.invoke(bridge(publisher), pending(sourceB, specB))

        val after = renderOf(publisher)
        assertEquals(sourceB, after.source)
        assertEquals(sourceB, publisher.diagnostics.value.source)
        assertEquals("147/80 -> x64", after.oversampleStage)
        assertEquals(specB.headroomDb, after.headroomDb, 0.0)
        assertEquals(specB.description.loopOrder, after.loopOrder)
        assertEquals(specB.description.leadingDelayTrimmed, after.leadingDelayTrimmed)
        assertEquals("FLAC 96 kHz / 24 → DSD256", ModulationStageDerivation.formatLine(after))
        assertNotEquals(ModulationStageDerivation.formatLine(before), ModulationStageDerivation.formatLine(after))
        assertSame("the wire half is track-independent and untouched", before.wire, after.wire)
        assertEquals(RenderFidelity.DSD_MODULATED, after.fidelity)
    }

    /**
     * TA1 (what tested): The same Phase B publish for a commit with NO modulated spec (any other payload
     *   family) updates `source` only and leaves the published render the very same instance; and
     *   `updateModulatedTrackMetadata` on a publisher whose render is a native-DSD render (not
     *   modulated) updates `source` and leaves that render the same instance (it never fabricates a
     *   modulated render).
     * TA2 (user-observable): A PCM, integer or native-DSD session's Signal Path is never rewritten at a
     *   track boundary by the modulated exception; only a modulated session's per-track chain moves.
     * TA3 (semantics): The "render, device and transport config remain unchanged (same regime)" contract
     *   of `updateSourceMetadata` holds for every family but the modulated one; the modulated method is
     *   a superset of `updateSourceMetadata` and degrades to it.
     */
    @Test
    fun `no other family has its render republished`() {
        val publisher = publisherWithTrackA()
        val before = renderOf(publisher)
        applyBoundaryTransition.invoke(bridge(publisher), pending(sourceB, null))
        assertEquals(sourceB, publisher.diagnostics.value.source)
        assertSame(before, publisher.diagnostics.value.render)

        val nativePublisher = EngineDiagnosticsPublisher()
        val nativeRender = ModulatedRenderFixtures.nativeDsd()
        nativePublisher.setStaticTier(source = sourceA, render = nativeRender, device = null, resamplerConfig = null, transportConfig = null)
        nativePublisher.updateModulatedTrackMetadata(sourceB, specB)
        assertEquals(sourceB, nativePublisher.diagnostics.value.source)
        assertSame(nativeRender, nativePublisher.diagnostics.value.render)
    }

    /**
     * TA1 (what tested): Source-scans `QueueEventBridge.kt` for the two commit sites that publish a
     *   modulated track: Phase A stores `modulatedSpec = (pendingPayload as? SessionPayload.ModulatedPayload)?.spec`
     *   into the [QueueEventBridge.PendingTransition], and the T14 immediate-cut publish reads
     *   `(buildResult.payload as? SessionPayload.ModulatedPayload)?.spec` and calls
     *   `diagnosticsPublisher.updateModulatedTrackMetadata(` with it; the T14 branch keeps the
     *   `updateSourceMetadata(reconciledSourceMetadata)` call for every other family.
     * TA2 (user-observable): A skip from one modulated track to another (the in-session cut) names the
     *   new track's chain on every diagnostic surface, exactly as the gapless boundary does.
     * TA3 (semantics): The T14 publish site is harness-infeasible (nested commit coroutine; see
     *   `QueueEventBridgeReconcileIntegerDecoderLabelTest`), so it is pinned structurally, the same tier
     *   that file uses for its sibling T14 publish; Phase A -> Phase B carry is the PendingTransition field.
     */
    @Test
    fun `both commit paths carry the modulated spec to the republish`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt"))
        assertTrue(
            Regex("""modulatedSpec\s*=\s*\(pendingPayload as\? SessionPayload\.ModulatedPayload\)\?\.spec""").containsMatchIn(code),
        )
        assertTrue(
            Regex("""val cutModulatedSpec\s*=\s*\(buildResult\.payload as\? SessionPayload\.ModulatedPayload\)\?\.spec""")
                .containsMatchIn(code),
        )
        assertTrue(
            Regex("""diagnosticsPublisher\.updateModulatedTrackMetadata\(\s*reconciledSourceMetadata,\s*cutModulatedSpec,?\s*\)""")
                .containsMatchIn(code),
        )
        assertTrue(Regex("""diagnosticsPublisher\.updateSourceMetadata\(\s*reconciledSourceMetadata,\s*channelTransforms\s*=\s*wideConformStagesOf\(buildResult\.payload\),\s*dsdiffChannelOrderWitnessed\s*=\s*wideOrderWitnessedOf\(buildResult\.payload\),?\s*\)""").containsMatchIn(code))
        assertTrue(
            Regex("""diagnosticsPublisher\.updateModulatedTrackMetadata\(publishedSource,\s*modulatedSpec\)""").containsMatchIn(code),
        )
    }
}
