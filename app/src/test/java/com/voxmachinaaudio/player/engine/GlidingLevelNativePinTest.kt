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

package com.voxmachinaaudio.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Gliding Level, G1: source-text pins on the JNI-only body of `nativeWithdrawReservoir`, which no
 * native gtest hook reaches (it needs a JNIEnv). Section 7 "No seam": the harness proves the core and the
 * pointer forwarding; these pins hold the JNI wrapper's own order.
 */
class GlidingLevelNativePinTest {

    /** Production source with comment-only lines removed, so a pin matches code, never prose. */
    private fun productionSource(relativeUnderMain: String): String {
        val candidates = listOf(File("src/main/$relativeUnderMain"), File("app/src/main/$relativeUnderMain"))
        val file = candidates.firstOrNull { it.isFile } ?: error("$relativeUnderMain not found from ${File(".").absolutePath}")
        return file.readLines()
            .filter { val t = it.trim(); !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*") }
            .joinToString("\n")
    }

    private fun slice(src: String, from: String, to: String): String {
        val a = src.indexOf(from)
        assertTrue("anchor not found: $from", a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("anchor not found after '$from': $to", b > a)
        return src.substring(a, b)
    }

    /**
     * TA1: slices `Java_..._nativeWithdrawReservoir(` up to the next JNI entry and asserts, in order: the
     * `cutPairOut == nullptr || GetArrayLength(cutPairOut) < 2` refusal (which calls WithdrawOrFlush with a null
     * out buffer, so the flush runs), then the one real `WithdrawOrFlush(... out, capacity, ...)` call, then
     * `SetFloatArrayRegion` under `if (result > 0)`; and that `SetFloatArrayRegion` occurs exactly once.
     * TA2: a skip whose cut pair array is missing or short plays today's flush rather than a half-held fade,
     * and a refused or empty withdrawal never hands the session a cut pair for a withdrawal that did not happen
     * (the listener would hear the next track at a stale level from the cut).
     * TA3: Gliding Level G1 step 2 ("length checked before any change, written only on success") and section 7
     * "No seam" (the JNI body is pinned by source text; the gtest harness cannot construct a JNIEnv).
     * Fails if the length check moves after the withdrawal, the array is written unconditionally or on a
     * refusal, or a second write site appears.
     */
    @Test
    fun `pin - the withdrawal JNI body checks the cut pair array first and writes it only on success`() {
        val cpp = productionSource("cpp/usb_iso_transport.cpp")
        val body = slice(cpp, "UsbIsoJniBridge_nativeWithdrawReservoir(", "UsbIsoJniBridge_nativeSetPauseState(")
        val check = "cutPairOut == nullptr || env->GetArrayLength(cutPairOut) < 2"
        val refusal = "return WithdrawOrFlush(env, clazz, guardBytes, maxBytes, minBytes, nullptr, 0);"
        val call = "WithdrawOrFlush(env, clazz, guardBytes, maxBytes, minBytes, out, capacity,"
        val write = "if (result > 0) env->SetFloatArrayRegion(cutPairOut, 0, 2, cutPair);"
        var at = -1
        for (n in listOf(check, refusal, call, write)) {
            val i = body.indexOf(n, at + 1)
            assertTrue("missing or out of order: $n", i > at)
            at = i
        }
        assertEquals("one write site for the cut pair", 1, Regex("SetFloatArrayRegion").findAll(body).count())
    }
}
