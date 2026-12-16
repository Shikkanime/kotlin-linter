package devtools.linter.linelength

import devtools.linter.LineLengthViolation

object LineLengthRule {
    internal data class LineScanState(
        val codeStart: Int,
        val codeEnd: Int,
        val inBlockComment: Boolean
    )

    /**
     * Checks every code line in [source] against [maxLength], excluding leading indentation and comments.
     *
     * @param source File contents to scan.
     * @param displayPath Logical path recorded on any [LineLengthViolation].
     * @param maxLength Maximum allowed code characters per line.
     * @return Ordered list of [LineLengthViolation] entries found in [source].
     * @see [LineLengthViolation]
     */
    fun analyzeSource(
        source: CharSequence,
        displayPath: String,
        maxLength: Int
    ): List<LineLengthViolation> {
        val violations = mutableListOf<LineLengthViolation>()
        var inBlockComment = false
        var lineNumber = 1
        var cursor = 0
        val totalLength = source.length

        while (cursor <= totalLength) {
            val lineEnd = findLineEnd(source, cursor, totalLength)
            val state = inspectSequenceRange(source, cursor, lineEnd, inBlockComment)
            inBlockComment = state.inBlockComment

            val codeLength = state.codeEnd - state.codeStart
            if (codeLength > maxLength) {
                violations.add(
                    LineLengthViolation(
                        path = displayPath,
                        line = lineNumber,
                        length = codeLength,
                        content = source.subSequence(state.codeStart, state.codeEnd)
                            .toString()
                    )
                )
            }

            if (lineEnd >= totalLength)
                break
            cursor = advancePastNewline(source, lineEnd, totalLength)
            lineNumber++
        }

        return violations
    }

    /**
     * Inspects a single line slice inside a [CharArray] chunk without allocating a [String].
     *
     * @param buffer Character chunk containing the line.
     * @param rawStart Inclusive start index of the line inside [buffer].
     * @param rawEnd Exclusive end index of the line inside [buffer].
     * @param currentlyInBlockComment True when a block comment was open before this line.
     * @return [LineScanState] containing the code span and updated block comment state.
     * @see [LineLengthStreamScanner]
     */
    internal fun inspectCharRange(
        buffer: CharArray,
        rawStart: Int,
        rawEnd: Int,
        currentlyInBlockComment: Boolean
    ): LineScanState {
        val start = skipLeadingWhitespace(buffer, rawStart, rawEnd)
        val end = skipTrailingWhitespace(buffer, start, rawEnd)
        if (start >= end)
            return LineScanState(0, 0, currentlyInBlockComment)

        if (currentlyInBlockComment)
            return inspectCharRangeInBlockComment(buffer, start, end)

        if (startsWithMarker(buffer, start, end, '/', '/'))
            return LineScanState(0, 0, false)

        if (startsWithMarker(buffer, start, end, '/', '*')) {
            val closesOnSameLine = indexOfBlockEnd(buffer, start + 2, end) >= 0
            return LineScanState(0, 0, !closesOnSameLine)
        }

        return LineScanState(start, end, false)
    }

    /**
     * Inspects a single line slice inside a [CharSequence].
     *
     * @param source Character sequence containing the line.
     * @param rawStart Inclusive start index of the line.
     * @param rawEnd Exclusive end index of the line.
     * @param currentlyInBlockComment True when a block comment was open before this line.
     * @return [LineScanState] containing the code span and updated block comment state.
     * @see [LineLengthStreamScanner]
     */
    internal fun inspectSequenceRange(
        source: CharSequence,
        rawStart: Int,
        rawEnd: Int,
        currentlyInBlockComment: Boolean
    ): LineScanState {
        val start = skipLeadingWhitespace(source, rawStart, rawEnd)
        val end = skipTrailingWhitespace(source, start, rawEnd)
        if (start >= end)
            return LineScanState(0, 0, currentlyInBlockComment)

        if (currentlyInBlockComment)
            return inspectSequenceInBlockComment(source, start, end)

        if (startsWithMarker(source, start, end, '/', '/'))
            return LineScanState(0, 0, false)

        if (startsWithMarker(source, start, end, '/', '*')) {
            val closesOnSameLine = indexOfBlockEnd(source, start + 2, end) >= 0
            return LineScanState(0, 0, !closesOnSameLine)
        }

        return LineScanState(start, end, false)
    }

    /**
     * Evaluates a line slice inside [buffer] starting inside an open block comment.
     *
     * @param buffer Character chunk containing the line.
     * @param start Trimmed start index inside [buffer].
     * @param end Trimmed exclusive end index inside [buffer].
     * @return [LineScanState] after scanning past any closing comment delimiter.
     * @see [inspectCharRange]
     */
    private fun inspectCharRangeInBlockComment(
        buffer: CharArray,
        start: Int,
        end: Int
    ): LineScanState {
        val closingIndex = indexOfBlockEnd(buffer, start, end)
        if (closingIndex < 0)
            return LineScanState(0, 0, true)

        val remainderStart = skipLeadingWhitespace(buffer, closingIndex + 2, end)
        if (remainderStart >= end)
            return LineScanState(0, 0, false)

        return inspectCharRange(buffer, remainderStart, end, currentlyInBlockComment = false)
    }

    /**
     * Evaluates a line slice inside [source] starting inside an open block comment.
     *
     * @param source Character sequence containing the line.
     * @param start Trimmed start index inside [source].
     * @param end Trimmed exclusive end index inside [source].
     * @return [LineScanState] after scanning past any closing comment delimiter.
     * @see [inspectSequenceRange]
     */
    private fun inspectSequenceInBlockComment(
        source: CharSequence,
        start: Int,
        end: Int
    ): LineScanState {
        val closingIndex = indexOfBlockEnd(source, start, end)
        if (closingIndex < 0)
            return LineScanState(0, 0, true)

        val remainderStart = skipLeadingWhitespace(source, closingIndex + 2, end)
        if (remainderStart >= end)
            return LineScanState(0, 0, false)

        return inspectSequenceRange(source, remainderStart, end, currentlyInBlockComment = false)
    }

