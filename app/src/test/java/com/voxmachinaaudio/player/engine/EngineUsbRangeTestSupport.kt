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

import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.usb.UsbConnectionManager

/**
 * The Unsafe-allocated engine rigs hold no `usbConnectionManager`; since the Rite of the Returned Level the HARDWARE
 * normalization getter and the displayed-level read consult `hvcVolumeRange` (the DAC's range), which dereferences it. This
 * installs an Unsafe-allocated (constructor-free) manager whose scanner result carries [range]; null [range] is the
 * "no DAC range in hand" arm (no bound), the state every pre-existing rig implicitly stood in.
 */
internal fun installUsbRange(engine: PlaybackEngine, range: HvcVolumeRange? = null) {
    val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
    val unsafe = f.get(null) as sun.misc.Unsafe
    val ucm = unsafe.allocateInstance(UsbConnectionManager::class.java) as UsbConnectionManager
    if (range != null) {
        val scan = ScannerResult(profiles = emptyList(), logLines = emptyList(), hvcVolumeRange = range)
        UsbConnectionManager::class.java.getDeclaredField("currentScannerResult").also { it.isAccessible = true }.set(ucm, scan)
    }
    PlaybackEngine::class.java.getDeclaredField("usbConnectionManager").also { it.isAccessible = true }.set(engine, ucm)
}

/**
 * The same gap for the BassPrint publisher: the async loudness seeds read its carried resolution
 * ([com.voxmachinaaudio.player.engine.tempered.TemperedPublisher.carriedResolution]) for a measured selection, and an
 * Unsafe-allocated engine has none. Installs a real publisher with no row resolver (so nothing is ever carried: credit 0),
 * on an unconfined scope.
 */
internal fun installTemperedPublisher(
    engine: PlaybackEngine,
    currentTrackId: () -> Long? = { null },
    slider: () -> Int = { 0 },
    rowResolver: (suspend (Long) -> com.voxmachinaaudio.player.engine.tempered.TemperedRowRead?)? = null,
): com.voxmachinaaudio.player.engine.tempered.TemperedPublisher {
    val publisher = com.voxmachinaaudio.player.engine.tempered.TemperedPublisher(
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined),
        currentTrackId = currentTrackId,
        slider = slider,
        policy = { com.voxmachinaaudio.player.common.FidelityPolicy.SOURCE_MATCHING },
        io = kotlinx.coroutines.Dispatchers.Unconfined,
    )
    publisher.rowResolver = rowResolver
    PlaybackEngine::class.java.getDeclaredField("temperedPublisher").also { it.isAccessible = true }.set(engine, publisher)
    return publisher
}
