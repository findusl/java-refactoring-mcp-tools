package com.example.airefactoring.mcp

import com.example.airefactoring.refactoring.ProjectFilePathException
import com.example.airefactoring.refactoring.RefactoringWriteJournal
import com.example.airefactoring.refactoring.projectFilePath
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Owns the preflight, native write, and Git receipt for every mutating tool. */
internal object JavaRefactoringGitGuard {
    private val checkoutLocks = ConcurrentHashMap<Path, Mutex>()

    suspend fun run(
        project: Project,
        checkoutPath: String,
        pathInProject: String,
        operation: String,
        write: suspend () -> String,
    ): String = withContext(Dispatchers.IO) {
        val root = try {
            val explicitPath = Path.of(checkoutPath)
            check(explicitPath.isAbsolute) { "checkoutPath must be an absolute path." }
            explicitPath.toRealPath()
        } catch (e: Exception) {
            return@withContext failure(operation, McpRefactoringErrorCode.CHECKOUT_MISMATCH, checkoutPath, e.detail())
        }
        try {
            val boundRoot = project.basePath?.let { Path.of(it).toRealPath() }
            check(root == boundRoot && Files.isDirectory(root)) {
                "checkoutPath '$root' doesn't match the IntelliJ project '$boundRoot'."
            }
        } catch (e: Exception) {
            return@withContext failure(operation, McpRefactoringErrorCode.CHECKOUT_MISMATCH, root.toString(), e.detail())
        }
        val checkout = RefactoringGitCheckout(root)
        checkoutLocks.computeIfAbsent(root) { Mutex() }.withLock {
            val source = try {
                projectFilePath(project.basePath, pathInProject)
            } catch (e: ProjectFilePathException) {
                return@withLock McpRefactoringResult.failure(e.code, e.detail()).toJson()
            }
            try {
                checkout.verifyRoot()
                checkout.openLock().use { channel ->
                    val lock = channel.tryLock()
                        ?: return@withLock failure(operation, McpRefactoringErrorCode.GIT_GUARD_FAILED, root.toString(), "Another IDE instance is refactoring this checkout.")
                    lock.use { execute(checkout, source, project, operation, write) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure(operation, McpRefactoringErrorCode.GIT_GUARD_FAILED, root.toString(), e.detail())
            }
        }
    }

    private suspend fun execute(
        checkout: RefactoringGitCheckout,
        source: Path,
        project: Project,
        operation: String,
        write: suspend () -> String,
    ): String {
        val root = checkout.root
        checkout.requireNormalState()
        val head = checkout.head()
        val dirty = checkout.changes()
        if (dirty.isNotEmpty()) {
            val paths = dirty.joinToString { "${it.index}${it.worktree} ${it.path}" }
            return failure(operation, McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, root.toString(), "Git worktree is dirty: $paths.")
        }
        val tracked = checkout.trackedPaths()
        check(root.relativize(source).toString() in tracked) { "The source file is outside the tracked Git checkout: $source." }

        val indexedSource = smartReadAction(project) {
            LocalFileSystem.getInstance().findFileByNioFile(source)?.let { file ->
                ProjectFileIndex.getInstance(project).isInSourceContent(file)
            } == true
        }
        if (!indexedSource) {
            val error = "The file is not in an indexed Java source root. Check that the IntelliJ project import is complete: $source."
            return McpRefactoringResult.failure(McpRefactoringErrorCode.PREPARE_FAILED, error).toJson()
        }

        val parent = Disposer.newDisposable("Git guard for $operation")
        try {
            val journal = withContext(Dispatchers.EDT) { RefactoringWriteJournal(root) }
            val unsaved = withContext(Dispatchers.EDT) {
                val externalRoot = ProjectRootManager.getInstance(project).contentRoots.firstOrNull { contentRoot ->
                    !contentRoot.isInLocalFileSystem || !contentRoot.toNioPath().toRealPath().startsWith(root)
                }
                check(externalRoot == null) { "The IntelliJ project includes a content root outside the checkout: ${externalRoot?.path}." }
                journal.unsavedPaths().also { if (it.isEmpty()) journal.listen(parent) }
            }
            if (unsaved.isNotEmpty()) {
                return failure(operation, McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, root.toString(), "Unsaved IntelliJ documents: $unsaved.")
            }
            journal.requireExclusiveWrites()
            if (checkout.head() != head || checkout.changes().isNotEmpty()) {
                return failure(operation, McpRefactoringErrorCode.GIT_WORKTREE_DIRTY, root.toString(), "Git changed during preflight.")
            }
            val result = try {
                withContext(RefactoringWriteJournal.active.asContextElement(journal)) {
                    McpRefactoringResult.fromJson(write())
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    checkFailedOperation(checkout, head, journal, operation, e.detail())
                }
                throw e
            } catch (e: Exception) {
                val original = McpRefactoringResult.failure(McpRefactoringErrorCode.REFACTORING_FAILED, e.detail())
                return checkFailedOperation(checkout, head, journal, operation, e.detail()) ?: original.toJson()
            }
            return withContext(NonCancellable) {
                if (result.ok) {
                    finish(checkout, head, tracked, journal, project, operation, result)
                } else {
                    checkFailedOperation(checkout, head, journal, operation, result.message.orEmpty()) ?: result.toJson()
                }
            }
        } finally {
            Disposer.dispose(parent)
        }
    }

    private suspend fun finish(
        checkout: RefactoringGitCheckout,
        head: RefactoringGitCheckout.Head,
        tracked: Set<String>,
        journal: RefactoringWriteJournal,
        project: Project,
        operation: String,
        result: McpRefactoringResult,
    ): String {
        val root = checkout.root
        return try {
            withContext(Dispatchers.EDT + RefactoringWriteJournal.active.asContextElement(journal)) {
                journal.persist(project)
            }
            val snapshot = journal.snapshot()
            val changes = checkout.changes()
            val paths = changes.mapTo(sortedSetOf()) { it.path }
            val expected = snapshot.keys
            check(expected.containsAll(paths)) { "Git found files outside the native writes: ${(paths - expected).sorted()}." }
            val ignored = expected.filter { it !in paths && it !in tracked && snapshot[it] != null }
            check(ignored.isEmpty()) { "Git cannot account for native writes to these paths: $ignored." }
            journal.requireExclusiveWrites()
            check(checkout.head() == head) { "HEAD changed while $operation was running." }
            val staging = journal.expectedStaging(snapshot, tracked)
            val sha = if (paths.isEmpty()) null else checkout.commit(head, paths, operation, staging) { journal.verifyDisk(snapshot) }
            result.withGitReceipt(root.toString(), paths.toList(), sha).toJson()
        } catch (e: Exception) {
            stopped(operation, root, e.detail())
        }
    }

    private suspend fun checkFailedOperation(
        checkout: RefactoringGitCheckout,
        head: RefactoringGitCheckout.Head,
        journal: RefactoringWriteJournal,
        operation: String,
        detail: String,
    ): String? = try {
        val unsaved = withContext(Dispatchers.EDT) { journal.unsavedPaths() }
        if (journal.hasObservedWrites() || unsaved.isNotEmpty() || checkout.changes().isNotEmpty() || checkout.head() != head) {
            stopped(operation, checkout.root, "Native refactoring reported failure after possible changes. $detail")
        } else {
            null
        }
    } catch (e: Exception) {
        stopped(operation, checkout.root, "Could not verify the checkout after the native failure. $detail ${e.detail()}")
    }

    private fun stopped(operation: String, root: Path, error: String): String = McpRefactoringResult.gitFailure(
        operation, McpRefactoringErrorCode.GIT_COMMIT_FAILED, root.toString(), error, hardStop = true,
    ).toJson()

    private fun failure(operation: String, code: McpRefactoringErrorCode, root: String, error: String): String =
        McpRefactoringResult.gitFailure(operation, code, root, error).toJson()

    private fun Exception.detail(): String = message ?: javaClass.simpleName
}
