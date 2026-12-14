---
name: refactor-java
description: Refactor one Java domain operation in an open IntelliJ project using Git-aware MCP tools, then test it and obtain independent commit and runtime reviews.
---

# Refactor Java

Run one round per user request. Select the target, make the edits and run the tests yourself. You are the only writer in the task worktree.

## Choose one improvement

- Start from a clean worktree and record its absolute path and base SHA. Check the [IntelliJ router and guarded Rename](references/intellij-tools.md#call-through-the-router) against that checkout.
- Follow the user's selection criteria. Otherwise use existing PMD/CPD findings or scan production Java with the [PMD ruleset](references/pmd-refactoring.xml) and CPD at 100 tokens. Complexity, nesting, duplication, 300-line classes and 20-line methods are leads. Compare candidates against actual callers and tests.
- Trace one domain operation from its entry point. Name what a reader could skip or what a maintainer could change in one place. For Extract, weigh the arguments passed against the decisions hidden. For Inline, check how many callers would acquire a copy of the rule. Share a rule when the same requirement should change both sites. Look for nearby implementations CPD missed and consult history when ownership is unclear.
- Consider [moving a nested class to its own file or a top-level class to a feature package](references/intellij-tools.md#java_move_class) when it makes an operation easier to follow. Check other consumers and respect module boundaries. Choose names used by the domain and favor native operations when they give the same benefit.
- If no candidate offers a concrete improvement, report why and finish. Otherwise record a brief plan and identify the contracts and tests that cover it. Establish a passing baseline or reuse one for the same SHA, suite and JDK. For uncovered behavior, choose a covered target or add characterization tests in a separate preparatory commit.

## Refactor and test

Use the fork's router-only refactorings, including Rename. Read the relevant [tool entry](references/intellij-tools.md) on demand. Run one write at a time, [verify its receipt](references/intellij-tools.md#verify-a-write-receipt) against Git and locate the next target on the new revision. For an unindexed source root, check the project import before continuing.

When a name misleads you while tracing the operation, check what it means at its uses, including after updates. Use [Rename](references/intellij-tools.md#java_rename) if the new name resolves that misreading. A rename can be the whole improvement. Stay within code you needed to read and keep established domain terms. Check name-based contracts, including serialized private fields and public parameter names exposed by `-parameters` or framework binding. If compatibility is unclear, prefer a local rename or leave the name alone.

For a cross-class move, trace callers, private helpers, static imports and injected or generated members. Preserve published entry points. Compile after the first cross-class change, then use native follow-ups for intermediate errors. Make small manual changes for unsupported steps or repairs with a known original binding. Commit them separately with ordinary messages before the next MCP write.

Try [Delete Unused](references/intellij-tools.md#java_delete_unused) first. If a lint finding remains, verify why. Fix genuine dead code or narrowly suppress an intentional use in a separate manual commit. Rerun the originating linter and confirm only the intended finding cleared.

Compile production and affected test sources and run the baseline suite on the final revision using the same build settings. Confirm moved or renamed tests still run. If a test fails, report the command, failing test and observed result before proceeding.

## Review and report

Once tests pass, spawn two read-only reviewers independently with `fork_turns="none"`. Give each the worktree path, base and final SHAs, the original task or neutral domain question, and its own assignment. Let each form a judgment from the code without seeing your rationale or the other review.

- **Commits and readability.** Inspect every commit, especially manual edits and changed assertions. Trace the reader's path before and after. Identify what became easier to find or change and any extra navigation.
- **Runtime and API contracts.** Trace observable behavior from affected callers, including side effects, logs and I/O where relevant. Check Spring wiring or proxy boundaries for Spring code. For a changed published API, consider running a client compiled against the baseline on the final library and recompiling its source.

Report the change, commit range, tool-assisted and manual commits, test results and both reviews, including unresolved findings. End the round here. The user initiates the next one.
