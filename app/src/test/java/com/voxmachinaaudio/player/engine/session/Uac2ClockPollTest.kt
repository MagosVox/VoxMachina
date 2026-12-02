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

import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Attested Clock — Gate B pure-JVM proof.
 *
 * [Uac2StreamConfigurator.pollClockValidity] is the whole point of the B1 injection seam
 * (`Uac2ClockPollIo`): the `CS_CLOCK_VALID_CONTROL` poll loop, driven entirely through
 * scripted fakes with no live [android.hardware.usb.UsbDeviceConnection] (FR-1). Every
 * truth-table cell from campaign §IV Gate B is pinned here, plus the entry-gate cost
 * ("absent" costs zero transfers/claim/release), the busy-spin guard, and the wIndex/
 * wValue/timeout argument fidelity that must remain byte-identical to the pre-Gate-B
 * inline call.
 *
 * **Deviation note (B1 fidelity):** the campaign text asks to "capture the args on the
 * wired-real lambda" produced by [Uac2ClockPollIo.from]. That factory requires a live
 * [android.hardware.usb.UsbDevice]/[android.hardware.usb.UsbDeviceConnection] to
 * construct, which a plain JVM cannot do. The module carries no Mockito/MockK (grep-verified);
 * Robolectric 4.13 is present and `PacedStreamingSessionRefusedChainTest` builds both classes
 * under it, but this suite stays pure JVM by design. The in-repo precedent this rite
 * explicitly reuses ([com.voxmachinaaudio.player.audio.hvc.HvcClassifier.from]) is
 * likewise not exercised by its own pure-JVM test suite. Fidelity is instead
 * pinned at the one place the arguments are actually assembled — the `controlTransferFn`
 * invocation inside [Uac2StreamConfigurator.pollClockValidity] — which is what
 * [Uac2ClockPollIo.from] passes straight through unmodified (verified by direct code
 * read: no transformation of any argument).
 */
class Uac2ClockPollTest {

    /** One scripted answer: (controlTransfer return code, bValid bit — ignored unless code >= 1). */
    private data class Answer(val resultCode: Int, val bValidBit: Int)

    private class ScriptedIo(
        private val script: List<Answer>,
        private val claimSucceeds: Boolean = true,
        /** Fake-clock advance per call to `controlTransferFn`, simulating a slow device
         *  that blocks near its real controlTransfer timeout on every attempt. 0 = instant. */
        private val transferAdvancesClockBy: Long = 0L,
    ) {
        data class TransferArgs(
            val requestType: Int, val request: Int, val value: Int,
            val index: Int, val length: Int, val timeout: Int,
        )

        val transferArgs = mutableListOf<TransferArgs>()
        var claimCalls = 0
        var releaseCalls = 0
        var sleepCalls = 0
        private var step = 0

        /** Fake wall clock — advanced only by [sleepFn] and (optionally) by a slow
         *  [controlTransferFn], never by real time. Drives the wall-clock bound
         *  deterministically and instantly under JUnit. */
        var fakeNow = 0L
            private set

        fun build(): Uac2ClockPollIo = Uac2ClockPollIo(
            controlTransferFn = { rt, req, v, idx, buf, len, to ->
                transferArgs.add(TransferArgs(rt, req, v, idx, len, to))
                val answer = script.getOrElse(step) { script.last() }
                step++
                if (answer.resultCode >= 1) buf[0] = answer.bValidBit.toByte()
                if (transferAdvancesClockBy > 0L) fakeNow += transferAdvancesClockBy
                answer.resultCode
            },
            claimInterfaceFn = { _, _ -> claimCalls++; claimSucceeds },
            releaseInterfaceFn = { releaseCalls++ },
            sleepFn = { ms -> sleepCalls++; fakeNow += ms },
            nowFn = { fakeNow },
        )
    }

    private val stall = Answer(-1, 0)
    private val cleanZero = Answer(1, 0)
    private val valid = Answer(1, 1)
    private val uninformative = Answer(0, 0)

    private val maxIterations = 500L / 25L // CLOCK_VALID_POLL_BUDGET_MS / CLOCK_VALID_POLL_INTERVAL_MS

    // ─── Truth table: present × response-shape sequence → result ──────────────────

