package devtools.linter

import devtools.linter.complexity.CognitiveComplexityRule
import devtools.linter.complexity.ParsedFileResult
import devtools.linter.conventions.CompiledForbiddenPattern
import devtools.linter.conventions.ConventionOptions
import devtools.linter.conventions.ForbiddenPatternCompiler
import devtools.linter.kdoc.KDocOptions
import devtools.linter.linelength.LineLengthStreamScanner
import devtools.linter.style.StyleOptions
import devtools.linter.unused.DeclaredFunction
import java.io.File
import java.io.FileInputStream
import java.io.Reader
import java.nio.file.Path

data class LintRequest(
    val complexityEnabled: Boolean = true,
    val complexitySuffixes: Set<String> = LinterDefaults.COMPLEXITY_SUFFIXES,
    val lineLengthEnabled: Boolean = true,
    val lineLengthSuffixes: Set<String> = LinterDefaults.LINE_LENGTH_SUFFIXES,
    val maxLineLength: Int = LinterDefaults.MAX_LINE_LENGTH,
    val unusedImportsEnabled: Boolean = true,
    val unusedImportsSuffixes: Set<String> = LinterDefaults.UNUSED_IMPORT_SUFFIXES,
    val unusedFunctionsEnabled: Boolean = true,
    val unusedFunctionsSuffixes: Set<String> = LinterDefaults.UNUSED_FUNCTION_SUFFIXES,
    val checkPublicFunctions: Boolean = true,
    val unusedFunctionExcludedPaths: Set<String> = emptySet(),
    val kdocEnabled: Boolean = true,
    val kdocIncludePrivate: Boolean = true,
    val kdocRequireReturn: Boolean = true,
    val kdocRequireReturnForUnit: Boolean = false,
    val kdocRequireSee: Boolean = true,
    val kdocRequireSeeMarkdownLink: Boolean = true,
    val kdocForbidOnProperties: Boolean = true,
    val kdocExcludeTestFiles: Boolean = true,
    val kdocSuffixes: Set<String> = LinterDefaults.KDOC_SUFFIXES,
    val constantOrderEnabled: Boolean = true,
    val constantOrderSuffixes: Set<String> = LinterDefaults.CONSTANT_ORDER_SUFFIXES,
    val nestedClassOrderEnabled: Boolean = true,
    val nestedClassOrderSuffixes: Set<String> = LinterDefaults.NESTED_CLASS_ORDER_SUFFIXES,
    val styleEnabled: Boolean = true,
    val styleIfElseLayout: Boolean = true,
    val styleIfElseBraces: Boolean = true,
    val styleAccessorNewLine: Boolean = true,
    val styleExpressionBodyNewLine: Boolean = true,
    val styleExplicitReturnType: Boolean = true,
    val styleRedundantUnitReturnType: Boolean = true,
    val styleMethodReference: Boolean = true,
    val styleChainedCallNewLine: Boolean = true,
    val styleMaxConditionOperands: Int = LinterDefaults.MAX_CONDITION_OPERANDS,
    val styleSuffixes: Set<String> = LinterDefaults.STYLE_SUFFIXES,
    val conventionsEnabled: Boolean = true,
    val conventionsRequirePackage: Boolean = true,
    val conventionsForbiddenPathSegments: Set<String> = emptySet(),
    val conventionsDtoPathMarkers: Set<String> = LinterDefaults.DTO_PATH_MARKERS,
    val conventionsForbidDtoNullableDefaults: Boolean = true,
    val conventionsOneDtoClassPerFile: Boolean = true,
    val conventionsInternalPaths: Set<String> = emptySet(),
    val conventionsRequireBacktickTestNames: Boolean = true,
    val conventionsRequireDisplayName: Boolean = true,
    val conventionsRequireMockKExtension: Boolean = true,
    val conventionsForbidDirectMockK: Boolean = true,
    val conventionsForbidTestReturnType: Boolean = true,
    val conventionsForbiddenPatterns: List<ForbiddenPatternSpec> = emptyList(),
    val conventionsSuffixes: Set<String> = LinterDefaults.CONVENTIONS_SUFFIXES,
    val excludedDirectories: Set<String> = LinterDefaults.EXCLUDED_DIRECTORIES
) {
    companion object {
        /**
         * Returns a [LintRequest] with every lint rule disabled so single-rule tasks can opt in
         * to one rule selectively.
         *
         * @param excludedDirectories Directory names skipped during file discovery.
         * @return [LintRequest] with all rules disabled.
         * @see [LintRequest]
         */
        fun none(
            excludedDirectories: Set<String> = LinterDefaults.EXCLUDED_DIRECTORIES
        ): LintRequest =
            LintRequest(
                complexityEnabled = false,
                lineLengthEnabled = false,
                unusedImportsEnabled = false,
                unusedFunctionsEnabled = false,
                kdocEnabled = false,
                constantOrderEnabled = false,
                nestedClassOrderEnabled = false,
                styleEnabled = false,
                conventionsEnabled = false,
                excludedDirectories = excludedDirectories
            )
    }
}

