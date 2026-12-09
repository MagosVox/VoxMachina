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
 * Rite of the True Reservoir -- source pins (campaign doc, Proof item 2).
 *
 * `usb_iso_transport.cpp` is native and unreachable from a JVM unit test any other way; production
 * source is parsed as text and structural invariants are asserted by literal signature, never by line
 * number (the `*SourceGrepTest` idiom: [DiscernedCadenceSourceGrepTest], [ReachingLedgerSizingOrderSourceGrepTest]).
 * Comments are stripped before every assertion so prose can neither satisfy nor confuse a pin.
 *
 * Pin inventory
 *
 * (a) `nativeOpenIsoOutput`'s whole ordered parameter list is equal on both sides: same count, same
 *     order, camelCase -> snake_case names, `Int` -> `jint` and `Boolean` -> `jboolean` types
 *     (`JNIEnv*` and `jclass` skipped); `reservoirCapacityOverrideBytes` directly follows `maxInflightMs`
 *     (I6). The pure `nativeReservoirCapacityFor` call is held the same way.
 * (b) The open site calls `ReservoirCapacityFor` with the override, is the only sizer, and the 50 MB
 *     literal lives once, as `kMaxReservoirBytes`.
 * (c) The in-flight clamp is at the assignment, with no `SYNC_TYPE_ADAPTIVE` guard; `kMaxInflightMs`
 *     is hoisted above its first reader.
 * (d) Each of the four `SessionFactory` sink blocks assigns the override; `NativeUsbByteSink.open` passes it.
 * (e) The four assembly sites call the one `NativeUsbByteSink.reservoirCapacityFor` companion function and
 *     pass its result into `diagnosticSummary`; that function loads the library and calls
 *     `nativeReservoirCapacityFor`.
 * (g) The struck surface appears nowhere in `app/src/main` (the one absence pin).
 * (h) The Kotlin and native in-flight constants are equal (100); the 50 MB bound is the same in native
 *     `kMaxReservoirBytes` and `PlaybackStateStore.MAX_RESERVOIR_SIZE_MB`, which is a multiple of 5 (the
 *     slider's 5 MB step) and is read directly by the Annex slider.
 * (i) The bytes-per-ms ceil identity `(rate x frame bytes + 999) / 1000` exists in Kotlin
 *     `TransportBudget` and in native `ReservoirBytesPerMs`.
 * (j) The native open's reservoir block has no retry: exactly one `InitReservoir(` in the open.
 * (k) `ReservoirCapacityFor`, `ReservoirBytesPerMs` and the `nativeReservoirCapacityFor` export read no `g_` global.
 *
 * The former pin (f), the dispatcher's seven unchanged passes, was cut at Veritas close (unchanged code).
 * `feedbackDiscoveryPermitted` staying last is owned by `DiscernedCadenceSourceGrepTest` pin h.
 */
class ReservoirTrueSourceGrepTest {

    // ---- Source readers -------------------------------------------------

    private val mainRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "app/src/main"), File(dir, "src/main"))) {
                if (File(candidate, "cpp/usb_iso_transport.cpp").exists()) return@lazy candidate
            }
            dir = dir.parentFile
        }
        error("app/src/main not found from ${System.getProperty("user.dir")}")
    }

    private fun readRaw(rel: String): String =
        File(mainRoot, rel).readText().replace("\r\n", "\n")

    private fun readStripped(rel: String): String = stripComments(readRaw(rel))

    private fun kt(rel: String): String = readStripped("java/com/voxmachinaaudio/player/$rel")

    private val cpp: String by lazy { readStripped("cpp/usb_iso_transport.cpp") }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripComments(text: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(text) { if (it.value.startsWith("/")) "" else it.value }

    private fun window(source: String, startToken: String, endToken: String, label: String): String {
        val s = source.indexOf(startToken)
        assertTrue("$label: start token not found: $startToken", s >= 0)
        val e = source.indexOf(endToken, s + startToken.length)
        assertTrue("$label: end token not found after start: $endToken", e > s)
        return source.substring(s, e)
    }

    private fun camelToSnake(name: String): String =
        name.replace(Regex("([A-Z])")) { "_" + it.value.lowercase() }

    private fun norm(name: String): String = name.replace("_", "").lowercase()

    /** The Kotlin `external fun [name](...)` parameters as (name, type) pairs. */
    private fun kotlinParams(name: String): List<Pair<String, String>> {
        val w = window(kt("audio/UsbIsoJniBridge.kt"), "external fun $name(", "): ", "UsbIsoJniBridge.kt")
        return w.substringAfter("(").split(",").map { it.trim() }.filter { it.isNotEmpty() }.map {
            it.substringBefore(":").trim() to it.substringAfter(":").trim()
        }
    }

    /** The native JNIEXPORT parameters as (name, type) pairs, `JNIEnv*` and `jclass` skipped. */
    private fun nativeParams(name: String): List<Pair<String, String>> {
        val w = window(cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_$name(", ") {", "usb_iso_transport.cpp")
        return w.substringAfter("(").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .filterNot { it.startsWith("JNIEnv") || it.startsWith("jclass") }
            .map { p ->
                val parts = p.split(Regex("\\s+"))
                parts.last() to parts.dropLast(1).joinToString(" ")
            }
    }

    private fun jniType(kotlinType: String): String = when (kotlinType) {
        "Int" -> "jint"
        "Boolean" -> "jboolean"
        "Long" -> "jlong"
        "Float" -> "jfloat"
        else -> error("unmapped Kotlin JNI type $kotlinType")
    }

    /** Product of the integer tokens of a `a * b * c` constant expression (digits only, so `L`, `_`, casts and parentheses drop out). */
    private fun product(expr: String): Long =
        expr.split("*").map { tok -> tok.filter { it.isDigit() }.toLong() }.reduce { a, b -> a * b }

    private fun constantExpr(source: String, declRegex: String): String {
        val m = Regex(declRegex).find(source)
        assertTrue("declaration not found: $declRegex", m != null)
        return m!!.groupValues[1]
    }

    // ---- (a) the whole parameter order ---------------------------------

    // TA1 (what tested): the Kotlin `external fun nativeOpenIsoOutput` and the native JNIEXPORT
    //   `..._nativeOpenIsoOutput` carry the SAME ordered parameter list: 34 parameters on each side (hand
    //   count: the 27 of the Discerned Cadence, reservoirCapacityOverrideBytes, and the six of the capture stream); position by position the
    //   native name equals the Kotlin name under camelCase -> snake_case and the native type is the JNI type
    //   of the Kotlin type; `reservoirCapacityOverrideBytes` stands directly after `maxInflightMs`.
    // TA2 (user-observable): a positional slip here is silent -- no link error, every later argument shifts
    //   (a wrong cap could be read as the discovery flag); the Reservoir Depth the listener set reaches the
    //   ring, not some other field.
    // TA3: Rite of the True Reservoir I6 (the open's parameter lists are identical in order on both sides);
    //   Logis P2-4, Juris P1-1, architect P1-A(b); the Discerned Cadence pin h (feedbackDiscoveryPermitted last)
    //   stays true beside it (pin h there owns `feedbackDiscoveryPermitted` staying last; the assertion of it
    //   was dropped from this test at Veritas close, the count, name, type and adjacency checks stand).
    // Fails if: a parameter is added, removed, renamed or reordered on one side only.
    @Test
    fun `the open's whole parameter list is identical in order on both sides`() {
        val k = kotlinParams("nativeOpenIsoOutput")
        val n = nativeParams("nativeOpenIsoOutput")
        assertEquals("Kotlin parameter count", 34, k.size)
        assertEquals("native parameter count", 34, n.size)
        for (i in k.indices) {
            assertEquals("position $i name", camelToSnake(k[i].first), n[i].first)
            assertEquals("position $i type of ${k[i].first}", jniType(k[i].second), n[i].second)
        }
        val names = k.map { it.first }
        assertEquals("override directly after maxInflightMs", names.indexOf("maxInflightMs") + 1, names.indexOf("reservoirCapacityOverrideBytes"))
        // The positive control: the helper really reads a mismatch.
        assertFalse(camelToSnake("reservoirCapacityOverrideBytes") == "reservoirCapacityOverrideBytes")
        assertEquals("reservoir_capacity_override_bytes", camelToSnake("reservoirCapacityOverrideBytes"))
    }

    // TA1 (what tested): the pure sizing call `nativeReservoirCapacityFor(sampleRateHz, bytesPerFrame, overrideBytes): Int`
    //   is declared in Kotlin and exported natively with the same three parameters in the same order (names
    //   equal ignoring case and underscores) and an Int / jint return; its native body calls ReservoirCapacityFor.
    // TA2 (user-observable): the diagnostics readout asks native for the figure the open will hold, with the
    //   arguments in the order native reads them, so the readout and the ring cannot differ.
    // TA3: Rite of the True Reservoir D1/I3 (Juris cure (a): the readout is computed by the function that sizes the ring).
    // Fails if: the three parameters are reordered or retyped on one side, or the body stops calling ReservoirCapacityFor.
    @Test
    fun `the pure sizing call is declared the same on both sides and calls the sizer`() {
        val k = kotlinParams("nativeReservoirCapacityFor")
        val n = nativeParams("nativeReservoirCapacityFor")
        assertEquals(listOf("sampleRateHz", "bytesPerFrame", "overrideBytes"), k.map { it.first })
        assertEquals(3, n.size)
        for (i in k.indices) {
            assertEquals("position $i name", norm(k[i].first), norm(n[i].first))
            assertEquals("position $i type", jniType(k[i].second), n[i].second)
        }
        val bridge = kt("audio/UsbIsoJniBridge.kt")
        assertTrue("Int return", Regex("""external fun nativeReservoirCapacityFor\([^)]*\)\s*:\s*Int""").containsMatchIn(bridge))
        val body = cpp.substring(cpp.indexOf("Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor("))
            .substringBefore("\nJNIEXPORT")
        assertTrue("jint return", cpp.contains("JNIEXPORT jint JNICALL\nJava_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor("))
        assertTrue("the body calls ReservoirCapacityFor(", body.contains("ReservoirCapacityFor("))
    }

    // ---- (b) the open site sizes by the one function --------------------

    // TA1 (what tested): in usb_iso_transport.cpp (comments stripped) `ReservoirCapacityFor` is defined once
    //   (`static int ReservoirCapacityFor(`); nativeOpenIsoOutput's own body calls it with
    //   `reservoir_capacity_override_bytes` as an argument, before the first `InitReservoir(` of that body;
    //   the literal `50 * 1024 * 1024` appears once in the file, as the `kMaxReservoirBytes` declaration.
    // TA2 (user-observable): the ring the slider asks for is sized by the same function the readout reads;
    //   no second site can allocate a different ring or exceed 50 MB.
    // TA3: Rite of the True Reservoir I1/I2 (one sizing site; sized once at open; never resized).
    // Fails if: the open sizes by inline arithmetic, ignores the override, or a second 50 MB literal appears.
    @Test
    fun `the open site sizes the ring by ReservoirCapacityFor with the override and nowhere else`() {
        assertEquals("one definition", 1, Regex("""static int ReservoirCapacityFor\(""").findAll(cpp).count())
        val open = cpp.substring(cpp.indexOf("Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput("))
            .substringBefore("\nJNIEXPORT")
        val call = Regex("""ReservoirCapacityFor\([^;]*?reservoir_capacity_override_bytes[^;]*?\)\s*;""").find(open)
        assertTrue("the open calls ReservoirCapacityFor with the override", call != null)
        val initIdx = open.indexOf("InitReservoir(")
        assertTrue("InitReservoir( present in the open", initIdx >= 0)
        assertTrue("the sizing precedes the first InitReservoir(", call!!.range.first < initIdx)
        assertEquals("the 50 MB literal lives once", 1, Regex("""50\s*\*\s*1024\s*\*\s*1024""").findAll(cpp).count())
        assertEquals("kMaxReservoirBytes declared once", 1, Regex("""constexpr int kMaxReservoirBytes\s*=""").findAll(cpp).count())
    }

    // ---- (c) the in-flight clamp at the assignment ------------------------

    // TA1 (what tested): in usb_iso_transport.cpp (comments stripped) neither `SYNC_TYPE_ADAPTIVE` nor
    //   `kAdaptiveInflightMs` remains; `g_max_inflight_ms` is assigned from `max_inflight_ms` and `kMaxInflightMs`
    //   in one statement (the clamp, at the assignment); `kMaxInflightMs` is declared before the static
    //   `g_max_inflight_ms` initializer that reads it.
    // TA2 (user-observable): a synchronous DAC's in-flight cap is the same 100 ms as every other sync type's,
    //   whatever the budget sends.
    // TA3: Rite of the True Reservoir D2/I4 and Logis P2-2/P2-3 (hoist kMaxInflightMs; the ADAPTIVE-only clamp is struck).
    // Fails if: an ADAPTIVE-only guard returns around the clamp, the clamp moves off the assignment, or the hoist is undone.
    @Test
    fun `the in-flight clamp stands at the assignment with no sync-type guard`() {
        assertFalse("SYNC_TYPE_ADAPTIVE struck", cpp.contains("SYNC_TYPE_ADAPTIVE"))
        assertFalse("kAdaptiveInflightMs struck", cpp.contains("kAdaptiveInflightMs"))
        assertTrue(
            "g_max_inflight_ms assigned from the budget value and kMaxInflightMs in one statement",
            Regex("""g_max_inflight_ms\s*=[^;]*\bmax_inflight_ms\b[^;]*\bkMaxInflightMs\b[^;]*;""").containsMatchIn(cpp),
        )
        val declIdx = cpp.indexOf("constexpr int kMaxInflightMs")
        val initIdx = cpp.indexOf("static int g_max_inflight_ms")
        assertTrue("kMaxInflightMs declared", declIdx >= 0)
        assertTrue("g_max_inflight_ms declared", initIdx >= 0)
        assertTrue("kMaxInflightMs hoisted above the g_max_inflight_ms initializer", declIdx < initIdx)
        assertTrue("the initializer reads kMaxInflightMs", Regex("""static int g_max_inflight_ms\s*=\s*kMaxInflightMs""").containsMatchIn(cpp))
    }

    // ---- (d) the sink carries the override --------------------------------

    private fun braceBlock(text: String, openIdx: Int): String {
        var depth = 0
        for (i in openIdx until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}' && --depth == 0) return text.substring(openIdx, i + 1)
        }
        error("unbalanced braces")
    }

    // TA1 (what tested): SessionFactory.kt (comments stripped) has exactly four `NativeUsbByteSink().apply {`
    //   blocks; each assigns `reservoirCapacityOverrideBytes` from the factory parameter, mapping a null to 0
    //   (`?: 0`); the PacedStreamingSession constructor no longer takes the override (the file never names it);
    //   `NativeUsbByteSink.kt` declares the `var reservoirCapacityOverrideBytes: Int` property and its `open`
    //   passes it, directly after `maxInflightMs = maxInflightMs`, to nativeOpenIsoOutput.
    // TA2 (user-observable): the Reservoir Depth the listener set reaches the native open on every one of
    //   the four session builds (float, integer, DoP, native-DSD); none silently opens at the default.
    // TA3: Rite of the True Reservoir I1 (the override moves to the sink, sized once at open); campaign doc
    //   "The sink" (SessionFactory :584, :913, :1065, :1347).
    // Fails if: any of the four blocks forgets the assignment, the session constructor regains the override,
    //   or the open stops passing it.
    @Test
    fun `each of the four sink blocks assigns the override and the open passes it`() {
        val factory = kt("engine/session/SessionFactory.kt")
        val marker = "NativeUsbByteSink().apply {"
        val starts = Regex(Regex.escape(marker)).findAll(factory).map { it.range.last }.toList()
        assertEquals("four sink blocks", 4, starts.size)
        for ((i, s) in starts.withIndex()) {
            val block = braceBlock(factory, s)
            assertTrue(
                "sink block ${i + 1} assigns the override",
                Regex("""reservoirCapacityOverrideBytes\s*=\s*reservoirCapacityOverrideBytes\s*\?:\s*0""").containsMatchIn(block),
            )
        }
        assertFalse(
            "the session no longer takes the override",
            kt("engine/session/PacedStreamingSession.kt").contains("reservoirCapacityOverrideBytes"),
        )

        val sink = kt("audio/NativeUsbByteSink.kt")
        assertTrue("the sink declares the property", Regex("""var reservoirCapacityOverrideBytes\s*:\s*Int""").containsMatchIn(sink))
        val call = window(sink, "UsbIsoJniBridge.nativeOpenIsoOutput(", "feedbackDiscoveryPermitted", "NativeUsbByteSink.kt")
        assertTrue(
            "open passes the override directly after maxInflightMs",
            Regex("""maxInflightMs\s*=\s*maxInflightMs,\s*reservoirCapacityOverrideBytes\s*=\s*reservoirCapacityOverrideBytes,""").containsMatchIn(call),
        )
    }

    // ---- (e) the four assembly sites -------------------------------------

    // TA1 (what tested): SessionFactory.kt (comments stripped) calls the companion function
    //   `NativeUsbByteSink.reservoirCapacityFor(` exactly four times (the four assembly sites), each with the
    //   session's `reservoirCapacityOverrideBytes` among its arguments and each result reaching a
    //   `diagnosticSummary(` call within the same assembly; SessionFactory no longer names
    //   `nativeReservoirCapacityFor` or `ensureLoaded`; the companion function in NativeUsbByteSink.kt calls
    //   `UsbIsoJniBridge.ensureLoaded()` and then `UsbIsoJniBridge.nativeReservoirCapacityFor(` (in that
    //   order); no empty-argument `diagnosticSummary()` call survives anywhere in app/src/main.
    // TA2 (user-observable): the diagnostics export's budget line names the ring the stream really holds, on every
    //   DAC and at every Reservoir Depth setting; the library is loaded before the sizing call, so the readout
    //   never fails on a first session.
    // TA3: Rite of the True Reservoir D1/I3 (the four assembly sites; Juris P1-5 / Logis P1-2); re-anchored at
    //   Veritas close on the single companion function that replaced four copies of ensureLoaded + the raw JNI call.
    // Fails if: an assembly site stamps a summary without native's figure, computes it without the override,
    //   bypasses the companion function, or the companion stops loading the library first.
    @Test
    fun `the four assembly sites pass native's capacity into the readout through the one sink function`() {
        val factory = kt("engine/session/SessionFactory.kt")
        val calls = Regex("""NativeUsbByteSink\.reservoirCapacityFor\(([^)]*)\)""").findAll(factory).toList()
        assertEquals("four assembly sites", 4, calls.size)
        for ((i, c) in calls.withIndex()) {
            assertTrue("site ${i + 1} passes the session's override", c.groupValues[1].contains("reservoirCapacityOverrideBytes"))
            val after = factory.substring(c.range.last, minOf(factory.length, c.range.last + 700))
            assertTrue("site ${i + 1} feeds diagnosticSummary(", Regex("""diagnosticSummary\(\s*\w""").containsMatchIn(after))
        }
        assertFalse("SessionFactory does not call the raw JNI sizer", factory.contains("nativeReservoirCapacityFor"))
        assertFalse("SessionFactory does not load the library itself", factory.contains("ensureLoaded"))

        val sink = kt("audio/NativeUsbByteSink.kt")
        val fn = window(sink, "fun reservoirCapacityFor(", "\n        }", "NativeUsbByteSink.reservoirCapacityFor")
        val load = fn.indexOf("UsbIsoJniBridge.ensureLoaded()")
        val ask = fn.indexOf("UsbIsoJniBridge.nativeReservoirCapacityFor(")
        assertTrue("the companion loads the library", load >= 0)
        assertTrue("the companion calls the native sizer", ask >= 0)
        assertTrue("it loads before it asks", load < ask)

        val offenders = mainFiles().filter { (_, t) -> Regex("""diagnosticSummary\(\s*\)""").containsMatchIn(t) }.map { it.first }
        assertEquals("no empty-argument diagnosticSummary() call", emptyList<String>(), offenders)
    }

    // ---- (g) the struck surface ---------------------------------------------

    private fun mainFiles(): List<Pair<String, String>> =
        mainRoot.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "cpp", "h", "hpp", "c", "cc") }
            .map { it.relativeTo(mainRoot).path.replace('\\', '/') to stripComments(it.readText().replace("\r\n", "\n")) }
            .toList()

    // TA1 (what tested): in the comment-stripped code of every .kt, .cpp and .h file under app/src/main (the
    //   gtest file included) none of `nativeReconfigureReservoir`, `ReconfigureReservoir` (which also covers
    //   `TestHarness_CallNativeReconfigureReservoir`), `reconfigureReservoir(`, `usesReservoir`,
    //   `ADAPTIVE_MAX_INFLIGHT_MS`, `INLINE_MAX_INFLIGHT_MS`, `ADAPTIVE_RESERVOIR_TARGET_MS` or
    //   `ADAPTIVE_RESERVOIR_CAPACITY_MS` appears. POSITIVE CONTROL: the scanner sees a planted occurrence.
    // TA2: none directly (structural); no resize path, sync-type fork or Kotlin model of the ring survives to drift.
    // TA3: Rite of the True Reservoir "Struck (shed, don't warehouse)"; D1 and D2 strikes; supersedes Join Coda
    //   contract 11.15 item 1 (see JoinCodaSourceGrepTest).
    // Fails if: any struck name returns.
    @Test
    fun `the struck surface appears nowhere in app-src-main`() {
        val struck = listOf(
            "nativeReconfigureReservoir", "ReconfigureReservoir", "reconfigureReservoir(", "usesReservoir",
            "ADAPTIVE_MAX_INFLIGHT_MS", "INLINE_MAX_INFLIGHT_MS", "ADAPTIVE_RESERVOIR_TARGET_MS", "ADAPTIVE_RESERVOIR_CAPACITY_MS",
        )
        assertTrue("positive control", stripComments("x.reconfigureReservoir(1)\n").contains("reconfigureReservoir("))
        val files = mainFiles()
        assertTrue("the scan sees the transport", files.any { it.first == "cpp/usb_iso_transport.cpp" })
        assertTrue("the scan sees the gtest file", files.any { it.first == "cpp/test/usb_iso_integrity_tests.cpp" })
        val hits = files.flatMap { (name, t) -> struck.filter { t.contains(it) }.map { "$name: $it" } }
        assertEquals("struck names found", emptyList<String>(), hits)
    }

    // ---- (h) the constants agree ---------------------------------------------

    // TA1 (what tested): Kotlin `TransportBudget.MAX_INFLIGHT_MS` equals native `kMaxInflightMs`, and both are 100
    //   (hand literal). Native `kMaxReservoirBytes` equals `PlaybackStateStore.MAX_RESERVOIR_SIZE_MB` x 1,048,576,
    //   both 52,428,800 (hand: 50 x 1024 x 1024); `MAX_RESERVOIR_SIZE_MB % 5 == 0` (the slider's 5 MB step
    //   divides its range; replaces the struck runtime `require(MAX_MB % 5 == 0)`); the Annex slider reads
    //   `PlaybackStateStore.MAX_RESERVOIR_SIZE_MB` directly for range and steps, with no private `MAX_MB`, no
    //   `100f` bound, and no `MAX_RESERVOIR_BYTES` left anywhere in app/src/main.
    // TA2 (user-observable): the slider's top stop, the persisted value and the native ring cap are the same
    //   50 MB; a stored 100 cannot reach native, and the cap the listener sees is the cap the ring obeys.
    // TA3: Rite of the True Reservoir I4 (one in-flight cap, one Kotlin and one native constant that a pin keeps
    //   equal) and I5 (the slider, the store and native share one bound; architect P2-2, Juris P1-3); the
    //   TransportBudget.MAX_RESERVOIR_BYTES / MAX_MB legs dropped at Veritas close (those holders are struck).
    // Fails if: any of the holders drifts from the others, or a struck holder returns.
    @Test
    fun `the in-flight cap and the 50 MB bound are the same on every side`() {
        val budget = kt("audio/TransportBudget.kt")
        val kotlinInflight = constantExpr(budget, """const val MAX_INFLIGHT_MS\s*=\s*([^\n]+)""").trim().toInt()
        val nativeInflight = constantExpr(cpp, """constexpr int kMaxInflightMs\s*=\s*([^;]+);""").trim().toInt()
        assertEquals(100, kotlinInflight)
        assertEquals(kotlinInflight, nativeInflight)

        val nativeReservoir = product(constantExpr(cpp, """constexpr int kMaxReservoirBytes\s*=\s*([^;]+);"""))
        val storeMb = constantExpr(kt("persistence/PlaybackStateStore.kt"), """const val MAX_RESERVOIR_SIZE_MB\s*=\s*([^\n]+)""").filter { it.isDigit() }.toLong()
        assertEquals(52_428_800L, nativeReservoir)
        assertEquals(nativeReservoir, storeMb * 1024 * 1024)
        assertEquals("the slider's 5 MB step divides the 50 MB range", 0L, storeMb % 5)

        val screen = kt("ui/screens/ArtificersAnnexScreen.kt")
        assertTrue("slider range reads the store's bound", screen.contains("0f..PlaybackStateStore.MAX_RESERVOIR_SIZE_MB.toFloat()"))
        assertTrue("slider steps follow the store's bound", screen.contains("steps = PlaybackStateStore.MAX_RESERVOIR_SIZE_MB / 5 - 1"))
        assertFalse("no 100f bound", screen.contains("100f"))
        assertFalse("no private MAX_MB", Regex("""\bMAX_MB\b""").containsMatchIn(screen))
        val struckHolders = mainFiles().filter { (_, t) -> t.contains("MAX_RESERVOIR_BYTES") }.map { it.first }
        assertEquals("TransportBudget.MAX_RESERVOIR_BYTES is struck", emptyList<String>(), struckHolders)
    }

    // TA1 (what tested): the ceil identity of bytes per millisecond is written the same on both sides: Kotlin
    //   `TransportBudget.kt` (comments stripped) holds exactly one `+ 999) / 1000`; native `usb_iso_transport.cpp`
    //   holds exactly one, inside `static int ReservoirBytesPerMs(`, which is called at least twice besides its
    //   definition (the open and the pure sizer). Hand figure of the identity: (44,100 x 4 + 999) / 1000 =
    //   177,399 / 1000 = 177 (ceil of 176.4); asserted as a positive control.
    // TA2 (user-observable): the export's milliseconds are computed the way the held ring was sized, so the
    //   readout cannot read a few hundred ms off at 44.1 kHz (a floor would print ~60340 for 60000).
    // TA3: Rite of the True Reservoir D1/I3 and Juris P1-1 (the ceil identity pinned on both sides); the
    //   44.1/16 readout case in TransportBudgetTest is the behavioural twin.
    // Fails if: either side's rounding changes, or a second native site re-derives bytes per ms by hand.
    @Test
    fun `the bytes-per-ms ceil identity is written the same in Kotlin and native`() {
        val ceil = Regex("""\+\s*999\)\s*/\s*1000""")
        assertEquals("Kotlin TransportBudget holds the ceil once", 1, ceil.findAll(kt("audio/TransportBudget.kt")).count())
        val helper = window(cpp, "static int ReservoirBytesPerMs(", "\n}", "ReservoirBytesPerMs")
        assertTrue("native helper holds + 999) / 1000", ceil.containsMatchIn(helper))
        assertEquals("the helper is the only native ceil of bytes per ms", 1, ceil.findAll(cpp).count())
        val callSites = Regex("""ReservoirBytesPerMs\(""").findAll(cpp).count() - 1
        assertTrue("the open and the pure sizer call it ($callSites)", callSites >= 2)
        assertEquals(177L, (44_100L * 4 + 999) / 1000)
    }

    // TA1 (what tested): the body of the native open (`..._nativeOpenIsoOutput`, comments stripped) holds exactly
    //   one `InitReservoir(` call and exactly one `ReservoirCapacityFor(` call (so no second sizing at a default),
    //   and the `bad_alloc` catch after the InitReservoir fails the open (`return JNI_FALSE` follows it).
    // TA2 (user-observable): an allocation failure fails the open, so the readout (stamped from the override)
    //   can never name a ring native does not hold (no silent fall-back to a smaller default ring).
    // TA3: Rite of the True Reservoir "OOM with an override: no retry" (amended at Veritas close; Reductor F1 P1,
    //   Juris I2/I3 cure (b)); I2 (an allocation failure fails the open at the seam).
    // Fails if: a retry at the default (a second InitReservoir( or ReservoirCapacityFor( in the open) returns.
    @Test
    fun `the open's reservoir block has no retry`() {
        val open = cpp.substring(cpp.indexOf("Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput("))
            .substringBefore("\nJNIEXPORT")
        assertEquals("exactly one InitReservoir( in the open", 1, Regex("""InitReservoir\(""").findAll(open).count())
        assertEquals("exactly one ReservoirCapacityFor( in the open", 1, Regex("""ReservoirCapacityFor\(""").findAll(open).count())
        val catchIdx = open.indexOf("catch (const std::bad_alloc&)")
        assertTrue("the bad_alloc catch follows the InitReservoir", catchIdx > open.indexOf("InitReservoir("))
        assertTrue("the open fails after the catch", open.indexOf("return JNI_FALSE", catchIdx) > catchIdx)
    }

    // TA1 (what tested): in usb_iso_transport.cpp (comments stripped) the bodies of `ReservoirCapacityFor`,
    //   `ReservoirBytesPerMs` and the `nativeReservoirCapacityFor` JNI export (each from its signature to the
    //   first closing `}` at column 0) are non-empty and contain no `g_` identifier (the file's naming for
    //   transport globals). POSITIVE CONTROL: the same scan flags a planted `g_transport_open`.
    // TA2 (user-observable): the diagnostics budget line is a pure function of the stream's rate, frame size and
    //   the slider; no live transport state can leak into the figure the export prints, so it can never
    //   disagree with the ring the open sizes.
    // TA3: Rite of the True Reservoir D1/I3 and architect-reviewer P2-2 (the pure export must read no transport
    //   global, else a runtime figure enters the static diagnostics tier, diag.T4; Juris cure (a)).
    // Fails if: any of the three bodies reads a `g_` global.
    @Test
    fun `the sizer, the bytes-per-ms helper and the pure export read no transport global`() {
        val g = Regex("""\bg_\w+""")
        assertTrue("positive control", g.containsMatchIn("int x = g_transport_open;"))
        val bodies = listOf(
            "ReservoirCapacityFor" to window(cpp, "static int ReservoirCapacityFor(", "\n}", "ReservoirCapacityFor"),
            "ReservoirBytesPerMs" to window(cpp, "static int ReservoirBytesPerMs(", "\n}", "ReservoirBytesPerMs"),
            "nativeReservoirCapacityFor" to window(
                cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeReservoirCapacityFor(", "\n}", "nativeReservoirCapacityFor",
            ),
        )
        for ((name, body) in bodies) {
            assertTrue("$name body is non-empty", body.length > 40)
            assertEquals("$name reads no g_ global", emptyList<String>(), g.findAll(body).map { it.value }.toList())
        }
    }
}
