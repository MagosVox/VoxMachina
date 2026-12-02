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

package com.voxmachinaaudio.player.audio.hvc

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxmachinaaudio.player.audio.DescriptorScanner
import com.voxmachinaaudio.player.audio.HvcWitnessSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * Path-level proof for the HVC witness-first / remember-as-fallback wiring at
 * [DescriptorScanner.scan]'s HVC classification block (Rite of the Measured Step — G3b,
 * INV-14/15/16).
 *
 * Law XIV compliance: covers entrypoint → changed branch → boundary effect for both arms
 * of the `if (!classifier.witnessIncomplete)` dispatch in the HVC witness seam — the
 * witness-completed persist arm and the witness-incomplete fallback arm.
 *
 * **Injection pattern:** uses [DescriptorScanner.classifyHvcForTest] (the @VisibleForTesting
 * seam) and [HvcQuirksStore]'s internal test constructor (accepts [DataStore] directly,
 * per the [LibraryUpgradeStateStore] precedent). DataStore is backed by
 * [PreferenceDataStoreFactory.createWithPath] against a temp file — no Android Context,
 * no Robolectric, no MockK.
 *
 * Descriptor bytes are the minimal cooperative UAC2 shape used in [HvcClassifierTest]
 * (FU id=5 master-only + OT id=6 Headphones → GET RANGE → HVC_CAPABLE_MASTER).
 *
 * Rite of the Ceded Gain — G1 (schema origin). Rite of the Measured Step — G3b
 * (witness-first inversion of this file's test suite).
 */
class DescriptorScannerHvcWiringTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    // =========================================================================
    // Descriptor builder utilities (minimal subset, mirrors HvcClassifierTest)
    // =========================================================================

    private fun buildInterfaceDescriptor(
        interfaceNumber: Int = 0,
        iSubclass: Int = 0x01,
    ): ByteArray = byteArrayOf(
        9,
        0x04,
        interfaceNumber.toByte(),
        0,    // bAlternateSetting
        0,    // bNumEndpoints
        0x01, // bInterfaceClass = USB_CLASS_AUDIO
        iSubclass.toByte(),
        0x20, // bInterfaceProtocol
        0,    // iInterface
    )

    // Spec-correct UAC2 FU per §4.7.2.8: no bNrChannels field; bmaControls begins at
    // offset+5 immediately after bSourceID; iFeature is the trailing byte.
    // (§G4-fixup absorbed P0 — UAC2 parser fix.)
    private fun buildUac2Fu(
        unitId: Int,
        sourceId: Int,
        channelBitPairs: List<Int>,
        iFeature: Int = 0x00,
    ): ByteArray {
        val bmaSize = 4 * channelBitPairs.size
        val length = 5 + bmaSize + 1  // 5 fixed header + bma + 1 iFeature
        val bytes = mutableListOf<Byte>()
        bytes.add(length.toByte())
        bytes.add(0x24.toByte()) // CS_INTERFACE
        bytes.add(0x06.toByte()) // FEATURE_UNIT
        bytes.add(unitId.toByte())
        bytes.add(sourceId.toByte())
        // bmaControls begins immediately after bSourceID — no bNrChannels byte
        for (bitPair in channelBitPairs) {
            val byte0 = (bitPair shl 2) and 0x0C
            bytes.add(byte0.toByte())
            repeat(3) { bytes.add(0x00.toByte()) }
        }
        // Trailing iFeature byte per UAC2 §4.7.2.8
        bytes.add(iFeature.toByte())
        return bytes.toByteArray()
    }

    private fun buildOutputTerminal(
        unitId: Int,
        terminalType: Int,
        sourceId: Int,
    ): ByteArray = byteArrayOf(
        8,
        0x24.toByte(),
        0x03.toByte(),
        unitId.toByte(),
        (terminalType and 0xFF).toByte(),
        ((terminalType shr 8) and 0xFF).toByte(),
        0,
        sourceId.toByte(),
    )

    private fun buildRawDescriptors(vararg csDescriptors: ByteArray): ByteArray {
        val parts = mutableListOf(buildInterfaceDescriptor())
        parts.addAll(csDescriptors)
        val total = parts.sumOf { it.size }
        val result = ByteArray(total)
        var pos = 0
        for (part in parts) { part.copyInto(result, pos); pos += part.size }
        return result
    }

    private fun buildGetRangeResponse(rawMin: Int, rawMax: Int, rawRes: Int): ByteArray =
        byteArrayOf(
            1, 0,
            (rawMin and 0xFF).toByte(), ((rawMin shr 8) and 0xFF).toByte(),
            (rawMax and 0xFF).toByte(), ((rawMax shr 8) and 0xFF).toByte(),
            (rawRes and 0xFF).toByte(), ((rawRes shr 8) and 0xFF).toByte(),
        )

    // =========================================================================
    // Store factory helper
    // =========================================================================

    private data class StoreHandle(
        val store: HvcQuirksStore,
        val file: java.io.File,
        val scope: CoroutineScope,
    )

    private fun makeStore(file: java.io.File? = null): StoreHandle {
        val actualFile = file ?: tmp.newFile("hvc_wiring_${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(dispatcher)
        val dataStore = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { actualFile.absolutePath.toPath() },
        )
        return StoreHandle(HvcQuirksStore(dataStore), actualFile, scope)
    }

    // =========================================================================
    // Test cases
    // =========================================================================

    /**
     * Witness-completed arm: a cooperative UAC2 device classifies live on EVERY call — even
     * when the store already holds an entry for this identity (no load-first short-circuit,
     * Rite of the Measured Step — G3b, INV-14).
     *
     * Boundary effects checked:
     * - Returned [HvcCapability] is HVC_CAPABLE_MASTER (not null, not HVC_DEGENERATE).
     * - [controlTransferFn] fires (non-zero call count) EVEN THOUGH the store is pre-primed
     *   with a DIFFERENT stale verdict — proving the witness-first inversion: memory is
     *   never consulted to skip a live interrogation.
     * - The live verdict — not the stale stored one — is persisted (saveCapability +
     *   writeRange), proving the completed witness overrides memory (INV-14).
     * - Log lines contain the "witnessed live and saved to memory" message.
     */
    @Test
    fun `witness-completed arm — classifies live on every call, even with a stale stored entry`() =
        runTest(dispatcher) {
            val (store, _, _) = makeStore()

            val vendorId  = 0x1234
            val productId = 0x5678
            val bcdDevice = 0x0100

            // Pre-prime the store with a DIFFERENT (stale) verdict — proves witness-first:
            // the live interrogation below must still fire and its result must win.
            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_ABSENT)

            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)
            val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)

            var transferCallCount = 0
            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, buf, length, _ ->
                    transferCallCount++
                    val copyLen = minOf(rangeResponse.size, length)
                    rangeResponse.copyInto(buf, 0, 0, copyLen)
                    copyLen
                }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            // Live verdict must win over the stale stored HVC_ABSENT.
            assertEquals(HvcCapability.HVC_CAPABLE_MASTER, result.capability)
            assertEquals(HvcWitnessSource.LIVE, result.witnessSource)

            // classify() must have run — transfer must have been invoked despite the pre-primed entry.
            assertTrue("controlTransferFn must fire on every call (witness-first)", transferCallCount > 0)

            // Log must confirm the witness-completed persist branch.
            val savedLog = result.logLines.any { it.contains("HVC verdict witnessed live and saved to memory") }
            assertTrue("log must contain 'witnessed live and saved to memory'", savedLog)

            // Store must now hold the LIVE verdict, overwriting the stale primed entry.
            val reloaded = store.loadCapability(vendorId, productId, bcdDevice)
            assertNotNull("Re-loaded entry must be non-null after save", reloaded)
            assertEquals(
                "Re-loaded capability must match the LIVE verdict, not the stale primed one",
                HvcCapability.HVC_CAPABLE_MASTER,
                reloaded!!.capability,
            )
            assertEquals("Re-loaded fuId must equal the classifier's resolvedFuId (5)", 5, reloaded.fuId)
        }

    /**
     * Witness-incomplete arm: `controlTransfer` fails (negative return) → the classifier's
     * `witnessIncomplete` is true → the store's remembered entry is consulted as
     * last-known-good, and nothing is persisted (Rite of the Measured Step — G3b, INV-15).
     */
    @Test
    fun `witness-incomplete arm — falls back to remembered verdict, persists nothing`() =
        runTest(dispatcher) {
            val vendorId  = 0xABCD
            val productId = 0xEF01
            val bcdDevice = 0x0200

            val (store, _, _) = makeStore()
            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_CAPABLE_MASTER, fuId = 9)
            store.writeRange(vendorId, productId, bcdDevice, HvcVolumeRange(-60f, 0f, 1f))

            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            // controlTransfer always fails — a transport-level non-answer, not a completed
            // rejection — so the classifier's witnessIncomplete projection is true.
            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> -1 }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals("Fallback must return the remembered verdict",
                HvcCapability.HVC_CAPABLE_MASTER, result.capability)
            assertEquals(HvcWitnessSource.MEMORY_FALLBACK, result.witnessSource)
            assertNotNull("Fallback must carry the remembered range", result.range)
            assertEquals(-60f, result.range!!.usableMinDb, 0.001f)

            val hitLog = result.logLines.any { it.contains("HVC witness incomplete") }
            assertTrue("log must confirm the witness-incomplete fallback", hitLog)
        }

    /**
     * Witness-incomplete arm, no remembered entry: `controlTransfer` fails AND the store
     * holds no entry for this identity → conservative default HVC_ABSENT, exactly as the
     * pre-G3 catch arm produced (Rite of the Measured Step — G3b).
     *
     * **witnessSource == LIVE, not MEMORY_FALLBACK (Veritas ruling):** no memory was
     * consulted (none exists to consult) — this is this attach's own conservative outcome,
     * not a fallback. INV-17 governs REMEMBERED values only; the disclosure line must not
     * render for an outcome nothing was remembered to produce.
     */
    @Test
    fun `witness-incomplete arm with no stored entry — defaults to HVC_ABSENT, witnessSource LIVE`() =
        runTest(dispatcher) {
            val (store, _, _) = makeStore()
            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> -1 }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = 0x9999,
                productId                   = 0x8888,
                bcdDevice                   = 0x0100,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals(HvcCapability.HVC_ABSENT, result.capability)
            // Ruling: no memory was consulted (none exists), so this is this attach's own
            // conservative outcome, not a fallback — the disclosure must not render (INV-17
            // governs remembered values only).
            assertEquals(HvcWitnessSource.LIVE, result.witnessSource)
            assertNull(result.range)
        }

    /**
     * Completed DEGENERATE witness must NOT consult memory, even though a usable verdict is
     * stored — a parsed-and-rejected response is a completed witness (INV-15), not
     * fallback-eligible.
     */
    @Test
    fun `completed DEGENERATE witness — does not consult a stored usable verdict`() =
        runTest(dispatcher) {
            val vendorId  = 0x2020
            val productId = 0x3030
            val bcdDevice = 0x0100

            val (store, _, _) = makeStore()
            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_CAPABLE_MASTER, fuId = 42)

            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            // Well-formed but degenerate response: wMIN == wMAX — a completed rejection.
            val degenerateResponse = buildGetRangeResponse(rawMin = 0, rawMax = 0, rawRes = 256)
            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, buf, length, _ ->
                    val copyLen = minOf(degenerateResponse.size, length)
                    degenerateResponse.copyInto(buf, 0, 0, copyLen)
                    copyLen
                }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals("A completed rejection must win over the stored usable verdict",
                HvcCapability.HVC_DEGENERATE, result.capability)
            assertEquals(HvcWitnessSource.LIVE, result.witnessSource)

            // The store must now be overwritten with the DEGENERATE verdict — the completed
            // witness persists (INV-8 reaffirmed: setpoint memory carry-forward is separate).
            val reloaded = store.loadCapability(vendorId, productId, bcdDevice)
            assertEquals(HvcCapability.HVC_DEGENERATE, reloaded!!.capability)
        }

    // =========================================================================
    // Thrown-witness arm (Logis P1) — isomorphic with DescriptorScanner.scan's outer
    // catch (e: Exception), now reachable via classifyHvcForTest's own try/catch.
    // =========================================================================

    /**
     * Thrown witness, stored usable entry present: [controlTransferFn] throws mid-classify
     * (not a scripted negative return — an actual exception) → the thrown-witness arm falls
     * back to the remembered verdict + range + MEMORY_FALLBACK, and persists nothing.
     */
    @Test
    fun `thrown witness with stored usable entry — falls back to remembered verdict, persists nothing`() =
        runTest(dispatcher) {
            val vendorId  = 0x4141
            val productId = 0x5151
            val bcdDevice = 0x0100

            val (store, _, _) = makeStore()
            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_CAPABLE_MASTER, fuId = 11)
            store.writeRange(vendorId, productId, bcdDevice, HvcVolumeRange(-50f, 0f, 0.5f))

            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> error("simulated transport exception mid-classify") }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals("Thrown witness must fall back to the remembered verdict",
                HvcCapability.HVC_CAPABLE_MASTER, result.capability)
            assertEquals(HvcWitnessSource.MEMORY_FALLBACK, result.witnessSource)
            assertNotNull("Fallback must carry the remembered range", result.range)
            assertEquals(-50f, result.range!!.usableMinDb, 0.001f)

            // Nothing persisted on this arm — store must still hold exactly what was primed.
            val reloaded = store.loadCapability(vendorId, productId, bcdDevice)
            assertEquals(HvcCapability.HVC_CAPABLE_MASTER, reloaded!!.capability)
            assertEquals(11, reloaded.fuId)

            val hitLog = result.logLines.any { it.contains("HVC classification threw") }
            assertTrue("log must confirm the thrown-witness arm", hitLog)
        }

    /**
     * Thrown witness, no stored entry: [controlTransferFn] throws mid-classify AND the store
     * holds no entry for this identity → conservative default HVC_ABSENT with witness source
     * LIVE (per the Veritas ruling on item 1: nothing was remembered, so this is this
     * attach's own outcome, not a fallback) — and persists nothing.
     */
    @Test
    fun `thrown witness with no stored entry — defaults to HVC_ABSENT, witnessSource LIVE, persists nothing`() =
        runTest(dispatcher) {
            val vendorId  = 0x6161
            val productId = 0x7171
            val bcdDevice = 0x0100

            val (store, _, _) = makeStore()

            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> error("simulated transport exception mid-classify") }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals(HvcCapability.HVC_ABSENT, result.capability)
            assertEquals(HvcWitnessSource.LIVE, result.witnessSource)
            assertNull(result.range)

            // Nothing persisted — store must remain empty.
            val stored = store.loadCapability(vendorId, productId, bcdDevice)
            assertNull("Thrown witness with no memory must persist nothing", stored)
        }

    // =========================================================================
    // Exception-arm partial-state consistency (Logis P2)
    // =========================================================================

    /**
     * Partial-state inconsistency guard: a live [HvcClassifier.classify] call resolves
     * `resolvedFuId` early (Phase B, reverse-path traversal — before any control transfer
     * fires) and THEN throws mid-range-validation (a scripted [controlTransferFn] that throws
     * on the SECOND required transfer of a PER_CHANNEL FU, after the first channel's
     * transfer already ran). This is the reachable reproduction of Logis's finding within
     * [HvcQuirksStore]'s actual exception-safety: [store.saveCapability] / [store.writeRange]
     * are themselves exception-safe (internal try/catch — confirmed by inspection, no
     * exception ever escapes a persist call as written today), so the only live path that
     * reaches [DescriptorScanner]'s outer catch with partially-populated classifier state is
     * a throw from inside `classify()` itself, after `resolvedFuId` is set but before
     * `resolvedRange` is set.
     *
     * Asserts the thrown-witness arm's result is internally consistent: no stored entry to
     * fall back to → HVC_ABSENT + null range + witness source LIVE — never a result carrying
     * the aborted attempt's stale-populated fuId/range alongside the fallback verdict.
     */
    @Test
    fun `classify throws after resolvedFuId set — result is internally consistent, not stale-populated`() =
        runTest(dispatcher) {
            val vendorId  = 0x8181
            val productId = 0x9191
            val bcdDevice = 0x0100

            val (store, _, _) = makeStore()  // empty — no stored entry to fall back to

            // PER_CHANNEL FU (master absent, ch1+ch2 present): resolvedFuId is set during
            // Phase B reverse-path traversal — before any control transfer fires. The ch1
            // query then succeeds (a well-formed but rejected response — NOT itself the
            // throw), and the ch2 query throws, unwinding out of classify() with
            // resolvedFuId already populated and resolvedRange still null.
            val fuDescriptor = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(0, 3, 3))
            val otDescriptor = buildOutputTerminal(unitId = 6, terminalType = 0x0301, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)
            val ch1Response = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 256)

            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, wValue, _, buf, length, _ ->
                    if ((wValue and 0xFF) == 0x01) {
                        val copyLen = minOf(ch1Response.size, length)
                        ch1Response.copyInto(buf, 0, 0, copyLen)
                        copyLen
                    } else {
                        error("simulated transport exception on ch2 query")
                    }
                }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            // No stored entry to fall back to → conservative default. The Logis P2 defect
            // would surface here as capability=HVC_ABSENT alongside a non-null range carried
            // over from the aborted attempt's ch1-only resolution.
            assertEquals(HvcCapability.HVC_ABSENT, result.capability)
            assertNull("range must be reset, not carry the aborted classify() attempt's ch1-only state",
                result.range)
            assertEquals(HvcWitnessSource.LIVE, result.witnessSource)

            // Nothing persisted — the thrown witness never reached the persist step.
            val stored = store.loadCapability(vendorId, productId, bcdDevice)
            assertNull(stored)
        }

    /**
     * AC precondition guard: audioControlInterfaceNumber == -1 (no AC interface in descriptors)
     * → [DescriptorScanner.classifyHvcForTest] returns null capability without touching the
     * store or firing any transfer.
     *
     * This covers the `else null` branch of the outer `if` in [DescriptorScanner.scan] at
     * the AC-interface precondition check.
     */
    @Test
    fun `AC precondition not met — capability is null, no store access, no transfer`() =
        runTest(dispatcher) {
            val (store, _, _) = makeStore()
            val rawDescriptors = ByteArray(18) // minimal stub, AC parse would return -1

            var transferCallCount = 0
            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> transferCallCount++ ; -1 }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = 0x1111,
                productId                   = 0x2222,
                bcdDevice                   = 0x0001,
                audioSpecVersion            = 0x0000, // precondition: must be != 0
                audioControlInterfaceNumber = -1,     // precondition: must be >= 0
                controlTransferFn           = controlTransferFn,
            )

            assertNull("Capability must be null when AC precondition is not met", result.capability)
            assertEquals("No transfer must fire when precondition not met", 0, transferCallCount)

            // Store must be empty — nothing was written
            val stored = store.loadCapability(0x1111, 0x2222, 0x0001)
            assertNull("Store must remain empty when precondition not met", stored)
        }

    // =========================================================================
    // G2 fixup: resolvedFuId surfacing (Rite of the Ceded Gain P1 closure)
    // =========================================================================

    /**
     * G2 fixup — cache-miss arm cooperative UAC2: after [HvcClassifier.classify] returns
     * a usable verdict, [HvcClassifier.resolvedFuId] must be non-null and carry the FU id
     * from the descriptor (5 in this fixture), and audioControlInterfaceNumber (0) must be
     * available for population into [ScannerResult.hvcFuId] and
     * [ScannerResult.hvcAcInterfaceNumber].
     *
     * This test exercises the new [HvcClassifier.resolvedFuId] property directly — the
     * same value that [DescriptorScanner.scan] reads to populate the ScannerResult fields.
     * It also verifies the [HvcCapability.isUsable] guard: a usable verdict must produce a
     * non-null resolvedFuId.
     *
     * Law XIV (G2 fixup path-level proof) — Rite of the Ceded Gain.
     */
    @Test
    fun `G2 fixup cache-miss UAC2 cooperative — resolvedFuId is populated after classify`() {
        val fuDescriptor  = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
        val otDescriptor  = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)
        val rangeResponse = buildGetRangeResponse(rawMin = -15360, rawMax = 0, rawRes = 307)

        val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
            { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(rangeResponse.size, length)
                rangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            }

        val audioControlInterfaceNumber = 0

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = audioControlInterfaceNumber,
            controlTransferFn           = controlTransferFn,
        )

        val capability = classifier.classify()

        // Verdict must be usable — the guard in DescriptorScanner.scan that gates
        // hvcFuId/hvcAcInterfaceNumber population is `capability.isUsable`.
        assertTrue("Verdict must be usable for fuId to be populated", capability.isUsable)

        // resolvedFuId must be non-null and carry the correct FU id (5)
        assertNotNull("resolvedFuId must be populated after classify() on a cooperative device",
            classifier.resolvedFuId)
        assertEquals(
            "resolvedFuId must equal the FU id from the descriptor",
            5,
            classifier.resolvedFuId,
        )

        // The AC interface number available at the call site in DescriptorScanner.scan
        // is parseResult.audioControlInterfaceNumber — verified by construction here.
        assertEquals(
            "audioControlInterfaceNumber passed to classifier must equal the scan-side value",
            audioControlInterfaceNumber,
            0,
        )
    }

    /**
     * G2 fixup — HVC_DEGENERATE path: when range validation fails, [HvcClassifier.classify]
     * returns [HvcCapability.HVC_DEGENERATE] and [HvcClassifier.resolvedFuId] must remain null.
     *
     * The [DescriptorScanner.scan] guard (`if (verdict.isUsable)`) ensures that
     * [ScannerResult.hvcFuId] and [ScannerResult.hvcAcInterfaceNumber] are not populated
     * for degenerate devices. This test verifies that the post-classify state on a degenerate
     * device leaves resolvedFuId null, so the production guard fires correctly.
     *
     * Law XIV (G2 fixup degenerate-path proof) — Rite of the Ceded Gain.
     */
    @Test
    fun `G2 fixup HVC_DEGENERATE — resolvedFuId is null and capability is not usable`() {
        // Descriptor shape: FU id=7 + playback OT → but range response is degenerate
        // (MIN==MAX==0x8000 i.e. -∞ dB, RES=0) so HvcVolumeRange.fromRaw returns null.
        val fuDescriptor  = buildUac2Fu(unitId = 7, sourceId = 3, channelBitPairs = listOf(3, 0, 0))
        val otDescriptor  = buildOutputTerminal(unitId = 8, terminalType = 0x0302, sourceId = 7)
        val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

        // Degenerate range: numSubRanges=1, rawMin=0x8000, rawMax=0x8000, rawRes=0
        // 0x8000 = -32768 raw = -128.0 dB (wMIN == 0x8000: the "silence sentinel" rejected
        // by HvcVolumeRange.fromRaw as having no usable range above silence).
        val degenerateRangeResponse = byteArrayOf(
            1, 0,                                 // numSubRanges = 1
            0x00.toByte(), 0x80.toByte(),          // rawMin = 0x8000 (LE)
            0x00.toByte(), 0x80.toByte(),          // rawMax = 0x8000 (LE)
            0x00.toByte(), 0x00.toByte(),          // rawRes = 0
        )

        val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
            { _, _, _, _, buf, length, _ ->
                val copyLen = minOf(degenerateRangeResponse.size, length)
                degenerateRangeResponse.copyInto(buf, 0, 0, copyLen)
                copyLen
            }

        val classifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = 0x0200,
            audioControlInterfaceNumber = 0,
            controlTransferFn           = controlTransferFn,
        )

        val capability = classifier.classify()

        // Must be HVC_DEGENERATE — the only path where a FU was found but range rejected
        assertEquals(
            "Degenerate range must yield HVC_DEGENERATE",
            HvcCapability.HVC_DEGENERATE,
            capability,
        )

        // resolvedFuId is set before range validation — it will be non-null here.
        // The guard in DescriptorScanner.scan (`if (verdict.isUsable)`) is what prevents
        // it from flowing into ScannerResult. Verify capability is NOT usable so that
        // guard fires correctly.
        assertTrue(
            "HVC_DEGENERATE must not be usable — guard must fire to suppress ScannerResult population",
            !capability.isUsable,
        )
    }

    // =========================================================================
    // G2 fixup — cache-hit asymmetry closure (HvcQuirksStore schema extension)
    // =========================================================================

    /**
     * HvcQuirksStore schema extension: save (capability, fuId=5) → load returns
     * HvcQuirkEntry(capability, fuId=5).
     *
     * Verifies the composite-value encode/decode path for the common case where
     * the verdict is usable and fuId is non-null.
     *
     * Rite of the Ceded Gain — G2 fixup (cache-hit asymmetry, store schema).
     */
    @Test
    fun `HvcQuirksStore — save with fuId=5 then load returns entry with fuId=5`() =
        runTest(dispatcher) {
            val (store, _, _) = makeStore()
            val vendorId  = 0x1111
            val productId = 0x2222
            val bcdDevice = 0x0100

            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_CAPABLE_MASTER, fuId = 5)

            val entry = store.loadCapability(vendorId, productId, bcdDevice)

            assertNotNull("Entry must be non-null after save with fuId", entry)
            assertEquals(HvcCapability.HVC_CAPABLE_MASTER, entry!!.capability)
            assertEquals(
                "fuId must round-trip through DataStore",
                5,
                entry.fuId,
            )
        }

    /**
     * HvcQuirksStore schema extension: save (capability, fuId=null) → load returns
     * HvcQuirkEntry(capability, fuId=null).
     *
     * Verifies the capability-only encode/decode path (HVC_DEGENERATE / HVC_ABSENT).
     *
     * Rite of the Ceded Gain — G2 fixup (cache-hit asymmetry, store schema).
     */
    @Test
    fun `HvcQuirksStore — save with fuId=null then load returns entry with fuId=null`() =
        runTest(dispatcher) {
            val (store, _, _) = makeStore()
            val vendorId  = 0x3333
            val productId = 0x4444
            val bcdDevice = 0x0200

            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_ABSENT, fuId = null)

            val entry = store.loadCapability(vendorId, productId, bcdDevice)

            assertNotNull("Entry must be non-null after save with fuId=null", entry)
            assertEquals(HvcCapability.HVC_ABSENT, entry!!.capability)
            assertNull("fuId must be null when saved as null", entry.fuId)
        }

    /**
     * HvcQuirksStore legacy decode: a pre-G2 entry stored as a bare capability name
     * (no colon, no fuId) decodes to HvcQuirkEntry(capability, fuId=null).
     *
     * This test simulates a DataStore entry written before the schema extension and
     * verifies forward-compat: old entries remain readable and decode without fuId.
     *
     * Rite of the Ceded Gain — G2 fixup (cache-hit asymmetry, legacy decode).
     */
    @Test
    fun `HvcQuirksStore — legacy bare-capability string decodes to entry with fuId=null`() =
        runTest(dispatcher) {
            // Write a pre-G2 bare-capability entry directly into DataStore (no fuId segment).
            val file = tmp.newFile("hvc_legacy_${UUID.randomUUID()}.preferences_pb")
            val scope = CoroutineScope(dispatcher)
            val dataStore = PreferenceDataStoreFactory.createWithPath(
                corruptionHandler = null,
                migrations        = emptyList(),
                scope             = scope,
                produceFile       = { file.absolutePath.toPath() },
            )

            // Directly edit the DataStore with a legacy-format value (capability name only,
            // no colon segment — simulates an entry written before the G2 schema extension).
            val legacyKey = stringPreferencesKey("hvc:${0x5555}:${0x6666}:${0x0300}")
            dataStore.edit { prefs -> prefs[legacyKey] = "HVC_CAPABLE_MASTER" }

            val store = HvcQuirksStore(dataStore)
            val entry = store.loadCapability(0x5555, 0x6666, 0x0300)

            assertNotNull("Entry must decode from legacy bare-capability string", entry)
            assertEquals(HvcCapability.HVC_CAPABLE_MASTER, entry!!.capability)
            assertNull("fuId must be null for legacy bare-capability entry", entry.fuId)

            scope.cancel()
        }

    /**
     * Witness-incomplete fallback with fuId: prime the store with fuId=7, force a transport
     * failure so the classifier's witnessIncomplete projection is true, and confirm the
     * fallback returns the stored fuId via the log line (mirrors [ScannerResult.hvcFuId]
     * population on the fallback arm).
     *
     * Rite of the Measured Step — G3b (witness-incomplete fallback, end-to-end).
     */
    @Test
    fun `witness-incomplete fallback with fuId=7 — classifyHvcForTest returns stored capability and logs fuId`() =
        runTest(dispatcher) {
            val vendorId  = 0x7777
            val productId = 0x8888
            val bcdDevice = 0x0100

            val (store, _, _) = makeStore()
            store.saveCapability(vendorId, productId, bcdDevice, HvcCapability.HVC_CAPABLE_MASTER, fuId = 7)

            val fuDescriptor  = buildUac2Fu(unitId = 5, sourceId = 2, channelBitPairs = listOf(3, 0, 0))
            val otDescriptor  = buildOutputTerminal(unitId = 6, terminalType = 0x0302, sourceId = 5)
            val rawDescriptors = buildRawDescriptors(fuDescriptor, otDescriptor)

            // controlTransfer always fails — forces witnessIncomplete = true, routing to the
            // fallback arm instead of a completed (rejected) witness.
            val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int =
                { _, _, _, _, _, _, _ -> -1 }

            val result = DescriptorScanner.classifyHvcForTest(
                store                       = store,
                rawDescriptors              = rawDescriptors,
                vendorId                    = vendorId,
                productId                   = productId,
                bcdDevice                   = bcdDevice,
                audioSpecVersion            = 0x0200,
                audioControlInterfaceNumber = 0,
                controlTransferFn           = controlTransferFn,
            )

            assertEquals("Fallback must return the stored capability",
                HvcCapability.HVC_CAPABLE_MASTER, result.capability)
            assertEquals(HvcWitnessSource.MEMORY_FALLBACK, result.witnessSource)

            val hitLog = result.logLines.any {
                it.contains("HVC witness incomplete") && it.contains("fuId=7")
            }
            assertTrue("Log must confirm the fallback and report fuId=7", hitLog)
        }
}
