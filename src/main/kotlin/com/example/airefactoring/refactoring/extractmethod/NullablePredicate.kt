package com.example.airefactoring.refactoring.extractmethod

import com.example.airefactoring.mcp.McpRefactoringErrorCode
import com.example.airefactoring.refactoring.SourceRange
import com.intellij.codeInsight.NullableNotNullManager
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.codeInspection.RemoveAnnotationQuickFix
import com.intellij.modcommand.ActionContext
import com.intellij.modcommand.ModCommandExecutor
import com.intellij.modcommand.ModUpdateFileText
import com.intellij.openapi.editor.Document
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.refactoring.extractMethod.ExtractMethodProcessor
import com.siyeh.ig.psiutils.ControlFlowUtils
import com.siyeh.ig.psiutils.ExpressionUtils

/** Keep short-circuit evidence visible to nullness checkers that do not inline Java helpers. */
internal object NullablePredicate {
    private fun PsiPolyadicExpression.guardedVariable(): PsiVariable? {
        val equalsNull = when (operationTokenType) {
            JavaTokenType.OROR -> true
            JavaTokenType.ANDAND -> false
            else -> return null
        }
        val variable = ExpressionUtils.getVariableFromNullComparison(operands.first(), equalsNull)
        if (variable !is PsiLocalVariable && variable !is PsiParameter) return null
        return variable.takeIf { NullableNotNullManager.isNullable(it) }
    }

    // Stop at the first use. A new null check or reassignment can establish a separate fact.
    private fun firstUse(scope: PsiElement, variable: PsiVariable): PsiReferenceExpression? =
        PsiTreeUtil.findChildrenOfType(scope, PsiReferenceExpression::class.java)
            .filter { it.referenceName == variable.name && it.isReferenceTo(variable) }
            .minByOrNull { it.textOffset }

    private fun PsiReferenceExpression.isDereferenced(): Boolean =
        (parent as? PsiReferenceExpression)?.qualifierExpression == this

    fun checkSelection(expression: PsiExpression, document: Document): SelectionResolution.Failure? {
        val condition = PsiUtil.skipParenthesizedExprDown(expression) as? PsiPolyadicExpression ?: return null
        val branch = PsiUtil.skipParenthesizedExprUp(expression.parent) as? PsiIfStatement ?: return null
        val variable = condition.guardedVariable() ?: return null
        val positive = condition.operationTokenType == JavaTokenType.ANDAND
        val nonNullBranch = if (positive) branch.thenBranch else branch.elseBranch
        val nullBranch = if (positive) branch.elseBranch else branch.thenBranch
        val use = if (nonNullBranch != null) {
            firstUse(nonNullBranch, variable)
        } else {
            if (nullBranch == null || ControlFlowUtils.statementMayCompleteNormally(nullBranch)) return null
            generateSequence(PsiTreeUtil.getNextSiblingOfType(branch, PsiStatement::class.java)) {
                PsiTreeUtil.getNextSiblingOfType(it, PsiStatement::class.java)
            }.firstNotNullOfOrNull { firstUse(it, variable) }
        }
        if (use?.isDereferenced() != true) return null
        // A longer chain has no single PSI operand covering all remaining tests.
        val retry = condition.operands.takeIf { it.size == 2 }?.last()?.textRange?.let { range ->
            val start = document.getLineNumber(range.startOffset)
            val end = document.getLineNumber(range.endOffset)
            SourceRange(
                start + 1, range.startOffset - document.getLineStartOffset(start) + 1,
                end + 1, range.endOffset - document.getLineStartOffset(end) + 1,
            )
        }
        return SelectionResolution.Failure(
            McpRefactoringErrorCode.UNSUPPORTED_EXPRESSION,
            "Extracting this condition hides the null check for '${variable.name}' from the caller. " +
                "Keep the null check at the call site and select only the subsequent state test." +
                if (retry != null) " Review the method name and retry java_extract_method with suggestedRange." else "",
            retry,
        )
    }

    /**
     * IDEA 263 infers parameter nullability at the start of the containing statement. In
     * x == null || helper(x), the new private helper actually receives a non-null argument.
     * Re-check the generated call and accept only an annotation-only native fix preview.
     */
    fun fixCopiedAnnotation(processor: ExtractMethodProcessor): Boolean {
        val call = processor.methodCall?.takeIf { it.isValid } ?: return false
        val parent = PsiUtil.skipParenthesizedExprUp(call.parent)
        val operand = if (parent is PsiPrefixExpression && parent.operationTokenType == JavaTokenType.EXCL) parent else call
        val condition = PsiUtil.skipParenthesizedExprUp(operand.parent) as? PsiPolyadicExpression ?: return false
        if (condition.operands.size != 2 || PsiUtil.skipParenthesizedExprDown(condition.operands.last()) != operand) return false
        val variable = condition.guardedVariable() ?: return false
        val method = processor.extractedMethod?.takeIf { it.isValid } ?: return false
        if (!method.hasModifierProperty(PsiModifier.PRIVATE) || call.resolveMethod() != method) return false
        val arguments = call.argumentList.expressions
        val parameters = method.parameterList.parameters
        if (arguments.size != parameters.size) return false
        val index = arguments.indices.singleOrNull {
            (arguments[it] as? PsiReferenceExpression)?.isReferenceTo(variable) == true
        } ?: return false
        val parameter = parameters[index]
        if (firstUse(method.body ?: return false, parameter)?.isDereferenced() != true) return false
        val manager = NullableNotNullManager.getInstance(call.project)
        val original = manager.findExplicitNullability(variable)?.annotation ?: return false
        val copied = manager.findExplicitNullability(parameter)?.annotation ?: return false
        if (original.qualifiedName != copied.qualifiedName ||
            copied.qualifiedName !in setOf("org.jspecify.annotations.Nullable", "org.jetbrains.annotations.Nullable") ||
            !PsiTreeUtil.isAncestor(parameter, copied, true)) return false

        return removeCopiedAnnotation(copied, parameter)
    }

    private fun removeCopiedAnnotation(copied: PsiAnnotation, parameter: PsiParameter): Boolean {
        val file = parameter.containingFile
        val project = file.project
        val fix = RemoveAnnotationQuickFix(copied, parameter, false)
        val problems = ProblemsHolder(InspectionManager.getInstance(project), file, false)
        problems.registerProblem(copied, "Redundant nullable annotation on guarded extracted parameter", fix)
        val problem = problems.results.single()
        val edit = fix.perform(project, problem).unpack().singleOrNull() as? ModUpdateFileText ?: return false
        val range = copied.textRange
        val text = file.text
        if (edit.file() != file.virtualFile || edit.oldText() != text) return false
        val prefix = text.substring(0, range.startOffset).trimEnd()
        val suffix = text.substring(range.endOffset).trimStart()
        val updated = edit.newText()
        if (!updated.startsWith(prefix) || !updated.endsWith(suffix) ||
            updated.removePrefix(prefix).removeSuffix(suffix).isNotBlank()) return false
        val result = ModCommandExecutor.getInstance().executeInBatch(ActionContext.from(problem), edit)
        check(result == ModCommandExecutor.Result.SUCCESS) { result.message }
        return true
    }
}
