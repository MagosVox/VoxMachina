---
name: Engine Thread Contract Sub-Charter
description: Governing doctrine for engine-side thread binding — main-thread duties, off-main-thread duties, named-thread binding, and synchronization at multi-thread entry points. Laws tc.Th1, tc.Th2, tc.Th3 (reserved gap), tc.Th4, tc.Th5.
type: project
---

## SUB-CHARTER — The Engine Thread Contract of Vox Machina Secundus
### Governing Doctrine for Engine-Side Thread Binding and Multi-Thread Entry Discipline

**Law tier:** Open to amendment

### PREAMBLE

The engine charter (`charter.md`) governs the audio path — ingress, policy,
transformation, transport, sessions, coordinators, workflows, the platform
edge. The diagnostic surface charter (`diagnostic_surface_charter.md`)
governs observability of engine state, including which thread publishes each
snapshot tier. The queue charter (`queue_charter.md`) governs the ordering
layer between user intent and engine sessions, including the pacing-thread
ownership rules for cut primitives (`queue.T15`).

**This sub-charter governs how engine call sites bind to threads.** It names
the laws that constrain *which thread may invoke which engine method*, and
how the engine reacts when a violation occurs. It is the doctrinal home of
the assertion primitives the engine uses to make these bindings visible at
runtime.

**Distinct from `diag.Th`.** The diagnostic surface charter's §VI Threading
Contract (`diag.Th1`–`diag.Th5`) governs *which thread publishes each
diagnostic snapshot tier* (static / periodic / event-driven) and the
publication-mechanism discipline (StateFlow over callbacks). The two
namespaces address different surfaces:

- `diag.Th[N]` — *Where does diagnostic state come from?* (publication
  authority and snapshot atomicity by tier.)
- `tc.Th[N]` — *Which thread is allowed to enter this engine call?*
  (call-site binding and runtime assertion.)

A single component may carry citations from both namespaces with no
collision: `PlaybackCoordinator` is bound by `diag.Th1` (its events publish
to the event-driven snapshot tier from a single thread) and by `tc.Th5`
(its public methods admit calls from multiple threads and synchronize
internally). Readers researching engine threading should consult both
sub-charters; readers researching snapshot publication should consult
`diagnostic_surface_charter.md` §VI exclusively.

---

### I. PURPOSE

- **Carve engine-thread binding from snapshot-publication threading.** The
  diagnostic surface charter's `diag.Th[N]` namespace concerns publication;
  this sub-charter concerns admission. Conflating them was the namespace
  ambiguity that motivated the `tc` prefix.
- **Codify the engine's main-thread / off-main-thread discipline** as
  enforceable doctrine. The contract is the law; the runtime assertion
  primitive that implements it is engine code, governed by but not
  identical to this doctrine.
- **House engine-thread laws** under the `tc` namespace prefix (Thread
  Contract) to disambiguate from `diag.Th` and from the queue charter's
  `queue.T` (named transitions) and `queue.TR` (drain-swap).

### II. DOCTRINAL FOUNDATION — THREAD-BINDING AS POLICY

Threading is not a runtime concern that the engine discovers as it executes.
It is a build-time policy: each engine entry point declares the thread or
thread class from which it admits calls, and a violation is a contract
breach at the seam, not a downstream defect. The Foundational Philosophy
of the engine charter (`charter.§I.1`: *Build for truth, not convenience*;
`charter.§I.2`: *Policy precedes runtime*) extends to thread admission.

Two registers are governed:

1. **Main-thread admission.** Operations whose correctness depends on the
   Android main looper — coordinator entry points reached from UI gestures,
   USB attach/detach broadcasts, and permission callbacks.
2. **Off-main-thread admission.** Operations whose blocking or latency would
   stall the main thread if mis-bound — session lifecycle, I/O, decoder
   work, scan work.

A third register — named-thread admission — extends the contract to threads
that are neither the main looper nor a generic background thread, but are
the engine's own purpose-built threads (e.g. the pacing thread, the
coordinator event thread).

Multi-thread admission is permitted at coordinator-class surfaces under
`tc.Th5`, with the cost that internal synchronization is mandatory.

### III. LAWS

