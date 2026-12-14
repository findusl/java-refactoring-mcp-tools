# Changelog

Changes to the [findusl fork](https://github.com/findusl/java-refactoring-mcp-tools) since
[upstream 1.0.5](https://github.com/lihuu/java-refactoring-mcp-tools/tree/33ab53bcde58dd21963a715a425aceb8895a37a1).
Each release has a matching Git tag and an installable ZIP.

## 1.2.1 — 2026-12-14

### Fixed unattended Replace Method with Method Object

- `java_replace_method_with_method_object` keeps private helpers in the original class, including helpers used only by the extracted code. IntelliJ no longer asks which helpers to move. The result reports `movedHelpers: []`.
- The tool now applies `methodObjectMethodName` with native Rename and verifies that the original method calls the requested method on the new class. Both steps share one refactoring commit and one Undo.
- Existing calls need no argument changes. Earlier versions could report the requested name while generating `invoke()`. Check earlier extractions before relying on their reported names.

## 1.2.0 — 2026-12-14

### Move nested types to their own files

- Use `java_move_class` with the current package to move a nested class, record or enum to a top-level file. For non-static classes, supply `outerParameterName` to pass the enclosing instance. Use `newClassName` to choose another name.
- Existing top-level package moves keep their arguments. Refresh your MCP tool schemas and update any local copy of the skill reference to see the new options.
- Recognize Gradle 9.7's diagnostic for a missing root `format` task. Actual formatting failures still stop the operation.

## 1.1.1 — 2026-12-07

### Fixed null checks in Extract Method

- Keep a caller's null check visible when extracting a condition would hide a later dereference from static analysis. The tool refuses recognized cases before writing. For a two-part condition, it returns the exact range of the second operand so the client can retry the extraction.
- When an explicit short-circuit check protects the new private helper call, IntelliJ's native quick-fix can remove a redundant JSpecify or JetBrains `@Nullable` copied to the generated parameter. The result reports this adjustment in the same refactoring commit.
- Run the project's nullness checks after extraction. This safeguard covers direct local and parameter guards, and does not attempt to model arbitrary control flow.

## 1.1.0 — 2026-12-07

Use IntelliJ's native Java refactorings from your MCP client and review each operation as a Git commit.
This is the first public release of the Git integration for **IntelliJ IDEA 2026.3** (build 263.*).

### Highlights

- **Review one change at a time.** Each write checks the project and clean worktree, commits the affected paths locally and returns the commit SHA. The read-only locator works with uncommitted changes.
- **Rename across files.** `java_rename` uses IntelliJ's Java processor to update declarations, references and matching filenames.
- **Keep formatting separate.** With a tracked root wrapper, the plugin runs `./gradlew format`. Formatting changes get their own commit. A missing task on a clean checkout is tolerated.
- **Remove unused code conservatively.** `java_delete_unused` checks IntelliJ's active inspection, references and supported side effects for selected locals, private methods and private nested classes.

### Upgrading

Uninstall the original plugin or an earlier experimental build first. This fork has its own plugin ID
and appears as **Java Refactoring MCP Tools (Git)** by **findusl**. Both editions register overlapping tools.

Update clients to supply the absolute `checkoutPath` for every write. Replace `java_safe_delete` with
`java_delete_unused`. General declaration deletion is no longer exposed.

### Before the first write

Use a trusted, clean Git checkout with a commit identity. Git hooks and the project's Gradle build can
run local code. Review the resulting commits and run your tests. Editor Undo leaves Git history intact.
