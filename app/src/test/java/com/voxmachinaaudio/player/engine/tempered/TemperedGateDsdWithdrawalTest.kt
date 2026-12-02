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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import com.voxmachinaaudio.player.ui.viewmodel.TemperedSliderMirror
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * Rite of the Gated Print, I5: a gate change withdraws a staged DSD successor exactly as a toggle flip does. Behavioural, through the REAL
 * `PlaybackEngine.setTemperedSlider` on an Unsafe-allocated engine (the constructor loads the native transport, absent on the JVM; the idiom of
 * `TemperedWiringTest`), with `activeDsdStreamInfo` planted by reflection and `commandContext` replaced by a counting hop: the withdrawal
 * (`withdrawStagedSuccessorForTemperedCrossing`) runs on the command context, so one hop posted is one withdrawal requested. The hop's block is
 * never run (the bridge is not built here). The REAL mirror drives the engine, so the gate path is the production feed, not a copy of it.
 *
 * TA1 (what tested): with a DSD source active, toggle ON at 7: a gate close (feed 0) posts exactly one hop, the re-open (feed 7) one more; a toggle
 *   flip to off from an open gate posts exactly one, exactly as the gate close does; a move within the open range (7 -> 5) and a gate commit that
 *   does not cross 0 (toggle already off, gate closes) post none; with a PCM source (no DSD info) nothing is ever posted. The engine's field reads
 *   0 while gated and the original 7 after re-opening.
 * TA2 (user-observable): choosing the normalization source mid-DSD-playback re-decides the next track's regime (native DSD stays native while BassPrint is
 *   withheld, and converts again when it returns), as flipping BassPrint off and on does.
 * TA3 (semantics): campaign I5 and L4; Benediction G2b section 5.3b (crossing 0 re-stages the successor, LB3); `queueEventBridge.withdrawStagedSuccessorForTemperedCrossing`'s one caller.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TemperedGateDsdWithdrawalTest {

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe }

    private fun field(target: Any, name: String, value: Any?) {
        PlaybackEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private class Rig(val engine: PlaybackEngine, val hops: MutableList<() -> Unit>)

    private fun rig(dsd: Boolean): Rig {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val hops = mutableListOf<() -> Unit>()
        engine.commandContext = { block -> hops += block }
        field(engine, "activeDsdStreamInfo", if (dsd) unsafe.allocateInstance(DsdStreamInfo::class.java) else null)
        return Rig(engine, hops)
    }

    private fun mirrorFor(engine: PlaybackEngine) = TemperedSliderMirror { engine.setTemperedSlider(it) }

    @Test
    fun `a gate close and a toggle off each withdraw once on a DSD session, and nothing else does`() {
        val r = rig(dsd = true)
        val mirror = mirrorFor(r.engine)
        mirror.seed(storedEnabled = true, storedNotch = 7)
        mirror.commitGate(TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, false))
        assertEquals("the open feed from 0 crosses 0 upward: one withdrawal", 1, r.hops.size)
        assertEquals(7, r.engine.temperedSlider)
        r.hops.clear()

        mirror.commitGate(TemperedPreferenceStore.gateOpen(NormalizationSource.REPLAYGAIN, false))
        assertEquals("the gate close", 1, r.hops.size)
        assertEquals(0, r.engine.temperedSlider)
        r.hops.clear()

        mirror.commitGate(TemperedPreferenceStore.gateOpen(NormalizationSource.LOUDNESS, false))
        assertEquals("re-opening", 1, r.hops.size)
        assertEquals("the original notch is back", 7, r.engine.temperedSlider)
        r.hops.clear()

        mirror.commitNotch(5)
        assertEquals("a move within the range crosses nothing", 0, r.hops.size)
        r.hops.clear()

        mirror.commitEnabled(false)
        assertEquals("a toggle flip to off posts exactly what the gate close posted", 1, r.hops.size)
        r.hops.clear()

        mirror.commitGate(false)
        assertEquals("the gate closing while the toggle is already off crosses nothing", 0, r.hops.size)
        assertEquals(0, r.engine.temperedSlider)
    }

    @Test
    fun `a PCM session posts no withdrawal on any gate change`() {
        val r = rig(dsd = false)
        val mirror = mirrorFor(r.engine)
        mirror.seed(storedEnabled = true, storedNotch = 7)
        mirror.commitGate(true)
        mirror.commitGate(false)
        mirror.commitGate(true)
        mirror.commitEnabled(false)
        assertEquals("a PCM successor resolves at its join, so nothing is withdrawn", 0, r.hops.size)
    }
}
