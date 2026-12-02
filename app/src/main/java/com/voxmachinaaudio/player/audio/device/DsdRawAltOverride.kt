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
 * Device-keyed native-DSD recognition overrides — seed table.
 *
 * ## GROUNDWORK / INERT — read this first
 * Nothing consumes this registry yet. It exists so the facts are captured and
 * reviewable. The scanner hook that would ACT on it — forcing an unmarked
 * alternate setting to native-DSD classification — is **not
 * built**: it crosses the fidelity-detection doctrinal line and awaits an
 * explicit doctrinal amendment. Until then this is dead data by construction:
 *   1. no caller reads it, and
 *   2. every entry is `trusted = false` (a future consumer must act only on
 *      trusted entries, and none are trusted).
 *
 * ## What these devices are
 * Native-DSD-capable DACs whose firmware exposes a real DSD alternate setting
 * but never sets the UAC2 RAW_DATA marker (`bmFormats` bit 31). Vox's normal
 * detection is marker-only ([com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner]),
 * so these devices are witnessed as PCM and ride DoP (bit-identical DSD). A
 * future override would force the named alt to native classification and stream
 * via the existing packing path (which already emits U32_BE by construction).
 *
 * ## Provenance & licence
 * Transcribed as **facts** (vid / pid / altsetting / format) from the Linux
 * kernel `sound/usb/quirks.c` `snd_usb_interface_dsd_format_quirks()` cohort.
 * Facts, not code — no GPL text is copied. We take the kernel's word for the
 * SEED only; `trusted` is earned by field confirmation (clean native play +
 * Sealed Witness reconciliation), never by transcription alone.
 *
 * ## Exclusions (safety)
 * - **ITF-USB / "2b" cohort** (TEAC / Esoteric / Denon / Marantz / Luxman —
 *   kernel `QUIRK_FLAG_ITF_USB_DSD_DAC`) is EXCLUDED by construction. Those
 *   reuse one shared alt for PCM and DSD and require a vendor mode-switch
 *   control transfer; a bare classification override would stream DSD into a
 *   PCM-mode endpoint → full-scale noise. The deny-list is enforced by
 *   `DsdRawAltOverrideTest`.
 * - **Non-`U32_BE` formats** (one Amanero `U32_LE` firmware rev; Playback
 *   Designs U16/U8) are out of scope — the packer emits only U32_BE today.
 */
object DsdRawAltOverride {

    /**
     * On-wire DSD container packing. Only [U32_BE] is emitted by the engine
     * today; the rest are reserved so a future entry can record them without a
     * schema change. Authoring a non-`U32_BE` entry is out of scope here —
     * it would require a packer change.
     */
    enum class Format { U32_BE, U32_LE, U16_LE, U8 }

    /**
     * One device's unmarked-native override.
     *
     * @param altSetting the alternate setting (on the playback audio-streaming
     *   interface) that is native DSD despite carrying no RAW_DATA marker. The
     *   kernel constrains only altsetting, not interface number.
     * @param bcdDeviceAllow if non-null, the override applies ONLY to these
     *   `bcdDevice` (firmware-revision) values — used where the kernel
     *   discriminates format by firmware (Amanero Combo384).
     * @param trusted false until a real device confirms clean native play. A
     *   consumer MUST act only on trusted entries. Ships false for every seed.
     */
    data class Entry(
        val vendorId: Int,
        val productId: Int,
        val altSetting: Int,
        val model: String,
        val format: Format = Format.U32_BE,
        val bcdDeviceAllow: Set<Int>? = null,
        val trusted: Boolean = false,
    )

