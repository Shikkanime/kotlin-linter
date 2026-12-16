package devtools.linter.complexity

import devtools.linter.ConstantOrderViolation
import devtools.linter.ConventionViolation
import devtools.linter.FunctionReport
import devtools.linter.Increment
import devtools.linter.KDocViolation
import devtools.linter.NestedClassOrderViolation
import devtools.linter.StyleViolation
import devtools.linter.UnusedFunctionViolation
import devtools.linter.UnusedImportViolation
import devtools.linter.conventions.ConventionOptions
import devtools.linter.conventions.TokenPatternMatcher
import devtools.linter.kdoc.KDocBuffer
import devtools.linter.kdoc.KDocOptions
import devtools.linter.style.LambdaMethodReferenceTracker
import devtools.linter.style.StyleOptions
import devtools.linter.unused.DeclaredFunction
import devtools.linter.unused.FunctionUsageTracker
import devtools.linter.unused.UnusedImportTracker

internal data class ParsedFileResult(
    val complexityReports: List<FunctionReport>,
    val unusedImports: List<UnusedImportViolation>,
    val unusedPrivateFunctions: List<UnusedFunctionViolation>,
    val nonPrivateDeclarations: List<DeclaredFunction>,
    val calledNames: Set<String>,
    val kdocViolations: List<KDocViolation> = emptyList(),
    val constantOrderViolations: List<ConstantOrderViolation> = emptyList(),
    val nestedClassOrderViolations: List<NestedClassOrderViolation> = emptyList(),
    val styleViolations: List<StyleViolation> = emptyList(),
    val conventionViolations: List<ConventionViolation> = emptyList()
)