object KotlinLinterEngine {
    private class FileLintResult(
        val complexityReports: List<FunctionReport>,
        val lineLengthViolations: List<LineLengthViolation>,
        val unusedImports: List<UnusedImportViolation>,
        val unusedPrivateFunctions: List<UnusedFunctionViolation>,
        val nonPrivateDeclarations: List<DeclaredFunction>,
        val calledNames: Set<String>,
        val kdocViolations: List<KDocViolation>,
        val constantOrderViolations: List<ConstantOrderViolation>,
        val nestedClassOrderViolations: List<NestedClassOrderViolation>,
        val styleViolations: List<StyleViolation>,
        val conventionViolations: List<ConventionViolation>
    )

    private data class ActiveAnalysisOptions(
        val kdocOptions: KDocOptions,
        val styleOptions: StyleOptions,
        val compiledPatterns: List<CompiledForbiddenPattern>
    )

    private data class FileRuleFlags(
        val runComplexity: Boolean,
        val runLineLength: Boolean,
        val runUnusedImports: Boolean,
        val runUnusedFunctions: Boolean,
        val runKDoc: Boolean,
        val runConstantOrder: Boolean,
        val runNestedClassOrder: Boolean,
        val runStyle: Boolean,
        val runConventions: Boolean
    ) {
        val needsTokenParse: Boolean
            get() =
                hasCoreTokenRules || hasExtraTokenRules

        private val hasCoreTokenRules: Boolean
            get() =
                runComplexity || runUnusedImports || runUnusedFunctions

        private val hasExtraTokenRules: Boolean
            get() =
                runKDoc ||
                    runConstantOrder ||
                    runNestedClassOrder ||
                    runStyle ||
                    runConventions
    }

    private const val PARALLEL_THRESHOLD: Int = 8

    private val EMPTY_PARSED_RESULT = ParsedFileResult(
        complexityReports = emptyList(),
        unusedImports = emptyList(),
        unusedPrivateFunctions = emptyList(),
        nonPrivateDeclarations = emptyList(),
        calledNames = emptySet()
    )

    private val DISABLED_KDOC_OPTIONS = KDocOptions(enabled = false)
    private val DISABLED_STYLE_OPTIONS = StyleOptions(enabled = false)
    private val DISABLED_CONVENTION_OPTIONS = ConventionOptions(enabled = false)

    private val REUSABLE_LINE_BUFFER: ThreadLocal<CharArray> = ThreadLocal.withInitial {
        CharArray(16_384)
    }

    /**
     * Discovers matching project files once and executes all enabled lint rules in a single
     * parallel buffered pass, reading each file from disk strictly once.
     *
     * @param roots Files or directories to scan.
     * @param baseDirectory Optional base directory used to render relative display paths.
     * @param request Rule selection, suffixes, thresholds, and directory exclusions.
     * @param readerFactory Optional strategy used to open a [Reader] once per discovered file.
     * @return Aggregated [LintSummary] across all analyzed files and enabled rules.
     * @see [LintRequest]
     * @see [LintSummary]
     */
    fun lintPaths(
        roots: List<Path>,
        baseDirectory: Path? = null,
        request: LintRequest = LintRequest(),
        readerFactory: ((Path) -> Reader)? = null
    ): LintSummary {
        val startNanos = System.nanoTime()
        val unionSuffixes = collectActiveSuffixes(request)
        if (unionSuffixes.isEmpty())
            return emptySummary(startNanos)

        val files = FileScanner.discoverRawFiles(roots, unionSuffixes, request.excludedDirectories)
        if (files.isEmpty())
            return emptySummary(startNanos)

        val basePrefix = FileScanner.buildBasePrefix(baseDirectory)
        val activeOptions = buildActiveOptions(request)
        val perFileResults = analyzeAll(files, basePrefix, request, activeOptions, readerFactory)
        return aggregateResults(files.size, perFileResults, request, startNanos)
    }