    /**
     * Finds the index of the next line break starting at [start] in [source].
     *
     * @param source Source character sequence.
     * @param start Inclusive search start index.
     * @param totalLength Exclusive upper bound in [source].
     * @return Index of `\n`, `\r`, or [totalLength] when EOF is reached.
     * @see [analyzeSource]
     */
    private fun findLineEnd(source: CharSequence, start: Int, totalLength: Int): Int {
        var index = start
        while (index < totalLength && source[index] != '\n' && source[index] != '\r')
            index++
        return index
    }

    /**
     * Advances past `\r`, `\n`, or `\r\n` starting at [lineEnd].
     *
     * @param source Source character sequence.
     * @param lineEnd Index of the line-break character.
     * @param totalLength Exclusive upper bound in [source].
     * @return Index of the first character on the following line.
     * @see [analyzeSource]
     */
    private fun advancePastNewline(source: CharSequence, lineEnd: Int, totalLength: Int): Int {
        if (source[lineEnd] == '\r' && lineEnd + 1 < totalLength && source[lineEnd + 1] == '\n')
            return lineEnd + 2
        return lineEnd + 1
    }

    /**
     * Skips leading whitespace inside `buffer[start until end]`.
     *
     * @param buffer Source character array.
     * @param start Inclusive start index.
     * @param end Exclusive end index.
     * @return First non-whitespace index, or [end] when blank.
     * @see [inspectCharRange]
     */
    private fun skipLeadingWhitespace(buffer: CharArray, start: Int, end: Int): Int {
        var index = start
        while (index < end && buffer[index].isWhitespace())
            index++
        return index
    }

    /**
     * Trims trailing whitespace inside `buffer[start until end]`.
     *
     * @param buffer Source character array.
     * @param start Inclusive non-whitespace start index.
     * @param end Exclusive end index.
     * @return Exclusive index after the last non-whitespace character.
     * @see [inspectCharRange]
     */
    private fun skipTrailingWhitespace(buffer: CharArray, start: Int, end: Int): Int {
        var index = end
        while (index > start && buffer[index - 1].isWhitespace())
            index--
        return index
    }

    /**
     * Checks whether `buffer[start]` starts with the two-character marker [first][second].
     *
     * @param buffer Source character array.
     * @param start Index of the first character to test.
     * @param end Exclusive bound in [buffer].
     * @param first Expected first marker character.
     * @param second Expected second marker character.
     * @return True when [first] and [second] match at [start].
     * @see [inspectCharRange]
     */
    private fun startsWithMarker(
        buffer: CharArray,
        start: Int,
        end: Int,
        first: Char,
        second: Char
    ): Boolean =
        start + 1 < end && buffer[start] == first && buffer[start + 1] == second

    /**
     * Finds the next closing block-comment delimiter in `buffer[start until end]`.
     *
     * @param buffer Source character array.
     * @param start Inclusive search start index.
     * @param end Exclusive bound in [buffer].
     * @return Index of `*` in the closing delimiter, or `-1` if absent.
     * @see [inspectCharRangeInBlockComment]
     */
    private fun indexOfBlockEnd(buffer: CharArray, start: Int, end: Int): Int {
        var index = start
        while (index + 1 < end) {
            if (buffer[index] == '*' && buffer[index + 1] == '/')
                return index
            index++
        }
        return -1
    }

    /**
     * Skips leading whitespace inside `source[start until end]`.
     *
     * @param source Source character sequence.
     * @param start Inclusive start index.
     * @param end Exclusive end index.
     * @return First non-whitespace index, or [end] when blank.
     * @see [inspectSequenceRange]
     */
    private fun skipLeadingWhitespace(source: CharSequence, start: Int, end: Int): Int {
        var index = start
        while (index < end && source[index].isWhitespace())
            index++
        return index
    }

    /**
     * Trims trailing whitespace inside `source[start until end]`.
     *
     * @param source Source character sequence.
     * @param start Inclusive non-whitespace start index.
     * @param end Exclusive end index.
     * @return Exclusive index after the last non-whitespace character.
     * @see [inspectSequenceRange]
     */
    private fun skipTrailingWhitespace(source: CharSequence, start: Int, end: Int): Int {
        var index = end
        while (index > start && source[index - 1].isWhitespace())
            index--
        return index
    }

    /**
     * Checks whether `source[start]` starts with the two-character marker [first][second].
     *
     * @param source Source character sequence.
     * @param start Index of the first character to test.
     * @param end Exclusive bound in [source].
     * @param first Expected first marker character.
     * @param second Expected second marker character.
     * @return True when [first] and [second] match at [start].
     * @see [inspectSequenceRange]
     */
    private fun startsWithMarker(
        source: CharSequence,
        start: Int,
        end: Int,
        first: Char,
        second: Char
    ): Boolean =
        start + 1 < end && source[start] == first && source[start + 1] == second

    /**
     * Finds the next closing block-comment delimiter in `source[start until end]`.
     *
     * @param source Source character sequence.
     * @param start Inclusive search start index.
     * @param end Exclusive bound in [source].
     * @return Index of `*` in the closing delimiter, or `-1` if absent.
     * @see [inspectSequenceInBlockComment]
     */
    private fun indexOfBlockEnd(source: CharSequence, start: Int, end: Int): Int {
        var index = start
        while (index + 1 < end) {
            if (source[index] == '*' && source[index + 1] == '/')
                return index
            index++
        }
        return -1
    }
}
