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

package com.voxmachinaaudio.player.audio

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.hvc.ControlPresence
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitParser
import com.voxmachinaaudio.player.audio.hvc.FeatureUnitWitness
import com.voxmachinaaudio.player.audio.hvc.HvcCapability
import com.voxmachinaaudio.player.audio.hvc.HvcClassifier
import com.voxmachinaaudio.player.audio.hvc.HvcQuirksStore
import com.voxmachinaaudio.player.engine.usb.AcFunnel
import kotlinx.coroutines.runBlocking

/**
 * Scans a USB audio device and produces one [DescriptorProfile] per valid
 * alternate setting.
 *
 * Three phases, executed in sequence:
 * 1. Raw descriptor byte parsing — class-specific audio fields
 * 2. Endpoint enumeration via Android UsbInterface/UsbEndpoint API
 * 3. UAC2 sample-rate discovery via control transfers, then assembly
 *
 * The scanner contains zero policy logic. It populates what the device
 * advertises and nothing more.
 *
 * Log lines are scoped per-scan via ThreadLocal — no global mutable state.
 * Concurrent scan() calls produce independent results. Closes Wound 4.
 */
object DescriptorScanner {

    private const val TAG = "DescriptorScanner"

    // ThreadLocal log accumulator — each scan() call gets its own list.
    // Replaces the process-global _scanLog. Closes Wound 4.
    private val currentLogLines = ThreadLocal<MutableList<String>>()

    private fun log(msg: String) {
        Log.i(TAG, msg)
        currentLogLines.get()?.add(msg)
    }

    private fun logW(msg: String) {
        Log.w(TAG, msg)
        currentLogLines.get()?.add("WARN: $msg")
    }

    private fun logE(msg: String) {
        Log.e(TAG, msg)
        currentLogLines.get()?.add("ERROR: $msg")
    }

    /**
     * Runs [block] through [runOnAc]
     * with the scan's [currentLogLines] sink bridged across the thread hop, so any [log] /
     * [logE] call made inside the funneled bracket reaches the exported dossier.
     *
     * The funnel may execute [block] on the shared `vox-ac-control` actor thread (production)
     * or inline on the calling scan thread ([com.voxmachinaaudio.player.engine.usb.AcFunnel.PASSTHROUGH],
     * JVM tests). Because [currentLogLines] is a per-thread binding set only on the scan thread
     * ([scan] at its entry), a block running on the actor thread would otherwise find it null
     * and silently drop every line. This helper captures the scan-thread sink by reference
     * BEFORE the hop, re-binds it on whichever thread runs the block, and restores that
     * thread's prior binding on exit — `null` → remove on the actor thread; the same sink →
     * restore under PASSTHROUGH (so the scan thread is never left wiped mid-scan).
     *
     * [onUnavailable] runs on the CALLING (scan) thread per the [AcFunnel] contract, where the
     * sink is already bound — it needs no bridging.
     */
    private fun <T> runFunneledWithLogBridge(
        runOnAc: com.voxmachinaaudio.player.engine.usb.AcFunnel,
        timeoutMs: Long,
        onUnavailable: () -> T,
        block: () -> T,
    ): T {
        val scanLogSink = currentLogLines.get()
        return runOnAc.run(timeoutMs, onUnavailable) {
            val priorSink = currentLogLines.get()
            currentLogLines.set(scanLogSink)
            try {
                block()
            } finally {
                if (priorSink != null) currentLogLines.set(priorSink) else currentLogLines.remove()
            }
        }
    }

    /**
     * @VisibleForTesting seam over [runFunneledWithLogBridge].
     * Binds a fresh sink as this thread's [currentLogLines] the way [scan]
     * does, emits a [log] line BEFORE the bridge, one INSIDE it (via the real [log] helper,
     * on whatever thread [runOnAc] runs the block), and one AFTER, then returns the captured
     * sink. A cross-thread [runOnAc] proves the inside-line survives the hop;
     * PASSTHROUGH proves the after-line still lands (the restore never wipes the scan sink).
     */
    @VisibleForTesting
    internal fun logBridgeSequenceForTest(
        runOnAc: com.voxmachinaaudio.player.engine.usb.AcFunnel,
    ): List<String> {
        val sink = mutableListOf<String>()
        currentLogLines.set(sink)
        try {
            log("logBridgeSequenceForTest: before-bridge")
            runFunneledWithLogBridge(runOnAc, timeoutMs = 5000L, onUnavailable = { }) {
                log("logBridgeSequenceForTest: inside-bridge")
            }
            log("logBridgeSequenceForTest: after-bridge")
            return sink.toList()
        } finally {
            currentLogLines.remove()
        }
    }

    private const val USB_DT_CONFIGURATION = 0x02
    private const val USB_DT_INTERFACE  = 0x04
    private const val USB_DT_ENDPOINT   = 0x05   // Standard endpoint descriptor (UAC1 bSynchAddress)
    private const val USB_DT_INTERFACE_ASSOCIATION = 0x0B  // Interface Association Descriptor (USB ECN)
    private const val USB_DT_CS_INTERFACE = 0x24
    private const val USB_DT_CS_ENDPOINT  = 0x25 // Class-specific endpoint descriptor (§4.6.1.2)

    // Class-specific AS isochronous endpoint descriptor (§4.6.1.2)
    private const val CS_AS_EP_GENERAL = 0x01    // bDescriptorSubtype EP_GENERAL
    private const val UAC_EP_CS_ATTR_SAMPLE_RATE = 0x01  // bmAttributes bit D0 (USB Audio 1.0 §4.6.1.2 Table 4-21, p.62)
    private const val UAC_EP_CS_ATTR_PITCH = 0x02        // bmAttributes bit D1, Pitch Control (USB Audio 1.0 §4.6.1.2 Table 4-21, p.62)

    private const val USB_CLASS_AUDIO = 0x01
    private const val USB_SUBCLASS_AUDIO_CONTROL = 0x01
    private const val USB_SUBCLASS_AUDIO_STREAMING = 0x02

    // Audio Control subtypes
    private const val CS_AC_HEADER = 0x01
    private const val CS_AC_INPUT_TERMINAL = 0x02
    private const val CS_AC_OUTPUT_TERMINAL = 0x03
    // Unit subtypes 4, 5 and 6 are the same under UAC1 (§4.3.2.3 - §4.3.2.5) and UAC2
    // (§4.7.2.6 - §4.7.2.8). Subtypes 7, 8, 9 and 0x0D are version-specific and are read only to
    // follow the signal path from an Input Terminal to an Output Terminal:
    //   0x07: UAC1 Processing Unit | UAC2 Effect Unit
    //   0x08: UAC1 Extension Unit  | UAC2 Processing Unit
    //   0x09: UAC2 Extension Unit
    //   0x0D: UAC2 Sample Rate Converter Unit
    private const val CS_AC_MIXER_UNIT = 0x04
    private const val CS_AC_SELECTOR_UNIT = 0x05
    private const val CS_AC_UNIT_SUBTYPE_7 = 0x07
    private const val CS_AC_UNIT_SUBTYPE_8 = 0x08
    private const val CS_AC_UNIT_SUBTYPE_9 = 0x09
    private const val CS_AC_UNIT_SUBTYPE_0D = 0x0D
    // CS_AC_FEATURE_UNIT (0x06): same subtype value under UAC1 §4.3.2.5 and UAC2 §4.7.2.8.
    // Parsed in parseAudioControlDescriptor for HVC capability classification.
    private const val CS_AC_FEATURE_UNIT = 0x06
    private const val CS_AC_CLOCK_SOURCE = 0x0A
    private const val CS_AC_CLOCK_SELECTOR = 0x0B
    private const val CS_AC_CLOCK_MULTIPLIER = 0x0C

    // Audio Streaming subtypes
    private const val CS_AS_GENERAL = 0x01
    private const val CS_AS_FORMAT_TYPE = 0x02

    private const val UAC2_SPEC_VERSION = 0x0200

    // Endpoint usage type (bits 5:4 of attributes)
    private const val USB_ISO_USAGE_FEEDBACK = 0x01
    private const val USB_ISO_USAGE_IMPLICIT_FEEDBACK = 0x02

    // UAC2 clock control request constants
    private const val USB_REQUEST_TYPE_CLASS_INTERFACE_IN = 0xA1
    // UAC2 GET_RANGE bRequest = 0x02 (CUR=0x01, RANGE=0x02).
    // Direction is encoded in bmRequestType (0xA1 = device->host), NOT in bRequest.
    // UAC1 used 0x81/0x82 but UAC2 changed this. See UAC2 spec 5.2.1.
    private const val UAC2_CS_RANGE = 0x02
    private const val UAC2_CS_SAM_FREQ_CONTROL = 0x01

