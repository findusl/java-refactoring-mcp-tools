package com.example.airefactoring.refactoring.moveclass

import com.example.airefactoring.mcp.McpRefactoringErrorCode
import com.example.airefactoring.mcp.McpRefactoringResult
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaDirectoryService
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameHelper
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.codeStyle.JavaCodeStyleManager
import com.intellij.psi.codeStyle.VariableKind
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.util.IncorrectOperationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.LinkOption

internal class NestedClassMove private constructor(
    private val inner: PsiClass,
    private val directory: PsiDirectory,
    private val name: String,
    private val destination: String,
    private val parameter: String?,
) : MoveClassSelectionResolution {
    private val original = inner.qualifiedName!!
    private val stamp = inner.containingFile.modificationStamp
    private val checkSuperConstructor = parameter != null && inner.extendsListTypes.isNotEmpty()

    suspend fun run(project: Project, path: String): McpRefactoringResult = withContext(Dispatchers.EDT) {
        if (!inner.isValid || !directory.isValid || inner.containingFile.modificationStamp != stamp ||
            inner.qualifiedName != original || directory.hasTargetFile(name)
        ) {
            return@withContext McpRefactoringResult.failure(McpRefactoringErrorCode.PREPARE_FAILED, "The class or destination changed. Locate it again.")
        }
        val processor = HeadlessMoveInnerProcessor(project, inner, name, parameter, directory)
        processor.run()
        processor.refusal?.let { return@withContext it }

        // The native processor can return without moving anything. Never issue a success receipt for that.
        val file = directory.findFile("$name.java") as? PsiJavaFile
        if (file?.classes?.singleOrNull()?.qualifiedName != destination || inner.isValid) {
            return@withContext McpRefactoringResult.failure(McpRefactoringErrorCode.REFACTORING_FAILED, "IntelliJ did not complete the move to '$destination'.")
        }
        // The Git guard persists the journal (including the newly created file) and reports the exact changed paths.
        McpRefactoringResult.moveClassSuccess(
            projectBasePath = project.basePath.orEmpty(),
            filePath = path,
            sourceClass = original,
            targetPackage = file.packageName,
            createdClass = destination,
            outerParameterName = parameter,
            affectedFiles = null,
            summary = buildString {
                append("Moved '$original' to top-level type '$destination'.")
                if (parameter != null) append(" The first constructor parameter '$parameter' receives the enclosing instance.")
                if (checkSuperConstructor) {
                    append(" Check whether the superclass constructor calls overrides before the enclosing instance is assigned.")
                }
            },
        )
    }

    companion object {
        private fun reject(code: McpRefactoringErrorCode, message: String) = MoveClassSelectionResolution.Failure(code, message)

        fun prepare(
            inner: PsiClass,
            file: PsiJavaFile,
            newName: String?,
            parameter: String?,
        ): MoveClassSelectionResolution {
            val outer = inner.parent as? PsiClass
            if (outer?.parent !is PsiJavaFile || inner.isInterface || inner.qualifiedName == null) {
                return reject(McpRefactoringErrorCode.UNSUPPORTED_TARGET, "Select a member class directly inside a top-level Java type.")
            }
            val project = inner.project
            val directory = file.containingDirectory
            val directories = JavaDirectoryService.getInstance()
            if (directory == null || directories.getPackageInSources(directory)?.qualifiedName != file.packageName) {
                return reject(McpRefactoringErrorCode.UNSUPPORTED_DESTINATION, "The source directory must match the declared Java package.")
            }
            val name = newName ?: inner.name!!
            val names = PsiNameHelper.getInstance(project)
            if (!names.isIdentifier(name) || name in setOf("var", "record", "yield", "sealed", "permits")) {
                return reject(McpRefactoringErrorCode.INVALID_NEW_NAME, "'$name' is not a valid Java class name.")
            }
            val destination = "${file.packageName}.$name"
            if (JavaPsiFacade.getInstance(project).findClass(destination, GlobalSearchScope.allScope(project)) != null ||
                directory.hasTargetFile(name)
            ) {
                return reject(McpRefactoringErrorCode.REFACTORING_CONFLICT, "'$destination' already exists. Choose a different newClassName.")
            }
            try {
                directories.checkCreateClass(directory, name)
            } catch (e: IncorrectOperationException) {
                return reject(McpRefactoringErrorCode.UNSUPPORTED_DESTINATION, e.message ?: "Cannot create '$destination'.")
            }

            if (inner.hasModifierProperty(PsiModifier.STATIC)) {
                if (parameter != null) {
                    return reject(McpRefactoringErrorCode.INVALID_PARAMETER_NAME, "Omit outerParameterName for a static nested class.")
                }
            } else {
                if (parameter == null || !names.isIdentifier(parameter)) {
                    return reject(McpRefactoringErrorCode.INVALID_PARAMETER_NAME, "Provide outerParameterName for the enclosing instance.")
                }
                if (outer.hasTypeParameters()) {
                    return reject(McpRefactoringErrorCode.UNSUPPORTED_TARGET, "A generic enclosing instance would lose its type parameters.")
                }
                if (delegatesToConstructor(inner)) {
                    return reject(McpRefactoringErrorCode.UNSUPPORTED_TARGET, "IntelliJ does not forward the enclosing instance in this(...) calls.")
                }
                if (hasEarlyInitialization(inner)) {
                    return reject(
                        McpRefactoringErrorCode.UNSUPPORTED_TARGET,
                        "Instance initializers run before IntelliJ's generated constructor assigns the enclosing instance.",
                    )
                }
                if (shadowsVariable(inner, parameter)) {
                    return reject(McpRefactoringErrorCode.REFACTORING_CONFLICT, "Choose an outerParameterName that does not shadow a variable or field.")
                }
            }
            return NestedClassMove(inner, directory, name, destination, parameter)
        }

        private fun delegatesToConstructor(inner: PsiClass) = inner.constructors.any { constructor ->
            constructor.body?.statements?.any { statement ->
                val expression = (statement as? PsiExpressionStatement)?.expression as? PsiMethodCallExpression
                expression?.methodExpression?.referenceName == "this"
            } == true
        }

        // An initializer can call a method that uses Outer.this even when the initializer never names it.
        private fun hasEarlyInitialization(inner: PsiClass): Boolean =
            inner.initializers.any { !it.hasModifierProperty(PsiModifier.STATIC) } ||
                inner.fields.any { field ->
                    val value = field.initializer
                    !field.hasModifierProperty(PsiModifier.STATIC) && value != null &&
                        value !is PsiLiteralExpression && !PsiUtil.isConstantExpression(value)
                }

        // The processor derives its field from the parameter using the project's Java naming policy.
        private fun shadowsVariable(inner: PsiClass, parameter: String): Boolean {
            val style = JavaCodeStyleManager.getInstance(inner.project)
            val property = style.variableNameToPropertyName(parameter, VariableKind.PARAMETER)
            val field = style.propertyNameToVariableName(property, VariableKind.FIELD)
            return inner.findFieldByName(field, true) != null ||
                PsiTreeUtil.findChildrenOfType(inner, PsiVariable::class.java).any { it.name == parameter || it.name == field } ||
                PsiTreeUtil.findChildrenOfType(inner, PsiReferenceExpression::class.java).any {
                    !it.isQualified && (it.referenceName == parameter || it.referenceName == field) && it.resolve() is PsiVariable
                }
        }
    }
}

private fun PsiDirectory.hasTargetFile(name: String): Boolean =
    virtualFile.findChild("$name.java") != null ||
        Files.exists(virtualFile.toNioPath().resolve("$name.java"), LinkOption.NOFOLLOW_LINKS)
