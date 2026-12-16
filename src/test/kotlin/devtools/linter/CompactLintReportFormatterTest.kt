package devtools.linter

import devtools.linter.formatting.CompactLintReportFormatter
import devtools.linter.formatting.LintOutputFormat
import devtools.linter.formatting.LintReportFormatter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class CompactLintReportFormatterTest {
    private fun sampleSummary(): LintSummary =
        LintSummary(
            analyzedFiles = 12,
            complexityReports = listOf(
                FunctionReport(
                    path = "src/Beta.kt",
                    name = "heavy",
                    line = 12,
                    complexity = 18,
                    increments = listOf(Increment(line = 15, reason = "if", base = 1, nesting = 1))
                ),
                FunctionReport(
                    path = "src/Alpha.kt",
                    name = "light",
                    line = 5,
                    complexity = 2,
                    increments = emptyList()
                )
            ),
            lineLengthViolations = listOf(
                LineLengthViolation("src/Alpha.kt", 19, 125, "val tooLong = ...")
            ),
            unusedImports = listOf(
                UnusedImportViolation("src/Alpha.kt", 3, "java.util.UUID")
            ),
            unusedFunctions = listOf(
                UnusedFunctionViolation("src/Beta.kt", "Beta.deadHelper", 40, "private")
            ),
            kdocViolations = listOf(
                KDocViolation("src/Alpha.kt", "Alpha.run", 8, listOf("missing @param x", "forbidden @see tag")),
                KDocViolation("src/Beta.kt", "Beta.flag", 4, listOf("KDoc is forbidden on property"))
            ),
            constantOrderViolations = listOf(
                ConstantOrderViolation("src/Beta.kt", "Beta", "LIMIT", 30)
            ),
            nestedClassOrderViolations = listOf(
                NestedClassOrderViolation("src/Beta.kt", "Beta", "LateInner", 35)
            ),
            styleViolations = listOf(
                StyleViolation(
                    "src/Alpha.kt",
                    "chained-call-newline",
                    20,
                    "Place each chained function call after the first on a new line."
                ),
                StyleViolation(
                    "src/Alpha.kt",
                    "chained-call-newline",
                    25,
                    "Place each chained function call after the first on a new line."
                ),
                StyleViolation(
                    "src/Alpha.kt",
                    "method-reference",
                    28,
                    "Replace lambda with a property reference (e.g. 'Item::id')."
                )
            ),
            conventionViolations = listOf(
                ConventionViolation(
                    "src/Gamma.kt",
                    "no-legacy-api",
                    9,
                    "Use NewApi instead."
                ),
                ConventionViolation(
                    "src/Gamma.kt",
                    "dto-one-class-per-file",
                    44,
                    "DTO file must declare at most one DTO class (found 'ExtraHolder')."
                )
            ),
            durationMillis = 14L
        )

    @Test
    @DisplayName("parses output format identifiers and rejects unknown formats")
    fun `parses output format identifiers and rejects unknown formats`() {
        assertEquals(LintOutputFormat.GROUPED, LintOutputFormat.parse("grouped"))
        assertEquals(LintOutputFormat.FLAT, LintOutputFormat.parse(" FLAT "))
        assertEquals(LintOutputFormat.SUMMARY, LintOutputFormat.parse("summary"))
        assertEquals(LintOutputFormat.JSON, LintOutputFormat.parse("json"))
        assertEquals(LintOutputFormat.COMPACT_JSON, LintOutputFormat.parse("compact-json"))
        assertThrows(IllegalArgumentException::class.java) {
            LintOutputFormat.parse("xml")
        }
    }

    @Test
    @DisplayName("formats grouped report on clean runs with optional complexity details")
    fun `formats grouped report on clean runs with optional complexity details`() {
        val cleanSummary = LintSummary(
            analyzedFiles = 5,
            complexityReports = listOf(
                FunctionReport("src/Clean.kt", "okFun", 4, 2, emptyList())
            ),
            lineLengthViolations = emptyList(),
            durationMillis = 7L
        )

        val concise = CompactLintReportFormatter.formatGroupedText(
            summary = cleanSummary,
            maxComplexity = 15,
            maxLength = 110,
            showAll = false,
            explain = false
        )
        assertEquals("OK: 0 violations in 5 file(s) (7 ms)", concise)

        val withAll = CompactLintReportFormatter.formatGroupedText(
            summary = cleanSummary,
            maxComplexity = 15,
            maxLength = 110,
            showAll = true,
            explain = false
        )
        assertTrue(withAll.contains("OK: 0 violations in 5 file(s) (7 ms)"))
        assertTrue(withAll.contains("src/Clean.kt:4: okFun = 2 [OK, limit 15]"))
    }

    @Test
    @DisplayName("groups violations by file collapses static lines and shrinks output vs flat")
    fun `groups violations by file collapses static lines and shrinks output`() {
        val summary = sampleSummary()
        val grouped = CompactLintReportFormatter.formatGroupedText(
            summary = summary,
            maxComplexity = 15,
            maxLength = 110,
            showAll = false,
            explain = true
        )

        assertTrue(grouped.contains("SUMMARY: 13 violation(s) in 3/12 file(s) (14 ms)"))
        assertTrue(grouped.contains("src/Alpha.kt\n  chained-call-newline: L20, 25"))
        assertTrue(grouped.contains("L3 unused-import: java.util.UUID"))
        assertTrue(grouped.contains("L8 kdoc: @param x, forbidden @see"))
        assertTrue(grouped.contains("L19 line-length: 125/110 chars"))
        assertTrue(grouped.contains("L28 method-reference: Item::id"))
        assertTrue(grouped.contains("L4 kdoc: forbidden on property"))
        assertTrue(grouped.contains("L12 complexity: heavy = 18/15\n    L15: +2 if (+1 + 1 nesting)"))
        assertTrue(grouped.contains("L30 constant-order: LIMIT in Beta"))
        assertTrue(grouped.contains("L35 nested-class-order: LateInner in Beta"))
        assertTrue(grouped.contains("L40 unused-function: private Beta.deadHelper"))
        assertTrue(grouped.contains("src/Gamma.kt\n  no-legacy-api: L9"))
        assertTrue(grouped.contains("L44 dto-one-class-per-file: ExtraHolder"))
        assertTrue(grouped.contains("RULES:"))
        assertTrue(grouped.contains("  no-legacy-api: Use NewApi instead."))

        val repeatedViolations = (1..20).map { lineNum ->
            StyleViolation(
                path = "src/main/kotlin/services/LongServiceName.kt",
                rule = "chained-call-newline",
                line = lineNum * 3,
                message = "Place each chained function call after the first on a new line."
            )
        }
        val repeatedSummary = LintSummary(
            analyzedFiles = 10,
            complexityReports = emptyList(),
            lineLengthViolations = emptyList(),
            styleViolations = repeatedViolations,
            durationMillis = 5L
        )
        val repeatedGrouped = CompactLintReportFormatter.formatGroupedText(
            summary = repeatedSummary,
            maxComplexity = 15,
            maxLength = 110,
            showAll = false,
            explain = false
        )
        val repeatedFlat = LintReportFormatter.formatCombinedText(
            summary = repeatedSummary,
            complexityEnabled = true,
            maxComplexity = 15,
            lineLengthEnabled = true,
            maxLength = 110,
            unusedImportsEnabled = true,
            unusedFunctionsEnabled = true,
            kdocEnabled = true,
            constantOrderEnabled = true,
            nestedClassOrderEnabled = true,
            styleEnabled = true,
            conventionsEnabled = true,
            showAll = false,
            explain = false
        )
        assertTrue(repeatedGrouped.length * 5 < repeatedFlat.length)

        val capped = CompactLintReportFormatter.formatGroupedText(
            summary = summary,
            maxComplexity = 15,
            maxLength = 110,
            showAll = false,
            explain = false,
            maxFiles = 1
        )
        assertTrue(capped.contains("src/Alpha.kt"))
        assertFalse(capped.contains("\nsrc/Beta.kt\n"))
        assertTrue(capped.contains("... and 2 more file(s) (use --max-files=0 to show all)"))
    }

    @Test
    @DisplayName("formats summary counts top files and single-line compact json")
    fun `formats summary counts top files and single-line compact json`() {
        val summary = sampleSummary()
        val summaryText = CompactLintReportFormatter.formatSummaryText(
            summary = summary,
            maxComplexity = 15,
            maxFiles = 2
        )

        assertTrue(summaryText.contains("SUMMARY: 13 violation(s) in 3/12 file(s) (14 ms)"))
        assertTrue(summaryText.contains("  chained-call-newline: 2"))
        assertTrue(summaryText.contains("Top files:"))
        assertTrue(summaryText.contains("  6  src/Alpha.kt"))
        assertTrue(summaryText.contains("  5  src/Beta.kt"))
        assertTrue(summaryText.contains("... and 1 more file(s)"))

        val compactJson = CompactLintReportFormatter.formatCompactJson(
            summary = summary,
            maxComplexity = 15,
            maxLength = 110
        )
        assertFalse(compactJson.contains('\n'))
        assertTrue(compactJson.startsWith("{\"analyzedFiles\":12,\"durationMillis\":14,\"totalViolations\":13"))
        assertTrue(compactJson.contains("\"chained-call-newline\":[20,25]"))
        assertTrue(compactJson.contains("\"method-reference\":[[28,\"Item::id\"]]"))
        assertTrue(compactJson.contains("\"no-legacy-api\":\"Use NewApi instead.\""))
    }

    @Test
    @DisplayName("filters summary by rule categories and specific rule identifiers")
    fun `filters summary by rule categories and specific rule identifiers`() {
        val summary = sampleSummary()

        val kdocOnly = CompactLintReportFormatter.filterSummaryByRules(summary, listOf("kdoc"))
        assertEquals(2, kdocOnly.kdocViolations.size)
        assertTrue(kdocOnly.complexityReports.isEmpty())
        assertTrue(kdocOnly.styleViolations.isEmpty())
        assertTrue(kdocOnly.conventionViolations.isEmpty())
        assertTrue(kdocOnly.unusedImports.isEmpty())

        val methodAndLegacy = CompactLintReportFormatter.filterSummaryByRules(
            summary,
            listOf("method-reference, no-legacy-api")
        )
        assertEquals(1, methodAndLegacy.styleViolations.size)
        assertEquals("method-reference", methodAndLegacy.styleViolations.single().rule)
        assertEquals(1, methodAndLegacy.conventionViolations.size)
        assertEquals("no-legacy-api", methodAndLegacy.conventionViolations.single().rule)
        assertTrue(methodAndLegacy.kdocViolations.isEmpty())
    }
}
