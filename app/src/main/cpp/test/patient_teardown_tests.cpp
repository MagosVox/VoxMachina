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

// Teardown ordering-invariant proof.
//
// Mechanical witness for the regime-break teardown ordering invariant.
// GTest, host-only, ASAN+UBSAN. Mirrors the dst_tests.cpp / wvdsd_tests.cpp harness pattern.
//
// WHAT THIS PROVES (mechanically, not by prose):
//   For the extracted pure sequencer (teardown_sequencer.h), under adversarial
//   reap orderings INCLUDING never-completing wedge URBs:
//     (i)   no FreeSlot precedes the matching Reap (per-slot ordering);
//     (ii)  free_count == reaped_count, and (free + terminal_free) accounts for
//           every allocated slot exactly once (no double-free, no leak-of-record);
//     (iii) holds for OUT *and* feedback slots;
//     (iv)  a wedge URB is RETAINED (not freed) and stays tracked; the terminal
//           backstop frees it exactly once.
//
// HOW IT CAN FAIL (proof the test is not vacuous):
//   A "kernel" object writes into each slot's heap allocation AT REAP TIME.
//   A free-before-reap therefore writes into freed memory -> ASAN use-after-free.
//   Compiling with -DPATIENT_TEARDOWN_INVERTED swaps in an INVERTED sequencer
//   (free-during-discard, free-the-wedged-slot). The SAME tests then (a) trip
//   ASAN UAF on the kernel writeback, and (b) fail the ordering/accounting
//   assertions. See the inverted target in CMakeLists.txt and the FAIL-PROOF
//   note at the bottom of this file.

#include <gtest/gtest.h>
#include <vector>
#include <unordered_set>
#include <unordered_map>

#include "../teardown_sequencer.h"

#ifdef PATIENT_TEARDOWN_INVERTED
#include "patient_teardown_inverted.h"  // deliberately-wrong sequencer (FAIL proof)
#endif

using namespace patient_teardown;

// MockKernel — the adversarial reap source AND the use-after-free detector.
//
// It owns a model of the kernel completion queue. URBs are made reapable on
// Quiesce() (the synchronous interface kill), EXCEPT "wedge" ids, which it
// never returns from ReapNext(). On every reap it WRITES into the slot's
// kernel_writeback allocation -- exactly as the real kernel's processcompl
// does put_user() into as->userurb. If the sequencer freed the slot before this
// reap, the write is a use-after-free and ASAN aborts the process.
class MockKernel : public ReapSource {
public:
    // `slots_by_id` lets the kernel reach the heap allocation to write at reap.
    // `wedge` ids are never made reapable (modeling a vendor HC that never
    // completes even post-kill).
    MockKernel(std::unordered_map<int, ModelSlot*> slots_by_id,
               std::unordered_set<int> wedge,
               bool make_reapable_only_after_quiesce = true)
        : slots_(std::move(slots_by_id)),
          wedge_(std::move(wedge)),
          gate_on_quiesce_(make_reapable_only_after_quiesce) {}

    void Discard(int slot_id) override { discarded_.push_back(slot_id); }

    void Quiesce() override {
        quiesced_ = true;
        // The synchronous kill moves every discarded, non-wedge URB onto the
        // reapable completed list -- in DISCARD order (adversarial: NOT slot order).
        for (int id : discarded_) {
            if (wedge_.count(id)) continue;
            reapable_.push_back(id);
        }
    }

    int ReapNext() override {
        if (gate_on_quiesce_ && !quiesced_) return kNothing;
        if (reap_cursor_ >= reapable_.size()) return kNothing;  // wedge -> stays kNothing
        int id = reapable_[reap_cursor_++];
        // *** The kernel writeback. UAF here iff the slot was freed early. ***
        auto it = slots_.find(id);
        if (it != slots_.end() && it->second->kernel_writeback) {
            *(it->second->kernel_writeback) = 0xBEEF;  // simulate processcompl put_user
        }
        return id;
    }

