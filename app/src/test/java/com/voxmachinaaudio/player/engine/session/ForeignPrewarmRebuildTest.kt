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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmByteBuffer
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.workflow.PipelineOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shaped Bit, seal fixup-2, item H2 (Regent ruling F-SL-2, "All transitions"): a prewarm built under one
 * fidelity policy and met at the boundary under another is FOREIGN to the arm about to run, and a foreign prewarm
 * reaches no session: not its payload and not its CARRIERS (source metadata, target frames, file duration - the
 * build-time truth that travels with the payload, in the payload's own domain). The dispatcher is not constructible
 * on the JVM (USB types, native decoders), so the seam is the three internal declarations the dispatcher runs once,
 * in `runLaunch`, before any arm - [isForeignPrewarm] (the one table), [releaseForeignPrewarm] (the one rule) and
 * [ClaimedPrewarm] (the claim with its carriers) - exercised here with REAL payload types over scripted producers,
 * plus source pins that every arm sits behind the rule. A "producer" here closes its upstream when the stop flag is
 * raised, as the real pipeline's finally does, so "closed" is counted, not assumed. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ForeignPrewarmRebuildTest {

    /** A producer that counts how many times its upstream was closed, once the stop flag is raised. */
    private class CountingProducer(val stopFlag: AtomicBoolean = AtomicBoolean(false)) {
        val closes = AtomicInteger(0)
        val thread = Thread {
            while (!stopFlag.get()) Thread.sleep(1)
            closes.incrementAndGet()
        }.apply { isDaemon = true; start() }
    }

    private fun integerPayload(p: CountingProducer): SessionPayload.IntegerPayload {
        val source = object : PcmByteSource {
            override val sampleRateHz = 44_100
            override val channelCount = 2
            override val bitDepth = 16
            override val bytesPerSample = 2
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.IntegerPayload(
            BufferedByteSourcePipeline.Pipeline(
                source = source, producerThread = p.thread, format = SourceFormat(44_100, 2, 16),
                readyLatch = CountDownLatch(0), stopFlag = p.stopFlag, upstream = source,
                buffer = PcmByteBuffer(bytesPerFrame = 4, capacityFrames = 480), bytesPerFrame = 4,
            ),
        )
    }

    private fun floatPayload(p: CountingProducer): SessionPayload.FloatPayload {
        val source = object : PcmFloatSource {
            override val sampleRateHz = 44_100
            override val channelCount = 2
            override val sourceBitDepth = 16
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.FloatPayload(
            BufferedSourcePipeline.Pipeline(
                source = source, producerThread = p.thread, format = SourceFormat(44_100, 2, 16),
                readyLatch = CountDownLatch(0), stopFlag = p.stopFlag, upstream = source,
                buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
            ),
        )
    }

    private val description = DsdModulatorBridge.Description(
        headroomDb = -6.02, loopOrder = 7, rationalFrontEnd = false, rationalP = 0, rationalQ = 0, stageCount = 6,
        groupDelayFrames = 55.0, groupDelayMs = 1.2, leadingDelayTrimmed = true, tailFlushFrames = 0,
    )

    /** A real modulated payload at [target] over a scripted decoder whose closes are counted on [decoder]. */
    private fun modulatedPayload(decoder: ScriptedPcmSource, target: DsdRate = DsdRate.DSD128): SessionPayload.ModulatedPayload {
        val pipeline = BufferedSourcePipeline.Pipeline(
            source = decoder, producerThread = Thread {}, format = SourceFormat(decoder.sampleRateHz, decoder.channelCount, 16),
            readyLatch = CountDownLatch(1), stopFlag = AtomicBoolean(false), upstream = decoder,
            buffer = PcmFloatBuffer(decoder.channelCount, 1024),
        )
        return ModulatedPayloadFactory.build(
            pipeline = pipeline,
            target = target,
            expectedSourceRateHz = decoder.sampleRateHz,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2) },
            describe = { _, _ -> description },
        )
    }

    private class CountingDsdReader : DsdByteReader {
        var closes = 0
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() { closes++ }
    }

    private fun nativePayload(reader: CountingDsdReader) = SessionPayload.NativePayload(
        reader,
        DsdStreamInfo(
            sampleRateHz = 2_822_400, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
            dsdRate = DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
            dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2, bitOrder = DsdBitOrder.LSB_FIRST,
        ),
        DsdRate.DSD64,
    )

    /** A cold build that records its calls and answers [outcome]. */
    private class ColdBuild(private val outcome: PipelineOutcome = PipelineOutcome.Ready) {
        var calls = 0
        val fn: () -> PipelineOutcome = { calls++; outcome }
    }

    private val metadata = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 16, channelCount = 2,
        durationMs = 200_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /** The claim the prewarm lane leaves behind: a payload and the carriers built with it. */
    private fun claim(payload: SessionPayload?) =
        ClaimedPrewarm(payload = payload, sourceMetadata = metadata, targetFrames = 12_345L, fileDurationMs = 200_000L)

    private fun assertEmptyClaim(kept: ClaimedPrewarm) {
        assertNull("the payload is gone", kept.payload)
        assertNull("no source metadata travels on", kept.sourceMetadata)
        assertEquals("no target frames travel on", 0L, kept.targetFrames)
        assertNull("no file duration travels on", kept.fileDurationMs)
    }

    /**
     * What the dispatcher does with a [foreign] claim for [arm], then what the installer does after (a second,
     * idempotent release of the same claimed payload).
     */
    private fun assertReleasedAndColdBuilt(
        foreign: SessionPayload,
        arm: PrewarmArm,
        bitPerfect: Boolean,
        target: DsdRate? = DsdRate.DSD128,
        closes: () -> Int,
    ) {
        val build = ColdBuild()
        val kept = releaseForeignPrewarm(claim(foreign), arm, bitPerfect, target, dsdSourceActive = false, launchCancelled = { false }, buildPipeline = build.fn)
        assertEquals("the orchestrator is cold-built once", 1, build.calls)
        assertEmptyClaim(kept)
        assertEquals("the foreign payload is closed", 1, closes())
        foreign.release() // the installer's section 2 / the launch catch
        assertEquals("closed exactly once even after the installer's release", 1, closes())
    }

    private val producerCloses: (CountingProducer) -> Int = { p -> p.thread.join(1000); p.closes.get() }

    /**
     * TA1 (what tested): the creed's arm ([PrewarmArm.MODULATED]) given a Float payload (built under WIDE or SOURCE_MATCHING
     *   - the same payload type, one table row) releases it, cold-builds the orchestrator exactly once, and returns an EMPTY
     *   claim: no payload, no source metadata, no target frames, no file duration. The Float payload's producer is stopped and
     *   its upstream closed exactly once, also after the installer's later `release()`.
     * TA2 (user-observable): Changing the fidelity policy from Wide (or Source Matching) to the DSD Modulated policy while
     *   the next track is already prepared starts that track on the new policy, from its own source, instead of failing to
     *   start it or playing it with the old track-length and format readout.
     * TA3 (semantics): F-SL-2 (Regent 2026-10-25, "All transitions"); the Single Lifecycle one-owner payload law (claimed
     *   then adopted OR released, once - INV-10); Law XXVII (no carried half-fix: the carriers go with the payload).
     */
    @Test
    fun `WIDE or SOURCE_MATCHING to the creed - a Float prewarm and its carriers are released and the creed cold-builds`() {
        val p = CountingProducer()
        assertReleasedAndColdBuilt(floatPayload(p), PrewarmArm.MODULATED, bitPerfect = false) { producerCloses(p) }
    }

    /**
     * TA1 (what tested): as above for an Integer payload (built under BIT_PERFECT) met by the creed's arm: released,
     *   cold build once, empty claim, producer closed once.
     * TA2 (user-observable): Changing from Bit Perfect to the DSD Modulated policy with the next track prepared starts it on
     *   the new policy.
     * TA3 (semantics): F-SL-2; INV-10; Law XXVII.
     */
    @Test
    fun `BIT_PERFECT to the creed - an Integer prewarm and its carriers are released and the creed cold-builds`() {
        val p = CountingProducer()
        assertReleasedAndColdBuilt(integerPayload(p), PrewarmArm.MODULATED, bitPerfect = true) { producerCloses(p) }
    }

    /**
     * TA1 (what tested): the PCM chain's head ([PrewarmArm.PCM_CHAIN], run by `runLaunch` for every PCM token) given a
     *   Modulated payload releases it and cold-builds once, with the carriers dropped - under WIDE or SOURCE_MATCHING
     *   (bitPerfect = false) and under BIT_PERFECT (true) alike: the decoder is closed once, also after the installer's
     *   release. The dropped carriers are the point: a modulated payload's target frames are PACKED DSD frames, not PCM
     *   output frames, so a surviving carrier would hand the float arm a wrong track length.
     * TA2 (user-observable): Leaving the DSD Modulated policy for Wide, Source Matching or Bit Perfect while the next
     *   track is prepared starts that track on the new policy with its own length, not the packed-DSD length (a track
     *   that ends early or never ends).
     * TA3 (semantics): F-SL-2; INV-10; Law XXVII; campaign section 9 (the sacred three's behaviour is unchanged - this is
     *   the one cure F-SL-2 amends by name).
     */
    @Test
    fun `the creed to WIDE, SOURCE_MATCHING or BIT_PERFECT - a Modulated prewarm and its carriers are released`() {
        for (bitPerfect in listOf(false, true)) {
            val decoder = ScriptedPcmSource(totalFrames = 1_000L)
            assertReleasedAndColdBuilt(modulatedPayload(decoder), PrewarmArm.PCM_CHAIN, bitPerfect) { decoder.closes }
        }
    }

    /**
     * TA1 (what tested): the PCM chain given an Integer payload while the live policy is NOT Bit Perfect (WIDE or
     *   SOURCE_MATCHING) releases it, cold-builds once, drops the carriers, closes the producer once.
     * TA2 (user-observable): Leaving Bit Perfect for Wide or Source Matching with the next track prepared starts it on
     *   the new policy with its own length and format readout, not an Integer-chain metadata set.
     * TA3 (semantics): F-SL-2 (amends campaign section 9 for this one cure); INV-10; Law XXVII.
     */
    @Test
    fun `BIT_PERFECT to WIDE or SOURCE_MATCHING - an Integer prewarm and its carriers are released`() {
        val p = CountingProducer()
        assertReleasedAndColdBuilt(integerPayload(p), PrewarmArm.PCM_CHAIN, bitPerfect = false) { producerCloses(p) }
    }

    /**
     * TA1 (what tested): the float arm's own door ([PrewarmArm.FLOAT]): an Integer payload the integer arm rejected
     *   (Bit Perfect, spec mismatch), and a Modulated payload, are each released, cold-built once, carriers dropped,
     *   closed once.
     * TA2 (user-observable): A Bit Perfect track whose prepared format does not fit the wire still starts (through the
     *   general chain, from its own source) rather than failing or borrowing the prepared track's metadata.
     * TA3 (semantics): F-SL-2; INV-10; Law XXVII.
     */
    @Test
    fun `the float arm releases an Integer or Modulated prewarm it cannot adopt`() {
        val p = CountingProducer()
        assertReleasedAndColdBuilt(integerPayload(p), PrewarmArm.FLOAT, bitPerfect = true) { producerCloses(p) }
        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        assertReleasedAndColdBuilt(modulatedPayload(decoder), PrewarmArm.FLOAT, bitPerfect = false) { decoder.closes }
    }

    /**
     * TA1 (what tested): the foreign-prewarm TABLE, one assertion per cell, so a changed cell fails by name. MODULATED
     *   arm: Integer and Float foreign; a Modulated payload foreign only when baked at a rate other than the wire's;
     *   not foreign when the wire's rate is unknown (null target), for a Native DSD payload, or for no payload.
     *   PCM_CHAIN: Modulated always foreign; Integer foreign only when Bit Perfect is not live; Float and Native never.
     *   FLOAT: Integer and Modulated foreign; Float and Native not. DSD_FILE: nothing foreign.
     * TA2 (user-observable): The listener's tracks are rebuilt exactly when the policy change makes the prepared track
     *   unusable, and never otherwise: a track prepared under the policy still in force starts from its prepared state.
     * TA3 (semantics): F-SL-2; campaign section 9 (the sacred three's adoption is unchanged: an Integer payload under
     *   Bit Perfect and a Float payload under any PCM policy are adopted or rejected by their arm, not released here).
     */
    @Test
    fun `the foreign table - which payload is foreign to which arm`() {
        val ps = listOf(CountingProducer(), CountingProducer())
        val integer = integerPayload(ps[0])
        val float = floatPayload(ps[1])
        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        val modulated128 = modulatedPayload(decoder, DsdRate.DSD128)
        val native = nativePayload(CountingDsdReader())
        val d128 = DsdRate.DSD128

        // MODULATED
        assertTrue(isForeignPrewarm(integer, PrewarmArm.MODULATED, bitPerfect = true, modulatedTarget = d128))
        assertTrue(isForeignPrewarm(float, PrewarmArm.MODULATED, bitPerfect = false, modulatedTarget = d128))
        assertFalse(isForeignPrewarm(modulated128, PrewarmArm.MODULATED, false, d128))
        assertTrue(isForeignPrewarm(modulated128, PrewarmArm.MODULATED, false, DsdRate.DSD256))
        assertFalse("an unknown wire rate declares nothing foreign", isForeignPrewarm(modulated128, PrewarmArm.MODULATED, false, null))
        assertFalse(isForeignPrewarm(native, PrewarmArm.MODULATED, false, d128))
        assertFalse(isForeignPrewarm(null, PrewarmArm.MODULATED, false, d128))
        // PCM_CHAIN
        assertTrue(isForeignPrewarm(modulated128, PrewarmArm.PCM_CHAIN, bitPerfect = true, modulatedTarget = null))
        assertTrue(isForeignPrewarm(modulated128, PrewarmArm.PCM_CHAIN, bitPerfect = false, modulatedTarget = null))
        assertTrue(isForeignPrewarm(integer, PrewarmArm.PCM_CHAIN, bitPerfect = false, modulatedTarget = null))
        assertFalse("under Bit Perfect the integer arm adopts or rejects it", isForeignPrewarm(integer, PrewarmArm.PCM_CHAIN, true, null))
        assertFalse(isForeignPrewarm(float, PrewarmArm.PCM_CHAIN, true, null))
        assertFalse(isForeignPrewarm(float, PrewarmArm.PCM_CHAIN, false, null))
        assertFalse(isForeignPrewarm(native, PrewarmArm.PCM_CHAIN, false, null))
        assertFalse(isForeignPrewarm(null, PrewarmArm.PCM_CHAIN, false, null))
        // FLOAT
        assertTrue(isForeignPrewarm(integer, PrewarmArm.FLOAT, bitPerfect = true, modulatedTarget = null))
        assertTrue(isForeignPrewarm(modulated128, PrewarmArm.FLOAT, bitPerfect = false, modulatedTarget = null))
        assertFalse(isForeignPrewarm(float, PrewarmArm.FLOAT, false, null))
        assertFalse(isForeignPrewarm(native, PrewarmArm.FLOAT, false, null))
        // DSD_FILE
        for (payload in listOf(integer, float, modulated128, native)) {
            assertFalse(isForeignPrewarm(payload, PrewarmArm.DSD_FILE, false, d128))
        }
        integer.release(); float.release(); modulated128.release()
        ps.forEach { it.thread.join(1000) }
    }

    /**
     * TA1 (what tested): an ADOPTABLE claim is returned as the SAME instance, byte-identical with its carriers, with no
     *   cold build and nothing closed: a Modulated payload at the wire's rate (creed's arm), a Float payload (PCM chain
     *   and float arm), an Integer payload under Bit Perfect (PCM chain), a Native payload (DSD file arm), and no claim.
     * TA2 (user-observable): A track prepared under the policy still in force starts from its prepared state with its
     *   prepared length and format readout; the rule costs it nothing.
     * TA3 (semantics): F-SL-2 (only a FOREIGN prewarm is released); campaign section 9 (the sacred three's adopted path is
     *   unchanged); INV-10.
     */
    @Test
    fun `an adoptable prewarm keeps its payload and its carriers - the same claim comes back`() {
        val build = ColdBuild()
        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        val modulated = claim(modulatedPayload(decoder, DsdRate.DSD128))
        assertSame(modulated, releaseForeignPrewarm(modulated, PrewarmArm.MODULATED, false, DsdRate.DSD128, false, { false }, build.fn))

        val fp = CountingProducer()
        val float = claim(floatPayload(fp))
        assertSame(float, releaseForeignPrewarm(float, PrewarmArm.PCM_CHAIN, false, null, false, { false }, build.fn))
        assertSame(float, releaseForeignPrewarm(float, PrewarmArm.FLOAT, false, null, false, { false }, build.fn))

        val ip = CountingProducer()
        val integer = claim(integerPayload(ip))
        assertSame(integer, releaseForeignPrewarm(integer, PrewarmArm.PCM_CHAIN, true, null, false, { false }, build.fn))

        val reader = CountingDsdReader()
        val native = claim(nativePayload(reader))
        assertSame(native, releaseForeignPrewarm(native, PrewarmArm.DSD_FILE, false, null, false, { false }, build.fn))

        val none = ClaimedPrewarm(null, null, 0L, null)
        assertSame(none, releaseForeignPrewarm(none, PrewarmArm.PCM_CHAIN, false, null, false, { false }, build.fn))

        assertEquals("no cold build ran on any adoptable claim", 0, build.calls)
        assertEquals(0, decoder.closes)
        assertEquals(0, reader.closes)
        assertFalse(fp.stopFlag.get())
        assertFalse(ip.stopFlag.get())
        modulated.payload!!.release(); float.payload!!.release(); integer.payload!!.release()
        fp.thread.join(1000); ip.thread.join(1000)
    }

    /**
     * TA1 (what tested): a Modulated payload baked at ANOTHER rate than the wire's (a step-down or a rate change while
     *   the prewarm stood Ready) is foreign to the creed's arm: released, decoder closed once, orchestrator cold-built
     *   once, carriers dropped.
     * TA2 (user-observable): A step-down or rate change mid-queue still rebuilds the next track at the new rate; it is
     *   never played at the old rate's density under a wire of another.
     * TA3 (semantics): Gate 2-B (the adopted-prewarm guard); F-SL-2 (folded into the one rule); INV-10.
     */
    @Test
    fun `a Modulated prewarm baked at another rate is foreign to the creed`() {
        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        assertReleasedAndColdBuilt(modulatedPayload(decoder, DsdRate.DSD64), PrewarmArm.MODULATED, false, DsdRate.DSD128) { decoder.closes }
    }

    /**
     * TA1 (what tested): the DSD-to-PCM fallback caveat. With a DSD source live (`dsdSourceActive`), a foreign claim is
     *   returned untouched (the same instance): NO cold build and NO close - the orchestrator rejects DSD files, so a
     *   rebuild there would fail a track that has its own PCM-fallback path, and the installer owns that payload's
     *   release.
     * TA2 (user-observable): A DSD file that the policy plays through the PCM fallback still starts through it; it is not
     *   skipped by a rebuild that cannot succeed.
     * TA3 (semantics): F-SL-2 caveat; the DSD-to-PCM sovereign decimator path is unchanged (campaign section 9).
     */
    @Test
    fun `the DSD to PCM fallback is left alone - no rebuild, no close`() {
        val build = ColdBuild()
        val p = CountingProducer()
        val integer = claim(integerPayload(p))
        assertSame(integer, releaseForeignPrewarm(integer, PrewarmArm.FLOAT, true, null, dsdSourceActive = true, launchCancelled = { false }, buildPipeline = build.fn))
        assertEquals(0, build.calls)
        assertFalse(p.stopFlag.get())
        integer.payload!!.release()
        p.thread.join(1000)
    }

    /**
     * TA1 (what tested): a cold build that does not come back Ready throws [PrewarmColdBuildFailed] carrying the outcome
     *   (the type `failLaunch` routes to the skip card), after the foreign payload was already closed once.
     * TA2 (user-observable): A track whose file cannot be opened after the policy changed is skipped with its card, not
     *   left as an engine fault that halts the queue.
     * TA3 (semantics): Gate 2-B ITEM 15d (the ordinary cold-path failure route), widened by F-SL-2.
     */
    @Test
    fun `a failed cold build is typed so the launch skips the track`() {
        val p = CountingProducer()
        val failed = PipelineOutcome.Failed("cannot open")
        val thrown = assertThrows(PrewarmColdBuildFailed::class.java) {
            releaseForeignPrewarm(claim(integerPayload(p)), PrewarmArm.PCM_CHAIN, false, null, false, { false }) { failed }
        }
        assertEquals(failed, thrown.outcome)
        p.thread.join(1000)
        assertEquals(1, p.closes.get())
    }

    /**
     * TA1 (what tested): with the launch's guard CANCELLED (`launchCancelled` true) a foreign claim (a Float payload met
     *   by the creed's arm; an Integer payload met by the PCM chain) is released exactly once and the cold build is run
     *   ZERO times, the empty claim comes back, and a later installer release leaves the close count at one; the same
     *   claims with the guard LIVE run the cold build once (the control, so the zero is not an artefact of the fixture).
     * TA2 (user-observable): A track change that is superseded by the listener's next action (a fast skip) does not
     *   disturb the track that superseded it: the abandoned launch gives back what it held and does not run the
     *   rule's cold build, which would read an orchestrator the skipped-to track may already own, so that track's
     *   pipeline is not rebuilt out from under it.
     * TA3 (semantics): F-SL-2; the Single Lifecycle supersede law as this rule keeps it (the rule reads the launch's
     *   guard through `launchCancelled` and skips its OWN cold build when the launch is superseded; the launch is
     *   reported CANCELLED afterwards, by the dispatch-site and installer consults, not by this rule); the Single
     *   Lifecycle one-owner claim (`Doctrine/architecture.md`, the prewarm slot's ONE owner; INV-10: the launch that
     *   claims a payload adopts or releases it, here releases it exactly once).
     */
    @Test
    fun `a superseded launch releases its foreign prewarm and builds nothing`() {
        val p = CountingProducer()
        val cancelledBuild = ColdBuild()
        val float = floatPayload(p)
        val kept = releaseForeignPrewarm(claim(float), PrewarmArm.MODULATED, false, DsdRate.DSD128, false, { true }, cancelledBuild.fn)
        assertEmptyClaim(kept)
        assertEquals("a superseded launch builds nothing", 0, cancelledBuild.calls)
        assertEquals("but it releases its payload", 1, producerCloses(p))
        float.release()
        assertEquals("closed exactly once", 1, p.closes.get())

        val decoder = ScriptedPcmSource(totalFrames = 1_000L)
        val modulated = modulatedPayload(decoder)
        assertEmptyClaim(releaseForeignPrewarm(claim(modulated), PrewarmArm.PCM_CHAIN, true, null, false, { true }, cancelledBuild.fn))
        assertEquals(0, cancelledBuild.calls)
        assertEquals(1, decoder.closes)

        val q = CountingProducer()
        val live = ColdBuild()
        assertEmptyClaim(releaseForeignPrewarm(claim(integerPayload(q)), PrewarmArm.PCM_CHAIN, false, null, false, { false }, live.fn))
        assertEquals("the control: a live launch builds once", 1, live.calls)
        producerCloses(q)
    }

    /**
     * TA1 (what tested): the dispatcher sits behind the rule (comments stripped): `runLaunch` computes the creed family
     *   ONCE (`modulatedFamily`), builds the arm token from it (MODULATED, DSD_FILE, PCM_CHAIN) and passes the claimed
     *   context through `withoutForeignPrewarm` BEFORE the dispatch `when`, which then dispatches on the SAME
     *   `modulatedFamily`; `buildFloat` opens with its own FLOAT-arm door; `withoutForeignPrewarm` is the only caller of
     *   `releaseForeignPrewarm` and passes the session captured `assemblyPolicy` (Concordant Postures C2; was the live policy) and the live DSD-source fact and writes back all four carriers,
     *   with no exit between its absent-orchestrator gate and the rule;
     *   `buildModulated` still adopts through the idempotent `adoptOrClose` guard; the integer arm's adoption expression
     *   and the installer's release comparison are intact (the sacred three).
     * TA2 (user-observable): After a fidelity-policy change, the next track starts on the NEW policy with its own length
     *   and format readout through whichever build arm the dispatcher picks - no arm can play a track from a stream the
     *   old policy prepared, and no arm can borrow the old policy's track length.
     * TA3 (semantics): the dispatcher is not constructible on the JVM; its routes are pinned at source (the tier of
     *   `ModulatorCostPinsTest`); F-SL-2 (Regent 2026-10-25, "All transitions"); campaign section 9 (the sacred three's
     *   arms are untouched); the Single Lifecycle one-owner claim (`Doctrine/architecture.md`, the prewarm slot's
     *   ONE owner; INV-10: a claimed payload is adopted OR released exactly once, which the rule's release and the
     *   installer's idempotent release keep).
     */
    @Test
    fun `every build arm sits behind the one foreign-prewarm rule`() {
        val dispatcher = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))

        val launch = body(dispatcher, "private fun runLaunch(")
        val rule = launch.indexOf("val ctx = withoutForeignPrewarm(")
        val dispatch = launch.indexOf("when (effectiveSpec.payloadFormat) {")
        assertTrue("runLaunch must apply the rule", rule >= 0)
        assertTrue("the rule must precede the dispatch", dispatch > rule)
        assertEquals("the family is decided once", 1, Regex("""val modulatedFamily =""").findAll(launch).count())
        assertTrue(launch.contains("modulatedFamily -> PrewarmArm.MODULATED"))
        assertTrue(launch.contains("PrewarmArm.DSD_FILE"))
        assertTrue(launch.contains("else -> PrewarmArm.PCM_CHAIN"))
        assertTrue(launch.contains("if (modulatedFamily) buildModulated(ctx) else buildNative(ctx)"))

        val float = body(dispatcher, "private fun buildFloat(")
        assertTrue(float.contains("val ctx = withoutForeignPrewarm(claimedContext, PrewarmArm.FLOAT)"))
        assertTrue("the door precedes the first prewarm read", float.indexOf("withoutForeignPrewarm(") < float.indexOf("ctx.prewarm"))

        val wrapper = body(dispatcher, "private fun withoutForeignPrewarm(")
        assertTrue(wrapper.contains("releaseForeignPrewarm("))
        val gate = wrapper.indexOf("orchestrator() ?: return ctx")
        assertTrue("the wrapper's one early exit is the absent orchestrator", gate >= 0)
        assertFalse(
            "no second exit may stand between that gate and the rule (it would skip the release)",
            wrapper.substring(gate + "orchestrator() ?: return ctx".length, wrapper.indexOf("releaseForeignPrewarm(")).contains("return"),
        )
        assertTrue(wrapper.contains("ctx.assemblyPolicy == FidelityPolicy.BIT_PERFECT"))
        assertTrue(wrapper.contains("dsdSourceActive = activeDsdStreamInfo() != null"))
        assertTrue("the rule consults the launch's own guard", wrapper.contains("launchCancelled = { ctx.openGuard.isCancelled }"))
        assertTrue(wrapper.contains("prewarmPayload = kept.payload"))
        assertTrue(wrapper.contains("prewarmSourceMetadata = kept.sourceMetadata"))
        assertTrue(wrapper.contains("prewarmTargetFrames = kept.targetFrames"))
        assertTrue(wrapper.contains("prewarmFileDurationMs = kept.fileDurationMs"))
        assertEquals(
            "the declaration and withoutForeignPrewarm's one call are the only mentions of the rule",
            2,
            Regex("""releaseForeignPrewarm\(""").findAll(dispatcher).count(),
        )

        val modulated = body(dispatcher, "private fun buildModulated(")
        assertTrue(modulated.contains("ModulatedPayloadFactory.adoptOrClose(it, target)"))

        val integer = body(dispatcher, "private fun buildInteger(")
        assertTrue(integer.contains("val adoptedPayload = if (prewarmFormatMatchesSpec) {"))
        assertTrue(integer.contains("ctx.prewarmPayload as? SessionPayload.IntegerPayload"))
        val installer = body(dispatcher, "private fun installBuild(")
        assertTrue(installer.contains("if (ctx.prewarmPayload !== build.adoptedPayload) {"))
        assertTrue(installer.contains("launch.releaseClaimedPayload()"))
    }

    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val open = code.indexOf('{', code.indexOf(')', start))
        var depth = 0
        var i = open
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return code.substring(start, i + 1) }
            }
            i++
        }
        throw AssertionError("unbalanced body for $signature")
    }
}
