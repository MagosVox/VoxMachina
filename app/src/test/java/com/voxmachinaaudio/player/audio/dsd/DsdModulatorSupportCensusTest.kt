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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge.Status
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - leg (a) of the three that pin [DsdModulatorSupport] (the
 * Kotlin mirror of the native admission predicate) to its native source: the host-JVM CENSUS.
 *
 * The JVM cannot load the native library, so the constants the mirror hardcodes are read out of the
 * native source text itself - `dsd_modulator.h` / `dsd_modulator.cpp`, `dsd_oversampler.cpp` and the
 * generated `dsd_modulator_tables.h` - and compared with the mirror's. A drifted native constant, a
 * reordered classification, or a changed status code fails here, before an on-device sweep (leg (b),
 * the androidTest `DsdModulatorSupportParityTest`) is ever needed.
 *
 * Attestation standard for every test below: `Doctrine/test_attestation_charter.md`.
 */
class DsdModulatorSupportCensusTest {

    private val header = ShapedBitSources.native("dsd_modulator.h")
    private val modulatorCpp = ShapedBitSources.native("dsd_modulator.cpp")
    private val oversamplerCpp = ShapedBitSources.native("dsd_oversampler.cpp")
    private val tables = ShapedBitSources.native("dsd_modulator_tables.h")

    private fun int(source: String, name: String): Long {
        val m = Regex("""\b$name\s*=\s*(-?\d+)""").find(source)
            ?: throw AssertionError("native constant $name not found (the census cannot pin a constant it cannot read)")
        return m.groupValues[1].toLong()
    }

    /**
     * TA1 (what tested): Extracts each integer constant the mirror hardcodes (`kMaxChannels`,
     *   `kMinOversamplingRatio`, `kBase44`, `kBase48`, `kMinPow`, `kMaxPow`, `kHalfbandStages`,
     *   `kRationalP`, `kRationalQ`) from the native source text and asserts equality with the Kotlin
     *   constant of the same meaning.
     * TA2 (user-observable): The admission verdict the picker and the track-skip copy rest on is the
     *   verdict the native unit will give; a track the classifier admits never fails at the unit.
     * TA3 (semantics): The mirror's own contract (its KDoc: "pinned against the native source");
     *   `charter.I` (no "probably fine" across the Kotlin/native seam).
     */
    @Test
    fun `every constant the mirror hardcodes equals the native source's`() {
        assertEquals(int(header, "kMaxChannels"), DsdModulatorSupport.MAX_CHANNELS.toLong())
        assertEquals(int(header, "kMinOversamplingRatio"), DsdModulatorSupport.MIN_OVERSAMPLING_RATIO.toLong())
        assertEquals(int(oversamplerCpp, "kBase44"), DsdModulatorSupport.BASE_44.toLong())
        assertEquals(int(oversamplerCpp, "kBase48"), DsdModulatorSupport.BASE_48.toLong())
        assertEquals(int(oversamplerCpp, "kMinPow"), DsdModulatorSupport.MIN_POW.toLong())
        assertEquals(int(oversamplerCpp, "kMaxPow"), DsdModulatorSupport.MAX_POW.toLong())
        assertEquals(int(tables, "kHalfbandStages"), DsdModulatorSupport.HALFBAND_STAGES.toLong())
        assertEquals(int(tables, "kRationalP"), DsdModulatorSupport.RATIONAL_P.toLong())
        assertEquals(int(tables, "kRationalQ"), DsdModulatorSupport.RATIONAL_Q.toLong())
    }

    /**
     * TA1 (what tested): Extracts the leading `{<bitrate>LL,` entry of every `kLoops` design in the
     *   generated tables and asserts the list equals [DsdModulatorSupport.TARGET_BIT_RATES_HZ] in
     *   order, and equals the bit rates of [DsdModulatorSupport.TARGET_RATES].
     * TA2 (user-observable): The DSD rates the Engine offers to modulate to are exactly the rates the
     *   unit has a loop design for - none offered that would be refused, none withheld.
     * TA3 (semantics): The mirror's target rule (step 2 of its classification order) and
     *   [DsdRate]'s bit rates.
     */
    @Test
    fun `the loop designs in the tables are the mirror's five targets in order`() {
        val block = tables.substringAfter("kLoops[]").substringBefore("\n};")
        val rates = Regex("""\{\s*(\d+)LL\s*,""").findAll(block).map { it.groupValues[1].toLong() }.toList()
        assertEquals(DsdModulatorSupport.TARGET_BIT_RATES_HZ, rates)
        assertEquals(DsdModulatorSupport.TARGET_BIT_RATES_HZ, DsdModulatorSupport.TARGET_RATES.map { it.bitRateHz })
    }