    /**
     * Resolves active KDoc, style, and precompiled forbidden-pattern options for [request].
     *
     * @param request Active lint configuration for the current run.
     * @return Precomputed [ActiveAnalysisOptions] shared across files.
     * @see [lintPaths]
     */
    private fun buildActiveOptions(request: LintRequest): ActiveAnalysisOptions {
        val kdocOptions = if (request.kdocEnabled) {
            KDocOptions(
                enabled = true,
                includePrivate = request.kdocIncludePrivate,
                requireReturn = request.kdocRequireReturn,
                requireReturnForUnit = request.kdocRequireReturnForUnit,
                requireSee = request.kdocRequireSee,
                requireSeeMarkdownLink = request.kdocRequireSeeMarkdownLink,
                forbidOnProperties = request.kdocForbidOnProperties
            )
        } else {
            DISABLED_KDOC_OPTIONS
        }
        val styleOptions = if (request.styleEnabled) {
            StyleOptions(
                enabled = true,
                ifElseLayout = request.styleIfElseLayout,
                ifElseBraces = request.styleIfElseBraces,
                accessorNewLine = request.styleAccessorNewLine,
                expressionBodyNewLine = request.styleExpressionBodyNewLine,
                explicitReturnType = request.styleExplicitReturnType,
                redundantUnitReturnType = request.styleRedundantUnitReturnType,
                methodReference = request.styleMethodReference,
                chainedCallNewLine = request.styleChainedCallNewLine,
                maxConditionOperands = request.styleMaxConditionOperands
            )
        } else {
            DISABLED_STYLE_OPTIONS
        }
        val compiledPatterns = if (request.conventionsEnabled)
            ForbiddenPatternCompiler.compileAll(request.conventionsForbiddenPatterns)
        else
            emptyList()
        return ActiveAnalysisOptions(kdocOptions, styleOptions, compiledPatterns)
    }

    /**
     * Aggregates per-file findings and resolves cross-file unused non-private functions.
     *
     * @param fileCount Total number of analyzed files.
     * @param perFileResults Results produced for each analyzed file.
     * @param request Active lint configuration.
     * @param startNanos Monotonic start timestamp from [System.nanoTime].
     * @return Aggregated [LintSummary] across all rules.
     * @see [LintSummary]
     */
    private fun aggregateResults(
        fileCount: Int,
        perFileResults: List<FileLintResult>,
        request: LintRequest,
        startNanos: Long
    ): LintSummary {
        val complexityReports = ArrayList<FunctionReport>()
        val lineLengthViolations = ArrayList<LineLengthViolation>()
        val unusedImports = ArrayList<UnusedImportViolation>()
        val unusedFunctions = ArrayList<UnusedFunctionViolation>()
        val kdocViolations = ArrayList<KDocViolation>()
        val constantOrderViolations = ArrayList<ConstantOrderViolation>()
        val nestedClassOrderViolations = ArrayList<NestedClassOrderViolation>()
        val styleViolations = ArrayList<StyleViolation>()
        val conventionViolations = ArrayList<ConventionViolation>()

        for (result in perFileResults) {
            complexityReports.addAll(result.complexityReports)
            lineLengthViolations.addAll(result.lineLengthViolations)
            unusedImports.addAll(result.unusedImports)
            appendFilteredPrivateUnused(result.unusedPrivateFunctions, request, unusedFunctions)
            kdocViolations.addAll(result.kdocViolations)
            constantOrderViolations.addAll(result.constantOrderViolations)
            nestedClassOrderViolations.addAll(result.nestedClassOrderViolations)
            styleViolations.addAll(result.styleViolations)
            conventionViolations.addAll(result.conventionViolations)
        }

        if (request.unusedFunctionsEnabled)
            appendCrossFileUnusedFunctions(perFileResults, request, unusedFunctions)

        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L
        return LintSummary(
            analyzedFiles = fileCount,
            complexityReports = complexityReports,
            lineLengthViolations = lineLengthViolations,
            unusedImports = unusedImports,
            unusedFunctions = unusedFunctions,
            kdocViolations = kdocViolations,
            constantOrderViolations = constantOrderViolations,
            nestedClassOrderViolations = nestedClassOrderViolations,
            styleViolations = styleViolations,
            conventionViolations = conventionViolations,
            durationMillis = elapsedMillis
        )
    }

