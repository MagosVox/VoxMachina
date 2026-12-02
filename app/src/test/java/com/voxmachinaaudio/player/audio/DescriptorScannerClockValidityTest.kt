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

import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate A — Rite of the Attested Clock: pure-JVM byte-parse witnesses for the UAC2
 * Clock Source descriptor's Clock Validity Control (`CS_CLOCK_VALID_CONTROL`, selector
 * 0x02) presence code, D3:D2 of `bmControls` (`offset+5`).
 *
 * Exercises the production parse path via [DescriptorScanner.parseClockValidityForTest]
 * (the test seam over the private `parseRawDescriptors`), resolves the driving clock
 * entity against the REAL [ClockTopology] the seam returns (built by the same
 * `ParseResult.toClockTopology()` `assemble()` calls), and asserts the witnessed presence
 * via the REAL [DescriptorScanner.resolveClockValidityControl] — the same function the
 * production `assemble()` DescriptorProfile construction site calls. No hand-built
 * [ClockTopology] and no hand-copied `?:` resolution expression: the regression guard
 * drives the original production wiring end-to-end, not a reimplementation of it.
 *
 * No Android instrumentation, no mock framework — raw descriptor bytes are hand-built
 * per UAC2 Table 4-6.
 */
class DescriptorScannerClockValidityTest {

    // ---- Descriptor builders (UAC2 byte layout) ----

    /** Standard AC interface descriptor (bDescriptorType 0x04, class=AUDIO, subclass=AUDIO_CONTROL). */
    private fun acInterface(ifaceNum: Int = 0, alt: Int = 0): ByteArray = byteArrayOf(
        9, 0x04,
        ifaceNum.toByte(), alt.toByte(),
        0x00,        // bNumEndpoints
        0x01,        // bInterfaceClass = AUDIO
        0x01,        // bInterfaceSubclass = AUDIO_CONTROL
        0x00, 0x00,  // bInterfaceProtocol, iInterface
    )

    /** CS_INTERFACE AC HEADER (0x24 / subtype 0x01) — declares bcdADC = UAC2 (0x0200). */
    private fun header(version: Int = 0x0200): ByteArray = byteArrayOf(
        9, 0x24, 0x01,
        (version and 0xFF).toByte(), ((version shr 8) and 0xFF).toByte(),
        0x00, 0x00, // wTotalLength (unused by this parse branch)
        0x01,       // bInCollection
        0x00,       // baInterfaceNr(1)
    )

    /**
     * CS_INTERFACE CLOCK_SOURCE (0x24 / subtype 0x0A), UAC2 Table 4-6:
     * `[0]bLength [1]bDescriptorType [2]bDescriptorSubtype [3]bClockID [4]bmAttributes
     *  [5]bmControls [6]bAssocTerminal [7]iClockSource`. `bLength` spec-fixed at 8.
     *
     * [declaredLength] lets tests build non-conformant (`!= 8`) descriptors while keeping
     * the byte array's actual size consistent with the declared `bLength` (so the walk
     * advances correctly to whatever follows).
     */
    private fun clockSource(csId: Int, bmControls: Int, declaredLength: Int = 8): ByteArray {
        val full = byteArrayOf(
            8, 0x24, 0x0A,
            csId.toByte(),
            0x00,              // bmAttributes
            bmControls.toByte(),
            0x00,              // bAssocTerminal
            0x00,              // iClockSource
        )
        return if (declaredLength == 8) {
            full
        } else {
            full.copyOf(declaredLength).also { it[0] = declaredLength.toByte() }
        }
    }

    /**
     * CS_INTERFACE OUTPUT_TERMINAL (0x24 / subtype 0x03), 9-byte UAC2 shape carrying the
     * clock-entity link at `offset+8` (`bCSourceID`) — the field
     * [DescriptorScanner]'s `CS_AC_OUTPUT_TERMINAL` branch reads into `terminalClockLinks`.
     */
    private fun outputTerminal(terminalId: Int, clockEntityId: Int): ByteArray = byteArrayOf(
        9, 0x24, 0x03,
        terminalId.toByte(),
        0x01, 0x03,  // wTerminalType = 0x0301 (speaker)
        0x00,        // bAssocTerminal
        0x00,        // bSourceID
        clockEntityId.toByte(),
    )

    /** CS_INTERFACE CLOCK_SELECTOR (0x24 / subtype 0x0B) — pins in order, index 0 preferred. */
    private fun clockSelector(selectorId: Int, pins: List<Int>): ByteArray {
        val head = byteArrayOf((5 + pins.size).toByte(), 0x24, 0x0B, selectorId.toByte(), pins.size.toByte())
        return head + pins.map { it.toByte() }.toByteArray()
    }

    private fun parse(vararg parts: ByteArray) =
        DescriptorScanner.parseClockValidityForTest(parts.reduce { a, b -> a + b })

    // ---- Direct clock-source cases ----

