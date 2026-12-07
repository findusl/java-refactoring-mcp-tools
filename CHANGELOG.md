# Changelog

Changes to the [findusl fork](https://github.com/findusl/java-refactoring-mcp-tools) since
[upstream 1.0.5](https://github.com/lihuu/java-refactoring-mcp-tools/tree/33ab53bcde58dd21963a715a425aceb8895a37a1).
Each release has a matching Git tag and an installable ZIP.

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
