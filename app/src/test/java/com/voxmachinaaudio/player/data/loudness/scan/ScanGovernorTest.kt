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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision-table + resume-hysteresis tests for [ScanGovernor] — Rite of the
 * Unbidden Level, Gate 2. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.1, §12.4, §13 G2, §16.
 *
 * Plain JVM, no Android dependency (that is the entire point of
 * [ScanGovernor]'s design; see its class KDoc).
 */
class ScanGovernorTest {

    private fun inputs(
        isCharging: Boolean = false,
        batteryLevelPercent: Int = 80,
        isPowerSaveMode: Boolean = false,
        coreCount: Int = 8,
        isLowRamDevice: Boolean = false,
        thermalStatus: ScanGovernor.ThermalStatus = ScanGovernor.ThermalStatus.NONE,
        msSinceThermalRecovery: Long? = null,
        sessionActive: Boolean = false,
        assayInFlight: Boolean = false,
        isInteractive: Boolean = false,
    ) = ScanGovernor.ScanGovernorInputs(
        isCharging = isCharging,
        batteryLevelPercent = batteryLevelPercent,
        isPowerSaveMode = isPowerSaveMode,
        coreCount = coreCount,
        isLowRamDevice = isLowRamDevice,
        thermalStatus = thermalStatus,
        msSinceThermalRecovery = msSinceThermalRecovery,
        sessionActive = sessionActive,
        assayInFlight = assayInFlight,
        isInteractive = isInteractive,
    )

    // =========================================================================
    // Baseline admitted cases
    // =========================================================================

    @Test
    fun `QUEUE_SCAN admitted on battery above floor, no saver, thermal clear`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, inputs(isCharging = false))
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `BACKFILL admitted only while charging`() {
        val chargingVerdict = ScanGovernor.decide(ScanWorkClass.BACKFILL, inputs(isCharging = true))
        assertTrue(chargingVerdict is ScanGovernor.Verdict.Admitted)

        val onBatteryVerdict = ScanGovernor.decide(ScanWorkClass.BACKFILL, inputs(isCharging = false))
        assertEquals(
            ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING),
            onBatteryVerdict,
        )
    }

    @Test
    fun `QUEUE_SCAN admitted on battery — charging is not a QUEUE_SCAN requirement`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, inputs(isCharging = false, batteryLevelPercent = 50))
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    // =========================================================================
    // Thermal ceiling (SEVERE/CRITICAL halts both classes; sub-SEVERE does not)
    // =========================================================================

    @Test
    fun `NONE LIGHT MODERATE all admit — sub-SEVERE tiering struck per §12_4`() {
        for (status in listOf(
            ScanGovernor.ThermalStatus.NONE,
            ScanGovernor.ThermalStatus.LIGHT,
            ScanGovernor.ThermalStatus.MODERATE,
        )) {
            val verdict = ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, inputs(thermalStatus = status))
            assertTrue("status=$status should admit", verdict is ScanGovernor.Verdict.Admitted)
        }
    }

    @Test
    fun `SEVERE halts QUEUE_SCAN`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `CRITICAL halts BACKFILL even while charging (INV-8 full-speed honors ceiling too)`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, thermalStatus = ScanGovernor.ThermalStatus.CRITICAL),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `thermal ceiling takes precedence over every other input`() {
        // Battery saver AND low battery AND not-charging AND assay-in-flight
        // are all ALSO true here — thermal must still be reported as the
        // halt reason (precedence order, decide KDoc point 1).
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(
                thermalStatus = ScanGovernor.ThermalStatus.SEVERE,
                isPowerSaveMode = true,
                batteryLevelPercent = 5,
                assayInFlight = true,
            ),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    // =========================================================================
    // Resume-hysteresis
    // =========================================================================

    @Test
    fun `still halted immediately after dropping to LIGHT — cooldown not yet elapsed`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(thermalStatus = ScanGovernor.ThermalStatus.LIGHT, msSinceThermalRecovery = 0L),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `still halted just before the cooldown boundary`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(
                thermalStatus = ScanGovernor.ThermalStatus.LIGHT,
                msSinceThermalRecovery = ScanGovernor.RESUME_COOLDOWN_MS - 1,
            ),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `admits exactly at the cooldown boundary`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(
                thermalStatus = ScanGovernor.ThermalStatus.LIGHT,
                msSinceThermalRecovery = ScanGovernor.RESUME_COOLDOWN_MS,
            ),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `admits well past the cooldown boundary`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(
                thermalStatus = ScanGovernor.ThermalStatus.NONE,
                msSinceThermalRecovery = ScanGovernor.RESUME_COOLDOWN_MS * 10,
            ),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `null dwell with a non-halting thermal reading admits — no active hysteresis window`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(thermalStatus = ScanGovernor.ThermalStatus.NONE, msSinceThermalRecovery = null),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `isThermallyHalted sub-predicate matches decide's own ceiling logic`() {
        assertTrue(
            ScanGovernor.isThermallyHalted(
                inputs(thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
            ),
        )
        assertTrue(
            ScanGovernor.isThermallyHalted(
                inputs(thermalStatus = ScanGovernor.ThermalStatus.LIGHT, msSinceThermalRecovery = 100L),
            ),
        )
        assertTrue(
            !ScanGovernor.isThermallyHalted(
                inputs(thermalStatus = ScanGovernor.ThermalStatus.LIGHT, msSinceThermalRecovery = ScanGovernor.RESUME_COOLDOWN_MS),
            ),
        )
    }

    // =========================================================================
    // Battery Saver / low battery
    // =========================================================================

    @Test
    fun `Battery Saver denies all speculative work regardless of class -- except the ratified ENRICHMENT_FETCH carve-out`() {
        for (workClass in ScanWorkClass.values()) {
            val verdict = ScanGovernor.decide(workClass, inputs(isCharging = true, isPowerSaveMode = true))
            if (workClass == ScanWorkClass.ENRICHMENT_FETCH) {
                // Regent-ratified 2026-08-05 carve-out (Enrichment Scheduling
                // Redesign §8) — ENRICHMENT_FETCH is exempt from BATTERY_SAVER.
                assertTrue("workClass=$workClass must be Admitted under the ratified carve-out", verdict is ScanGovernor.Verdict.Admitted)
            } else {
                assertEquals(
                    "workClass=$workClass",
                    ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.BATTERY_SAVER),
                    verdict,
                )
            }
        }
    }

    @Test
    fun `low battery below floor denies QUEUE_SCAN`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(batteryLevelPercent = ScanGovernor.LOW_BATTERY_FLOOR_PERCENT - 1),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.LOW_BATTERY), verdict)
    }

    @Test
    fun `battery exactly at the floor admits — floor is exclusive`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(batteryLevelPercent = ScanGovernor.LOW_BATTERY_FLOOR_PERCENT),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `low battery halts even while charging — the floor gate does not consult charging state`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, batteryLevelPercent = 5),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.LOW_BATTERY), verdict)
    }

    // =========================================================================
    // Assay-in-flight (§6.4)
    // =========================================================================

    @Test
    fun `assay in flight denies all speculative work`() {
        for (workClass in ScanWorkClass.values()) {
            val verdict = ScanGovernor.decide(workClass, inputs(isCharging = true, assayInFlight = true))
            assertEquals(
                "workClass=$workClass",
                ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT),
                verdict,
            )
        }
    }

    @Test
    fun `assay-in-flight halt takes precedence over the not-charging BACKFILL gate`() {
        // Both ASSAY_IN_FLIGHT and NOT_CHARGING conditions hold; assay must
        // win per decide's stated precedence (checked before the class gate).
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = false, assayInFlight = true),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT), verdict)
    }

    // =========================================================================
    // Worker-ceiling sizing (§6.2)
    // =========================================================================

    @Test
    fun `low-RAM device caps QUEUE_SCAN to 1 worker regardless of core count`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(isLowRamDevice = true, coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(1, verdict.workerCeiling)
    }

    @Test
    fun `low core count caps QUEUE_SCAN to 1 worker`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(coreCount = ScanGovernor.LOW_CORE_COUNT_CEILING),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(1, verdict.workerCeiling)
    }

    @Test
    fun `high core count admits QUEUE_SCAN at 2 workers`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(coreCount = ScanGovernor.LOW_CORE_COUNT_CEILING + 1),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(2, verdict.workerCeiling)
    }

    // =========================================================================
    // BACKFILL worker-ceiling sizing (§6.2, Logis [P2→build] fixup, Gate 3)
    // =========================================================================

    @Test
    fun `low-RAM device caps BACKFILL to 1 worker regardless of core count`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, isLowRamDevice = true, coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(1, verdict.workerCeiling)
    }

    @Test
    fun `low core count caps BACKFILL to 1 worker`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = ScanGovernor.LOW_CORE_COUNT_CEILING),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(1, verdict.workerCeiling)
    }

    @Test
    fun `mid-tier core count (6) admits BACKFILL at 2 workers`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = ScanGovernor.BACKFILL_MID_CORE_CEILING),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(ScanGovernor.BACKFILL_MID_CORE_WORKER_CEILING, verdict.workerCeiling)
    }

    @Test
    fun `high core count (8+) admits BACKFILL at 4 workers`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = ScanGovernor.BACKFILL_MID_CORE_CEILING + 1),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING, verdict.workerCeiling)

        val eightCoreVerdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(4, eightCoreVerdict.workerCeiling)
    }

    @Test
    fun `BACKFILL and QUEUE_SCAN diverge above the low-core-count ceiling — BACKFILL gets richer tiers`() {
        val queueScanVerdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted
        val backfillVerdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted

        assertEquals(2, queueScanVerdict.workerCeiling)
        assertEquals(4, backfillVerdict.workerCeiling)
    }

    @Test
    fun `backfillWorkerCeiling sub-predicate matches the full decide path exactly`() {
        for (coreCount in listOf(1, 2, 4, 5, 6, 7, 8, 16)) {
            for (lowRam in listOf(true, false)) {
                val direct = ScanGovernor.backfillWorkerCeiling(
                    inputs(isLowRamDevice = lowRam, coreCount = coreCount),
                )
                val viaDecide = ScanGovernor.decide(
                    ScanWorkClass.BACKFILL,
                    inputs(isCharging = true, isLowRamDevice = lowRam, coreCount = coreCount),
                ) as ScanGovernor.Verdict.Admitted
                assertEquals(
                    "coreCount=$coreCount lowRam=$lowRam: backfillWorkerCeiling must match decide()'s admitted ceiling",
                    direct,
                    viaDecide.workerCeiling,
                )
            }
        }
    }

    // =========================================================================
    // ENRICHMENT_FINGERPRINT (Regent ruling 2026-08-04 — charging gate REMOVED,
    // ScanGovernor.decide). An explicitly opted-in (INV-14), one-time-per-song
    // backlog: admitted on-battery, protected only by the thermal / battery-saver
    // / low-battery halts. The worker ceiling still mirrors BACKFILL's table.
    // =========================================================================

    @Test
    fun `ENRICHMENT_FINGERPRINT admitted on-battery — no charging gate`() {
        val chargingVerdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FINGERPRINT, inputs(isCharging = true))
        assertTrue(chargingVerdict is ScanGovernor.Verdict.Admitted)

        val onBatteryVerdict = ScanGovernor.decide(ScanWorkClass.ENRICHMENT_FINGERPRINT, inputs(isCharging = false))
        assertTrue(
            "ENRICHMENT_FINGERPRINT has no charging gate — on-battery must still admit " +
                "(thermal/saver/low-battery are the only halts)",
            onBatteryVerdict is ScanGovernor.Verdict.Admitted,
        )
    }

    @Test
    fun `ENRICHMENT_FINGERPRINT still halts on battery-saver even on-battery`() {
        // The safety floor that REPLACES the charging gate: battery-saver still halts.
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FINGERPRINT,
            inputs(isCharging = false, isPowerSaveMode = true),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.BATTERY_SAVER), verdict)
    }

    @Test
    fun `ENRICHMENT_FINGERPRINT worker ceiling mirrors BACKFILL's table exactly, tier by tier`() {
        for (coreCount in listOf(1, 2, 4, 5, 6, 7, 8, 16)) {
            for (lowRam in listOf(true, false)) {
                val backfillVerdict = ScanGovernor.decide(
                    ScanWorkClass.BACKFILL,
                    inputs(isCharging = true, isLowRamDevice = lowRam, coreCount = coreCount),
                ) as ScanGovernor.Verdict.Admitted
                val fingerprintVerdict = ScanGovernor.decide(
                    ScanWorkClass.ENRICHMENT_FINGERPRINT,
                    inputs(isCharging = true, isLowRamDevice = lowRam, coreCount = coreCount),
                ) as ScanGovernor.Verdict.Admitted
                assertEquals(
                    "coreCount=$coreCount lowRam=$lowRam: ENRICHMENT_FINGERPRINT must reuse " +
                        "BACKFILL's worker-ceiling table verbatim (both are heavy whole-file decodes)",
                    backfillVerdict.workerCeiling,
                    fingerprintVerdict.workerCeiling,
                )
            }
        }
    }

    @Test
    fun `ENRICHMENT_FINGERPRINT and QUEUE_SCAN diverge above the low-core-count ceiling — same as BACKFILL`() {
        val queueScanVerdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            inputs(coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted
        val fingerprintVerdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FINGERPRINT,
            inputs(isCharging = true, coreCount = 8),
        ) as ScanGovernor.Verdict.Admitted

        assertEquals(2, queueScanVerdict.workerCeiling)
        assertEquals(ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING, fingerprintVerdict.workerCeiling)
    }

    @Test
    fun `thermal ceiling and assay-in-flight still halt ENRICHMENT_FINGERPRINT even while charging`() {
        val thermalVerdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FINGERPRINT,
            inputs(isCharging = true, thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), thermalVerdict)

        val assayVerdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FINGERPRINT,
            inputs(isCharging = true, assayInFlight = true),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT), assayVerdict)
    }

    // =========================================================================
    // ENRICHMENT_FETCH battery carve-out (Regent-ratified 2026-08-05,
    // Enrichment Scheduling Redesign §8; doctrine: bounded_egress_paths.md
    // Path III amendment). Scoped to ENRICHMENT_FETCH ONLY — BACKFILL,
    // QUEUE_SCAN, and ENRICHMENT_FINGERPRINT admission is untouched.
    // =========================================================================

    @Test
    fun `ENRICHMENT_FETCH is admitted under Battery Saver — the ratified carve-out`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            inputs(isCharging = false, isPowerSaveMode = true),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `ENRICHMENT_FETCH is admitted below the low-battery floor — the ratified carve-out`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            inputs(isCharging = false, batteryLevelPercent = 5),
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `ENRICHMENT_FETCH's battery carve-out requires no fullSpeed flag — unconditional, unlike BACKFILL's politeness lift`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            inputs(isCharging = false, isPowerSaveMode = true, batteryLevelPercent = 5),
            fullSpeed = false,
        )
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `THERMAL_CEILING remains unconditional for ENRICHMENT_FETCH despite the battery carve-out`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            inputs(isCharging = true, thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `ASSAY_IN_FLIGHT remains unconditional for ENRICHMENT_FETCH despite the battery carve-out`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.ENRICHMENT_FETCH,
            inputs(isCharging = true, isPowerSaveMode = true, assayInFlight = true),
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT), verdict)
    }

    @Test
    fun `the ENRICHMENT_FETCH battery carve-out does NOT extend to BACKFILL, QUEUE_SCAN, or ENRICHMENT_FINGERPRINT`() {
        val haltingInputs = inputs(isCharging = false, isPowerSaveMode = true)
        for (workClass in listOf(ScanWorkClass.BACKFILL, ScanWorkClass.QUEUE_SCAN, ScanWorkClass.ENRICHMENT_FINGERPRINT)) {
            val verdict = ScanGovernor.decide(workClass, haltingInputs)
            assertEquals(
                "workClass=$workClass must still halt on BATTERY_SAVER — the carve-out is scoped to ENRICHMENT_FETCH alone",
                ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.BATTERY_SAVER),
                verdict,
            )
        }
    }

    // =========================================================================
    // Session-active does not itself halt (carried as an input, not a gate — decide KDoc)
    // =========================================================================

    @Test
    fun `sessionActive alone does not halt QUEUE_SCAN`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.QUEUE_SCAN, inputs(sessionActive = true))
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    // =========================================================================
    // Cartesian sweep — every class × every halting axis produces SOME halt
    // (not asserting a specific reason where two conditions overlap; only
    // that a Halt, never an Admitted, results whenever a halting axis is true)
    // =========================================================================

    @Test
    fun `full cartesian sweep — any single halting condition true never admits`() {
        val thermalOptions = ScanGovernor.ThermalStatus.values().toList()
        for (workClass in ScanWorkClass.values()) {
            for (thermal in thermalOptions) {
                for (saver in listOf(true, false)) {
                    for (battery in listOf(5, 50, 100)) {
                        for (charging in listOf(true, false)) {
                            for (assay in listOf(true, false)) {
                                val verdict = ScanGovernor.decide(
                                    workClass,
                                    inputs(
                                        isCharging = charging,
                                        batteryLevelPercent = battery,
                                        isPowerSaveMode = saver,
                                        thermalStatus = thermal,
                                        assayInFlight = assay,
                                    ),
                                )
                                // ENRICHMENT_FETCH battery carve-out (Regent-ratified
                                // 2026-08-05, Enrichment Scheduling Redesign §8) — saver/
                                // low-battery are lifted for THIS work class only; thermal
                                // and assay-in-flight remain unconditional for it.
                                val batteryExempt = workClass == ScanWorkClass.ENRICHMENT_FETCH
                                val expectHalt = thermal.isHalting() ||
                                    (saver && !batteryExempt) ||
                                    (battery < ScanGovernor.LOW_BATTERY_FLOOR_PERCENT && !batteryExempt) ||
                                    assay ||
                                    (workClass == ScanWorkClass.BACKFILL && !charging)
                                    // ENRICHMENT_FINGERPRINT has NO charging gate (Regent
                                    // ruling 2026-08-04, ScanGovernor.decide) — it is admitted
                                    // on-battery, protected only by the thermal / battery-saver /
                                    // low-battery halts already in this expectHalt expression.
                                if (expectHalt) {
                                    assertTrue(
                                        "Expected Halt for workClass=$workClass thermal=$thermal saver=$saver " +
                                            "battery=$battery charging=$charging assay=$assay but got $verdict",
                                        verdict is ScanGovernor.Verdict.Halt,
                                    )
                                } else {
                                    assertTrue(
                                        "Expected Admitted for workClass=$workClass thermal=$thermal saver=$saver " +
                                            "battery=$battery charging=$charging assay=$assay but got $verdict",
                                        verdict is ScanGovernor.Verdict.Admitted,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // =========================================================================
    // isInteractive (Gate 5) — carried on ScanGovernorInputs; decide() reads
    // it only for the High-Speed BACKFILL worker widening, never in its halt
    // ladder, so with fullSpeed off it does not change the verdict. (It no
    // longer feeds any DSD-only check: Rite of the Common Measure.)
    // =========================================================================

    @Test
    fun `isInteractive does not affect decide()'s general admission verdict for either work class`() {
        for (workClass in ScanWorkClass.entries) {
            val interactiveVerdict = ScanGovernor.decide(workClass, inputs(isCharging = true, isInteractive = true))
            val nonInteractiveVerdict = ScanGovernor.decide(workClass, inputs(isCharging = true, isInteractive = false))
            assertEquals(
                "workClass=$workClass: isInteractive must not change decide()'s general verdict",
                nonInteractiveVerdict,
                interactiveVerdict,
            )
        }
    }

    // =========================================================================
    // §9.3 full-speed (Gate 5) — politeness lifted, thermal/assay NEVER lifted,
    // session-demotion at MODERATE.
    // =========================================================================

    @Test
    fun `fullSpeed defaults to false — every pre-G5 call site is unaffected`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.BACKFILL, inputs(isCharging = false))
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING), verdict)
    }

    @Test
    fun `fullSpeed lifts NOT_CHARGING for BACKFILL — explicit listener-initiated exception`() {
        val verdict = ScanGovernor.decide(ScanWorkClass.BACKFILL, inputs(isCharging = false), fullSpeed = true)
        assertTrue(verdict is ScanGovernor.Verdict.Admitted)
    }

    @Test
    fun `fullSpeed lifts BATTERY_SAVER for both work classes`() {
        for (workClass in ScanWorkClass.entries) {
            val verdict = ScanGovernor.decide(workClass, inputs(isCharging = true, isPowerSaveMode = true), fullSpeed = true)
            assertTrue("workClass=$workClass must be admitted under full-speed despite battery saver", verdict is ScanGovernor.Verdict.Admitted)
        }
    }

    @Test
    fun `fullSpeed lifts LOW_BATTERY for both work classes`() {
        for (workClass in ScanWorkClass.entries) {
            val verdict = ScanGovernor.decide(workClass, inputs(isCharging = true, batteryLevelPercent = 5), fullSpeed = true)
            assertTrue("workClass=$workClass must be admitted under full-speed despite low battery", verdict is ScanGovernor.Verdict.Admitted)
        }
    }

    @Test
    fun `fullSpeed NEVER lifts the thermal ceiling — INV-20`() {
        for (workClass in ScanWorkClass.entries) {
            val severe = ScanGovernor.decide(workClass, inputs(isCharging = true, thermalStatus = ScanGovernor.ThermalStatus.SEVERE), fullSpeed = true)
            assertEquals(
                "workClass=$workClass: full-speed must NEVER lift the thermal ceiling (INV-20)",
                ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING),
                severe,
            )
            val critical = ScanGovernor.decide(workClass, inputs(isCharging = true, thermalStatus = ScanGovernor.ThermalStatus.CRITICAL), fullSpeed = true)
            assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), critical)
        }
    }

    @Test
    fun `fullSpeed NEVER lifts the assay-in-flight halt`() {
        for (workClass in ScanWorkClass.entries) {
            val verdict = ScanGovernor.decide(workClass, inputs(isCharging = true, assayInFlight = true), fullSpeed = true)
            assertEquals(
                "workClass=$workClass: full-speed must never bypass assay-supersedes-speculation (§6.4)",
                ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.ASSAY_IN_FLIGHT),
                verdict,
            )
        }
    }

    @Test
    fun `fullSpeed with a live session at MODERATE thermal sheds to exactly one worker`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8, sessionActive = true, thermalStatus = ScanGovernor.ThermalStatus.MODERATE),
            fullSpeed = true,
        )
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = 1), verdict)
    }

    @Test
    fun `fullSpeed with a live session at NONE thermal uses the ordinary worker-ceiling table — not demoted`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8, sessionActive = true, thermalStatus = ScanGovernor.ThermalStatus.NONE),
            fullSpeed = true,
        )
        // 8-core -> BACKFILL_HIGH_CORE_WORKER_CEILING (4), same as the
        // ordinary table — MODERATE thermal is the ONLY demotion trigger.
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING), verdict)
    }

    @Test
    fun `fullSpeed with NO live session at MODERATE thermal is NOT demoted — demotion requires an active session`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8, sessionActive = false, thermalStatus = ScanGovernor.ThermalStatus.MODERATE),
            fullSpeed = true,
        )
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING), verdict)
    }

    @Test
    fun `fullSpeed=false is completely unaffected by sessionActive+MODERATE — demotion is a full-speed-only behavior`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8, sessionActive = true, thermalStatus = ScanGovernor.ThermalStatus.MODERATE),
            fullSpeed = false,
        )
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING), verdict)
    }

    // =========================================================================
    // Rite of the Unwatched Forge — go-wide arm (safe-state BACKFILL widen)
    // =========================================================================

    /** The exact safe-state predicate from decide()'s go-wide arm, as inputs. */
    private fun safeStateInputs(
        coreCount: Int = 8,
        isLowRamDevice: Boolean = false,
        thermalStatus: ScanGovernor.ThermalStatus = ScanGovernor.ThermalStatus.NONE,
    ) = inputs(
        isCharging = true,
        isInteractive = false,
        sessionActive = false,
        thermalStatus = thermalStatus,
        coreCount = coreCount,
        isLowRamDevice = isLowRamDevice,
    )

    @Test
    fun `go-wide fires in the exact safe state — 8-core widens to 6`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8),
            fullSpeed = true,
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING, verdict.workerCeiling)
        assertEquals(6, verdict.workerCeiling)
    }

    @Test
    fun `go-wide fires at LIGHT thermal too — not just NONE`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8, thermalStatus = ScanGovernor.ThermalStatus.LIGHT),
            fullSpeed = true,
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(6, verdict.workerCeiling)
    }

    @Test
    fun `go-wide does not fire when not charging`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8).copy(isCharging = false),
            fullSpeed = true,
        )
        // Not charging + fullSpeed still admits (NOT_CHARGING is lifted by
        // fullSpeed), but must fall through to the ordinary table, not widen.
        assertEquals(
            ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING),
            verdict,
        )
    }

    @Test
    fun `go-wide does not fire when interactive (screen on)`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8).copy(isInteractive = true),
            fullSpeed = true,
        )
        assertEquals(
            ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING),
            verdict,
        )
    }

    @Test
    fun `go-wide does not fire with a live session — the shed arm claims that state instead at MODERATE`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8).copy(sessionActive = true),
            fullSpeed = true,
        )
        assertEquals(
            ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING),
            verdict,
        )
    }

    @Test
    fun `go-wide does not fire at MODERATE thermal — stricter than the shed arm's threshold`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8, thermalStatus = ScanGovernor.ThermalStatus.MODERATE),
            fullSpeed = true,
        )
        assertEquals(
            ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING),
            verdict,
        )
    }

    @Test
    fun `go-wide does not fire at SEVERE thermal — the thermal ceiling halts before the ceiling line is reached`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8, thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
            fullSpeed = true,
        )
        assertEquals(ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.THERMAL_CEILING), verdict)
    }

    @Test
    fun `go-wide does not fire on a low-RAM device — excluded upstream of the high-core widen`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8, isLowRamDevice = true),
            fullSpeed = true,
        )
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = 1), verdict)
    }

    @Test
    fun `go-wide does not fire without fullSpeed`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 8),
            fullSpeed = false,
        )
        assertEquals(
            ScanGovernor.Verdict.Admitted(workerCeiling = ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING),
            verdict,
        )
    }

    @Test
    fun `go-wide does not fire for QUEUE_SCAN — BACKFILL only`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.QUEUE_SCAN,
            safeStateInputs(coreCount = 8),
            fullSpeed = true,
        ) as ScanGovernor.Verdict.Admitted
        // QUEUE_SCAN's own table tops out at 2 — must not read the BACKFILL widen value.
        assertEquals(2, verdict.workerCeiling)
    }

    @Test
    fun `go-wide tier discrimination — 6-core stays at its table value (2), not widened`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 6),
            fullSpeed = true,
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(ScanGovernor.BACKFILL_MID_CORE_WORKER_CEILING, verdict.workerCeiling)
        assertEquals(2, verdict.workerCeiling)
    }

    @Test
    fun `go-wide tier discrimination — 4-core stays at 1, not widened`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            safeStateInputs(coreCount = 4),
            fullSpeed = true,
        ) as ScanGovernor.Verdict.Admitted
        assertEquals(1, verdict.workerCeiling)
    }

    @Test
    fun `INV-UF-1 — goWideBackfillCeiling never falls below backfillWorkerCeiling, across core-count tiers`() {
        for (coreCount in listOf(2, 4, 6, 8, 12)) {
            val safe = safeStateInputs(coreCount = coreCount)
            val wide = ScanGovernor.goWideBackfillCeiling(safe)
            val table = ScanGovernor.backfillWorkerCeiling(safe)
            assertTrue(
                "coreCount=$coreCount: goWideBackfillCeiling ($wide) must be >= backfillWorkerCeiling ($table)",
                wide >= table,
            )
        }
    }

    @Test
    fun `existing shed arm still fires unchanged — regression guard for the added go-wide branch`() {
        val verdict = ScanGovernor.decide(
            ScanWorkClass.BACKFILL,
            inputs(isCharging = true, coreCount = 8, sessionActive = true, thermalStatus = ScanGovernor.ThermalStatus.MODERATE),
            fullSpeed = true,
        )
        assertEquals(ScanGovernor.Verdict.Admitted(workerCeiling = 1), verdict)
    }

    // =========================================================================
    // backfillWorkerCountFromState — Veritas coverage-gap close (Juris,
    // Rite of the Unwatched Forge production-wiring fixup). This is the
    // extracted single derivation point BackfillPass.run's workerCount
    // default now calls; the Halt-at-pass-start -> 1 fallback previously had
    // no direct unit coverage (only reachable indirectly through decide()'s
    // own Halt-path tests, none of which exercised the .let { ... ?: 1 }
    // fallback expression itself in isolation).
    // =========================================================================

    @Test
    fun `backfillWorkerCountFromState — go-wide-eligible snapshot with fullSpeed=true resolves to 6`() {
        val count = ScanGovernor.backfillWorkerCountFromState(safeStateInputs(coreCount = 8), fullSpeed = true)
        assertEquals(ScanGovernor.BACKFILL_GO_WIDE_HIGH_CORE_WORKER_CEILING, count)
        assertEquals(6, count)
    }

    @Test
    fun `backfillWorkerCountFromState — the same snapshot with fullSpeed=false (gentle) resolves to 4, not widened`() {
        val count = ScanGovernor.backfillWorkerCountFromState(safeStateInputs(coreCount = 8), fullSpeed = false)
        assertEquals(ScanGovernor.BACKFILL_HIGH_CORE_WORKER_CEILING, count)
        assertEquals(4, count)
    }

    @Test
    fun `backfillWorkerCountFromState — SEVERE thermal halt at pass-start falls back to 1 (the coverage gap being closed)`() {
        val count = ScanGovernor.backfillWorkerCountFromState(
            safeStateInputs(coreCount = 8, thermalStatus = ScanGovernor.ThermalStatus.SEVERE),
            fullSpeed = true,
        )
        assertEquals(
            "a Halt(THERMAL_CEILING) verdict at pass-start must fall back to exactly 1 worker — " +
                "a doomed pass spins one worker that abandons on its first per-slice decide() check",
            1,
            count,
        )
    }

    @Test
    fun `backfillWorkerCountFromState — assayInFlight halt at pass-start falls back to 1`() {
        val count = ScanGovernor.backfillWorkerCountFromState(
            safeStateInputs(coreCount = 8).copy(assayInFlight = true),
            fullSpeed = true,
        )
        assertEquals(
            "a Halt(ASSAY_IN_FLIGHT) verdict at pass-start must also fall back to exactly 1 worker",
            1,
            count,
        )
    }

    @Test
    fun `backfillWorkerCountFromState — gentle plus not-charging (NOT_CHARGING halt) falls back to 1`() {
        val count = ScanGovernor.backfillWorkerCountFromState(
            safeStateInputs(coreCount = 8).copy(isCharging = false),
            fullSpeed = false,
        )
        assertEquals(
            "a Halt(NOT_CHARGING) verdict (gentle, not charging) at pass-start must fall back to exactly 1 worker",
            1,
            count,
        )
    }

    @Test
    fun `backfillWorkerCountFromState — 6-core safe-state with fullSpeed=true resolves to 2 (mid-tier, no widen)`() {
        val count = ScanGovernor.backfillWorkerCountFromState(safeStateInputs(coreCount = 6), fullSpeed = true)
        assertEquals(ScanGovernor.BACKFILL_MID_CORE_WORKER_CEILING, count)
        assertEquals(2, count)
    }

    @Test
    fun `backfillWorkerCountFromState — low-RAM 8-core safe-state with fullSpeed=true resolves to 1 (excluded from widen)`() {
        val count = ScanGovernor.backfillWorkerCountFromState(
            safeStateInputs(coreCount = 8, isLowRamDevice = true),
            fullSpeed = true,
        )
        assertEquals(1, count)
    }
}