    /**
     * Appends file-local unused private function violations unless excluded by path prefix.
     *
     * @param candidates File-local unused private function findings.
     * @param request Active lint configuration with path exclusions.
     * @param target Output list receiving non-excluded violations.
     * @see [aggregateResults]
     */
    private fun appendFilteredPrivateUnused(
        candidates: List<UnusedFunctionViolation>,
        request: LintRequest,
        target: MutableList<UnusedFunctionViolation>
    ) {
        if (request.unusedFunctionExcludedPaths.isEmpty()) {
            target.addAll(candidates)
            return
        }
        for (violation in candidates) {
            if (!isExcludedPath(violation.path, request.unusedFunctionExcludedPaths))
                target.add(violation)
        }
    }

    /**
     * Resolves unused `internal` and `public` functions against the global set of call names.
     *
     * @param perFileResults Results produced for each analyzed file.
     * @param request Active lint configuration.
     * @param target Output list receiving unreferenced function findings.
     * @see [collectUnusedNonPrivateFromResult]
     */
    private fun appendCrossFileUnusedFunctions(
        perFileResults: List<FileLintResult>,
        request: LintRequest,
        target: MutableList<UnusedFunctionViolation>
    ) {
        val globalCalledNames = HashSet<String>(256)
        for (result in perFileResults)
            globalCalledNames.addAll(result.calledNames)

        for (result in perFileResults)
            collectUnusedNonPrivateFromResult(result, request, globalCalledNames, target)
    }

    /**
     * Emits unused non-private function findings from a single [result] against [globalCalledNames].
     *
     * @param result Single-file lint output containing candidate declarations.
     * @param request Active lint configuration.
     * @param globalCalledNames Union of all callable names observed across analyzed files.
     * @param target Output list receiving unused function findings.
     * @see [shouldReportNonPrivate]
     */
    private fun collectUnusedNonPrivateFromResult(
        result: FileLintResult,
        request: LintRequest,
        globalCalledNames: Set<String>,
        target: MutableList<UnusedFunctionViolation>
    ) {
        for (decl in result.nonPrivateDeclarations) {
            if (!shouldReportNonPrivate(decl, request))
                continue
            if (decl.simpleName !in globalCalledNames) {
                target.add(
                    UnusedFunctionViolation(
                        path = decl.path,
                        name = decl.qualifiedName,
                        line = decl.line,
                        visibility = decl.visibility
                    )
                )
            }
        }
    }

    /**
     * Determines whether an unreferenced non-private [decl] should be reported under [request].
     *
     * @param decl Candidate non-private function declaration.
     * @param request Active lint configuration.
     * @return True when [decl] is in scope and not excluded by path.
     * @see [collectUnusedNonPrivateFromResult]
     */
    private fun shouldReportNonPrivate(decl: DeclaredFunction, request: LintRequest): Boolean {
        if ((decl.visibility == "public" || decl.visibility == "protected") && !request.checkPublicFunctions)
            return false
        return !isExcludedPath(decl.path, request.unusedFunctionExcludedPaths)
    }

    /**
     * Checks whether [path] starts with any prefix in [excludedPrefixes].
     *
     * @param path Relative file display path.
     * @param excludedPrefixes Excluded path prefixes.
     * @return True when [path] is excluded.
     * @see [shouldReportNonPrivate]
     */
    private fun isExcludedPath(path: String, excludedPrefixes: Set<String>): Boolean {
        for (prefix in excludedPrefixes) {
            if (path.startsWith(prefix))
                return true
        }
        return false
    }