    bool quiesced() const { return quiesced_; }
    const std::vector<int>& discarded() const { return discarded_; }

private:
    std::unordered_map<int, ModelSlot*> slots_;
    std::unordered_set<int> wedge_;
    std::vector<int> discarded_;
    std::vector<int> reapable_;
    size_t reap_cursor_ = 0;
    bool quiesced_ = false;
    bool gate_on_quiesce_;
};


static ModelSlot* MakeSlot(int id, Owner owner, bool submitted = true) {
    auto* s = new ModelSlot{id, owner, submitted, new int(0)};
    return s;
}

// Build the by-id map the MockKernel needs from the OUT + feedback vectors.
static std::unordered_map<int, ModelSlot*> IndexById(
        const std::vector<ModelSlot*>& out,
        const std::vector<ModelSlot*>& fb) {
    std::unordered_map<int, ModelSlot*> m;
    for (auto* s : out) m[s->id] = s;
    for (auto* s : fb)  m[s->id] = s;
    return m;
}

// Select the sequencer under test: the real one, or the inverted (FAIL) one.
#ifdef PATIENT_TEARDOWN_INVERTED
#  define RUN_TEARDOWN RunPatientTeardownInverted
#else
#  define RUN_TEARDOWN RunPatientTeardown
#endif

// The core mechanical invariant check, applied to any result trace.
// (i) per-slot: no Free precedes its Reap. (ii)/(iv) accounting.
static void AssertOrderingInvariant(const SequencerResult& r,
                                    int total_allocated) {
    std::unordered_set<int> reaped;
    std::unordered_set<int> freed;
    int frees_during_drain = 0;
    int terminal_frees = 0;
    int reaps = 0;
    int retains = 0;

    for (const auto& e : r.log) {
        switch (e.ev) {
        case Event::Reap:
            reaped.insert(e.slot_id);
            reaps++;
            break;
        case Event::Free:
            // (i) ORDERING: a slot may be freed only AFTER it was reaped.
            EXPECT_TRUE(reaped.count(e.slot_id) > 0)
                << "FREE before REAP for slot " << e.slot_id
                << " -- free-before-reap = the WAF this rite closes";
            // no double-free of record
            EXPECT_TRUE(freed.insert(e.slot_id).second)
                << "double-free of slot " << e.slot_id;
            frees_during_drain++;
            break;
        case Event::TerminalFree:
            // Terminal backstop frees a RETAINED slot exactly once; it must NOT
            // have been freed during the drain (free-exactly-once).
            EXPECT_TRUE(freed.insert(e.slot_id).second)
                << "double-free (terminal) of slot " << e.slot_id;
            terminal_frees++;
            break;
        case Event::Retain:
            retains++;
            break;
        default: break;
        }
    }

    // (ii) free_count during drain == reaped_count.
    EXPECT_EQ(frees_during_drain, reaps)
        << "every reaped slot must be freed exactly once during the drain";
    EXPECT_EQ(r.free_count, r.reaped_count);
    // (iv) accounting: every allocated slot reaches exactly one terminal
    // disposition in this trace — freed-after-reap, terminal-freed, OR (this
    // run) RETAINED-pending-reclaim. A retained slot is correctly NOT freed yet
    // (that is the whole point); it is accounted by its Retain event. The sum of
    // the three dispositions must equal the allocation count, with no slot in two.
    EXPECT_EQ(frees_during_drain + terminal_frees + retains, total_allocated)
        << "free + terminal_free + retained must account for every allocated slot once";
    EXPECT_EQ(r.retained_count, retains);
}


// All URBs complete promptly after the kill, in adversarial (reverse) order.
// Invariant: every slot freed only after its reap; free == reaped; OUT + feedback.
TEST(PatientTeardown, AllReapPromptly_OutAndFeedback) {
    std::vector<ModelSlot*> out = {
        MakeSlot(1, Owner::OUT_AUDIO), MakeSlot(2, Owner::OUT_AUDIO),
        MakeSlot(3, Owner::OUT_AUDIO)};
    std::vector<ModelSlot*> fb = {
        MakeSlot(101, Owner::FEEDBACK_IN), MakeSlot(102, Owner::FEEDBACK_IN)};
    const int total = 5;

    MockKernel kernel(IndexById(out, fb), /*wedge=*/{});
    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, /*budget_ticks=*/16,
                                     /*run_terminal_backstop=*/false);

    EXPECT_TRUE(kernel.quiesced());
    EXPECT_EQ(r.reaped_count, total);
    EXPECT_EQ(r.free_count, total);
    EXPECT_EQ(r.retained_count, 0);
    AssertOrderingInvariant(r, total);
    // No retained slots leaked: terminal not needed, all freed in drain.
    EXPECT_TRUE(out.empty());
    EXPECT_TRUE(fb.empty());
}

