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

import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

/**
 * Stable error codes for user-facing error messages.
 *
 * Keyed to error *meaning*, not source line — stable across refactors.
 * Appended as `[EXX]` to all user-facing error summaries.
 * Testers report the code, developers grep this table.
 *
 * Ranges: E01-E19 = runtime/session, E20-E39 = track rejection (fold-exempt, [isTrackRejection]; FULL since E39, so the
 * next track-rejection code must amend this range),
 * E40+ = runtime codes assigned after E01-E19 were exhausted (E40 [MODULATED_STARVATION], E41
 * [MODULATOR_INPUT_ALTERED]); they fold by count like the E01-E19 band. Gaps intentional — allows future codes without renumbering.
 */
object ErrorCode {
    const val DAC_DISCONNECTED     = "E01"
    const val FILE_UNREADABLE      = "E02"
    const val TRANSPORT_ERROR      = "E03"
    const val FORMAT_MISMATCH      = "E04"
    const val DAC_BUSY             = "E05"
    const val SET_CUR_REJECTED     = "E06"
    const val PLAYBACK_ERROR       = "E07"

    const val PERMISSION_DENIED    = "E08"
    const val NO_PROFILES          = "E09"
    const val SCAN_FAILED          = "E10"
    const val START_REFUSED        = "E11"
    const val AUDIO_FOCUS_DENIED   = "E12"
    const val TRIAL_EXPIRED        = "E13"
    const val DRAIN_TIMEOUT        = "E14"
    /** Network probe failure (open, auth, codec, SSRF, transcoding). */
    const val NETWORK_PROBE_FAILED = "E15"
    /** Unverifiable fidelity on the network download path: the server delivered
     *  `application/octet-stream` where a specific audio MIME was advertised, erasing
     *  the MIME evidence the transcoding verification chain requires. The download is
     *  refused — refusal-only, recovery is server-side (firmware / MIME configuration).
     *  Distinct from [NETWORK_PROBE_FAILED]: E15 covers genuine MIME mismatches
     *  (transcoding detected; bubble surface), E16 covers the unverifiable cohort
     *  (Synology MediaServer on older DSM; dialog surface). */
    const val NETWORK_MIME_UNVERIFIABLE = "E16"
    /** A modulated stream stalled under the `MODULATED_DSD` policy. A
     *  runtime/session code that is CAUSE-NEUTRAL: it says the modulated stream stopped, never why. It
     *  is distinct from [FILE_UNREADABLE] (E02, "Decoder starvation" - the DECODER produced no audio):
     *  both humanizer tables map the raw message by [MODULATED_STALL_MARKER], checked BEFORE the E02
     *  "starvation" substring and sharing no text with it. THREE typed sites raise it: the
     *  stall fuse of a modulated session (both `PacedStreamingSession` starvation throw sites select
     *  this text by domain, `starvationMessageFor`), the modulator producer's own failure (a reader
     *  exception that would otherwise end the track as a silent clean EOS), and a launch whose first
     *  fill proves the rate unsustainable with no lower eligible rate
     *  (`ModulatorUnsustainableAtAdmission`; that one carries its own class-keyed copy). None of the
     *  three claims a cause: the marker names the stream, not the modulator. */
    const val MODULATED_STALL      = "E17"
    /** Raw-message marker the modulated-stall throws embed; both humanizer tables key on it.
     *  Must never contain the E02 substring "starvation". */
    const val MODULATED_STALL_MARKER = "modulated stream stalled"
    /** Raw-message marker of a DSD-FILE producer failure that is not an end of stream: a non-`Exception` `Throwable` (an `Error`) out of the native-DSD / DoP file reader's
     *  producer thread, raised at the consumer by `BufferedDsdByteReader` so the track ends as a failure and not as
     *  a clean, truncated end of stream. Both humanizer tables fold it into the EXISTING cause-neutral DSD-file
     *  sentence ("DSD file could not be processed", [TRANSPORT_ERROR]) - no new copy, no new code, and never the
     *  parse-failure sentence ("unsupported or corrupt"), which would name a cause an Error does not show. Must never
     *  contain the E02 substring "starvation" nor the open-failed arm's "open failed:", and shares no text with
     *  [MODULATED_STALL_MARKER]. */
    const val DSD_FILE_READ_FAILED_MARKER = "dsd file read failed"
    /** The tail of the admission-floor exception's text ("<rate> cannot be sustained and no lower DSD rate
     *  is available"): the coordinator's raw-text humanizer keys the floor's own copy on it, BEFORE the
     *  generic [MODULATED_STALL_MARKER] arm (the dispatcher's table keys the same case by class). */
    const val MODULATED_ADMISSION_FLOOR_MARKER = "cannot be sustained and no lower DSD rate is available"
    /** The native transport's refusal to open a stream whose endpoint `wMaxPacketSize` cannot carry one audio
     *  frame of the opened format (`usb_iso_transport.cpp`, the `g_last_error` it sets before returning false;
     *  the C++ string and this constant are the same text, pinned by a source test). The raw message reaches the
     *  humanizer as `Native transport open failed: <marker>`, so both tables key on this marker AHEAD of the
     *  generic open-failed arm (which reads "Connection to DAC lost", E01) and type it [TRANSPORT_ERROR] (E03). */
    const val TRANSPORT_PACKET_BELOW_FRAME_MARKER = "max_packet_size_below_one_frame"
    /** The listener-facing summary of a [TRANSPORT_PACKET_BELOW_FRAME_MARKER] refusal (both humanizer tables). */
    const val TRANSPORT_PACKET_BELOW_FRAME_SUMMARY =
        "Transport error — the DAC's packet capacity, as the Engine reads it, is smaller than one audio frame of this format"
    /** The listener-facing summary of a SET_INTERFACE refusal whose errno is not a device-gone one
     *  (`SetInterfaceRefusal`): both humanizer tables key it AHEAD of the generic
     *  open-failed arm and type it [TRANSPORT_ERROR] (E03). It names the stream and the stop and no culprit: the refusal may come from the phone before any request reaches the DAC, or from the DAC, and the sentence asserts neither. A device-gone refusal stays E01. */
    const val SET_INTERFACE_REFUSED_SUMMARY = "The Engine could not open the stream — playback stopped."
    /** The Engine lowered the creed's EFFECTIVE DSD rate after the modulator was CERTAINLY the cause of
     *  a starving transport. A
     *  runtime/session code - NOT a track rejection - so it folds by count in the error inbox; it sits
     *  in E01-E19 because the track-rejection range E20-E39 is fold-exempt by design
     *  ([isTrackRejection]). The stored rate is untouched; the Engine holds the cap. Raised as a typed
     *  [EngineError] directly (it never passes through a humanizer table). */
    const val MODULATOR_STEPPED_DOWN = "E18"
    /** The modulator's loop-stability reset fired (|v| > 4): a safety event of the loop,
     *  INDEPENDENT of any starvation verdict, confessed at most once per window as a typed
     *  [EngineError] with no count in its text (so repeats fold by count). Runtime/session range for
     *  the same reason as [MODULATOR_STEPPED_DOWN]. */
    const val MODULATOR_OVERLOAD = "E19"
    /** A modulated DSD session is starving and the Engine did NOT lower the rate: the cause could not be determined with certainty
     *  (only a certain cause steps down), or the rate is already at the lowest the DAC and the source allow,
     *  or the cause is certain but the listener has since left the creed (a policy change takes effect at
     *  the next track, so the running session is not re-capped or restarted). SUSTAINED starvation (every
     *  sample of the watch's window of at least 2.5 s starving) is never silent: this is the confession;
     *  a burst that never fills a window is a known limit. It is keyed on the SESSION being the
     *  modulated family, not on the live policy.
     *  Three arms under one code, with distinct summaries so they fold separately; raised as a typed
     *  [EngineError] (never humanized). E01-E19 are exhausted and E20-E39 is the fold-exempt
     *  track-rejection band (full: E39 is its last code), so this is the first code above it; it folds by count. */
    const val MODULATED_STARVATION = "E40"
    /** The modulator replaced a NON-FINITE sample (one that was not a finite number) with zero on its way
     *  into its loop. The non-finite arm ONLY: the CLIP arm is not on
     *  the listener's surface, so a loop step held at the input clamp is counted in the diagnostics export
     *  and raises no error. An "at least one since the last confession" signal, cooled, with no count in
     *  its text (the count rides the diagnostics export). INDEPENDENT of any starvation verdict and of
     *  [MODULATOR_OVERLOAD]. Raised as a typed [EngineError] (never humanized); the same range reasoning
     *  as [MODULATED_STARVATION] - above the fold-exempt rejection band, folding by count. */
    const val MODULATOR_INPUT_ALTERED = "E41"

