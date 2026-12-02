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

/**
 * set_interface_retry.h -- the failure-gated retry for the USB SET_INTERFACE (alt=N) select at transport open.
 *
 * Header-only and free of Linux and USB headers, so a host test can
 * include it. The ioctl and the sleep are injected: production passes the real USBDEVFS_SETINTERFACE
 * ioctl and usleep; a test passes fakes.
 *
 * WHAT IT IS. A bounded retry of one blocking control transfer. A first-try success issues exactly one
 * ioctl and never sleeps; every wait and every further transfer happens only after a refusal.
 *
 * The retried set is the one ClassifySetInterfaceErrno below defines: transient errnos retry freely,
 * ETIMEDOUT at most once per call (each timed-out attempt costs the kernel's whole control timeout), every
 * other errno stops at once. A bandwidth refusal (ENOSPC, ENOMEM) is raised by the host: no SET_INTERFACE
 * reaches the DAC until the reservation succeeds. On a SuperSpeed device with link power management the
 * kernel may toggle the link power features first, and ENOMEM can come from that step. A re-walk of the open
 * repeats the UAC2 SET_CUR.
 *
 * SCHEDULE. The backoff before retry k (k = 0, 1, 2, 3) is 5, 10, 20, 40 ms. Linux sound/usb/endpoint.c
 * retries EPROTO on its interface select with 5/10/20/40/80 ms since v6.15, and in some stable backports (v6.6.115, v6.12.60); absent in v6.14 and the v6.6 base;
 * ours is that schedule's first four steps. EINTR (an OS interruption, not a device fault) waits 0 ms.
 *
 * TIMEOUT. Each ETIMEDOUT costs the kernel's whole control timeout, so one call retries it at most once, and
 * timeout_seen tells the caller (which may re-walk the open) that a timeout already occurred. The alt-0 bounce
 * that precedes the select spends the walk's one timeout allowance only when it timed out: then the caller
 * passes timeout_already_seen = true and the first ETIMEDOUT in the loop ends the call, so a walk spends at most two
 * kernel control timeouts (the bounce's and one more).
 */
#pragma once

#include <cerrno>
#include <functional>

namespace vox::usb {

enum class SetInterfaceErrnoClass { kTransient, kTimeout, kFatal };

/** Classifies the errno of a refused SET_INTERFACE: retry freely, retry once, or stop. */
inline SetInterfaceErrnoClass ClassifySetInterfaceErrno(int err) {
    switch (err) {
        case EPROTO:
        case EINTR:
        case EPIPE:
        case EIO:
        case EBUSY:
        case ENOSPC:
        case ENOMEM:
            return SetInterfaceErrnoClass::kTransient;
        case ETIMEDOUT:
            return SetInterfaceErrnoClass::kTimeout;
        default:
            return SetInterfaceErrnoClass::kFatal;
    }
}

/** The outcome of one RunSetInterfaceWithRetry call. last_errno is 0 on success; timeout_seen is true if the caller seeded it or an attempt timed out. */
struct SetInterfaceRetryResult {
    bool ok;
    int last_errno;
    int attempts;
    bool timeout_seen;  // true if the caller seeded it (the alt-0 bounce timed out) or any attempt in this call returned ETIMEDOUT
};

/** Microseconds to wait before retry number retry_index (counted from 0) after errno err; EINTR waits none. */
inline int SetInterfaceBackoffUs(int retry_index, int err) {
    if (err == EINTR) return 0;
    if (retry_index < 0) retry_index = 0;
    if (retry_index > 3) return 40000;
    const int us = 5000 << retry_index;
    return us > 40000 ? 40000 : us;
}

/**
 * Runs the select with at most attempt_cap attempts (a cap below 1 is clamped to 1). ioctl_fn returns 0
 * on success, otherwise the positive errno. sleep_us_fn is called only with a positive wait, only between
 * attempts (never after the last). timeout_already_seen seeds timeout_seen: true when the walk's timeout
 * allowance is already spent (the alt-0 bounce timed out).
 */
inline SetInterfaceRetryResult RunSetInterfaceWithRetry(int attempt_cap,
                                                        const std::function<int()>& ioctl_fn,
                                                        const std::function<void(int)>& sleep_us_fn,
                                                        bool timeout_already_seen = false) {
    if (attempt_cap < 1) attempt_cap = 1;
    SetInterfaceRetryResult result{false, 0, 0, timeout_already_seen};
    for (int attempt = 0; attempt < attempt_cap; ++attempt) {
        result.attempts = attempt + 1;
        const int err = ioctl_fn();
        if (err == 0) {
            result.ok = true;
            result.last_errno = 0;
            return result;
        }
        result.last_errno = err;
        const SetInterfaceErrnoClass cls = ClassifySetInterfaceErrno(err);
        if (cls == SetInterfaceErrnoClass::kFatal) return result;
        if (cls == SetInterfaceErrnoClass::kTimeout) {
            if (result.timeout_seen) return result;
            result.timeout_seen = true;
        }
        if (attempt + 1 < attempt_cap) {
            const int wait_us = SetInterfaceBackoffUs(attempt, err);
            if (wait_us > 0) sleep_us_fn(wait_us);
        }
    }
    return result;
}

}  // namespace vox::usb
