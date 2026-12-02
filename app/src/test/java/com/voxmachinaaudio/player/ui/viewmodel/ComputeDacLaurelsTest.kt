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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * Unit tests for the per-DAC laurel evaluator
 * [com.voxmachinaaudio.player.ui.viewmodel.computeDacLaurels] (G3 rev6.4).
 *
 * Exercises each of the 10 active ladders against synthetic [PerDacAggregates]
 * + [ListenerContext] inputs with one boundary-crossing positive case and one
 * sub-threshold negative case per ladder, plus the two TODO-deferred ladders
 * (Faithful Companion + Iron Furnace) which must never emit regardless of
 * input under the pre-rite-parity carry-forward invariant.
 *
 * Production functions ([computeDacLaurels], [PerDacAggregates]) are
 * `internal` so the test source set in the same module can exercise them
 * directly — no reflection, no facade layer.
 */
class ComputeDacLaurelsTest {

    private val ms_per_hour: Long = 3_600_000L

    private fun aggregates(
        deviceKey: String = "152A:8750",
        totalAudibleMs: Long = 0L,
        bpAudibleMs: Long = 0L,
        nativeDsdAudibleMs: Long = 0L,
        modulatedDsdAudibleMs: Long = 0L,
        dsdAudibleMs: Long = 0L,
        hiResAudibleMs: Long = 0L,
        recoverableFaultCount: Long = 0L,
        bindCount: Long = 1L,
        firstSeenTs: Long = 0L,
        lastSeenTs: Long = 0L,
    ) = PerDacAggregates(
        deviceKey = deviceKey,
        totalAudibleMs = totalAudibleMs,
        bpAudibleMs = bpAudibleMs,
        nativeDsdAudibleMs = nativeDsdAudibleMs,
        modulatedDsdAudibleMs = modulatedDsdAudibleMs,
        dsdAudibleMs = dsdAudibleMs,
        hiResAudibleMs = hiResAudibleMs,
        recoverableFaultCount = recoverableFaultCount,
        bindCount = bindCount,
        firstSeenTs = firstSeenTs,
        lastSeenTs = lastSeenTs,
    )

    private fun ctx(firstEverBound: String? = null, totalDacCount: Int = 1) =
        ListenerContext(firstEverBoundVidPid = firstEverBound, totalDacCount = totalDacCount)

    private fun titles(list: List<DacLaurel>): Set<String> = list.map { it.title }.toSet()

    // ── 0. Empty / zero baselines ──

    @Test
    fun `empty aggregates emit empty list`() {
        assertTrue(computeDacLaurels(aggregates(), ctx()).isEmpty())
    }

    @Test
    fun `zero-DAC listener does not call computeDacLaurels but per-DAC aggregates returns empty`() {
        // computeDacLaurels itself runs per-DAC; the zero-DAC listener case is the
        // VM's responsibility (no DAC keys to iterate). Here we verify that an
        // aggregates with all-zero metrics + totalDacCount=0 produces no laurels.
        assertTrue(computeDacLaurels(aggregates(), ctx(totalDacCount = 0)).isEmpty())
    }

    // ── 1. Tiered Service: Hallowed / Tempered / Forged (highest only) ──

    @Test
    fun `Forged-Vessel at 10h and not above triggers Forged only`() {
        val laurels = computeDacLaurels(aggregates(totalAudibleMs = 10L * ms_per_hour), ctx())
        assertTrue("Forged-Vessel" in titles(laurels))
        assertFalse("Tempered-Vessel" in titles(laurels))
        assertFalse("Hallowed-Vessel" in titles(laurels))
    }

    @Test
    fun `sub-Forged at 9h does not trigger any service tier`() {
        val laurels = computeDacLaurels(aggregates(totalAudibleMs = 9L * ms_per_hour), ctx())
        val t = titles(laurels)
        assertFalse("Forged-Vessel" in t)
        assertFalse("Tempered-Vessel" in t)
        assertFalse("Hallowed-Vessel" in t)
    }