    /**
     * Scans [device] using [connection] and returns a [ScannerResult]
     * containing profiles and scan log lines.
     *
     * Log lines are scoped to this scan — no global state modified.
     * Concurrent calls produce independent results.
     *
     * @param context Android [Context] used to access the HVC quirks DataStore.
     *   Should be the application context (not an Activity context).
     */
    fun scan(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        context: Context,
        /**
         * funnel every AC-interface claim this scan
         * issues (rate-range GET_RANGE, HVC classification) through
         * [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager.runOnAc].
         * Defaults to [AcFunnel.PASSTHROUGH] (direct execution, no serialization) so
         * JVM tests that call [scan] without a live [UsbConnectionManager] keep
         * compiling; production ALWAYS passes the real funnel
         * ([UsbConnectionManager.executeOpenConnectionAndScan]).
         */
        runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
    ): ScannerResult {
        val logLines = mutableListOf<String>()
        currentLogLines.set(logLines)
        try {
            // Resolve device quirk profile before any descriptor work
            val vendorId = device.vendorId
            val productId = device.productId
            val quirkProfile = DeviceQuirkRegistry.profileFor(vendorId, productId)
            val quirksFromRegistry = DeviceQuirkRegistry.isKnown(vendorId, productId)

            log("Device identity: vendorId=0x${vendorId.toString(16)} " +
                "productId=0x${productId.toString(16)} " +
                "quirksFromRegistry=$quirksFromRegistry " +
                "profile=${quirkProfile.displayName}")

            if (!quirksFromRegistry) {
                logW("Unknown device — applying conservative default profile. " +
                    "setCurBehavior=${quirkProfile.setCurBehavior} " +
                    "postSetCurDelayMs=${quirkProfile.postSetCurDelayMs}")
            }

            val rawDescriptors = connection.rawDescriptors
                ?: return ScannerResult(
                    profiles = emptyList(),
                    logLines = logLines.toList(),
                    quirkProfile = quirkProfile,
                    quirksFromRegistry = quirksFromRegistry,
                )

            // Parse bcdUSB from device descriptor (bytes 2-3 LE) for speed-class inference.
            val bcdUsb = if (rawDescriptors.size >= 4) {
                (rawDescriptors[2].toInt() and 0xFF) or
                    ((rawDescriptors[3].toInt() and 0xFF) shl 8)
            } else 0x0200  // Defensive fallback — assume USB 2.0
            log("bcdUSB=0x${bcdUsb.toString(16)}")

            // Phase 1: parse raw descriptor bytes
            val parseResult = parseRawDescriptors(rawDescriptors)

            // Phase 2: enumerate endpoints from Android API
            val endpointMap = enumerateEndpoints(device)

            // Phase 3: UAC2 sample-rate discovery + assembly.
            // scannerAccum is a mutable accumulator for bSynchAddress override counters;
            // the final ScannerResult below copies its counter values after assembly.
            val scannerAccum = ScannerResult(profiles = emptyList(), logLines = emptyList())
            val (profiles, clockRangeSucceeded) = assemble(
                parseResult, endpointMap, device, connection,
                quirkProfile, vendorId, productId, bcdUsb,
                scannerAccum, runOnAc,
            )

            // HVC capability classification.
            // Invoked after Phase 1-3 completes; runs on the calling (non-audio) thread.
            // HvcClassifier issues GET RANGE / GET_MIN/MAX/RES control transfers as one-shot
            // range validation at attach time, not on any audio path. Logged per charter.E4.
            // rawDescriptors is guaranteed non-null here (early return above handles null).
            //
            // Witness-first / remember-as-fallback flow (supersedes the earlier
            // load-first / classify-if-miss flow):
            //  1. Read bcdDevice from device descriptor bytes 12-13 (LE).
            //  2. Classify on EVERY attach — HvcQuirksStore memory is never consulted first.
            //     Symmetric with querySampleRateRange/querySampleRateRangeInternal (this file,
            //     ~1421-1583), the Engine's only other "live-probe every attach, fall back only
            //     on transfer failure" mechanism.
            //  3. Witness completed (classifier.witnessIncomplete == false, any verdict
            //     including ABSENT/DEGENERATE): use it directly, persist via saveCapability
            //     (+ writeRange when usable and range non-null). Memory is never consulted.
            //  4. Witness incomplete (classifier.witnessIncomplete == true, or the outer catch
            //     below fires): consult HvcQuirksStore.loadCapability + loadRange as
            //     last-known-good. No stored entry → HVC_ABSENT, exactly as the original catch
            //     arm. Nothing is persisted on this arm.
            // DataStore calls are suspend; runBlocking is used here to match the existing
            // scan-time convention (querySampleRateRange also blocks on the calling thread).

            // bcdDevice is at bytes 12-13 of the 18-byte USB device descriptor (LE).
            // Defensive: fall back to 0 if raw descriptor is too short.
            val bcdDevice: Int = if (rawDescriptors.size >= 14) {
                (rawDescriptors[12].toInt() and 0xFF) or
                    ((rawDescriptors[13].toInt() and 0xFF) shl 8)
            } else {
                0
            }
            log("scan: bcdDevice=0x${bcdDevice.toString(16)}")

            // hvcFuId / hvcAcInterfaceNumber / hvcVolumeRange: populated on EITHER arm below —
            // witness-completed (from the classifier's own post-classify state) or
            // witness-incomplete (from HvcQuirksStore memory, last-known-good). See
            // ScannerResult's field KDoc for the full per-arm population contract.
            // hvcWitnessSource discloses which arm produced this attach's values;
            // defaults to LIVE, set to MEMORY_FALLBACK only on the fallback arm below.
            var hvcFuId: Int? = null
            var hvcAcInterfaceNumber: Int? = null
            var hvcVolumeRange: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange? = null
            var hvcWitnessSource: HvcWitnessSource = HvcWitnessSource.LIVE

            val hvcCapability: HvcCapability? = if (
                parseResult.audioControlInterfaceNumber >= 0 &&
                parseResult.audioSpecVersion != 0
            ) {
                try {
                    val quirksStore = HvcQuirksStore(context)

                    // Witness on every attach — no load-first short-circuit. The classifier is
                    // held as a local so resolvedFuId / resolvedRange / witnessIncomplete can be
                    // read after classify() returns.
                    //
                    // HvcClassifier
                    // invokes logFn from INSIDE its runOnAc funnel — i.e. on the vox-ac-control
                    // thread, where currentLogLines.get() is null (the ThreadLocal is bound only
                    // on the scan thread, at scan()'s entry). Capture the sink list by
                    // reference here so the closure writes to the scan's log regardless of which
                    // thread invokes it — otherwise every HVC range-validation line silently
                    // dropped from the exported dossier.
                    val hvcLogSink = currentLogLines.get()
                    val classifier = HvcClassifier.from(
                        device                      = device,
                        connection                  = connection,
                        rawDescriptors              = rawDescriptors,
                        audioSpecVersion            = parseResult.audioSpecVersion,
                        audioControlInterfaceNumber = parseResult.audioControlInterfaceNumber,
                        logFn                       = { line -> hvcLogSink?.add(line) },
                        runOnAc                     = runOnAc,
                    )
                    val verdict = classifier.classify()

                    if (!classifier.witnessIncomplete) {
                        // Witness-completed arm: this verdict is authoritative for the
                        // attach, including ABSENT/DEGENERATE. Never consult memory.
                        if (verdict.isUsable) {
                            hvcFuId = classifier.resolvedFuId
                            hvcAcInterfaceNumber = parseResult.audioControlInterfaceNumber
                            hvcVolumeRange = classifier.resolvedRange
                        }

                        // Persist — saveCapability is read-modify-write and carries the stored
                        // volumeDb forward (HvcQuirksStoreSaveCapabilityPreservesVolumeTest):
                        // witness-per-attach cannot wipe the setpoint memory.
                        val rangeToPersist = hvcVolumeRange
                        runBlocking {
                            quirksStore.saveCapability(
                                vendorId   = vendorId,
                                productId  = productId,
                                bcdDevice  = bcdDevice,
                                capability = verdict,
                                fuId       = if (verdict.isUsable) classifier.resolvedFuId else null,
                            )
                            if (rangeToPersist != null) {
                                quirksStore.writeRange(vendorId, productId, bcdDevice, rangeToPersist)
                            }
                        }
                        log("scan: HVC verdict witnessed live and saved to memory: $verdict " +
                            "(vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                            "bcdDevice=0x${bcdDevice.toString(16)})")
                        verdict
                    } else {
                        // Witness-incomplete arm: the interrogation did not complete
                        // (claim failure / transport failure). Consult memory as last-known-good.
                        // Nothing is persisted on this arm — a non-answer must not overwrite a
                        // previously-witnessed verdict.
                        val rememberedEntry = runBlocking {
                            quirksStore.loadCapability(vendorId, productId, bcdDevice)
                        }

                        if (rememberedEntry != null) {
                            hvcWitnessSource = HvcWitnessSource.MEMORY_FALLBACK
                            if (rememberedEntry.capability.isUsable) {
                                hvcFuId = rememberedEntry.fuId
                                hvcAcInterfaceNumber = parseResult.audioControlInterfaceNumber
                                hvcVolumeRange = runBlocking {
                                    quirksStore.loadRange(vendorId, productId, bcdDevice)
                                }
                            }
                            log("scan: HVC witness incomplete — falling back to remembered " +
                                "verdict: ${rememberedEntry.capability} fuId=${rememberedEntry.fuId} " +
                                "(vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                                "bcdDevice=0x${bcdDevice.toString(16)})")
                            rememberedEntry.capability
                        } else {
                            // No memory to fall back to — conservative default, exactly as the
                            // original catch arm produced for a thrown classification.
                            // No memory consulted → this attach's own conservative outcome, not
                            // a fallback; the disclosure line must not render (it governs
                            // remembered values only). hvcWitnessSource stays at its LIVE default.
                            hvcWitnessSource = HvcWitnessSource.LIVE
                            log("scan: HVC witness incomplete and no remembered verdict — " +
                                "defaulting HVC_ABSENT " +
                                "(vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                                "bcdDevice=0x${bcdDevice.toString(16)})")
                            HvcCapability.HVC_ABSENT
                        }
                    }
                } catch (e: Exception) {
                    // Thrown witness (e.g. an exception inside classify()) is itself an
                    // incomplete witness — fall back to memory the same as classifier.witnessIncomplete,
                    // rather than collapsing straight to HVC_ABSENT (which would discard a
                    // previously-witnessed verdict on a transient exception).
                    logW("scan: HVC classification threw — ${e.message}; falling back to memory")

                    // A live witness can complete usable (hvcFuId/hvcVolumeRange
                    // populated in the witness-completed arm above) and THEN a persist call
                    // throws — reset all three before the fallback lookup so the catch arm
                    // never returns capability=HVC_ABSENT/remembered-verdict alongside
                    // stale-populated fuId/range from the aborted attempt.
                    hvcFuId = null
                    hvcAcInterfaceNumber = null
                    hvcVolumeRange = null

                    val quirksStore = HvcQuirksStore(context)
                    val rememberedEntry = try {
                        runBlocking { quirksStore.loadCapability(vendorId, productId, bcdDevice) }
                    } catch (inner: Exception) {
                        logW("scan: HVC fallback lookup also failed — ${inner.message}")
                        null
                    }
                    if (rememberedEntry != null) {
                        hvcWitnessSource = HvcWitnessSource.MEMORY_FALLBACK
                        if (rememberedEntry.capability.isUsable) {
                            hvcFuId = rememberedEntry.fuId
                            hvcAcInterfaceNumber = parseResult.audioControlInterfaceNumber
                            hvcVolumeRange = try {
                                runBlocking { quirksStore.loadRange(vendorId, productId, bcdDevice) }
                            } catch (inner: Exception) {
                                null
                            }
                        }
                        rememberedEntry.capability
                    } else {
                        // No memory consulted → this attach's own conservative outcome, not a
                        // fallback; the disclosure line must not render (it governs
                        // remembered values only). hvcWitnessSource stays at its LIVE default.
                        hvcWitnessSource = HvcWitnessSource.LIVE
                        HvcCapability.HVC_ABSENT
                    }
                }
            } else {
                log("scan: HVC classification skipped — " +
                    "acInterface=${parseResult.audioControlInterfaceNumber} " +
                    "specVersion=0x${parseResult.audioSpecVersion.toString(16)}")
                null
            }

            // independent FU-enumeration witness pass.
            // Runs AFTER the HVC classification block above. State-isolated from the AC-parse
            // log accumulation: enumerateFuWitnesses() does not call log() — it produces only
            // a List<FeatureUnitWitness> from the raw descriptor bytes. Does NOT reuse or
            // refactor HvcClassifier.parseAcDescriptors.
            // rawDescriptors is guaranteed non-null here (early return above handles null).
            val featureUnitWitnesses: List<FeatureUnitWitness> = enumerateFuWitnesses(
                raw              = rawDescriptors,
                audioSpecVersion = parseResult.audioSpecVersion,
            )

            return ScannerResult(
                profiles = profiles,
                logLines = logLines.toList(),
                quirkProfile = quirkProfile,
                quirksFromRegistry = quirksFromRegistry,
                audioSpecVersion = parseResult.audioSpecVersion,
                clockRangeQuerySucceeded = clockRangeSucceeded,
                synchOverrideApplied = scannerAccum.synchOverrideApplied,
                synchOverrideRejected = scannerAccum.synchOverrideRejected,
                hvcCapability = hvcCapability,
                hvcFuId = hvcFuId,
                hvcAcInterfaceNumber = hvcAcInterfaceNumber,
                hvcVolumeRange = hvcVolumeRange,
                hvcWitnessSource = hvcWitnessSource,
                bcdDevice = bcdDevice,
                featureUnitWitnesses = featureUnitWitnesses,
            )
        } catch (e: Exception) {
            logE("scan: catastrophic failure: ${e.message}")
            return ScannerResult(
                profiles = emptyList(),
                logLines = logLines.toList(),
                error = e.message,
            )
        } finally {
            currentLogLines.remove()
        }
    }


    /**
     * Intermediate result from parsing class-specific audio descriptors.
     */
    private class ParseResult {
        /** Audio spec version (0x0100 = UAC1, 0x0200 = UAC2). */
        var audioSpecVersion: Int = 0

        /** Audio Control interface number, tracked explicitly. */
        var audioControlInterfaceNumber: Int = -1

