package devtools.linter.complexity

import devtools.linter.ConstantOrderViolation
import devtools.linter.ConventionViolation
import devtools.linter.KDocViolation
import devtools.linter.NestedClassOrderViolation
import devtools.linter.StyleViolation

internal class LintViolationCollector(val displayPath: String) {
    private var kdoc: ArrayList<KDocViolation>? = null
    private var constantOrder: ArrayList<ConstantOrderViolation>? = null
    private var nestedClassOrder: ArrayList<NestedClassOrderViolation>? = null
    private var style: ArrayList<StyleViolation>? = null
    private var conventions: ArrayList<ConventionViolation>? = null
    private var lastCheckedIndentLine: Int = -1
    private var lastReportedIndentLine: Int = -1

    /**
     * Records a KDoc completeness or forbidden-KDoc violation.
     *
     * @param violation Violation entry to append.
     */
    fun addKDoc(violation: KDocViolation) {
        val target = kdoc
            ?: ArrayList<KDocViolation>(4)
                .also { kdoc = it }
        target.add(violation)
    }

    /**
     * Records a constant-ordering violation inside a class or object.
     *
     * @param violation Violation entry to append.
     */
    fun addConstantOrder(violation: ConstantOrderViolation) {
        val target = constantOrder
            ?: ArrayList<ConstantOrderViolation>(4)
                .also { constantOrder = it }
        target.add(violation)
    }

    /**
     * Records a nested-class-ordering violation inside a class or object.
     *
     * @param violation Violation entry to append.
     */
    fun addNestedClassOrder(violation: NestedClassOrderViolation) {
        val target = nestedClassOrder
            ?: ArrayList<NestedClassOrderViolation>(4)
                .also { nestedClassOrder = it }
        target.add(violation)
    }

    /**
     * Records a Kotlin code-style layout or condition violation.
     *
     * @param rule Stable style rule identifier.
     * @param line One-based source line number.
     * @param message Human-readable violation explanation.
     */
    fun addStyle(rule: String, line: Int, message: String) {
        val target = style
            ?: ArrayList<StyleViolation>(4)
                .also { style = it }
        target.add(StyleViolation(displayPath, rule, line, message))
    }

    /**
     * Validates tab usage and 4-space alignment at the start of a newly entered source line.
     *
     * @param tokens Token stream positioned on the first token of a line.
     */
    fun checkLineIndentation(tokens: KotlinTokenStream) {
        val line = tokens.line
        if (!tokens.hadNewlineBefore || tokens.inStringTemplate || line == lastCheckedIndentLine)
            return
        lastCheckedIndentLine = line
        if (tokens.lineHasTab) {
            lastReportedIndentLine = line
            addStyle("indentation", line, "Use 4 spaces instead of tabs for indentation.")
        } else if (tokens.lineIndent % 4 != 0) {
            lastReportedIndentLine = line
            addStyle(
                "indentation",
                line,
                "Indentation must be a multiple of 4 spaces (found ${tokens.lineIndent})."
            )
        }
    }

    /**
     * Checks line and body indentation for a direct child token inside a multi-line `{ ... }` block.
     *
     * @param tokens Token stream positioned on the child token.
     * @param openLine Line where `{` opened.
     * @param baseIndent Leading indentation of the block header.
     * @param alreadyReported True if this block already emitted an inner indentation violation.
     * @return Updated [alreadyReported] flag for subsequent statements in the same block.
     */
    fun checkBlockChildIndent(
        tokens: KotlinTokenStream,
        openLine: Int,
        baseIndent: Int,
        alreadyReported: Boolean
    ): Boolean {
        val line = tokens.line
        if (line <= openLine || !tokens.hadNewlineBefore || tokens.inStringTemplate)
            return alreadyReported
        checkLineIndentation(tokens)
        if (alreadyReported || line == lastReportedIndentLine || tokens.lineIndent >= baseIndent + 4)
            return alreadyReported
        lastReportedIndentLine = line
        addStyle(
            "indentation",
            line,
            "Block body must be indented at least ${baseIndent + 4} spaces " +
                "(found ${tokens.lineIndent})."
        )
        return true
    }

    /**
     * Checks line and closing `}` alignment for a multi-line `{ ... }` block.
     *
     * @param tokens Token stream positioned on or past the closing `}` token.
     * @param openLine Line where `{` opened.
     * @param baseIndent Expected indentation matching the block's opening header.
     */
    fun checkClosingBraceIndent(tokens: KotlinTokenStream, openLine: Int, baseIndent: Int) {
        if (tokens.kind != TokenKind.RBRACE || tokens.line <= openLine)
            return
        if (!tokens.hadNewlineBefore || tokens.inStringTemplate)
            return
        checkLineIndentation(tokens)
        val line = tokens.line
        if (line == lastReportedIndentLine || tokens.lineIndent == baseIndent)
            return
        lastReportedIndentLine = line
        addStyle(
            "indentation",
            line,
            "Closing '}' must align with its opening line " +
                "(expected $baseIndent spaces, found ${tokens.lineIndent})."
        )
    }

    /**
     * Records a project or test convention violation.
     *
     * @param rule Stable convention rule identifier.
     * @param line One-based source line number.
     * @param message Human-readable violation explanation.
     */
    fun addConvention(rule: String, line: Int, message: String) {
        val target = conventions
            ?: ArrayList<ConventionViolation>(4)
                .also { conventions = it }
        target.add(ConventionViolation(displayPath, rule, line, message))
    }

    /**
     * Returns all collected KDoc violations for the current file.
     *
     * @return Ordered list of [KDocViolation] findings.
     */
    fun kdocList(): List<KDocViolation> =
        kdoc ?: emptyList()

    /**
     * Returns all collected constant-order violations for the current file.
     *
     * @return Ordered list of [ConstantOrderViolation] findings.
     */
    fun constantOrderList(): List<ConstantOrderViolation> =
        constantOrder ?: emptyList()

    /**
     * Returns all collected nested-class-order violations for the current file.
     *
     * @return Ordered list of [NestedClassOrderViolation] findings.
     */
    fun nestedClassOrderList(): List<NestedClassOrderViolation> =
        nestedClassOrder ?: emptyList()

    /**
     * Returns all collected style violations for the current file.
     *
     * @return Ordered list of [StyleViolation] findings.
     */
    fun styleList(): List<StyleViolation> =
        style ?: emptyList()

    /**
     * Returns all collected convention violations for the current file.
     *
     * @return Ordered list of [ConventionViolation] findings.
     */
    fun conventionsList(): List<ConventionViolation> =
        conventions ?: emptyList()
}
