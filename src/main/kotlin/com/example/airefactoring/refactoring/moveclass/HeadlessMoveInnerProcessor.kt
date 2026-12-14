package com.example.airefactoring.refactoring.moveclass

import com.example.airefactoring.mcp.McpRefactoringErrorCode
import com.example.airefactoring.mcp.McpRefactoringResult
import com.intellij.codeInspection.dataFlow.CommonDataflow
import com.intellij.codeInspection.dataFlow.DfaNullability
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.move.moveInner.MoveInnerProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.containers.MultiMap

/** Keep IntelliJ's own conflict analysis and replace its dialog with a structured refusal. */
internal class HeadlessMoveInnerProcessor(
    project: Project,
    inner: PsiClass,
    name: String,
    parameter: String?,
    directory: PsiDirectory,
) : MoveInnerProcessor(project, inner, name, parameter != null, parameter, directory) {
    var refusal: McpRefactoringResult? = null
        private set

    init {
        setSearchInComments(false)
        setSearchInNonJavaFiles(false)
        setPreviewUsages(false)
        setOpenInEditor(false)
    }

    override fun findUsages(): Array<UsageInfo> {
        val usages = super.findUsages()
        refusal = usages.firstNotNullOfOrNull { usage -> unsupportedUsage(usage.element) }
        return usages
    }

    private fun unsupportedUsage(element: PsiElement?): McpRefactoringResult? {
        if (element == null || element.containingFile !is PsiJavaFile) {
            return McpRefactoringResult.failure(McpRefactoringErrorCode.UNSUPPORTED_USAGE, "Only Java references are supported.")
        }
        if (!element.isWritable) {
            return McpRefactoringResult.failure(McpRefactoringErrorCode.READ_ONLY, "Read-only usage in ${element.containingFile.name}.")
        }
        if (!shouldPassParameter()) return null
        val reference = PsiTreeUtil.getParentOfType(element, PsiMethodReferenceExpression::class.java, false)
        if (reference?.isConstructor == true) {
            return McpRefactoringResult.failure(McpRefactoringErrorCode.UNSUPPORTED_USAGE, "A constructor reference cannot pass the enclosing instance.")
        }
        val parent = element.parent
        val creation = (if (parent is PsiAnonymousClass) parent.parent else parent) as? PsiNewExpression ?: return null
        val qualifier = creation.qualifier ?: return null
        // Java null-checks the receiver of outer.new Inner() before evaluating arguments. A
        // normal constructor call with outer as an argument no longer performs that check.
        if (qualifier !is PsiThisExpression && qualifier !is PsiNewExpression &&
            DfaNullability.fromDfType(CommonDataflow.getDfType(qualifier)) != DfaNullability.NOT_NULL
        ) {
            return McpRefactoringResult.failure(
                McpRefactoringErrorCode.UNSUPPORTED_USAGE,
                "Cannot prove '${qualifier.text}' is non-null in ${element.containingFile.name}. Moving would remove the implicit null check.",
            )
        }
        return null
    }

    override fun preprocessUsages(usages: Ref<Array<UsageInfo>>): Boolean =
        refusal == null && super.preprocessUsages(usages)

    override fun showConflicts(conflicts: MultiMap<PsiElement, String>, usages: Array<out UsageInfo>?): Boolean {
        if (conflicts.isEmpty()) return super.showConflicts(conflicts, usages)
        refusal = McpRefactoringResult.failure(
            McpRefactoringErrorCode.REFACTORING_CONFLICT,
            conflicts.values().distinct().joinToString("; "),
        )
        return false
    }
}
