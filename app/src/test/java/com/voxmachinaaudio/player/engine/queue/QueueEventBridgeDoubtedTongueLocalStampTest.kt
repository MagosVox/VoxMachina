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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.io.File
import java.lang.reflect.Field
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rite of the Doubted Tongue, Gate 2 correction wave (W7b) — the LOCAL structural stamp,
 * driven at path level through a real `file:` URI.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`. Attestation standard:
 * `Doctrine/test_attestation_charter.md` — each test below carries TA1/TA2/TA3.
 *
 * **Harness.** The local arm of [QueueEventBridge.tryParseDsdHeaderSuspending] reads its bytes
 * through `appContext.contentResolver.openInputStream`, so this class is
 * [RobolectricTestRunner]-driven (the idiom of
 * [QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest]): a bare `Unsafe`-allocated bridge
 * with `scope` and `appContext` ([RuntimeEnvironment.getApplication]) injected. Robolectric's
 * `ContentResolver` opens the `file:` scheme natively, so a real temp `.dsf` is the fixture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QueueEventBridgeDoubtedTongueLocalStampTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun setField(bridge: QueueEventBridge, name: String, value: Any?) {
        QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
    }

    private fun bareBridge(): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        setField(bridge, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        setField(bridge, "appContext", RuntimeEnvironment.getApplication())
        setField(bridge, "passagePublishLock", Any())
        return bridge
    }

    private fun failureField(bridge: QueueEventBridge): ProbeFailureReason? =
        QueueEventBridge::class.java.getDeclaredField("lastDsdParseFailure")
            .also { it.isAccessible = true }.get(bridge) as ProbeFailureReason?

    private val stale = ProbeFailureReason.LocalCodecError("stale stamp from a prior track")

    /** The seam test's synthetic DSF: a block size other than 4096 is a structural refusal. */
    private fun dsf(blockSize: Int = 4096, sampleRateHz: Int = 2_822_400): ByteArray {
        val payload = 4096 * 2
        val dataChunkSize = payload.toLong() + 12L
        val buf = ByteBuffer.allocate(92 + payload).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L); buf.putLong(92L + dataChunkSize); buf.putLong(0L)
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)
        buf.putInt(1); buf.putInt(0); buf.putInt(2); buf.putInt(2)
        buf.putInt(sampleRateHz); buf.putInt(1); buf.putLong(sampleRateHz.toLong())
        buf.putInt(blockSize); buf.putInt(0)
        buf.put("data".toByteArray(Charsets.US_ASCII)); buf.putLong(dataChunkSize)
        return buf.array()
    }

    private fun localDsf(bytes: ByteArray): String {
        val file: File = tmp.newFile("a.dsf").apply { writeBytes(bytes) }
        return file.toURI().toString()
    }

    /**
     * TA1 (what tested): Writes a valid DSF to a temp file and calls the suspending header
     *   probe with its `file:` URI and the default sink; asserts DSD64 info and no failure
     *   stamp — the control proving the `file:` route really reaches the parser here.
     * TA2 (user-observable): A valid local DSD file on the listener's device starts as DSD
     *   with a clean fidelity readout.
     * TA3 (semantics): INV-DT-1 of `campaign_rite_of_the_doubted_tongue.md` — the local lane is
     *   byte-identical for a well-formed file.
     */
    @Test
    fun `control -- a valid local DSF is witnessed as DSD through the file scheme`() = runBlocking {
        val bridge = bareBridge()
        val info = bridge.tryParseDsdHeaderSuspending(localDsf(dsf()), "a.dsf", null)
        assertNotNull("the file: route must reach the parser", info)
        assertEquals(DsdRate.DSD64, info!!.dsdRate)
        assertNull(failureField(bridge))
    }

    /**
     * TA1 (what tested): Writes a DSF whose block size is 8192 to a temp file, pre-seeds the
     *   cold-start failure field with a stale reason, and calls the suspending probe with
     *   the `file:` URI and the DEFAULT sink; asserts null and that the field now equals the
     *   typed container refusal built from the reviewed lane-neutral constant (the stale
     *   stamp replaced, not merely cleared).
     * TA2 (user-observable): A local DSD file whose container the Engine's own parser rejects
     *   is refused with a plain reason on the error band instead of being handed to a
     *   general-purpose decoder that would play it down-converted.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` on the LOCAL lane —
     *   the structural reject is a typed refusal through the cold-start-owned sink, never a
     *   silent null; Charter §XI.1.
     */
    @Test
    fun `a local DSF the parser structurally refuses stamps the typed refusal through the default sink`() = runBlocking {
        val bridge = bareBridge()
        setField(bridge, "lastDsdParseFailure", stale)
        val info = bridge.tryParseDsdHeaderSuspending(localDsf(dsf(blockSize = 8192)), "a.dsf", null)
        assertNull("a structurally refused container is never DSD info", info)
        assertEquals(
            ProbeFailureReason.UnsupportedContainerVariant(QueueEventBridge.DSD_CONTAINER_REFUSED_COPY),
            failureField(bridge),
        )
    }

    /**
     * TA1 (what tested): The same malformed local DSF, probed with an injected capturing sink
     *   and the field pre-seeded; asserts the sink received exactly the typed container
     *   refusal and the field still holds the pre-seeded value (same instance).
     * TA2 (user-observable): A track being prepared in the background that turns out to be a
     *   damaged local DSD file never makes the track the listener just started look broken,
     *   nor erases its real error.
     * TA3 (semantics): The G7-P1 cold-start-owned-field rule (QueueEventBridge KDoc on the
     *   failure field) on the local lane — a non-null sink owns the signal; the probe stage
     *   touches neither the clear nor the stamp.
     */
    @Test
    fun `with an injected sink the local refusal reaches the sink and the cold-start field is untouched`() = runBlocking {
        val bridge = bareBridge()
        setField(bridge, "lastDsdParseFailure", stale)
        val captured = mutableListOf<ProbeFailureReason>()
        val info = bridge.tryParseDsdHeaderSuspending(
            localDsf(dsf(blockSize = 8192)), "a.dsf", null, failureSink = { captured += it },
        )
        assertNull(info)
        assertEquals(1, captured.size)
        assertTrue(captured[0] is ProbeFailureReason.UnsupportedContainerVariant)
        assertEquals(
            QueueEventBridge.DSD_CONTAINER_REFUSED_COPY,
            (captured[0] as ProbeFailureReason.UnsupportedContainerVariant).message,
        )
        assertSame("the injected sink must leave the cold-start field alone", stale, failureField(bridge))
    }
}
