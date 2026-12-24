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

package com.voxmachinaaudio.player.data.loudness

/**
 * Read-only ride-along seam on [LoudnessMeasurementDecoder]'s decode loop.
 *
 * **Contract: a [FingerprintDecodeTap] implementation MUST NEVER be able to
 * alter [LoudnessMeasurementDecoder]'s own control flow or output.** Every
 * call site in [LoudnessMeasurementDecoder] wraps every method here in a
 * `try/catch` that logs and discards any `Throwable` — a tap failure degrades
 * silently to "no fingerprint," never to a corrupted or aborted loudness
 * measurement. This interface exists SOLELY so a decode-share tap can
 * ride the EXISTING loudness decode pass (never add a second decode
 * pass) — it carries no loudness-domain
 * knowledge itself, and [LoudnessMeasurementDecoder] carries no
 * fingerprint-domain knowledge (no Chromaprint import anywhere in that
 * file) — the two stay decoupled through this interface alone.
 *
 * **Ride-along, not a second reader of the pipeline.** [onSlice] receives
 * the SAME `readBuf` / `framesRead` [LoudnessAccumulator.accumulate] just
 * consumed for this iteration — no re-read, no second
 * [com.voxmachinaaudio.player.audio.PcmFloatSource.readInterleaved]
 * call. A tap implementation MUST treat [onSlice]'s `interleaved` array as
 * READ-ONLY (never mutate it in place) — the loop reuses that same buffer on
 * its next iteration.
 *
 * The tempo estimate ([TempoDecodeTap]) rides the same interface as a second tap, under the same contract.
 *
 * Default (no tap wired) is the class KDoc's own established idiom for this
 * file — see [LoudnessMeasurementDecoder.measure]'s `onProgress` parameter,
 * whose "default no-op, every pre-existing call site source-compatible"
 * shape this interface's optional-parameter wiring mirrors exactly.
 */
internal interface FingerprintDecodeTap {
    /** Invoked once, before the first [onSlice], with the stream's native
     *  (pre-downmix, pre-resample) sample rate and channel count — exactly
     *  as decoded, no conversion applied by [LoudnessMeasurementDecoder]
     *  itself. A tap implementation that needs mono/11025 Hz input performs
     *  that conversion itself (or, per
     *  [com.voxmachinaaudio.player.audio.fingerprint.ChromaprintFingerprinter]'s
     *  own KDoc, delegates it to the vendored library's own internal
     *  resampler rather than duplicating it here). */
    fun onStart(sampleRateHz: Int, channelCount: Int)

    /** Invoked once per decode slice with the interleaved float32 PCM this
     *  iteration just accumulated for loudness — same buffer, same frame
     *  count, READ-ONLY (class KDoc). Never invoked for a transient-
     *  starvation retry iteration (`framesRead == 0`) — only when real
     *  frames were produced. */
    fun onSlice(interleaved: FloatArray, frameCount: Int)

    /** Invoked exactly once when the decode loop exits, on EVERY exit path
     *  (normal completion, cancellation, or a caught decode exception) — so
     *  a tap implementation holding a native resource (e.g. a Chromaprint
     *  context handle) always gets a terminal call to finalize/release it,
     *  never leaking on a cancelled or failed measurement. */
    fun onEnd()
}
