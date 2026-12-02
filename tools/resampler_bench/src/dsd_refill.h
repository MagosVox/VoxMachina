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

// The production DSD refill, ONE named constant for the bench: bytes PER CHANNEL per decimator call, as
// DsdToPcmSource.kt:135-139 (readChunkBytesPerChannel = 4096) feeds MultiStageDsdDecimator. Included by dsd_probe.cpp and dsd_time.cpp; read as TEXT by
// config.py (DSD_REFILL_BYTES), so the C++ drivers and the Python harness cannot disagree. Change the production refill: change this line only.
#pragma once
#include <cstddef>
constexpr std::size_t DSD_REFILL_BYTES = 4096;
