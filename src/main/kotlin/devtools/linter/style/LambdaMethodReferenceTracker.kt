package devtools.linter.style

import devtools.linter.complexity.KotlinTokenStream
import devtools.linter.complexity.LintViolationCollector
import devtools.linter.complexity.TokenKind

internal class LambdaMethodReferenceTracker {
    private class Frame(
        var state: Int = STATE_START,
        var line: Int = -1,
        var allowImplicitIt: Boolean = true,
        var checkMethodRef: Boolean = true,
        var checkFilterNotNull: Boolean = false,
        var firstIdent: String = "",
        var paramName: String = "",
        var memberName: String = "",
        var nullState: Int = NULL_START,
        var nullParam: String = "it",
        var nullLhs: String = ""
    ) {
        /**
         * Resets this pooled frame before tracking a newly entered lambda literal.
         *
         * @param lambdaLine One-based opening line number of `{`.
         * @param allowImplicit Whether implicit `it` shorthands may be flagged in this lambda.
         * @param checkMethodReference Whether `method-reference` rules are enabled for this lambda.
         * @param checkNonNullFilter Whether this lambda is a `.filter { ... }` non-null candidate.
         */
        fun reset(
            lambdaLine: Int,
            allowImplicit: Boolean,
            checkMethodReference: Boolean,
            checkNonNullFilter: Boolean
        ) {
            state = if (checkMethodReference)
                STATE_START
            else
                STATE_REJECTED
            line = lambdaLine
            allowImplicitIt = allowImplicit
            checkMethodRef = checkMethodReference
            checkFilterNotNull = checkNonNullFilter
            firstIdent = ""
            paramName = ""
            memberName = ""
            nullState = if (checkNonNullFilter)
                NULL_START
            else
                NULL_REJECTED
            nullParam = "it"
            nullLhs = ""
        }
    }

    companion object {
        private const val INITIAL_CAPACITY: Int = 8
        private const val STATE_START: Int = 0
        private const val STATE_AFTER_FIRST_IDENT: Int = 1
        private const val STATE_AFTER_ARROW: Int = 2
        private const val STATE_AFTER_EXPLICIT_PARAM: Int = 3
        private const val STATE_AFTER_EXPLICIT_CALLEE: Int = 4
        private const val STATE_AFTER_PARAM_DOT: Int = 5
        private const val STATE_AFTER_MEMBER_PROP: Int = 6
        private const val STATE_AFTER_MEMBER_LPAREN: Int = 7
        private const val STATE_AFTER_MEMBER_CALL: Int = 8
        private const val STATE_AFTER_CALL_LPAREN: Int = 9
        private const val STATE_AFTER_CALL_ARG: Int = 10
        private const val STATE_AFTER_FUNC_CALL: Int = 11
        private const val STATE_MATCHED_PROP: Int = 12
        private const val STATE_MATCHED_MEMBER_CALL: Int = 13
        private const val STATE_MATCHED_FUNC_CALL: Int = 14
        private const val STATE_REJECTED: Int = 15
        private const val NULL_START: Int = 0
        private const val NULL_AFTER_FIRST: Int = 1
        private const val NULL_AFTER_ARROW: Int = 2
        private const val NULL_EXPECT_OP: Int = 3
        private const val NULL_EXPECT_RHS: Int = 4
        private const val NULL_BEFORE_RBRACE: Int = 5
        private const val NULL_MATCHED: Int = 6
        private const val NULL_REJECTED: Int = 7

        private val ZERO_ARG_LAMBDA_CALLEES: Array<String> = arrayOf(
            "run",
            "apply",
            "with",
            "runCatching",
            "withContext",
            "launch",
            "async",
            "runBlocking",
            "runTest",
            "transaction",
            "newSuspendedTransaction",
            "suspendedTransactionAsync",
            "synchronized",
            "lazy",
            "buildString",
            "buildList",
            "buildSet",
            "buildMap",
            "assertThrows",
            "assertDoesNotThrow",
            "assertFailsWith",
            "every",
            "coEvery",
            "verify",
            "coVerify",
            "require",
            "check",
            "error",
            "coroutineScope",
            "supervisorScope",
            "withTimeout",
            "withTimeoutOrNull",
            "withInitial",
            "getOrPut",
            "ifEmpty",
            "ifBlank"
        )
    }

    private var frames: Array<Frame> = Array(INITIAL_CAPACITY) { Frame() }
    private var depth: Int = 0

