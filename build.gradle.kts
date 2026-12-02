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

// R8 version pin — workaround for R8 9.1.31 regression.
// R8 9.1.31 (bundled with AGP 9.1.0) corrupts exception handler tables for a
// specific Kotlin try/catch/finally + coroutine pattern, producing SIGSEGV on
// ARM64 ART (Android 16, S24 Ultra). R8 9.0.32 is confirmed stable under the
// same conditions. Pin until the regression is fixed in a later 9.1.x release.
// Filed: https://issuetracker.google.com → component "Shrinker (R8)"
buildscript {
    dependencies {
        classpath("com.android.tools:r8:9.0.32")
    }
}

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.compose.screenshot) apply false
    kotlin("jvm") version libs.versions.kotlin.get() apply false
}