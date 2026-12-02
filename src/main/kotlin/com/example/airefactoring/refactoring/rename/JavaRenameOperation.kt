package com.example.airefactoring.refactoring.rename

import com.example.airefactoring.mcp.McpRefactoringErrorCode
import com.example.airefactoring.mcp.McpRefactoringResult
import com.example.airefactoring.refactoring.JavaSourceTargetResolution
import com.example.airefactoring.refactoring.JavaSourceTargetResolver
import com.example.airefactoring.refactoring.NativeRefactoringDocumentPersistence
import com.example.airefactoring.refactoring.SourceRange
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNameHelper
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiParameter
import com.intellij.refactoring.rename.HeadlessRenameFailure
import com.intellij.refactoring.rename.HeadlessRenameProcessor
import com.intellij.refactoring.rename.HeadlessRenameResult
import com.intellij.refactoring.rename.ReadOnlyUsagePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

class JavaRenameOperation(private val sourceResolver: JavaSourceTargetResolver = JavaSourceTargetResolver()) {
    suspend fun execute(project: Project, pathInProject: String, range: SourceRange, newName: String): String {
        val preparation = smartReadAction(project) { prepare(project, pathInProject, range, newName) }
        if (preparation is Preparation.Rejected) return preparation.result.toJson()
        val ready = preparation as Preparation.Ready
        val result = when (val analysis = ready.analysis) {
            is HeadlessRenameResult.Planned -> withContext(Dispatchers.EDT) {
                val outcome = analysis.plan.apply()
                if (outcome is HeadlessRenameResult.Applied) {
                    NativeRefactoringDocumentPersistence().persist(project, outcome.affectedFiles)
                }
                outcome
            }
            else -> analysis
        }
        return when (result) {
            is HeadlessRenameResult.Applied ->
                McpRefactoringResult.renameSuccess(project.basePath.orEmpty(), pathInProject, ready.oldName, newName, result.affectedUsages)
            is HeadlessRenameResult.Refused ->
                McpRefactoringResult.failure(McpRefactoringErrorCode.REFACTORING_CONFLICT, result.conflicts.joinToString { it.description })
            is HeadlessRenameResult.Failed -> McpRefactoringResult.failure(errorCode(result.kind), result.detail ?: result.kind.name)
            null -> McpRefactoringResult.renameSuccess(project.basePath.orEmpty(), pathInProject, ready.oldName, newName, 0)
            is HeadlessRenameResult.Planned -> McpRefactoringResult.failure(McpRefactoringErrorCode.REFACTORING_FAILED, "IntelliJ did not apply the rename plan.")
        }.toJson()
    }

    private fun prepare(project: Project, pathInProject: String, range: SourceRange, newName: String): Preparation {
        if (!PsiNameHelper.getInstance(project).isIdentifier(newName)) {
            return rejected(McpRefactoringErrorCode.INVALID_NEW_NAME, "'$newName' is not a Java identifier.")
        }
        val target = when (val resolution = sourceResolver.resolve(project, pathInProject, range)) {
            is JavaSourceTargetResolution.Success -> resolution.target
            is JavaSourceTargetResolution.Failure -> return rejected(resolution.code, resolution.message)
        }
        val identifier = target.file.findElementAt(target.startOffset)
        val declaration = identifier?.parent as? PsiNameIdentifierOwner
        if (declaration == null || declaration.nameIdentifier !== identifier || identifier.textRange.endOffset != target.endOffset ||
            identifier.textRange.startOffset != target.startOffset
        ) {
            return rejected(McpRefactoringErrorCode.INVALID_RANGE, "Select the exact Java declaration name. Use java_locate_symbol to get its range.")
        }
        if (declaration !is PsiClass && declaration !is PsiMethod && declaration !is PsiField &&
            declaration !is PsiLocalVariable && declaration !is PsiParameter || declaration is PsiMethod && declaration.isConstructor
        ) {
            return rejected(McpRefactoringErrorCode.UNSUPPORTED_TARGET, "Choose a Java class, method, field, parameter, or local variable declaration. To rename a constructor, choose its class.")
        }
        val oldName = declaration.name ?: return rejected(McpRefactoringErrorCode.UNSUPPORTED_TARGET, "The declaration has no name.")
        if (newName == oldName) return Preparation.Ready(oldName, null)
        val analysis = HeadlessRenameProcessor.analyze(project, declaration, newName, ReadOnlyUsagePolicy.REFUSE, false)
        if (analysis is HeadlessRenameResult.Planned) {
            val root = Path.of(project.basePath!!).toRealPath()
            val outside = analysis.plan.affectedFiles.firstOrNull { !it.isInLocalFileSystem || !it.toNioPath().toRealPath().startsWith(root) }
            if (outside != null) return rejected(McpRefactoringErrorCode.OUTSIDE_PROJECT, "Rename would change a file outside the checkout: ${outside.path}.")
        }
        return Preparation.Ready(oldName, analysis)
    }

    private fun errorCode(kind: HeadlessRenameFailure) = when (kind) {
        HeadlessRenameFailure.TARGET_NOT_RENAMABLE, HeadlessRenameFailure.LANGUAGE_NOT_SUPPORTED -> McpRefactoringErrorCode.UNSUPPORTED_TARGET
        HeadlessRenameFailure.NEW_NAME_REFUSED -> McpRefactoringErrorCode.INVALID_NEW_NAME
        HeadlessRenameFailure.READ_ONLY_USAGES -> McpRefactoringErrorCode.READ_ONLY
        HeadlessRenameFailure.UNSUPPORTED_REFERENCE_LANGUAGE, HeadlessRenameFailure.INCOMPLETE_USE_SCOPE -> McpRefactoringErrorCode.UNSUPPORTED_USAGE
        HeadlessRenameFailure.INDEX_NOT_READY, HeadlessRenameFailure.PLAN_STALE -> McpRefactoringErrorCode.PREPARE_FAILED
        else -> McpRefactoringErrorCode.REFACTORING_FAILED
    }

    private fun rejected(code: McpRefactoringErrorCode, message: String) = Preparation.Rejected(McpRefactoringResult.failure(code, message))

    private sealed interface Preparation {
        data class Rejected(val result: McpRefactoringResult) : Preparation
        data class Ready(val oldName: String, val analysis: HeadlessRenameResult?) : Preparation
    }
}
