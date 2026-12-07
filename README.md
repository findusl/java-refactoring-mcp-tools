# Java Refactoring MCP Tools

Native IntelliJ Java refactoring tools for AI coding agents, via MCP. This IntelliJ IDEA plugin
extends the IDE's built-in MCP Server with PSI-aware Java refactorings — Extract Method, Change
Signature (add parameter), Move Class, Delete Unused, and more — so an MCP client such as Claude Code
or Codex can invoke IntelliJ IDEA's native refactoring engine instead of rewriting Java with text
patches.

Agents plan first and get approval before any source change: the plugin never edits text directly and
never calls an LLM itself.

The plugin exposes `java_*` tools (plus a read-only symbol locator): local extractions
(extract method, introduce variable/constant/field), API evolution (change signature,
inline variable/method, delete unused), member ownership (move instance method, make static,
convert to instance method, encapsulate fields), type structure (extract interface/superclass,
pull/push members, use interface where possible), complex structural operations (introduce
parameter object, replace method with method object, extract delegate, replace inheritance with
delegation, move class), and `java_locate_symbol` for exact targeting coordinates.

## Why IDE refactoring instead of text editing?

Coding agents usually change Java by producing patches, replacements, or whole-file rewrites. That is
enough for a local edit, but a structural Java refactoring depends on semantic facts a diff cannot
see: which declaration an identifier resolves to, which call sites and overrides a signature change
reaches, which members and subclasses an inheritance change touches, and how overloads and project
structure constrain the result.

This plugin routes those operations to IntelliJ IDEA's native refactoring processors. The IDE resolves
the selection against the current PSI, computes the change, updates the affected files and references,
and records it as one IDE command that a single Undo reverses. There is no separate MCP server to
install: the plugin registers one toolset with IntelliJ IDEA's built-in MCP Server, which keeps
transport, authentication, project routing, and client connectivity. If a native processor refuses the
selection, the tool reports the failure instead of falling back to a text edit.

## Requirements

- JDK 25 to compile the plugin, with Java 21 bytecode output.
- IntelliJ IDEA 2026.3.0.1 (build 263.7307.353) with the bundled MCP Server and Java plugins.
- A local Git worktree for write tools, with `git` on the IDE process's `PATH` and a configured commit identity.

## Architecture

```text
Codex (or another MCP client)
        |
        | java_extract_method, java_replace_inheritance_with_delegation, ...
        v
IntelliJ MCP Server
        |
        v
JavaRefactorToolset (one MCP adapter, one tool per native refactoring)
        |
        v
Native IntelliJ refactoring processor (ExtractMethodProcessor, InheritanceToDelegationProcessor, ...)
        |
        v
PSI-aware source change grouped as one IDE command (one Undo)
```

The MCP Server owns transport, authentication, project routing, JSON Schema generation, and client
connectivity. The plugin owns input validation, current-PSI resolution, and native refactoring
execution.

## Enabling the MCP tool

1. Run the plugin in a sandbox IDE: `./gradlew runIde`.
2. With the plugin loaded, `java_extract_method` is registered in the built-in MCP Server and
   appears in **Settings | Tools | MCP Server | Exposed Tools**, where it can be enabled or
   disabled.
3. Connect an MCP client (e.g. Codex) to that sandbox MCP Server and confirm the tool is
   discoverable (Codex: `/mcp`).

## Tool contract

### Input

| Field | Type | Meaning |
|---|---|---|
| `pathInProject` | string | Java file path relative to the selected IntelliJ project root. |
| `startLine` | integer | 1-based inclusive start line. |
| `startColumn` | integer | 1-based inclusive start column. |
| `endLine` | integer | 1-based line containing the exclusive end position. |
| `endColumn` | integer | 1-based exclusive end column. |
| `methodName` | string | New lower-camel-case Java method name. |
| `checkoutPath` | string | Absolute path of the intended Git worktree root. |