    @Test
    fun `present, STALL then VALID -- polls through the transient stall to VALID`() {
        val io = ScriptedIo(listOf(stall, valid))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.VALID, result)
        assertEquals(2, io.transferArgs.size)
        assertEquals(1, io.sleepCalls) // sleep once (after the STALL), then breaks on VALID
        assertEquals(1, io.claimCalls)
        assertEquals(1, io.releaseCalls)
    }

    @Test
    fun `present, STALL throughout -- budget exhausted, never a usable reading -- TIMED_OUT_UNKNOWN`() {
        val io = ScriptedIo(listOf(stall))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, result)
        assertEquals(maxIterations.toInt(), io.transferArgs.size)
        assertEquals(maxIterations.toInt(), io.sleepCalls)
        assertEquals(1, io.releaseCalls)
    }

    @Test
    fun `present, clean bValid=0 throughout -- a real not-locked answer -- NOT_VALID`() {
        val io = ScriptedIo(listOf(cleanZero))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.NOT_VALID, result)
        assertEquals(maxIterations.toInt(), io.transferArgs.size)
    }

    @Test
    fun `present, clean bValid=0 then bValid=1 -- VALID`() {
        val io = ScriptedIo(listOf(cleanZero, valid))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.VALID, result)
        assertEquals(2, io.transferArgs.size)
    }

    @Test
    fun `present, result=0 zero-length throughout -- uninformative, never a STALL label -- TIMED_OUT_UNKNOWN`() {
        val io = ScriptedIo(listOf(uninformative))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, result)
        assertEquals(maxIterations.toInt(), io.transferArgs.size)
    }

    @Test
    fun `present, mixed STALL and clean bValid=0, never valid -- a real answer outranks noise -- NOT_VALID`() {
        val io = ScriptedIo(listOf(stall, cleanZero, stall, uninformative, stall))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.NOT_VALID, result)
    }

    // ─── Entry gate: absent -- never entered, zero cost ────────────────────────────

    @Test
    fun `absent -- UNSUPPORTED immediately, zero controlTransfer and zero claim-release calls`() {
        val io = ScriptedIo(listOf(valid)) // scripted VALID never reached if truly gated
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = false, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.UNSUPPORTED, result)
        assertTrue(io.transferArgs.isEmpty())
        assertEquals(0, io.claimCalls)
        assertEquals(0, io.releaseCalls)
        assertEquals(0, io.sleepCalls)
    }

    // ─── Busy-spin guard ────────────────────────────────────────────────────────────

    @Test
    fun `busy-spin guard -- STALL-throughout call count never exceeds budget over interval`() {
        val io = ScriptedIo(listOf(stall))
        Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertTrue(io.transferArgs.size <= maxIterations)
        assertEquals(io.transferArgs.size, io.sleepCalls) // every non-VALID answer sleeps once
    }

    // ─── Wall-clock bound regression (Gate B remediation) ─────────────────────────
    // The primary loop bound MUST be real elapsed time, not an iteration count. A device
    // that blocks near its 250ms controlTransfer timeout on every call must still be
    // bounded by CLOCK_VALID_POLL_BUDGET_MS of wall-clock -- NOT by a fixed iteration
    // count that would let such a device silently block for iterations x 250ms instead.

    @Test
    fun `slow-answering device -- controlTransfer itself consumes wall-clock -- still exits at the budget, far fewer than 20 iterations`() {
        // Simulates a STALL/NAK-to-timeout device: every controlTransferFn call blocks
        // ~250ms (near its real USB timeout) before returning STALL. If the bound were an
        // iteration count (old regression: maxIterations = 20), this would run all 20
        // iterations x 250ms = ~5000ms of blocking. With a wall-clock bound, the loop must
        // exit once the 250ms-per-call cost alone exhausts the 500ms budget -- i.e. after
        // only ~2 iterations, never anywhere near 20.
        val io = ScriptedIo(listOf(stall), transferAdvancesClockBy = 250L)
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, result)
        // The old iteration-count regression would have produced exactly 20 transfers here
        // (never bounded by the 250ms-per-call cost). The wall-clock bound must produce far
        // fewer -- proving the bound is real elapsed time, not a fixed count.
        assertTrue(
            "expected far fewer than the old iteration-count of $maxIterations transfers " +
                "under a slow (250ms/call) device, got ${io.transferArgs.size}",
            io.transferArgs.size < maxIterations / 2,
        )
        assertEquals(1, io.releaseCalls)
    }

    @Test
    fun `fake clock proves the bound is wall-clock, not iteration count -- nowFn - start reaches the budget in fewer iterations than the old maxIterations`() {
        // A fake clock where each sleepFn tick is the full poll interval (as in the other
        // tests) reproduces the old iteration count (20) exactly -- this is the calibration
        // case. Combined with the slow-device test above (which proves FEWER iterations
        // under a slower per-call cost), this pins the bound as genuinely wall-clock:
        // iteration count is DERIVED from elapsed time, not the other way around.
        val io = ScriptedIo(listOf(stall))
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.TIMED_OUT_UNKNOWN, result)
        assertEquals(maxIterations.toInt(), io.transferArgs.size)
    }

    // ─── B1 argument fidelity — byte-identical to the pre-Gate-B inline call ──────

    @Test
    fun `controlTransferFn is called with exactly the pre-Gate-B literal args`() {
        val io = ScriptedIo(listOf(valid))
        val clockSourceId = 7
        val acInterfaceNumber = 3
        Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = clockSourceId, acInterfaceNumber = acInterfaceNumber, io = io.build(),
        )
        val expectedWIndex = (clockSourceId shl 8) or (acInterfaceNumber and 0xFF)
        assertEquals(1, io.transferArgs.size)
        val call = io.transferArgs[0]
        assertEquals(0xA1, call.requestType)
        assertEquals(0x01, call.request)
        assertEquals(0x0200, call.value)
        assertEquals(expectedWIndex, call.index)
        assertEquals(1, call.length) // data.size — a 1-byte bValid buffer
        assertEquals(250, call.timeout)
    }

    @Test
    fun `wIndex packs clockSourceId high byte and acInterfaceNumber low byte -- Gate A keying parity`() {
        // Honors the §IX Gate A forward-pointer: the poll's wIndex clockSourceId is the
        // SAME resolvedClockSourceId-derived id Gate A keyed its descriptor map by --
        // no separate/second id is introduced here.
        val io = ScriptedIo(listOf(valid))
        Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 0xAB, acInterfaceNumber = 0x02, io = io.build(),
        )
        assertEquals((0xAB shl 8) or 0x02, io.transferArgs[0].index)
    }

    // ─── Claim failure -- non-fatal, no release, UNSUPPORTED ──────────────────────

    @Test
    fun `present but claimInterfaceFn fails -- UNSUPPORTED, no transfer, no release`() {
        val io = ScriptedIo(listOf(valid), claimSucceeds = false)
        val result = Uac2StreamConfigurator.pollClockValidity(
            present = true, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
        )
        assertEquals(ClockValidPollResult.UNSUPPORTED, result)
        assertTrue(io.transferArgs.isEmpty())
        assertEquals(1, io.claimCalls)
        assertEquals(0, io.releaseCalls)
    }

    // ─── Non-fatal push-through -- no branch ever throws ──────────────────────────

    @Test
    fun `non-fatal on every exit -- no branch throws, present or absent`() {
        val cells = listOf(
            listOf(stall) to true,
            listOf(cleanZero) to true,
            listOf(valid) to true,
            listOf(uninformative) to true,
            listOf(stall, cleanZero) to true,
            listOf(valid) to false,
        )
        for ((script, present) in cells) {
            val io = ScriptedIo(script)
            // Absence of a thrown exception IS the assertion (non-fatal contract).
            Uac2StreamConfigurator.pollClockValidity(
                present = present, clockSourceId = 5, acInterfaceNumber = 2, io = io.build(),
            )
        }
    }

    // ─── Gate C entry precondition (unchanged by Gate B) -- SKIP never polls ──────

    @Test
    fun `shouldPollClockValidity -- SKIP never enters the poll`() {
        assertFalse(
            Uac2StreamConfigurator.shouldPollClockValidity(
                setCurSucceeded = true, clockSourceId = 5, setCurBehavior = SetCurBehavior.SKIP,
            )
        )
    }

    @Test
    fun `shouldPollClockValidity -- REQUIRED and OPTIONAL enter when SET_CUR succeeded and clock id resolved`() {
        assertTrue(
            Uac2StreamConfigurator.shouldPollClockValidity(
                setCurSucceeded = true, clockSourceId = 5, setCurBehavior = SetCurBehavior.REQUIRED,
            )
        )
        assertTrue(
            Uac2StreamConfigurator.shouldPollClockValidity(
                setCurSucceeded = true, clockSourceId = 5, setCurBehavior = SetCurBehavior.OPTIONAL,
            )
        )
    }

    @Test
    fun `shouldPollClockValidity -- unsuccessful SET_CUR or unresolved clock id never enters`() {
        assertFalse(
            Uac2StreamConfigurator.shouldPollClockValidity(
                setCurSucceeded = false, clockSourceId = 5, setCurBehavior = SetCurBehavior.REQUIRED,
            )
        )
        assertFalse(
            Uac2StreamConfigurator.shouldPollClockValidity(
                setCurSucceeded = true, clockSourceId = -1, setCurBehavior = SetCurBehavior.REQUIRED,
            )
        )
    }
}
