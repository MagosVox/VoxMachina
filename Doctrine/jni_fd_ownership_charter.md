---
name: JNI FD Ownership Sub-Charter
description: Governing doctrine for file-descriptor ownership at the JNI bridge — ownership transfer on entry, exhaustive close on every return path, bridge-side reclaim on the pre-entry VM-throwable path, the no-touch-after-detach rule for Kotlin callers, and cross-process Binder FD transfer. Laws jni.fd1, jni.fd2, jni.fd3, jni.fd4, jni.fd5.
type: project
---

## SUB-CHARTER — The JNI FD Ownership Contract of Vox Machina Secundus
### Governing Doctrine for File-Descriptor Lifetime Across the JNI Bridge

**Law tier:** Open to amendment

### PREAMBLE

The engine charter (`charter.md`) governs the audio path — ingress, policy,
transformation, transport, sessions, coordinators, workflows, the platform
edge. The diagnostic surface charter (`diagnostic_surface_charter.md`)
governs observability. The threading charter (`threading_charter.md`)
governs which thread may enter which engine method.

**This sub-charter governs the lifetime of a Java-supplied file descriptor
once it crosses the JNI boundary.** It binds the bridges through which
Kotlin hands a detached FD to native code: who owns the FD at each instant,
which side is responsible for closing it on which return path, and how the
two sides recover from the narrow pre-entry failure window in which neither
side has yet committed.

**Scope is narrow by ratification.** This sub-charter governs FD
ownership only. Broader JNI-bridge doctrine — threading binding, exception
propagation across the boundary, signature stability, JNI_OnLoad self-test
discipline, handle-registry doctrine — is out of scope and will be codified
in separate sub-charters as the changes that motivate them are made. The
discipline of *one sub-charter per doctrinal axis* (see
`library_charter.md`'s three-register carve and `threading_charter.md`'s
`tc` / `diag.Th` carve) is honored here by deferring rather than
overreaching.

---

### I. PURPOSE

- **Carve FD-ownership doctrine from the broader JNI bridge surface.** The
  FD contract is small, exact, and reusable; conflating it with threading
  or exception-propagation doctrine would obscure the law and invite the
  same kind of scope drift the library / queue / diagnostic carves were
  promulgated to forestall.
- **Codify the ownership-transfer rule** as enforceable doctrine. The
  rule is already canon in the headers of every FD-receiving JNI bridge
  in the engine; this sub-charter is the first canonical-doctrine
  declaration of what those headers describe.
- **House FD-ownership laws** under the `jni.fd` namespace prefix to
  disambiguate from any future broader `jni` laws (which would receive
  a different sub-prefix when their changes are made).

### II. DOCTRINAL FOUNDATION — OWNERSHIP IS A TRANSITION, NOT A SHARING

A file descriptor that crosses the JNI boundary is owned by exactly one
side at any instant. There is no shared ownership, no reference-counted
hand-off, no "both sides close on best effort." Ownership transitions
atomically at a single named seam — entry into the native function — and
once the transition is committed, the receiving side is solely responsible
for closing the FD on every return path, success or failure.

Three registers are governed:

1. **Pre-entry register.** The detached FD has been produced by the Kotlin
   side but native code has not yet executed any statement. The FD is
   owned by the Kotlin side. If the call site is unable to enter native
   code — typically because the native library failed to load and a
   VM-throwable was raised before any JNI function executed — the Kotlin
   side retains ownership and is responsible for reclaim.

2. **Post-entry register.** The native function has executed at least one
   statement. Ownership has transferred. The native side is solely
   responsible for closing the FD on every return path. The Kotlin caller
   MUST NOT touch the FD after entry has been committed, regardless of
   whether the native function returns success, failure, or throws.

3. **Reclaim register.** A narrow recovery path is permitted at the
   bridge-side error hook for the pre-entry failure case only. The
   bridge-side hook may close the detached FD when it can prove the
   native function did not execute. This is the sole exception to the
   single-owner rule and is governed by the same once-and-only-once
   discipline as the post-entry close.

