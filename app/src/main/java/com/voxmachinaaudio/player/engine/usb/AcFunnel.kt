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

package com.voxmachinaaudio.player.engine.usb

/**
 * Generic handle onto [UsbConnectionManager.runOnAc], threaded into AC-interface claim
 * call sites that live outside [UsbConnectionManager] (session configurators, the
 * descriptor scanner, the HVC classifier) so they can route their
 * claim→transfer→release bracket through the AC-control thread without holding a full
 * [UsbConnectionManager] reference — only the injected-lambda test seam each of those
 * call sites already uses.
 *
 * **tc.Th5** (`Doctrine/threading_charter.md` §IV item 4 — multi-thread surfaces
 * serialize) — this interface only forwards to [UsbConnectionManager.runOnAc]; see that
 * function's KDoc for the full misuse guard and teardown-safety contract.
 */
interface AcFunnel {
    /**
     * Runs [block] on the AC-control thread and blocks the calling thread for the
     * result, bounded by [timeoutMs]. Returns [onUnavailable]'s result instead of
     * throwing when the funnel cannot service the request (executor torn down, or
     * [timeoutMs] elapsed) — see [UsbConnectionManager.runOnAc].
     */
    fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T

    companion object {
        /**
         * Identity funnel — executes [block] directly on the calling thread, with no
         * AC-thread serialization. Exists ONLY as a default parameter value for call
         * sites exercised by JVM tests that construct their target directly (no
         * [UsbConnectionManager] in scope). **Never wired in production** — every
         * production call site threads the real [UsbConnectionManager] instance
         * (which implements [AcFunnel] by delegating to
         * [UsbConnectionManager.runOnAc]) down from [UsbConnectionManager] itself,
         * so total coverage holds on the production call graph.
         */
        val PASSTHROUGH: AcFunnel = object : AcFunnel {
            override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T = block()
        }
    }
}
