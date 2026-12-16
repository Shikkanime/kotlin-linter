package devtools.linter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StyleRulesTest {
    @TempDir
    lateinit var workspaceDir: Path

    @Test
    @DisplayName("enforces separate lines on if and else branches while allowing block else")
    fun `enforces if and else branch layout`() {
        val dir = workspaceDir.resolve("if-else")
            .createDirectories()
        dir.resolve("Layout.kt")
            .writeText(
            """
            package demo

            fun validBranches(a: Boolean, b: Boolean): Int {
                if (a)
                    return 1
                else if (b)
                    return 2
                else
                    return 3
            }

            fun validBlockElse(a: Boolean): Int =
                if (a) {
                    val x = 1
                    x
                } else {
                    2
                }

            fun invalidBranches(a: Boolean, b: Boolean): Int {
                if (a) return 1
                if (b)
                    return 1 else return 2
                if (a) { return 3 }
                if (b)
                    return 4
                else return 5
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        val lines = summary.styleViolations.map(StyleViolation::line)
        assertTrue(summary.styleViolations.all { it.rule == "if-else-layout" })
        assertEquals(listOf(21, 23, 24, 27), lines)
    }

    @Test
    @DisplayName("requires get and set accessors on new lines")
    fun `requires property accessors on new lines`() {
        val dir = workspaceDir.resolve("accessors")
            .createDirectories()
        dir.resolve("Accessors.kt")
            .writeText(
            """
            package demo

            class Accessors {
                val okGetter: Int
                    get() =
                        1

                var okPrivateSet: Int = 0
                    private set

                val badInlineGetter: Int get() =
                    2

                var badPrivateSet: Int = 0 private set

                val badAnnotatedGetter: Int @Synchronized get() =
                    3
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        assertTrue(summary.styleViolations.all { it.rule == "accessor-newline" })
        assertEquals(listOf(11, 14, 16), summary.styleViolations.map(StyleViolation::line))
    }

    @Test
    @DisplayName("enforces expression body newline and explicit return types on expression functions")
    fun `enforces expression body newline and explicit return types`() {
        val dir = workspaceDir.resolve("expr-bodies")
            .createDirectories()
        dir.resolve("ExprBodies.kt")
            .writeText(
            """
            package demo

            class ExprBodies {
                fun validExpr(x: Int): Int =
                    x + 1

                fun validBlockUnit(x: Int) {
                    println(x)
                }

                val validGetter: Int
                    get() =
                        42

                fun missingReturnType(x: Int) =
                    x + 1

                fun sameLineBody(x: Int): Int = x + 1

                val sameLineGetter: Int
                    get() = 42
            }
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        val pairs = summary.styleViolations.map { it.line to it.rule }
        assertEquals(
            listOf(
                15 to "explicit-return-type",
                18 to "expression-body-newline",
                21 to "expression-body-newline"
            ),
            pairs
        )
    }

    @Test
    @DisplayName("flags conditions over three operands in if while and same-line chains")
    fun `enforces boolean operand limits in conditions and expressions`() {
        val dir = workspaceDir.resolve("operands")
            .createDirectories()
        dir.resolve("Operands.kt")
            .writeText(
            """
            package demo

            fun checkConditionLimits(a: Boolean, b: Boolean, c: Boolean, d: Boolean): Boolean {
                if (a && b && c)
                    println("ok 3")

                if (helper(a && b) && c && d)
                    println("ok 3 with call arg")

                if (a && b && c && d)
                    println("bad 4 in if")

                if (
                    a &&
                    b &&
                    c &&
                    d
                )
                    println("still bad 4 in if")

                while (a || (b && c) || d)
                    break

                do {
                    break
                } while (a && b && c && d)

                if (helper(a && b && c && d))
                    println("bad call arg expression")

                val validFourOnePerLine = a &&
                    b &&
                    c &&
                    d

                val invalidFourSameLine = a && b &&
                    c &&
                    d

                return validFourOnePerLine && !invalidFourOnePerLine
            }

            fun helper(flag: Boolean): Boolean =
                flag
            """.trimIndent()
        )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        assertTrue(summary.styleViolations.all { it.rule == "condition-operands" })
        assertEquals(listOf(10, 13, 21, 26, 28, 36), summary.styleViolations.map(StyleViolation::line))
    }

    @Test
    @DisplayName("flags unnecessary braces on single-line if and else branches")
    fun `flags unnecessary braces on single-line if and else branches`() {
        val dir = workspaceDir.resolve("if-else-braces")
            .createDirectories()
        val file = dir.resolve("Braces.kt")
        file.writeText(
            """
            package demo

            fun testBraces(a: Boolean, b: Boolean, rawTitle: String?): String {
                if (a) {
                    return "single-if"
                }

                if (a) {
                    return "if-branch"
                } else {
                    return "else-branch"
                }

                if (a) {
                    return "chain-if"
                } else if (b) {
                    return "chain-else-if"
                } else {
                    return "chain-else"
                }

                val symmetricOk = if (!rawTitle.isNullOrBlank()) {
                    rawTitle
                        .trim()
                } else {
                    "fallback"
                }

                val symmetricReversed = if (a) {
                    "fallback"
                } else {
                    rawTitle.orEmpty()
                        .trim()
                }

                val multiStmtOk = if (a) {
                    val x = 1
                    x.toString()
                } else {
                    "two"
                }

                if (a) {
                    // keep comment explaining branch
                    return "commented"
                }

                if (a) {
                    if (b)
                        return "nested-if"
                }

                if (a) {
                }

                if (a) {
                    val onlyLocal = 1
                    println(onlyLocal)
                }

                if (a) { return "inline" }

                return symmetricOk + symmetricReversed + multiStmtOk
            }
            """.trimIndent()
        )

        val defaultSummary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )
        val braceLines = defaultSummary.styleViolations
            .filter { it.rule == "if-else-braces" }
            .map(StyleViolation::line)
        val layoutLines = defaultSummary.styleViolations
            .filter { it.rule == "if-else-layout" }
            .map(StyleViolation::line)
        assertEquals(listOf(4, 8, 10, 14, 16, 18), braceLines)
        assertEquals(listOf(61), layoutLines)

        val bracesOnlySummary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true, styleIfElseLayout = false)
        )
        assertEquals(
            listOf(4, 8, 10, 14, 16, 18, 61),
            bracesOnlySummary.styleViolations
                .filter { it.rule == "if-else-braces" }
                .map(StyleViolation::line)
        )
    }

    @Test
    @DisplayName("flags lambdas replaceable by method or callable references while exempting zero-arg callees")
    fun `flags lambdas replaceable by method references`() {
        val dir = workspaceDir.resolve("method-ref")
            .createDirectories()
        dir.resolve("MethodRefs.kt")
            .writeText(
                """
                package demo

                data class Item(var id: Int) {
                    fun toDto(): String =
                        id.toString()

                    fun <T> typed(): String =
                        id.toString()
                }

                data class Holder(val inner: Item)

                fun formatTop(item: Item): String =
                    item.id.toString()

                @Suppress("method-reference")
                fun suppressedIds(items: List<Item>): List<Int> =
                    items.map { it.id }

                fun checkMethodRefs(
                    items: List<Item>,
                    flag: Boolean,
                    holders: List<Holder>
                ): String {
                    val p1 = items.map { it.id }
                    val p2 = items.map { it.toDto() }
                    val p3 = items.map { item -> item.id }
                    val p4 = items.map { item -> item.toDto() }
                    val p5 = items.map { formatTop(it) }
                    val p6 = items.map { x -> formatTop(x) }
                    val p7 = items.map {
                        it.toDto()
                    }
                    val p8 = items.sortedWith(
                        compareBy({ it.id })
                    )

                    val okNestedProp = holders.map { it.inner.id }
                    val okMultiStep = holders.map { it.inner.toDto() }
                    val okArgCall = items.map { it.id.compareTo(1) }
                    val okSafeCall = items.map { it?.toDto() }
                    val okNegation = items.filter { !flag }
                    val okGeneric = items.map { it.typed<String>() }
                    val okDifferentReceiver = items.map { items.size }
                    val okDestructured = items.map { (id) -> id }
                    val okAssign = items.forEach { it.id = 1 }
                    val okOuterIt = items.map { outer ->
                        val r1 = runCatching { it.toDto() }
                        val r2 = withContext(flag) { it.toDto() }
                        val r3 = assertThrows<IllegalStateException> { it.toDto() }
                        r1.toString() + r2.toString() + r3.toString() + outer.id
                    }

                    return p2.size.toString() + p4.size + p5.size + p6.size + p7.size +
                        okNestedProp.size + okMultiStep.size + okArgCall.size +
                        okSafeCall.size + okNegation.size + okGeneric.size +
                        okDifferentReceiver.size + okDestructured.size + okAssign.toString() +
                        okOuterIt.size + p1.size + p3.size + p8.size
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    styleChainedCallNewLine = false
                )
        )

        val refViolations = summary.styleViolations.filter { it.rule == "method-reference" }
        assertEquals(listOf(25, 26, 27, 28, 29, 30, 31, 35), refViolations.map(StyleViolation::line))
    }

    @Test
    @DisplayName("flags same-line chained calls after the first while allowing properties")
    fun `flags same-line chained function calls after the first`() {
        val dir = workspaceDir.resolve("chained-calls")
            .createDirectories()
        dir.resolve("Chains.kt")
            .writeText(
                """
                package demo

                class Box(val size: Int) {
                    val inner: Box
                        get() =
                            this

                    fun step(): Box =
                        this

                    fun <T> typed(): Box =
                        this

                    fun make(action: (Box) -> Unit): Box =
                        this

                    fun items(): List<Box> =
                        emptyList()
                }

                fun buildBox(arg: Box): Box =
                    arg

                fun checkChains(box: Box?, list: List<Box>, a: Int, b: Int, c: Int, d: Int) {
                    val b1 = box!!.step().step()
                    val b2 = box.step()?.step()
                    val b3 = buildBox(box).step()
                    val b4 = box.step().inner.step()
                    val b5 = box.typed<Int>().step()
                    val b6 = box.step().typed<Map<String, List<Int>>>()
                    val b7 = box.make { it.size }.step()
                    val b8 = box.items()[0].step()
                    val b9 = buildBox(box.step().step())
                    val b10 = box.step()!!.step()

                    val ok1 = box.inner.inner.step()
                    val ok2 = box.step().size
                    val ok3 = ((a + b)).toChar()
                    val ok4 = box.step()
                        .step()
                        ?.typed<Int>()
                        .inner
                        .step()
                    val ok5 = box.step() + list.size
                    if (box.size < list.size && a > b && c == d)
                        println(Box::class.java)
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    styleMethodReference = false
                )
        )

        val chainViolations = summary.styleViolations.filter { it.rule == "chained-call-newline" }
        assertEquals(
            listOf(25, 26, 27, 28, 29, 30, 31, 32, 33, 34),
            chainViolations.map(StyleViolation::line)
        )
    }

    @Test
    @DisplayName("forbids explicit Unit return types and exempts @Test from explicit-return-type")
    fun `forbids explicit Unit return types and exempts Test from explicit return type`() {
        val dir = workspaceDir.resolve("unit-returns")
            .createDirectories()
        dir.resolve("UnitSamples.kt")
            .writeText(
                """
                package demo

                interface Api {
                    fun ping(): Unit
                }

                class UnitSamples {
                    fun blockUnit(): Unit {
                        println("ok")
                    }

                    fun exprUnit(): Unit =
                        println("ok")

                    fun nullableUnit(): Unit? =
                        null

                    fun fnReturn(): () -> Unit =
                        { println("ok") }

                    fun validBlock() {
                        println("ok")
                    }

                    @Suppress("redundant-unit-return-type")
                    fun suppressedUnit(): Unit {}

                    @Test
                    fun `test expr body`() =
                        println("ok")

                    @ParameterizedTest
                    fun `param expr`(x: Int) =
                        x + 1
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        val pairs = summary.styleViolations.map { it.line to it.rule }
        assertEquals(
            listOf(
                4 to "redundant-unit-return-type",
                8 to "redundant-unit-return-type",
                12 to "redundant-unit-return-type",
                33 to "explicit-return-type"
            ),
            pairs
        )
    }

    @Test
    @DisplayName("enforces 4-space indentation and block/brace alignment")
    fun `enforces 4-space indentation and block and brace alignment`() {
        val dir = workspaceDir.resolve("indentation")
            .createDirectories()
        val tab = "\t"
        dir.resolve("IndentSamples.kt")
            .writeText(
                listOf(
                    "package demo",
                    "",
                    "class IndentSamples {",
                    "  val twoSpaces: Int = 1",
                    "${tab}val tabbed: Int = 2",
                    "    fun validHeader(",
                    "        x: Int",
                    "    ) {",
                    "        val inner = listOf(x)",
                    "            .let {",
                    "            val copy = it",
                    "                println(copy)",
                    "            }",
                    "        if (x > 0) {",
                    "            val positive = x",
                    "            println(positive)",
                    "          }",
                    "    }",
                    "}"
                )
                    .joinToString("\n")
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    styleChainedCallNewLine = false
                )
        )

        assertEquals(
            listOf(
                4 to "indentation",
                5 to "indentation",
                11 to "indentation",
                17 to "indentation"
            ),
            summary.styleViolations.map { it.line to it.rule }
        )
    }

    @Test
    @DisplayName("flags getters depending only on immutable vals while skipping var and Serializable")
    fun `flags getters depending only on immutable vals while skipping var and Serializable`() {
        val dir = workspaceDir.resolve("immutable-getter")
            .createDirectories()
        dir.resolve("PageSamples.kt")
            .writeText(
                """
                package demo

                interface Contract {
                    val page: Int
                    val nextPage: Int
                        get() =
                            page + 1
                }

                @Serializable
                data class SerializablePage(val page: Int, val size: Int) {
                    val offset: Long
                        get() =
                            (page - 1L) * size
                }

                data class Page(
                    val page: Int,
                    val size: Int,
                    val totalElements: Long,
                    var cursor: Int
                ) {
                    val totalPages: Int
                        get() =
                            if (totalElements == 0L)
                                0
                            else
                                ((totalElements + size - 1) / size).toInt()

                    val hasNext: Boolean
                        get() =
                            page < totalPages

                    val nextCursor: Int
                        get() =
                            cursor + 1

                    val formatted: String
                        get() =
                            computeLabel(page)
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(styleEnabled = true)
        )

        assertEquals(
            listOf(
                24 to "immutable-val-getter",
                31 to "immutable-val-getter"
            ),
            summary.styleViolations.map { it.line to it.rule }
        )
    }

    @Test
    @DisplayName("flags mergeable consecutive if-return guards within operand budget")
    fun `flags mergeable consecutive if-return guards within operand budget`() {
        val dir = workspaceDir.resolve("merge-guards")
            .createDirectories()
        dir.resolve("GuardSamples.kt")
            .writeText(
                """
                package demo

                class GuardSamples {
                    fun mergeableUnit(a: Boolean, b: Boolean, c: Boolean) {
                        if (a || b)
                            return
                        if (!c)
                            return
                        println("ok")
                    }

                    fun mergeableBracedFalse(a: Boolean, b: Boolean): Boolean {
                        if (a) {
                            return false
                        }
                        if (b) {
                            return false
                        }
                        return true
                    }

                    fun exceedsOperandBudget(a: Boolean, b: Boolean, c: Boolean, d: Boolean) {
                        if (a && b)
                            return
                        if (c && d)
                            return
                        println("ok")
                    }

                    fun differentReturns(a: Boolean, b: Boolean): Boolean {
                        if (a)
                            return false
                        if (b)
                            return true
                        return false
                    }
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    styleIfElseBraces = false
                )
        )

        assertEquals(
            listOf(
                7 to "mergeable-if-return",
                16 to "mergeable-if-return"
            ),
            summary.styleViolations.map { it.line to it.rule }
        )
    }

    @Test
    @DisplayName("flags consecutive filter calls and redundant non-null filter lambdas")
    fun `flags consecutive filter calls and redundant non-null filter lambdas`() {
        val dir = workspaceDir.resolve("filter-chains")
            .createDirectories()
        dir.resolve("FilterSamples.kt")
            .writeText(
                """
                package demo

                class FilterSamples {
                    fun badChains(items: List<String?>, flags: List<Int>): List<String> {
                        val cleaned = items.filter { it != null }
                            .map { it!! }
                        val explicit = items.filter { entry -> null !== entry }
                            .map { it!! }
                        val repeated = flags.filter { it > 0 }
                            .filter { it < 10 }
                        val separated = flags.filter { it > 0 }
                            .map { it * 2 }
                            .filter { it < 20 }
                        val nullsOnly = items.filter { it == null }
                        println(separated.size + nullsOnly.size + explicit.size + repeated.size)
                        return cleaned
                    }
                }
                """.trimIndent()
            )

        val summary = KotlinLinterEngine.lintPaths(
            roots = listOf(dir),
            baseDirectory = dir,
            request = LintRequest.none()
                .copy(
                    styleEnabled = true,
                    styleChainedCallNewLine = false
                )
        )

        assertEquals(
            listOf(
                5 to "filter-not-null",
                7 to "filter-not-null",
                10 to "consecutive-filter"
            ),
            summary.styleViolations.map { it.line to it.rule }
        )
    }
}
