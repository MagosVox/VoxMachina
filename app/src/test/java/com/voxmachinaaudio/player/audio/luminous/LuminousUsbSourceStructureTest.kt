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

package com.voxmachinaaudio.player.audio.luminous

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Luminous Immersion G2 -- the USB producer's wiring in `usb_iso_transport.cpp`, pinned STRUCTURALLY.
 *
 * Why structural: `usb_iso_transport.cpp` includes the Linux USB headers and drives a real kernel device; its host harness
 * (`usb_iso_integrity_tests`) is an on-device (NDK, adb) binary that reaches the transport only through `TestHarness_*` hooks, and none of
 * them reaches the worker loop, where the tap sits. A host test therefore cannot feed the tap site, and "the integrity hashes are
 * byte-identical with the tap armed and disarmed" can only be PROVED by running that binary on a device (the Regent's order). What a
 * source test CAN prove, and does here, is the placement that makes the identity true by construction: the tap sits after the gain stage
 * and BEFORE the URB slot allocation, the URB copy and the post-gain integrity block (which hashes the URB buffer), outside every
 * `if (hash_this_chunk)`, touches no integrity identifier, and the producer is opened before the worker and closed after it is joined. The pure parts (the TapFormat derivation and exact full scale, the DSD reducer, the placement latch) are
 * proved on the host in `luminous_dsd_tests.cpp`.
 */
class LuminousUsbSourceStructureTest {

