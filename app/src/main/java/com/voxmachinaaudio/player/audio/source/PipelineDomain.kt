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

package com.voxmachinaaudio.player.audio.source

/**
 * Pipeline domain for a session — settled at session assembly (Law T4).
 *
 * Determines how audio flows from decoder to DAC. The session dispatches
 * to the appropriate loop/assembler based on this value.
 */
enum class PipelineDomain {
    /**
     * Standard float32 pipeline. Source produces interleaved float32 PCM.
     * DSP chain (headroom, EQ) applies. PcmPacker packs to transport format.
     */
    FLOAT32,

    /**
     * Integer bypass pipeline. Source produces raw PCM bytes at source bit
     * depth. No float conversion, no DSP, no packing. Bytes flow directly
     * to the transport formatter.
     *
     * Only available when: BIT_PERFECT policy + integer-native source +
     * matching bit depth/rate/channels + no transforms required.
     */
    INTEGER_PASSTHROUGH,

    /**
     * DSD over PCM (DoP). DSD bits packed into 24-bit PCM frames with
     * marker bytes (0x05/0xFA). Transport sees PCM at carrier rate
     * (176.4kHz for DSD64, 352.8kHz for DSD128). DAC extracts DSD
     * internally. No DSP — marker bytes are sacred.
     *
     * Created by SessionFactory.createDopSession() via RegimeClassifier DSD routing.
     */
    DOP,

    /**
     * Raw DSD bitstream. 1-bit PDM data delivered directly to a
     * DSD-capable alternate setting. No PCM framing, no packing.
     * Bypasses the entire float/integer domain.
     *
     * Created by SessionFactory.createDsdNativeSession(). Live and marker-driven:
     * DsdCapabilityScanner classifies an alt as native DSD from bmFormats bit 31
     * (TYPE_I_RAW_DATA, UAC2 §2.3.1.7.5). Field-validated on marked Type I RAW DACs.
     * DACs that omit the marker fall to DoP; recognizing those would require a
     * device-keyed RAW_DATA override (not implemented — no field cohort).
     */
    DSD_NATIVE,

    /**
     * Modulated DSD: PCM decoded by the Engine and modulated to a native DSD bitstream by the
     * delta-sigma unit (the MODULATED_DSD policy). The WIRE is the native
     * RAW_DATA stream (no PCM framing, no packing, silence byte 0x69, transport budget as
     * [DSD_NATIVE]) but the bytes are NOT the file's: this domain is never integrity-eligible,
     * never bit-perfect, and carries no CRC taps (a witness over modulated bytes would attest a
     * stream no file contains). Created by SessionFactory.createModulatedDsdSession().
     */
    DSD_MODULATED,
}
