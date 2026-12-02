package com.example.airefactoring.mcp

import junit.framework.TestCase
import java.nio.file.Files
import java.nio.file.Path

class RefactoringGitCheckoutTest : TestCase() {
    private lateinit var root: Path
    private lateinit var checkout: RefactoringGitCheckout
    private lateinit var baseline: RefactoringGitCheckout.Head

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("refactoring-git-test").toRealPath()
        git("init", "--quiet", "-b", "main")
        git("config", "user.name", "Refactoring Test")
        git("config", "user.email", "refactoring@example.org")
        git("config", "commit.gpgSign", "false")
        Files.writeString(root.resolve("Old.java"), "class Old {}\n")
        Files.writeString(root.resolve("Other.java"), "class Other {}\n")
        Files.writeString(root.resolve(".gitattributes"), "*.java text eol=lf\n")
        git("add", ".")
        git("commit", "--quiet", "-m", "Fixture")
        checkout = RefactoringGitCheckout(root)
        baseline = checkout.head()
    }

    override fun tearDown() {
        try {
            root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testCommitsExactOldAndNewPathsAndRunsConfiguredHooks() {
        hook("prepare-commit-msg", "printf '\\nReviewed fixture.\\n' > .git/hook-observed")
        hook("post-commit", "git rev-parse HEAD > .git/post-commit-head")
        Files.delete(root.resolve("Old.java"))
        Files.writeString(root.resolve("New.java"), "class New {}\r\n")

        val sha = checkout.commit(baseline, setOf("Old.java", "New.java"), "java_rename") {}

        assertEquals(sha, checkout.head().sha)
        assertEquals(sha, Files.readString(root.resolve(".git/post-commit-head")).trim())
        assertTrue(Files.exists(root.resolve(".git/hook-observed")))
        assertEquals(baseline.sha, git("rev-parse", "HEAD^").trim())
        assertEquals(listOf("A\tNew.java", "D\tOld.java"), git("diff", "--name-status", "--no-renames", "HEAD^", "HEAD").trim().lines())
        assertEquals("class New {}\n", git("show", "HEAD:New.java"))
        assertTrue(git("show", "-s", "--format=%B", sha).contains("Refactoring-Tool: java_rename"))
        assertEquals(emptyList<RefactoringGitCheckout.Change>(), checkout.changes())
    }

    fun testVerifiedIntellijFileStagingIsAccepted() {
        Files.delete(root.resolve("Old.java"))
        Files.writeString(root.resolve("New.java"), "class New {}\n")
        git("add", "--all", "Old.java", "New.java")

        val paths = mapOf("Old.java" to 'D', "New.java" to 'A')
        val sha = checkout.commit(baseline, paths.keys, "java_rename", paths) {}

        assertEquals(sha, checkout.head().sha)
        assertEquals(emptyList<RefactoringGitCheckout.Change>(), checkout.changes())
    }

    fun testDivergentNativePathStagingIsPreservedForInspection() {
        Files.delete(root.resolve("Old.java"))
        Files.writeString(root.resolve("New.java"), "class DifferentFromNativeResult {}\n")
        git("add", "--all", "Old.java", "New.java")
        Files.writeString(root.resolve("New.java"), "class New {}\n")

        val paths = mapOf("Old.java" to 'D', "New.java" to 'A')
        val error = runCatching { checkout.commit(baseline, paths.keys, "java_rename", paths) {} }.exceptionOrNull()

        assertTrue(error.toString(), error?.message.orEmpty().contains("index changed"))
        assertEquals(baseline, checkout.head())
        assertEquals("class DifferentFromNativeResult {}\n", git("show", ":New.java"))
        assertEquals("class New {}\n", Files.readString(root.resolve("New.java")))
    }

    fun testRejectingConfiguredHookPreservesStagedEditAndHead() {
        hook("pre-commit", "echo 'fixture rejects the commit' >&2\nexit 1")
        Files.writeString(root.resolve("Old.java"), "class Old { int value; }\n")

        val error = runCatching { checkout.commit(baseline, setOf("Old.java"), "java_rename") {} }.exceptionOrNull()

        assertTrue(error.toString(), error?.message.orEmpty().contains("fixture rejects the commit"))
        assertEquals(baseline, checkout.head())
        assertEquals(listOf(RefactoringGitCheckout.Change('M', ' ', "Old.java")), checkout.changes())
        assertEquals("class Old { int value; }\n", Files.readString(root.resolve("Old.java")))
    }

    fun testHookCannotStageAnUnrelatedFileIntoCommit() {
        hook("pre-commit", "printf 'class Other { int unrelated; }\\n' > Other.java\ngit add Other.java")
        Files.writeString(root.resolve("Old.java"), "class Old { int target; }\n")

        val error = runCatching { checkout.commit(baseline, setOf("Old.java"), "java_rename") {} }.exceptionOrNull()

        assertTrue(error.toString(), error?.message.orEmpty().contains("index changed"))
        assertEquals(baseline, checkout.head())
        assertEquals(listOf("Old.java", "Other.java"), checkout.changes().map { it.path })
    }

    private fun hook(name: String, contents: String) {
        val hooks = root.resolve(".git/configured-hooks")
        Files.createDirectories(hooks)
        git("config", "core.hooksPath", hooks.toString())
        val script = hooks.resolve(name)
        Files.writeString(script, "#!/bin/sh\n$contents\n")
        check(script.toFile().setExecutable(true))
    }

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", root.toString(), *args)).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Git ${args.joinToString(" ")} failed: $output" }
        return output
    }
}
