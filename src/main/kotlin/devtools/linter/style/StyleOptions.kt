package devtools.linter.style

import devtools.linter.LinterDefaults

internal data class StyleOptions(
    val enabled: Boolean = false,
    val ifElseLayout: Boolean = true,
    val ifElseBraces: Boolean = true,
    val accessorNewLine: Boolean = true,
    val expressionBodyNewLine: Boolean = true,
    val explicitReturnType: Boolean = true,
    val redundantUnitReturnType: Boolean = true,
    val methodReference: Boolean = true,
    val chainedCallNewLine: Boolean = true,
    val maxConditionOperands: Int = LinterDefaults.MAX_CONDITION_OPERANDS
)
