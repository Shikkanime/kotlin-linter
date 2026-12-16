package devtools.linter.formatting

import devtools.linter.ConstantOrderViolation
import devtools.linter.ConventionViolation
import devtools.linter.FunctionReport
import devtools.linter.KDocViolation
import devtools.linter.LineLengthViolation
import devtools.linter.LintSummary
import devtools.linter.NestedClassOrderViolation
import devtools.linter.StyleViolation
import devtools.linter.UnusedFunctionViolation
import devtools.linter.UnusedImportViolation
import java.util.TreeMap

enum class LintOutputFormat {
    GROUPED,
    FLAT,
    SUMMARY,
    JSON,
    COMPACT_JSON;

    companion object {
        /**
         * Parses a CLI or extension format option into a [LintOutputFormat] constant.
         *
         * @param raw User-supplied format string (`grouped`, `flat`, `summary`, `json`, or `compact-json`).
         * @return Matching [LintOutputFormat] value.
         * @see [CompactLintReportFormatter]
         */
        fun parse(raw: String): LintOutputFormat {
            val normalized = raw.trim()
                .lowercase()
            return when (normalized) {
                "grouped" -> GROUPED
                "flat" -> FLAT
                "summary" -> SUMMARY
                "json" -> JSON
                "compact-json" -> COMPACT_JSON
                else -> throw IllegalArgumentException(
                    "Unknown lint format '$raw'. Expected one of: grouped, flat, summary, json, compact-json."
                )
            }
        }
    }
}

object CompactLintReportFormatter {
    private data class DynamicEntry(
        val line: Int,
        val rule: String,
        val detail: String,
        val report: FunctionReport? = null
    )

    private class FileBucket {
        val staticLinesByRule: TreeMap<String, ArrayList<Int>> = TreeMap()
        val dynamicEntries: ArrayList<DynamicEntry> = ArrayList(4)
        var totalCount: Int = 0

        /**
         * Appends a line-only violation under [rule] at [line].
         *
         * @param rule Stable rule identifier.
         * @param line One-based line number of the violation.
         * @see [FileBucket]
         */
        fun addStaticLine(rule: String, line: Int) {
            val lines = staticLinesByRule.getOrPut(rule) { ArrayList(4) }
            lines.add(line)
            totalCount++
        }

        /**
         * Appends a violation carrying variable per-occurrence [detail].
         *
         * @param line One-based line number of the violation.
         * @param rule Stable rule identifier.
         * @param detail Concise violation detail text.
         * @param report Optional complexity report for `--explain` rendering.
         * @see [FileBucket]
         */
        fun addDynamic(
            line: Int,
            rule: String,
            detail: String,
            report: FunctionReport? = null
        ) {
            dynamicEntries.add(DynamicEntry(line = line, rule = rule, detail = detail, report = report))
            totalCount++
        }
    }

    private class AggregatedReport(
        val byFile: TreeMap<String, FileBucket>,
        val countsByRule: LinkedHashMap<String, Int>,
        val customLegends: LinkedHashMap<String, String>,
        val totalViolations: Int
    )

    const val DEFAULT_SUMMARY_MAX_FILES: Int = 15

    private val DYNAMIC_CONVENTION_RULES: Set<String> = setOf(
        "dto-one-class-per-file",
        "internal-visibility",
        "forbidden-path-prefix"
    )

    private val STATIC_LINE_RULES: Set<String> = setOf(
        "chained-call-newline",
        "expression-body-newline",
        "explicit-return-type",
        "redundant-unit-return-type",
        "if-else-layout",
        "if-else-braces",
        "accessor-newline",
        "missing-package",
        "dto-nullable-default",
        "test-direct-mockk",
        "test-backtick-name",
        "test-display-name",
        "test-return-type",
        "test-mockk-extension"
    )

