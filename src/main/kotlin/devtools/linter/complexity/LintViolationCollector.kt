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

    /**
     * Records a KDoc completeness or forbidden-KDoc violation.
     *
     * @param violation Violation entry to append.
     * @see [KDocViolation]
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
     * @see [ConstantOrderViolation]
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
     * @see [NestedClassOrderViolation]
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
     * @see [StyleViolation]
     */
    fun addStyle(rule: String, line: Int, message: String) {
        val target = style
            ?: ArrayList<StyleViolation>(4)
                .also { style = it }
        target.add(StyleViolation(displayPath, rule, line, message))
    }

    /**
     * Records a project or test convention violation.
     *
     * @param rule Stable convention rule identifier.
     * @param line One-based source line number.
     * @param message Human-readable violation explanation.
     * @see [ConventionViolation]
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
     * @see [KDocViolation]
     */
    fun kdocList(): List<KDocViolation> =
        kdoc ?: emptyList()

    /**
     * Returns all collected constant-order violations for the current file.
     *
     * @return Ordered list of [ConstantOrderViolation] findings.
     * @see [ConstantOrderViolation]
     */
    fun constantOrderList(): List<ConstantOrderViolation> =
        constantOrder ?: emptyList()

    /**
     * Returns all collected nested-class-order violations for the current file.
     *
     * @return Ordered list of [NestedClassOrderViolation] findings.
     * @see [NestedClassOrderViolation]
     */
    fun nestedClassOrderList(): List<NestedClassOrderViolation> =
        nestedClassOrder ?: emptyList()

    /**
     * Returns all collected style violations for the current file.
     *
     * @return Ordered list of [StyleViolation] findings.
     * @see [StyleViolation]
     */
    fun styleList(): List<StyleViolation> =
        style ?: emptyList()

    /**
     * Returns all collected convention violations for the current file.
     *
     * @return Ordered list of [ConventionViolation] findings.
     * @see [ConventionViolation]
     */
    fun conventionsList(): List<ConventionViolation> =
        conventions ?: emptyList()
}
