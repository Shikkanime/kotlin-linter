package devtools.linter.conventions

internal data class ConventionOptions(
    val enabled: Boolean = false,
    val requirePackageDeclaration: Boolean = true,
    val isDtoFile: Boolean = false,
    val forbidDtoNullableDefaults: Boolean = true,
    val oneDtoClassPerFile: Boolean = true,
    val requireInternalTopLevel: Boolean = false,
    val internalPathLabel: String = "",
    val isTestFile: Boolean = false,
    val isMockKBuilderFile: Boolean = false,
    val requireBacktickTestNames: Boolean = true,
    val requireDisplayName: Boolean = true,
    val requireMockKExtension: Boolean = true,
    val forbidDirectMockK: Boolean = true,
    val forbidTestReturnType: Boolean = true
)
