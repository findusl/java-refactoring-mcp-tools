package com.example.airefactoring.refactoring.safedelete

import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.daemon.impl.quickfix.RemoveUnusedVariableFix
import com.intellij.codeInsight.daemon.impl.quickfix.SafeDeleteFix
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.codeInspection.deadCode.UnusedDeclarationInspectionBase
import com.intellij.codeInspection.ex.QuickFixWrapper
import com.intellij.modcommand.ActionContext
import com.intellij.modcommand.ModChooseAction
import com.intellij.modcommand.ModUpdateFileText
import com.intellij.openapi.diagnostic.ReportingClassSubstitutor
import com.intellij.profile.codeInspection.InspectionProjectProfileManager
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiDeclarationStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil

/** Re-run the active inspection on this declaration, including when no editor is open. */
internal object UnusedDeclarationCheck {
    data class LocalEdit(val context: ActionContext, val update: ModUpdateFileText)

    /** A null edit means that the checked member goes through the native Safe Delete processor. */
    fun inspect(target: PsiElement): LocalEdit? {
        val identifier = (target as? PsiNameIdentifierOwner)?.nameIdentifier
            ?: refuse("Select a declaration name.")
        val expectedFix = when (target) {
            is PsiLocalVariable -> RemoveUnusedVariableFix::class.java
            is PsiMethod, is PsiClass -> {
                requirePrivateMember(target as PsiMember)
                SafeDeleteFix::class.java
            }
            else -> refuse("Only private methods, private nested classes and standalone locals are supported.")
        }
        val project = target.project
        val file = target.containingFile
        val profile = InspectionProjectProfileManager.getInstance(project).currentProfile
        val key = HighlightDisplayKey.find("unused") ?: refuse("Missing unused declaration inspection.")
        val inspection = profile.getUnwrappedTool("unused", target) as? UnusedDeclarationInspectionBase
            ?: refuse("Missing Java unused declaration inspection.")
        if (!profile.isToolEnabled(key, target) || inspection.isSuppressedFor(target)) {
            refuse("The unused declaration inspection is disabled or suppressed here.")
        }
        if (ReferencesSearch.search(target).findFirst() != null) {
            throw SafeDeleteConflictException("The selected declaration still has references.")
        }
        val holder = ProblemsHolder(InspectionManager.getInstance(project), file, true)
        target.accept(inspection.localInspectionBase.buildVisitor(holder, true))
        val problem = holder.results.singleOrNull { it.psiElement == identifier }
            ?: refuse("IntelliJ did not identify this declaration as unused.")
        val fix = problem.fixes.orEmpty().filterIsInstance<LocalQuickFix>().singleOrNull {
            (it as? ReportingClassSubstitutor)?.substitutedClass == expectedFix
        } ?: refuse("IntelliJ offered no matching unused declaration fix.")
        if (target !is PsiLocalVariable) return null

        val statement = target.parent as? PsiDeclarationStatement
            ?: refuse("Only standalone local declarations are supported.")
        if (statement.parent !is PsiCodeBlock || statement.declaredElements.size != 1 ||
            target.annotations.isNotEmpty()
        ) refuse("The local must be a single unannotated declaration in a block.")
        val replacement = expectedStatement(target)
        val context = ActionContext.from(problem)
        val action = QuickFixWrapper.wrap(problem, fix).asModCommandAction()
            ?: refuse("The local quick-fix has no batch command.")
        val command = action.perform(context)
        val options = if (command is ModChooseAction) command.actions().map { it.perform(context) } else listOf(command)
        // Validate the native preview. Never write the comparison text or select by menu order.
        val source = file.text
        val range = statement.textRange
        val prefix = source.substring(0, range.startOffset).trimEnd()
        val suffix = source.substring(range.endOffset).trimStart()
        val update = options.mapNotNull { it.unpack().singleOrNull() as? ModUpdateFileText }.singleOrNull {
            val text = it.newText()
            it.file() == file.virtualFile && it.oldText() == source && text.startsWith(prefix) &&
                text.endsWith(suffix) && text.length >= prefix.length + suffix.length &&
                text.substring(prefix.length, text.length - suffix.length).trim() == replacement
        } ?: refuse("No unique native fix preserves the expected evaluation and surrounding code.")
        return LocalEdit(context, update)
    }

    private fun requirePrivateMember(member: PsiMember) {
        if (!member.hasModifierProperty(PsiModifier.PRIVATE) || member.annotations.isNotEmpty()) {
            refuse("Only unannotated private members are supported.")
        }
        if (member is PsiMethod && (member.isConstructor || member.body == null ||
                member.name in setOf("readObject", "readObjectNoData", "writeObject", "readResolve", "writeReplace"))
        ) refuse("Constructors, serialization hooks and methods without bodies are unsupported.")
        if (member is PsiClass && (member.containingClass == null || member.isInterface || member.isEnum ||
                member.isRecord || PsiTreeUtil.findChildOfType(member, PsiAnnotation::class.java) != null)
        ) refuse("Only ordinary private nested classes without annotated contents are supported.")
    }

    private fun expectedStatement(local: PsiLocalVariable): String {
        val initializer = local.initializer ?: return ""
        if (initializer is PsiLiteralExpression &&
            (local.type is PsiPrimitiveType || initializer.value is String || initializer.text == "null")
        ) return ""
        if (initializer is PsiMethodCallExpression) {
            val method = initializer.resolveMethod()
            // Dropping an assignment can also drop unboxing, a generic cast or target typing.
            if (method != null && !method.hasTypeParameters() && method.returnType == local.type &&
                initializer.type == local.type
            ) return initializer.text + ";"
        }
        refuse("Cannot prove that removing this local preserves evaluation and conversions.")
    }

    private fun refuse(message: String): Nothing = throw SafeDeletePreparationException(message)
}
