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

/* config.h — Vox Machina hand-authored replacement for CMake's
 * ConfigureChecks.cmake feature-probe step.
 * Values below are correct for every ABI this engine
 * targets (arm64-v8a / x86_64 NDK Clang) — Clang has supported
 * __builtin_bswap16/32/64 since long before any NDK level this project
 * requires, so HAVE_GCC_BYTESWAP is unconditionally true; zlib is linked
 * engine-wide already (CMakeLists.txt links `z` for CRC32 in the Sealed
 * Witness pipeline), so HAVE_ZLIB is true — this is required for
 * INV-3-complete capture of compressed ID3v2 frames (id3v2frame.cpp /
 * id3v2framefactory.cpp use zlib via tzlib.cpp when a frame's
 * Compression flag is set; without it those frames would silently fail
 * to decompress, which is exactly the kind of drop INV-3 forbids).
 */

#ifndef TAGLIB_CONFIG_H
#define TAGLIB_CONFIG_H

#define HAVE_GCC_BYTESWAP 1
#define HAVE_ZLIB 1

#endif
