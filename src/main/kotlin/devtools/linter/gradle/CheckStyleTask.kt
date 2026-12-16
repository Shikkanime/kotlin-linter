package devtools.linter.gradle

import devtools.linter.KotlinLinterEngine
import devtools.linter.LintRequest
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

abstract class CheckStyleTask : DefaultTask() {
    @get:Internal
    abstract val baseDirectory: DirectoryProperty

    @get:Internal
    abstract val sourcePaths: ConfigurableFileCollection

    @get:Input
    abstract val suffixes: SetProperty<String>

    @get:Input
    abstract val ifElseLayout: Property<Boolean>

    @get:Input
    abstract val ifElseBraces: Property<Boolean>

    @get:Input
    abstract val accessorNewLine: Property<Boolean>

    @get:Input
    abstract val expressionBodyNewLine: Property<Boolean>

    @get:Input
    abstract val explicitReturnType: Property<Boolean>

    @get:Input
    abstract val redundantUnitReturnType: Property<Boolean>

    @get:Input
    abstract val methodReference: Property<Boolean>

    @get:Input
    abstract val chainedCallNewLine: Property<Boolean>

    @get:Input
    abstract val indentation: Property<Boolean>

    @get:Input
    abstract val immutableValGetter: Property<Boolean>

    @get:Input
    abstract val mergeableIfReturn: Property<Boolean>

    @get:Input
    abstract val consecutiveFilter: Property<Boolean>

    @get:Input
    abstract val filterNotNull: Property<Boolean>

    @get:Input
    abstract val maxConditionOperands: Property<Int>

    @get:Input
    abstract val excludedDirectories: SetProperty<String>

    @get:Input
    abstract val failOnViolation: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(
        option = "paths",
        description = "Files or directories to scan (comma-separated or repeated)."
    )
    abstract val targetPaths: ListProperty<String>

    @get:Input
    @get:Option(
        option = "json",
        description = "Emit machine-readable JSON output."
    )
    abstract val jsonOutput: Property<Boolean>

    @get:Input
    @get:Option(
        option = "no-fail",
        description = "Always succeed even when style violations are found."
    )
    abstract val noFail: Property<Boolean>

    /**
     * Scans Kotlin files for layout, explicit return type, and boolean condition-operand violations.
     */
    @TaskAction
    fun runCheck() {
        val baseDir = baseDirectory.get()
            .asFile
            .toPath()
        val roots = TaskOptionSupport.resolveScanRoots(
            baseDir = baseDir,
            cliPaths = targetPaths.orElse(emptyList())
                .get(),
            configuredRoots = sourcePaths.files
        )

        val request = LintRequest.none(excludedDirectories.get())
            .copy(
                styleEnabled = true,
            styleIfElseLayout = ifElseLayout.get(),
            styleIfElseBraces = ifElseBraces.get(),
            styleAccessorNewLine = accessorNewLine.get(),
            styleExpressionBodyNewLine = expressionBodyNewLine.get(),
            styleExplicitReturnType = explicitReturnType.get(),
            styleRedundantUnitReturnType = redundantUnitReturnType.get(),
            styleMethodReference = methodReference.get(),
            styleChainedCallNewLine = chainedCallNewLine.get(),
            styleIndentation = indentation.get(),
            styleImmutableValGetter = immutableValGetter.get(),
            styleMergeableIfReturn = mergeableIfReturn.get(),
            styleConsecutiveFilter = consecutiveFilter.get(),
            styleFilterNotNull = filterNotNull.get(),
            styleMaxConditionOperands = maxConditionOperands.get(),
            styleSuffixes = suffixes.get()
        )
        val violations = KotlinLinterEngine.lintPaths(roots, baseDir, request).styleViolations

        val rendered = if (jsonOutput.get())
            LintReportFormatter.formatStyleJson(violations)
        else
            LintReportFormatter.formatStyleText(violations)

        println(rendered)

        val shouldFail = failOnViolation.get() && !noFail.get()
        if (violations.isNotEmpty() && shouldFail)
            throw GradleException("${violations.size} Kotlin style violation(s) found.")
    }
}
