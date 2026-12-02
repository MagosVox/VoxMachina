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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.source.PipelineDomain
import org.junit.Assert.*
import org.junit.Test

/**
 * Invariant tests for [TransportBudget].
 *
 * Pure JVM — no Android, no USB hardware.
 * Verifies budget math at every standard rate through 768kHz.
 */
class TransportBudgetTest {

    // Standard rate/format combos — covers the full production range.
    private data class RateCase(
        val sampleRateHz: Int,
        val subslotSize: Int,
        val channelCount: Int = 2,
        val packetRateHz: Int = 8000,
        val pipelineDomain: PipelineDomain = PipelineDomain.FLOAT32,
    )

    private val standardCases = listOf(
        RateCase(44100, 2),    // S16_LE
        RateCase(48000, 2),    // S16_LE
        RateCase(88200, 3),    // S24_3LE
        RateCase(96000, 3),    // S24_3LE
        RateCase(176400, 3),   // S24_3LE
        RateCase(192000, 3),   // S24_3LE
        RateCase(352800, 4),   // S32_LE
        RateCase(384000, 4),   // S32_LE
        RateCase(705600, 4),   // S32_LE
        RateCase(768000, 4),   // S32_LE
    )

    private fun assemble(c: RateCase) = TransportBudget.assemble(
        sampleRateHz = c.sampleRateHz,
        channelCount = c.channelCount,
        subslotSize = c.subslotSize,
        packetRateHz = c.packetRateHz,
        pipelineDomain = c.pipelineDomain,
    )

    // ---- Per-rate invariants ----

    @Test fun `44100Hz S16_LE invariants`() = verifyRate(standardCases[0])
    @Test fun `48000Hz S16_LE invariants`() = verifyRate(standardCases[1])
    @Test fun `88200Hz S24_3LE invariants`() = verifyRate(standardCases[2])
    @Test fun `96000Hz S24_3LE invariants`() = verifyRate(standardCases[3])
    @Test fun `176400Hz S24_3LE invariants`() = verifyRate(standardCases[4])
    @Test fun `192000Hz S24_3LE invariants`() = verifyRate(standardCases[5])
    @Test fun `352800Hz S32_LE invariants`() = verifyRate(standardCases[6])
    @Test fun `384000Hz S32_LE invariants`() = verifyRate(standardCases[7])
    @Test fun `705600Hz S32_LE invariants`() = verifyRate(standardCases[8])
    @Test fun `768000Hz S32_LE invariants`() = verifyRate(standardCases[9])

    private fun verifyRate(c: RateCase) {
        val b = assemble(c)
        val label = "${c.sampleRateHz}Hz/${c.subslotSize}B"

        // Chunk geometry
        assertTrue("$label: chunkBytes > 0", b.chunkBytes > 0)
        assertEquals("$label: chunkBytes == framesPerChunk * bytesPerFrame",
            b.framesPerChunk * b.bytesPerFrame, b.chunkBytes)

        // Pre-roll
        assertTrue("$label: preRollBytes > 0", b.preRollBytes > 0)
        assertTrue("$label: preRollBytes <= MAX_DECODE_BUFFER_BYTES",
            b.preRollBytes <= TransportBudget.MAX_DECODE_BUFFER_BYTES)

        // Decode buffer
        assertTrue("$label: decodeBufferBytes > 0", b.decodeBufferBytes > 0)
        assertTrue("$label: decodeBufferBytes <= MAX_DECODE_BUFFER_BYTES",
            b.decodeBufferBytes <= TransportBudget.MAX_DECODE_BUFFER_BYTES)
        assertTrue("$label: decodeBufferMs >= MIN_VIABLE_BUFFER_MS",
            b.decodeBufferMs >= TransportBudget.MIN_VIABLE_BUFFER_MS)

        // In-flight
        assertTrue("$label: maxInflightBytes > 0", b.maxInflightBytes > 0)

        // No integer overflow — all products fit in Int after Long intermediate.
        // If overflow occurred, values would be negative.
        assertTrue("$label: decodeBufferFrames positive", b.decodeBufferFrames > 0)
        assertTrue("$label: maxInflightBytes positive", b.maxInflightBytes > 0)
        assertTrue("$label: preRollFrames positive", b.preRollFrames > 0)

        // Chunk alignment: framesPerChunk is packet-aligned
        val cycleFrames = c.sampleRateHz / gcd(c.sampleRateHz, c.packetRateHz)
        assertEquals("$label: framesPerChunk is packet-cycle-aligned",
            0, b.framesPerChunk % cycleFrames)

        // Pre-roll is approximately TARGET_PRE_ROLL_MS (±30%)
        val preRollTolerance = TransportBudget.TARGET_PRE_ROLL_MS * 0.30
        assertTrue("$label: preRollMs ≈ TARGET_PRE_ROLL_MS (got ${b.preRollMs}ms)",
            b.preRollMs >= TransportBudget.TARGET_PRE_ROLL_MS - preRollTolerance &&
            b.preRollMs <= TransportBudget.TARGET_PRE_ROLL_MS + preRollTolerance)
    }