    private val RULE_LEGENDS: Map<String, String> = mapOf(
        "complexity" to "cognitive complexity exceeds threshold",
        "line-length" to "code line exceeds max length",
        "unused-import" to "remove unused or duplicate import",
        "unused-function" to "remove unreferenced function",
        "kdoc" to "add missing KDoc tags or remove KDoc from properties",
        "constant-order" to "move constants/companion to start of class",
        "nested-class-order" to "move nested classes to start of class",
        "if-else-layout" to "place if and else branches on separate lines",
        "if-else-braces" to "omit braces on single-line if/else branches",
        "accessor-newline" to "place get()/set() accessors on a new line",
        "expression-body-newline" to "start '= expression' on the following line",
        "explicit-return-type" to "declare an explicit return type on '= expression'",
        "redundant-unit-return-type" to "omit explicit ': Unit' return type (use a block body if needed)",
        "condition-operands" to "max 3 boolean operands in if/while; 1 per line past 3",
        "method-reference" to "use a callable/method reference instead of a lambda",
        "chained-call-newline" to "break chained calls after the first onto new lines",
        "missing-package" to "declare a package header",
        "forbidden-path-prefix" to "omit forbidden package prefix directory from path",
        "dto-nullable-default" to "remove '= null' default on nullable DTO property",
        "dto-one-class-per-file" to "declare at most one DTO class per file",
        "internal-visibility" to "mark top-level declaration as internal",
        "test-backtick-name" to "use a backtick sentence name on @Test",
        "test-display-name" to "annotate @Test and @Nested with @DisplayName",
        "test-return-type" to "do not declare a return type on @Test methods",
        "test-mockk-extension" to "annotate test class with @ExtendWith(MockKExtension::class)",
        "test-direct-mockk" to "use a *MockKBuilder instead of calling mockk() directly"
    )

    /**
     * Filters [summary] to keep only categories or granular rule IDs listed in [rawFilters].
     *
     * @param summary Complete lint summary produced by the engine.
     * @param rawFilters Raw `--rules` CLI arguments (comma-separated or repeated).
     * @return Original [summary] when filters are empty, or a filtered [LintSummary].
     * @see [LintSummary]
     */
    fun filterSummaryByRules(summary: LintSummary, rawFilters: List<String>): LintSummary {
        val filters = rawFilters.flatMap { raw -> raw.split(',') }
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map(String::lowercase)
            .toSet()
        if (filters.isEmpty())
            return summary

        return LintSummary(
            analyzedFiles = summary.analyzedFiles,
            complexityReports = filterCategory(summary.complexityReports, filters, "complexity"),
            lineLengthViolations = filterCategory(
                summary.lineLengthViolations,
                filters,
                "line-length",
                "linelength"
            ),
            unusedImports = filterCategory(
                summary.unusedImports,
                filters,
                "unused-import",
                "unused-imports",
                "unusedimports"
            ),
            unusedFunctions = filterCategory(
                summary.unusedFunctions,
                filters,
                "unused-function",
                "unused-functions",
                "unusedfunctions"
            ),
            kdocViolations = filterCategory(summary.kdocViolations, filters, "kdoc"),
            constantOrderViolations = filterCategory(
                summary.constantOrderViolations,
                filters,
                "constant-order",
                "constantorder"
            ),
            nestedClassOrderViolations = filterCategory(
                summary.nestedClassOrderViolations,
                filters,
                "nested-class-order",
                "nestedclassorder"
            ),
            styleViolations = filterNamedViolations(
                items = summary.styleViolations,
                filters = filters,
                ruleSelector = StyleViolation::rule,
                "style"
            ),
            conventionViolations = filterNamedViolations(
                items = summary.conventionViolations,
                filters = filters,
                ruleSelector = ConventionViolation::rule,
                "conventions",
                "convention"
            ),
            durationMillis = summary.durationMillis
        )
    }

    /**
     * Renders [summary] grouped by file with collapsed line numbers and a rule legend footer.
     *
     * @param summary Lint summary to render.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param maxLength Configured maximum code characters per line.
     * @param showAll When true, prints analyzed complexity metrics even when there are no violations.
     * @param explain When true, prints cognitive complexity increment breakdowns.
     * @param maxFiles Maximum number of affected files to print (`0` for unlimited).
     * @return Compact grouped multi-line text report.
     * @see [LintOutputFormat.GROUPED]
     */
    fun formatGroupedText(
        summary: LintSummary,
        maxComplexity: Int,
        maxLength: Int,
        showAll: Boolean,
        explain: Boolean,
        maxFiles: Int = 0
    ): String {
        val aggregated = buildAggregatedReport(summary, maxComplexity, maxLength)
        val builder = StringBuilder()
        if (aggregated.totalViolations == 0) {
            builder.append(
                "OK: 0 violations in ${summary.analyzedFiles} file(s) (${summary.durationMillis} ms)"
            )
            appendCleanComplexityDetails(builder, summary.complexityReports, maxComplexity, showAll, explain)
            return builder.toString()
        }

        appendGroupedSummaryLine(builder, summary, aggregated)
        appendGroupedFileSections(builder, aggregated, explain, maxFiles)
        appendRulesLegend(builder, aggregated)
        return builder.toString()
    }

