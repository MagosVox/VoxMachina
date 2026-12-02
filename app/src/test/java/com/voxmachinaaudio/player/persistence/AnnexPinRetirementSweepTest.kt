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

package com.voxmachinaaudio.player.persistence

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Chosen Measure Campaign I, Gate 1: CI-7 for the notice and the retired-pin sweep ([AnnexPinRetirementSweep],
 * [PlaybackStateStore]'s notice set). The notice store is the REAL one (Robolectric DataStore); the two retired pin stores
 * are real file-backed DataStores wrapped by [FlakyStore], the failure-injecting fake that makes any edit of a store throw
 * (the crash window of a process that dies between the sweep's separate store edits).
 *
 * NOT provable here (the Regent's device leg, declared): true process death between edits; and the converse window -
 * the NOTICE write failing so that no key may be removed - because the notice store is a final class over a context-scoped
 * singleton DataStore that cannot be made to fail from the JVM. That direction rests on the sweep's order (raise, then
 * remove) as audited in the code, and on `raisePinsRetiredNotice` propagating its failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AnnexPinRetirementSweepTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() { scope.cancel() }

    /** A DataStore whose updates throw while [failing] (reads keep working). */
    private class FlakyStore(private val inner: DataStore<Preferences>) : DataStore<Preferences> {
        @Volatile var failing = false
        override val data get() = inner.data
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (failing) throw IOException("injected store failure")
            return inner.updateData(transform)
        }
    }

    private fun newFlaky(): FlakyStore = FlakyStore(
        PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null, migrations = emptyList(), scope = scope,
            produceFile = { tmp.newFile("pins_${System.nanoTime()}.preferences_pb").absolutePath.toPath() },
        ),
    )

    private val bellowsPin = intPreferencesKey("bellows_rate:4660:22136")
    private val gaugePin = intPreferencesKey("gauge_depth:4660:22136")

    private class Rig(
        val bellows: FlakyStore,
        val gauge: FlakyStore,
        val state: PlaybackStateStore,
        val sweep: AnnexPinRetirementSweep,
    )

    private fun rig(seedBellows: Boolean = true, seedGauge: Boolean = true): Rig = runBlocking {
        val bellows = newFlaky()
        val gauge = newFlaky()
        if (seedBellows) bellows.edit { it[bellowsPin] = 96_000 }
        if (seedGauge) gauge.edit { it[gaugePin] = 24 }
        val state = PlaybackStateStore(RuntimeEnvironment.getApplication())
        Rig(bellows, gauge, state, AnnexPinRetirementSweep(bellows, gauge, state))
    }

    private fun hasBellows(r: Rig) = runBlocking { r.bellows.data.first().contains(bellowsPin) }
    private fun hasGauge(r: Rig) = runBlocking { r.gauge.data.first().contains(gaugePin) }
    private fun pending(r: Rig) = runBlocking { r.state.pendingNoticeCauses.first() }

    @Suppress("UNCHECKED_CAST")
    private fun rawStateStore(): DataStore<Preferences> {
        val clazz = Class.forName("com.voxmachinaaudio.player.persistence.PlaybackStateStoreKt")
        val m = clazz.declaredMethods.first {
            DataStore::class.java.isAssignableFrom(it.returnType) &&
                it.parameterTypes.contentEquals(arrayOf<Class<*>>(Context::class.java))
        }
        m.isAccessible = true
        return m.invoke(null, RuntimeEnvironment.getApplication()) as DataStore<Preferences>
    }

    /**
     * TA1 (what tested): with a pin in each retired store and the Bellows store failing every edit, `run()` is called; it must
     *   return normally, the PINS_RETIRED cause must already be pending with BOTH pins recorded (the union), and the
     *   Bellows key must still be present (the removal that failed). A control run with both stores healthy raises the
     *   same notice and empties both stores.
     * TA2 (user-observable): a listener whose Annex pins are swept is told, even if the app dies in the middle of the
     *   sweep; the notice is never lost to a failed removal.
     * TA3 (semantics): scope I-4 step 1 ("raise the notice first") and CI-7 (never lost to a crash between store edits):
     *   the cause is raised before any key is removed.
     */
    @Test
    fun `the cause is raised before the keys are removed`() {
        val r = rig()
        r.bellows.failing = true
        runBlocking { r.sweep.run() }
        assertEquals(listOf(CreedConsumedCause.PINS_RETIRED), pending(r))
        assertEquals("both pins recorded as the union", 2, runBlocking { r.state.pinsRetiredNoticePins() }.size)
        assertTrue("the failed removal left the Bellows pin", hasBellows(r))

        val ok = rig()
        runBlocking { ok.sweep.run() }
        assertEquals(listOf(CreedConsumedCause.PINS_RETIRED), pending(ok))
        assertFalse(hasBellows(ok))
        assertFalse(hasGauge(ok))
    }

    /**
     * TA1 (what tested): the Gauge store fails after the Bellows store was emptied (the second crash window): the first
     *   `run()` leaves the notice raised with both pins recorded, the Bellows store empty, the Gauge pin present; a second
     *   `run()` over a healthy store then finds only the Gauge pin, empties it, and the notice is STILL a single
     *   PINS_RETIRED with BOTH pins still recorded (the union is never overwritten downward by the partial run).
     * TA2 (user-observable): an interrupted sweep neither shows the listener the notice twice nor forgets one of the pins it
     *   removed.
     * TA3 (semantics): scope I-4 ("the union of the pins found, never overwritten downward by a later partial run") and
     *   CI-7 (a cause is shown once).
     */
    @Test
    fun `a partial run then a re-run keeps the union and one notice`() {
        val r = rig()
        r.gauge.failing = true
        runBlocking { r.sweep.run() }
        assertFalse("the Bellows pin was removed", hasBellows(r))
        assertTrue("the Gauge pin survived its failed removal", hasGauge(r))
        assertEquals(2, runBlocking { r.state.pinsRetiredNoticePins() }.size)

        r.gauge.failing = false
        runBlocking { r.sweep.run() }
        assertFalse(hasGauge(r))
        assertEquals("one notice, not two", listOf(CreedConsumedCause.PINS_RETIRED), pending(r))
        assertEquals("the union did not shrink to the re-run's single pin", 2, runBlocking { r.state.pinsRetiredNoticePins() }.size)
    }

    /**
     * TA1 (what tested): after a partial run the listener acknowledges PINS_RETIRED; (a) a re-run while the Gauge store still
     *   fails does not raise the cause again; (b) a pin re-seeded into the Bellows store (a removal that had not landed)
     *   and a healthy re-run remove the key and still do not raise it; (c) once both stores are empty the sweep clears its
     *   acknowledged marker, so the next run finds nothing pending and no marker.
     * TA2 (user-observable): a notice the listener has already seen is never shown again, even though the sweep has to
     *   run again to finish its removal.
     * TA3 (semantics): scope I-4 / I-7 (the sweep re-raises only while the separate acknowledged marker is absent; the marker
     *   is removed once both stores are empty) and CI-7 (not lost to a re-run after acknowledgement).
     */
    @Test
    fun `a re-run after acknowledgement does not re-raise and the marker is cleared when the stores are empty`() {
        val r = rig()
        r.gauge.failing = true
        runBlocking { r.sweep.run() }
        runBlocking { r.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.PINS_RETIRED) }
        assertTrue(pending(r).isEmpty())
        assertTrue(runBlocking { r.state.pinsRetiredNoticeAcknowledged() })

        runBlocking { r.sweep.run() }
        assertTrue("(a) not re-raised while the Gauge pin survives", pending(r).isEmpty())

        runBlocking { r.bellows.edit { it[bellowsPin] = 48_000 } }
        r.gauge.failing = false
        runBlocking { r.sweep.run() }
        assertFalse(hasBellows(r))
        assertFalse(hasGauge(r))
        assertTrue("(b) not re-raised by a re-seeded pin", pending(r).isEmpty())
        assertFalse("(c) the marker is cleared once both stores are empty", runBlocking { r.state.pinsRetiredNoticeAcknowledged() })
        runBlocking { r.sweep.run() }
        assertTrue(pending(r).isEmpty())
    }

    /**
     * TA1 (what tested): both retired stores empty from the start (a listener who never pinned, or a fresh install); `run()`
     *   twice; nothing is pending, no pins are recorded, no marker is written.
     * TA2 (user-observable): a listener who had no pin is told nothing about pins.
     * TA3 (semantics): scope I-4 ("Who sees it: every listener whose stores held a pin") and CI-7.
     */
    @Test
    fun `no pins means no notice`() {
        val r = rig(seedBellows = false, seedGauge = false)
        runBlocking { r.sweep.run(); r.sweep.run() }
        assertTrue(pending(r).isEmpty())
        assertTrue(runBlocking { r.state.pinsRetiredNoticePins() }.isEmpty())
        assertFalse(runBlocking { r.state.pinsRetiredNoticeAcknowledged() })
    }

    /**
     * TA1 (what tested): a creed consumption raised first (NO_NATIVE_DSD, as an older build raised it) and the sweep run after:
     *   both causes are pending, the creed's first (`creedConsumedNotice` reads the head); acknowledging NO_NATIVE_DSD leaves
     *   PINS_RETIRED pending and vice versa; and the reverse order (pins first, then a UNSENDABLE_CONTAINER consumption)
     *   likewise keeps both. Also a legacy flag with NO cause key at all (a raw edit of the pending flag) decodes as
     *   NO_NATIVE_DSD and survives the sweep.
     * TA2 (user-observable): a listener who has two things to be told is told both, one after the other; neither hides the other.
     * TA3 (semantics): CI-7 (not lost to another cause), I-7 (one mechanism, a set of causes; a legacy flag migrates into the
     *   set as `NO_NATIVE_DSD`).
     */
    @Test
    fun `a legacy cause and the pins cause both survive in either order`() {
        // creed first, sweep after
        val r = rig()
        runBlocking { r.state.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = CreedConsumedCause.NO_NATIVE_DSD) }
        runBlocking { r.sweep.run() }
        assertEquals(listOf(CreedConsumedCause.NO_NATIVE_DSD, CreedConsumedCause.PINS_RETIRED), pending(r))
        assertEquals(CreedConsumedCause.NO_NATIVE_DSD, runBlocking { r.state.creedConsumedNotice.first() })
        runBlocking { r.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.NO_NATIVE_DSD) }
        assertEquals(listOf(CreedConsumedCause.PINS_RETIRED), pending(r))
        assertEquals(CreedConsumedCause.PINS_RETIRED, runBlocking { r.state.creedConsumedNotice.first() })
        runBlocking { r.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.PINS_RETIRED) }
        assertTrue(pending(r).isEmpty())
        assertNull(runBlocking { r.state.creedConsumedNotice.first() })

        // pins first, creed after; acknowledge the pins cause out of order
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
        val s = rig()
        runBlocking { s.sweep.run() }
        runBlocking { s.state.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = CreedConsumedCause.UNSENDABLE_CONTAINER) }
        assertEquals(listOf(CreedConsumedCause.UNSENDABLE_CONTAINER, CreedConsumedCause.PINS_RETIRED), pending(s))
        runBlocking { s.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.PINS_RETIRED) }
        assertEquals("acknowledging one cause removes only that cause", listOf(CreedConsumedCause.UNSENDABLE_CONTAINER), pending(s))
        runBlocking { s.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.UNSENDABLE_CONTAINER) }
        assertTrue(pending(s).isEmpty())

        // a legacy flag raised with no cause key
        runBlocking { PlaybackStateStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
        runBlocking { rawStateStore().edit { it[booleanPreferencesKey("creed_consumed_notice_pending")] = true } }
        val t = rig()
        assertEquals(listOf(CreedConsumedCause.NO_NATIVE_DSD), pending(t))
        runBlocking { t.sweep.run() }
        assertEquals(listOf(CreedConsumedCause.NO_NATIVE_DSD, CreedConsumedCause.PINS_RETIRED), pending(t))
    }

    /**
     * TA1 (what tested): the cause shown is NO_NATIVE_DSD; before it is acknowledged a later creed consumption raises
     *   UNSENDABLE_CONTAINER into the same slot; `acknowledgeCreedConsumedNotice(NO_NATIVE_DSD)` must leave the newer cause
     *   pending (and not clear a flag that now says something else).
     * TA2 (user-observable): a notice that arrives while another is on screen is shown next, not swallowed by the first one's
     *   dismissal.
     * TA3 (semantics): scope I-7 ("the clear after display removes only the causes shown, in the same read-modify-write edit";
     *   today's clear was a blind removal) and CI-7.
     */
    @Test
    fun `acknowledging the cause shown never clears a cause raised after the show`() {
        val store = PlaybackStateStore(RuntimeEnvironment.getApplication())
        runBlocking {
            store.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = CreedConsumedCause.NO_NATIVE_DSD)
            store.saveFidelityPolicy(FidelityPolicy.BIT_PERFECT, creedConsumedNotice = CreedConsumedCause.UNSENDABLE_CONTAINER)
            store.acknowledgeCreedConsumedNotice(CreedConsumedCause.NO_NATIVE_DSD)
            assertEquals(listOf(CreedConsumedCause.UNSENDABLE_CONTAINER), store.pendingNoticeCauses.first())
            store.acknowledgeCreedConsumedNotice(CreedConsumedCause.UNSENDABLE_CONTAINER)
            assertTrue(store.pendingNoticeCauses.first().isEmpty())
        }
    }

    /**
     * TA1 (what tested): the raw notice-store snapshots emitted while PINS_RETIRED is acknowledged (a collector started
     *   beforehand records every snapshot): no snapshot may show the pins cause cleared (pending flag absent) without the
     *   acknowledged marker present; the final snapshot shows both effects. The key names are those of the store
     *   (`pins_retired_notice_pending`, `pins_retired_notice_acknowledged`).
     * TA2 (user-observable): an app killed while the notice is dismissed cannot come back to a sweep that tells the listener
     *   again.
     * TA3 (semantics): scope I-4 (the acknowledged marker is "written in the same edit that clears the shown cause") and
     *   CI-7. DataStore may conflate snapshots, so a violation could hide; the test can fail on a split edit but cannot prove
     *   atomicity (the device leg).
     */
    @Test
    fun `the acknowledged marker lands in the same snapshot as the cleared cause`() {
        val r = rig()
        runBlocking { r.sweep.run() }
        val raw = rawStateStore()
        val pendingKey = booleanPreferencesKey("pins_retired_notice_pending")
        val ackKey = booleanPreferencesKey("pins_retired_notice_acknowledged")
        val seen = java.util.Collections.synchronizedList(mutableListOf<Pair<Boolean, Boolean>>())
        val collector: Job = scope.launch { raw.data.collect { seen.add((it[pendingKey] == true) to (it[ackKey] == true)) } }
        runBlocking {
            while (seen.isEmpty()) kotlinx.coroutines.delay(5)
            r.state.acknowledgeCreedConsumedNotice(CreedConsumedCause.PINS_RETIRED)
            kotlinx.coroutines.delay(100)
        }
        collector.cancel()
        assertTrue("the pins cause was pending at the start: $seen", seen.first().first)
        for ((pending, acked) in seen) {
            assertTrue("a snapshot with the cause cleared but no marker: pending=$pending acked=$acked", pending || acked)
        }
        assertEquals(false to true, seen.last())
    }
}