    /**
     * Returns whether the current identifier token names a zero-parameter or receiver lambda callee.
     *
     * @param tokens Token stream positioned on an identifier token.
     * @return True when an immediate lambda uses receiver/outer `it` instead of an inner transform arg.
     */
    fun isZeroArgCallee(tokens: KotlinTokenStream): Boolean {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return false
        val len = tokens.currentTextLength
        for (callee in ZERO_ARG_LAMBDA_CALLEES) {
            if (callee.length == len && tokens.textEquals(callee))
                return true
        }
        return false
    }

    /**
     * Pushes a fresh tracking frame for a `{ ... }` lambda starting at [lambdaLine].
     *
     * @param tokens Active token stream where [LambdaMethodReferenceTracker] will observe tokens.
     * @param lambdaLine One-based opening line number of `{`.
     * @param allowImplicitIt True when `{ it.x }` belongs to this lambda rather than an outer scope.
     * @param checkMethodReference True when `method-reference` checks are active.
     * @param checkFilterNotNull True when checking a trailing `.filter { ... }` non-null lambda.
     * @return Frame depth prior to pushing, to be passed to [restoreDepth] on unwind.
     */
    fun enterLambda(
        tokens: KotlinTokenStream,
        lambdaLine: Int,
        allowImplicitIt: Boolean,
        checkMethodReference: Boolean = true,
        checkFilterNotNull: Boolean = false
    ): Int {
        val previousDepth = depth
        if (previousDepth > 0) {
            frames[previousDepth - 1].state = STATE_REJECTED
            frames[previousDepth - 1].nullState = NULL_REJECTED
        }
        ensureCapacity(previousDepth + 1)
        frames[previousDepth].reset(lambdaLine, allowImplicitIt, checkMethodReference, checkFilterNotNull)
        depth = previousDepth + 1
        if (depth == 1)
            tokens.lambdaObserver = this
        return previousDepth
    }

    /**
     * Advances the active lambda's state machine on each token emitted inside its `{ ... }` body.
     *
     * @param tokens Token stream positioned on the newly read token.
     */
    fun onToken(tokens: KotlinTokenStream) {
        if (depth <= 0)
            return
        val frame = frames[depth - 1]
        when (frame.state) {
            STATE_REJECTED -> Unit
            STATE_START -> stepStart(frame, tokens)
            STATE_AFTER_FIRST_IDENT -> stepAfterFirstIdent(frame, tokens)
            STATE_AFTER_ARROW -> stepAfterArrow(frame, tokens)
            else -> stepMemberOrCallState(frame, tokens)
        }
        stepFilterNotNullState(frame, tokens)
    }

    /**
     * Advances the redundant non-null `.filter` lambda state machine for [frame].
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the new token.
     */
    private fun stepFilterNotNullState(frame: Frame, tokens: KotlinTokenStream) {
        frame.nullState = when (frame.nullState) {
            NULL_REJECTED -> return
            NULL_START -> startNullFilter(frame, tokens)
            NULL_AFTER_FIRST -> stepNullAfterFirst(frame, tokens)
            NULL_AFTER_ARROW -> captureNullLhs(frame, tokens)
            NULL_EXPECT_OP -> expectNotEqualOp(tokens, NULL_EXPECT_RHS)
            NULL_EXPECT_RHS -> matchNullRhs(frame, tokens)
            NULL_BEFORE_RBRACE -> requireKind(tokens.kind, TokenKind.RBRACE, NULL_MATCHED, NULL_REJECTED)
            else -> NULL_REJECTED
        }
    }

    /**
     * Records the first token inside a candidate `.filter { ... }` non-null lambda.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the first token inside `{`.
     * @return Next non-null FSM state.
     */
    private fun startNullFilter(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return NULL_REJECTED
        frame.nullLhs = tokens.text
        return NULL_AFTER_FIRST
    }

