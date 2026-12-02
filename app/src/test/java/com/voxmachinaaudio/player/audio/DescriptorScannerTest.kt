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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 (Rite of the Ancient Voice Coda, Gate 1) — Phase-1 byte-parse witnesses for the
 * two new descriptor fields (two documents):
 *  - class-specific AS endpoint descriptor `bmAttributes` D0 → [endpointSamplingFreqControl]
 *    (USB Audio 1.0 §4.6.1.2, Table 4-21)
 *  - Format Type `bSamFreqType==0` continuous bounds → [continuousRange] (null when discrete)
 *    (USB Audio Data Formats 1.0 §2.2.5, Table 2-2)
 *
 * Exercises the production parse path via [DescriptorScanner.parseEndpointControlsForTest]
 * (the test seam over the private `parseRawDescriptors`). No Android instrumentation, no
 * mock framework — raw descriptor bytes are hand-built per the USB Audio 1.0 layout.
 */
class DescriptorScannerTest {

    // ---- Descriptor builders (USB Audio 1.0 byte layout) ----

    /** Standard interface descriptor (bDescriptorType 0x04). */
    private fun asInterface(ifaceNum: Int, alt: Int): ByteArray = byteArrayOf(
        9, 0x04,
        ifaceNum.toByte(), alt.toByte(),
        1,                    // bNumEndpoints
        0x01,                 // bInterfaceClass = AUDIO
        0x02,                 // bInterfaceSubclass = AUDIO_STREAMING
        0x00, 0x00,           // bInterfaceProtocol, iInterface
    )

    /** CS_INTERFACE AS_FORMAT_TYPE (0x24 / subtype 0x02) — UAC1 discrete. */
    private fun formatTypeDiscrete(rates: List<Int>, ch: Int = 2, sub: Int = 2, bits: Int = 16): ByteArray {
        val head = byteArrayOf(
            (8 + rates.size * 3).toByte(), 0x24, 0x02,
            0x01,                 // bFormatType = TYPE_I
            ch.toByte(), sub.toByte(), bits.toByte(),
            rates.size.toByte(),  // bSamFreqType = N (discrete)
        )
        val rateBytes = rates.flatMap { r ->
            listOf((r and 0xFF).toByte(), ((r shr 8) and 0xFF).toByte(), ((r shr 16) and 0xFF).toByte())
        }
        return head + rateBytes.toByteArray()
    }

    /** CS_INTERFACE AS_FORMAT_TYPE (0x24 / subtype 0x02) — UAC1 continuous [min,max]. */
    private fun formatTypeContinuous(min: Int, max: Int, ch: Int = 2, sub: Int = 2, bits: Int = 16): ByteArray =
        byteArrayOf(
            14, 0x24, 0x02,
            0x01, ch.toByte(), sub.toByte(), bits.toByte(),
            0x00,                 // bSamFreqType = 0 (continuous)
            (min and 0xFF).toByte(), ((min shr 8) and 0xFF).toByte(), ((min shr 16) and 0xFF).toByte(),
            (max and 0xFF).toByte(), ((max shr 8) and 0xFF).toByte(), ((max shr 16) and 0xFF).toByte(),
        )

    /** Standard endpoint descriptor (0x05) — present so the CS_ENDPOINT follows it in-block. */
    private fun stdEndpoint(): ByteArray = byteArrayOf(
        7, 0x05, 0x01.toByte(), 0x05, 0x00, 0x01, 0x01,
    )

    /** CS_ENDPOINT EP_GENERAL (0x25 / subtype 0x01) with bmAttributes. */
    private fun csEndpoint(bmAttributes: Int): ByteArray = byteArrayOf(
        7, 0x25, 0x01, bmAttributes.toByte(), 0x00, 0x00, 0x00,
    )

    private fun parse(vararg parts: ByteArray) =
        DescriptorScanner.parseEndpointControlsForTest(parts.reduce { a, b -> a + b })

    // ---- D0 (endpointSamplingFreqControl) ----

