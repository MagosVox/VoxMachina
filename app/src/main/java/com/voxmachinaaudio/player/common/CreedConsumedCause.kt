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

package com.voxmachinaaudio.player.common

/**
 * WHY the stored `MODULATED_DSD` creed was consumed:
 * the cause the witness SAW, decided at the consume instant from the DAC profile actually witnessed and
 * persisted in the same store edit as the notice flag. The listener-facing sentence is chosen from this value
 * at display time and never from live diagnostics (a detach, a cold open or another DAC in between would
 * otherwise name a cause the witness never saw). Persisted by [name]; an absent or unknown value (a flag
 * raised by an older build) reads as [NO_NATIVE_DSD].
 */
enum class CreedConsumedCause {
    /** The witnessed DAC offers no native DSD the modulator can ride. */
    NO_NATIVE_DSD,

    /** The witnessed DAC advertises native DSD only in a container the Engine cannot send (the narrowed C). */
    UNSENDABLE_CONTAINER,

    /**
     * A per-DAC rate or depth pin the
     * listener held was removed. Owned by the sweep's own keys in the notice store, never by the creed's
     * consumption slot, so it neither overwrites nor is overwritten by the causes above.
     */
    PINS_RETIRED,
}

/**
 * The ViewModel's mirror of the persisted notice set: [head] is what the surfaces show, [acknowledged] the cause just
 * acknowledged and not yet reported cleared by the store (it masks a stale echo of that cause).
 */
internal data class CreedNoticeMirror(val head: CreedConsumedCause?, val acknowledged: CreedConsumedCause?)

/** The mirror after the surface acknowledged [shown]: it drops only when [shown] IS the head (a cause not at the head is cleared in the store alone). */
internal fun mirrorAfterAcknowledge(mirror: CreedNoticeMirror, shown: CreedConsumedCause): CreedNoticeMirror =
    if (mirror.head == shown) CreedNoticeMirror(head = null, acknowledged = shown) else mirror

/**
 * The mirror after the store emitted its head cause [stored]: the acknowledged mask lapses as soon as the store reports a
 * different head (or none), and a stored head equal to the still-masked cause is hidden.
 */
internal fun mirrorOnStoreEmit(mirror: CreedNoticeMirror, stored: CreedConsumedCause?): CreedNoticeMirror {
    val acknowledged = if (stored != mirror.acknowledged) null else mirror.acknowledged
    return CreedNoticeMirror(head = if (stored != null && stored == acknowledged) null else stored, acknowledged = acknowledged)
}