internal class KotlinComplexityParser(
    private val tokens: KotlinTokenStream,
    private val displayPath: String,
    private val scoreComplexity: Boolean = true,
    private val importTracker: UnusedImportTracker? = null,
    private val functionTracker: FunctionUsageTracker? = null,
    private val kdocOptions: KDocOptions = KDocOptions(enabled = false),
    private val checkConstantOrder: Boolean = false,
    private val checkNestedClassOrder: Boolean = false,
    private val styleOptions: StyleOptions = StyleOptions(enabled = false),
    private val conventionOptions: ConventionOptions = ConventionOptions(enabled = false),
    private val patternMatcher: TokenPatternMatcher? = null
) {
    private data class DeclarationState(
        var startTokenIndex: Int = -1,
        var startLine: Int = -1,
        var startIndent: Int = -1,
        var pendingCompanion: Boolean = false,
        var pendingEnum: Boolean = false,
        var lastPropertyName: String? = null,
        var lastPropertyEndLine: Int = -1,
        var lastPropertyIsImmutableEligible: Boolean = false,
        var lastPropertySuppressed: Boolean = false,
        var visibility: String = "public",
        var isOverride: Boolean = false,
        var isOpenOrAbstract: Boolean = false,
        var isConst: Boolean = false,
        var isTestAnnotated: Boolean = false,
        var isTestMethodAnnotated: Boolean = false,
        var hasAtTestAnnotation: Boolean = false,
        var isNestedTestAnnotated: Boolean = false,
        var hasDisplayName: Boolean = false,
        var hasSerializableAnnotation: Boolean = false,
        var hasMockKExtension: Boolean = false,
        var hasMockKPropertyAnnotation: Boolean = false,
        var suppressed: Boolean = false,
        var excludedFromUnused: Boolean = false
    )

    private class ContainerValState(
        val isInterface: Boolean,
        val isSerializable: Boolean
    ) {
        val immutableValNames: ArrayList<String> = ArrayList(8)
    }

    private class ImmutableGetterInspector : TokenObserver {
        private var container: ContainerValState? = null
        private var valid: Boolean = true
        private var sawValRef: Boolean = false
        private var hasPending: Boolean = false
        private var pendingKind: TokenKind = TokenKind.EOF
        private var pendingIsBacktick: Boolean = false
        private var pendingInVals: Boolean = false
        private var pendingIsLiteralIdent: Boolean = false
        private var pendingInAllowlist: Boolean = false
        private var prevCommittedKind: TokenKind? = null
        private var prevCommittedWasThis: Boolean = false

        /**
         * Prepares this reusable inspector before scanning a candidate `get() = expr` body.
         *
         * @param target Enclosing container state holding known immutable property names.
         * @param tokens Token stream positioned on the first token of the getter expression.
         */
        fun reset(target: ContainerValState, tokens: KotlinTokenStream) {
            container = target
            valid = true
            sawValRef = false
            hasPending = false
            pendingKind = TokenKind.EOF
            pendingIsBacktick = false
            pendingInVals = false
            pendingIsLiteralIdent = false
            pendingInAllowlist = false
            prevCommittedKind = null
            prevCommittedWasThis = false
            onToken(tokens)
        }

        override fun onToken(tokens: KotlinTokenStream) {
            if (hasPending)
                commitPending(tokens.kind)
            bufferToken(tokens)
        }

        /**
         * Finalizes inspection after expression scanning stops on the lookahead terminator token.
         *
         * @param tokens Token stream positioned on the lookahead token (or [TokenKind.EOF]).
         * @return True when the expression is pure and references only immutable container `val`s.
         */
        fun finish(tokens: KotlinTokenStream): Boolean {
            if (hasPending && tokens.kind == TokenKind.EOF)
                commitPending(TokenKind.EOF)
            container = null
            return valid && sawValRef
        }

        /**
         * Captures preclassified metadata for the current token inside the 1-token lookahead slot.
         *
         * @param tokens Token stream positioned on the token to buffer.
         */
        private fun bufferToken(tokens: KotlinTokenStream) {
            hasPending = true
            pendingKind = tokens.kind
            if (pendingKind != TokenKind.IDENTIFIER) {
                pendingIsBacktick = false
                pendingInVals = false
                pendingIsLiteralIdent = false
                pendingInAllowlist = false
                return
            }
            pendingIsBacktick = tokens.isBacktickIdentifier
            pendingInVals = !pendingIsBacktick && matchesAnyVal(tokens)
            pendingIsLiteralIdent = !pendingIsBacktick &&
                (tokens.textEquals("null") || tokens.textEquals("true") || tokens.textEquals("false"))
            pendingInAllowlist = !pendingIsBacktick && matchesAllowlist(tokens)
        }

        /**
         * Checks whether the current identifier matches a declared immutable `val` in [container].
         *
         * @param tokens Token stream positioned on an identifier token.
         * @return True when [tokens] names one of [ContainerValState.immutableValNames].
         */
        private fun matchesAnyVal(tokens: KotlinTokenStream): Boolean {
            val vals = container?.immutableValNames ?: return false
            for (name in vals) {
                if (tokens.textEquals(name))
                    return true
            }
            return false
        }

        /**
         * Checks whether the current member identifier belongs to the pure-getter allowlist.
         *
         * @param tokens Token stream positioned on a member identifier token.
         * @return True when the member call/property is guaranteed pure on immutable values.
         */
        private fun matchesAllowlist(tokens: KotlinTokenStream): Boolean {
            for (allowed in PURE_GETTER_MEMBERS) {
                if (tokens.textEquals(allowed))
                    return true
            }
            return false
        }

        /**
         * Validates the previously buffered token using [nextKind] as its immediate follower.
         *
         * @param nextKind Token kind immediately following the buffered token.
         */
        private fun commitPending(nextKind: TokenKind) {
            if (!valid)
                return
            when {
                pendingKind == TokenKind.IDENTIFIER -> validateIdentifierCommit(nextKind)
                !isAllowedGetterToken(pendingKind) -> valid = false
            }
            prevCommittedWasThis = pendingKind == TokenKind.KW_THIS ||
                ((pendingKind == TokenKind.DOT || pendingKind == TokenKind.SAFE_DOT) && prevCommittedWasThis)
            prevCommittedKind = pendingKind
        }

        /**
         * Verifies that a buffered identifier is either an immutable `val`, a boolean/null literal,
         * or a pure member selection.
         *
         * @param nextKind Token kind immediately following the buffered identifier.
         */
        private fun validateIdentifierCommit(nextKind: TokenKind) {
            val isQualified = prevCommittedKind == TokenKind.DOT || prevCommittedKind == TokenKind.SAFE_DOT
            if (isQualified && !prevCommittedWasThis) {
                if (!pendingInAllowlist)
                    valid = false
                return
            }
            if (nextKind == TokenKind.LPAREN || pendingIsBacktick) {
                valid = false
                return
            }
            if (pendingInVals) {
                sawValRef = true
                return
            }
            if (!pendingIsLiteralIdent)
                valid = false
        }

        /**
         * Returns whether a non-identifier [kind] is permitted inside a pure immutable `val` getter.
         *
         * @param kind Buffered [TokenKind] to check.
         * @return True for literal, operator, delimiter, `if`/`else`, or `this` tokens.
         */
        private fun isAllowedGetterToken(kind: TokenKind): Boolean =
            when (kind) {
                TokenKind.LITERAL,
                TokenKind.OPERATOR,
                TokenKind.LPAREN,
                TokenKind.RPAREN,
                TokenKind.LBRACKET,
                TokenKind.RBRACKET,
                TokenKind.COMMA,
                TokenKind.DOT,
                TokenKind.SAFE_DOT,
                TokenKind.ANDAND,
                TokenKind.OROR,
                TokenKind.LT,
                TokenKind.GT,
                TokenKind.BANG,
                TokenKind.DOUBLE_BANG,
                TokenKind.KW_IF,
                TokenKind.KW_ELSE,
                TokenKind.KW_THIS -> true
                else -> false
            }
    }

    private data class BlockOrderState(
        var seenNonConstantMember: Boolean = false,
        var seenNonNestedMember: Boolean = false,
        var foundConstant: Boolean = false,
        var sawMockKProperty: Boolean = false,
        val hasMockKExtension: Boolean = false
    )

    private data class ParamReadState(
        var parenDepth: Int = 1,
        var angleDepth: Int = 0,
        var bracketDepth: Int = 0,
        var inDefault: Boolean = false,
        var expectingName: Boolean = true,
        var prevKind: TokenKind? = null
    )

    private data class SignatureInfo(
        var bodyStart: TokenKind = TokenKind.EOF,
        var hasExplicitReturnType: Boolean = false,
        var isExplicitUnitReturn: Boolean = false,
        var isUnitReturn: Boolean = false
    )

    companion object {
        private val REUSABLE_IDENT_SCRATCH: ThreadLocal<CharArray> = ThreadLocal.withInitial {
            CharArray(128)
        }

        private val REUSABLE_PARAM_NAMES: ThreadLocal<ArrayList<String>> = ThreadLocal.withInitial {
            ArrayList(8)
        }

        private val MODIFIER_WORDS: Set<String> = setOf(
            "private",
            "protected",
            "internal",
            "public",
            "inline",
            "external",
            "override",
            "open",
            "final",
            "abstract",
            "sealed",
            "data",
            "inner",
            "value",
            "annotation",
            "suspend",
            "tailrec",
            "operator",
            "infix",
            "const",
            "lateinit",
            "expect",
            "actual"
        )

        private val TEST_ANNOTATIONS: Set<String> = setOf(
            "Test",
            "ParameterizedTest",
            "RepeatedTest",
            "TestFactory",
            "BeforeEach",
            "AfterEach",
            "BeforeAll",
            "AfterAll"
        )

        private val TEST_METHOD_ANNOTATIONS: Set<String> = setOf(
            "Test",
            "ParameterizedTest",
            "RepeatedTest",
            "TestFactory"
        )

        private val MOCKK_PROPERTY_ANNOTATIONS: Set<String> = setOf(
            "MockK",
            "InjectMockKs",
            "RelaxedMockK",
            "SpyK"
        )

        private val PURE_GETTER_MEMBERS: Array<String> = arrayOf(
            "toInt",
            "toLong",
            "toDouble",
            "toFloat",
            "toShort",
            "toByte",
            "toUInt",
            "toULong",
            "toString",
            "length",
            "isEmpty",
            "isNotEmpty",
            "isBlank",
            "isNotBlank",
            "abs",
            "coerceAtLeast",
            "coerceAtMost",
            "coerceIn"
        )

        private val ENTRYPOINT_ANNOTATIONS: Set<String> = setOf(
            "Test",
            "ParameterizedTest",
            "RepeatedTest",
            "TestFactory",
            "BeforeEach",
            "AfterEach",
            "BeforeAll",
            "AfterAll",
            "TaskAction",
            "Get",
            "Post",
            "Put",
            "Delete",
            "Patch",
            "RequestMapping",
            "GetMapping",
            "PostMapping",
            "PutMapping",
            "DeleteMapping",
            "PatchMapping",
            "Scheduled",
            "EventListener",
            "Bean",
            "Provides",
            "Single",
            "Factory",
            "Module"
        )
    }

    private val reports = ArrayList<FunctionReport>()
    private val collector = LintViolationCollector(displayPath)
    private var preImportIdentifiers: ArrayList<String>? = null
    private val balancedScratch: CharArray = REUSABLE_IDENT_SCRATCH.get()
    private val paramNamesScratch: ArrayList<String> = REUSABLE_PARAM_NAMES.get()
        .also(ArrayList<String>::clear)
    private val signatureInfo = SignatureInfo()
    private val functionKDocSnapshot = KDocBuffer()
    private val methodRefTracker: LambdaMethodReferenceTracker? =
        if (styleOptions.enabled && (styleOptions.methodReference || styleOptions.filterNotNull))
            LambdaMethodReferenceTracker()
        else
            null
    private val containerStack: ArrayList<ContainerValState> = ArrayList(4)
    private val immutableGetterInspector = ImmutableGetterInspector()
    private var hasPackageDeclaration: Boolean = false
    private var topLevelDtoClassCount: Int = 0
    private var lastPropNullableDefaultNull: Boolean = false
    private var lastPropHasInitializer: Boolean = false
    private var lastFunctionNameWasBacktick: Boolean = false

    /**
     * Parses declarations from [tokens] in a single streaming pass and returns all enabled rule outputs.
     *
     * @return [ParsedFileResult] produced by the single-pass parse.
     */
    fun parseAll(): ParsedFileResult {
        parseDeclarationBlock(
            scope = emptyList(),
            stopAtRBrace = false,
            isEnumBody = false,
            enclosingMockKExtension = false,
            containerName = "<file>",
            containerLine = 1,
            openLine = 1,
            baseIndent = 0
        )
        tokens.drainRemaining()
        flushPreImportIdentifiers()
        checkMissingPackage()
        val conventions = mergeConventions(collector.conventionsList(), patternMatcher?.finish())
        return ParsedFileResult(
            complexityReports = reports,
            unusedImports = importTracker?.finish() ?: emptyList(),
            unusedPrivateFunctions = functionTracker?.findUnusedPrivateFunctions() ?: emptyList(),
            nonPrivateDeclarations = functionTracker?.nonPrivateDeclarations() ?: emptyList(),
            calledNames = functionTracker?.referencedCallNames() ?: emptySet(),
            kdocViolations = collector.kdocList(),
            constantOrderViolations = collector.constantOrderList(),
            nestedClassOrderViolations = collector.nestedClassOrderList(),
            styleViolations = collector.styleList(),
            conventionViolations = conventions
        )
    }

    /**
     * Reports a missing `package` declaration when required by [conventionOptions].
     */
    private fun checkMissingPackage() {
        if (!conventionOptions.enabled || !conventionOptions.requirePackageDeclaration)
            return
        if (!hasPackageDeclaration)
            collector.addConvention("missing-package", 1, "Kotlin file must declare a package.")
    }

    /**
     * Merges parser-collected convention violations with token-sequence pattern matches.
     *
     * @param parserViolations Violations emitted during structural parsing.
     * @param patternViolations Violations emitted by [TokenPatternMatcher], or null.
     * @return Combined violation list without copying when either list is empty.
     */
    private fun mergeConventions(
        parserViolations: List<ConventionViolation>,
        patternViolations: List<ConventionViolation>?
    ): List<ConventionViolation> {
        if (patternViolations.isNullOrEmpty())
            return parserViolations
        if (parserViolations.isEmpty())
            return patternViolations
        val combined = ArrayList<ConventionViolation>(parserViolations.size + patternViolations.size)
        combined.addAll(parserViolations)
        combined.addAll(patternViolations)
        return combined
    }

    /**
     * Marks any import referenced by file-level annotations encountered before `import` headers.
     */
    private fun flushPreImportIdentifiers() {
        val tracker = importTracker ?: return
        val ids = preImportIdentifiers ?: return
        for (name in ids) {
            val chars = name.toCharArray()
            tracker.markUsedFromChars(chars, 0, chars.size)
        }
    }

    /**
     * Records an identifier seen inside top-level `@file:` annotations for deferred import resolution.
     *
     * @param name Identifier name to resolve against imports once parsed.
     */
    private fun addPreImportIdentifier(name: String) {
        val target = preImportIdentifiers
            ?: ArrayList<String>(4)
                .also { preImportIdentifiers = it }
        target.add(name)
    }

    /**
     * Parses declarations at file or container scope and checks MockK extension requirements on exit.
     *
     * @param scope Enclosing container names.
     * @param stopAtRBrace True when parsing inside `{ ... }` of a container or enum entry.
     * @param isEnumBody True when enum constants precede semicolon-delimited members.
     * @param enclosingMockKExtension True when an enclosing class declared `@ExtendWith(MockKExtension::class)`.
     * @param containerName Simple name of the current container for diagnostics.
     * @param containerLine One-based opening line of the current container.
     * @param openLine One-based opening line number of `{`.
     * @param baseIndent Leading indentation of the container declaration header.
     * @return True if any constant or constant-bearing companion object was declared in this block.
     */
    private fun parseDeclarationBlock(
        scope: List<String>,
        stopAtRBrace: Boolean,
        isEnumBody: Boolean,
        enclosingMockKExtension: Boolean,
        containerName: String,
        containerLine: Int,
        openLine: Int,
        baseIndent: Int
    ): Boolean {
        var reportedInnerIndent = false
        if (isEnumBody)
            reportedInnerIndent = parseEnumEntries(scope, openLine, baseIndent)

        val state = DeclarationState()
        val orderState = BlockOrderState(hasMockKExtension = enclosingMockKExtension)
        while (tokens.kind != TokenKind.EOF) {
            if (stopAtRBrace && tokens.kind == TokenKind.RBRACE) {
                if (styleOptions.enabled && styleOptions.indentation)
                    collector.checkClosingBraceIndent(tokens, openLine, baseIndent)
                tokens.advance()
                checkMissingMockKExtension(orderState, containerName, containerLine)
                return orderState.foundConstant
            }

            if (shouldCheckDeclarationBlockIndent(stopAtRBrace, state.suppressed))
                reportedInnerIndent = collector.checkBlockChildIndent(
                    tokens = tokens,
                    openLine = openLine,
                    baseIndent = baseIndent,
                    alreadyReported = reportedInnerIndent
                )
            val before = tokens.tokenIndex
            stepDeclaration(scope, state, orderState)
            if (tokens.tokenIndex == before)
                tokens.advance()
        }
        checkMissingMockKExtension(orderState, containerName, containerLine)
        return orderState.foundConstant
    }

    /**
     * Returns whether indentation checks apply to direct members inside the current container block.
     *
     * @param stopAtRBrace True when parsing inside a `{ ... }` container body.
     * @param suppressed True when `@Suppress` applies to the next declaration.
     * @return True when [collector] should check child indentation.
     */
    private fun shouldCheckDeclarationBlockIndent(stopAtRBrace: Boolean, suppressed: Boolean): Boolean =
        stopAtRBrace &&
            styleOptions.enabled &&
            styleOptions.indentation &&
            !suppressed

    /**
     * Emits a `test-mockk-extension` violation if a test class used `@MockK` without `MockKExtension`.
     *
     * @param orderState Accumulated block state including MockK property usage and extension flag.
     * @param containerName Simple name of the container leaving scope.
     * @param containerLine Opening line number of the container.
     */
    private fun checkMissingMockKExtension(
        orderState: BlockOrderState,
        containerName: String,
        containerLine: Int
    ) {
        if (!conventionOptions.enabled || !conventionOptions.isTestFile)
            return
        if (conventionOptions.requireMockKExtension && orderState.sawMockKProperty) {
            if (!orderState.hasMockKExtension) {
                collector.addConvention(
                    "test-mockk-extension",
                    containerLine,
                    "Test class '$containerName' uses @MockK/@InjectMockKs " +
                        "without @ExtendWith(MockKExtension::class)."
                )
            }
        }
    }

    /**
     * Dispatches the next top-level or member declaration inside a declaration block.
     *
     * @param scope Enclosing container names.
     * @param state Mutable modifiers/annotations state for the pending declaration.
     * @param orderState Ordering and MockK usage state for the current container block.
     */
    private fun stepDeclaration(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState
    ) {
        if (styleOptions.enabled && styleOptions.indentation && !state.suppressed)
            collector.checkLineIndentation(tokens)
        when (tokens.kind) {
            TokenKind.KW_PACKAGE -> parsePackageHeader()
            TokenKind.KW_IMPORT -> parseImportHeader()
            TokenKind.AT -> stepAnnotationDeclaration(scope, state)
            TokenKind.KW_COMPANION -> stepCompanionKeyword(state)
            TokenKind.KW_ENUM -> stepEnumKeyword(state)
            TokenKind.KW_CLASS,
            TokenKind.KW_INTERFACE,
            TokenKind.KW_OBJECT -> {
                markDeclarationStartIfUnset(state)
                handleContainerDeclaration(scope, state, orderState)
            }
            TokenKind.KW_FUN -> {
                markDeclarationStartIfUnset(state)
                parseMemberFunction(scope, state, orderState)
                resetDeclarationState(state)
            }
            TokenKind.KW_VAL,
            TokenKind.KW_VAR -> handlePropertyDeclaration(scope, state, orderState)
            TokenKind.KW_CONSTRUCTOR -> stepConstructorDeclaration(scope, state, orderState)
            TokenKind.KW_INIT -> stepInitDeclaration(scope, state, orderState)
            TokenKind.KW_TYPEALIAS -> {
                skipTypeAlias()
                resetDeclarationState(state)
            }
            TokenKind.LBRACE -> {
                skipBalanced(TokenKind.LBRACE, TokenKind.RBRACE)
                resetDeclarationState(state)
            }
            TokenKind.IDENTIFIER -> stepDeclarationIdentifier(scope, state)
            else -> {
                resetDeclarationState(state)
                tokens.advance()
            }
        }
    }

    /**
     * Records declaration start metadata and consumes an annotation on a declaration.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     */
    private fun stepAnnotationDeclaration(scope: List<String>, state: DeclarationState) {
        markDeclarationStartIfUnset(state)
        skipAnnotation(state, isTopLevel = scope.isEmpty())
    }

    /**
     * Marks `companion` modifier presence before a `companion object` declaration.
     *
     * @param state Pending declaration state.
     */
    private fun stepCompanionKeyword(state: DeclarationState) {
        markDeclarationStartIfUnset(state)
        state.pendingCompanion = true
        state.lastPropertyName = null
        state.lastPropertyEndLine = -1
        tokens.advance()
    }

    /**
     * Marks `enum` modifier presence before an `enum class` declaration.
     *
     * @param state Pending declaration state.
     */
    private fun stepEnumKeyword(state: DeclarationState) {
        markDeclarationStartIfUnset(state)
        state.pendingEnum = true
        state.lastPropertyName = null
        state.lastPropertyEndLine = -1
        tokens.advance()
    }

    /**
     * Parses a secondary `constructor` declaration and updates container ordering state.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param orderState Container ordering state.
     */
    private fun stepConstructorDeclaration(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState
    ) {
        orderState.seenNonConstantMember = true
        orderState.seenNonNestedMember = true
        parseSecondaryConstructor(scope, state.suppressed)
        resetDeclarationState(state)
    }

    /**
     * Parses a class `init` block and updates container ordering state.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param orderState Container ordering state.
     */
    private fun stepInitDeclaration(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState
    ) {
        orderState.seenNonConstantMember = true
        orderState.seenNonNestedMember = true
        parseClassInitializer(scope, state.suppressed)
        resetDeclarationState(state)
    }

    /**
     * Captures the starting token index and line number of a declaration if not already set.
     *
     * @param state Pending declaration state.
     */
    private fun markDeclarationStartIfUnset(state: DeclarationState) {
        if (state.startTokenIndex < 0) {
            state.startTokenIndex = tokens.tokenIndex
            state.startLine = tokens.line
            state.startIndent = tokens.lineIndent
        }
    }

    /**
     * Parses a `class`, `interface`, or `object` container and checks order and convention rules.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param orderState Enclosing container ordering state.
     * @param overrideLine Optional start line when preceded by `fun` (`fun interface`).
     */
    private fun handleContainerDeclaration(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState,
        overrideLine: Int? = null
    ) {
        val isCompanionObject = tokens.kind == TokenKind.KW_OBJECT && state.pendingCompanion
        val containerKind = tokens.kind
        val containerLine = overrideLine ?: tokens.line
        val headerIndent = if (state.startIndent >= 0)
            state.startIndent
        else
            tokens.lineIndent
        val wasAfterNonConstant = orderState.seenNonConstantMember
        val wasAfterNonNested = orderState.seenNonNestedMember
        val suppressed = state.suppressed
        val visibility = state.visibility
        val isNestedTest = state.isNestedTestAnnotated
        val hasDisplayName = state.hasDisplayName
        val isSerializable = state.hasSerializableAnnotation
        val effectiveMockKExtension = orderState.hasMockKExtension || state.hasMockKExtension || suppressed
        val hasForbiddenSee = kdocOptions.enabled &&
            kdocOptions.forbidSee &&
            !suppressed &&
            tokens.kdocBuffer?.isAttachedTo(state.startTokenIndex) == true &&
            tokens.kdocBuffer.hasSee

        if (isCompanionObject)
            orderState.seenNonNestedMember = true

        val containerName = readContainerNameBeforeHeader(isCompanionObject)
        if (hasForbiddenSee) {
            collector.addKDoc(
                KDocViolation(
                    displayPath,
                    qualify(scope, containerName),
                    containerLine,
                    KDocBuffer.FORBIDDEN_SEE_TAG
                )
            )
        }
        checkContainerConventionsAndOrder(
            scope = scope,
            containerKind = containerKind,
            containerName = containerName,
            containerLine = containerLine,
            visibility = visibility,
            isCompanionObject = isCompanionObject,
            isNestedTest = isNestedTest,
            hasDisplayName = hasDisplayName,
            wasAfterNonNested = wasAfterNonNested,
            suppressed = suppressed
        )
        val hadConstants = parseContainerBody(
            scope = scope,
            name = containerName,
            containerLine = containerLine,
            headerIndent = headerIndent,
            isInterface = containerKind == TokenKind.KW_INTERFACE,
            isSerializable = isSerializable,
            isEnum = state.pendingEnum,
            suppressed = suppressed,
            effectiveMockKExtension = effectiveMockKExtension
        )
        recordCompanionConstantOrder(
            scope = scope,
            isCompanionObject = isCompanionObject,
            hadConstants = hadConstants,
            wasAfterNonConstant = wasAfterNonConstant,
            suppressed = suppressed,
            containerLine = containerLine,
            orderState = orderState
        )
        resetDeclarationState(state)
    }

    /**
     * Consumes the container keyword and optional identifier to compute its display name.
     *
     * @param isCompanionObject True when parsing a `companion object`.
     * @return Simple container name, `Companion`, or `<anonymous>`.
     */
    private fun readContainerNameBeforeHeader(isCompanionObject: Boolean): String {
        val containerKind = tokens.kind
        tokens.advance()
        val declaredName = if (tokens.kind == TokenKind.IDENTIFIER) {
            val id = tokens.text
            tokens.advance()
            id
        } else {
            null
        }
        return resolveContainerName(containerKind, isCompanionObject, declaredName)
    }

    /**
     * Runs top-level DTO/visibility checks, nested-class order checks, and `@Nested` `@DisplayName`.
     *
     * @param scope Enclosing container names.
     * @param containerKind Keyword kind (`class`, `interface`, or `object`).
     * @param containerName Simple name of the container.
     * @param containerLine Opening line number of the container.
     * @param visibility Resolved visibility modifier.
     * @param isCompanionObject True for `companion object` declarations.
     * @param isNestedTest True when annotated with `@Nested`.
     * @param hasDisplayName True when annotated with `@DisplayName`.
     * @param wasAfterNonNested True if non-nested members appeared earlier in [scope].
     * @param suppressed True when annotated with `@Suppress`.
     */
    private fun checkContainerConventionsAndOrder(
        scope: List<String>,
        containerKind: TokenKind,
        containerName: String,
        containerLine: Int,
        visibility: String,
        isCompanionObject: Boolean,
        isNestedTest: Boolean,
        hasDisplayName: Boolean,
        wasAfterNonNested: Boolean,
        suppressed: Boolean
    ) {
        if (scope.isEmpty()) {
            checkTopLevelContainerConventions(
                containerKind = containerKind,
                containerName = containerName,
                containerLine = containerLine,
                visibility = visibility,
                suppressed = suppressed
            )
        } else {
            checkNestedContainerOrder(
                scope = scope,
                containerName = containerName,
                containerLine = containerLine,
                isCompanionObject = isCompanionObject,
                isNestedTest = isNestedTest,
                wasAfterNonNested = wasAfterNonNested,
                suppressed = suppressed
            )
        }

        if (isMissingNestedDisplayName(isNestedTest, hasDisplayName, suppressed)) {
            collector.addConvention(
                "test-display-name",
                containerLine,
                "@Nested test class '$containerName' must be annotated with @DisplayName."
            )
        }
    }

    /**
     * Validates top-level container visibility and single-DTO-per-file rules.
     *
     * @param containerKind Keyword kind (`class`, `interface`, or `object`).
     * @param containerName Simple name of the container.
     * @param containerLine Opening line number of the container.
     * @param visibility Resolved visibility modifier.
     * @param suppressed True when annotated with `@Suppress`.
     */
    private fun checkTopLevelContainerConventions(
        containerKind: TokenKind,
        containerName: String,
        containerLine: Int,
        visibility: String,
        suppressed: Boolean
    ) {
        checkTopLevelInternalConvention(emptyList(), visibility, suppressed, containerName, containerLine)
        if (!conventionOptions.enabled || !conventionOptions.isDtoFile || suppressed)
            return
        if (conventionOptions.oneDtoClassPerFile && containerKind == TokenKind.KW_CLASS) {
            topLevelDtoClassCount++
            if (topLevelDtoClassCount > 1) {
                collector.addConvention(
                    "dto-one-class-per-file",
                    containerLine,
                    "DTO file must declare at most one DTO class (found '$containerName')."
                )
            }
        }
    }

    /**
     * Emits a [NestedClassOrderViolation] when a nested type follows non-nested class members.
     *
     * @param scope Enclosing container names.
     * @param containerName Simple name of the nested type.
     * @param containerLine Opening line number of the nested type.
     * @param isCompanionObject True for `companion object` declarations (exempt).
     * @param isNestedTest True for `@Nested` test classes (exempt).
     * @param wasAfterNonNested True when non-nested members preceded this declaration.
     * @param suppressed True when annotated with `@Suppress`.
     */
    private fun checkNestedContainerOrder(
        scope: List<String>,
        containerName: String,
        containerLine: Int,
        isCompanionObject: Boolean,
        isNestedTest: Boolean,
        wasAfterNonNested: Boolean,
        suppressed: Boolean
    ) {
        if (!checkNestedClassOrder || isCompanionObject || suppressed)
            return
        if (wasAfterNonNested && !isNestedTest) {
            collector.addNestedClassOrder(
                NestedClassOrderViolation(
                    path = displayPath,
                    containerName = scope.joinToString("."),
                    nestedClassName = containerName,
                    line = containerLine
                )
            )
        }
    }

    /**
     * Returns whether a `@Nested` test class lacks a required `@DisplayName` annotation.
     *
     * @param isNestedTest True when `@Nested` is present.
     * @param hasDisplayName True when `@DisplayName` is present.
     * @param suppressed True when annotated with `@Suppress`.
     * @return True when a `test-display-name` violation should be reported.
     */
    private fun isMissingNestedDisplayName(
        isNestedTest: Boolean,
        hasDisplayName: Boolean,
        suppressed: Boolean
    ): Boolean =
        conventionOptions.enabled &&
            conventionOptions.isTestFile &&
            !suppressed &&
            conventionOptions.requireDisplayName &&
            isNestedTest &&
            !hasDisplayName

    /**
     * Records constant-order state and reports late constant-bearing `companion object` blocks.
     *
     * @param scope Enclosing container names.
     * @param isCompanionObject True for `companion object` declarations.
     * @param hadConstants True when constants were declared inside the companion object.
     * @param wasAfterNonConstant True when non-constant members preceded the companion object.
     * @param suppressed True when annotated with `@Suppress`.
     * @param containerLine Opening line number of the companion object.
     * @param orderState Enclosing block ordering state.
     */
    private fun recordCompanionConstantOrder(
        scope: List<String>,
        isCompanionObject: Boolean,
        hadConstants: Boolean,
        wasAfterNonConstant: Boolean,
        suppressed: Boolean,
        containerLine: Int,
        orderState: BlockOrderState
    ) {
        if (!isCompanionObject || !hadConstants)
            return
        orderState.foundConstant = true
        if (!checkConstantOrder || scope.isEmpty() || suppressed)
            return
        if (wasAfterNonConstant) {
            collector.addConstantOrder(
                ConstantOrderViolation(
                    path = displayPath,
                    containerName = scope.joinToString("."),
                    memberName = "companion object",
                    line = containerLine
                )
            )
        }
    }

    /**
     * Parses a `val`/`var` property declaration and checks KDoc, DTO defaults, visibility, and order.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param orderState Enclosing block ordering state.
     */
    private fun handlePropertyDeclaration(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState
    ) {
        markDeclarationStartIfUnset(state)
        val isVal = tokens.kind == TokenKind.KW_VAL
        val propLine = tokens.line
        val isConst = state.isConst
        val suppressed = state.suppressed
        val isOpenOrAbstract = state.isOpenOrAbstract
        val isOverride = state.isOverride
        val visibility = state.visibility
        val hasAttachedKDoc = isPropertyKDocForbidden(state)
        if (scope.isNotEmpty() && state.hasMockKPropertyAnnotation && !suppressed)
            orderState.sawMockKProperty = true

        val propName = parseProperty(suppressed)
        val propEndLine = tokens.previousLine
        val immutableEligible = evaluateImmutablePropertyState(
            propName = propName,
            isVal = isVal,
            isOverride = isOverride,
            isOpenOrAbstract = isOpenOrAbstract,
            suppressed = suppressed
        )
        if (hasAttachedKDoc) {
            collector.addKDoc(
                KDocViolation(
                    displayPath,
                    qualify(scope, propName),
                    propLine,
                    KDocBuffer.FORBIDDEN_PROPERTY_KDOC
                )
            )
        }
        checkTopLevelInternalConvention(scope, visibility, suppressed, propName, propLine)
        if (lastPropNullableDefaultNull && isDtoNullableDefaultRuleActive(suppressed)) {
            collector.addConvention(
                "dto-nullable-default",
                propLine,
                "Nullable DTO property '$propName' must not declare '= null' default."
            )
        }
        recordPropertyOrder(scope, propName, propLine, isVal, isConst, suppressed, orderState)
        resetNonPropertyDeclarationState(state)
        state.lastPropertyName = propName
        state.lastPropertyEndLine = propEndLine
        state.lastPropertyIsImmutableEligible = immutableEligible
        state.lastPropertySuppressed = suppressed
    }

    /**
     * Records an initialized immutable container `val` and returns whether an uninitialized `val`
     * is eligible for `immutable-val-getter` inspection.
     *
     * @param propName Declared property identifier.
     * @param isVal True when declared with `val`.
     * @param isOverride True when annotated/modified with `override`.
     * @param isOpenOrAbstract True when modified with `open` or `abstract`.
     * @param suppressed True when `@Suppress` applies to the property.
     * @return True when a trailing `get()` accessor should be checked as a pure getter.
     */
    private fun evaluateImmutablePropertyState(
        propName: String,
        isVal: Boolean,
        isOverride: Boolean,
        isOpenOrAbstract: Boolean,
        suppressed: Boolean
    ): Boolean {
        val baseImmutable = isVal && !isOverride && !isOpenOrAbstract
        if (baseImmutable && lastPropHasInitializer && containerStack.isNotEmpty())
            containerStack[containerStack.lastIndex].immutableValNames.add(propName)
        return baseImmutable && !lastPropHasInitializer && !suppressed
    }

    /**
     * Checks whether a KDoc block is attached to the current property when forbidden by [kdocOptions].
     *
     * @param state Pending declaration state holding [DeclarationState.startTokenIndex].
     * @return True when a forbidden property KDoc violation applies.
     */
    private fun isPropertyKDocForbidden(state: DeclarationState): Boolean {
        if (!kdocOptions.enabled || !kdocOptions.forbidOnProperties || state.suppressed)
            return false
        return tokens.kdocBuffer?.isAttachedTo(state.startTokenIndex) == true
    }

    /**
     * Returns whether DTO nullable `= null` default checks are active for the current property.
     *
     * @param suppressed True when the declaration or enclosing class is `@Suppress`-annotated.
     * @return True when `dto-nullable-default` should be enforced.
     */
    private fun isDtoNullableDefaultRuleActive(suppressed: Boolean): Boolean =
        conventionOptions.enabled &&
            conventionOptions.isDtoFile &&
            !suppressed &&
            conventionOptions.forbidDtoNullableDefaults

    /**
     * Reports missing `internal` visibility on top-level declarations under configured internal paths.
     *
     * @param scope Enclosing container names (empty for top-level declarations).
     * @param visibility Resolved visibility modifier.
     * @param suppressed True when annotated with `@Suppress`.
     * @param name Declared symbol name.
     * @param line Declaration line number.
     */
    private fun checkTopLevelInternalConvention(
        scope: List<String>,
        visibility: String,
        suppressed: Boolean,
        name: String,
        line: Int
    ) {
        if (scope.isNotEmpty() || !conventionOptions.enabled || suppressed)
            return
        if (conventionOptions.requireInternalTopLevel && visibility == "public") {
            collector.addConvention(
                "internal-visibility",
                line,
                "Top-level declaration '$name' under '${conventionOptions.internalPathLabel}' " +
                    "must be declared 'internal'."
            )
        }
    }

    /**
     * Updates container ordering state for a property and emits [ConstantOrderViolation] when late.
     *
     * @param scope Enclosing container names.
     * @param propName Declared property identifier.
     * @param propLine Line number of the `val`/`var` keyword.
     * @param isVal True when declared with `val`.
     * @param isConst True when modified with `const`.
     * @param suppressed True when annotated with `@Suppress`.
     * @param orderState Enclosing block ordering state.
     */
    private fun recordPropertyOrder(
        scope: List<String>,
        propName: String,
        propLine: Int,
        isVal: Boolean,
        isConst: Boolean,
        suppressed: Boolean,
        orderState: BlockOrderState
    ) {
        orderState.seenNonNestedMember = true
        val isConstant = isVal && (isConst || isConstantName(propName))
        if (!isConstant) {
            orderState.seenNonConstantMember = true
            return
        }
        orderState.foundConstant = true
        if (!checkConstantOrder || scope.isEmpty() || suppressed)
            return
        if (orderState.seenNonConstantMember) {
            collector.addConstantOrder(
                ConstantOrderViolation(
                    path = displayPath,
                    containerName = scope.joinToString("."),
                    memberName = propName,
                    line = propLine
                )
            )
        }
    }

    /**
     * Returns whether [name] follows `UPPER_SNAKE_CASE` constant naming.
     *
     * @param name Declared property identifier.
     * @return True when [name] is at least 2 uppercase/digit/underscore chars starting with `A..Z`.
     */
    private fun isConstantName(name: String): Boolean {
        if (name.length < 2 || name[0] !in 'A'..'Z')
            return false
        for (index in 1 until name.length) {
            val ch = name[index]
            if (ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '_')
                return false
        }
        return true
    }

    /**
     * Consumes a `package` header while disabling identifier usage and pattern tracking.
     */
    private fun parsePackageHeader() {
        hasPackageDeclaration = true
        tokens.recordIdentifierUsage = false
        try {
            tokens.advance()
            while (tokens.kind == TokenKind.IDENTIFIER || tokens.kind == TokenKind.DOT) {
                if (tokens.hadNewlineBefore)
                    break
                tokens.advance()
            }
            if (tokens.kind == TokenKind.SEMICOLON)
                tokens.advance()
        } finally {
            tokens.recordIdentifierUsage = true
        }
    }

    /**
     * Consumes an `import` directive and registers non-wildcard, non-operator imports.
     */
    private fun parseImportHeader() {
        val importLine = tokens.line
        tokens.recordIdentifierUsage = false
        try {
            tokens.advance()
            val parsed = readImportPathAndName()
            if (parsed != null && importTracker != null)
                importTracker.addImport(importLine, parsed.first, parsed.second)
            if (tokens.kind == TokenKind.SEMICOLON)
                tokens.advance()
        } finally {
            tokens.recordIdentifierUsage = true
        }
    }

    /**
     * Reads the dot-separated import path and effective simple name (or alias) from an `import`.
     *
     * @return Pair of full import path and effective simple identifier, or null for wildcards/operators.
     */
    private fun readImportPathAndName(): Pair<String, String>? {
        val pathBuilder = StringBuilder()
        var lastSegment = ""

        while (tokens.kind != TokenKind.EOF && !tokens.hadNewlineBefore) {
            when (tokens.kind) {
                TokenKind.SEMICOLON, TokenKind.KW_AS -> break
                TokenKind.DOT -> {
                    pathBuilder.append('.')
                    tokens.advance()
                }
                TokenKind.OPERATOR -> {
                    tokens.advance()
                    return null
                }
                else -> {
                    if (!isImportNameToken(tokens.kind))
                        break
                    lastSegment = tokens.text
                    pathBuilder.append(lastSegment)
                    tokens.advance()
                }
            }
        }

        if (lastSegment.isEmpty())
            return null

        val alias = readOptionalImportAlias(pathBuilder)
        return pathBuilder.toString() to (alias ?: lastSegment)
    }

    /**
     * Returns whether [kind] is valid as a segment inside an import path.
     *
     * @param kind Current [TokenKind].
     * @return True for identifiers or soft keywords.
     */
    private fun isImportNameToken(kind: TokenKind): Boolean =
        kind == TokenKind.IDENTIFIER || isSoftKeywordToken(kind)

    /**
     * Reads an optional `as Alias` suffix at the end of an import statement.
     *
     * @param pathBuilder Buffer holding the base import path.
     * @return Alias identifier if present, or null otherwise.
     */
    private fun readOptionalImportAlias(pathBuilder: StringBuilder): String? {
        if (tokens.kind != TokenKind.KW_AS || tokens.hadNewlineBefore)
            return null
        tokens.advance()
        if (tokens.kind != TokenKind.IDENTIFIER || tokens.hadNewlineBefore)
            return null
        val alias = tokens.text
        pathBuilder.append(" as ")
            .append(alias)
        tokens.advance()
        return alias
    }

    /**
     * Returns whether [kind] is a soft keyword allowed inside qualified names and declarations.
     *
     * @param kind Token classification to test.
     * @return True when [kind] is a soft Kotlin keyword.
     */
    private fun isSoftKeywordToken(kind: TokenKind): Boolean =
        when (kind) {
            TokenKind.KW_INIT,
            TokenKind.KW_ENUM,
            TokenKind.KW_COMPANION,
            TokenKind.KW_CONSTRUCTOR,
            TokenKind.KW_WHERE,
            TokenKind.KW_BY -> true
            else -> false
        }

    /**
     * Dispatches declaration-level identifiers as property accessors (`get`/`set`) or modifiers.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     */
    private fun stepDeclarationIdentifier(scope: List<String>, state: DeclarationState) {
        val propertyName = state.lastPropertyName
        if (propertyName != null && isPropertyAccessorToken()) {
            val accessorStartLine = if (state.startLine > 0)
                state.startLine
            else
                tokens.line
            val accessorIndent = if (state.startIndent >= 0)
                state.startIndent
            else
                tokens.lineIndent
            if (isAccessorSameLineViolation(accessorStartLine, state)) {
                collector.addStyle(
                    "accessor-newline",
                    accessorStartLine,
                    "Property accessor '${tokens.text}' for '$propertyName' must be placed on a new line."
                )
            }
            parsePropertyAccessor(
                scope = scope,
                propName = propertyName,
                suppressed = state.suppressed || state.lastPropertySuppressed,
                immutableEligible = state.lastPropertyIsImmutableEligible,
                accessorIndent = accessorIndent
            )
            state.lastPropertyEndLine = tokens.previousLine
            state.lastPropertyIsImmutableEligible = false
            state.lastPropertySuppressed = false
            resetNonPropertyDeclarationState(state)
            return
        }
        applyModifierIfPresent(state)
        tokens.advance()
    }

    /**
     * Checks whether a property accessor starts on the same line the property ended on.
     *
     * @param accessorStartLine Starting line of the accessor (including its modifiers/annotations).
     * @param state Pending declaration state holding [DeclarationState.lastPropertyEndLine].
     * @return True when an `accessor-newline` style violation applies.
     */
    private fun isAccessorSameLineViolation(accessorStartLine: Int, state: DeclarationState): Boolean {
        if (!styleOptions.enabled || !styleOptions.accessorNewLine || state.suppressed)
            return false
        return accessorStartLine == state.lastPropertyEndLine
    }

    /**
     * Updates [state] if the current identifier is a Kotlin declaration modifier word.
     *
     * @param state Pending declaration state.
     */
    private fun applyModifierIfPresent(state: DeclarationState) {
        if (!isModifierWord(tokens.text)) {
            state.lastPropertyName = null
            state.lastPropertyEndLine = -1
            state.startTokenIndex = -1
            state.startLine = -1
            return
        }
        markDeclarationStartIfUnset(state)
        when {
            tokens.textEquals("private") -> state.visibility = "private"
            tokens.textEquals("internal") -> state.visibility = "internal"
            tokens.textEquals("protected") -> state.visibility = "protected"
            tokens.textEquals("public") -> state.visibility = "public"
            tokens.textEquals("const") -> state.isConst = true
            tokens.textEquals("override") -> {
                state.isOverride = true
                state.excludedFromUnused = true
            }
            tokens.textEquals("open") ||
                tokens.textEquals("abstract") -> state.isOpenOrAbstract = true
            isExclusionModifier() -> state.excludedFromUnused = true
        }
    }

    /**
     * Returns whether the current modifier token excludes a function from unused-function reporting.
     *
     * @return True for `operator`, `abstract`, `expect`, `actual`, or `external`.
     */
    private fun isExclusionModifier(): Boolean =
        tokens.textEquals("operator") ||
            tokens.textEquals("abstract") ||
            tokens.textEquals("expect") ||
            tokens.textEquals("actual") ||
            tokens.textEquals("external")

    /**
     * Resets all pending declaration metadata including the trailing property accessor context.
     *
     * @param state Pending declaration state.
     */
    private fun resetDeclarationState(state: DeclarationState) {
        state.lastPropertyName = null
        state.lastPropertyEndLine = -1
        state.lastPropertyIsImmutableEligible = false
        state.lastPropertySuppressed = false
        resetNonPropertyDeclarationState(state)
    }

    /**
     * Resets modifier and annotation state while keeping trailing property accessor context intact.
     *
     * @param state Pending declaration state.
     */
    private fun resetNonPropertyDeclarationState(state: DeclarationState) {
        state.startTokenIndex = -1
        state.startLine = -1
        state.startIndent = -1
        state.pendingCompanion = false
        state.pendingEnum = false
        state.visibility = "public"
        state.isOverride = false
        state.isOpenOrAbstract = false
        state.isConst = false
        state.isTestAnnotated = false
        state.isTestMethodAnnotated = false
        state.hasAtTestAnnotation = false
        state.isNestedTestAnnotated = false
        state.hasDisplayName = false
        state.hasSerializableAnnotation = false
        state.hasMockKExtension = false
        state.hasMockKPropertyAnnotation = false
        state.suppressed = false
        state.excludedFromUnused = false
    }

    /**
     * Returns whether the current identifier is `get` or `set`.
     *
     * @return True for `get` or `set`.
     */
    private fun isPropertyAccessorToken(): Boolean =
        tokens.text == "get" || tokens.text == "set"

    /**
     * Returns whether [word] belongs to the set of recognized Kotlin declaration modifiers.
     *
     * @param word Identifier text to check.
     * @return True when [word] is a declaration modifier.
     */
    private fun isModifierWord(word: String): Boolean =
        word in MODIFIER_WORDS

    /**
     * Parses enum entry declarations up to `;` or `}`, checking forbidden KDoc on each entry.
     *
     * @param scope Enclosing enum class scope.
     * @param openLine One-based opening line number of `{`.
     * @param baseIndent Expected leading indentation of the enum header.
     * @return True if an indentation violation was already emitted inside the enum body.
     */
    private fun parseEnumEntries(
        scope: List<String>,
        openLine: Int,
        baseIndent: Int
    ): Boolean {
        var reportedInnerIndent = false
        while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RBRACE) {
            if (tokens.kind == TokenKind.SEMICOLON) {
                tokens.advance()
                return reportedInnerIndent
            }
            if (styleOptions.enabled && styleOptions.indentation)
                reportedInnerIndent = collector.checkBlockChildIndent(
                    tokens = tokens,
                    openLine = openLine,
                    baseIndent = baseIndent,
                    alreadyReported = reportedInnerIndent
                )
            val entryMeta = skipEnumEntryAnnotations()
            if (tokens.kind != TokenKind.IDENTIFIER)
                return reportedInnerIndent
            val entryStartToken = if (entryMeta.first >= 0)
                entryMeta.first
            else
                tokens.tokenIndex
            checkEnumEntryKDoc(scope, entryStartToken, entryMeta.second)
            val entryName = tokens.text
            tokens.advance()
            consumeEnumEntryTail(scope, entryName)
        }
        return reportedInnerIndent
    }

    /**
     * Skips annotations on an enum entry and captures its first token index and suppression status.
     *
     * @return Pair of first annotation token index (or `-1`) and whether `@Suppress` was present.
     */
    private fun skipEnumEntryAnnotations(): Pair<Int, Boolean> {
        var firstToken = -1
        var suppressed = false
        while (tokens.kind == TokenKind.AT) {
            if (firstToken < 0)
                firstToken = tokens.tokenIndex
            if (skipAnnotationAndCaptureSuppress())
                suppressed = true
        }
        return firstToken to suppressed
    }

    /**
     * Emits a forbidden-KDoc violation when an enum entry carries attached KDoc.
     *
     * @param scope Enclosing enum class scope.
     * @param startToken Token index of the enum entry's first annotation or identifier.
     * @param suppressed True when `@Suppress` applies to the enum entry.
     */
    private fun checkEnumEntryKDoc(scope: List<String>, startToken: Int, suppressed: Boolean) {
        if (!kdocOptions.enabled || !kdocOptions.forbidOnProperties || suppressed)
            return
        if (tokens.kdocBuffer?.isAttachedTo(startToken) == true) {
            collector.addKDoc(
                KDocViolation(
                    displayPath,
                    qualify(scope, tokens.text),
                    tokens.line,
                    KDocBuffer.FORBIDDEN_ENUM_ENTRY_KDOC
                )
            )
        }
    }

    /**
     * Consumes constructor arguments, optional class body, and trailing comma of an enum entry.
     *
     * @param scope Enclosing enum class scope.
     * @param entryName Identifier of the enum entry.
     */
    private fun consumeEnumEntryTail(scope: List<String>, entryName: String) {
        if (tokens.kind == TokenKind.LPAREN)
            skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
        if (tokens.kind == TokenKind.LBRACE) {
            val openLine = tokens.line
            val baseIndent = tokens.lineIndent
            tokens.advance()
            parseDeclarationBlock(
                scope = scope + entryName,
                stopAtRBrace = true,
                isEnumBody = false,
                enclosingMockKExtension = false,
                containerName = entryName,
                containerLine = openLine,
                openLine = openLine,
                baseIndent = baseIndent
            )
        }
        if (tokens.kind == TokenKind.COMMA)
            tokens.advance()
    }

    /**
     * Skips a container's header and parses its `{ ... }` body if present.
     *
     * @param scope Enclosing container names.
     * @param name Simple name of the container.
     * @param containerLine Opening line number of the container.
     * @param headerIndent Leading space indent of the container declaration header.
     * @param isInterface True for `interface` declarations.
     * @param isSerializable True when annotated with `@Serializable`.
     * @param isEnum True for `enum class` declarations.
     * @param suppressed True when annotated with `@Suppress`.
     * @param effectiveMockKExtension True if MockK extension applies to this class.
     * @return True if constants were declared inside this container.
     */
    private fun parseContainerBody(
        scope: List<String>,
        name: String,
        containerLine: Int,
        headerIndent: Int,
        isInterface: Boolean,
        isSerializable: Boolean,
        isEnum: Boolean,
        suppressed: Boolean,
        effectiveMockKExtension: Boolean
    ): Boolean {
        val childScope = scope + name
        val valState = ContainerValState(isInterface = isInterface, isSerializable = isSerializable)
        containerStack.add(valState)
        try {
            skipContainerHeader(childScope, suppressed)
            if (tokens.kind != TokenKind.LBRACE)
                return false
            val openLine = tokens.line
            val baseIndent = minOf(headerIndent, tokens.lineIndent)
            tokens.advance()
            return parseDeclarationBlock(
                scope = childScope,
                stopAtRBrace = true,
                isEnumBody = isEnum,
                enclosingMockKExtension = effectiveMockKExtension,
                containerName = name,
                containerLine = containerLine,
                openLine = openLine,
                baseIndent = baseIndent
            )
        } finally {
            containerStack.removeAt(containerStack.lastIndex)
        }
    }

    /**
     * Computes the display name for a parsed class, interface, object, or companion object.
     *
     * @param containerKind Keyword kind (`class`, `interface`, or `object`).
     * @param isCompanion True when preceded by `companion`.
     * @param declaredName Explicit identifier name, or null for unnamed declarations.
     * @return Qualified segment name for diagnostics.
     */
    private fun resolveContainerName(
        containerKind: TokenKind,
        isCompanion: Boolean,
        declaredName: String?
    ): String {
        if (containerKind == TokenKind.KW_OBJECT && isCompanion)
            return declaredName ?: "Companion"
        return declaredName ?: "<anonymous>"
    }

    /**
     * Skips type parameters, inspects the primary constructor, and skips supertypes/where clauses.
     *
     * @param classScope Qualified scope of the container being parsed.
     * @param classSuppressed True when the container is `@Suppress`-annotated.
     */
    private fun skipContainerHeader(classScope: List<String>, classSuppressed: Boolean) {
        if (tokens.kind == TokenKind.LT)
            skipAngleBrackets()

        skipOptionalPrimaryConstructor(classScope, classSuppressed)

        if (tokens.kind == TokenKind.COLON) {
            tokens.advance()
            skipSuperTypeList(classSuppressed)
        }

        if (tokens.kind == TokenKind.KW_WHERE) {
            tokens.advance()
            skipWhereClause()
        }
    }

    /**
     * Inspects an optional primary constructor parameter list after any modifiers/annotations.
     *
     * @param classScope Qualified scope of the owning class.
     * @param classSuppressed True when the class is `@Suppress`-annotated.
     */
    private fun skipOptionalPrimaryConstructor(classScope: List<String>, classSuppressed: Boolean) {
        if (tokens.kind == TokenKind.LPAREN) {
            inspectPrimaryConstructorParams(classScope, classSuppressed)
            return
        }
        if (tokens.hadNewlineBefore)
            return

        while (isConstructorModifierToken()) {
            if (tokens.hadNewlineBefore)
                return
            if (tokens.kind == TokenKind.AT)
                skipAnnotation()
            else
                tokens.advance()
        }
        if (tokens.kind == TokenKind.KW_CONSTRUCTOR) {
            tokens.advance()
            if (tokens.kind == TokenKind.LPAREN)
                inspectPrimaryConstructorParams(classScope, classSuppressed)
        }
    }

    /**
     * Returns whether the current token can precede `constructor` in a primary constructor header.
     *
     * @return True for `@` annotations or modifier words.
     */
    private fun isConstructorModifierToken(): Boolean =
        tokens.kind == TokenKind.AT ||
            (tokens.kind == TokenKind.IDENTIFIER && isModifierWord(tokens.text))

    /**
     * Scans primary constructor parameters for forbidden KDoc, DTO `= null` defaults, and calls.
     *
     * @param classScope Qualified scope of the owning class.
     * @param classSuppressed True when the owning class is `@Suppress`-annotated.
     */
    private fun inspectPrimaryConstructorParams(classScope: List<String>, classSuppressed: Boolean) {
        if (tokens.kind != TokenKind.LPAREN)
            return
        tokens.advance()
        while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.RPAREN) {
            val before = tokens.tokenIndex
            parsePrimaryConstructorParam(classScope, classSuppressed)
            if (tokens.kind == TokenKind.COMMA)
                tokens.advance()
            else if (tokens.tokenIndex == before)
                tokens.advance()
        }
        if (tokens.kind == TokenKind.RPAREN)
            tokens.advance()
    }

    /**
     * Parses a single primary constructor parameter, enforcing KDoc and DTO nullable default rules.
     *
     * @param classScope Qualified scope of the owning class.
     * @param classSuppressed True when the owning class is `@Suppress`-annotated.
     */
    private fun parsePrimaryConstructorParam(classScope: List<String>, classSuppressed: Boolean) {
        var paramStartToken = -1
        var paramSuppressed = classSuppressed
        var isProperty = false
        var isValProperty = false
        var isOverridable = false
        var lastName: String? = null
        var paramLine = tokens.line

        while (isParamHeaderToken()) {
            if (paramStartToken < 0)
                paramStartToken = tokens.tokenIndex
            when (tokens.kind) {
                TokenKind.AT -> {
                    paramSuppressed = paramSuppressed || skipAnnotationAndCaptureSuppress()
                    lastName = null
                }
                TokenKind.KW_VAL -> {
                    isProperty = true
                    isValProperty = true
                    lastName = null
                    tokens.advance()
                }
                TokenKind.KW_VAR -> {
                    isProperty = true
                    isValProperty = false
                    lastName = null
                    tokens.advance()
                }
                else -> {
                    isOverridable = isOverridable || (!isProperty && isOverridableParamModifier())
                    lastName = tokens.text
                    paramLine = tokens.line
                    tokens.advance()
                }
            }
        }

        recordImmutableConstructorParam(isValProperty, isOverridable, lastName)
        checkConstructorPropertyKDoc(classScope, lastName, paramLine, paramStartToken, isProperty, paramSuppressed)

        var isNullableType = false
        if (tokens.kind == TokenKind.COLON) {
            tokens.advance()
            isNullableType = skipConstructorParamType()
        }
        if (tokens.kind == TokenKind.EQ) {
            tokens.advance()
            checkDtoConstructorNullableDefault(lastName, isProperty, isNullableType, paramSuppressed)
            skipConstructorParamDefault()
        }
    }

    /**
     * Registers a non-overridable primary constructor `val` parameter in the current container.
     *
     * @param isValProperty True when the parameter is a `val` property.
     * @param isOverridable True when marked `open`, `abstract`, or `override`.
     * @param paramName Parameter identifier, or null when absent.
     */
    private fun recordImmutableConstructorParam(
        isValProperty: Boolean,
        isOverridable: Boolean,
        paramName: String?
    ) {
        if (!isValProperty || isOverridable || paramName == null)
            return
        if (containerStack.isNotEmpty())
            containerStack[containerStack.lastIndex].immutableValNames.add(paramName)
    }

    /**
     * Returns whether the current token belongs to the header/modifiers/name of a parameter.
     *
     * @return True for `@`, `val`, `var`, or identifiers.
     */
    private fun isParamHeaderToken(): Boolean =
        tokens.kind == TokenKind.AT ||
            tokens.kind == TokenKind.KW_VAL ||
            tokens.kind == TokenKind.KW_VAR ||
            tokens.kind == TokenKind.IDENTIFIER

    /**
     * Returns whether the current identifier modifier marks a constructor property overridable.
     *
     * @return True for `override`, `open`, or `abstract`.
     */
    private fun isOverridableParamModifier(): Boolean =
        tokens.textEquals("override") ||
            tokens.textEquals("open") ||
            tokens.textEquals("abstract")

    /**
     * Emits a forbidden-KDoc violation when a primary constructor `val`/`var` property has KDoc.
     *
     * @param classScope Qualified scope of the owning class.
     * @param paramName Parameter identifier, or null if absent.
     * @param paramLine One-based line number of the parameter name.
     * @param paramStartToken Starting token index of the parameter declaration.
     * @param isProperty True when declared with `val` or `var`.
     * @param paramSuppressed True when `@Suppress` applies to the parameter or class.
     */
    private fun checkConstructorPropertyKDoc(
        classScope: List<String>,
        paramName: String?,
        paramLine: Int,
        paramStartToken: Int,
        isProperty: Boolean,
        paramSuppressed: Boolean
    ) {
        if (!isProperty || paramName == null || paramSuppressed)
            return
        if (!kdocOptions.enabled || !kdocOptions.forbidOnProperties)
            return
        if (tokens.kdocBuffer?.isAttachedTo(paramStartToken) == true) {
            collector.addKDoc(
                KDocViolation(
                    displayPath,
                    qualify(classScope, paramName),
                    paramLine,
                    KDocBuffer.FORBIDDEN_CONSTRUCTOR_PROPERTY_KDOC
                )
            )
        }
    }

    /**
     * Skips a primary constructor parameter type annotation and reports whether it is nullable.
     *
     * @return True when the top-level type ends with `?`.
     */
    private fun skipConstructorParamType(): Boolean {
        var lastWasQuestion = false
        while (tokens.kind != TokenKind.EOF) {
            when (tokens.kind) {
                TokenKind.EQ, TokenKind.COMMA, TokenKind.RPAREN -> return lastWasQuestion
                TokenKind.LPAREN -> {
                    skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                    lastWasQuestion = false
                }
                TokenKind.LT -> {
                    skipAngleBrackets()
                    lastWasQuestion = false
                }
                TokenKind.LBRACKET -> {
                    skipBalanced(TokenKind.LBRACKET, TokenKind.RBRACKET)
                    lastWasQuestion = false
                }
                TokenKind.AT -> skipAnnotation()
                TokenKind.QUESTION -> {
                    tokens.advance()
                    lastWasQuestion = true
                }
                else -> {
                    tokens.advance()
                    lastWasQuestion = false
                }
            }
        }
        return lastWasQuestion
    }

    /**
     * Reports a `dto-nullable-default` violation when a nullable DTO property defaults to `= null`.
     *
     * @param paramName Declared parameter name.
     * @param isProperty True when declared with `val` or `var`.
     * @param isNullableType True when the parameter type is nullable at top level.
     * @param paramSuppressed True when `@Suppress` applies.
     */
    private fun checkDtoConstructorNullableDefault(
        paramName: String?,
        isProperty: Boolean,
        isNullableType: Boolean,
        paramSuppressed: Boolean
    ) {
        if (tokens.kind != TokenKind.IDENTIFIER || !tokens.textEquals("null"))
            return
        val nullLine = tokens.line
        tokens.advance()
        val isSimpleNull = tokens.kind == TokenKind.COMMA || tokens.kind == TokenKind.RPAREN
        if (!isSimpleNull || !isProperty || !isNullableType)
            return
        if (isDtoNullableDefaultRuleActive(paramSuppressed)) {
            collector.addConvention(
                "dto-nullable-default",
                nullLine,
                "Nullable DTO property '${paramName ?: "<property>"}' must not declare '= null' default."
            )
        }
    }

    /**
     * Skips remaining tokens of a primary constructor default expression while tracking calls.
     */
    private fun skipConstructorParamDefault() {
        var prevKind: TokenKind? = null
        while (tokens.kind != TokenKind.EOF) {
            val current = tokens.kind
            if (current == TokenKind.COMMA || current == TokenKind.RPAREN)
                return
            prevKind = stepDefaultToken(current, prevKind)
        }
    }

    /**
     * Consumes one token or balanced group inside a primary constructor default expression.
     *
     * @param current Current [TokenKind].
     * @param prevKind Immediately preceding [TokenKind].
     * @return Normalized trailing [TokenKind] for callable-site detection.
     */
    private fun stepDefaultToken(current: TokenKind, prevKind: TokenKind?): TokenKind {
        when (current) {
            TokenKind.LPAREN -> {
                skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                return TokenKind.RPAREN
            }
            TokenKind.LBRACE -> {
                skipBalanced(TokenKind.LBRACE, TokenKind.RBRACE)
                return TokenKind.RBRACE
            }
            TokenKind.LBRACKET -> {
                skipBalanced(TokenKind.LBRACKET, TokenKind.RBRACKET)
                return TokenKind.RBRACKET
            }
            TokenKind.IDENTIFIER -> {
                if (functionTracker != null)
                    recordBalancedIdentifierIfCallable(prevKind)
                else
                    tokens.advance()
                return TokenKind.IDENTIFIER
            }
            else -> {
                tokens.advance()
                return current
            }
        }
    }

    /**
     * Skips a container's `: SuperType(...)` list and analyzes any `by` delegation expression.
     *
     * @param suppressed True when the container is `@Suppress`-annotated.
     */
    private fun skipSuperTypeList(suppressed: Boolean) {
        var expectType = true
        while (tokens.kind != TokenKind.EOF) {
            if (isSuperTypeTerminator(expectType))
                return
            val nextExpect = stepSuperTypeToken(expectType, suppressed) ?: return
            expectType = nextExpect
        }
    }

    /**
     * Returns whether the supertype list has ended before the current token.
     *
     * @param expectType True when another type name or separator is expected.
     * @return True when the supertype list terminates here.
     */
    private fun isSuperTypeTerminator(expectType: Boolean): Boolean {
        val kind = tokens.kind
        if (kind == TokenKind.LBRACE || kind == TokenKind.KW_WHERE)
            return true
        if (kind == TokenKind.RBRACE || kind == TokenKind.SEMICOLON)
            return true
        return tokens.hadNewlineBefore && !expectType && kind != TokenKind.COMMA
    }

    /**
     * Advances one token or type argument group inside a supertype list.
     *
     * @param expectType True when a type name is expected next.
     * @param suppressed True when the container is `@Suppress`-annotated.
     * @return Updated `expectType` state, or null if the supertype list ended.
     */
    private fun stepSuperTypeToken(expectType: Boolean, suppressed: Boolean): Boolean? =
        when (tokens.kind) {
            TokenKind.COMMA, TokenKind.DOT -> {
                tokens.advance()
                true
            }
            TokenKind.KW_BY -> {
                tokens.advance()
                createScorer(functionName = null, suppressed = suppressed)
                    .skipSingleExpression(stopAtAccessor = false)
                false
            }
            TokenKind.LPAREN -> {
                skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                false
            }
            TokenKind.LT -> {
                skipAngleBrackets()
                false
            }
            TokenKind.IDENTIFIER -> stepSuperTypeIdentifier(expectType)
            else -> null
        }

    /**
     * Consumes a supertype identifier when expected, or terminates the supertype list.
     *
     * @param expectType True when an identifier is valid at this position.
     * @return `false` if consumed, or null if unexpected.
     */
    private fun stepSuperTypeIdentifier(expectType: Boolean): Boolean? {
        if (!expectType)
            return null
        tokens.advance()
        return false
    }

    /**
     * Skips generic type constraints inside a `where` clause up to `{`, `}`, or `;`.
     */
    private fun skipWhereClause() {
        while (tokens.kind != TokenKind.EOF) {
            if (isWhereTerminator(tokens.kind))
                return
            if (tokens.kind == TokenKind.LT)
                skipAngleBrackets()
            else
                tokens.advance()
        }
    }

    /**
     * Returns whether [kind] ends a `where` constraint clause.
     *
     * @param kind Current [TokenKind].
     * @return True for `{`, `}`, or `;`.
     */
    private fun isWhereTerminator(kind: TokenKind): Boolean =
        kind == TokenKind.LBRACE || kind == TokenKind.RBRACE || kind == TokenKind.SEMICOLON

    /**
     * Parses a `fun` declaration (or `fun interface`), checking KDoc, style, conventions, and complexity.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param orderState Enclosing block ordering state.
     */
    private fun parseMemberFunction(
        scope: List<String>,
        state: DeclarationState,
        orderState: BlockOrderState
    ) {
        val funLine = tokens.line
        val headerIndent = if (state.startIndent >= 0)
            state.startIndent
        else
            tokens.lineIndent
        tokens.advance()
        if (tokens.kind == TokenKind.KW_INTERFACE) {
            markDeclarationStartIfUnset(state)
            handleContainerDeclaration(scope, state, orderState, overrideLine = funLine)
            return
        }

        orderState.seenNonConstantMember = true
        orderState.seenNonNestedMember = true
        val fnName = readFunctionNameBeforeParams()
        val fnNameBacktick = lastFunctionNameWasBacktick
        val needsKDocCheck = shouldValidateKDoc(state, fnName)
        val hasAttachedKDoc = needsKDocCheck &&
            tokens.kdocBuffer?.isAttachedTo(state.startTokenIndex) == true
        if (hasAttachedKDoc)
            functionKDocSnapshot.copyFrom(tokens.kdocBuffer)
        val hasForbiddenSee = hasForbiddenAttachedSee(needsKDocCheck, state)

        paramNamesScratch.clear()
        if (tokens.kind == TokenKind.LPAREN) {
            if (hasAttachedKDoc)
                readParameterNames(paramNamesScratch)
            else
                skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
        }

        val qualifiedName = qualify(scope, fnName ?: "<anonymous>")
        inspectSignatureAfterParams(fnName)
        val bodyStart = signatureInfo.bodyStart
        val isUnitReturn = signatureInfo.isUnitReturn

        if (needsKDocCheck)
            validateFunctionKDoc(hasAttachedKDoc, qualifiedName, funLine, isUnitReturn)
        else if (hasForbiddenSee)
            collector.addKDoc(
                KDocViolation(displayPath, qualifiedName, funLine, KDocBuffer.FORBIDDEN_SEE_TAG)
            )

        checkFunctionConventionsAndStyle(scope, state, fnName, fnNameBacktick, qualifiedName, funLine)

        val hasBody = bodyStart == TokenKind.LBRACE || bodyStart == TokenKind.EQ
        if (fnName != null && isRegisterableFunction(hasBody, fnName, state))
            registerDeclaredFunction(qualifiedName, fnName, funLine, state.visibility)

        scoreMemberFunctionBody(bodyStart, fnName, qualifiedName, funLine, headerIndent, state.suppressed)
    }

    /**
     * Checks whether a function skipped by full KDoc validation still carries a forbidden `@see` tag.
     *
     * @param needsKDocCheck True when full KDoc validation already runs on this function.
     * @param state Pending declaration state.
     * @return True when [KDocBuffer.FORBIDDEN_SEE_TAG] should be reported.
     */
    private fun hasForbiddenAttachedSee(needsKDocCheck: Boolean, state: DeclarationState): Boolean {
        val enabled = !needsKDocCheck && kdocOptions.enabled && kdocOptions.forbidSee
        if (!enabled || state.suppressed)
            return false
        return tokens.kdocBuffer?.isAttachedTo(state.startTokenIndex) == true &&
            tokens.kdocBuffer.hasSee
    }

    /**
     * Returns whether a parsed function with [fnName] should be registered for unused-function checks.
     *
     * @param hasBody True when the function defines `{ ... }` or `= ...`.
     * @param fnName Function simple identifier.
     * @param state Pending declaration state.
     * @return True when [fnName] is eligible for unused-function reporting.
     */
    private fun isRegisterableFunction(
        hasBody: Boolean,
        fnName: String,
        state: DeclarationState
    ): Boolean =
        hasBody && !state.excludedFromUnused && fnName != "main"

    /**
     * Reads optional return type metadata and locates the start of the function body.
     *
     * @param fnName Function simple identifier (used to detect `main`).
     */
    private fun inspectSignatureAfterParams(fnName: String?) {
        signatureInfo.hasExplicitReturnType = false
        var explicitUnit = false
        if (tokens.kind == TokenKind.COLON) {
            signatureInfo.hasExplicitReturnType = true
            tokens.advance()
            explicitUnit = checkPlainUnitReturnType()
        }
        val bodyStart = seekFunctionBodyStart()
        signatureInfo.bodyStart = bodyStart
        signatureInfo.isExplicitUnitReturn = explicitUnit
        val implicitBlockUnit = !signatureInfo.hasExplicitReturnType && bodyStart != TokenKind.EQ
        signatureInfo.isUnitReturn = explicitUnit || implicitBlockUnit || fnName == "main"
    }

    /**
     * Detects whether the return type starting after `:` is plain `Unit` (not `Unit?` or functional).
     *
     * @return True when the explicit return type is `Unit`.
     */
    private fun checkPlainUnitReturnType(): Boolean {
        if (tokens.kind != TokenKind.IDENTIFIER || !tokens.textEquals("Unit"))
            return false
        tokens.advance()
        return tokens.kind != TokenKind.QUESTION &&
            tokens.kind != TokenKind.DOT &&
            tokens.kind != TokenKind.LT &&
            tokens.kind != TokenKind.ARROW
    }

    /**
     * Evaluates explicit return type, top-level internal visibility, and JUnit test conventions.
     *
     * @param scope Enclosing container names.
     * @param state Pending declaration state.
     * @param fnName Simple function name, or null.
     * @param fnNameBacktick True if [fnName] was backtick-quoted.
     * @param qualifiedName Scope-qualified function name.
     * @param funLine One-based line number of the `fun` keyword.
     */
    private fun checkFunctionConventionsAndStyle(
        scope: List<String>,
        state: DeclarationState,
        fnName: String?,
        fnNameBacktick: Boolean,
        qualifiedName: String,
        funLine: Int
    ) {
        if (isMissingExplicitReturnType(state)) {
            collector.addStyle(
                "explicit-return-type",
                funLine,
                "Function '$qualifiedName' must declare an explicit return type."
            )
        }
        if (isRedundantUnitReturnType(state.suppressed)) {
            collector.addStyle(
                "redundant-unit-return-type",
                funLine,
                "Function '$qualifiedName' must not declare an explicit ': Unit' return type; " +
                    "omit it and use a block body if needed."
            )
        }
        checkTopLevelInternalConvention(
            scope = scope,
            visibility = state.visibility,
            suppressed = state.suppressed,
            name = fnName ?: "<anonymous>",
            line = funLine
        )
        checkTestMethodConventions(state, fnNameBacktick, qualifiedName, funLine)
    }

    /**
     * Returns whether an expression-body function illegally omits an explicit return type.
     *
     * @param state Pending declaration state.
     * @return True when `explicit-return-type` violation should be emitted.
     */
    private fun isMissingExplicitReturnType(state: DeclarationState): Boolean {
        if (!styleOptions.enabled || !styleOptions.explicitReturnType || state.suppressed)
            return false
        if (state.hasAtTestAnnotation)
            return false
        return signatureInfo.bodyStart == TokenKind.EQ && !signatureInfo.hasExplicitReturnType
    }

    /**
     * Returns whether a function illegally declares an explicit `: Unit` return type.
     *
     * @param suppressed True when annotated with `@Suppress`.
     * @return True when `redundant-unit-return-type` violation should be emitted.
     */
    private fun isRedundantUnitReturnType(suppressed: Boolean): Boolean {
        if (!styleOptions.enabled || !styleOptions.redundantUnitReturnType || suppressed)
            return false
        return signatureInfo.isExplicitUnitReturn
    }

    /**
     * Verifies backticked names, `@DisplayName`, and return types on JUnit test methods.
     *
     * @param state Pending declaration state.
     * @param fnNameBacktick True when the test method name used backticks.
     * @param qualifiedName Scope-qualified function name.
     * @param funLine One-based line number of the `fun` keyword.
     */
    private fun checkTestMethodConventions(
        state: DeclarationState,
        fnNameBacktick: Boolean,
        qualifiedName: String,
        funLine: Int
    ) {
        if (!conventionOptions.enabled || !conventionOptions.isTestFile || state.suppressed)
            return
        if (!state.isTestMethodAnnotated)
            return
        if (conventionOptions.requireBacktickTestNames && !fnNameBacktick) {
            collector.addConvention(
                "test-backtick-name",
                funLine,
                "Test method '$qualifiedName' must use a backticked sentence name."
            )
        }
        if (conventionOptions.requireDisplayName && !state.hasDisplayName) {
            collector.addConvention(
                "test-display-name",
                funLine,
                "Test method '$qualifiedName' must be annotated with @DisplayName."
            )
        }
        if (shouldReportTestReturnType(state)) {
            collector.addConvention(
                "test-return-type",
                funLine,
                "Test method '$qualifiedName' annotated with @Test must not declare a return type."
            )
        }
    }

    /**
     * Returns whether a `@Test` method illegally declares a return type under conventions.
     *
     * Avoids duplicating `redundant-unit-return-type` when the style check already reports `: Unit`.
     *
     * @param state Pending declaration state.
     * @return True when `test-return-type` violation should be emitted.
     */
    private fun shouldReportTestReturnType(state: DeclarationState): Boolean {
        if (!conventionOptions.forbidTestReturnType ||
            !state.hasAtTestAnnotation ||
            !signatureInfo.hasExplicitReturnType
        )
            return false
        return !signatureInfo.isExplicitUnitReturn ||
            !styleOptions.enabled ||
            !styleOptions.redundantUnitReturnType
    }

    /**
     * Checks expression-body newline placement and scores the body of a function declaration.
     *
     * @param bodyStart Opening token kind (`{`, `=`, or `EOF` for bodyless contracts).
     * @param fnName Function simple identifier for recursion checks.
     * @param qualifiedName Scope-qualified function name.
     * @param funLine One-based line number of the `fun` keyword.
     * @param headerIndent Leading indentation of the declaration header.
     * @param suppressed True when annotated with `@Suppress`.
     */
    private fun scoreMemberFunctionBody(
        bodyStart: TokenKind,
        fnName: String?,
        qualifiedName: String,
        funLine: Int,
        headerIndent: Int,
        suppressed: Boolean
    ) {
        val increments = when (bodyStart) {
            TokenKind.LBRACE -> scoreFunctionBody(
                functionName = fnName,
                isBlock = true,
                suppressed = suppressed,
                baseIndent = minOf(headerIndent, tokens.lineIndent)
            )
            TokenKind.EQ -> {
                val eqLine = tokens.line
                tokens.advance()
                if (isExpressionBodySameLineViolation(eqLine, suppressed)) {
                    collector.addStyle(
                        "expression-body-newline",
                        eqLine,
                        "Expression body of '$qualifiedName' must start on the line following '='."
                    )
                }
                scoreFunctionBody(fnName, isBlock = false, suppressed = suppressed)
            }
            else -> return
        }
        if (scoreComplexity)
            recordQualifiedReport(qualifiedName, funLine, increments)
    }

    /**
     * Checks whether an expression body starts on the same line as `=`.
     *
     * @param eqLine One-based line number of `=`.
     * @param suppressed True when annotated with `@Suppress`.
     * @return True when an `expression-body-newline` violation applies.
     */
    private fun isExpressionBodySameLineViolation(eqLine: Int, suppressed: Boolean): Boolean {
        if (!styleOptions.enabled || !styleOptions.expressionBodyNewLine || suppressed)
            return false
        return tokens.kind != TokenKind.EOF && tokens.line == eqLine
    }

    /**
     * Validates attached KDoc completeness for a function against [kdocOptions].
     *
     * @param hasAttachedKDoc True when a KDoc block directly precedes the declaration.
     * @param qualifiedName Scope-qualified function name.
     * @param funLine One-based line number of the `fun` keyword.
     * @param isUnitReturn True when the function returns `Unit`.
     */
    private fun validateFunctionKDoc(
        hasAttachedKDoc: Boolean,
        qualifiedName: String,
        funLine: Int,
        isUnitReturn: Boolean
    ) {
        if (!hasAttachedKDoc) {
            collector.addKDoc(KDocViolation(displayPath, qualifiedName, funLine, KDocBuffer.MISSING_KDOC))
            return
        }
        val violation = functionKDocSnapshot.validate(
            path = displayPath,
            qualifiedName = qualifiedName,
            line = funLine,
            parameterNames = paramNamesScratch,
            options = kdocOptions,
            isUnitReturn = isUnitReturn
        )
        if (violation != null)
            collector.addKDoc(violation)
    }

    /**
     * Determines whether KDoc completeness checks apply to a function declaration.
     *
     * @param state Pending declaration state.
     * @param fnName Simple function name, or null.
     * @return True when the function must carry complete KDoc.
     */
    private fun shouldValidateKDoc(state: DeclarationState, fnName: String?): Boolean {
        if (!kdocOptions.enabled || fnName == null)
            return false
        if (state.isOverride || state.isTestAnnotated || state.suppressed)
            return false
        if (state.visibility == "private" && !kdocOptions.includePrivate)
            return false
        return true
    }

    /**
     * Reads top-level parameter identifiers from a function parameter list into [target].
     *
     * @param target Reusable list populated with declared parameter names.
     */
    private fun readParameterNames(target: MutableList<String>) {
        tokens.advance()
        val state = ParamReadState()
        while (tokens.kind != TokenKind.EOF && state.parenDepth > 0)
            stepParameterToken(state, target)
    }

    /**
     * Processes one token inside a function parameter list, tracking depth and callable refs.
     *
     * @param state Mutable parameter parsing state.
     * @param target Output list receiving parameter names.
     */
    private fun stepParameterToken(state: ParamReadState, target: MutableList<String>) {
        val current = tokens.kind
        if (current == TokenKind.LPAREN || current == TokenKind.RPAREN) {
            state.parenDepth += if (current == TokenKind.LPAREN)
                1
            else
                -1
            tokens.advance()
            state.prevKind = current
            return
        }
        val atTopLevel = state.parenDepth == 1 && state.angleDepth == 0 && state.bracketDepth == 0
        if (atTopLevel && stepTopLevelParamToken(current, state, target))
            return

        state.angleDepth = updateBracketDepth(current, TokenKind.LT, TokenKind.GT, state.angleDepth)
        state.bracketDepth = updateBracketDepth(
            current,
            TokenKind.LBRACKET,
            TokenKind.RBRACKET,
            state.bracketDepth
        )
        if (current == TokenKind.IDENTIFIER && functionTracker != null) {
            recordBalancedIdentifierIfCallable(state.prevKind)
            state.prevKind = TokenKind.IDENTIFIER
            return
        }
        tokens.advance()
        state.prevKind = current
    }

    /**
     * Handles top-level tokens inside a function parameter list (annotations, `:`, `=`, names).
     *
     * @param current Current [TokenKind].
     * @param state Mutable parameter parsing state.
     * @param target Output list receiving parameter names.
     * @return True when [current] was handled at top level.
     */
    private fun stepTopLevelParamToken(
        current: TokenKind,
        state: ParamReadState,
        target: MutableList<String>
    ): Boolean {
        when (current) {
            TokenKind.AT -> {
                skipAnnotation()
                state.prevKind = null
                return true
            }
            TokenKind.COMMA -> {
                state.inDefault = false
                state.expectingName = true
                tokens.advance()
                state.prevKind = current
                return true
            }
            TokenKind.COLON -> {
                state.expectingName = false
                tokens.advance()
                state.prevKind = current
                return true
            }
            TokenKind.EQ -> {
                state.inDefault = true
                state.expectingName = false
                tokens.advance()
                state.prevKind = current
                return true
            }
            TokenKind.IDENTIFIER -> return captureParamNameIfExpected(state, target)
            else -> return false
        }
    }

    /**
     * Captures a parameter name if expected and not a parameter modifier (`vararg`, etc.).
     *
     * @param state Mutable parameter parsing state.
     * @param target Output list receiving parameter names.
     * @return True when a parameter name was consumed.
     */
    private fun captureParamNameIfExpected(
        state: ParamReadState,
        target: MutableList<String>
    ): Boolean {
        if (!state.expectingName || state.inDefault || isParamModifier())
            return false
        target.add(tokens.text)
        state.expectingName = false
        tokens.advance()
        state.prevKind = TokenKind.IDENTIFIER
        return true
    }

    /**
     * Returns whether the current identifier is a Kotlin parameter modifier keyword.
     *
     * @return True for `vararg`, `noinline`, or `crossinline`.
     */
    private fun isParamModifier(): Boolean =
        tokens.textEquals("vararg") ||
            tokens.textEquals("noinline") ||
            tokens.textEquals("crossinline")

    /**
     * Updates a nested delimiter counter (`<...>` or `[...]`) on [open] or [close].
     *
     * @param current Current [TokenKind].
     * @param open Opening delimiter kind.
     * @param close Closing delimiter kind.
     * @param depth Current nesting depth.
     * @return Updated nesting depth.
     */
    private fun updateBracketDepth(
        current: TokenKind,
        open: TokenKind,
        close: TokenKind,
        depth: Int
    ): Int {
        if (current == open)
            return depth + 1
        if (current == close && depth > 0)
            return depth - 1
        return depth
    }

    /**
     * Registers a declared function with [functionTracker] for unused-function verification.
     *
     * @param qualifiedName Scope-qualified function name.
     * @param fnName Simple function identifier.
     * @param line One-based line number of the `fun` keyword.
     * @param visibility Visibility modifier (`public`, `internal`, `protected`, or `private`).
     */
    private fun registerDeclaredFunction(
        qualifiedName: String,
        fnName: String,
        line: Int,
        visibility: String
    ) {
        val tracker = functionTracker ?: return
        tracker.addDeclaration(
            DeclaredFunction(
                path = displayPath,
                qualifiedName = qualifiedName,
                simpleName = fnName,
                line = line,
                visibility = visibility,
                isPrivate = visibility == "private"
            )
        )
    }

    /**
     * Reads the simple function name (and tracks whether it used backticks) up to `(` or body start.
     *
     * @return Simple function identifier, or null for anonymous functions.
     */
    private fun readFunctionNameBeforeParams(): String? {
        if (tokens.kind == TokenKind.LT)
            skipAngleBrackets()

        lastFunctionNameWasBacktick = false
        var lastName: String? = null
        while (tokens.kind != TokenKind.EOF) {
            when (tokens.kind) {
                TokenKind.LPAREN,
                TokenKind.LBRACE,
                TokenKind.EQ,
                TokenKind.SEMICOLON,
                TokenKind.RBRACE -> return lastName
                TokenKind.LT -> skipAngleBrackets()
                TokenKind.IDENTIFIER -> {
                    lastName = tokens.text
                    lastFunctionNameWasBacktick = tokens.isBacktickIdentifier
                    tokens.advance()
                }
                else -> {
                    if (isSoftKeywordToken(tokens.kind)) {
                        lastName = tokens.text
                        lastFunctionNameWasBacktick = false
                    }
                    tokens.advance()
                }
            }
        }
        return lastName
    }

    /**
     * Advances past return types, annotations, and `where` clauses to the function body delimiter.
     *
     * @return [TokenKind.LBRACE], [TokenKind.EQ], or [TokenKind.EOF] when bodyless.
     */
    private fun seekFunctionBodyStart(): TokenKind {
        while (tokens.kind != TokenKind.EOF) {
            when (tokens.kind) {
                TokenKind.LBRACE -> return TokenKind.LBRACE
                TokenKind.EQ -> return TokenKind.EQ
                TokenKind.SEMICOLON, TokenKind.RBRACE -> return TokenKind.EOF
                TokenKind.LPAREN -> skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                TokenKind.LT -> skipAngleBrackets()
                TokenKind.AT -> {
                    if (tokens.hadNewlineBefore)
                        return TokenKind.EOF
                    skipAnnotation()
                }
                else -> {
                    if (isSignatureDeclarationStopToken(tokens.kind))
                        return TokenKind.EOF
                    tokens.advance()
                }
            }
        }
        return TokenKind.EOF
    }

    /**
     * Returns whether [kind] starts a new declaration on a new line, ending a bodyless signature.
     *
     * @param kind Current [TokenKind].
     * @return True when [kind] introduces a following declaration after a newline.
     */
    private fun isSignatureDeclarationStopToken(kind: TokenKind): Boolean {
        if (!tokens.hadNewlineBefore)
            return false
        return when (kind) {
            TokenKind.KW_FUN,
            TokenKind.KW_VAL,
            TokenKind.KW_VAR,
            TokenKind.KW_CLASS,
            TokenKind.KW_INTERFACE,
            TokenKind.KW_OBJECT,
            TokenKind.KW_CONSTRUCTOR,
            TokenKind.KW_INIT,
            TokenKind.KW_ENUM,
            TokenKind.KW_COMPANION,
            TokenKind.KW_TYPEALIAS -> true
            else -> false
        }
    }

    /**
     * Parses a property name, optional type annotation, and initializer/delegate expression.
     *
     * @param suppressed True when `@Suppress` applies to the property.
     * @return Parsed property identifier.
     */
    private fun parseProperty(suppressed: Boolean): String {
        lastPropNullableDefaultNull = false
        tokens.advance()
        if (tokens.kind == TokenKind.LT)
            skipAngleBrackets()

        val propName = readPropertyName()
        lastPropNullableDefaultNull = skipPropertyTypeAndInitializer(suppressed)
        return propName
    }

    /**
     * Reads the simple name (or destructuring placeholder) of a `val`/`var` declaration.
     *
     * @return Declared property identifier.
     */
    private fun readPropertyName(): String {
        if (tokens.kind == TokenKind.LPAREN) {
            skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
            return "(destructured)"
        }
        var lastName: String? = null
        while (tokens.kind != TokenKind.EOF) {
            when (tokens.kind) {
                TokenKind.COLON, TokenKind.EQ, TokenKind.KW_BY,
                TokenKind.SEMICOLON, TokenKind.RBRACE -> return lastName ?: "<property>"
                TokenKind.LT -> skipAngleBrackets()
                TokenKind.LPAREN -> {
                    if (tokens.hadNewlineBefore)
                        return lastName ?: "<property>"
                    skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                }
                TokenKind.IDENTIFIER -> {
                    if (tokens.hadNewlineBefore && lastName != null)
                        return lastName
                    lastName = tokens.text
                    tokens.advance()
                }
                TokenKind.DOT -> tokens.advance()
                else -> {
                    if (tokens.hadNewlineBefore && lastName != null)
                        return lastName
                    tokens.advance()
                }
            }
        }
        return lastName ?: "<property>"
    }

    /**
     * Skips a property's optional `: Type` and `= init` / `by delegate` and detects nullable `= null`.
     *
     * @param suppressed True when `@Suppress` applies to the property.
     * @return True when the property has a nullable top-level type initialized directly to `null`.
     */
    private fun skipPropertyTypeAndInitializer(suppressed: Boolean): Boolean {
        var isNullableType = false
        if (tokens.kind == TokenKind.COLON) {
            tokens.advance()
            isNullableType = skipTypeReference()
        }
        var initializedToNull = false
        lastPropHasInitializer = tokens.kind == TokenKind.EQ || tokens.kind == TokenKind.KW_BY
        if (lastPropHasInitializer) {
            val isEq = tokens.kind == TokenKind.EQ
            tokens.advance()
            if (isEq && tokens.kind == TokenKind.IDENTIFIER && tokens.textEquals("null")) {
                tokens.advance()
                initializedToNull = isSimpleInitializerEnd()
            }
            if (!initializedToNull)
                skipPropertyInitializerExpression(suppressed)
        }
        if (tokens.kind == TokenKind.SEMICOLON)
            tokens.advance()
        return isNullableType && initializedToNull
    }

    /**
     * Checks whether the token after `= null` cleanly ends the property initializer.
     *
     * @return True when no member access or operator continues the `null` literal.
     */
    private fun isSimpleInitializerEnd(): Boolean {
        val k = tokens.kind
        if (k == TokenKind.EOF || k == TokenKind.RBRACE || k == TokenKind.SEMICOLON)
            return true
        if (!tokens.hadNewlineBefore)
            return false
        return k != TokenKind.DOT &&
            k != TokenKind.SAFE_DOT &&
            k != TokenKind.DOUBLE_COLON &&
            k != TokenKind.OPERATOR
    }

    /**
     * Skips a Kotlin type reference while tracking whether its top-level form ends with `?`.
     *
     * @return True when the top-level type reference is nullable (`?`).
     */
    private fun skipTypeReference(): Boolean {
        var expectMore = true
        var lastTopLevelIsQuestion = false
        while (tokens.kind != TokenKind.EOF) {
            if (tokens.hadNewlineBefore && !expectMore && !isTypeContinuation(tokens.kind))
                return lastTopLevelIsQuestion
            when (tokens.kind) {
                TokenKind.EQ, TokenKind.KW_BY, TokenKind.SEMICOLON, TokenKind.RBRACE ->
                    return lastTopLevelIsQuestion
                TokenKind.LPAREN -> {
                    skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                    expectMore = false
                    lastTopLevelIsQuestion = false
                }
                TokenKind.LT -> {
                    skipAngleBrackets()
                    expectMore = false
                    lastTopLevelIsQuestion = false
                }
                TokenKind.DOT, TokenKind.ARROW -> {
                    tokens.advance()
                    expectMore = true
                    lastTopLevelIsQuestion = false
                }
                TokenKind.AT -> {
                    if (!expectMore)
                        return lastTopLevelIsQuestion
                    skipAnnotation()
                }
                TokenKind.IDENTIFIER -> {
                    if (!expectMore)
                        return lastTopLevelIsQuestion
                    tokens.advance()
                    expectMore = false
                    lastTopLevelIsQuestion = false
                }
                TokenKind.QUESTION -> {
                    tokens.advance()
                    expectMore = false
                    lastTopLevelIsQuestion = true
                }
                TokenKind.LITERAL, TokenKind.DOUBLE_BANG, TokenKind.OPERATOR -> {
                    tokens.advance()
                    expectMore = false
                    lastTopLevelIsQuestion = false
                }
                else -> return lastTopLevelIsQuestion
            }
        }
        return lastTopLevelIsQuestion
    }

    /**
     * Returns whether [kind] continues a multiline type reference (`->` or `.`).
     *
     * @param kind Current [TokenKind].
     * @return True for `.` or `->`.
     */
    private fun isTypeContinuation(kind: TokenKind): Boolean =
        kind == TokenKind.DOT || kind == TokenKind.ARROW

    /**
     * Skips a property initializer expression while running style and MockK checks unless [suppressed].
     *
     * @param suppressed True when `@Suppress` applies to the property.
     */
    private fun skipPropertyInitializerExpression(suppressed: Boolean) {
        createScorer(functionName = null, suppressed = suppressed)
            .skipSingleExpression(stopAtAccessor = true)
    }

    /**
     * Parses a property `get` or `set` accessor, checking expression-body layout and complexity.
     *
     * @param scope Enclosing container names.
     * @param propName Owning property identifier.
     * @param suppressed True when `@Suppress` applies to the accessor or property.
     * @param immutableEligible True when the property is a non-overridable uninitialized `val`.
     * @param accessorIndent Leading indentation of the accessor header.
     */
    private fun parsePropertyAccessor(
        scope: List<String>,
        propName: String,
        suppressed: Boolean,
        immutableEligible: Boolean,
        accessorIndent: Int
    ) {
        val accessorWord = tokens.text
        val accessorLine = tokens.line
        tokens.advance()
        if (tokens.kind != TokenKind.LPAREN)
            return
        skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)

        val bodyStart = seekFunctionBodyStart()
        if (bodyStart == TokenKind.LBRACE) {
            val increments = scoreFunctionBody(
                functionName = null,
                isBlock = true,
                suppressed = suppressed,
                baseIndent = minOf(accessorIndent, tokens.lineIndent)
            )
            if (scoreComplexity)
                recordReport(scope, "$propName.$accessorWord", accessorLine, increments)
        } else if (bodyStart == TokenKind.EQ) {
            val eqLine = tokens.line
            tokens.advance()
            if (isExpressionBodySameLineViolation(eqLine, suppressed)) {
                collector.addStyle(
                    "expression-body-newline",
                    eqLine,
                    "Expression body of '$propName.$accessorWord' must start on the line following '='."
                )
            }
            val increments = scoreAndInspectExpressionGetter(
                propName = propName,
                accessorWord = accessorWord,
                accessorLine = accessorLine,
                suppressed = suppressed,
                immutableEligible = immutableEligible
            )
            if (scoreComplexity)
                recordReport(scope, "$propName.$accessorWord", accessorLine, increments)
        }
    }

    /**
     * Scores an expression-body property accessor while checking `immutable-val-getter` if eligible.
     *
     * @param propName Owning property identifier.
     * @param accessorWord Accessor keyword (`get` or `set`).
     * @param accessorLine One-based line number of the accessor.
     * @param suppressed True when `@Suppress` applies to the property or accessor.
     * @param immutableEligible True when the property is a non-open, non-override `val` without initializer.
     * @return Complexity increments recorded in the getter expression.
     */
    private fun scoreAndInspectExpressionGetter(
        propName: String,
        accessorWord: String,
        accessorLine: Int,
        suppressed: Boolean,
        immutableEligible: Boolean
    ): List<Increment> {
        val container = resolveImmutableGetterTarget(accessorWord, suppressed, immutableEligible)
        if (container == null)
            return scoreFunctionBody(
                functionName = null,
                isBlock = false,
                stopAtAccessor = true,
                suppressed = suppressed
            )
        immutableGetterInspector.reset(container, tokens)
        tokens.extraTokenObserver = immutableGetterInspector
        val increments = try {
            scoreFunctionBody(
                functionName = null,
                isBlock = false,
                stopAtAccessor = true,
                suppressed = suppressed
            )
        } finally {
            tokens.extraTokenObserver = null
        }
        if (immutableGetterInspector.finish(tokens)) {
            collector.addStyle(
                "immutable-val-getter",
                accessorLine,
                "Property getter '$propName.get()' depends only on immutable properties; " +
                    "initialize '$propName' directly as a 'val' instead."
            )
            container.immutableValNames.add(propName)
        }
        return increments
    }

    /**
     * Returns the enclosing [ContainerValState] when `immutable-val-getter` applies to this accessor.
     *
     * @param accessorWord Accessor keyword (`get` or `set`).
     * @param suppressed True when `@Suppress` applies to the property or accessor.
     * @param immutableEligible True when the owning property is eligible for direct initialization.
     * @return Enclosing container state, or null when the check is not applicable.
     */
    private fun resolveImmutableGetterTarget(
        accessorWord: String,
        suppressed: Boolean,
        immutableEligible: Boolean
    ): ContainerValState? {
        if (accessorWord != "get" || !styleOptions.enabled || !styleOptions.immutableValGetter)
            return null
        if (suppressed || !immutableEligible || containerStack.isEmpty())
            return null
        val container = containerStack[containerStack.lastIndex]
        if (container.isInterface || container.isSerializable)
            return null
        return container
    }

    /**
     * Parses a secondary `constructor` delegation header and body block.
     *
     * @param scope Enclosing class scope.
     * @param suppressed True when `@Suppress` applies to the constructor.
     */
    private fun parseSecondaryConstructor(scope: List<String>, suppressed: Boolean) {
        val ctorLine = tokens.line
        val ctorIndent = tokens.lineIndent
        tokens.advance()
        if (tokens.kind == TokenKind.LPAREN)
            skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)

        if (tokens.kind == TokenKind.COLON) {
            tokens.advance()
            while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.LBRACE) {
                if (tokens.kind == TokenKind.LPAREN)
                    skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
                else if (tokens.hadNewlineBefore || tokens.kind == TokenKind.RBRACE)
                    return
                else
                    tokens.advance()
            }
        }

        if (tokens.kind == TokenKind.LBRACE) {
            val increments = scoreFunctionBody(
                functionName = null,
                isBlock = true,
                suppressed = suppressed,
                baseIndent = minOf(ctorIndent, tokens.lineIndent)
            )
            if (scoreComplexity)
                recordReport(scope, "<init>", ctorLine, increments)
        }
    }

    /**
     * Parses a class `init { ... }` block and records its cognitive complexity report.
     *
     * @param scope Enclosing class scope.
     * @param suppressed True when `@Suppress` applies to the initializer.
     */
    private fun parseClassInitializer(scope: List<String>, suppressed: Boolean) {
        val initLine = tokens.line
        val initIndent = tokens.lineIndent
        tokens.advance()
        if (tokens.kind == TokenKind.LBRACE) {
            val increments = scoreFunctionBody(
                functionName = null,
                isBlock = true,
                suppressed = suppressed,
                baseIndent = minOf(initIndent, tokens.lineIndent)
            )
            if (scoreComplexity)
                recordReport(scope, "init", initLine, increments)
        }
    }

    /**
     * Skips a `typealias` declaration and its aliased type reference.
     */
    private fun skipTypeAlias() {
        tokens.advance()
        while (tokens.kind != TokenKind.EOF && tokens.kind != TokenKind.EQ)
            tokens.advance()
        if (tokens.kind == TokenKind.EQ) {
            tokens.advance()
            skipTypeReference()
        }
    }

    /**
     * Consumes an annotation on an enum entry or constructor parameter and reports `@Suppress`.
     *
     * @return True when the skipped annotation was `@Suppress`.
     */
    private fun skipAnnotationAndCaptureSuppress(): Boolean {
        tokens.advance()
        if (tokens.kind == TokenKind.LBRACKET) {
            skipBalanced(TokenKind.LBRACKET, TokenKind.RBRACKET)
            return false
        }
        val annotationName = readAnnotationName(isTopLevel = false) ?: return false
        if (tokens.kind == TokenKind.LT)
            skipAngleBrackets()
        if (tokens.kind == TokenKind.LPAREN)
            skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
        return annotationName == "Suppress"
    }

    /**
     * Consumes an `@Annotation` (or `@[...]` use-site group) and records state on [state].
     *
     * @param state Optional declaration state updated with test, MockK, or suppress flags.
     * @param isTopLevel True at file top level so pre-import annotation identifiers are tracked.
     */
    private fun skipAnnotation(state: DeclarationState? = null, isTopLevel: Boolean = false) {
        tokens.advance()
        if (tokens.kind == TokenKind.LBRACKET) {
            skipBalanced(TokenKind.LBRACKET, TokenKind.RBRACKET)
            return
        }
        val annotationName = readAnnotationName(isTopLevel) ?: return
        applyAnnotationState(annotationName, state)
        if (tokens.kind == TokenKind.LT)
            skipAngleBrackets()
        if (tokens.kind == TokenKind.LPAREN)
            skipAnnotationArguments(annotationName, state, isTopLevel)
    }

    /**
     * Records entrypoint, JUnit test, `@Nested`, `@DisplayName`, and `@MockK` annotation flags.
     *
     * @param annotationName Simple name of the parsed annotation.
     * @param state Target declaration state, or null when skipping nested annotations.
     */
    private fun applyAnnotationState(annotationName: String, state: DeclarationState?) {
        if (state == null)
            return
        if (annotationName in ENTRYPOINT_ANNOTATIONS)
            state.excludedFromUnused = true
        if (annotationName in TEST_ANNOTATIONS)
            state.isTestAnnotated = true
        if (annotationName in TEST_METHOD_ANNOTATIONS)
            state.isTestMethodAnnotated = true
        if (annotationName == "Test")
            state.hasAtTestAnnotation = true
        if (annotationName == "Nested")
            state.isNestedTestAnnotated = true
        if (annotationName == "DisplayName")
            state.hasDisplayName = true
        if (annotationName == "Serializable")
            state.hasSerializableAnnotation = true
        if (annotationName in MOCKK_PROPERTY_ANNOTATIONS)
            state.hasMockKPropertyAnnotation = true
    }

    /**
     * Reads a qualified or use-site targeted annotation name and returns its final segment.
     *
     * @param isTopLevel True at file top level to record identifiers before `import` headers.
     * @return Simple annotation name, or null for bracketed `@use:[...]` lists.
     */
    private fun readAnnotationName(isTopLevel: Boolean): String? {
        var name = consumeAnnotationSegment(isTopLevel)
        while (tokens.kind == TokenKind.DOT || tokens.kind == TokenKind.COLON) {
            tokens.advance()
            if (tokens.kind == TokenKind.LBRACKET) {
                skipBalanced(TokenKind.LBRACKET, TokenKind.RBRACKET)
                return null
            }
            val next = consumeAnnotationSegment(isTopLevel)
            if (next.isNotEmpty())
                name = next
        }
        return name
    }

    /**
     * Consumes one identifier segment of an annotation name and optionally records it pre-import.
     *
     * @param isTopLevel True at file top level.
     * @return Identifier text, or empty string if the current token is not an identifier.
     */
    private fun consumeAnnotationSegment(isTopLevel: Boolean): String {
        if (tokens.kind != TokenKind.IDENTIFIER)
            return ""
        val segment = tokens.text
        if (isTopLevel && importTracker != null)
            addPreImportIdentifier(segment)
        tokens.advance()
        return segment
    }

    /**
     * Skips `( ... )` arguments of an annotation while inspecting `@Suppress` and `@ExtendWith`.
     *
     * @param annotationName Simple annotation name.
     * @param state Optional pending declaration state.
     * @param isTopLevel True at file top level.
     */
    private fun skipAnnotationArguments(
        annotationName: String,
        state: DeclarationState?,
        isTopLevel: Boolean
    ) {
        if (annotationName == "Suppress" && state != null) {
            state.excludedFromUnused = true
            state.suppressed = true
        }
        val trackPreImport = isTopLevel && importTracker != null
        val trackExtendWith = annotationName == "ExtendWith" && state != null
        if (!trackPreImport && !trackExtendWith) {
            skipBalanced(TokenKind.LPAREN, TokenKind.RPAREN)
            return
        }
        scanAnnotationArgumentTokens(state, trackPreImport, trackExtendWith)
    }

    /**
     * Scans tokens inside an annotation argument list to capture pre-import or `MockKExtension` refs.
     *
     * @param state Optional pending declaration state.
     * @param trackPreImport True when identifiers should be saved for deferred import usage.
     * @param trackExtendWith True when checking `@ExtendWith(...)` for `MockKExtension`.
     */
    private fun scanAnnotationArgumentTokens(
        state: DeclarationState?,
        trackPreImport: Boolean,
        trackExtendWith: Boolean
    ) {
        tokens.advance()
        var depth = 1
        while (tokens.kind != TokenKind.EOF && depth > 0) {
            when (tokens.kind) {
                TokenKind.LPAREN -> depth++
                TokenKind.RPAREN -> depth--
                TokenKind.IDENTIFIER ->
                    handleAnnotationArgumentIdentifier(state, trackPreImport, trackExtendWith)
                else -> {}
            }
            tokens.advance()
        }
    }

    /**
     * Processes an identifier inside annotation arguments for import usage and `MockKExtension`.
     *
     * @param state Optional pending declaration state.
     * @param trackPreImport True when recording pre-import identifiers.
     * @param trackExtendWith True when checking for `MockKExtension`.
     */
    private fun handleAnnotationArgumentIdentifier(
        state: DeclarationState?,
        trackPreImport: Boolean,
        trackExtendWith: Boolean
    ) {
        if (trackPreImport)
            addPreImportIdentifier(tokens.text)
        if (trackExtendWith && tokens.textEquals("MockKExtension"))
            state?.hasMockKExtension = true
    }

    /**
     * Skips a balanced delimited block from [open] to [close], recording callable references.
     *
     * @param open Opening delimiter [TokenKind].
     * @param close Matching closing delimiter [TokenKind].
     */
    private fun skipBalanced(open: TokenKind, close: TokenKind) {
        if (tokens.kind != open)
            return
        tokens.advance()
        var depth = 1
        var prevKind: TokenKind? = null
        while (tokens.kind != TokenKind.EOF && depth > 0) {
            when (val currentKind = tokens.kind) {
                open -> {
                    depth++
                    tokens.advance()
                    prevKind = currentKind
                }
                close -> {
                    depth--
                    tokens.advance()
                    prevKind = currentKind
                }
                TokenKind.IDENTIFIER -> {
                    if (functionTracker != null)
                        recordBalancedIdentifierIfCallable(prevKind)
                    else
                        tokens.advance()
                    prevKind = TokenKind.IDENTIFIER
                }
                else -> {
                    tokens.advance()
                    prevKind = currentKind
                }
            }
        }
    }

    /**
     * Advances past an identifier in a skipped group and records it if used as a callable site.
     *
     * @param prevKind Token kind immediately preceding the identifier.
     */
    private fun recordBalancedIdentifierIfCallable(prevKind: TokenKind?) {
        val copied = tokens.copyCurrentText(balancedScratch)
        val fallback = if (copied < 0)
            tokens.text
        else
            null
        tokens.advance()
        if (!isBalancedCallableSite(prevKind, tokens.kind))
            return
        val name = fallback ?: String(balancedScratch, 0, copied)
        functionTracker?.recordCall(name)
    }

    /**
     * Returns whether an identifier between [prevKind] and [nextKind] is a function call or ref.
     *
     * @param prevKind Token kind before the identifier.
     * @param nextKind Token kind after the identifier.
     * @return True for `::name`, `name(...)`, `name<...>`, or `name { ... }`.
     */
    private fun isBalancedCallableSite(prevKind: TokenKind?, nextKind: TokenKind): Boolean =
        prevKind == TokenKind.DOUBLE_COLON ||
            nextKind == TokenKind.LPAREN ||
            nextKind == TokenKind.LT ||
            nextKind == TokenKind.LBRACE

    /**
     * Skips balanced `<...>` generic type parameter or argument lists.
     */
    private fun skipAngleBrackets() {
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
     * Scores a `{ ... }` block or `= expr` function body and returns its complexity increments.
     *
     * @param functionName Function simple identifier for recursion checks, or null.
     * @param isBlock True when scoring a `{ ... }` block rather than an expression body.
     * @param stopAtAccessor True when scoring a property accessor expression body.
     * @param suppressed True when `@Suppress` applies to the enclosing declaration.
     * @param baseIndent Leading indentation of the declaration header.
     * @return Collected Sonar S3776 complexity [Increment] entries.
     */
    private fun scoreFunctionBody(
        functionName: String?,
        isBlock: Boolean,
        stopAtAccessor: Boolean = false,
        suppressed: Boolean = false,
        baseIndent: Int = tokens.lineIndent
    ): List<Increment> {
        val scorer = createScorer(functionName, suppressed)
        if (isBlock)
            scorer.scoreBlock(nesting = 0, baseIndent = baseIndent)
        else
            scorer.scoreExpression(
                nesting = 0,
                allowComma = false,
                stopAtAccessor = stopAtAccessor
            )
        return scorer.increments
    }

    /**
     * Creates a [BodyComplexityScorer] configured with the parser's style and convention options.
     *
     * @param functionName Enclosing function simple identifier, or null.
     * @param suppressed True when `@Suppress` applies to the enclosing declaration.
     * @return Configured [BodyComplexityScorer] instance.
     */
    private fun createScorer(functionName: String?, suppressed: Boolean): BodyComplexityScorer =
        BodyComplexityScorer(
            tokens = tokens,
            functionName = functionName,
            functionTracker = functionTracker,
            identScratch = balancedScratch,
            collector = collector,
            styleOptions = styleOptions,
            forbidLocalPropertyKDoc = kdocOptions.enabled && kdocOptions.forbidOnProperties,
            forbidDirectMockK = isDirectMockKCheckEnabled(),
            suppressed = suppressed,
            methodRefTracker = methodRefTracker
        )

    /**
     * Returns whether direct `mockk()` calls should be flagged inside expressions in this file.
     *
     * @return True in test execution files that are not `*Builder.kt` helpers.
     */
    private fun isDirectMockKCheckEnabled(): Boolean =
        conventionOptions.enabled &&
            conventionOptions.isTestFile &&
            conventionOptions.forbidDirectMockK &&
            !conventionOptions.isMockKBuilderFile

    /**
     * Records a [FunctionReport] qualified by [scope] and [name].
     *
     * @param scope Enclosing container names.
     * @param name Function or accessor simple name.
     * @param line One-based declaration line number.
     * @param increments Complexity increments recorded in the body.
     */
    private fun recordReport(
        scope: List<String>,
        name: String,
        line: Int,
        increments: List<Increment>
    ) {
        recordQualifiedReport(qualify(scope, name), line, increments)
    }

    /**
     * Appends a [FunctionReport] for [qualifiedName] to [reports].
     *
     * @param qualifiedName Fully qualified container-and-member name.
     * @param line One-based declaration line number.
     * @param increments Complexity increments recorded in the body.
     */
    private fun recordQualifiedReport(
        qualifiedName: String,
        line: Int,
        increments: List<Increment>
    ) {
        reports.add(
            FunctionReport(
                path = displayPath,
                name = qualifiedName,
                line = line,
                complexity = increments.sumOf(Increment::total),
                increments = increments
            )
        )
    }

    /**
     * Joins enclosing container [scope] segments with [name] using dot notation.
     *
     * @param scope Enclosing container names.
     * @param name Member simple name.
     * @return Qualified name string.
     */
    private fun qualify(scope: List<String>, name: String): String =
        when (scope.size) {
            0 -> name
            1 -> "${scope[0]}.$name"
            else -> "${scope.joinToString(".")}.$name"
        }
}