    // ---- Cross-rate invariants ----

    @Test
    fun `decode buffer is byte-capped at 384kHz and above`() {
        val highRates = standardCases.filter { it.sampleRateHz >= 384000 }
        assertTrue("Need at least one high-rate case", highRates.isNotEmpty())
        for (c in highRates) {
            val b = assemble(c)
            assertTrue("${c.sampleRateHz}Hz should be byte-capped", b.isByteCapped)
            assertEquals("${c.sampleRateHz}Hz decodeBufferBytes == MAX",
                TransportBudget.MAX_DECODE_BUFFER_BYTES, b.decodeBufferBytes)
        }
    }

    @Test
    fun `no integer overflow at 768kHz S32_LE stereo`() {
        val b = assemble(RateCase(768000, 4))
        // If Long→Int overflow occurred, values would be negative or wildly wrong
        assertTrue("decodeBufferFrames positive", b.decodeBufferFrames > 0)
        assertTrue("decodeBufferBytes positive and <= 2MB", b.decodeBufferBytes in 1..TransportBudget.MAX_DECODE_BUFFER_BYTES)
        assertTrue("maxInflightBytes positive", b.maxInflightBytes > 0)
        assertTrue("preRollBytes positive", b.preRollBytes > 0)
        assertTrue("chunkBytes positive", b.chunkBytes > 0)
    }

    // TA1 (what tested): at every standard rate the budget's diagnosticSummary, given a held capacity of
    //   10,000,000 B, returns a non-empty string (the readout always renders for every supported rate/format).
    // TA2 (user-observable): the diagnostics export always carries a budget line, whatever the DAC's rate.
    // TA3: Rite of the True Reservoir D1/I3 (the summary takes native's capacity as an argument; the
    //   argument's shape was edited here, the signature `diagnosticSummary(reservoirCapacityBytes: Int)`).
    //   The segment's content is pinned by the two tests below.
    // Fails if: any standard rate yields an empty summary.
    @Test
    fun `diagnosticSummary is non-empty`() {
        for (c in standardCases) {
            val b = assemble(c)
            assertTrue("${c.sampleRateHz}Hz summary non-empty",
                b.diagnosticSummary(10_000_000).isNotEmpty())
        }
    }

