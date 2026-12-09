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
 * Source pins of the capture-stream pacing mode: what no JVM test can run (the native transport) and the carriage
 * of the descriptor witness to it. Production source is read as text with comments stripped, and structural
 * invariants are asserted by literal signature, never by line number (the `*SourceGrepTest` idiom, as in
 * [ReservoirTrueSourceGrepTest]).
 *
 *  (a) The open's last seven parameters, in order, on both sides; `answeringPermitted` is last.
 *  (b) The sink hands native the capture geometry only when armed, with sentinels otherwise, and passes the
 *      arming bit as `if (armed) 1 else 0`; native reads it as `== 1`; the cause is read back from index 37.
 *  (c) The session hands the sink the capture alt and its own cause, from the claim, before the sink opens.
 *  (d) Carriage: one place builds a [com.voxmachinaaudio.player.audio.DescriptorProfile], it passes the witness
 *      on, no profile is copied anywhere, and the transport config carries nothing new.
 *  (e) Native open: the slots are staged, then the capture alt is selected once, before the dwell and before the
 *      drain starts, without the retry helper and without touching the error text; each outcome sets its cause.
 *  (f) Native teardown order at both sites; the quiesce neither reaps, resubmits nor frees.
 *  (g) One band, smoothing, convergence and trust body shared by explicit and capture samples; the capture entry
 *      never reaches the width gate or discovery; the sizer names neither; a refused submit disarms once.
 *  (h) The step log lines exist.
 */
class PacedStreamingAnsweringSourceGrepTest {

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

    private fun readRaw(rel: String): String = File(mainRoot, rel).readText().replace("\r\n", "\n")