- **`tc.Th1` — Main-Thread Admission.** Coordinator methods shall only be
  called from the main thread. A call site that invokes a `tc.Th1`-bound
  method off the main thread is in violation; the engine MUST surface the
  violation as a contract breach when contract checks are enabled.
  Coordinator methods are bound here because their downstream effects
  reach UI state and Android framework surfaces whose contracts demand the
  main looper.

- **`tc.Th2` — Off-Main-Thread Admission.** Session and I/O methods shall
  not block the main thread. A call site that invokes a `tc.Th2`-bound
  method from the main thread is in violation; the engine MUST surface the
  violation as a contract breach when contract checks are enabled. This
  law forecloses the regression class in which a long-running session or
  I/O operation, accidentally invoked from a UI gesture, stalls the main
  looper and produces ANR-class symptoms.

- **`tc.Th3` — Historical Gap.** No engine-threading law occupies the
  `Th3` numeral. The gap is a historical artifact of the code-side
  drift in `ThreadContract.kt`; it is preserved rather than renumbered
  so existing references to `tc.Th1`, `tc.Th2`, `tc.Th4`, and `tc.Th5`
  in code remain stable. The gap carries no doctrinal weight of its
  own — future engine-threading laws are appended at the next-free
  numeral (Th6+) per the same protocol that governs `library.L[N]`
  numbering. The Th3 slot is currently undefined; no operative law
  lives there.

- **`tc.Th4` — Named-Thread Admission.** Engine methods whose correctness
  depends on execution by a specific purpose-built thread (identified by
  thread name prefix) shall declare the bound thread name. A call site
  that invokes a `tc.Th4`-bound method from a thread whose name does not
  match the declared prefix is in violation; the engine MUST surface the
  violation as a contract breach when contract checks are enabled. This
  law extends the binary main/off-main discipline of `tc.Th1` and
  `tc.Th2` to engine-internal threads where neither generic register is
  precise enough. The runtime assertion primitive for `tc.Th4`
  (`assertThread(expectedName, ...)`) exists in code; this sub-charter
  is the first canonical-doctrine declaration of the binding it serves.

- **`tc.Th5` — Multi-Thread Entry with Synchronization.** Engine surfaces
  that admit calls from more than one thread class (typically a
  coordinator-style surface reached from both main-thread events and
  off-main-thread session lifecycle) shall guarantee internal
  serialization sufficient to preserve state-machine integrity under
  concurrent entry. Where the engine relies on JVM monitor reentrancy or
  an equivalent serialization mechanism, the choice is part of the
  binding; downstream callbacks invoked from within a synchronized
  region MUST be safe to re-enter the surface. **Codification note:**
  `tc.Th5` is declared here for the first time as canonical doctrine.
  No dedicated runtime assertion primitive exists yet; compliance is
  enforced by the surface's own synchronization mechanism (typically
  `@Synchronized` or equivalent). A future assertion primitive for
  multi-thread-entry surfaces may be added without re-numbering this
  law.

### IV. ACCEPTANCE CRITERIA

A change is engine-thread-contract-compliant when:

1. **Bindings declared at the seam.** Every new engine entry point that
   admits calls from a constrained thread class declares the binding by
   `tc.Th[N]` citation in its KDoc.
2. **Assertions match bindings.** Where the engine's contract-check
   primitive is invoked, the assertion matches the declared binding
   (main / not-main / named-thread). Drift between cited law and
   asserted thread is a doctrinal bug to be repaired in the code's
   favor unless the citation is itself the change's purpose.
3. **No silent off-main-thread blocking.** No code path reachable from
   a `tc.Th1`-bound entry blocks on I/O, session lifecycle, or decoder
   work without first transferring to a `tc.Th2`-eligible thread.
4. **Multi-thread surfaces serialize.** Every `tc.Th5`-cited surface
   demonstrates internal serialization at every public method.

### V. EVOLUTION

Future engine-threading laws may join `tc.Th1`, `tc.Th2`, `tc.Th4`, and
`tc.Th5` here. Numerals are assigned at the time a law is codified, not
reserved by speculation. The next-free numeral is `tc.Th6`; the `tc.Th3`
slot remains a historical gap per §III and is not reused or repurposed.

Charter amendments to this sub-charter follow the same protocol as
`library_charter.md` and `diagnostic_surface_charter.md`: scope-justified,
citation-pinned, `laws_compendium.md` indexed.
