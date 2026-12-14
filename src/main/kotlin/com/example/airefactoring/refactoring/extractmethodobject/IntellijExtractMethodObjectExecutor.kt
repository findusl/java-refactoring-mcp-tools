package com.example.airefactoring.refactoring.extractmethodobject

import com.example.airefactoring.refactoring.NativeRefactoringDocumentPersistence
import com.example.airefactoring.refactoring.NativeRefactoringDocumentPersister
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.extractMethod.PrepareFailedException
import com.intellij.refactoring.extractMethodObject.ExtractMethodObjectHandler
import com.intellij.refactoring.extractMethodObject.ExtractMethodObjectProcessor
import com.intellij.refactoring.rename.HeadlessRenameProcessor
import com.intellij.refactoring.rename.HeadlessRenameResult
import com.intellij.refactoring.rename.ReadOnlyUsagePolicy
import com.intellij.usageView.UsageInfo
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class IntellijExtractMethodObjectExecutor internal constructor(
    private val documentPersistence: NativeRefactoringDocumentPersister = NativeRefactoringDocumentPersistence(),
) : ExtractMethodObjectExecutor {

    private class HeadlessProcessor(
        project: Project,
        private val original: PsiMethod,
        className: String,
    ) : ExtractMethodObjectProcessor(project, null, original.body!!.statements, className) {
        // The superclass also queues private helpers for a second, interactive move. Only
        // the original method should reference the temporary method made by Extract Method.
        override fun findUsages(): Array<UsageInfo> =
            ReferencesSearch.search(method, LocalSearchScope(original), false).findAll()
                .map { UsageInfo(it.element) }.toTypedArray()
    }

    override suspend fun replace(
        project: Project,
        preparation: ExtractMethodObjectPreparation,
    ): ExtractMethodObjectExecutionResult = withContext(Dispatchers.EDT) {
        val processor = withContext(Dispatchers.Default) {
            readAction {
                val method = requireCurrentMethod(preparation)
                val owner = checkNotNull(method.containingClass)
                val processor = HeadlessProcessor(project, method, preparation.methodObjectClassName)
                processor.setCreateInnerClass(true)
                processor.setPreviewUsages(false)
                val ep = processor.getExtractProcessor()
                ep.setShowErrorDialogs(false)
                ep.setPreviewSupported(false)
                try {
                    if (!ep.prepare()) {
                        throw ExtractMethodObjectPreparationException(
                            "The method cannot be replaced with a method object.",
                        )
                    }
                } catch (e: PrepareFailedException) {
                    throw ExtractMethodObjectPreparationException(
                        "The method cannot be replaced with a method object: ${e.message}",
                        e,
                    )
                }
                // This name is for a temporary method on the owner. IDEA always generates
                // invoke() inside the method object, regardless of this setting.
                val temporary = generateSequence(0) { it + 1 }.map { "extractedMethodObject$it" }
                    .first { owner.findMethodsByName(it, true).isEmpty() }
                ep.setMethodName(temporary)
                ep.setDataFromInputVariables()
                processor
            }
        }

        val method = requireCurrentMethod(preparation)
        val owner = checkNotNull(method.containingClass)
        val helpers = owner.methods.filter { it != method && it.isPhysical && it.hasModifierProperty(PsiModifier.PRIVATE) }
        val documents = PsiDocumentManager.getInstance(project)
        var outcome: Result<Unit>? = null
        CommandProcessor.getInstance().executeCommand(project, {
            outcome = runCatching {
                ExtractMethodObjectHandler.extractMethodObject(project, null, processor, processor.extractProcessor)
                documents.commitAllDocuments()
                val entry = delegatedMethod(method, processor.innerClass, preparation.methodObjectClassName)
                if (entry.name != preparation.methodObjectMethodName) {
                    renameEntry(project, entry, preparation.methodObjectMethodName)
                    documents.commitAllDocuments()
                }
            }
        }, "Replace Method with Method Object", null)
        checkNotNull(outcome).getOrThrow()

        val entry = delegatedMethod(method, processor.innerClass, preparation.methodObjectClassName)
        check(entry.name == preparation.methodObjectMethodName) {
            "IntelliJ generated '${entry.name}' instead of '${preparation.methodObjectMethodName}'."
        }
        check(helpers.all { it.isValid && it.containingClass == owner }) {
            "IntelliJ unexpectedly removed private members from the original class."
        }
        documentPersistence.persist(project, preparation.affectedVirtualFiles)
        buildResult(project, method, preparation, entry)
    }

    private fun delegatedMethod(original: PsiMethod, inner: PsiClass?, expectedClass: String): PsiMethod {
        check(inner != null && inner.isValid && inner.name == expectedClass && inner.containingClass == original.containingClass) {
            "IntelliJ did not create the requested method object '$expectedClass'."
        }
        return PsiTreeUtil.findChildrenOfType(original.body, PsiMethodCallExpression::class.java)
            .mapNotNull { it.resolveMethod() }
            .singleOrNull { it.containingClass == inner && it.parameterList.isEmpty }
            ?: error("The original method does not delegate to a unique entry method on '$expectedClass'.")
    }

    private fun renameEntry(project: Project, entry: PsiMethod, name: String) {
        val analysis = HeadlessRenameProcessor.analyze(project, entry, name, ReadOnlyUsagePolicy.REFUSE, false)
        val result = if (analysis is HeadlessRenameResult.Planned) {
            check(analysis.plan.affectedFiles.all { it == entry.containingFile.virtualFile }) {
                "Renaming the generated method would change another file."
            }
            analysis.plan.apply()
        } else analysis
        when (result) {
            is HeadlessRenameResult.Applied -> Unit
            is HeadlessRenameResult.Refused -> throw ExtractMethodObjectConflictException(result.conflicts.joinToString { it.description })
            is HeadlessRenameResult.Failed -> error(result.detail ?: result.kind.name)
            is HeadlessRenameResult.Planned -> error("IntelliJ did not apply the rename plan.")
        }
    }

    private fun requireCurrentMethod(preparation: ExtractMethodObjectPreparation): PsiMethod {
        val method = preparation.methodPointer.element?.takeIf { it.isValid && it.text == preparation.methodTextSnapshot }
            ?: throw ExtractMethodObjectPreparationException(
                "The method changed before the native refactoring could run.",
            )
        return method
    }

    private fun buildResult(
        project: Project,
        method: PsiMethod,
        preparation: ExtractMethodObjectPreparation,
        entry: PsiMethod,
    ): ExtractMethodObjectExecutionResult {
        val inner = checkNotNull(entry.containingClass)
        val methodObjectClass = inner.qualifiedName ?: checkNotNull(inner.name)

        val basePath = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
        val affectedRel = preparation.affectedVirtualFiles
            .filter { it.isValid }
            .mapNotNull { vf ->
                basePath?.let {
                    try {
                        val abs = Path.of(vf.path).toAbsolutePath().normalize()
                        if (abs.startsWith(it)) it.relativize(abs).toString() else null
                    } catch (_: Exception) {
                        null
                    }
                } ?: vf.path
            }
            .sorted()

        return ExtractMethodObjectExecutionResult(
            methodName = method.name,
            methodObjectClass = methodObjectClass,
            methodObjectMethodName = entry.name,
            migratedFieldCount = inner.fields.size,
            movedHelpers = emptyList(),
            affectedFiles = affectedRel,
            summary = "'${method.name}' now delegates to '$methodObjectClass.${entry.name}()'. Helpers stayed in place.",
        )
    }
}
