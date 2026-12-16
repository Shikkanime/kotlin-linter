package devtools.linter.gradle

import devtools.linter.ForbiddenPatternSpec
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

abstract class CheckConventionsTask : DefaultTask() {
    @get:Internal
    abstract val baseDirectory: DirectoryProperty

    @get:Internal
    abstract val sourcePaths: ConfigurableFileCollection

    @get:Input
    abstract val suffixes: SetProperty<String>

    @get:Input
    abstract val requirePackage: Property<Boolean>

    @get:Input
    abstract val forbiddenPathSegments: SetProperty<String>

    @get:Input
    abstract val dtoPathMarkers: SetProperty<String>

    @get:Input
    abstract val forbidDtoNullableDefaults: Property<Boolean>

    @get:Input
    abstract val oneDtoClassPerFile: Property<Boolean>

    @get:Input
    abstract val internalPaths: SetProperty<String>

    @get:Input
    abstract val requireBacktickTestNames: Property<Boolean>

    @get:Input
    abstract val requireDisplayName: Property<Boolean>

    @get:Input
    abstract val requireMockKExtension: Property<Boolean>

    @get:Input
    abstract val forbidDirectMockK: Property<Boolean>

    @get:Input
    abstract val forbidTestReturnType: Property<Boolean>

    @get:Input
    abstract val forbiddenPatterns: ListProperty<ForbiddenPatternSpec>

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
        description = "Always succeed even when convention violations are found."
    )
    abstract val noFail: Property<Boolean>

    /**
     * Scans Kotlin files for package, path, DTO, visibility, test, and forbidden-pattern violations.
     *
     * @see [KotlinLinterEngine]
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
                conventionsEnabled = true,
                conventionsRequirePackage = requirePackage.get(),
                conventionsForbiddenPathSegments = forbiddenPathSegments.get(),
                conventionsDtoPathMarkers = dtoPathMarkers.get(),
                conventionsForbidDtoNullableDefaults = forbidDtoNullableDefaults.get(),
                conventionsOneDtoClassPerFile = oneDtoClassPerFile.get(),
                conventionsInternalPaths = internalPaths.get(),
                conventionsRequireBacktickTestNames = requireBacktickTestNames.get(),
                conventionsRequireDisplayName = requireDisplayName.get(),
                conventionsRequireMockKExtension = requireMockKExtension.get(),
                conventionsForbidDirectMockK = forbidDirectMockK.get(),
                conventionsForbidTestReturnType = forbidTestReturnType.get(),
                conventionsForbiddenPatterns = forbiddenPatterns.get(),
                conventionsSuffixes = suffixes.get()
            )
        val violations = KotlinLinterEngine.lintPaths(roots, baseDir, request).conventionViolations

        val rendered = if (jsonOutput.get())
            LintReportFormatter.formatConventionsJson(violations)
        else
            LintReportFormatter.formatConventionsText(violations)

        println(rendered)

        val shouldFail = failOnViolation.get() && !noFail.get()
        if (violations.isNotEmpty() && shouldFail)
            throw GradleException("${violations.size} Kotlin convention violation(s) found.")
    }
}
