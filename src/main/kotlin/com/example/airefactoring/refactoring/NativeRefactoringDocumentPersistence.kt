package com.example.airefactoring.refactoring

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.AsyncableFileSystem
import com.intellij.psi.PsiDocumentManager
import java.nio.file.Files

internal fun interface NativeRefactoringDocumentPersister {
    fun persist(project: Project, affectedFiles: Collection<VirtualFile>)
}

/** Saves only affected documents and waits for their local VFS writes before returning. */
internal class NativeRefactoringDocumentPersistence(
    private val commitAllDocuments: (Project) -> Unit = {
        PsiDocumentManager.getInstance(it).commitAllDocuments()
    },
    private val documentFor: (VirtualFile) -> Document? = {
        FileDocumentManager.getInstance().getDocument(it)
    },
    private val save: (Document) -> Unit = {
        FileDocumentManager.getInstance().saveDocumentAsIs(it)
    },
    private val isUnsaved: (Document) -> Boolean = {
        FileDocumentManager.getInstance().isDocumentUnsaved(it)
    },
) : NativeRefactoringDocumentPersister {

    override fun persist(project: Project, affectedFiles: Collection<VirtualFile>) {
        val journal = RefactoringWriteJournal.active.get()
        journal?.requireExclusiveWrites()
        val files = affectedFiles.filter { it.isValid && !it.isDirectory && (journal == null || journal.mayPersist(it)) }
            .distinctBy { it.path }
        try {
            commitAllDocuments(project)
            for (file in files) {
                val document = documentFor(file)
                if (document != null) save(document)
                (file.fileSystem as? AsyncableFileSystem)?.fsync(file)
                if (document != null && isUnsaved(document) && !documentMatchesDisk(file, document)) {
                    throw NativeRefactoringPersistenceException("Could not confirm saving native refactoring document: ${file.path}")
                }
            }
        } catch (exception: NativeRefactoringPersistenceException) {
            throw exception
        } catch (exception: Exception) {
            throw NativeRefactoringPersistenceException(
                "Could not confirm saving native refactoring document(s): ${files.joinToString { it.path }}",
                exception,
            )
        }
    }
}

/** Reads the physical file because IntelliJ's VFS can read from a pending-write buffer. */
internal fun documentMatchesDisk(file: VirtualFile, document: Document): Boolean {
    if (!file.isInLocalFileSystem) return false
    val bytes = Files.readAllBytes(file.toNioPath())
    val bom = file.bom
    val start = if (bom != null && bytes.size >= bom.size && bom.indices.all { bytes[it] == bom[it] }) bom.size else 0
    val savedText = String(bytes, start, bytes.size - start, file.charset).replace("\r\n", "\n").replace('\r', '\n')
    return savedText == document.text
}

internal class NativeRefactoringPersistenceException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
