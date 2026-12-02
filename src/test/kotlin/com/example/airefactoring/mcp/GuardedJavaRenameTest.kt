package com.example.airefactoring.mcp

import com.example.airefactoring.refactoring.NativeRefactoringDocumentPersistence
import com.example.airefactoring.refactoring.SourceRange
import com.example.airefactoring.refactoring.locator.LocateSymbolOperation
import com.example.airefactoring.refactoring.rename.JavaRenameOperation
import com.example.airefactoring.refactoring.runExecutorOffEdt
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

class GuardedJavaRenameTest : LightJavaCodeInsightFixtureTestCase() {
    private lateinit var root: Path
    private lateinit var baseline: String

    private val checkoutDescriptor = object : LightProjectDescriptor() {
        override fun getSdk() = JAVA_21.sdk
        override fun getModuleTypeId() = JAVA_21.moduleTypeId
        override fun createDirForSources(module: Module) = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(
            Files.createDirectories(Path.of(module.project.basePath!!)),
        )!!
    }

    override fun getProjectDescriptor(): LightProjectDescriptor = checkoutDescriptor

    override fun setUp() {
        super.setUp()
        root = Files.createDirectories(Path.of(project.basePath!!)).toRealPath()
        Files.writeString(root.resolve(".gitignore"), ".idea/\n*.iml\n*.ipr\n*.iws\n")
        Files.writeString(root.resolve("GuardWidget.java"), "public class GuardWidget {}\n")
        Files.writeString(root.resolve("GuardCaller.java"), "class GuardCaller { GuardWidget widget = new GuardWidget(); }\n")
        git("init", "--quiet", "-b", "main")
        git("config", "user.name", "Fixture")
        git("config", "user.email", "fixture@example.org")
        git("config", "commit.gpgSign", "false")
        git("add", ".gitignore", "GuardWidget.java", "GuardCaller.java")
        git("commit", "--quiet", "-m", "Fixture")
        baseline = git("rev-parse", "HEAD").trim()
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!.refresh(false, true)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    override fun tearDown() {
        try {
            listOf(".git", ".gitignore", "GuardWidget.java", "GuardCaller.java", "RenamedWidget.java", "FinalWidget.java", "scratch.txt")
                .forEach { root.resolve(it).toFile().deleteRecursively() }
        } finally {
            super.tearDown()
        }
    }

    fun testDryRefusalsAndOneNativeCrossFileCommit() {
        assertEquals(McpRefactoringErrorCode.CHECKOUT_MISMATCH, rename("GuardWidget", root.parent).code)
        assertEquals(McpRefactoringErrorCode.INVALID_NEW_NAME, rename("class").code)
        val conflict = rename("GuardCaller")
        assertFalse(conflict.toJson(), conflict.ok)
        assertEquals("", git("status", "--porcelain"))
        Files.writeString(root.resolve("scratch.txt"), "untracked\n")
        assertEquals(McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, rename("RenamedWidget").code)
        val locator = runExecutorOffEdt { LocateSymbolOperation().execute(project, "GuardWidget.java", "GuardWidget", "class") }
        assertEquals("true", Json.parseToJsonElement(locator).jsonObject.getValue("ok").jsonPrimitive.content)
        assertEquals(baseline, git("rev-parse", "HEAD").trim())
        git("add", "scratch.txt")
        assertEquals(McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, rename("RenamedWidget").code)
        git("restore", "--staged", "scratch.txt")
        Files.delete(root.resolve("scratch.txt"))
        val ignoredPaths = root.resolve(".gitignore")
        val originalIgnoredPaths = Files.readString(ignoredPaths)
        Files.writeString(ignoredPaths, "$originalIgnoredPaths# unstaged\n")
        assertEquals(McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, rename("RenamedWidget").code)
        Files.writeString(ignoredPaths, originalIgnoredPaths)
        val caller = root.resolve("GuardCaller.java")
        val originalCaller = Files.readString(caller)
        val documentFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(caller)!!
        val document = FileDocumentManager.getInstance().getDocument(documentFile)!!
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// unsaved\n") }
        assertEquals(McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, rename("RenamedWidget").code)
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
        assertEquals(originalCaller, Files.readString(caller))
        FileDocumentManager.getInstance().reloadFromDisk(document, project)

        val noop = rename("GuardWidget")
        assertTrue(noop.toJson(), noop.ok)
        assertEquals(emptyList<String>(), noop.changedPaths)
        assertNull(noop.gitCommitSha)
        assertEquals(baseline, git("rev-parse", "HEAD").trim())

        val result = rename("RenamedWidget")

        assertTrue(result.toJson(), result.ok)
        assertEquals(listOf("GuardCaller.java", "GuardWidget.java", "RenamedWidget.java"), result.changedPaths)
        assertEquals(result.gitCommitSha, git("rev-parse", "HEAD").trim())
        assertEquals(baseline, git("rev-parse", "HEAD^").trim())
        assertFalse(Files.exists(root.resolve("GuardWidget.java")))
        assertTrue(Files.readString(root.resolve("RenamedWidget.java")).contains("class RenamedWidget"))
        assertTrue(Files.readString(caller).contains("RenamedWidget widget = new RenamedWidget()"))
        assertTrue(git("log", "-1", "--format=%B").contains("Refactoring-Tool: java_rename"))
        assertEquals("", git("status", "--porcelain"))

        val undoManager = UndoManager.getInstance(project)
        assertTrue(undoManager.isUndoAvailable(null))
        val previousDialog = TestDialogManager.setTestDialog(TestDialog.OK)
        try {
            undoManager.undo(null)
        } finally {
            TestDialogManager.setTestDialog(previousDialog)
        }
        val restored = LocalFileSystem.getInstance().findFileByNioFile(root.resolve("GuardWidget.java"))!!
        NativeRefactoringDocumentPersistence().persist(project, listOf(restored, documentFile))
        assertEquals("public class GuardWidget {}\n", Files.readString(root.resolve("GuardWidget.java")))
        assertFalse(Files.exists(root.resolve("RenamedWidget.java")))
        assertEquals(originalCaller, Files.readString(caller))
        assertEquals(result.gitCommitSha, git("rev-parse", "HEAD").trim())
    }

    fun testRejectingPreCommitHookHardStopsWithNativeFilesPreserved() {
        val hook = root.resolve(".git/hooks/pre-commit")
        Files.writeString(hook, "#!/bin/sh\necho 'fixture hook rejected this commit' >&2\nexit 1\n")
        check(hook.toFile().setExecutable(true))

        val result = rename("RenamedWidget")

        assertEquals(result.toJson(), McpRefactoringErrorCode.GIT_COMMIT_FAILED, result.code)
        assertEquals(true, result.hardStop)
        assertEquals(root.toString(), result.worktreePath)
        assertTrue(result.toJson(), result.gitError.orEmpty().contains("fixture hook rejected this commit"))
        assertEquals(baseline, git("rev-parse", "HEAD").trim())
        assertTrue(Files.exists(root.resolve("RenamedWidget.java")))
        assertTrue(git("diff", "--staged", "--name-only", "--no-renames").contains("RenamedWidget.java"))
        assertEquals(McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, rename("FinalWidget", oldName = "RenamedWidget").code)

        Files.delete(hook)
        git("commit", "--quiet", "-m", "Recover fixture manually")
        val recovered = rename("FinalWidget", oldName = "RenamedWidget")
        assertTrue(recovered.toJson(), recovered.ok)
        assertEquals(recovered.gitCommitSha, git("rev-parse", "HEAD").trim())
    }

    private fun rename(newName: String, checkoutPath: Path = root, oldName: String = "GuardWidget"): McpRefactoringResult = runExecutorOffEdt {
        val source = "$oldName.java"
        val json = JavaRefactoringGitGuard.run(project, checkoutPath.toString(), source, "java_rename") {
            JavaRenameOperation().execute(project, source, SourceRange(1, 14, 1, 14 + oldName.length), newName)
        }
        McpRefactoringResult.fromJson(json)
    }

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", root.toString(), *args)).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Git ${args.joinToString(" ")} failed: $output" }
        return output
    }
}
