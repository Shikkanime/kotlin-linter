package devtools.linter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class KotlinLinterPluginTest {
    @TempDir
    lateinit var projectDir: Path

    private fun setupProject(maxComplexity: Int = 15, maxLength: Int = 110) {
        projectDir.resolve("settings.gradle.kts")
            .writeText(
                """
                rootProject.name = "sample"
                """.trimIndent()
            )
        projectDir.resolve("build.gradle.kts")
            .writeText(
            """
            plugins {
                id("kotlin-linter")
            }

            kotlinLinter {
                complexity {
                    maxComplexity.set($maxComplexity)
                }
                lineLength {
                    maxLength.set($maxLength)
                }
                conventions {
                    forbid(
                        id = "no-legacy-api",
                        pattern = "LegacyApi.call",
                        message = "Use NewApi instead."
                    )
                }
            }
            """.trimIndent()
        )
    }

    @Test
    @DisplayName("lintKotlin passes on clean files and reuses configuration cache")
    fun `lintKotlin passes on clean files and reuses configuration cache`() {
        setupProject(maxComplexity = 5, maxLength = 80)
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Clean.kt")
            .writeText(
            """
            package sample

            /**
             * Classifies an integer as positive or non-positive.
             *
             * @param x Value to classify.
             * @return Classification label.
             * @see [main]
             */
            fun clean(x: Int): String =
                if (x > 0)
                    "pos"
                else
                    "non-pos"

            /**
             * Application entrypoint.
             *
             * @see [clean]
             */
            fun main() {
                println(clean(1))
            }
            """.trimIndent()
        )

        val first = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("lintKotlin", "--all", "--configuration-cache")
            .build()

        assertEquals(TaskOutcome.SUCCESS, first.task(":lintKotlin")?.outcome)
        assertTrue(first.output.contains("OK: 0 violations in 3 file(s)"))
        assertTrue(first.output.contains("clean = 2 [OK, limit 5]"))

        val second = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("lintKotlin", "--all", "--configuration-cache")
            .build()

        assertEquals(TaskOutcome.SUCCESS, second.task(":lintKotlin")?.outcome)
        assertTrue(second.output.contains("Reusing configuration cache."))
    }

    @Test
    @DisplayName("checkComplexity fails on violation with explain output")
    fun `checkComplexity fails on violation with explain output`() {
        setupProject(maxComplexity = 2)
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Complex.kt")
            .writeText(
            """
            fun nested(a: Boolean, b: Boolean): Int {
                if (a) {
                    if (b) return 1
                }
                return 0
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkComplexity", "--paths=src/main/kotlin/Complex.kt", "--explain")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, result.task(":checkComplexity")?.outcome)
        assertTrue(result.output.contains("src/main/kotlin/Complex.kt:1: nested = 3 [OVER, limit 2]"))
        assertTrue(result.output.contains("L3: +2 if (+1 + 1 nesting)"))
    }

    @Test
    @DisplayName("checkLineLength flags long code lines and supports count-only and json")
    fun `checkLineLength flags long code lines and supports count-only and json`() {
        setupProject(maxLength = 30)
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("LongLine.kt")
            .writeText(
            """
            // ${"c".repeat(80)}
            val tooLong = "${"x".repeat(40)}"
            """.trimIndent()
        )

        val failed = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkLineLength", "--paths=src/main/kotlin/LongLine.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, failed.task(":checkLineLength")?.outcome)
        assertTrue(failed.output.contains("src/main/kotlin/LongLine.kt:2:"))

        val jsonResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments(
                "-q",
                "checkLineLength",
                "--paths=src/main/kotlin/LongLine.kt",
                "--json",
                "--no-fail"
            )
            .build()

        assertEquals(TaskOutcome.SUCCESS, jsonResult.task(":checkLineLength")?.outcome)
        assertTrue(jsonResult.output.contains("\"maxLength\": 30"))
        assertTrue(jsonResult.output.contains("\"violationCount\": 1"))
    }

    @Test
    @DisplayName("lintKotlin emits combined json with no-fail")
    fun `lintKotlin emits combined json with no-fail`() {
        setupProject(maxComplexity = 2, maxLength = 30)
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Both.kt")
            .writeText(
            """
            fun nested(a: Boolean, b: Boolean): String {
                if (a) {
                    if (b) return "${"x".repeat(35)}"
                }
                return "ok"
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments(
                "-q",
                "lintKotlin",
                "--paths=src/main/kotlin/Both.kt",
                "--json",
                "--no-fail"
            )
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":lintKotlin")?.outcome)
        assertTrue(result.output.contains("\"complexity\""))
        assertTrue(result.output.contains("\"lineLength\""))
        assertTrue(result.output.contains("\"unusedImports\""))
        assertTrue(result.output.contains("\"unusedFunctions\""))
        assertTrue(result.output.contains("\"kdoc\""))
        assertTrue(result.output.contains("\"constantOrder\""))
        assertTrue(result.output.contains("\"nestedClassOrder\""))
        assertTrue(result.output.contains("\"style\""))
        assertTrue(result.output.contains("\"conventions\""))
        assertTrue(result.output.contains("\"violationCount\": 1"))
    }

    @Test
    @DisplayName("checkUnusedImports and checkUnusedFunctions detect dead code")
    fun `checkUnusedImports and checkUnusedFunctions detect dead code`() {
        setupProject()
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Dead.kt")
            .writeText(
            """
            import java.util.UUID

            class Dead {
                private fun unusedHelper(): Int = 1
            }
            """.trimIndent()
        )

        val importsResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkUnusedImports", "--paths=src/main/kotlin/Dead.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, importsResult.task(":checkUnusedImports")?.outcome)
        assertTrue(importsResult.output.contains("unused import java.util.UUID"))

        val functionsResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkUnusedFunctions", "--paths=src/main/kotlin/Dead.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, functionsResult.task(":checkUnusedFunctions")?.outcome)
        assertTrue(functionsResult.output.contains("unused private function Dead.unusedHelper"))
    }

    @Test
    @DisplayName("checkKDoc and checkConstantOrder fail on guideline violations")
    fun `checkKDoc and checkConstantOrder fail on guideline violations`() {
        setupProject()
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Violations.kt")
            .writeText(
            """
            class Violations {
                fun undocumented(x: Int): Int = x

                companion object {
                    const val LATE_CONST = 1
                }
            }
            """.trimIndent()
        )

        val kdocResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkKDoc", "--paths=src/main/kotlin/Violations.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, kdocResult.task(":checkKDoc")?.outcome)
        assertTrue(kdocResult.output.contains("Violations.undocumented (missing KDoc)"))

        val orderResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkConstantOrder", "--paths=src/main/kotlin/Violations.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, orderResult.task(":checkConstantOrder")?.outcome)
        assertTrue(
            orderResult.output.contains(
                "constant 'companion object' must be placed at the start of Violations"
            )
        )
    }

    @Test
    @DisplayName("checkNestedClassOrder checkStyle and checkConventions fail on guideline violations")
    fun `checkNestedClassOrder checkStyle and checkConventions fail on violations`() {
        setupProject()
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("GuidelineBreach.kt")
            .writeText(
            """
            class GuidelineBreach {
                fun inlineBody() = if (true) 1 else 2

                fun callLegacy(items: List<String>, raw: String) {
                    if (items.isNotEmpty()) {
                        println(items.size)
                    }
                    items.map { it.length }
                        .also { raw.trim().lowercase() }
                    LegacyApi.call()
                }

                data class LateNested(val x: Int)
            }
            """.trimIndent()
        )

        val nestedResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkNestedClassOrder", "--paths=src/main/kotlin/GuidelineBreach.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, nestedResult.task(":checkNestedClassOrder")?.outcome)
        assertTrue(
            nestedResult.output.contains(
                "nested class 'LateNested' must be placed at the start of GuidelineBreach"
            )
        )

        val styleResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkStyle", "--paths=src/main/kotlin/GuidelineBreach.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, styleResult.task(":checkStyle")?.outcome)
        assertTrue(styleResult.output.contains("[explicit-return-type]"))
        assertTrue(styleResult.output.contains("[expression-body-newline]"))
        assertTrue(styleResult.output.contains("[if-else-layout]"))
        assertTrue(styleResult.output.contains("[if-else-braces]"))
        assertTrue(styleResult.output.contains("[method-reference]"))
        assertTrue(styleResult.output.contains("[chained-call-newline]"))

        val conventionsResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("checkConventions", "--paths=src/main/kotlin/GuidelineBreach.kt")
            .buildAndFail()

        assertEquals(TaskOutcome.FAILED, conventionsResult.task(":checkConventions")?.outcome)
        assertTrue(conventionsResult.output.contains("[missing-package]"))
        assertTrue(conventionsResult.output.contains("[no-legacy-api]"))
    }

    @Test
    @DisplayName("lintKotlin supports format summary compact-json rules and max-files")
    fun `lintKotlin supports output format summary rules and max-files flags`() {
        setupProject()
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Alpha.kt")
            .writeText(
                """
                package sample

                class Alpha {
                    /**
                     * Sample method.
                     *
                     * @param items Input strings.
                     * @return Lengths list.
                     * @see [Alpha]
                     */
                    fun compute(items: List<String>): List<Int> =
                        items.map { it.length }
                }
                """.trimIndent()
            )
        srcDir.resolve("Beta.kt")
            .writeText(
                """
                package sample

                class Beta {
                    /**
                     * Sample method.
                     *
                     * @param items Input strings.
                     * @return Filtered list.
                     * @see [Beta]
                     */
                    fun inspect(items: List<String>): List<Int> =
                        items.map { it.length }
                }

                /**
                 * Exercises Alpha and Beta entrypoints.
                 *
                 * @see [Alpha]
                 */
                fun main() {
                    Alpha()
                        .compute(listOf("a"))
                    Beta()
                        .inspect(listOf("b"))
                }
                """.trimIndent()
            )

        val groupedResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin", "--no-fail")
            .build()
        assertTrue(groupedResult.output.contains("SUMMARY: 2 violation(s) in 2/4 file(s)"))
        assertTrue(groupedResult.output.contains("src/main/kotlin/Alpha.kt"))
        assertTrue(groupedResult.output.contains("L12 method-reference: Type::length"))

        val summaryResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin", "--summary", "--max-files=1", "--no-fail")
            .build()
        assertTrue(summaryResult.output.contains("method-reference: 2"))
        assertTrue(summaryResult.output.contains("Top files:"))
        assertTrue(summaryResult.output.contains("... and 1 more file(s)"))

        val compactJsonResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin", "--format=compact-json", "--no-fail")
            .build()
        val compactTrimmed = compactJsonResult.output.trim()
        assertTrue(compactTrimmed.startsWith("{\"analyzedFiles\":4"))
        assertTrue(compactJsonResult.output.contains("\"method-reference\":[[12,\"Type::length\"]]"))

        val flatResult = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin", "--format=flat", "--no-fail")
            .build()
        assertTrue(flatResult.output.contains("0 code line(s) over 110 characters"))

        val cleanFilteredRule = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin", "--rules=kdoc")
            .build()
        assertEquals(TaskOutcome.SUCCESS, cleanFilteredRule.task(":lintKotlin")?.outcome)
        assertTrue(cleanFilteredRule.output.contains("OK: 0 violations in 4 file(s)"))
    }

    @Test
    @DisplayName("lintKotlin excludes nested tools/kotlin-linter submodule directory by default")
    fun `lintKotlin excludes nested tools_kotlin-linter submodule directory by default`() {
        setupProject()
        val srcDir = projectDir.resolve("src/main/kotlin")
            .createDirectories()
        srcDir.resolve("Main.kt")
            .writeText(
                """
                package sample

                /**
                 * Application entrypoint.
                 *
                 * @see [MainKt]
                 */
                fun main() {
                    println("ok")
                }
                """.trimIndent()
            )
        val submoduleSrc = projectDir.resolve("tools/kotlin-linter/src/main/kotlin")
            .createDirectories()
        submoduleSrc.resolve("BadSubmoduleFile.kt")
            .writeText("fun missingPackageAndDocs() = if (true) { 1 } else { 2 }\n")

        val result = GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withPluginClasspath()
            .withArguments("-q", "lintKotlin")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":lintKotlin")?.outcome)
        assertTrue(result.output.contains("OK: 0 violations in 3 file(s)"))
    }
}
