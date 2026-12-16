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
        var pendingGenericIsFilter: Boolean = false,
        var pendingGenericCallLine: Int = -1,
        var lastCallWasFilter: Boolean = false,
        var pendingTrailingFilter: Boolean = false,
        var typeArgDepth: Int = 0
    ) {
        /**
         * Clears chained-call tracking fields when starting a non-qualified or operator boundary.
         */
        fun resetChain() {
            chainHasCall = false
            pendingDotLine = -1
            pendingDotNewline = false
            pendingGenericCall = false
            pendingGenericCallBrokeLine = false
            pendingGenericCallDotLine = -1
            pendingGenericIsFilter = false
            pendingGenericCallLine = -1
            lastCallWasFilter = false
            pendingTrailingFilter = false
            typeArgDepth = 0
            lastCalleeWasZeroArg = false
        }
    }

    private var collected: ArrayList<Increment>? = null
    private var collectingConditionOps: Boolean = false
    private var conditionOpCount: Int = 0
    private var lastChainedCallViolationLine: Int = -1
    private var lastCompletedIfLine: Int = -1
    private var lastCompletedIfOperands: Int = 0
    private var lastCompletedIfReturnKey: String? = null

    val increments: List<Increment>
        get() =
            collected ?: emptyList()

    /**
     * Scores a `{ ... }` block at [nesting] depth starting under [baseIndent].
     *
     * @param nesting Current enclosing nesting level.
     * @param baseIndent Leading space indent of the block opening header.
     */
    fun scoreBlock(nesting: Int, baseIndent: Int = tokens.lineIndent) {
        if (tokens.kind != TokenKind.LBRACE)
            return
        scoreDelimitedBlock(
            nesting = nesting,
            openLine = tokens.line,
            baseIndent = baseIndent,
            lambdaTracker = null,
            isLambda = false
        )
    }

    /**
     * Shared loop scoring statements inside a `{ ... }` block or lambda while checking indentation
     * and consecutive mergeable `if (...) return` guards.
     *
     * @param nesting Current enclosing nesting level.
     * @param openLine One-based line number where `{` opened.
     * @param baseIndent Expected base indent for alignment checks.
     * @param lambdaTracker Optional active lambda tracker to notify on `}`.
     * @param isLambda True when inside a lambda block rather than a statement block.
     */
    private fun scoreDelimitedBlock(
        nesting: Int,
        openLine: Int,
        baseIndent: Int,
        lambdaTracker: LambdaMethodReferenceTracker?,
        isLambda: Boolean
    ) {
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        var reportedInnerIndent = false
        var prevGuardKey: String? = null
        var prevGuardOps = 0
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                if (tokens.kind == TokenKind.SEMICOLON) {
                    tokens.advance()
                    continue
                }
                if (isIndentationActive())
                    reportedInnerIndent = collector?.checkBlockChildIndent(
                        tokens = tokens,
                        openLine = openLine,
                        baseIndent = baseIndent,
                        alreadyReported = reportedInnerIndent
                    ) ?: reportedInnerIndent
                val isPlainIf = tokens.kind == TokenKind.KW_IF
                lastCompletedIfReturnKey = null
                stepBlockStatement(nesting)
                val updatedOps = updateConsecutiveGuardState(isPlainIf, prevGuardKey, prevGuardOps)
                if (updatedOps < 0) {
                    prevGuardKey = null
                    prevGuardOps = 0
                } else if (updatedOps == 0) {
                    prevGuardKey = lastCompletedIfReturnKey
                    prevGuardOps = lastCompletedIfOperands
                } else {
                    prevGuardOps = updatedOps
                }
            }
            if (isLambda)
                lambdaTracker?.exitLambda(tokens, collector)
            if (isIndentationActive())
                collector?.checkClosingBraceIndent(tokens, openLine, baseIndent)
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Evaluates consecutive mergeable `if (...) return` guards after stepping a block statement.
     *
     * @param isPlainIf True when the just-parsed statement began with `if`.
     * @param prevGuardKey Canonical return key of the preceding guard `if`, or null.
     * @param prevGuardOps Cumulative condition operand count of preceding merged guard(s).
     * @return `-1` to reset tracking, `0` to start tracking [lastCompletedIfReturnKey], or positive updated ops.
     */
    private fun updateConsecutiveGuardState(
        isPlainIf: Boolean,
        prevGuardKey: String?,
        prevGuardOps: Int
    ): Int {
        val currentKey = lastCompletedIfReturnKey
        if (!isPlainIf || currentKey == null)
            return -1
        val currentOps = lastCompletedIfOperands
        if (currentKey == prevGuardKey && isMergeableGuardAllowed(prevGuardOps, currentOps)) {
            collector?.addStyle(
                "mergeable-if-return",
                lastCompletedIfLine,
                "Consecutive 'if' statements with identical return can be merged " +
                    "into a single condition."
            )
            return prevGuardOps + currentOps
        }
        return 0
    }

    /**
     * Returns whether merging two consecutive guard conditions stays within [StyleOptions.maxConditionOperands].
     *
     * @param prevOps Operand count accumulated in preceding guard(s).
     * @param currentOps Operand count in the current guard condition.
     * @return True when `mergeable-if-return` should be emitted.
     */
    private fun isMergeableGuardAllowed(prevOps: Int, currentOps: Int): Boolean {
        if (!styleOptions.enabled || !styleOptions.mergeableIfReturn || suppressed)
            return false
        val maxOps = styleOptions.maxConditionOperands
        return maxOps <= 0 || prevOps + currentOps <= maxOps
    }

    /**
     * Skips a single property initializer expression without recording complexity increments.
     *
     * @param stopAtAccessor When true, stops before a newline-starting `get` / `set` accessor.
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
     */
    private fun scoreLocalClass(nesting: Int) {
        val headerIndent = tokens.lineIndent
        val savedName = functionName
        functionName = null
        try {
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.LBRACE) {
                if (tokens.kind == TokenKind.RBRACE || tokens.kind == TokenKind.SEMICOLON)
                    return
                tokens.advance()
            }
            if (tokens.kind == TokenKind.LBRACE)
                scoreBlock(nesting + 1, minOf(headerIndent, tokens.lineIndent))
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
     */
    private fun scoreIf(
        nesting: Int,
        isElseIf: Boolean,
        chainState: IfChainState? = null
    ): IfChainState? {
        val ifLine = tokens.line
        val ifHeaderIndent = tokens.lineIndent
        if (isElseIf)
            addIncrement(ifLine, "else if", nesting = 0)
        else
            addIncrement(ifLine, "if", nesting = nesting)

        tokens.advance()
        val condOperands = if (tokens.kind == TokenKind.LPAREN)
            scoreConditionParenGroup(nesting, tokens.line)
        else
            0

        val condEndLine = tokens.previousLine
        val thenStartLine = tokens.line
        val thenIsBlock = tokens.kind == TokenKind.LBRACE
        val thenBaseIndent = minOf(ifHeaderIndent, tokens.lineIndent)
        val reportedOnIfLine = checkThenBranchStart(ifLine, condEndLine, thenStartLine, thenIsBlock)

        var activeChain = chainState
        if (thenIsBlock && isIfElseBracesActive())
            activeChain = activeChain ?: IfChainState()
        val branchReturnKey = scoreIfBranch(nesting + 1, "if", activeChain, thenBaseIndent)
        checkSingleLineBlock(thenIsBlock, thenStartLine, tokens.previousLine, "if")

        val hasElse = tokens.kind == TokenKind.KW_ELSE
        if (hasElse)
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
        recordCompletedGuardIfEligible(isElseIf, hasElse, condOperands, branchReturnKey, ifLine)
        return activeChain
    }

    /**
     * Records completed simple `if (...) return` guard metadata for consecutive-guard checks.
     *
     * @param isElseIf True when this `if` directly follows `else`.
     * @param hasElse True when an `else` clause followed the `if` branch.
     * @param condOperands Operand count of the `if` condition.
     * @param branchReturnKey Canonical return key of the `if` branch, or null.
     * @param ifLine One-based line number of the `if` keyword.
     */
    private fun recordCompletedGuardIfEligible(
        isElseIf: Boolean,
        hasElse: Boolean,
        condOperands: Int,
        branchReturnKey: String?,
        ifLine: Int
    ) {
        val eligible = !isElseIf && !hasElse && condOperands > 0
        if (eligible && branchReturnKey != null) {
            lastCompletedIfLine = ifLine
            lastCompletedIfOperands = condOperands
            lastCompletedIfReturnKey = branchReturnKey
        } else {
            lastCompletedIfReturnKey = null
        }
    }

    /**
     * Checks that a braceless `if` body starts on a separate line from the condition.
     *
     * @param ifLine Line number of the `if` keyword.
     * @param condEndLine Closing line number of the condition header.
     * @param thenStartLine Starting line number of the `if` branch.
     * @param thenIsBlock True when the `if` branch opens with `{`.
     * @return True if a violation was emitted on [ifLine].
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
        val elseHeaderIndent = tokens.lineIndent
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
        val elseBaseIndent = minOf(elseHeaderIndent, tokens.lineIndent)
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
        scoreIfBranch(nesting + 1, "else", activeChain, elseBaseIndent)
        checkSingleLineBlock(elseIsBlock, elseStartLine, tokens.previousLine, "else")
        return activeChain
    }

    /**
     * Scores an `if`/`else` branch while enforcing braces, indentation, and simple-return extraction.
     *
     * @param nesting Nesting depth inside the branch.
     * @param keyword Branch keyword (`if` or `else`).
     * @param chainState Optional chain state for `if-else-braces`, or null when disabled.
     * @param baseIndent Expected opening indentation if this branch opens `{ ... }`.
     * @return Canonical return key (`__unit__`, `null`, `true`, `false`) for single-return branches.
     */
    private fun scoreIfBranch(
        nesting: Int,
        keyword: String,
        chainState: IfChainState?,
        baseIndent: Int
    ): String? {
        if (tokens.kind != TokenKind.LBRACE)
            return scoreBranch(nesting, baseIndent)
        if (chainState == null)
            return inspectSimpleReturnBlock(nesting, baseIndent)
        return inspectBraceBranch(nesting, keyword, chainState, baseIndent)
    }

    /**
     * Scores a `{ ... }` block without brace-removal tracking and extracts a single simple `return` key.
     *
     * @param nesting Nesting depth inside the block.
     * @param baseIndent Opening header indentation for alignment checks.
     * @return Canonical return key if the block has a single simple `return`, or null.
     */
    private fun inspectSimpleReturnBlock(nesting: Int, baseIndent: Int): String? {
        val openLine = tokens.line
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        var statementCount = 0
        var returnKey: String? = null
        var reportedInnerIndent = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                if (tokens.kind == TokenKind.SEMICOLON) {
                    tokens.advance()
                    continue
                }
                if (isIndentationActive())
                    reportedInnerIndent = collector?.checkBlockChildIndent(
                        tokens = tokens,
                        openLine = openLine,
                        baseIndent = baseIndent,
                        alreadyReported = reportedInnerIndent
                    ) ?: reportedInnerIndent
                statementCount++
                returnKey = stepBlockReturnStatement(nesting, statementCount)
            }
            if (isIndentationActive())
                collector?.checkClosingBraceIndent(tokens, openLine, baseIndent)
            if (tokens.kind == TokenKind.RBRACE)
                tokens.advance()
        } finally {
            collectingConditionOps = prevCollecting
        }
        return if (statementCount == 1)
            returnKey
        else
            null
    }

    /**
     * Scores a `{ ... }` `if`/`else` branch and updates [chainState] with candidate or justification.
     *
     * @param nesting Nesting depth inside the block.
     * @param keyword Branch keyword (`if` or `else`).
     * @param chainState Shared brace-justification state for the `if`/`else` chain.
     * @param baseIndent Opening header indentation for alignment checks.
     * @return Canonical return key if the block holds a single simple `return`, or null.
     */
    private fun inspectBraceBranch(
        nesting: Int,
        keyword: String,
        chainState: IfChainState,
        baseIndent: Int
    ): String? {
        val openLine = tokens.line
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        var statementCount = 0
        var firstStmtStartLine = -1
        var firstStmtEndLine = -1
        var firstStmtRequiresBraces = false
        var returnKey: String? = null
        var reportedInnerIndent = false
        try {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                if (tokens.kind == TokenKind.SEMICOLON) {
                    tokens.advance()
                    continue
                }
                if (isIndentationActive())
                    reportedInnerIndent = collector?.checkBlockChildIndent(
                        tokens = tokens,
                        openLine = openLine,
                        baseIndent = baseIndent,
                        alreadyReported = reportedInnerIndent
                    ) ?: reportedInnerIndent
                if (statementCount == 0) {
                    firstStmtStartLine = tokens.line
                    firstStmtRequiresBraces = isBraceRequiredStatementStart(tokens.kind)
                }
                statementCount++
                returnKey = stepBlockReturnStatement(nesting, statementCount)
                if (statementCount == 1)
                    firstStmtEndLine = tokens.previousLine
            }
            if (isIndentationActive())
                collector?.checkClosingBraceIndent(tokens, openLine, baseIndent)
            val closeLine = if (tokens.kind == TokenKind.RBRACE) {
                val line = tokens.line
                tokens.advance()
                line
            } else {
                chainState.justifiesBraces = true
                return null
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
        return if (statementCount == 1)
            returnKey
        else
            null
    }

    /**
     * Steps one statement inside a branch block and extracts its return key when [statementCount] is 1.
     *
     * @param nesting Nesting depth inside the block.
     * @param statementCount One-based count of statements processed so far in the block.
     * @return Canonical return key for statement 1 if it is a simple `return`, or null.
     */
    private fun stepBlockReturnStatement(nesting: Int, statementCount: Int): String? {
        if (statementCount == 1 && tokens.kind == TokenKind.KW_RETURN)
            return scoreReturnAndExtractKey(nesting)
        stepBraceBranchStatement(nesting)
        return null
    }

    /**
     * Consumes one statement inside an inspected `{ ... }` branch while guaranteeing token progress.
     *
     * @param nesting Nesting depth inside the block.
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
     */
    private fun isIfElseLayoutActive(): Boolean =
        styleOptions.enabled && styleOptions.ifElseLayout && !suppressed

    /**
     * Scores a single control-flow branch (block or single statement) at [nesting].
     *
     * @param nesting Nesting level inside the branch.
     * @param baseIndent Opening header indentation if the branch opens `{ ... }`.
     * @return Canonical return key when the branch is a single simple `return`, or null.
     */
    private fun scoreBranch(nesting: Int, baseIndent: Int = tokens.lineIndent): String? {
        if (tokens.kind == TokenKind.LBRACE)
            return inspectSimpleReturnBlock(nesting, baseIndent)
        if (tokens.kind == TokenKind.SEMICOLON) {
            tokens.advance()
            return null
        }
        if (tokens.kind == TokenKind.KW_RETURN)
            return scoreReturnAndExtractKey(nesting)
        scoreStatement(nesting)
        return null
    }

    /**
     * Scores a `return` statement and returns its canonical simple return key if eligible for merging.
     *
     * @param nesting Current enclosing nesting depth.
     * @return `__unit__`, `null`, `true`, `false`, or null when complex or labeled.
     */
    private fun scoreReturnAndExtractKey(nesting: Int): String? {
        tokens.advance()
        if (tokens.kind == TokenKind.AT && !tokens.hadSpaceBefore) {
            skipReturnLabelSuffix()
            if (!tokens.hadNewlineBefore && !isSimpleReturnEnd(tokens.kind))
                scoreExpression(nesting, allowComma = false)
            return null
        }
        if (tokens.hadNewlineBefore || isSimpleReturnEnd(tokens.kind))
            return "__unit__"
        val literalKey = matchSimpleReturnLiteral()
        if (literalKey != null) {
            tokens.advance()
            if (tokens.hadNewlineBefore || isSimpleReturnEnd(tokens.kind))
                return literalKey
        }
        scoreExpression(nesting, allowComma = false)
        return null
    }

    /**
     * Skips a `@label` suffix directly attached to a `return` keyword.
     */
    private fun skipReturnLabelSuffix() {
        tokens.advance()
        if (tokens.kind == TokenKind.IDENTIFIER && !tokens.hadSpaceBefore)
            tokens.advance()
    }

    /**
     * Matches plain `null`, `true`, or `false` identifier literals at the current token.
     *
     * @return Matching literal key, or null otherwise.
     */
    private fun matchSimpleReturnLiteral(): String? {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return null
        return when {
            tokens.textEquals("null") -> "null"
            tokens.textEquals("true") -> "true"
            tokens.textEquals("false") -> "false"
            else -> null
        }
    }

    /**
     * Returns whether [kind] terminates a bare or single-literal `return` without continuing it.
     *
     * @param kind Current [TokenKind].
     * @return True when [kind] closes the `return` statement.
     */
    private fun isSimpleReturnEnd(kind: TokenKind): Boolean =
        kind == TokenKind.EOF ||
            kind == TokenKind.RBRACE ||
            kind == TokenKind.SEMICOLON ||
            kind == TokenKind.KW_ELSE

    /**
     * Scores a `when` expression/statement and all its entries at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     */
    private fun scoreWhen(nesting: Int) {
        val headerIndent = tokens.lineIndent
        addIncrement(tokens.line, "when", nesting = nesting)
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            if (tokens.kind == TokenKind.LPAREN)
                scoreParenGroup(nesting, inheritedOp = null)
            if (tokens.kind != TokenKind.LBRACE)
                return

            val openLine = tokens.line
            val baseIndent = minOf(headerIndent, tokens.lineIndent)
            var reportedInnerIndent = false
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
                if (isIndentationActive())
                    reportedInnerIndent = collector?.checkBlockChildIndent(
                        tokens = tokens,
                        openLine = openLine,
                        baseIndent = baseIndent,
                        alreadyReported = reportedInnerIndent
                    ) ?: reportedInnerIndent
                stepWhenBody(nesting + 1)
            }
            if (isIndentationActive())
                collector?.checkClosingBraceIndent(tokens, openLine, baseIndent)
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
     */
    private fun scoreLoopWithHeader(nesting: Int, reason: String) {
        val headerIndent = tokens.lineIndent
        addIncrement(tokens.line, reason, nesting = nesting)
        tokens.advance()

        if (tokens.kind == TokenKind.LPAREN) {
            if (reason == "while")
                scoreConditionParenGroup(nesting, tokens.line)
            else
                scoreParenGroup(nesting, inheritedOp = null)
        }

        scoreBranch(nesting + 1, minOf(headerIndent, tokens.lineIndent))
    }

    /**
     * Scores a `do-while` loop body and trailing `while` condition at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     */
    private fun scoreDoWhile(nesting: Int) {
        val headerIndent = tokens.lineIndent
        addIncrement(tokens.line, "do-while", nesting = nesting)
        tokens.advance()

        scoreBranch(nesting + 1, headerIndent)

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
     * @return Total number of boolean operands in this condition.
     */
    private fun scoreConditionParenGroup(nesting: Int, condLine: Int): Int {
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
            return totalOperands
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
     */
    private fun isConditionStyleActive(maxOps: Int): Boolean =
        styleOptions.enabled && maxOps > 0 && !suppressed

    /**
     * Scores `try`, `catch`, and `finally` blocks at [nesting].
     *
     * @param nesting Current enclosing nesting depth.
     */
    private fun scoreTry(nesting: Int) {
        val tryIndent = tokens.lineIndent
        val prevCollecting = collectingConditionOps
        collectingConditionOps = false
        try {
            tokens.advance()
            if (tokens.kind == TokenKind.LBRACE)
                scoreBlock(nesting, tryIndent)

            while (tokens.kind == TokenKind.KW_CATCH) {
                val catchIndent = tokens.lineIndent
                addIncrement(tokens.line, "catch", nesting = nesting)
                tokens.advance()
                if (tokens.kind == TokenKind.LPAREN)
                    scoreParenGroup(nesting, inheritedOp = null)
                if (tokens.kind == TokenKind.LBRACE)
                    scoreBlock(nesting + 1, minOf(catchIndent, tokens.lineIndent))
            }

            if (tokens.kind == TokenKind.KW_FINALLY) {
                val finallyIndent = tokens.lineIndent
                tokens.advance()
                if (tokens.kind == TokenKind.LBRACE)
                    scoreBlock(nesting, finallyIndent)
            }
        } finally {
            collectingConditionOps = prevCollecting
        }
    }

    /**
     * Scores a nested local or anonymous function at `nesting + 1`.
     *
     * @param nesting Current enclosing nesting depth.
     */
    private fun scoreNestedFunction(nesting: Int) {
        val headerIndent = tokens.lineIndent
        val savedName = functionName
        val prevCollecting = collectingConditionOps
        functionName = null
        collectingConditionOps = false
        try {
            tokens.advance()
            skipNestedFunctionHeader(nesting + 1)
            if (tokens.kind == TokenKind.LBRACE) {
                scoreBlock(nesting + 1, minOf(headerIndent, tokens.lineIndent))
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
     */
    private fun scoreObjectLiteral(nesting: Int) {
        val headerIndent = tokens.lineIndent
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
                scoreBlock(nesting + 1, minOf(headerIndent, tokens.lineIndent))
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
     */
    private fun stepOperandToken(nesting: Int, state: OperandState): Boolean {
        if (tokens.hadNewlineBefore && isIndentationActive())
            collector?.checkLineIndentation(tokens)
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
                if (state.pendingGenericIsFilter && state.lastCallWasFilter)
                    reportConsecutiveFilter(state.pendingGenericCallLine)
                state.chainHasCall = true
                state.lastCallWasFilter = state.pendingGenericIsFilter
                state.pendingTrailingFilter =
                    state.pendingGenericIsFilter &&
                        tokens.kind == TokenKind.LBRACE &&
                        !tokens.hadNewlineBefore
            } else {
                state.lastCallWasFilter = false
                state.pendingTrailingFilter = false
            }
            state.pendingGenericCall = false
        }
    }

    /**
     * Scores a `{ ... }` lambda expression while checking `method-reference`, `filter-not-null`,
     * and indentation rules.
     *
     * @param nesting Nesting depth inside the lambda block.
     * @param state Enclosing operand chain state.
     */
    private fun scoreLambda(nesting: Int, state: OperandState) {
        val isTrailing = isTrailingLambdaFollower(state.prevKind)
        if (!isTrailing)
            state.resetChain()
        val isFilterLambda = isTrailing && state.pendingTrailingFilter
        state.pendingTrailingFilter = false
        val allowImplicitIt = !state.lastCalleeWasZeroArg
        state.lastCalleeWasZeroArg = false
        val tracker = methodRefTracker
        val checkRef = isMethodReferenceActive()
        val checkFilterNull = isFilterLambda && isFilterNotNullActive()
        val baseIndent = tokens.lineIndent
        if ((!checkRef && !checkFilterNull) || tracker == null) {
            scoreBlock(nesting, baseIndent)
            return
        }
        val savedDepth = tracker.enterLambda(
            tokens = tokens,
            lambdaLine = tokens.line,
            allowImplicitIt = allowImplicitIt,
            checkMethodReference = checkRef,
            checkFilterNotNull = checkFilterNull
        )
        try {
            scoreDelimitedBlock(
                nesting = nesting,
                openLine = tokens.line,
                baseIndent = baseIndent,
                lambdaTracker = tracker,
                isLambda = true
            )
        } finally {
            tracker.restoreDepth(tokens, savedDepth)
        }
    }

    /**
     * Returns whether [prevKind] attaches a trailing lambda directly to a call chain.
     *
     * @param prevKind Immediately preceding [TokenKind], or null.
     * @return True for `name { ... }`, `name(...) { ... }`, or `name<...> { ... }`.
     */
    private fun isTrailingLambdaFollower(prevKind: TokenKind?): Boolean =
        prevKind == TokenKind.IDENTIFIER ||
            prevKind == TokenKind.RPAREN ||
            prevKind == TokenKind.GT

    /**
     * Returns whether lambda-to-method-reference checks are enabled in this scope.
     *
     * @return True when style checks, `methodReference`, and [methodRefTracker] are active.
     */
    private fun isMethodReferenceActive(): Boolean =
        styleOptions.enabled &&
            styleOptions.methodReference &&
            !suppressed &&
            methodRefTracker != null

    /**
     * Returns whether redundant non-null `.filter` checks are active in this scope.
     *
     * @return True when style checks, `filterNotNull`, and [methodRefTracker] are active.
     */
    private fun isFilterNotNullActive(): Boolean =
        styleOptions.enabled &&
            styleOptions.filterNotNull &&
            !suppressed &&
            methodRefTracker != null

    /**
     * Returns whether consecutive-`.filter` checks are active in this scope.
     *
     * @return True when style checks and `consecutiveFilter` are enabled and not suppressed.
     */
    private fun isConsecutiveFilterActive(): Boolean =
        styleOptions.enabled && styleOptions.consecutiveFilter && !suppressed

    /**
     * Returns whether source indentation checks are active in this scope.
     *
     * @return True when style checks and `indentation` are enabled and not suppressed.
     */
    private fun isIndentationActive(): Boolean =
        styleOptions.enabled && styleOptions.indentation && !suppressed

    /**
     * Returns whether chained-call-newline checks are enabled in this scope.
     *
     * @return True when style checks and `chainedCallNewLine` are enabled and not suppressed.
     */
    private fun isChainedCallNewlineActive(): Boolean =
        styleOptions.enabled && styleOptions.chainedCallNewLine && !suppressed

    /**
     * Emits a `consecutive-filter` violation when a `.filter` call directly follows another `.filter`.
     *
     * @param filterLine One-based line number of the redundant `.filter` identifier.
     */
    private fun reportConsecutiveFilter(filterLine: Int) {
        if (!isConsecutiveFilterActive() || filterLine <= 0)
            return
        collector?.addStyle(
            "consecutive-filter",
            filterLine,
            "Merge consecutive '.filter' calls into a single '.filter' predicate."
        )
    }

    /**
     * Reports a `chained-call-newline` violation once per line when [dotLine] is eligible.
     *
     * @param dotLine One-based line number of the selector triggering the violation.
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
     */
    private fun stepParenOperand(nesting: Int, state: OperandState) {
        val grouping = isGroupingParen(state.prevKind)
        if (grouping)
            state.resetChain()
        else
            state.pendingTrailingFilter = false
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
     */
    private fun stepIdentifierOperand(nesting: Int, state: OperandState): Boolean {
        val identHadNewline = tokens.hadNewlineBefore
        val identLine = tokens.line
        val prevKind = state.prevKind
        val isQualified = prevKind == TokenKind.DOT || prevKind == TokenKind.SAFE_DOT
        val isFilterCall = isQualified && !tokens.isBacktickIdentifier && tokens.textEquals("filter")
        val isZeroArg = isMethodReferenceActive() &&
            methodRefTracker?.isZeroArgCallee(tokens) == true
        val handled = scoreIdentifierOrCall(nesting, prevKind, state.prevWasThis)
        updateChainAfterIdentifier(
            state = state,
            handled = handled,
            prevKind = prevKind,
            identHadNewline = identHadNewline,
            identLine = identLine,
            isFilterCall = isFilterCall,
            isZeroArg = isZeroArg
        )
        state.prevKind = handled
        state.prevWasThis = false
        state.consumedAny = true
        return handled == TokenKind.KW_FOR || handled == TokenKind.KW_WHILE || handled == TokenKind.KW_DO
    }

    /**
     * Updates call-chain, filter-chain, and zero-arg-callee state after consuming an identifier operand.
     *
     * @param state Mutable operand scanning state.
     * @param handled Normalized token kind returned by [scoreIdentifierOrCall].
     * @param prevKind Token kind before the identifier.
     * @param identHadNewline True when a newline preceded the identifier itself.
     * @param identLine One-based line number of the identifier.
     * @param isFilterCall True when the qualified identifier is `filter`.
     * @param isZeroArg True when the identifier matched a zero-parameter lambda callee.
     */
    private fun updateChainAfterIdentifier(
        state: OperandState,
        handled: TokenKind,
        prevKind: TokenKind?,
        identHadNewline: Boolean,
        identLine: Int,
        isFilterCall: Boolean,
        isZeroArg: Boolean
    ) {
        if (handled != TokenKind.IDENTIFIER || state.typeArgDepth > 0)
            return
        val isDirectCall = isDirectCallFollower()
        val isGenericCandidate = tokens.kind == TokenKind.LT && !tokens.hadSpaceBefore
        state.lastCalleeWasZeroArg = isZeroArg && (isDirectCall || isGenericCandidate)
        if (prevKind == TokenKind.DOT || prevKind == TokenKind.SAFE_DOT)
            updateQualifiedChainIdentifier(
                state = state,
                identHadNewline = identHadNewline,
                identLine = identLine,
                isFilterCall = isFilterCall,
                isDirectCall = isDirectCall,
                isGenericCandidate = isGenericCandidate
            )
        else
            startNewChainFromIdentifier(state, isDirectCall, isGenericCandidate)
    }

    /**
     * Updates chain state and emits `chained-call-newline` or `consecutive-filter` on a qualified call.
     *
     * @param state Mutable operand scanning state.
     * @param identHadNewline True when a newline preceded the member identifier.
     * @param identLine One-based line number of the member identifier.
     * @param isFilterCall True when the member identifier is `filter`.
     * @param isDirectCall True when followed by `(` or same-line `{`.
     * @param isGenericCandidate True when followed immediately by `<`.
     */
    private fun updateQualifiedChainIdentifier(
        state: OperandState,
        identHadNewline: Boolean,
        identLine: Int,
        isFilterCall: Boolean,
        isDirectCall: Boolean,
        isGenericCandidate: Boolean
    ) {
        val brokeBeforeCall = state.pendingDotNewline || identHadNewline
        if (isDirectCall) {
            if (state.chainHasCall && !brokeBeforeCall)
                reportChainedCall(state.pendingDotLine)
            if (isFilterCall && state.lastCallWasFilter)
                reportConsecutiveFilter(identLine)
            state.chainHasCall = true
            state.lastCallWasFilter = isFilterCall
            state.pendingTrailingFilter =
                isFilterCall && tokens.kind == TokenKind.LBRACE && !tokens.hadNewlineBefore
            state.pendingGenericCall = false
        } else if (isGenericCandidate) {
            state.pendingGenericCall = true
            state.pendingGenericCallBrokeLine = brokeBeforeCall
            state.pendingGenericCallDotLine = state.pendingDotLine
            state.pendingGenericIsFilter = isFilterCall
            state.pendingGenericCallLine = identLine
        } else {
            state.pendingGenericCall = false
            state.lastCallWasFilter = false
            state.pendingTrailingFilter = false
        }
    }

    /**
     * Initializes call-chain tracking on a leading unqualified identifier or constructor call.
     *
     * @param state Mutable operand scanning state.
     * @param isDirectCall True when followed by `(` or same-line `{`.
     * @param isGenericCandidate True when followed immediately by `<`.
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
        state.pendingGenericIsFilter = false
        state.pendingGenericCallLine = -1
        state.lastCallWasFilter = false
        state.pendingTrailingFilter = false
    }

    /**
     * Maps an opening delimiter kind to its closing delimiter kind for lookbehind state tracking.
     *
     * @param kind Opening or simple token kind.
     * @return Normalized trailing [TokenKind].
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
     */
    private fun isPropertyAccessorStart(kind: TokenKind, prevKind: TokenKind?): Boolean {
        if (kind == TokenKind.AT && isValueToken(prevKind))
            return true
        val isIdent = kind == TokenKind.IDENTIFIER && !tokens.isBacktickIdentifier
        if (!isIdent || !isUnqualifiedMemberContinuation(prevKind))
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
     */
    private fun isAccessorKeyword(): Boolean =
        tokens.kind == TokenKind.IDENTIFIER && (tokens.textEquals("get") || tokens.textEquals("set"))

    /**
     * Returns whether [kind] and [prevKind] allow an expression to continue across a newline.
     *
     * @param kind Current [TokenKind].
     * @param prevKind Preceding [TokenKind].
     * @return True when line continuation is valid between [prevKind] and [kind].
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
     */
    private fun addIncrement(line: Int, reason: String, nesting: Int) {
        val target = collected
            ?: ArrayList<Increment>(4)
                .also { collected = it }
        target.add(Increment(line = line, reason = reason, base = 1, nesting = nesting))
    }
}