    @Test
    fun `D0 set yields endpointSamplingFreqControl true`() {
        val parsed = parse(
            asInterface(1, 1),
            formatTypeDiscrete(listOf(44100, 48000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x01), // D0 = UAC_EP_CS_ATTR_SAMPLE_RATE
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertTrue("D0 set must yield endpointSamplingFreqControl=true", alt.endpointSamplingFreqControl)
    }

    @Test
    fun `D0 clear yields endpointSamplingFreqControl false`() {
        val parsed = parse(
            asInterface(1, 1),
            formatTypeDiscrete(listOf(48000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x00), // D0 clear
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertFalse("D0 clear must yield endpointSamplingFreqControl=false", alt.endpointSamplingFreqControl)
    }

    @Test
    fun `D0 set among higher bits still yields true`() {
        val parsed = parse(
            asInterface(2, 3),
            formatTypeDiscrete(listOf(96000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x81), // D0 set + D7 set
        )
        val alt = parsed.single { it.interfaceNumber == 2 && it.alternateSetting == 3 }
        assertTrue(alt.endpointSamplingFreqControl)
    }

    @Test
    fun `per-alt D0 correlation attributes each alt independently`() {
        // Two alt settings on the SAME interface: alt 1 declares D0 SET, alt 2 D0 CLEAR.
        // Witnesses that the per-alt AltKey(interface, altSetting) correlation attributes
        // D0 to the correct alt (the doc's highest-declared parse risk) — a single blob
        // with both alts back-to-back must NOT leak alt 1's D0 onto alt 2 or vice versa.
        val parsed = parse(
            asInterface(1, 1),
            formatTypeDiscrete(listOf(44100, 48000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x01), // alt 1: D0 SET
            asInterface(1, 2),
            formatTypeDiscrete(listOf(48000, 96000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x00), // alt 2: D0 CLEAR
        )
        val alt1 = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        val alt2 = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 2 }
        assertTrue("alt 1 (D0 set) must yield endpointSamplingFreqControl=true", alt1.endpointSamplingFreqControl)
        assertFalse("alt 2 (D0 clear) must yield endpointSamplingFreqControl=false", alt2.endpointSamplingFreqControl)
    }

    @Test
    fun `absent CS_ENDPOINT yields endpointSamplingFreqControl false`() {
        val parsed = parse(
            asInterface(1, 1),
            formatTypeDiscrete(listOf(48000)),
            stdEndpoint(),
            // no 0x25 descriptor
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertFalse(alt.endpointSamplingFreqControl)
    }

    // ---- continuousRange (bSamFreqType) ----

    @Test
    fun `bSamFreqType 0 populates continuousRange with raw bounds`() {
        val parsed = parse(
            asInterface(1, 1),
            formatTypeContinuous(min = 44100, max = 192000),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x01),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertEquals(44100..192000, alt.continuousRange)
    }

    @Test
    fun `continuousRange preserves non-canonical bounds`() {
        // 50000..176399 are non-canonical; the raw bounds must survive verbatim
        // (the canonical expansion is a separate UI concern on sampleRates).
        val parsed = parse(
            asInterface(1, 1),
            formatTypeContinuous(min = 50000, max = 176399),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x01),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertEquals(50000..176399, alt.continuousRange)
    }

    @Test
    fun `bSamFreqType greater than 0 yields null continuousRange`() {
        val parsed = parse(
            asInterface(1, 1),
            formatTypeDiscrete(listOf(44100, 48000, 96000)),
            stdEndpoint(),
            csEndpoint(bmAttributes = 0x01),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertNull("Discrete alt must have null continuousRange", alt.continuousRange)
    }

    // ---- Rite of the Reported Rate, G2: sink terminal type (Output Terminal wTerminalType) and Pitch (D1) ----
    //
    // Descriptor builders. UAC1 byte layouts per USB Audio 1.0 Tables 4-2 .. 4-7 and 4-21; the
    // UAC2 layouts per USB Audio 2.0 Tables 4-9 and 4-10 (offsets read from the in-repo extractions
    // memory/reference_uac1_spec_audio10_extracted.txt and reference_uac2_spec_Audio2_2025_extracted.txt).

    /** Standard interface descriptor of the AudioControl interface (class AUDIO, subclass 1). */
    private fun acInterface(ifaceNum: Int): ByteArray = byteArrayOf(
        9, 0x04, ifaceNum.toByte(), 0, 0, 0x01, 0x01, 0x00, 0x00,
    )

    /** CS_INTERFACE HEADER (0x24 / 0x01); bcdADC selects the spec version the scanner records. */
    private fun acHeader(bcdAdc: Int): ByteArray = byteArrayOf(
        9, 0x24, 0x01, (bcdAdc and 0xFF).toByte(), ((bcdAdc shr 8) and 0xFF).toByte(), 0, 0, 1, 1,
    )

    /** UAC1 Input Terminal (Table 4-3), 12 bytes. */
    private fun inputTerminal1(id: Int, type: Int = 0x0101): ByteArray = byteArrayOf(
        12, 0x24, 0x02, id.toByte(), (type and 0xFF).toByte(), ((type shr 8) and 0xFF).toByte(),
        0, 2, 0x03, 0x00, 0, 0,
    )

    /** UAC1 Output Terminal (Table 4-4), 9 bytes: wTerminalType at byte 4, bSourceID at byte 7. */
    private fun outputTerminal1(id: Int, type: Int, source: Int): ByteArray = byteArrayOf(
        9, 0x24, 0x03, id.toByte(), (type and 0xFF).toByte(), ((type shr 8) and 0xFF).toByte(),
        0, source.toByte(), 0,
    )

    /** UAC1 Feature Unit (Table 4-7): bSourceID at byte 4, one control byte per channel (master + 2). */
    private fun featureUnit1(id: Int, source: Int): ByteArray = byteArrayOf(
        13, 0x24, 0x06, id.toByte(), source.toByte(), 1, 0, 0, 0, 0, 0, 0, 0,
    )

    /** UAC1 Mixer Unit (Table 4-5) with two input pins: bNrInPins at byte 4, baSourceID from byte 5. */
    private fun mixerUnit1(id: Int, source1: Int, source2: Int): ByteArray = byteArrayOf(
        13, 0x24, 0x04, id.toByte(), 2, source1.toByte(), source2.toByte(), 2, 0x03, 0x00, 0, 0, 0,
    )

    /** UAC1 AS_GENERAL (0x24 / 0x01): bTerminalLink at byte 3. */
    private fun asGeneral1(terminalLink: Int): ByteArray = byteArrayOf(
        7, 0x24, 0x01, terminalLink.toByte(), 1, 0x01, 0x00,
    )

    /** UAC2 Input Terminal (Table 4-9), 17 bytes. */
    private fun inputTerminal2(id: Int, clock: Int): ByteArray = byteArrayOf(
        17, 0x24, 0x02, id.toByte(), 0x01, 0x01, 0, clock.toByte(), 2, 0x03, 0, 0, 0, 0, 0, 0, 0,
    )

    /** UAC2 Output Terminal (Table 4-10), 12 bytes: wTerminalType at byte 4, bSourceID at byte 7. */
    private fun outputTerminal2(id: Int, type: Int, source: Int, clock: Int): ByteArray = byteArrayOf(
        12, 0x24, 0x03, id.toByte(), (type and 0xFF).toByte(), ((type shr 8) and 0xFF).toByte(),
        0, source.toByte(), clock.toByte(), 0, 0, 0,
    )

    /** UAC2 AS_GENERAL (Table 4-27), 16 bytes: bTerminalLink at byte 3. */
    private fun asGeneral2(terminalLink: Int): ByteArray = byteArrayOf(
        16, 0x24, 0x01, terminalLink.toByte(), 0, 0x01, 0x01, 0, 0, 0, 2, 0x03, 0, 0, 0, 0,
    )

    /** UAC2 CS_ENDPOINT EP_GENERAL (Table 4-34), 8 bytes: bmAttributes at byte 3, bmControls at byte 4. */
    private fun csEndpoint2(bmAttributes: Int): ByteArray = byteArrayOf(
        8, 0x25, 0x01, bmAttributes.toByte(), 0, 0, 0, 0,
    )

    /**
     * TA1: a UAC1 blob with an Input Terminal (id 1), a Feature Unit (id 2, fed by 1) and an
     *   Output Terminal (id 3, type 0x0605, fed by 2); an alt whose `bTerminalLink` is 1 and whose
     *   class-specific endpoint `bmAttributes` is 0x03 (D0 and D1 set). Asserts that the parse
     *   resolves the alt's terminal type to 0x0605 (the type of the Output Terminal two hops
     *   downstream of the linked Input Terminal), that Pitch Control is true and that Sampling
     *   Frequency Control is still true.
     * TA2: a listener's exported report names the kind of output the DAC declares for the stream
     *   (here an S/PDIF output) and whether the stream's pitch control is declared, instead of
     *   leaving both blank; no playback behaviour changes with either.
     * TA3: USB Audio 1.0 Table 4-4 (`memory/reference_uac1_spec_audio10_extracted.txt:1948`,
     *   wTerminalType at byte 4) and Table 4-21 (`:3480`, D0 sampling frequency, D1 pitch);
     *   INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`, dossier only).
     */
    @Test
    fun `an alt linked to the input terminal resolves the type of the output terminal it feeds and reads D1`() {
        val parsed = parse(
            acInterface(0), acHeader(0x0100),
            inputTerminal1(1), featureUnit1(2, source = 1), outputTerminal1(3, type = 0x0605, source = 2),
            asInterface(1, 1), asGeneral1(terminalLink = 1),
            formatTypeDiscrete(listOf(44100, 48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x03),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertEquals(0x0605, alt.terminalType)
        assertTrue("D1 set must yield pitchControl=true", alt.pitchControl)
        assertTrue("D0 is still read beside D1", alt.endpointSamplingFreqControl)
    }

    /**
     * TA1: a UAC1 blob with no Audio Control descriptors at all, an alt linked to terminal 1 and
     *   a class-specific endpoint `bmAttributes` of 0x01 (D0 set, D1 clear). Asserts the alt's
     *   terminal type is null (no Output Terminal can be reached) and Pitch Control is false.
     * TA2: when a DAC's descriptors do not say what its output is, the exported report shows the
     *   field as absent rather than inventing a kind of output; nothing about playback changes.
     * TA3: `diag.X1` (`Doctrine/diagnostic_surface_charter.md:158`, absence is named, not elided)
     *   and INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`).
     */
    @Test
    fun `an alt with no reachable output terminal and D1 clear yields a null terminal type and pitch false`() {
        val parsed = parse(
            asInterface(1, 1), asGeneral1(terminalLink = 1),
            formatTypeDiscrete(listOf(48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x01),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertNull(alt.terminalType)
        assertFalse(alt.pitchControl)
        assertTrue(alt.endpointSamplingFreqControl)
    }

    /**
     * TA1: a UAC1 blob with two Input Terminals, each feeding its own Output Terminal (1 -> 3 of
     *   type 0x0301, 2 -> 4 of type 0x0605), and two alts on two interfaces linked to terminals 1
     *   and 2. Asserts each alt resolves the type of ITS OWN Output Terminal (0x0301 and 0x0605),
     *   not the type of the first or last one in the descriptor.
     * TA2: on a DAC with two outputs, the report states for each stream the output it actually
     *   feeds, so a listener is not told that a stream to the speaker output goes to the digital one.
     * TA3: USB Audio 1.0 Table 4-4 (`memory/reference_uac1_spec_audio10_extracted.txt:1948`,
     *   bSourceID at byte 7 connects the Output Terminal upstream) and INV-RR-2.1
     *   (`memory/completed/campaign_rite_of_the_reported_rate.md:148`).
     */
    @Test
    fun `two terminal chains resolve each alt to its own output terminal type`() {
        val parsed = parse(
            acInterface(0), acHeader(0x0100),
            inputTerminal1(1), inputTerminal1(2),
            outputTerminal1(3, type = 0x0301, source = 1), outputTerminal1(4, type = 0x0605, source = 2),
            asInterface(1, 1), asGeneral1(terminalLink = 1), formatTypeDiscrete(listOf(48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x01),
            asInterface(2, 1), asGeneral1(terminalLink = 2), formatTypeDiscrete(listOf(48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x01),
        )
        assertEquals(0x0301, parsed.single { it.interfaceNumber == 1 }.terminalType)
        assertEquals(0x0605, parsed.single { it.interfaceNumber == 2 }.terminalType)
    }

    /**
     * TA1: a UAC1 blob in which two Input Terminals (ids 1 and 2) feed a Mixer Unit (id 5, pins 1 and 2) that
     *   feeds two Output Terminals of DIFFERENT types (0x0301 and 0x0605); an alt linked to
     *   terminal 1. Asserts the terminal type is null (the scanner states no choice among two types).
     *   A second blob with two Output Terminals of the SAME type asserts that type.
     * TA2: when a DAC's stream feeds two different outputs, the report shows no single output type
     *   for it rather than naming one of them as though it were the only one.
     * TA3: INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`) and `diag.X1`
     *   (`Doctrine/diagnostic_surface_charter.md:158`).
     */
    @Test
    fun `output terminals of two different types downstream of one alt yield null, of one type yield that type`() {
        val differing = parse(
            acInterface(0), acHeader(0x0100),
            inputTerminal1(1), inputTerminal1(2), mixerUnit1(5, source1 = 1, source2 = 2),
            outputTerminal1(3, type = 0x0301, source = 5), outputTerminal1(4, type = 0x0605, source = 5),
            asInterface(1, 1), asGeneral1(terminalLink = 1), formatTypeDiscrete(listOf(48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x01),
        )
        assertNull(differing.single().terminalType)
        val same = parse(
            acInterface(0), acHeader(0x0100),
            inputTerminal1(1), inputTerminal1(2), mixerUnit1(5, source1 = 1, source2 = 2),
            outputTerminal1(3, type = 0x0605, source = 5), outputTerminal1(4, type = 0x0605, source = 5),
            asInterface(1, 1), asGeneral1(terminalLink = 1), formatTypeDiscrete(listOf(48000)),
            stdEndpoint(), csEndpoint(bmAttributes = 0x01),
        )
        assertEquals(0x0605, same.single().terminalType)
    }

    /**
     * TA1: calls the pure walk `resolveSinkTerminalType` with a unit graph that contains a cycle
     *   (2 fed by 3, 3 fed by 2) and an Output Terminal fed by that cycle; asserts it returns null
     *   and terminates. Also asserts a null linked terminal yields null.
     * TA2: a DAC whose descriptors are malformed in this way still opens and plays; the report
     *   shows the output kind as absent.
     * TA3: INV-RR-2.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:148`); the walk's
     *   cycle safety is local (no governing text).
     */
    @Test
    fun `a cyclic unit graph terminates and yields null`() {
        val types = mapOf(9 to 0x0605)
        val sources = mapOf(9 to listOf(2), 2 to listOf(3), 3 to listOf(2))
        assertNull(DescriptorScanner.resolveSinkTerminalType(1, types, sources))
        assertNull(DescriptorScanner.resolveSinkTerminalType(null, types, sources))
    }

    /**
     * TA1: a UAC2 blob (header bcdADC 0x0200) with Input Terminal 1, Output Terminal 3 (type 0x0605,
     *   source 1) and an alt linked to 1 whose class-specific endpoint has `bmAttributes` 0x03.
     *   Asserts the terminal type is 0x0605 (the UAC2 Output Terminal carries the same offsets) and
     *   that Pitch Control is FALSE (under UAC2 that bit is reserved, so it is not read as Pitch),
     *   while D0 keeps its existing reading.
     * TA2: on a UAC2 DAC the report states the declared output kind and does not claim a pitch
     *   control that the descriptor layout does not carry in that position.
     * TA3: USB Audio 2.0 Table 4-10 (`memory/reference_uac2_spec_Audio2_2025_extracted.txt:2292`,
     *   wTerminalType at byte 4, bSourceID at byte 7) and INV-RR-2.1
     *   (`memory/completed/campaign_rite_of_the_reported_rate.md:148`).
     */
    @Test
    fun `a UAC2 output terminal type is read at the same offset and the reserved D1 bit is not read as pitch`() {
        val parsed = parse(
            acInterface(0), acHeader(0x0200),
            inputTerminal2(1, clock = 9), outputTerminal2(3, type = 0x0605, source = 1, clock = 9),
            asInterface(1, 1), asGeneral2(terminalLink = 1),
            csEndpoint2(bmAttributes = 0x03),
        )
        val alt = parsed.single { it.interfaceNumber == 1 && it.alternateSetting == 1 }
        assertEquals(0x0605, alt.terminalType)
        assertFalse("under UAC2 D1 is reserved and is not Pitch Control", alt.pitchControl)
        assertTrue(alt.endpointSamplingFreqControl)
    }
}
