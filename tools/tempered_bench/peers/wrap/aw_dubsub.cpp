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

// Airwindows DubSub as a black-box CLI. Includes the plugin's own DSP source (found through -I on the fetched, untrusted folder)
// against the minimal VST stub in vst_stub/, then the shared main. See aw_main.inc for the command line.
#include "audioeffectx.h"
double g_peer_sample_rate = 44100.0;
#define PLUG_CLASS DubSub
#include "DubSub.cpp"
#include "DubSubProc.cpp"
#include "aw_main.inc"
