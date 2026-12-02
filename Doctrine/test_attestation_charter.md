# Test Attestation Charter

**Law tier:** Open to amendment

**Status:** ACTIVE 2026-04-29. Project-root governing document.
**Citation form:** `attestation.TA1`, `attestation.TA2`, `attestation.TA3`. Distinct namespace from `charter.*`, `queue.*`, `diag.*`, `registry.*`, `geometric.*`.
**Binds:** every test file authored on or after 2026-04-29. Existing tests authored before 2026-04-29 are not retroactively in violation.

---

## Why this charter exists

Promulgated 2026-04-29 after a hardware regression slipped past repeated audit. The defect: a test verified the *implementation-level call* (a specific `clearExhaustion()` invocation against a specific assembler) without verifying the *user-observable behavior* (audio resumed cleanly without 0:00 seek-bar reset or 0:05 audible artifact). When subsequent work changed the implementation in a way that preserved the call but broke the binding context, the test continued to pass while users heard the regression on hardware.

Root cause: the test had no documented commitment to **what user-observable behavior it protected**. The audit axes verified the test's *position* (does it run? does it cover the changed surface?) without verifying the test's *meaning* (does its passage imply the behavior we care about still holds?).

The charter binds tests to declare their meaning so the audit can verify that meaning is the right meaning.

---

## The Three Attestations

Every test must document three statements in its KDoc or comment block, in order, before any test logic.

### TA1 — What the test tests
A literal description of the test's mechanical assertion. What code path is exercised, what state is set up, what call is made, what return value or side effect is asserted.

> **Example (good):** "Calls `Coordinator.startSession(spec)` with `spec.bitDepth = 24` while a prior 16-bit session is still in `STARTING`; asserts that the new call dispatches `CoordinatorEvent.SessionTerminated` to the prior session's listener before the new session enters `STARTING`."

> **Example (bad):** "Tests session start." (Too vague — does not name the path, the inputs, or the assertion. Cannot be verified from prose.)

### TA2 — What user-observable behavior it protects
The behavior a user would notice if this test failed. **NOT implementation specifics.** A user does not observe `clearExhaustion()` being called; a user observes whether audio resumed without seek-bar reset and without audible artifact.

> **Example (good):** "If a track changes mid-session (e.g., user taps next track during prior track's drain), audio resumes from the new track's 0:00 cleanly with no audible click, no seek-bar reset to 0:00 of the prior track, and no 0:05 silence gap on hardware."

> **Example (bad):** "If `clearExhaustion()` isn't called on the right assembler, the drain-swap fails." (Implementation-level. Tells the auditor what fails internally; does not tell the auditor what the user perceives.)

The TA2 statement is the load-bearing one. If TA2 is wrong (i.e., the test passes but the protected behavior doesn't actually require the test's mechanical assertion), the test gives false confidence. The charter exists to make this verifiable.

### TA3 — What semantics the test preserves
The doctrinal or architectural invariant the test holds the line on. Cite the governing-document law where applicable.

> **Example (good):** "Preserves `queue.TR6` Drain-Swap Fifth Amendment: the new session cannot enter `STARTING` until the prior session's listener receives `SessionTerminated`. Cross-thread ordering is the canonical hazard."

> **Example (bad):** "Preserves correctness." (Untraceable. No governing document is named, no invariant cited.)

TA3 ties the test to the doctrinal corpus so future doctrinal changes (amendments to `queue.TR6`, etc.) flag tests that need to be re-evaluated against the new doctrine.

---

## Documentation format

A canonical TA block at the top of each test (Kotlin example):

```kotlin
/**
 * TA1 (what tested): Calls Coordinator.startSession(spec) with spec.bitDepth=24
 *   while prior 16-bit session is still in STARTING; asserts CoordinatorEvent.SessionTerminated
 *   dispatches to the prior listener before the new session enters STARTING.
 *
 * TA2 (user-observable): Mid-session track change → audio resumes from new track's 0:00 cleanly,
 *   no audible click, no seek-bar reset to 0:00 of the prior track, no 0:05 silence gap on hardware.
 *
 * TA3 (semantics): Preserves queue.TR6 Drain-Swap Fifth Amendment — new session cannot enter
 *   STARTING until prior session's listener receives SessionTerminated.
 */
@Test
fun coordinator_startSession_during_starting_dispatches_terminated_first() { ... }
```

Acceptable variations:
- Inline comment block before `@Test` instead of KDoc, if the file's convention is comments rather than KDoc.
- TA1/TA2/TA3 numbering may use Roman (TA.I / TA.II / TA.III) if the file's broader convention prefers Roman; arabic is the default.

Unacceptable:
- Omitting any of the three.
- Combining TA1 and TA2 into a single statement ("tests that audio plays correctly when ..."). Mechanical assertion (TA1) and user-observable behavior (TA2) are categorically distinct; combining them is exactly the failure mode the charter addresses.
- Citing TA3 without a governing-document reference when one is available. "Preserves correctness" is forbidden.

---

## Negative scope

- **The charter does not mandate a specific test framework, runner, or assertion library.** TA documentation is independent of JUnit / Kotest / Spock / instrumented vs unit / etc.
- **The charter does not mandate test count or coverage thresholds.** It governs the meaning of tests that exist, not how many should exist.
- **The charter does not bind production code KDoc.** Production code has its own Comment Audit posture under each governing document; TA discipline is test-file-specific.
- **The charter does not require TA3 to cite a governing document if no relevant doctrine exists.** A TA3 of "preserves the contract that `<N>(...)` returns null when the input is empty" is acceptable when the contract is local and no governing law covers it; the charter requires citation **when applicable**, not always.