    @Test
    fun `Tempered-Vessel at 100h triggers Tempered only`() {
        val laurels = computeDacLaurels(aggregates(totalAudibleMs = 100L * ms_per_hour), ctx())
        val t = titles(laurels)
        assertTrue("Tempered-Vessel" in t)
        assertFalse("Forged-Vessel" in t)
        assertFalse("Hallowed-Vessel" in t)
    }

    @Test
    fun `Hallowed-Vessel at 1000h triggers Hallowed only`() {
        val laurels = computeDacLaurels(aggregates(totalAudibleMs = 1_000L * ms_per_hour), ctx())
        val t = titles(laurels)
        assertTrue("Hallowed-Vessel" in t)
        assertFalse("Tempered-Vessel" in t)
        assertFalse("Forged-Vessel" in t)
    }

    // ── 2. The First Bond ──

    @Test
    fun `The First Bond fires when deviceKey matches first-ever-bound`() {
        val laurels = computeDacLaurels(
            aggregates(deviceKey = "152A:8750"),
            ctx(firstEverBound = "152A:8750"),
        )
        assertTrue("The First Bond" in titles(laurels))
    }

    @Test
    fun `The First Bond does NOT fire when deviceKey differs from first-ever-bound`() {
        val laurels = computeDacLaurels(
            aggregates(deviceKey = "ABCD:EF01"),
            ctx(firstEverBound = "152A:8750"),
        )
        assertFalse("The First Bond" in titles(laurels))
    }

    @Test
    fun `The First Bond does NOT fire when listener has no first-ever-bound DAC`() {
        val laurels = computeDacLaurels(
            aggregates(deviceKey = "152A:8750"),
            ctx(firstEverBound = null),
        )
        assertFalse("The First Bond" in titles(laurels))
    }

    // ── 3. The Sole Vessel ──

