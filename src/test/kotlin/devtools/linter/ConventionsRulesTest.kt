package devtools.linter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ConventionsRulesTest {
    @TempDir
    lateinit var workspaceDir: Path

    @Test
    @DisplayName("reports missing package declaration and forbidden path prefix segments")
    fun `reports missing package and forbidden path prefix`() {
        val root = workspaceDir.resolve("pkg-and-path")
            .createDirectories()
        val badPath = root.resolve("api/src/main/kotlin/fr/shikkanime/api")
            .createDirectories()
        badPath.resolve("Sample.kt")
            .writeText(
                """
                class Sample
                """.trimIndent()
            )
        val okPath = root.resolve("api/src/main/kotlin/controllers")
            .createDirectories()
        okPath.resolve("ValidController.kt")
            .writeText(
                """
                package fr.shikkanime.api.controllers

                class ValidController
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(
                    conventionsEnabled = true,
                    conventionsForbiddenPathSegments = setOf("/kotlin/fr/shikkanime/")
                )
        )

        val rules = summary.conventionViolations.map { it.path to it.rule }
        assertEquals(
            listOf(
                "api/src/main/kotlin/fr/shikkanime/api/Sample.kt" to "forbidden-path-prefix",
                "api/src/main/kotlin/fr/shikkanime/api/Sample.kt" to "missing-package"
            ),
            rules
        )
    }

    @Test
    @DisplayName("enforces nullable defaults and single class per file only in DTO paths")
    fun `enforces DTO nullable default and one class per file conventions`() {
        val root = workspaceDir.resolve("dtos")
            .createDirectories()
        val dtoDir = root.resolve("api/src/main/kotlin/dtos/anime")
            .createDirectories()
        dtoDir.resolve("BadDto.kt")
            .writeText(
                """
                package demo.dtos.anime

                data class BadDto(
                    val id: String,
                    val description: String? = null,
                    val tags: List<String?> = emptyList(),
                    val okNullable: String?
                ) {
                    val extraNull: Int? = null
                }

                data class SecondDto(val id: String)
                """.trimIndent()
            )
        val nonDtoDir = root.resolve("models/src/main/kotlin")
            .createDirectories()
        nonDtoDir.resolve("Model.kt")
            .writeText(
                """
                package demo.models

                data class Anime(val id: String? = null)
                data class AnimeWithChildren(val anime: Anime)
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(conventionsEnabled = true)
        )

        val findings = summary.conventionViolations.map { "${it.line}:${it.rule}" }
        assertEquals(
            listOf(
                "5:dto-nullable-default",
                "9:dto-nullable-default",
                "12:dto-one-class-per-file"
            ),
            findings
        )
    }

    @Test
    @DisplayName("enforces internal top-level visibility under configured internalPaths")
    fun `enforces internal top-level visibility on configured paths`() {
        val root = workspaceDir.resolve("internal-vis")
            .createDirectories()
        val entitiesDir = root.resolve("database/src/main/kotlin/entities")
            .createDirectories()
        entitiesDir.resolve("AnimeEntity.kt")
            .writeText(
                """
                package demo.entities

                internal const val TABLE_NAME = "anime"
                private const val HELPER = 1
                internal object AnimeTable
                class LeakedEntity
                fun leakedHelper() {}
                val leakedProp = 1
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(
                    conventionsEnabled = true,
                    conventionsInternalPaths = setOf("database/src/main/kotlin/entities/")
                )
        )

        assertTrue(summary.conventionViolations.all { it.rule == "internal-visibility" })
        assertEquals(listOf(6, 7, 8), summary.conventionViolations.map(ConventionViolation::line))
    }

    @Test
    @DisplayName("matches forbidden token patterns across whitespace while respecting comments and paths")
    fun `matches forbidden token patterns with KMP automaton and path filters`() {
        val root = workspaceDir.resolve("patterns")
            .createDirectories()
        val jobsDir = root.resolve("jobs/src/main/kotlin")
            .createDirectories()
        jobsDir.resolve("Platform.kt")
            .writeText(
                """
                package demo.jobs

                // Clock.System.now().toLocalDateTime is ignored inside comments
                fun convert(): String {
                    val doc = "Clock.System.now().toLocalDateTime is ignored inside strings"
                    val dt = Clock.System.now()
                        .toLocalDateTime(TimeZone.UTC)
                    val raw: JsonObject? = null
                    return doc + dt + raw
                }
                """.trimIndent()
            )
        val apiDir = root.resolve("api/src/main/kotlin")
            .createDirectories()
        apiDir.resolve("ApiHelper.kt")
            .writeText(
                """
                package demo.api

                fun keepJsonObject(obj: JsonObject): Int =
                    obj.size
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(
                    conventionsEnabled = true,
                    conventionsForbiddenPatterns = listOf(
                        ForbiddenPatternSpec(
                            id = "no-clock-to-local-date-time",
                            pattern = "Clock.System.now().toLocalDateTime",
                            message = "Use TimeUtils.now()."
                        ),
                        ForbiddenPatternSpec(
                            id = "no-json-object",
                            pattern = "JsonObject",
                            pathPrefixes = setOf("jobs/src/main/kotlin/"),
                            message = "Use typed DTOs."
                        )
                    )
                )
        )

        val matches = summary.conventionViolations.map { "${it.path}:${it.line}:${it.rule}" }
        assertEquals(
            listOf(
                "jobs/src/main/kotlin/Platform.kt:7:no-clock-to-local-date-time",
                "jobs/src/main/kotlin/Platform.kt:8:no-json-object"
            ),
            matches
        )
    }

    @Test
    @DisplayName("enforces test naming DisplayName MockKExtension and MockKBuilder usage")
    fun `enforces JUnit and MockK test conventions while exempting builders`() {
        val root = workspaceDir.resolve("tests")
            .createDirectories()
        val testDir = root.resolve("jobs/src/test/kotlin")
            .createDirectories()
        testDir.resolve("BadServiceTest.kt")
            .writeText(
                """
                package demo.tests

                class BadServiceTest {
                    @MockK private lateinit var repo: Any

                    @BeforeEach
                    fun setUp() {}

                    @Test
                    fun badTestName() {
                        val mockObj = mockk<Any>()
                        println(mockObj)
                    }

                    @Nested
                    inner class MissingDisplayNested {
                        @Test
                        @DisplayName("valid inner test")
                        fun `valid inner test`() {}
                    }
                }
                """.trimIndent()
            )
        testDir.resolve("GoodServiceTest.kt")
            .writeText(
                """
                package demo.tests

                @ExtendWith(MockKExtension::class)
                class GoodServiceTest {
                    @MockK private lateinit var repo: Any

                    @Nested
                    @DisplayName("nested group inheriting MockKExtension")
                    inner class NestedGroup {
                        @MockK private lateinit var nestedDep: Any

                        @Test
                        @DisplayName("passes all test conventions")
                        fun `passes all test conventions`() {
                            val built = UserBuilder().build()
                            println(built)
                        }
                    }
                }
                """.trimIndent()
            )
        val fixturesDir = root.resolve("database/src/testFixtures/kotlin/builders")
            .createDirectories()
        fixturesDir.resolve("UserMockKBuilder.kt")
            .writeText(
                """
                package demo.builders

                class UserMockKBuilder {
                    fun build(): Any =
                        mockk<Any>(relaxed = true)
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(conventionsEnabled = true)
        )

        val findings = summary.conventionViolations.map { "${it.path}:${it.line}:${it.rule}" }
        assertEquals(
            listOf(
                "jobs/src/test/kotlin/BadServiceTest.kt:10:test-backtick-name",
                "jobs/src/test/kotlin/BadServiceTest.kt:10:test-display-name",
                "jobs/src/test/kotlin/BadServiceTest.kt:11:test-direct-mockk",
                "jobs/src/test/kotlin/BadServiceTest.kt:16:test-display-name",
                "jobs/src/test/kotlin/BadServiceTest.kt:3:test-mockk-extension"
            ),
            findings
        )
    }

    @Test
    @DisplayName("forbids declared return types on @Test methods only")
    fun `forbids declared return types on Test methods only`() {
        val root = workspaceDir.resolve("test-return-types")
            .createDirectories()
        val testDir = root.resolve("jobs/src/test/kotlin")
            .createDirectories()
        testDir.resolve("ReturnTypeTest.kt")
            .writeText(
                """
                package demo.tests

                class ReturnTypeTest {
                    @Test
                    @DisplayName("returns int")
                    fun `returns int`(): Int =
                        42

                    @Test
                    @DisplayName("explicit unit")
                    fun `explicit unit`(): Unit {}

                    @Test
                    @DisplayName("expression body")
                    fun `expression body`() =
                        println("ok")

                    @TestFactory
                    @DisplayName("dynamic tests")
                    fun `dynamic tests`(): List<Any> =
                        emptyList()

                    @ParameterizedTest
                    @DisplayName("param test")
                    fun `param test`(x: Int): Int =
                        x
                }
                """.trimIndent()
            )

        val conventionsOnly = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(conventionsEnabled = true)
        )
        assertEquals(
            listOf(
                6 to "test-return-type",
                11 to "test-return-type"
            ),
            conventionsOnly.conventionViolations.map { it.line to it.rule }
        )

        val combined = KotlinLinterEngine.lintPaths(
            roots = listOf(root),
            baseDirectory = root,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    conventionsEnabled = true
                )
        )
        assertEquals(
            listOf(6 to "test-return-type"),
            combined.conventionViolations.map { it.line to it.rule }
        )
        assertEquals(
            listOf(11 to "redundant-unit-return-type"),
            combined.styleViolations.map { it.line to it.rule }
        )
    }
}