    /** Blanks line and block comments in one pass that consumes string and char literals whole. */
    private fun stripComments(text: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(text) { if (it.value.startsWith("/")) "" else it.value }

    private fun kt(rel: String) = stripComments(readRaw("java/com/voxmachinaaudio/player/$rel"))
    private val cpp: String by lazy { stripComments(readRaw("cpp/usb_iso_transport.cpp")) }

    /** The text from [signature] through its matching closing brace. */
    private fun body(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("not found: $signature", start >= 0)
        val open = source.indexOf('{', start + signature.length - 1)
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return source.substring(start, i + 1) }
            }
            i++
        }
        error("unbalanced braces after $signature")
    }

    private fun window(source: String, startToken: String, endToken: String): String {
        val s = source.indexOf(startToken)
        assertTrue("start token not found: $startToken", s >= 0)
        val e = source.indexOf(endToken, s + startToken.length)
        assertTrue("end token not found after start: $endToken", e > s)
        return source.substring(s, e)
    }

    private fun camelToSnake(name: String) = name.replace(Regex("([A-Z])")) { "_" + it.value.lowercase() }

    private fun kotlinParams(): List<String> =
        window(kt("audio/UsbIsoJniBridge.kt"), "external fun nativeOpenIsoOutput(", "): ")
            .substringAfter("(").split(",").map { it.trim().substringBefore(":").trim() }.filter { it.isNotEmpty() }

    private fun nativeParams(): List<String> =
        window(cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(", ") {")
            .substringAfter("(").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .filterNot { it.startsWith("JNIEnv") || it.startsWith("jclass") }
            .map { it.split(Regex("\\s+")).last() }

    // ---- (a) the parameter list ----

    // TA1 (what tested): the Kotlin external fun and the native export end with the same seven parameters, in this
    //   order: feedbackDiscoveryPermitted, the five capture geometry parameters, answeringPermitted; the whole
    //   list is 34 long on both sides and equal name for name under camelCase -> snake_case.
    // TA2 (user-observable): a positional slip is silent (no link error: every later argument shifts), and the
    //   arming bit could land on a geometry field; the capture stream the listener's device declared is the one
    //   native reads.
    // TA3: carriage; the former "feedbackDiscoveryPermitted is last" sentence is amended with this pin.
    // Fails if: a parameter is added, removed, retyped or reordered on one side only.
    @Test
    fun `the open ends with the capture geometry and the arming bit, in the same order on both sides`() {
        val k = kotlinParams()
        val n = nativeParams()
        assertEquals(34, k.size)
        assertEquals(34, n.size)
        assertEquals(k.map(::camelToSnake), n)
        assertEquals(
            listOf(
                "feedbackDiscoveryPermitted", "captureInterfaceNumber", "captureAlternateSetting",
                "captureEndpointAddress", "captureMaxPacketSize", "captureBytesPerFrame", "answeringPermitted",
            ),
            k.takeLast(7),
        )
        assertTrue(nativeParamsText().contains("jint answering_permitted) {"))
    }

    private fun nativeParamsText() =
        window(cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(", "std::lock_guard<std::mutex> lock(g_transport_mutex);")

    // ---- (b) the sink ----

    // TA1 (what tested): in NativeUsbByteSink.open the call to nativeOpenIsoOutput passes the capture parameters
    //   as `if (answeringArmed) ... else <sentinel>` (-1 for the interface, alt and endpoint, 0 for the packet size
    //   and frame size) and the bit as `if (answeringArmed) 1 else 0`; `answeringArmed` needs a Source witness on
    //   the profile and the capture alt the session resolved (the sink holds no other permission flag); native
    //   reads the bit as `answering_permitted == 1`.
    // TA2 (user-observable): any doubt leaves the mode off; a stale or half-built geometry never reaches native.
    // TA3: the arming bit fails closed.
    @Test
    fun `the sink arms native only with a full geometry and the bit fails closed`() {
        val sink = kt("audio/NativeUsbByteSink.kt")
        val open = body(sink, "override fun open(")
        assertTrue(Regex("""val answeringSource\s*=\s*endpointProfile\.answering as\? AnsweringWitness\.Source""").containsMatchIn(open))
        assertTrue(Regex("""val answeringAlt\s*=\s*answeringCaptureAlt""").containsMatchIn(open))
        assertTrue(Regex("""val answeringArmed\s*=\s*answeringSource != null && answeringAlt != null""").containsMatchIn(open))
        for ((param, sentinel) in listOf(
            "captureInterfaceNumber" to "-1", "captureAlternateSetting" to "-1", "captureEndpointAddress" to "-1",
            "captureMaxPacketSize" to "0", "captureBytesPerFrame" to "0",
        )) {
            assertTrue(
                "$param falls to $sentinel when not armed",
                Regex("""$param\s*=\s*if \(answeringArmed\) [^\n]*? else $sentinel,""").containsMatchIn(open),
            )
        }
        assertTrue(Regex("""answeringPermitted\s*=\s*if \(answeringArmed\) 1 else 0,""").containsMatchIn(open))
        assertTrue("the capture alt defaults to none", Regex("""var answeringCaptureAlt:\s*AnsweringWitness\.CaptureAlt\?\s*=\s*null""").containsMatchIn(sink))
        assertTrue("the session cause defaults to off", Regex("""var answeringSessionCause:\s*AnsweringCause\s*=\s*AnsweringCause\.OFF""").containsMatchIn(sink))
        assertFalse("no second permission flag on the sink", Regex("""var answeringPermitted""").containsMatchIn(sink))
        assertTrue("native reads the bit as == 1", body(cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(").contains("answering_permitted == 1"))
    }

    // TA1 (what tested): the sink reports native's cause only when native says something; native OFF falls back to
    //   the cause the session set (capacity miss or refused claim), and the diagnostics read the cause from array
    //   index DIAG_ANSWERING_CAUSE.
    // TA2 (user-observable): a session that never asked native still names why it has no capture stream.
    @Test
    fun `the sink reports native's cause and falls back to the session's own`() {
        val sink = kt("audio/NativeUsbByteSink.kt")
        val diagnostics = body(sink, "override fun diagnostics(): TransportDiagnostics {")
        assertTrue(
            Regex("""answeringCause\s*=\s*AnsweringCause\.fromNative\(get\(UsbIsoJniBridge\.DIAG_ANSWERING_CAUSE\)\.toInt\(\)\)\s*\.let \{ if \(it == AnsweringCause\.OFF\) answeringSessionCause else it \}""")
                .containsMatchIn(diagnostics),
        )
        assertTrue(Regex("""DIAG_ANSWERING_CAUSE\s*=\s*37""").containsMatchIn(kt("audio/UsbIsoJniBridge.kt")))
        assertTrue(Regex("""kDiagAnsweringCause\s*=\s*37""").containsMatchIn(cpp))
        assertTrue(Regex("""arr\[kDiagAnsweringCause\]\s*=\s*g_answering_cause;""").containsMatchIn(cpp))
        val diag = kt("audio/TransportDiagnostics.kt")
        assertTrue(Regex("""val feedbackSourceCapture:\s*Boolean\s*get\(\)\s*=\s*answeringCause == AnsweringCause\.ARMED""").containsMatchIn(diag))
    }

    // ---- (c) the session ----

    // TA1 (what tested): PacedStreamingSession hands the sink the capture alt and the session's own cause inside
    //   the same sink block that sets `feedbackDiscoveryPermitted`, before `sink.open(fd, profile, spec)` in the
    //   walk (so a re-walk decides afresh). The claim sets CAPACITY_MISS when a source has no alt that holds the
    //   window, and CLAIM_REFUSED when the capture claim is refused; the target claim keeps its one fail-fast throw;
    //   the Audio Control interface is not claimed here.
    // TA3: the capture claim never fails the start.
    @Test
    fun `the session hands the sink the capture alt and the cause from the claim, before the sink opens`() {
        val session = kt("engine/session/PacedStreamingSession.kt")
        val walk = body(session, "val openWalk = {")
        val discovery = walk.indexOf("feedbackDiscoveryPermitted = computeFeedbackDiscoveryPermitted(")
        val alt = walk.indexOf("answeringCaptureAlt = this@PacedStreamingSession.answeringCaptureAlt")
        val cause = walk.indexOf("answeringSessionCause = this@PacedStreamingSession.answeringSessionCause")
        val open = walk.indexOf("sink.open(fd, profile, spec)")
        assertTrue(discovery in 0 until alt)
        assertTrue(alt in 0 until cause)
        assertTrue(cause in 0 until open)
        val claim = body(session, "private fun claimAudioInterfaces() {")
        assertTrue("capacity miss is named", claim.contains("answeringSessionCause = AnsweringCause.CAPACITY_MISS"))
        assertTrue("a refused claim is named", claim.contains("answeringSessionCause = AnsweringCause.CLAIM_REFUSED"))
        assertTrue("the capture alt is kept only when the claim held", claim.indexOf("answeringCaptureAlt = resolvedAlt") in 0 until claim.indexOf("CLAIM_REFUSED"))
        assertFalse("the AC interface is not claimed here", claim.contains("USB_CLASS_AUDIO && iface.interfaceSubclass == 0x01"))
        assertEquals("one throw in the claim: only the target is fail-fast", 1, Regex("""throw IllegalStateException""").findAll(claim).count())
        assertTrue("the throw comes after the capture bookkeeping", claim.indexOf("throw IllegalStateException") > claim.indexOf("CLAIM_REFUSED"))
        val release = body(session, "private fun releaseClaimedInterfaces() {")
        assertTrue(release.contains("answeringCaptureAlt = null"))
    }

    // ---- (d) carriage ----

    // TA1 (what tested): across app/src/main, `DescriptorProfile(` is constructed in exactly one place (the scanner's
    //   one loop, which every PCM, DoP and native-DSD alt goes through), and that call passes `answering = answering`;
    //   no source calls `.copy(` on a DescriptorProfile; TransportConfig names neither the answering source nor any
    //   capture field; the sink reads the witness from the profile it is handed.
    // TA2 (user-observable): the export and the native open read one witness, so they cannot disagree, and no copy of
    //   a profile on any path can drop it.
    // TA3: carriage pin (the transport config carries nothing new).
    // Fails if: a second profile builder or a copy of a profile appears, or TransportConfig grows a capture field.
    @Test
    fun `the witness is carried on the profile alone and no profile copy can drop it`() {
        val javaRoot = File(mainRoot, "java")
        val builders = mutableListOf<String>()
        val copies = mutableListOf<String>()
        for (f in javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            val text = stripComments(f.readText().replace("\r\n", "\n"))
            val constructs = Regex("""(?<![A-Za-z.])(?<!class )DescriptorProfile\(""").findAll(text).count()
            repeat(constructs) { builders += f.name }
            // A copy of a profile: `.copy(` on any receiver whose name says profile or descriptor.
            Regex("""(?i)(profile|descriptor)\w*\??\.copy\(""").findAll(text).forEach { copies += "${f.name}: ${it.value}" }
        }
        assertEquals("the scanner is the only builder: $builders", listOf("DescriptorScanner.kt"), builders)
        assertTrue("no profile copy: $copies", copies.isEmpty())
        val build = body(kt("audio/DescriptorScanner.kt"), "DescriptorProfile(")
        assertTrue(Regex("""answering\s*=\s*answering,""").containsMatchIn(build))

        val config = kt("audio/TransportConfig.kt")
        assertFalse(config.contains("answering", ignoreCase = true))
        assertFalse(config.contains("capture", ignoreCase = true))
        assertTrue(kt("audio/NativeUsbByteSink.kt").contains("endpointProfile.answering"))
    }

    // ---- (e) native open ----

    // TA1 (what tested): in nativeOpenIsoOutput the capture block comes after the playback alt select and before the
    //   post-SET_INTERFACE dwell, which comes before InitFeedbackDrainLocked. Inside the block the slots are staged
    //   BEFORE the capture alt select (so an allocation failure never leaves a selected alt behind), the select is
    //   one plain ioctl (no retry helper, no timeout marker, no write to g_last_error), every geometry condition is
    //   in the guard (the high-speed packet ceiling included), and each outcome sets its cause: alt refused for an
    //   incomplete description or a refused select, allocation failed, armed.
    // TA2 (user-observable): a refusal, bandwidth included, costs nothing but the mode, and the diagnostics say which.
    // TA3: open order (the dwell covers the capture alt; one attempt, no write to g_last_error).
    @Test
    fun `the capture slots are staged before the one alt select, which sits ahead of the dwell and the drain`() {
        val open = body(cpp, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(")
        val playbackSelect = open.indexOf("setinterface_failed_errno=")
        val guard = open.indexOf("if (answering_permitted == 1) {")
        val dwell = open.indexOf("usleep(post_set_interface_delay_ms * 1000)")
        val drain = open.indexOf("InitFeedbackDrainLocked();")
        assertTrue(playbackSelect in 0 until guard)
        assertTrue(guard in 0 until dwell)
        assertTrue(dwell in 0 until drain)
        val block = open.substring(guard, dwell)
        assertTrue("the slots are staged before the select", block.indexOf("StageAnsweringSlotsLocked(") in 0 until block.indexOf("USBDEVFS_SETINTERFACE"))
        assertEquals("one select call", 1, Regex("""ioctl\([^;]*USBDEVFS_SETINTERFACE, &capture_si""").findAll(block).count())
        assertFalse("no retry helper", block.contains("Retry", ignoreCase = true))
        assertFalse("no timeout marker", block.contains("timeout", ignoreCase = true))
        assertFalse("no write to the error text", block.contains("g_last_error"))
        for (condition in listOf(
            "feedback_endpoint_address <= 0", "g_endpoint_sync_type == 1", "capture_interface_number >= 0",
            "capture_interface_number != interface_number", "capture_alternate_setting > 0", "(capture_endpoint_address & 0x80) != 0",
            "capture_bytes_per_frame > 0", "capture_max_packet_size >= capture_bytes_per_frame",
            "capture_max_packet_size <= kCaptureMaxPacketLimit",
        )) assertTrue("guard names $condition", block.contains(condition))
        assertEquals("alt refused is the cause of an incomplete description and of a refused select", 2, Regex("""g_answering_cause = kAnsweringAltRefused;""").findAll(block).count())
        assertEquals(1, Regex("""g_answering_cause = kAnsweringAllocFailed;""").findAll(block).count())
        assertEquals(1, Regex("""g_answering_cause = kAnsweringArmed;""").findAll(block).count())
        assertTrue("the mode is armed only after the select succeeded", block.indexOf("g_answering_mode = true;") > block.indexOf("USBDEVFS_SETINTERFACE"))
        assertTrue("a refused select frees the stage", block.contains("FreeAnsweringStageLocked();"))
        assertTrue("the kernel's capture-interface ceiling is a named constant", Regex("""kCaptureMaxPacketLimit\s*=\s*3072""").containsMatchIn(cpp))
    }

    // ---- (f) native teardown ----

    // TA1 (what tested): ResetTransportLocked quiesces the capture interface after the playback alt-0 select, only
    //   while the capture alt is held (g_capture_interface >= 0), before CancelInFlightUrbs and before
    //   TeardownFeedbackDrainLocked; CleanupPartialOpenLocked quiesces before TeardownFeedbackDrainLocked and ends by
    //   resetting the answering state; QuiesceAnsweringLocked discards the submitted slots, then sets the capture
    //   interface to alt 0, and neither reaps nor resubmits nor frees (the reaps that follow serve its URBs).
    //   ResetTransportLocked also resets the answering state.
    // TA2 (user-observable): a clean stop of a session that used the capture stream never leaves the device's input
    //   running or a URB freed under the kernel.
    // TA3: teardown (both sites, in the order discard, alt 0, then the common reaps; retain on wedge).
    @Test
    fun `both teardown sites quiesce the capture interface first and the quiesce never resubmits or frees`() {
        val reset = body(cpp, "static void ResetTransportLocked() {")
        val quiesce = reset.indexOf("QuiesceAnsweringLocked(")
        val cancel = reset.indexOf("CancelInFlightUrbs(")
        val feedbackTeardown = reset.indexOf("TeardownFeedbackDrainLocked(")
        assertTrue("reset quiesces the capture interface", quiesce >= 0)
        assertTrue("only while the capture alt is held", reset.contains("if (g_capture_interface >= 0) QuiesceAnsweringLocked(fd);"))
        assertTrue("after the playback alt 0", reset.indexOf("si.altsetting = 0;") in 0 until quiesce)
        assertTrue(quiesce < cancel)
        assertTrue(quiesce < feedbackTeardown)
        assertTrue("reset clears the answering state", reset.contains("ResetAnsweringStateLocked();"))

        val cleanup = body(cpp, "static void CleanupPartialOpenLocked(int fd, int iface_num) {")
        assertTrue(cleanup.contains("if (g_capture_interface >= 0) QuiesceAnsweringLocked(fd);"))
        assertTrue(cleanup.indexOf("QuiesceAnsweringLocked(") in 0 until cleanup.indexOf("TeardownFeedbackDrainLocked("))
        assertTrue(cleanup.indexOf("TeardownFeedbackDrainLocked(") < cleanup.indexOf("si.altsetting = 0;"))
        assertTrue("cleanup ends by resetting the answering state", cleanup.indexOf("ResetAnsweringStateLocked();") > cleanup.indexOf("close(fd);"))

        val q = body(cpp, "static void QuiesceAnsweringLocked(int fd) {")
        val discard = q.indexOf("USBDEVFS_DISCARDURB")
        val alt0 = q.indexOf("si.altsetting = 0;")
        assertTrue(discard in 0 until alt0)
        assertFalse("the quiesce reaps nothing itself", q.contains("USBDEVFS_REAPURBNDELAY"))
        assertFalse("never the resubmitting arm", q.contains("ProcessReapedFeedbackUrb("))
        assertFalse("retained slots are never freed here", q.contains("free("))
        assertTrue("the held interface is released from the held state", q.contains("g_capture_interface = -1;"))
    }

    // ---- (g) one body, no width gate, untouched sizer ----

    // TA1 (what tested): ApplyFeedbackRateLocked is defined once and called from exactly two places, the explicit
    //   sample body and the capture URB body; ProcessAnsweringUrbLocked calls neither DecodeFeedbackSample nor
    //   DiscoverFeedbackShift and tests no 3/4-byte width; ComputeNextIsoPacketLengthLocked names no capture or
    //   answering state; ProcessReapedFeedbackUrb reads the capture way only for a slot that carries a capture
    //   buffer, and the explicit read stays; the capture arming seeds the smoothing at the nominal rate (the
    //   explicit cold-start seed stays in the shared body, for explicit slots); the drain init forces discovery off
    //   for the mode ahead of any discovery claim.
    // TA2 (user-observable): explicit and capture rates face the same band, smoothing and trust; the sizer is the
    //   one it always was.
    // TA3: the existing path gains one entry point.
    @Test
    fun `explicit and capture samples share one body and the sizer is untouched`() {
        assertEquals(1, Regex("""static void ApplyFeedbackRateLocked\(""").findAll(cpp).count())
        val calls = Regex("""ApplyFeedbackRateLocked\(""").findAll(cpp).count()
        assertEquals("definition plus two callers", 3, calls)
        assertTrue(body(cpp, "static void ProcessFeedbackSampleLocked(").contains("ApplyFeedbackRateLocked("))
        val answeringBody = body(cpp, "static void ProcessAnsweringUrbLocked(")
        assertTrue(answeringBody.contains("ApplyFeedbackRateLocked("))
        assertFalse(answeringBody.contains("DecodeFeedbackSample("))
        assertFalse(answeringBody.contains("DiscoverFeedbackShift("))
        assertFalse(answeringBody.contains("actual != 3"))
        assertFalse(answeringBody.contains("g_feedback_discovery"))
        val sizer = body(cpp, "static int ComputeNextIsoPacketLengthLocked() {")
        assertFalse(sizer.contains("answering", ignoreCase = true))
        assertFalse(sizer.contains("capture", ignoreCase = true))
        val reaped = body(cpp, "static void ProcessReapedFeedbackUrb(")
        assertTrue(reaped.contains("if (slot.heap_buffer != nullptr) {"))
        assertTrue(reaped.contains("ProcessReapedCaptureUrb(slot, fd);"))
        assertEquals("the explicit read stays", 1, Regex("""ProcessFeedbackSampleLocked\(""").findAll(reaped).count())
        val shared = body(cpp, "static void ApplyFeedbackRateLocked(")
        assertTrue("the explicit cold-start seed stays", shared.contains("if (g_feedback_smoothed < 1.0) {"))
        val commit = body(cpp, "static void CommitAnsweringSlotsLocked() {")
        assertTrue("the capture arming seeds at nominal", Regex("""g_feedback_smoothed\s*=\s*\(double\)g_sample_rate_hz;""").containsMatchIn(commit))
        val init = body(cpp, "static void InitFeedbackDrainLocked() {")
        assertTrue(init.indexOf("CommitAnsweringSlotsLocked();") in 0 until init.indexOf("g_feedback_discovery_permitted"))
        assertTrue("the trust reset runs before the commit", init.indexOf("ResetFeedbackTrustStateLocked();") in 0 until init.indexOf("CommitAnsweringSlotsLocked();"))
    }

    // TA1 (what tested): a refused capture submit, at the reap or at the open's submit sweep, calls DisarmAnsweringLocked
    //   with the submit-refused cause; the disarm is a no-op unless armed (so it logs once), records the cause, and
    //   resets the trust state so the sizer reads the nominal rate; a disarmed capture slot is neither sampled nor
    //   resubmitted.
    // TA2 (user-observable): a device that refuses the capture stream mid-session plays on nominal sizing, and the
    //   diagnostics say why.
    @Test
    fun `a refused capture submit disarms once and returns the sizer to nominal`() {
        val disarm = body(cpp, "static void DisarmAnsweringLocked(int cause) {")
        assertTrue(disarm.indexOf("if (!g_answering_mode) return;") in 0 until disarm.indexOf("g_answering_mode = false;"))
        assertTrue(disarm.contains("g_answering_cause = cause;"))
        assertTrue(disarm.contains("ResetFeedbackTrustStateLocked();"))
        assertEquals("one log", 1, Regex("""LOGW\(""").findAll(disarm).count())
        val capture = body(cpp, "static void ProcessReapedCaptureUrb(")
        assertTrue(capture.contains("if (!g_answering_mode) return;"))
        assertTrue(capture.indexOf("ProcessAnsweringUrbLocked(") < capture.indexOf("USBDEVFS_SUBMITURB"))
        assertTrue(capture.contains("DisarmAnsweringLocked(kAnsweringSubmitRefused);"))
        val sweep = body(cpp, "static void SubmitPendingFeedbackUrbs(int fd) {")
        assertTrue(sweep.contains("if (slot.heap_buffer != nullptr && !g_answering_mode) continue;"))
        assertTrue(sweep.contains("DisarmAnsweringLocked(kAnsweringSubmitRefused);"))
    }

    // ---- (h) the step log lines ----

    // TA1 (what tested): the lines that mark the path in order on a device: capture alt select, drain commit, first
    //   reap, first full window, trust, the disarm, and the capture alt returned to 0.
    // TA2 (user-observable): when a device appears, one capture of the log shows how far the mode got.
    // TA3: path proof (the log lines mark each step on a device).
    @Test
    fun `every step of the path is logged`() {
        for (line in listOf(
            "Answering: capture interface %d alt %d selected", "Answering: capture drain ep=", "Answering: first capture URB reaped",
            "Answering: first full capture window", "Answering: capture rate trusted", "Answering: capture drain disarmed",
            "Answering: capture interface %d set to alt 0",
        )) assertTrue("log line: $line", cpp.contains(line))
    }

    // TA1 (what tested): the Advanced Diagnostics screen shows the "FB Format" line only for a drain whose answering
    //   cause is OFF (a capture attempt, armed or disarmed, leaves it out), and its "Feedback EP" line reads the
    //   capture endpoint for any cause other than OFF and the feedback endpoint otherwise. No Compose render fits a
    //   JVM test of this one screen, so both gates are pinned in the source.
    // TA2 (user-observable): a session whose capture submit was refused shows no declared feedback width and still
    //   names the capture endpoint it tried, not 0x0.
    @Test
    fun `the screen gates key on the answering cause, not on the armed bit`() {
        val screen = kt("ui/screens/AdvancedDiagnosticsScreen.kt")
        assertTrue(
            Regex("""if \(diag\.transport\?\.feedbackDrainActive == true &&\s*\(diag\.transport\?\.answeringCause \?: AnsweringCause\.OFF\) == AnsweringCause\.OFF\) \{\s*val requestedWidth""")
                .containsMatchIn(screen),
        )
        assertTrue(
            Regex("""val feedbackEpAddress = if \(\(diag\.transport\?\.answeringCause \?: AnsweringCause\.OFF\) != AnsweringCause\.OFF\) \{\s*diag\.device\?\.captureEndpointAddress\s*\} else \{\s*diag\.device\?\.feedbackEndpointAddress""")
                .containsMatchIn(screen),
        )
        assertFalse("no gate on the armed bit", screen.contains("feedbackSourceCapture"))
    }
}
