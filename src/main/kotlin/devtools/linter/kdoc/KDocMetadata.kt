package devtools.linter.kdoc

import devtools.linter.KDocViolation

internal data class KDocOptions(
    val enabled: Boolean = true,
    val includePrivate: Boolean = true,
    val requireReturn: Boolean = true,
    val requireReturnForUnit: Boolean = false,
    val requireSee: Boolean = true,
    val requireSeeMarkdownLink: Boolean = true,
    val forbidOnProperties: Boolean = true
)

internal class KDocBuffer {
    companion object {
        private const val MAX_LINE_CAPTURE: Int = 256
        val MISSING_KDOC: List<String> = listOf("missing KDoc")
        val FORBIDDEN_PROPERTY_KDOC: List<String> = listOf("KDoc is forbidden on property")
        val FORBIDDEN_ENUM_ENTRY_KDOC: List<String> = listOf("KDoc is forbidden on enum entry")
        val FORBIDDEN_CONSTRUCTOR_PROPERTY_KDOC: List<String> = listOf(
            "KDoc is forbidden on constructor property"
        )
    }

    private val lineScratch = StringBuilder(128)
    private val documentedParams = ArrayList<String>(8)
    private var seenAnyTag: Boolean = false

    var present: Boolean = false
        private set

    var attachedTokenIndex: Int = -1
        private set

    var hasSummary: Boolean = false
        private set

    var hasReturn: Boolean = false
        private set

    var hasSee: Boolean = false
        private set

    var hasSeeMarkdownLink: Boolean = false
        private set

    var hasInvalidSee: Boolean = false
        private set

    /**
     * Resets the buffer between files when reused via a thread-local pool.
     *
     * @see [KDocBuffer]
     */
    fun resetForNewFile() {
        present = false
        attachedTokenIndex = -1
        hasSummary = false
        hasReturn = false
        hasSee = false
        hasSeeMarkdownLink = false
        hasInvalidSee = false
        seenAnyTag = false
        documentedParams.clear()
        lineScratch.setLength(0)
    }

    /**
     * Resets the buffer before streaming a new KDoc block comment attached to [tokenIndex].
     *
     * @param tokenIndex Monotonic index of the token immediately following this KDoc comment.
     * @see [KDocBuffer]
     */
    fun beginKDoc(tokenIndex: Int) {
        present = true
        attachedTokenIndex = tokenIndex
        hasSummary = false
        hasReturn = false
        hasSee = false
        hasSeeMarkdownLink = false
        hasInvalidSee = false
        seenAnyTag = false
        documentedParams.clear()
        lineScratch.setLength(0)
    }

    /**
     * Checks whether a KDoc block comment immediately precedes the declaration at [tokenIndex].
     *
     * @param tokenIndex Monotonic index of the first token of a declaration.
     * @return True when the last captured KDoc belongs to [tokenIndex].
     * @see [beginKDoc]
     */
    fun isAttachedTo(tokenIndex: Int): Boolean =
        present && attachedTokenIndex == tokenIndex

    /**
     * Appends one character belonging to the current KDoc line.
     *
     * @param ch Character inside the KDoc block.
     * @see [flushLine]
     */
    fun appendChar(ch: Char) {
        if (lineScratch.length < MAX_LINE_CAPTURE)
            lineScratch.append(ch)
    }

    /**
     * Inspects the accumulated KDoc line for summary text or `@param` / `@return` / `@see` tags.
     *
     * @see [validate]
     */
    fun flushLine() {
        if (lineScratch.isEmpty())
            return
        inspectAccumulatedLine()
        lineScratch.setLength(0)
    }

    /**
     * Validates that the captured KDoc satisfies all completeness rules for a function signature.
     *
     * @param path Display path of the source file.
     * @param qualifiedName Qualified function name for reporting.
     * @param line One-based line number of the `fun` keyword.
     * @param parameterNames Parameter names declared in the function signature.
     * @param options Active KDoc rule options.
     * @param isUnitReturn True when the function returns `Unit` (implicitly or explicitly).
     * @return [KDocViolation] describing missing sections, or null when the KDoc is complete.
     * @see [KDocViolation]
     */
    fun validate(
        path: String,
        qualifiedName: String,
        line: Int,
        parameterNames: List<String>,
        options: KDocOptions,
        isUnitReturn: Boolean = false
    ): KDocViolation? {
        var missing: ArrayList<String>? = null
        if (!hasSummary)
            missing = appendMissing(null, "missing summary")
        for (paramName in parameterNames) {
            if (paramName !in documentedParams)
                missing = appendMissing(missing, "missing @param $paramName")
        }
        if (shouldRequireReturn(options, isUnitReturn) && !hasReturn)
            missing = appendMissing(missing, "missing @return")
        missing = checkSeeRequirement(options, missing)

        return if (missing == null)
            null
        else
            KDocViolation(path, qualifiedName, line, missing)
    }

    /**
     * Returns whether `@return` is required for a function given [options] and [isUnitReturn].
     *
     * @param options Active KDoc rule options.
     * @param isUnitReturn True when the function returns `Unit`.
     * @return True when a missing `@return` tag should be reported.
     * @see [validate]
     */
    private fun shouldRequireReturn(options: KDocOptions, isUnitReturn: Boolean): Boolean =
        options.requireReturn && (!isUnitReturn || options.requireReturnForUnit)

