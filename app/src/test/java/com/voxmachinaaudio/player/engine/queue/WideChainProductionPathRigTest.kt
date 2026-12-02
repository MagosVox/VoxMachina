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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Second Coda of the Wide Measure, I6 / W6: the WIDE TARGET CHAIN witnessed end to end through production code, on the
 * Coda rig's shell idiom ([ModulatedBuilderHarness.wideShell], real classifier, real dispatcher). A non-Auto target
 * travels: the bridge capture ([QueueEventBridge] cold start, the real `executeQueueStartTrack`) -> the bridge's classify
 * (`RegimeClassifier.classify` with the captured pair) -> the published selection and per-track override spec (the engine's
 * two cells, shared by both shells) -> the REAL `SessionCreationDispatcher.executeCreateSession` ([WideDispatcherShell]):
 * the assembly-start snapshot, the DSP-coercion door (`maybeOverrideDsdSpecForDsp`), the in-lock revalidation and the latch
 * decision -> the OPENED spec. The DSD-prewarm cold start is the route that reaches the bridge classify with no native
 * decoder (a `StreamPayload` skips the orchestrator probe); a PCM source's cold-start probe needs the native decoders and
 * is NOT run here (declared): the PCM classify sites are covered through `classifyNextTrackRegime` (the prewarm site) and
 * the dispatcher's baseline re-classify ([com.voxmachinaaudio.player.engine.session.WideRefusedRateProductionPathTest]).
 * DECLARED fakes (TA3): the Unsafe-allocated bridge and dispatcher shells; the DAC (descriptor profiles); the DoP payload
 * over an empty stream; the stopping seam before the session builders. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class WideChainProductionPathRigTest {

    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val pcmAlt: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val dopAlt: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
    private val dopCaps = DsdCapabilityScanner.DacDsdProfile(
        dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dopAlt),
    )
    private val chosen = WideOutputTarget(96_000, 16)
    private val scope = CoroutineScope(SupervisorJob())
    private var shell: WideDispatcherShell? = null

    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    private fun baselineSpec(profiles: List<DescriptorProfile>): StreamSpec =
        (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec

    /** A bridge shell wired to [s]'s engine cells, with the lambdas the DSD-prewarm cold start (to its classify) reads. */
    private fun bridgeOver(s: WideDispatcherShell, classified: CountDownLatch): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideShell(chosen)
        fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
        fun set(name: String, value: Any?) =
            QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
        val manager = QueueManager(listOf(OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A")))
        set("scope", scope)
        set("diagnosticsPublisher", EngineDiagnosticsPublisher())
        set("queueManager", manager)
        set("queueCoordinator", PlaybackQueueCoordinator(manager))
        set("queueLock", Any())
        set("activePrewarmedPayload", AtomicReference<SessionPayload?>(null))
        set("getWideOutputTargetLive", { s.live })
        set("setPendingStartSeekFrame", { _: Long? -> })
        set("setPendingStartSeekPositionMs", { _: Long? -> })
        set("getTrialJob", { null as kotlinx.coroutines.Job? })
        set("getCurrentSpec", { s.usb.currentSpec })
        set("getDigitalVolumeEnabledLive", { s.dvEnabled })
        set("setActiveTrackUriString", { _: String? -> })
        set("setActiveTrackServerId", { _: String? -> })
        set("setActiveTrackMimeType", { _: String? -> })
        set("setActiveTrackServerDeclaredTranscode", { _: Boolean -> })
        set("setActiveDsdStreamInfo", { _: DsdStreamInfo? -> })
        set("getActiveFidelityPolicy", { s.policy })
        set("getCurrentScannerResult", { null as ScannerResult? })
        set("getCurrentProfiles", { s.profiles })
        set("getCurrentDsdProfile", { s.dsdProfile })
        set("getDsdTransportOverrideLive", { s.dsdOverride })
        set("getModulatedTargetDsdRateEffective", { _: Int? -> null as DsdRate? })
        set("getProvisionalRejectedRates", { s.usb.provisionalRejectedRates })
        set("getCurrentRegimeSelection", { s.regime })
        set("setCurrentRegimeSelection", { r: RegimeSelection? -> s.regime = r })
        set("setSessionOverrideSpec", { o: StreamSpec? -> s.overrideSpec = o; classified.countDown() })
        set("dispatchCoordinatorEvent", { _: com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent -> })
        return bridge
    }

    private fun dopPayload(): SessionPayload.DopPayload =
        SessionPayload.DopPayload(DsdByteSource(java.io.ByteArrayInputStream(ByteArray(0)), dsd64Info), dsd64Info, DsdRate.DSD64)

    /** Runs the real cold start of a prewarmed DoP track to its classify; returns false if it never published. */
    private fun coldStart(bridge: QueueEventBridge, classified: CountDownLatch): Boolean {
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A"),
            payload = dopPayload(), generation = 99L, // stale on purpose: the cold start discards after the classify
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
        return classified.await(10, TimeUnit.SECONDS)
    }

    /**
     * A DoP selection that ESCAPED classification into live Wide: classified under SOURCE_MATCHING (the flip race, H7)
     * and carrying [snapshot] as its captured Wide pair. Under Wide the bridge no longer produces one (I-1); the
     * dispatcher's DSP-coercion door and its snapshot precedence must still survive one (scope I-1: "kept and conformed
     * to the pair"), so the tests that witness that precedence feed this in place of the bridge's own selection.
     *
     * RE-POINTED by the Rite of the Concordant Postures G1 (C2): the dispatcher now builds the whole track under its captured `assemblyPolicy`, which for a classified spec is the policy the
     * selection is STAMPED with. A selection stamped SOURCE_MATCHING is therefore built under Source Matching (not conformed to the Wide pair); to keep exercising the Wide DSP-coercion door and
     * its snapshot precedence, the escaped selection is stamped WIDE (the door's own input: a DoP spec under a Wide stamp).
     * TA1: the assertions on the opened spec are unchanged; TA2: a Wide listener's DSD file is decimated to the chosen pair, not left as DoP; TA3: scope I-1 (the door is kept and conformed), Concordant Postures I1.
     */
    private fun escapedDop(snapshot: WideOutputTarget?): RegimeSelection.Selected =
        (RegimeClassifier.classify(
            profiles = listOf(pcmAlt, dopAlt), requestedSampleRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = SourceFormat(2_822_400, 2, 1, encoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD, dsdRateMultiplier = 64),
            codecClass = CodecClass.UNCOMPRESSED, dacDsdProfile = dopCaps, dsdOverride = DsdTransportOverride.ForceDoP,
        ) as RegimeSelection.Selected).copy(policy = FidelityPolicy.WIDE, wideOutputTargetSnapshot = snapshot)

    private fun dsdShell(
        dvEnabled: Boolean = true,
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        pendingDv: Boolean? = null,
    ): WideDispatcherShell {
        val profiles = listOf(pcmAlt, dopAlt)
        return WideDispatcherShell(
            profiles = profiles,
            // clockRangeQuerySucceeded=false resolves BASELINE_LOCKED: no provisional probe in this chain (W4 has its own)
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baselineSpec(profiles),
            live = chosen,
            dsdOverride = DsdTransportOverride.ForceDoP,
            dsdInfo = dsd64Info,
            dsdProfile = dopCaps,
            dvEnabled = dvEnabled,
            policy = policy,
            pendingDv = pendingDv,
        ).also { shell = it }
    }

    /**
     * TA1 (what tested): Drives a prewarmed DSD64 track under Wide with a 96k/16 choice through the REAL bridge cold start
     *   (capture of the live pair, `RegimeClassifier.classify` with it), publishes the selection and override spec into
     *   the engine cells, then runs the REAL `executeCreateSession` with digital volume on: the assembly-start snapshot,
     *   the in-lock revalidation and the latch decision. Requires (hop 1) the bridge's selection to be PCM (never DoP)
     *   at 96,000 Hz / 16 bits whose snapshot is the chosen pair; (hop 2-4) the OPENED spec to be the same PCM pair, no
     *   aborted launch, and the structural latch cleared once (the live pair equals the capture).
     *   (Modified by Chosen Measure G1: hop 1 was a DoP selection at 176,400 Hz that the DSP-coercion door then
     *   decimated; under Wide the classifier now decimates at the first hop, I-1.)
     * TA2 (user-observable): A listener who chose 96 kHz / 16-bit hears a DSD file decimated to exactly that format, with
     *   digital volume on or off: the chosen output format survives every hand-off between the queue and the session.
     * TA3 (semantics): Wide Measure I1-I3, Chosen Measure CI-1/CI-2 (DSD reaches the Wide pair at the bridge classify),
     *   Second Coda I6 (the chain is witnessed: bridge capture, classify, dispatcher, opened spec) and I3 (the
     *   per-attempt snapshot rides the selection and is what the dispatcher reads).
     */
    @Test
    fun `a chosen wide pair travels from the bridge capture through classify and the dispatcher to the opened spec`() {
        val s = dsdShell()
        val classified = CountDownLatch(1)
        val bridge = bridgeOver(s, classified)
        assertTrue("the bridge classified the cold start", coldStart(bridge, classified))

        val selection = s.regime as RegimeSelection.Selected
        assertTrue("hop 1: Wide never classifies DoP or native: ${selection.streamSpec.payloadFormat}",
            selection.streamSpec.payloadFormat != PayloadFormat.DOP_24 && selection.streamSpec.payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals("hop 1: the chosen rate", 96_000, selection.streamSpec.sampleRateHz)
        assertEquals("hop 1: the chosen depth", 16, selection.streamSpec.bitResolution)
        assertEquals("hop 1: the captured pair rides the selection", chosen, selection.wideOutputTargetSnapshot)
        assertEquals(selection.streamSpec, s.overrideSpec)

        assertTrue("the launched body reached its stopping seam", s.createSession())
        val opened = s.opened.single()
        assertTrue("hop 2-4: the opened spec is not DSD: ${opened.payloadFormat}",
            opened.payloadFormat != PayloadFormat.DOP_24 && opened.payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals("the chosen rate", 96_000, opened.sampleRateHz)
        assertEquals("the chosen depth", 16, opened.bitResolution)
        assertFalse("the in-lock revalidation agreed with the caller thread", s.terminals.contains("COMPLETED"))
        assertEquals("the live pair equals the capture, so the latch clears", 1, s.latchCleared.get())
    }

    /**
     * TA1 (what tested): The same chain, but the live pair is edited to 48k/24 AFTER the bridge captured 96k/16 and BEFORE
     *   the dispatcher assembles (the tearing window of the per-attempt snapshot). Requires the opened spec to still be the
     *   captured 96k/16 PCM (the snapshot, not the live value, drives the coercion and its in-lock revalidation), no
     *   aborted launch, and the structural latch NOT cleared (the edit survives to the next boundary).
     * TA2 (user-observable): Changing the Wide format at the instant a track starts never produces a half-old, half-new
     *   format and never loses the change: this track plays as captured, and the next track picks up the new choice.
     * TA3 (semantics): Second Coda I3 ("the per-attempt snapshot is KEPT ... what makes the latch compare correct";
     *   rite L13/L23) and I1 (an edit between capture and assembly cannot be cleared away).
     */
    @Test
    fun `an edit between the bridge capture and the dispatcher is neither applied to this track nor lost`() {
        val s = dsdShell()
        val classified = CountDownLatch(1)
        val bridge = bridgeOver(s, classified)
        assertTrue(coldStart(bridge, classified))
        escapedDop(chosen).let { s.regime = it; s.overrideSpec = it.streamSpec } // the DoP carrier of the race, with the captured pair
        s.live = WideOutputTarget(48_000, 24) // the edit lands after the capture

        assertTrue(s.createSession())
        val opened = s.opened.single()
        assertEquals("this attempt keeps its captured pair", 96_000, opened.sampleRateHz)
        assertEquals(16, opened.bitResolution)
        assertFalse("the in-lock revalidation read the same snapshot", s.terminals.contains("COMPLETED"))
        assertEquals("the edit survives: the latch is not cleared", 0, s.latchCleared.get())
    }

    /**
     * TA1 (what tested): The same chain with digital volume OFF (no float stage), Wide choice 96k/16, on the DoP-capable
     *   DAC with a stored ForceDoP override. Requires the opened spec to be the PCM pair, not DoP.
     * TA2 (user-observable): A DoP-capable DAC under Wide still receives the converted PCM output at the chosen format,
     *   and the stored DSD transport setting does not move it.
     * TA3 (semantics): Chosen Measure CI-1/CI-2/CI-3. Replaces `without a float stage the chosen pcm pair leaves a dac
     *   playable dsd file on its transport` (Wide Measure I3: Native/DoP did not consume the PCM target), which the
     *   spec retires for Wide (I-1).
     */
    @Test
    fun `without a float stage wide still converts a dac playable dsd file to the chosen pair`() {
        val s = dsdShell(dvEnabled = false)
        val classified = CountDownLatch(1)
        val bridge = bridgeOver(s, classified)
        assertTrue(coldStart(bridge, classified))
        assertTrue(s.createSession())
        assertTrue(s.opened.single().payloadFormat != PayloadFormat.DOP_24 && s.opened.single().payloadFormat != PayloadFormat.DSD_RAW)
        assertEquals(96_000, s.opened.single().sampleRateHz)
        assertEquals(16, s.opened.single().bitResolution)
    }

    /**
     * TA1 (what tested): Runs the dispatcher's real refusal flow on a 48 kHz PCM source (a refused 96 kHz Wide rate, as in
     *   `WideRefusedRateProductionPathTest`) so the connection records 96,000 as refused; then calls the bridge's real
     *   prewarm classify (`classifyNextTrackRegime`, private) over a bridge whose refused-rate seam reads the SAME
     *   connection set, for the next 48 kHz track with the same Wide choice. Requires the next track's regime at the
     *   baseline 48,000 Hz and the chosen 16 bits.
     * TA2 (user-observable): The track after a refused rate is prepared at the DAC's baseline rate in the background, so
     *   the next track change is gapless and never asks the DAC for the rate it just refused.
     * TA3 (semantics): Second Coda I4 ("every later track": the QEB prewarm site consults the connection's refused set);
     *   P-D (disclosed substitution, never opening a refused rate).
     */
    @Test
    fun `the prewarm classify of a later track reads the refused set the dispatcher recorded`() {
        val profiles = listOf(
            TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000)),
            TestProfiles.alt2S24().copy(sampleRates = setOf(48_000, 96_000)),
        )
        val sourceMeta = SourceMetadata(
            codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 48_000, bitDepth = 24, channelCount = 2,
            durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
        )
        val baseline = baselineSpec(profiles)
        val wideSelection = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS, wideOutputTarget = chosen,
        ) as RegimeSelection.Selected
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = true),
            baselineSpec = baseline, live = chosen, sourceMeta = sourceMeta,
        ).also { shell = it; it.regime = wideSelection; it.overrideSpec = wideSelection.streamSpec }
        assertTrue(s.createSession())
        assertEquals(setOf(96_000), s.usb.provisionalRejectedRates)

        val bridge = bridgeOver(s, CountDownLatch(1))
        val regime = QueueEventBridge::class.java.getDeclaredMethod(
            "classifyNextTrackRegime", SourceMetadata::class.java, Boolean::class.javaPrimitiveType, WideOutputTarget::class.java,
        ).also { it.isAccessible = true }.invoke(bridge, sourceMeta, false, chosen) as TransportRegime?
        assertNotNull(regime)
        assertEquals("the later track is prepared at the baseline rate", 48_000, regime!!.sampleRateHz)
        assertEquals(16, regime.bitResolution)
    }

    /**
     * TA1 (what tested): Runs the real bridge cold start for a DSD track, then (a) leaves the previous track's selection
     *   in place with a stale Wide snapshot (48k/16) while the live pair is 96k/16, and runs the real dispatcher; (b) clears
     *   the published selection, as a start with no source metadata does (`setCurrentRegimeSelection(null)`, the W9 cure),
     *   and runs the real dispatcher again on a fresh shell.
     * TA2 (user-observable): A track that starts with no readable source information is not played in the format of the
     *   track before it: with the previous selection cleared, the dispatcher captures the pair the listener has chosen now.
     * TA3 (semantics): Second Coda W9 (the dispatcher's capture precedence: explicit re-entry capture, then the published
     *   selection's snapshot, then the live pair; the bridge's reset keeps that precedence from consuming a previous track's
     *   snapshot). The bridge's own reset line (metadata-less branch of the native-decoder cold start) is witnessed
     *   by `WideMetaLessColdStartTest`, which reaches it on the JVM (its revert, r23, goes red). DECLARED: this test does not
     *   reach that line; it models the reset's EFFECT (the engine cell write, selection cleared) and witnesses the
     *   dispatcher's precedence given that effect.
     */
    @Test
    fun `a start with no published selection captures the live pair and never a previous track's snapshot`() {
        val stale = WideOutputTarget(48_000, 16)
        val withStale = dsdShell()
        val classified = CountDownLatch(1)
        assertTrue(coldStart(bridgeOver(withStale, classified), classified))
        escapedDop(stale).let { withStale.regime = it; withStale.overrideSpec = it.streamSpec }
        assertTrue(withStale.createSession())
        assertEquals("a surviving previous snapshot would be consumed", 48_000, withStale.opened.single().sampleRateHz)
        assertEquals(16, withStale.opened.single().bitResolution)

        val cleared = dsdShell()
        val classified2 = CountDownLatch(1)
        assertTrue(coldStart(bridgeOver(cleared, classified2), classified2))
        escapedDop(stale).let { cleared.overrideSpec = it.streamSpec }
        cleared.regime = null
        assertTrue(cleared.createSession())
        assertEquals("with the selection cleared the live pair is captured", 96_000, cleared.opened.single().sampleRateHz)
        assertEquals(16, cleared.opened.single().bitResolution)
    }
    /**
     * TA1 (what tested): Runs the chain to the real latch decision twice. (a) An edit (live pair 96k/16 -> 48k/24) lands
     *   inside the dispatcher's own latch clear, i.e. after the compare against the capture and before the re-read;
     *   the shell models the engine latch (set at start, reset by a clear, set by a force). Requires the latch to end
     *   SET and exactly one force. (b) Control with no edit: the latch ends clear and nothing is forced.
     * TA2 (user-observable): A Wide format changed at the very instant a track finishes starting is never lost: the
     *   next track boundary rebuilds at the new format, even though the track that was starting is the old one.
     * TA3 (semantics): Second Coda I1 (an edit is never cleared away; cache then latch) and C6, the lost-edit re-force
     *   after the Wide latch clear.
     */
    @Test
    fun `an edit landing between the latch compare and the latch clear leaves the latch set`() {
        val s = dsdShell()
        val classified = CountDownLatch(1)
        val bridge = bridgeOver(s, classified)
        assertTrue(coldStart(bridge, classified))
        s.onLatchClear = { s.live = WideOutputTarget(48_000, 24) }
        assertTrue(s.createSession())
        assertEquals("the clear ran once", 1, s.latchCleared.get())
        assertEquals("the lost edit was re-forced", 1, s.latchForced.get())
        assertTrue("the latch ends set", s.latchSet)

        val control = dsdShell()
        val classified2 = CountDownLatch(1)
        assertTrue(coldStart(bridgeOver(control, classified2), classified2))
        assertTrue(control.createSession())
        assertEquals(1, control.latchCleared.get())
        assertEquals("no edit, no force", 0, control.latchForced.get())
        assertFalse("the latch ends clear", control.latchSet)
    }
    /**
     * TA1 (what tested): Runs the real dispatcher (`executeCreateSession`) with a PENDING digital-volume snapshot of
     *   `true` (captured while the listener was under another policy) and the LIVE digital-volume flag `false`, on a
     *   DoP-capable DAC and a DoP spec. (a) Under WIDE it requires the snapshot to be the value the early DSP override
     *   receives: the opened spec is decimated PCM (96,000 Hz / 16-bit, the chosen pair). (b) Under MODULATED_DSD, with the
     *   same snapshot, it requires the snapshot to be CLOSED on the live creed: the opened spec is still DoP at 176,400
     *   Hz.
     * TA2 (user-observable): A DSD file played under the modulation creed stays DSD on the wire even when digital volume
     *   was on a moment earlier under another policy; under Wide the same stale snapshot is honoured, as it always was.
     * TA3 (semantics): The CE1 cure of the Rite of the Shaped Bit (the snapshot is read once and closed on the live
     *   policy by `effectiveDvLeg`, and the closed value is what `maybeOverrideDsdSpecForDsp` receives at the early call);
     *   behavioural replacement of the source-text assertion on the call's argument list.
     */
    @Test
    fun `a stale digital volume snapshot is closed on the assembly policy at the early override`() {
        // Chosen Measure G1: the DoP spec is no longer produced by a Wide cold start, so it is the escaped one.
        val dopSelection = escapedDop(null)
        val dopSpec = dopSelection.streamSpec
        assertEquals(PayloadFormat.DOP_24, dopSpec.payloadFormat)

        val wide = dsdShell(dvEnabled = false, pendingDv = true)
        wide.regime = dopSelection
        wide.overrideSpec = dopSpec
        assertTrue(wide.createSession())
        val decimated = wide.opened.single()
        assertTrue("WIDE honours the snapshot: ${decimated.payloadFormat}", decimated.payloadFormat != PayloadFormat.DOP_24)
        assertEquals(96_000, decimated.sampleRateHz)

        val creed = dsdShell(dvEnabled = false, policy = FidelityPolicy.MODULATED_DSD, pendingDv = true)
        creed.overrideSpec = dopSpec
        assertTrue(creed.createSession())
        assertEquals("the creed closes the snapshot: DSD stays DSD", PayloadFormat.DOP_24, creed.opened.single().payloadFormat)
        assertEquals(176_400, creed.opened.single().sampleRateHz)
    }
}
