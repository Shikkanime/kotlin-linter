package devtools.linter.gradle

import devtools.linter.LinterDefaults
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider

// Instantiated reflectively by Gradle through the generated plugin descriptor.
@Suppress("unused")
class KotlinLinterPlugin : Plugin<Project> {
    companion object {
        const val EXTENSION_NAME: String = "kotlinLinter"
        const val LINT_TASK_NAME: String = "lintKotlin"
        const val COMPLEXITY_TASK_NAME: String = "checkComplexity"
        const val LINE_LENGTH_TASK_NAME: String = "checkLineLength"
        const val UNUSED_IMPORTS_TASK_NAME: String = "checkUnusedImports"
        const val UNUSED_FUNCTIONS_TASK_NAME: String = "checkUnusedFunctions"
        const val KDOC_TASK_NAME: String = "checkKDoc"
        const val CONSTANT_ORDER_TASK_NAME: String = "checkConstantOrder"
        const val NESTED_CLASS_ORDER_TASK_NAME: String = "checkNestedClassOrder"
        const val STYLE_TASK_NAME: String = "checkStyle"
        const val CONVENTIONS_TASK_NAME: String = "checkConventions"
    }

    override fun apply(target: Project) {
        val extension = createExtension(target)
        registerComplexityTask(target, extension)
        registerLineLengthTask(target, extension)
        registerUnusedImportsTask(target, extension)
        registerUnusedFunctionsTask(target, extension)
        registerKDocTask(target, extension)
        registerConstantOrderTask(target, extension)
        registerNestedClassOrderTask(target, extension)
        registerStyleTask(target, extension)
        registerConventionsTask(target, extension)
        registerCombinedLintTask(target, extension)
    }

    /**
     * Creates and configures the `kotlinLinter` Gradle extension with default rule conventions.
     *
     * @param target Gradle project receiving the extension.
     * @return Configured [KotlinLinterExtension].
     */
    private fun createExtension(target: Project): KotlinLinterExtension {
        val extension = target.extensions.create(
            EXTENSION_NAME,
            KotlinLinterExtension::class.java
        )
        extension.excludedDirectories.convention(LinterDefaults.EXCLUDED_DIRECTORIES)
        extension.failOnViolation.convention(true)
        extension.outputFormat.convention("grouped")

        configureCoreRuleConventions(extension)
        configureDocAndOrderConventions(extension)
        configureStyleAndConventionDefaults(extension)

        return extension
    }

    /**
     * Sets default conventions for complexity, line length, unused imports, and unused functions.
     *
     * @param extension Gradle extension instance to configure.
     */
    private fun configureCoreRuleConventions(extension: KotlinLinterExtension) {
        extension.complexity.enabled.convention(true)
        extension.complexity.maxComplexity.convention(LinterDefaults.MAX_COMPLEXITY)
        extension.complexity.suffixes.convention(LinterDefaults.COMPLEXITY_SUFFIXES)

        extension.lineLength.enabled.convention(true)
        extension.lineLength.maxLength.convention(LinterDefaults.MAX_LINE_LENGTH)
        extension.lineLength.suffixes.convention(LinterDefaults.LINE_LENGTH_SUFFIXES)

        extension.unusedImports.enabled.convention(true)
        extension.unusedImports.suffixes.convention(LinterDefaults.UNUSED_IMPORT_SUFFIXES)

        extension.unusedFunctions.enabled.convention(true)
        extension.unusedFunctions.checkPublic.convention(true)
        extension.unusedFunctions.suffixes.convention(LinterDefaults.UNUSED_FUNCTION_SUFFIXES)
        extension.unusedFunctions.excludedPaths.convention(emptySet())
    }

    /**
     * Sets default conventions for KDoc, constant order, and nested class order rules.
     *
     * @param extension Gradle extension instance to configure.
     */
    private fun configureDocAndOrderConventions(extension: KotlinLinterExtension) {
        extension.kdoc.enabled.convention(true)
        extension.kdoc.includePrivate.convention(true)
        extension.kdoc.requireReturn.convention(true)
        extension.kdoc.requireReturnForUnit.convention(false)
        extension.kdoc.forbidSee.convention(true)
        extension.kdoc.forbidOnProperties.convention(true)
        extension.kdoc.excludeTestFiles.convention(true)
        extension.kdoc.suffixes.convention(LinterDefaults.KDOC_SUFFIXES)

        extension.constantOrder.enabled.convention(true)
        extension.constantOrder.suffixes.convention(LinterDefaults.CONSTANT_ORDER_SUFFIXES)

        extension.nestedClassOrder.enabled.convention(true)
        extension.nestedClassOrder.suffixes.convention(LinterDefaults.NESTED_CLASS_ORDER_SUFFIXES)
    }