    private val src: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var found: File? = null
        while (dir != null && found == null) {
            for (rel in listOf("app/src/main/cpp/usb_iso_transport.cpp", "src/main/cpp/usb_iso_transport.cpp")) {
                val f = File(dir, rel)
                if (f.exists()) { found = f; break }
            }
            dir = dir.parentFile
        }
        (found ?: throw IllegalStateException("usb_iso_transport.cpp not found")).readText().replace("\r\n", "\n")
    }

    private fun body(text: String, signature: String): String {
        val s = text.indexOf(signature)
        require(s >= 0) { "$signature not found" }
        val open = text.indexOf('{', s)
        var depth = 0
        var i = open
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return text.substring(open, i + 1) }
            }
            i++
        }
        error("unbalanced body of $signature")
    }

    private fun idx(text: String, needle: String, from: Int = 0): Int {
        val i = text.indexOf(needle, from)
        require(i >= 0) { "'$needle' not found" }
        return i
    }

    private val worker: String by lazy { body(src, "static void TransportWorkerThread()") }

    /**
     * TA1 (what tested): the ORDER inside the worker loop, per the G2 ruling: (1) `ApplyGainAcrossPendingNorm(packet_buffer, actual_read,
     *   norm_drained_before)`; (2) the tap `g_lum_usb->Tap(packet_buffer, actual_read / g_bytes_per_frame, norm_drained_before /
     *   g_bytes_per_frame)`. Rite of the Last Hand L1 order: (1) gain, (2) the tap, (3) `AllocateIsoUrbSlot(num_packets`,
     *   (4) the URB `memcpy(slot->buffer, packet_buffer, chunk_bytes)`, (5) the post-gain integrity block, whose `hash_buf` is computed from
     *   `slot->buffer` (the URB buffer itself, not `packet_buffer`), (6) `submit_start = MonotonicNanos()`, (7) `SubmitIsoUrb(g_device_fd, slot)`:
     *   the block sits after the copy and before the submit clock and the submit, and from just after the URB copy statement to
     *   `SubmitIsoUrb(g_device_fd, slot)` the only occurrence of the token `slot->buffer` is inside the `const uint8_t* hash_buf =`
     *   declaration (any alias, call argument or index write fails), and the first argument of `HashChunkWithStraddle(` is `hash_buf`,
     *   so the bytes hashed are the bytes the URB carries. Also: the tap is OUTSIDE every
     *   `if (hash_this_chunk)` block (the brace depth between the preceding hash block's opening and the tap returns to zero, and the
     *   next hash block opens only after the tap), and the tap statement itself names no integrity identifier.
     * TA2 (user-observable): the Sealed Witness readout PROVES the waveform tap only reads: on a unity-gain integrity-eligible session the
     *   source CRC (pre-gain, taken before the tap) and the checkpoint CRC (after the tap) agree, VERIFIED, whether the stage is on or off. The L1 pin protects the in-app claim that the Sealed Witness hashes the URB buffer
     *   immediately before submit: were the hash moved back onto `packet_buffer`, or the URB buffer written after the copy, the readout would
     *   say "the bytes handed to USB are proven" while hashing something else.
     * TA3 (semantics): campaign section 4 binding cautions (the tap never writes the audio buffer; the integrity machinery is not touched)
     *   and section 5.2 USB, as ruled at G2 (the tap sits between the gain stage and the post-gain CRC block so integrity witnesses it).
     *   Rite of the Last Hand lock clause L1 (the transport hash reads the URB buffer, immediately before submit; its time never enters
     *   `submit_ns`) and L2 (the Luminous tap stays after gain and before the transport hash); `memory/completed/campaign_rite_of_the_last_hand.md` section 5 step 4 names this test the
     *   executable guard for L1.
     *   Not proved here (the harness cannot reach the worker): the armed-versus-disarmed CRC identity itself, which needs the on-device
     *   `usb_iso_integrity_tests` run on a unity-gain session (the Regent's order).
     */
    @Test
    fun the_tap_precedes_the_urb_copy_and_the_post_gain_crc_hashes_the_urb_buffer_with_no_write_between() {
        val gain = idx(worker, "ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before);")
        val tapCall = idx(worker, "g_lum_usb->Tap(packet_buffer, actual_read / g_bytes_per_frame,", gain)
        assertTrue(worker.substring(tapCall, tapCall + 200).contains("norm_drained_before / g_bytes_per_frame);"))
        val alloc = idx(worker, "AllocateIsoUrbSlot(num_packets", tapCall)
        val urbCopy = idx(worker, "memcpy(slot->buffer, packet_buffer, chunk_bytes)", tapCall)
        val postGainBlock = idx(worker, "if (hash_this_chunk", tapCall)
        val hashBufDecl = idx(worker, "const uint8_t* hash_buf =", tapCall)
        val postGainHash = idx(worker, "HashChunkWithStraddle(", tapCall)
        val chunksHashed = idx(worker, "g_integrity_chunks_hashed.fetch_add", tapCall)
        val submitClock = idx(worker, "submit_start = MonotonicNanos()", tapCall)
        val submit = idx(worker, "SubmitIsoUrb(g_device_fd, slot)", tapCall)
        assertTrue("gain < tap < post-gain CRC block", gain < tapCall && tapCall < postGainBlock)
        assertTrue("gain < tap < URB slot < URB copy", tapCall < alloc && alloc < urbCopy)
        assertTrue("the post-gain block follows the URB copy", urbCopy < postGainBlock)
        assertTrue("the post-gain block hashes in order", postGainBlock < hashBufDecl && hashBufDecl < postGainHash && postGainHash < chunksHashed)
        assertTrue("the whole integrity block precedes the submit clock and the submit (its time never enters submit_ns)",
            chunksHashed < submitClock && submitClock < submit)
        val hashBufStmt = worker.substring(hashBufDecl, idx(worker, ";", hashBufDecl))
        assertTrue("hash_buf is computed from the URB buffer, slot->buffer", hashBufStmt.contains("slot->buffer"))
        assertFalse("hash_buf must not read packet_buffer", hashBufStmt.contains("packet_buffer"))

        // L1: from just after the URB copy statement to the submit, the ONLY mention of slot->buffer is inside the hash_buf declaration.
        val windowStart = idx(worker, ";", urbCopy) + 1
        val hashBufDeclEnd = idx(worker, ";", hashBufDecl)
        val window = worker.substring(windowStart, submit)
        var at = window.indexOf("slot->buffer")
        while (at >= 0) {
            val abs = windowStart + at
            assertTrue("slot->buffer appears between the URB copy and the submit outside the hash_buf declaration: '" +
                window.substring(maxOf(0, at - 40), minOf(window.length, at + 60)).replace("\n", " ") + "'",
                abs in hashBufDecl..hashBufDeclEnd)
            at = window.indexOf("slot->buffer", at + 1)
        }
        val hashFirstArg = worker.substring(postGainHash + "HashChunkWithStraddle(".length).substringBefore(",").trim()
        assertEquals("the transport hash's first argument is the URB-derived hash_buf", "hash_buf", hashFirstArg)

        // Outside every hash_this_chunk block: the block that opens before the gain stage (the source hash) has closed again by the tap.
        val preBlock = worker.lastIndexOf("if (hash_this_chunk", gain)
        assertTrue(preBlock >= 0)
        var depth = 0
        var seenOpen = false
        val nullGuard = worker.lastIndexOf("if (g_lum_usb != nullptr", tapCall)
        assertTrue("the tap sits in its own guard", nullGuard in gain until tapCall)
        assertTrue("the tap block is gated on the lease (WantsTap): disarmed it costs two relaxed loads, not the divisions",
            worker.substring(nullGuard, tapCall).contains("g_lum_usb->WantsTap()"))
        for (i in worker.indexOf('{', preBlock) until nullGuard) {
            when (worker[i]) { '{' -> { depth++; seenOpen = true }; '}' -> depth-- }
        }
        assertTrue(seenOpen)
        assertEquals("the tap must be OUTSIDE if (hash_this_chunk): the preceding block has closed", 0, depth)

        val stmtEnd = idx(worker, ");", tapCall) + 2
        val stmt = worker.substring(tapCall, stmtEnd).lowercase()
        for (banned in listOf("g_integrity", "crc", "hash", "checkpoint", "watermark")) {
            assertFalse("the tap statement must not touch '$banned'", stmt.contains(banned))
        }
    }

    /**
     * TA1 (what tested): the producer's lifetime. In `nativeOpenIsoOutput` the producer is opened (`LumUsbOpen(`) BEFORE the worker thread
     *   is created (`g_worker_thread = std::thread(TransportWorkerThread)`); in `ResetTransportLocked` the release (`LumUsbClose();`) comes
     *   AFTER the worker join.
     * TA2 (user-observable): no waveform data is written by a stale worker after a session closes; no tap fires before its format is set.
     * TA3 (semantics): section 5.1 Ownership (token taken at session open and released at close) and Ring invariant I4: Open is not
     *   thread-safe against Tap, so it must precede the thread that taps; Close must follow the thread's join.
     */
    @Test
    fun the_producer_opens_before_the_worker_and_closes_after_it_is_joined() {
        val open = body(src, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(")
        assertTrue(idx(open, "LumUsbOpen(") < idx(open, "g_worker_thread = std::thread(TransportWorkerThread)"))
        val reset = body(src, "static void ResetTransportLocked()")
        val join = idx(reset, ".join()")
        assertTrue("LumUsbClose must come after the worker join", join < idx(reset, "LumUsbClose();"))
    }

    /**
     * TA1 (what tested): the epoch contract. `g_lum_usb->BumpEpoch()` appears exactly once in the whole file, inside `nativeFlushReservoir`
     *   (the seek flush); it does not appear in `nativeBumpIntegrityGeneration`, `BumpIntegrityGenerationOnly` or `WithdrawReservoirLocked`
     *   (the gapless drain swap and the Woven-Passage withdrawal keep the drain cursor, so they are not epochs).
     * TA2 (user-observable): a gapless track change draws one continuous trace; only a seek restarts it.
     * TA3 (semantics): campaign section 5.1 Epoch list as built for USB (the flush is the epoch; "the drain swap is not": the stamp domain,
     *   the drain cursor, continues across it).
     */
    @Test
    fun the_epoch_is_bumped_at_the_reservoir_flush_and_nowhere_else() {
        assertEquals(1, Regex("g_lum_usb->BumpEpoch\\(\\)").findAll(src).count())
        assertTrue(body(src, "nativeFlushReservoir(").contains("g_lum_usb->BumpEpoch()"))
        for (sig in listOf("BumpIntegrityGenerationOnly(", "WithdrawReservoirLocked(")) {
            val i = src.indexOf(sig)
            if (i >= 0) assertFalse("$sig must not bump the Luminous epoch", body(src.substring(i), sig).contains("g_lum_usb"))
        }
        val gen = src.indexOf("nativeBumpIntegrityGeneration(")
        if (gen >= 0) assertFalse(body(src.substring(gen), "nativeBumpIntegrityGeneration(").contains("g_lum_usb"))
    }

    /**
     * TA1 (what tested): the TapFormat derivation text in `LumUsbOpen`: DoP for pipeline domain 1, native DSD for domain 2; for PCM the
     *   container from the subslot (2 -> kS16, 3 -> kS24Packed, 4 -> kS32), a positive encoded shift giving `depth = container_bits -
     *   gain_shift_encoded` with `msb = true`, a negative one giving `n = -gain_shift_encoded` (LSB-justified), zero the full container. The
     *   rule is proved EXECUTABLY only as a rule: `LuminousUsbTap.TapFormatDerivation_AndExactFullScale_ForEveryPayload` (host gtest)
     *   defines it as a function in the test and proves the exact full-scale codes it yields; THIS test pins that production's text
     *   still says the same thing. (At authoring the production function text was also extracted and run in a scratch harness that is NOT
     *   in the tree; no repository test executes `LumUsbOpen` itself, because it is a static function in a file that needs the Linux USB
     *   headers.)
     * TA2 (user-observable): the full-scale ring lights at exactly the file's own 0 dBFS on USB for every payload.
     * TA3 (semantics): section 5.1 "keyed on the open's payload format"; the gain stage's encoded shift (`SetGainShiftEncoded`).
     */
    @Test
    fun the_tap_format_derivation_text_matches_the_proved_rule() {
        val f = body(src, "static void LumUsbOpen(")
        assertTrue(f.contains("pipeline_domain == 1") && f.contains("luminous::kDsdDop"))
        assertTrue(f.contains("pipeline_domain == 2") && f.contains("luminous::kDsdNative"))
        assertTrue(f.contains("subslot_size == 2 ? luminous::kS16") && f.contains("subslot_size == 3 ? luminous::kS24Packed") && f.contains("subslot_size == 4 ? luminous::kS32"))
        assertTrue(f.contains("depth = container_bits - gain_shift_encoded;") && f.contains("msb = true;"))
        assertTrue(f.contains("const int n = -gain_shift_encoded;"))
    }

    /**
     * TA1 (what tested): `LumUsbPublishWire`: it returns first on `!g_lum_usb->WantsTap()` (lease-gated: disarmed it costs two loads),
     *   rate-limits to 20 ms (`20000000LL`), publishes through the DIRECT path `PublishPresentation(luminous::kPresentationWire, flowing, ...)`
     *   (no `PlacementSample`, no latch), and `flowing` is exactly `!paused && !seeking && g_inflight_source_bytes > 0` (the old "deployed
     *   advanced" term is gone); the worker calls it in the reap step.
     * TA2 (user-observable): on USB the stage is placed by the wire position, holds while paused or seeking, and costs nothing when the
     *   screen is off.
     * TA3 (semantics): campaign R7 (the existing wire cursor, placement latch shared with the Android routes); L9 Power.
     */
    @Test
    fun the_wire_publisher_is_lease_gated_rate_limited_and_publishes_wire() {
        val f = body(src, "static void LumUsbPublishWire(")
        val gate = idx(f, "!g_lum_usb->WantsTap()")
        val rate = idx(f, "20000000LL")
        val publish = idx(f, "g_lum_usb->PublishPresentation(luminous::kPresentationWire, flowing,")
        assertTrue(gate < rate && rate < publish)
        assertFalse("the wire no longer goes through the placement latch", f.contains("PublishPlacement") || f.contains("tsKind"))
        val flowing = f.substring(idx(f, "const bool flowing ="), idx(f, ";", idx(f, "const bool flowing =")))
        assertTrue(flowing.contains("!g_pause_active.load(") && flowing.contains("!g_seek_active.load("))
        assertTrue(flowing.contains("g_inflight_source_bytes.load(std::memory_order_relaxed) > 0"))
        assertFalse("flowing must not depend on the deployed cursor advancing", flowing.contains("g_lum_last_deployed") || flowing.contains("deployed"))
        assertTrue(worker.contains("LumUsbPublishWire(reap_start + reap_ns);"))
    }

    /**
     * TA1 (what tested): the seek race (G2 fixup A1). In `nativeFlushReservoir` the epoch bump `g_lum_usb->BumpEpoch()` comes AFTER the
     *   `std::lock_guard<std::mutex> lock(g_transport_mutex);` statement and in the SAME scope (the brace depth between the two is zero), so it
     *   runs while the worker is excluded: the worker holds that mutex from `ReadFromReservoir` through the Tap, hence a chunk read before the
     *   flush is tapped in the OLD epoch and nothing tapped after the bump belongs to it.
     * TA2 (user-observable): after a seek the stage never draws a point of the audio that was discarded and never heard, not even one that was
     *   already in the worker's hands at the instant of the seek.
     * TA3 (semantics): campaign section 5.1 Epoch ("a reader never draws across an epoch ... content discarded and unheard is not drawn") applied
     *   to the USB flush. This is a structural ORDER proof; the race itself needs the device leg.
     */
    @Test
    fun the_epoch_bump_runs_under_the_transport_mutex_in_the_same_scope() {
        val f = body(src, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeFlushReservoir(")
        val lock = idx(f, "std::lock_guard<std::mutex> lock(g_transport_mutex);")
        val bump = idx(f, "g_lum_usb->BumpEpoch()")
        assertTrue("the bump must come after the lock_guard", lock < bump)
        var depth = 0
        for (i in lock until bump) when (f[i]) { '{' -> depth++; '}' -> depth-- }
        assertEquals("the bump must be in the same scope as the lock_guard", 0, depth)
        assertTrue("and before the boundary-marker clear / the in-flight URB drain the lock protects",
            bump < idx(f, "DrainInFlightUrbsLocked("))
    }

    /**
     * TA1 (what tested): the geometry guard in `LumUsbOpen` (fixup B3): the tap is refused unless (a) the kind is valid, (b) the wire frame is exactly
     *   container x channels (`g_bytes_per_frame == fmt.containerBytes() * channels`), (c) DoP rides a 3-byte subslot (`pipeline_domain != 1 ||
     *   subslot_size == 3`) and (d) native DSD a 4-byte one (`pipeline_domain != 2 || subslot_size == 4`); on refusal it closes the producer and logs.
     *   And the spawn-failure path (B4): in `nativeOpenIsoOutput`'s `catch (const std::system_error` the `LumUsbClose();` comes before `return JNI_FALSE`.
     * TA2 (user-observable): a payload the reducer cannot read honestly (a padded or re-packed wire frame) draws no waveform instead of a wrong one;
     *   a failed session open never leaves the waveform's ring owned by a worker that does not exist.
     * TA3 (semantics): section 5.1 Ownership ("taken at session open and released at close") and I11 (a tap that cannot read its payload refuses).
     */
    @Test
    fun the_open_guard_refuses_unreadable_payloads_and_a_failed_spawn_releases_the_ring() {
        val f = body(src, "static void LumUsbOpen(")
        assertTrue(f.contains("g_bytes_per_frame == fmt.containerBytes() * static_cast<int>(fmt.channels)"))
        assertTrue(f.contains("(pipeline_domain != 1 || subslot_size == 3)"))
        assertTrue(f.contains("(pipeline_domain != 2 || subslot_size == 4)"))
        assertTrue(f.contains("fmt.kind != luminous::kSampleInvalid"))
        assertTrue(f.contains("if (!geometry_ok || !g_lum_usb->Open(fmt)) {") && f.contains("g_lum_usb->Close();"))
        val open = body(src, "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(")
        val c = idx(open, "catch (const std::system_error")
        val close = idx(open, "LumUsbClose();", c)
        val ret = idx(open, "return JNI_FALSE;", c)
        assertTrue("LumUsbClose must come in the spawn-failure catch, before it returns", close < ret)
    }
}
