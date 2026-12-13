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
import com.voxmachinaaudio.player.ui.screens.dsp.irLoadFailureMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Founded Chain, Builds 1, 2, 3: the shared decode ([readAndDecode], both modes), the startup restore's body
 * ([runStartupRoomRestore]) against the REAL [DspChainManager], the service's seed function ([seedSavedDspSettings]) and the idle-readout
 * parity of [DspChainManager.seedDspSettings] against the bind-time pushes it replaced.
 *
 * This file is the new home of the cases of the retired `PlaybackViewModelRememberedRoomRestoreTest` whose behaviour still exists: the restore body
 * moved from the ViewModel's `restoreRoom` to [runStartupRoomRestore]/[readAndDecode].
 *
 * DECLARED SEAMS: a REAL [ConvolverIrLoader] over an identity resampler and [FakeIrPeakGainMeasurer]; the `open` lambda is the test's (the service's
 * is `contentResolver.openInputStream`); `android.util.Log` answers defaults (`returnDefaultValues`). The decode runs on the real IO dispatcher.
 */
class RoomStartupRestoreBodyTest {

    private val identity = object : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
    }
    private fun loader() = ConvolverIrLoader(identity, FakeIrPeakGainMeasurer())
    private fun opener(label: String, f: (String) -> InputStream?): Pair<String, (String) -> InputStream?> = label to f
    private fun act(label: String, f: DspChainManager.() -> Unit): Pair<String, DspChainManager.() -> Unit> = label to f

    private fun decode(uri: String, name: String): ConvolverIr =
        ((runBlocking { readAndDecode({ ByteArrayInputStream(wav(48_000, 500)) }, loader(), uri, name, 48_000, false, null) }) as ConvolverIrLoader.LoadResult.Success).ir

    /** A mono PCM16 WAV of [frames] frames at [rate] Hz. */
    private fun wav(rate: Int, frames: Int): ByteArray {
        val data = frames * 2
        val b = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        for (i in 0 until frames) b.putShort((if (i == 0) 16_000 else 0).toShort())
        return b.array()
    }

    private class ThrowingStream(private val t: Throwable) : InputStream() {
        override fun read(): Int = throw t
        override fun read(b: ByteArray, off: Int, len: Int): Int = throw t
    }

    private val scopes = mutableListOf<CoroutineScope>()
    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
    @After fun tearDown() { scopes.forEach { it.cancel() } }

    private inner class Rig {
        val scope = newScope()
        val published = AtomicInteger(0)
        val diag = EngineDiagnosticsPublisher()
        val m = DspChainManager(scope, { published.incrementAndGet() }, {}, { null }, { FidelityPolicy.WIDE }, { 2 }, diag, identity, FakeIrPeakGainMeasurer())
        fun armed(uri: String? = URI, name: String? = NAME): Rig {
            m.seedDspSettings(null, null, null, ConvolverConfiguration(true, uri, name))
            if (uri != null) assertTrue(m.armRoomRestore())
            return this
        }
    }

    private fun rig(block: Rig.() -> Unit) { val r = Rig(); try { r.block() } finally { r.scope.cancel() } }

    private fun restore(r: Rig, rate: Int = 48_000, open: (String) -> InputStream?) =
        runBlocking { runStartupRoomRestore(r.m, loader(), open, { rate }) }

    // ---- readAndDecode ----

    @Test
    fun `the picker mode keeps its own failure words and reasons`() = runBlocking {
        // An open that answers null: UNREADABLE, never stamped restore (the picker's sentence is unchanged, FC-I5).
        val nullOpen = readAndDecode({ null }, loader(), URI, NAME, 48_000, restore = false, storedName = null)
        assertEquals(
            ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.UNREADABLE, "IR file could not be opened", restore = false, name = null),
            nullOpen,
        )
        // Past the cap: TOO_MANY_BYTES with the picker's own detail.
        val big = readAndDecode({ ByteArrayInputStream(ByteArray(MAX_IR_FILE_BYTES + 1)) }, loader(), URI, NAME, 48_000, restore = false, storedName = null)
        assertEquals(
            ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.TOO_MANY_BYTES, "IR file exceeds 16 MiB cap", restore = false, name = null),
            big,
        )
        // A throw from open or from reading PROPAGATES to the ViewModel's own catch ("I/O exception").
        for ((label, open) in listOf<Pair<String, (String) -> InputStream?>>(
            opener("open throws") { throw SecurityException("grant lost") },
            opener("read throws") { ThrowingStream(IOException("storage gone")) },
        )) {
            try {
                readAndDecode(open, loader(), URI, NAME, 48_000, restore = false, storedName = null)
                fail("$label: the picker's throw must propagate")
            } catch (expected: SecurityException) {
            } catch (expected: IOException) {
            }
        }
        // A loader refusal is the loader's own reason, unstamped.
        val refused = readAndDecode({ ByteArrayInputStream(ByteArray(64) { 7 }) }, loader(), URI, NAME, 48_000, restore = false, storedName = null)
        refused as ConvolverIrLoader.LoadResult.Failure
        assertFalse(refused.restore)
        assertNull(refused.name)
        // Success: the IR carries the display name and the URI and is fitted to the target rate.
        val ok = readAndDecode({ ByteArrayInputStream(wav(48_000, 1_000)) }, loader(), URI, NAME, 48_000, restore = false, storedName = null)
        ok as ConvolverIrLoader.LoadResult.Success
        assertEquals(NAME, ok.ir.displayName)
        assertEquals(URI, ok.ir.sourceUri)
        assertEquals(48_000, ok.ir.finalRateHz)
    }

    @Test
    fun `the restore mode states every open or read failure as UNAVAILABLE, stamped with the stored name`() = runBlocking {
        val openers = listOf<Pair<String, (String) -> InputStream?>>(
            opener("SecurityException") { throw SecurityException("grant lost") },
            opener("FileNotFoundException") { throw FileNotFoundException("gone") },
            opener("IllegalArgumentException") { throw IllegalArgumentException("bad uri") },
            opener("null stream") { null },
            opener("IOException mid-read") { ThrowingStream(IOException("storage gone")) },
            opener("RuntimeException mid-read") { ThrowingStream(IllegalStateException("provider died")) },
        )
        for ((label, open) in openers) {
            val f = readAndDecode(open, loader(), URI, NAME, 48_000, restore = true, storedName = NAME) as ConvolverIrLoader.LoadResult.Failure
            assertEquals("$label: reason", ConvolverIrLoader.FailureReason.UNAVAILABLE, f.reason)
            assertTrue("$label: stamped restore", f.restore)
            assertEquals("$label: carries the stored name", NAME, f.name)
            val msg = irLoadFailureMessage(f)
            assertTrue("$label: $msg", msg.startsWith("“$NAME”, the impulse response last loaded, could not be restored: the file could not be opened or read"))
        }
        // A nameless saved room (a legacy store) states the nameless lead.
        val nameless = readAndDecode({ null }, loader(), URI, "Impulse Response", 48_000, restore = true, storedName = null) as ConvolverIrLoader.LoadResult.Failure
        assertNull(nameless.name)
        assertTrue(irLoadFailureMessage(nameless).startsWith("The impulse response last loaded could not be restored: the file could not be opened or read"))
    }

    @Test
    fun `a loader refusal on restore keeps its reason and states the lead plus the lowered sentence`() = runBlocking {
        val f = readAndDecode({ ByteArrayInputStream(ByteArray(64) { 7 }) }, loader(), URI, NAME, 48_000, restore = true, storedName = NAME) as ConvolverIrLoader.LoadResult.Failure
        assertTrue("a loader refusal, not UNAVAILABLE: ${f.reason}", f.reason != ConvolverIrLoader.FailureReason.UNAVAILABLE)
        assertTrue(f.restore); assertEquals(NAME, f.name)
        val plain = irLoadFailureMessage(f.copy(restore = false, name = null))
        assertEquals("“$NAME”, the impulse response last loaded, could not be restored: " + plain.replaceFirstChar { it.lowercaseChar() }, irLoadFailureMessage(f))
        val big = readAndDecode({ ByteArrayInputStream(ByteArray(MAX_IR_FILE_BYTES + 1)) }, loader(), URI, NAME, 48_000, restore = true, storedName = NAME) as ConvolverIrLoader.LoadResult.Failure
        assertEquals(ConvolverIrLoader.FailureReason.TOO_MANY_BYTES, big.reason)
        assertTrue(big.restore)
    }

    @Test
    fun `a cancellation is rethrown in both modes`() = runBlocking {
        for (restore in listOf(false, true)) {
            for (where in listOf("open", "read")) {
                val open: (String) -> InputStream? =
                    if (where == "open") ({ _: String -> throw CancellationException("cancelled") }) else ({ _: String -> ThrowingStream(CancellationException("cancelled")) })
                try {
                    readAndDecode(open, loader(), URI, NAME, 48_000, restore = restore, storedName = NAME)
                    fail("restore=$restore, $where: the cancellation must propagate, not become a failure")
                } catch (expected: CancellationException) {
                }
            }
        }
    }

    @Test
    fun `the NOT_OPENED_IN_TIME sentence keeps its three parts and names the file`() {
        val f = ConvolverIrLoader.LoadResult.Failure(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, "d", restore = true, name = NAME)
        val msg = irLoadFailureMessage(f)
        assertTrue(msg, msg.startsWith("“$NAME”, the impulse response last loaded, could not be restored: "))
        assertTrue("not opened in time: $msg", msg.contains("could not be opened in time when playback started"))
        assertTrue("nothing was loaded: $msg", msg.contains("nothing was loaded"))
        assertTrue("loading the file again restores it: $msg", msg.contains("loading the file again restores it"))
        assertEquals("exactly", "“$NAME”, the impulse response last loaded, could not be restored: the file could not be opened in time when playback started, and nothing was loaded; the impulse response is still saved, and loading the file again restores it.", msg)
        assertEquals("one fallback constant", RESTORE_FALLBACK_IR_NAME, com.voxmachinaaudio.player.ui.screens.dsp.PICKER_FALLBACK_IR_NAME)
    }

    // ---- runStartupRoomRestore ----

    @Test
    fun `a restore loads the room under the stored name and the intent is unchanged`() = rig {
        armed()
        restore(this) { ByteArrayInputStream(wav(48_000, 1_000)) }
        val ir = m.loadedConvolverIr
        assertNotNull("the room is loaded", ir)
        assertEquals(NAME, ir!!.displayName)
        assertEquals(URI, ir.sourceUri)
        assertEquals(ConvolverConfiguration(true, URI, NAME), m.convolverConfiguration)
        assertNull("no sentence stands", m.roomRestoreFailure.value)
        assertFalse("the commit ended the restore", m.roomRestorePendingForTest)
    }

    @Test
    fun `a restore with a null stored name loads under the fallback name`() = rig {
        armed(name = null)
        restore(this) { ByteArrayInputStream(wav(48_000, 1_000)) }
        assertEquals("Impulse Response", m.loadedConvolverIr!!.displayName)
    }

    @Test
    fun `an unavailable file states the sentence on the engine and keeps the URI and name`() {
        val openers = listOf<Pair<String, (String) -> InputStream?>>(
            opener("SecurityException") { throw SecurityException("grant lost") },
            opener("null stream") { null },
            opener("RuntimeException mid-read") { ThrowingStream(IllegalStateException("provider died")) },
        )
        for ((label, open) in openers) rig {
            armed()
            restore(this, open = open)
            val f = m.roomRestoreFailure.value
            assertNotNull("$label: a sentence stands", f)
            assertEquals("$label", ConvolverIrLoader.FailureReason.UNAVAILABLE, f!!.reason)
            assertTrue(f.restore); assertEquals(NAME, f.name)
            assertNull("$label: no IR", m.loadedConvolverIr)
            assertEquals("$label: the stored URI and name are kept", ConvolverConfiguration(true, URI, NAME), m.convolverConfiguration)
            assertFalse("$label: the failure ended the restore", m.roomRestorePendingForTest)
        }
    }

    @Test
    fun `a loader refusal on restore is stated by the engine with its own reason`() = rig {
        armed()
        restore(this) { ByteArrayInputStream(ByteArray(64) { 7 }) }
        val f = m.roomRestoreFailure.value!!
        assertTrue(f.reason != ConvolverIrLoader.FailureReason.UNAVAILABLE)
        assertTrue(f.restore); assertEquals(NAME, f.name)
        assertNull(m.loadedConvolverIr)
    }

    @Test
    fun `no URI or no intent opens nothing`() {
        for (uri in listOf<String?>(null)) rig {
            val opened = AtomicInteger(0)
            armed(uri = uri, name = null)
            restore(this) { opened.incrementAndGet(); ByteArrayInputStream(wav(48_000, 1_000)) }
            assertEquals("URI null: not opened", 0, opened.get())
            assertNull(m.roomRestoreFailure.value)
        }
        rig {
            val opened = AtomicInteger(0)
            restore(this) { opened.incrementAndGet(); ByteArrayInputStream(wav(48_000, 1_000)) }
            assertEquals("no intent at all: not opened", 0, opened.get())
        }
        rig {
            // An IR already held is never armed: the restore is not owed.
            m.loadRoom(decode("content://held", "Held"), "Held", "content://held")
            assertFalse(m.armRoomRestore())
        }
    }

    @Test
    fun `a pick or Clear during the restore means the restore publishes nothing`() {
        val acts = listOf<Pair<String, DspChainManager.() -> Unit>>(
            act("pick") { loadRoom(decode("content://pick", "Pick"), "Pick", "content://pick") },
            act("Clear") { clearRoom() },
        )
        for ((label, act) in acts) for (succeeds in listOf(true, false)) rig {
            armed()
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val open: (String) -> InputStream? = {
                entered.countDown(); release.await(10, TimeUnit.SECONDS)
                if (succeeds) ByteArrayInputStream(wav(48_000, 1_000)) else throw SecurityException("grant lost")
            }
            val job = scope.launch { runStartupRoomRestore(m, loader(), open, { 48_000 }) }
            assertTrue("$label/$succeeds: the open is parked", entered.await(10, TimeUnit.SECONDS))
            m.act()
            release.countDown()
            runBlocking { withTimeout(10_000) { job.join() } }
            assertNull("$label/$succeeds: no sentence", m.roomRestoreFailure.value)
            assertEquals("$label/$succeeds: the winner's room stands", if (label == "pick") "Pick" else null, m.loadedConvolverIr?.displayName)
            assertFalse("$label/$succeeds: the act ended the restore", m.roomRestorePendingForTest)
        }
    }

    @Test
    fun `an abandon during the decode discards its result`() = rig {
        armed()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val open: (String) -> InputStream? = {
            entered.countDown(); release.await(10, TimeUnit.SECONDS)
            ByteArrayInputStream(wav(48_000, 1_000))
        }
        val job = scope.launch { runStartupRoomRestore(m, loader(), open, { 48_000 }) }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        m.abandonRoomRestore()
        release.countDown()
        runBlocking { withTimeout(10_000) { job.join() } }
        assertNull("the abandoned decode loaded nothing", m.loadedConvolverIr)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, m.roomRestoreFailure.value!!.reason)
        assertFalse("the abandon ended the restore", m.roomRestorePendingForTest)
    }

    @Test
    fun `a cold restore at 48k and at 384k states the true ceiling`() {
        for (rate in listOf(48_000, 384_000)) rig {
            armed()
            restore(this, rate = rate) { ByteArrayInputStream(wav(rate, 200_000)) }
            val ir = m.loadedConvolverIr!!
            assertEquals("fit at the cold rate", rate, ir.finalRateHz)
            assertEquals("the cut is the ceiling at $rate", ceiling(rate), ir.taps)
            assertEquals(131_072, ir.taps)
        }
    }

    // ---- seedSavedDspSettings ----

    private val eqOn = EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = false)
    private val crossfeedOn = CrossfeedConfiguration(enabled = true, custom = CrossfeedVoicing.of(700, 60))
    private val audOn = AuditoryCompConfiguration(enabled = true, referenceLevelDb = 80f)
    private val roomOn = ConvolverConfiguration(true, URI, NAME)

    @Test
    fun `the seed function hands all four reads to one seed act`() {
        val seen = AtomicReference<List<Any?>>()
        val room = seedSavedDspSettings(
            seed = { e, c, a, r -> seen.set(listOf(e, c, a, r)) },
            readEq = { eqOn }, readCrossfeed = { crossfeedOn }, readAuditoryComp = { audOn }, readRoom = { roomOn },
        )
        assertEquals(listOf<Any?>(eqOn, crossfeedOn, audOn, roomOn), seen.get())
        assertEquals(roomOn, room)
    }

    @Test
    fun `a throw from any read leaves that default, does not propagate, and the others still seed`() {
        class Boom : RuntimeException("store unreadable")
        val cases = listOf(
            "eq" to listOf<Any?>(null, crossfeedOn, audOn, roomOn),
            "crossfeed" to listOf<Any?>(eqOn, null, audOn, roomOn),
            "aud" to listOf<Any?>(eqOn, crossfeedOn, null, roomOn),
            "room" to listOf<Any?>(eqOn, crossfeedOn, audOn, null),
        )
        for ((which, expected) in cases) {
            val seen = AtomicReference<List<Any?>>()
            val room = seedSavedDspSettings(
                seed = { e, c, a, r -> seen.set(listOf(e, c, a, r)) },
                readEq = { if (which == "eq") throw Boom() else eqOn },
                readCrossfeed = { if (which == "crossfeed") throw Boom() else crossfeedOn },
                readAuditoryComp = { if (which == "aud") throw Boom() else audOn },
                readRoom = { if (which == "room") throw Boom() else roomOn },
            )
            assertEquals("$which throws", expected, seen.get())
            assertEquals(if (which == "room") null else roomOn, room)
        }
        // Against the real manager: nothing is written over an unread store, and the write-behind's gate stays shut.
        rig {
            seedSavedDspSettings(m::seedDspSettings, { throw Boom() }, { throw Boom() }, { throw Boom() }, { throw Boom() })
            assertNull(m.eqConfiguration); assertNull(m.crossfeedConfiguration); assertNull(m.auditoryCompConfiguration)
            assertNull(m.convolverConfiguration)
            assertNull(m.roomSeedFromStore)
            assertTrue("no restore is owed", !m.armRoomRestore())
        }
    }

    @Test
    fun `a cancellation from a read is rethrown, not swallowed`() {
        try {
            seedSavedDspSettings({ _, _, _, _ -> fail("must not seed") }, { throw CancellationException("c") }, { crossfeedOn }, { audOn }, { roomOn })
            fail("the cancellation must propagate")
        } catch (expected: CancellationException) {
        }
    }

    // ---- Idle parity: seedDspSettings reproduces what the ViewModel's bind-time pushes did ----

    private val eqConfigs = listOf(
        "disabled" to EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = false),
        "enabled flat" to EqConfiguration(mode = EqMode.GRAPHIC, bands = emptyList(), enabled = true),
        "enabled shaped" to EqConfiguration(
            mode = EqMode.PARAMETRIC, bands = listOf(BiquadBand(1000f, 3f, 1f, FilterType.PEAK)), enabled = true, preampDb = -1f,
        ),
    )

    @Test
    fun `seedDspSettings reads as the old bind-time pushes did under BIT_PERFECT and SOURCE_MATCHING`() {
        val statuses = mutableMapOf<String, EqStatus>()
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) for ((label, eq) in eqConfigs) {
            fun manager(published: AtomicInteger, diag: EngineDiagnosticsPublisher): DspChainManager {
                val scope = newScope()
                return DspChainManager(scope, { published.incrementAndGet() }, {}, { null }, { policy }, { 2 }, diag, identity, FakeIrPeakGainMeasurer())
            }
            val newPub = AtomicInteger(0); val newDiag = EngineDiagnosticsPublisher()
            val oldPub = AtomicInteger(0); val oldDiag = EngineDiagnosticsPublisher()
            val seeded = manager(newPub, newDiag)
            val pushed = manager(oldPub, oldDiag)

            seeded.seedDspSettings(eq, crossfeedOn, audOn, roomOn)
            // The ViewModel's bind: the three pushes, then the room seed.
            pushed.updateEqConfiguration(eq, immediate = true)
            pushed.updateCrossfeedConfiguration(crossfeedOn)
            pushed.updateAuditoryCompConfiguration(audOn)
            pushed.seedDspSettings(null, null, null, roomOn)

            val ctx = "$policy/$label"
            assertEquals("$ctx: eq", pushed.eqConfiguration, seeded.eqConfiguration)
            assertEquals("$ctx: crossfeed", pushed.crossfeedConfiguration, seeded.crossfeedConfiguration)
            assertEquals("$ctx: aud-comp", pushed.auditoryCompConfiguration, seeded.auditoryCompConfiguration)
            assertEquals("$ctx: room intent", pushed.convolverConfiguration, seeded.convolverConfiguration)
            assertEquals("$ctx: room intent flow", pushed.roomIntentFlow.value, seeded.roomIntentFlow.value)
            assertEquals("$ctx: eq diagnostics", oldDiag.diagnostics.value.eq, newDiag.diagnostics.value.eq)
            assertEquals("$ctx: eq status", oldDiag.diagnostics.value.eqStatus, newDiag.diagnostics.value.eqStatus)
            assertTrue("$ctx: the live-fidelity recompute hook ran at least once", newPub.get() >= 1)
            assertNull("$ctx: the idle seed owes no restore until armed", seeded.roomRestoreFailure.value)
            statuses["$policy/$label"] = newDiag.diagnostics.value.eqStatus
            // The seed made the idle readout change from the engine default, where the policy says it should.
            if (policy == FidelityPolicy.BIT_PERFECT) assertEquals("$ctx: BIT_PERFECT reads ABSENT", EqStatus.ABSENT, newDiag.diagnostics.value.eqStatus)
        }
        assertEquals("the probe discriminates the policies", EqStatus.DISABLED, statuses["SOURCE_MATCHING/disabled"])
        assertEquals(EqStatus.FLAT, statuses["SOURCE_MATCHING/enabled flat"])
    }

    @Test
    fun `seedDspSettings assigns without any hot-swap and a null leaves the default`() = rig {
        m.seedDspSettings(null, crossfeedOn, null, null)
        assertNull(m.eqConfiguration)
        assertEquals(crossfeedOn, m.crossfeedConfiguration)
        assertNull(m.auditoryCompConfiguration)
        assertNull(m.convolverConfiguration)
        assertNull("no processors were built", m.activeConvolverProcessor)
    }

    companion object {
        private const val URI = "content://room/1"
        private const val NAME = "Cathedral"
    }
}