    /**
     * Sets default conventions for style and project/test convention rules.
     *
     * @param extension Gradle extension instance to configure.
     */
    private fun configureStyleAndConventionDefaults(extension: KotlinLinterExtension) {
        extension.style.enabled.convention(true)
        extension.style.ifElseLayout.convention(true)
        extension.style.ifElseBraces.convention(true)
        extension.style.accessorNewLine.convention(true)
        extension.style.expressionBodyNewLine.convention(true)
        extension.style.explicitReturnType.convention(true)
        extension.style.redundantUnitReturnType.convention(true)
        extension.style.methodReference.convention(true)
        extension.style.chainedCallNewLine.convention(true)
        extension.style.indentation.convention(true)
        extension.style.immutableValGetter.convention(true)
        extension.style.mergeableIfReturn.convention(true)
        extension.style.consecutiveFilter.convention(true)
        extension.style.filterNotNull.convention(true)
        extension.style.maxConditionOperands.convention(LinterDefaults.MAX_CONDITION_OPERANDS)
        extension.style.suffixes.convention(LinterDefaults.STYLE_SUFFIXES)

        extension.conventions.enabled.convention(true)
        extension.conventions.requirePackage.convention(true)
        extension.conventions.forbiddenPathSegments.convention(emptySet())
        extension.conventions.dtoPathMarkers.convention(LinterDefaults.DTO_PATH_MARKERS)
        extension.conventions.forbidDtoNullableDefaults.convention(true)
        extension.conventions.oneDtoClassPerFile.convention(true)
        extension.conventions.internalPaths.convention(emptySet())
        extension.conventions.requireBacktickTestNames.convention(true)
        extension.conventions.requireDisplayName.convention(true)
        extension.conventions.requireMockKExtension.convention(true)
        extension.conventions.forbidDirectMockK.convention(true)
        extension.conventions.forbidTestReturnType.convention(true)
        extension.conventions.forbiddenPatterns.convention(emptyList())
        extension.conventions.suffixes.convention(LinterDefaults.CONVENTIONS_SUFFIXES)
    }