The contract forecloses two regression classes:

- **Double-close.** Two sides each believing they own the FD and each
  closing it. The post-entry register's "native side closes on every
  return path" clause prevents the Kotlin side from re-closing on
  failure; the reclaim register's pre-entry guard prevents the bridge
  hook from re-closing after native has taken ownership.
- **FD leak.** Neither side closing the FD because each assumed the
  other had. The post-entry register's "every return path" clause and
  the reclaim register's pre-entry hook together cover the full
  state space.

### III. LAWS

- **`jni.fd1` — Ownership Transfers At Entry.** A Java-supplied file
  descriptor passed into a JNI function that declares FD-ownership semantics
  is owned by the native side from the moment native code has executed any
  statement of that function. The transfer is atomic at the entry seam; no
  intermediate state exists in which both sides share ownership. The Kotlin
  caller MUST detach the FD from any owning wrapper before invoking the
  bridge so that the wrapper's own close path cannot race the native owner.

- **`jni.fd2` — Native Closes On Every Return Path.** Once ownership has
  transferred per `jni.fd1`, the native side is solely responsible for
  closing the FD on every return path of the receiving function — success,
  every named failure branch, and every unnamed failure branch that returns
  before constructing a longer-lived owner. A native function that takes
  ownership of an FD and returns without closing it (or without transferring
  ownership to a longer-lived native owner whose destruction will close it)
  is in violation. The contract is exhaustive: there is no return path
  exempt from the close obligation.

- **`jni.fd3` — Pre-Entry Reclaim At The Bridge Hook.** A bridge-side
  error hook MAY close a detached FD when, and only when, it can prove
  native code did not execute any statement of the receiving function
  (the canonical case is a VM-throwable raised before the JNI call
  completed entry — e.g. UnsatisfiedLinkError or NoSuchMethodError). This
  is the sole exception to the single-owner rule and is governed by the
  same once-and-only-once discipline as the post-entry close. A bridge
  hook that closes the FD on any error reachable after native entry is
  in violation; that path is covered by `jni.fd2`.

- **`jni.fd4` — No Kotlin Touch After Detach.** The Kotlin caller MUST NOT
  read, write, close, dup, or otherwise touch the FD on any path after
  detaching it for the bridge call, with the sole exception of the
  bridge-side error hook governed by `jni.fd3`. The detach plus the
  successful or failed bridge call together discharge the Kotlin side's
  responsibilities; subsequent Kotlin-side touches are double-close
  hazards by construction.

