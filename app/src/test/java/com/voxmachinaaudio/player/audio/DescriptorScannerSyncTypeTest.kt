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
 * Endpoint bmAttributes bits 3..2 (the masked sync field) → [SyncType]:
 * 0 is a declared "no synchronization" and maps to [SyncType.NONE].
 */
class DescriptorScannerSyncTypeTest {

    @Test
    fun `raw 0 maps to NONE`() {
        assertEquals(SyncType.NONE, DescriptorScanner.syncTypeFromRaw(0))
    }

    @Test
    fun `raw 1 2 3 map to asynchronous adaptive synchronous`() {
        assertEquals(SyncType.ASYNCHRONOUS, DescriptorScanner.syncTypeFromRaw(1))
        assertEquals(SyncType.ADAPTIVE, DescriptorScanner.syncTypeFromRaw(2))
        assertEquals(SyncType.SYNCHRONOUS, DescriptorScanner.syncTypeFromRaw(3))
    }

    @Test
    fun `NONE maps to native sync type 0`() {
        assertEquals(0, SyncType.NONE.toNativeSyncType())
    }
}
