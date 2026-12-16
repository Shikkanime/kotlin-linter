package devtools.linter.linelength

import devtools.linter.LineLengthViolation

internal class LineLengthStreamScanner(
    private val displayPath: String,
    private val maxLength: Int
) {
    companion object {
        private val REUSABLE_PENDING_LINE: ThreadLocal<StringBuilder> = ThreadLocal.withInitial {
            StringBuilder(256)
        }
    }

    private var collected: ArrayList<LineLengthViolation>? = null
    private val pendingLine: StringBuilder = REUSABLE_PENDING_LINE.get()
        .also { it.setLength(0) }
    private var inBlockComment: Boolean = false
    private var lineNumber: Int = 1
    private var skipLeadingLineFeed: Boolean = false

    /**
     * Feeds the next buffered chunk `buffer[offset until offset + count]` and evaluates completed lines.
     *
     * @param buffer Character buffer containing freshly read source data.
     * @param offset Inclusive starting index inside [buffer].
     * @param count Number of valid characters starting at [offset].
     * @see [LineLengthRule]
     */
    fun feed(buffer: CharArray, offset: Int, count: Int) {
        if (count <= 0)
            return

        val limit = offset + count
        var cursor = offset + consumePendingLineFeed(buffer, offset)
        while (cursor < limit) {
            val lineEnd = findLineBreak(buffer, cursor, limit)
            if (lineEnd == limit) {
                pendingLine.appendRange(buffer, cursor, limit)
                return
            }

            emitLine(buffer, cursor, lineEnd)
            cursor = advancePastLineBreak(buffer, lineEnd, limit)
        }
    }

    /**
     * Convenience overload feeding `buffer[0 until count]`.
     *
     * @param buffer Character buffer containing freshly read source data.
     * @param count Number of valid characters in [buffer].
     * @see [LineLengthStreamScanner]
     */
    fun feed(buffer: CharArray, count: Int) {
        feed(buffer, offset = 0, count = count)
    }

    /**
     * Flushes any trailing line not terminated by a newline character at EOF.
     *
     * @return Final ordered list of [LineLengthViolation] entries collected across the stream.
     * @see [LineLengthViolation]
     */
    fun finish(): List<LineLengthViolation> {
        if (pendingLine.isNotEmpty()) {
            inspectLine(pendingLine, 0, pendingLine.length)
            pendingLine.setLength(0)
        }
        return collected ?: emptyList()
    }

    /**
     * Skips a `\n` following a trailing `\r` from the previous buffer chunk.
     *
     * @param buffer Character chunk containing the line.
     * @param offset Starting index inside [buffer].
     * @return `1` when a deferred `\n` was consumed, or `0` otherwise.
     * @see [feed]
     */
    private fun consumePendingLineFeed(buffer: CharArray, offset: Int): Int {
        if (!skipLeadingLineFeed)
            return 0
        skipLeadingLineFeed = false
        return if (buffer[offset] == '\n')
            1
        else
            0
    }

    /**
     * Searches `buffer[start until count]` for the next `\n` or `\r`.
     *
     * @param buffer Character chunk to scan.
     * @param start Inclusive starting index.
     * @param count Exclusive upper bound in [buffer].
     * @return Index of the line break, or [count] if none occurs in this slice.
     * @see [feed]
     */
    private fun findLineBreak(buffer: CharArray, start: Int, count: Int): Int {
        var index = start
        while (index < count && buffer[index] != '\n' && buffer[index] != '\r')
            index++
        return index
    }

    /**
     * Computes the index after the line break at [breakIndex], deferring split CRLF pairs.
     *
     * @param buffer Character chunk containing the line break.
     * @param breakIndex Index of the `\n` or `\r` character.
     * @param count Exclusive upper bound in [buffer].
     * @return Next cursor index inside [buffer].
     * @see [consumePendingLineFeed]
     */
    private fun advancePastLineBreak(buffer: CharArray, breakIndex: Int, count: Int): Int {
        if (buffer[breakIndex] != '\r')
            return breakIndex + 1

        if (breakIndex + 1 < count) {
            return if (buffer[breakIndex + 1] == '\n')
                breakIndex + 2
            else
                breakIndex + 1
        }
        skipLeadingLineFeed = true
        return count
    }

    /**
     * Evaluates a completed line directly from [buffer] or by flushing [pendingLine].
     *
     * @param buffer Character chunk containing the tail of the line.
     * @param start Inclusive start index in [buffer].
     * @param end Exclusive end index in [buffer].
     * @see [inspectCharArrayLine]
     */
    private fun emitLine(buffer: CharArray, start: Int, end: Int) {
        if (pendingLine.isEmpty()) {
            inspectCharArrayLine(buffer, start, end)
        } else {
            pendingLine.appendRange(buffer, start, end)
            inspectLine(pendingLine, 0, pendingLine.length)
            pendingLine.setLength(0)
        }
        lineNumber++
    }

    /**
     * Checks a line contained wholly in `buffer[rawStart until rawEnd]` against [maxLength].
     *
     * @param buffer Character chunk containing the line.
     * @param rawStart Inclusive start index in [buffer].
     * @param rawEnd Exclusive end index in [buffer].
     * @see [LineLengthRule]
     */
    private fun inspectCharArrayLine(buffer: CharArray, rawStart: Int, rawEnd: Int) {
        val state = LineLengthRule.inspectCharRange(
            buffer = buffer,
            rawStart = rawStart,
            rawEnd = rawEnd,
            currentlyInBlockComment = inBlockComment
        )
        inBlockComment = state.inBlockComment
        val codeLength = state.codeEnd - state.codeStart
        if (codeLength > maxLength) {
            recordViolation(
                LineLengthViolation(
                    path = displayPath,
                    line = lineNumber,
                    length = codeLength,
                    content = String(buffer, state.codeStart, codeLength)
                )
            )
        }
    }

    /**
     * Checks a line accumulated in [source] against [maxLength].
     *
     * @param source Character sequence holding the assembled line.
     * @param rawStart Inclusive start index in [source].
     * @param rawEnd Exclusive end index in [source].
     * @see [LineLengthRule]
     */
    private fun inspectLine(source: CharSequence, rawStart: Int, rawEnd: Int) {
        val state = LineLengthRule.inspectSequenceRange(
            source = source,
            rawStart = rawStart,
            rawEnd = rawEnd,
            currentlyInBlockComment = inBlockComment
        )
        inBlockComment = state.inBlockComment
        val codeLength = state.codeEnd - state.codeStart
        if (codeLength > maxLength) {
            recordViolation(
                LineLengthViolation(
                    path = displayPath,
                    line = lineNumber,
                    length = codeLength,
                    content = source.subSequence(state.codeStart, state.codeEnd)
                        .toString()
                )
            )
        }
    }

    /**
     * Appends a line-length violation into the lazily initialized list.
     *
     * @param violation Violation entry to record.
     * @see [LineLengthViolation]
     */
    private fun recordViolation(violation: LineLengthViolation) {
        val target = collected
            ?: ArrayList<LineLengthViolation>(4)
                .also { collected = it }
        target.add(violation)
    }
}
