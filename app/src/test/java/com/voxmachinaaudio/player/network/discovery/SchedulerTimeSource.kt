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

package com.voxmachinaaudio.player.network.discovery

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * [TimeSource] bound to a [TestCoroutineScheduler]'s virtual clock — Charitable
 * Wire H6 (P2-B) test seam.
 *
 * The Doze-aware scan window in [NetworkDiscoveryManager.advanceScanWindow]
 * gates closure on REAL elapsed time via an injected [TimeSource]
 * ([TimeSource.Monotonic] in production). Under `runTest`, `advanceTimeBy`
 * advances only VIRTUAL time — real time barely moves — so a test that must
 * drive a scan window to closure injects this source, making the deadline
 * clock advance in lock-step with the scheduler the `delay` polls run on.
 *
 * The inverse fixture (virtual time advancing while the deadline clock stands
 * still — i.e. Doze) is modelled by `ManualTimeSource` in
 * [NetworkDiscoveryDozeWindowTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SchedulerTimeSource(
    private val scheduler: TestCoroutineScheduler,
) : TimeSource {
    override fun markNow(): TimeMark {
        val originMs = scheduler.currentTime
        return object : TimeMark {
            override fun elapsedNow(): Duration =
                (scheduler.currentTime - originMs).milliseconds
        }
    }
}