        /** Per-alt format info keyed by (interfaceNumber, altSetting). */
        val formats = mutableMapOf<AltKey, ParsedFormat>()

        /** UAC2 clock topology: terminal ID -> clock entity ID. */
        val terminalClockLinks = mutableMapOf<Int, Int>()

        /** UAC2 clock source entity IDs. */
        val clockSourceIds = mutableSetOf<Int>()

        /**
         * UAC2 Clock Validity Control (`CS_CLOCK_VALID_CONTROL`, selector 0x02) presence,
         * keyed by clock-source entity ID (`bClockID`). Read from `bmControls` D3:D2 of the
         * Clock Source descriptor (UAC2 §4.7.2.1, Table 4-6). Populated only when the
         * descriptor is long enough to carry `bmControls` (`length >= 6`); a clock entity
         * with no entry here defaults to [ControlPresence.ABSENT] at resolution time.
         */
        val clockValidityControls = mutableMapOf<Int, ControlPresence>()

        /** UAC2 clock selector: selector ID -> list of source IDs. */
        val clockSelectorSources = mutableMapOf<Int, List<Int>>()

        /** UAC2 clock multiplier: multiplier entity ID -> upstream entity ID. */
        val clockMultiplierSources = mutableMapOf<Int, Int>()

        /** Terminal link per streaming alt (from AS_GENERAL). */
        val terminalLinks = mutableMapOf<AltKey, Int>()

        /**
         * `wTerminalType` per Output Terminal, keyed by terminal id: bytes 4-5, little-endian, of
         * the Output Terminal descriptor (USB Audio 1.0 §4.3.2.2 Table 4-4; USB Audio 2.0
         * Table 4-10, same offset). Dossier-only.
         */
        val outputTerminalTypes = mutableMapOf<Int, Int>()

        /**
         * Upstream edges of the audio signal path: unit or terminal id -> the ids feeding its
         * input pins (Output Terminal `bSourceID`, Feature Unit `bSourceID`, the `baSourceID()`
         * array of a Mixer / Selector / Processing / Extension Unit, and so on). An Input Terminal
         * has no entry. Read only by [resolveSinkTerminalType].
         */
        val unitSources = mutableMapOf<Int, List<Int>>()
        /** UAC2 bmFormats per streaming alt (from AS_GENERAL). Bit 31 = TYPE_I_RAW_DATA (DSD). */
        val bmFormatsMap = mutableMapOf<AltKey, Long>()

        /**
         * UAC1 only. Key = AltKey of the async OUT data endpoint.
         * Value = bSynchAddress declared in that endpoint's raw descriptor.
         * Populated by SynchAddressParser.parse() in parseRawDescriptors().
         */
        val synchAddressMap: MutableMap<AltKey, SynchAddressEntry> = mutableMapOf()

        /**
         * The audio structure of each configuration descriptor, in descriptor order. [AltKey] merges
         * across configurations; this keeps them apart for the answering rule only.
         */
        val configs = mutableListOf<RawAudioConfig>()

        /** The configuration being read; an implicit one when interfaces precede any configuration descriptor. */
        fun currentConfig(): RawAudioConfig = configs.lastOrNull() ?: RawAudioConfig().also { configs.add(it) }
    }

    private fun ParseResult.toClockTopology() = ClockTopology(
        terminalClockLinks     = terminalClockLinks,
        clockSourceIds         = clockSourceIds,
        clockSelectorSources   = clockSelectorSources,
        clockMultiplierSources = clockMultiplierSources,
    )

    /**
     * Resolves the Clock Validity Control ([ControlPresence]) for the entity a
     * [ClockTopologyResolver.resolve] call landed on, defaulting to [ControlPresence.ABSENT]
     * when the resolver found no driving clock source or the source carries no witnessed
     * entry in [controls]. Extracted so the production `assemble()` call site and the test
     * seam both drive the SAME resolution logic (the regression guard
     * must exercise this function, not a hand-copy of it).
     */
    @VisibleForTesting
    internal fun resolveClockValidityControl(
        resolvedClockSourceId: Int?,
        controls: Map<Int, ControlPresence>,
    ): ControlPresence = resolvedClockSourceId?.let { controls[it] } ?: ControlPresence.ABSENT

    /**
     * Carries the declared feedback address from a UAC1 async OUT data endpoint.
     * Geometry (mps, interval) is resolved from inIsoGeometry at assemble() time.
     */
    internal data class SynchAddressEntry(
        val feedbackAddress: Int,
    )

    internal data class AltKey(val interfaceNumber: Int, val altSetting: Int)

    private class ParsedFormat {
        var channelCount: Int = 0
        var channelCountAssumed: Boolean = false
        var subslotSize: Int = 0
        var bitResolution: Int = 0
        /** UAC2 bFormatType: 0x01 = TYPE_I_PCM, 0x06 = TYPE_I_RAW_DATA (DSD native). */
        var formatType: Int = 0
        var sampleRates: MutableSet<Int> = mutableSetOf()
        /**
         * USB Audio 1.0 §4.6.1.2 (Table 4-21, p.62): class-specific AS isochronous endpoint descriptor
         * bmAttributes bit D0 (UAC_EP_CS_ATTR_SAMPLE_RATE). Parsed from the 0x25
         * CS_ENDPOINT descriptor that follows the 0x05 standard EP descriptor within
         * this alt block. False when no 0x25 descriptor present (e.g. UAC2 / D0-clear).
         */
        var endpointSamplingFreqControl: Boolean = false
        /**
         * USB Audio 1.0 §4.6.1.2 (Table 4-21, p.62): the same descriptor's bmAttributes bit D1,
         * Pitch Control. UAC1 only (UAC2 `bmAttributes` defines only D7 (Audio 2.0 Table 4-34);
         * Pitch Control lives in the endpoint's `bmControls` and is not transcribed): false when
         * no 0x25 descriptor is present or
         * under UAC2. A forward witness; nothing in the Engine consumes it.
         */
        var endpointPitchControl: Boolean = false
        /**
         * Format Type continuous-frequency bounds [tLower, tUpper] when bSamFreqType==0.
         * Null for discrete alts. Preserved as the reachability authority; the canonical
         * expansion still populates [sampleRates] for UI enumeration consumers.
         */
        var continuousRange: IntRange? = null
    }

    private fun parseRawDescriptors(raw: ByteArray): ParseResult {
        val result = ParseResult()

        var offset = 0
        var currentInterfaceNumber = -1
        var currentAltSetting = -1
        var currentInterfaceClass = -1
        var currentInterfaceSubclass = -1
        var acParsed = false  // Guard: parse AC interface only once
        var skipCurrentAcDescriptors = false  // Skip class-specific descriptors for duplicate AC

        // Pending AS_GENERAL data for the current streaming alt
        var pendingChannelCountHint = 0

        while (offset + 1 < raw.size) {
            val length = raw.u8(offset)
            if (length < 2 || offset + length > raw.size) break

            val type = raw.u8(offset + 1)

            when (type) {
                USB_DT_CONFIGURATION -> result.configs.add(RawAudioConfig())

                USB_DT_INTERFACE_ASSOCIATION -> {
                    if (length >= 8 && raw.u8(offset + 4) == USB_CLASS_AUDIO) {
                        val first = raw.u8(offset + 2)
                        result.currentConfig().functionRanges.add(first until first + raw.u8(offset + 3))
                    }
                }

                USB_DT_ENDPOINT -> {
                    // Isochronous endpoints of AudioStreaming alts, for the answering rule.
                    if (length >= 7 &&
                        currentInterfaceClass == USB_CLASS_AUDIO &&
                        currentInterfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING &&
                        (raw.u8(offset + 3) and 0x03) == 0x01
                    ) {
                        result.currentConfig().streamingAlts[AltKey(currentInterfaceNumber, currentAltSetting)]
                            ?.add(
                                RawIsoEndpoint(
                                    address = raw.u8(offset + 2),
                                    attributes = raw.u8(offset + 3),
                                    wMaxPacketSize = raw.u16Le(offset + 4),
                                    interval = raw.u8(offset + 6),
                                )
                            )
                    }
                }

                USB_DT_INTERFACE -> {
                    if (length >= 9) {
                        currentInterfaceNumber = raw.u8(offset + 2)
                        currentAltSetting = raw.u8(offset + 3)
                        currentInterfaceClass = raw.u8(offset + 5)
                        currentInterfaceSubclass = raw.u8(offset + 6)
                        pendingChannelCountHint = 0

                        if (currentInterfaceClass == USB_CLASS_AUDIO) {
                            val config = result.currentConfig()
                            when (currentInterfaceSubclass) {
                                USB_SUBCLASS_AUDIO_CONTROL -> config.controlInterfaces.add(currentInterfaceNumber)
                                USB_SUBCLASS_AUDIO_STREAMING ->
                                    config.streamingAlts.getOrPut(AltKey(currentInterfaceNumber, currentAltSetting)) {
                                        mutableListOf()
                                    }
                            }
                        }

                        skipCurrentAcDescriptors = false
                        if (currentInterfaceClass == USB_CLASS_AUDIO &&
                            currentInterfaceSubclass == USB_SUBCLASS_AUDIO_CONTROL
                        ) {
                            if (!acParsed) {
                                result.audioControlInterfaceNumber = currentInterfaceNumber
                                acParsed = true
                                log("parseRaw: AC interface detected: interfaceNumber=$currentInterfaceNumber")
                            } else {
                                skipCurrentAcDescriptors = true
                                log("parseRaw: AC interface duplicate skipped: interfaceNumber=$currentInterfaceNumber altSetting=$currentAltSetting")
                            }
                        }
                    }
                }

                USB_DT_CS_INTERFACE -> {
                    if (length >= 3) {
                        val subtype = raw.u8(offset + 2)
                        if (currentInterfaceClass == USB_CLASS_AUDIO) {
                            if (currentInterfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING &&
                                result.audioSpecVersion >= UAC2_SPEC_VERSION
                            ) {
                                // Frame size per alt, scoped to this configuration (answering rule only).
                                val config = result.currentConfig()
                                val altKey = AltKey(currentInterfaceNumber, currentAltSetting)
                                if (subtype == CS_AS_GENERAL && length >= 16 && raw.u8(offset + 10) in 1..16) {
                                    config.channels[altKey] = raw.u8(offset + 10)
                                } else if (subtype == CS_AS_FORMAT_TYPE && length >= 6 && raw.u8(offset + 3) == 1 &&
                                    raw.u8(offset + 4) in 1..8) {
                                    config.subslots[altKey] = raw.u8(offset + 4)
                                }
                            }
                            when (currentInterfaceSubclass) {
                                USB_SUBCLASS_AUDIO_CONTROL -> {
                                    if (!skipCurrentAcDescriptors) {
                                        parseAudioControlDescriptor(
                                            raw, offset, length, subtype, result
                                        )
                                    }
                                }

                                USB_SUBCLASS_AUDIO_STREAMING ->
                                    parseAudioStreamingDescriptor(
                                        raw, offset, length, subtype,
                                        currentInterfaceNumber, currentAltSetting,
                                        pendingChannelCountHint, result
                                    ).also { hint ->
                                        if (hint > 0) pendingChannelCountHint = hint
                                    }
                            }
                        }
                    }
                }

                USB_DT_CS_ENDPOINT -> {
                    // §4.6.1.2 class-specific AS isochronous endpoint descriptor. It follows
                    // the 0x05 standard EP descriptor within the current alt block, so it
                    // correlates to the alt by the same (interface, altSetting) context the
                    // AS class-specific descriptors above already use.
                    if (length >= 4 &&
                        currentInterfaceClass == USB_CLASS_AUDIO &&
                        currentInterfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING
                    ) {
                        val subtype = raw.u8(offset + 2)
                        if (subtype == CS_AS_EP_GENERAL) {
                            // bmAttributes at offset+3; D0 = UAC_EP_CS_ATTR_SAMPLE_RATE (§4.6.1.2 Table 4-21).
                            val bmAttributes = raw.u8(offset + 3)
                            val d0 = (bmAttributes and UAC_EP_CS_ATTR_SAMPLE_RATE) != 0
                            val key = AltKey(currentInterfaceNumber, currentAltSetting)
                            val format = result.formats.getOrPut(key) { ParsedFormat() }
                            format.endpointSamplingFreqControl = d0
                            // D1 = Pitch Control (Table 4-21). UAC1 only: UAC2 `bmAttributes` defines only D7
                            // (Audio 2.0 Table 4-34); Pitch Control lives in the endpoint's `bmControls`
                            // and is not transcribed.
                            val d1 = result.audioSpecVersion < UAC2_SPEC_VERSION &&
                                (bmAttributes and UAC_EP_CS_ATTR_PITCH) != 0
                            format.endpointPitchControl = d1
                            log("parseRaw: CS_ENDPOINT $key bmAttributes=0x${bmAttributes.toString(16)} " +
                                "samplingFreqControl(D0)=$d0 pitchControl(D1)=$d1")
                        }
                    }
                }
            }

            offset += length
        }

        // Delegate bSynchAddress extraction to SynchAddressParser (own stateful scan,
        // ordering-guarantee preserved). Bridge Pair<Int,Int> → AltKey for ParseResult.
        val synchResult = SynchAddressParser.parse(raw)
        synchResult.entries.forEach { (pair, address) ->
            result.synchAddressMap[AltKey(pair.first, pair.second)] = SynchAddressEntry(address)
        }

        return result
    }

