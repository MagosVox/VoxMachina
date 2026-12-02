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

package com.voxmachinaaudio.player.audio.hvc

/**
 * Pure decision logic for the session-resume resync decision.
 *
 * Extracted from [com.voxmachinaaudio.player.service.PlaybackService.dispatchHvcResyncBody]
 * to provide a testable boundary for the
 * session-resume SET_CUR dispatch decision.
 *
 * **No I/O.** This object performs no USB transfers, no coroutine dispatch, and holds
 * no state. Callers (PlaybackService) consume the boolean result and perform I/O
 * when true; the I/O layer is covered separately by HvcVolumeWriterTest.
 *
 * Decision rule: issue a re-sync SET_CUR if and only if:
 * - [capability] is non-null, AND
 * - [capability.isUsable] is true, AND
 * - [fuId] is non-null (usable FU id available in ScannerResult), AND
 * - [acInterfaceNumber] is non-null (AC interface available in ScannerResult).
 *
 * Null [fuId] or [acInterfaceNumber] corresponds to a non-usable capability or a
 * legacy bare-name cache entry — both are safe to skip without SET_CUR issuance.
 */
internal object HvcResyncDecider {

    /**
     * Returns true if a session-resume re-sync SET_CUR should be issued.
     *
     * @param capability          HVC capability from the current ScannerResult.
     *                            Null when no device is attached or scan has not completed.
     * @param fuId                Feature Unit entity ID from the current ScannerResult.
     *                            Null for non-usable capability or legacy cache entries.
     * @param acInterfaceNumber   AC interface number from the current ScannerResult.
     *                            Null for non-usable capability or legacy cache entries.
     */
    fun shouldResync(
        capability: HvcCapability?,
        fuId: Int?,
        acInterfaceNumber: Int?,
    ): Boolean =
        capability != null &&
            capability.isUsable &&
            fuId != null &&
            acInterfaceNumber != null
}