    /**
     * Runs [lintSingleFile] sequentially or via parallel stream depending on [files] count.
     *
     * @param files Discovered source files to inspect.
     * @param basePrefix Optional normalized base directory prefix.
     * @param request Active lint configuration.
     * @param activeOptions Precomputed rule options shared across files.
     * @param readerFactory Optional custom [Reader] factory for testing.
     * @return Per-file lint results in discovery order.
     * @see [lintSingleFile]
     */
    private fun analyzeAll(
        files: List<File>,
        basePrefix: String?,
        request: LintRequest,
        activeOptions: ActiveAnalysisOptions,
        readerFactory: ((Path) -> Reader)?
    ): List<FileLintResult> {
        if (files.size < PARALLEL_THRESHOLD) {
            return files.map { file ->
                lintSingleFile(file, basePrefix, request, activeOptions, readerFactory)
            }
        }

        return files.parallelStream()
            .map { file ->
                lintSingleFile(file, basePrefix, request, activeOptions, readerFactory)
            }
            .toList()
    }

    /**
     * Executes all enabled lint rules on [file] in a single streaming read.
     *
     * @param file Source file handle.
     * @param basePrefix Optional normalized base directory prefix.
     * @param request Active lint configuration.
     * @param activeOptions Precomputed rule options shared across files.
     * @param readerFactory Optional custom [Reader] factory for testing.
     * @return Collected [FileLintResult] for [file].
     * @see [executeSingleFileParse]
     */
    private fun lintSingleFile(
        file: File,
        basePrefix: String?,
        request: LintRequest,
        activeOptions: ActiveAnalysisOptions,
        readerFactory: ((Path) -> Reader)?
    ): FileLintResult {
        val displayPath = FileScanner.formatDisplayPath(file, basePrefix)
        val flags = resolveFileRuleFlags(displayPath, request)
        val lineScanner = if (flags.runLineLength)
            LineLengthStreamScanner(displayPath, request.maxLineLength)
        else
            null
        val kdocOptions = if (flags.runKDoc)
            activeOptions.kdocOptions
        else
            DISABLED_KDOC_OPTIONS
        val styleOptions = if (flags.runStyle)
            activeOptions.styleOptions
        else
            DISABLED_STYLE_OPTIONS
        val conventionOptions = if (flags.runConventions)
            buildConventionOptions(displayPath, request)
        else
            DISABLED_CONVENTION_OPTIONS
        val activePatterns = if (flags.runConventions)
            ForbiddenPatternCompiler.filterForPath(activeOptions.compiledPatterns, displayPath)
        else
            emptyList()

        val parsed = executeSingleFileParse(
            file = file,
            displayPath = displayPath,
            flags = flags,
            kdocOptions = kdocOptions,
            styleOptions = styleOptions,
            conventionOptions = conventionOptions,
            activePatterns = activePatterns,
            lineScanner = lineScanner,
            readerFactory = readerFactory
        )

        val pathViolations = if (flags.runConventions)
            checkForbiddenPathSegments(displayPath, request.conventionsForbiddenPathSegments)
        else
            emptyList()
        val combinedConventions = mergePathViolations(pathViolations, parsed.conventionViolations)

        return FileLintResult(
            complexityReports = parsed.complexityReports,
            lineLengthViolations = lineScanner?.finish() ?: emptyList(),
            unusedImports = parsed.unusedImports,
            unusedPrivateFunctions = parsed.unusedPrivateFunctions,
            nonPrivateDeclarations = parsed.nonPrivateDeclarations,
            calledNames = parsed.calledNames,
            kdocViolations = parsed.kdocViolations,
            constantOrderViolations = parsed.constantOrderViolations,
            nestedClassOrderViolations = parsed.nestedClassOrderViolations,
            styleViolations = parsed.styleViolations,
            conventionViolations = combinedConventions
        )
    }

