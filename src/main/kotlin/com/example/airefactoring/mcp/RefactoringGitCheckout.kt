package com.example.airefactoring.mcp

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

internal class RefactoringGitCheckout(val root: Path) {
    data class Head(val sha: String, val ref: String)
    data class Change(val index: Char, val worktree: Char, val path: String)
    class PostCommitFailure(val sha: String, cause: Exception) :
        IOException("Git commit $sha was created. ${cause.message}", cause)

    fun gitDirectory(): Path = Path.of(git("rev-parse", "--absolute-git-dir").line()).toRealPath()

    fun verifyRoot() {
        val actual = Path.of(git("rev-parse", "--show-toplevel").line()).toRealPath()
        check(actual == root) { "Expected Git worktree root '$root', but Git resolved '$actual'." }
    }

    fun openLock(): FileChannel = FileChannel.open(
        gitDirectory().resolve("java-refactoring-mcp.lock"),
        StandardOpenOption.CREATE, StandardOpenOption.WRITE,
    )

    fun requireNormalState() {
        val directory = gitDirectory()
        val blockers = listOf("index.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply", "sequencer")
        val active = blockers.firstOrNull { Files.exists(directory.resolve(it)) }
        check(active == null) { "Git operation is in progress ($active)." }
    }

    fun head(): Head {
        val ref = git("symbolic-ref", "--quiet", "HEAD", permitted = setOf(0, 1)).line().ifEmpty { "HEAD" }
        val sha = git("rev-parse", "--verify", "HEAD^{commit}").line()
        return Head(sha, ref)
    }

    fun trackedPaths(): Set<String> = git("ls-files", "--cached", "-v", "-z").entries().mapTo(mutableSetOf()) { entry ->
        check(entry.startsWith("H ")) { "The index contains a hidden or unmerged path: ${entry.drop(2)}." }
        entry.drop(2)
    }

    fun requireCleanHead(expected: Head) {
        requireNormalState()
        check(head() == expected && changes().isEmpty()) { "Git changed after the native commit ${expected.sha}." }
    }

    fun requireContentEditsOnly(head: Head) {
        // --summary reports mode changes, file creations and deletions, but no ordinary text changes.
        val structural = git("diff", "--summary", "--no-renames", head.sha, "--")
        check(structural.isBlank()) { "Formatting changed file structure or permissions: ${structural.trim()}." }
    }

    fun changes(): List<Change> = git(
        "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none", "--no-renames",
    ).entries().map { entry ->
        check(entry.length >= 4 && entry[2] == ' ') { "Unexpected Git status entry: $entry" }
        Change(entry[0], entry[1], entry.substring(3))
    }

    fun commit(
        expectedHead: Head,
        paths: Set<String>,
        operation: String,
        expectedStaging: Map<String, Char> = emptyMap(),
        verifyDisk: () -> Unit,
    ): String {
        requireNormalState()
        check(head() == expectedHead) { "HEAD changed while $operation was running." }
        val changes = changes()
        check(changes.mapTo(mutableSetOf()) { it.path } == paths) { "The worktree changed before staging." }
        // The IntelliJ Git VFS listener can stage a native file move or rename immediately.
        // Accept it only when the old/new paths and index blobs agree with the recorded native writes.
        val alreadyStaged = changes.filterNot { it.index == ' ' || it.index == '?' && it.worktree == '?' }
        check(alreadyStaged.all { it.worktree == ' ' && expectedStaging[it.path] == it.index }) {
            "The index changed outside the verified native file changes."
        }
        val staged = alreadyStaged.mapTo(mutableSetOf()) { it.path }
        if (staged.isNotEmpty()) verifyBlobs(git("write-tree").line(), staged)
        verifyDisk()
        val (removed, present) = (paths - staged).partition { Files.notExists(root.resolve(it)) }
        if (present.isNotEmpty()) {
            git("--literal-pathspecs", "add", "--all", "--pathspec-from-file=-", "--pathspec-file-nul", input = present.nulSeparated())
        }
        if (removed.isNotEmpty()) {
            // Removing an already-removed index entry is harmless if the IDE VCS listener arrived first.
            git("update-index", "--force-remove", "-z", "--stdin", input = removed.nulSeparated())
        }

        // Snapshot the staged tree, verify that exact immutable tree, then update the original ref
        // conditionally. Staging from another process can never be added to the verified commit.
        val tree = git("write-tree").line()
        val stagedPaths = git(
            "diff-tree", "--no-commit-id", "--name-only", "--no-renames", "-r", "-z", expectedHead.sha, tree,
        ).entries().toSet()
        check(stagedPaths == paths) { "Staged paths diverged from the refactoring: ${stagedPaths.sorted()}." }
        verifyStaging(tree, paths)
        verifyDisk()

        val summary = "Apply $operation"
        val trailer = "Refactoring-Tool: $operation"
        val message = Files.createTempFile("java-refactoring-commit-", ".message")
        val sha = try {
            Files.writeString(message, "$summary\n\n$trailer\n")
            // Run the same policy hooks as git commit with an explicit message, then verify the
            // exact tree again before creating a commit object. Hooks can reject, but cannot add
            // unrelated changes to the immutable tree or replace the required attribution.
            git("hook", "run", "--ignore-missing", "pre-commit")
            git("hook", "run", "--ignore-missing", "prepare-commit-msg", "--", message.toString(), "message")
            git("hook", "run", "--ignore-missing", "commit-msg", "--", message.toString())
            verifyStaging(tree, paths)
            verifyBlobs(tree, paths)
            verifyDisk()
            check(head() == expectedHead) { "HEAD changed before committing $operation." }
            val sign = git("config", "--default", "false", "--type=bool", "--get", "commit.gpgSign").line() == "true"
            val signing = if (sign) arrayOf("-S") else emptyArray()
            val commit = git("commit-tree", tree, "-p", expectedHead.sha, *signing, "-F", message.toString()).line()
            val trailers = git("interpret-trailers", "--parse", input = git("show", "-s", "--format=%B", commit))
                .lineSequence().filter { it.substringBefore(':').equals("Refactoring-Tool", ignoreCase = true) }.toList()
            check(trailers == listOf(trailer)) { "The Git commit message lost its exact '$trailer' trailer." }
            commit
        } finally {
            Files.deleteIfExists(message)
        }
        verifyStaging(tree, paths)
        verifyDisk()
        check(head() == expectedHead) { "HEAD changed before recording $operation." }
        git("update-ref", "--no-deref", "-m", summary, expectedHead.ref, sha, expectedHead.sha)
        try {
            // A notification hook cannot veto the recorded commit. Verify the state it left behind.
            try {
                git("hook", "run", "--ignore-missing", "post-commit")
            } catch (_: IOException) {
                // The checkout and index are verified below even when the hook exits nonzero.
            }
            check(head() == expectedHead.copy(sha = sha) && changes().isEmpty()) {
                "The checkout or index changed after recording the commit."
            }
        } catch (e: Exception) {
            throw PostCommitFailure(sha, e)
        }
        return sha
    }

