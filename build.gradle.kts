import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.gradle.api.tasks.Sync
import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.0"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    // The IDE provides kotlin-stdlib at runtime; bundling a second copy risks classloader
    // conflicts. Compile against it explicitly (gradle.properties sets
    // kotlin.stdlib.default.dependency=false) and keep it out of the packaged runtime below.
    compileOnly("org.jetbrains.kotlin:kotlin-stdlib:2.4.0")

    // IntelliJ Platform Gradle Plugin 2.x: platform + bundled plugins + test framework
    // are declared here as dependencies, not in a top-level `intellij {}` block.
    // IntelliJ IDEA 2025.3+ uses the unified IntelliJ IDEA distribution helper.
    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion").get())
        bundledPlugin("com.intellij.java")
        bundledPlugin("com.intellij.mcpServer")

        // Required for BasePlatformTestCase / LightJavaCodeInsightFixtureTestCase.
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Plugin.Java)
    }

    // The platform test framework runs on JUnit 4.
    testImplementation("junit:junit:4.13.2")
}

// Whatever transitive path pulls kotlin-stdlib in (serialization, the platform's collected
// module metadata), the packaged plugin must not bundle it: the IDE supplies the stdlib.
configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}

kotlin {
    // Single source of truth for the JDK used to compile: gradle.properties `javaVersion`.
    // `jvmToolchain(25)` compiles with JDK 25; the `jvmTarget` below pins the bytecode at Java
    // 21 because IntelliJ IDEA 2026.1 runs on JBR 21 and Kotlin 2.4's jvmTarget tops out at
    // JVM 24 — JDK 25 bytecode would neither compile (jvmTarget ceiling) nor load in the IDE.
    // Lower `javaVersion` there (e.g. 25 -> 21) to also drop the toolchain.
    jvmToolchain(providers.gradleProperty("javaVersion").get().toInt())
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

// Pin the bytecode target for every Kotlin compilation (main, test, and any additional source
// set). The IntelliJ Platform Gradle Plugin can otherwise default it to the toolchain's JDK.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

// Keep Java bytecode at Java 21 too, matching the Kotlin jvmTarget above. The `java` plugin
// defaults `compileJava` to the JDK 25 toolchain, which triggers the Kotlin/Java JVM-target
// check; pinning the Java release to 21 keeps the two tasks consistent.
tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    options.release.set(21)
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = providers.gradleProperty("pluginUntilBuild")
        }
    }

    // This plugin's architecture intentionally drives native refactoring processors headlessly,
    // which the verifier classifies as internal / override-only API usage (a roadmap-declared
    // risk, tracked in the verifier reports). Keep only the categories that genuinely block a
    // marketplace release as fatal; API-usage findings stay visible in the reports.
    pluginVerification {
        failureLevel.set(listOf(
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.COMPATIBILITY_WARNINGS,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.PLUGIN_STRUCTURE_WARNINGS,
            org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
        ))
        ides { current() }
    }

    // JetBrains Marketplace upload. Secrets are supplied per-invocation (CI or local shell),
    // never committed:
    //   export MARKETPLACE_TOKEN=...                       # marketplace.jetbrains.com publish token
    //   export MARKETPLACE_CERTIFICATE_CHAIN="$(cat chain.crt)"
    //   export MARKETPLACE_PRIVATE_KEY="$(cat key.pem)"
    //   export MARKETPLACE_PRIVATE_KEY_PASSWORD=...
    //   ./gradlew signPlugin publishPlugin
    publishing {
        token = providers.environmentVariable("MARKETPLACE_TOKEN")
    }
    signing {
        certificateChain = providers.environmentVariable("MARKETPLACE_CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("MARKETPLACE_PRIVATE_KEY")
        password = providers.environmentVariable("MARKETPLACE_PRIVATE_KEY_PASSWORD")
    }
}

tasks {
    test {
        useJUnit()
    }
}

