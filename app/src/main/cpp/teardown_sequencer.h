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
// Extracted pure sequencer for the regime-break teardown ORDERING.
//
// A kernel-free, ioctl-free model of the teardown ordering discipline.
//
// WHY THIS EXISTS:
//   The live teardown calls ioctl(fd, USBDEVFS_*) on static functions over a
//   real kernel completion queue -- un-unit-testable without a real device or a
//   weak-symbol ioctl interposer. The durable witness is an EXTRACTED PURE
//   SEQUENCER parameterized by a "reap source" callback. The sequencer encodes
//   the ORDER of operations (discard -> quiesce -> bounded drain-reap ->
//   retain-on-wedge) and the FREE/REAP/RETAIN bookkeeping; the test drives it
//   with an adversarial mock reap source (including never-completing "wedge"
//   URBs) and mechanically asserts the invariant.
//
// THE INVARIANT WITNESSED:
//   (i)  no slot is FREED before its URB has been REAPED;
//   (ii) free-count == reaped-count + retired(terminal-freed)-count;
//   (iii) holds for OUT *and* feedback;
//   (iv) on a wedge (a URB the mock kernel never completes within the bounded
//        deadline), the slot is RETAINED -- never freed -- and stays in its
//        tracking structure.
//
// RELATIONSHIP TO PRODUCTION:
//   This is a MODEL, not a refactor of the shipping function. It is a faithful
//   transcription of the intended ordering -- DISCARD all (OUT + feedback) ->
//   SET_INTERFACE alt 0 (synchronous interface kill, moving discarded URBs onto
//   the reapable completed list) -> bounded drain-reap-to-completion (each URB
//   freed ONLY after its reap) -> retain-don't-free on wedge. It introduces NO
//   change to usb_iso_transport.cpp; the live data/submit/gain path is
//   untouched. The sequencer is the compiled witness the live bookkeeping must
//   satisfy. It is header-only and depends on no engine symbol, no JNI, no
//   ioctl, no <linux/usbdevice_fs.h> -- so it compiles and runs on any host
//   C++20 toolchain under ASAN, exactly like the dst/wvdsd harnesses.
//
// Host-only. Never compiled into a production Android build (gated behind
// PATIENT_TEARDOWN_TESTS in CMakeLists.txt).
// =====================================================================
#pragma once

#include <cstddef>
#include <vector>
#include <deque>

