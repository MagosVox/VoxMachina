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

// Host witness of set_interface_retry.h (the failure-gated SET_INTERFACE retry).
//
// The header is header-only and free of Linux/USB headers; the ioctl and the sleep are injected, so every test here
// drives the REAL RunSetInterfaceWithRetry with a scripted ioctl and a recording sleep. No expected value is read
// from the code under test: the errno sets, the 5/10/20/40 ms schedule and the call counts are written out here
// from the retry specification.
//
// Every test carries TA1/TA2/TA3 (Doctrine/test_attestation_charter.md).
#include "set_interface_retry.h"

#include <gtest/gtest.h>

#include <cerrno>
#include <vector>

namespace {

using vox::usb::ClassifySetInterfaceErrno;
using vox::usb::RunSetInterfaceWithRetry;
using vox::usb::SetInterfaceBackoffUs;
using vox::usb::SetInterfaceErrnoClass;
using vox::usb::SetInterfaceRetryResult;

// ESHUTDOWN is a Linux errno the host C runtime may not define; the Linux number (108) is the one the DAC's kernel
// reports and the one the fail-fast set is written against.
#ifdef ESHUTDOWN
constexpr int kEshutdown = ESHUTDOWN;
#else
constexpr int kEshutdown = 108;
#endif

// A number no C runtime assigns to an errno name.
constexpr int kUnknownErrno = 9999;

// The listener's microsecond schedule, written out (5, 10, 20, 40 ms).
constexpr int kMs5 = 5000;
constexpr int kMs10 = 10000;
constexpr int kMs20 = 20000;
constexpr int kMs40 = 40000;

// One scripted run: the outcomes the ioctl returns in order (the last repeats if the script is overrun, so an
// over-calling implementation is caught by the call count, never by undefined behaviour), the calls made, the sleeps.
struct Trace {
    SetInterfaceRetryResult result{};
    int calls = 0;
    std::vector<int> sleeps_us;
};

Trace Drive(int cap, const std::vector<int>& script, bool timeoutAlreadySeen = false) {
    Trace run;
    run.result = RunSetInterfaceWithRetry(
        cap,
        [&]() -> int {
            const size_t i = static_cast<size_t>(run.calls);
            ++run.calls;
            return i < script.size() ? script[i] : script.back();
        },
        [&](int us) { run.sleeps_us.push_back(us); },
        timeoutAlreadySeen);
    return run;
}

// TA1: ClassifySetInterfaceErrno returns kTransient for each of EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC and ENOMEM; ENOSPC and ENOMEM are also checked as the Linux numbers 28 and 12.
// TA2: a DAC that stalls or errs on the interface select for a moment, or that is refused for bandwidth, is asked again instead of failing the track.
// TA3: the retried set is exactly this one (ENOSPC and ENOMEM included); the exactness of the whole set is held together with EverythingElseIsFatal, which pins what is outside it.
TEST(SetInterfaceClassify, TransientSetIsExactlyTheRuledSeven) {
    for (int err : {EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC, ENOMEM}) {
        EXPECT_EQ(SetInterfaceErrnoClass::kTransient, ClassifySetInterfaceErrno(err)) << "errno " << err;
    }
    EXPECT_EQ(SetInterfaceErrnoClass::kTransient, ClassifySetInterfaceErrno(28));
    EXPECT_EQ(SetInterfaceErrnoClass::kTransient, ClassifySetInterfaceErrno(12));
}

// TA1: ClassifySetInterfaceErrno returns kTimeout for ETIMEDOUT and for no other listed errno.
// TA2: a DAC whose control endpoint times out is retried at most once, so a dead endpoint costs one more kernel timeout, not many.
// TA3: ETIMEDOUT is retried once per walk; all other errnos fail fast.
TEST(SetInterfaceClassify, EtimedoutIsItsOwnClass) {
    EXPECT_EQ(SetInterfaceErrnoClass::kTimeout, ClassifySetInterfaceErrno(ETIMEDOUT));
    for (int err : {EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC, ENOMEM, ENODEV, ENOENT, kEshutdown, EINVAL, ENOTTY, EILSEQ}) {
        EXPECT_NE(SetInterfaceErrnoClass::kTimeout, ClassifySetInterfaceErrno(err)) << "errno " << err;
    }
}

// TA1: ClassifySetInterfaceErrno returns kFatal for the device-gone set (ENODEV, ENOENT, ESHUTDOWN), EINVAL, ENOTTY, EILSEQ, 0 and an unknown value.
// TA2: a DAC that left, or a transport that is misused, fails at once with the right error and does not hang the next-track start behind retries.
// TA3: no retry follows a device-gone errno and all other errnos fail fast (ENOTTY fails fast).
TEST(SetInterfaceClassify, EverythingElseIsFatal) {
    for (int err : {ENODEV, ENOENT, kEshutdown, EINVAL, ENOTTY, EILSEQ, 0, kUnknownErrno, -1}) {
        EXPECT_EQ(SetInterfaceErrnoClass::kFatal, ClassifySetInterfaceErrno(err)) << "errno " << err;
    }
}

// TA1: SetInterfaceBackoffUs(k, EPROTO) for k = 0..3 equals 5, 10, 20, 40 ms and stays 40 ms for k = 4, 5, 10; EINTR is 0 for every k.
// TA2: a refusing DAC is given the kernel's own settling schedule, and an OS-interrupted call is retried without a pointless pause.
// TA3: backoff 5/10/20/40 ms, EINTR 0 ms (the kernel schedule the loop comment cites).
TEST(SetInterfaceBackoff, ScheduleIsFiveTenTwentyFortyThenCappedAndEintrIsZero) {
    EXPECT_EQ(kMs5, SetInterfaceBackoffUs(0, EPROTO));
    EXPECT_EQ(kMs10, SetInterfaceBackoffUs(1, EPROTO));
    EXPECT_EQ(kMs20, SetInterfaceBackoffUs(2, EPROTO));
    EXPECT_EQ(kMs40, SetInterfaceBackoffUs(3, EPROTO));
    for (int k : {4, 5, 10}) EXPECT_EQ(kMs40, SetInterfaceBackoffUs(k, EPROTO)) << "k " << k;
    for (int k : {0, 1, 2, 3, 4, 10}) EXPECT_EQ(0, SetInterfaceBackoffUs(k, EINTR)) << "k " << k;
    EXPECT_EQ(kMs5, SetInterfaceBackoffUs(0, ETIMEDOUT));
}

// TA1: with a scripted ioctl that succeeds first, RunSetInterfaceWithRetry(5, ...) makes exactly one ioctl call, calls the sleep zero times and reports ok, attempts 1.
// TA2: a DAC that accepts the interface the first time starts exactly as it does today: no extra transfer, no added wait.
// TA3: a first-try success issues exactly the transfers and waits of a plain select.
TEST(SetInterfaceRetry, FirstTrySuccessIsOneCallAndNoSleep) {
    const Trace run = Drive(5, {0});
    EXPECT_TRUE(run.result.ok);
    EXPECT_EQ(1, run.result.attempts);
    EXPECT_EQ(1, run.calls);
    EXPECT_TRUE(run.sleeps_us.empty());
}

// TA1: for each of EPROTO, EPIPE, EIO, EBUSY, the script [errno x4, 0] at cap 5 yields ok, 5 calls, attempts 5 and the sleeps exactly [5, 10, 20, 40] ms.
// TA2: a DAC that refuses the select a few times with a transient fault and then accepts plays the track, after a bounded settling gap, with no replug.
// TA3: the retried set with backoff 5/10/20/40 ms.
TEST(SetInterfaceRetry, EachTransientErrnoIsRetriedOnTheKernelSchedule) {
    for (int err : {EPROTO, EPIPE, EIO, EBUSY}) {
        const Trace run = Drive(5, {err, err, err, err, 0});
        EXPECT_TRUE(run.result.ok) << "errno " << err;
        EXPECT_EQ(5, run.result.attempts) << "errno " << err;
        EXPECT_EQ(5, run.calls) << "errno " << err;
        EXPECT_EQ((std::vector<int>{kMs5, kMs10, kMs20, kMs40}), run.sleeps_us) << "errno " << err;
    }
}

// TA1: each of EPROTO, EPIPE, EIO, EBUSY once then success at cap 3 yields ok, 2 calls and the single sleep [5 ms].
// TA2: a single transient refusal costs the listener about five milliseconds, not a failed track.
// TA3: the first backoff is 5 ms.
TEST(SetInterfaceRetry, OneTransientRefusalThenSuccessSleepsFiveMs) {
    for (int err : {EPROTO, EPIPE, EIO, EBUSY}) {
        const Trace run = Drive(3, {err, 0});
        EXPECT_TRUE(run.result.ok) << "errno " << err;
        EXPECT_EQ(2, run.calls) << "errno " << err;
        EXPECT_EQ(2, run.result.attempts) << "errno " << err;
        EXPECT_EQ((std::vector<int>{kMs5}), run.sleeps_us) << "errno " << err;
    }
}

// TA1: EINTR, EINTR, then success at cap 5 yields ok, 3 calls and NO sleep call at all.
// TA2: an OS-interrupted select is simply asked again with no added gap before the track starts.
// TA3: EINTR is retried with 0 ms backoff; sleep only when backoff > 0.
TEST(SetInterfaceRetry, EintrIsRetriedWithoutSleeping) {
    const Trace run = Drive(5, {EINTR, EINTR, 0});
    EXPECT_TRUE(run.result.ok);
    EXPECT_EQ(3, run.calls);
    EXPECT_EQ(3, run.result.attempts);
    EXPECT_TRUE(run.sleeps_us.empty());
}

// TA1: for each of ENOSPC and ENOMEM, the script [errno x4, 0] at cap 5 yields ok, 5 calls, attempts 5 and the sleeps exactly [5, 10, 20, 40] ms; the same errno on every attempt at cap 4 exhausts with 4 calls, last_errno the errno and sleeps [5, 10, 20].
// TA2: a DAC that refuses for lack of bus bandwidth a few times and then accepts plays the track after a bounded settling gap, with no replug.
// TA3: ENOSPC and ENOMEM are retried on the 5/10/20/40 ms schedule up to the cap.
TEST(SetInterfaceRetry, BandwidthRefusalsAreRetriedOnTheKernelSchedule) {
    for (int err : {ENOSPC, ENOMEM}) {
        const Trace run = Drive(5, {err, err, err, err, 0});
        EXPECT_TRUE(run.result.ok) << "errno " << err;
        EXPECT_EQ(5, run.result.attempts) << "errno " << err;
        EXPECT_EQ(5, run.calls) << "errno " << err;
        EXPECT_EQ((std::vector<int>{kMs5, kMs10, kMs20, kMs40}), run.sleeps_us) << "errno " << err;
        EXPECT_FALSE(run.result.timeout_seen) << "errno " << err;

        const Trace exhausted = Drive(4, {err});
        EXPECT_FALSE(exhausted.result.ok) << "errno " << err;
        EXPECT_EQ(4, exhausted.calls) << "errno " << err;
        EXPECT_EQ(err, exhausted.result.last_errno) << "errno " << err;
        EXPECT_EQ((std::vector<int>{kMs5, kMs10, kMs20}), exhausted.sleeps_us) << "errno " << err;
    }
}

// TA1: for each fatal errno (ENODEV, ENOENT, ESHUTDOWN, EINVAL, ENOTTY, EILSEQ, an unknown value) the script [errno, 0] at cap 5 yields not-ok, exactly 1 call,
//      attempts 1, last_errno equal to the errno, and zero sleeps (the scripted success is never reached).
// TA2: a DAC that is gone, or a select that can never succeed, fails the open at once; the listener is not made to wait through retries for a device that left.
// TA3: no retry after a device-gone errno; all other errnos fail fast.
TEST(SetInterfaceRetry, FatalErrnoStopsAfterOneCall) {
    for (int err : {ENODEV, ENOENT, kEshutdown, EINVAL, ENOTTY, EILSEQ, kUnknownErrno}) {
        const Trace run = Drive(5, {err, 0});
        EXPECT_FALSE(run.result.ok) << "errno " << err;
        EXPECT_EQ(1, run.calls) << "errno " << err;
        EXPECT_EQ(1, run.result.attempts) << "errno " << err;
        EXPECT_EQ(err, run.result.last_errno) << "errno " << err;
        EXPECT_TRUE(run.sleeps_us.empty()) << "errno " << err;
    }
}

// TA1: a transient refusal then a fatal one (EPROTO, EINVAL, 0) at cap 5 stops at the fatal: 2 calls, attempts 2, last_errno EINVAL, one sleep [5 ms].
// TA2: a DAC that stalls and then reports a hard error is not retried past the hard error.
// TA3: a fatal errno stops at once, wherever in the sequence it appears.
TEST(SetInterfaceRetry, FatalAfterTransientStopsAtTheFatal) {
    const Trace run = Drive(5, {EPROTO, EINVAL, 0});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(2, run.calls);
    EXPECT_EQ(2, run.result.attempts);
    EXPECT_EQ(EINVAL, run.result.last_errno);
    EXPECT_EQ((std::vector<int>{kMs5}), run.sleeps_us);
}

// TA1: ETIMEDOUT, ETIMEDOUT, 0 at cap 5 yields not-ok after exactly 2 calls (the second ETIMEDOUT stops), last_errno ETIMEDOUT, attempts 2, with only the one
//      sleep between the two (none after the stopping attempt).
// TA2: a DAC whose control endpoint times out costs at most one more kernel control timeout than today, then the failure shows: no minutes-long hang.
// TA3: ETIMEDOUT is retried at most once per walk: at most two ETIMEDOUT attempts in the altN loop, and the alt-0 bounce, when it timed out, spends the walk's one timeout allowance, so a walk costs at most two timeouts; a walk that saw any timeout is never re-walked.
TEST(SetInterfaceRetry, SecondEtimedoutStops) {
    const Trace run = Drive(5, {ETIMEDOUT, ETIMEDOUT, 0});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(2, run.calls);
    EXPECT_EQ(2, run.result.attempts);
    EXPECT_EQ(ETIMEDOUT, run.result.last_errno);
    EXPECT_EQ((std::vector<int>{kMs5}), run.sleeps_us);
}

// TA1: ETIMEDOUT then success at cap 5: ok after 2 calls (the first ETIMEDOUT IS retried), one sleep of 5 ms.
// TA2: a single control timeout does not by itself fail the track.
// TA3: the first ETIMEDOUT is retried.
TEST(SetInterfaceRetry, FirstEtimedoutIsRetried) {
    const Trace run = Drive(5, {ETIMEDOUT, 0});
    EXPECT_TRUE(run.result.ok);
    EXPECT_EQ(2, run.calls);
    EXPECT_EQ((std::vector<int>{kMs5}), run.sleeps_us);
}

// TA1: ETIMEDOUT, EPIPE, ETIMEDOUT, 0 at cap 5 stops at the SECOND ETIMEDOUT even though a transient sat between them: 3 calls, attempts 3, last_errno ETIMEDOUT,
//      sleeps [5 ms, 10 ms] (one after each non-final refusal, none after the stopping one).
// TA2: the timeout allowance is per open, not reset by an intervening stall: a flaky-and-slow DAC still ends within two control timeouts.
// TA3: at most two ETIMEDOUT attempts in the altN loop, and the alt-0 bounce, when it timed out, spends the walk's one timeout allowance, so a walk costs at most two timeouts; a walk that saw any timeout is never re-walked.
TEST(SetInterfaceRetry, EtimedoutAllowanceIsNotResetByATransientBetween) {
    const Trace run = Drive(5, {ETIMEDOUT, EPIPE, ETIMEDOUT, 0});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(3, run.calls);
    EXPECT_EQ(3, run.result.attempts);
    EXPECT_EQ(ETIMEDOUT, run.result.last_errno);
    EXPECT_EQ((std::vector<int>{kMs5, kMs10}), run.sleeps_us);
}

// TA1: cap 1 with a transient refusal (EPROTO, 0) makes exactly 1 call and 0 sleeps and reports not-ok, attempts 1, last_errno EPROTO; cap 1 with a first-try success is ok.
// TA2: with Communion Attempts at 1 the Engine behaves exactly as a plain select: one select, no retry, no wait.
// TA3: Communion Attempts = 1 reproduces a single plain select exactly.
TEST(SetInterfaceRetry, CapOneIsOneCallAndNoSleep) {
    const Trace refused = Drive(1, {EPROTO, 0});
    EXPECT_FALSE(refused.result.ok);
    EXPECT_EQ(1, refused.calls);
    EXPECT_EQ(1, refused.result.attempts);
    EXPECT_EQ(EPROTO, refused.result.last_errno);
    EXPECT_TRUE(refused.sleeps_us.empty());

    const Trace accepted = Drive(1, {0});
    EXPECT_TRUE(accepted.result.ok);
    EXPECT_EQ(1, accepted.calls);
}

// TA1: caps 0 and -3 are clamped to 1: a script [EPROTO, 0] makes exactly 1 call, 0 sleeps, attempts 1, not-ok (never zero calls, never an errno-0 failure that reads as success).
// TA2: a mis-set Communion Attempts value cannot make the Engine skip the interface select or report a phantom success.
// TA3: the cap has a floor of 1 (defensive clamp).
TEST(SetInterfaceRetry, CapBelowOneIsClampedToOne) {
    for (int cap : {0, -3}) {
        const Trace run = Drive(cap, {EPROTO, 0});
        EXPECT_FALSE(run.result.ok) << "cap " << cap;
        EXPECT_EQ(1, run.calls) << "cap " << cap;
        EXPECT_EQ(1, run.result.attempts) << "cap " << cap;
        EXPECT_EQ(EPROTO, run.result.last_errno) << "cap " << cap;
        EXPECT_TRUE(run.sleeps_us.empty()) << "cap " << cap;
    }
}

// TA1: a transient errno on every attempt at cap 4 exhausts: not-ok, attempts == 4 == calls, last_errno the repeated errno, and exactly 3 sleeps [5, 10, 20 ms] (one between
//      each pair of attempts, NONE after the fourth). The same at cap 7 shows the schedule capping at 40 ms: [5, 10, 20, 40, 40, 40].
// TA2: a DAC that refuses every time is failed after the stated number of tries and no extra wait follows the last refusal, so the error shows promptly.
// TA3: no sleep after the last attempt; `errno=N_attempts=M` carries the last errno and the attempt count.
TEST(SetInterfaceRetry, ExhaustionReportsLastErrnoAndAttemptsAndNeverSleepsAfterTheLast) {
    const Trace four = Drive(4, {EPIPE});
    EXPECT_FALSE(four.result.ok);
    EXPECT_EQ(4, four.calls);
    EXPECT_EQ(4, four.result.attempts);
    EXPECT_EQ(EPIPE, four.result.last_errno);
    EXPECT_EQ((std::vector<int>{kMs5, kMs10, kMs20}), four.sleeps_us);

    const Trace seven = Drive(7, {EBUSY});
    EXPECT_FALSE(seven.result.ok);
    EXPECT_EQ(7, seven.calls);
    EXPECT_EQ(7, seven.result.attempts);
    EXPECT_EQ(EBUSY, seven.result.last_errno);
    EXPECT_EQ((std::vector<int>{kMs5, kMs10, kMs20, kMs40, kMs40, kMs40}), seven.sleeps_us);
}

// TA1: the last errno reported on exhaustion is that of the LAST attempt, not the first: [EPROTO, EPIPE, EIO] at cap 3 reports last_errno EIO, attempts 3.
// TA2: the error text names the refusal the DAC gave last, which is the one the listener's support exchange will quote.
// TA3: the attribution string N is the last attempt's errno.
TEST(SetInterfaceRetry, LastErrnoIsTheLastAttemptsNotTheFirsts) {
    const Trace run = Drive(3, {EPROTO, EPIPE, EIO});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(3, run.result.attempts);
    EXPECT_EQ(EIO, run.result.last_errno);
}

// TA1: timeout_seen is false after a first-try success, after a transient-only exhaustion ([EPROTO] at cap 3, last_errno EPROTO) and after a fatal-only stop (ENODEV); no ETIMEDOUT was returned in any of them.
// TA2: a DAC that merely stalled or left is not reported as one that timed out, so the Engine's second asking is not wrongly withheld from a stall.
// TA3: the Kotlin side never re-walks after a walk that ended in ETIMEDOUT: the flag must be set only by an actual ETIMEDOUT.
TEST(SetInterfaceTimeoutSeen, FalseWhenNoAttemptTimedOut) {
    EXPECT_FALSE(Drive(5, {0}).result.timeout_seen);
    const Trace transient = Drive(3, {EPROTO});
    EXPECT_FALSE(transient.result.ok);
    EXPECT_EQ(EPROTO, transient.result.last_errno);
    EXPECT_FALSE(transient.result.timeout_seen);
    EXPECT_FALSE(Drive(5, {ENODEV, 0}).result.timeout_seen);
}

// TA1: ETIMEDOUT then success at cap 5 reports ok AND timeout_seen true (2 calls): the flag records that a timeout happened even when the call recovered.
// TA2: a DAC that timed out once and then accepted is still reported as having timed out, so the diagnostics and the re-walk gate know the endpoint is slow.
// TA3: ETIMEDOUT once per walk; timeout_seen is true if any attempt in the call returned ETIMEDOUT.
TEST(SetInterfaceTimeoutSeen, TrueWhenATimeoutThenSuccess) {
    const Trace run = Drive(5, {ETIMEDOUT, 0});
    EXPECT_TRUE(run.result.ok);
    EXPECT_EQ(2, run.calls);
    EXPECT_TRUE(run.result.timeout_seen);
}

// TA1: the leak case: ETIMEDOUT then EPIPE on every later attempt at cap 4 ends not-ok after 4 calls with last_errno EPIPE (a TRANSIENT errno) yet timeout_seen true.
//      A control with EPIPE only at cap 4 has timeout_seen false, so the flag, not the last errno, carries the timeout.
// TA2: a DAC whose first control transfer timed out and which then stalls until the attempts run out is still known to have timed out; the Engine does not stack further re-walks on it, so the listener's wait stays bounded.
// TA3: at most two ETIMEDOUT attempts in the altN loop, and the alt-0 bounce, when it timed out, spends the walk's one timeout allowance, so a walk costs at most two timeouts; a walk that saw any timeout is never re-walked; the last errno alone would have hidden the timeout.
TEST(SetInterfaceTimeoutSeen, TimeoutFollowedByTransientsUntilTheCapStillReportsTheTimeout) {
    const Trace run = Drive(4, {ETIMEDOUT, EPIPE});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(4, run.calls);
    EXPECT_EQ(4, run.result.attempts);
    EXPECT_EQ(EPIPE, run.result.last_errno);
    EXPECT_TRUE(run.result.timeout_seen);

    const Trace control = Drive(4, {EPIPE});
    EXPECT_FALSE(control.result.ok);
    EXPECT_FALSE(control.result.timeout_seen);
}

// TA1: ETIMEDOUT, ETIMEDOUT (the second stops the call) reports not-ok, 2 calls, last_errno ETIMEDOUT and timeout_seen true.
// TA2: a DAC whose endpoint times out twice is failed and reported as a timeout.
// TA3: the second ETIMEDOUT stops the call.
TEST(SetInterfaceTimeoutSeen, TrueWhenTheSecondTimeoutStops) {
    const Trace run = Drive(5, {ETIMEDOUT, ETIMEDOUT, 0});
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(2, run.calls);
    EXPECT_TRUE(run.result.timeout_seen);
}

// TA1: with timeout_already_seen true and a script [ETIMEDOUT, 0] at cap 5: not-ok after exactly 1 call, attempts 1, last_errno ETIMEDOUT, timeout_seen true, and NO sleep.
// TA2: a DAC whose alt-0 bounce already cost one control timeout is not made to wait through a second one in the select loop: a walk spends at most two timeouts.
// TA3: the bounce's timeout seeds timeout_seen; the first ETIMEDOUT then ends the call.
TEST(SetInterfaceTimeoutSeen, PreSpentTimeoutEndsAtTheFirstEtimedout) {
    const Trace run = Drive(5, {ETIMEDOUT, 0}, true);
    EXPECT_FALSE(run.result.ok);
    EXPECT_EQ(1, run.calls);
    EXPECT_EQ(1, run.result.attempts);
    EXPECT_EQ(ETIMEDOUT, run.result.last_errno);
    EXPECT_TRUE(run.result.timeout_seen);
    EXPECT_TRUE(run.sleeps_us.empty());
}

// TA1: with timeout_already_seen true, [EPIPE, ETIMEDOUT, 0] at cap 5 stops at the ETIMEDOUT: 2 calls, attempts 2, last_errno ETIMEDOUT, timeout_seen true, sleeps [5 ms]. A bandwidth refusal first ([ENOSPC, ETIMEDOUT, 0]) behaves the same.
// TA2: a pre-timed-out DAC still gets its transient retries, but the first fresh timeout ends the walk.
// TA3: a pre-seeded timeout_seen ends the call at the first fresh ETIMEDOUT; transient errnos keep their retries.
TEST(SetInterfaceTimeoutSeen, PreSpentTimeoutThenTransientThenTimeoutStopsAtTheTimeout) {
    for (int first : {EPIPE, ENOSPC}) {
        const Trace run = Drive(5, {first, ETIMEDOUT, 0}, true);
        EXPECT_FALSE(run.result.ok) << "errno " << first;
        EXPECT_EQ(2, run.calls) << "errno " << first;
        EXPECT_EQ(2, run.result.attempts) << "errno " << first;
        EXPECT_EQ(ETIMEDOUT, run.result.last_errno) << "errno " << first;
        EXPECT_TRUE(run.result.timeout_seen) << "errno " << first;
        EXPECT_EQ((std::vector<int>{kMs5}), run.sleeps_us) << "errno " << first;
    }
}

}  // namespace
