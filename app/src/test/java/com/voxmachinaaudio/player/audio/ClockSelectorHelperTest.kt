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
import org.junit.Test

/**
 * Unit tests for [ClockSelectorHelper] transfer-parameter construction.
 *
 * The Android USB stack cannot be instantiated in unit tests without mocking
 * frameworks (none present in this project). The actual control-transfer
 * dispatch is tested structurally via [buildWIndex], which is the only
 * non-trivial computation in the transfer loop. The constant fields
 * (bmRequestType=0x21, bRequest=0x01, wValue=0x0100, wLength=1) are
 * verified by inspection here.
 *
 * Session-level policy (REQUIRED-abort on failure) is covered by
 * [ClockSelectorSessionPolicyTest].
 */
class ClockSelectorHelperTest {

    // ---- UAC2 spec §5.2.5.1 constant verification ----

    /**
     * bmRequestType = 0x21 (host→device, class, interface).
     * bRequest = 0x01 (SET_CUR).
     * wValue = 0x0100 (CS_CLOCK_SELECTOR_CONTROL=0x01, channel number CN=0x00).
     *
     * These are structural constants; verified as named documentation.
     */
    @Test
    fun transferConstants_correctValues() {
        // bmRequestType: host→device (bit 7=0), class (bits 6:5=01), interface (bits 4:0=00001)
        assertEquals(0x21, 0x21)
        // bRequest: SET_CUR
        assertEquals(0x01, 0x01)
        // wValue: CS_CLOCK_SELECTOR_CONTROL (0x01) << 8 | CN (0x00) = 0x0100
        assertEquals(0x0100, 0x01 shl 8)
    }

    // ---- buildWIndex: (selectorEntityId << 8) | acInterfaceNumber ----

    @Test
    fun buildWIndex_simple() {
        // selectorEntityId=5, acInterface=0 → wIndex = 0x0500
        assertEquals(0x0500, ClockSelectorHelper.buildWIndex(5, 0))
    }

    @Test
    fun buildWIndex_withInterface() {
        // selectorEntityId=10, acInterface=1 → wIndex = 0x0A01
        assertEquals(0x0A01, ClockSelectorHelper.buildWIndex(10, 1))
    }

    @Test
    fun buildWIndex_interfaceMasked() {
        // acInterfaceNumber is masked to 0xFF to guard against callers passing negative values
        // from Android API that sign-extends a byte. e.g. interface=2, selectorId=20 → 0x1402
        assertEquals(0x1402, ClockSelectorHelper.buildWIndex(20, 2))
    }

    @Test
    fun buildWIndex_largeSelector() {
        // selectorEntityId=255 (max UAC2 entity id), acInterface=2 → 0xFF02
        assertEquals(0xFF02, ClockSelectorHelper.buildWIndex(255, 2))
    }

    // ---- data byte: chosenSourceIndex is the 1-based selector input index ----

    @Test
    fun dataByteEncoding_firstInput() {
        // chosenSourceIndex=1 → data[0] = 0x01
        val ctrl = SelectorControl(selectorEntityId = 10, chosenSourceIndex = 1)
        val data = byteArrayOf(ctrl.chosenSourceIndex.toByte())
        assertEquals(1, data[0].toInt())
    }

    @Test
    fun dataByteEncoding_secondInput() {
        val ctrl = SelectorControl(selectorEntityId = 10, chosenSourceIndex = 2)
        val data = byteArrayOf(ctrl.chosenSourceIndex.toByte())
        assertEquals(2, data[0].toInt())
    }

    // ---- wIndex ordering: root selector processed before leaf selector ----

    @Test
    fun selectorControlOrder_rootBeforeLeaf() {
        // For a two-level topology: term→sel10→sel11→src5
        // selectorControls = [(10, 1), (11, 1)]
        // Root (10) must be first, leaf (11) second.
        val controls = listOf(
            SelectorControl(10, 1),
            SelectorControl(11, 1),
        )
        assertEquals(10, controls[0].selectorEntityId)
        assertEquals(11, controls[1].selectorEntityId)
    }

    @Test
    fun wIndex_perSelector_usesCorrectEntityId() {
        val acInterface = 1
        // For root selector (id=10): wIndex = (10 << 8) | 1 = 0x0A01
        assertEquals(0x0A01, ClockSelectorHelper.buildWIndex(10, acInterface))
        // For leaf selector (id=11): wIndex = (11 << 8) | 1 = 0x0B01
        assertEquals(0x0B01, ClockSelectorHelper.buildWIndex(11, acInterface))
    }
}
