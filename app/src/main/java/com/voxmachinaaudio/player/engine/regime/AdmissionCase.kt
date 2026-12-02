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

package com.voxmachinaaudio.player.engine.regime

/**
 * Identifies which Faithful Container family admission predicate fired for a given
 * [TransportRegime], or whether the regime was produced outside that family.
 *
 * Non-null on every [TransportRegime] (no nullable sentinel; WL-FC2). [NATIVE] is the explicit no-case value for all non-Faithful-Container
 * admission paths: WIDE, SOURCE_MATCHING (admission-native), DSD-RAW native, DoP, and any
 * PCM tight-pack that did not match a Faithful Container predicate.
 *
 * Consumer sites, to be revisited whenever this enum gains a case:
 * - [DiagAltManifest] composable in `AdvancedDiagnosticsScreen.kt` — renders bracketed case tags.
 * - [RegimeSelectionSnapshot] — carries `realizedCase` for snapshot-plumbed diagnostic surfaces.
 *
 * Any change adding a new value to this enum must apply the three-step closure gate
 * (assembleRelease + rg audit + behavioral fixtures).
 */
enum class AdmissionCase {
    /**
     * Tight-pack: bitResolution == sourceBitDepth AND subslotSize == sourceBitDepth/8.
     * No override fires; descriptor truth and engine truth are identical.
     */
    TIGHT_PACK,

    /**
     * Case A (WL-FC1): sourceBitDepth==24, bitResolution==24, subslotSize==4.
     * Spec-compliant 24-in-32 container expansion (S24_IN_32 inferred by admission filter).
     * No Seam 1 rewrite needed — admission inference already produced S24_IN_32.
     */
    CASE_A,

    /**
     * Case B (WL-FC1b): sourceBitDepth==24, bitResolution==32, subslotSize==4.
     * Container-width-reporting DAC OR genuinely 32-bit-capable alt with 24-bit source.
     * Seam 1 rewrites payloadFormat S32_LE→S24_IN_32; Seam 2 overrides bitResolution 32→24.
     */
    CASE_B,

    /**
     * Case C (WL-FC2): sourceBitDepth==16, bitResolution==24, subslotSize==3.
     * 16-bit MSB-justified in 3-byte (24-bit) container. Seam 1 rewrites payloadFormat
     * S24_3LE→S16_IN_S24_3LE; Seam 2 overrides bitResolution 24→16.
     */
    CASE_C,

    /**
     * Case D (WL-FC2): sourceBitDepth==16, bitResolution∈{24,32}, subslotSize==4.
     * 16-bit MSB-justified in 4-byte subslot. Seam 1 rewrites payloadFormat to
     * S16_IN_4BYTE_SUBSLOT; Seam 2 overrides bitResolution to 16. descriptorBitDepth
     * preserves the descriptor's declared value (24 or 32) for diag.Dev1 compliance.
     */
    CASE_D,

    /**
     * No Faithful Container case applies. Covers: WIDE / SOURCE_MATCHING admission-native
     * paths, DSD-RAW native, DoP (class-crossing — orthogonal to the Faithful Container
     * family entirely; WL-FC1 lineage excludes class-crossing transports), and any other
     * regime produced outside the Faithful Container disjunctive predicate.
     *
     * DoP note: DoP is class-crossing per WL-FC1 lineage but lives outside the Faithful
     * Container family entirely (the family scopes to PCM-source/PCM-wire only);
     * `realizedCase = NATIVE` is doctrinally correct because no Faithful Container case applies.
     */
    NATIVE,
}
