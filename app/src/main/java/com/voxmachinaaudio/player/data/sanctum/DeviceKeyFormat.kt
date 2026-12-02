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

// The wayward writers read deviceKey directly from the route (resolved by covenant reverse-lookup
// in HereticalSessionFactory.create); they do NOT call toVidPid themselves. The covenant writer
// continues to call toVidPid at SanctumWriter.kt:1117 for its own DeviceDiagnostics.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.data.sanctum

/**
 * Canonical format for USB DAC device keys throughout the Sanctum event log.
 *
 * ## Format mandate
 *
 * A USB DAC deviceKey MUST be an uppercase four-digit hex VID:PID pair: `VVVV:PPPP`.
 * The covenant writer emits this format via [toVidPid] at session-bind time (DeviceDiagnostics
 * available from the USB descriptor scan). The wayward writers inherit it by exact-match
 * reverse-lookup against `device_name` axis rows via
 * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.selectCanonicalDeviceKeyByName].
 *
 * ## Defensive assert
 *
 * [USB_DEVICE_KEY_PATTERN] guards the wayward writer seam: if a resolved
 * deviceKey does not match the pattern (covenant-side format drift), the writer logs a
 * warning and emits `deviceKey = null` (null on drift) rather than persisting a
 * malformed key.
 */
internal const val USB_DEVICE_KEY_REGEX = """^[0-9A-F]{4}:[0-9A-F]{4}$"""

/** Compiled pattern for the canonical USB DAC deviceKey format (`VVVV:PPPP` uppercase hex). */
internal val USB_DEVICE_KEY_PATTERN: Regex = Regex(USB_DEVICE_KEY_REGEX)

/**
 * Format a VID/PID pair as the canonical uppercase-hex device key `VVVV:PPPP`.
 *
 * This is the single format-producer for covenant-side deviceKey construction.
 * The wayward path never calls this — it consumes already-produced deviceKeys from
 * covenant `device_name` rows.
 *
 * @param vid USB Vendor ID (0..0xFFFF).
 * @param pid USB Product ID (0..0xFFFF).
 * @return Canonical deviceKey string e.g. `"152A:8750"`.
 */
internal fun toVidPid(vid: Int, pid: Int): String = "%04X:%04X".format(vid, pid)
