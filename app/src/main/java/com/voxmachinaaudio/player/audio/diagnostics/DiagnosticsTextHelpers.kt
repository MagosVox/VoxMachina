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

package com.voxmachinaaudio.player.audio.diagnostics

/**
 * Null-token helpers for the Advanced Diagnostics text export.
 *
 *
 * Doctrine: silence is data. A field that is null is not the same as a field
 * that is missing. The export must name every field of every bounded type,
 * populated or not, with an explicit null token. These helpers make the
 * convention machine-enforced rather than hand-spelled at every call site.
 *
 * Convention (locked at preflight):
 *   `(null)`  — genuinely-null scalar or whole object.
 *   `(unset)` — distinct "not configured" semantic at the data class boundary.
 *               Reserved for future use; no field on the bounded reachable
 *               graph distinguishes "unset" from "null" today.
 *   `NaN`     — preserved verbatim. No field on the bounded reachable graph
 *               currently surfaces NaN at the diagnostic surface (the
 *               ReplayGain JNI bridge collapses all-NaN to whole-object null
 *               and partial-NaN to per-field null), but [appendNan] is
 *               provided defensively for any future scalar that does.
 *
 * The exporter builder consumes these helpers; do not bypass.
 */

/** Sentinel for genuinely-null values. Round-trips cleanly to JSON if a
 *  future migration fires (`(null)` is unambiguously a string sentinel,
 *  not a parser-confusable bareword). */
internal const val NULL_TOKEN: String = "(null)"

/** Sentinel for "not configured" semantics distinct from null. Reserved. */
internal const val UNSET_TOKEN: String = "(unset)"

/**
 * Append a `key: value` line. Null values render as [NULL_TOKEN].
 *
 * If [key] is empty, the colon and space are omitted — the line is the value
 * (or [NULL_TOKEN]) on its own. Useful for emitting list lines that share a
 * section with labelled fields.
 *
 * The trailing newline is always emitted.
 */
internal fun StringBuilder.appendNullable(key: String, value: Any?) {
    val rendered = value?.toString() ?: NULL_TOKEN
    if (key.isEmpty()) {
        append(rendered)
    } else {
        append(key).append(": ").append(rendered)
    }
    append('\n')
}

/**
 * Append a `key: value` line for a [Float] scalar, preserving NaN verbatim.
 *
 * Null renders as [NULL_TOKEN]. NaN renders as `NaN` (per the convention,
 * not as `(null)` — NaN is in-band data, not absence). All other floats
 * render via [Float.toString].
 *
 * Empty [key] suppresses the `key: ` prefix.
 */
internal fun StringBuilder.appendNan(key: String, value: Float?) {
    val rendered = when {
        value == null -> NULL_TOKEN
        value.isNaN() -> "NaN"
        else -> value.toString()
    }
    if (key.isEmpty()) {
        append(rendered)
    } else {
        append(key).append(": ").append(rendered)
    }
    append('\n')
}

/**
 * Append a `key: value` line for a [Double] scalar, preserving NaN verbatim.
 *
 * See [appendNan] for `Float`; same convention.
 */
internal fun StringBuilder.appendNan(key: String, value: Double?) {
    val rendered = when {
        value == null -> NULL_TOKEN
        value.isNaN() -> "NaN"
        else -> value.toString()
    }
    if (key.isEmpty()) {
        append(rendered)
    } else {
        append(key).append(": ").append(rendered)
    }
    append('\n')
}
