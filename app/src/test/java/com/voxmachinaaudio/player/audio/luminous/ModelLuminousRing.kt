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

package com.voxmachinaaudio.player.audio.luminous

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The modelled Luminous ring shared by the reader and the Sounding Line tests (Rite of the Sounding Line G1 / G2): extracted
 * unchanged from `LuminousRingReaderDiscardOnResetTest` so the model lives in ONE place. See that test's KDoc for what is
 * modelled and what is not (native CopySince semantics at luminous_ring.cpp 110-216; no epoch-stop, no overwrite-retry, no
 * lease expiry; the ring never overwrites slots). Every entry published has stamp `n * SPAN`; [seqsSeen] records the seq each
 * call requested, so a test counts polls by `seqsSeen.size` and reads the cursor from it.
 */
/** A ring that behaves as the native one does at CopySince, over a growing list of published entries. */
internal class ModelLuminousRing : LuminousRingSource {
    val seqsSeen = mutableListOf<Long>()
    var armed = false
    var epoch = 1
    var head = 0L                       // entries published so far; entry n has stamp n * SPAN
    var pres: LuminousContentClock.Presentation? = null

    fun publish(n: Int) { head += n }

    override fun copySince(seq: Long, buffer: ByteBuffer): Int {
        seqsSeen += seq
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val maxEntries = (buffer.capacity() - LuminousRingFormat.HEADER_BYTES) / LuminousRingFormat.ENTRY_BYTES
        for (i in 0 until LuminousRingFormat.HEADER_BYTES) buffer.put(i, 0)
        val wasArmed = armed
        armed = true
        var s = seq
        var flags = 0
        if (!wasArmed) {
            s = head
        } else if (s > head) {
            flags = flags or LuminousRingFormat.COPY_LAPPED
            s = head
        } else if (head - s > CAPACITY - 16) {
            flags = flags or LuminousRingFormat.COPY_LAPPED
            s = if (head > maxEntries) head - maxEntries else 0L
        }
        val copyMax = if (wasArmed) maxEntries else 0
        var count = 0
        var i = s
        while (count < copyMax && i < head) {
            val base = LuminousRingFormat.HEADER_BYTES + count * LuminousRingFormat.ENTRY_BYTES
            buffer.putInt(base + LuminousRingFormat.E_EPOCH, epoch)
            buffer.putLong(base + LuminousRingFormat.E_STAMP, i * SPAN)
            buffer.putInt(base + LuminousRingFormat.E_SPAN, SPAN)
            count++; i++
        }
        val p = pres
        flags = flags or LuminousRingFormat.COPY_OWNED
        if (wasArmed && p != null) flags = flags or LuminousRingFormat.COPY_PRESENTATION_VALID
        buffer.putInt(LuminousRingFormat.H_VERSION, LuminousRingFormat.FORMAT_VERSION)
        buffer.putInt(LuminousRingFormat.H_ENTRY_COUNT, count)
        buffer.putInt(LuminousRingFormat.H_FLAGS, flags)
        buffer.putInt(LuminousRingFormat.H_EPOCH, epoch)
        buffer.putLong(LuminousRingFormat.H_NEXT_SEQ, s + count)
        buffer.putLong(LuminousRingFormat.H_HEAD_SEQ, head)       // native writes the head it observed on every call
        if (wasArmed && p != null) {
            buffer.putInt(LuminousRingFormat.H_PRES_EPOCH, p.epoch)
            buffer.put(LuminousRingFormat.H_PRES_KIND, p.kind.toByte())
            buffer.put(LuminousRingFormat.H_PRES_PLAYING, if (p.playing) 1 else 0)
            buffer.put(LuminousRingFormat.H_PRES_VALID, 1)
            buffer.putInt(LuminousRingFormat.H_PRES_SPS, p.stampsPerSecond.toInt())
            buffer.putLong(LuminousRingFormat.H_PRES_HEARD_STAMP, p.heardStamp)
            buffer.putLong(LuminousRingFormat.H_PRES_AT_NS, p.atNs)
        }
        return count
    }

    companion object {
        /** The model's ring capacity (the lapped threshold is CAPACITY - 16, as native). */
        const val CAPACITY = 64
        const val SPAN = 1008
    }
}