    @Test
    fun `present read-only D3D2 = 01 resolves READ_ONLY on the driving clock entity`() {
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x04), // D3:D2 = 01 -> READ_ONLY
            outputTerminal(terminalId = 6, clockEntityId = 4),
        )

        assertEquals(ControlPresence.READ_ONLY, parsed.clockValidityControls[4])

        val resolved = ClockTopologyResolver.resolve(terminalLink = 6, topology = parsed.topology)
        assertEquals(4, resolved.clockSourceId)

        val presence = DescriptorScanner.resolveClockValidityControl(
            resolved.clockSourceId,
            parsed.clockValidityControls,
        )
        assertEquals(ControlPresence.READ_ONLY, presence)
    }

    @Test
    fun `absent D3D2 = 00 resolves ABSENT on the driving clock entity`() {
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x00), // D3:D2 = 00 -> ABSENT
            outputTerminal(terminalId = 6, clockEntityId = 4),
        )

        assertEquals(ControlPresence.ABSENT, parsed.clockValidityControls[4])

        val resolved = ClockTopologyResolver.resolve(terminalLink = 6, topology = parsed.topology)
        assertEquals(4, resolved.clockSourceId)

        val presence = DescriptorScanner.resolveClockValidityControl(
            resolved.clockSourceId,
            parsed.clockValidityControls,
        )
        assertEquals(ControlPresence.ABSENT, presence)
    }

    @Test
    fun `host-programmable D3D2 = 11 is spec-illegal but treated as present, not dropped`() {
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x0C), // D3:D2 = 11 -> HOST_PROGRAMMABLE
        )

        assertEquals(ControlPresence.HOST_PROGRAMMABLE, parsed.clockValidityControls[4])
        // Consumption collapse (Gate B): present = != ABSENT.
        assertTrue(parsed.clockValidityControls[4] != ControlPresence.ABSENT)
    }

    @Test
    fun `reserved D3D2 = 10 is treated as ABSENT, matching the FeatureUnitParser catch-all`() {
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x08), // D3:D2 = 10 -> reserved/illegal -> ABSENT
        )

        assertEquals(ControlPresence.ABSENT, parsed.clockValidityControls[4])
    }

    @Test
    fun `short descriptor (bLength less than 6) does not crash and defaults ABSENT`() {
        // bLength=5: no bmControls byte at offset+5 is safely within bounds for this
        // fixture, but the guard (length >= 6) must still refuse to read it as this
        // entity's Clock Validity Control.
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x04, declaredLength = 5),
            outputTerminal(terminalId = 6, clockEntityId = 4),
        )

        // No entry stored for csId=4 — the resolution site's `?: ABSENT` default applies.
        assertNull(parsed.clockValidityControls[4])

        val resolved = ClockTopologyResolver.resolve(terminalLink = 6, topology = parsed.topology)
        assertEquals(4, resolved.clockSourceId)

        val presence = DescriptorScanner.resolveClockValidityControl(
            resolved.clockSourceId,
            parsed.clockValidityControls,
        )
        assertEquals(ControlPresence.ABSENT, presence)
    }

    @Test
    fun `bLength different from 8 parses the field AND emits a tolerant log line`() {
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 4, bmControls = 0x04, declaredLength = 7), // D3:D2=01, non-conformant length
        )

        // The field is still parsed (length >= 6 satisfied).
        assertEquals(ControlPresence.READ_ONLY, parsed.clockValidityControls[4])

        // A log line notes the non-conformant bLength — logged, not rejected.
        val logged = parsed.logLines.any {
            it.contains("CLOCK_SOURCE") && it.contains("bLength=7") && it.contains("!= 8")
        }
        assertTrue("Expected a tolerant log line for bLength != 8, got: ${parsed.logLines}", logged)
    }

    // ---- Multi-clock-source selector topology (P1 regression, pinned) ----

    @Test
    fun `multi-clock-source selector topology witnesses the RESOLVED entity, not the descriptor-order-first one`() {
        // Two CS_AC_CLOCK_SOURCE entities behind a CLOCK_SELECTOR:
        //   csId=10 (descriptor-order-first) -> ABSENT
        //   csId=11 (selector's chosen/first child, index 0) -> PRESENT (READ_ONLY)
        // The output terminal links to the SELECTOR (id=20), whose pin list puts csId=11
        // first (first-child preference in ClockTopologyResolver). The resolved entity
        // must be 11, and its validity control (READ_ONLY) must be witnessed — never
        // csId=10's ABSENT, even though 10 was declared earlier in the byte stream.
        val parsed = parse(
            acInterface(),
            header(),
            clockSource(csId = 10, bmControls = 0x00),        // ABSENT, declared FIRST
            clockSource(csId = 11, bmControls = 0x04),        // READ_ONLY (PRESENT)
            clockSelector(selectorId = 20, pins = listOf(11, 10)), // first child = 11
            outputTerminal(terminalId = 6, clockEntityId = 20),
        )

        assertEquals(ControlPresence.ABSENT, parsed.clockValidityControls[10])
        assertEquals(ControlPresence.READ_ONLY, parsed.clockValidityControls[11])

        val resolved = ClockTopologyResolver.resolve(terminalLink = 6, topology = parsed.topology)

        // The resolver must land on the first-preferred child (11), not the
        // descriptor-order-first entity (10).
        assertEquals(11, resolved.clockSourceId)

        val presence = DescriptorScanner.resolveClockValidityControl(
            resolved.clockSourceId,
            parsed.clockValidityControls,
        )
        assertEquals(
            "The resolved entity (11) must witness READ_ONLY — never entity 10's ABSENT",
            ControlPresence.READ_ONLY,
            presence,
        )
    }
}
