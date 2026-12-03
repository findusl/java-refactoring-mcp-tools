package com.example.airefactoring.refactoring
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.command.undo.UndoUtil
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.PsiDocumentManager
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.invariantSeparatorsPathString

/** Records IDE writes originating in this MCP call, including both sides of VFS renames and moves. */
internal class RefactoringWriteJournal(private val root: Path) {
    enum class FileChange { ADDED, REMOVED }

    private val structuralChanges = ConcurrentHashMap<Path, FileChange>()
    private val paths = ConcurrentHashMap.newKeySet<Path>()
    private val externalPaths = ConcurrentHashMap.newKeySet<Path>()
    private val concurrentPaths = ConcurrentHashMap.newKeySet<Path>()
    private val files = ConcurrentHashMap.newKeySet<VirtualFile>()
    private val documentManager = FileDocumentManager.getInstance()

    fun listen(parent: Disposable) {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = documentManager.getFile(event.document) ?: return
                if (file.isInLocalFileSystem) observe(file.path, file)
            }
        }, parent)
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun before(events: List<VFileEvent>) {
                events.filter { !it.isFromRefresh && it.fileSystem.protocol == LocalFileSystem.PROTOCOL }.forEach { event ->
                    if (event.file?.isDirectory == true || event is VFileCreateEvent && event.isDirectory) return@forEach
                    when {
                        event is VFileMoveEvent -> {
                            observe(event.oldPath, event.file, FileChange.REMOVED)
                            observe(event.newPath, event.file, FileChange.ADDED)
                        }
                        event is VFilePropertyChangeEvent -> if (event.isRename) {
                            observe(event.oldPath, event.file, FileChange.REMOVED)
                            observe(event.newPath, event.file, FileChange.ADDED)
                        }
                        event is VFileCreateEvent -> observe(event.path, event.file, FileChange.ADDED)
                        event is VFileCopyEvent -> observe(event.path, null, FileChange.ADDED)
                        event is VFileDeleteEvent -> observe(event.path, event.file, FileChange.REMOVED)
                        else -> observe(event.path, event.file)
                    }
                }
            }
        })
    }

    fun unsavedPaths(): List<String> = documentManager.unsavedDocuments.mapNotNull { document ->
        val file = documentManager.getFile(document)?.takeIf { it.isInLocalFileSystem } ?: return@mapNotNull null
        val path = file.toNioPath().toAbsolutePath().normalize()
        path.toString().takeIf { path.startsWith(root) }
    }.sorted()

    fun hasObservedWrites(): Boolean = paths.isNotEmpty() || externalPaths.isNotEmpty() || concurrentPaths.isNotEmpty()

    fun requireExclusiveWrites() {
        check(externalPaths.isEmpty()) { "IntelliJ changed files outside the selected checkout: ${externalPaths.sorted()}." }
        check(concurrentPaths.isEmpty()) { "Other IDE writes occurred during refactoring: ${concurrentPaths.sorted()}." }
    }

    fun mayPersist(file: VirtualFile): Boolean = file in files || Path.of(file.path).toAbsolutePath().normalize() in paths

    fun persist(project: Project) {
        requireExclusiveWrites()
        val vfs = LocalFileSystem.getInstance()
        val affectedFiles = (files + paths.mapNotNull(vfs::findFileByNioFile)).filter { it.isValid && !it.isDirectory }
        NativeRefactoringDocumentPersistence().persist(project, affectedFiles)
        for (file in affectedFiles) {
            val document = documentManager.getCachedDocument(file) ?: continue
            check(documentMatchesDisk(file, document)) { "The saved document differs from disk: ${file.path}." }
        }
        check(unsavedPaths().isEmpty()) { "Unsaved documents remain in the checkout: ${unsavedPaths()}." }
    }

    fun snapshot(): Map<String, String?> = paths.associate { path -> root.relativize(path).invariantSeparatorsPathString to diskFingerprint(path) }

    fun verifyDisk(snapshot: Map<String, String?>) {
        requireExclusiveWrites()
        check(snapshot() == snapshot) { "The refactoring's files changed during Git verification." }
    }

    fun refreshFormattedDocuments(project: Project, changedPaths: Collection<String>) {
        requireExclusiveWrites()
        check(unsavedPaths().isEmpty()) { "Unsaved IntelliJ documents appeared during formatting." }
        val fs = LocalFileSystem.getInstance()
        val changedFiles = changedPaths.map(root::resolve)
        CommandProcessor.getInstance().runUndoTransparentAction {
            for (path in changedFiles) {
                val file = checkNotNull(fs.findFileByNioFile(path)) { "IntelliJ could not refresh formatted file: $path." }
                UndoUtil.forceUndoIn(file) {
                    file.refresh(false, false)
                    val document = documentManager.getCachedDocument(file) ?: return@forceUndoIn
                    if (!documentMatchesDisk(file, document)) documentManager.reloadFromDisk(document, project)
                    check(documentMatchesDisk(file, document)) { "The formatted document differs from disk: $path." }
                }
            }
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    fun expectedStaging(snapshot: Map<String, String?>, tracked: Set<String>): Map<String, Char> = buildMap {
        for ((path, fingerprint) in snapshot) {
            when (structuralChanges[root.resolve(path)]) {
                FileChange.ADDED -> if (path !in tracked && fingerprint != null) put(path, 'A')
                FileChange.REMOVED -> if (path in tracked && fingerprint == null) put(path, 'D')
                null -> Unit
            }
        }
    }

    private fun observe(pathString: String, file: VirtualFile?, structural: FileChange? = null) {
        val path = Path.of(pathString).toAbsolutePath().normalize()
        if (active.get() === this) {
            if (path.startsWith(root)) {
                paths.add(path)
                if (structural != null) structuralChanges[path] = structural
                if (file != null) files.add(file)
            } else {
                externalPaths.add(path)
            }
        } else if (path.startsWith(root)) {
            concurrentPaths.add(path)
        }
    }

    private fun diskFingerprint(path: Path): String? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
            "The affected file is not a regular file at the verified checkout path: $path."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                val size = stream.read(buffer)
                if (size == -1) break
                digest.update(buffer, 0, size)
            }
        }
        return java.util.HexFormat.of().formatHex(digest.digest())
    }

    companion object {
        val active = ThreadLocal<RefactoringWriteJournal?>()
    }
}
