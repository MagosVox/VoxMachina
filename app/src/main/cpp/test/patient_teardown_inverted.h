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

// =====================================================================
// The INVERTED teardown sequencer.
//
// This is the DELIBERATELY WRONG teardown -- the hazard the real
// sequencer closes: it frees slots DURING discard (before any reap) and force-frees the
// wedged slot (free-before-reap on the wedge). It exists solely so the teardown
// tests can be shown to FAIL against bad ordering (a test that can't
// fail proves nothing).
//
// Compiled ONLY in the *_inverted test target (-DPATIENT_TEARDOWN_INVERTED).
// NEVER included by the real sequencer or any production build.
//
// Against the same MockKernel (which writes into a slot AT REAP time), this
// produces a use-after-free that ASAN catches, AND violates the ordering /
// accounting assertions in patient_teardown_tests.cpp.
// =====================================================================
#pragma once

#include "../teardown_sequencer.h"

namespace patient_teardown {

inline SequencerResult RunPatientTeardownInverted(
        std::vector<ModelSlot*>& out,
        std::vector<ModelSlot*>& feedback,
        ReapSource& reaper,
        int budget_ticks,
        bool /*run_terminal_backstop*/) {
    SequencerResult r;

    // WRONG: discard AND FREE in the same pass, before any reap -- this is the
    // "free any remaining" force-free that smashes the kernel async (the WAF).
    for (auto* s : out) {
        if (s->submitted) { reaper.Discard(s->id); s->submitted = false; }
        r.log.push_back({Event::Discard, s->id, Owner::OUT_AUDIO});
        FreeSlot(s, r.log, Event::Free);   // <-- FREE BEFORE REAP
        r.free_count++;
    }
    for (auto* s : feedback) {
        if (s->submitted) { reaper.Discard(s->id); s->submitted = false; }
        r.log.push_back({Event::Discard, s->id, Owner::FEEDBACK_IN});
        FreeSlot(s, r.log, Event::Free);   // <-- FREE BEFORE REAP (feedback WAF)
        r.free_count++;
    }
    out.clear();
    feedback.clear();

    // WRONG: quiesce AFTER freeing -- the kill now force-completes URBs whose
    // slots are already freed; the next reap writes into freed memory (UAF).
    reaper.Quiesce();
    r.log.push_back({Event::Quiesce, kNothing, Owner::OUT_AUDIO});

    int ticks = 0;
    int reaped;
    while (ticks < budget_ticks && (reaped = reaper.ReapNext()) != kNothing) {
        // The MockKernel has already written into the freed slot inside ReapNext
        // (UAF). We still log the reap so the ordering assertion sees Free<Reap.
        r.log.push_back({Event::Reap, reaped, Owner::OUT_AUDIO});
        r.reaped_count++;
        (void)ticks;
    }

    return r;
}

}  // namespace patient_teardown
