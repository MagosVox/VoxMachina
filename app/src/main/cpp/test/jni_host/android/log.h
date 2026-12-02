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

// HOST stub of <android/log.h> for the JNI host suite: counts error-priority lines (g_logErrors is defined by the test).
#pragma once
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_ERROR 6
extern int g_logErrors;
inline int __android_log_print(int prio, const char*, const char*, ...) {
    if (prio == ANDROID_LOG_ERROR) ++g_logErrors;
    return 0;
}
