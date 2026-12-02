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

import com.voxmachinaaudio.player.audio.SetInterfaceRefusal.Kind
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Second Asking: the one parser of the native `setinterface_failed_errno=N_attempts=M` refusal text.
 * Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md. Errno numbers in the expectations are the
 * Linux values written out here (Android is Linux), never read from the parser's own constants.
 */
class SetInterfaceRefusalTest {

    // TA1: parse() of the exact native text wrapped as NativeUsbByteSink wraps it ("Native transport open failed: setinterface_failed_errno=71_attempts=5"),
    //      and of the same text behind an exception-class prefix and with trailing text, returns (errno 71, attempts 5); the marker is found anywhere in the text.
    // TA2: when a DAC refuses the interface select, the Engine reads the real errno and attempt count out of the failure, so what it does next (retry, or tell the listener) rests on what the DAC said.
    // TA3: Rite of the Second Asking section 2 "One parser" (the string form `setinterface_failed_errno=N_attempts=M` is kept; found anywhere in the text).
    @Test
    fun `the native text is parsed from inside the wrapper text anywhere`() {
        val bare = "setinterface_failed_errno=71_attempts=5"
        assertEquals(SetInterfaceRefusal(71, 5), SetInterfaceRefusal.parse(bare))
        assertEquals(SetInterfaceRefusal(71, 5), SetInterfaceRefusal.parse("Native transport open failed: $bare"))
        assertEquals(SetInterfaceRefusal(71, 5), SetInterfaceRefusal.parse("IllegalStateException: Native transport open failed: $bare"))
        assertEquals(SetInterfaceRefusal(110, 2), SetInterfaceRefusal.parse("Native transport open failed: setinterface_failed_errno=110_attempts=2 (extra)"))
        assertEquals(SetInterfaceRefusal(4, 12), SetInterfaceRefusal.parse("x setinterface_failed_errno=4_attempts=12"))
    }

    // TA1: parse() returns null for null, empty, an unrelated open failure ("Native transport open failed: usb_claim"), the marker without digits, a missing attempts part,
    //      a non-numeric errno, a negative errno ("errno=-19"), and an errno too large for an Int.
    // TA2: an open failure that is NOT an interface-select refusal is never mistaken for one, so it is neither retried nor worded as "the Engine could not open the stream".
    // TA3: Rite of the Second Asking I2 / I6 (only a genuine refusal is classified; no heuristic reading of other text).
    @Test
    fun `absent malformed and negative inputs parse to null`() {
        val inputs = listOf<String?>(
            null,
            "",
            "Native transport open failed: usb_claim",
            "Native transport open failed: setinterface_failed_errno=",
            "setinterface_failed_errno=_attempts=3",
            "setinterface_failed_errno=71",
            "setinterface_failed_errno=71_attempts=",
            "setinterface_failed_errno=abc_attempts=3",
            "setinterface_failed_errno=71_attempts=x",
            "setinterface_failed_errno=-19_attempts=1",
            "setinterface_failed_errno=71_attempts=-1",
            "setinterface_failed_errno=99999999999_attempts=1",
            "SETINTERFACE_FAILED_ERRNO=71_ATTEMPTS=5",
        )
        for (text in inputs) assertNull("'$text'", SetInterfaceRefusal.parse(text))
    }

    // TA1: kind is DEVICE_GONE for errno 19, 2, 108; TRANSIENT for 71, 4, 32, 5, 16, 28 (ENOSPC), 12 (ENOMEM); TIMEOUT for 110; OTHER for 22 (EINVAL), 25 (ENOTTY), 84 (EILSEQ), 0 and 9999; each parsed from native-shaped text.
    // TA2: a DAC that has left reads as "connection lost"; a DAC that merely refused reads as "the Engine could not open the stream"; a stall or a bandwidth refusal is retried; a timeout is not hammered.
    // TA3: Rite of the Second Asking I2 (device-gone never retried), I5' (the retried set), I6 (E01 only for a device-gone errno), Amendment A1 (ENOSPC and ENOMEM join the transient set); same sets as set_interface_retry.h.
    @Test
    fun `every errno falls in exactly the ruled kind`() {
        val expected = mapOf(
            Kind.DEVICE_GONE to listOf(19, 2, 108),
            Kind.TRANSIENT to listOf(71, 4, 32, 5, 16, 28, 12),
            Kind.TIMEOUT to listOf(110),
            Kind.OTHER to listOf(22, 25, 84, 0, 9999, 1, 13),
        )
        for ((kind, errnos) in expected) {
            for (errno in errnos) {
                val parsed = SetInterfaceRefusal.parse("Native transport open failed: setinterface_failed_errno=${errno}_attempts=1")
                assertNotNull("errno $errno", parsed)
                assertEquals("errno $errno", kind, parsed!!.kind)
            }
        }
        // the four kinds are all exercised and the lists do not overlap
        assertEquals(4, expected.size)
        assertEquals(expected.values.sumOf { it.size }, expected.values.flatten().toSet().size)
    }

