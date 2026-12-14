# Java MCP tool reference

[Installation and first call](README.md#installation) · [Tool definitions and parameters](src/main/kotlin/com/example/airefactoring/mcp/JavaRefactorToolset.kt)

Use the live MCP schemas for required arguments. After every write, read the affected files again
before choosing the next range. For a declaration, use `java_locate_symbol` with `pathInProject`,
`symbolName` and optionally `kindFilter` (`class`, `method`, `field`, `parameter` or `local`).
For an extraction, select an expression or complete statements instead.

## Move Class

Use `java_locate_symbol` with `kindFilter=class`, then pass the exact name range as
`classStartLine`, `classStartColumn`, `classEndLine` and `classEndColumn` to `java_move_class`.
Include `pathInProject`, `targetPackage`, `projectPath` and `checkoutPath` in each call.

| Declaration | Destination | Additional arguments |
|---|---|---|
| Top-level class | Another package in the same source root | None |
| Static nested class, record or enum | A new file in the current package | Optional `newClassName` |
| Non-static inner class | A new file in the current package | Required `outerParameterName`, optional `newClassName` |

For example, to move `shop.Order.Price` into `shop/Price.java`, select `Price` and pass
`targetPackage=shop`. For a non-static class, `outerParameterName=order` lets IntelliJ rewrite
`order.new Price(10)` as `new Price(order, 10)`. The result includes `sourceClass`, `createdClass`
and, when applicable, `classParameterName`. Check the visibility of the new type, its constructors
and external references to the original binary name.

Move Inner to Upper Level supports direct members of a top-level type. The tool reports access
conflicts before writing. For non-static classes, it also declines generic enclosing types,
`this(...)` constructor chains, instance initializer blocks, nonconstant instance field initializers,
constructor references and qualified constructions where it cannot establish a non-null receiver.
IntelliJ stores the enclosing instance even when the moved class never reads it. Removing an unused
constructor argument can discard evaluation of the original receiver. Recompile and test the result,
including initialization order.

## Replace Method with Method Object

For `java_replace_method_with_method_object`, select the original method's name with the
`methodStartLine`, `methodStartColumn`, `methodEndLine` and `methodEndColumn` range. Supply
`methodObjectClassName` for the new inner class and `methodObjectMethodName` for its entry method.
For example, `RowParser` and `parseRow` can turn the original method into a call to
`new RowParser(row).parseRow()`.

Private helpers stay in their original class even if only the extracted code calls them.
The result includes `movedHelpers: []`, the verified method name and the generated class.
IntelliJ initially generates `invoke()`. Native Rename applies a different requested name in the
same commit and Undo. Choose a name that avoids unqualified calls inside the body. The tool
refuses possible shadowing by either entry name, duplicate class names and clashes with
zero-argument methods on `Object` before writing.

## Extract Method input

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

### Extracting conditions with nullable inputs

If a caller uses `x` after an early return, keep the null check in that caller. For example, in
`if (x == null || x.status() != ACTIVE) return;`, select just `x.status() != ACTIVE`.
The tool refuses recognized full conditions with `UNSUPPORTED_EXPRESSION` before writing.
For two operands, the refusal includes `suggestedRange` with the second operand's `startLine`,
`startColumn`, `endLine` and `endColumn`. Check that the helper name still describes this smaller
expression, then retry with those coordinates if the file is unchanged. Longer chains require a
new selection. The tool never silently changes the requested range.

For a direct two-operand `||` or `&&` guard on a local or parameter, the plugin can apply IntelliJ's
Remove Annotation quick-fix to a copied JSpecify or JetBrains `@Nullable` on the new private
helper parameter. The original declaration stays annotated. The fix is reported in `summary`
and belongs to the same commit and Undo. Always compile with the project's own nullness checker.
Fields, indirect checks and complex flow are outside this safeguard.

## Example response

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

## Project routing

The MCP host uses `projectPath` to select the open IntelliJ project. All Java write tools also
require `checkoutPath`, an absolute path that must resolve to both the selected project root and
its Git worktree root. `java_locate_symbol` can inspect a dirty worktree and does not consult Git.

## Native Rename and Git commits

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

## Delete Unused

Version `1.1.0` replaces `java_safe_delete` with `java_delete_unused`. Pass the exact
declaration name range from `java_locate_symbol` and the checkout path. The plugin checks the
active Java unused declaration inspection, suppressions and references before writing.

For an unannotated private method or private nested class, IntelliJ must offer Safe Delete and
report zero usages. For a standalone local, the plugin accepts one native quick-fix preview
that removes a trivial binding or retains a direct call without changing its evaluation.
Resources, implicit unboxing, uncertain generic conversions, annotated members and published
APIs are outside the supported set. Investigate a refused lint finding before deleting or suppressing it.

## Gradle formatting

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

## Common errors

Failures return `{"ok": false, "code": "...", "message": "..."}` with a stable code.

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
| `CHECKOUT_MISMATCH` | Check the open project and requested worktree root. |
| `GIT_WORKTREE_DIRTY` | Resolve outstanding changes before starting. |
| `GIT_COMMIT_FAILED` | Inspect the returned Git error, files and index before any further write. |

Stop on `hardStop` and inspect the checkout. A failed call can include an already-created commit.
See [the result model](src/main/kotlin/com/example/airefactoring/mcp/McpRefactoringResult.kt) for all codes.