    // TA1 (what tested): the readout's reservoir segment is built from the capacity it is GIVEN, never
    //   from the budget: for 48 kHz / 24-bit / stereo (288 B/ms) a held ring of 17,280,000 B prints
    //   "reservoir=17280000B/60000ms" (17,280,000 / 288 = 60,000, hand figure); the in-flight segment
    //   prints "inflight=100ms"; the struck "(INLINE)" arm is gone.
    // TA2 (user-observable): the diagnostics export names the ring the stream really holds, on every
    //   DAC and at every Reservoir Depth setting, instead of "reservoir=0ms(INLINE)" on a synchronous DAC.
    // TA3: Rite of the True Reservoir D1/I3 (native owns the ring; no Kotlin model of it survives).
    // Fails if: the summary reads a budget-derived reservoir figure, drops the capacity argument, or
    //   brings back the INLINE arm.
    @Test
    fun `diagnosticSummary prints the capacity it is given`() {
        val b = assemble(RateCase(48000, 3))
        val s = b.diagnosticSummary(17_280_000)
        assertTrue("segment from the given capacity: $s", s.contains("reservoir=17280000B/60000ms"))
        assertTrue("inflight 100: $s", s.contains("inflight=100ms"))
        assertFalse("no INLINE arm: $s", s.contains("INLINE"))
    }

    // TA1 (what tested): at 44.1 kHz / 16-bit / stereo (4 B/frame) a held ring of 10,620,000 B prints
    //   "reservoir=10620000B/60000ms". Hand figure: 44,100 x 4 = 176,400 B/s -> 176.4 B/ms; native CEILS to
    //   177 B/ms, and 10,620,000 / 177 = 60,000 exactly. A floored 176 B/ms would print 10,620,000 / 176 =
    //   60,340 (60340.9), so this case separates ceil from floor.
    // TA2 (user-observable): the export's ms figure agrees with the ring native holds at the most common
    //   rate, not a few hundred ms too long.
    // TA3: Rite of the True Reservoir D1/I3; Juris P1-1 (the ceil identity of native ReservoirBytesPerMs is
    //   pinned on the Kotlin side by this readout case and by ReservoirTrueSourceGrepTest on both expressions).
    // Fails if: the Kotlin bytes-per-ms identity is floored or otherwise drifts from native's ceil.
    @Test
    fun `diagnosticSummary milliseconds use native's ceil of bytes per ms at 44_1k 16-bit`() {
        val b = assemble(RateCase(44100, 2))
        val s = b.diagnosticSummary(10_620_000)
        assertTrue("ceil gives 60000ms: $s", s.contains("reservoir=10620000B/60000ms"))
        assertFalse("a floor would print 60340ms: $s", s.contains("60340"))
    }

    // TA1 (what tested): two different held capacities change ONLY the reservoir segment; at the 50 MB
    //   cap (52,428,800 B at 768 kHz / 32-bit / stereo, 6144 B/ms) the bytes print exactly and the
    //   milliseconds are the bytes over the per-ms rate (8533 floor, 8534 if ceiled: 8533.33).
    // TA2 (user-observable): a raised Reservoir Depth shows in the export's budget line; nothing else on
    //   that line moves.
    // TA3: Rite of the True Reservoir I3 (the readout's figure is the ring native holds, for every slider setting).
    // Fails if: the capacity leaks into another segment, or the ms are not derived from the same capacity.
    @Test
    fun `diagnosticSummary varies only in the reservoir segment`() {
        val b = assemble(RateCase(768000, 4))
        val a = b.diagnosticSummary(52_428_800)
        val c = b.diagnosticSummary(10_000_000)
        assertEquals(a.substringBefore("reservoir="), c.substringBefore("reservoir="))
        val m = Regex("""reservoir=(\d+)B/(\d+)ms""").find(a)
        assertNotNull("segment present: $a", m)
        assertEquals(52_428_800, m!!.groupValues[1].toInt())
        assertTrue("ms from the capacity: ${m.groupValues[2]}", m.groupValues[2].toInt() in 8533..8534)
        assertNotEquals(a, c)
    }