    /**
     * Records the input pins of the unit or Output Terminal this descriptor declares, into
     * [ParseResult.unitSources], so [resolveSinkTerminalType] can follow the signal path from the
     * Input Terminal an alt is linked to, down to the Output Terminal it feeds. Layouts (all
     * transcribed from the in-repo spec extractions): Output Terminal `bSourceID` at byte 7
     * (Audio 1.0 Table 4-4; Audio 2.0 Table 4-10); Feature Unit `bSourceID` at byte 4; Mixer and
     * Selector `bNrInPins` at byte 4 then `baSourceID()` from byte 5; Processing / Extension
     * Units `bNrInPins` at byte 6 then `baSourceID()` from byte 7; UAC2 Effect Unit `bSourceID` at
     * byte 6; UAC2 Sample Rate Converter `bSourceID` at byte 4. A descriptor too short for its
     * declared fields records nothing. Called before the per-subtype branches; it changes none
     * of them.
     */
    private fun recordUnitSources(
        raw: ByteArray, offset: Int, length: Int, subtype: Int, result: ParseResult
    ) {
        if (length < 4) return
        val isUac2 = result.audioSpecVersion >= UAC2_SPEC_VERSION
        val sources: List<Int>? = when (subtype) {
            CS_AC_OUTPUT_TERMINAL -> singleSource(raw, offset, length, sourceAt = 7)
            CS_AC_FEATURE_UNIT -> singleSource(raw, offset, length, sourceAt = 4)
            CS_AC_MIXER_UNIT, CS_AC_SELECTOR_UNIT -> pinSources(raw, offset, length, pinCountAt = 4)
            CS_AC_UNIT_SUBTYPE_7 ->
                if (isUac2) singleSource(raw, offset, length, sourceAt = 6)
                else pinSources(raw, offset, length, pinCountAt = 6)
            CS_AC_UNIT_SUBTYPE_8 -> pinSources(raw, offset, length, pinCountAt = 6)
            CS_AC_UNIT_SUBTYPE_9 ->
                if (isUac2) pinSources(raw, offset, length, pinCountAt = 6) else null
            CS_AC_UNIT_SUBTYPE_0D ->
                if (isUac2) singleSource(raw, offset, length, sourceAt = 4) else null
            else -> null
        }
        if (sources != null) result.unitSources[raw.u8(offset + 3)] = sources
    }

    private fun singleSource(raw: ByteArray, offset: Int, length: Int, sourceAt: Int): List<Int>? =
        if (length > sourceAt) listOf(raw.u8(offset + sourceAt)) else null

    /** `bNrInPins` at [pinCountAt], then that many one-byte source ids. */
    private fun pinSources(raw: ByteArray, offset: Int, length: Int, pinCountAt: Int): List<Int>? {
        if (length <= pinCountAt) return null
        val pins = raw.u8(offset + pinCountAt)
        if (length < pinCountAt + 1 + pins) return null
        return (0 until pins).map { raw.u8(offset + pinCountAt + 1 + it) }
    }

    /**
     * The `wTerminalType` of the Output Terminal an alt feeds, or null when it cannot be stated.
     *
     * An alt's `bTerminalLink` names the Input Terminal (the USB streaming terminal) its endpoint
     * feeds, not the Output Terminal downstream, so the type is found by walking each Output
     * Terminal's sources upstream through [unitSources] until the linked terminal is reached
     * (an Output Terminal that is itself the linked terminal counts). The result is the type
     * when exactly one distinct type is reachable; null when [linkedTerminalId] is null, when no
     * Output Terminal with a recorded type is reachable, or when Output Terminals of more than
     * one type are reachable (the scanner states no choice among them).
     */
    @VisibleForTesting
    internal fun resolveSinkTerminalType(
        linkedTerminalId: Int?,
        outputTerminalTypes: Map<Int, Int>,
        unitSources: Map<Int, List<Int>>,
    ): Int? {
        if (linkedTerminalId == null) return null
        val reachable = outputTerminalTypes.filterKeys { feedsFrom(it, linkedTerminalId, unitSources) }
        return reachable.values.toSet().singleOrNull()
    }