    const val SKIP_NO_RATE         = "E20"
    const val SKIP_NO_CHANNEL      = "E21"
    const val SKIP_NO_REGIME       = "E22"
    const val SKIP_UNSUPPORTED     = "E23"
    const val SKIP_PACKET_EXCEEDED = "E24"
    const val SKIP_BLACKLISTED     = "E25"
    const val SKIP_NO_PROFILES     = "E26"
    const val SKIP_NO_HEADROOM     = "E27"
    const val SKIP_NO_NATIVE_DSD   = "E28"

    /**
     * The closing clause of the Bit Perfect skip for a DAC that advertises native DSD only in a container the
     * Engine cannot send (`SessionCreationDispatcher.humanizeRejection`, `NO_NATIVE_DSD`): the Engine's limit,
     * not the DAC's. The one substring the coordinator's untyped fallback (`PlaybackCoordinator.inferSkipCode`)
     * keys on to keep that skip's code at [SKIP_NO_NATIVE_DSD] (E28); the sentence carries no "native DSD"
     * substring for the generic arm to find, so the binding is by this shared constant, never by luck. This wording is fixed; never reword it.
     */
    const val UNSENDABLE_NATIVE_DSD_PHRASE = "The Engine cannot send this DSD rate over the native input the DAC advertises"
    const val SKIP_NO_DOP          = "E29"
    const val SKIP_ALL_EXHAUSTED   = "E30"
    const val SKIP_LOSSY_BIT_PERFECT = "E31"
    /** DSD source with `channelCount > 2` rejected under BIT_PERFECT. Distinct from
     *  [SKIP_NO_NATIVE_DSD] for diagnostic clarity — multichannel DSD-under-BP is a
     *  policy-doctrine mismatch, not a DAC-capability mismatch. */
    const val SKIP_MULTICHANNEL_DSD = "E32"
    /** WavPack-DSD file whose channel count could not be safely established at
     *  dispatch time — either it declares more channels than the Engine's ceiling, or
     *  the probe's admission-time read diverges from what the decoder itself
     *  determines once opened (the engine is the sole authority on channel count).
     *  Distinct from [SKIP_MULTICHANNEL_DSD] — this is a decoder-capability /
     *  truth-consistency refusal, not a DAC bit-perfect policy refusal. */
    const val SKIP_MULTICHANNEL_WVDSD = "E33"
    /** DSDIFF file whose CHNL chunk declares a speaker channel order the Engine's
     *  resolver does not recognize as a canonical layout — nameable-but-unhandled,
     *  distinct from an unnameable WavPack layout ([SKIP_MULTICHANNEL_WVDSD]). The
     *  Engine refuses rather than fold the file under an assumed WAVEX order. */
    const val SKIP_MULTICHANNEL_DSDIFF_DECLARED = "E34"
    /** A DSD source, on EITHER lane (local file or network stream), that the Engine refused
     *  rather than hand to a general-purpose decoder that would convert it to PCM: the
     *  container structure its own parser rejected after recognising the magic; a DSD rate
     *  outside the table the Engine models; compressed DSD over a network stream
     *  (DST-compressed DFF or WavPack-DSD); or a source the Engine did not recognise as DSD
     *  before decoding whose decoder then reported a DSD codec (the network resolver's
     *  Step 6-bis-D, and its local twin at the probe). A
     *  refusal is a condition of the FILE, whichever lane carried it — distinct from
     *  [NETWORK_PROBE_FAILED] (E15, link conditions: open, auth, transport, transcoding),
     *  which a refused container must never be reported as. Fold-exempt by range
     *  (E20-E39, [isTrackRejection]). */
    const val SKIP_DSD_CONTAINER_REFUSED = "E35"
    /** A source the `MODULATED_DSD` policy cannot carry: the
     *  creed's PCM modulation path cannot deliver the track (the four typed reasons
     *  NO_NATIVE_ALT, SOURCE_RATE_FAMILY, OVERSAMPLING_FLOOR and UNDELIVERABLE - never silently
     *  played through a PCM alternate), or the DSD file is multichannel (the creed carries stereo
     *  native DSD only). Distinct from [SKIP_NO_NATIVE_DSD] (E28, the DAC lacks a native alternate at
     *  the rate) and [SKIP_MULTICHANNEL_DSD] (E32, whose copy names Bit Perfect and is false
     *  under the creed). Fold-exempt by range (E20-E39, [isTrackRejection]). */
    const val SKIP_MODULATED_DSD   = "E36"
    /** A track played as PCM (a PCM source, or DSD played as PCM) that the Wide policy's output choice
     *  (a rate, a bit depth, or both) cannot carry: the Wide output
     *  choice leaves no output format, among those the DAC has witnessed, that fits this track's
     *  sample rate and channel count. DSD played as PCM takes the Wide pair, like every source.
     *  A condition of the choice and the track, not of the DAC. Fold-exempt
     *  by range (E20-E39, [isTrackRejection]). */
    const val SKIP_WIDE_OUTPUT_TARGET = "E37"
    /** The phrase the E37 sentence carries, the one substring `PlaybackCoordinator.inferSkipCode`
     *  keys on; bound by this shared constant so the sentence and the arm cannot drift. */
    const val WIDE_OUTPUT_TARGET_PHRASE = "matching the Wide output choice"
    /** A DSD source the Wide policy cannot play because the DAC offers no PCM output to carry the
     *  conversion. A condition of the DAC's offer and the policy's
     *  creed (DSD is played as PCM), not of the track. Fold-exempt by range (E20-E39, [isTrackRejection]). */
    const val SKIP_WIDE_NO_PCM_OUTPUT = "E38"
    /** The stable tail the E38 sentence carries, the one substring `PlaybackCoordinator.inferSkipCode`
     *  keys on; bound by this shared constant so the sentence and the arm cannot drift. */
    const val WIDE_NO_PCM_OUTPUT_PHRASE = "offers no PCM output to carry it"
    /** A source whose channel layout the Wide policy cannot mix down to stereo: Wide plays every source in stereo (mono on a DAC with no stereo output), and only 3.0 and
     *  5.1 have a mixdown. A condition of the layout, not of the DAC. Fold-exempt by range (E20-E39,
     *  [isTrackRejection]). */
    const val SKIP_WIDE_NO_STEREO_MIXDOWN = "E39"
    /** The phrase the E39 sentence carries, keyed on by `PlaybackCoordinator.inferSkipCode`. */
    const val WIDE_NO_STEREO_MIXDOWN_PHRASE = "no stereo mixdown"