    /**
     * Streams [file] once through either the token parser or the raw chunk scanner.
     *
     * @param file Source file handle.
     * @param displayPath Relative display path for findings.
     * @param flags Per-file rule activation flags.
     * @param kdocOptions KDoc rule options for this file.
     * @param styleOptions Style rule options for this file.
     * @param conventionOptions Convention rule options for this file.
     * @param activePatterns Precompiled forbidden patterns matching [displayPath].
     * @param lineScanner Optional line-length scanner fed per chunk.
     * @param readerFactory Optional custom [Reader] factory for testing.
     * @return Parsed token-based rule outputs for [file].
     * @see [CognitiveComplexityRule]
     */
    private fun executeSingleFileParse(
        file: File,
        displayPath: String,
        flags: FileRuleFlags,
        kdocOptions: KDocOptions,
        styleOptions: StyleOptions,
        conventionOptions: ConventionOptions,
        activePatterns: List<CompiledForbiddenPattern>,
        lineScanner: LineLengthStreamScanner?,
        readerFactory: ((Path) -> Reader)?
    ): ParsedFileResult =
        openFileReader(file, readerFactory)
            .use { activeReader ->
            if (flags.needsTokenParse) {
                CognitiveComplexityRule.analyzeAllRules(
                    reader = activeReader,
                    displayPath = displayPath,
                    scoreComplexity = flags.runComplexity,
                    checkUnusedImports = flags.runUnusedImports,
                    checkUnusedFunctions = flags.runUnusedFunctions,
                    kdocOptions = kdocOptions,
                    checkConstantOrder = flags.runConstantOrder,
                    checkNestedClassOrder = flags.runNestedClassOrder,
                    styleOptions = styleOptions,
                    conventionOptions = conventionOptions,
                    compiledPatterns = activePatterns
                ) { chunk, offset, count ->
                    lineScanner?.feed(chunk, offset, count)
                }
            } else {
                streamChunks(activeReader) { chunk, count ->
                    lineScanner?.feed(chunk, count)
                }
                EMPTY_PARSED_RESULT
            }
        }

    /**
     * Evaluates which lint rules apply to [displayPath] based on extension suffixes and exclusions.
     *
     * @param displayPath Relative display path.
     * @param request Active lint configuration.
     * @return [FileRuleFlags] controlling rule execution for [displayPath].
     * @see [lintSingleFile]
     */
    private fun resolveFileRuleFlags(displayPath: String, request: LintRequest): FileRuleFlags =
        FileRuleFlags(
            runComplexity = shouldRunRule(request.complexityEnabled, displayPath, request.complexitySuffixes),
            runLineLength = shouldRunRule(request.lineLengthEnabled, displayPath, request.lineLengthSuffixes),
            runUnusedImports = shouldRunRule(
                request.unusedImportsEnabled,
                displayPath,
                request.unusedImportsSuffixes
            ),
            runUnusedFunctions = shouldRunRule(
                request.unusedFunctionsEnabled,
                displayPath,
                request.unusedFunctionsSuffixes
            ),
            runKDoc = shouldRunKDoc(displayPath, request),
            runConstantOrder = shouldRunRule(
                request.constantOrderEnabled,
                displayPath,
                request.constantOrderSuffixes
            ),
            runNestedClassOrder = shouldRunRule(
                request.nestedClassOrderEnabled,
                displayPath,
                request.nestedClassOrderSuffixes
            ),
            runStyle = shouldRunRule(request.styleEnabled, displayPath, request.styleSuffixes),
            runConventions = shouldRunRule(
                request.conventionsEnabled,
                displayPath,
                request.conventionsSuffixes
            )
        )

    /**
     * Resolves file-specific convention options (DTO, internal visibility, test checks) for [displayPath].
     *
     * @param displayPath Relative display path.
     * @param request Active lint configuration.
     * @return File-scoped [ConventionOptions].
     * @see [ConventionOptions]
     */
    private fun buildConventionOptions(displayPath: String, request: LintRequest): ConventionOptions {
        val isDto = !isTestPath(displayPath) && matchesAnyMarker(displayPath, request.conventionsDtoPathMarkers)
        val internalLabel = firstMatchingPrefix(displayPath, request.conventionsInternalPaths)
        return ConventionOptions(
            enabled = true,
            requirePackageDeclaration = request.conventionsRequirePackage,
            isDtoFile = isDto,
            forbidDtoNullableDefaults = request.conventionsForbidDtoNullableDefaults,
            oneDtoClassPerFile = request.conventionsOneDtoClassPerFile,
            requireInternalTopLevel = internalLabel != null,
            internalPathLabel = internalLabel ?: "",
            isTestFile = isTestExecutionPath(displayPath),
            isMockKBuilderFile = displayPath.endsWith("Builder.kt"),
            requireBacktickTestNames = request.conventionsRequireBacktickTestNames,
            requireDisplayName = request.conventionsRequireDisplayName,
            requireMockKExtension = request.conventionsRequireMockKExtension,
            forbidDirectMockK = request.conventionsForbidDirectMockK,
            forbidTestReturnType = request.conventionsForbidTestReturnType
        )
    }