    /**
     * Registers the standalone `checkComplexity` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckComplexityTask] provider.
     */
    private fun registerComplexityTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckComplexityTask> =
        target.tasks.register(COMPLEXITY_TASK_NAME, CheckComplexityTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin cognitive complexity (Sonar S3776)."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.maxComplexity.convention(extension.complexity.maxComplexity)
            task.suffixes.convention(extension.complexity.suffixes)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.explain.convention(false)
            task.showAll.convention(false)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkLineLength` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckLineLengthTask] provider.
     */
    private fun registerLineLengthTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckLineLengthTask> =
        target.tasks.register(LINE_LENGTH_TASK_NAME, CheckLineLengthTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin code line length (leading indentation and comments excluded)."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.maxLength.convention(extension.lineLength.maxLength)
            task.suffixes.convention(extension.lineLength.suffixes)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.countOnly.convention(false)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkUnusedImports` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckUnusedImportsTask] provider.
     */
    private fun registerUnusedImportsTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckUnusedImportsTask> =
        target.tasks.register(UNUSED_IMPORTS_TASK_NAME, CheckUnusedImportsTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin files for unused or duplicate imports."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.unusedImports.suffixes)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkUnusedFunctions` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckUnusedFunctionsTask] provider.
     */
    private fun registerUnusedFunctionsTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckUnusedFunctionsTask> =
        target.tasks.register(UNUSED_FUNCTIONS_TASK_NAME, CheckUnusedFunctionsTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin files for unused functions."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.unusedFunctions.suffixes)
            task.checkPublic.convention(extension.unusedFunctions.checkPublic)
            task.excludedPaths.convention(extension.unusedFunctions.excludedPaths)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.privateOnly.convention(false)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkKDoc` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckKDocTask] provider.
     */
    private fun registerKDocTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckKDocTask> =
        target.tasks.register(KDOC_TASK_NAME, CheckKDocTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin documentation rules on functions and properties."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.kdoc.suffixes)
            task.includePrivate.convention(extension.kdoc.includePrivate)
            task.requireReturn.convention(extension.kdoc.requireReturn)
            task.requireReturnForUnit.convention(extension.kdoc.requireReturnForUnit)
            task.forbidSee.convention(extension.kdoc.forbidSee)
            task.forbidOnProperties.convention(extension.kdoc.forbidOnProperties)
            task.excludeTestFiles.convention(extension.kdoc.excludeTestFiles)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkConstantOrder` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckConstantOrderTask] provider.
     */
    private fun registerConstantOrderTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckConstantOrderTask> =
        target.tasks.register(CONSTANT_ORDER_TASK_NAME, CheckConstantOrderTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks that constants are declared at the start of Kotlin classes."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.constantOrder.suffixes)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkNestedClassOrder` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckNestedClassOrderTask] provider.
     */
    private fun registerNestedClassOrderTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckNestedClassOrderTask> =
        target.tasks.register(
            NESTED_CLASS_ORDER_TASK_NAME,
            CheckNestedClassOrderTask::class.java
        ) { task ->
            task.group = "verification"
            task.description = "Checks that nested classes are declared at the start of Kotlin classes."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.nestedClassOrder.suffixes)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkStyle` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckStyleTask] provider.
     */
    private fun registerStyleTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckStyleTask> =
        target.tasks.register(STYLE_TASK_NAME, CheckStyleTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin layout, explicit return types, and boolean conditions."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.style.suffixes)
            task.ifElseLayout.convention(extension.style.ifElseLayout)
            task.ifElseBraces.convention(extension.style.ifElseBraces)
            task.accessorNewLine.convention(extension.style.accessorNewLine)
            task.expressionBodyNewLine.convention(extension.style.expressionBodyNewLine)
            task.explicitReturnType.convention(extension.style.explicitReturnType)
            task.redundantUnitReturnType.convention(extension.style.redundantUnitReturnType)
            task.methodReference.convention(extension.style.methodReference)
            task.chainedCallNewLine.convention(extension.style.chainedCallNewLine)
            task.indentation.convention(extension.style.indentation)
            task.immutableValGetter.convention(extension.style.immutableValGetter)
            task.mergeableIfReturn.convention(extension.style.mergeableIfReturn)
            task.consecutiveFilter.convention(extension.style.consecutiveFilter)
            task.filterNotNull.convention(extension.style.filterNotNull)
            task.maxConditionOperands.convention(extension.style.maxConditionOperands)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the standalone `checkConventions` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [CheckConventionsTask] provider.
     */
    private fun registerConventionsTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<CheckConventionsTask> =
        target.tasks.register(CONVENTIONS_TASK_NAME, CheckConventionsTask::class.java) { task ->
            task.group = "verification"
            task.description = "Checks Kotlin package, path, DTO, visibility, test, and pattern rules."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.suffixes.convention(extension.conventions.suffixes)
            task.requirePackage.convention(extension.conventions.requirePackage)
            task.forbiddenPathSegments.convention(extension.conventions.forbiddenPathSegments)
            task.dtoPathMarkers.convention(extension.conventions.dtoPathMarkers)
            task.forbidDtoNullableDefaults.convention(extension.conventions.forbidDtoNullableDefaults)
            task.oneDtoClassPerFile.convention(extension.conventions.oneDtoClassPerFile)
            task.internalPaths.convention(extension.conventions.internalPaths)
            task.requireBacktickTestNames.convention(extension.conventions.requireBacktickTestNames)
            task.requireDisplayName.convention(extension.conventions.requireDisplayName)
            task.requireMockKExtension.convention(extension.conventions.requireMockKExtension)
            task.forbidDirectMockK.convention(extension.conventions.forbidDirectMockK)
            task.forbidTestReturnType.convention(extension.conventions.forbidTestReturnType)
            task.forbiddenPatterns.convention(extension.conventions.forbiddenPatterns)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.jsonOutput.convention(false)
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Registers the unified single-pass `lintKotlin` Gradle task on [target].
     *
     * @param target Gradle project receiving the task.
     * @param extension Shared plugin extension providing default task inputs.
     * @return Registered [LintKotlinTask] provider.
     */
    private fun registerCombinedLintTask(
        target: Project,
        extension: KotlinLinterExtension
    ): TaskProvider<LintKotlinTask> =
        target.tasks.register(LINT_TASK_NAME, LintKotlinTask::class.java) { task ->
            task.group = "verification"
            task.description = "Runs all enabled Kotlin lint rules in a single parallel streaming pass."
            task.baseDirectory.set(target.layout.projectDirectory)
            task.sourcePaths.from(extension.sourcePaths)
            task.excludedDirectories.convention(extension.excludedDirectories)
            task.failOnViolation.convention(extension.failOnViolation)
            task.defaultFormat.convention(extension.outputFormat)
            wireCoreTaskInputs(task, extension)
            wireExtendedTaskInputs(task, extension)
            task.explain.convention(false)
            task.showAll.convention(false)
            task.summaryOnly.convention(false)
            task.jsonOutput.convention(false)
            task.ruleFilters.convention(emptyList())
            task.noFail.convention(false)
            task.outputs.upToDateWhen { false }
        }

    /**
     * Binds core complexity, line-length, and unused-symbol inputs on [task].
     *
     * @param task Target combined lint task.
     * @param extension Plugin extension supplying convention values.
     */
    private fun wireCoreTaskInputs(task: LintKotlinTask, extension: KotlinLinterExtension) {
        task.complexityEnabled.convention(extension.complexity.enabled)
        task.maxComplexity.convention(extension.complexity.maxComplexity)
        task.complexitySuffixes.convention(extension.complexity.suffixes)
        task.lineLengthEnabled.convention(extension.lineLength.enabled)
        task.maxLength.convention(extension.lineLength.maxLength)
        task.lineLengthSuffixes.convention(extension.lineLength.suffixes)
        task.unusedImportsEnabled.convention(extension.unusedImports.enabled)
        task.unusedImportsSuffixes.convention(extension.unusedImports.suffixes)
        task.unusedFunctionsEnabled.convention(extension.unusedFunctions.enabled)
        task.unusedFunctionsSuffixes.convention(extension.unusedFunctions.suffixes)
        task.checkPublicFunctions.convention(extension.unusedFunctions.checkPublic)
        task.unusedFunctionExcludedPaths.convention(extension.unusedFunctions.excludedPaths)
    }

    /**
     * Binds KDoc, ordering, style, and convention inputs on [task].
     *
     * @param task Target combined lint task.
     * @param extension Plugin extension supplying convention values.
     */
    private fun wireExtendedTaskInputs(task: LintKotlinTask, extension: KotlinLinterExtension) {
        task.kdocEnabled.convention(extension.kdoc.enabled)
        task.kdocIncludePrivate.convention(extension.kdoc.includePrivate)
        task.kdocRequireReturn.convention(extension.kdoc.requireReturn)
        task.kdocRequireReturnForUnit.convention(extension.kdoc.requireReturnForUnit)
        task.kdocForbidSee.convention(extension.kdoc.forbidSee)
        task.kdocForbidOnProperties.convention(extension.kdoc.forbidOnProperties)
        task.kdocExcludeTestFiles.convention(extension.kdoc.excludeTestFiles)
        task.kdocSuffixes.convention(extension.kdoc.suffixes)
        task.constantOrderEnabled.convention(extension.constantOrder.enabled)
        task.constantOrderSuffixes.convention(extension.constantOrder.suffixes)
        task.nestedClassOrderEnabled.convention(extension.nestedClassOrder.enabled)
        task.nestedClassOrderSuffixes.convention(extension.nestedClassOrder.suffixes)
        task.styleEnabled.convention(extension.style.enabled)
        task.styleIfElseLayout.convention(extension.style.ifElseLayout)
        task.styleIfElseBraces.convention(extension.style.ifElseBraces)
        task.styleAccessorNewLine.convention(extension.style.accessorNewLine)
        task.styleExpressionBodyNewLine.convention(extension.style.expressionBodyNewLine)
        task.styleExplicitReturnType.convention(extension.style.explicitReturnType)
        task.styleRedundantUnitReturnType.convention(extension.style.redundantUnitReturnType)
        task.styleMethodReference.convention(extension.style.methodReference)
        task.styleChainedCallNewLine.convention(extension.style.chainedCallNewLine)
        task.styleIndentation.convention(extension.style.indentation)
        task.styleImmutableValGetter.convention(extension.style.immutableValGetter)
        task.styleMergeableIfReturn.convention(extension.style.mergeableIfReturn)
        task.styleConsecutiveFilter.convention(extension.style.consecutiveFilter)
        task.styleFilterNotNull.convention(extension.style.filterNotNull)
        task.styleMaxConditionOperands.convention(extension.style.maxConditionOperands)
        task.styleSuffixes.convention(extension.style.suffixes)
        task.conventionsEnabled.convention(extension.conventions.enabled)
        task.conventionsRequirePackage.convention(extension.conventions.requirePackage)
        task.conventionsForbiddenPathSegments.convention(extension.conventions.forbiddenPathSegments)
        task.conventionsDtoPathMarkers.convention(extension.conventions.dtoPathMarkers)
        task.conventionsForbidDtoNullableDefaults.convention(extension.conventions.forbidDtoNullableDefaults)
        task.conventionsOneDtoClassPerFile.convention(extension.conventions.oneDtoClassPerFile)
        task.conventionsInternalPaths.convention(extension.conventions.internalPaths)
        task.conventionsRequireBacktickTestNames.convention(extension.conventions.requireBacktickTestNames)
        task.conventionsRequireDisplayName.convention(extension.conventions.requireDisplayName)
        task.conventionsRequireMockKExtension.convention(extension.conventions.requireMockKExtension)
        task.conventionsForbidDirectMockK.convention(extension.conventions.forbidDirectMockK)
        task.conventionsForbidTestReturnType.convention(extension.conventions.forbidTestReturnType)
        task.conventionsForbiddenPatterns.convention(extension.conventions.forbiddenPatterns)
        task.conventionsSuffixes.convention(extension.conventions.suffixes)
    }
}
