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

package com.voxmachinaaudio.player.audio.device

/**
 * Whether the engine should attempt GET_CUR readback on the Clock Source
 * after SET_CUR to verify the device actually adopted the requested rate.
 */
enum class ClockReadbackSupport {
    /** Attempt GET_CUR readback. Mismatch aborts session. STALL = non-fatal (unsupported). */
    PROBE,
    /** Do not attempt GET_CUR. Device known to misbehave on clock readback. */
    SKIP,
}

/**
 * Registry prior for sample rate switching capability.
 */
enum class RateSwitchPrior {
    /** No fleet proof. Device may be tried via PROVISIONAL. */
    UNKNOWN,
    /** Sufficiently validated as rate-switchable. PROVEN mode. */
    KNOWN_SWITCHABLE,
    /** Sufficiently validated as locked. BASELINE_LOCKED always. */
    KNOWN_LOCKED,
}

/**
 * Known behavioral requirements for a specific USB audio device.
 *
 * All fields carry explicit device truth — no guessing, no inference.
 * Unknown devices are handled by [DeviceQuirkRegistry.DEFAULT].
 *
 * See main charter Anti-Pattern 1 — no silent fallback logic.
 * Every behavioral deviation from the default must be named here.
 */
data class DeviceQuirkProfile(
    /** USB vendor ID. 0 for the default profile. */
    val vendorId: Int,

    /** USB product ID. 0 for the default profile. */
    val productId: Int,

    /** Human-readable device name for diagnostics. */
    val displayName: String,

    /**
     * Post-SET_CUR stabilization delay in milliseconds.
     *
     * Some devices require clock stabilization after SET_CUR
     * before the first URB is submitted. Without this delay,
     * cold-start playback produces silent static.
     *
     * 0 if SET_CUR is skipped or no delay is required.
     * Only meaningful when setCurBehavior != SKIP.
     *
     * Replaces the universal 150ms compromise — Wound 3.
     */
    val postSetCurDelayMs: Long,

    /**
     * Whether this device reliably responds to GET_RANGE
     * control transfers for clock source sample rate discovery.
     *
     * False: skip GET_RANGE and use [stableSampleRatesHz] directly.
     * Prevents repeated failed control transfers on
     * non-compliant devices.
     */
    val clockRangeQueryReliable: Boolean,

    /**
     * How the engine should behave when issuing SET_CUR
     * for clock source sample rate configuration.
     */
    val setCurBehavior: SetCurBehavior,

    /**
     * Stable sample rates for this device.
     *
     * Always non-empty. For known devices, contains confirmed
     * device-specific rates. For the default profile, contains
     * the standard fallback set [44100, 48000, 96000, 192000].
     *
     * Used directly when clockRangeQueryReliable = false.
     * Used as fallback when GET_RANGE fails or returns nothing.
     *
     * No null semantics — no "use magic elsewhere" behavior.
     * Main charter Anti-Pattern 1: no silent fallback logic.
     */
    val stableSampleRatesHz: Set<Int>,

    /**
     * Registry prior for sample rate switching.
     *
     * [UNKNOWN][RateSwitchPrior.UNKNOWN]: no fleet proof. Device uses
     * PROVISIONAL mode — pre-session SET_CUR probe required before switching
     * from scan-time baseline. Default for unknown devices.
     *
     * [KNOWN_SWITCHABLE][RateSwitchPrior.KNOWN_SWITCHABLE]: field-proven rate
     * switcher. PROVEN mode — per-track rate selection permitted under
     * SOURCE_MATCHING and BIT_PERFECT.
     *
     * [KNOWN_LOCKED][RateSwitchPrior.KNOWN_LOCKED]: field-proven rate-locked.
     * BASELINE_LOCKED always. Scan-time rate only. Tracks requiring a
     * different rate under BIT_PERFECT are skipped.
     */
    val rateSwitchPrior: RateSwitchPrior = RateSwitchPrior.UNKNOWN,

    /**
     * Alternate settings known to be dead on this device.
     *
     * Dead = declared in descriptors but produces zero audio output.
     * These are filtered from scanner results before transport policy
     * selection to prevent choosing a non-functional path.
     *
     * Empty for the default profile and devices with no known dead alts.
     *
     * Keyed by alternate-setting number alone, not by interface: on a DAC with two
     * audio-streaming interfaces sharing an alt number, an entry removes that alt of every
     * interface. Declared residue, registry-bound and outside the whole-identity lookup.
     */
    val blacklistedAlternateSettings: Set<Int> = emptySet(),

    /**
     * Post-open endpoint stabilization delay in milliseconds.
     *
     * Some DACs need time after the isochronous endpoint is opened
     * (nativeOpenIsoOutput) before the PLL locks onto USB SOF timing.
     * Without this delay, the first URB submission fails with errno=19
     * and the session must recover — producing an audible skip.
     *
     * Applied in PacedStreamingSession between sink.open() and the
     * first pre-roll write. 0 = no delay (default for unknown devices).
     */
    val postOpenStabilizationMs: Long = 0,

    /**
     * Whether to attempt GET_CUR readback after SET_CUR to verify
     * the device adopted the requested clock rate.
     *
     * PROBE (default): attempt readback. Mismatch aborts session.
     * STALL (null return) is non-fatal — device doesn't support GET_CUR.
     * SKIP: do not attempt. Device known to return incorrect rates or
     * misbehave on GET_CUR.
     */
    val clockReadbackSupport: ClockReadbackSupport = ClockReadbackSupport.PROBE,
)