namespace patient_teardown {

// A modeled URB slot. Mirrors the role of IsoUrbSlot / FeedbackUrbSlot:
// an allocation the kernel can write back into AT REAP TIME. The model owns a
// heap allocation so ASAN catches any free-before-reap as a real use-after-free
// (the test "kernel" writes into the slot when it reaps it -- see the harness).
enum class Owner { OUT_AUDIO, FEEDBACK_IN };

struct ModelSlot {
    int    id;            // stable identity for assertions
    Owner  owner;
    bool   submitted;     // DISCARD clears this (mark-unsubmitted), as in production
    // The model "kernel" writes here when it reaps the URB. If the sequencer has
    // already freed the backing allocation, that write is a use-after-free that
    // ASAN flags -- the mechanical proof that ordering was violated.
    int*   kernel_writeback;  // heap-owned; freed ONLY by FreeSlot()
};

// The reap source abstracts the kernel completion queue. ReapNext() returns the
// id of the next URB the kernel has completed (and is therefore safe to free),
// or kNothing if none is currently available. A "wedge" URB is one ReapNext()
// never returns. This is the seam: a fake reap-source
// returning "still pending."
static constexpr int kNothing = -1;

struct ReapSource {
    virtual ~ReapSource() = default;
    // Issue DISCARD against a submitted URB. Models USBDEVFS_DISCARDURB.
    virtual void Discard(int slot_id) = 0;
    // Synchronous interface kill (SET_INTERFACE alt 0). Models the kernel moving
    // every discarded URB onto the reapable completed list. After this, a
    // compliant kernel makes the discarded URBs reapable; a wedged kernel does not.
    virtual void Quiesce() = 0;
    // Non-blocking reap of the next completed URB. Returns its slot id, or
    // kNothing. The sequencer treats kNothing under the bounded budget as
    // "wait a tick and retry"; budget exhaustion -> wedge -> retain.
    virtual int  ReapNext() = 0;
};

// Bookkeeping the test asserts against. Every transition is recorded in ORDER.
enum class Event { Discard, Quiesce, Reap, Free, Retain, TerminalFree };
struct LogEntry { Event ev; int slot_id; Owner owner; };

struct SequencerResult {
    std::vector<LogEntry> log;       // ordered trace of every operation
    int free_count        = 0;       // FreeSlot() calls during the bounded drain
    int reaped_count      = 0;       // URBs reaped during the bounded drain
    int retained_count    = 0;       // un-reaped at deadline -> RETAINED (not freed)
    int terminal_free_count = 0;     // freed by the terminal backstop
    // Slots still tracked (RETAINED) after the bounded drain -- these must NOT
    // have been freed. The terminal-close backstop frees them at session end.
    std::vector<ModelSlot*> retained_out;
    std::vector<ModelSlot*> retained_feedback;
};

// Free a modeled slot: releases the kernel-writeback allocation. This is the
// model's FreeIsoUrbSlot / free(slot.urb). Called ONLY after the slot's URB has
// been reaped, OR by the terminal backstop after a final guaranteed kill.
inline void FreeSlot(ModelSlot* slot, std::vector<LogEntry>& log, Event ev) {
    log.push_back({ev, slot->id, slot->owner});
    delete slot->kernel_writeback;
    slot->kernel_writeback = nullptr;
    delete slot;
}

// =====================================================================
// The teardown sequencer (the intended ordering).
//
//   1. DISCARD every submitted OUT and feedback URB (mark-unsubmitted).
//   2. QUIESCE: SET_INTERFACE alt 0 -- synchronous interface kill BEFORE any
//      free; moves discarded URBs onto the reapable completed list.
//   3. BOUNDED drain-reap: reap to completion under a tick budget. A slot is
//      FREED *only* when its URB is reaped (erase-on-reap, ProcessReapedOutUrb
//      discipline). No clear() -- slots are removed individually on reap.
//   4. WEDGE: any slot un-reaped when the budget exhausts is RETAINED, never
//      freed, and stays in its tracking vector.
//
// `out` and `feedback` are the modeled g_iso_in_flight_urbs / g_feedback_slots.
// `budget_ticks` bounds the drain (the bounded-wait law).
// `run_terminal_backstop` models terminal close (destroy_all_async): a final
// guaranteed kill+free of every still-retained slot (free-exactly-once).
// =====================================================================
inline SequencerResult RunPatientTeardown(
        std::vector<ModelSlot*>& out,
        std::vector<ModelSlot*>& feedback,
        ReapSource& reaper,
        int budget_ticks,
        bool run_terminal_backstop) {
    SequencerResult r;

    // --- Step 1: DISCARD all (OUT + feedback), mark-unsubmitted. No free. ---
    for (auto* s : out) {
        if (s->submitted) { reaper.Discard(s->id); s->submitted = false; }
        r.log.push_back({Event::Discard, s->id, Owner::OUT_AUDIO});
    }
    for (auto* s : feedback) {
        if (s->submitted) { reaper.Discard(s->id); s->submitted = false; }
        r.log.push_back({Event::Discard, s->id, Owner::FEEDBACK_IN});
    }

    // --- Step 2: QUIESCE (synchronous kill) BEFORE any free. ---
    reaper.Quiesce();
    r.log.push_back({Event::Quiesce, kNothing, Owner::OUT_AUDIO});

    // --- Step 3: BOUNDED drain-reap. Free ONLY after reap. ---
    int ticks = 0;
    while ((!out.empty() || !feedback.empty()) && ticks < budget_ticks) {
        int reaped_id = reaper.ReapNext();
        if (reaped_id == kNothing) { ticks++; continue; }

        r.log.push_back({Event::Reap, reaped_id, Owner::OUT_AUDIO});
        r.reaped_count++;

        // Erase-on-reap from whichever tracking structure owns it. Free ONLY here.
        bool handled = false;
        for (auto it = out.begin(); it != out.end(); ++it) {
            if ((*it)->id == reaped_id) {
                FreeSlot(*it, r.log, Event::Free);   // free AFTER reap -- safe
                out.erase(it);
                r.free_count++;
                handled = true;
                break;
            }
        }
        if (!handled) {
            for (auto it = feedback.begin(); it != feedback.end(); ++it) {
                if ((*it)->id == reaped_id) {
                    FreeSlot(*it, r.log, Event::Free);
                    feedback.erase(it);
                    r.free_count++;
                    break;
                }
            }
        }
    }

    // --- Step 4: WEDGE -> RETAIN. Whatever survived is NOT freed; stays tracked. ---
    for (auto* s : out) {
        r.log.push_back({Event::Retain, s->id, Owner::OUT_AUDIO});
        r.retained_count++;
        r.retained_out.push_back(s);
    }
    for (auto* s : feedback) {
        r.log.push_back({Event::Retain, s->id, Owner::FEEDBACK_IN});
        r.retained_count++;
        r.retained_feedback.push_back(s);
    }

    // --- Terminal backstop: a FINAL guaranteed kill makes
    //     every retained URB reaped-and-safe, then frees exactly once. Models
    //     destroy_all_async at terminal close. Free-exactly-once: these slots
    //     were never freed in step 3 (they were retained), so freeing here is
    //     the single free for each. ---
    if (run_terminal_backstop) {
        for (auto* s : r.retained_out) {
            FreeSlot(s, r.log, Event::TerminalFree);
            r.terminal_free_count++;
        }
        for (auto* s : r.retained_feedback) {
            FreeSlot(s, r.log, Event::TerminalFree);
            r.terminal_free_count++;
        }
        out.clear();
        feedback.clear();
        r.retained_out.clear();
        r.retained_feedback.clear();
    }

    return r;
}

}  // namespace patient_teardown
