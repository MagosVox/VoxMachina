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

// A MINIMAL stand-in for the VST2 SDK base class, authored here for the peer bench.
// It declares only what an Airwindows plugin's own .cpp and Proc.cpp touch, so the plugin's DSP source compiles WITHOUT the
// Steinberg SDK and without any of the plugin's build files. Nothing in it is the SDK's text; it is the shape of the calls.
#pragma once
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <cstdio>
#include <set>
#include <string>

typedef int32_t VstInt32;
typedef intptr_t audioMasterCallback_t;
typedef void* audioMasterCallback;
enum VstPlugCategory { kPlugCategEffect = 1 };
constexpr int kVstMaxProgNameLen = 24;
constexpr int kVstMaxParamStrLen = 8;
constexpr int kVstMaxProductStrLen = 64;
constexpr int kVstMaxVendorStrLen = 64;

inline void vst_strncpy(char* dst, const char* src, size_t n) { std::strncpy(dst, src, n); dst[n] = 0; }
inline void float2string(float v, char* text, VstInt32 n) { std::snprintf(text, (size_t)n, "%f", (double)v); }

extern double g_peer_sample_rate;  // set by the wrapper before the plugin is constructed

class AudioEffect {
public:
    virtual ~AudioEffect() {}
};

class AudioEffectX : public AudioEffect {
public:
    AudioEffectX(audioMasterCallback, VstInt32, VstInt32) {}
    void setNumInputs(VstInt32) {}
    void setNumOutputs(VstInt32) {}
    void setUniqueID(unsigned long) {}
    void canProcessReplacing(bool = true) {}
    void canDoubleReplacing(bool = true) {}
    void programsAreChunks(bool = true) {}
    double getSampleRate() { return g_peer_sample_rate; }
};