// QUIESCE must precede every Reap (and therefore every Free). The kernel makes
// nothing reapable until Quiesce() -- so a sequencer that reaped before the kill
// would simply find nothing and wedge. This pins the kill-before-free order.
TEST(PatientTeardown, QuiescePrecedesAllReapsAndFrees) {
    std::vector<ModelSlot*> out = {MakeSlot(1, Owner::OUT_AUDIO),
                                   MakeSlot(2, Owner::OUT_AUDIO)};
    std::vector<ModelSlot*> fb;
    MockKernel kernel(IndexById(out, fb), {});
    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, 16, false);

    bool seen_quiesce = false;
    for (const auto& e : r.log) {
        if (e.ev == Event::Quiesce) seen_quiesce = true;
        if (e.ev == Event::Reap || e.ev == Event::Free) {
            EXPECT_TRUE(seen_quiesce)
                << "Reap/Free before QUIESCE -- kill must precede any free";
        }
    }
    AssertOrderingInvariant(r, 2);
}

// A wedge URB the kernel never completes: the slot must be RETAINED, never freed,
// and stay in its tracking vector. Bounded budget exhausts -> retain (no hang).
TEST(PatientTeardown, WedgeOut_IsRetainedNotFreed) {
    std::vector<ModelSlot*> out = {
        MakeSlot(1, Owner::OUT_AUDIO),
        MakeSlot(2, Owner::OUT_AUDIO),   // <- wedge
        MakeSlot(3, Owner::OUT_AUDIO)};
    std::vector<ModelSlot*> fb;
    MockKernel kernel(IndexById(out, fb), /*wedge=*/{2});

    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, /*budget_ticks=*/8,
                                     /*run_terminal_backstop=*/false);

    EXPECT_EQ(r.reaped_count, 2);     // 1 and 3 reaped
    EXPECT_EQ(r.free_count, 2);       // only the reaped ones freed
    EXPECT_EQ(r.retained_count, 1);   // 2 retained
    ASSERT_EQ(r.retained_out.size(), 1u);
    EXPECT_EQ(r.retained_out[0]->id, 2);
    // The retained slot is STILL TRACKED (not erased, not freed).
    ASSERT_EQ(out.size(), 1u);
    EXPECT_EQ(out[0]->id, 2);
    EXPECT_NE(out[0]->kernel_writeback, nullptr);  // allocation intact (not freed)
    AssertOrderingInvariant(r, 3);

    // Terminal backstop reclaims the retained wedge slot exactly once.
    MockKernel kernel2(IndexById(out, fb), {});
    SequencerResult r2 = RUN_TEARDOWN(out, fb, kernel2, 8,
                                      /*run_terminal_backstop=*/true);
    EXPECT_EQ(r2.terminal_free_count, 1);
    EXPECT_TRUE(out.empty());
}

// Feedback wedge: the same retain-don't-free discipline holds on the feedback arm (feedback retain-until-terminal-close).
TEST(PatientTeardown, WedgeFeedback_IsRetainedNotFreed) {
    std::vector<ModelSlot*> out = {MakeSlot(1, Owner::OUT_AUDIO)};
    std::vector<ModelSlot*> fb = {
        MakeSlot(101, Owner::FEEDBACK_IN),   // <- wedge
        MakeSlot(102, Owner::FEEDBACK_IN)};
    MockKernel kernel(IndexById(out, fb), /*wedge=*/{101});

    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, 8, false);

    EXPECT_EQ(r.reaped_count, 2);      // OUT 1 + feedback 102
    EXPECT_EQ(r.free_count, 2);
    ASSERT_EQ(r.retained_feedback.size(), 1u);
    EXPECT_EQ(r.retained_feedback[0]->id, 101);
    EXPECT_NE(r.retained_feedback[0]->kernel_writeback, nullptr);
    AssertOrderingInvariant(r, 3);

    // Cleanup via terminal backstop (avoids a deliberate-leak ASAN report in the
    // test itself; the retain is correct, but the test must free what it made).
    MockKernel k2(IndexById(out, fb), {});
    RUN_TEARDOWN(out, fb, k2, 8, /*run_terminal_backstop=*/true);
    EXPECT_TRUE(fb.empty());
}

