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

package com.voxmachinaaudio.player.audio.source.network

/**
 * Result of comparing an advertised MIME type (from DIDL-Lite `protocolInfo`)
 * against the observed `Content-Type` header received at HTTP GET time.
 *
 * Used by [TranscodingDetector] and carried through [NetworkStreamDescriptor]
 * to the session-build admission path.
 */
sealed class TranscodingVerdict {

    /**
     * Both advertised and observed MIME are present and match after normalization.
     * Sealed Witness and bit-perfect admission proceed normally.
     */
    data object Clean : TranscodingVerdict()

    /**
     * Both advertised and observed MIME are present but do NOT match after normalization.
     * The server is likely transcoding the stream on-the-fly.
     *
     * Session is flagged non-bit-perfect per charter.A1 ("protocol claim ≠ proof").
     *
     * @param advertised The raw (pre-normalization) advertised MIME from DIDL-Lite.
     * @param observed The raw (pre-normalization) observed MIME from the HTTP `Content-Type` header.
     */
    data class Transcoded(val advertised: String, val observed: String) : TranscodingVerdict()

    /**
     * At least one of advertised or observed MIME is absent — verdict cannot be determined.
     *
     * Absent evidence is not evidence of cleanliness (Sovereign Decode Doctrine §XI.0), but it
     * is also not evidence of transcoding — unlike [Transcoded], this verdict does NOT refuse
     * the stream (AndroidPlaybackSourceResolver's Step 5 refusal check tests for [Transcoded]
     * only). Playback proceeds and the verdict is surfaced to the listener as a peek row on the
     * SOURCE → DECODE stage of the render pipeline card.
     */
    data object Unverifiable : TranscodingVerdict()
}
