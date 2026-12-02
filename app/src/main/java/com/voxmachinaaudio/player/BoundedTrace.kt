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

package com.voxmachinaaudio.player

/**
 * Builds a bounded stack trace string, guarding against pathological exception chains
 * (deeply nested causes, hundreds of suppressed coroutine exceptions) that would
 * otherwise grow the StringWriter to tens of megabytes and trigger a secondary OOM
 * inside the crash handler itself.
 *
 * Extracted from [VoxMachinaApplication] as a package-level function so that [VoxLog] can
 * share the same bounded-trace logic without duplicating it.
 */
internal fun boundedTrace(
    throwable: Throwable,
    maxFrames: Int = 40,
    maxCauses: Int = 5,
    maxSuppressed: Int = 3,
): String {
    val sb = StringBuilder()
    var current: Throwable? = throwable
    var causesRemaining = maxCauses
    var first = true

    while (current != null && causesRemaining > 0) {
        if (!first) sb.append("Caused by: ")
        sb.append("${current.javaClass.name}: ${current.message}\n")

        val frames = current.stackTrace
        frames.take(maxFrames).forEach { sb.append("\tat $it\n") }
        if (frames.size > maxFrames) {
            sb.append("\t... ${frames.size - maxFrames} more frames truncated\n")
        }

        val suppressed = current.suppressed
        suppressed.take(maxSuppressed).forEach { sup ->
            sb.append("\tSuppressed: ${sup.javaClass.name}: ${sup.message}\n")
            sup.stackTrace.take(10).forEach { sb.append("\t\tat $it\n") }
        }
        if (suppressed.size > maxSuppressed) {
            sb.append("\t... ${suppressed.size - maxSuppressed} suppressed entries truncated\n")
        }

        first = false
        current = current.cause
        causesRemaining--
    }

    if (current != null) {
        sb.append("Caused by: ... (cause chain truncated after $maxCauses entries)\n")
    }

    return sb.toString()
}