Positions are **1-based**, the start is **inclusive**, and the end is **exclusive**: the selected
text runs from `startLine:startColumn` up to `endLine:endColumn`. Pass `projectPath` for MCP routing
and `checkoutPath` to verify the intended Git worktree.

The tool ignores the user's current editor selection — it resolves the supplied range against the
latest document and PSI state on every call.

### Success response

On success the tool returns a JSON envelope that echoes which project the refactoring ran in, so a
multi-project setup stays auditable regardless of which MCP client made the call:

```json
{
  "ok": true,
  "operation": "java_extract_method",
  "filePath": "src/main/java/example/Calc.java",
  "projectBasePath": "/home/example",
  "methodName": "calculateTotal",
  "summary": "Extracted method 'calculateTotal'.",
  "worktreePath": "/home/example",
  "gitCommitSha": "2ee5f9055d2118e95e55dfd5d55101ad89747a74f",
  "changedPaths": ["src/main/java/example/Calc.java"]
}
```

- `filePath` is the edited file path relative to the target project root.
- `projectBasePath` is the absolute path of the IntelliJ project that hosted the refactoring — use it
  to confirm which project was actually modified when multiple projects are open in the same IDE.

### Project routing

The MCP host uses `projectPath` to select the open IntelliJ project. All Java write tools also
require `checkoutPath`, an absolute path that must resolve to both the selected project root and
its Git worktree root. `java_locate_symbol` can inspect a dirty worktree and does not consult Git.

### Native Rename and Git commits

Call `java_locate_symbol` to find the declaration name, then pass its exact `startLine`,
`startColumn`, `endLine`, and `endColumn` to `java_rename` with `pathInProject`, `newName`,
`checkoutPath`, and host `projectPath`. Rename updates Java references across files and renames a
matching class file when IntelliJ's native processor requires it. Conflicts and read-only usages
cause a refusal.

Write calls serialize per worktree. Staged, unstaged, untracked, and unsaved editor changes must be
resolved before an operation starts. The source must belong to an indexed Java source root.
After the native operation succeeds, the guard verifies the physical files and commits the exact
changed paths with a `Refactoring-Tool` trailer. The response includes `gitCommitSha`,
`worktreePath`, and `changedPaths`. A filename change lists both paths.
An operation with no changes returns an empty `changedPaths` and creates no commit.

The guard runs configured `pre-commit`, `prepare-commit-msg`, and `commit-msg` hooks before
recording the commit, honors `commit.gpgSign`, and calls `post-commit` after updating the ref.
Hooks may reject the commit. Changes to staged bytes or paths, or removal of the tool trailer,
cause the guard to stop. If Git fails after an IDE write or the write's results are ambiguous, the
response contains `hardStop`, `gitError`, and `worktreePath`. Preserve the files and index for
inspection and end the run. A later authorized operation goes through the same preflight after
manual recovery.
One IDE Undo still reverses the native edits in the worktree. The Git commit remains in history.

### Delete Unused

Version `1.0.6-codex.3` replaces `java_safe_delete` with `java_delete_unused`. Pass the exact
declaration name range from `java_locate_symbol` and the checkout path. The plugin checks the
active Java unused declaration inspection, suppressions and references before writing.

For an unannotated private method or private nested class, IntelliJ must offer Safe Delete and
report zero usages. For a standalone local, the plugin accepts one native quick-fix preview
that removes a trivial binding or retains a direct call without changing its evaluation.
Resources, implicit unboxing, uncertain generic conversions, annotated members and published
APIs are outside the supported set. A refusal leaves optional cleanup for review.

### Gradle formatting

After a changed native operation commits, the guard runs `./gradlew format` once from the checkout
root when the project has a tracked wrapper. The task receives no file arguments. Gradle inherits the IDE
process's environment, including `JAVA_HOME` and `PATH`. The build controls which files to
format. A checkout without a tracked wrapper keeps its native commit. The same applies when Gradle
reports that `format` is missing and the checkout remains clean at that commit.

Start from a formatted baseline. The guard accepts content changes to surviving files
from the native commit and stops on other paths, staged changes, or structural changes.