    /**
     * TA1 (what tested): Slices the native `Supports` body out of `dsd_modulator.cpp` and asserts the
     *   four refusals appear in the order channel count, target rate, source rate, oversampling
     *   floor, and the final return is `kOk`; asserts the mirror's [DsdModulatorSupport.supports]
     *   gives the status of the FIRST failing rule for a triple that fails the first three at once.
     * TA2 (user-observable): The reason a track is refused (which the skip copy names) is the same
     *   reason the unit would give for a doubly-wrong triple, never a different one.
     * TA3 (semantics): The mirror's KDoc ("the order is part of the contract").
     */
    @Test
    fun `the native classification order is channels, target, source, floor`() {
        val body = modulatorCpp.substringAfter("DsdModulatorStatus DsdModulator::Supports(").substringBefore("DsdModulatorStatus DsdModulator::Describe(")
        val at = listOf("kUnsupportedChannelCount", "kUnsupportedTargetRate", "kUnsupportedSourceRate", "kOsrBelowMinimum", "return DsdModulatorStatus::kOk")
            .map { body.indexOf(it).also { i -> assertTrue("$it missing from native Supports", i >= 0) } }
        assertEquals("native refusal order drifted", at.sorted(), at)

        assertEquals(Status.UNSUPPORTED_CHANNEL_COUNT, DsdModulatorSupport.supports(32_000, 1_234_567, 3))
        assertEquals(Status.UNSUPPORTED_TARGET_RATE, DsdModulatorSupport.supports(32_000, 1_234_567, 2))
        assertEquals(Status.UNSUPPORTED_SOURCE_RATE, DsdModulatorSupport.supports(32_000, 2_822_400, 2))
    }

    /**
     * TA1 (what tested): Reads the native `DsdModulatorStatus` enum values (`kOk = 0` ...
     *   `kInternalFailure = 5`) and maps each to the Kotlin [Status] constant of the same name
     *   (camel-case to upper-snake), asserting identical codes and the same count (the `kCount`
     *   sentinel equals [Status.entries]`.size`).
     * TA2 (user-observable): A refusal reaches the track-skip surface under the reason it truly had;
     *   a renumbered status cannot become a different, wrong, sentence.
     * TA3 (semantics): The header's own rule ("adding or renumbering a value requires the Kotlin enum
     *   and its comment to change in the same commit").
     */
    @Test
    fun `the status codes of the header are the Kotlin Status codes`() {
        val enumBody = header.substringAfter("enum class DsdModulatorStatus").substringBefore("};")
        val native = Regex("""\bk([A-Za-z]+)\s*=\s*(\d+)""").findAll(enumBody)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }
        fun snake(camel: String) = camel.replace(Regex("([a-z])([A-Z])"), "$1_$2").uppercase()
        val nativeCodes = native.filterKeys { it != "Count" }.mapKeys { snake(it.key) }
        assertEquals(Status.entries.associate { it.name to it.code }, nativeCodes)
        assertEquals(Status.entries.size, native.getValue("Count"))
    }

    /**
     * TA1 (what tested): Asserts the native `ClassifySource` and `Inspect` carry the exact shapes the
     *   mirror restates: the family-base order `{kBase44, kBase48}`, the negative-power guard
     *   (`base % div != 0` skips), the 48 kHz front end `* kRationalP` with the `% kRationalQ`
     *   exactness check, the halfband loop bound, and the final equality with the target.
     * TA2 (user-observable): The set of source rates the Engine will modulate is the set the unit
     *   accepts; no listener's file is admitted and then refused by the unit, or refused needlessly.
     * TA3 (semantics): [DsdModulatorSupport.sourceFamily] / [DsdModulatorSupport.planReaches] as the
     *   restatement of `ClassifySource` / `DsdInterpolationPlan::Inspect`.
     */
    @Test
    fun `the native source classification and plan shapes are the ones the mirror restates`() {
        fun squash(s: String) = s.replace(Regex("""\s+"""), " ")
        val o = squash(oversamplerCpp)
        listOf(
            "for (uint32_t base : {kBase44, kBase48})",
            "for (int i = kMinPow; i <= kMaxPow; ++i)",
            "rate = static_cast<uint64_t>(base) << i;",
            "const uint32_t div = 1u << (-i);",
            "if (base % div != 0) continue;",
            "rate = base / div;",
            "*family48 = (base == kBase48);",
            "const uint64_t scaled = stageInputHz * dsdtables::kRationalP;",
            "if (scaled % dsdtables::kRationalQ != 0) return false;",
            "stageInputHz = scaled / dsdtables::kRationalQ;",
            "while (stageInputHz < targetRateHz && m < static_cast<int>(dsdtables::kHalfbandStages))",
            "stageInputHz <<= 1;",
            "if (stageInputHz != targetRateHz) return false;",
        ).forEach { assertTrue("native shape drifted, missing: $it", o.contains(it)) }

        val m = squash(modulatorCpp)
        assertTrue(m.contains("static_cast<uint64_t>(targetRateHz) < static_cast<uint64_t>(kMinOversamplingRatio) * sourceRateHz"))
    }
}
