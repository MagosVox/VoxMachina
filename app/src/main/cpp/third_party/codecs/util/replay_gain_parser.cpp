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

#include "replay_gain_parser.h"

#include <cmath>

namespace voxmachina::rg {

void NormaliseMinus(std::string* s) {
    // U+2212 in UTF-8 is the three-byte sequence E2 88 92.
    const char* needle = "\xe2\x88\x92";
    size_t pos = 0;
    while ((pos = s->find(needle, pos)) != std::string::npos) {
        s->replace(pos, 3, "-");
        pos += 1;
    }
}

void StripDbSuffix(std::string* s) {
    // Trim trailing whitespace first
    while (!s->empty() && (s->back() == ' ' || s->back() == '\t' || s->back() == '\r' || s->back() == '\n')) {
        s->pop_back();
    }
    // Check for case-insensitive " dB" or " DB" suffix
    if (s->size() >= 3) {
        const char c1 = (*s)[s->size() - 2];
        const char c2 = (*s)[s->size() - 1];
        if ((*s)[s->size() - 3] == ' ' &&
            (c1 == 'd' || c1 == 'D') &&
            (c2 == 'b' || c2 == 'B')) {
            s->resize(s->size() - 3);
        }
    }
    // Trim trailing whitespace again (after dB strip)
    while (!s->empty() && (s->back() == ' ' || s->back() == '\t')) {
        s->pop_back();
    }
    // Trim leading whitespace
    size_t start = 0;
    while (start < s->size() && ((*s)[start] == ' ' || (*s)[start] == '\t')) {
        ++start;
    }
    if (start > 0) s->erase(0, start);
}

float ParseGainDb(const std::string& raw) {
    std::string s = raw;
    NormaliseMinus(&s);
    StripDbSuffix(&s);
    if (s.empty()) return NAN;
    char* end = nullptr;
    float val = strtof(s.c_str(), &end);
    if (end == s.c_str() || *end != '\0') return NAN;
    // Reject non-finite inputs. strtof accepts "inf", "infinity",
    // and numeric overflows (e.g. "1e40") as ±infinity. Kotlin peak-ceiling math would
    // compute 1.0f / +Infinity = 0.0f → silent track. NaN already rejected above; also
    // reject ±infinity so the sentinel contract is finite-or-null end-to-end.
    if (!std::isfinite(val)) return NAN;
    return val;
}

float ParsePeakLinear(const std::string& raw) {
    std::string s = raw;
    StripDbSuffix(&s);
    if (s.empty()) return NAN;
    char* end = nullptr;
    float val = strtof(s.c_str(), &end);
    if (end == s.c_str() || *end != '\0') return NAN;
    // Reject non-finite inputs (see ParseGainDb for rationale).
    if (!std::isfinite(val)) return NAN;
    return val;
}

}  // namespace voxmachina::rg
