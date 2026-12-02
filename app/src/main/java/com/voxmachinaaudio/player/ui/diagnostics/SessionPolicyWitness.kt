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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.common.FidelityPolicy

/*
 * The playing session's policy, for every witness.
 *
 * ONE function over the session lock base: `render != null && device.regimeSelection.policy`. The lockout hosts, the creed
 * discriminator, the Settings lock base (the DVC switch and the transition heading), the Advanced Diagnostics
 * "Session policy" line and the Artificer's Annex all read it, so none can drift from the others. The engine-side readers
 * of the published stamp are outside it. It mirrors the engine's own
 * `PlaybackEngine.sessionFidelityPolicy` (the classification snapshot's captured policy, else the
 * published regime's), narrowed to what the UI can see.
 *
 * Why not the published stamp alone: for a scan-probe spec with no DSP rewrite the published selection keeps
 * the PROBE's stamp (WIDE) while the build ran under `assemblyPolicy`. The classification snapshot's
 * `StructuralTruth.fidelityPolicy` is built from `assemblyPolicy` (SessionFactory), so it names the build.
 */

/**
 * The policy the PLAYING session was built under, or null when no session renders.
 *
 * - **No render, no witness.** `render == null` gives null whatever else is held: a scan-time probe stamp, or a
 *   snapshot that has outlived its render, never speaks for a session that is not playing. (The engine clears the
 *   snapshot first - `cleanupCrossComponentFields` - and the render after - `resetSession` - so a snapshot never
 *   outlives its render in the engine; the null render is the UI-side backstop for the delivery lag.)
 * - **A PCM render reads the snapshot** ([structural]), but only a snapshot that BELONGS to this render
 *   ([belongsTo]); a stale one left by a previous session names nothing and the published stamp stands.
 * - **A DSD or modulated render never reads the snapshot.** The DSD arms assemble no classification snapshot
 *   (`adoptSession` replaces the previous one with null), and are classified per track, so the published stamp is the
 *   build's own policy there.
 *
 * Pure. Derive it on every read; never latch it.
 */
internal fun sessionPolicyOf(
    render: RenderTruth?,
    device: DeviceDiagnostics?,
    structural: StructuralTruth?,
): FidelityPolicy? {
    if (render == null) return null
    val built = (render as? RenderTruth.PcmRender)
        ?.let { pcm -> structural?.takeIf { it.belongsTo(pcm) }?.fidelityPolicy }
    return built ?: device?.regimeSelection?.policy
}

/** [sessionPolicyOf] over the raw diagnostics (the Annex's view); [structural] is the engine's snapshot, if any. */
internal fun sessionPolicyOf(diag: PlaybackDiagnostics, structural: StructuralTruth?): FidelityPolicy? =
    sessionPolicyOf(diag.render, diag.device, structural)

/**
 * True when this snapshot was assembled for the session that published [render]: the same pipeline domain and the same
 * output format. Two sessions that differ in policy but not in format are told apart by the engine's own order
 * (the snapshot is replaced at adoption, before the render is published), so a format match is the key that
 * is cheap to read and sufficient to reject the one stale pairing that can arise in the UI: a snapshot of a previous
 * PCM session held beside the render of a later, different one.
 */
private fun StructuralTruth.belongsTo(render: RenderTruth.PcmRender): Boolean =
    pipelineDomain == render.pipelineDomain &&
        outputSampleRateHz == render.outputSampleRateHz &&
        outputBitDepth == render.outputBitDepth &&
        outputChannelCount == render.outputChannelCount &&
        payloadFormat == render.payloadFormat
