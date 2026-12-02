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

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.engine.usb.AcFunnel

/**
 * HVC classifier for a single USB device attach event.
 *
 * Executes the full Probe & Persist flow:
 * 1. Parse all Feature Unit (subtype 0x06) and Output Terminal (subtype 0x03)
 *    descriptors from the raw descriptor byte array.
 * 2. Reverse-path traverse from each playback Output Terminal to find the FU
 *    nearest the OT on that path.
 * 3. Parse the FU's channel model (UAC1 bitmask / UAC2 bit-pair).
 * 4. Issue GET RANGE (UAC2) or GET_MIN/MAX/RES (UAC1) control transfers for the
 *    Volume Control on the identified FU.
 * 5. Apply the clamp model and produce a final [HvcCapability] verdict.
 *
 * All USB control transfers are **one-shot at classification time** — not on the
 * audio path. Transfer results are logged per charter.E4.
 *
 * This class contains no policy; it classifies what the device advertises.
 *
 * **Witness completion:** [classify] keeps
 * returning [HvcCapability] with UNCHANGED verdict semantics — every input that produced a
 * given verdict before the witness change produces the same verdict after. [witnessIncomplete] is a
 * read-after-classify projection that additionally records whether the returned verdict rests
 * on a transport-level non-answer (claim failure, negative/short `controlTransfer`) rather
 * than a completed interrogation (including a completed witness of degeneracy). Callers
 * ([DescriptorScanner]) use it to decide whether [HvcQuirksStore] memory may be consulted as
 * a fallback — never to override a completed witness.
 *
 * **Injectable transport:** the primary constructor accepts
 * [controlTransferFn], [claimInterfaceFn], and [releaseInterfaceFn] callbacks in
 * place of hard-coupling to [UsbDeviceConnection]. Production callers use the
 * [HvcClassifier.from] factory which wires these to the real connection; tests
 * use the constructor directly with scripted fakes, enabling pure-JVM path-level
 * proof without Android USB framework classes.
 *
 * @param rawDescriptors              Raw USB descriptor bytes from [UsbDeviceConnection.rawDescriptors].
 * @param audioSpecVersion            AC HEADER bcdADC (0x0100 UAC1, 0x0200 UAC2).
 * @param audioControlInterfaceNumber AC interface number from Phase 1 parse.
 * @param controlTransferFn           Issues USB control transfers. Signature matches
 *                                    [UsbDeviceConnection.controlTransfer]:
 *                                    (requestType, request, value, index, buffer, length, timeout) → Int.
 * @param claimInterfaceFn            Claims the AC interface before transfers; receives
 *                                    (interfaceId, force) and returns success flag.
 *                                    Defaults to returning true for test convenience.
 * @param releaseInterfaceFn          Releases the AC interface after transfers; receives
 *                                    interfaceId. No-op default for test convenience.
 * @param logFn                       Routes HVC probe output into [DescriptorScanner.currentLogLines]
 *                                    alongside the rest of the scan output, so diagnostic exports
 *                                    include HVC transfer detail. Each line is ALSO emitted
 *                                    to Logcat. Default no-op for callers that don't need accumulation.
 */