    // TA1: reads usb_iso_transport.cpp as text, extracts the two string literals the native open composes into g_last_error (`"<prefix>" + to_string(errno) + "<infix>" + to_string(attempts)`),
    //      asserts the first literal equals SetInterfaceRefusal.NATIVE_PREFIX and the infix is "_attempts=", and asserts parse() of the string composed FROM THOSE NATIVE LITERALS yields (7, 3).
    // TA2: the Engine and its native transport cannot silently drift apart: a DAC refusal is always read back as a refusal, never as an unknown failure that reads "Connection to DAC lost".
    // TA3: Rite of the Second Asking section 2 "a test pins it to the native string format" (source-grep pin, as the Shaped Bit's TRANSPORT_PACKET_BELOW_FRAME_MARKER pin); I6.
    @Test
    fun `NATIVE_PREFIX and the parser are pinned to the literals in the native source`() {
        val cpp = ShapedBitSources.native("usb_iso_transport.cpp")
        val m = Regex("""g_last_error\s*=\s*"([^"]*)"\s*\+\s*std::to_string\([^;]*?\)\s*\+\s*"([^"]*)"\s*\+\s*std::to_string\(""")
            .find(cpp)
        assertNotNull("the native open composes setinterface_failed_errno... into g_last_error", m)
        val prefix = m!!.groupValues[1]
        val infix = m.groupValues[2]
        assertEquals("the native prefix literal", "setinterface_failed_errno=", prefix)
        assertEquals(prefix, SetInterfaceRefusal.NATIVE_PREFIX)
        assertEquals("_attempts=", infix)
        assertEquals(SetInterfaceRefusal(7, 3), SetInterfaceRefusal.parse("${prefix}7${infix}3"))
        assertFalse("no suffix, no timeout", SetInterfaceRefusal.parse("${prefix}7${infix}3")!!.timeoutSeen)
        // the optional timeout suffix: its literal is read from the native source and, appended, the parser reads timeoutSeen
        val suffix = Regex(""""(_timeout=1)"""").find(cpp)
        assertNotNull("the native open appends the \"_timeout=1\" literal", suffix)
        val timeoutLiteral = suffix!!.groupValues[1]
        assertEquals("_timeout=1", timeoutLiteral)
        val withSuffix = SetInterfaceRefusal.parse("${prefix}7${infix}3$timeoutLiteral")!!
        assertTrue("the suffix the native source writes is the one the parser reads", withSuffix.timeoutSeen)
        assertEquals(7, withSuffix.errno)
        assertEquals(3, withSuffix.attempts)
        assertTrue("exactly one composition site", Regex("""g_last_error\s*=\s*"setinterface_failed_errno=""").findAll(cpp).count() == 1)
    }

    // TA1: reads usb_iso_transport.cpp as text and asserts there is exactly one `RunSetInterfaceWithRetry(` call and that its fourth argument, after the sleep lambda, is the identifier `bounce_timed_out`
    //      (so a deletion of the argument, which the header's default of false would compile silently, fails here); and that `bounce_timed_out` is declared in that source before the call.
    // TA2: a DAC whose alt-0 bounce already timed out is not made to wait through a second timeout in the select loop; the bound of two control timeouts per walk cannot be lost by an edit nothing else would notice.
    // TA3: Rite of the Second Asking Amendment A3 (the bounce's timeout seeds the retry's timeout_seen); section 12 Proof; source-grep pin in the style of the NATIVE_PREFIX pin above.
    @Test
    fun `the native retry call is handed the bounce timeout as its fourth argument`() {
        val cpp = ShapedBitSources.native("usb_iso_transport.cpp")
        val calls = Regex("""RunSetInterfaceWithRetry\(""").findAll(cpp).toList()
        assertEquals("exactly one call site", 1, calls.size)
        val call = Regex("""RunSetInterfaceWithRetry\(.*?\[\]\(int \w+\)\s*\{[^}]*\}\s*,\s*bounce_timed_out\s*\)""", RegexOption.DOT_MATCHES_ALL).find(cpp)
        assertNotNull("the call passes bounce_timed_out as the fourth argument", call)
        val declaration = Regex("""\bbool\s+bounce_timed_out\b""").find(cpp)
        assertNotNull("bounce_timed_out is declared", declaration)
        assertTrue("declared before the call", declaration!!.range.first < calls[0].range.first)
    }

    // TA1: parse() of "...errno=32_attempts=5_timeout=1" (alone, in the wrapper text, and with trailing text) has timeoutSeen true and errno 32, attempts 5; the same without the suffix has timeoutSeen false;
    //      malformed or non-1 suffixes ("_timeout=0", "_timeout=", "_timeout=2", "_timeout", "timeout=1", "_TIMEOUT=1") have timeoutSeen false and still parse errno and attempts.
    // TA2: a DAC whose select timed out in any attempt is known to have timed out, so the Engine does not stack a second asking on a slow endpoint; a plain stall does not wrongly look like a timeout.
    // TA3: Rite of the Second Asking cure wave G1 (suffix `_timeout=1` only on the exact value); section 2 (Tier B never re-walks after a walk that saw ETIMEDOUT).
    @Test
    fun `the timeout suffix sets timeoutSeen only on the exact value`() {
        val base = "setinterface_failed_errno=32_attempts=5"
        val on = SetInterfaceRefusal.parse("Native transport open failed: ${base}_timeout=1")!!
        assertTrue(on.timeoutSeen)
        assertEquals(32, on.errno)
        assertEquals(5, on.attempts)
        assertTrue(SetInterfaceRefusal.parse("${base}_timeout=1")!!.timeoutSeen)
        assertTrue(SetInterfaceRefusal.parse("${base}_timeout=1 and then more text")!!.timeoutSeen)
        assertFalse(SetInterfaceRefusal.parse(base)!!.timeoutSeen)
        for (bad in listOf("_timeout=0", "_timeout=", "_timeout=2", "_timeout", "timeout=1", "_TIMEOUT=1")) {
            val parsed = SetInterfaceRefusal.parse("$base$bad")
            assertNotNull("'$bad' does not stop the refusal parsing", parsed)
            assertFalse("'$bad'", parsed!!.timeoutSeen)
            assertEquals("'$bad'", 32, parsed.errno)
            assertEquals("'$bad'", 5, parsed.attempts)
        }
    }
}
