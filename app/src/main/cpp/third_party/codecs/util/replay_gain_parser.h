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

#pragma once

// ---------------------------------------------------------------------------
// Shared ReplayGain tag parsing helpers.
//
// Used by both flac_decoder_wrapper.cpp and ffmpeg_decoder_wrapper.cpp.
// Extracted here to eliminate ~90 lines of duplication.
//
// All functions operate on std::string values. They are pure (no global state)
// and defined inline in the .cpp to avoid ODR issues with multiple TUs.
// ---------------------------------------------------------------------------

#include <cmath>   // NAN, strtof
#include <cstdlib> // strtof
#include <string>

namespace voxmachina::rg {

// Tag key constants — used by both wrappers for dictionary lookups.
static constexpr const char* kReplayGainTrackGainKey = "REPLAYGAIN_TRACK_GAIN";
static constexpr const char* kReplayGainAlbumGainKey = "REPLAYGAIN_ALBUM_GAIN";
static constexpr const char* kReplayGainTrackPeakKey = "REPLAYGAIN_TRACK_PEAK";
static constexpr const char* kReplayGainAlbumPeakKey = "REPLAYGAIN_ALBUM_PEAK";

// Normalise U+2212 MATHEMATICAL MINUS (UTF-8: 0xE2 0x88 0x92) → U+002D HYPHEN-MINUS.
// Real taggers (fre:ac, beets) emit U+2212; strtof rejects it silently.
void NormaliseMinus(std::string* s);

// Strip a case-insensitive trailing " dB" suffix and leading/trailing whitespace.
void StripDbSuffix(std::string* s);

// Parse a gain dB string (e.g. "-4.20 dB", "−4.20 dB", "+1.5 dB", "4.2").
// Returns NAN on any failure (null input via overload, empty string, non-numeric).
float ParseGainDb(const std::string& raw);

// Parse a peak linear string (defensively strips trailing " dB"). Returns NAN on failure.
float ParsePeakLinear(const std::string& raw);

}  // namespace voxmachina::rg
