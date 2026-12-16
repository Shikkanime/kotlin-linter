package devtools.linter.gradle

import devtools.linter.ForbiddenPatternSpec
import devtools.linter.KotlinLinterEngine
import devtools.linter.LintRequest
import devtools.linter.LintSummary
import devtools.linter.formatting.CompactLintReportFormatter
import devtools.linter.formatting.LintOutputFormat
import devtools.linter.formatting.LintReportFormatter
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.options.Option

abstract class LintKotlinTask : DefaultTask() {
    @get:Internal
    abstract val baseDirectory: DirectoryProperty

    @get:Internal
    abstract val sourcePaths: ConfigurableFileCollection

    @get:Input
    abstract val excludedDirectories: SetProperty<String>

    @get:Input
    abstract val failOnViolation: Property<Boolean>

    @get:Input
    abstract val defaultFormat: Property<String>

    @get:Input
    abstract val complexityEnabled: Property<Boolean>

    @get:Input
    abstract val maxComplexity: Property<Int>

    @get:Input
    abstract val complexitySuffixes: SetProperty<String>

    @get:Input
    abstract val lineLengthEnabled: Property<Boolean>

    @get:Input
    abstract val maxLength: Property<Int>

    @get:Input
    abstract val lineLengthSuffixes: SetProperty<String>

    @get:Input
    abstract val unusedImportsEnabled: Property<Boolean>

    @get:Input
    abstract val unusedImportsSuffixes: SetProperty<String>

    @get:Input
    abstract val unusedFunctionsEnabled: Property<Boolean>

    @get:Input
    abstract val unusedFunctionsSuffixes: SetProperty<String>

    @get:Input
    abstract val checkPublicFunctions: Property<Boolean>

    @get:Input
    abstract val unusedFunctionExcludedPaths: SetProperty<String>

    @get:Input
    abstract val kdocEnabled: Property<Boolean>

    @get:Input
    abstract val kdocIncludePrivate: Property<Boolean>

    @get:Input
    abstract val kdocRequireReturn: Property<Boolean>

    @get:Input
    abstract val kdocRequireReturnForUnit: Property<Boolean>

    @get:Input
    abstract val kdocForbidSee: Property<Boolean>

    @get:Input
    abstract val kdocForbidOnProperties: Property<Boolean>

    @get:Input
    abstract val kdocExcludeTestFiles: Property<Boolean>

    @get:Input
    abstract val kdocSuffixes: SetProperty<String>

    @get:Input
    abstract val constantOrderEnabled: Property<Boolean>

    @get:Input
    abstract val constantOrderSuffixes: SetProperty<String>

    @get:Input
    abstract val nestedClassOrderEnabled: Property<Boolean>

    @get:Input
    abstract val nestedClassOrderSuffixes: SetProperty<String>

    @get:Input
    abstract val styleEnabled: Property<Boolean>

    @get:Input
    abstract val styleIfElseLayout: Property<Boolean>

    @get:Input
    abstract val styleIfElseBraces: Property<Boolean>

    @get:Input
    abstract val styleAccessorNewLine: Property<Boolean>

    @get:Input
    abstract val styleExpressionBodyNewLine: Property<Boolean>

    @get:Input
    abstract val styleExplicitReturnType: Property<Boolean>

    @get:Input
    abstract val styleRedundantUnitReturnType: Property<Boolean>

    @get:Input
    abstract val styleMethodReference: Property<Boolean>

    @get:Input
    abstract val styleChainedCallNewLine: Property<Boolean>

    @get:Input
    abstract val styleIndentation: Property<Boolean>

    @get:Input
    abstract val styleImmutableValGetter: Property<Boolean>

    @get:Input
    abstract val styleMergeableIfReturn: Property<Boolean>

    @get:Input
    abstract val styleConsecutiveFilter: Property<Boolean>

    @get:Input
    abstract val styleFilterNotNull: Property<Boolean>

    @get:Input
    abstract val styleMaxConditionOperands: Property<Int>

    @get:Input
    abstract val styleSuffixes: SetProperty<String>

    @get:Input
    abstract val conventionsEnabled: Property<Boolean>

    @get:Input
    abstract val conventionsRequirePackage: Property<Boolean>

    @get:Input
    abstract val conventionsForbiddenPathSegments: SetProperty<String>

    @get:Input
    abstract val conventionsDtoPathMarkers: SetProperty<String>

    @get:Input
    abstract val conventionsForbidDtoNullableDefaults: Property<Boolean>

