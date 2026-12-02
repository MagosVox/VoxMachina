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

package com.voxmachinaaudio.player.network

import java.io.File

/**
 * Resolves a file beneath `app/src/main/java` by walking up from the JVM
 * test process's working directory until an `app/src/main/java` directory
 * is found, then appending [relativePath] beneath it.
 *
 * Gradle's `:app:testDebugUnitTest` task sets the working directory to the
 * `app` module root, but other invocation paths (a single class run from an
 * IDE, a differently rooted CI checkout) can start the JVM elsewhere in the
 * repository tree — the walk-up tolerates either without hardcoding a
 * specific depth.
 *
 * **For source-shape pins only** (Rite of the Cleared Dockets, G1 CODA,
 * Fixup 1, T3 — Reductor: one locator, not three copies). A source-shape pin
 * is a JVM unit test that asserts a textual property of a production file's
 * own source (a catch-arm's ordering, a setup step running inside a `try`,
 * a branch's guard) because the behaviour it guards cannot be exercised
 * through a real socket/IO failure in this module without a static-mocking
 * dependency it does not carry. Such a pin locates its target by SIGNATURE —
 * a function/property declaration or another stable anchor string it
 * `indexOf`s from — never by line number, so it survives the file reflowing
 * around it. Callers still assert their own file's existence with their own
 * pin-specific failure message; this function only resolves the path.
 *
 * @param relativePath Path beneath `app/src/main/java`, e.g.
 *   `"com/voxmachinaaudio/player/network/plex/GdmClient.kt"`.
 * @return The resolved [File] — existence is the caller's own assertion.
 * @throws IllegalStateException if no `app/src/main/java` directory is found
 *   by walking up from the working directory.
 */
internal fun mainSourceFile(relativePath: String): File {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
    while (dir != null) {
        val candidate = File(dir, "app/src/main/java")
        if (candidate.exists()) return File(candidate, relativePath)
        dir = dir.parentFile
    }
    throw IllegalStateException("app/src/main/java root not found")
}