    /**
     * Reports any forbidden directory segment present inside [displayPath].
     *
     * @param displayPath Relative display path.
     * @param segments Configured forbidden path segments.
     * @return List of `forbidden-path-prefix` violations for [displayPath].
     * @see [ConventionViolation]
     */
    private fun checkForbiddenPathSegments(
        displayPath: String,
        segments: Set<String>
    ): List<ConventionViolation> {
        if (segments.isEmpty())
            return emptyList()
        var violations: ArrayList<ConventionViolation>? = null
        for (segment in segments) {
            if (displayPath.contains(segment)) {
                val target = violations
                    ?: ArrayList<ConventionViolation>(1)
                        .also { violations = it }
                target.add(
                    ConventionViolation(
                        path = displayPath,
                        rule = "forbidden-path-prefix",
                        line = 1,
                        message = "Source path contains forbidden segment '$segment'; " +
                            "omit the package prefix directory."
                    )
                )
            }
        }
        return violations ?: emptyList()
    }

    /**
     * Combines path-based convention violations with parser-collected convention violations.
     *
     * @param pathViolations Violations raised from the file path itself.
     * @param parsedViolations Violations raised during token parsing.
     * @return Combined violation list without copying when either input is empty.
     * @see [lintSingleFile]
     */
    private fun mergePathViolations(
        pathViolations: List<ConventionViolation>,
        parsedViolations: List<ConventionViolation>
    ): List<ConventionViolation> {
        if (pathViolations.isEmpty())
            return parsedViolations
        if (parsedViolations.isEmpty())
            return pathViolations
        val combined = ArrayList<ConventionViolation>(pathViolations.size + parsedViolations.size)
        combined.addAll(pathViolations)
        combined.addAll(parsedViolations)
        return combined
    }

    /**
     * Checks whether [path] contains any marker substring from [markers].
     *
     * @param path Relative display path.
     * @param markers Substring markers to search for.
     * @return True when any marker occurs in [path].
     * @see [buildConventionOptions]
     */
    private fun matchesAnyMarker(path: String, markers: Set<String>): Boolean {
        for (marker in markers) {
            if (path.contains(marker))
                return true
        }
        return false
    }

    /**
     * Returns the first prefix in [prefixes] that [path] starts with, or null if none match.
     *
     * @param path Relative display path.
     * @param prefixes Candidate path prefixes.
     * @return First matching prefix, or null.
     * @see [buildConventionOptions]
     */
    private fun firstMatchingPrefix(path: String, prefixes: Set<String>): String? {
        for (prefix in prefixes) {
            if (path.startsWith(prefix))
                return prefix
        }
        return null
    }

    /**
     * Determines whether KDoc checks should run on [displayPath] under [request].
     *
     * @param displayPath Relative display path.
     * @param request Active lint configuration.
     * @return True when KDoc rules apply to [displayPath].
     * @see [isTestPath]
     */
    private fun shouldRunKDoc(displayPath: String, request: LintRequest): Boolean {
        if (!shouldRunRule(request.kdocEnabled, displayPath, request.kdocSuffixes))
            return false
        if (request.kdocExcludeTestFiles && isTestPath(displayPath))
            return false
        return true
    }

    /**
     * Returns whether [displayPath] belongs to any test or test-fixture source set.
     *
     * @param displayPath Relative display path.
     * @return True for `test`, `integrationTest`, `perfTest`, or `testFixtures` paths.
     * @see [shouldRunKDoc]
     */
    private fun isTestPath(displayPath: String): Boolean =
        isTestExecutionPath(displayPath) || isTestFixturesPath(displayPath)

    /**
     * Returns whether [displayPath] belongs to an executable test source set (`test`,
     * `integrationTest`, or `perfTest`).
     *
     * @param displayPath Relative display path.
     * @return True when [displayPath] holds test cases rather than test fixtures.
     * @see [buildConventionOptions]
     */
    private fun isTestExecutionPath(displayPath: String): Boolean =
        matchesSourceSet(displayPath, "test") ||
            matchesSourceSet(displayPath, "integrationTest") ||
            matchesSourceSet(displayPath, "perfTest")

    /**
     * Returns whether [displayPath] belongs to a `testFixtures` source set.
     *
     * @param displayPath Relative display path.
     * @return True when [displayPath] is inside `testFixtures`.
     * @see [isTestPath]
     */
    private fun isTestFixturesPath(displayPath: String): Boolean =
        matchesSourceSet(displayPath, "testFixtures")

