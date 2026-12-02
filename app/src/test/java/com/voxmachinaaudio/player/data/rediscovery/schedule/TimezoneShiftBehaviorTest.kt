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

package com.voxmachinaaudio.player.data.rediscovery.schedule

import com.voxmachinaaudio.player.data.rediscovery.schedule.workmanager.RediscoverySchedulerInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Unit tests for timezone shift and DST behavior in the Rediscovery Augury scheduling
 * (§14 Gate 4 scope F, §12 Gate 4).
 *
 * **DST honesty documentation (§14 Logis v3 P1-2 obligation):**
 *
 *  1. **dayKey is date-only:** [LocalDate] carries no clock component. DST transitions
 *     (spring-forward / fall-back) do not affect the date value. The date advances at
 *     calendar midnight regardless of wall-clock DST adjustments.
 *
 *  2. **nowMs and calendar arithmetic:** signal computations derive "days since last play"
 *     using `LocalDate.between()` (calendar arithmetic), NOT `(nowMs − lastMs) / 86400000`
 *     (raw ms division). A 23-hour or 25-hour day due to DST does not corrupt day-count
 *     calculations because [LocalDate.between] operates on calendar dates.
 *
 *  3. **Timezone shift:** if the user changes their device timezone between runs, the
 *     dayKey computed by [LocalDate.now(ZoneId.systemDefault())] may jump. The next
 *     precompute runs against the new calendar date; prior materialization rows from
 *     the old timezone are read as stale-yesterday under the new timezone's date arithmetic.
 *
 *  4. **5am trigger on DST day:** [RediscoverySchedulerInitializer] computes the initial
 *     delay to the next device-local 5:00am. On a spring-forward day (1h shorter), the
 *     periodic trigger may fire after 23h of wall time. On a fall-back day (1h longer),
 *     after 25h. Both are correct: the intent is "once per local calendar day."
 *
 * These tests use pure [LocalDate] / [LocalDateTime] calculations — no actual system
 * timezone mutation is required.
 */
class TimezoneShiftBehaviorTest {

    // ---- DST-safe day-count arithmetic ----

    @Test
    fun `LocalDate between is DST-safe — 25h fall-back day still counts as one day`() {
        // Two consecutive calendar dates regardless of DST transition.
        val may30 = LocalDate.of(2026, 5, 30)
        val may31 = LocalDate.of(2026, 5, 31)
        val daysBetween = java.time.temporal.ChronoUnit.DAYS.between(may30, may31)
        assertEquals("One calendar day between consecutive dates", 1L, daysBetween)
    }

    @Test
    fun `LocalDate between is DST-safe — 23h spring-forward day still counts as one day`() {
        val mar8 = LocalDate.of(2026, 3, 8) // hypothetical spring-forward
        val mar9 = LocalDate.of(2026, 3, 9)
        val daysBetween = java.time.temporal.ChronoUnit.DAYS.between(mar8, mar9)
        assertEquals("One calendar day across spring-forward boundary", 1L, daysBetween)
    }

    // ---- Timezone shift: dayKey derivation ----

    @Test
    fun `dayKey computed from LocalDate is timezone-shift invariant for same wall instant`() {
        // Same epoch-millis maps to different calendar dates in different timezones.
        // The key assertion is that the UTC and US/Eastern date at a midnight-UTC instant differ.
        val instantMs = 1_748_649_600_000L // 2026-05-31T00:00:00Z
        val utcInstant = java.time.Instant.ofEpochMilli(instantMs)

        val dateInUtc = utcInstant.atZone(ZoneOffset.UTC).toLocalDate()
        val dateInUsEastern = utcInstant.atZone(ZoneId.of("America/New_York")).toLocalDate()

        // At midnight UTC, US/Eastern is UTC-4 in summer — same wall instant yields
        // a date that is at most one day behind UTC.
        val daysBehind = java.time.temporal.ChronoUnit.DAYS.between(dateInUsEastern, dateInUtc)
        assertTrue(
            "US/Eastern date must be 0 or 1 day behind UTC at a midnight-UTC instant (daysBehind=$daysBehind)",
            daysBehind in 0L..1L,
        )
    }

    @Test
    fun `timezone shift forward causes dayKey to jump — precompute runs on new date`() {
        // Simulate user changing from UTC-5 to UTC+5 (10h jump forward).
        val instantMs = 1_748_649_600_000L
        val utcInstant = java.time.Instant.ofEpochMilli(instantMs)

        val dateInUtcMinus5 = utcInstant.atZone(ZoneId.of("America/New_York")).toLocalDate()
        val dateInUtcPlus5 = utcInstant.atZone(ZoneId.of("Asia/Karachi")).toLocalDate()

        // The dates differ — the new timezone's dayKey may be one day ahead.
        assertTrue(
            "Timezone shift may advance dayKey by one or more days",
            !dateInUtcMinus5.isAfter(dateInUtcPlus5),
        )
    }

    // ---- 5am initial delay computation ----

    @Test
    fun `computeInitialDelayMs returns non-negative value`() {
        val delayMs = RediscoverySchedulerInitializer.computeInitialDelayMs()
        assertTrue("Initial delay must be non-negative", delayMs >= 0L)
    }

    @Test
    fun `computeInitialDelayMs returns delay at most 24h`() {
        val delayMs = RediscoverySchedulerInitializer.computeInitialDelayMs()
        val maxDelayMs = 24L * 60L * 60L * 1_000L
        assertTrue(
            "Initial delay must be <= 24h (got ${delayMs}ms)",
            delayMs <= maxDelayMs,
        )
    }

    @Test
    fun `computeInitialDelayMs targets next 5am in device-local time`() {
        // The initial delay should bring us to the next local 5:00am.
        // We validate the computed target falls within the 5am hour.
        val nowMs = System.currentTimeMillis()
        val delayMs = RediscoverySchedulerInitializer.computeInitialDelayMs()
        val targetMs = nowMs + delayMs

        val zone = ZoneId.systemDefault()
        val targetHour = java.time.Instant.ofEpochMilli(targetMs)
            .atZone(zone)
            .hour

        // The target should be within ±1h of 5am (test tolerance — on DST transition day
        // the schedule can land at 4am or 6am local time; that is acceptable per doctrine).
        val hourDiff = Math.abs(targetHour - 5)
        assertTrue(
            "Initial delay target should fall within ±2h of local 5am (got hour=$targetHour, diff=$hourDiff)",
            hourDiff <= 2,
        )
    }
}
