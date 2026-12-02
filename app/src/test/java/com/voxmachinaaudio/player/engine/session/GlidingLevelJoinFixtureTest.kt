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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Rite of the Gliding Level, G2 Proof row 5 (the join): the ONE fixture file the JVM and the native gtest share.
 *
 * This test PRODUCES the file from the real [PassageMix] output (through [GlidingSeam.mixHeard]) and records, per case, the
 * pair (gA, gB), R, the mix's first frame index against W (the frames written before the mix), and the edge threshold in
 * frames (W + R into a quieter track, W into a louder one) with the native move's offset (R, or none). The native gtest
 * (`GlidingLevelJoinTest` in `app/src/main/cpp/test/usb_iso_integrity_tests.cpp`) consumes the same file, replays A, the mix
 * and B through the real reservoir, FIFO, threshold move and assembly-time promotion, and asserts the wire bytes. There is
 * one copy: the file under `app/src/main/cpp/test/fixtures/gliding_level/`.
 *
 * Golden-file discipline: every run regenerates the content in memory. If the checked-in file differs, the test rewrites it
 * and FAILS ("regenerated; stage it and re-run"), so a stale fixture can never pass and the native side can never read a
 * different copy. The first run after a change to the law therefore fails once by design.
 *
 * Levels are powers of two (0.5, 0.25, 1.0): the native stage is trunc(sample * factor) in double, exact for them, so the
 * wire expectation is hand-figured as an exact integer rule. The format is documented in the file's own header.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class GlidingLevelJoinFixtureTest {

    private val channels = 2
    private val r = 6            // the crossfade, in frames
    private val w = 8            // frames of A written before the mix's first frame
    private val post = 4         // frames of B written after the mix

    private data class Case(val name: String, val gA: Float, val gB: Float)

    private val cases = listOf(
        Case("quieter_half_to_quarter", 0.5f, 0.25f),
        Case("quieter_one_to_quarter", 1.0f, 0.25f),
        Case("louder_quarter_to_half", 0.25f, 0.5f),
        Case("louder_quarter_to_one", 0.25f, 1.0f),
    )

    /** q(x) = trunc(x * 2^31), clamped to S32. */
    private fun q(x: Double): Long = (x * 2147483648.0).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())

    private fun aIn() = FloatArray(r * channels) { i -> val f = i / channels; val v = 0.5f - 0.02f * f; if (i % channels == 1) -v else v }
    private fun bIn() = FloatArray(r * channels) { i -> val f = i / channels; val v = -0.25f + 0.015f * f; if (i % channels == 1) -v else v }

    private fun build(): String {
        val sb = StringBuilder()
        sb.append("# Rite of the Gliding Level, G2 join fixture v1. PRODUCED by GlidingLevelJoinFixtureTest from the real PassageMix; do not edit.\n")
        sb.append("# Consumed by GlidingLevelJoinTest (usb_iso_integrity_tests.cpp). S32 stereo, 8 bytes per frame; sample = trunc(x * 2^31).\n")
        sb.append("# case <name> / gA / gB (powers of two) / R (frames) / W (frames written before the mix; the mix's first frame IS frame W)\n")
        sb.append("# edge (frames: the wire factor changes from U = max(gA, gB) to gB here; W + R into a quieter track, W into a louder one)\n")
        sb.append("# move (the native threshold move's offset in frames: R into a quieter track; none into a louder one)\n")
        sb.append("# a / b (the constant A and B frames written before and after the mix), m (the R mixed frames, in order)\n")
        for (c in cases) {
            val quieter = c.gA > c.gB
            val moveReturn: Int? = if (quieter) r else null
            val a = aIn(); val b = bIn()
            val out = GlidingSeam.mixHeard(a, b, channels, r, 0, r, c.gA, c.gB, moveReturn)
            sb.append("case ${c.name}\n")
            sb.append("gA ${c.gA}\n")
            sb.append("gB ${c.gB}\n")
            sb.append("R $r\n")
            sb.append("W $w\n")
            sb.append("edge ${if (quieter) w + r else w}\n")
            sb.append("move ${if (quieter) r.toString() else "none"}\n")
            sb.append("post $post\n")
            sb.append("a ${q(0.5)} ${q(-0.5)}\n")
            sb.append("b ${q(-0.25)} ${q(0.25)}\n")
            for (k in 0 until r) sb.append("m ${q(out[k * channels].toDouble())} ${q(out[k * channels + 1].toDouble())}\n")
            sb.append("end\n")
        }
        return sb.toString()
    }

    private fun fixtureFile(): File {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "app/src/main/cpp/test"), File(it, "src/main/cpp/test")) }
            .first { it.isDirectory }
        return File(root, "fixtures/gliding_level/gliding_level_join.fixture")
    }

    /**
     * TA1 (what tested): Four cases (0.5 -> 0.25, 1.0 -> 0.25, 0.25 -> 0.5, 0.25 -> 1.0; R = 6, W = 8, 4 frames of B after) are mixed by the
     *   real PassageMix under the heard law (move return R into a quieter track, none into a louder one) and written to the fixture.
     *   Hand-checked before writing: each recorded mix frame equals the oracle sample (cA(k) * wA * a + cB(k) * wB * b, bounded) quantized
     *   trunc(x * 2^31) to within 4096 counts (float rounding); the edge is W + R = 14 for the quieter cases and W = 8 for the louder;
     *   the move is R = 6 for the quieter and none for the louder; the mix's first frame index is W (8) in every case. The checked-in file
     *   equals the regenerated content byte for byte (else it is rewritten and the test fails once).
     * TA2 (user-observable): The level changes the JVM mix is built around (the factor held at the louder level, then stepping once at
     *   the crossfade's edge) are the level changes the transport really applies to the same bytes: what the listener hears is what the
     *   mix was designed to produce, not two separately-tuned halves.
     * TA3 (semantics): Preserves G2 Proof row 5, "one fixture file, produced from the real PassageMix output ... records the pairs, R,
     *   the mix index against W, and the edge threshold. The native gtest consumes the same file and asserts the wire bytes. There is one
     *   copy"; I3 (the wire factor is U through the crossfade and gB from the edge). Fails if the recorded mix drifts from the law, if the
     *   edge or move offset is wrong for the direction, or if the checked-in copy is stale.
     */
    @Test
    fun `the join fixture is produced from the real mix and the checked-in copy is current`() {
        // Hand checks over the oracle, independent of the file's text.
        for (c in cases) {
            val quieter = c.gA > c.gB
            val moveReturn: Int? = if (quieter) r else null
            val a = aIn(); val b = bIn()
            val out = GlidingSeam.mixHeard(a, b, channels, r, 0, r, c.gA, c.gB, moveReturn)
            for (k in 0 until r) for (ch in 0 until channels) {
                val i = k * channels + ch
                val want = q(GlidingSeam.heardOut(a[i], b[i], k, r,
                    GlidingSeam.cA(c.gA.toDouble(), c.gB.toDouble(), r, k), GlidingSeam.cB(c.gA.toDouble(), c.gB.toDouble(), r, k)))
                val got = q(out[i].toDouble())
                assertTrue("${c.name} k=$k ch=$ch: $got vs $want", abs(got - want) <= 4096)
            }
            // I3 by arithmetic: U * cX(k) never exceeds gX, the quieter track exactly gX.
            val u = GlidingSeam.u(c.gA.toDouble(), c.gB.toDouble())
            for (k in 0 until r) {
                assertTrue(u * GlidingSeam.cA(c.gA.toDouble(), c.gB.toDouble(), r, k) <= c.gA + 1e-12)
                assertTrue(u * GlidingSeam.cB(c.gA.toDouble(), c.gB.toDouble(), r, k) <= c.gB + 1e-12)
            }
        }
        val text = build()
        val lines = text.lines()
        assertEquals(4, lines.count { it.startsWith("case ") })
        assertEquals("quieter cases move by R", 2, lines.count { it == "move $r" })
        assertEquals("louder cases make no move", 2, lines.count { it == "move none" })
        assertEquals("quieter edges are W + R", 2, lines.count { it == "edge ${w + r}" })
        assertEquals("louder edges are W", 2, lines.count { it == "edge $w" })
        assertEquals(4 * r, lines.count { it.startsWith("m ") })

        val file = fixtureFile()
        val current = if (file.isFile) file.readText().replace("\r\n", "\n") else null
        if (current != text) {
            file.parentFile.mkdirs()
            file.writeText(text)
            fail("the join fixture was ${if (current == null) "absent" else "stale"}; regenerated at ${file.path}. Stage it and re-run.")
        }
    }
}
