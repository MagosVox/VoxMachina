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

package com.voxmachinaaudio.player.engine.dsp

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Founded Chain: the startup restore's ONE first-wins flag on the REAL [DspChainManager] (real constructor, real scope). The pending flag
 * ([DspChainManager.roomRestorePendingForTest]), the commit [DspChainManager.restoreRoom], the failure record [DspChainManager.roomRestoreFailure], the
 * abandon, and the lock order are pinned here. The restore ends on its first act (commit, failure, abandon, a pick, a Clear); every later act finds it
 * no longer pending and does nothing.
 *
 * DECLARED: no native ops are reached: with no live DSP rate ([DspChainManager.activeDspProcessingRateHz] 0) a reconcile builds nothing.
 */
class RoomStartupRestoreStateTest {

    private val resampler = object : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
    }

    private inner class Rig(policy0: FidelityPolicy = FidelityPolicy.WIDE) {
        val policy = AtomicReference(policy0)
        val published = AtomicInteger(0)
        /** For every onDspStateChanged call: whether the hot-swap lock was held by the calling thread. */
        val lockHeldAtPublish = CopyOnWriteArrayList<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val diag = EngineDiagnosticsPublisher()
        val m: DspChainManager = DspChainManager(
            scope,
            { published.incrementAndGet(); lockHeldAtPublish += Thread.holdsLock(lock) },
            {}, { null }, { policy.get() }, { 2 }, diag, resampler, FakeIrPeakGainMeasurer(),
        )
        val lock: Any by lazy { m.javaClass.getDeclaredField("convolverHotSwapLock").also { it.isAccessible = true }.get(m)!! }

        /** Every value the failure record took, in order (an Unconfined collector sees each set). */
        val records = CopyOnWriteArrayList<ConvolverIrLoader.LoadResult.Failure?>()

        init {
            scope.launch(Dispatchers.Unconfined) { m.roomRestoreFailure.collect { records += it } }
        }

        /** Seeds the saved room and arms the restore (a cold start with a saved file). */
        fun armed(uri: String = URI, name: String? = NAME, enabled: Boolean = true): Rig {
            m.seedDspSettings(null, null, null, ConvolverConfiguration(enabled, uri, name))
            assertTrue("armed", m.armRoomRestore())
            return this
        }

        fun close() = scope.cancel()
    }

    private fun rig(policy: FidelityPolicy = FidelityPolicy.WIDE, block: Rig.() -> Unit) { val r = Rig(policy); try { r.block() } finally { r.close() } }

    private fun <R> case(label: String, f: Rig.() -> R): Pair<String, Rig.() -> R> = label to f
    private fun act(label: String, f: DspChainManager.() -> Unit): Pair<String, DspChainManager.() -> Unit> = label to f

    private fun ir(tag: String = "restored", uri: String? = URI) = ConvolverIr(
        samples = FloatArray(8) { 0.5f }, taps = 8, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
        displayName = tag, sourceUri = uri, rawSamples = FloatArray(8) { 0.5f },
    )

    private fun unavailable() = ConvolverIrLoader.LoadResult.Failure(
        ConvolverIrLoader.FailureReason.UNAVAILABLE, "IR file could not be opened", restore = true, name = NAME,
    )

    // ---- Arming ----

    @Test
    fun `arming is owed only for a saved file with no IR held`() {
        rig { assertFalse("no intent", m.armRoomRestore()); assertFalse(m.roomRestorePendingForTest) }
        rig { m.seedDspSettings(null, null, null, ConvolverConfiguration(true, null, null)); assertFalse("no URI", m.armRoomRestore()); assertFalse(m.roomRestorePendingForTest) }
        rig {
            m.loadRoom(ir(), NAME, URI)
            assertFalse("an IR already held", m.armRoomRestore())
            assertFalse(m.roomRestorePendingForTest)
        }
        rig {
            m.seedDspSettings(null, null, null, ConvolverConfiguration(true, URI, NAME))
            assertFalse("nothing is pending before arming", m.roomRestorePendingForTest)
            assertTrue(m.armRoomRestore())
            assertTrue(m.roomRestorePendingForTest)
        }
    }

    @Test
    fun `the restore ends on every path that ends it`() {
        val paths: List<Pair<String, Rig.() -> Unit>> = listOf(
            case("commit") { assertTrue(m.restoreRoom(ir())) },
            case("failure") { m.failRoomRestore(unavailable()) },
            case("abandonment") { m.abandonRoomRestore() },
            case("a pick") { m.loadRoom(ir("pick", "content://pick"), "pick", "content://pick") },
            case("a Clear") { m.clearRoom() },
        )
        for ((label, path) in paths) rig {
            armed()
            assertTrue("$label: pending before", m.roomRestorePendingForTest)
            path()
            assertFalse("$label: no longer pending", m.roomRestorePendingForTest)
        }
    }

    // ---- Compare-and-set ----

    @Test
    fun `restoreRoom installs while pending and does what loadRoom does`() = rig {
        armed()
        val restored = ir()
        val before = published.get()
        assertTrue(m.restoreRoom(restored))
        assertSame("the IR is the engine's loaded room", restored, m.loadedConvolverIr)
        assertEquals("the intent is the saved one, untouched", ConvolverConfiguration(true, URI, NAME), m.convolverConfiguration)
        assertSame("the IR flow carries it", restored, m.roomIrFlow.value)
        assertEquals("published once", before + 1, published.get())
        assertNull("no failure stands", m.roomRestoreFailure.value)
        assertFalse(m.roomRestorePendingForTest)
    }

    @Test
    fun `first wins - after any ending act, every later act is a no-op that publishes nothing`() {
        val enders: List<Pair<String, Rig.() -> Unit>> = listOf(
            case("commit") { assertTrue(m.restoreRoom(ir("first"))) },
            case("failure") { m.failRoomRestore(unavailable()) },
            case("abandonment") { m.abandonRoomRestore() },
            case("a pick") { m.loadRoom(ir("pick"), "pick", "content://pick") },
            case("a Clear") { m.clearRoom() },
        )
        val laters: List<Pair<String, Rig.() -> Boolean?>> = listOf(
            case("later commit") { m.restoreRoom(ir("late")) },
            case("later failure") { m.failRoomRestore(unavailable()); null },
            case("later abandonment") { m.abandonRoomRestore(); null },
        )
        for ((first, ender) in enders) for ((later, act) in laters) rig {
            armed()
            ender()
            val irAfter = m.loadedConvolverIr
            val recordsAfter = records.size
            val publishedAfter = published.get()
            val recordAfter = m.roomRestoreFailure.value
            val result = act()
            val label = "$first then $later"
            if (result != null) assertFalse("$label: the commit is refused", result)
            assertFalse("$label: not pending", m.roomRestorePendingForTest)
            assertSame("$label: the loaded room is the winner's", irAfter, m.loadedConvolverIr)
            assertEquals("$label: nothing was published to the record", recordsAfter, records.size)
            assertEquals("$label: the record is the winner's", recordAfter, m.roomRestoreFailure.value)
            assertEquals("$label: onDspStateChanged was not called", publishedAfter, published.get())
        }
    }

    @Test
    fun `a master switch toggle leaves the restore pending`() = rig {
        armed()
        m.setRoomEnabled(false)
        m.setRoomEnabled(true)
        assertTrue("the toggle never ended the restore", m.roomRestorePendingForTest)
        assertTrue(m.restoreRoom(ir()))
        assertNotNull(m.loadedConvolverIr)
    }

    @Test
    fun `restoreRoom never marks anything dirty (source pin with a mutant control)`() {
        val body = restoreSection()
        assertFalse("no Apply Now in the engine's restore", Regex("markDirty|DspApplyStage|dirtyFlow").containsMatchIn(body))
        assertTrue("control: the predicate sees it", Regex("markDirty").containsMatchIn(body + "\ndspApplyOrchestrator.markDirty(DspApplyStage.CONVOLVER)"))
    }

    // ---- The sentence ----

    @Test
    fun `abandon states NOT_OPENED_IN_TIME naming the saved file, and keeps the stored URI and name`() = rig {
        armed()
        m.abandonRoomRestore()
        val inTime = m.roomRestoreFailure.value
        assertNotNull(inTime)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, inTime!!.reason)
        assertTrue("stamped restore", inTime.restore)
        assertEquals("names the saved file", NAME, inTime.name)
        assertEquals(ConvolverConfiguration(true, URI, NAME), m.convolverConfiguration)
        assertNull(m.loadedConvolverIr)
        m.failRoomRestore(unavailable())  // the read failing after the abandon must not overwrite
        assertEquals(1, records.filterNotNull().size)
        assertEquals(inTime, m.roomRestoreFailure.value)
    }

    @Test
    fun `a failure first states its own sentence, and an abandon after it adds none`() = rig {
        armed()
        m.failRoomRestore(unavailable())
        m.abandonRoomRestore()
        assertEquals(listOf(unavailable()), records.filterNotNull())
        assertEquals(ConvolverIrLoader.FailureReason.UNAVAILABLE, m.roomRestoreFailure.value!!.reason)
    }

    @Test
    fun `an abandon after a commit states nothing and the room plays`() = rig {
        armed()
        assertTrue(m.restoreRoom(ir()))
        m.abandonRoomRestore()
        assertNull("no sentence over a loaded room", m.roomRestoreFailure.value)
        assertTrue(records.none { it != null })
        assertNotNull(m.loadedConvolverIr)
    }

    @Test
    fun `a pick or a Clear clears the record`() {
        val acts: List<Pair<String, DspChainManager.() -> Unit>> = listOf(
            act("pick") { loadRoom(ir("pick", "content://pick"), "pick", "content://pick") },
            act("Clear") { clearRoom() },
        )
        // Every room act clears the engine record (a failed restore's sentence is not the new act's).
        for ((label, act) in acts) rig {
            armed()
            m.failRoomRestore(unavailable())
            assertNotNull(m.roomRestoreFailure.value)
            m.act()
            assertNull("$label clears the record", m.roomRestoreFailure.value)
        }
        for ((label, act) in acts) rig {
            armed()
            m.abandonRoomRestore()
            assertNotNull(m.roomRestoreFailure.value)
            m.act()
            assertNull("$label clears an abandon's record", m.roomRestoreFailure.value)
        }
    }

    @Test
    fun `a second engine arms and ends independently of the first`() {
        val a = Rig(); val b = Rig()
        try {
            a.armed(); b.armed(uri = "content://b", name = "B")
            assertTrue(a.m.roomRestorePendingForTest); assertTrue(b.m.roomRestorePendingForTest)
            assertTrue(a.m.restoreRoom(ir()))
            assertTrue("the second engine's flag is its own", b.m.roomRestorePendingForTest)
            b.m.abandonRoomRestore()
            assertFalse(a.m.roomRestorePendingForTest)
            assertNull("the first engine's card is untouched", a.m.roomRestoreFailure.value)
            assertEquals("B", b.m.roomRestoreFailure.value!!.name)
        } finally { a.close(); b.close() }
    }

    @Test
    fun `a commit writes the IR and reconciles nothing - no generation bump (pin)`() = rig {
        armed()
        val gen = m.javaClass.getDeclaredField("convGeneration").also { it.isAccessible = true }.get(m) as java.util.concurrent.atomic.AtomicLong
        val before = gen.get()
        assertTrue(m.restoreRoom(ir()))
        assertEquals("no applyConvolverHotSwap ran: its first act is a generation bump", before, gen.get())
        // Source control: the commit branch holds no reconcile, and the predicate sees one when planted.
        val body = restoreSection().substringAfter("fun restoreRoom(").substringBefore("fun failRoomRestore")
        assertFalse(body.contains("applyConvolverHotSwap"))
        assertTrue(Regex("applyConvolverHotSwap").containsMatchIn(body + "\napplyConvolverHotSwap()"))
    }
    // ---- Lock order ----

    @Test
    fun `onDspStateChanged runs after the lock is released for commit, pick and Clear`() {
        rig { armed(); assertTrue(m.restoreRoom(ir())); assertEquals(listOf(false), lockHeldAtPublish.takeLast(1)) }
        rig { armed(); m.loadRoom(ir("p", "content://p"), "p", "content://p"); assertEquals(listOf(false), lockHeldAtPublish.takeLast(1)) }
        rig { armed(); m.clearRoom(); assertEquals(listOf(false), lockHeldAtPublish.takeLast(1)) }
        rig {
            // Control: the probe sees a held lock (it is not inert).
            armed()
            synchronized(lock) { published.incrementAndGet(); lockHeldAtPublish += Thread.holdsLock(lock) }
            assertEquals(listOf(true), lockHeldAtPublish.takeLast(1))
        }
        rig {
            armed()
            m.loadRoom(ir("p", "content://p"), "p", "content://p")
            assertTrue("no call ever ran under the lock", lockHeldAtPublish.none { it })
        }
    }

    @Test
    fun `the failure record is written inside the lock and an abandon's too`() {
        val acts: List<Pair<String, DspChainManager.() -> Unit>> = listOf(
            act("failRoomRestore") { failRoomRestore(unavailable()) },
            act("abandonRoomRestore") { abandonRoomRestore() },
        )
        for ((label, act) in acts) rig {
            armed()
            val started = CountDownLatch(1)
            val done = CountDownLatch(1)
            val t = Thread { started.countDown(); m.act(); done.countDown() }
            synchronized(lock) {
                t.start()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                assertFalse("$label: blocked on the lock", done.await(150, TimeUnit.MILLISECONDS))
                assertNull("$label: the record is not written outside the lock", m.roomRestoreFailure.value)
                assertTrue("$label: nor the flag", m.roomRestorePendingForTest)
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNotNull("$label: written once the lock is free", m.roomRestoreFailure.value)
        }
    }

    // ---- Engine intent seed gate, and the idle diagnostics hook ----

    @Test
    fun `roomSeedFromStore is set only by a seed that took, from a successful read`() {
        rig {
            assertNull("an unseeded engine", m.roomSeedFromStore)
            m.seedDspSettings(null, null, null, null)
            assertNull("a failed read seeds nothing", m.roomSeedFromStore)
            val cfg = ConvolverConfiguration(true, URI, NAME)
            m.seedDspSettings(null, null, null, cfg)
            assertEquals(cfg, m.roomSeedFromStore)
            m.seedDspSettings(null, null, null, ConvolverConfiguration(false, null, null))
            assertEquals("first wins", cfg, m.roomSeedFromStore)
        }
        rig {
            m.setRoomEnabled(true)  // an act ran before any seed
            m.seedDspSettings(null, null, null, ConvolverConfiguration(false, URI, NAME))
            assertNull("a seed that lost to an act is not a store value the write-behind may skip", m.roomSeedFromStore)
        }
        rig {
            val cfg = ConvolverConfiguration(true, URI, NAME)
            m.seedDspSettings(null, null, null, cfg)
            assertEquals(cfg, m.roomSeedFromStore)
        }
    }

    @Test
    fun `republishEqDiagnostics makes the idle EQ status read the policy`() = rig(FidelityPolicy.SOURCE_MATCHING) {
        val eq = EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = false)
        m.seedDspSettings(eq, null, null, null)
        assertEquals(EqStatus.DISABLED, diag.diagnostics.value.eqStatus)
        policy.set(FidelityPolicy.BIT_PERFECT)
        assertEquals("nothing republished it yet: the stale reading", EqStatus.DISABLED, diag.diagnostics.value.eqStatus)
        m.republishEqDiagnostics()
        assertEquals("under BIT_PERFECT the idle EQ reads ABSENT", EqStatus.ABSENT, diag.diagnostics.value.eqStatus)
        policy.set(FidelityPolicy.SOURCE_MATCHING)
        m.republishEqDiagnostics()
        assertEquals(EqStatus.DISABLED, diag.diagnostics.value.eqStatus)
    }

    @Test
    fun `republishEqDiagnostics with no held EQ configuration changes nothing`() = rig {
        val before = diag.diagnostics.value.eqStatus
        m.republishEqDiagnostics()
        assertEquals(before, diag.diagnostics.value.eqStatus)
    }

    // ---- helpers ----

    private fun restoreSection(): String {
        val src = readMain("engine/dsp/DspChainManager.kt")
        val from = src.indexOf("fun armRoomRestore()")
        val to = src.indexOf("fun abandonRoomRestore()")
        assertTrue("restore section found", from in 0 until to)
        return src.substring(from, to)
    }

    companion object {
        private const val URI = "content://room/1"
        private const val NAME = "Cathedral"
    }
}

/** The text of a main source file under the app's package root (comments kept), CRLF normalised. */
internal fun readMain(rel: String): String {
    val path = "src/main/java/com/voxmachinaaudio/player/$rel"
    return listOf(java.io.File(path), java.io.File("app/$path"), java.io.File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
}
