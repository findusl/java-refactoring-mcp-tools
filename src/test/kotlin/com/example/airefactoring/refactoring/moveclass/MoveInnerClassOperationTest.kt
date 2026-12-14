package com.example.airefactoring.refactoring.moveclass

import com.example.airefactoring.mcp.JavaRefactoringGitGuard
import com.example.airefactoring.mcp.McpRefactoringErrorCode
import com.example.airefactoring.mcp.McpRefactoringResult
import com.example.airefactoring.refactoring.NativeRefactoringDocumentPersistence
import com.example.airefactoring.refactoring.SourceRange
import com.example.airefactoring.refactoring.runExecutorOffEdt
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import java.io.ByteArrayOutputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider

class MoveInnerClassOperationTest : LightJavaCodeInsightFixtureTestCase() {
    private lateinit var root: Path
    private lateinit var baseline: String
    private val source = "shop/Order.java"
    private val caller = "shop/Client.java"
    private val descriptor = object : ProjectDescriptor(LanguageLevel.JDK_21) {
        override fun createDirForSources(module: Module) = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(
            Files.createDirectories(Path.of(module.project.basePath!!)),
        )!!
    }

    override fun getProjectDescriptor(): LightProjectDescriptor = descriptor

    override fun setUp() {
        super.setUp()
        root = Path.of(project.basePath!!).toRealPath()
        Files.createDirectories(root.resolve("shop"))
        Files.writeString(root.resolve(".gitignore"), ".idea/\n*.iml\n*.ipr\n*.iws\n")
        git("init", "--quiet", "-b", "main")
        git("config", "user.name", "Fixture")
        git("config", "user.email", "fixture@example.org")
        git("config", "commit.gpgSign", "false")
    }

    override fun tearDown() {
        try {
            listOf(".git", ".gitignore", "shop").forEach { root.resolve(it).toFile().deleteRecursively() }
        } finally {
            super.tearDown()
        }
    }

    fun testStaticClassWithRenameImportsCrossFileUsagesAndUndo() {
        seed(
            """public static final class Price {
                   public int amount() { return 12; }
               }
               Price price() { return new Price(); }""",
            "Price p = new Price(); return p.amount() + new Order().price().amount();",
            "import shop.Order.Price;",
        )
        val result = verifyMove("OrderPrice", null, 24)
        assertNull(result.classParameterName)
        assertFalse(read(caller).contains("Order.Price"))
        assertTrue(read(caller).contains("new OrderPrice()"))
        assertFalse(read("shop/OrderPrice.java").contains("static final class"))
        undoAndVerify("OrderPrice")
    }

    fun testNonStaticPassesEnclosingInstanceForBothQualifiedAndImplicitConstruction() {
        seed(
            """int amount = 9;
               public class Price {
                   final int adjustment;
                   public Price(int adjustment) { this.adjustment = adjustment; }
                   public int value() { return Order.this.amount + adjustment; }
               }
               Price price() { return new Price(2); }""",
            """Order o = new Order();
               Order.Price p = o.new Price(1);
               o.amount = 10;
               return p.value() + o.price().value();""",
        )
        val result = verifyMove("Price", "order", 23)
        assertEquals("order", result.classParameterName)
        assertTrue(read(caller), read(caller).contains("new Price(o, 1)"))
        assertTrue(read(source), read(source).contains("new Price(this, 2)"))
        undoAndVerify("Price")
    }

    fun testImplicitConstructorAndUnqualifiedOuterMethod() {
        seed(
            """int subtotal() { return 4; }
               class Price { int total() { return subtotal() * 2; } }
               int due() { return new Price().total(); }""",
            "return new Order().due();",
        )
        verifyMove("Price", "order", 8)
        undoAndVerify("Price")
    }

    fun testPrivateStaticNestedHelper() {
        seed(
            """private static final class Price { int total() { return 7; } }
               int due() { return new Price().total(); }""",
            "return new Order().due();",
        )
        verifyMove("Price", null, 7)
        assertFalse(read("shop/Price.java").contains("private"))
        undoAndVerify("Price")
    }

    fun testRejectsChainedConstructorThatWouldDropEnclosingArgument() {
        seed(
            """int amount = 8;
               class Price {
                   int total;
                   Price() { this(3); }
                   Price(int n) { total = amount + n; }
               }
               int due() { return new Price().total; }""",
            "return new Order().due();",
        )
        assertEquals(11, compileAndRun())
        val result = refuse(McpRefactoringErrorCode.UNSUPPORTED_TARGET, parameter = "order")
        assertTrue(result.message!!.contains("this(...)"))
    }