    /**
     * Validates `@see` tag presence and markdown link formatting against [options].
     *
     * @param options Active KDoc rule options.
     * @param existing Lazily created list of missing KDoc section descriptions.
     * @return Updated list of missing KDoc descriptions, or [existing] when satisfied.
     * @see [parseSeeTag]
     */
    private fun checkSeeRequirement(
        options: KDocOptions,
        existing: ArrayList<String>?
    ): ArrayList<String>? {
        if (!options.requireSee)
            return existing
        if (!hasSee)
            return appendMissing(existing, "missing @see")
        if (options.requireSeeMarkdownLink && (!hasSeeMarkdownLink || hasInvalidSee))
            return appendMissing(existing, "@see must use markdown link [Target]")
        return existing
    }

    /**
     * Appends [message] to [existing], allocating the backing list on first violation.
     *
     * @param existing Existing violation list, or null before the first violation.
     * @param message Description of the missing KDoc section.
     * @return Non-null list containing [message].
     * @see [validate]
     */
    private fun appendMissing(existing: ArrayList<String>?, message: String): ArrayList<String> {
        val list = existing ?: ArrayList(4)
        list.add(message)
        return list
    }

    /**
     * Processes one trimmed KDoc line for summary prose or block tags.
     *
     * @see [parseTag]
     */
    private fun inspectAccumulatedLine() {
        val start = skipDecorators(lineScratch)
        val end = trimTrailingWhitespace(lineScratch, start)
        if (start >= end)
            return

        if (lineScratch[start] == '@') {
            seenAnyTag = true
            parseTag(start + 1, end)
            return
        }
        if (!seenAnyTag)
            hasSummary = true
    }

    /**
     * Dispatches a KDoc tag beginning at [tagStart] inside [lineScratch].
     *
     * @param tagStart Index right after `@`.
     * @param end Exclusive end index of the trimmed line.
     * @see [captureParamName]
     */
    private fun parseTag(tagStart: Int, end: Int) {
        var tagEnd = tagStart
        while (tagEnd < end && !lineScratch[tagEnd].isWhitespace())
            tagEnd++
        val tagLen = tagEnd - tagStart

        when (tagLen) {
            5 -> {
                if (matchesAt(tagStart, "param"))
                    captureParamName(tagEnd, end)
            }
            6 -> {
                if (matchesAt(tagStart, "return"))
                    hasReturn = true
            }
            3 -> {
                if (matchesAt(tagStart, "see"))
                    parseSeeTag(tagEnd, end)
            }
        }
    }

    /**
     * Parses a `@see` tag line and validates whether it uses a markdown link (`[Target]`).
     *
     * @param afterTag Index immediately after `see`.
     * @param end Exclusive end index of the trimmed line.
     * @see [checkSeeRequirement]
     */
    private fun parseSeeTag(afterTag: Int, end: Int) {
        hasSee = true
        var index = afterTag
        while (index < end && lineScratch[index].isWhitespace())
            index++
        if (index >= end || lineScratch[index] != '[') {
            hasInvalidSee = true
            return
        }
        index++
        var hasContent = false
        while (index < end && lineScratch[index] != ']') {
            if (!lineScratch[index].isWhitespace())
                hasContent = true
            index++
        }
        if (index < end && lineScratch[index] == ']' && hasContent)
            hasSeeMarkdownLink = true
        else
            hasInvalidSee = true
    }

    /**
     * Extracts the parameter identifier from a `@param` tag line.
     *
     * @param afterTag Index immediately after `param`.
     * @param end Exclusive end index of the trimmed line.
     * @see [parseTag]
     */
    private fun captureParamName(afterTag: Int, end: Int) {
        var index = afterTag
        while (index < end && lineScratch[index].isWhitespace())
            index++
        if (index < end && lineScratch[index] == '[')
            index++
        val nameStart = index
        while (index < end && isParamNameChar(lineScratch[index]))
            index++
        if (index > nameStart)
            documentedParams.add(lineScratch.substring(nameStart, index))
    }

    /**
     * Skips leading whitespace and `*` box decorators on a KDoc line.
     *
     * @param text Captured KDoc line buffer.
     * @return Index of the first content character.
     * @see [inspectAccumulatedLine]
     */
    private fun skipDecorators(text: StringBuilder): Int {
        var index = 0
        val len = text.length
        while (index < len && text[index].isWhitespace())
            index++
        while (index < len && text[index] == '*')
            index++
        while (index < len && text[index].isWhitespace())
            index++
        return index
    }

    /**
     * Finds the exclusive end index after trimming trailing whitespace from [text].
     *
     * @param text Captured KDoc line buffer.
     * @param start Inclusive content start index.
     * @return Exclusive trimmed end index.
     * @see [inspectAccumulatedLine]
     */
    private fun trimTrailingWhitespace(text: StringBuilder, start: Int): Int {
        var end = text.length
        while (end > start && text[end - 1].isWhitespace())
            end--
        return end
    }

    /**
     * Checks whether [lineScratch] matches [expected] starting at [offset].
     *
     * @param offset Inclusive start index in [lineScratch].
     * @param expected Expected lowercase tag keyword.
     * @return True when [expected] matches at [offset].
     * @see [parseTag]
     */
    private fun matchesAt(offset: Int, expected: String): Boolean {
        for (i in expected.indices) {
            if (lineScratch[offset + i] != expected[i])
                return false
        }
        return true
    }

    /**
     * Returns whether [ch] is a valid Kotlin parameter identifier character.
     *
     * @param ch Character to test.
     * @return True when [ch] is a letter, digit, or underscore.
     * @see [captureParamName]
     */
    private fun isParamNameChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_'
}
