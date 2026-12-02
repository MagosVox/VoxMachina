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

package com.voxmachinaaudio.player.audio

/**
 * USB bus speed class. Determines isochronous timing semantics.
 *
 * **Inferred, not authoritative.** Android does not expose negotiated link speed.
 * Classification is derived from `bcdUSB` and endpoint `bInterval` per USB 2.0
 * §5.6.4. The inference is labeled throughout the model via the companion
 * `usbSpeedClassInferred` flag on [DescriptorProfile].
 *
 * [SUPER] is reserved but currently classified as [HIGH] because Android cannot
 * confirm actual link speed. HIGH and SUPER share identical microframe timing
 * (125µs), so the packet rate formula is correct regardless.
 *
 * Classification rules:
 * - `bcdUSB < 0x0200` → [FULL] (USB 1.x can only operate at full-speed)
 * - `bcdUSB >= 0x0200` → infer from audio endpoint bInterval:
 *   - bInterval 1–4 → [HIGH] (USB 2.0 §5.6.4: HS isochronous MUST use 1–4)
 *   - bInterval > 4 → [FULL] (full-speed isochronous timing)
 * - `bcdUSB >= 0x0300` → [HIGH] (not SUPER — link speed unconfirmed)
 */
enum class UsbSpeedClass {
    /** USB 1.x or full-speed USB 2.0. Frame period = 1ms. */
    FULL,
    /** USB 2.0 high-speed (or USB 3.x at high-speed timing). Microframe period = 125µs. */
    HIGH,
    /** Reserved. Currently unused — classified as [HIGH] until Android exposes link speed. */
    SUPER,
}