    /**
     * Renders high-level rule counts and the most-affected files without line-level details.
     *
     * @param summary Lint summary to summarize.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param maxFiles Maximum number of top files to list (`0` for unlimited).
     * @return Compact summary report.
     * @see [LintOutputFormat.SUMMARY]
     */
    fun formatSummaryText(
        summary: LintSummary,
        maxComplexity: Int,
        maxFiles: Int = DEFAULT_SUMMARY_MAX_FILES
    ): String {
        val aggregated = buildAggregatedReport(summary, maxComplexity, maxLength = 0)
        if (aggregated.totalViolations == 0)
            return "OK: 0 violations in ${summary.analyzedFiles} file(s) (${summary.durationMillis} ms)"

        val builder = StringBuilder()
        builder.append(
            "SUMMARY: ${aggregated.totalViolations} violation(s) in " +
                "${aggregated.byFile.size}/${summary.analyzedFiles} file(s) (${summary.durationMillis} ms)\n"
        )
        for ((rule, count) in sortedRuleCounts(aggregated.countsByRule))
            builder.append("  $rule: $count\n")

        builder.append("\nTop files:")
        val sortedFiles = aggregated.byFile.entries.sortedWith(
            compareByDescending<Map.Entry<String, FileBucket>> { it.value.totalCount }
                .thenBy(Map.Entry<String, FileBucket>::key)
        )
        val shown = limitEntries(sortedFiles, maxFiles)
        for ((path, bucket) in shown)
            builder.append("\n  %3d  %s".format(bucket.totalCount, path))

        if (maxFiles > 0 && sortedFiles.size > maxFiles) {
            val remaining = sortedFiles.size - maxFiles
            builder.append("\n... and $remaining more file(s) (use --max-files=0 to show all)")
        }
        return builder.toString()
    }

    /**
     * Renders [summary] as minified single-line JSON grouped by file and rule ID.
     *
     * @param summary Lint summary to serialize.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param maxLength Configured maximum code characters per line.
     * @param maxFiles Maximum number of affected files to include (`0` for unlimited).
     * @return Minified single-line JSON string.
     * @see [LintOutputFormat.COMPACT_JSON]
     */
    fun formatCompactJson(
        summary: LintSummary,
        maxComplexity: Int,
        maxLength: Int,
        maxFiles: Int = 0
    ): String {
        val aggregated = buildAggregatedReport(summary, maxComplexity, maxLength)
        val builder = StringBuilder()
        builder.append("{\"analyzedFiles\":${summary.analyzedFiles}")
        builder.append(",\"durationMillis\":${summary.durationMillis}")
        builder.append(",\"totalViolations\":${aggregated.totalViolations}")
        builder.append(",\"affectedFiles\":${aggregated.byFile.size}")
        appendCompactCountsJson(builder, aggregated.countsByRule)
        appendCompactByFileJson(builder, aggregated.byFile, maxFiles)
        appendCompactRulesJson(builder, aggregated)
        builder.append('}')
        return builder.toString()
    }

    /**
     * Returns [items] unchanged when any alias in [aliases] is active, or an empty list otherwise.
     *
     * @param items Category violations from the summary.
     * @param filters Normalized lowercase `--rules` filter set.
     * @param aliases Category names/aliases enabling [items].
     * @return Full [items] list on match, or empty list otherwise.
     * @see [filterSummaryByRules]
     */
    private fun <T> filterCategory(
        items: List<T>,
        filters: Set<String>,
        vararg aliases: String
    ): List<T> {
        for (alias in aliases) {
            if (alias in filters)
                return items
        }
        return emptyList()
    }

