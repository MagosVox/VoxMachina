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

/**
 * What the descriptors say about the capture stream that answers a UAC2 playback alt which declares
 * no feedback endpoint of its own: the IN data endpoint of a separate capture interface in the same
 * function, marked "implicit feedback data" (USB 2.0 §9.6.6, §5.12.4.3; Audio 2.0 Table 4-33).
 *
 * Present on a [DescriptorProfile] only for an alt that is UAC2, has an asynchronous OUT data endpoint
 * and no feedback endpoint; every other profile carries null. Descriptor truth only: no vendor or
 * product identity is read and no control transfer is issued to produce it.
 */
sealed interface AnsweringWitness {
    /**
     * The partner was found. [captureInterface] and [inEndpointAddress] name it; [bInterval] is the
     * service interval it shares with the playback OUT endpoint; [alts] are the partner's alts that
     * carry that endpoint at that interval, ascending by alt number.
     */
    data class Source(
        val captureInterface: Int,
        val inEndpointAddress: Int,
        val bInterval: Int,
        val alts: List<CaptureAlt>,
    ) : AnsweringWitness

    /** The first of the three descriptor conditions that did not hold. */
    data class Unmet(val condition: AnsweringCondition) : AnsweringWitness

    /**
     * One capture alt of the partner: [maxPacketBytes] is its `wMaxPacketSize` normalized for
     * high-speed additional transactions (bytes per service interval); [bytesPerFrame] is its
     * subslot size times its channel count.
     */
    data class CaptureAlt(val alt: Int, val maxPacketBytes: Int, val bytesPerFrame: Int)
}

/** Section order of the rule: the function, then the partner, then the interval. */
enum class AnsweringCondition { FUNCTION, PARTNER, INTERVAL }

/** One isochronous endpoint of an AudioStreaming alt, as the raw descriptor states it. */
internal class RawIsoEndpoint(
    val address: Int,
    val attributes: Int,
    val wMaxPacketSize: Int,
    val interval: Int,
)

/** The audio structure of one configuration descriptor, as the raw parse reads it. */
internal class RawAudioConfig {
    /** Interface ranges covered by Interface Association Descriptors (type 0x0B). */
    val functionRanges = mutableListOf<IntRange>()

    /** Distinct AudioControl interface numbers. */
    val controlInterfaces = mutableSetOf<Int>()

    /** Every AudioStreaming alt in this configuration, with its isochronous endpoints. */
    val streamingAlts = mutableMapOf<DescriptorScanner.AltKey, MutableList<RawIsoEndpoint>>()

    /** UAC2 AS_GENERAL channel count per alt, as this configuration declares it. */
    val channels = mutableMapOf<DescriptorScanner.AltKey, Int>()

    /** FORMAT_TYPE subslot size per alt, as this configuration declares it. */
    val subslots = mutableMapOf<DescriptorScanner.AltKey, Int>()

    /** Subslot size times channel count of [key] in this configuration; 0 when either was not witnessed. */
    fun frameBytes(key: DescriptorScanner.AltKey): Int = (subslots[key] ?: 0) * (channels[key] ?: 0)
}

/**
 * Evaluates the answering rule (conditions 2 to 4, interval half) for one playback alt whose
 * condition 1 already holds. [bytesPerFrame] gives a capture alt's subslot size times channel
 * count, 0 when its format is not known (such an alt cannot be a partner alt).
 */
internal fun resolveAnswering(
    config: RawAudioConfig,
    playbackInterface: Int,
    outEndpointAddress: Int,
    outInterval: Int,
    bytesPerFrame: (DescriptorScanner.AltKey) -> Int,
): AnsweringWitness {
    // Function: the IAD covering the playback interface; with no IAD in the configuration, the
    // device's single AudioControl interface makes the whole configuration one function.
    val function: IntRange? = if (config.functionRanges.isEmpty()) {
        if (config.controlInterfaces.size != 1) return AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
        null
    } else {
        config.functionRanges.firstOrNull { playbackInterface in it }
            ?: return AnsweringWitness.Unmet(AnsweringCondition.FUNCTION)
    }

    // Partner: implicit-feedback data IN endpoints of the function's other interfaces.
    val partners = config.streamingAlts
        .filterKeys { it.interfaceNumber != playbackInterface && (function == null || it.interfaceNumber in function) }
        .filterKeys { bytesPerFrame(it) > 0 }
        .flatMap { (key, endpoints) -> endpoints.filter(::isImplicitFeedbackDataIn).map { key to it } }
        .groupBy { (key, ep) -> key.interfaceNumber to ep.address }
    // The IN endpoint number may not exceed the OUT's (USB 2.0 §9.6.6); the greatest such number wins.
    val outNumber = outEndpointAddress and 0x0F
    val eligible = partners.keys.filter { (_, address) -> address and 0x0F <= outNumber }
    val bestNumber = eligible.maxOfOrNull { (_, address) -> address and 0x0F }
        ?: return AnsweringWitness.Unmet(AnsweringCondition.PARTNER)
    val chosen = eligible.singleOrNull { (_, address) -> address and 0x0F == bestNumber }
        ?: return AnsweringWitness.Unmet(AnsweringCondition.PARTNER)

    // Interval: the partner's alts that run at the OUT endpoint's service interval.
    val alts = partners.getValue(chosen)
        .filter { (_, ep) -> ep.interval.coerceAtLeast(1) == outInterval }
        .sortedBy { (key, _) -> key.altSetting }
        .map { (key, ep) ->
            AnsweringWitness.CaptureAlt(
                alt = key.altSetting,
                maxPacketBytes = DescriptorScanner.normalizeMaxPacketSize(ep.wMaxPacketSize),
                bytesPerFrame = bytesPerFrame(key),
            )
        }
    if (alts.isEmpty()) return AnsweringWitness.Unmet(AnsweringCondition.INTERVAL)
    return AnsweringWitness.Source(
        captureInterface = chosen.first,
        inEndpointAddress = chosen.second,
        bInterval = outInterval,
        alts = alts,
    )
}

/** IN, isochronous, asynchronous, usage bits 5:4 = 10 (implicit feedback data). */
private fun isImplicitFeedbackDataIn(ep: RawIsoEndpoint): Boolean =
    ep.address and 0x80 != 0 &&
        ep.attributes and 0x03 == 0x01 &&
        (ep.attributes shr 2) and 0x03 == 0x01 &&
        (ep.attributes shr 4) and 0x03 == 0x02

/** The export line for a profile's witness; callers print it only when the profile carries one. */
internal fun AnsweringWitness.exportLine(): String = when (this) {
    is AnsweringWitness.Source ->
        "Answering source: iface $captureInterface, EP 0x${inEndpointAddress.toString(16).padStart(2, '0')}, " +
            "bInterval $bInterval, alts [" +
            alts.joinToString(", ") { "${it.alt}:${it.maxPacketBytes}/${it.bytesPerFrame}" } + "]"
    is AnsweringWitness.Unmet -> "Answering source: none (${condition.name})"
}
