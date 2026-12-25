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
package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * On the AudioTrack path the effects run over the resampler's output, at the output rate; the BassPrint stage stays ahead of
 * the resampler at the song's own rate.
 *
 * DECLARED SEAMS: the factory's wiring sits after a native decoder and cannot run on the JVM: it is pinned as text. The wrapper
 * and the builder are the real ones.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalEffectsAfterResamplerTest {

    /** Ten frames, then ended; a read after the end would give audio again, as a swapped resampler could. */
    private class Rejoins : PcmFloatSource {
        lateinit var chain: HereticalDspChainSource
        var reads = 0
        private var left = 10
        private var armed = false
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean
            get() {
                if (left == 0 && !armed) {
                    armed = true
                    chain.javaClass.getDeclaredField("tailRemaining").apply { isAccessible = true }.setInt(chain, 100)
                }
                return left == 0
            }
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            reads++
            val n = if (left > 0) minOf(requestedFrames, left) else requestedFrames
            java.util.Arrays.fill(target, 0, n * 2, 0.5f)
            left = maxOf(left - n, 0)
            return n
        }
        override fun close() {}
    }

    /**
     * TA1 (what tested): the wrapper's upstream ends with its tenth frame (100 tail frames owed) and then offers audio again, as a
     *   resampler swap during the ring-out would: the wrapper gives the 10 frames, then exactly 100 frames of silence, and has read
     *   its upstream once.
     * TA2 (user-observable): changing the resampler's filter while a song rings out does not bring audio back under the ring-out.
     * TA3 (semantics): Doctrine/BUFFER_INGRESS_CHARTER.md: an ended stream stays ended.
     */
    @Test
    fun `once the tail is owed the upstream is not read again`() {
        val upstream = Rejoins()
        val chain = HereticalDspChainSource(upstream, null, null, null, null)
        upstream.chain = chain
        val buffer = FloatArray(64 * 2)
        assertEquals(10, chain.readInterleaved(buffer, 64))
        assertEquals(64, chain.readInterleaved(buffer, 64))
        assertEquals(36, chain.readInterleaved(buffer, 64))
        assertEquals(0f, buffer[35 * 2], 0f)
        assertEquals(0, chain.readInterleaved(buffer, 64))
        assertEquals(1, upstream.reads)
    }

    private val factory: String by lazy {
        val rel = "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"
        listOf(File(rel), File("app/$rel"), File("../app/$rel")).first { it.exists() }.readText().lineSequence()
            .map { it.trim() }.filterNot { it.startsWith("*") || it.startsWith("/*") }
            .map { it.substringBefore("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
    }

    private fun occurrences(text: String) = factory.split(text).size - 1

    /**
     * TA1 (what tested): the factory's text: two builds of the effects wrapper only. The first, over the decoded source at its own
     *   rate, carries the BassPrint stage and takes each other effect only on the deferred (Penitent) build. The second is over
     *   the resampler at the output format's rate, with all four effects and no BassPrint stage. The level stage reads the second;
     *   the session is handed the first to close and to watch for the end of content.
     * TA2 (user-observable): on the AudioTrack path effects follow the resampler, BassPrint precedes it, no effect runs twice,
     *   and the deferred (Penitent) build is given the real getters, so it keeps its order.
     * TA3 (semantics): local contract of the two stage orders. A text pin because nothing on the JVM can run this code.
     */
    @Test
    fun `the factory builds BassPrint ahead of the resampler and the effects after it`() {
        assertEquals(2, occurrences("HereticalDspChainBuilder.build("))
        assertEquals(1, occurrences("fun <T> aheadOfResampler(get: () -> T?): () -> T? = if (effectsAheadOfResampler) get else ({ null })"))
        assertEquals(
            1,
            occurrences(
                "HereticalDspChainBuilder.build( baseSource = conformedSource, sourceSampleRateHz = sourceSampleRateHz, " +
                    "getEqConfiguration = aheadOfResampler(getEqConfiguration), " +
                    "getConvolverConfiguration = aheadOfResampler(getConvolverConfiguration), " +
                    "getLoadedConvolverIr = aheadOfResampler(getLoadedConvolverIr), " +
                    "getCrossfeedConfiguration = aheadOfResampler(getCrossfeedConfiguration), " +
                    "getAuditoryCompConfiguration = aheadOfResampler(getAuditoryCompConfiguration), " +
                    "temperedBuild = temperedPlacement.build, )",
            ),
        )
        assertEquals(
            1,
            occurrences(
                "HereticalDspChainBuilder.build( baseSource = ironFurnace, sourceSampleRateHz = format.sampleRateHz, " +
                    "getEqConfiguration = getEqConfiguration, getConvolverConfiguration = getConvolverConfiguration, " +
                    "getLoadedConvolverIr = getLoadedConvolverIr, getCrossfeedConfiguration = getCrossfeedConfiguration, " +
                    "getAuditoryCompConfiguration = getAuditoryCompConfiguration, )",
            ),
        )
        assertEquals(1, occurrences("HereticalCrossfadeSource(effectsSource,"))
        assertEquals(1, occurrences("HereticalGainStage( upstream = crossfade,"))
        assertEquals(1, occurrences("resampler = ironFurnace,"))
        assertEquals(1, occurrences("resamplerInnerChain = chainSource, resampler = ironFurnace,"))
        assertEquals(1, occurrences("sessionSource = sourceResult.swappable ?: sourceResult.resamplerInnerChain,"))
    }

    /**
     * TA1 (what tested): the factory's text: the AudioTrack build's result joins the two builds' warnings and reports the second
     *   build's stage state with the first's BassPrint flags; each of the two snapshots (AudioTrack and AAudio) takes the four
     *   kept-room figures from that state.
     * TA2 (user-observable): the card keeps its DSP stage and BassPrint row on an AudioTrack session, and can state a cut room on
     *   both outputs.
     * TA3 (semantics): local contract of the diagnostics hand-over. A text pin because nothing on the JVM can run this code.
     */
    @Test
    fun `the factory hands both builds' state and the kept-room figures to the card`() {
        assertEquals(1, occurrences("dspWarnings = dspWarnings + effectsWarnings,"))
        assertEquals(
            1,
            occurrences(
                "dspState = effectsState.copy(temperedActive = dspState.temperedActive, " +
                    "temperedBuildFailed = dspState.temperedBuildFailed),",
            ),
        )
        for (figure in listOf("convolverIrTaps", "convolverIrRateHz", "convolverIrFileFrames", "convolverIrFileRateHz")) {
            assertEquals(figure, 2, occurrences("$figure = dsp.$figure,"))
        }
    }

    /**
     * TA1 (what tested): the real builder with a room loaded at the chain's rate, on a JVM where the native convolver cannot be
     *   built: the state reports no convolver and none of the four kept-room figures, although the loaded file has them.
     * TA2 (user-observable): the card never states what was kept of a room that is not playing.
     * TA3 (semantics): local contract: the figures describe the room that was built, not the one that was loaded.
     *   LIMIT: the figures of a room that IS built (cut or whole) need the native convolver and are not proven here.
     */
    @Test
    fun `a room that could not be built states no kept figures`() {
        val ir = ConvolverIr(
            samples = floatArrayOf(1f, 1f), taps = 1, channels = 2, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
            displayName = "room", sourceUri = null, rawSamples = floatArrayOf(1f, 1f, 1f, 1f),
        )
        val state = HereticalDspChainBuilder.build(
            baseSource = Rejoins(), sourceSampleRateHz = 48_000,
            getEqConfiguration = { null },
            getConvolverConfiguration = { ConvolverConfiguration(enabled = true, activeIrUri = "content://ir") },
            getLoadedConvolverIr = { ir },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
        ).third
        assertEquals(false, state.convolverActive)
        assertEquals(
            listOf(null, null, null, null),
            listOf(state.convolverIrTaps, state.convolverIrRateHz, state.convolverIrFileFrames, state.convolverIrFileRateHz),
        )
    }
}
