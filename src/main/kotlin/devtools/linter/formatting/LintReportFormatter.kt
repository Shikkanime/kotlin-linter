package devtools.linter.formatting

import devtools.linter.ConstantOrderViolation
import devtools.linter.ConventionViolation
import devtools.linter.FunctionReport
import devtools.linter.Increment
import devtools.linter.KDocViolation
import devtools.linter.LineLengthViolation
import devtools.linter.LintSummary
import devtools.linter.NestedClassOrderViolation
import devtools.linter.StyleViolation
import devtools.linter.UnusedFunctionViolation
import devtools.linter.UnusedImportViolation

object LintReportFormatter {
    /**
     * Formats a cognitive complexity report as human-readable text.
     *
     * @param reports Every analyzed function report.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param showAll When true, includes functions within [maxComplexity] as well as violations.
     * @param explain When true, prints line-by-line complexity increments.
     * @return Rendered multi-line text report.
     * @see [FunctionReport]
     */
    fun formatComplexityText(
        reports: List<FunctionReport>,
        maxComplexity: Int,
        showAll: Boolean,
        explain: Boolean
    ): String {
        val violations = reports.filter { it.complexity > maxComplexity }
        val shown = if (showAll)
            reports
        else
            violations

        val builder = StringBuilder()
        for (report in shown) {
            val status = if (report.complexity > maxComplexity)
                "OVER"
            else
                "OK"
            builder.append(
                "${report.path}:${report.line}: ${report.name} = ${report.complexity} " +
                    "[$status, limit $maxComplexity]\n"
            )
            if (explain)
                appendExplainLines(builder, report)
        }

        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append(
            "${violations.size} function(s) over cognitive complexity $maxComplexity " +
                "(out of ${reports.size} analyzed)."
        )
        return builder.toString()
    }