    /**
     * Filters [items] by category aliases or individual rule IDs extracted via [ruleSelector].
     *
     * @param items Style or convention violations.
     * @param filters Normalized lowercase `--rules` filter set.
     * @param ruleSelector Extracts the rule ID from each item.
     * @param categoryAliases Category names enabling every item in [items].
     * @return Matching items from [items].
     * @see [filterSummaryByRules]
     */
    private fun <T> filterNamedViolations(
        items: List<T>,
        filters: Set<String>,
        ruleSelector: (T) -> String,
        vararg categoryAliases: String
    ): List<T> {
        for (alias in categoryAliases) {
            if (alias in filters)
                return items
        }
        return items.filter { item ->
            val ruleId = ruleSelector(item)
                .lowercase()
            ruleId in filters
        }
    }

    /**
     * Aggregates all violations from [summary] into per-file buckets and per-rule totals.
     *
     * @param summary Raw or filtered [LintSummary].
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param maxLength Configured maximum line length threshold.
     * @return Populated [AggregatedReport] ready for rendering.
     * @see [formatGroupedText]
     */
    private fun buildAggregatedReport(
        summary: LintSummary,
        maxComplexity: Int,
        maxLength: Int
    ): AggregatedReport {
        val byFile = TreeMap<String, FileBucket>()
        val countsByRule = LinkedHashMap<String, Int>()
        val customLegends = LinkedHashMap<String, String>()
        var totalViolations = 0

        totalViolations += collectComplexity(byFile, countsByRule, summary.complexityReports, maxComplexity)
        totalViolations += collectLineLength(byFile, countsByRule, summary.lineLengthViolations, maxLength)
        totalViolations += collectUnusedImports(byFile, countsByRule, summary.unusedImports)
        totalViolations += collectUnusedFunctions(byFile, countsByRule, summary.unusedFunctions)
        totalViolations += collectKDoc(byFile, countsByRule, summary.kdocViolations)
        totalViolations += collectConstantOrder(byFile, countsByRule, summary.constantOrderViolations)
        totalViolations += collectNestedOrder(byFile, countsByRule, summary.nestedClassOrderViolations)
        totalViolations += collectStyle(byFile, countsByRule, summary.styleViolations)
        totalViolations += collectConventions(
            byFile,
            countsByRule,
            customLegends,
            summary.conventionViolations
        )

        return AggregatedReport(byFile, countsByRule, customLegends, totalViolations)
    }

    /**
     * Adds over-threshold complexity reports to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param reports All analyzed function reports.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @return Count of over-threshold complexity violations added.
     * @see [buildAggregatedReport]
     */
    private fun collectComplexity(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        reports: List<FunctionReport>,
        maxComplexity: Int
    ): Int {
        var added = 0
        for (report in reports) {
            if (report.complexity <= maxComplexity)
                continue
            byFile.getOrPut(report.path) { FileBucket() }
                .addDynamic(
                    line = report.line,
                    rule = "complexity",
                    detail = "${report.name} = ${report.complexity}/$maxComplexity",
                    report = report
                )
            countsByRule["complexity"] = (countsByRule["complexity"] ?: 0) + 1
            added++
        }
        return added
    }

