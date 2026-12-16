package devtools.linter.conventions

import devtools.linter.ConventionViolation
import devtools.linter.ForbiddenPatternSpec
import devtools.linter.complexity.KotlinTokenStream
import devtools.linter.complexity.TokenKind
import java.io.StringReader

internal data class PatternStep(
    val kind: TokenKind,
    val text: String?
)

internal class CompiledForbiddenPattern(
    val spec: ForbiddenPatternSpec,
    val steps: Array<PatternStep>,
    val failure: IntArray
)

internal object ForbiddenPatternCompiler {
    /**
     * Tokenizes all configured [ForbiddenPatternSpec] entries once per lint run.
     *
     * @param specs Raw pattern specifications from the lint request.
     * @return Compiled token-sequence patterns with precomputed KMP failure tables.
     * @see [ForbiddenPatternSpec]
     */
    fun compileAll(specs: List<ForbiddenPatternSpec>): List<CompiledForbiddenPattern> {
        if (specs.isEmpty())
            return emptyList()
        val compiled = ArrayList<CompiledForbiddenPattern>(specs.size)
        for (spec in specs) {
            val pattern = compileSingle(spec)
            if (pattern != null)
                compiled.add(pattern)
        }
        return compiled
    }

    /**
     * Selects the compiled patterns whose path inclusion/exclusion filters match [displayPath].
     *
     * @param compiled Precompiled patterns for the current lint run.
     * @param displayPath Relative display path of the file being analyzed.
     * @return Subset of [compiled] active for [displayPath].
     * @see [TokenPatternMatcher]
     */
    fun filterForPath(
        compiled: List<CompiledForbiddenPattern>,
        displayPath: String
    ): List<CompiledForbiddenPattern> {
        if (compiled.isEmpty())
            return emptyList()
        var matched: ArrayList<CompiledForbiddenPattern>? = null
        for (pattern in compiled) {
            if (appliesToPath(pattern.spec, displayPath)) {
                val target = matched
                    ?: ArrayList<CompiledForbiddenPattern>(compiled.size)
                        .also { matched = it }
                target.add(pattern)
            }
        }
        return matched ?: emptyList()
    }

    /**
     * Compiles a single [ForbiddenPatternSpec] into a token sequence and KMP table.
     *
     * @param spec Raw pattern specification.
     * @return Compiled pattern, or null if [spec] contains no tokens.
     * @see [compileAll]
     */
    private fun compileSingle(spec: ForbiddenPatternSpec): CompiledForbiddenPattern? {
        val stream = KotlinTokenStream(StringReader(spec.pattern))
        val steps = ArrayList<PatternStep>(8)
        while (stream.kind != TokenKind.EOF) {
            val stepText = if (stream.kind == TokenKind.IDENTIFIER || stream.currentTextLength > 0)
                stream.text
            else
                null
            steps.add(PatternStep(stream.kind, stepText))
            stream.advance()
        }
        if (steps.isEmpty())
            return null
        val stepArray = steps.toTypedArray()
        return CompiledForbiddenPattern(spec, stepArray, buildFailureTable(stepArray))
    }

    /**
     * Computes the KMP prefix failure table for [steps].
     *
     * @param steps Token steps representing the pattern.
     * @return Precomputed failure transition indices.
     * @see [TokenPatternMatcher]
     */
    private fun buildFailureTable(steps: Array<PatternStep>): IntArray {
        val failure = IntArray(steps.size)
        var prefixLen = 0
        var index = 1
        while (index < steps.size) {
            if (steps[index] == steps[prefixLen]) {
                prefixLen++
                failure[index] = prefixLen
                index++
            } else if (prefixLen > 0) {
                prefixLen = failure[prefixLen - 1]
            } else {
                failure[index] = 0
                index++
            }
        }
        return failure
    }

    /**
     * Determines whether [spec] is active for [displayPath].
     *
     * @param spec Pattern specification with inclusion and exclusion prefixes.
     * @param displayPath Relative file display path.
     * @return True when [displayPath] matches [spec]'s path filters.
     * @see [filterForPath]
     */
    private fun appliesToPath(spec: ForbiddenPatternSpec, displayPath: String): Boolean {
        if (matchesAnyPrefix(displayPath, spec.excludePathPrefixes))
            return false
        if (spec.pathPrefixes.isEmpty())
            return true
        return matchesAnyPrefix(displayPath, spec.pathPrefixes)
    }

    /**
     * Checks whether [path] starts with any prefix in [prefixes].
     *
     * @param path Relative file display path.
     * @param prefixes Candidate path prefixes.
     * @return True when at least one prefix matches [path].
     * @see [appliesToPath]
     */
    private fun matchesAnyPrefix(path: String, prefixes: Set<String>): Boolean {
        for (prefix in prefixes) {
            if (path.startsWith(prefix))
                return true
        }
        return false
    }
}

internal class TokenPatternMatcher(
    private val displayPath: String,
    private val patterns: List<CompiledForbiddenPattern>
) {
    private val progress: IntArray = IntArray(patterns.size)
    private var collected: ArrayList<ConventionViolation>? = null

    /**
     * Advances all active KMP pattern automata against the current token in [tokens].
     *
     * @param tokens Token stream positioned on the newly read token.
     * @see [CompiledForbiddenPattern]
     */
    fun onToken(tokens: KotlinTokenStream) {
        for (index in patterns.indices)
            stepPattern(index, tokens)
    }

    /**
     * Returns all forbidden token-sequence violations observed in the file.
     *
     * @return Ordered list of [ConventionViolation] findings.
     * @see [ConventionViolation]
     */
    fun finish(): List<ConventionViolation> =
        collected ?: emptyList()

    /**
     * Advances the KMP automaton at [index] with the current token in [tokens].
     *
     * @param index Pattern index in [patterns].
     * @param tokens Token stream positioned on the current token.
     * @see [onToken]
     */
    private fun stepPattern(index: Int, tokens: KotlinTokenStream) {
        val pattern = patterns[index]
        val steps = pattern.steps
        var matched = progress[index]
        while (matched > 0 && !matchesStep(steps[matched], tokens))
            matched = pattern.failure[matched - 1]
        if (matchesStep(steps[matched], tokens))
            matched++
        if (matched == steps.size) {
            recordMatch(pattern.spec, tokens.line)
            matched = pattern.failure[matched - 1]
        }
        progress[index] = matched
    }

    /**
     * Compares [step] against the current token in [tokens] without allocating a [String].
     *
     * @param step Expected token step.
     * @param tokens Token stream positioned on the current token.
     * @return True when kind and optional text match.
     * @see [stepPattern]
     */
    private fun matchesStep(step: PatternStep, tokens: KotlinTokenStream): Boolean {
        if (tokens.kind != step.kind)
            return false
        val expected = step.text ?: return true
        return tokens.textEquals(expected)
    }

    /**
     * Appends a forbidden-pattern [ConventionViolation] at [line] for [spec].
     *
     * @param spec Matched pattern specification.
     * @param line One-based line number where the match completed.
     * @see [ConventionViolation]
     */
    private fun recordMatch(spec: ForbiddenPatternSpec, line: Int) {
        val target = collected
            ?: ArrayList<ConventionViolation>(2)
                .also { collected = it }
        target.add(ConventionViolation(displayPath, spec.id, line, spec.message))
    }
}
