package com.example.airefactoring.mcp

import kotlinx.coroutines.runInterruptible
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object GradleRefactoringFormatter {
    const val TASK = "format"
    val wrapperName = if (System.getProperty("os.name").startsWith("Windows")) "gradlew.bat" else "gradlew"

    sealed interface Outcome {
        data object Success : Outcome
        data object MissingTask : Outcome
        data class Failure(val detail: String) : Outcome
    }

    suspend fun run(root: Path): Outcome {
        val wrapper = root.resolve(wrapperName)
        check(Files.isRegularFile(wrapper, NOFOLLOW_LINKS) && Files.isExecutable(wrapper)) {
            "The tracked Gradle wrapper must be an executable regular file: $wrapper."
        }
        val output = Files.createTempFile("java-refactoring-format-", ".log")
        try {
            val process = ProcessBuilder(wrapper.toString(), TASK).directory(root.toFile())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start()
            try {
                process.outputStream.close()
                if (!runInterruptible { process.waitFor(15, TimeUnit.MINUTES) }) return Outcome.Failure("Gradle $TASK timed out after 15 minutes.")
                val exit = process.exitValue()
                if (exit == 0) return Outcome.Success
                val tail = outputTail(output)
                if (exit == 1 && reportsMissingTask(tail)) return Outcome.MissingTask
                return Outcome.Failure("Gradle $TASK failed (exit $exit): $tail")
            } finally {
                if (process.isAlive) {
                    // Closing the Gradle client cancels its build while leaving a shared daemon available.
                    process.destroy()
                    if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
                }
            }
        } finally {
            Files.deleteIfExists(output)
        }
    }

    private fun reportsMissingTask(output: String): Boolean {
        // Gradle 9 can prefix the missing-task diagnostic with a selection heading. Match the
        // entire top-level cause so failures inside a plugin, formatter, or dependent task stay visible.
        val cause = output.replace("\r\n", "\n")
            .substringAfterLast("FAILURE: Build failed with an exception.\n\n* What went wrong:\n", "")
            .substringBefore("\n\n* Try:")
            .trim()
        return Regex("""(?:(?:Selection failed|No matches)\n[ \t]*)?Task 'format' not found in root project '.+'(?: and its subprojects)?\.(?: Some candidates are: '.+'\.)?""").matches(cause)
    }

    private fun outputTail(path: Path): String = RandomAccessFile(path.toFile(), "r").use { log ->
        val tail = ByteArray(minOf(log.length(), 8192).toInt())
        log.seek(log.length() - tail.size)
        log.readFully(tail)
        tail.toString(Charsets.UTF_8).trim()
    }
}