    /**
     * Adds line-length violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected line-length violations.
     * @param maxLength Configured maximum line length threshold.
     * @return Number of violations recorded.
     * @see [buildAggregatedReport]
     */
    private fun collectLineLength(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<LineLengthViolation>,
        maxLength: Int
    ): Int {
        for (violation in violations) {
            val detail = if (maxLength > 0)
                "${violation.length}/$maxLength chars"
            else
                "${violation.length} chars"
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(violation.line, "line-length", detail)
            countsByRule["line-length"] = (countsByRule["line-length"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds unused-import violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected unused-import violations.
     * @return Number of violations recorded.
     * @see [buildAggregatedReport]
     */
    private fun collectUnusedImports(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<UnusedImportViolation>
    ): Int {
        for (violation in violations) {
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(violation.line, "unused-import", violation.importPath)
            countsByRule["unused-import"] = (countsByRule["unused-import"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds unused-function violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected unused-function violations.
     * @return Number of violations recorded.
     * @see [buildAggregatedReport]
     */
    private fun collectUnusedFunctions(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<UnusedFunctionViolation>
    ): Int {
        for (violation in violations) {
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(
                    violation.line,
                    "unused-function",
                    "${violation.visibility} ${violation.name}"
                )
            countsByRule["unused-function"] = (countsByRule["unused-function"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds compressed KDoc violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected KDoc violations.
     * @return Number of violations recorded.
     * @see [compressKDocItem]
     */
    private fun collectKDoc(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<KDocViolation>
    ): Int {
        for (violation in violations) {
            val detail = violation.missing.joinToString(", ", transform = ::compressKDocItem)
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(violation.line, "kdoc", detail)
            countsByRule["kdoc"] = (countsByRule["kdoc"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Strips verbose boilerplate prefixes from a single KDoc violation item.
     *
     * @param item Raw missing/forbidden KDoc tag message.
     * @return Concise KDoc issue description.
     * @see [collectKDoc]
     */
    private fun compressKDocItem(item: String): String =
        when {
            item.startsWith("missing ") -> item.removePrefix("missing ")
            item.startsWith("KDoc is ") -> item.removePrefix("KDoc is ")
            else -> item
        }

    /**
     * Adds constant-order violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected constant-order violations.
     * @return Number of violations recorded.
     * @see [buildAggregatedReport]
     */
    private fun collectConstantOrder(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<ConstantOrderViolation>
    ): Int {
        for (violation in violations) {
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(
                    violation.line,
                    "constant-order",
                    "${violation.memberName} in ${violation.containerName}"
                )
            countsByRule["constant-order"] = (countsByRule["constant-order"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds nested-class-order violations to [byFile] and returns how many violations were added.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected nested-class-order violations.
     * @return Number of violations recorded.
     * @see [buildAggregatedReport]
     */
    private fun collectNestedOrder(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<NestedClassOrderViolation>
    ): Int {
        for (violation in violations) {
            byFile.getOrPut(violation.path) { FileBucket() }
                .addDynamic(
                    violation.line,
                    "nested-class-order",
                    "${violation.nestedClassName} in ${violation.containerName}"
                )
            countsByRule["nested-class-order"] = (countsByRule["nested-class-order"] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds style violations to [byFile], collapsing static rules onto line lists.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param violations All detected style violations.
     * @return Number of violations recorded.
     * @see [STATIC_LINE_RULES]
     */
    private fun collectStyle(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        violations: List<StyleViolation>
    ): Int {
        for (violation in violations) {
            val bucket = byFile.getOrPut(violation.path) { FileBucket() }
            if (violation.rule in STATIC_LINE_RULES)
                bucket.addStaticLine(violation.rule, violation.line)
            else if (violation.rule == "method-reference")
                bucket.addDynamic(
                    violation.line,
                    violation.rule,
                    extractSingleQuoted(violation.message) ?: violation.message
                )
            else
                bucket.addDynamic(violation.line, violation.rule, violation.message)
            countsByRule[violation.rule] = (countsByRule[violation.rule] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Adds convention violations to [byFile], collapsing static/custom-forbid rules onto line lists.
     *
     * @param byFile Map from file path to mutable [FileBucket].
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @param customLegends Map recording remediation messages for user-configured `forbid(...)` rules.
     * @param violations All detected convention violations.
     * @return Number of violations recorded.
     * @see [DYNAMIC_CONVENTION_RULES]
     */
    private fun collectConventions(
        byFile: TreeMap<String, FileBucket>,
        countsByRule: LinkedHashMap<String, Int>,
        customLegends: LinkedHashMap<String, String>,
        violations: List<ConventionViolation>
    ): Int {
        for (violation in violations) {
            val bucket = byFile.getOrPut(violation.path) { FileBucket() }
            if (violation.rule in STATIC_LINE_RULES) {
                bucket.addStaticLine(violation.rule, violation.line)
            } else if (violation.rule in DYNAMIC_CONVENTION_RULES) {
                val detail = extractSingleQuoted(violation.message) ?: violation.message
                bucket.addDynamic(violation.line, violation.rule, detail)
            } else {
                bucket.addStaticLine(violation.rule, violation.line)
                customLegends.putIfAbsent(violation.rule, violation.message)
            }
            countsByRule[violation.rule] = (countsByRule[violation.rule] ?: 0) + 1
        }
        return violations.size
    }

    /**
     * Extracts the first single-quoted token from [message], or returns null if none is present.
     *
     * @param message Violation message text.
     * @return Quoted substring without surrounding quotes, or null.
     * @see [collectStyle]
     */
    private fun extractSingleQuoted(message: String): String? {
        val first = message.indexOf('\'')
        if (first < 0)
            return null
        val second = message.indexOf('\'', startIndex = first + 1)
        if (second <= first)
            return null
        return message.substring(first + 1, second)
    }

    /**
     * Appends complexity metrics for clean runs when `--all` is requested.
     *
     * @param builder Output text buffer.
     * @param reports Analyzed function reports.
     * @param maxComplexity Configured complexity threshold.
     * @param showAll Whether to emit non-violating function complexities.
     * @param explain Whether to append increment explanations.
     * @see [formatGroupedText]
     */
    private fun appendCleanComplexityDetails(
        builder: StringBuilder,
        reports: List<FunctionReport>,
        maxComplexity: Int,
        showAll: Boolean,
        explain: Boolean
    ) {
        if (!showAll || reports.isEmpty())
            return
        builder.append('\n')
        for (report in reports) {
            builder.append(
                "\n${report.path}:${report.line}: ${report.name} = ${report.complexity} [OK, limit $maxComplexity]"
            )
            if (explain) {
                builder.append('\n')
                LintReportFormatter.appendExplainLines(builder, report)
            }
        }
    }

    /**
     * Appends the single-line `SUMMARY:` header with violation, file, timing, and rule counts.
     *
     * @param builder Output text buffer.
     * @param summary Original lint summary metadata.
     * @param aggregated Aggregated violation buckets and rule counts.
     * @see [formatGroupedText]
     */
    private fun appendGroupedSummaryLine(
        builder: StringBuilder,
        summary: LintSummary,
        aggregated: AggregatedReport
    ) {
        builder.append(
            "SUMMARY: ${aggregated.totalViolations} violation(s) in " +
                "${aggregated.byFile.size}/${summary.analyzedFiles} file(s) " +
                "(${summary.durationMillis} ms) | "
        )
        val sortedRules = sortedRuleCounts(aggregated.countsByRule)
        for (index in sortedRules.indices) {
            if (index > 0)
                builder.append(", ")
            val (rule, count) = sortedRules[index]
            builder.append("$rule=$count")
        }
        builder.append('\n')
    }

    /**
     * Appends per-file violation sections to [builder], optionally truncating after [maxFiles].
     *
     * @param builder Output text buffer.
     * @param aggregated Aggregated violation buckets.
     * @param explain Whether to include complexity increment explanations.
     * @param maxFiles Maximum file sections to include (`0` for unlimited).
     * @see [formatGroupedText]
     */
    private fun appendGroupedFileSections(
        builder: StringBuilder,
        aggregated: AggregatedReport,
        explain: Boolean,
        maxFiles: Int
    ) {
        var emitted = 0
        for ((path, bucket) in aggregated.byFile) {
            if (maxFiles > 0 && emitted >= maxFiles)
                break
            emitted++
            builder.append('\n')
            builder.append(path)
            builder.append('\n')
            appendFileBucketLines(builder, bucket, explain)
        }
        if (maxFiles > 0 && aggregated.byFile.size > maxFiles) {
            val remaining = aggregated.byFile.size - maxFiles
            builder.append("\n... and $remaining more file(s) (use --max-files=0 to show all)\n")
        }
    }

    /**
     * Appends collapsed static-rule lines and sorted dynamic entries for a single [bucket].
     *
     * @param builder Output text buffer.
     * @param bucket File-scoped violations container.
     * @param explain Whether to emit complexity increment breakdowns.
     * @see [appendGroupedFileSections]
     */
    private fun appendFileBucketLines(
        builder: StringBuilder,
        bucket: FileBucket,
        explain: Boolean
    ) {
        for ((rule, rawLines) in bucket.staticLinesByRule) {
            builder.append("  ")
            builder.append(rule)
            builder.append(": ")
            appendFormattedLineList(builder, rawLines)
            builder.append('\n')
        }
        val sortedDynamic = bucket.dynamicEntries.sortedWith(
            compareBy(DynamicEntry::line, DynamicEntry::rule)
        )
        for (entry in sortedDynamic) {
            builder.append("  L${entry.line} ${entry.rule}: ${entry.detail}\n")
            if (explain && entry.report != null)
                LintReportFormatter.appendExplainLines(builder, entry.report)
        }
    }

    /**
     * Appends deduplicated sorted line numbers formatted as `L10, 22, 35`.
     *
     * @param builder Output text buffer.
     * @param rawLines Unsorted line numbers for one static rule in one file.
     * @see [appendFileBucketLines]
     */
    private fun appendFormattedLineList(builder: StringBuilder, rawLines: List<Int>) {
        val sorted = rawLines.distinct()
            .sorted()
        builder.append('L')
        for (index in sorted.indices) {
            if (index > 0)
                builder.append(", ")
            builder.append(sorted[index])
        }
    }

    /**
     * Appends the `RULES:` legend footer describing every active rule observed in [aggregated].
     *
     * @param builder Output text buffer.
     * @param aggregated Aggregated violation buckets and rule counts.
     * @see [RULE_LEGENDS]
     */
    private fun appendRulesLegend(builder: StringBuilder, aggregated: AggregatedReport) {
        val sortedRules = aggregated.countsByRule.keys.sorted()
        if (sortedRules.isEmpty())
            return
        builder.append("\nRULES:")
        for (rule in sortedRules) {
            val legend = legendForRule(rule, aggregated.customLegends) ?: continue
            builder.append("\n  $rule: $legend")
        }
    }

    /**
     * Resolves the concise legend text for [rule] from built-in or custom legends.
     *
     * @param rule Stable rule identifier.
     * @param customLegends Custom remediation strings collected from `conventions.forbid(...)`.
     * @return Concise legend string, or null if none is registered.
     * @see [RULE_LEGENDS]
     */
    private fun legendForRule(rule: String, customLegends: Map<String, String>): String? =
        RULE_LEGENDS[rule] ?: customLegends[rule]

    /**
     * Returns rule count entries sorted descending by count then alphabetically by rule ID.
     *
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @return Sorted list of rule-to-count entries.
     * @see [appendGroupedSummaryLine]
     */
    private fun sortedRuleCounts(countsByRule: Map<String, Int>): List<Map.Entry<String, Int>> =
        countsByRule.entries.sortedWith(
            compareByDescending(Map.Entry<String, Int>::value)
                .thenBy(Map.Entry<String, Int>::key)
        )

    /**
     * Truncates [entries] to [maxFiles] elements when [maxFiles] is positive.
     *
     * @param entries Ordered entries to display.
     * @param maxFiles Upper bound on items (`0` for unlimited).
     * @return Full or prefix sublist of [entries].
     * @see [formatSummaryText]
     */
    private fun <T> limitEntries(entries: List<T>, maxFiles: Int): List<T> =
        if (maxFiles > 0 && entries.size > maxFiles)
            entries.subList(0, maxFiles)
        else
            entries

    /**
     * Appends `"counts":{...}` object to a compact JSON report buffer.
     *
     * @param builder Output JSON buffer.
     * @param countsByRule Cumulative violation counts keyed by rule ID.
     * @see [formatCompactJson]
     */
    private fun appendCompactCountsJson(builder: StringBuilder, countsByRule: Map<String, Int>) {
        builder.append(",\"counts\":{")
        val sorted = sortedRuleCounts(countsByRule)
        for (index in sorted.indices) {
            if (index > 0)
                builder.append(',')
            val (rule, count) = sorted[index]
            builder.append(LintReportFormatter.jsonString(rule))
            builder.append(':')
            builder.append(count)
        }
        builder.append('}')
    }

    /**
     * Appends `"byFile":{...}` map grouping line numbers and dynamic details under each path.
     *
     * @param builder Output JSON buffer.
     * @param byFile Map from file display path to [FileBucket].
     * @param maxFiles Maximum affected files to include (`0` for unlimited).
     * @see [formatCompactJson]
     */
    private fun appendCompactByFileJson(
        builder: StringBuilder,
        byFile: TreeMap<String, FileBucket>,
        maxFiles: Int
    ) {
        builder.append(",\"byFile\":{")
        var emitted = 0
        for ((path, bucket) in byFile) {
            if (maxFiles > 0 && emitted >= maxFiles)
                break
            if (emitted > 0)
                builder.append(',')
            emitted++
            builder.append(LintReportFormatter.jsonString(path))
            builder.append(':')
            appendBucketJson(builder, bucket)
        }
        builder.append('}')
    }

    /**
     * Serializes one [FileBucket] as `{"rule":[lines],"dynamic":[[line,"detail"]]}`.
     *
     * @param builder Output JSON buffer.
     * @param bucket File-scoped violations container.
     * @see [appendCompactByFileJson]
     */
    private fun appendBucketJson(builder: StringBuilder, bucket: FileBucket) {
        val dynamicByRule = LinkedHashMap<String, ArrayList<DynamicEntry>>()
        val sortedDynamic = bucket.dynamicEntries.sortedWith(
            compareBy(DynamicEntry::line, DynamicEntry::rule)
        )
        for (entry in sortedDynamic) {
            dynamicByRule.getOrPut(entry.rule) { ArrayList(2) }
                .add(entry)
        }

        val allRules = LinkedHashSet<String>(
            bucket.staticLinesByRule.size + dynamicByRule.size
        )
        allRules.addAll(bucket.staticLinesByRule.keys)
        allRules.addAll(dynamicByRule.keys)

        builder.append('{')
        val sortedRules = allRules.sorted()
        for (ruleIndex in sortedRules.indices) {
            if (ruleIndex > 0)
                builder.append(',')
            val rule = sortedRules[ruleIndex]
            builder.append(LintReportFormatter.jsonString(rule))
            builder.append(':')
            val staticLines = bucket.staticLinesByRule[rule]
            if (staticLines != null)
                appendIntArrayJson(builder, staticLines)
            else
                appendDynamicArrayJson(builder, dynamicByRule[rule].orEmpty())
        }
        builder.append('}')
    }

    /**
     * Serializes a deduplicated sorted integer array of line numbers into [builder].
     *
     * @param builder Output JSON buffer.
     * @param rawLines Line numbers for one static rule in one file.
     * @see [appendBucketJson]
     */
    private fun appendIntArrayJson(builder: StringBuilder, rawLines: List<Int>) {
        val sorted = rawLines.distinct()
            .sorted()
        builder.append('[')
        for (index in sorted.indices) {
            if (index > 0)
                builder.append(',')
            builder.append(sorted[index])
        }
        builder.append(']')
    }

    /**
     * Serializes dynamic `[line,"detail"]` pairs for one rule in one file into [builder].
     *
     * @param builder Output JSON buffer.
     * @param entries Ordered dynamic entries sharing a rule ID.
     * @see [appendBucketJson]
     */
    private fun appendDynamicArrayJson(builder: StringBuilder, entries: List<DynamicEntry>) {
        builder.append('[')
        for (index in entries.indices) {
            if (index > 0)
                builder.append(',')
            val entry = entries[index]
            builder.append('[')
            builder.append(entry.line)
            builder.append(',')
            builder.append(LintReportFormatter.jsonString(entry.detail))
            builder.append(']')
        }
        builder.append(']')
    }

    /**
     * Appends `"rules":{...}` mapping every active rule ID to its concise legend.
     *
     * @param builder Output JSON buffer.
     * @param aggregated Aggregated report metadata.
     * @see [formatCompactJson]
     */
    private fun appendCompactRulesJson(builder: StringBuilder, aggregated: AggregatedReport) {
        builder.append(",\"rules\":{")
        val sortedRules = aggregated.countsByRule.keys.sorted()
        var written = 0
        for (rule in sortedRules) {
            val legend = legendForRule(rule, aggregated.customLegends) ?: continue
            if (written > 0)
                builder.append(',')
            written++
            builder.append(LintReportFormatter.jsonString(rule))
            builder.append(':')
            builder.append(LintReportFormatter.jsonString(legend))
        }
        builder.append('}')
    }
}