    private fun verifyStaging(tree: String, paths: Set<String>) {
        check(git("write-tree").line() == tree && changes().all { it.worktree == ' ' && it.path in paths }) {
            "The worktree or index changed during staging or a Git hook."
        }
    }

    private fun verifyBlobs(tree: String, paths: Set<String>) {
        for (path in paths) {
            val entry = git("--literal-pathspecs", "ls-tree", "-z", tree, "--", path).entries().singleOrNull()
            val diskFile = root.resolve(path)
            if (Files.notExists(diskFile)) {
                check(entry == null) { "The Git tree still contains the deleted path: $path." }
                continue
            }
            check(entry != null && entry.substringAfter('\t') == path) { "The Git tree is missing the exact file: $path." }
            val metadata = entry.substringBefore('\t').split(' ')
            check(metadata.getOrNull(1) == "blob") {
                "The Git tree is missing the exact file: $path."
            }
            val blob = git("hash-object", "--path=$path", "--", diskFile.toString()).line()
            check(metadata.getOrNull(2) == blob) { "The staged blob differs from the verified file: $path." }
        }
    }

    private fun git(vararg args: String, input: String = "", permitted: Set<Int> = setOf(0)): String {
        val output = Files.createTempFile("java-refactoring-git-", ".out")
        val errors = Files.createTempFile("java-refactoring-git-", ".err")
        try {
            val builder = ProcessBuilder(
                listOf("git", "-c", "core.fsmonitor=false", "-C", root.toString(), *args),
            ).redirectOutput(output.toFile()).redirectError(errors.toFile())
            builder.environment().apply {
                // The selected checkout must be the source of the worktree, index, and refs.
                keys.removeIf { it.startsWith("GIT_") && !it.startsWith("GIT_AUTHOR_") && !it.startsWith("GIT_COMMITTER_") }
                put("GIT_OPTIONAL_LOCKS", "0")
                put("GIT_EDITOR", ":")
                put("GIT_TERMINAL_PROMPT", "0")
            }
            val process = builder.start()
            try {
                process.outputStream.use { it.write(input.toByteArray(Charsets.UTF_8)) }
                check(process.waitFor(45, TimeUnit.SECONDS)) { "Git timed out: ${args.first()}." }
                val error = Files.readString(errors).trim()
                if (process.exitValue() !in permitted) {
                    throw IOException("Git ${args.first()} failed (exit ${process.exitValue()}): $error")
                }
                return Files.readString(output)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            Files.deleteIfExists(output)
            Files.deleteIfExists(errors)
        }
    }

    private fun List<String>.nulSeparated(): String = joinToString(separator = "\u0000", postfix = "\u0000")
    private fun String.entries(): List<String> = split('\u0000').filter { it.isNotEmpty() }
    private fun String.line(): String = removeSuffix("\n").removeSuffix("\r")
}
