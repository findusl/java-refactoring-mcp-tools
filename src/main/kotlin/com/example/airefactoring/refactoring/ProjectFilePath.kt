package com.example.airefactoring.refactoring

import com.example.airefactoring.mcp.McpRefactoringErrorCode
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Path

internal class ProjectFilePathException(val code: McpRefactoringErrorCode, message: String) : IOException(message)

internal fun projectFilePath(projectBasePath: String?, pathInProject: String): Path {
    val base = projectBasePath?.let { Path.of(it).toAbsolutePath().normalize() }
        ?: throw ProjectFilePathException(McpRefactoringErrorCode.FILE_NOT_FOUND, "The project has no base path.")
    val relative = try {
        Path.of(pathInProject)
    } catch (_: InvalidPathException) {
        throw ProjectFilePathException(McpRefactoringErrorCode.OUTSIDE_PROJECT, "The path is invalid.")
    }
    val candidate = base.resolve(relative).normalize()
    if (relative.isAbsolute || candidate == base || !candidate.startsWith(base)) {
        throw ProjectFilePathException(McpRefactoringErrorCode.OUTSIDE_PROJECT, "The file must be inside the project.")
    }
    val real = try {
        candidate.toRealPath()
    } catch (_: IOException) {
        throw ProjectFilePathException(McpRefactoringErrorCode.FILE_NOT_FOUND, "The file does not exist: $pathInProject")
    }
    if (!real.startsWith(base.toRealPath())) {
        throw ProjectFilePathException(McpRefactoringErrorCode.OUTSIDE_PROJECT, "The path resolves outside the project.")
    }
    return real
}