- **`jni.fd5` — Cross-Process Transfer Via Binder (Pre-Entry Register,
  Process Hop).** When a `ParcelFileDescriptor`
  crosses not only the JNI boundary but a PROCESS boundary — dup'd over
  Binder from a coordinating process to a worker process (e.g. main →
  `:tagworker`) — the coordinating (main) side MUST close its own local copy
  immediately upon confirmed successful dispatch of the dup'd copy, and
  BEFORE the receiving process may begin any native use of its copy. A
  Binder-transferred `ParcelFileDescriptor` shares the underlying
  open-file-description (and its file offset) with the sender's copy;
  retaining a live copy on both sides past dispatch is a cross-process race
  on that shared offset and is FORBIDDEN. Once the coordinating side has
  closed its copy, `jni.fd1`–`jni.fd4` govern UNCHANGED within the receiving
  process, treating that process's own Kotlin-side PFD wrapper as the "Kotlin
  caller" for its own local JNI entry into native code. Each
  independently-dispatched round-trip (e.g. a CAPTURE round-trip against the
  ORIGINAL document, a separate WRITE round-trip against a TEMP document)
  carries its OWN `ParcelFileDescriptor`, opened against its OWN document, by
  the coordinating side. There is no shared offset across round-trips — only
  within one round-trip's single fd, for its duration. A worker-side HANG is
  recovered via the coordinator's own bounded IPC timeout (governed by the
  coordinator's own doctrine, not this charter); because the coordinator
  already closed its copy at dispatch per this law, killing the worker
  process reclaims the worker's copy at the kernel level with no
  coordinator-side leak.

  - **Synchronous-transport corollary.**
    The "close BEFORE the receiver's native use" ordering above presumes an
    ASYNCHRONOUS dispatch (dispatch → sender closes → receiver begins). A
    **SYNCHRONOUS (blocking, two-way) Binder call** satisfies this law's INTENT
    by a different mechanism and is doctrinally sufficient: the coordinating
    thread is parked inside the transaction for its ENTIRE duration and
    provably performs NO operation on the shared fd while the worker uses it —
    so the forbidden cross-process race on the shared open-file-description
    offset cannot occur (no concurrent *access*, only concurrent *openness*,
    which is not itself a race). In this mode the coordinating side MUST close
    its local copy in a `finally` on EVERY return path (success, failure,
    remote death via `DeadObjectException`/`RemoteException`, watchdog timeout)
    — discharging ownership the instant the call returns — and MUST NOT touch
    the fd (read / seek / write) at any point after dispatch (the `jni.fd4`
    no-touch-after-detach discipline, extended to this cross-process seam). The
    literal close-strictly-before-native-use ordering is NOT required for a
    blocking transport: a blocked caller cannot execute a close ahead of the
    callee it awaits, and no concurrency exists for that ordering to protect
    against. A two-phase "take-ownership + ack" handshake to obtain literal
    happens-before ordering is PERMITTED but NOT REQUIRED; the
    simpler synchronous form (fewer round-trips, no added state machine) is the
    cleaner and correct choice. A worker HANG is still bounded by
    the coordinator's own IPC watchdog; on timeout the coordinator kills the
    worker (reclaiming the worker's copy at kernel level) AND closes its own
    copy in the same `finally` — no leak on either side.

### IV. ACCEPTANCE CRITERIA

A change is JNI-FD-ownership-compliant when:

1. **Every FD-receiving JNI function declares the contract.** Every
   native function that accepts a file descriptor from Kotlin and takes
   ownership per `jni.fd1` carries a KDoc-equivalent header stating the
   ownership contract in terms of the four laws, anchored to this
   sub-charter. Current covered bridges: `ffmpeg_decoder_jni.cpp`,
   `flac_decoder_jni.cpp`, `dst_native_bridge.cpp`,
   `wvdsd_native_bridge.cpp`. Future FD-receiving JNI bridges MUST add
   the anchor at introduction.
2. **Every return path closes.** Every named and unnamed return path of
   an FD-receiving JNI function either closes the FD or transfers it to
   a longer-lived owner whose destruction closes it. `jni.fd2` admits no
   exempt branches.
3. **Bridge hooks reclaim only pre-entry.** Every bridge-side error hook
   that closes a detached FD demonstrably runs only on the pre-entry
   failure path. Reclaim invoked on a post-entry error is a `jni.fd2`
   /`jni.fd3` double-close hazard.
4. **No Kotlin-side post-detach touches.** No code path on the Kotlin
   side reads, writes, closes, or duplicates the detached FD after the
   bridge call has been issued, save the pre-entry reclaim hook.

### V. EVOLUTION

Future JNI-FD-ownership laws may join `jni.fd1`–`jni.fd5` here. Numerals
are assigned at the time a law is codified, not reserved by speculation.
The next-free numeral is `jni.fd6`.

Broader JNI-bridge doctrine — threading binding at JNI surfaces, exception
propagation across the boundary, signature-stability lockstep (currently
encoded ad-hoc in `JNI_OnLoad` self-tests), handle-registry single-ownership
doctrine — is out of scope for this sub-charter and will be codified in
its own sub-charter(s) when the motivating change is made. The `jni` namespace
is reserved at the compendium-prefix level; future JNI sub-charters will
claim their own sub-prefixes under `jni` without collision. Sub-prefix
labels are assigned at codification, not reserved by speculation.

Charter amendments to this sub-charter follow the same protocol as
`library_charter.md`, `threading_charter.md`, and
`diagnostic_surface_charter.md`: scope-justified, citation-pinned,
`laws_compendium.md` indexed.