    /**
     * Checks whether [displayPath] sits inside the named Gradle [sourceSet] directory.
     *
     * @param displayPath Relative display path.
     * @param sourceSet Gradle source set directory name.
     * @return True when [displayPath] matches [sourceSet].
     * @see [isTestPath]
     */
    private fun matchesSourceSet(displayPath: String, sourceSet: String): Boolean {
        if (displayPath.contains("/$sourceSet/"))
            return true
        return displayPath.startsWith("src/$sourceSet/") || displayPath.startsWith("$sourceSet/")
    }

    /**
     * Opens a streaming UTF-8 [Reader] for [file], delegating to [readerFactory] if provided.
     *
     * @param file Source file to open.
     * @param readerFactory Optional custom [Reader] factory.
     * @return Open [Reader] positioned at the start of [file].
     * @see [FastUtf8Reader]
     */
    private fun openFileReader(file: File, readerFactory: ((Path) -> Reader)?): Reader =
        if (readerFactory != null)
            readerFactory(file.toPath())
        else
            FastUtf8Reader(FileInputStream(file))

    /**
     * Streams [reader] chunks into [onChunk] without token parsing when only line-length runs.
     *
     * @param reader Open source reader.
     * @param onChunk Callback invoked for each read character chunk.
     * @see [LineLengthStreamScanner]
     */
    private fun streamChunks(reader: Reader, onChunk: (CharArray, Int) -> Unit) {
        val buffer = REUSABLE_LINE_BUFFER.get()
        while (true) {
            val readCount = reader.read(buffer, 0, buffer.size)
            if (readCount <= 0)
                break
            onChunk(buffer, readCount)
        }
    }

    /**
     * Checks whether an individual rule is enabled and matches [displayPath] by filename suffix.
     *
     * @param enabled Rule activation flag.
     * @param displayPath Relative display path.
     * @param suffixes Allowed filename suffixes for the rule.
     * @return True when the rule should execute on [displayPath].
     * @see [resolveFileRuleFlags]
     */
    private fun shouldRunRule(enabled: Boolean, displayPath: String, suffixes: Set<String>): Boolean =
        enabled && matchesAnySuffix(displayPath, suffixes)

    /**
     * Checks whether [path] ends with any suffix in [suffixes].
     *
     * @param path Relative display path.
     * @param suffixes Allowed filename suffixes.
     * @return True when at least one suffix matches.
     * @see [shouldRunRule]
     */
    private fun matchesAnySuffix(path: String, suffixes: Set<String>): Boolean =
        suffixes.any { suffix -> path.endsWith(suffix) }

    /**
     * Collects the union of filename suffixes across all rules enabled in [request].
     *
     * @param request Active lint configuration.
     * @return Combined set of file suffixes to discover.
     * @see [lintPaths]
     */
    private fun collectActiveSuffixes(request: LintRequest): Set<String> {
        val result = LinkedHashSet<String>()
        if (request.complexityEnabled)
            result.addAll(request.complexitySuffixes)
        if (request.lineLengthEnabled)
            result.addAll(request.lineLengthSuffixes)
        if (request.unusedImportsEnabled)
            result.addAll(request.unusedImportsSuffixes)
        if (request.unusedFunctionsEnabled)
            result.addAll(request.unusedFunctionsSuffixes)
        if (request.kdocEnabled)
            result.addAll(request.kdocSuffixes)
        if (request.constantOrderEnabled)
            result.addAll(request.constantOrderSuffixes)
        if (request.nestedClassOrderEnabled)
            result.addAll(request.nestedClassOrderSuffixes)
        if (request.styleEnabled)
            result.addAll(request.styleSuffixes)
        if (request.conventionsEnabled)
            result.addAll(request.conventionsSuffixes)
        return result
    }

    /**
     * Builds an empty [LintSummary] when no matching source files exist to analyze.
     *
     * @param startNanos Monotonic start timestamp from [System.nanoTime].
     * @return Zero-file [LintSummary].
     * @see [LintSummary]
     */
    private fun emptySummary(startNanos: Long): LintSummary =
        LintSummary(
            analyzedFiles = 0,
            complexityReports = emptyList(),
            lineLengthViolations = emptyList(),
            durationMillis = (System.nanoTime() - startNanos) / 1_000_000L
        )
}
