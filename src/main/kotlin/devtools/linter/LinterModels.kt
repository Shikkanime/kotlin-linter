package devtools.linter

import java.io.Serializable

data class Increment(
    val line: Int,
    val reason: String,
    val base: Int,
    val nesting: Int
) {
    val total: Int
        get() =
            base + nesting
}

data class FunctionReport(
    val path: String,
    val name: String,
    val line: Int,
    val complexity: Int,
    val increments: List<Increment>
)

data class LineLengthViolation(
    val path: String,
    val line: Int,
    val length: Int,
    val content: String
)

data class UnusedImportViolation(
    val path: String,
    val line: Int,
    val importPath: String
)

data class UnusedFunctionViolation(
    val path: String,
    val name: String,
    val line: Int,
    val visibility: String
)

data class KDocViolation(
    val path: String,
    val name: String,
    val line: Int,
    val missing: List<String>
)

data class ConstantOrderViolation(
    val path: String,
    val containerName: String,
    val memberName: String,
    val line: Int
)

data class NestedClassOrderViolation(
    val path: String,
    val containerName: String,
    val nestedClassName: String,
    val line: Int
)

data class StyleViolation(
    val path: String,
    val rule: String,
    val line: Int,
    val message: String
)

data class ConventionViolation(
    val path: String,
    val rule: String,
    val line: Int,
    val message: String
)

data class ForbiddenPatternSpec(
    val id: String,
    val pattern: String,
    val pathPrefixes: Set<String> = emptySet(),
    val excludePathPrefixes: Set<String> = emptySet(),
    val message: String
) : Serializable

data class LintSummary(
    val analyzedFiles: Int,
    val complexityReports: List<FunctionReport>,
    val lineLengthViolations: List<LineLengthViolation>,
    val unusedImports: List<UnusedImportViolation> = emptyList(),
    val unusedFunctions: List<UnusedFunctionViolation> = emptyList(),
    val kdocViolations: List<KDocViolation> = emptyList(),
    val constantOrderViolations: List<ConstantOrderViolation> = emptyList(),
    val nestedClassOrderViolations: List<NestedClassOrderViolation> = emptyList(),
    val styleViolations: List<StyleViolation> = emptyList(),
    val conventionViolations: List<ConventionViolation> = emptyList(),
    val durationMillis: Long
)

object LinterDefaults {
    const val MAX_COMPLEXITY: Int = 15
    const val MAX_LINE_LENGTH: Int = 110
    const val MAX_CONDITION_OPERANDS: Int = 3

    val COMPLEXITY_SUFFIXES: Set<String> = setOf(".kt")
    val LINE_LENGTH_SUFFIXES: Set<String> = setOf(".kt", ".kts")
    val UNUSED_IMPORT_SUFFIXES: Set<String> = setOf(".kt")
    val UNUSED_FUNCTION_SUFFIXES: Set<String> = setOf(".kt")
    val KDOC_SUFFIXES: Set<String> = setOf(".kt")
    val CONSTANT_ORDER_SUFFIXES: Set<String> = setOf(".kt")
    val NESTED_CLASS_ORDER_SUFFIXES: Set<String> = setOf(".kt")
    val STYLE_SUFFIXES: Set<String> = setOf(".kt")
    val CONVENTIONS_SUFFIXES: Set<String> = setOf(".kt")
    val DTO_PATH_MARKERS: Set<String> = setOf("/dtos/", "dtos/")

    val EXCLUDED_DIRECTORIES: Set<String> = setOf(
        ".git",
        ".gradle",
        ".idea",
        ".kotlin",
        ".qodana",
        ".dart_tool",
        "build",
        "out",
        "node_modules",
        "generated",
        "guidelines",
        "kotlin-linter"
    )
}