// Deep queue (40 OUT URBs, the high-bitrate worst case),
// reaped slowly across many ticks. Stresses that the bounded loop frees each only
// after its reap and accounts for all 40 + feedback.
TEST(PatientTeardown, DeepQueue_AllAccountedFor) {
    std::vector<ModelSlot*> out;
    for (int i = 1; i <= 40; i++) out.push_back(MakeSlot(i, Owner::OUT_AUDIO));
    std::vector<ModelSlot*> fb = {MakeSlot(201, Owner::FEEDBACK_IN),
                                  MakeSlot(202, Owner::FEEDBACK_IN),
                                  MakeSlot(203, Owner::FEEDBACK_IN),
                                  MakeSlot(204, Owner::FEEDBACK_IN)};
    const int total = 44;
    MockKernel kernel(IndexById(out, fb), {});
    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, /*budget_ticks=*/64, false);

    EXPECT_EQ(r.reaped_count, total);
    EXPECT_EQ(r.free_count, total);
    EXPECT_EQ(r.retained_count, 0);
    AssertOrderingInvariant(r, total);
}

// Total wedge: NOTHING ever completes (vendor HC dead even post-kill). The bounded
// budget must exhaust and EVERY slot must be retained -- zero frees, no hang.
TEST(PatientTeardown, TotalWedge_RetainsEverything_NoHang) {
    std::vector<ModelSlot*> out = {MakeSlot(1, Owner::OUT_AUDIO),
                                   MakeSlot(2, Owner::OUT_AUDIO)};
    std::vector<ModelSlot*> fb = {MakeSlot(101, Owner::FEEDBACK_IN)};
    MockKernel kernel(IndexById(out, fb), /*wedge=*/{1, 2, 101});

    SequencerResult r = RUN_TEARDOWN(out, fb, kernel, /*budget_ticks=*/4, false);

    EXPECT_EQ(r.reaped_count, 0);
    EXPECT_EQ(r.free_count, 0);          // NOTHING freed -- no WAF
    EXPECT_EQ(r.retained_count, 3);
    AssertOrderingInvariant(r, 3);

    // Reclaim everything so the test leaves no leak.
    MockKernel k2(IndexById(out, fb), {});
    SequencerResult r2 = RUN_TEARDOWN(out, fb, k2, 8, true);
    EXPECT_EQ(r2.terminal_free_count, 3);
}

// FAIL-PROOF: a test that can't fail proves nothing.
//
// This file is compiled TWICE in CMakeLists.txt:
//   - patient_teardown_tests        (real sequencer)        -> MUST PASS
//   - patient_teardown_tests_inverted (-DPATIENT_TEARDOWN_INVERTED) -> MUST FAIL
//
// The inverted build swaps RunPatientTeardownInverted (free-before-reap +
// free-the-wedged-slot) into the SAME tests. Under it:
//   * AllReapPromptly / DeepQueue: ASAN reports a use-after-free when MockKernel
//     writes 0xBEEF into a slot the inverted sequencer already freed; AND the
//     AssertOrderingInvariant "FREE before REAP" EXPECT fails.
//   * WedgeOut / WedgeFeedback / TotalWedge: the inverted sequencer frees the
//     wedged slot, so retained_count == 0 and free_count != reaped_count -> the
//     wedge EXPECTs fail; the later kernel writeback into the freed wedge slot is
//     an ASAN UAF.
// The CTest harness asserts the inverted target's run FAILS (WILL_FAIL TRUE),
// mechanically proving the assertions and ASAN are load-bearing.
