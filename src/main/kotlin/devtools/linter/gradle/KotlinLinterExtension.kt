package devtools.linter.gradle

import devtools.linter.ForbiddenPatternSpec
import org.gradle.api.Action
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Nested

abstract class ComplexityRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val maxComplexity: Property<Int>
    abstract val suffixes: SetProperty<String>
}

abstract class LineLengthRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val maxLength: Property<Int>
    abstract val suffixes: SetProperty<String>
}

abstract class UnusedImportsRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val suffixes: SetProperty<String>
}

abstract class UnusedFunctionsRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val checkPublic: Property<Boolean>
    abstract val suffixes: SetProperty<String>
    abstract val excludedPaths: SetProperty<String>
}

abstract class KDocRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val includePrivate: Property<Boolean>
    abstract val requireReturn: Property<Boolean>
    abstract val requireReturnForUnit: Property<Boolean>
    abstract val requireSee: Property<Boolean>
    abstract val requireSeeMarkdownLink: Property<Boolean>
    abstract val forbidOnProperties: Property<Boolean>
    abstract val excludeTestFiles: Property<Boolean>
    abstract val suffixes: SetProperty<String>
}

abstract class ConstantOrderRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val suffixes: SetProperty<String>
}

abstract class NestedClassOrderRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val suffixes: SetProperty<String>
}

abstract class StyleRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val ifElseLayout: Property<Boolean>
    abstract val ifElseBraces: Property<Boolean>
    abstract val accessorNewLine: Property<Boolean>
    abstract val expressionBodyNewLine: Property<Boolean>
    abstract val explicitReturnType: Property<Boolean>
    abstract val redundantUnitReturnType: Property<Boolean>
    abstract val methodReference: Property<Boolean>
    abstract val chainedCallNewLine: Property<Boolean>
    abstract val maxConditionOperands: Property<Int>
    abstract val suffixes: SetProperty<String>
}

abstract class ConventionsRuleConfig {
    abstract val enabled: Property<Boolean>
    abstract val requirePackage: Property<Boolean>
    abstract val forbiddenPathSegments: SetProperty<String>
    abstract val dtoPathMarkers: SetProperty<String>
    abstract val forbidDtoNullableDefaults: Property<Boolean>
    abstract val oneDtoClassPerFile: Property<Boolean>
    abstract val internalPaths: SetProperty<String>
    abstract val requireBacktickTestNames: Property<Boolean>
    abstract val requireDisplayName: Property<Boolean>
    abstract val requireMockKExtension: Property<Boolean>
    abstract val forbidDirectMockK: Property<Boolean>
    abstract val forbidTestReturnType: Property<Boolean>
    abstract val forbiddenPatterns: ListProperty<ForbiddenPatternSpec>
    abstract val suffixes: SetProperty<String>

    /**
     * Registers a forbidden token-sequence pattern checked across matching source files.
     *
     * @param id Stable rule identifier used in reports.
     * @param pattern Kotlin code token sequence to reject.
     * @param pathPrefixes Optional relative path prefixes restricting where the rule applies.
     * @param excludePathPrefixes Optional relative path prefixes exempted from the rule.
     * @param message Human-readable remediation message emitted on match.
     * @see [ForbiddenPatternSpec]
     */
    @Suppress("unused")
    fun forbid(
        id: String,
        pattern: String,
        pathPrefixes: Set<String> = emptySet(),
        excludePathPrefixes: Set<String> = emptySet(),
        message: String
    ) {
        forbiddenPatterns.add(
            ForbiddenPatternSpec(
                id = id,
                pattern = pattern,
                pathPrefixes = pathPrefixes,
                excludePathPrefixes = excludePathPrefixes,
                message = message
            )
        )
    }
}

abstract class KotlinLinterExtension {
    abstract val excludedDirectories: SetProperty<String>
    abstract val failOnViolation: Property<Boolean>
    abstract val outputFormat: Property<String>
    abstract val sourcePaths: ConfigurableFileCollection

    @get:Nested
    abstract val complexity: ComplexityRuleConfig

    @get:Nested
    abstract val lineLength: LineLengthRuleConfig

    @get:Nested
    abstract val unusedImports: UnusedImportsRuleConfig

    @get:Nested
    abstract val unusedFunctions: UnusedFunctionsRuleConfig

    @get:Nested
    abstract val kdoc: KDocRuleConfig

    @get:Nested
    abstract val constantOrder: ConstantOrderRuleConfig

    @get:Nested
    abstract val nestedClassOrder: NestedClassOrderRuleConfig

    @get:Nested
    abstract val style: StyleRuleConfig

    @get:Nested
    abstract val conventions: ConventionsRuleConfig

    /**
     * Configures the Sonar S3776 cognitive complexity rule.
     *
     * @param action Configuration action applied to [complexity].
     * @see [ComplexityRuleConfig]
     */
    @Suppress("unused")
    fun complexity(action: Action<in ComplexityRuleConfig>) {
        action.execute(complexity)
    }

    /**
     * Configures the code line length rule.
     *
     * @param action Configuration action applied to [lineLength].
     * @see [LineLengthRuleConfig]
     */
    @Suppress("unused")
    fun lineLength(action: Action<in LineLengthRuleConfig>) {
        action.execute(lineLength)
    }

    /**
     * Configures the unused imports rule.
     *
     * @param action Configuration action applied to [unusedImports].
     * @see [UnusedImportsRuleConfig]
     */
    @Suppress("unused")
    fun unusedImports(action: Action<in UnusedImportsRuleConfig>) {
        action.execute(unusedImports)
    }

    /**
     * Configures the unused functions rule.
     *
     * @param action Configuration action applied to [unusedFunctions].
     * @see [UnusedFunctionsRuleConfig]
     */
    @Suppress("unused")
    fun unusedFunctions(action: Action<in UnusedFunctionsRuleConfig>) {
        action.execute(unusedFunctions)
    }

    /**
     * Configures the function KDoc completeness and forbidden-property KDoc rules.
     *
     * @param action Configuration action applied to [kdoc].
     * @see [KDocRuleConfig]
     */
    @Suppress("unused")
    fun kdoc(action: Action<in KDocRuleConfig>) {
        action.execute(kdoc)
    }

    /**
     * Configures the constant-placement rule requiring constants at the start of classes.
     *
     * @param action Configuration action applied to [constantOrder].
     * @see [ConstantOrderRuleConfig]
     */
    @Suppress("unused")
    fun constantOrder(action: Action<in ConstantOrderRuleConfig>) {
        action.execute(constantOrder)
    }

    /**
     * Configures the nested-class-placement rule requiring nested classes at the start of classes.
     *
     * @param action Configuration action applied to [nestedClassOrder].
     * @see [NestedClassOrderRuleConfig]
     */
    @Suppress("unused")
    fun nestedClassOrder(action: Action<in NestedClassOrderRuleConfig>) {
        action.execute(nestedClassOrder)
    }

    /**
     * Configures Kotlin layout, explicit return type, and condition-operand rules.
     *
     * @param action Configuration action applied to [style].
     * @see [StyleRuleConfig]
     */
    @Suppress("unused")
    fun style(action: Action<in StyleRuleConfig>) {
        action.execute(style)
    }

    /**
     * Configures architectural, DTO, test, and forbidden-pattern conventions.
     *
     * @param action Configuration action applied to [conventions].
     * @see [ConventionsRuleConfig]
     */
    @Suppress("unused")
    fun conventions(action: Action<in ConventionsRuleConfig>) {
        action.execute(conventions)
    }
}