    /**
     * Formats a cognitive complexity report as pretty-printed JSON.
     *
     * @param reports Every analyzed function report.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param showAll When true, includes functions within [maxComplexity] as well as violations.
     * @return Indented JSON payload.
     * @see [FunctionReport]
     */
    fun formatComplexityJson(
        reports: List<FunctionReport>,
        maxComplexity: Int,
        showAll: Boolean
    ): String {
        val violations = reports.filter { it.complexity > maxComplexity }
        val shown = if (showAll)
            reports
        else
            violations

        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"maxComplexity\": $maxComplexity,\n")
        builder.append("  \"totalFunctions\": ${reports.size},\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"functions\": [")
        appendFunctionsJson(builder, shown, maxComplexity, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats line length violations as human-readable text.
     *
     * @param violations All detected line length violations.
     * @param maxLength Configured maximum characters per code line.
     * @param countOnly When true, prints one `count path` line per file instead of individual lines.
     * @return Rendered multi-line text report.
     * @see [LineLengthViolation]
     */
    fun formatLineLengthText(
        violations: List<LineLengthViolation>,
        maxLength: Int,
        countOnly: Boolean
    ): String {
        val builder = StringBuilder()
        if (countOnly) {
            appendLineLengthCounts(builder, violations)
        } else {
            for ((path, line, length, content) in violations) {
                builder.append("$path:$line: $length chars\n")
                builder.append("    $content\n")
            }
        }

        val affectedFiles = violations.mapTo(HashSet(), LineLengthViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append(
            "${violations.size} code line(s) over $maxLength characters in $affectedFiles file(s)."
        )
        return builder.toString()
    }

    /**
     * Formats line length violations as pretty-printed JSON.
     *
     * @param violations All detected line length violations.
     * @param maxLength Configured maximum characters per code line.
     * @return Indented JSON payload.
     * @see [LineLengthViolation]
     */
    fun formatLineLengthJson(
        violations: List<LineLengthViolation>,
        maxLength: Int
    ): String {
        val affectedFiles = violations.mapTo(HashSet(), LineLengthViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"maxLength\": $maxLength,\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendLineLengthViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats unused import violations as human-readable text.
     *
     * @param violations All detected unused imports.
     * @return Rendered multi-line text report.
     * @see [UnusedImportViolation]
     */
    fun formatUnusedImportsText(violations: List<UnusedImportViolation>): String {
        val builder = StringBuilder()
        for ((path, line, importPath) in violations)
            builder.append("$path:$line: unused import $importPath\n")

        val affectedFiles = violations.mapTo(HashSet(), UnusedImportViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} unused import(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats unused import violations as pretty-printed JSON.
     *
     * @param violations All detected unused imports.
     * @return Indented JSON payload.
     * @see [UnusedImportViolation]
     */
    fun formatUnusedImportsJson(violations: List<UnusedImportViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), UnusedImportViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendUnusedImportsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats unused function violations as human-readable text.
     *
     * @param violations All detected unused functions.
     * @return Rendered multi-line text report.
     * @see [UnusedFunctionViolation]
     */
    fun formatUnusedFunctionsText(violations: List<UnusedFunctionViolation>): String {
        val builder = StringBuilder()
        for ((path, name, line, visibility) in violations) {
            builder.append(
                "$path:$line: unused $visibility " +
                    "function $name\n"
            )
        }

        val affectedFiles = violations.mapTo(HashSet(), UnusedFunctionViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} unused function(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats unused function violations as pretty-printed JSON.
     *
     * @param violations All detected unused functions.
     * @return Indented JSON payload.
     * @see [UnusedFunctionViolation]
     */
    fun formatUnusedFunctionsJson(violations: List<UnusedFunctionViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), UnusedFunctionViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendUnusedFunctionsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats KDoc completeness violations as human-readable text.
     *
     * @param violations All detected KDoc violations.
     * @return Rendered multi-line text report.
     * @see [KDocViolation]
     */
    fun formatKDocText(violations: List<KDocViolation>): String {
        val builder = StringBuilder()
        for ((path, name, line, missing) in violations) {
            val details = missing.joinToString(", ")
            builder.append("$path:$line: $name ($details)\n")
        }

        val affectedFiles = violations.mapTo(HashSet(), KDocViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} KDoc violation(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats KDoc completeness violations as pretty-printed JSON.
     *
     * @param violations All detected KDoc violations.
     * @return Indented JSON payload.
     * @see [KDocViolation]
     */
    fun formatKDocJson(violations: List<KDocViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), KDocViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendKDocViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats constant-ordering violations as human-readable text.
     *
     * @param violations All detected constant-order violations.
     * @return Rendered multi-line text report.
     * @see [ConstantOrderViolation]
     */
    fun formatConstantOrderText(violations: List<ConstantOrderViolation>): String {
        val builder = StringBuilder()
        for ((path, containerName, memberName, line) in violations) {
            builder.append(
                "$path:$line: constant '$memberName' " +
                    "must be placed at the start of $containerName\n"
            )
        }

        val affectedFiles = violations.mapTo(HashSet(), ConstantOrderViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} constant order violation(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats constant-ordering violations as pretty-printed JSON.
     *
     * @param violations All detected constant-order violations.
     * @return Indented JSON payload.
     * @see [ConstantOrderViolation]
     */
    fun formatConstantOrderJson(violations: List<ConstantOrderViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), ConstantOrderViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendConstantOrderViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats nested-class-ordering violations as human-readable text.
     *
     * @param violations All detected nested-class-order violations.
     * @return Rendered multi-line text report.
     * @see [NestedClassOrderViolation]
     */
    fun formatNestedClassOrderText(violations: List<NestedClassOrderViolation>): String {
        val builder = StringBuilder()
        for ((path, containerName, nestedClassName, line) in violations) {
            builder.append(
                "$path:$line: nested class '$nestedClassName' " +
                    "must be placed at the start of $containerName\n"
            )
        }

        val affectedFiles = violations.mapTo(HashSet(), NestedClassOrderViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} nested class order violation(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats nested-class-ordering violations as pretty-printed JSON.
     *
     * @param violations All detected nested-class-order violations.
     * @return Indented JSON payload.
     * @see [NestedClassOrderViolation]
     */
    fun formatNestedClassOrderJson(violations: List<NestedClassOrderViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), NestedClassOrderViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendNestedClassOrderViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats Kotlin style violations as human-readable text.
     *
     * @param violations All detected style violations.
     * @return Rendered multi-line text report.
     * @see [StyleViolation]
     */
    fun formatStyleText(violations: List<StyleViolation>): String {
        val builder = StringBuilder()
        for ((path, rule, line, message) in violations) {
            builder.append(
                "$path:$line: [$rule] $message\n"
            )
        }

        val affectedFiles = violations.mapTo(HashSet(), StyleViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} style violation(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats Kotlin style violations as pretty-printed JSON.
     *
     * @param violations All detected style violations.
     * @return Indented JSON payload.
     * @see [StyleViolation]
     */
    fun formatStyleJson(violations: List<StyleViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), StyleViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendStyleViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats Kotlin convention violations as human-readable text.
     *
     * @param violations All detected convention violations.
     * @return Rendered multi-line text report.
     * @see [ConventionViolation]
     */
    fun formatConventionsText(violations: List<ConventionViolation>): String {
        val builder = StringBuilder()
        for ((path, rule, line, message) in violations) {
            builder.append(
                "$path:$line: [$rule] $message\n"
            )
        }

        val affectedFiles = violations.mapTo(HashSet(), ConventionViolation::path).size
        if (builder.isNotEmpty())
            builder.append('\n')
        builder.append("${violations.size} convention violation(s) in $affectedFiles file(s).")
        return builder.toString()
    }

    /**
     * Formats Kotlin convention violations as pretty-printed JSON.
     *
     * @param violations All detected convention violations.
     * @return Indented JSON payload.
     * @see [ConventionViolation]
     */
    fun formatConventionsJson(violations: List<ConventionViolation>): String {
        val affectedFiles = violations.mapTo(HashSet(), ConventionViolation::path).size
        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"violationCount\": ${violations.size},\n")
        builder.append("  \"fileCount\": $affectedFiles,\n")
        builder.append("  \"violations\": [")
        appendConventionViolationsJson(builder, violations, "  ")
        builder.append("]\n}")
        return builder.toString()
    }

    /**
     * Formats a combined unified lint run as human-readable text.
     *
     * @param summary Combined analysis summary across enabled rules.
     * @param complexityEnabled Whether cognitive complexity was executed.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param lineLengthEnabled Whether line length was executed.
     * @param maxLength Configured maximum code line length.
     * @param unusedImportsEnabled Whether unused imports were checked.
     * @param unusedFunctionsEnabled Whether unused functions were checked.
     * @param kdocEnabled Whether KDoc completeness was checked.
     * @param constantOrderEnabled Whether constant placement at class start was checked.
     * @param nestedClassOrderEnabled Whether nested class placement at class start was checked.
     * @param styleEnabled Whether Kotlin layout and condition style rules were checked.
     * @param conventionsEnabled Whether project and test conventions were checked.
     * @param showAll When true, prints all analyzed functions for complexity.
     * @param explain When true, prints line-by-line complexity increments.
     * @return Rendered multi-section lint report.
     * @see [LintSummary]
     */
    fun formatCombinedText(
        summary: LintSummary,
        complexityEnabled: Boolean,
        maxComplexity: Int,
        lineLengthEnabled: Boolean,
        maxLength: Int,
        unusedImportsEnabled: Boolean = false,
        unusedFunctionsEnabled: Boolean = false,
        kdocEnabled: Boolean = false,
        constantOrderEnabled: Boolean = false,
        nestedClassOrderEnabled: Boolean = false,
        styleEnabled: Boolean = false,
        conventionsEnabled: Boolean = false,
        showAll: Boolean,
        explain: Boolean
    ): String {
        val sections = mutableListOf<String>()
        if (complexityEnabled) {
            sections.add(
                formatComplexityText(summary.complexityReports, maxComplexity, showAll, explain)
            )
        }
        if (lineLengthEnabled) {
            sections.add(
                formatLineLengthText(summary.lineLengthViolations, maxLength, countOnly = false)
            )
        }
        if (unusedImportsEnabled)
            sections.add(formatUnusedImportsText(summary.unusedImports))
        if (unusedFunctionsEnabled)
            sections.add(formatUnusedFunctionsText(summary.unusedFunctions))
        if (kdocEnabled)
            sections.add(formatKDocText(summary.kdocViolations))
        if (constantOrderEnabled)
            sections.add(formatConstantOrderText(summary.constantOrderViolations))
        if (nestedClassOrderEnabled)
            sections.add(formatNestedClassOrderText(summary.nestedClassOrderViolations))
        if (styleEnabled)
            sections.add(formatStyleText(summary.styleViolations))
        if (conventionsEnabled)
            sections.add(formatConventionsText(summary.conventionViolations))

        sections.add(
            "Linted ${summary.analyzedFiles} file(s) in ${summary.durationMillis} ms."
        )
        return sections.joinToString("\n\n")
    }

    /**
     * Formats a combined unified lint run as pretty-printed JSON.
     *
     * @param summary Combined analysis summary across enabled rules.
     * @param maxComplexity Configured maximum cognitive complexity threshold.
     * @param maxLength Configured maximum code line length.
     * @param showAll When true, includes non-violating functions in the complexity section.
     * @return Indented JSON payload.
     * @see [LintSummary]
     */
    fun formatCombinedJson(
        summary: LintSummary,
        maxComplexity: Int,
        maxLength: Int,
        showAll: Boolean
    ): String {
        val complexityViolations = summary.complexityReports.filter { it.complexity > maxComplexity }
        val shownFunctions = if (showAll)
            summary.complexityReports
        else
            complexityViolations
        val lineLengthFiles = summary.lineLengthViolations
            .mapTo(HashSet(), LineLengthViolation::path)
            .size
        val unusedImportFiles = summary.unusedImports
            .mapTo(HashSet(), UnusedImportViolation::path)
            .size
        val unusedFunctionFiles = summary.unusedFunctions
            .mapTo(HashSet(), UnusedFunctionViolation::path)
            .size
        val kdocFiles = summary.kdocViolations
            .mapTo(HashSet(), KDocViolation::path)
            .size
        val constantOrderFiles = summary.constantOrderViolations
            .mapTo(HashSet(), ConstantOrderViolation::path)
            .size
        val nestedClassOrderFiles = summary.nestedClassOrderViolations
            .mapTo(HashSet(), NestedClassOrderViolation::path)
            .size
        val styleFiles = summary.styleViolations
            .mapTo(HashSet(), StyleViolation::path)
            .size
        val conventionFiles = summary.conventionViolations
            .mapTo(HashSet(), ConventionViolation::path)
            .size

        val builder = StringBuilder()
        builder.append("{\n")
        builder.append("  \"analyzedFiles\": ${summary.analyzedFiles},\n")
        builder.append("  \"durationMillis\": ${summary.durationMillis},\n")
        builder.append("  \"complexity\": {\n")
        builder.append("    \"maxComplexity\": $maxComplexity,\n")
        builder.append("    \"totalFunctions\": ${summary.complexityReports.size},\n")
        builder.append("    \"violationCount\": ${complexityViolations.size},\n")
        builder.append("    \"functions\": [")
        appendFunctionsJson(builder, shownFunctions, maxComplexity, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"lineLength\": {\n")
        builder.append("    \"maxLength\": $maxLength,\n")
        builder.append("    \"violationCount\": ${summary.lineLengthViolations.size},\n")
        builder.append("    \"fileCount\": $lineLengthFiles,\n")
        builder.append("    \"violations\": [")
        appendLineLengthViolationsJson(builder, summary.lineLengthViolations, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"unusedImports\": {\n")
        builder.append("    \"violationCount\": ${summary.unusedImports.size},\n")
        builder.append("    \"fileCount\": $unusedImportFiles,\n")
        builder.append("    \"violations\": [")
        appendUnusedImportsJson(builder, summary.unusedImports, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"unusedFunctions\": {\n")
        builder.append("    \"violationCount\": ${summary.unusedFunctions.size},\n")
        builder.append("    \"fileCount\": $unusedFunctionFiles,\n")
        builder.append("    \"violations\": [")
        appendUnusedFunctionsJson(builder, summary.unusedFunctions, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"kdoc\": {\n")
        builder.append("    \"violationCount\": ${summary.kdocViolations.size},\n")
        builder.append("    \"fileCount\": $kdocFiles,\n")
        builder.append("    \"violations\": [")
        appendKDocViolationsJson(builder, summary.kdocViolations, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"constantOrder\": {\n")
        builder.append("    \"violationCount\": ${summary.constantOrderViolations.size},\n")
        builder.append("    \"fileCount\": $constantOrderFiles,\n")
        builder.append("    \"violations\": [")
        appendConstantOrderViolationsJson(builder, summary.constantOrderViolations, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"nestedClassOrder\": {\n")
        builder.append("    \"violationCount\": ${summary.nestedClassOrderViolations.size},\n")
        builder.append("    \"fileCount\": $nestedClassOrderFiles,\n")
        builder.append("    \"violations\": [")
        appendNestedClassOrderViolationsJson(builder, summary.nestedClassOrderViolations, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"style\": {\n")
        builder.append("    \"violationCount\": ${summary.styleViolations.size},\n")
        builder.append("    \"fileCount\": $styleFiles,\n")
        builder.append("    \"violations\": [")
        appendStyleViolationsJson(builder, summary.styleViolations, "    ")
        builder.append("]\n  },\n")
        builder.append("  \"conventions\": {\n")
        builder.append("    \"violationCount\": ${summary.conventionViolations.size},\n")
        builder.append("    \"fileCount\": $conventionFiles,\n")
        builder.append("    \"violations\": [")
        appendConventionViolationsJson(builder, summary.conventionViolations, "    ")
        builder.append("]\n  }\n}")
        return builder.toString()
    }

    /**
     * Appends line-by-line cognitive complexity increment explanations for [report].
     *
     * @param builder Output buffer receiving rendered lines.
     * @param report Function complexity report to explain.
     * @see [formatComplexityText]
     */
    internal fun appendExplainLines(builder: StringBuilder, report: FunctionReport) {
        for (increment in report.increments) {
            val penalty = if (increment.nesting > 0)
                " (+${increment.base} + ${increment.nesting} nesting)"
            else
                " (+${increment.base})"
            builder.append("    L${increment.line}: +${increment.total} ${increment.reason}$penalty\n")
        }
    }

    /**
     * Appends per-file line-length violation counts sorted by descending count.
     *
     * @param builder Output buffer receiving count rows.
     * @param violations All detected line-length violations.
     * @see [formatLineLengthText]
     */
    private fun appendLineLengthCounts(
        builder: StringBuilder,
        violations: List<LineLengthViolation>
    ) {
        val counts = LinkedHashMap<String, Int>()
        for (violation in violations)
            counts[violation.path] = (counts[violation.path] ?: 0) + 1

        val sorted = counts.entries.sortedWith(
            compareByDescending(Map.Entry<String, Int>::value)
                .thenBy(Map.Entry<String, Int>::key)
        )
        for ((path, count) in sorted)
            builder.append("%4d  %s\n".format(count, path))
    }

    /**
     * Appends JSON elements for [functions] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param functions Function complexity reports to serialize.
     * @param maxComplexity Configured complexity limit.
     * @param indent Base indentation prefix.
     * @see [formatComplexityJson]
     */
    private fun appendFunctionsJson(
        builder: StringBuilder,
        functions: List<FunctionReport>,
        maxComplexity: Int,
        indent: String
    ) {
        if (functions.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        functions.forEachIndexed { index, report ->
            val exceeds = report.complexity > maxComplexity
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(report.path)},\n")
            builder.append("$fieldIndent\"name\": ${jsonString(report.name)},\n")
            builder.append("$fieldIndent\"line\": ${report.line},\n")
            builder.append("$fieldIndent\"complexity\": ${report.complexity},\n")
            builder.append("$fieldIndent\"exceedsLimit\": $exceeds,\n")
            builder.append("$fieldIndent\"increments\": [")
            appendIncrementsJson(builder, report.increments, fieldIndent)
            builder.append("]\n$itemIndent}")
            if (index < functions.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for complexity [increments] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param increments Increments belonging to one function report.
     * @param indent Base indentation prefix.
     * @see [appendFunctionsJson]
     */
    private fun appendIncrementsJson(
        builder: StringBuilder,
        increments: List<Increment>,
        indent: String
    ) {
        if (increments.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        increments.forEachIndexed { index, increment ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"line\": ${increment.line},\n")
            builder.append("$fieldIndent\"reason\": ${jsonString(increment.reason)},\n")
            builder.append("$fieldIndent\"base\": ${increment.base},\n")
            builder.append("$fieldIndent\"nesting\": ${increment.nesting},\n")
            builder.append("$fieldIndent\"total\": ${increment.total}\n")
            builder.append("$itemIndent}")
            if (index < increments.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for line-length [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatLineLengthJson]
     */
    private fun appendLineLengthViolationsJson(
        builder: StringBuilder,
        violations: List<LineLengthViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line},\n")
            builder.append("$fieldIndent\"length\": ${violation.length},\n")
            builder.append("$fieldIndent\"content\": ${jsonString(violation.content)}\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for unused-import [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatUnusedImportsJson]
     */
    private fun appendUnusedImportsJson(
        builder: StringBuilder,
        violations: List<UnusedImportViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line},\n")
            builder.append("$fieldIndent\"importPath\": ${jsonString(violation.importPath)}\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for unused-function [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatUnusedFunctionsJson]
     */
    private fun appendUnusedFunctionsJson(
        builder: StringBuilder,
        violations: List<UnusedFunctionViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"name\": ${jsonString(violation.name)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line},\n")
            builder.append("$fieldIndent\"visibility\": ${jsonString(violation.visibility)}\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for KDoc [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatKDocJson]
     */
    private fun appendKDocViolationsJson(
        builder: StringBuilder,
        violations: List<KDocViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            val missingJson = violation.missing.joinToString(", ", transform = ::jsonString)
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"name\": ${jsonString(violation.name)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line},\n")
            builder.append("$fieldIndent\"missing\": [$missingJson]\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for constant-order [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatConstantOrderJson]
     */
    private fun appendConstantOrderViolationsJson(
        builder: StringBuilder,
        violations: List<ConstantOrderViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"container\": ${jsonString(violation.containerName)},\n")
            builder.append("$fieldIndent\"member\": ${jsonString(violation.memberName)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line}\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for nested-class-order [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatNestedClassOrderJson]
     */
    private fun appendNestedClassOrderViolationsJson(
        builder: StringBuilder,
        violations: List<NestedClassOrderViolation>,
        indent: String
    ) {
        if (violations.isEmpty())
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        violations.forEachIndexed { index, violation ->
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(violation.path)},\n")
            builder.append("$fieldIndent\"container\": ${jsonString(violation.containerName)},\n")
            builder.append("$fieldIndent\"nestedClass\": ${jsonString(violation.nestedClassName)},\n")
            builder.append("$fieldIndent\"line\": ${violation.line}\n")
            builder.append("$itemIndent}")
            if (index < violations.lastIndex)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Appends JSON elements for style [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatStyleJson]
     */
    private fun appendStyleViolationsJson(
        builder: StringBuilder,
        violations: List<StyleViolation>,
        indent: String
    ) {
        appendRuleMessageViolationsJson(
            builder = builder,
            size = violations.size,
            indent = indent,
            pathAt = { violations[it].path },
            ruleAt = { violations[it].rule },
            lineAt = { violations[it].line },
            messageAt = { violations[it].message }
        )
    }

    /**
     * Appends JSON elements for convention [violations] inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param violations Violations to serialize.
     * @param indent Base indentation prefix.
     * @see [formatConventionsJson]
     */
    private fun appendConventionViolationsJson(
        builder: StringBuilder,
        violations: List<ConventionViolation>,
        indent: String
    ) {
        appendRuleMessageViolationsJson(
            builder = builder,
            size = violations.size,
            indent = indent,
            pathAt = { violations[it].path },
            ruleAt = { violations[it].rule },
            lineAt = { violations[it].line },
            messageAt = { violations[it].message }
        )
    }

    /**
     * Appends generic `(path, rule, line, message)` JSON objects inside an array literal.
     *
     * @param builder Output JSON buffer.
     * @param size Number of violations to serialize.
     * @param indent Base indentation prefix.
     * @param pathAt Accessor returning the file path at an index.
     * @param ruleAt Accessor returning the rule identifier at an index.
     * @param lineAt Accessor returning the line number at an index.
     * @param messageAt Accessor returning the violation message at an index.
     * @see [appendStyleViolationsJson]
     */
    private fun appendRuleMessageViolationsJson(
        builder: StringBuilder,
        size: Int,
        indent: String,
        pathAt: (Int) -> String,
        ruleAt: (Int) -> String,
        lineAt: (Int) -> Int,
        messageAt: (Int) -> String
    ) {
        if (size == 0)
            return

        val itemIndent = "$indent  "
        val fieldIndent = "$indent    "
        builder.append('\n')
        for (index in 0 until size) {
            builder.append("$itemIndent{\n")
            builder.append("$fieldIndent\"path\": ${jsonString(pathAt(index))},\n")
            builder.append("$fieldIndent\"rule\": ${jsonString(ruleAt(index))},\n")
            builder.append("$fieldIndent\"line\": ${lineAt(index)},\n")
            builder.append("$fieldIndent\"message\": ${jsonString(messageAt(index))}\n")
            builder.append("$itemIndent}")
            if (index < size - 1)
                builder.append(',')
            builder.append('\n')
        }
        builder.append(indent)
    }

    /**
     * Escapes and quotes [value] as a valid JSON string literal.
     *
     * @param value Raw string value.
     * @return Quoted, JSON-escaped string.
     * @see [appendEscapedJsonChar]
     */
    internal fun jsonString(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        for (character in value)
            appendEscapedJsonChar(builder, character)
        builder.append('"')
        return builder.toString()
    }

    /**
     * Appends one JSON-escaped representation of [character] to [builder].
     *
     * @param builder Output JSON buffer.
     * @param character Source character to escape.
     * @see [jsonString]
     */
    private fun appendEscapedJsonChar(builder: StringBuilder, character: Char) {
        when (character) {
            '"' -> builder.append("\\\"")
            '\\' -> builder.append("\\\\")
            '\b' -> builder.append("\\b")
            '\u000C' -> builder.append("\\f")
            '\n' -> builder.append("\\n")
            '\r' -> builder.append("\\r")
            '\t' -> builder.append("\\t")
            else -> appendControlOrLiteral(builder, character)
        }
    }

    /**
     * Formats control characters below ASCII space as `\uXXXX` and writes others verbatim.
     *
     * @param builder Output JSON buffer.
     * @param character Source character to append.
     * @see [appendEscapedJsonChar]
     */
    private fun appendControlOrLiteral(builder: StringBuilder, character: Char) {
        if (character < ' ')
            builder.append("\\u%04x".format(character.code))
        else
            builder.append(character)
    }
}