// signPlugin silently SKIPS when the MARKETPLACE_* variables are absent, which used to let an
// unsigned zip pass for a signed one. Fail the build instead whenever signing was requested.
gradle.taskGraph.whenReady {
    if (allTasks.any { it.name == "signPlugin" }) {
        listOf(
            "MARKETPLACE_CERTIFICATE_CHAIN",
            "MARKETPLACE_PRIVATE_KEY",
            "MARKETPLACE_PRIVATE_KEY_PASSWORD",
        ).forEach { name ->
            check(providers.environmentVariable(name).isPresent) {
                "signPlugin was requested but $name is not set. Export the three MARKETPLACE_* " +
                    "variables from ~/.marketplace-certs (chain.crt, private.pem, password.txt) " +
                    "in this shell before running Gradle; see AGENTS.md 'Dual distribution channels'."
            }
        }
    }
}

val e2eFixtureSource = layout.projectDirectory.dir("src/test/testData/e2e/java-refactor-fixture")
val e2eWorkspace = layout.buildDirectory.dir("e2e-workspace")
val e2eSandbox = layout.buildDirectory.dir("e2e-sandbox")
val e2eMcpPort = providers.gradleProperty("e2eMcpPort").map(String::toInt).orElse(3001)
val e2eHeadless = providers.gradleProperty("e2eHeadless").map(String::toBoolean).orElse(false)

val demoProjectSource = layout.projectDirectory.dir("src/test/testData/e2e/demo-project")
val demoWorkspace = layout.buildDirectory.dir("demo-workspace")
val demoSandbox = layout.buildDirectory.dir("demo-sandbox")

fun seedFixtureCheckout(workspace: Directory) {
    for (wrapper in listOf("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties")) {
        val source = layout.projectDirectory.file(wrapper).asFile
        val destination = workspace.file(wrapper).asFile
        source.copyTo(destination)
        if (source.canExecute()) destination.setExecutable(true)
    }
    workspace.file(".gitignore").asFile.writeText(".idea/\n*.iml\n.gradle/\n.kotlin/\nbuild/\n")
    val baselineCommands = listOf(
        listOf("init", "--quiet", "-b", "main"),
        listOf("config", "user.name", "Java Refactoring Fixture"),
        listOf("config", "user.email", "refactoring-fixture@example.org"),
        listOf("config", "commit.gpgSign", "false"),
        listOf("add", "."),
        listOf("-c", "core.hooksPath=/dev/null", "commit", "--quiet", "-m", "Seed refactoring fixture"),
    )
    for (command in baselineCommands) {
        providers.exec {
            workingDir(workspace.asFile)
            commandLine(listOf("git") + command)
        }.result.get().assertNormalExitValue()
    }
}

val prepareE2eFixture = tasks.register<Sync>("prepareE2eFixture") {
    group = "verification"
    description = "Resets the disposable Java project used by real IDEA MCP acceptance."
    outputs.upToDateWhen { false }
    doFirst {
        delete(e2eWorkspace)
    }
    from(e2eFixtureSource)
    into(e2eWorkspace)
    includeEmptyDirs = false
    doLast { seedFixtureCheckout(e2eWorkspace.get()) }
}