    /**
     * Seed cohort — Linux `snd_usb_interface_dsd_format_quirks()` U32_BE
     * entries, ITF-USB and non-BE excluded. All `trusted = false`.
     * Keyed via [key] — `(vendorId.toLong() shl 16) or productId.toLong()`. Long
     * arithmetic is required: Int `shl 16` on a high VID would overflow to a
     * negative key. A future consumer must key the same way.
     */
    private val KNOWN: Map<Long, Entry> = buildMap {
        register(Entry(0x139f, 0x5504, altSetting = 2, model = "Nagra DAC"))
        register(Entry(0x20b1, 0x3089, altSetting = 2, model = "Mola-Mola DAC"))
        register(Entry(0x2522, 0x0007, altSetting = 2, model = "LH Labs Geek Out 1V5"))
        register(Entry(0x2522, 0x0009, altSetting = 2, model = "LH Labs Geek Pulse X Infinity 2V0"))
        register(Entry(0x2522, 0x0012, altSetting = 2, model = "LH Labs VI DAC Infinity"))
        register(Entry(0x2772, 0x0230, altSetting = 2, model = "Pro-Ject Pre Box S2 Digital"))

        register(Entry(0x0d8c, 0x0316, altSetting = 3, model = "Hegel HD12 DSD"))
        // The Bit Opus #3 also sets the RAW_DATA marker — redundant under
        // bit-31 trust (harmless no-op); kept for completeness with the kernel cohort.
        register(Entry(0x10cb, 0x0103, altSetting = 3, model = "The Bit Opus #3"))
        register(Entry(0x16d0, 0x06b2, altSetting = 3, model = "NuPrime DAC-10"))
        register(Entry(0x16d0, 0x06b4, altSetting = 3, model = "NuPrime HD-AVP/AVA"))
        register(Entry(0x16d0, 0x0733, altSetting = 3, model = "Furutech ADL Stratos"))
        register(Entry(0x16d0, 0x09d8, altSetting = 3, model = "NuPrime IDA-8"))
        register(Entry(0x16d0, 0x09db, altSetting = 3, model = "NuPrime DAC-9"))
        register(Entry(0x16d0, 0x09dd, altSetting = 3, model = "Encore mDSD"))
        register(Entry(0x16d0, 0x0ab1, altSetting = 3, model = "PureAudio APA DAC"))
        register(Entry(0x16d0, 0xeca1, altSetting = 3, model = "PureAudio Lotus DAC5"))
        register(Entry(0x1db5, 0x0003, altSetting = 3, model = "Bryston BDA3"))
        register(Entry(0x20a0, 0x4143, altSetting = 3, model = "WaveIO USB Audio 2.0"))
        register(Entry(0x22e1, 0xca01, altSetting = 3, model = "HDTA Serenade DSD"))
        register(Entry(0x249c, 0x9326, altSetting = 3, model = "M2Tech Young MkIII"))
        register(Entry(0x2616, 0x0106, altSetting = 3, model = "PS Audio NuWave DAC"))
        register(Entry(0x2622, 0x0041, altSetting = 3, model = "Audiolab M-DAC+"))
        register(Entry(0x2622, 0x0061, altSetting = 3, model = "LEAK Stereo 230"))
        register(Entry(0x278b, 0x5100, altSetting = 3, model = "Rotel RC-1590"))
        register(Entry(0x27f7, 0x3002, altSetting = 3, model = "W4S DAC-2v2SE"))
        register(Entry(0x29a2, 0x0086, altSetting = 3, model = "Mutec MC3+ USB"))
        register(Entry(0x6b42, 0x0042, altSetting = 3, model = "MSB Technology"))

        // --- Amanero Combo384, alt 2, firmware-discriminated ---
        // bcdDevice 0x19b / 0x203 → U32_BE (INCLUDED); 0x199 → U32_LE (EXCLUDED — packer emits BE only).
        register(
            Entry(
                0x16d0, 0x071a, altSetting = 2, model = "Amanero Combo384",
                bcdDeviceAllow = setOf(0x19b, 0x203),
            ),
        )
        register(Entry(0x16d0, 0x0a23, altSetting = 2, model = "Amanero Combo384 (second PID)"))
    }

    /**
     * The override entry for this device, or null if none.
     * Null = no override; normal marker-based detection applies.
     *
     * NOTE: returns the entry regardless of [Entry.trusted]. A consumer that
     * would ACT on it MUST gate on `.trusted` — and no seed entry is trusted.
     */
    fun overrideFor(vendorId: Int, productId: Int): Entry? =
        KNOWN[key(vendorId, productId)]

    /** Snapshot of all seeded entries (diagnostics / tests). */
    fun all(): Collection<Entry> = KNOWN.values

    private fun MutableMap<Long, Entry>.register(entry: Entry) {
        put(key(entry.vendorId, entry.productId), entry)
    }

    private fun key(vendorId: Int, productId: Int): Long =
        (vendorId.toLong() shl 16) or productId.toLong()
}
