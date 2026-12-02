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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Hold -- source pins (campaign `memory/proposed/campaign_rite_of_the_single_hold.md`
 * section 6.2, invariants section 5). The `*SourceGrepTest` idiom ([ReservoirTrueSourceGrepTest]): the
 * native worker is unreachable from a JVM test, so `usb_iso_transport.cpp` is parsed as text and the
 * structural shape of the cure is asserted by literal signature, never by line number.
 *
 * The worker glue (the read, the watermark load, the window origin) is inline in
 * `TransportWorkerThread` and cannot be called from a native gtest; this file is the only witness that
 * the glue still has the cured order. The on-device gtests prove the reservoir contract the glue relies on.
 *
 * Pin inventory
 *
 * (a) In the worker, `ReadFromReservoir` is called BEFORE `g_integrity_arm_watermark` is loaded, and no
 *     watermark load precedes the read anywhere in the worker body (I2 / I3: the watermark is read after
 *     the cursor it is compared with was captured).
 * (b) The window origin is `chunk_start = norm_drained_before` and `chunk_end = chunk_start + actual_read`,
 *     in that order, after the watermark load (I1: one cursor, captured inside the read's hold).
 * (c) `g_integrity_drained_bytes` appears nowhere in `usb_iso_transport.cpp`, comments included (L1: the
 *     second cursor is deleted, and no stale comment names it).
 */
class SingleHoldSourceGrepTest {

    private val cppFile: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "app/src/main/cpp"), File(dir, "src/main/cpp"))) {
                val f = File(candidate, "usb_iso_transport.cpp")
                if (f.exists()) return@lazy f
            }
            dir = dir.parentFile
        }
        error("usb_iso_transport.cpp not found from ${System.getProperty("user.dir")}")
    }

    private val raw: String by lazy { cppFile.readText().replace("\r\n", "\n") }

    /** Comments stripped (block, whole-line and trailing), runs of whitespace collapsed to one space. */
    private val code: String by lazy {
        val noBlock = raw.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        noBlock.lineSequence()
            .joinToString("\n") { line ->
                val t = line.trimStart()
                if (t.startsWith("//")) "" else line.replace(Regex("""//[^\n]*"""), "")
            }
            .replace(Regex("""\s+"""), " ")
    }

    private fun window(source: String, startToken: String, endToken: String): String {
        val s = source.indexOf(startToken)
        assertTrue("start token not found: $startToken", s >= 0)
        val e = source.indexOf(endToken, s + startToken.length)
        assertTrue("end token not found after '$startToken': $endToken", e > s)
        return source.substring(s, e)
    }

    private fun assertInOrder(body: String, vararg needles: String) {
        var at = -1
        for (n in needles) {
            val i = body.indexOf(n, at + 1)
            assertTrue("missing or out of order: $n", i > at)
            at = i
        }
    }

    /**
     * TA1 (what tested): Parses `usb_iso_transport.cpp` with comments stripped. Slices the worker
     *   (`static void TransportWorkerThread() {` up to the `ApplyGainAcrossPendingNorm(packet_buffer,
     *   actual_read, norm_drained_before);` call). Asserts (a) the worker body contains no
     *   `g_integrity_arm_watermark.load(` before the `ReadFromReservoir(packet_buffer, chunk_bytes,
     *   &norm_drained_before)` call and exactly one in all, (b) in order: that read, then
     *   `long long wm = g_integrity_arm_watermark.load(`, then `long long chunk_start =
     *   norm_drained_before;`, then `long long chunk_end = chunk_start + actual_read;`, and (c) the whole
     *   raw file, comments included, never names `g_integrity_drained_bytes`.
     *
     * TA2 (user-observable): After a gapless track change the Sealed Witness keeps reading VERIFIED for
     *   the whole new track, instead of falsely reading MISMATCH (ALTERED under DVC) for a healthy,
     *   clean stream. The failure this pin guards is a worker that loads the watermark first, or
     *   positions its chunk by a second cursor, and so hashes the old track's tail into the new
     *   generation.
     *
     * TA3 (semantics): Preserves Rite of the Single Hold invariants I1 (one cursor), I2 (coherent
     *   coordinates) and I3 (no persistent misclassification) of the campaign document (section 5), and
     *   `queue_charter.md` section TR6(c) as amended by that rite. Disclosed limit: this is a source-order
     *   pin, not a behavioral test. The on-device gtests in `usb_iso_integrity_tests.cpp`
     *   (`SingleHoldContractTest`) prove the reservoir contract sequentially and cannot stage the
     *   interleave; under this shape the interleave is unreachable by construction.
     */
    @Test
    fun `pin - the worker reads the reservoir before the watermark and positions the chunk by the captured drain cursor`() {
        val worker = window(
            code,
            "static void TransportWorkerThread() {",
            "ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before);",
        )

        val readCall = "ReadFromReservoir(packet_buffer, chunk_bytes, &norm_drained_before)"
        val readAt = worker.indexOf(readCall)
        assertTrue("the worker's ReadFromReservoir call not found", readAt >= 0)
        assertFalse(
            "no watermark load may precede the worker's read",
            worker.substring(0, readAt).contains("g_integrity_arm_watermark.load("),
        )
        assertEquals(
            "the worker loads the watermark exactly once",
            1,
            Regex(Regex.escape("g_integrity_arm_watermark.load(")).findAll(worker).count(),
        )

        assertInOrder(
            worker,
            readCall,
            "long long wm = g_integrity_arm_watermark.load(",
            "long long chunk_start = norm_drained_before;",
            "long long chunk_end = chunk_start + actual_read;",
        )

        assertFalse(
            "g_integrity_drained_bytes was deleted (L1) and must appear nowhere, comments included",
            raw.contains("g_integrity_drained_bytes"),
        )
    }
}
