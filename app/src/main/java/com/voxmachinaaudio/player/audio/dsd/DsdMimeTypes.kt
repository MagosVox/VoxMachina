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

/**
 * DSD MIME type constants shared across `QueueEventBridge`, `TranscodingDetector`,
 * and any future component that identifies DSD content by MIME type.
 *
 * DSD has no DLNA profile (DLNA Guidelines 2014 Vol 1 §7.4.1.3.17 — CI/FLAGS
 * are defined for DLNA-registered profiles only). The MIME variants below are
 * therefore server-specific conventions, not DLNA-standardised values. Real
 * servers emit a variety of these across the same content.
 *
 * Coverage:
 * - `audio/dsf` / `audio/x-dsf` / `application/dsf` — DSF container (BubbleUPnP, MinimServer).
 * - `audio/dff` / `audio/x-dff` / `application/dff` — DFF/DSDIFF container.
 * - `audio/dsd` — generic DSD (requires magic-byte sniff to distinguish DSF vs DFF).
 * - `audio/x-dsd` — foobar2000 server generic DSD.
 *
 */
internal object DsdMimeTypes {

    /** MIME types that unambiguously identify a DSF container. */
    internal val DSD_DSF_MIMES: Set<String> = setOf(
        "audio/dsf",
        "audio/x-dsf",
        "application/dsf",
    )

    /** MIME types that unambiguously identify a DFF/DSDIFF container. */
    internal val DSD_DFF_MIMES: Set<String> = setOf(
        "audio/dff",
        "audio/x-dff",
        "application/dff",
    )

    /**
     * Generic DSD MIME types — container format unknown; magic-byte sniff required.
     *
     * Includes `audio/x-dsd` for foobar2000 server compatibility.
     */
    internal val DSD_GENERIC_MIMES: Set<String> = setOf(
        "audio/dsd",
        "audio/x-dsd",
    )

    /**
     * Union of all DSD MIME types across all container variants.
     *
     * Used by `TranscodingDetector` to short-circuit the DLNA comparison for any DSD
     * stream — DSD has no DLNA profile, so transcoding-comparison semantics do not apply.
     */
    internal val ALL_DSD_MIMES: Set<String> = DSD_DSF_MIMES + DSD_DFF_MIMES + DSD_GENERIC_MIMES
}
