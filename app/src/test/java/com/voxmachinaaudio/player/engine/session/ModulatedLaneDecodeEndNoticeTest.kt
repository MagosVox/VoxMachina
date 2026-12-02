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

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorFactory
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.dsd.ScriptedModulatorUnit
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.common.DecodeEndWitness
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Witnessed Family, G2 cure 1: the modulated-DSD lane raises the decode-failure notice. The
 * modulated reader answers its decoder's [DecodeEndWitness], and a session that completes reads the installed
 * DSD pipeline's upstream through the real [SessionLifecycleManager] completion path (`executeStartSession` →
 * `handleSessionSuccess`). DECLARED fakes: the scripted decoder and modulator unit (`ModulationFakes.kt`), and a
 * session whose `start()` returns at once with outcome COMPLETED.
 */
class ModulatedLaneDecodeEndNoticeTest {

    private class CompletingSession : StreamingSession {
        override val state = MutableStateFlow(SessionState.IDLE)
        override val snapshots = MutableStateFlow<SessionSnapshot?>(null)
        override fun start() { state.value = SessionState.COMPLETED }
        override fun stop() { state.value = SessionState.CANCELLED }
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome = SessionOutcome.COMPLETED
        override fun lastError(): String? = null
    }

    private class WitnessedDecoder(
        private val inner: ScriptedPcmSource,
        override val endedAtShapeChange: Boolean,
    ) : SeekablePcmSource by inner, DecodeEndWitness

    private fun notices(endedAtShapeChange: Boolean): Pair<Int, ModulatingDsdByteReader> {
        val count = AtomicInteger(0)
        val slm = SessionLifecycleManagerFixture.build(onDecodeEndedAtShapeChange = { count.incrementAndGet() })
        val decoder = WitnessedDecoder(ScriptedPcmSource(totalFrames = 300L), endedAtShapeChange)
        val reader = ModulatingDsdByteReader(
            decoder = decoder, target = DsdRate.DSD64, feed = decoder,
            modulatorFactory = DsdModulatorFactory { _, _, _ -> ScriptedModulatorUnit(channels = 2, tailBytes = 0) },
        )
        slm.activeDsdPipeline = BufferedDsdByteSourcePipeline.wrap(reader, reader.channelCount, reader.dsdRateHz, DsdRate.DSD64)
        slm.activeSession = CompletingSession()
        slm.executeStartSession("modulated")
        runBlocking { slm.trialJob?.join() }
        return count.get() to reader
    }

    // TA1: a modulated track whose decoder ended at a change of shape, completed through executeStartSession and
    //      handleSessionSuccess, raises the notice once; the same track ended naturally raises none. The reader
    //      forwards its decoder's answer.
    // TA2: a listener on the DSD Modulated path sees "File could not be decoded" once when a file ends early at a
    //      change of shape, as on every other lane, and the queue moves on.
    // TA3: campaign_rite_of_the_witnessed_family.md §5 ("Notice, then move on"); G2 cure brief item 1.
    @Test
    fun `a completed modulated session raises the notice once for a decoder that ended at a change of shape`() {
        val (changed, changedReader) = notices(endedAtShapeChange = true)
        assertTrue("the reader forwards its decoder's answer", changedReader.endedAtShapeChange)
        assertEquals("one notice for the track that ended at the change", 1, changed)

        val (natural, naturalReader) = notices(endedAtShapeChange = false)
        assertFalse(naturalReader.endedAtShapeChange)
        assertEquals("no notice for a natural end", 0, natural)
    }

    // ── The float and integer lanes at session completion (Testificator cure) ─────────────────────────────────────
    //
    // Before this cure the float and integer completion reads were proven only by a regex over
    // SessionLifecycleManager's text (WitnessedFamilyDecoderWordTest).

    private class EndedFloat(override val endedAtShapeChange: Boolean) :
        com.voxmachinaaudio.player.audio.PcmFloatSource by ScriptedPcmSource(totalFrames = 0L), DecodeEndWitness

    private class EndedBytes(override val endedAtShapeChange: Boolean) : com.voxmachinaaudio.player.audio.source.PcmByteSource,
        DecodeEndWitness {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val bitDepth = 16
        override val bytesPerSample = 2
        override val isExhausted = true
        override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
        override fun close() {}
    }

    /** Completes a session through executeStartSession with the float or integer pipeline installed; returns the notices. */
    private fun laneNotices(integer: Boolean, endedAtShapeChange: Boolean): Int {
        val count = AtomicInteger(0)
        val slm = SessionLifecycleManagerFixture.build(onDecodeEndedAtShapeChange = { count.incrementAndGet() })
        val format = com.voxmachinaaudio.player.audio.source.SourceFormat(48_000, 2, 16)
        if (integer) {
            val upstream = EndedBytes(endedAtShapeChange)
            slm.activeByteSessionPipeline = com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline.Pipeline(
                source = upstream, producerThread = Thread { }, format = format,
                readyLatch = java.util.concurrent.CountDownLatch(1),
                stopFlag = java.util.concurrent.atomic.AtomicBoolean(false), upstream = upstream,
                buffer = com.voxmachinaaudio.player.audio.source.PcmByteBuffer(4, 64), bytesPerFrame = 4,
            )
        } else {
            val upstream = EndedFloat(endedAtShapeChange)
            slm.activeSessionPipeline = com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline.Pipeline(
                source = upstream, producerThread = Thread { }, format = format,
                readyLatch = java.util.concurrent.CountDownLatch(1),
                stopFlag = java.util.concurrent.atomic.AtomicBoolean(false), upstream = upstream,
                buffer = com.voxmachinaaudio.player.audio.source.PcmFloatBuffer(2, 64),
            )
        }
        slm.activeSession = CompletingSession()
        slm.executeStartSession(if (integer) "integer" else "float")
        runBlocking { slm.trialJob?.join() }
        return count.get()
    }

    // TA1: a session completed through the real executeStartSession -> handleSessionSuccess with the float pipeline (then,
    //      separately, the integer pipeline) installed over a decoder whose end reason is set: one notice when it ended at a
    //      change of shape, none at a natural end.
    // TA2: a file that ends early at a change of shape as the LAST track of a session (nothing queued after it) shows
    //      "File could not be decoded [E03]" once on the float and the bit-perfect integer lanes.
    // TA3: lock I5 ("a terminal decode failure on every lane"); §3.3.3; ruling "Notice, then move on". Mutation caught
    //      that the source pin did not: the completion read moved under a branch the success path does not take, or
    //      reading a pipeline other than the installed one.
    @Test
    fun `a completed float or integer session raises the notice once for a decoder that ended at a change of shape`() {
        for (integer in listOf(false, true)) {
            val lane = if (integer) "integer" else "float"
            assertEquals("$lane: one notice", 1, laneNotices(integer, endedAtShapeChange = true))
            assertEquals("$lane: no notice for a natural end", 0, laneNotices(integer, endedAtShapeChange = false))
        }
    }
}
