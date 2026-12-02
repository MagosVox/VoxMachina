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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.engine.session.SetCurRefusalKind

/**
 * The ONE shared sample-rate-refusal summary, called from
 * BOTH humanizers (`PlaybackCoordinator.humanizeRawError`, the production route; and
 * `SessionCreationDispatcher`'s sibling table) so the two cannot drift.
 *
 * The seam between a configurator's throw and the humanizer is string-only: the raw text
 * arrives as `"IllegalStateException: <message>"` (PSS catch site), so the refusal KIND is
 * carried as a marker inside the message (`SetCurRefusalKind.marker`, a prefix protocol)
 * and decoded here by `contains` — never `startsWith`.
 *
 * Three truthful summaries are defined here. [SUMMARY_LEGACY] is the retained legacy
 * string, not a fourth: it answers a raw message that carries no kind marker. Every sample-rate
 * throw site whose raw [matches] accepts carries the marker, so none produces it; it is reached
 * only when [matches] accepts some other raw containing "setCur". That is a known over-broad
 * substring match; retiring the match retires this string. The funnel-unavailable throw
 * (`Uac2StreamConfigurator` "SET_CUR unavailable", a contention timeout, not a device refusal)
 * is deliberately marker-less and is not matched — it falls to the generic E07 error. None of the
 * three names a downstream DAC: the device the Engine addressed may be a bridge (USB-to-optical) in
 * front of the listener's DAC, and the Engine does not know which answered. "The USB device"
 * names the thing addressed — a DAC or a bridge — and never the listener's phone, which
 * "the device" alone could mean on Android. The code stays E06 — testers report codes.
 */
object SetCurRefusalCopy {

    /** The fragment every raw string this object builds contains; [matches] also accepts the legacy marker "setCur". */
    const val RAW_FRAGMENT = "SET_CUR failed"

    /** [SetCurRefusalKind.NO_RESPONSE] — the transfer blocked to its timeout: an inference, so "did not answer". */
    const val SUMMARY_NO_RESPONSE = "The USB device did not answer the sample rate request"
    /** [SetCurRefusalKind.TRANSFER_REFUSED] — a prompt failure of the transfer itself; "refused" is a
     *  deliberately coarse word (what it covers: that constant's KDoc). */
    const val SUMMARY_REFUSED = "The USB device refused the sample rate request"
    /** [SetCurRefusalKind.REPORTED_DIFFERENT_RATE] — the device reported a rate other than the one requested. */
    const val SUMMARY_REPORTED_DIFFERENT_RATE = "The USB device reported a different sample rate than requested"
    /** Legacy summary, kept verbatim for a kind-less raw string. */
    const val SUMMARY_LEGACY = "DAC rejected the sample rate configuration"

    /** Does [raw] describe a sample-rate configuration refusal at all? (Both humanizers' arm guard.) */
    fun matches(raw: String): Boolean = raw.contains(RAW_FRAGMENT) || raw.contains("setCur")

    /**
     * The kind-marked raw message the UAC1 delivery site (`PacedStreamingSession`) throws;
     * the three UAC2 throw sites compose their own legacy-shaped text around the same
     * markers. Still contains [RAW_FRAGMENT]. The leading "UAC1" and the `[kind]` marker
     * are dossier vocabulary; the listener's collapsed banner shows only the summary, and the
     * expanded `detail` IS this whole string (house practice for raw detail) — kind, requested
     * rate, and the device's final report, NEVER the read series (the series lives in the
     * exporter).
     */
    fun rawMessage(
        kind: SetCurRefusalKind,
        requestedRateHz: Int,
        reportedRateHz: Int?,
        where: String,
    ): String {
        val report = when (kind) {
            SetCurRefusalKind.REPORTED_DIFFERENT_RATE ->
                if (reportedRateHz != null) "USB device reports $reportedRateHz Hz" else "USB device reported no rate"
            SetCurRefusalKind.NO_RESPONSE -> "no answer within the transfer timeout, inferred from elapsed time"
            SetCurRefusalKind.TRANSFER_REFUSED -> "transfer failed promptly"
        }
        return "UAC1 $RAW_FRAGMENT ${kind.marker} — requested $requestedRateHz Hz, $report ($where)"
    }

    /**
     * The summary for a raw string [matches] accepted, with the code (always E06).
     * Decode is `contains` on the kind marker so it holds behind the exception-class prefix
     * and any configurator wording before the marker.
     */
    fun summarize(raw: String): Pair<String, String> {
        val summary = when {
            raw.contains(SetCurRefusalKind.NO_RESPONSE.marker) -> SUMMARY_NO_RESPONSE
            raw.contains(SetCurRefusalKind.TRANSFER_REFUSED.marker) -> SUMMARY_REFUSED
            raw.contains(SetCurRefusalKind.REPORTED_DIFFERENT_RATE.marker) -> SUMMARY_REPORTED_DIFFERENT_RATE
            else -> SUMMARY_LEGACY
        }
        return summary to ErrorCode.SET_CUR_REJECTED
    }
}
