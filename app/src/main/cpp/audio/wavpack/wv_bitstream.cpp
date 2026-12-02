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

#include "wv_bitstream.h"

namespace voxmachina::wavpack {

void RangeCoder::Init(const uint8_t* p, const uint8_t* e) noexcept {
    ptr = p;
    end = e;
    low  = 0;
    high = 0xFFFFFFFFu;
    exhausted = false;
    value = 0;
    if (end - ptr < 4) { exhausted = true; return; }
    value  = static_cast<uint32_t>(*ptr++) << 24;
    value |= static_cast<uint32_t>(*ptr++) << 16;
    value |= static_cast<uint32_t>(*ptr++) << 8;
    value |= static_cast<uint32_t>(*ptr++);
}

void RangeCoder::Refill() noexcept {
    low  = 0;
    high = 0xFFFFFFFFu;
    if (end - ptr < 4) { exhausted = true; return; }
    value  = static_cast<uint32_t>(*ptr++) << 24;
    value |= static_cast<uint32_t>(*ptr++) << 16;
    value |= static_cast<uint32_t>(*ptr++) << 8;
    value |= static_cast<uint32_t>(*ptr++);
}

} // namespace voxmachina::wavpack
