# Java Refactoring MCP Tools (Git)

[![GitHub release](https://img.shields.io/github/v/release/findusl/java-refactoring-mcp-tools?label=Download)](https://github.com/findusl/java-refactoring-mcp-tools/releases/latest)
[![IntelliJ IDEA 2026.3](https://img.shields.io/badge/IntelliJ_IDEA-2026.3-635BFF)](https://www.jetbrains.com/idea/)
[![MIT license](https://img.shields.io/badge/license-MIT-16795A)](LICENSE)

Let your MCP client run native IntelliJ Java refactorings. **Review each operation in its own Git
commit**, with any Gradle formatting in a separate commit. The plugin runs inside the IDE's built-in
MCP Server and makes no model calls.

[Download the plugin](https://github.com/findusl/java-refactoring-mcp-tools/releases/latest) ·
[Codex skill](#codex-skill) · [Tool reference](TOOLS.md) · [Changelog](CHANGELOG.md) · [Release process](RELEASING.md)

## What a refactoring looks like

Ask your agent to rename `Invoice` to `CustomerInvoice`. It locates the declaration and calls
`java_rename`. IntelliJ updates the class, filename and references. A typical review looks like this:

| Commit trailer | What to review |
| --- | --- |
| `Refactoring-Tool: java_rename` | The declaration, file move and affected callers |
| `Refactoring-Tool: gradle_format` | Formatting on those files, only if the task changed them |

Each result includes the changed paths and commit IDs when applicable. The plugin never pushes.
A no-op creates no commit. Run tests before merging, especially around Spring wiring, reflection
and other uses that Java analysis can miss.

## Installation

You need **IntelliJ IDEA 2026.3** (263.*) with the Java and MCP Server plugins enabled.
For writes, the IDE must be able to run Git with a configured commit identity.

> **Upgrading from the original or an experimental build?** Uninstall it first and restart if
> prompted. This fork has its own ID, `io.github.findusl.java.refactoring.mcp`, and registers
> overlapping MCP tool names.

1. Get the **plugin ZIP** from [Releases](https://github.com/findusl/java-refactoring-mcp-tools/releases/latest).
   Keep it zipped. GitHub's source archives are for building from source.
2. In **Settings → Plugins → ⚙ → Install Plugin from Disk**, select the ZIP and restart if prompted.
   Look for **Java Refactoring MCP Tools (Git)** by **findusl**.
3. Open a trusted Git worktree at its root. Let the project import and indexing finish.
4. Under **Settings → Tools → MCP Server**, enable the server, select the tools you want to expose
   and [connect your client](https://www.jetbrains.com/help/idea/mcp-server.html).

For a read-only first call, try this prompt with a class in your project:

> Use `java_locate_symbol` to find the declaration of `Invoice` in
> `src/main/java/example/Invoice.java`. Show me its file and range without changing anything.

### Updates and integrity

To receive updates in IntelliJ, optionally add this [custom plugin repository](https://plugins.jetbrains.com/docs/intellij/custom-plugin-repository.html)
under **Settings → Plugins → ⚙ → Manage Plugin Repositories**:

```text
https://github.com/findusl/java-refactoring-mcp-tools/releases/latest/download/updatePlugins.xml
```

GitHub builds are unsigned. To check a manual download, save the ZIP and `SHA256SUMS` in the same
directory and run `shasum -a 256 -c SHA256SUMS` (Linux also supports `sha256sum -c SHA256SUMS`).
The checksum checks the download against the release. It does not authenticate the publisher.

## Before enabling writes

- **Use a dedicated clean worktree.** Save editor buffers and resolve staged, unstaged and untracked
  files. Pass the open project root as `projectPath` and the same absolute root as `checkoutPath`.
  Keep other writers out of the checkout during a call.
- **Trust the build and hooks.** A write runs without an interactive preview. Git hooks can run,
  and a tracked root wrapper runs `./gradlew format` without file arguments after a native commit.
  Start from a formatted baseline. The guard stops on unrelated paths or unexpected changes.
- **Review failures before retrying.** If `hardStop` is set, inspect the files, index and recent
  commits. A formatter failure can leave a successful native commit. IDEA Undo affects the editor
  and worktree only. Use Git to revert committed changes.

## Codex skill

The [refactor-java skill](skills/refactor-java/SKILL.md) is the workflow I use for one refactoring
round. Codex picks one improvement, runs the baseline and final tests, then asks two independent
reviewers to check readability and runtime behavior. Use it as a starting point for your own repository.

1. Connect Codex to IntelliJ as described under [Installation](#installation). The skill uses
   the MCP router and assumes the server is named `idea`. If you renamed it, update
   `mcp__idea__execute_tool` in your copy of the [tool reference](skills/refactor-java/references/intellij-tools.md).
2. Copy the entire [skills/refactor-java](skills/refactor-java) directory from this repository
   into `.agents/skills/refactor-java/` at the root of your Java repository. Keep the references
   and Python 3 range helper alongside `SKILL.md`.
3. Ask Codex to adapt the copy before running it. For example:

   > Read our build files and CI configuration. Adapt `.agents/skills/refactor-java/SKILL.md`
   > to use our JDK, compile and test commands, lint checks and module boundaries. Identify
   > where to get PMD and CPD findings or how to run them. Only edit the skill for now.

4. Review and commit the adapted skill so the worktree is clean. In Codex, try
   `$refactor-java Improve one operation in the invoicing module and run the project's checks.`

## Available tools

| Task | MCP tools |
| --- | --- |
| Locate and rename | `java_locate_symbol` (read-only), `java_rename` |
| Extract and inline | `java_extract_method`, `java_inline_method`, `java_inline_variable` |
| Introduce a name | `java_introduce_variable`, `java_introduce_constant`, `java_introduce_field` |
| Change a signature | `java_change_signature_add_parameter`, `java_introduce_parameter_object` |
| Move responsibilities | `java_move_class`, `java_move_instance_method`, `java_extract_delegate`, `java_replace_method_with_method_object` |
| Change members | `java_make_static`, `java_convert_to_instance_method`, `java_encapsulate_fields`, `java_delete_unused` |
| Evolve types | `java_extract_interface`, `java_extract_superclass`, `java_pull_members_up`, `java_push_members_down`, `java_use_interface_where_possible`, `java_replace_inheritance_with_delegation` |

See the [tool reference](TOOLS.md) for ranges, responses, Git checks and Delete Unused restrictions.

## Build from source

Use JDK 21 to launch Gradle and a JDK 25 toolchain to compile. The plugin targets Java 21 bytecode.

```sh
./gradlew test buildPlugin verifyPluginStructure
```

Find the ZIP in `build/distributions/`. Run `./gradlew runIde` for a sandbox IDE.
See [RELEASING.md](RELEASING.md) for packaging and publishing checks.

## Credits and license

An independent fork of [lihuu's Java Refactoring MCP Tools](https://github.com/lihuu/java-refactoring-mcp-tools),
distributed under the [MIT license](LICENSE). Bundled Kotlin serialization libraries use the
[Apache License 2.0](licenses/kotlinx-serialization.txt).
