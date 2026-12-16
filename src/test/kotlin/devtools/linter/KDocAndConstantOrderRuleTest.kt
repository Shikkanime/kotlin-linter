package devtools.linter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class KDocAndConstantOrderRuleTest {
    @TempDir
    lateinit var workspaceDir: Path

    @Test
    @DisplayName("validates complete KDoc on non-override functions and exempts overrides and tests")
    fun `validates complete KDoc on non-override functions and exempts overrides and tests`() {
        val dir = workspaceDir.resolve("kdoc-check")
            .createDirectories()
        dir.resolve("Service.kt")
            .writeText(
            """
            package demo

            interface Contract {
                /**
                 * Contract method.
                 *
                 * @param value Input value.
                 * @return Transformed value.
                 */
                fun run(value: Int): Int
            }

            class Service : Contract {
                override fun run(value: Int): Int =
                    value

                /**
                 * Complete helper documentation.
                 *
                 * @param a First operand.
                 * @param b Second operand.
                 * @return Sum of operands.
                 */
                private fun documented(a: Int, b: Int = 1): Int =
                    a + b

                fun missingAll(x: Int): Int =
                    x

                /**
                 * Partial documentation missing one param.
                 *
                 * @param a First value.
                 * @return Computed result.
                 */
                fun partial(a: Int, b: String): Int =
                    a + b.length

                @Test
                fun testFunctionsAreExempt() {}

                @Suppress("MissingKDoc")
                fun suppressedFunction() {}
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(kdocEnabled = true)
        )

        assertEquals(2, summary.kdocViolations.size)
        val byName = summary.kdocViolations.associate { it.name to it.missing }
        assertEquals(listOf("missing KDoc"), byName["Service.missingAll"])
        assertEquals(listOf("missing @param b"), byName["Service.partial"])
    }

    @Test
    @DisplayName("exempts Unit and main from @return while forbidding @see tags everywhere")
    fun `exempts Unit and main from return tag while forbidding see tags everywhere`() {
        val dir = workspaceDir.resolve("kdoc-unit-see")
            .createDirectories()
        dir.resolve("Sample.kt")
            .writeText(
            """
            package demo

            /**
             * Sample class carrying a forbidden see tag.
             *
             * @see [notifyUser]
             */
            class Holder {
                /**
                 * Override carrying a forbidden see tag.
                 *
                 * @see [notifyUser]
                 */
                override fun toString(): String =
                    "Holder"
            }

            /**
             * Application entrypoint.
             */
            fun main() {
                notifyUser("ok")
            }

            /**
             * Sends a notification without needing an explicit return tag.
             *
             * @param message Message to emit.
             */
            fun notifyUser(message: String) {
                println(message)
            }

            /**
             * Explicit Unit return also needs no return tag.
             */
            fun explicitUnit(): Unit =
                println("ok")

            /**
             * Nullable Unit return is not Unit and still requires a return tag.
             */
            fun nullableUnit(): Unit? =
                null

            /**
             * Function carrying forbidden see tag must be flagged.
             *
             * @param x Input number.
             * @return Doubled number.
             * @see [main]
             */
            fun hasForbiddenSee(x: Int): Int =
                x * 2
            """.trimIndent()
        )

        val defaultSummary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(kdocEnabled = true)
        )
        val defaultMap = defaultSummary.kdocViolations.associate { it.name to it.missing }
        assertEquals(4, defaultSummary.kdocViolations.size)
        assertEquals(listOf("forbidden @see tag"), defaultMap["Holder"])
        assertEquals(listOf("forbidden @see tag"), defaultMap["Holder.toString"])
        assertEquals(listOf("missing @return"), defaultMap["nullableUnit"])
        assertEquals(listOf("forbidden @see tag"), defaultMap["hasForbiddenSee"])

        val allowSeeSummary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    kdocEnabled = true,
                    kdocForbidSee = false
                )
        )
        val allowSeeMap = allowSeeSummary.kdocViolations.associate { it.name to it.missing }
        assertEquals(1, allowSeeSummary.kdocViolations.size)
        assertEquals(listOf("missing @return"), allowSeeMap["nullableUnit"])

        val strictSummary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    kdocEnabled = true,
                    kdocRequireReturnForUnit = true
                )
        )
        val strictMap = strictSummary.kdocViolations.associate { it.name to it.missing }
        assertTrue("missing @return" in strictMap["notifyUser"].orEmpty())
        assertTrue("missing @return" in strictMap["explicitUnit"].orEmpty())
    }

    @Test
    @DisplayName("forbids KDoc on properties constants enum entries constructor properties and locals")
    fun `forbids KDoc on properties constants enum entries constructor properties and locals`() {
        val dir = workspaceDir.resolve("forbid-prop-kdoc")
            .createDirectories()
        dir.resolve("Entities.kt")
            .writeText(
            """
            package demo

            /**
             * Forbidden KDoc on top-level constant.
             */
            private const val TOP_CONST = 1

            /**
             * Allowed KDoc on class declaration itself.
             */
            class User(
                /**
                 * Forbidden KDoc on constructor property.
                 */
                val name: String,
                plainParam: Int
            ) {
                /**
                 * Forbidden KDoc on member property.
                 */
                val age: Int = plainParam

                /**
                 * Computes a derived score.
                 *
                 * @return Computed score.
                 */
                fun compute(): Int {
                    /**
                     * Forbidden KDoc on local variable.
                     */
                    val localFactor = 2
                    return age * localFactor
                }
            }

            /**
             * Allowed KDoc on enum class declaration.
             */
            enum class Mode {
                /**
                 * Forbidden KDoc on enum entry.
                 */
                FAST,
                SLOW
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(kdocEnabled = true)
        )

        val byName = summary.kdocViolations.associate { it.name to it.missing }
        assertEquals(5, summary.kdocViolations.size)
        assertEquals(listOf("KDoc is forbidden on property"), byName["TOP_CONST"])
        assertEquals(listOf("KDoc is forbidden on constructor property"), byName["User.name"])
        assertEquals(listOf("KDoc is forbidden on property"), byName["User.age"])
        assertEquals(listOf("KDoc is forbidden on property"), byName["<local>"])
        assertEquals(listOf("KDoc is forbidden on enum entry"), byName["Mode.FAST"])
    }

    @Test
    @DisplayName("excludes all test source sets including test integrationTest perfTest and testFixtures")
    fun `skips all test source sets when kdocExcludeTestFiles is enabled`() {
        val root = workspaceDir.resolve("all-test-paths")
            .createDirectories()
        val testDirs = listOf(
            "module/src/test/kotlin",
            "module/src/integrationTest/kotlin",
            "module/src/perfTest/kotlin",
            "module/src/testFixtures/kotlin"
        )
        for ((index, relDir) in testDirs.withIndex()) {
            val dir = root.resolve(relDir)
                .createDirectories()
            dir.resolve("Helper$index.kt")
                .writeText(
                    """
                    package testpkg

                    class Helper$index {
                        fun undocumentedHelper(): Int =
                            1
                    }
                    """.trimIndent()
                )
        }

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(
                    kdocEnabled = true,
                    kdocExcludeTestFiles = true
                )
        )

        assertTrue(summary.kdocViolations.isEmpty())
    }

    @Test
    @DisplayName("enforces constants and constant-bearing companion objects at start of class")
    fun `enforces constants and constant-bearing companion objects at start of class`() {
        val dir = workspaceDir.resolve("const-order")
            .createDirectories()
        dir.resolve("Ordering.kt")
            .writeText(
            """
            class GoodClass {
                data class NestedState(val count: Int)

                companion object {
                    const val MAX_COUNT = 10
                    private val PATTERN = Regex("[a-z]+")
                }

                private val state = NestedState(0)

                fun work(): Int =
                    state.count
            }

            class BadCompanionOrder {
                private val name = "bad"

                fun greet(): String =
                    name

                companion object {
                    const val DEFAULT_NAME = "fallback"
                }
            }

            object BadObjectOrder {
                fun compute(): Int =
                    LIMIT

                const val LIMIT = 42
                private val EXTRA_TAG = "tag"
            }

            class FactoryOnlyCompanionAtEnd {
                fun run() {}

                companion object {
                    fun create(): FactoryOnlyCompanionAtEnd =
                        FactoryOnlyCompanionAtEnd()
                }
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(constantOrderEnabled = true)
        )

        val findings = summary.constantOrderViolations.map { "${it.containerName}:${it.memberName}" }
        assertEquals(
            listOf(
                "BadCompanionOrder:companion object",
                "BadObjectOrder:LIMIT",
                "BadObjectOrder:EXTRA_TAG"
            ),
            findings
        )
    }

    @Test
    @DisplayName("enforces nested classes at start of parent class while exempting @Nested test classes")
    fun `enforces nested classes at start of parent class and exempts JUnit Nested`() {
        val dir = workspaceDir.resolve("nested-order")
            .createDirectories()
        dir.resolve("NestedOrder.kt")
            .writeText(
            """
            package demo

            class ValidOrdering {
                data class FirstNested(val id: Int)
                interface Contract
                object Singleton
                fun interface Mapper {
                    fun map(x: Int): Int
                }

                companion object {
                    const val LIMIT = 1
                }

                private val state = FirstNested(0)

                fun work(): Int =
                    state.id
            }

            class InvalidAfterProperty {
                private val value = 1

                data class LateData(val value: Int)
            }

            class InvalidAfterCompanion {
                companion object {
                    const val LIMIT = 1
                }

                class LateAfterCompanion
            }

            class InvalidFunInterfaceAfterMethod {
                fun run() {}

                fun interface LateCallback {
                    fun onEvent()
                }
            }

            class TestWithJUnitNested {
                private lateinit var service: Any

                @Nested
                inner class GroupedTests
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(nestedClassOrderEnabled = true)
        )

        val findings = summary.nestedClassOrderViolations.map {
            "${it.containerName}:${it.nestedClassName}"
        }
        assertEquals(
            listOf(
                "InvalidAfterProperty:LateData",
                "InvalidAfterCompanion:LateAfterCompanion",
                "InvalidFunInterfaceAfterMethod:LateCallback"
            ),
            findings
        )
    }

    @Test
    @DisplayName("validates bodyless interface method KDoc before lookahead reads the next method KDoc")
    fun `validates bodyless interface method KDoc before lookahead reads the next method KDoc`() {
        val dir = workspaceDir.resolve("interface-kdoc-lookahead")
            .createDirectories()
        dir.resolve("Contracts.kt")
            .writeText(
            """
            package demo

            /**
             * Sample interface with consecutive bodyless methods.
             */
            interface Contracts {
                /**
                 * First contract method.
                 *
                 * @param firstArg First argument.
                 */
                fun first(firstArg: Int)

                /**
                 * Second contract method.
                 *
                 * @param secondArg Second argument.
                 * @return Derived result.
                 */
                fun second(secondArg: String): Boolean
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(kdocEnabled = true)
        )

        assertEquals(emptyList<Any>(), summary.kdocViolations)
    }
}
