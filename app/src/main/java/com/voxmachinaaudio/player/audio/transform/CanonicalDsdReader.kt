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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.dsd.CanonicalDsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader

/**
 * Hand the decimator canonical planes (the channel-order permutation is applied in the byte domain):
 * [upstream] with MSB-first bytes ([bitOrder]
 * LSB-first is reversed) in canonical (WAVEX) channel order (the resolved DSDIFF permutation applied to the planes).
 * The decimator is independent per channel, so permuting the input planes is the same result as permuting the decoded
 * PCM channels; the byte domain is where a same-format gapless join stays continuous across a container change.
 *
 * - `null` (no CHNL order witnessed - the overwhelming majority of the field, since the dominant ripper `sacd_extract`
 *   writes WAVEX with no CHNL ID list) and an identity permutation: no plane copy.
 * - [DsdiffChannelOrderResolution.Resolved]: the permutation is applied.
 * - [DsdiffChannelOrderResolution.Refused]: throws [DsdiffChannelOrderRefusedException] BEFORE any wrapper exists - the
 *   Engine refuses the file rather than fold a guessed order, and the caller propagates it to its session-failure
 *   surfacing path (never a silent downmix). [upstream] is NOT closed here: the caller owns it and closes it on the
 *   refusal.
 *
 * Returns [upstream] itself when nothing needs doing (MSB-first and no permutation).
 */
fun canonicalDsdReader(
    upstream: DsdByteReader,
    bitOrder: DsdBitOrder,
    declaredChannelOrder: DsdiffChannelOrderResolution?,
): DsdByteReader {
    val reverseBits = bitOrder == DsdBitOrder.LSB_FIRST
    val permutation: IntArray? = when (declaredChannelOrder) {
        null -> null
        is DsdiffChannelOrderResolution.Resolved -> declaredChannelOrder.permutation.toIntArray()
        is DsdiffChannelOrderResolution.Refused -> throw DsdiffChannelOrderRefusedException(
            refusalCause = declaredChannelOrder.cause,
        )
    }
    if (!reverseBits && permutation == null) return upstream
    return CanonicalDsdByteReader(upstream, reverseBits, permutation)
}
