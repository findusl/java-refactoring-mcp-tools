# Working on Java Refactoring MCP Tools

Follow [AGENTS.md](AGENTS.md) for development rules, serial Gradle runs and MCP acceptance.
See [TOOLS.md](TOOLS.md) for the client contract and [RELEASING.md](RELEASING.md) for GitHub releases.

## Code map

Under `src/main/kotlin/com/example/airefactoring/`:

- `mcp/JavaRefactorToolset.kt` exposes the Java tools. The bundled MCP Server routes the project
  through the coroutine context. Every write also requires a verified `checkoutPath`.
- `mcp/JavaRefactoringGitGuard.kt`, `RefactoringGitCheckout.kt` and `GradleRefactoringFormatter.kt`
  handle checkout validation, native commits and optional separate formatting commits.
- `mcp/McpRefactoringResult.kt` defines receipts, errors and recovery information.
- `refactoring/` contains operation-specific resolvers and native processors. Resolve targets
  against current PSI and reject ambiguous selections. Preserve one-command Undo for native edits.
- `validator/` checks Java names. Plugin dependencies and MCP registration live in
  `src/main/resources/META-INF/plugin.xml`.

Keep the read-only locator usable in dirty worktrees. Do not bypass the Git guard for mutations
or replace a refused native refactoring with source rewriting.
