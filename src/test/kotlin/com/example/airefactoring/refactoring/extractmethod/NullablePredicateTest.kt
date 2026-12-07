package com.example.airefactoring.refactoring.extractmethod

import com.intellij.codeInsight.CodeInsightFrontbackUtil
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiExpression
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

class NullablePredicateTest : LightJavaCodeInsightFixtureTestCase() {
    private fun selection(body: String, annotation: String = "org.jspecify.annotations.Nullable"): PsiExpression {
        myFixture.addClass("package ${annotation.substringBeforeLast('.')}; " +
            "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface Nullable {}")
        myFixture.configureByText("Grace.java", """
            import $annotation;
            class Grace {
                boolean active() { return true; }
                int days() { return 5; }
                int graceDays(@Nullable Grace x, Grace other) {
                    __BODY__
                }
            }
        """.trimIndent().replace("__BODY__", body))
        val range = myFixture.editor.selectionModel
        return CodeInsightFrontbackUtil.findExpressionInRange(
            myFixture.file, range.selectionStart, range.selectionEnd,
        )!!
    }

    private fun checkSelection(expr: PsiExpression) =
        NullablePredicate.checkSelection(expr, myFixture.editor.document)

    fun testRetryRangeSelectsOnlyTheStateTestAcrossLines() {
        val expr = selection("if (<selection>x == null || /* 🔎 */ !x.\n active()</selection>) return 0; return x.days();")
        val range = checkSelection(expr)!!.suggestedRange!!
        val doc = myFixture.editor.document
        val start = doc.getLineStartOffset(range.startLine - 1) + range.startColumn - 1
        val end = doc.getLineStartOffset(range.endLine - 1) + range.endColumn - 1
        assertEquals("!x.\n active()", doc.text.substring(start, end))
        val retry = CodeInsightFrontbackUtil.findExpressionInRange(myFixture.file, start, end)!!
        assertNull(checkSelection(retry))
    }

    fun testLongerChainDoesNotSuggestAnIncompleteRange() {
        val expr = selection("if (<selection>x == null || !x.active() || x.days() == 0</selection>) return 0; return x.days();")
        assertNull(checkSelection(expr)!!.suggestedRange)
    }

    fun testEarlyReturnKeepsGuardVisible() {
        val expr = selection("if (<selection>x == null || !x.active()</selection>) return 0; return x.days();")
        assertTrue(checkSelection(expr)?.message?.contains("'x'") == true)
    }

    fun testPositiveGuardAndReversedOperands() {
        val expr = selection("if (<selection>null != x && x.active()</selection>) { return x.days(); } return 0;")
        assertNotNull(checkSelection(expr))
    }

    fun testFalseBranchUsesGuard() {
        val expr = selection("if (<selection>x == null || !x.active()</selection>) return 0; else return x.days();")
        assertNotNull(checkSelection(expr))
    }

    fun testUnrelatedReferenceDoesNotBlockExtraction() {
        val expr = selection("if (<selection>x == null || !x.active()</selection>) return 0; return other.days();")
        assertNull(checkSelection(expr))
    }

    fun testSelfContainedPredicateStillAcceptsNull() {
        val expr = selection("return <selection>x == null || !x.active()</selection> ? 0 : 1;")
        assertNull(checkSelection(expr))
        val result = extract(expr)
        assertFalse(result.contains("Removed"))
        assertTrue(myFixture.file.text, myFixture.file.text.contains("checkState(@Nullable Grace x)"))
    }

    fun testGuardRetainedAndHelperFixedInOneUndo() {
        val expr = selection("if (x == null || <selection>!x.active()</selection>) return 0; return x.days();")
        val original = myFixture.file.text
        assertNull(checkSelection(expr))
        val result = extract(expr)
        val text = myFixture.file.text
        assertTrue(text, result.contains("Removed"))
        assertTrue(text, text.contains("graceDays(@Nullable Grace x, Grace other)"))
        assertTrue(text, text.contains("x == null || checkState(x)"))
        assertTrue(text, text.contains("checkState(Grace x)"))
        val editor = FileEditorManager.getInstance(project).getSelectedEditor(myFixture.file.virtualFile)
        val undo = UndoManager.getInstance(project)
        assertTrue(undo.isUndoAvailable(editor))
        val previous = TestDialogManager.setTestDialog(TestDialog.OK)
        try {
            undo.undo(editor)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertEquals(original, myFixture.file.text)
    }

    fun testAndGuard() {
        val expr = selection("if (x != null && <selection>x.active()</selection>) return x.days(); return 0;",
            "org.jetbrains.annotations.Nullable")
        extract(expr)
        assertTrue(myFixture.file.text, myFixture.file.text.contains("checkState(Grace x)"))
    }

    fun testNoChangeWhenGuardProtectsAnotherVariable() {
        val expr = selection("if (other != null && <selection>(x == null || !x.active())</selection>) return 0; return 1;")
        assertNull(checkSelection(expr))
    }

    fun testInterveningStatementDoesNotHideGuardDependency() {
        val expr = selection("if (<selection>x == null || !x.active()</selection>) return 0; other.active(); return x.days();")
        assertNotNull(checkSelection(expr))
    }

    fun testRepeatedGuardDoesNotDependOnExtractedCheck() {
        val expr = selection("if (<selection>x == null || !x.active()</selection>) return 0; return x == null ? 0 : x.days();")
        assertNull(checkSelection(expr))
    }

    fun testNegationOutsideSelection() {
        val expr = selection("if (x == null || !<selection>x.active()</selection>) return 0; return x.days();")
        assertTrue(extract(expr).contains("Removed"))
        assertTrue(myFixture.file.text, myFixture.file.text.contains("x == null || !checkState(x)"))
    }

    fun testExistingAnnotationOnAnUnguardedParameterIsPreserved() {
        val expr = selection("if (other == null || <selection>(x == null || !x.active())</selection>) return 0; return 1;")
        assertFalse(extract(expr).contains("Removed"))
        assertTrue(myFixture.file.text, myFixture.file.text.contains("checkState(@Nullable Grace x)"))
    }

    private fun extract(expr: PsiExpression): String =
        IntellijExtractMethodExecutor().extract(project, myFixture.file, arrayOf(expr), "checkState")
}