    @Test
    fun `The Sole Vessel fires when totalDacCount equals 1 AND audible hours over 50`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 50L * ms_per_hour),
            ctx(totalDacCount = 1),
        )
        assertTrue("The Sole Vessel" in titles(laurels))
    }

    @Test
    fun `The Sole Vessel does NOT fire when totalDacCount greater than 1`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 200L * ms_per_hour),
            ctx(totalDacCount = 2),
        )
        assertFalse("The Sole Vessel" in titles(laurels))
    }

    @Test
    fun `The Sole Vessel does NOT fire under 50h audible even when totalDacCount equals 1`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 49L * ms_per_hour),
            ctx(totalDacCount = 1),
        )
        assertFalse("The Sole Vessel" in titles(laurels))
    }

    // ── 4. The Returned (≥2 binds + ≥90d tenure) ──

    @Test
    fun `The Returned fires with 2 binds and over 90 day tenure`() {
        val ninetyDaysMs = 90L * 24L * 3_600_000L
        val laurels = computeDacLaurels(
            aggregates(
                bindCount = 2L,
                firstSeenTs = 0L,
                lastSeenTs = ninetyDaysMs,
            ),
            ctx(),
        )
        assertTrue("The Returned" in titles(laurels))
    }

    @Test
    fun `The Returned does NOT fire with single bind even with long tenure`() {
        val ninetyDaysMs = 100L * 24L * 3_600_000L
        val laurels = computeDacLaurels(
            aggregates(bindCount = 1L, firstSeenTs = 0L, lastSeenTs = ninetyDaysMs),
            ctx(),
        )
        assertFalse("The Returned" in titles(laurels))
    }

    @Test
    fun `The Returned does NOT fire with multiple binds but tenure under 90 days`() {
        val eightyNineDaysMs = 89L * 24L * 3_600_000L
        val laurels = computeDacLaurels(
            aggregates(bindCount = 5L, firstSeenTs = 0L, lastSeenTs = eightyNineDaysMs),
            ctx(),
        )
        assertFalse("The Returned" in titles(laurels))
    }

    // ── 5. The Bit-Perfect Bearer (≥90% BP AND ≥20h floor) ──

    @Test
    fun `Bit-Perfect Bearer fires with 90 percent BP over 20h audible`() {
        val total = 20L * ms_per_hour
        val bp = (total * 9L) / 10L
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, bpAudibleMs = bp),
            ctx(),
        )
        assertTrue("The Bit-Perfect Bearer" in titles(laurels))
    }

    @Test
    fun `Bit-Perfect Bearer does NOT fire under 90 percent BP`() {
        val total = 20L * ms_per_hour
        val bp = (total * 89L) / 100L
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, bpAudibleMs = bp),
            ctx(),
        )
        assertFalse("The Bit-Perfect Bearer" in titles(laurels))
    }

    // ── 6. Vessel of the Native Wire (≥10h native DSD) ──

    @Test
    fun `Native Wire fires at 10h native DSD`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 50L * ms_per_hour,
                nativeDsdAudibleMs = 10L * ms_per_hour,
            ),
            ctx(),
        )
        assertTrue("Vessel of the Native Wire" in titles(laurels))
    }

    @Test
    fun `Native Wire does NOT fire under 10h native DSD`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 50L * ms_per_hour,
                nativeDsdAudibleMs = 9L * ms_per_hour,
            ),
            ctx(),
        )
        assertFalse("Vessel of the Native Wire" in titles(laurels))
    }

    // ── 7. Vessel of the Modulated Wire (≥10h DSD_MODULATED; Rite of the Modulated Vessel) ──

    /**
     * TA1 (what tested): Calls `computeDacLaurels` with `modulatedDsdAudibleMs` = exactly 10 h (and 50 h
     *   total audible, native hours zero) and asserts the result carries a laurel titled "Vessel of the
     *   Modulated Wire", coloured `LaurelColor.WarmWhite`, whose citation is the ruled text.
     * TA2 (user-observable): A DAC that has carried ten hours of PCM modulated into DSD by the Engine shows
     *   the Vessel of the Modulated Wire accolade on its Hardware Annal card, in warm white, with words
     *   that name the transformation.
     * TA3 (semantics): Rite of the Modulated Vessel L2 and L4 (per-DAC accolade at 10 h of `DSD_MODULATED`,
     *   warm white, copy names the transformation) and ruling F-C of the Rite of the Shaped Bit (the
     *   modulated wire is its own route, never native).
     */
    @Test
    fun `Modulated Wire fires at 10h modulated DSD`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 50L * ms_per_hour,
                modulatedDsdAudibleMs = 10L * ms_per_hour,
            ),
            ctx(),
        )
        val vessel = laurels.single { it.title == "Vessel of the Modulated Wire" }
        assertEquals(LaurelColor.WarmWhite, vessel.color)
        assertEquals(
            "This wire has carried PCM modulated into DSD by the Engine. The change was declared, every hour.",
            vessel.citation,
        )
    }

    /**
     * TA1 (what tested): Calls `computeDacLaurels` with `modulatedDsdAudibleMs` = 9.9 h (35_640_000 ms,
     *   six minutes short of ten) and 50 h total; asserts no "Vessel of the
     *   Modulated Wire" laurel is emitted.
     * TA2 (user-observable): A DAC that has carried less than ten hours of modulated DSD shows no Vessel of
     *   the Modulated Wire; the accolade is not conferred early.
     * TA3 (semantics): Rite of the Modulated Vessel L2 (the threshold is 10 hours or more, inclusive).
     */
    @Test
    fun `Modulated Wire does NOT fire under 10h modulated DSD`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 50L * ms_per_hour,
                modulatedDsdAudibleMs = 99L * ms_per_hour / 10L,
            ),
            ctx(),
        )
        assertFalse("Vessel of the Modulated Wire" in titles(laurels))
    }

    /**
     * TA1 (what tested): Calls `computeDacLaurels` with 100 h of `nativeDsdAudibleMs` and 100 h of
     *   `dsdAudibleMs` but zero `modulatedDsdAudibleMs`; asserts "Vessel of the Native Wire" is earned and
     *   "Vessel of the Modulated Wire" is not.
     * TA2 (user-observable): A DAC that has only ever played DSD natively is never credited with having
     *   carried modulated PCM; a native hour is not passed off as a modulated one.
     * TA3 (semantics): Rite of the Modulated Vessel L2 (the accolade counts `DSD_MODULATED` alone) and
     *   ruling F-C of the Rite of the Shaped Bit (the native and modulated wires are distinct routes).
     */
    @Test
    fun `Modulated Wire does NOT fire on native DSD hours`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 100L * ms_per_hour,
                nativeDsdAudibleMs = 100L * ms_per_hour,
                dsdAudibleMs = 100L * ms_per_hour,
            ),
            ctx(),
        )
        assertTrue("Vessel of the Native Wire" in titles(laurels))
        assertFalse("Vessel of the Modulated Wire" in titles(laurels))
    }

    // ── 8. Vessel of the Pulse-Density (≥50% DSD AND ≥20h floor) ──

    @Test
    fun `Pulse-Density fires with 50 percent DSD AND 20h floor`() {
        val total = 20L * ms_per_hour
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, dsdAudibleMs = total / 2L),
            ctx(),
        )
        assertTrue("Vessel of the Pulse-Density" in titles(laurels))
    }

    @Test
    fun `Pulse-Density does NOT fire under 20h floor`() {
        val total = 19L * ms_per_hour
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, dsdAudibleMs = total),
            ctx(),
        )
        assertFalse("Vessel of the Pulse-Density" in titles(laurels))
    }

    // ── 9. Vessel of the High-Resolution Truth (≥80% hi-res AND ≥20h floor) ──

    @Test
    fun `High-Resolution Truth fires with 80 percent hi-res AND 20h floor`() {
        val total = 20L * ms_per_hour
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, hiResAudibleMs = (total * 8L) / 10L),
            ctx(),
        )
        assertTrue("Vessel of the High-Resolution Truth" in titles(laurels))
    }

    @Test
    fun `High-Resolution Truth does NOT fire under 80 percent hi-res`() {
        val total = 20L * ms_per_hour
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = total, hiResAudibleMs = (total * 79L) / 100L),
            ctx(),
        )
        assertFalse("Vessel of the High-Resolution Truth" in titles(laurels))
    }

    // ── 11. The Quiet Wire (≥50h audible AND zero faults) ──

    @Test
    fun `Quiet Wire fires at 50h audible with zero faults`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 50L * ms_per_hour, recoverableFaultCount = 0L),
            ctx(),
        )
        assertTrue("The Quiet Wire" in titles(laurels))
    }

    @Test
    fun `Quiet Wire does NOT fire with any faults`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 100L * ms_per_hour, recoverableFaultCount = 1L),
            ctx(),
        )
        assertFalse("The Quiet Wire" in titles(laurels))
    }

    @Test
    fun `Quiet Wire does NOT fire under 50h audible`() {
        val laurels = computeDacLaurels(
            aggregates(totalAudibleMs = 49L * ms_per_hour, recoverableFaultCount = 0L),
            ctx(),
        )
        assertFalse("The Quiet Wire" in titles(laurels))
    }

    // ── 12. The Storm-Touched (≥10 faults) ──

    @Test
    fun `Storm-Touched fires at exactly 10 faults`() {
        val laurels = computeDacLaurels(aggregates(recoverableFaultCount = 10L), ctx())
        assertTrue("The Storm-Touched" in titles(laurels))
    }

    @Test
    fun `Storm-Touched does NOT fire under 10 faults`() {
        val laurels = computeDacLaurels(aggregates(recoverableFaultCount = 9L), ctx())
        assertFalse("The Storm-Touched" in titles(laurels))
    }

    // ── 10 + 13. TODO-deferred ladders never emit ──

    @Ignore(
        "Honest Lattice Gate 2 (2026-05-28): calcified `assertFalse must-never-emit` " +
            "converted to @Ignore per Regent ruling \"Defer\". Tributary Sanctum G5 " +
            "deferred laurels #9 (Faithful Companion) and #12 (Iron Furnace) — see " +
            "memory/completed/campaign_rite_of_the_tributary_sanctum.md lines 550 / 553. " +
            "Design debt: the assertion calcified pre-rite parity rather than tracking a " +
            "live contract. Re-instate as positive-emission cases when the deferred " +
            "rolling-90d axis ships."
    )
    @Test
    fun `Faithful Companion never emits regardless of input`() {
        // High audible + high hi-res + multiple binds — pre-rite would have
        // required a rolling-90d window the spine does not expose; carry-forward
        // states never-emit until a future rite introduces the axis.
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 10_000L * ms_per_hour,
                bpAudibleMs = 10_000L * ms_per_hour,
                hiResAudibleMs = 10_000L * ms_per_hour,
                bindCount = 100L,
                firstSeenTs = 0L,
                lastSeenTs = 365L * 24L * 3_600_000L,
            ),
            ctx(),
        )
        assertFalse(
            "Faithful Companion is TODO-deferred and must never emit (pre-rite parity)",
            "The Faithful Companion" in titles(laurels),
        )
    }

    @Ignore(
        "Honest Lattice Gate 2 (2026-05-28): calcified `assertFalse must-never-emit` " +
            "converted to @Ignore per Regent ruling \"Defer\". Tributary Sanctum G5 " +
            "deferred laurels #9 (Faithful Companion) and #12 (Iron Furnace) — see " +
            "memory/completed/campaign_rite_of_the_tributary_sanctum.md lines 550 / 553. " +
            "Design debt: the assertion calcified pre-rite parity rather than tracking a " +
            "live contract. Re-instate as positive-emission cases when the deferred axis ships."
    )
    @Test
    fun `Iron Furnace never emits regardless of input`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 10_000L * ms_per_hour,
                bpAudibleMs = 10_000L * ms_per_hour,
            ),
            ctx(),
        )
        assertFalse(
            "Iron Furnace is TODO-deferred and must never emit (pre-rite parity)",
            "Vessel of the Iron Furnace" in titles(laurels),
        )
    }

    // ── Composite — multi-DAC where one DAC earns each tier ──

    @Test
    fun `single-DAC at Sole Vessel threshold earns Tempered and Sole Vessel and Bit-Perfect Bearer`() {
        val total = 100L * ms_per_hour
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = total,
                bpAudibleMs = (total * 9L) / 10L,
                deviceKey = "152A:8750",
            ),
            ctx(firstEverBound = "152A:8750", totalDacCount = 1),
        )
        val t = titles(laurels)
        assertTrue("Tempered-Vessel" in t)
        assertTrue("The Sole Vessel" in t)
        assertTrue("The First Bond" in t)
        assertTrue("The Bit-Perfect Bearer" in t)
    }

    @Test
    fun `every laurel carries the expected color metadata`() {
        val laurels = computeDacLaurels(
            aggregates(
                totalAudibleMs = 1_000L * ms_per_hour,
                bpAudibleMs = 1_000L * ms_per_hour,
                hiResAudibleMs = 1_000L * ms_per_hour,
                nativeDsdAudibleMs = 100L * ms_per_hour,
                dsdAudibleMs = 1_000L * ms_per_hour,
                recoverableFaultCount = 10L,
                bindCount = 5L,
                firstSeenTs = 0L,
                lastSeenTs = 200L * 24L * 3_600_000L,
                deviceKey = "152A:8750",
            ),
            ctx(firstEverBound = "152A:8750", totalDacCount = 2),
        )
        val byTitle = laurels.associateBy { it.title }
        assertNotNull(byTitle["Hallowed-Vessel"]); assertEquals(LaurelColor.Gold, byTitle["Hallowed-Vessel"]?.color)
        assertNotNull(byTitle["The First Bond"]); assertEquals(LaurelColor.Auramite, byTitle["The First Bond"]?.color)
        assertNotNull(byTitle["The Returned"]); assertEquals(LaurelColor.Auramite, byTitle["The Returned"]?.color)
        assertNotNull(byTitle["The Storm-Touched"]); assertEquals(LaurelColor.Cautionary, byTitle["The Storm-Touched"]?.color)
    }
}
