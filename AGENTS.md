# Java Refactoring MCP Tools

## Purpose

This plugin contributes native IntelliJ refactoring operations to the bundled MCP Server. It does
not call an LLM and must never implement refactorings through direct source-text replacement.

## Java Extract Method workflow

When a user asks to extract Java code into a method or split a complex Java method:

1. Read and analyze the complete target method and only the additional context needed.
2. Present the proposed child methods, responsibilities, and extraction order.
3. Obtain explicit user approval or follow an already-authorized plan covering the edits before changing source code.
4. Use `java_extract_method` once per approved child method.
5. Never use patches, text replacement, generated whole-file rewrites, or direct PSI mutation as a
   substitute for Extract Method.
6. Re-read the modified file after every extraction before calculating the next range.
7. Run IntelliJ diagnostics and the project build after the final extraction.
8. If the native tool rejects a selection, report the failure; do not fall back to text edits.

## Development

- This fork targets IntelliJ IDEA 2026.3.0.1 (build 263.7307.353) for the native headless Rename API.
- Use JDK 21 to launch Gradle. The build uses a JDK 25 toolchain and emits Java 21 bytecode.
- Tests: `./gradlew test`.
- Distribution: `./gradlew buildPlugin`.
- Preserve one-command Undo for every write tool.
- **Gradle/IDE process discipline:** Reuse the compatible Gradle daemon for ordinary `test` and
  `buildPlugin` invocations; do not pass `--no-daemon` unless isolation is explicitly required.
  Run Gradle test/build commands strictly one at a time and wait for the same command to exit
  before starting another—never launch a replacement merely because an agent-side wait window
  elapsed. `runE2eIde`, `runDemoIde`, and `runIde` each start a full IDEA JVM: run at most one of
  them at a time, wait for it to exit before another Gradle/IDE run, and confirm no leftover JVMs
  after acceptance. Do not stop existing daemons or kill JVMs without the user's authorization.

## Real MCP end-to-end acceptance

When a change affects an MCP tool schema/registration, a native refactoring resolver/executor, or
the user requests real acceptance, read and follow
`.agents/skills/java-refactor-e2e/SKILL.md`. It defines the disposable Java fixture, dedicated IDEA
sandbox, real MCP discovery/call checks, diagnostics/build, logs, and one-Undo verification.

## Releases

Use `main` for this fork. Follow [RELEASING.md](RELEASING.md) for numeric patch and minor releases,
acceptance checks and GitHub publishing. Preserve upstream attribution and this fork's distinct
plugin ID. Never publish this distribution to the upstream Marketplace listing.