    fun testRejectsInstanceInitializerThatWouldReadNullOuterViaMethod() {
        seed(
            """int amount = 8;
               class Price {
                   int total = initial();
                   int initial() { return amount; }
               }
               int due() { return new Price().total; }""",
            "return new Order().due();",
        )
        assertEquals(8, compileAndRun())
        val result = refuse(McpRefactoringErrorCode.UNSUPPORTED_TARGET, parameter = "order")
        assertTrue(result.message!!.contains("initializers"))
    }

    fun testNestedRecord() {
        seed("public record Price(int amount) {}", "return new Order.Price(7).amount();")
        verifyMove("Price", null, 7)
        undoAndVerify("Price")
    }

    fun testInnerSubclassWithExplicitSuperCall() {
        seed(
            """int amount = 8;
               public class Price extends java.util.ArrayList<Integer> {
                   public Price() { super(2); add(amount); }
               }
               int first() { return new Price().get(0); }""",
            "return new Order().first();",
        )
        val result = verifyMove("Price", "order", 8)
        assertTrue(result.summary!!.contains("superclass constructor"))
        undoAndVerify("Price")
    }

    fun testStaticClassInsideGenericOuter() {
        seed(
            "public static class Price { public int value() { return 7; } }",
            "return new Order.Price().value();",
            typeParameters = "<T>",
        )
        verifyMove("Price", null, 7)
        undoAndVerify("Price")
    }

    fun testGenericOuterTypeCannotBeErased() {
        seed("class Price { T value; }", typeParameters = "<T>")
        refuse(McpRefactoringErrorCode.UNSUPPORTED_TARGET, parameter = "order")
    }

    fun testNestedEnum() {
        seed("public enum Price { NET, GROSS }", "return Order.Price.GROSS.ordinal();")
        verifyMove("Price", null, 1)
        undoAndVerify("Price")
    }

    fun testConstructorReference() {
        seed("class Price {} java.util.function.Supplier<Price> factory() { return Price::new; }")
        refuse(McpRefactoringErrorCode.UNSUPPORTED_USAGE, parameter = "order")
    }

    fun testPrivateOuterFieldIsANativeConflict() {
        seed("private int tax = 7; class Price { int value() { return tax; } }")
        val refusal = refuse(McpRefactoringErrorCode.REFACTORING_CONFLICT, parameter = "order")
        assertTrue(refusal.toJson(), refusal.message!!.contains("tax"))
    }

    fun testOuterUseOfPrivateNestedMemberIsANativeConflict() {
        seed("static class Price { private int tax = 7; } int due() { return new Price().tax; }")
        refuse(McpRefactoringErrorCode.REFACTORING_CONFLICT)
    }

    fun testCannotLoseNullCheckOnQualifiedConstruction() {
        seed("class Price {}",
            "Order o = null; Order.Price p = o.new Price(); return 1;")
        refuse(McpRefactoringErrorCode.UNSUPPORTED_USAGE, parameter = "order")
    }

    fun testRejectsWrongSelectionInvalidOrOccupiedNameAndSpuriousParameter() {
        seed("static class Price {}")
        refuse(McpRefactoringErrorCode.INVALID_RANGE, selection = "Pric")
        refuse(McpRefactoringErrorCode.UNSUPPORTED_TARGET, selection = "Order")
        refuse(McpRefactoringErrorCode.INVALID_NEW_NAME, name = "bad.name")
        refuse(McpRefactoringErrorCode.REFACTORING_CONFLICT, name = "Client")
        refuse(McpRefactoringErrorCode.INVALID_PARAMETER_NAME, parameter = "order")
    }

    fun testRequiresDistinctParameterForInnerClass() {
        seed("class Price { int owner; Price(int amount) {} }")
        refuse(McpRefactoringErrorCode.INVALID_PARAMETER_NAME)
        refuse(McpRefactoringErrorCode.INVALID_PARAMETER_NAME, parameter = "class")
        refuse(McpRefactoringErrorCode.REFACTORING_CONFLICT, parameter = "owner")
        refuse(McpRefactoringErrorCode.REFACTORING_CONFLICT, parameter = "amount")
    }

