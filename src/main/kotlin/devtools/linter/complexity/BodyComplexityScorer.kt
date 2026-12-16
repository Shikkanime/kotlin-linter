package devtools.linter.complexity

import devtools.linter.Increment
import devtools.linter.KDocViolation
import devtools.linter.kdoc.KDocBuffer
import devtools.linter.style.LambdaMethodReferenceTracker
import devtools.linter.style.StyleOptions
import devtools.linter.unused.FunctionUsageTracker

internal class BodyComplexityScorer(
    private val tokens: KotlinTokenStream,
    private var functionName: String?,
    private val functionTracker: FunctionUsageTracker? = null,
    private val identScratch: CharArray = CharArray(128),
    private val collector: LintViolationCollector? = null,
    private val styleOptions: StyleOptions = StyleOptions(enabled = false),
    private val forbidLocalPropertyKDoc: Boolean = false,
    private val forbidDirectMockK: Boolean = false,
    private val suppressed: Boolean = false,
    private val methodRefTracker: LambdaMethodReferenceTracker? = null
) {
    private data class BraceCandidate(
        val line: Int,
        val keyword: String
    )

    private class IfChainState {
        var justifiesBraces: Boolean = false
        var firstLine: Int = -1
        var firstKeyword: String = ""
        var extraCandidates: ArrayList<BraceCandidate>? = null

        /**
         * Records a removable single-line brace branch inside this `if`/`else` chain.
         *
         * @param line Opening line number of `{`.
         * @param keyword Control-flow keyword (`if` or `else`).
         * @see [emitViolations]
         */
        fun addCandidate(line: Int, keyword: String) {
            if (firstLine < 0) {
                firstLine = line
                firstKeyword = keyword
                return
            }
            val target = extraCandidates
                ?: ArrayList<BraceCandidate>(2)
                    .also { extraCandidates = it }
            target.add(BraceCandidate(line, keyword))
        }

        /**
         * Emits `if-else-braces` violations when no branch in the chain required braces.
         *
         * @param collector Optional violation sink for the current file.
         * @see [BodyComplexityScorer]
         */
        fun emitViolations(collector: LintViolationCollector?) {
            if (justifiesBraces || firstLine < 0 || collector == null)
                return
            collector.addStyle(
                "if-else-braces",
                firstLine,
                "Omit unnecessary braces on single-line '$firstKeyword' branch."
            )
            val extras = extraCandidates ?: return
            for ((line, keyword) in extras) {
                collector.addStyle(
                    "if-else-braces",
                    line,
                    "Omit unnecessary braces on single-line '$keyword' branch."
                )
            }
        }
    }

    private data class OperandState(
        var lastOp: TokenKind?,
        var prevKind: TokenKind? = null,
        var prevWasThis: Boolean = false,
        var consumedAny: Boolean = false,
        var lastCalleeWasZeroArg: Boolean = false,
        var chainHasCall: Boolean = false,
        var pendingDotLine: Int = -1,
        var pendingDotNewline: Boolean = false,
        var pendingGenericCall: Boolean = false,
        var pendingGenericCallBrokeLine: Boolean = false,
        var pendingGenericCallDotLine: Int = -1,
        var typeArgDepth: Int = 0
    ) {
        /**
         * Clears chained-call tracking fields when starting a non-qualified or operator boundary.
         *
         * @see [BodyComplexityScorer]
         */
        fun resetChain() {
            chainHasCall = false
            pendingDotLine = -1
            pendingDotNewline = false
            pendingGenericCall = false
            pendingGenericCallBrokeLine = false
            pendingGenericCallDotLine = -1
            typeArgDepth = 0
            lastCalleeWasZeroArg = false
        }
    }

    private var collected: ArrayList<Increment>? = null
    private var collectingConditionOps: Boolean = false
    private var conditionOpCount: Int = 0
    private var lastChainedCallViolationLine: Int = -1

    val increments: List<Increment>
        get() =
            collected ?: emptyList()

    /**
     * Scores a `{ ... }` block at [nesting] depth.
     *
     * @param nesting Current enclosing nesting level.
     * @see [KotlinComplexityParser]
     */
    fun scoreBlock(nesting: Int) {
        if (tokens.kind != TokenKind.LBRACE)
            return
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE)
                stepBlockStatement(nesting)
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Skips a single property initializer expression without recording complexity increments.
     *
     * @param stopAtAccessor When true, stops before a newline-starting `get` / `set` accessor.
     * @see [KotlinComplexityParser]
     */
    fun skipSingleExpression(stopAtAccessor: Boolean) {
        scoreExpression(nesting = 0, allowComma = false, stopAtAccessor = stopAtAccessor)
        collected?.clear()
    }

    /**
     * Scores a single expression (including logical chains, calls, lambdas, and control flow).
     *
     * @param nesting Current nesting depth.
     * @param allowComma Whether commas are consumed as part of the expression.
     * @param stopAtAccessor Whether to stop at a newline-starting `get`/`set` accessor.
     * @see [Increment]
     */
    fun scoreExpression(
        nesting: Int,
        allowComma: Boolean,
        stopAtAccessor: Boolean = false
    ) {
        scoreLogicalChain(
            nesting = nesting,
            inheritedOp = null,
            allowComma = allowComma,
            stopAtAccessor = stopAtAccessor
        )
    }

    /**
     * Steps one statement or semicolon inside an open `{ ... }` block at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreBlock]
     */
    private fun stepBlockStatement(nesting: Int) {
        val before = tokens.tokenIndex
        if (tokens.kind == TokenKind.SEMICOLON)
            tokens.advance()
        else
            scoreStatement(nesting)
        if (tokens.tokenIndex == before)
            tokens.advance()
    }

    /**
     * Scores one Kotlin statement inside a block at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreBlock]
     */
    private fun scoreStatement(nesting: Int) {
        when (tokens.kind) {
            TokenKind.KW_IF -> scoreIf(nesting, isElseIf = false)
            TokenKind.KW_WHEN -> scoreWhen(nesting)
            TokenKind.KW_FOR -> scoreLoopWithHeader(nesting, "for")
            TokenKind.KW_WHILE -> scoreLoopWithHeader(nesting, "while")
            TokenKind.KW_DO -> scoreDoWhile(nesting)
            TokenKind.KW_TRY -> scoreTry(nesting)
            TokenKind.KW_FUN -> scoreNestedFunction(nesting)
            TokenKind.KW_VAL, TokenKind.KW_VAR -> scoreLocalProperty(nesting)
            TokenKind.KW_CLASS, TokenKind.KW_INTERFACE -> scoreLocalClass(nesting)
            else -> scoreExpression(nesting, allowComma = false)
        }
    }

    /**
     * Parses a local `val`/`var` declaration at [nesting], validating forbidden property KDoc.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [stepLocalPropertyToken]
     */
    private fun scoreLocalProperty(nesting: Int) {
        checkLocalPropertyKDoc()
        tokens.advance()
        while (tokens.kind != TokenKind.EOF) {
            if (stepLocalPropertyToken(nesting))
                return
        }
    }

    /**
     * Emits a forbidden-KDoc violation when a KDoc block is attached to the current local variable.
     *
     * @see [KDocBuffer]
     */
    private fun checkLocalPropertyKDoc() {
        if (!forbidLocalPropertyKDoc || suppressed)
            return
        val target = collector ?: return
        if (tokens.kdocBuffer?.isAttachedTo(tokens.tokenIndex) == true) {
            target.addKDoc(
                KDocViolation(
                    target.displayPath,
                    "<local>",
                    tokens.line,
                    KDocBuffer.FORBIDDEN_PROPERTY_KDOC
                )
            )
        }
    }

    /**
     * Advances through one token of a local property declaration until its initializer or end.
     *
     * @param nesting Current enclosing nesting depth.
     * @return True when the local property declaration has finished.
     * @see [scoreLocalProperty]
     */
    private fun stepLocalPropertyToken(nesting: Int): Boolean {
        when (tokens.kind) {
            TokenKind.EQ, TokenKind.KW_BY -> {
                tokens.advance()
                scoreExpression(nesting, allowComma = false)
                return true
            }
            TokenKind.SEMICOLON, TokenKind.RBRACE -> return true
            TokenKind.LPAREN -> scoreParenGroup(nesting, inheritedOp = null)
            TokenKind.LT -> skipTypeArgs()
            else -> {
                if (tokens.hadNewlineBefore && isStatementStart(tokens.kind))
                    return true
                tokens.advance()
            }
        }
        return false
    }

    /**
     * Scores a local class or interface body inside a function at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreStatement]
     */
    private fun scoreLocalClass(nesting: Int) {
        val savedName = functionName
        functionName = null
        try {
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.LBRACE) {
                if (tokens.kind == TokenKind.RBRACE || tokens.kind == TokenKind.SEMICOLON)
                    return
                tokens.advance()
            }
            if (tokens.kind == TokenKind.LBRACE)
                scoreBlock(nesting + 1)
        } finally {
            functionName = savedName
        }
    }

    /**
     * Scores an `if` / `else if` / `else` branch and enforces layout, brace, and condition rules.
     *
     * @param nesting Current enclosing nesting depth.
     * @param isElseIf True when this `if` directly follows `else`.
     * @param chainState Shared brace-justification state across an `if`/`else` chain.
     * @return Updated [IfChainState] if any branch used braces, or null.
     * @see [scoreElseClause]
     */
    private fun scoreIf(
        nesting: Int,
        isElseIf: Boolean,
        chainState: IfChainState? = null
    ): IfChainState? {
        val ifLine = tokens.line
        if (isElseIf)
            addIncrement(ifLine, "else if", nesting = 0)
        else
            addIncrement(ifLine, "if", nesting = nesting)

        tokens.advance()
        if (tokens.kind == TokenKind.LPAREN)
            scoreConditionParenGroup(nesting, tokens.line)

        val condEndLine = tokens.previousLine
        val thenStartLine = tokens.line
        val thenIsBlock = tokens.kind == TokenKind.LBRACE
        val reportedOnIfLine = checkThenBranchStart(ifLine, condEndLine, thenStartLine, thenIsBlock)

        var activeChain = chainState
        if (thenIsBlock && isIfElseBracesActive())
            activeChain = activeChain ?: IfChainState()
        scoreIfBranch(nesting + 1, "if", activeChain)
        checkSingleLineBlock(thenIsBlock, thenStartLine, tokens.previousLine, "if")

        if (tokens.kind == TokenKind.KW_ELSE)
            activeChain = scoreElseClause(
                nesting = nesting,
                ifLine = ifLine,
                thenIsBlock = thenIsBlock,
                thenEndLine = tokens.previousLine,
                reportedOnIfLine = reportedOnIfLine,
                chainState = activeChain
            )

        if (!isElseIf)
            activeChain?.emitViolations(collector)
        return activeChain
    }

    /**
     * Checks that a braceless `if` body starts on a separate line from the condition.
     *
     * @param ifLine Line number of the `if` keyword.
     * @param condEndLine Closing line number of the condition header.
     * @param thenStartLine Starting line number of the `if` branch.
     * @param thenIsBlock True when the `if` branch opens with `{`.
     * @return True if a violation was emitted on [ifLine].
     * @see [scoreIf]
     */
    private fun checkThenBranchStart(
        ifLine: Int,
        condEndLine: Int,
        thenStartLine: Int,
        thenIsBlock: Boolean
    ): Boolean {
        if (!isIfElseLayoutActive() || tokens.kind == TokenKind.EOF)
            return false
        if (!thenIsBlock && thenStartLine == condEndLine) {
            collector?.addStyle("if-else-layout", ifLine, "'if' branch must be placed on a separate line.")
            return true
        }
        return false
    }

    /**
     * Scores the `else` or `else if` continuation of an `if` statement and enforces layout rules.
     *
     * @param nesting Current enclosing nesting depth.
     * @param ifLine Line number of the paired `if` keyword.
     * @param thenIsBlock True when the `if` branch opened with `{`.
     * @param thenEndLine Ending line number of the `if` branch.
     * @param reportedOnIfLine True when a violation was already reported on [ifLine].
     * @param chainState Shared brace-justification state across the `if`/`else` chain.
     * @return Updated [IfChainState] if any branch used braces, or null.
     * @see [scoreIf]
     */
    private fun scoreElseClause(
        nesting: Int,
        ifLine: Int,
        thenIsBlock: Boolean,
        thenEndLine: Int,
        reportedOnIfLine: Boolean,
        chainState: IfChainState?
    ): IfChainState? {
        val elseLine = tokens.line
        val duplicate = reportedOnIfLine && elseLine == ifLine
        var reportedOnElseLine = false
        if (isIfElseLayoutActive() && !thenIsBlock && elseLine == thenEndLine) {
            reportedOnElseLine = true
            if (!duplicate) {
                collector?.addStyle(
                    "if-else-layout",
                    elseLine,
                    "'else' must be placed on a separate line from the 'if' body."
                )
            }
        }

        tokens.advance()
        if (tokens.kind == TokenKind.KW_IF)
            return scoreIf(nesting, isElseIf = true, chainState = chainState)

        addIncrement(elseLine, "else", nesting = 0)
        val elseStartLine = tokens.line
        val elseIsBlock = tokens.kind == TokenKind.LBRACE
        if (shouldReportElseBranchLayout(elseIsBlock, elseStartLine, elseLine, duplicate, reportedOnElseLine)) {
            collector?.addStyle(
                "if-else-layout",
                elseLine,
                "'else' branch must be placed on a separate line."
            )
        }

        var activeChain = chainState
        if (elseIsBlock && isIfElseBracesActive())
            activeChain = activeChain ?: IfChainState()
        scoreIfBranch(nesting + 1, "else", activeChain)
        checkSingleLineBlock(elseIsBlock, elseStartLine, tokens.previousLine, "else")
        return activeChain
    }

    /**
     * Scores an `if`/`else` branch while checking whether a `{ ... }` block has unnecessary braces.
     *
     * @param nesting Nesting depth inside the branch.
     * @param keyword Branch keyword (`if` or `else`).
     * @param chainState Optional chain state for `if-else-braces`, or null when disabled.
     * @see [inspectBraceBranch]
     */
    private fun scoreIfBranch(nesting: Int, keyword: String, chainState: IfChainState?) {
        if (tokens.kind != TokenKind.LBRACE) {
            scoreBranch(nesting)
            return
        }
        if (chainState == null) {
            scoreBlock(nesting)
            return
        }
        inspectBraceBranch(nesting, keyword, chainState)
    }

    /**
     * Scores a `{ ... }` `if`/`else` branch and updates [chainState] with candidate or justification.
     *
     * @param nesting Nesting depth inside the block.
     * @param keyword Branch keyword (`if` or `else`).
     * @param chainState Shared brace-justification state for the `if`/`else` chain.
     * @see [scoreIfBranch]
     */
    private fun inspectBraceBranch(nesting: Int, keyword: String, chainState: IfChainState) {
        val openLine = tokens.line
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        var statementCount = 0
        var firstStmtStartLine = -1
        var firstStmtEndLine = -1
        var firstStmtRequiresBraces = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                if (tokens.kind == TokenKind.SEMICOLON) {
                    tokens.advance()
                    continue
                }
                if (statementCount == 0) {
                    firstStmtStartLine = tokens.line
                    firstStmtRequiresBraces = isBraceRequiredStatementStart(tokens.kind)
                }
                statementCount++
                stepBraceBranchStatement(nesting)
                if (statementCount == 1)
                    firstStmtEndLine = tokens.previousLine
            }
            val closeLine = if (tokens.kind == TokenKind.RBRACE) {
                val line = tokens.line
                tokens.advance()
                line
            } else {
                chainState.justifiesBraces = true
                return
            }
            recordBraceOutcome(
                chainState = chainState,
                keyword = keyword,
                openLine = openLine,
                closeLine = closeLine,
                statementCount = statementCount,
                firstStmtStartLine = firstStmtStartLine,
                firstStmtEndLine = firstStmtEndLine,
                firstStmtRequiresBraces = firstStmtRequiresBraces
            )
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Consumes one statement inside an inspected `{ ... }` branch while guaranteeing token progress.
     *
     * @param nesting Nesting depth inside the block.
     * @see [inspectBraceBranch]
     */
    private fun stepBraceBranchStatement(nesting: Int) {
        val before = tokens.tokenIndex
        scoreStatement(nesting)
        if (tokens.tokenIndex == before)
            tokens.advance()
    }

    /**
     * Evaluates whether an inspected `{ ... }` branch justifies braces or is a removal candidate.
     *
     * @param chainState Shared brace-justification state for the `if`/`else` chain.
     * @param keyword Branch keyword (`if` or `else`).
     * @param openLine One-based line number of opening `{`.
     * @param closeLine One-based line number of closing `}`.
     * @param statementCount Number of top-level statements inside `{ ... }`.
     * @param firstStmtStartLine Starting line of the first statement.
     * @param firstStmtEndLine Ending line of the first statement.
     * @param firstStmtRequiresBraces True when the statement cannot stand unbraced in `if`/`else`.
     * @see [inspectBraceBranch]
     */
    private fun recordBraceOutcome(
        chainState: IfChainState,
        keyword: String,
        openLine: Int,
        closeLine: Int,
        statementCount: Int,
        firstStmtStartLine: Int,
        firstStmtEndLine: Int,
        firstStmtRequiresBraces: Boolean
    ) {
        if (statementCount != 1 || firstStmtRequiresBraces || firstStmtStartLine != firstStmtEndLine) {
            chainState.justifiesBraces = true
            return
        }
        if (openLine == closeLine) {
            if (!isIfElseLayoutActive())
                chainState.addCandidate(openLine, keyword)
            return
        }
        if (firstStmtStartLine == openLine + 1 && closeLine == firstStmtEndLine + 1)
            chainState.addCandidate(openLine, keyword)
        else
            chainState.justifiesBraces = true
    }

    /**
     * Returns whether [kind] starts a statement that requires braces inside an `if`/`else` branch.
     *
     * @param kind First [TokenKind] of the branch statement.
     * @return True when removing `{}` would change binding or be invalid Kotlin syntax.
     * @see [inspectBraceBranch]
     */
    private fun isBraceRequiredStatementStart(kind: TokenKind): Boolean =
        when (kind) {
            TokenKind.KW_VAL,
            TokenKind.KW_VAR,
            TokenKind.KW_FUN,
            TokenKind.KW_CLASS,
            TokenKind.KW_INTERFACE,
            TokenKind.KW_IF,
            TokenKind.KW_WHEN,
            TokenKind.KW_FOR,
            TokenKind.KW_WHILE,
            TokenKind.KW_DO,
            TokenKind.KW_TRY -> true
            else -> false
        }

    /**
     * Returns whether unnecessary-braces checks on single-line `if`/`else` branches are active.
     *
     * @return True when style checks and `ifElseBraces` are enabled and not suppressed.
     * @see [StyleOptions]
     */
    private fun isIfElseBracesActive(): Boolean =
        styleOptions.enabled && styleOptions.ifElseBraces && !suppressed

    /**
     * Checks whether a braceless `else` branch started on the same line as `else` without duplicating.
     *
     * @param elseIsBlock True when `else` opens with `{`.
     * @param elseStartLine Opening line number of the `else` branch.
     * @param elseLine Line number of the `else` keyword.
     * @param duplicate True when a violation was already recorded on the paired `if` line.
     * @param reportedOnElseLine True when a violation was already recorded on [elseLine].
     * @return True when a layout violation should be reported.
     * @see [scoreElseClause]
     */
    private fun shouldReportElseBranchLayout(
        elseIsBlock: Boolean,
        elseStartLine: Int,
        elseLine: Int,
        duplicate: Boolean,
        reportedOnElseLine: Boolean
    ): Boolean {
        if (!isIfElseLayoutActive() || elseIsBlock || elseStartLine != elseLine)
            return false
        if (duplicate || reportedOnElseLine)
            return false
        return tokens.kind != TokenKind.EOF
    }

    /**
     * Emits a style violation when an `if` or `else` `{ ... }` block closes on its opening line.
     *
     * @param isBlock True when the branch uses `{ ... }`.
     * @param startLine Opening line number of the branch.
     * @param endLine Closing line number of the branch.
     * @param keyword Control-flow keyword (`if` or `else`).
     * @see [scoreIf]
     */
    private fun checkSingleLineBlock(isBlock: Boolean, startLine: Int, endLine: Int, keyword: String) {
        if (!isIfElseLayoutActive() || !isBlock)
            return
        if (endLine == startLine) {
            collector?.addStyle(
                "if-else-layout",
                startLine,
                "Single-line '$keyword' block must be placed on separate lines."
            )
        }
    }

    /**
     * Returns whether `if`/`else` layout checks are active for the current scope.
     *
     * @return True when style checks and `ifElseLayout` are enabled and not suppressed.
     * @see [StyleOptions]
     */
    private fun isIfElseLayoutActive(): Boolean =
        styleOptions.enabled && styleOptions.ifElseLayout && !suppressed

    /**
     * Scores a single control-flow branch (block or single statement) at [nesting].
     *
     * @param nesting Nesting level inside the branch.
     * @see [scoreBlock]
     */
    private fun scoreBranch(nesting: Int) {
        when (tokens.kind) {
            TokenKind.LBRACE -> scoreBlock(nesting)
            TokenKind.SEMICOLON -> tokens.advance()
            else -> scoreStatement(nesting)
        }
    }

    /**
     * Scores a `when` expression/statement and all its entries at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreWhenEntry]
     */
    private fun scoreWhen(nesting: Int) {
        addIncrement(tokens.line, "when", nesting = nesting)
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            if (tokens.kind == TokenKind.LPAREN)
                scoreParenGroup(nesting, inheritedOp = null)
            if (tokens.kind != TokenKind.LBRACE)
                return

            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE)
                stepWhenBody(nesting + 1)
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Processes one entry inside a `when` body and guarantees token progress.
     *
     * @param entryNesting Nesting depth inside `when` branches.
     * @see [scoreWhen]
     */
    private fun stepWhenBody(entryNesting: Int) {
        val before = tokens.tokenIndex
        scoreWhenEntry(entryNesting)
        if (tokens.tokenIndex == before)
            tokens.advance()
    }

    /**
     * Scores a single `when` branch header and arrow target at [entryNesting].
     *
     * @param entryNesting Nesting depth inside the `when` branch.
     * @see [stepWhenEntry]
     */
    private fun scoreWhenEntry(entryNesting: Int) {
        while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
            val before = tokens.tokenIndex
            if (stepWhenEntry(entryNesting))
                return
            if (tokens.tokenIndex == before)
                tokens.advance()
        }
    }

    /**
     * Advances one condition/guard/arrow step of a `when` entry.
     *
     * @param entryNesting Nesting depth inside the `when` branch.
     * @return True once the `->` branch has finished.
     * @see [scoreWhenEntry]
     */
    private fun stepWhenEntry(entryNesting: Int): Boolean {
        if (tokens.kind == TokenKind.ARROW) {
            tokens.advance()
            scoreBranch(entryNesting)
            if (tokens.kind == TokenKind.SEMICOLON)
                tokens.advance()
            return true
        }
        if (tokens.kind == TokenKind.KW_ELSE) {
            tokens.advance()
            return false
        }
        if (tokens.kind == TokenKind.KW_IF) {
            tokens.advance()
            scoreLogicalChain(entryNesting, inheritedOp = null, allowComma = false)
            return false
        }
        scoreLogicalChain(entryNesting, inheritedOp = null, allowComma = true)
        if (tokens.kind == TokenKind.COMMA) {
            tokens.advance()
            return false
        }
        return tokens.kind != TokenKind.ARROW && tokens.kind != TokenKind.KW_IF
    }

    /**
     * Scores a `for` or `while` loop header and body at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @param reason Complexity increment label (`for` or `while`).
     * @see [scoreConditionParenGroup]
     */
    private fun scoreLoopWithHeader(nesting: Int, reason: String) {
        addIncrement(tokens.line, reason, nesting = nesting)
        tokens.advance()

        if (tokens.kind == TokenKind.LPAREN) {
            if (reason == "while")
                scoreConditionParenGroup(nesting, tokens.line)
            else
                scoreParenGroup(nesting, inheritedOp = null)
        }

        scoreBranch(nesting + 1)
    }

    /**
     * Scores a `do-while` loop body and trailing `while` condition at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreConditionParenGroup]
     */
    private fun scoreDoWhile(nesting: Int) {
        addIncrement(tokens.line, "do-while", nesting = nesting)
        tokens.advance()

        scoreBranch(nesting + 1)

        if (tokens.kind == TokenKind.KW_WHILE) {
            tokens.advance()
            if (tokens.kind == TokenKind.LPAREN)
                scoreConditionParenGroup(nesting, tokens.line)
        }
    }

    /**
     * Scores a parenthesized `if` or `while` condition and checks its boolean operand count.
     *
     * @param nesting Current enclosing nesting depth.
     * @param condLine Line number where the condition opens.
     * @see [StyleOptions]
     */
    private fun scoreConditionParenGroup(nesting: Int, condLine: Int) {
        val prevCollecting = collectingConditionOps
        val prevCount = conditionOpCount
        collectingConditionOps = true
        conditionOpCount = 0
        try {
            scoreParenGroup(nesting, inheritedOp = null)
            val maxOps = styleOptions.maxConditionOperands
            val totalOperands = 1 + conditionOpCount
            if (isConditionStyleActive(maxOps) && totalOperands > maxOps) {
                collector?.addStyle(
                    "condition-operands",
                    condLine,
                    "Condition has $totalOperands operands (max $maxOps); " +
                        "extract it into a dedicated function."
                )
            }
        } finally {
            collectingConditionOps = prevCollecting
            conditionOpCount = prevCount
        }
    }

    /**
     * Returns whether boolean condition operand checks are active for the current scope.
     *
     * @param maxOps Configured maximum operand threshold.
     * @return True when style checks are enabled, [maxOps] is positive, and not suppressed.
     * @see [StyleOptions]
     */
    private fun isConditionStyleActive(maxOps: Int): Boolean =
        styleOptions.enabled && maxOps > 0 && !suppressed

    /**
     * Scores `try`, `catch`, and `finally` blocks at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreBlock]
     */
    private fun scoreTry(nesting: Int) {
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            if (tokens.kind == TokenKind.LBRACE)
                scoreBlock(nesting)

            while (tokens.kind == TokenKind.KW_CATCH) {
                addIncrement(tokens.line, "catch", nesting = nesting)
                tokens.advance()
                if (tokens.kind == TokenKind.LPAREN)
                    scoreParenGroup(nesting, inheritedOp = null)
                if (tokens.kind == TokenKind.LBRACE)
                    scoreBlock(nesting + 1)
            }

            if (tokens.kind == TokenKind.KW_FINALLY) {
                tokens.advance()
                if (tokens.kind == TokenKind.LBRACE)
                    scoreBlock(nesting)
            }
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Scores a nested local or anonymous function at `nesting + 1`.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [skipNestedFunctionHeader]
     */
    private fun scoreNestedFunction(nesting: Int) {
        val savedName = functionName
        val prevCollecting = collectingConditionOps
        functionName = null
        collectingConditionOps = false
        try {
            tokens.advance()
            skipNestedFunctionHeader(nesting + 1)
            if (tokens.kind == TokenKind.LBRACE) {
                scoreBlock(nesting + 1)
            } else if (tokens.kind == TokenKind.EQ) {
                tokens.advance()
                scoreExpression(nesting + 1, allowComma = false)
            }
        } finally {
            functionName = savedName
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Skips a nested function signature while scoring any default parameter expressions.
     *
     * @param bodyNesting Nesting depth used for default-value expressions.
     * @see [scoreNestedFunction]
     */
    private fun skipNestedFunctionHeader(bodyNesting: Int) {
        while (tokens.kind != TokenKind.EOF) {
            if (tokens.kind == TokenKind.LBRACE || tokens.kind == TokenKind.EQ)
                return
            if (tokens.kind == TokenKind.RBRACE || tokens.kind == TokenKind.SEMICOLON)
                return
            if (tokens.kind == TokenKind.LPAREN)
                scoreParenGroup(bodyNesting, inheritedOp = null)
            else
                tokens.advance()
        }
    }

    /**
     * Scores an anonymous `object` literal expression at `nesting + 1`.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreBlock]
     */
    private fun scoreObjectLiteral(nesting: Int) {
        val savedName = functionName
        val prevCollecting = collectingConditionOps
        functionName = null
        collectingConditionOps = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.LBRACE) {
                when (tokens.kind) {
                    TokenKind.LPAREN -> scoreParenGroup(nesting + 1, inheritedOp = null)
                    TokenKind.RBRACE, TokenKind.SEMICOLON -> return
                    else -> tokens.advance()
                }
            }
            if (tokens.kind == TokenKind.LBRACE)
                scoreBlock(nesting + 1)
        } finally {
            functionName = savedName
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Scores a chain of `&&`/`||` operands and checks multi-operand line layout.
     *
     * @param nesting Current enclosing nesting depth.
     * @param inheritedOp Logical operator inherited from an enclosing expression, if any.
     * @param allowComma Whether commas are consumed inside this expression.
     * @param stopAtAccessor Whether to stop at a newline-starting `get`/`set` accessor.
     * @return Last logical operator kind encountered in the chain, or null.
     * @see [scoreOperandChain]
     */
    private fun scoreLogicalChain(
        nesting: Int,
        inheritedOp: TokenKind?,
        allowComma: Boolean,
        stopAtAccessor: Boolean = false
    ): TokenKind? {
        val chainStartLine = tokens.line
        var lastOp = scoreOperandChain(
            nesting = nesting,
            inheritedOp = inheritedOp,
            allowComma = allowComma,
            stopAtAccessor = stopAtAccessor
        )
        var directOps = 0
        var prevOperandEndLine = tokens.previousLine
        var hasSameLineOperands = false
        val isConditionRoot = collectingConditionOps

        while (tokens.kind == TokenKind.ANDAND || tokens.kind == TokenKind.OROR) {
            directOps++
            if (isConditionRoot)
                conditionOpCount++
            lastOp = recordLogicalOperator(lastOp)
            tokens.advance()
            if (tokens.line == prevOperandEndLine)
                hasSameLineOperands = true
            val rightLast = scoreOperandChain(
                nesting = nesting,
                inheritedOp = lastOp,
                allowComma = allowComma,
                stopAtAccessor = stopAtAccessor
            )
            prevOperandEndLine = tokens.previousLine
            if (rightLast != null)
                lastOp = rightLast
        }
        checkChainOperandLayout(isConditionRoot, directOps, hasSameLineOperands, chainStartLine)
        return lastOp
    }

    /**
     * Records a Sonar complexity increment whenever the logical operator kind changes.
     *
     * @param lastOp Previous logical operator kind in the chain, or null.
     * @return Current logical operator [TokenKind].
     * @see [scoreLogicalChain]
     */
    private fun recordLogicalOperator(lastOp: TokenKind?): TokenKind {
        val opKind = tokens.kind
        if (opKind != lastOp) {
            val symbol = if (opKind == TokenKind.ANDAND)
                "&&"
            else
                "||"
            addIncrement(tokens.line, symbol, nesting = 0)
        }
        return opKind
    }

    /**
     * Emits a `condition-operands` style violation when a multi-operand expression shares lines.
     *
     * @param isConditionRoot True when already tracked by an enclosing `if`/`while` condition.
     * @param directOps Count of `&&`/`||` operators in the chain.
     * @param hasSameLineOperands True if consecutive operands share a source line.
     * @param chainStartLine Starting line number of the boolean chain.
     * @see [scoreLogicalChain]
     */
    private fun checkChainOperandLayout(
        isConditionRoot: Boolean,
        directOps: Int,
        hasSameLineOperands: Boolean,
        chainStartLine: Int
    ) {
        if (isConditionRoot || !hasSameLineOperands)
            return
        val maxOps = styleOptions.maxConditionOperands
        val totalOperands = 1 + directOps
        if (isConditionStyleActive(maxOps) && totalOperands > maxOps) {
            collector?.addStyle(
                "condition-operands",
                chainStartLine,
                "Boolean expression with $totalOperands operands (max $maxOps) " +
                    "must place one operand per line."
            )
        }
    }

    /**
     * Scans one operand between logical `&&`/`||` operators at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     * @param inheritedOp Inherited logical operator, if any.
     * @param allowComma Whether commas are part of this operand.
     * @param stopAtAccessor Whether to stop before a newline-starting accessor.
     * @return Effective trailing operator kind, or null.
     * @see [stepOperandToken]
     */
    private fun scoreOperandChain(
        nesting: Int,
        inheritedOp: TokenKind?,
        allowComma: Boolean,
        stopAtAccessor: Boolean
    ): TokenKind? {
        val state = OperandState(lastOp = inheritedOp)
        while (tokens.kind != TokenKind.EOF) {
            val shouldStop = shouldStopExpression(
                kind = tokens.kind,
                consumedAny = state.consumedAny,
                prevKind = state.prevKind,
                allowComma = allowComma,
                stopAtAccessor = stopAtAccessor,
                inTypeArgs = state.typeArgDepth > 0
            )
            if (shouldStop)
                break
            if (stepOperandToken(nesting, state))
                return state.lastOp
        }
        return state.lastOp
    }

    /**
     * Advances a single token inside an operand chain.
     *
     * @param nesting Current enclosing nesting depth.
     * @param state Mutable operand scanning state.
     * @return True when a labeled loop completed the operand.
     * @see [scoreOperandChain]
     */
    private fun stepOperandToken(nesting: Int, state: OperandState): Boolean {
        if (stepControlOrScopedOperand(nesting, state))
            return false
        return stepPrimaryOperand(nesting, state)
    }

    /**
     * Handles control-flow, jump, or template tokens starting an operand.
     *
     * @param nesting Current enclosing nesting depth.
     * @param state Mutable operand scanning state.
     * @return True when a scoped/control operand was consumed.
     * @see [stepPrimaryOperand]
     */
    private fun stepControlOrScopedOperand(nesting: Int, state: OperandState): Boolean {
        when (tokens.kind) {
            TokenKind.KW_IF -> scoreIf(nesting, isElseIf = false)
            TokenKind.KW_WHEN -> scoreWhen(nesting)
            TokenKind.KW_TRY -> scoreTry(nesting)
            TokenKind.KW_FUN -> scoreNestedFunction(nesting)
            TokenKind.KW_OBJECT -> scoreObjectLiteral(nesting)
            TokenKind.KW_BREAK -> scoreJump("break")
            TokenKind.KW_CONTINUE -> scoreJump("continue")
            TokenKind.TEMPLATE_START -> scoreTemplateExpression(nesting)
            else -> return false
        }
        state.resetChain()
        state.prevKind = TokenKind.LITERAL
        state.prevWasThis = false
        state.consumedAny = true
        return true
    }

    /**
     * Handles primary tokens, groups, calls, and qualified selectors inside an operand.
     *
     * @param nesting Current enclosing nesting depth.
     * @param state Mutable operand scanning state.
     * @return True when a labeled loop completed the operand.
     * @see [stepOperandToken]
     */
    private fun stepPrimaryOperand(nesting: Int, state: OperandState): Boolean {
        val kind = tokens.kind
        when (kind) {
            TokenKind.KW_RETURN -> {
                state.resetChain()
                scoreReturnOrLabel()
            }
            TokenKind.BANG -> {
                state.resetChain()
                stepBangOperand(nesting)
            }
            TokenKind.DOUBLE_BANG -> {
                state.lastCalleeWasZeroArg = false
                tokens.advance()
            }
            TokenKind.LPAREN -> stepParenOperand(nesting, state)
            TokenKind.LBRACE -> scoreLambda(nesting + 1, state)
            TokenKind.LBRACKET -> {
                state.lastCalleeWasZeroArg = false
                scoreBracketGroup(nesting)
            }
            TokenKind.IDENTIFIER -> return stepIdentifierOperand(nesting, state)
            TokenKind.KW_THIS -> return stepThisOperand(state)
            TokenKind.DOT, TokenKind.SAFE_DOT -> return stepDotOperand(kind, state)
            else -> stepOtherPrimaryOperand(kind, state)
        }
        state.prevKind = resolvedPrevKind(kind)
        state.prevWasThis = false
        state.consumedAny = true
        return false
    }

    /**
     * Consumes a `this` expression receiver and resets any preceding call chain.
     *
     * @param state Mutable operand scanning state.
     * @return Always false.
     * @see [stepPrimaryOperand]
     */
    private fun stepThisOperand(state: OperandState): Boolean {
        state.resetChain()
        tokens.advance()
        state.prevKind = TokenKind.KW_THIS
        state.prevWasThis = true
        state.consumedAny = true
        return false
    }

    /**
     * Consumes `.` or `?.` and records dot line info for same-line chained-call checks.
     *
     * @param kind Current selector token kind (`DOT` or `SAFE_DOT`).
     * @param state Mutable operand scanning state.
     * @return Always false.
     * @see [stepPrimaryOperand]
     */
    private fun stepDotOperand(kind: TokenKind, state: OperandState): Boolean {
        val keepThis = state.prevKind == TokenKind.KW_THIS
        if (state.typeArgDepth == 0) {
            state.pendingDotLine = tokens.line
            state.pendingDotNewline = tokens.hadNewlineBefore
            state.pendingGenericCall = false
            state.lastCalleeWasZeroArg = false
        }
        tokens.advance()
        state.prevKind = kind
        state.prevWasThis = keepThis
        state.consumedAny = true
        return false
    }

    /**
     * Consumes type-argument delimiters, literals, or operators inside an operand chain.
     *
     * @param kind Current [TokenKind].
     * @param state Mutable operand scanning state.
     * @see [stepPrimaryOperand]
     */
    private fun stepOtherPrimaryOperand(kind: TokenKind, state: OperandState) {
        when (kind) {
            TokenKind.LT -> stepGenericOpenOrOperator(state)
            TokenKind.GT -> stepGenericCloseOrOperator(state)
            else -> {
                if (state.typeArgDepth == 0)
                    state.resetChain()
                tokens.advance()
            }
        }
    }

    /**
     * Handles `<` either as opening generic call type arguments or as a comparison operator.
     *
     * @param state Mutable operand scanning state.
     * @see [stepOtherPrimaryOperand]
     */
    private fun stepGenericOpenOrOperator(state: OperandState) {
        if (state.pendingGenericCall || state.typeArgDepth > 0)
            state.typeArgDepth++
        else
            state.resetChain()
        tokens.advance()
    }

    /**
     * Handles `>` either closing generic call type arguments or as a comparison operator.
     *
     * @param state Mutable operand scanning state.
     * @see [stepOtherPrimaryOperand]
     */
    private fun stepGenericCloseOrOperator(state: OperandState) {
        if (state.typeArgDepth <= 0) {
            state.resetChain()
            tokens.advance()
            return
        }
        state.typeArgDepth--
        tokens.advance()
        if (state.typeArgDepth == 0 && state.pendingGenericCall) {
            if (isDirectCallFollower()) {
                if (state.chainHasCall && !state.pendingGenericCallBrokeLine)
                    reportChainedCall(state.pendingGenericCallDotLine)
                state.chainHasCall = true
            }
            state.pendingGenericCall = false
        }
    }

    /**
     * Scores a `{ ... }` lambda expression while checking `method-reference` rules.
     *
     * @param nesting Nesting depth inside the lambda block.
     * @param state Enclosing operand chain state.
     * @see [LambdaMethodReferenceTracker]
     */
    private fun scoreLambda(nesting: Int, state: OperandState) {
        if (!isTrailingLambdaFollower(state.prevKind))
            state.resetChain()
        val allowImplicitIt = !state.lastCalleeWasZeroArg
        state.lastCalleeWasZeroArg = false
        val tracker = methodRefTracker
        if (!isMethodReferenceActive() || tracker == null) {
            scoreBlock(nesting)
            return
        }
        val savedDepth = tracker.enterLambda(tokens, tokens.line, allowImplicitIt)
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE)
                stepBlockStatement(nesting)
            tracker.exitLambda(tokens, collector)
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            tracker.restoreDepth(tokens, savedDepth)
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Returns whether [prevKind] attaches a trailing lambda directly to a call chain.
     *
     * @param prevKind Immediately preceding [TokenKind], or null.
     * @return True for `name { ... }`, `name(...) { ... }`, or `name<...> { ... }`.
     * @see [scoreLambda]
     */
    private fun isTrailingLambdaFollower(prevKind: TokenKind?): Boolean =
        prevKind == TokenKind.IDENTIFIER ||
            prevKind == TokenKind.RPAREN ||
            prevKind == TokenKind.GT

    /**
     * Returns whether lambda-to-method-reference checks are enabled in this scope.
     *
     * @return True when style checks, `methodReference`, and [methodRefTracker] are active.
     * @see [StyleOptions]
     */
    private fun isMethodReferenceActive(): Boolean =
        styleOptions.enabled &&
            styleOptions.methodReference &&
            !suppressed &&
            methodRefTracker != null

    /**
     * Returns whether chained-call-newline checks are enabled in this scope.
     *
     * @return True when style checks and `chainedCallNewLine` are enabled and not suppressed.
     * @see [StyleOptions]
     */
    private fun isChainedCallNewlineActive(): Boolean =
        styleOptions.enabled && styleOptions.chainedCallNewLine && !suppressed

    /**
     * Reports a `chained-call-newline` violation once per line when [dotLine] is eligible.
     *
     * @param dotLine One-based line number of the selector triggering the violation.
     * @see [StyleOptions]
     */
    private fun reportChainedCall(dotLine: Int) {
        if (!isChainedCallNewlineActive() || dotLine <= 0 || dotLine == lastChainedCallViolationLine)
            return
        lastChainedCallViolationLine = dotLine
        collector?.addStyle(
            "chained-call-newline",
            dotLine,
            "Place each chained function call after the first on a new line."
        )
    }

    /**
     * Consumes a unary `!` operator and any immediately following parenthesized group.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [stepPrimaryOperand]
     */
    private fun stepBangOperand(nesting: Int) {
        tokens.advance()
        if (tokens.kind == TokenKind.LPAREN)
            scoreParenGroup(nesting, inheritedOp = null)
    }

    /**
     * Scores a `(...)` group while isolating call arguments from enclosing `if`/`while` operand counts.
     *
     * @param nesting Current enclosing nesting depth.
     * @param state Mutable operand scanning state.
     * @see [isGroupingParen]
     */
    private fun stepParenOperand(nesting: Int, state: OperandState) {
        val grouping = isGroupingParen(state.prevKind)
        if (grouping)
            state.resetChain()
        val passInherited = if (state.prevKind == null || state.prevKind == TokenKind.EQ)
            state.lastOp
        else
            null
        val prevCollecting = collectingConditionOps
        if (!grouping)
            collectingConditionOps = false
        val innerOp = try {
            scoreParenGroup(nesting, inheritedOp = passInherited)
        } finally {
            collectingConditionOps = prevCollecting
        }
        if (passInherited != null || !state.consumedAny)
            state.lastOp = innerOp ?: state.lastOp
    }

    /**
     * Returns whether `(` following [prevKind] is a boolean grouping parenthesis rather than a call.
     *
     * @param prevKind Immediately preceding [TokenKind], or null at expression start.
     * @return True when the parenthesized group contributes to an enclosing boolean condition.
     * @see [stepParenOperand]
     */
    private fun isGroupingParen(prevKind: TokenKind?): Boolean =
        when (prevKind) {
            null,
            TokenKind.EQ,
            TokenKind.OPERATOR,
            TokenKind.BANG,
            TokenKind.COLON,
            TokenKind.KW_RETURN,
            TokenKind.KW_THROW -> true
            else -> false
        }

    /**
     * Scores an identifier, call, recursion, or labeled loop inside an operand.
     *
     * @param nesting Current enclosing nesting depth.
     * @param state Mutable operand scanning state.
     * @return True if the identifier introduced a labeled loop construct.
     * @see [scoreIdentifierOrCall]
     */
    private fun stepIdentifierOperand(nesting: Int, state: OperandState): Boolean {
        val identHadNewline = tokens.hadNewlineBefore
        val prevKind = state.prevKind
        val isZeroArg = isMethodReferenceActive() &&
            methodRefTracker?.isZeroArgCallee(tokens) == true
        val handled = scoreIdentifierOrCall(nesting, prevKind, state.prevWasThis)
        updateChainAfterIdentifier(state, handled, prevKind, identHadNewline, isZeroArg)
        state.prevKind = handled
        state.prevWasThis = false
        state.consumedAny = true
        return handled == TokenKind.KW_FOR || handled == TokenKind.KW_WHILE || handled == TokenKind.KW_DO
    }

    /**
     * Updates call-chain and zero-arg-callee state after consuming an identifier operand.
     *
     * @param state Mutable operand scanning state.
     * @param handled Normalized token kind returned by [scoreIdentifierOrCall].
     * @param prevKind Token kind before the identifier.
     * @param identHadNewline True when a newline preceded the identifier itself.
     * @param isZeroArg True when the identifier matched a zero-parameter lambda callee.
     * @see [stepIdentifierOperand]
     */
    private fun updateChainAfterIdentifier(
        state: OperandState,
        handled: TokenKind,
        prevKind: TokenKind?,
        identHadNewline: Boolean,
        isZeroArg: Boolean
    ) {
        if (handled != TokenKind.IDENTIFIER || state.typeArgDepth > 0)
            return
        val isDirectCall = isDirectCallFollower()
        val isGenericCandidate = tokens.kind == TokenKind.LT && !tokens.hadSpaceBefore
        state.lastCalleeWasZeroArg = isZeroArg && (isDirectCall || isGenericCandidate)
        if (prevKind == TokenKind.DOT || prevKind == TokenKind.SAFE_DOT)
            updateQualifiedChainIdentifier(state, identHadNewline, isDirectCall, isGenericCandidate)
        else
            startNewChainFromIdentifier(state, isDirectCall, isGenericCandidate)
    }

    /**
     * Updates chain state and emits `chained-call-newline` on a qualified call following `.` or `?.`.
     *
     * @param state Mutable operand scanning state.
     * @param identHadNewline True when a newline preceded the member identifier.
     * @param isDirectCall True when followed by `(` or same-line `{`.
     * @param isGenericCandidate True when followed immediately by `<`.
     * @see [updateChainAfterIdentifier]
     */
    private fun updateQualifiedChainIdentifier(
        state: OperandState,
        identHadNewline: Boolean,
        isDirectCall: Boolean,
        isGenericCandidate: Boolean
    ) {
        val brokeBeforeCall = state.pendingDotNewline || identHadNewline
        if (isDirectCall) {
            if (state.chainHasCall && !brokeBeforeCall)
                reportChainedCall(state.pendingDotLine)
            state.chainHasCall = true
            state.pendingGenericCall = false
        } else if (isGenericCandidate) {
            state.pendingGenericCall = true
            state.pendingGenericCallBrokeLine = brokeBeforeCall
            state.pendingGenericCallDotLine = state.pendingDotLine
        } else {
            state.pendingGenericCall = false
        }
    }

    /**
     * Initializes call-chain tracking on a leading unqualified identifier or constructor call.
     *
     * @param state Mutable operand scanning state.
     * @param isDirectCall True when followed by `(` or same-line `{`.
     * @param isGenericCandidate True when followed immediately by `<`.
     * @see [updateChainAfterIdentifier]
     */
    private fun startNewChainFromIdentifier(
        state: OperandState,
        isDirectCall: Boolean,
        isGenericCandidate: Boolean
    ) {
        state.chainHasCall = isDirectCall
        state.pendingDotLine = -1
        state.pendingDotNewline = false
        state.pendingGenericCall = isGenericCandidate
        state.pendingGenericCallBrokeLine = true
        state.pendingGenericCallDotLine = -1
    }

    /**
     * Maps an opening delimiter kind to its closing delimiter kind for lookbehind state tracking.
     *
     * @param kind Opening or simple token kind.
     * @return Normalized trailing [TokenKind].
     * @see [stepPrimaryOperand]
     */
    private fun resolvedPrevKind(kind: TokenKind): TokenKind =
        when (kind) {
            TokenKind.LPAREN -> TokenKind.RPAREN
            TokenKind.LBRACE -> TokenKind.RBRACE
            TokenKind.LBRACKET -> TokenKind.RBRACKET
            else -> kind
        }

    /**
     * Determines whether the current token terminates the active expression operand.
     *
     * @param kind Current [TokenKind].
     * @param consumedAny True if at least one token has been consumed in this operand.
     * @param prevKind Immediately preceding [TokenKind].
     * @param allowComma Whether commas belong to the enclosing construct.
     * @param stopAtAccessor Whether to stop at a newline-starting `get`/`set` accessor.
     * @param inTypeArgs True when scanning inside generic `<...>` call type arguments.
     * @return True when the operand should stop before [kind].
     * @see [continuesAcrossNewline]
     */
    private fun shouldStopExpression(
        kind: TokenKind,
        consumedAny: Boolean,
        prevKind: TokenKind?,
        allowComma: Boolean,
        stopAtAccessor: Boolean,
        inTypeArgs: Boolean = false
    ): Boolean {
        if (isHardExpressionTerminator(kind, allowComma || inTypeArgs, inTypeArgs))
            return true
        if (!consumedAny || inTypeArgs)
            return false
        if (stopAtAccessor && isPropertyAccessorStart(kind, prevKind))
            return true
        return tokens.hadNewlineBefore && !continuesAcrossNewline(kind, prevKind)
    }

    /**
     * Returns whether the current token starts a property `get` or `set` accessor (with modifiers).
     *
     * @param kind Current [TokenKind].
     * @param prevKind Immediately preceding [TokenKind].
     * @return True when the property initializer has ended before a trailing accessor declaration.
     * @see [shouldStopExpression]
     */
    private fun isPropertyAccessorStart(kind: TokenKind, prevKind: TokenKind?): Boolean {
        if (kind == TokenKind.AT && isValueToken(prevKind))
            return true
        if (kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return false
        if (!isUnqualifiedMemberContinuation(prevKind))
            return false
        if (tokens.hadNewlineBefore && isAccessorKeyword())
            return true
        return isAccessorModifierKeyword() || (isAccessorKeyword() && prevKind != TokenKind.OPERATOR)
    }

    /**
     * Returns whether [prevKind] does not qualify or introduce the next identifier as an expression.
     *
     * @param prevKind Immediately preceding [TokenKind].
     * @return True when a member-level accessor keyword/modifier may follow [prevKind].
     * @see [isPropertyAccessorStart]
     */
    private fun isUnqualifiedMemberContinuation(prevKind: TokenKind?): Boolean =
        prevKind != TokenKind.DOT &&
            prevKind != TokenKind.SAFE_DOT &&
            prevKind != TokenKind.DOUBLE_COLON &&
            prevKind != TokenKind.EQ

    /**
     * Returns whether the current identifier is a visibility modifier allowed before `get` / `set`.
     *
     * @return True for `private`, `protected`, `internal`, or `public`.
     * @see [isPropertyAccessorStart]
     */
    private fun isAccessorModifierKeyword(): Boolean =
        tokens.textEquals("private") ||
            tokens.textEquals("protected") ||
            tokens.textEquals("internal") ||
            tokens.textEquals("public")

    /**
     * Returns whether [kind] unconditionally ends the current logical operand.
     *
     * @param kind Current [TokenKind].
     * @param allowComma Whether commas are consumed as part of the enclosing syntax.
     * @param inTypeArgs True when scanning inside generic `<...>` call type arguments.
     * @return True when [kind] terminates the operand.
     * @see [shouldStopExpression]
     */
    private fun isHardExpressionTerminator(
        kind: TokenKind,
        allowComma: Boolean,
        inTypeArgs: Boolean = false
    ): Boolean =
        when (kind) {
            TokenKind.ANDAND,
            TokenKind.OROR,
            TokenKind.RPAREN,
            TokenKind.RBRACE,
            TokenKind.RBRACKET,
            TokenKind.SEMICOLON,
            TokenKind.KW_ELSE -> true
            TokenKind.ARROW -> !inTypeArgs
            TokenKind.COMMA -> !allowComma
            else -> false
        }

    /**
     * Returns whether the current token is a `get` or `set` property accessor keyword.
     *
     * @return True when the current identifier is `get` or `set`.
     * @see [shouldStopExpression]
     */
    private fun isAccessorKeyword(): Boolean =
        tokens.kind == TokenKind.IDENTIFIER && (tokens.textEquals("get") || tokens.textEquals("set"))

    /**
     * Returns whether [kind] and [prevKind] allow an expression to continue across a newline.
     *
     * @param kind Current [TokenKind].
     * @param prevKind Preceding [TokenKind].
     * @return True when line continuation is valid between [prevKind] and [kind].
     * @see [shouldStopExpression]
     */
    private fun continuesAcrossNewline(kind: TokenKind, prevKind: TokenKind?): Boolean {
        if (kind == TokenKind.DOT || kind == TokenKind.SAFE_DOT || kind == TokenKind.OPERATOR)
            return true
        return when (prevKind) {
            TokenKind.EQ,
            TokenKind.DOT,
            TokenKind.SAFE_DOT,
            TokenKind.OPERATOR,
            TokenKind.LT,
            TokenKind.GT,
            TokenKind.COLON,
            TokenKind.DOUBLE_COLON,
            TokenKind.KW_RETURN,
            TokenKind.KW_THROW,
            TokenKind.BANG -> true
            else -> false
        }
    }

    /**
     * Processes an identifier token for direct recursion, callable tracking, labeled loops, and `mockk()`.
     *
     * @param nesting Current enclosing nesting depth.
     * @param prevKind Immediately preceding [TokenKind].
     * @param prevWasThis True when the identifier follows `this.`.
     * @return Effective [TokenKind] produced by consuming the identifier (or labeled loop).
     * @see [isDirectSelfRecursion]
     */
    private fun scoreIdentifierOrCall(
        nesting: Int,
        prevKind: TokenKind?,
        prevWasThis: Boolean
    ): TokenKind {
        val targetName = functionName
        val matchesSelfName = targetName != null && tokens.textEquals(targetName)
        val isMockKToken = forbidDirectMockK && !suppressed && tokens.textEquals("mockk")
        val identLine = tokens.line
        val copiedLen = if (functionTracker != null)
            tokens.copyCurrentText(identScratch)
        else
            0
        val fallbackName = if (functionTracker != null && copiedLen < 0)
            tokens.text
        else
            null
        val hadNewline = tokens.hadNewlineBefore
        tokens.advance()

        if (tokens.kind == TokenKind.AT && !tokens.hadSpaceBefore)
            return scoreLabeledLoopIfPresent(nesting)

        val isQualified = prevKind == TokenKind.DOT || prevKind == TokenKind.SAFE_DOT
        val isCallableRef = prevKind == TokenKind.DOUBLE_COLON
        val isCall = isDirectCallFollower()
        checkDirectMockKViolation(isMockKToken, isQualified, isCallableRef, identLine)

        if (isDirectSelfRecursion(matchesSelfName, isCallableRef, isQualified, prevWasThis, isCall)) {
            addIncrement(identLine, "recursion", nesting = 0)
            return TokenKind.IDENTIFIER
        }

        if (functionTracker != null && isFunctionReferenceSite(prevKind, isCall, hadNewline)) {
            val name = fallbackName ?: String(identScratch, 0, copiedLen)
            functionTracker.recordCall(name)
        }

        return TokenKind.IDENTIFIER
    }

    /**
     * Checks whether a call to the enclosing function name counts as direct recursion.
     *
     * @param matchesSelfName True when the identifier matches [functionName].
     * @param isCallableRef True when preceded by `::`.
     * @param isQualified True when preceded by `.` or `?.`.
     * @param prevWasThis True when qualified specifically by `this.`.
     * @param isCall True when followed by `(` or inline `{`.
     * @return True when a Sonar recursion increment applies.
     * @see [scoreIdentifierOrCall]
     */
    private fun isDirectSelfRecursion(
        matchesSelfName: Boolean,
        isCallableRef: Boolean,
        isQualified: Boolean,
        prevWasThis: Boolean,
        isCall: Boolean
    ): Boolean =
        matchesSelfName &&
            !isCallableRef &&
            isCall &&
            (!isQualified || prevWasThis)

    /**
     * Emits a `test-direct-mockk` convention violation when `mockk(...)` or `mockk<...>()` is called.
     *
     * @param isMockKToken True when the identifier was `mockk` and the check is enabled.
     * @param isQualified True when preceded by `.` or `?.`.
     * @param isCallableRef True when preceded by `::`.
     * @param identLine One-based line number of the `mockk` identifier.
     * @see [scoreIdentifierOrCall]
     */
    private fun checkDirectMockKViolation(
        isMockKToken: Boolean,
        isQualified: Boolean,
        isCallableRef: Boolean,
        identLine: Int
    ) {
        if (!isMockKToken || isQualified || isCallableRef)
            return
        if (tokens.kind == TokenKind.LT || tokens.kind == TokenKind.LPAREN) {
            collector?.addConvention(
                "test-direct-mockk",
                identLine,
                "Use a *MockKBuilder instead of calling mockk() directly in tests."
            )
        }
    }

    /**
     * Returns whether the token after an identifier opens a direct call or trailing lambda.
     *
     * @return True for `(` or same-line `{`.
     * @see [scoreIdentifierOrCall]
     */
    private fun isDirectCallFollower(): Boolean =
        tokens.kind == TokenKind.LPAREN ||
            (tokens.kind == TokenKind.LBRACE && !tokens.hadNewlineBefore)

    /**
     * Returns whether an identifier position represents a function call, reference, or infix call.
     *
     * @param prevKind Preceding [TokenKind].
     * @param isCall True when followed by `(` or same-line `{`.
     * @param hadNewline True when a newline preceded the identifier.
     * @return True when [functionTracker] should record the identifier.
     * @see [FunctionUsageTracker]
     */
    private fun isFunctionReferenceSite(
        prevKind: TokenKind?,
        isCall: Boolean,
        hadNewline: Boolean
    ): Boolean {
        if (isCall || prevKind == TokenKind.DOUBLE_COLON || tokens.kind == TokenKind.LT)
            return true
        return !hadNewline && isValueToken(prevKind) && isInfixRhsToken(tokens.kind)
    }

    /**
     * Returns whether [kind] can serve as the left-hand receiver of an infix call.
     *
     * @param kind Preceding [TokenKind].
     * @return True for value-producing tokens.
     * @see [isFunctionReferenceSite]
     */
    private fun isValueToken(kind: TokenKind?): Boolean =
        when (kind) {
            TokenKind.IDENTIFIER,
            TokenKind.LITERAL,
            TokenKind.DOUBLE_BANG,
            TokenKind.RPAREN,
            TokenKind.RBRACKET,
            TokenKind.KW_THIS -> true
            else -> false
        }

    /**
     * Returns whether [kind] can begin the right-hand argument of a same-line infix call.
     *
     * @param kind Following [TokenKind].
     * @return True when [kind] can start an infix argument without a preceding newline.
     * @see [isFunctionReferenceSite]
     */
    private fun isInfixRhsToken(kind: TokenKind): Boolean {
        if (tokens.hadNewlineBefore)
            return false
        return when (kind) {
            TokenKind.IDENTIFIER,
            TokenKind.LITERAL,
            TokenKind.LPAREN,
            TokenKind.KW_THIS,
            TokenKind.BANG -> true
            else -> false
        }
    }

    /**
     * Scores a `for`, `while`, or `do-while` loop immediately following an `identifier@` label.
     *
     * @param nesting Current enclosing nesting depth.
     * @return Loop keyword [TokenKind] when matched, or [TokenKind.IDENTIFIER].
     * @see [scoreLoopWithHeader]
     */
    private fun scoreLabeledLoopIfPresent(nesting: Int): TokenKind {
        tokens.advance()
        return when (tokens.kind) {
            TokenKind.KW_FOR -> {
                scoreLoopWithHeader(nesting, "for")
                TokenKind.KW_FOR
            }
            TokenKind.KW_WHILE -> {
                scoreLoopWithHeader(nesting, "while")
                TokenKind.KW_WHILE
            }
            TokenKind.KW_DO -> {
                scoreDoWhile(nesting)
                TokenKind.KW_DO
            }
            else -> TokenKind.IDENTIFIER
        }
    }

    /**
     * Scores `break` or `continue` and records an increment when targeting an explicit `@label`.
     *
     * @param keyword Jump keyword (`break` or `continue`).
     * @see [Increment]
     */
    private fun scoreJump(keyword: String) {
        val jumpLine = tokens.line
        tokens.advance()
        if (tokens.kind == TokenKind.AT && !tokens.hadSpaceBefore) {
            tokens.advance()
            if (tokens.kind == TokenKind.IDENTIFIER && !tokens.hadSpaceBefore) {
                addIncrement(jumpLine, "$keyword@${tokens.text}", nesting = 0)
                tokens.advance()
            }
        }
    }

    /**
     * Consumes a `return` or labeled `return@label` expression prefix.
     *
     * @see [stepPrimaryOperand]
     */
    private fun scoreReturnOrLabel() {
        tokens.advance()
        if (tokens.kind == TokenKind.AT && !tokens.hadSpaceBefore) {
            tokens.advance()
            if (tokens.kind == TokenKind.IDENTIFIER && !tokens.hadSpaceBefore)
                tokens.advance()
        }
    }

    /**
     * Scores a balanced `(...)` expression or argument list and returns its single-entry operator.
     *
     * @param nesting Current enclosing nesting depth.
     * @param inheritedOp Logical operator inherited from an enclosing grouping context.
     * @return Logical operator for single-entry groups, or null.
     * @see [scoreLogicalChain]
     */
    private fun scoreParenGroup(nesting: Int, inheritedOp: TokenKind?): TokenKind? {
        if (tokens.kind != TokenKind.LPAREN)
            return inheritedOp
        tokens.advance()
        var lastOp = inheritedOp
        var entryCount = 0
        while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RPAREN) {
            val op = scoreLogicalChain(
                nesting = nesting,
                inheritedOp = if (entryCount == 0)
                    lastOp
                else
                    null,
                allowComma = false
            )
            if (entryCount == 0)
                lastOp = op
            entryCount++
            if (tokens.kind == TokenKind.COMMA || tokens.kind != TokenKind.RPAREN)
                tokens.advance()
        }
        if (tokens.kind == TokenKind.RPAREN)
            tokens.advance()
        return if (entryCount == 1)
            lastOp
        else
            null
    }

    /**
     * Scores a balanced `[...]` indexing or collection literal group.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [scoreExpression]
     */
    private fun scoreBracketGroup(nesting: Int) {
        if (tokens.kind != TokenKind.LBRACKET)
            return
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACKET) {
                scoreExpression(nesting, allowComma = false)
                if (tokens.kind == TokenKind.COMMA || tokens.kind != TokenKind.RBRACKET)
                    tokens.advance()
            }
            if (tokens.kind == TokenKind.RBRACKET)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Scores statements inside a `${...}` string template interpolation block.
     *
     * @param nesting Current enclosing nesting depth.
     * @see [stepControlOrScopedOperand]
     */
    private fun scoreTemplateExpression(nesting: Int) {
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                val before = tokens.tokenIndex
                scoreStatement(nesting)
                if (tokens.kind == TokenKind.SEMICOLON)
                    tokens.advance()
                if (tokens.tokenIndex == before)
                    tokens.advance()
            }
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Skips generic `<...>` type arguments inside a local property declaration.
     *
     * @see [stepLocalPropertyToken]
     */
    private fun skipTypeArgs() {
        if (tokens.kind != TokenKind.LT)
            return
        tokens.advance()
        var depth = 1
        while (tokens.kind != TokenKind.EOF && depth > 0) {
            when (tokens.kind) {
                TokenKind.LT -> depth++
                TokenKind.GT -> depth--
                TokenKind.LBRACE, TokenKind.SEMICOLON -> return
                else -> {}
            }
            tokens.advance()
        }
    }

    /**
     * Returns whether [kind] starts a new statement after a newline in a local property.
     *
     * @param kind Current [TokenKind].
     * @return True when [kind] introduces a new statement.
     * @see [stepLocalPropertyToken]
     */
    private fun isStatementStart(kind: TokenKind): Boolean =
        when (kind) {
            TokenKind.KW_IF,
            TokenKind.KW_WHEN,
            TokenKind.KW_FOR,
            TokenKind.KW_WHILE,
            TokenKind.KW_DO,
            TokenKind.KW_TRY,
            TokenKind.KW_VAL,
            TokenKind.KW_VAR,
            TokenKind.KW_FUN,
            TokenKind.KW_RETURN,
            TokenKind.KW_THROW -> true
            else -> false
        }

    /**
     * Appends a Sonar cognitive complexity increment at [line] with base `1` plus [nesting].
     *
     * @param line One-based line number of the construct.
     * @param reason Human-readable construct label.
     * @param nesting Nesting penalty (`0` when construct adds no nesting increment).
     * @see [Increment]
     */
    private fun addIncrement(line: Int, reason: String, nesting: Int) {
        val target = collected
            ?: ArrayList<Increment>(4)
                .also { collected = it }
        target.add(Increment(line = line, reason = reason, base = 1, nesting = nesting))
    }
}