`gitCommitSha` and `changedPaths` always describe the native commit. A successful formatter
returns `formatTask` and `formattedPaths`. If it changes files, `formatCommitSha` identifies a
second commit directly on top of the native commit, with the trailer
`Refactoring-Tool: gradle_format`. An empty `formattedPaths` leaves the native commit at HEAD.
A native refusal or no-op skips formatting.

Git hooks apply to both commits. A pre-commit hook that requires fully formatted sources can
reject the native commit before Gradle runs. If formatting fails after the native commit, the
tool returns `FORMAT_FAILED`, `hardStop`, and the native receipt. Inspect the reported checkout
and preserve any partial formatter output or staging for recovery.

### Plan-first usage

Codex drives multi-method decompositions conversationally:

> "This `calculateTotal` method is doing too much. Split it into a discount calculation, a shipping
> calculation, and the total."

The agent reads the complete method, proposes the child methods, their responsibilities, and the
extraction order, then obtains the user's authorization or follows an already-authorized plan. For each
authorized child method it calls `java_extract_method` once, re-reads the modified file afterwards
(because line and column positions change after every extraction), and after the final extraction
runs IDE diagnostics and a build.

### Error codes

Failures return `{"ok": false, "code": "...", "message": "..."}` with one of these stable codes:

| Code | Meaning |
|---|---|
| `FILE_NOT_FOUND` | The project-relative path does not resolve to a file. |
| `OUTSIDE_PROJECT` | The path is absolute or resolves outside the project root. |
| `NOT_JAVA_FILE` | The target file is not a Java file. |
| `READ_ONLY` | The target file is read-only. |
| `INVALID_RANGE` | Positions are out of bounds, or the range is empty or reversed. |
| `INVALID_METHOD_NAME` | The requested method name is not a valid Java identifier. |
| `NO_EXTRACTABLE_ELEMENTS` | The range does not resolve to an expression or statement block. |
| `PREPARE_FAILED` | The native processor refused the selection. |
| `REFACTORING_FAILED` | An unexpected failure occurred during execution. |
| `FORMAT_FAILED` | The native commit succeeded and the Gradle formatting step failed. |

## Development

```bash
./gradlew test          # run tests only
./gradlew buildPlugin   # produce a distributable .zip in build/distributions/
./gradlew runIde        # launch a sandbox IntelliJ with the plugin loaded
```

The Gradle wrapper is committed. The toolchain is JDK 25 (set `javaVersion` in
`gradle.properties`). `build.gradle.kts` targets Java 21 bytecode.

## Manual end-to-end acceptance

The acceptance scenario uses the fixture `src/test/testData/mcp/ComplexMethod.java` as a stable
Java method to analyze. Record pass/fail for each step:

- [ ] Launch a sandbox IDEA 2026.3.0.1 with the plugin.
- [ ] Confirm `java_extract_method` appears in MCP Server **Exposed Tools**.
- [ ] Connect Codex to that sandbox MCP Server and confirm `/mcp` discovers the tool.
- [ ] Ask Codex in natural language to analyze a complex Java method and split it into child methods.
- [ ] Confirm Codex presents a decomposition plan and waits.
- [ ] Approve one extraction and confirm the recorded write tool is `java_extract_method`, with no
      patch, text replacement, or generated whole-file rewrite.
- [ ] Confirm IntelliJ creates the helper method and updates the original method correctly.
- [ ] Run IDE diagnostics and the project build successfully.
- [ ] Confirm one IDEA Undo reverses the extraction.

## Known limitations

- **Java only.** The tool rejects non-Java files; Kotlin and other languages are out of scope for
  this release.
- **One extraction per call.** A multi-method decomposition requires one `java_extract_method` call
  per child method, with a file re-read in between.
- **No preview UI.** The tool runs headless; there is no interactive refactoring dialog or preview
  during an MCP call.
- **No text fallback.** If the native refactoring refuses a selection, the tool reports the failure
  and never edits source text directly.