@VisibleForTesting
internal class HvcClassifier(
    private val rawDescriptors: ByteArray,
    private val audioSpecVersion: Int,
    private val audioControlInterfaceNumber: Int,
    private val controlTransferFn: (Int, Int, Int, Int, ByteArray, Int, Int) -> Int,
    private val claimInterfaceFn: (Int, Boolean) -> Boolean = { _, _ -> true },
    private val releaseInterfaceFn: (Int) -> Unit = {},
    private val logFn: (String) -> Unit = {},
    /**
     * funnel [validateVolumeRange]'s AC-interface
     * claim bracket through
     * [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager.runOnAc].
     * Defaults to [AcFunnel.PASSTHROUGH] for direct-construction JVM tests; production
     * (via [from]) always receives the real funnel.
     */
    private val runOnAcFn: AcFunnel = AcFunnel.PASSTHROUGH,
) {

    companion object {
        private const val TAG = "HvcClassifier"

        /**
         * Production factory — wires [controlTransferFn], [claimInterfaceFn], and
         * [releaseInterfaceFn] to the real [UsbDeviceConnection] and [UsbDevice].
         *
         * @param device       The attached USB device (used to look up [UsbInterface] for claim).
         * @param connection   The open USB device connection.
         * @param rawDescriptors  From [UsbDeviceConnection.rawDescriptors] (guaranteed non-null
         *                        at call site in [DescriptorScanner.scan]).
         * @param audioSpecVersion            AC HEADER bcdADC.
         * @param audioControlInterfaceNumber AC interface number from Phase 1 parse.
         * @param logFn        Log routing callback; default no-op.
         */
        fun from(
            device: UsbDevice,
            connection: UsbDeviceConnection,
            rawDescriptors: ByteArray,
            audioSpecVersion: Int,
            audioControlInterfaceNumber: Int,
            logFn: (String) -> Unit = {},
            runOnAc: AcFunnel = AcFunnel.PASSTHROUGH,
        ): HvcClassifier = HvcClassifier(
            rawDescriptors              = rawDescriptors,
            audioSpecVersion            = audioSpecVersion,
            audioControlInterfaceNumber = audioControlInterfaceNumber,
            controlTransferFn           = { rt, req, v, idx, buf, len, to ->
                connection.controlTransfer(rt, req, v, idx, buf, len, to)
            },
            claimInterfaceFn            = { ifaceId, force ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.claimInterface(iface, force) else false
            },
            releaseInterfaceFn          = { ifaceId ->
                val iface = (0 until device.interfaceCount)
                    .map { device.getInterface(it) }
                    .firstOrNull { it.id == ifaceId }
                if (iface != null) connection.releaseInterface(iface)
            },
            logFn                       = logFn,
            runOnAcFn                   = runOnAc,
        )

        // Audio Control CS_INTERFACE subtypes
        private const val CS_AC_OUTPUT_TERMINAL = 0x03
        private const val FEATURE_UNIT_SUBTYPE   = 0x06  // same value UAC1 + UAC2

        // USB descriptor type
        private const val USB_DT_CS_INTERFACE = 0x24

        // Request type for GET requests (device→host, class, interface)
        private const val BM_REQUEST_TYPE_IN: Int = 0xA1

        // UAC2 GET RANGE
        private const val UAC2_GET_RANGE: Int = 0x02
        // UAC1 GET_MIN / GET_MAX / GET_RES
        private const val UAC1_GET_MIN: Int = 0x82
        private const val UAC1_GET_MAX: Int = 0x83
        private const val UAC1_GET_RES: Int = 0x84

        // Volume Control Selector (wValue high byte)
        private const val VOLUME_CS: Int = 0x02

        // Channel selector: master = 0x00, left = 0x01, right = 0x02
        private const val CHANNEL_MASTER: Int = 0x00

        // Control transfer timeout — bounded, non-audio-path
        private const val CONTROL_TRANSFER_TIMEOUT_MS: Int = 250

        private const val UAC2_SPEC_VERSION = 0x0200
    }


    /**
     * The Feature Unit entity ID resolved by [classify] during reverse-path traversal
     * ([findNearestPlaybackFu]).
     *
     * Populated when [classify] reaches a non-null FU on the playback Output Terminal
     * path. Null in all early-exit paths (no OTs, no FU on path, null channel model,
     * no Volume Control bits). Callers must read this AFTER [classify] returns.
     *
     * Used by [DescriptorScanner] to populate [ScannerResult.hvcFuId] for transport
     * SET_CUR wIndex construction.
     *
     * No classification logic is altered by this field — it is a read-after-classify
     * projection of work the classifier already performed.
     */
    internal var resolvedFuId: Int? = null
        private set

    /**
     * The validated dB range of the resolved FU's Volume Control, captured by
     * [validateVolumeRange] from the UAC1 GET_MIN/MAX/RES sequence or the UAC2 GET RANGE
     * triplet. Carried out of [classify] so [DescriptorScanner] can populate
     * [ScannerResult.hvcVolumeRange] for the dispatch-time clamp + grid snap
     *
     * Null when:
     * - classify() did not reach the range-validation step (early exits at OT / FU / channel-model).
     * - validateVolumeRange returned false (degenerate triplet, claim failure, short response).
     *
     * Pure projection — no classification logic changes.
     */
    internal var resolvedRange: HvcVolumeRange? = null
        private set

    /**
     * True iff the [HvcCapability] verdict returned by the most recent [classify] call rests
     * on an incomplete interrogation — a transport-level failure, never a completed witness.
     *
     * Widens the classifier's contract so
     * [DescriptorScanner] can distinguish "the wire answered and the answer was degenerate"
     * (a completed witness, [HvcCapability.HVC_DEGENERATE] earned on its own merits) from
     * "the wire never answered" (claim failure, negative/short `controlTransfer`, or a thrown
     * transfer) — the latter alone is fallback-eligible against [HvcQuirksStore] memory.
     *
     * **Semantic boundary (pinned):** `true` iff the returned verdict rests on
     * claim failure or a [RangeQueryResult.TRANSFER_FAILED] outcome. `false` for:
     * - all descriptor-structural verdicts (parse steps 1-3 — static bytes, cannot flake);
     * - [RangeQueryResult.RESPONSE_REJECTED] outcomes (a complete, well-formed-length response
     *   that [HvcVolumeRange.fromRaw]'s rejection set refused — a completed witness of
     *   degeneracy, not a transport failure);
     * - all successful ([RangeQueryResult.Witnessed]) classifications.
     *
     * Populated by [classify] before it returns; read-after-classify projection in the
     * established [resolvedFuId] / [resolvedRange] idiom. No classification verdict logic is
     * altered by this field — [classify] keeps returning exactly the same [HvcCapability] for
     * every input as before the witness change.
     */
    internal var witnessIncomplete: Boolean = false
        private set


    /**
     * Tri-state result of a single-channel range query ([queryRangeUac1] / [queryRangeUac2]),
     * replacing the previous `HvcVolumeRange?` return. Widens the contract so the caller can
     * distinguish a completed witness of degeneracy from a transport-level non-answer.
     *
     */
    private sealed interface RangeQueryResult {
        /** Well-formed response, accepted by [HvcVolumeRange.fromRaw]. A completed witness. */
        data class Witnessed(val range: HvcVolumeRange) : RangeQueryResult

        /**
         * A complete, well-formed-length response was parsed but [HvcVolumeRange.fromRaw]'s
         * rejection set refused it (degenerate triplet: inverted, zero-span, non-sentinel
         * span < wRES, or sentinel-clamp with no usable range above silence). A completed
         * witness of degeneracy — never fallback-eligible.
         */
        object ResponseRejected : RangeQueryResult

        /**
         * `controlTransfer` returned negative or a short/insufficient byte count. Android's
         * USB API cannot distinguish a genuine STALL from a transport error — both land here
         * by necessity. Fallback-eligible: the interrogation did not complete.
         */
        object TransferFailed : RangeQueryResult
    }


    /** Parsed Output Terminal — retains bSourceID for reverse-path traversal. */
    private data class ParsedOutputTerminal(
        val unitId: Int,
        val terminalType: Int,
        val bSourceId: Int,
    )

    /** Parsed Feature Unit — retains position in raw array for re-parse. */
    private data class ParsedFeatureUnit(
        val unitId: Int,
        val bSourceId: Int,
        val offset: Int,
        val length: Int,
    )

    /**
     * Run the full classification for the attached device.
     *
     * Returns [HvcCapability.HVC_ABSENT] on any structural failure that prevents
     * classification from reaching the range-validation step.
     *
     * This method issues USB control transfers via [controlTransferFn]; call it on
     * a non-audio thread (or inject a synchronous scripted fake in tests).
     */
    fun classify(): HvcCapability {
        val startMsg = "classify: starting HVC classification — " +
            "audioSpecVersion=0x${audioSpecVersion.toString(16)} " +
            "acInterface=$audioControlInterfaceNumber"
        Log.i(TAG, startMsg); logFn(startMsg)

        // reset the projection for this classify() run. Descriptor-
        // structural early exits below (steps 1-3, static bytes) never set it true — they
        // fall through to the `return` statements with witnessIncomplete still false.
        witnessIncomplete = false

        val isUac2 = audioSpecVersion >= UAC2_SPEC_VERSION

        // Step 1: parse FUs and OTs from raw descriptor bytes
        val outputTerminals = mutableListOf<ParsedOutputTerminal>()
        val featureUnits    = mutableMapOf<Int, ParsedFeatureUnit>() // keyed by unitId

        parseAcDescriptors(outputTerminals, featureUnits)

        val parsedMsg = "classify: parsed ${outputTerminals.size} output terminal(s), " +
            "${featureUnits.size} feature unit(s)"
        Log.i(TAG, parsedMsg); logFn(parsedMsg)

        if (outputTerminals.isEmpty()) {
            val msg = "WARN: classify: no output terminals found — HVC_ABSENT"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return HvcCapability.HVC_ABSENT
        }

        // Step 2: find the FU nearest to a playback OT by reverse-path traversal
        val nearestFu = findNearestPlaybackFu(outputTerminals, featureUnits)
        if (nearestFu == null) {
            val msg = "WARN: classify: no FU on playback OT reverse path — HVC_ABSENT"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return HvcCapability.HVC_ABSENT
        }

        val fuMsg = "classify: nearest playback FU unitId=${nearestFu.unitId} " +
            "bSourceId=${nearestFu.bSourceId}"
        Log.i(TAG, fuMsg); logFn(fuMsg)

        // Record the resolved FU id so callers can read it after classify() returns.
        // This is a pure projection — no classification logic is changed.
        resolvedFuId = nearestFu.unitId

        // Step 3: parse channel model from descriptor bytes
        val channelModel = if (isUac2) {
            FeatureUnitParser.parseUac2(rawDescriptors, nearestFu.offset, nearestFu.length)
        } else {
            FeatureUnitParser.parseUac1(rawDescriptors, nearestFu.offset, nearestFu.length)
        }

        if (channelModel == null) {
            val msg = "WARN: classify: FU descriptor parse returned null — HVC_ABSENT"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return HvcCapability.HVC_ABSENT
        }

        val modelMsg = "classify: channel model — " +
            "masterPresent=${channelModel.masterPresent} " +
            "perChannelCount=${channelModel.perChannelCount}"
        Log.i(TAG, modelMsg); logFn(modelMsg)

        val preRangeCapability = channelModel.toCapabilityPreRange()
        if (!preRangeCapability.isUsable) {
            // No Volume Control bits set at all
            val msg = "classify: no Volume Control bits — HVC_ABSENT"
            Log.i(TAG, msg); logFn(msg)
            return HvcCapability.HVC_ABSENT
        }

        // Step 4: range validation via GET transfer.
        // Pass preRangeCapability so validateVolumeRange queries
        // exactly the channels that dispatch will write.
        // The whole claim→transfer(s)→release bracket
        // funnels through runOnAcFn. Worst case: a
        // UAC1 device on the PER_CHANNEL/BOTH path queries ch1 AND ch2, each via
        // queryRangeUac1's THREE sequential 250ms transfers (GET_MIN/MAX/RES) = 6×250 =
        // 1500ms, not the 4 the prior comment assumed. Pinned to 2000ms (1500ms + claim/
        // release + margin). A shorter value would spuriously time a legitimately-slow but
        // valid UAC1 responder into onUnavailable=false → false HVC_DEGENERATE.
        val rangeValid = runOnAcFn.run(
            timeoutMs = 2000L,
            onUnavailable = {
                // AC-funnel unavailability
                // (timeout / rejection) is NOT a device verdict — the range interrogation never
                // reached the wire. Mark the witness incomplete so this DEGENERATE falls to the
                // memory-fallback arm
                // instead of being persisted as an authoritative live witness. Mirrors the
                // transport-incompletion arms inside validateVolumeRange (claim failure ->
                // witnessIncomplete = true, :647). This is the fifth funnel family; the four
                // Uac2 pre-open sites received the analogous diagnostic-truth flag.
                val msg = "WARN: classify: range validation AC-funnel unavailable — " +
                    "witness incomplete (not a device verdict), consulting memory"
                Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                witnessIncomplete = true
                false
            },
        ) {
            validateVolumeRange(
                fuId               = nearestFu.unitId,
                isUac2             = isUac2,
                preRangeCapability = preRangeCapability,
                logFn              = logFn,
            )
        }

        if (!rangeValid) {
            val msg = "WARN: classify: range validation failed — HVC_DEGENERATE"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return HvcCapability.HVC_DEGENERATE
        }

        val doneMsg = "classify: classification = $preRangeCapability"
        Log.i(TAG, doneMsg); logFn(doneMsg)
        return preRangeCapability
    }


    /**
     * Scan the raw descriptor stream for Feature Unit (0x06) and Output Terminal (0x03)
     * CS_INTERFACE descriptors belonging to the **first** Audio Control interface.
     *
     * **First-AC-wins guard (mirrors [DescriptorScanner.parseRawDescriptors] `acParsed`):**
     * Once a standard interface descriptor (type 0x04) announces an Audio Control interface
     * (`bInterfaceClass=0x01`, `bInterfaceSubclass=0x01`), subsequent CS_INTERFACE descriptors
     * are attributed to that AC interface. If a SECOND Audio Control interface descriptor is
     * encountered later (e.g. a duplicate-config device),
     * parsing stops collecting FUs/OTs to prevent binding to capture-side Feature Units on
     * combined audio+mic dongles. This is the same guard as [DescriptorScanner]'s `acParsed`.
     */
    private fun parseAcDescriptors(
        outputTerminals: MutableList<ParsedOutputTerminal>,
        featureUnits: MutableMap<Int, ParsedFeatureUnit>,
    ) {
        // Standard USB descriptor types used for interface boundary detection
        val usbDtInterface: Int = 0x04
        val usbClassAudio: Int = 0x01
        val usbSubclassAudioControl: Int = 0x01

        var offset = 0
        var acParsed = false        // first AC interface has been encountered
        var skipDescriptors = false // true after a second AC interface is seen

        while (offset + 1 < rawDescriptors.size) {
            val length = rawDescriptors.u8(offset)
            if (length < 2 || offset + length > rawDescriptors.size) break

            val descType = rawDescriptors.u8(offset + 1)

            // Track interface boundaries via standard interface descriptors (type 0x04)
            if (descType == usbDtInterface && length >= 9) {
                val iClass    = rawDescriptors.u8(offset + 5)
                val iSubclass = rawDescriptors.u8(offset + 6)
                val isAc = iClass == usbClassAudio && iSubclass == usbSubclassAudioControl

                if (isAc) {
                    if (!acParsed) {
                        // First AC interface: enter collection mode
                        acParsed = true
                        Log.i(TAG, "parseAcDescriptors: first AC interface at offset=$offset")
                        logFn("parseAcDescriptors: first AC interface at offset=$offset")
                    } else {
                        // Second or later AC interface: stop collecting to avoid binding
                        // to capture-side FUs on combined audio+mic dongles.
                        skipDescriptors = true
                        Log.w(TAG, "parseAcDescriptors: duplicate AC interface at offset=$offset — " +
                            "ignoring subsequent CS_INTERFACE descriptors")
                        logFn("WARN: parseAcDescriptors: duplicate AC interface at offset=$offset — " +
                            "ignoring subsequent CS_INTERFACE descriptors")
                    }
                }
            }

            if (descType == USB_DT_CS_INTERFACE && length >= 3 && !skipDescriptors) {
                val subtype = rawDescriptors.u8(offset + 2)

                when (subtype) {
                    CS_AC_OUTPUT_TERMINAL -> {
                        parseOutputTerminal(rawDescriptors, offset, length)?.let {
                            outputTerminals.add(it)
                        }
                    }
                    FEATURE_UNIT_SUBTYPE -> {
                        parseFeatureUnitHeader(rawDescriptors, offset, length)?.let {
                            featureUnits[it.unitId] = it
                        }
                    }
                }
            }

            offset += length
        }
    }

    /** Parses the bTerminalType + bSourceID from an Output Terminal descriptor. */
    private fun parseOutputTerminal(raw: ByteArray, offset: Int, length: Int): ParsedOutputTerminal? {
        // UAC1 OT: bLength(1)+bDescriptorType(1)+subtype(1)+bTerminalID(1)+
        //          wTerminalType(2)+bAssocTerminal(1)+bSourceID(1) = 8 minimum
        // UAC2 OT: same layout at these offsets (bClockSourceID is at offset+7 for UAC2)
        if (length < 8) return null
        val unitId       = raw.u8(offset + 3)
        val termTypeLo   = raw.u8(offset + 4)
        val termTypeHi   = raw.u8(offset + 5)
        val terminalType = termTypeLo or (termTypeHi shl 8)
        val bSourceId    = raw.u8(offset + 7)
        return ParsedOutputTerminal(
            unitId       = unitId,
            terminalType = terminalType,
            bSourceId    = bSourceId,
        )
    }

    /**
     * Parses just the header fields of a Feature Unit to build [ParsedFeatureUnit].
     * The full descriptor bytes are referenced by offset/length for later parsing.
     */
    private fun parseFeatureUnitHeader(raw: ByteArray, offset: Int, length: Int): ParsedFeatureUnit? {
        // Minimum valid FU: bLength(1)+bDescriptorType(1)+subtype(1)+bUnitID(1)+bSourceID(1)+
        //                   bControlSize(1) [UAC1] or bNrChannels(1) [UAC2] + 1 bmaControls byte
        if (length < 7) return null
        val unitId    = raw.u8(offset + 3)
        val bSourceId = raw.u8(offset + 4)
        return ParsedFeatureUnit(
            unitId    = unitId,
            bSourceId = bSourceId,
            offset    = offset,
            length    = length,
        )
    }


    /**
     * From the set of Output Terminals, find a playback OT (0x03xx terminal type)
     * and traverse backward via bSourceID to locate the Feature Unit nearest that OT.
     *
     * "Nearest the OT" = the first unit ID encountered when walking bSourceID backward
     * from the OT that is a Feature Unit. This resolves chained-FU + MixerUnit ambiguity
     * by consistently choosing the downstream FU (closest to the speaker).
     *
     * Returns null if no playback OT is found or if none of the playback OT paths
     * lead to a Feature Unit within the parsed unit graph.
     */
    private fun findNearestPlaybackFu(
        outputTerminals: List<ParsedOutputTerminal>,
        featureUnits: Map<Int, ParsedFeatureUnit>,
    ): ParsedFeatureUnit? {
        val playbackOts = outputTerminals.filter {
            FeatureUnitParser.isPlaybackOutputTerminal(it.terminalType)
        }

        Log.i(TAG, "findNearestPlaybackFu: ${playbackOts.size} playback OT(s) — " +
            playbackOts.map { "id=${it.unitId} type=0x${it.terminalType.toString(16)}" })

        for (ot in playbackOts) {
            // Walk backward; cap at 16 hops to prevent infinite loop on malformed topology
            var currentSourceId = ot.bSourceId
            var hops = 0
            while (hops < 16) {
                val fu = featureUnits[currentSourceId]
                if (fu != null) {
                    Log.i(TAG, "findNearestPlaybackFu: found FU id=${fu.unitId} " +
                        "at hop=$hops from OT id=${ot.unitId}")
                    return fu
                }
                // Not a FU — try to follow this unit's own bSourceID if it appears elsewhere
                // (handles MixerUnit, ProcessingUnit, etc. — we only need to skip them)
                // For non-FU units we don't have a parsed bSourceID table; we stop here.
                // This is conservative: if a MixerUnit sits between the FU and OT, the FU
                // is still captured in the featureUnits map and we will not reach it by
                // following bSourceID past the Mixer. The design explicitly resolves
                // this by choosing the FU "nearest the Output Terminal on that path," which
                // is the first FU encountered walking backward from the OT — so we only
                // follow bSourceID one step to the immediate predecessor.
                break
            }
        }

        // Extended traversal: try second-hop (OT → intermediate → FU)
        // Build a minimal unit-to-source map from FU headers for traversal.
        val unitToSource = featureUnits.values.associate { it.unitId to it.bSourceId }

        for (ot in playbackOts) {
            val result = traverseToFu(ot.bSourceId, featureUnits, unitToSource, maxHops = 8)
            if (result != null) return result
        }

        return null
    }

    /**
     * Recursive reverse-path traversal from [startSourceId] through the unit graph,
     * returning the first [ParsedFeatureUnit] encountered or null if none found within
     * [maxHops].
     */
    private fun traverseToFu(
        startSourceId: Int,
        featureUnits: Map<Int, ParsedFeatureUnit>,
        unitToSource: Map<Int, Int>,
        maxHops: Int,
    ): ParsedFeatureUnit? {
        var current = startSourceId
        var hops = 0
        val visited = mutableSetOf<Int>()
        while (hops < maxHops && current !in visited) {
            visited.add(current)
            val fu = featureUnits[current]
            if (fu != null) return fu
            current = unitToSource[current] ?: return null
            hops++
        }
        return null
    }

    // -----------------------------------------------------------------------
    // Phase C: GET range validation
    // -----------------------------------------------------------------------

    /**
     * Issue volume range GET request(s) for the identified Feature Unit and validate
     * the result against the rejection set + clamp model.
     *
     * Returns true if the FU has at least one usable volume position; false if degenerate.
     * On success, [resolvedRange] is set to the validated range (intersection for per-channel
     * dispatch; single range for master dispatch).
     *
     * **Query strategy:** [preRangeCapability] governs
     * which channels are queried — matching exactly what dispatch will write:
     * - MASTER → query channel 0x00 only (single range).
     * - PER_CHANNEL / BOTH → query channel 0x01 AND channel 0x02, then store the
     *   conservative intersection so every written channel is clamped to its own valid grid.
     *
     * The AC interface is claimed once before all transfers and released in `finally`.
     *
     * **[witnessIncomplete] semantics.** Every return path below sets
     * [witnessIncomplete] before returning: `true` only when the returned verdict
     * rests on a claim failure or a [RangeQueryResult.TransferFailed] outcome that this
     * function could not route around; `false` when the verdict rests on a
     * [RangeQueryResult.ResponseRejected] (a completed witness of degeneracy) or on a
     * [RangeQueryResult.Witnessed] range (success). Every existing verdict outcome (return
     * value true/false) is UNCHANGED — only the incompleteness projection is new.
     *
     * @param fuId               Feature Unit entity ID (for wIndex high byte).
     * @param isUac2             Determines request shape (GET RANGE vs GET_MIN/GET_MAX/GET_RES).
     * @param preRangeCapability Pre-range capability derived from [HvcChannelModel.toCapabilityPreRange].
     * @param logFn              Log callback routing into [DescriptorScanner.currentLogLines].
     */
    private fun validateVolumeRange(
        fuId: Int,
        isUac2: Boolean,
        preRangeCapability: HvcCapability,
        logFn: (String) -> Unit,
    ): Boolean {
        // wIndex is the same for all channel queries on this FU
        val wIndex = (fuId shl 8) or audioControlInterfaceNumber

        // Claim the AC interface once before all class-specific control transfers.
        val claimed = claimInterfaceFn(audioControlInterfaceNumber, /* force = */ true)
        val claimMsg = "validateVolumeRange: claimInterface($audioControlInterfaceNumber) = $claimed"
        Log.i(TAG, claimMsg); logFn(claimMsg)

        if (!claimed) {
            val msg = "WARN: validateVolumeRange: claimInterface failed — HVC_DEGENERATE"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            // claim failure is transport-level incompletion — the interrogation never
            // began. Fallback-eligible.
            witnessIncomplete = true
            return false
        }

        return try {
            // Determine query strategy from the pre-range capability.
            val queryPerChannel = preRangeCapability == HvcCapability.HVC_CAPABLE_PER_CHANNEL ||
                preRangeCapability == HvcCapability.HVC_CAPABLE_BOTH

            if (queryPerChannel) {
                // Query both ch1 (left, 0x01) and ch2 (right, 0x02) — the channels
                // dispatch writes for PER_CHANNEL and BOTH. Store their intersection.
                val wValueCh1 = (VOLUME_CS shl 8) or 0x01
                val wValueCh2 = (VOLUME_CS shl 8) or 0x02

                val resultCh1: RangeQueryResult = if (isUac2) {
                    queryRangeUac2(wValueCh1, wIndex, fuId, channelSelector = 0x01, logFn)
                } else {
                    queryRangeUac1(wValueCh1, wIndex, fuId, channelSelector = 0x01, logFn)
                }

                val rangeCh1: HvcVolumeRange
                when (resultCh1) {
                    is RangeQueryResult.Witnessed -> rangeCh1 = resultCh1.range
                    RangeQueryResult.ResponseRejected -> {
                        // First-channel (ch1) response parsed but rejected — a completed
                        // witness of degeneracy. Same routing as TransferFailed below (no
                        // range to clamp against / master-fallback-for-BOTH), but NOT
                        // fallback-eligible: witnessIncomplete stays false on this branch.
                        if (preRangeCapability == HvcCapability.HVC_CAPABLE_BOTH) {
                            val fallbackMsg = "WARN: validateVolumeRange: BOTH ch1 range " +
                                "response rejected — falling back to master 0x00 range"
                            Log.w(TAG, fallbackMsg.removePrefix("WARN: ")); logFn(fallbackMsg)
                            return queryMasterFallbackForBoth(wIndex, fuId, isUac2, logFn)
                        } else {
                            val msg = "WARN: validateVolumeRange: ch1 range response " +
                                "rejected — HVC_DEGENERATE"
                            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                            witnessIncomplete = false
                            return false
                        }
                    }
                    RangeQueryResult.TransferFailed -> {
                        // First-channel (ch1) transport failure.
                        // For BOTH: a master channel exists — fall back to querying master 0x00
                        // to avoid regressing a real shipping cohort that answers
                        // master GET RANGE but STALLs per-channel.
                        // For PER_CHANNEL: no master exists; degrade immediately.
                        if (preRangeCapability == HvcCapability.HVC_CAPABLE_BOTH) {
                            val fallbackMsg = "WARN: validateVolumeRange: BOTH ch1 range query failed — " +
                                "falling back to master 0x00 range"
                            Log.w(TAG, fallbackMsg.removePrefix("WARN: ")); logFn(fallbackMsg)
                            return queryMasterFallbackForBoth(wIndex, fuId, isUac2, logFn)
                        } else {
                            // PER_CHANNEL: genuinely no range to clamp against; degrade.
                            val msg = "WARN: validateVolumeRange: ch1 range query failed — HVC_DEGENERATE"
                            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                            witnessIncomplete = true
                            return false
                        }
                    }
                }

                val resultCh2: RangeQueryResult = if (isUac2) {
                    queryRangeUac2(wValueCh2, wIndex, fuId, channelSelector = 0x02, logFn)
                } else {
                    queryRangeUac1(wValueCh2, wIndex, fuId, channelSelector = 0x02, logFn)
                }

                // ch2 failure (either transport failure or a rejected response) falls back to
                // ch1's range alone — never degrades. Because ch1 is a completed witness
                // (Witnessed above), the overall verdict rests on that completed witness, so
                // witnessIncomplete stays false regardless of ch2's outcome (the
                // RETURNED verdict governs, not every channel probed along the way).
                val rangeCh2: HvcVolumeRange? = when (resultCh2) {
                    is RangeQueryResult.Witnessed -> resultCh2.range
                    RangeQueryResult.ResponseRejected -> {
                        val msg = "WARN: validateVolumeRange: ch2 range response rejected; " +
                            "falling back to ch1 range (not degenerate)"
                        Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                        null
                    }
                    RangeQueryResult.TransferFailed -> {
                        val msg = "WARN: validateVolumeRange: ch2 range query failed; " +
                            "falling back to ch1 range (not degenerate)"
                        Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                        null
                    }
                }

                val finalRange: HvcVolumeRange = if (rangeCh2 == null) {
                    rangeCh1
                } else {
                    // Compute conservative intersection: widest usable floor, narrowest
                    // ceiling, coarsest step — guarantees every written channel is on-grid.
                    val intersectMin = maxOf(rangeCh1.usableMinDb, rangeCh2.usableMinDb)
                    val intersectMax = minOf(rangeCh1.maxDb, rangeCh2.maxDb)
                    val intersectRes = maxOf(rangeCh1.resDb, rangeCh2.resDb)

                    if (intersectMin >= intersectMax ||
                        intersectMax - intersectMin < intersectRes
                    ) {
                        // Empty OR sub-step intersection: the channels either don't overlap
                        // (min >= max) or overlap by less than one coarsened step
                        // (span < intersectRes → fewer than two usable positions). Both are
                        // degenerate as a volume control. Fall back to ch1's range; do NOT
                        // return HVC_DEGENERATE (would regress a working DAC over an exotic
                        // asymmetric range). The span < res arm is the direct-construction
                        // counterpart to HvcVolumeRange.fromRaw's non-sentinel span < wRES
                        // rejection
                        // completes the same principle at this second construction site.
                        val msg = "WARN: validateVolumeRange: ch1/ch2 range intersection " +
                            "empty or sub-step " +
                            "(ch1=[${rangeCh1.usableMinDb}..${rangeCh1.maxDb}] " +
                            "ch2=[${rangeCh2.usableMinDb}..${rangeCh2.maxDb}] " +
                            "res=$intersectRes); falling back to ch1 range"
                        Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                        rangeCh1
                    } else {
                        val intersection = HvcVolumeRange(
                            usableMinDb = intersectMin,
                            maxDb       = intersectMax,
                            resDb       = intersectRes,
                        )
                        val intersectMsg = "validateVolumeRange: intersection range " +
                            "[${intersection.usableMinDb} dB .. ${intersection.maxDb} dB] " +
                            "step=${intersection.resDb} dB — VALID"
                        Log.i(TAG, intersectMsg); logFn(intersectMsg)
                        intersection
                    }
                }

                resolvedRange = finalRange
                witnessIncomplete = false
                true
            } else {
                // MASTER-only: query channel 0x00.
                val wValueMaster = (VOLUME_CS shl 8) or CHANNEL_MASTER
                val resultMaster: RangeQueryResult = if (isUac2) {
                    queryRangeUac2(wValueMaster, wIndex, fuId, channelSelector = CHANNEL_MASTER, logFn)
                } else {
                    queryRangeUac1(wValueMaster, wIndex, fuId, channelSelector = CHANNEL_MASTER, logFn)
                }

                when (resultMaster) {
                    is RangeQueryResult.Witnessed -> {
                        resolvedRange = resultMaster.range
                        witnessIncomplete = false
                        true
                    }
                    RangeQueryResult.ResponseRejected -> {
                        val msg = "WARN: validateVolumeRange: master range response " +
                            "rejected — HVC_DEGENERATE"
                        Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                        witnessIncomplete = false
                        false
                    }
                    RangeQueryResult.TransferFailed -> {
                        val msg = "WARN: validateVolumeRange: master range query failed — HVC_DEGENERATE"
                        Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                        witnessIncomplete = true
                        false
                    }
                }
            }
        } finally {
            releaseInterfaceFn(audioControlInterfaceNumber)
            val releaseMsg = "validateVolumeRange: releaseInterface($audioControlInterfaceNumber)"
            Log.i(TAG, releaseMsg); logFn(releaseMsg)
        }
    }

    /**
     * BOTH-only master-channel (0x00) rescue query, shared by the ch1-TransferFailed and
     * ch1-ResponseRejected branches of [validateVolumeRange]. A BOTH
     * FU that answers master GET RANGE but not per-channel is still classified usable.
     *
     * The master query's own [RangeQueryResult] governs [witnessIncomplete] here — a
     * rejected master response is a completed witness (false); a failed master transfer is
     * incomplete (true), matching the MASTER-only path's semantics for the same outcome.
     */
    private fun queryMasterFallbackForBoth(
        wIndex: Int,
        fuId: Int,
        isUac2: Boolean,
        logFn: (String) -> Unit,
    ): Boolean {
        val wValueMaster = (VOLUME_CS shl 8) or CHANNEL_MASTER
        val resultMaster: RangeQueryResult = if (isUac2) {
            queryRangeUac2(wValueMaster, wIndex, fuId, channelSelector = CHANNEL_MASTER, logFn)
        } else {
            queryRangeUac1(wValueMaster, wIndex, fuId, channelSelector = CHANNEL_MASTER, logFn)
        }

        return when (resultMaster) {
            is RangeQueryResult.Witnessed -> {
                resolvedRange = resultMaster.range
                witnessIncomplete = false
                true
            }
            RangeQueryResult.ResponseRejected -> {
                val msg = "WARN: validateVolumeRange: BOTH master fallback response " +
                    "rejected — HVC_DEGENERATE"
                Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                witnessIncomplete = false
                false
            }
            RangeQueryResult.TransferFailed -> {
                val msg = "WARN: validateVolumeRange: BOTH master fallback range query " +
                    "also failed — HVC_DEGENERATE"
                Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                witnessIncomplete = true
                false
            }
        }
    }

    /**
     * UAC2 range query for a single [channelSelector]: issues one GET RANGE (bRequest=0x02)
     * and returns the tri-state [RangeQueryResult].
     *
     * Minimum valid response: 2 (wNumSubRanges header) + 6 (one triplet) = 8 bytes. A response
     * shorter than 8 bytes, or a negative `controlTransfer` result, is [RangeQueryResult.TransferFailed]
     * (Android's API returns only a negative count for both a genuine STALL and a transport
     * error — indistinguishable by necessity). A complete 8+-byte response that
     * [HvcVolumeRange.fromRaw] rejects is [RangeQueryResult.ResponseRejected] — a completed
     * witness of degeneracy, never fallback-eligible.
     *
     * The AC interface must already be claimed by the caller ([validateVolumeRange]).
     *
     * [logFn] routes log lines into [DescriptorScanner.currentLogLines] so that
     * HVC GET transfer output appears in the user-facing diagnostic export.
     */
    private fun queryRangeUac2(
        wValue: Int,
        wIndex: Int,
        fuId: Int,
        channelSelector: Int,
        logFn: (String) -> Unit,
    ): RangeQueryResult {
        // Probe with enough buffer for header + one sub-range
        val buf = ByteArray(2 + 6 * 4)  // header(2) + up to 4 sub-ranges

        val getMsg = "queryRangeUac2: GET RANGE — " +
            "bmRequestType=0x${BM_REQUEST_TYPE_IN.toString(16)} " +
            "bRequest=0x${UAC2_GET_RANGE.toString(16)} " +
            "wValue=0x${wValue.toString(16)} (volumeCS=${VOLUME_CS} ch=$channelSelector) " +
            "wIndex=0x${wIndex.toString(16)} (fuId=$fuId acIface=$audioControlInterfaceNumber) " +
            "wLength=${buf.size}"
        Log.i(TAG, getMsg); logFn(getMsg)

        val result = controlTransferFn(
            BM_REQUEST_TYPE_IN, UAC2_GET_RANGE, wValue, wIndex,
            buf, buf.size, CONTROL_TRANSFER_TIMEOUT_MS,
        )

        val resultMsg = "queryRangeUac2: result=$result bytes=" +
            buf.take(minOf(result.coerceAtLeast(0), buf.size)).joinToString(" ") {
                "0x${(it.toInt() and 0xFF).toString(16).padStart(2, '0')}"
            }
        Log.i(TAG, resultMsg); logFn(resultMsg)

        if (result < 8) {
            val msg = "WARN: queryRangeUac2: response too short ($result bytes) — transfer failed"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return RangeQueryResult.TransferFailed
        }

        val numSubRanges = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
        if (numSubRanges < 1) {
            // A complete header was returned declaring zero sub-ranges — a well-formed
            // response the device chose to answer with, not a transport failure.
            val msg = "WARN: queryRangeUac2: numSubRanges=0 — response rejected"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return RangeQueryResult.ResponseRejected
        }

        val rawMin = buf.i16Le(2)
        val rawMax = buf.i16Le(4)
        val rawRes = buf.i16Le(6)

        val rangeMsg = "queryRangeUac2: subrange[0] rawMin=0x${rawMin.and(0xFFFF).toString(16)} " +
            "rawMax=0x${rawMax.and(0xFFFF).toString(16)} " +
            "rawRes=0x${rawRes.and(0xFFFF).toString(16)}"
        Log.i(TAG, rangeMsg); logFn(rangeMsg)

        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        if (range == null) {
            val msg = "WARN: queryRangeUac2: degenerate range — rejected"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return RangeQueryResult.ResponseRejected
        }

        val validMsg = "queryRangeUac2: usable range " +
            "[${range.usableMinDb} dB .. ${range.maxDb} dB] step=${range.resDb} dB — VALID"
        Log.i(TAG, validMsg); logFn(validMsg)
        return RangeQueryResult.Witnessed(range)
    }

    /**
     * UAC1 range query for a single [channelSelector]: issues GET_MIN (0x82), GET_MAX (0x83),
     * GET_RES (0x84) and returns the tri-state [RangeQueryResult].
     *
     * Each request returns one 2-byte LE Q7.8 value. A short/negative `controlTransfer` result
     * on ANY of the three round-trips is [RangeQueryResult.TransferFailed] (the sequence never
     * completed). A complete three-round-trip response that [HvcVolumeRange.fromRaw] rejects is
     * [RangeQueryResult.ResponseRejected] — a completed witness of degeneracy.
     *
     * The AC interface must already be claimed by the caller ([validateVolumeRange]).
     *
     * [logFn] routes log lines into [DescriptorScanner.currentLogLines] so that
     * HVC GET transfer output appears in the user-facing diagnostic export.
     */
    private fun queryRangeUac1(
        wValue: Int,
        wIndex: Int,
        fuId: Int,
        channelSelector: Int,
        logFn: (String) -> Unit,
    ): RangeQueryResult {
        fun getQ78(bRequest: Int, requestName: String): Int? {
            val buf = ByteArray(2)
            val reqMsg = "queryRangeUac1: $requestName — " +
                "bmRequestType=0x${BM_REQUEST_TYPE_IN.toString(16)} " +
                "bRequest=0x${bRequest.toString(16)} " +
                "wValue=0x${wValue.toString(16)} (volumeCS=${VOLUME_CS} ch=$channelSelector) " +
                "wIndex=0x${wIndex.toString(16)} (fuId=$fuId acIface=$audioControlInterfaceNumber)"
            Log.i(TAG, reqMsg); logFn(reqMsg)

            val result = controlTransferFn(
                BM_REQUEST_TYPE_IN, bRequest, wValue, wIndex,
                buf, buf.size, CONTROL_TRANSFER_TIMEOUT_MS,
            )

            val resMsg = "queryRangeUac1: $requestName result=$result " +
                "bytes=[${buf.take(result.coerceAtLeast(0)).joinToString(" ") {
                    "0x${(it.toInt() and 0xFF).toString(16).padStart(2, '0')}"
                }}]"
            Log.i(TAG, resMsg); logFn(resMsg)

            if (result < 2) {
                val msg = "WARN: queryRangeUac1: $requestName returned $result — transfer failed"
                Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
                return null
            }
            return buf.i16Le(0)
        }

        val rawMin = getQ78(UAC1_GET_MIN, "GET_MIN") ?: return RangeQueryResult.TransferFailed
        val rawMax = getQ78(UAC1_GET_MAX, "GET_MAX") ?: return RangeQueryResult.TransferFailed
        val rawRes = getQ78(UAC1_GET_RES, "GET_RES") ?: return RangeQueryResult.TransferFailed

        val rawMsg = "queryRangeUac1: rawMin=0x${rawMin.and(0xFFFF).toString(16)} " +
            "rawMax=0x${rawMax.and(0xFFFF).toString(16)} " +
            "rawRes=0x${rawRes.and(0xFFFF).toString(16)}"
        Log.i(TAG, rawMsg); logFn(rawMsg)

        val range = HvcVolumeRange.fromRaw(rawMin, rawMax, rawRes)
        if (range == null) {
            val msg = "WARN: queryRangeUac1: degenerate range — rejected"
            Log.w(TAG, msg.removePrefix("WARN: ")); logFn(msg)
            return RangeQueryResult.ResponseRejected
        }

        val validMsg = "queryRangeUac1: usable range " +
            "[${range.usableMinDb} dB .. ${range.maxDb} dB] step=${range.resDb} dB — VALID"
        Log.i(TAG, validMsg); logFn(validMsg)
        return RangeQueryResult.Witnessed(range)
    }

    // -----------------------------------------------------------------------
    // Byte helpers
    // -----------------------------------------------------------------------

    private fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF

    /** Read a signed Int16 (LE) from [offset]. Returns the value as an Int (sign-extended). */
    private fun ByteArray.i16Le(offset: Int): Int {
        val lo = this[offset].toInt() and 0xFF
        val hi = this[offset + 1].toInt() and 0xFF
        return (lo or (hi shl 8)).toShort().toInt()
    }
}