    /**
     * Handles `->` (explicit parameter) or `!=`/`!==` (implicit `it`) after the first identifier.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned after the first identifier.
     * @return Next non-null FSM state.
     */
    private fun stepNullAfterFirst(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind == TokenKind.ARROW) {
            frame.nullParam = frame.nullLhs
            return NULL_AFTER_ARROW
        }
        return expectNotEqualOp(tokens, NULL_EXPECT_RHS)
    }

    /**
     * Reads the left-hand identifier following an explicit `param ->` arrow.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned after `->`.
     * @return Next non-null FSM state.
     */
    private fun captureNullLhs(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return NULL_REJECTED
        frame.nullLhs = tokens.text
        return NULL_EXPECT_OP
    }

    /**
     * Expects `!=` or `!==` operator token and returns [nextState] on match.
     *
     * @param tokens Token stream positioned on an operator token.
     * @param nextState Target FSM state on match.
     * @return [nextState] for `!=`/`!==`, or [NULL_REJECTED] otherwise.
     */
    private fun expectNotEqualOp(tokens: KotlinTokenStream, nextState: Int): Int {
        val isNotEqual = tokens.kind == TokenKind.OPERATOR &&
            (tokens.textEquals("!=") || tokens.textEquals("!=="))
        return if (isNotEqual)
            nextState
        else
            NULL_REJECTED
    }

    /**
     * Verifies that the right-hand operand complements [Frame.nullLhs] as `null` and [Frame.nullParam].
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the right-hand operand.
     * @return [NULL_BEFORE_RBRACE] on match, or [NULL_REJECTED] otherwise.
     */
    private fun matchNullRhs(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return NULL_REJECTED
        val lhs = frame.nullLhs
        val param = frame.nullParam
        val matches = (lhs == "null" && tokens.textEquals(param)) ||
            (lhs == param && tokens.textEquals("null"))
        return if (matches)
            NULL_BEFORE_RBRACE
        else
            NULL_REJECTED
    }

    /**
     * Pops the active lambda frame before closing `}` and emits a style violation if matched.
     *
     * @param tokens Active token stream leaving the lambda block.
     * @param collector Optional violation sink for the current file.
     */
    fun exitLambda(tokens: KotlinTokenStream, collector: LintViolationCollector?) {
        if (depth <= 0)
            return
        val frame = frames[--depth]
        if (depth == 0)
            tokens.lambdaObserver = null
        emitIfMatched(frame, collector)
    }

    /**
     * Unwinds any frames above [targetDepth] and detaches [tokens] observer if empty.
     *
     * @param tokens Active token stream leaving the enclosing scope.
     * @param targetDepth Depth returned by [enterLambda].
     */
    fun restoreDepth(tokens: KotlinTokenStream, targetDepth: Int) {
        while (depth > targetDepth)
            depth--
        if (depth == 0)
            tokens.lambdaObserver = null
    }

    /**
     * Ensures [frames] can hold at least [required] nested lambda frames.
     *
     * @param required Minimum array capacity needed.
     */
    private fun ensureCapacity(required: Int) {
        if (required <= frames.size)
            return
        frames = Array(frames.size * 2) { index ->
            if (index < frames.size)
                frames[index]
            else
                Frame()
        }
    }

    /**
     * Handles the opening token of a lambda body in [STATE_START].
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the first inner token.
     */
    private fun stepStart(frame: Frame, tokens: KotlinTokenStream) {
        if (tokens.kind == TokenKind.IDENTIFIER && !tokens.isBacktickIdentifier) {
            frame.firstIdent = tokens.text
            frame.state = STATE_AFTER_FIRST_IDENT
        } else {
            frame.state = STATE_REJECTED
        }
    }

    /**
     * Dispatches the token immediately following the leading identifier in a lambda body.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the second token.
     */
    private fun stepAfterFirstIdent(frame: Frame, tokens: KotlinTokenStream) {
        when (tokens.kind) {
            TokenKind.ARROW -> {
                frame.paramName = frame.firstIdent
                frame.state = STATE_AFTER_ARROW
            }
            TokenKind.DOT -> {
                if (frame.allowImplicitIt && frame.firstIdent == "it") {
                    frame.paramName = "it"
                    frame.state = STATE_AFTER_PARAM_DOT
                } else {
                    frame.state = STATE_REJECTED
                }
            }
            TokenKind.LPAREN -> {
                if (frame.allowImplicitIt && frame.firstIdent != "it") {
                    frame.memberName = frame.firstIdent
                    frame.paramName = "it"
                    frame.state = STATE_AFTER_CALL_LPAREN
                } else {
                    frame.state = STATE_REJECTED
                }
            }
            else -> frame.state = STATE_REJECTED
        }
    }

    /**
     * Handles the first expression identifier following an explicit `param ->` header.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned after `->`.
     */
    private fun stepAfterArrow(frame: Frame, tokens: KotlinTokenStream) {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier) {
            frame.state = STATE_REJECTED
            return
        }
        if (tokens.textEquals(frame.paramName)) {
            frame.state = STATE_AFTER_EXPLICIT_PARAM
        } else {
            frame.memberName = tokens.text
            frame.state = STATE_AFTER_EXPLICIT_CALLEE
        }
    }

    /**
     * Advances member-access or function-call verification states inside the active lambda.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned on the next token.
     */
    private fun stepMemberOrCallState(frame: Frame, tokens: KotlinTokenStream) {
        val kind = tokens.kind
        frame.state = when (frame.state) {
            STATE_AFTER_EXPLICIT_PARAM -> requireKind(kind, TokenKind.DOT, STATE_AFTER_PARAM_DOT)
            STATE_AFTER_EXPLICIT_CALLEE -> requireKind(kind, TokenKind.LPAREN, STATE_AFTER_CALL_LPAREN)
            STATE_AFTER_PARAM_DOT -> readMemberName(frame, tokens)
            STATE_AFTER_MEMBER_PROP -> stepAfterMemberProp(kind)
            STATE_AFTER_MEMBER_LPAREN -> requireKind(kind, TokenKind.RPAREN, STATE_AFTER_MEMBER_CALL)
            STATE_AFTER_MEMBER_CALL -> requireKind(kind, TokenKind.RBRACE, STATE_MATCHED_MEMBER_CALL)
            STATE_AFTER_CALL_LPAREN -> matchCallArgument(frame, tokens)
            STATE_AFTER_CALL_ARG -> requireKind(kind, TokenKind.RPAREN, STATE_AFTER_FUNC_CALL)
            STATE_AFTER_FUNC_CALL -> requireKind(kind, TokenKind.RBRACE, STATE_MATCHED_FUNC_CALL)
            else -> STATE_REJECTED
        }
    }

    /**
     * Captures the member property or method identifier following `param.`.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned after `.`.
     * @return Next FSM state.
     */
    private fun readMemberName(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return STATE_REJECTED
        frame.memberName = tokens.text
        return STATE_AFTER_MEMBER_PROP
    }

    /**
     * Branches from `param.member` to either `}` (property) or `(` (zero-arg method call).
     *
     * @param kind Token kind immediately following the member name.
     * @return Next FSM state.
     */
    private fun stepAfterMemberProp(kind: TokenKind): Int =
        when (kind) {
            TokenKind.RBRACE -> STATE_MATCHED_PROP
            TokenKind.LPAREN -> STATE_AFTER_MEMBER_LPAREN
            else -> STATE_REJECTED
        }

    /**
     * Verifies that the single argument passed to `fn(...)` matches `frame.paramName`.
     *
     * @param frame Active lambda tracking frame.
     * @param tokens Token stream positioned inside `fn(...)`.
     * @return Next FSM state.
     */
    private fun matchCallArgument(frame: Frame, tokens: KotlinTokenStream): Int {
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.isBacktickIdentifier)
            return STATE_REJECTED
        return if (tokens.textEquals(frame.paramName))
            STATE_AFTER_CALL_ARG
        else
            STATE_REJECTED
    }

    /**
     * Returns [nextState] when [actual] matches [expected], or [STATE_REJECTED] otherwise.
     *
     * @param actual Observed [TokenKind].
     * @param expected Expected [TokenKind] to keep matching.
     * @param nextState Target FSM state on match.
     * @param rejectedState Target FSM state when [actual] does not match [expected].
     * @return Next FSM state.
     */
    private fun requireKind(
        actual: TokenKind,
        expected: TokenKind,
        nextState: Int,
        rejectedState: Int = STATE_REJECTED
    ): Int =
        if (actual == expected)
            nextState
        else
            rejectedState

    /**
     * Emits `method-reference` or `filter-not-null` style violations when [frame] matched.
     *
     * @param frame Completed lambda tracking frame.
     * @param collector Optional violation sink for the current file.
     */
    private fun emitIfMatched(frame: Frame, collector: LintViolationCollector?) {
        if (frame.nullState == NULL_MATCHED) {
            collector?.addStyle(
                "filter-not-null",
                frame.line,
                "Replace '.filter { it != null }' (and any following '.map { it!! }') " +
                    "with '.filterNotNull()' or '.mapNotNull { ... }'."
            )
        }
        val message = when (frame.state) {
            STATE_MATCHED_PROP ->
                "Replace lambda with a property reference (e.g. 'Type::${frame.memberName}')."
            STATE_MATCHED_MEMBER_CALL ->
                "Replace lambda with a method reference (e.g. 'Type::${frame.memberName}')."
            STATE_MATCHED_FUNC_CALL ->
                "Replace lambda with a callable reference (e.g. '::${frame.memberName}')."
            else -> return
        }
        collector?.addStyle("method-reference", frame.line, message)
    }
}
