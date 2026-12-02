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

// The Rite of the True Seal — the certificate allowlist.
// Included by seal_check.cpp; CMake puts this directory on the include path for the
// main library (debug and release).
//
// Fingerprint source: Play Console → App signing → App signing key certificate → SHA-256.
// To add a cert after a Play signing key upgrade: append a new row.
// Remove old rows only after the prior APK version is fully retired from the install base.

#pragma once

#include <cstdint>

static const uint8_t kExpectedFingerprints[][32] = {
    {   // Play distribution cert — extracted 2026-04-15
        0x5A, 0x53, 0x0F, 0x58, 0xCC, 0x48, 0xA4, 0x58,
        0x68, 0xF4, 0x29, 0x55, 0x51, 0x05, 0xCF, 0x6F,
        0xCE, 0x08, 0x30, 0x19, 0x2C, 0xAF, 0x6A, 0x54,
        0xDE, 0x52, 0x0D, 0x39, 0x86, 0x40, 0xBF, 0xAD,
    },
    {   // Firebase App Distribution test cert — extracted 2026-05-02
        0xFE, 0xB2, 0xCF, 0x62, 0x1E, 0xEC, 0x45, 0xC4,
        0x3D, 0x4A, 0x2D, 0xA3, 0xF2, 0x99, 0x89, 0x78,
        0xB5, 0xE4, 0x44, 0x95, 0x7E, 0x69, 0x60, 0x13,
        0xB6, 0xAC, 0x2C, 0xD0, 0x88, 0x75, 0x93, 0xAA,
    },
};