    // TA1 (what tested): every standard rate, whatever the DAC, carries the one in-flight cap
    //   MAX_INFLIGHT_MS = 100 ms (hand literal), and maxInflightBytes = rate x channels x subslot x 100 / 1000
    //   (e.g. 48 kHz / 3 B / stereo = 28,800 B).
    // TA2 (user-observable): a synchronous DAC sends at most 100 ms ahead, as the adaptive and
    //   asynchronous DACs always have (it was 300).
    // TA3: Rite of the True Reservoir D2/I4 (one in-flight cap); supersedes the old "RESERVOIR inflight
    //   is less than INLINE" pin (conformance, not difference).
    // Fails if: any rate gets a figure other than 100 ms, or the cap constant is not 100.
    @Test
    fun `every rate gets the one 100ms in-flight cap`() {
        assertEquals(100, TransportBudget.MAX_INFLIGHT_MS)
        for (c in standardCases) {
            val b = assemble(c)
            assertEquals("${c.sampleRateHz}Hz in-flight ms", 100, b.maxInflightMs)
            val expectedBytes = (c.sampleRateHz.toLong() * c.channelCount * c.subslotSize * 100 / 1000).toInt()
            assertEquals("${c.sampleRateHz}Hz in-flight bytes", expectedBytes, b.maxInflightBytes)
        }
        assertEquals(28_800, assemble(RateCase(48000, 3)).maxInflightBytes)
    }

    @Test
    fun `integer domain has lower buffer cost than float at S16_LE`() {
        val floatBudget = assemble(RateCase(44100, 2, pipelineDomain = PipelineDomain.FLOAT32))
        val intBudget = assemble(RateCase(44100, 2, pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH))
        assertTrue("integer buffer cost <= float buffer cost",
            intBudget.decodeBufferBytesPerFrame <= floatBudget.decodeBufferBytesPerFrame)
        assertTrue("integer gets more headroom time",
            intBudget.decodeBufferMs >= floatBudget.decodeBufferMs)
    }

    @Test
    fun `cappedDecodeBufferFrames matches budget assembly`() {
        for (c in standardCases) {
            val b = assemble(c)
            val standalone = TransportBudget.cappedDecodeBufferFrames(
                c.sampleRateHz, c.channelCount * 4,
            )
            assertEquals("${c.sampleRateHz}Hz: standalone matches budget",
                b.decodeBufferFrames, standalone)
        }
    }

    @Test
    fun `minReadyFrames never exceeds buffer capacity at any rate`() {
        // Regression guard: byte-capped buffer must always be >= minReadyFrames.
        // At 768kHz the old 0.5s default (384000 frames) exceeded the 2MB cap
        // (262144 frames), which would deadlock the readyLatch.
        for (c in standardCases) {
            val capacity = TransportBudget.cappedDecodeBufferFrames(
                c.sampleRateHz, c.channelCount * 4,
            )
            val halfSecondFrames = c.sampleRateHz / 2
            val effectiveMinReady = minOf(halfSecondFrames, capacity / 2)
            assertTrue("${c.sampleRateHz}Hz: minReadyFrames ($effectiveMinReady) <= capacity ($capacity)",
                effectiveMinReady <= capacity)
            assertTrue("${c.sampleRateHz}Hz: minReadyFrames > 0",
                effectiveMinReady > 0)
        }
    }

    // ---- Sovereign Cadence reservoir sizing: re-homed ----
    // Rite of the True Reservoir: the 60 s capacity, the 30 s target, the 50 MB byte cap at 768 kHz,
    // the "cap does not bind at 48 kHz" case and "target never exceeds half capacity" were pins on the
    // Kotlin model of the ring, which is struck. Native sizes the ring (ReservoirCapacityFor); the same
    // figures are pinned against it in usb_iso_integrity_tests.cpp (ReservoirCapacityForTest) and the
    // 50 MB bound is tied across Kotlin and native in ReservoirTrueSourceGrepTest.

    private tailrec fun gcd(a: Int, b: Int): Int =
        if (b == 0) kotlin.math.abs(a) else gcd(b, a % b)
}
