# Contributing to Vox Machina

## The contributor agreements

From `NOTICE`: "Contributions are accepted under the Vox Machina Individual
Contributor License Agreement (CLA-INDIVIDUAL.md), from adults only. Where an
employer or other organization holds rights in a contribution, it also signs the
Vox Machina Corporate Contributor License Agreement (CLA-CORPORATE.md)."

Read `CLA-INDIVIDUAL.md` and, where it applies to you, `CLA-CORPORATE.md` before
you send anything. Those files are the agreements; this page does not restate
their terms.

## Pull requests

Pull requests are merged only by the maintainer.

## The law of the project

The rules the code is held to are in `Doctrine/`.

Vox Machina's law has three tiers. **Foundational** law is the Engine's identity.
It changes only on the maintainer's own initiative; a pull request proposing to
change it is closed. Law **open to amendment** governs engineering. Propose a
change by pull request with its reason; it is reviewed against the rest of the
law and merged, if at all, by the maintainer. **Internal procedure** is the
maintainers' own working method; it is not published and binds no contributor.
Each law file states its tier under its title. In a file of both public tiers,
each Foundational clause is marked and every unmarked clause is open to
amendment.

## Source files

Every new source file of Vox Machina's own code carries the header in
`HEADER.txt`, in the comment form of its language. The note under the header in
that file says how the copyright line is written. Third-party files keep their
own headers.

## Public text

Comments in the shipped source, the lint checks, the tools, the scripts and the
build files, the public law files, and commit messages say what the code does or
what the law requires. The history of a change, the names of internal work
items, who ruled on what, and references to internal procedure do not belong in
them. Product copy and test sources are outside this rule.

## Tests

Run the unit tests with:

```
./gradlew testDebugUnitTest
```

## The bench tools

The programs under `tools/` are the maintainer's measurement rigs. They are
written for Git Bash on the maintainer's machine, and the device runners are
written for one specific phone.
