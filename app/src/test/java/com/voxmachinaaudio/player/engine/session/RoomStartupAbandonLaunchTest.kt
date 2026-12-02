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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.FakeIrPeakGainMeasurer
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.engine.regime.RateSwitchMode
import com.voxmachinaaudio.player.engine.regime.TrackRejectionReason
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Founded Chain (the USB lane's launch drops a pending restore): the REAL `executeCreateSession` on the [WideDispatcherShell], with a
 * REAL [DspChainManager] seated in place of the shell's bare one (so the pending flag, the failure record and the abandon are the production
 * ones), and the tempered seams replaced by recording ones. Nothing waits: the first launch that reaches a build drops a pending restore.
 *
 * Where the drop sits. It is past the entry guards (abort at entry, no device, no connection, no spec) and past the tempered deferral, ahead of the
 * first room read. So a launch that halts at a guard, or that only defers for its tempered row read, leaves the restore pending; the launch that
 * reaches the build, including the deferral's re-entry, drops it.
 *
 * What is observed. The shell stops the launch before the build, so `ctx.roomIntent` is not visible past it. The room the launch reads is observed at the
 * dispatcher's FIRST read after the intent snapshot, `provisionalRejectedRates` (the snapshot is taken at assembly start, immediately before it): a probe
 * there records the intent and whether the restore was still pending, as they stood. For a DSD first track the early override reads that same snapshot: a
 * loaded, enabled room makes the early override refuse this DAC's PCM fallback (it has no PCM rate), recorded as [TrackRejectionReason.DSD_NO_FALLBACK_RATE];
 * a dry launch records none.
 *
 * DECLARED LIMIT: the PCM fallback itself (a DAC with PCM rates) is not run here (the shell's DAC has none), so "nothing skipped" for a DSD first track is
 * observed as the room being READ by the early override, not as a fallback session opening.
 *
 * The drop is UNCONDITIONAL (the second cure round): the BASELINE_LOCKED override re-entry repeats it, a no-op when the first pass already dropped.
 */
class RoomStartupAbandonLaunchTest {

    private var shell: WideDispatcherShell? = null
    private var dsp: DspChainManager? = null
    private val recorded = CopyOnWriteArrayList<TrackRejectionReason>()
    private val continuations = CopyOnWriteArrayList<() -> Unit>()
    private val policyRef = AtomicReference(FidelityPolicy.SOURCE_MATCHING)
    private val aborted = AtomicBoolean(false)

    /** One entry per call of the dispatcher's first post-snapshot read: the intent and whether the restore was still pending, as they stood. */
    private class Probe(val config: ConvolverConfiguration?, val ir: ConvolverIr?, val pending: Boolean)
    private val probes = CopyOnWriteArrayList<Probe>()

    @After fun tearDown() { shell?.scope?.cancel() }

    private val meta = SourceMetadata(
        codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 48_000, bitDepth = null, channelCount = 2,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private val pcmSpec = StreamSpec(
        sampleRateHz = 48_000, channelCount = 2, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )
    private val dopSpec = pcmSpec.copy(sampleRateHz = 176_400, payloadFormat = PayloadFormat.DOP_24)

    private fun set(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            val f = runCatching { c!!.getDeclaredField(name) }.getOrNull()
            if (f != null) { f.isAccessible = true; f.set(target, value); return }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }

    /**
     * A shell over [pcmSpec] (a PCM first track) or [dopSpec] (a DSD first track), the real manager seated. When [armed] the saved
     * room is seeded and the restore armed (a cold start with a saved file).
     */
    private fun rig(dsd: Boolean = false, armed: Boolean = true, needsTemperedRead: Boolean = false): WideDispatcherShell {
        val s = WideDispatcherShell(
            profiles = emptyList(),
            scanner = ScannerResult(profiles = emptyList(), logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = pcmSpec, live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING, dvEnabled = false, sourceMeta = meta,
            dsdInfo = if (dsd) com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo(
                sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300,
                dsdRate = com.voxmachinaaudio.player.audio.dsd.DsdRate.DSD64, durationMs = 300_000, blockSizePerChannel = 4096,
                dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
                interleaveMode = com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode.BLOCK_PER_CHANNEL,
                bitOrder = com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
            ) else null,
        )
        shell = s
        val identity = object : IrResampleDispatcher {
            override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
        }
        val real = DspChainManager(s.scope, {}, {}, { null }, { policyRef.get() }, { 2 }, EngineDiagnosticsPublisher(), identity, FakeIrPeakGainMeasurer())
        dsp = real
        set(s.dispatcher, "dspChainManager", real)
        if (dsd) s.overrideSpec = dopSpec
        fun seam(name: String, value: Any?) = set(s.dispatcher, name, value)
        seam("fidelityPolicyLive", { policyRef.get() })
        seam("isLaunchAborted", { _: Long -> aborted.get() })
        seam("recordClassifyRejection", { r: TrackRejectionReason -> recorded.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict? })
        seam("temperedLaunchNeedsRead", { _: Long, _: FidelityPolicy -> needsTemperedRead })
        seam("temperedResolvableHeld", { _: Long, _: FidelityPolicy, _: Int -> false })
        seam("temperedReadForLaunch", { _: Long, then: () -> Unit -> continuations.add(then); Unit })
        seam("provisionalRejectedRates", {
            probes.add(Probe(real.convolverConfiguration, real.loadedConvolverIr, real.roomRestorePendingForTest))
            emptySet<Int>()
        })
        if (armed) {
            real.seedDspSettings(null, null, null, ConvolverConfiguration(true, URI, NAME))
            assertTrue(real.armRoomRestore())
        }
        return s
    }

    private fun ir() = ConvolverIr(
        samples = FloatArray(8) { 0.5f }, taps = 8, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
        displayName = NAME, sourceUri = URI, rawSamples = FloatArray(8) { 0.5f },
    )

    // ---- Launches: a guard halt and the tempered deferral leave the restore pending; a launch that reaches the build drops it ----

    @Test
    fun `a launch that halts at the device guard leaves the restore pending`() {
        val s = rig()
        s.usb.javaClass.getDeclaredField("currentDevice").also { it.isAccessible = true }.set(s.usb, null)
        s.dispatcher.executeCreateSession(1L)
        assertTrue("the launch never reached the room read", probes.isEmpty())
        assertTrue("the restore still stands", dsp!!.roomRestorePendingForTest)
        assertNull("nothing stated", dsp!!.roomRestoreFailure.value)
        // Control: the same rig with its device present reaches the room read and drops the restore.
        val ok = rig()
        ok.dispatcher.executeCreateSession(1L)
        assertEquals(1, probes.size)
        assertFalse(dsp!!.roomRestorePendingForTest)
        ok.scope.cancel()
    }

    @Test
    fun `a launch aborted at entry leaves the restore pending`() {
        val s = rig()
        aborted.set(true)
        s.dispatcher.executeCreateSession(1L)
        assertTrue(probes.isEmpty())
        assertTrue("the restore still stands", dsp!!.roomRestorePendingForTest)
        assertNull(dsp!!.roomRestoreFailure.value)
    }

    @Test
    fun `a first PCM launch that reaches the build drops the restore before the room read and builds dry`() {
        val s = rig()
        s.dispatcher.executeCreateSession(1L)
        assertEquals("assembled synchronously, on the caller's thread", 1, probes.size)
        assertTrue("no deferral for the room", continuations.isEmpty())
        val p = probes.single()
        assertFalse("dropped BEFORE the room read", p.pending)
        assertNull("the session builds dry", p.ir)
        assertEquals("the stored URI and name are kept", ConvolverConfiguration(true, URI, NAME), p.config)
        val sentence = dsp!!.roomRestoreFailure.value
        assertNotNull(sentence)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, sentence!!.reason)
        assertEquals(NAME, sentence.name)
        assertFalse("a later commit is refused", dsp!!.restoreRoom(ir()))
        assertNull(dsp!!.loadedConvolverIr)
        assertTrue(s.reached.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `a first DSD launch that reaches the build drops the restore and decides nothing against the room`() {
        val s = rig(dsd = true)
        s.dispatcher.executeCreateSession(1L)
        assertEquals(1, probes.size)
        assertFalse(probes.single().pending)
        assertNull(probes.single().ir)
        assertTrue("a dry DSD launch is not refused for a room", recorded.isEmpty())
        assertTrue("nothing deferred", continuations.isEmpty())
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, dsp!!.roomRestoreFailure.value!!.reason)
        assertFalse(dsp!!.restoreRoom(ir()))
    }

    @Test
    fun `a restore that committed before the first launch is carried by it, PCM and DSD`() {
        val s = rig()
        val room = ir()
        assertTrue(dsp!!.restoreRoom(room))
        s.dispatcher.executeCreateSession(1L)
        val p = probes.single()
        assertSame("the launch carries the committed room", room, p.ir)
        assertFalse("the commit ended the restore", p.pending)
        assertNull("nothing was abandoned or stated", dsp!!.roomRestoreFailure.value)

        recorded.clear(); probes.clear()
        val d = rig(dsd = true)
        assertTrue(dsp!!.restoreRoom(room))
        d.dispatcher.executeCreateSession(1L)
        assertSame(room, probes.single().ir)
        assertEquals("the early override read the room (the DAC refuses the PCM fallback)", listOf(TrackRejectionReason.DSD_NO_FALLBACK_RATE), recorded.toList())
        assertNull(dsp!!.roomRestoreFailure.value)
    }

    @Test
    fun `under a refusing policy a launch that reaches the build still drops the restore`() {
        for (p in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
            probes.clear()
            policyRef.set(p)
            val s = rig()
            s.dispatcher.executeCreateSession(1L)
            assertFalse("$p: dropped", dsp!!.roomRestorePendingForTest)
            assertEquals("$p", ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, dsp!!.roomRestoreFailure.value!!.reason)
            assertFalse("$p: so no commit lands during that session", dsp!!.restoreRoom(ir()))
            s.scope.cancel()
        }
    }

    @Test
    fun `the rate-switch override re-entry drops the restore as any launch does, and is a no-op when it was already dropped`() {
        // (a) The override call is the first to reach the build (nothing dropped before it): it drops, unconditionally.
        val s = rig()
        s.dispatcher.executeCreateSession(1L, rateSwitchOverride = RateSwitchMode.BASELINE_LOCKED)
        assertFalse("the override re-entry dropped the pending restore", dsp!!.roomRestorePendingForTest)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, dsp!!.roomRestoreFailure.value!!.reason)
        assertFalse("so a late commit is refused", dsp!!.restoreRoom(ir()))
        s.scope.cancel()

        // (b) The normal launch dropped it first; the override re-entry that follows is a no-op: the record is the same instance, nothing re-stated.
        val t = rig()
        t.dispatcher.executeCreateSession(1L)
        val stated = dsp!!.roomRestoreFailure.value
        assertNotNull(stated)
        t.dispatcher.executeCreateSession(1L, rateSwitchOverride = RateSwitchMode.BASELINE_LOCKED)
        assertSame("the repeat did not re-state the sentence", stated, dsp!!.roomRestoreFailure.value)
        assertFalse(dsp!!.roomRestorePendingForTest)
        t.scope.cancel()

        // (c) A restore that committed: the override re-entry states nothing and the room stays.
        val u = rig()
        val room = ir()
        assertTrue(dsp!!.restoreRoom(room))
        u.dispatcher.executeCreateSession(1L, rateSwitchOverride = RateSwitchMode.BASELINE_LOCKED)
        assertNull(dsp!!.roomRestoreFailure.value)
        assertSame(room, dsp!!.loadedConvolverIr)
    }

    @Test
    fun `an unarmed engine - the launch proceeds and states nothing`() {
        val s = rig(armed = false)
        s.dispatcher.executeCreateSession(1L)
        assertEquals(1, probes.size)
        assertNull(dsp!!.roomRestoreFailure.value)
        assertTrue(continuations.isEmpty())
    }

    @Test
    fun `the tempered deferral pass leaves the restore pending, and the re-entry drops it`() {
        val s = rig(dsd = true, needsTemperedRead = true)
        s.dispatcher.executeCreateSession(1L)
        assertEquals("the tempered read started synchronously", 1, continuations.size)
        assertTrue("the deferral pass left the restore pending", dsp!!.roomRestorePendingForTest)
        assertNull("and stated nothing", dsp!!.roomRestoreFailure.value)
        assertTrue(probes.isEmpty())
        continuations.single().invoke()
        assertTrue(s.reached.await(10, TimeUnit.SECONDS))
        assertEquals(1, probes.size)
        assertFalse("dropped before the re-entry's room read", probes.single().pending)
        assertNull("the re-entry's dry snapshot", probes.single().ir)
        assertEquals("one deferral only", 1, continuations.size)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, dsp!!.roomRestoreFailure.value!!.reason)
    }

    @Test
    fun `a launch superseded during its tempered read leaves the restore pending`() {
        val s = rig(dsd = true, needsTemperedRead = true)
        s.dispatcher.executeCreateSession(1L)
        s.dispatcher.executeCreateSession(2L)
        assertTrue("both passes only deferred", dsp!!.roomRestorePendingForTest)
        assertNull(dsp!!.roomRestoreFailure.value)
    }

    // ---- Source pin (the site's placement), with mutant controls ----

    @Test
    fun `the drop is unconditional, past the entry guards and the tempered deferral, after the override is consumed and before the first room read (source pin)`() {
        val src = code(readMain("engine/session/SessionCreationDispatcher.kt"))
        val entry = src.substring(src.indexOf("fun executeCreateSession("))
        val drop = "dspChainManager.abandonRoomRestore()"
        val call = "\n        $drop\n" // one unconditional statement on its own line
        fun ok(t: String): Boolean {
            val defer = t.indexOf("deferForTemperedRead(epoch)")
            val abortedAt = t.indexOf("if (abortedAtEntry)")
            val device = t.indexOf("DAC disconnected.")
            val connection = t.indexOf("DAC connection lost.")
            val spec = t.indexOf("no playback spec available")
            val consumed = t.indexOf("setSessionOverrideSpec(null)")
            val abandon = t.indexOf(call)
            val snap = t.indexOf("dspChainManager.roomIntentSnapshot()")
            return defer in 0 until abortedAt && abortedAt < device && device < connection && connection < spec && spec < consumed &&
                consumed < abandon && abandon < snap
        }
        assertTrue(ok(entry))
        val without = entry.replace(call, "\n")
        assertFalse("mutant: drop deleted", ok(without))
        val atEntry = without.replace("if (deferForTemperedRead(epoch)) return\n        }", "if (deferForTemperedRead(epoch)) return\n        }$call")
        assertTrue("control: the mutant edit landed", atEntry.contains(call))
        assertFalse("mutant: drop moved back to the entry (ahead of the guards)", ok(atEntry))
        val afterSnap = without.replace("dspChainManager.roomIntentSnapshot()", "dspChainManager.roomIntentSnapshot()$call")
        assertTrue("control: the mutant edit landed", afterSnap.contains(call))
        assertFalse("mutant: drop moved after the snapshot", ok(afterSnap))
        val conditioned = entry.replace(call, "\n        if (rateSwitchOverride == null) $drop\n")
        assertTrue("control: the mutant edit landed", conditioned.contains("if (rateSwitchOverride == null) $drop"))
        assertFalse("mutant: a drop conditioned on the override being null is caught", ok(conditioned))
        assertFalse("no drop is conditioned on the override", Regex("rateSwitchOverride\\s*==\\s*null\\)?\\s*\\{?\\s*dspChainManager\\.abandonRoomRestore").containsMatchIn(src))
        assertEquals("exactly one drop site in the dispatcher", 1, Regex("abandonRoomRestore\\(\\)").findAll(src).count())
        for (gone in listOf("deferForSettle", "Settled(tempered", "roomRestoreBoundMs", "roomNeedsWait", "roomStartupSettled")) assertFalse("removed: $gone", src.contains(gone))
        assertTrue("control: the predicate sees a planted one", (src + "\ndeferForSettle").contains("deferForSettle"))
    }

    private fun code(src: String): String = src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    private fun readMain(rel: String): String {
        val path = "src/main/java/com/voxmachinaaudio/player/$rel"
        return listOf(java.io.File(path), java.io.File("app/$path"), java.io.File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
    }

    companion object {
        private const val URI = "content://room/1"
        private const val NAME = "Cathedral"
    }
}