    @get:Input
    abstract val conventionsOneDtoClassPerFile: Property<Boolean>

    @get:Input
    abstract val conventionsInternalPaths: SetProperty<String>

    @get:Input
    abstract val conventionsRequireBacktickTestNames: Property<Boolean>

    @get:Input
    abstract val conventionsRequireDisplayName: Property<Boolean>

    @get:Input
    abstract val conventionsRequireMockKExtension: Property<Boolean>

    @get:Input
    abstract val conventionsForbidDirectMockK: Property<Boolean>

    @get:Input
    abstract val conventionsForbidTestReturnType: Property<Boolean>

    @get:Input
    abstract val conventionsForbiddenPatterns: ListProperty<ForbiddenPatternSpec>

    @get:Input
    abstract val conventionsSuffixes: SetProperty<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "paths",
        description = "Files or directories to scan (comma-separated or repeated)."
    )
    abstract val targetPaths: ListProperty<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "max-complexity",
        description = "Override the maximum cognitive complexity threshold."
    )
    abstract val maxComplexityOption: Property<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "max-length",
        description = "Override the maximum code characters per line."
    )
    abstract val maxLengthOption: Property<String>

    @get:Input
    @get:Option(
        option = "explain",
        description = "Print line-by-line cognitive complexity increments."
    )
    abstract val explain: Property<Boolean>

    @get:Input
    @get:Option(
        option = "all",
        description = "Report every analyzed function in the complexity section."
    )
    abstract val showAll: Property<Boolean>

    @get:Input
    @get:Option(
        option = "json",
        description = "Emit machine-readable combined JSON output."
    )
    abstract val jsonOutput: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(
        option = "format",
        description = "Output format: grouped (default), flat, summary, json, or compact-json."
    )
    abstract val formatOption: Property<String>

    @get:Input
    @get:Option(
        option = "summary",
        description = "Print only per-rule counts and top affected files."
    )
    abstract val summaryOnly: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(
        option = "rules",
        description = "Filter output to specific rules or categories (comma-separated or repeated)."
    )
    abstract val ruleFilters: ListProperty<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "max-files",
        description = "Maximum number of affected files to display (0 for unlimited)."
    )
    abstract val maxFilesOption: Property<String>

    @get:Input
    @get:Option(
        option = "no-fail",
        description = "Always succeed even when lint violations are found."
    )
    abstract val noFail: Property<Boolean>

    /**
     * Runs all enabled lint rules directly in-process in a single parallel streaming pass.
     */
    @TaskAction
    fun runLint() {
        val resolvedComplexity = TaskOptionSupport.resolveNonNegativeInt(
            rawOverride = maxComplexityOption.orNull,
            optionName = "--max-complexity",
            defaultValue = maxComplexity.get()
        )
        val resolvedLength = TaskOptionSupport.resolveNonNegativeInt(
            rawOverride = maxLengthOption.orNull,
            optionName = "--max-length",
            defaultValue = maxLength.get()
        )
        val baseDir = baseDirectory.get()
            .asFile
            .toPath()
        val cliPaths = targetPaths.orElse(emptyList())
            .get()
        val roots = TaskOptionSupport.resolveScanRoots(
            baseDir = baseDir,
            cliPaths = cliPaths,
            configuredRoots = sourcePaths.files
        )

        val resolvedFormat = resolveOutputFormat()
        val maxFiles = resolveMaxFiles(resolvedFormat)
        val rawFilters = ruleFilters.orElse(emptyList())
            .get()

        val request = buildLintRequest(resolvedLength, cliPaths)
        val rawSummary = KotlinLinterEngine.lintPaths(roots, baseDir, request)
        val summary = CompactLintReportFormatter.filterSummaryByRules(rawSummary, rawFilters)
        val rendered = renderReport(
            summary = summary,
            format = resolvedFormat,
            resolvedComplexity = resolvedComplexity,
            resolvedLength = resolvedLength,
            maxFiles = maxFiles
        )

        println(rendered)

        val complexityViolationCount = summary.complexityReports.count { it.complexity > resolvedComplexity }
        val totalViolations = countTotalViolations(summary, complexityViolationCount)
        val shouldFail = failOnViolation.get() && !noFail.get()
        if (totalViolations > 0 && shouldFail) {
            throw GradleException(
                "Kotlin lint failed: $complexityViolationCount complexity, " +
                    "${summary.lineLengthViolations.size} line length, " +
                    "${summary.unusedImports.size} unused import(s), " +
                    "${summary.unusedFunctions.size} unused function(s), " +
                    "${summary.kdocViolations.size} KDoc, " +
                    "${summary.constantOrderViolations.size} constant order, " +
                    "${summary.nestedClassOrderViolations.size} nested class order, " +
                    "${summary.styleViolations.size} style, " +
                    "${summary.conventionViolations.size} convention(s)."
            )
        }
    }

    /**
     * Resolves the effective [LintOutputFormat] honoring `--format`, `--summary`, `--json`, and extension defaults.
     *
     * @return Selected [LintOutputFormat].
     */
    private fun resolveOutputFormat(): LintOutputFormat {
        val raw = when {
            formatOption.isPresent -> formatOption.get()
            summaryOnly.get() -> "summary"
            jsonOutput.get() -> "json"
            else -> defaultFormat.get()
        }
        return try {
            LintOutputFormat.parse(raw)
        } catch (exception: IllegalArgumentException) {
            throw GradleException(exception.message ?: "Invalid lint format '$raw'.", exception)
        }
    }

    /**
     * Resolves the `--max-files` cap for [format], defaulting to 15 in `--summary` mode.
     *
     * @param format Selected [LintOutputFormat].
     * @return Non-negative file limit (`0` means unlimited).
     */
    private fun resolveMaxFiles(format: LintOutputFormat): Int =
        if (maxFilesOption.isPresent)
            TaskOptionSupport.resolveNonNegativeInt(
                rawOverride = maxFilesOption.orNull,
                optionName = "--max-files",
                defaultValue = 0
            )
        else if (format == LintOutputFormat.SUMMARY)
            CompactLintReportFormatter.DEFAULT_SUMMARY_MAX_FILES
        else
            0

    /**
     * Renders [summary] using the requested [format].
     *
     * @param summary Filtered lint summary to render.
     * @param format Selected [LintOutputFormat].
     * @param resolvedComplexity Effective cognitive complexity limit.
     * @param resolvedLength Effective line length limit.
     * @param maxFiles Effective file cap (`0` for unlimited).
     * @return Rendered report text or JSON payload.
     */
    private fun renderReport(
        summary: LintSummary,
        format: LintOutputFormat,
        resolvedComplexity: Int,
        resolvedLength: Int,
        maxFiles: Int
    ): String =
        when (format) {
            LintOutputFormat.GROUPED -> CompactLintReportFormatter.formatGroupedText(
                summary = summary,
                maxComplexity = resolvedComplexity,
                maxLength = resolvedLength,
                showAll = showAll.get(),
                explain = explain.get(),
                maxFiles = maxFiles
            )
            LintOutputFormat.FLAT -> LintReportFormatter.formatCombinedText(
                summary = summary,
                complexityEnabled = complexityEnabled.get(),
                maxComplexity = resolvedComplexity,
                lineLengthEnabled = lineLengthEnabled.get(),
                maxLength = resolvedLength,
                unusedImportsEnabled = unusedImportsEnabled.get(),
                unusedFunctionsEnabled = unusedFunctionsEnabled.get(),
                kdocEnabled = kdocEnabled.get(),
                constantOrderEnabled = constantOrderEnabled.get(),
                nestedClassOrderEnabled = nestedClassOrderEnabled.get(),
                styleEnabled = styleEnabled.get(),
                conventionsEnabled = conventionsEnabled.get(),
                showAll = showAll.get(),
                explain = explain.get()
            )
            LintOutputFormat.SUMMARY -> CompactLintReportFormatter.formatSummaryText(
                summary = summary,
                maxComplexity = resolvedComplexity,
                maxFiles = maxFiles
            )
            LintOutputFormat.JSON -> LintReportFormatter.formatCombinedJson(
                summary = summary,
                maxComplexity = resolvedComplexity,
                maxLength = resolvedLength,
                showAll = showAll.get()
            )
            LintOutputFormat.COMPACT_JSON -> CompactLintReportFormatter.formatCompactJson(
                summary = summary,
                maxComplexity = resolvedComplexity,
                maxLength = resolvedLength,
                maxFiles = maxFiles
            )
        }

    /**
     * Computes the total number of violations in [summary] across all rules.
     *
     * @param summary Filtered [LintSummary].
     * @param complexityViolationCount Precomputed count of functions exceeding complexity limit.
     * @return Sum of all violations in [summary].
     */
    private fun countTotalViolations(summary: LintSummary, complexityViolationCount: Int): Int =
        complexityViolationCount +
            summary.lineLengthViolations.size +
            summary.unusedImports.size +
            summary.unusedFunctions.size +
            summary.kdocViolations.size +
            summary.constantOrderViolations.size +
            summary.nestedClassOrderViolations.size +
            summary.styleViolations.size +
            summary.conventionViolations.size

    /**
     * Builds a [LintRequest] from the task's configured inputs and CLI overrides.
     *
     * @param resolvedLength Effective line length limit.
     * @param cliPaths Explicit target paths passed via `--paths`.
     * @return Populated [LintRequest].
     */
    private fun buildLintRequest(resolvedLength: Int, cliPaths: List<String>): LintRequest =
        LintRequest(
            complexityEnabled = complexityEnabled.get(),
            complexitySuffixes = complexitySuffixes.get(),
            lineLengthEnabled = lineLengthEnabled.get(),
            lineLengthSuffixes = lineLengthSuffixes.get(),
            maxLineLength = resolvedLength,
            unusedImportsEnabled = unusedImportsEnabled.get(),
            unusedImportsSuffixes = unusedImportsSuffixes.get(),
            unusedFunctionsEnabled = unusedFunctionsEnabled.get(),
            unusedFunctionsSuffixes = unusedFunctionsSuffixes.get(),
            checkPublicFunctions = checkPublicFunctions.get() && cliPaths.isEmpty(),
            unusedFunctionExcludedPaths = unusedFunctionExcludedPaths.get(),
            kdocEnabled = kdocEnabled.get(),
            kdocIncludePrivate = kdocIncludePrivate.get(),
            kdocRequireReturn = kdocRequireReturn.get(),
            kdocRequireReturnForUnit = kdocRequireReturnForUnit.get(),
            kdocForbidSee = kdocForbidSee.get(),
            kdocForbidOnProperties = kdocForbidOnProperties.get(),
            kdocExcludeTestFiles = kdocExcludeTestFiles.get(),
            kdocSuffixes = kdocSuffixes.get(),
            constantOrderEnabled = constantOrderEnabled.get(),
            constantOrderSuffixes = constantOrderSuffixes.get(),
            nestedClassOrderEnabled = nestedClassOrderEnabled.get(),
            nestedClassOrderSuffixes = nestedClassOrderSuffixes.get(),
            styleEnabled = styleEnabled.get(),
            styleIfElseLayout = styleIfElseLayout.get(),
            styleIfElseBraces = styleIfElseBraces.get(),
            styleAccessorNewLine = styleAccessorNewLine.get(),
            styleExpressionBodyNewLine = styleExpressionBodyNewLine.get(),
            styleExplicitReturnType = styleExplicitReturnType.get(),
            styleRedundantUnitReturnType = styleRedundantUnitReturnType.get(),
            styleMethodReference = styleMethodReference.get(),
            styleChainedCallNewLine = styleChainedCallNewLine.get(),
            styleIndentation = styleIndentation.get(),
            styleImmutableValGetter = styleImmutableValGetter.get(),
            styleMergeableIfReturn = styleMergeableIfReturn.get(),
            styleConsecutiveFilter = styleConsecutiveFilter.get(),
            styleFilterNotNull = styleFilterNotNull.get(),
            styleMaxConditionOperands = styleMaxConditionOperands.get(),
            styleSuffixes = styleSuffixes.get(),
            conventionsEnabled = conventionsEnabled.get(),
            conventionsRequirePackage = conventionsRequirePackage.get(),
            conventionsForbiddenPathSegments = conventionsForbiddenPathSegments.get(),
            conventionsDtoPathMarkers = conventionsDtoPathMarkers.get(),
            conventionsForbidDtoNullableDefaults = conventionsForbidDtoNullableDefaults.get(),
            conventionsOneDtoClassPerFile = conventionsOneDtoClassPerFile.get(),
            conventionsInternalPaths = conventionsInternalPaths.get(),
            conventionsRequireBacktickTestNames = conventionsRequireBacktickTestNames.get(),
            conventionsRequireDisplayName = conventionsRequireDisplayName.get(),
            conventionsRequireMockKExtension = conventionsRequireMockKExtension.get(),
            conventionsForbidDirectMockK = conventionsForbidDirectMockK.get(),
            conventionsForbidTestReturnType = conventionsForbidTestReturnType.get(),
            conventionsForbiddenPatterns = conventionsForbiddenPatterns.get(),
            conventionsSuffixes = conventionsSuffixes.get(),
            excludedDirectories = excludedDirectories.get()
        )
}