    /**
     * The phrase every E36 refusal sentence carries ("... the DSD Modulated policy ..."), the one
     * substring the coordinator's untyped fallback (`PlaybackCoordinator.inferSkipCode`) keys on. It is
     * composed from the creed's one name ([MODULATED_DSD_DISPLAY_NAME]) plus " policy", so it cannot drift
     * from the picker. The TYPED door (`SessionCreationDispatcher.rejectionErrorCode`) is keyed on
     * the REASON and never on this.
     */
    const val MODULATED_POLICY_PHRASE = "$MODULATED_DSD_DISPLAY_NAME policy"

    /**
     * True if [code] falls in the DECLARED track-rejection range E20-E39 — not a
     * hardcoded ceiling at the current max assigned code ([SKIP_MULTICHANNEL_DSD],
     * E32). Keying on the declared range means a future E33..E39 skip code inherits
     * the fold-exemption automatically, with no edit required here.
     *
     * Track-rejection codes are exempt from the error-inbox fold
     * because the humanized `shortName` truncates to 30 chars and drops `detail` —
     * two distinct skipped files can produce byte-identical (code, summary, detail)
     * triples that must NOT collapse into one tally.
     */
    fun isTrackRejection(code: String): Boolean {
        val numeric = code.removePrefix("E").toIntOrNull() ?: return false
        return numeric in 20..39
    }
}