val runE2eIde = intellijPlatformTesting.runIde.register("runE2eIde") {
    sandboxDirectory.set(e2eSandbox)

    prepareSandboxTask {
        doFirst {
            // The fixture path is stable across runs. Remove persisted project-model/editor caches
            // before IDEA opens it again, otherwise it can retain an old in-memory document while
            // `prepareE2eFixture` has already replaced the file on disk.
            delete(
                e2eSandbox.get().dir("config_runE2eIde").asFile,
                e2eSandbox.get().dir("system_runE2eIde").asFile,
                e2eSandbox.get().dir("log_runE2eIde").asFile,
            )
        }
        doLast {
            val optionsDirectory = sandboxConfigDirectory.get().asFile.resolve("options")
            optionsDirectory.mkdirs()
            optionsDirectory.resolve("mcpServer.xml").writeText(
                """
                <application>
                  <component name="McpServerSettings">
                    <option name="enableMcpServer" value="true" />
                    <option name="mcpServerPort" value="${e2eMcpPort.get()}" />
                  </component>
                </application>
                """.trimIndent(),
            )
            optionsDirectory.resolve("trusted-paths.xml").writeText(
                """
                <application>
                  <component name="Trusted.Paths">
                    <option name="TRUSTED_PROJECT_PATHS">
                      <map>
                        <entry key="${e2eWorkspace.get().asFile.absolutePath}" value="true" />
                      </map>
                    </option>
                  </component>
                </application>
                """.trimIndent(),
            )
            optionsDirectory.resolve("registry.xml").writeText(
                """
                <application>
                  <component name="Registry">
                    <entry key="ide.experimental.ui.onboarding" value="false" />
                  </component>
                </application>
                """.trimIndent(),
            )
        }
    }

    task {
        group = "verification"
        description = "Launches the disposable Java project in an MCP-enabled IDEA E2E sandbox."
        dependsOn(prepareE2eFixture)
        if (e2eHeadless.get()) {
            args("mcpServer", "--project=${e2eWorkspace.get().asFile.absolutePath}", "--port=${e2eMcpPort.get()}", "--invocation-mode=direct", "--allowed-tools=*")
        } else {
            args(e2eWorkspace.get().asFile.absolutePath)
        }
        jvmArgumentProviders += CommandLineArgumentProvider {
            listOf(
                "-Didea.trust.all.projects=true",
                "-Dide.experimental.ui.onboarding=false",
                "-Djb.consents.confirmation.enabled=false",
                "-Djb.privacy.policy.text=<!--999.999-->",
            )
        }
    }
}

val prepareDemoProject = tasks.register<Sync>("prepareDemoProject") {
    group = "verification"
    description = "Resets the disposable demo project used for agent-driven refactoring experiments."
    outputs.upToDateWhen { false }
    doFirst {
        delete(demoWorkspace)
    }
    from(demoProjectSource)
    into(demoWorkspace)
    includeEmptyDirs = false
    doLast { seedFixtureCheckout(demoWorkspace.get()) }
}

val runDemoIde = intellijPlatformTesting.runIde.register("runDemoIde") {
    sandboxDirectory.set(demoSandbox)

    prepareSandboxTask {
        doFirst {
            delete(
                demoSandbox.get().dir("config_runDemoIde").asFile,
                demoSandbox.get().dir("system_runDemoIde").asFile,
                demoSandbox.get().dir("log_runDemoIde").asFile,
            )
        }
        doLast {
            val optionsDirectory = sandboxConfigDirectory.get().asFile.resolve("options")
            optionsDirectory.mkdirs()
            optionsDirectory.resolve("mcpServer.xml").writeText(
                """
                <application>
                  <component name="McpServerSettings">
                    <option name="enableMcpServer" value="true" />
                    <option name="mcpServerPort" value="${e2eMcpPort.get()}" />
                  </component>
                </application>
                """.trimIndent(),
            )
            optionsDirectory.resolve("trusted-paths.xml").writeText(
                """
                <application>
                  <component name="Trusted.Paths">
                    <option name="TRUSTED_PROJECT_PATHS">
                      <map>
                        <entry key="${demoWorkspace.get().asFile.absolutePath}" value="true" />
                      </map>
                    </option>
                  </component>
                </application>
                """.trimIndent(),
            )
            optionsDirectory.resolve("registry.xml").writeText(
                """
                <application>
                  <component name="Registry">
                    <entry key="ide.experimental.ui.onboarding" value="false" />
                  </component>
                </application>
                """.trimIndent(),
            )
        }
    }

    task {
        group = "verification"
        description = "Launches the demo project in an MCP-enabled IDEA sandbox for agent-driven refactoring."
        dependsOn(prepareDemoProject)
        args(demoWorkspace.get().asFile.absolutePath)
        jvmArgumentProviders += CommandLineArgumentProvider {
            listOf(
                "-Didea.trust.all.projects=true",
                "-Dide.experimental.ui.onboarding=false",
                "-Djb.consents.confirmation.enabled=false",
            )
        }
    }
}