    private fun seed(body: String, calls: String = "return 0;", imports: String = "", typeParameters: String = "") {
        Files.writeString(root.resolve(source), "package shop;\npublic class Order$typeParameters {\n$body\n}\n")
        Files.writeString(root.resolve(caller), "package shop;\n$imports\npublic class Client { public static int run() { $calls } }\n")
        git("add", ".gitignore", source, caller)
        git("commit", "--quiet", "-m", "Fixture")
        baseline = git("rev-parse", "HEAD")
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!.refresh(false, true)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    private fun verifyMove(name: String, parameter: String?, expected: Int): McpRefactoringResult {
        assertEquals(expected, compileAndRun())
        val result = move("Price", name.takeUnless { it == "Price" }, parameter)
        assertTrue(result.toJson(), result.ok)
        assertEquals("java_move_class", result.operation)
        assertEquals("shop", result.targetPackage)
        assertEquals("shop.Order.Price", result.sourceClass)
        assertEquals("shop.$name", result.createdClass)
        assertEquals(result.gitCommitSha, git("rev-parse", "HEAD"))
        assertEquals(baseline, git("rev-parse", "HEAD^"))
        assertTrue(git("log", "-1", "--format=%B").contains("Refactoring-Tool: java_move_class"))
        assertEquals(git("diff", "--name-only", "HEAD^", "HEAD").lines(), result.changedPaths)
        assertEquals(result.changedPaths, result.affectedFiles)
        assertTrue(result.changedPaths!!.containsAll(listOf(source, "shop/$name.java")))
        assertEquals("", git("status", "--porcelain"))
        assertEquals(expected, compileAndRun())
        return result
    }

    private fun undoAndVerify(name: String) {
        val manager = UndoManager.getInstance(project)
        assertTrue(manager.isUndoAvailable(null))
        val previous = TestDialogManager.setTestDialog(TestDialog.OK)
        try {
            manager.undo(null)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        val files = listOf(source, caller).map { LocalFileSystem.getInstance().findFileByNioFile(root.resolve(it))!! }
        NativeRefactoringDocumentPersistence().persist(project, files)
        assertFalse(Files.exists(root.resolve("shop/$name.java")))
        assertEquals("", git("diff", baseline, "--", "shop"))
    }

    private fun refuse(
        code: McpRefactoringErrorCode,
        name: String? = null,
        parameter: String? = null,
        selection: String = "Price",
    ): McpRefactoringResult {
        val result = move(selection, name, parameter)
        assertFalse(result.toJson(), result.ok)
        assertEquals(result.toJson(), code, result.code)
        assertNull(result.gitCommitSha)
        assertEquals(baseline, git("rev-parse", "HEAD"))
        assertEquals("", git("status", "--porcelain"))
        return result
    }

    private fun move(selection: String, name: String?, parameter: String?): McpRefactoringResult {
        val lines = read(source).lines()
        val line = lines.indexOfFirst { it.contains(Regex("(class|enum|record) $selection")) }
        val column = lines[line].indexOf(selection) + 1
        val range = SourceRange(line + 1, column, line + 1, column + selection.length)
        val previous = TestDialogManager.setTestDialog { error("Unexpected dialog: $it") }
        try {
            return runExecutorOffEdt {
                val json = JavaRefactoringGitGuard.run(project, root.toString(), source, "java_move_class") {
                    MoveClassOperation().execute(project, source, range, "shop", name, parameter)
                }
                McpRefactoringResult.fromJson(json)
            }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun compileAndRun(): Int {
        val output = Files.createTempDirectory("move-inner-classes")
        try {
            val files = root.resolve("shop").toFile().listFiles()!!.filter { it.extension == "java" }
            val errors = ByteArrayOutputStream()
            val status = ToolProvider.getSystemJavaCompiler().run(
                null, null, errors, "-proc:none", "-d", output.toString(), *files.map { it.path }.toTypedArray(),
            )
            assertEquals(errors.toString(), 0, status)
            return URLClassLoader(arrayOf(output.toUri().toURL())).use {
                it.loadClass("shop.Client").getMethod("run").invoke(null) as Int
            }
        } finally {
            output.toFile().deleteRecursively()
        }
    }

    private fun read(path: String) = Files.readString(root.resolve(path))

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", root.toString(), *args)).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
        return output.trimEnd()
    }
}