    /** True when walking upstream from [start] through [unitSources] reaches [target] (cycle-safe). */
    private fun feedsFrom(start: Int, target: Int, unitSources: Map<Int, List<Int>>): Boolean {
        val seen = mutableSetOf<Int>()
        val pending = ArrayDeque<Int>()
        pending.add(start)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id == target) return true
            if (seen.add(id)) pending.addAll(unitSources[id].orEmpty())
        }
        return false
    }

    private fun parseAudioControlDescriptor(
        raw: ByteArray, offset: Int, length: Int, subtype: Int, result: ParseResult
    ) {
        recordUnitSources(raw, offset, length, subtype, result)
        when (subtype) {
            CS_AC_HEADER -> {
                if (length >= 5) {
                    val lo = raw.u8(offset + 3)
                    val hi = raw.u8(offset + 4)
                    result.audioSpecVersion = lo or (hi shl 8)
                    log("parseAC: HEADER specVersion=0x${result.audioSpecVersion.toString(16)}")
                }
            }

            CS_AC_INPUT_TERMINAL -> {
                val terminalId = raw.u8(offset + 3)
                if (length >= 8 && result.audioSpecVersion >= UAC2_SPEC_VERSION) {
                    val clockEntityId = raw.u8(offset + 7)
                    result.terminalClockLinks[terminalId] = clockEntityId
                    log("parseAC: INPUT_TERMINAL id=$terminalId clockEntity=$clockEntityId")
                } else {
                    log("parseAC: INPUT_TERMINAL id=$terminalId (UAC1, no clock link)")
                }
            }

            CS_AC_OUTPUT_TERMINAL -> {
                val terminalId = raw.u8(offset + 3)
                // wTerminalType: offset 4, two bytes (Audio 1.0 Table 4-4 / Audio 2.0 Table 4-10); multi-byte fields are little-endian per USB 2.0.
                if (length >= 6) {
                    val terminalType = raw.u16Le(offset + 4)
                    result.outputTerminalTypes[terminalId] = terminalType
                    log("parseAC: OUTPUT_TERMINAL id=$terminalId wTerminalType=0x${terminalType.toString(16)}")
                }
                if (length >= 9 && result.audioSpecVersion >= UAC2_SPEC_VERSION) {
                    val clockEntityId = raw.u8(offset + 8)
                    result.terminalClockLinks[terminalId] = clockEntityId
                    log("parseAC: OUTPUT_TERMINAL id=$terminalId clockEntity=$clockEntityId")
                } else {
                    log("parseAC: OUTPUT_TERMINAL id=$terminalId (UAC1, no clock link)")
                }
            }

            // Feature Unit presence recorded for HVC classification.
            // Full parsing is delegated to HvcClassifier which receives the raw bytes at scan time.
            // This CS_AC_FEATURE_UNIT branch remains log-only for the HVC path; HvcClassifier
            // re-scans independently. The witness enumeration that builds List<FeatureUnitWitness>
            // is a SEPARATE pass run by enumerateFuWitnesses() after this AC-descriptor walk
            // completes — it does not run inline at this branch.
            CS_AC_FEATURE_UNIT -> {
                if (length >= 7) {
                    val unitId    = raw.u8(offset + 3)
                    val sourceId  = raw.u8(offset + 4)
                    log("parseAC: FEATURE_UNIT id=$unitId sourceId=$sourceId length=$length " +
                        "specVersion=0x${result.audioSpecVersion.toString(16)}")
                }
            }

            CS_AC_CLOCK_SOURCE -> {
                if (length >= 4) {
                    val csId = raw.u8(offset + 3)
                    result.clockSourceIds.add(csId)

                    // bLength is spec-fixed at 8 (Table 4-6). A shorter/longer descriptor is
                    // non-conformant but tolerated visibly.
                    if (length != 8) {
                        log("parseAC: CLOCK_SOURCE id=$csId bLength=$length != 8 (spec-fixed, non-conformant, tolerated)")
                    }

                    // bmControls lives at offset+5 (offset+4 is bmAttributes). D3:D2 is the
                    // Clock Validity Control (CS_CLOCK_VALID_CONTROL, selector 0x02) presence
                    // code — reuse the FeatureUnitParser ControlPresence bit-pair idiom.
                    if (length >= 6) {
                        val bmControls = raw.u8(offset + 5)
                        val bitPair = (bmControls ushr 2) and 0x03
                        val validityControl = when (bitPair) {
                            0x01 -> ControlPresence.READ_ONLY
                            0x03 -> ControlPresence.HOST_PROGRAMMABLE
                            else -> ControlPresence.ABSENT // 0x00 or 0x02 (reserved/illegal)
                        }
                        result.clockValidityControls[csId] = validityControl
                    }

                    log("parseAC: CLOCK_SOURCE id=$csId")
                }
            }

            CS_AC_CLOCK_SELECTOR -> {
                if (length >= 5 && result.audioSpecVersion >= UAC2_SPEC_VERSION) {
                    val selectorId = raw.u8(offset + 3)
                    val pinCount = raw.u8(offset + 4)
                    if (length >= 5 + pinCount) {
                        val sources = (0 until pinCount).map { i ->
                            raw.u8(offset + 5 + i)
                        }
                        result.clockSelectorSources[selectorId] = sources
                        log("parseAC: CLOCK_SELECTOR id=$selectorId pins=$sources")
                    }
                }
            }

            CS_AC_CLOCK_MULTIPLIER -> {
                if (length >= 5) {
                    val multiplierEntityId = raw.u8(offset + 3)
                    val upstreamEntityId   = raw.u8(offset + 4)
                    result.clockMultiplierSources[multiplierEntityId] = upstreamEntityId
                    log("parseAC: CLOCK_MULTIPLIER id=$multiplierEntityId upstream=$upstreamEntityId")
                }
            }
        }
    }

    /**
     * Parses an Audio Streaming class-specific descriptor.
     * Returns a non-zero channel count hint if AS_GENERAL provided one (UAC2).
     */
    private fun parseAudioStreamingDescriptor(
        raw: ByteArray, offset: Int, length: Int, subtype: Int,
        interfaceNumber: Int, altSetting: Int,
        pendingChannelCountHint: Int,
        result: ParseResult
    ): Int {
        val key = AltKey(interfaceNumber, altSetting)
        var channelHintOut = 0

        when (subtype) {
            CS_AS_GENERAL -> {
                if (length >= 4) {
                    val terminalLink = raw.u8(offset + 3)
                    result.terminalLinks[key] = terminalLink
                    log("parseAS: AS_GENERAL $key terminalLink=$terminalLink")
                }
                if (length >= 10 && result.audioSpecVersion >= UAC2_SPEC_VERSION) {
                    // bmFormats: 4 bytes LE at offset+6. Bit 0 = PCM, bit 31 = RAW_DATA (DSD).
                    val bmFormats = raw.u32Le(offset + 6).toLong() and 0xFFFFFFFFL
                    result.bmFormatsMap[key] = bmFormats
                }
                if (length >= 11 && result.audioSpecVersion >= UAC2_SPEC_VERSION) {
                    val ch = raw.u8(offset + 10)
                    if (ch in 1..16) channelHintOut = ch
                    log("parseAS: AS_GENERAL $key UAC2 channelHint=$ch")
                }
            }

            CS_AS_FORMAT_TYPE -> {
                val isUac2 = result.audioSpecVersion >= UAC2_SPEC_VERSION
                val format = result.formats.getOrPut(key) { ParsedFormat() }

                if (isUac2) {
                    parseUac2FormatType(raw, offset, length, format, pendingChannelCountHint)
                } else {
                    parseUac1FormatType(raw, offset, length, format)
                }
            }
        }

        return channelHintOut
    }

    private fun parseUac1FormatType(
        raw: ByteArray, offset: Int, length: Int, format: ParsedFormat
    ) {
        if (length < 8) return

        format.formatType = raw.u8(offset + 3)
        val channelCount = raw.u8(offset + 4)
        val subframeSize = raw.u8(offset + 5)
        val bitResolution = raw.u8(offset + 6)
        val sampleFreqType = raw.u8(offset + 7)

        if (channelCount !in 1..16) return
        if (subframeSize !in 1..8) return
        if (bitResolution !in 8..32) return

        format.channelCount = channelCount
        format.subslotSize = subframeSize
        format.bitResolution = bitResolution

        if (sampleFreqType == 0) {
            // Continuous range: tLowerSamFreq at offset 8, tUpperSamFreq at offset 11, 3 bytes
            // each (USB Audio Data Formats 1.0 §2.2.5 Table 2-2, pp.10-11); little-endian by
            // extension of USB 2.0 §8.1 p.195 — the class specification states no byte order.
            // continuousRange is preserved as the reachability authority — any in-range rate
            // (within the descriptor's continuous range, non-canonical values included) is
            // reachable per USB Audio Data Formats 1.0 §2.2.5 (continuous range) and
            // programmable per USB Audio 1.0 §5.2.3.2.3.1. The canonical
            // expansion below additionally populates sampleRates so UI rate-enumeration
            // consumers still see a discrete list.
            if (length >= 14) {
                val min = raw.u24Le(offset + 8)
                val max = raw.u24Le(offset + 11)
                format.continuousRange = min..max
                format.sampleRates.addAll(expandContinuousRange(min, max))
            }
        } else {
            // Discrete rates
            for (i in 0 until sampleFreqType) {
                val rateOffset = offset + 8 + i * 3
                if (rateOffset + 3 > offset + length) break
                val rate = raw.u24Le(rateOffset)
                // The Engine's rate admission band (UsbIsoMath.RATE_ADMISSION_HZ — the ONE
                // source, shared with the readback plausibility rule). Its upper bound
                // accommodates the DoP DSD2048 carrier
                // (5,644,800 Hz), native DSD2048 in an S32 container (2,822,400 Hz), and
                // future hi-res rates.
                if (rate in UsbIsoMath.RATE_ADMISSION_HZ) {
                    format.sampleRates.add(rate)
                }
            }
        }
    }

    private fun parseUac2FormatType(
        raw: ByteArray, offset: Int, length: Int,
        format: ParsedFormat, channelCountHint: Int
    ) {
        if (length < 6) return

        format.formatType = raw.u8(offset + 3)
        format.subslotSize = raw.u8(offset + 4)
        format.bitResolution = raw.u8(offset + 5)

        if (format.subslotSize !in 1..8) return
        if (format.bitResolution !in 8..32) return

        // UAC2 channel count comes from AS_GENERAL, not FORMAT_TYPE
        if (channelCountHint in 1..16) {
            format.channelCount = channelCountHint
        } else if (format.channelCount == 0) {
            format.channelCount = 2
            format.channelCountAssumed = true
            logW("UAC2 channel count absent from AS_GENERAL descriptor; assuming stereo")
        }

        // UAC2 sample rates are NOT in FORMAT_TYPE — queried in Phase 3
    }


    internal class EndpointInfo {
        var dataEndpointAddress: Int = -1
        var dataEndpointMaxPacketSize: Int = 0
        var dataEndpointSyncType: SyncType = SyncType.NONE
        /** USB bInterval, clamped >= 1. Determines packet rate for high-speed ISO. */
        var dataEndpointInterval: Int = 1
        var feedbackEndpointAddress: Int = 0
        var feedbackEndpointMaxPacketSize: Int = 0
        /** Feedback endpoint bInterval. Determines reporting period: 2^(bInterval-1) microframes. */
        var feedbackEndpointInterval: Int = 1
        /**
         * All IN ISO endpoints in this alt: address → (maxPacketSize, interval).
         * Populated before usage-type filtering so bSynchAddress override can
         * validate presence and copy geometry for any IN ISO address.
         */
        val inIsoGeometry: MutableMap<Int, EndpointGeometry> = mutableMapOf()
    }

    private fun enumerateEndpoints(device: UsbDevice): Map<AltKey, EndpointInfo> {
        val map = mutableMapOf<AltKey, EndpointInfo>()

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val key = AltKey(iface.id, iface.alternateSetting)
            val info = EndpointInfo()

            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)

                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_ISOC) continue

                val usageType = (ep.attributes shr 4) and 0x03

                if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    // Data endpoint: OUT + ISO, usage = DATA
                    if (usageType != USB_ISO_USAGE_FEEDBACK) {
                        info.dataEndpointAddress = ep.address
                        info.dataEndpointMaxPacketSize = normalizeMaxPacketSize(ep.maxPacketSize)
                        info.dataEndpointSyncType = syncTypeFromRaw((ep.attributes shr 2) and 0x03)
                        info.dataEndpointInterval = ep.interval.coerceAtLeast(1)
                    }
                } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                    // Record geometry for ALL IN ISO endpoints before usage-type filtering.
                    // bSynchAddress override uses this to validate presence and copy geometry.
                    val geom = EndpointGeometry(
                        maxPacketSize = normalizeMaxPacketSize(ep.maxPacketSize),
                        interval      = ep.interval.coerceAtLeast(1),
                    )
                    info.inIsoGeometry[ep.address] = geom

                    // Feedback endpoint: IN + ISO, usage = FEEDBACK or IMPLICIT_FEEDBACK
                    if (usageType == USB_ISO_USAGE_FEEDBACK ||
                        usageType == USB_ISO_USAGE_IMPLICIT_FEEDBACK
                    ) {
                        info.feedbackEndpointAddress = ep.address
                        info.feedbackEndpointMaxPacketSize = geom.maxPacketSize
                        info.feedbackEndpointInterval = geom.interval
                    }
                    // Generic ISO IN endpoints without feedback usage type are NOT
                    // promoted to feedback. Polling a non-feedback endpoint produces
                    // garbage rate values and adds spurious IN isoch traffic. The implicit-usage
                    // IN endpoint of a separate capture interface is not promoted here either: an alt
                    // with no OUT data endpoint never enters this map. The answering rule reads it from
                    // the raw descriptor parse (resolveAnswering); the session then claims that
                    // interface and the transport's drain reads its packet lengths as the rate.
                }
            }

            if (info.dataEndpointAddress >= 0) {
                map[key] = info
            }
        }

        return map
    }

    /**
     * Normalize maxPacketSize from the raw USB descriptor encoding.
     * Bits 10:0 = payload bytes, bits 12:11 = additional transactions.
     *
     * This is the ONE decode site of wMaxPacketSize in the Engine: the value it returns (bytes per
     * service interval) is what the native transport receives and stores as given. Native must never
     * decode it again: a second decode of a decoded
     * 2048 reads payload 0.
     */
    internal fun normalizeMaxPacketSize(raw: Int): Int {
        val payloadBytes = raw and 0x07FF
        val transactions = ((raw shr 11) and 0x03) + 1
        return payloadBytes * transactions
    }


    /**
     * Independent Feature Unit enumeration walk over the active configuration's first
     * AC interface, producing a [List] of [FeatureUnitWitness] in descriptor order.
     *
     * **Design rationale** (per §Cohort-Empirical Sanity precedent guard-rail): this is a
     * separate, parallel walk because the HVC walk in `HvcClassifier.parseAcDescriptors` is
     * a reverse-path *traversal* keyed by `unitId` in a `Map`, structurally divergent from
     * this full *enumeration* in descriptor order. Sharing a collector would change the
     * HVC path's behavior. A future witness over a walk that *already* enumerates what
     * it needs should consume that walk, not duplicate it.
     *
     * **State-isolation:** this function issues zero [log] / [logW] / [logE] calls — it
     * does not interleave with the existing AC-parse scan-log accumulation:
     * no interleaved side effects reorder scan-log lines.
     *
     * **Exhaustiveness boundaries** (§Exhaustiveness Boundaries):
     * - Every FU descriptor on the active configuration's first AC interface is enumerated.
     * - FUs on a second AC interface are unreachable (first-AC-wins guard, inherited limit).
     * - FUs in a non-active `bConfigurationValue` are out of scope (no SET_CONFIGURATION).
     *
     * **No new USB control transfers.** Descriptor bytes only.
     *
     * @param raw              full raw descriptor byte array from UsbDeviceConnection.rawDescriptors
     * @param audioSpecVersion UAC spec version (0x0100 = UAC1, 0x0200 = UAC2) from ParseResult
     * @return                 ordered [List] of [FeatureUnitWitness], one per FU descriptor found
     *                         on the first AC interface; empty if none found
     */
    @VisibleForTesting
    internal fun enumerateFuWitnesses(
        raw: ByteArray,
        audioSpecVersion: Int,
    ): List<FeatureUnitWitness> {
        val witnesses = mutableListOf<FeatureUnitWitness>()

        var offset = 0
        var currentInterfaceClass = -1
        var currentInterfaceSubclass = -1
        var acFound = false
        var pastFirstAc = false

        val isUac2 = audioSpecVersion >= UAC2_SPEC_VERSION

        while (offset + 1 < raw.size) {
            val length = raw.u8(offset)
            if (length < 2 || offset + length > raw.size) break

            when (raw.u8(offset + 1)) {
                USB_DT_INTERFACE -> {
                    if (length >= 9) {
                        currentInterfaceClass    = raw.u8(offset + 5)
                        currentInterfaceSubclass = raw.u8(offset + 6)
                        if (currentInterfaceClass == USB_CLASS_AUDIO &&
                            currentInterfaceSubclass == USB_SUBCLASS_AUDIO_CONTROL
                        ) {
                            if (!acFound) acFound = true else pastFirstAc = true
                        }
                    }
                }

                USB_DT_CS_INTERFACE -> {
                    if (!pastFirstAc &&
                        currentInterfaceClass == USB_CLASS_AUDIO &&
                        currentInterfaceSubclass == USB_SUBCLASS_AUDIO_CONTROL &&
                        length >= 3 &&
                        raw.u8(offset + 2) == CS_AC_FEATURE_UNIT &&
                        length >= 7
                    ) {
                        val witness = if (isUac2) {
                            FeatureUnitParser.witnessUac2(raw, offset, length)
                        } else {
                            FeatureUnitParser.witnessUac1(raw, offset, length)
                        }
                        if (witness != null) witnesses.add(witness)
                    }
                }
            }

            offset += length
        }

        return witnesses
    }


    /**
     * Apply a bSynchAddress override to [epInfo] if the map contains a valid entry for [key]
     * and the declared feedback address is present in [epInfo.inIsoGeometry].
     *
     * Extracted from assemble() for testability — no Android types required.
     *
     * Priority: bSynchAddress (spec-explicit, endpoint-validated) > usage-type attribute bits.
     * Fallback: when address absent, zero, endpoint not found, or non-async — attribute
     * binding is unchanged. No regression for devices that don't use bSynchAddress.
     *
     * Increments [result.synchOverrideApplied] on success, [result.synchOverrideRejected]
     * when bSynchAddress is declared but the target endpoint is not in inIsoGeometry.
     */
    internal fun applyBSynchAddressOverride(
        key: AltKey,
        epInfo: EndpointInfo,
        synchAddressMap: Map<AltKey, SynchAddressEntry>,
        result: ScannerResult,
    ) {
        val declaredSynch = synchAddressMap[key]?.feedbackAddress ?: return
        if (declaredSynch == 0) return

        // Defence-in-depth: data endpoint must have been classified as ASYNCHRONOUS.
        // Primary gate is in SynchAddressParser (only async OUT endpoints are recorded),
        // but guard here against any future parser relaxation.
        if (epInfo.dataEndpointSyncType != SyncType.ASYNCHRONOUS) return

        val geom = SynchAddressParser.resolveGeometry(declaredSynch, epInfo.inIsoGeometry)
        if (geom != null) {
            epInfo.feedbackEndpointAddress       = declaredSynch
            epInfo.feedbackEndpointMaxPacketSize = geom.maxPacketSize
            epInfo.feedbackEndpointInterval      = geom.interval
            result.synchOverrideApplied++
            log("assemble: bSynchAddress override applied — " +
                "addr=0x${declaredSynch.toString(16)} " +
                "mps=${geom.maxPacketSize} interval=${geom.interval} alt=$key")
        } else {
            result.synchOverrideRejected++
            logW("assemble: bSynchAddress 0x${declaredSynch.toString(16)} not found in " +
                 "enumerated IN ISO endpoints for $key — override skipped, using attribute binding")
        }
    }

    private fun assemble(
        parseResult: ParseResult,
        endpointMap: Map<AltKey, EndpointInfo>,
        device: UsbDevice,
        connection: UsbDeviceConnection,
        quirkProfile: com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile,
        vendorId: Int,
        productId: Int,
        bcdUsb: Int,
        scannerAccum: ScannerResult,
        runOnAc: AcFunnel,
    ): Pair<List<DescriptorProfile>, Boolean /* clockRangeSucceeded */> {
        val profiles = mutableListOf<DescriptorProfile>()
        var clockRangeSucceeded = false  // Tracks whether any alt got real GET_RANGE data

        log("assemble: specVersion=0x${parseResult.audioSpecVersion.toString(16)} " +
            "acInterfaceNumber=${parseResult.audioControlInterfaceNumber} " +
            "formatEntries=${parseResult.formats.size} endpointEntries=${endpointMap.size}")
        log("assemble: terminalClockLinks=${parseResult.terminalClockLinks}")
        log("assemble: clockSourceIds=${parseResult.clockSourceIds}")
        log("assemble: clockSelectorSources=${parseResult.clockSelectorSources}")
        log("assemble: clockMultiplierSources=${parseResult.clockMultiplierSources}")
        log("assemble: terminalLinks=${parseResult.terminalLinks}")

        for ((key, format) in parseResult.formats) {
            val epInfo = endpointMap[key] ?: run {
                logW("assemble: no endpoint for $key, skipping")
                continue
            }

            // UAC2: bmFormats from AS_GENERAL overrides bFormatType from AS_FORMAT_TYPE.
            // Bit 31 = TYPE_I_RAW_DATA (DSD native). This is the authoritative DSD indicator.
            val bmFormats = parseResult.bmFormatsMap[key]
            if (bmFormats != null && (bmFormats and 0x80000000L) != 0L) {
                format.formatType = 0x06  // FORMAT_TYPE_RAW_DATA
            }

            val formatTypeLabel = when (format.formatType) {
                0x01 -> "PCM"
                0x06 -> "RAW_DATA"
                else -> "0x${format.formatType.toString(16)}"
            }
            log("assemble: alt $key — ch=${format.channelCount} sub=${format.subslotSize} " +
                "bit=${format.bitResolution} formatType=$formatTypeLabel ratesBefore=${format.sampleRates}")

            // Resolve clock source for this alt (needed for SET_CUR and rate discovery)
            var resolvedClockSourceId: Int? = null
            var resolvedClockPath = ClockResolutionPath.NOT_UAC2
            var resolvedSelectorControls: List<SelectorControl> = emptyList()
            // True when THIS alt's rate list is the probe list the Engine substituted because its own clock-range
            // query failed (querySampleRateRange returned false), not a range the device reported. Per alt: the
            // OR-aggregated clockRangeSucceeded below is too coarse to say which alt's rates were guessed.
            var ratesFromFallback = false
            val isUac2 = parseResult.audioSpecVersion >= UAC2_SPEC_VERSION
            if (isUac2) {
                val terminalLink = parseResult.terminalLinks[key]
                log("assemble: UAC2 for $key — terminalLink=$terminalLink")

                if (terminalLink != null) {
                    val topology = parseResult.toClockTopology()
                    val resolveResult = ClockTopologyResolver.resolve(terminalLink, topology)
                    resolvedClockSourceId     = resolveResult.clockSourceId
                    resolvedClockPath         = resolveResult.path
                    resolvedSelectorControls  = resolveResult.selectorControls
                    log("assemble: resolveClockSource($terminalLink) => " +
                        "id=$resolvedClockSourceId path=$resolvedClockPath " +
                        "selectors=$resolvedSelectorControls")

                    // Rate discovery — governed by quirk profile
                    if (resolvedClockSourceId != null && format.sampleRates.isEmpty()) {
                        if (quirkProfile.clockRangeQueryReliable) {
                            log("assemble: querySampleRateRange(clockSourceId=$resolvedClockSourceId, " +
                                "acInterface=${parseResult.audioControlInterfaceNumber})")
                            val rangeResult = querySampleRateRange(
                                device,
                                connection,
                                resolvedClockSourceId,
                                parseResult.audioControlInterfaceNumber,
                                format.sampleRates,
                                runOnAc,
                            )
                            if (rangeResult) clockRangeSucceeded = true
                            ratesFromFallback = !rangeResult
                            log("assemble: ratesAfter=${format.sampleRates}")
                        } else {
                            log("assemble: Skipping GET_RANGE — " +
                                "clockRangeQueryReliable=false " +
                                "for ${quirkProfile.displayName}")
                            format.sampleRates.addAll(quirkProfile.stableSampleRatesHz)
                            log("assemble: Using profile stable rates: " +
                                "${quirkProfile.stableSampleRatesHz}")
                        }
                    }
                } else {
                    logW("assemble: no terminalLink for $key — cannot resolve clock source")
                }
            }

            // Apply bSynchAddress override (UAC1 only).
            // Priority: bSynchAddress (spec-explicit, endpoint-validated) > usage-type attribute bits.
            // No-op for UAC2 or devices that do not declare bSynchAddress.
            applyBSynchAddressOverride(key, epInfo, parseResult.synchAddressMap, scannerAccum)

            // Infer USB speed class from bcdUSB + bInterval (UAC2) or packet geometry (UAC1).
            // Not authoritative — Android does not expose negotiated link speed.
            val inferredSpeedClass = inferSpeedClass(
                bcdUsb = bcdUsb,
                isUac2 = isUac2,
                dataEndpointInterval = epInfo.dataEndpointInterval,
                dataEndpointMaxPacketSize = epInfo.dataEndpointMaxPacketSize,
                maxSampleRate = format.sampleRates.maxOrNull() ?: 0,
                channelCount = format.channelCount,
                subslotSize = format.subslotSize,
            )

            // Answering witness: only an async UAC2 OUT alt with no feedback endpoint of its own.
            val answering: AnsweringWitness? =
                if (isUac2 && epInfo.dataEndpointSyncType == SyncType.ASYNCHRONOUS &&
                    epInfo.feedbackEndpointAddress == 0
                ) {
                    // The active configuration cannot be learned without a control transfer, so it is not
                    // guessed: an alt declared in more than one configuration is not witnessed.
                    parseResult.configs.filter { key in it.streamingAlts }.singleOrNull()?.let { config ->
                        resolveAnswering(
                            config = config,
                            playbackInterface = key.interfaceNumber,
                            outEndpointAddress = epInfo.dataEndpointAddress,
                            outInterval = epInfo.dataEndpointInterval,
                            bytesPerFrame = config::frameBytes,
                        )
                    } ?: AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
                } else {
                    null
                }

            profiles.add(
                DescriptorProfile(
                    interfaceNumber = key.interfaceNumber,
                    alternateSetting = key.altSetting,
                    endpointAddress = epInfo.dataEndpointAddress,
                    feedbackEndpointAddress = epInfo.feedbackEndpointAddress,
                    feedbackMaxPacketSize = epInfo.feedbackEndpointMaxPacketSize,
                    feedbackEndpointInterval = epInfo.feedbackEndpointInterval,
                    syncType = epInfo.dataEndpointSyncType,
                    channelCount = format.channelCount,
                    channelCountAssumed = format.channelCountAssumed,
                    subslotSize = format.subslotSize,
                    bitResolution = format.bitResolution,
                    maxPacketSize = epInfo.dataEndpointMaxPacketSize,
                    sampleRates = format.sampleRates.toSet(),
                    sampleRatesFromFallback = ratesFromFallback,
                    endpointInterval = epInfo.dataEndpointInterval,
                    usbSpeedClass = inferredSpeedClass,
                    isUac1 = !isUac2,
                    clockSourceId = resolvedClockSourceId ?: -1,
                    clockValidityControl = resolveClockValidityControl(
                        resolvedClockSourceId,
                        parseResult.clockValidityControls,
                    ),
                    acInterfaceNumber = if (isUac2) parseResult.audioControlInterfaceNumber else -1,
                    vendorId = vendorId,
                    productId = productId,
                    formatType = format.formatType,
                    clockResolutionPath = resolvedClockPath,
                    selectorControls = resolvedSelectorControls,
                    endpointSamplingFreqControl = format.endpointSamplingFreqControl,
                    continuousRange = format.continuousRange,
                    terminalType = resolveSinkTerminalType(
                        parseResult.terminalLinks[key],
                        parseResult.outputTerminalTypes,
                        parseResult.unitSources,
                    ),
                    pitchControl = format.endpointPitchControl,
                    answering = answering,
                )
            )
        }

        return Pair(
            profiles.sortedWith(compareBy({ it.interfaceNumber }, { it.alternateSetting })),
            clockRangeSucceeded,
        )
    }

    /**
     * Query UAC2 clock source for supported sample rate ranges via GET_RANGE
     * control transfer. Results are added to [output].
     */
    /**
     * @return true if GET_RANGE returned valid data, false if fallback rates used.
     */
    private fun querySampleRateRange(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        clockSourceId: Int,
        audioControlInterfaceNumber: Int,
        output: MutableSet<Int>,
        runOnAc: AcFunnel,
    ): Boolean {
        log("querySampleRateRange: clockSourceId=$clockSourceId " +
            "audioControlInterfaceNumber=$audioControlInterfaceNumber")

        if (audioControlInterfaceNumber < 0) {
            logE("querySampleRateRange: ABORT — acInterfaceNumber=$audioControlInterfaceNumber (invalid)")
            return false
        }

        // Claim the Audio Control interface before class-specific control transfers.
        // Without this, the kernel rejects 0xA1 (class, interface) requests with -1.
        val acInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.id == audioControlInterfaceNumber }
        if (acInterface == null) {
            logE("querySampleRateRange: ABORT — cannot find UsbInterface for acInterfaceNumber=$audioControlInterfaceNumber")
            output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
            return false
        }

        // The WHOLE claim→transfer→release bracket
        // funnels through runOnAc. Timeout: 1000ms probe + up to several
        // 1000ms sub-range GET_RANGE transfers in querySampleRateRangeInternal — pinned
        // generously above the worst observed multi-subrange device.
        // runFunneledWithLogBridge re-binds this scan's log sink on
        // whichever thread the funnel runs the block, so the PROBE/FULL GET_RANGE lines reach
        // the exported dossier instead of dropping on the vox-ac-control actor thread (where
        // the currentLogLines ThreadLocal is null).
        return runFunneledWithLogBridge(
            runOnAc = runOnAc,
            timeoutMs = 5000L,
            onUnavailable = {
                // Runs on the scan thread, where the sink is already bound — unaffected.
                logE("querySampleRateRange: AC-control thread unavailable — using fallback rates")
                output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
                false
            },
        ) {
            val claimed = connection.claimInterface(acInterface, true)
            log("querySampleRateRange: claimInterface($audioControlInterfaceNumber) = $claimed")
            if (!claimed) {
                logE("querySampleRateRange: claimInterface failed — using fallback rates")
                output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
                false
            } else {
                try {
                    querySampleRateRangeInternal(connection, clockSourceId, audioControlInterfaceNumber, output)
                } finally {
                    connection.releaseInterface(acInterface)
                    log("querySampleRateRange: releaseInterface($audioControlInterfaceNumber)")
                }
            }
        }
    }

    private fun querySampleRateRangeInternal(
        connection: UsbDeviceConnection,
        clockSourceId: Int,
        audioControlInterfaceNumber: Int,
        output: MutableSet<Int>
    ): Boolean {
        val bmRequestType = USB_REQUEST_TYPE_CLASS_INTERFACE_IN  // 0xA1
        val bRequest = UAC2_CS_RANGE                             // 0x02
        val wValue = UAC2_CS_SAM_FREQ_CONTROL shl 8              // 0x0100
        val wIndex = (clockSourceId shl 8) or audioControlInterfaceNumber

        // Probe with wLength=14: 2 (numSubRanges) + 12 (one subrange).
        // Some UAC2 devices reject a 2-byte probe entirely.
        val probeBuf = ByteArray(14)

        log("querySampleRateRange: PROBE request — " +
            "bmRequestType=0x${bmRequestType.toString(16)} " +
            "bRequest=0x${bRequest.toString(16)} " +
            "wValue=0x${wValue.toString(16)} " +
            "wIndex=0x${wIndex.toString(16)} (clockSourceId=$clockSourceId << 8 | acInterface=$audioControlInterfaceNumber) " +
            "wLength=14")

        val probeResult = connection.controlTransfer(
            bmRequestType, bRequest, wValue, wIndex,
            probeBuf, probeBuf.size, 1000
        )

        log("querySampleRateRange: PROBE result=$probeResult " +
            "bytes=[${probeBuf.take(minOf(if (probeResult > 0) probeResult else 0, 14)).joinToString(" ") {
                "0x${(it.toInt() and 0xFF).toString(16).padStart(2, '0')}"
            }}]")

        if (probeResult < 2) {
            log("querySampleRateRange: clock GET_RANGE unsupported (returned $probeResult); using fallback rates")
            output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
            return false
        }

        val numSubRanges = probeBuf.u16Le(0)
        log("querySampleRateRange: numSubRanges=$numSubRanges")

        if (numSubRanges == 0 || numSubRanges > 255) {
            logE("querySampleRateRange: ABORT — numSubRanges=$numSubRanges out of range [1,255]; using fallback rates")
            output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
            return false
        }

        // Each subrange: min(4) + max(4) + res(4) = 12 bytes
        val fullSize = 2 + numSubRanges * 12

        // If probe already returned all the data we need, use it directly
        val buf: ByteArray
        val fullResult: Int

        if (probeResult >= fullSize) {
            buf = probeBuf
            fullResult = probeResult
            log("querySampleRateRange: probe contained all $numSubRanges subrange(s), no second transfer needed")
        } else {
            buf = ByteArray(fullSize)

            log("querySampleRateRange: FULL request — " +
                "bmRequestType=0x${bmRequestType.toString(16)} " +
                "bRequest=0x${bRequest.toString(16)} " +
                "wValue=0x${wValue.toString(16)} " +
                "wIndex=0x${wIndex.toString(16)} " +
                "wLength=$fullSize")

            fullResult = connection.controlTransfer(
                bmRequestType, bRequest, wValue, wIndex,
                buf, buf.size, 1000
            )

            log("querySampleRateRange: FULL result=$fullResult (expected $fullSize)")

            if (fullResult >= 2) {
                val firstBytes = buf.take(minOf(fullResult, 64))
                log("querySampleRateRange: FULL bytes=[${firstBytes.joinToString(" ") {
                    "0x${(it.toInt() and 0xFF).toString(16).padStart(2, '0')}"
                }}]")
            }
        }

        if (fullResult < fullSize) {
            logE("querySampleRateRange: transfer FAILED (returned $fullResult, need $fullSize); using fallback rates")
            output.addAll(UsbIsoMath.FALLBACK_PROBE_RATES)
            return false
        }

        for (i in 0 until numSubRanges) {
            val base = 2 + i * 12
            val min = buf.u32Le(base)
            val max = buf.u32Le(base + 4)
            val res = buf.u32Le(base + 8)
            log("querySampleRateRange: subrange[$i] min=$min max=$max res=$res")
            addSampleRateRange(output, min, max, res)
        }

        log("querySampleRateRange: final rates=$output")
        return true
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    @VisibleForTesting
    internal fun syncTypeFromRaw(raw: Int): SyncType = when (raw) {
        0 -> SyncType.NONE
        1 -> SyncType.ASYNCHRONOUS
        2 -> SyncType.ADAPTIVE
        3 -> SyncType.SYNCHRONOUS
        // Unreachable: the call site masks to two bits, so 0..3 are all matched above; Kotlin's `when` requires it.
        else -> SyncType.NONE
    }

    /**
     * Adds sample rates from a range to [output].
     * If [res] > 0, enumerates discrete steps: min, min+res, min+2*res, ...
     * If [res] == 0, adds only min and max as boundary markers.
     * Caps expansion at 64 entries to avoid pathological ranges.
     */
    private fun addSampleRateRange(
        output: MutableSet<Int>,
        min: Int,
        max: Int,
        res: Int = 0
    ) {
        // The Engine's rate admission band (UsbIsoMath.RATE_ADMISSION_HZ, the one source):
        // DoP DSD2048 carrier (5,644,800 Hz), native
        // DSD2048 in an S32 container (2,822,400 Hz), and future hi-res rates fit under it.
        if (min !in UsbIsoMath.RATE_ADMISSION_HZ) return
        if (max !in UsbIsoMath.RATE_ADMISSION_HZ) return
        if (min > max) return

        if (res > 0) {
            var rate = min
            var count = 0
            while (rate <= max && count < 64) {
                output.add(rate)
                rate += res
                count++
            }
        } else {
            output.add(min)
            if (max != min) output.add(max)
        }
    }


    /**
     * Expands a UAC1 continuous sample-rate range to the set of canonical
     * rates from [UsbIsoMath.FALLBACK_PROBE_RATES] that fall within [min, max].
     */
    @JvmStatic
    internal fun expandContinuousRange(min: Int, max: Int): Set<Int> {
        if (min !in UsbIsoMath.RATE_ADMISSION_HZ || max !in UsbIsoMath.RATE_ADMISSION_HZ || min > max) return emptySet()
        val result = mutableSetOf<Int>()
        for (rate in UsbIsoMath.FALLBACK_PROBE_RATES) {
            if (rate in min..max) result.add(rate)
        }
        return result
    }

    /**
     * Infers USB speed class from device-level and endpoint-level descriptor fields.
     * UAC2: bInterval heuristic. UAC1 in bcdUSB [0x0200, 0x0300): packet-geometry discriminator.
     */
    @JvmStatic
    internal fun inferSpeedClass(
        bcdUsb: Int,
        isUac2: Boolean,
        dataEndpointInterval: Int,
        dataEndpointMaxPacketSize: Int,
        maxSampleRate: Int,
        channelCount: Int,
        subslotSize: Int,
    ): UsbSpeedClass = when {
        bcdUsb < 0x0200 -> UsbSpeedClass.FULL
        bcdUsb >= 0x0300 -> UsbSpeedClass.HIGH
        isUac2 -> {
            if (dataEndpointInterval in 1..4) UsbSpeedClass.HIGH
            else UsbSpeedClass.FULL
        }
        else -> {
            val maxBytesAtFullSpeed =
                if (maxSampleRate > 0) (maxSampleRate.toLong() * channelCount * subslotSize + 999) / 1000
                else 0L
            when {
                dataEndpointMaxPacketSize > 1023 -> UsbSpeedClass.HIGH
                maxBytesAtFullSpeed > dataEndpointMaxPacketSize -> UsbSpeedClass.HIGH
                else -> UsbSpeedClass.FULL
            }
        }
    }

    // ---- Test seam ----

    /**
     * Per-alt view of the fields the Phase-1 byte parse produces (`bmAttributes` D0 and D1,
     * USB Audio 1.0 §4.6.1.2 Table 4-21; the continuous range, Data Formats 1.0 §2.2.5; the
     * resolved sink terminal type, Audio 1.0 Table 4-4).
     * Test-only projection of the private [ParsedFormat] (which is otherwise
     * unreachable). Keyed by (interfaceNumber, altSetting).
     */
    @VisibleForTesting
    internal data class ParsedEndpointControl(
        val interfaceNumber: Int,
        val alternateSetting: Int,
        val endpointSamplingFreqControl: Boolean,
        val continuousRange: IntRange?,
        /** bmAttributes D1 (Pitch Control), UAC1 only; see [ParsedFormat.endpointPitchControl]. */
        val pitchControl: Boolean = false,
        /** The resolved sink terminal type exactly as `assemble()` resolves it; see [resolveSinkTerminalType]. */
        val terminalType: Int? = null,
    )

    /**
     * Runs the Phase-1 raw-descriptor byte parse and projects the D0 / continuous-range
     * results per alt. Exercises the exact production parse path (the same
     * [parseRawDescriptors] the scanner uses) — no reimplementation.
     */
    @VisibleForTesting
    internal fun parseEndpointControlsForTest(raw: ByteArray): List<ParsedEndpointControl> {
        val parsed = parseRawDescriptors(raw)
        return parsed.formats.map { (key, fmt) ->
            ParsedEndpointControl(
                interfaceNumber = key.interfaceNumber,
                alternateSetting = key.altSetting,
                endpointSamplingFreqControl = fmt.endpointSamplingFreqControl,
                continuousRange = fmt.continuousRange,
                pitchControl = fmt.endpointPitchControl,
                terminalType = resolveSinkTerminalType(
                    parsed.terminalLinks[key],
                    parsed.outputTerminalTypes,
                    parsed.unitSources,
                ),
            )
        }
    }

    /**
     * Test-seam projection of the Phase-1 UAC2 clock topology + Clock Validity Control
     * witness. Exercises the exact production parse
     * path ([parseRawDescriptors]) — no reimplementation — and returns the REAL
     * [ClockTopology] built by the same [ParseResult.toClockTopology] the production
     * `assemble()` site calls, plus the per-entity [ParseResult.clockValidityControls] map.
     * Tests drive `ClockTopologyResolver.resolve(terminalLink, topology)` against this
     * real topology, then resolve presence via the real [resolveClockValidityControl] —
     * never a hand-built [ClockTopology] or a hand-copied resolution expression — mirroring
     * the production resolution without requiring [UsbDevice] / [UsbDeviceConnection].
     */
    @VisibleForTesting
    internal data class ClockValidityParseForTest(
        val topology: ClockTopology,
        val clockValidityControls: Map<Int, ControlPresence>,
        val logLines: List<String>,
    )

    @VisibleForTesting
    internal fun parseClockValidityForTest(raw: ByteArray): ClockValidityParseForTest {
        val logLines = mutableListOf<String>()
        currentLogLines.set(logLines)
        try {
            val parsed = parseRawDescriptors(raw)
            return ClockValidityParseForTest(
                topology = parsed.toClockTopology(),
                clockValidityControls = parsed.clockValidityControls,
                logLines = logLines,
            )
        } finally {
            currentLogLines.remove()
        }
    }

    /**
     * Test-seam projection of the HVC witness outcome, mirroring the subset of
     * [ScannerResult]'s HVC fields the test suite asserts against.
     */
    @VisibleForTesting
    internal data class HvcWitnessForTestResult(
        val capability: HvcCapability?,
        val range: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange?,
        val witnessSource: HvcWitnessSource,
        val logLines: List<String>,
    )

    /**
     * Test seam for the HVC witness-first / remember-as-fallback wiring at [DescriptorScanner.scan]'s
     * HVC classification block.
     *
     * Exercises the full witness-completed / witness-incomplete dispatch without requiring
     * [android.hardware.usb.UsbDevice] or [android.hardware.usb.UsbDeviceConnection] — callers
     * inject [store] and [controlTransferFn] directly (same injection model as [HvcClassifier]'s
     * own test constructor).
     *
     * **Witness-completed arm:** [HvcClassifier.classify] is invoked via [controlTransferFn] on
     * EVERY call (no load-first short-circuit). When [HvcClassifier.witnessIncomplete] is false,
     * the returned verdict is authoritative and is persisted via [store.saveCapability]
     * (+ [store.writeRange] when usable and a range was resolved). [store.loadCapability] is
     * never consulted on this arm. The log line `"HVC verdict witnessed live and saved to memory"`
     * is emitted.
     *
     * **Witness-incomplete arm:** when [HvcClassifier.witnessIncomplete] is true, [store.loadCapability]
     * (+ [store.loadRange]) is consulted as last-known-good; nothing is persisted. No stored
     * entry → HVC_ABSENT with witness source LIVE — this attach's own conservative outcome,
     * not a fallback (the disclosure governs remembered values only). The log line
     * `"HVC witness incomplete"` is emitted.
     *
     * **Thrown-witness arm:** isomorphic with [DescriptorScanner.scan]'s outer
     * `catch (e: Exception)` — a scripted [controlTransferFn] or classifier failure that
     * throws mid-classify is treated as an incomplete witness, falling back to memory the
     * same as [HvcClassifier.witnessIncomplete]. Before the fallback lookup, any
     * partially-populated fuId/range from an aborted witness-completed attempt is discarded
     * (no stale-populated fields alongside a fallback/HVC_ABSENT verdict).
     *
     * Returns the final [HvcCapability] verdict (or null when the AC interface precondition
     * is not met), the resolved range, the witness source, and the accumulated log lines,
     * mirroring [ScannerResult.hvcCapability] / [ScannerResult.hvcVolumeRange] /
     * [ScannerResult.hvcWitnessSource] / [ScannerResult.logLines] for the HVC segment.
     *
     * **Suspend function:** declared `suspend` so [store.loadCapability] / [store.saveCapability]
     * can be called directly without `runBlocking`, enabling clean invocation from [runTest] with
     * a [kotlinx.coroutines.test.StandardTestDispatcher] (avoids nested-runBlocking deadlock).
     *
     * @param store                       Injectable [HvcQuirksStore] (use the test constructor to
     *                                    back it with [PreferenceDataStoreFactory.createWithPath]).
     * @param rawDescriptors              Raw USB descriptor bytes; must satisfy AC precondition
     *                                    ([audioControlInterfaceNumber] >= 0, [audioSpecVersion] != 0).
     * @param vendorId                    USB VID.
     * @param productId                   USB PID.
     * @param bcdDevice                   bcdDevice field from the USB device descriptor.
     * @param audioSpecVersion            AC HEADER bcdADC (0x0100 UAC1, 0x0200 UAC2).
     * @param audioControlInterfaceNumber AC interface number from Phase 1 parse.
     * @param controlTransferFn           Scripted fake or sentinel; signature matches
     *                                    [android.hardware.usb.UsbDeviceConnection.controlTransfer].
     *                                    May throw to exercise the thrown-witness arm.
     */
    @VisibleForTesting
    internal suspend fun classifyHvcForTest(
        store: HvcQuirksStore,
        rawDescriptors: ByteArray,
        vendorId: Int,
        productId: Int,
        bcdDevice: Int,
        audioSpecVersion: Int,
        audioControlInterfaceNumber: Int,
        controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int,
    ): HvcWitnessForTestResult {
        val logLines = mutableListOf<String>()
        val log: (String) -> Unit = { line ->
            Log.i(TAG, line)
            logLines.add(line)
        }

        if (audioControlInterfaceNumber < 0 || audioSpecVersion == 0) {
            log("classifyHvcForTest: HVC classification skipped — " +
                "acInterface=$audioControlInterfaceNumber " +
                "specVersion=0x${audioSpecVersion.toString(16)}")
            return HvcWitnessForTestResult(null, null, HvcWitnessSource.LIVE, logLines)
        }

        // Mutable locals mirroring DescriptorScanner.scan's hvcFuId/hvcAcInterfaceNumber/
        // hvcVolumeRange/hvcWitnessSource — so the catch arm below can reset them exactly as
        // production does.
        var range: com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange? = null
        var witnessSource: HvcWitnessSource = HvcWitnessSource.LIVE

        return try {
            // Witness on every call — no load-first short-circuit.
            val classifier = HvcClassifier(
                rawDescriptors              = rawDescriptors,
                audioSpecVersion            = audioSpecVersion,
                audioControlInterfaceNumber = audioControlInterfaceNumber,
                controlTransferFn           = controlTransferFn,
                logFn                       = log,
            )
            val verdict = classifier.classify()

            if (!classifier.witnessIncomplete) {
                // Witness-completed arm: authoritative, persist, never consult memory.
                range = if (verdict.isUsable) classifier.resolvedRange else null
                store.saveCapability(
                    vendorId   = vendorId,
                    productId  = productId,
                    bcdDevice  = bcdDevice,
                    capability = verdict,
                    fuId       = if (verdict.isUsable) classifier.resolvedFuId else null,
                )
                if (range != null) {
                    store.writeRange(vendorId, productId, bcdDevice, range!!)
                }
                log("scan: HVC verdict witnessed live and saved to memory: $verdict " +
                    "(vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                    "bcdDevice=0x${bcdDevice.toString(16)})")
                HvcWitnessForTestResult(verdict, range, HvcWitnessSource.LIVE, logLines)
            } else {
                // Witness-incomplete arm: consult memory as last-known-good.
                val rememberedEntry = store.loadCapability(vendorId, productId, bcdDevice)
                if (rememberedEntry == null) {
                    // No memory consulted → this attach's own conservative outcome, not a
                    // fallback; the disclosure line must not render (isomorphic with production).
                    log("scan: HVC witness incomplete and no remembered verdict — defaulting " +
                        "HVC_ABSENT (vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                        "bcdDevice=0x${bcdDevice.toString(16)})")
                    HvcWitnessForTestResult(HvcCapability.HVC_ABSENT, null, HvcWitnessSource.LIVE, logLines)
                } else {
                    witnessSource = HvcWitnessSource.MEMORY_FALLBACK
                    range = if (rememberedEntry.capability.isUsable) {
                        store.loadRange(vendorId, productId, bcdDevice)
                    } else {
                        null
                    }
                    log("scan: HVC witness incomplete — falling back to remembered verdict: " +
                        "${rememberedEntry.capability} fuId=${rememberedEntry.fuId} " +
                        "(vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)} " +
                        "bcdDevice=0x${bcdDevice.toString(16)})")
                    HvcWitnessForTestResult(rememberedEntry.capability, range, witnessSource, logLines)
                }
            }
        } catch (e: Exception) {
            // Thrown witness (e.g. an exception inside classify()) is itself an incomplete
            // witness — fall back to memory the same as classifier.witnessIncomplete, rather
            // than collapsing straight to HVC_ABSENT (which would discard a
            // previously-witnessed verdict on a transient exception). Isomorphic with
            // DescriptorScanner.scan's outer catch arm.
            log("classifyHvcForTest: HVC classification threw — ${e.message}; falling back to memory")

            // A live witness can complete usable (range populated in the
            // witness-completed arm above) and THEN a persist call throws — reset before the
            // fallback lookup so this never returns capability=HVC_ABSENT/remembered-verdict
            // alongside a stale-populated range from the aborted attempt.
            range = null
            witnessSource = HvcWitnessSource.LIVE

            val rememberedEntry = try {
                store.loadCapability(vendorId, productId, bcdDevice)
            } catch (inner: Exception) {
                log("classifyHvcForTest: HVC fallback lookup also failed — ${inner.message}")
                null
            }
            if (rememberedEntry != null) {
                witnessSource = HvcWitnessSource.MEMORY_FALLBACK
                range = if (rememberedEntry.capability.isUsable) {
                    try {
                        store.loadRange(vendorId, productId, bcdDevice)
                    } catch (inner: Exception) {
                        null
                    }
                } else {
                    null
                }
                HvcWitnessForTestResult(rememberedEntry.capability, range, witnessSource, logLines)
            } else {
                // No memory consulted → this attach's own conservative outcome, not a
                // fallback; the disclosure line must not render. witnessSource stays LIVE.
                HvcWitnessForTestResult(HvcCapability.HVC_ABSENT, null, witnessSource, logLines)
            }
        }
    }


    private fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF

    private fun ByteArray.u16Le(offset: Int): Int =
        u8(offset) or (u8(offset + 1) shl 8)

    private fun ByteArray.u24Le(offset: Int): Int =
        u8(offset) or (u8(offset + 1) shl 8) or (u8(offset + 2) shl 16)

    private fun ByteArray.u32Le(offset: Int): Int =
        u8(offset) or (u8(offset + 1) shl 8) or (u8(offset + 2) shl 16) or (u8(offset + 3) shl 24)
}
