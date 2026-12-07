package com.bankmanaging.app.data

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Defensive regular expression validator, bounded-cache compiler, and shared-budget
 * runtime matcher designed to prevent malformed-regex crashes and catastrophic backtracking (ReDoS)
 * while preserving legitimate Iranian bank SMS extraction patterns.
 */
object SafeRegex {

    const val MAX_PATTERN_LENGTH = 256
    const val MAX_QUANTIFIER_REPEAT = 64
    const val MAX_GROUP_DEPTH = 16

    const val MIN_TIMEOUT_MS = 1L
    const val MAX_TIMEOUT_MS = 250L
    const val DEFAULT_TIMEOUT_MS = 45L

    const val MIN_MAX_CHAR_READS = 1
    const val MAX_CHAR_READS_CAP = 500_000
    const val DEFAULT_MAX_CHAR_READS = 200_000
    const val MAX_SUBSEQUENCE_CREATIONS = 10_000

    private const val MAX_CACHED_PATTERNS = 64

    sealed class ValidationResult {
        data object Valid : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    private val patternCache = object : LinkedHashMap<String, Pattern>(MAX_CACHED_PATTERNS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pattern>?): Boolean {
            return size > MAX_CACHED_PATTERNS
        }
    }

    internal class RegexBudgetExceededException : RuntimeException("Regex evaluation budget exceeded")

    /**
     * Shared runtime execution budget across an entire regex evaluation, including all
     * [CharSequence.subSequence] slices created by [java.util.regex.Matcher].
     */
    internal class ExecutionBudget(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        val maxReads: Int = DEFAULT_MAX_CHAR_READS,
        val maxSubSequences: Int = MAX_SUBSEQUENCE_CREATIONS,
        private val nanoTimeProvider: () -> Long = System::nanoTime
    ) {
        init {
            require(timeoutMs in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
                "timeoutMs must be in $MIN_TIMEOUT_MS..$MAX_TIMEOUT_MS"
            }
            require(maxReads in MIN_MAX_CHAR_READS..MAX_CHAR_READS_CAP) {
                "maxReads must be in $MIN_MAX_CHAR_READS..$MAX_CHAR_READS_CAP"
            }
            require(maxSubSequences in 1..MAX_SUBSEQUENCE_CREATIONS) {
                "maxSubSequences must be in 1..$MAX_SUBSEQUENCE_CREATIONS"
            }
        }

        private val deadlineNanos: Long = nanoTimeProvider() + timeoutMs * 1_000_000L
        private var readCount: Int = 0
        private var subSequenceCount: Int = 0
        private var exceeded: Boolean = false

        val totalReads: Int get() = readCount
        val totalSubSequences: Int get() = subSequenceCount
        val isExceeded: Boolean get() = exceeded

        fun onCharRead() {
            readCount++
            if (readCount > maxReads) {
                exceeded = true
                throw RegexBudgetExceededException()
            }
            if (readCount == 1 || (readCount and 0x3F) == 0) {
                checkDeadline()
            }
        }

        fun onSubSequenceCreated() {
            subSequenceCount++
            if (subSequenceCount > maxSubSequences) {
                exceeded = true
                throw RegexBudgetExceededException()
            }
            checkDeadline()
        }

        fun checkDeadline() {
            if (nanoTimeProvider() > deadlineNanos) {
                exceeded = true
                throw RegexBudgetExceededException()
            }
        }
    }

    /**
     * Interruptible [CharSequence] wrapper backed by a shared [ExecutionBudget] so creating
     * subsequences can never reset the character-read counter or execution deadline.
     */
    internal class BoundedCharSequence(
        private val delegate: CharSequence,
        private val budget: ExecutionBudget
    ) : CharSequence {

        override val length: Int get() = delegate.length

        override fun get(index: Int): Char {
            budget.onCharRead()
            return delegate[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            budget.onSubSequenceCreated()
            return BoundedCharSequence(
                delegate = delegate.subSequence(startIndex, endIndex),
                budget = budget
            )
        }

        override fun toString(): String {
            budget.checkDeadline()
            return delegate.toString()
        }
    }

    /**
     * Validates a user-supplied custom regex for length, syntax, and catastrophic backtracking
     * constructs using a syntax-aware recursive-descent scanner before compiling with [Pattern].
     */
    fun validateCustomPattern(rawPattern: String): ValidationResult {
        val pattern = rawPattern.trim()
        if (pattern.isEmpty()) return ValidationResult.Valid
        if (pattern.length > MAX_PATTERN_LENGTH) {
            return ValidationResult.Invalid("Pattern exceeds maximum allowed length ($MAX_PATTERN_LENGTH)")
        }
        if (containsUnsafeReDoSConstructs(pattern)) {
            return ValidationResult.Invalid("Pattern contains unsafe nested quantifiers, alternations, or excessive repetitions")
        }
        return try {
            Pattern.compile(pattern)
            ValidationResult.Valid
        } catch (_: PatternSyntaxException) {
            ValidationResult.Invalid("Invalid regular expression syntax")
        } catch (_: IllegalArgumentException) {
            ValidationResult.Invalid("Invalid regular expression syntax")
        }
    }

    /**
     * Compiles (with bounded LRU caching) and executes a custom regex safely against [input]
     * with a strict shared step and time budget. Returns group 1 if present, otherwise the full
     * match, or null on mismatch, invalid syntax, or budget exhaustion.
     *
     * Throws [IllegalArgumentException] if [timeoutMs] or [maxCharReads] are outside allowed bounds.
     */
    fun findFirstGroupOrMatch(
        rawPattern: String,
        input: CharSequence,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxCharReads: Int = DEFAULT_MAX_CHAR_READS
    ): String? {
        require(timeoutMs in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            "timeoutMs must be in $MIN_TIMEOUT_MS..$MAX_TIMEOUT_MS"
        }
        require(maxCharReads in MIN_MAX_CHAR_READS..MAX_CHAR_READS_CAP) {
            "maxCharReads must be in $MIN_MAX_CHAR_READS..$MAX_CHAR_READS_CAP"
        }

        val patternStr = rawPattern.trim()
        if (patternStr.isEmpty()) return null
        if (validateCustomPattern(patternStr) !is ValidationResult.Valid) return null

        val compiled = getOrCompile(patternStr) ?: return null
        val budget = ExecutionBudget(timeoutMs = timeoutMs, maxReads = maxCharReads)
        return findFirstGroupOrMatchCompiled(compiled, input, budget)
    }

    internal fun findFirstGroupOrMatchCompiled(
        compiled: Pattern,
        input: CharSequence,
        budget: ExecutionBudget
    ): String? {
        val boundedInput = BoundedCharSequence(delegate = input, budget = budget)
        return try {
            val matcher = compiled.matcher(boundedInput)
            if (!matcher.find()) return null
            if (matcher.groupCount() >= 1) {
                matcher.group(1) ?: matcher.group(0)
            } else {
                matcher.group(0)
            }
        } catch (_: RegexBudgetExceededException) {
            null
        } catch (_: StackOverflowError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    internal fun clearCacheForTesting() {
        synchronized(patternCache) {
            patternCache.clear()
        }
    }

    internal fun cachedPatternCountForTesting(): Int {
        synchronized(patternCache) {
            return patternCache.size
        }
    }

    private fun getOrCompile(patternStr: String): Pattern? {
        synchronized(patternCache) {
            patternCache[patternStr]?.let { return it }
        }
        val compiled = try {
            Pattern.compile(patternStr)
        } catch (_: Exception) {
            return null
        }
        synchronized(patternCache) {
            patternCache[patternStr] = compiled
        }
        return compiled
    }

    /**
     * Syntax-aware static analyzer for ReDoS and unsafe regex constructs.
     *
     * Handles:
     * - Escaped literals (`\?`, `\+`, `\*`, `\\`, etc.) and `\Q...\E` quoted literal regions.
     * - Character classes (`[...]`, negated, leading `]`, escapes, nested Java intersections).
     * - Groups (`(...)`, `(?:...)`, `(?>...)`, lookarounds, named groups, inline flags).
     * - All quantifiers (`*`, `+`, `?`, `{n}`, `{n,}`, `{n,m}`) with greedy, lazy (`?`),
     *   and possessive (`+`) modifiers.
     *
     * Rejects:
     * - Nested variable quantifiers inside repeated groups (e.g. `(a?)+`, `(a*)+`, `(a+)+`,
     *   `([a-z]+)*`, `((ab)?)+`, `(?:\d{1,4})+`, `(.*)+`, `(\d*)+`, lazy/possessive variants).
     * - Alternations inside repeated groups (e.g. `(a|aa)+`, `(a|ab)*`, `(?:a|aa){2,5}`).
     * - Nullable repeated groups (e.g. `(?:|a)+`, `(?:)+`).
     * - Adjacent unbounded wildcards (`.*.*`, `.+.+`).
     * - Numbered (`\1`..`\9`) and named (`\k<name>`) backreferences.
     * - Excessive bounded quantifiers (> [MAX_QUANTIFIER_REPEAT]) and multiplicative fixed-repeat blowups.
     * - Unclosed groups/character classes, excessive nesting depth, or unrecognized constructs.
     */
    internal fun containsUnsafeReDoSConstructs(pattern: String): Boolean {
        val analyzer = RegexSafetyAnalyzer(pattern)
        return analyzer.isUnsafe()
    }

    private data class QuantifierSpec(
        val min: Int,
        val max: Int?, // null means unbounded
        val isExcessive: Boolean = false
    ) {
        val isVariable: Boolean get() = max == null || max != min
        val canRepeat: Boolean get() = max == null || max > 1
        val canBeZero: Boolean get() = min == 0
        val isUnbounded: Boolean get() = max == null
    }

    private data class NodeStats(
        val hasVariableQuantifier: Boolean = false,
        val hasAlternation: Boolean = false,
        val canMatchEmpty: Boolean = false,
        val isZeroWidth: Boolean = false,
        val isWildcardAtom: Boolean = false,
        val isUnboundedWildcard: Boolean = false,
        val maxFixedRepeatProduct: Int = 1,
        val isUnsafe: Boolean = false
    ) {
        companion object {
            val UNSAFE = NodeStats(isUnsafe = true)
            val EMPTY_SEQUENCE = NodeStats(canMatchEmpty = true, isZeroWidth = true)
            val SIMPLE_ATOM = NodeStats(canMatchEmpty = false)
            val ZERO_WIDTH_ATOM = NodeStats(canMatchEmpty = true, isZeroWidth = true)
            val WILDCARD_ATOM = NodeStats(canMatchEmpty = false, isWildcardAtom = true)
        }
    }

    private class RegexSafetyAnalyzer(private val pattern: String) {
        private var pos: Int = 0
        private val len: Int = pattern.length

        fun isUnsafe(): Boolean {
            val root = parseAlternation(depth = 0)
            if (root.isUnsafe) return true
            // Unmatched trailing ')' or unconsumed characters -> conservative reject
            return pos < len
        }

        private fun parseAlternation(depth: Int): NodeStats {
            if (depth > MAX_GROUP_DEPTH) return NodeStats.UNSAFE

            val firstBranch = parseSequence(depth)
            if (firstBranch.isUnsafe) return NodeStats.UNSAFE

            var hasAlt = firstBranch.hasAlternation
            var hasVarQuant = firstBranch.hasVariableQuantifier
            var canMatchEmpty = firstBranch.canMatchEmpty
            var isZeroWidth = firstBranch.isZeroWidth
            var maxFixed = firstBranch.maxFixedRepeatProduct

            while (pos < len && pattern[pos] == '|') {
                pos++ // consume '|'
                hasAlt = true
                val branch = parseSequence(depth)
                if (branch.isUnsafe) return NodeStats.UNSAFE
                hasVarQuant = hasVarQuant || branch.hasVariableQuantifier
                canMatchEmpty = canMatchEmpty || branch.canMatchEmpty
                isZeroWidth = isZeroWidth && branch.isZeroWidth
                if (branch.maxFixedRepeatProduct > maxFixed) {
                    maxFixed = branch.maxFixedRepeatProduct
                }
            }

            return NodeStats(
                hasVariableQuantifier = hasVarQuant,
                hasAlternation = hasAlt,
                canMatchEmpty = canMatchEmpty,
                isZeroWidth = isZeroWidth,
                maxFixedRepeatProduct = maxFixed,
                isUnsafe = false
            )
        }

        private fun parseSequence(depth: Int): NodeStats {
            var count = 0
            var hasVarQuant = false
            var hasAlt = false
            var allCanMatchEmpty = true
            var allZeroWidth = true
            var maxFixed = 1
            var prevWasUnboundedWildcard = false

            while (pos < len) {
                val ch = pattern[pos]
                if (ch == ')' || ch == '|') break

                // Bare quantifier without preceding atom is invalid syntax
                if (ch == '*' || ch == '+' || ch == '?') {
                    return NodeStats.UNSAFE
                }

                val atom = parseAtom(depth)
                if (atom.isUnsafe) return NodeStats.UNSAFE

                val quantified = parseOptionalQuantifier(atom)
                if (quantified.isUnsafe) return NodeStats.UNSAFE

                if (prevWasUnboundedWildcard && quantified.isUnboundedWildcard) {
                    return NodeStats.UNSAFE
                }
                prevWasUnboundedWildcard = quantified.isUnboundedWildcard

                count++
                hasVarQuant = hasVarQuant || quantified.hasVariableQuantifier
                hasAlt = hasAlt || quantified.hasAlternation
                allCanMatchEmpty = allCanMatchEmpty && quantified.canMatchEmpty
                allZeroWidth = allZeroWidth && quantified.isZeroWidth
                if (quantified.maxFixedRepeatProduct > maxFixed) {
                    maxFixed = quantified.maxFixedRepeatProduct
                }
            }

            if (count == 0) return NodeStats.EMPTY_SEQUENCE

            return NodeStats(
                hasVariableQuantifier = hasVarQuant,
                hasAlternation = hasAlt,
                canMatchEmpty = allCanMatchEmpty,
                isZeroWidth = allZeroWidth,
                maxFixedRepeatProduct = maxFixed,
                isUnsafe = false
            )
        }

        private fun parseAtom(depth: Int): NodeStats {
            val ch = pattern[pos]
            return when (ch) {
                '\\' -> parseEscape()
                '[' -> parseCharClass(nestDepth = 0)
                '(' -> parseGroup(depth)
                '.' -> {
                    pos++
                    NodeStats.WILDCARD_ATOM
                }
                '^', '$' -> {
                    pos++
                    NodeStats.ZERO_WIDTH_ATOM
                }
                '{' -> {
                    // Unescaped '{' at atom position is either malformed quantifier or invalid syntax
                    val probe = tryParseBraceQuantifier(pos)
                    if (probe != null) {
                        NodeStats.UNSAFE
                    } else {
                        pos++
                        NodeStats.SIMPLE_ATOM
                    }
                }
                else -> {
                    pos++
                    NodeStats.SIMPLE_ATOM
                }
            }
        }

        private fun parseEscape(): NodeStats {
            pos++ // consume '\'
            if (pos >= len) return NodeStats.UNSAFE

            val next = pattern[pos]
            // Numbered backreferences (\1..\9) can trigger exponential matching
            if (next in '1'..'9') {
                return NodeStats.UNSAFE
            }
            // Named backreference (\k<name>)
            if (next == 'k') {
                return NodeStats.UNSAFE
            }
            // Quoted literal region \Q ... \E
            if (next == 'Q') {
                pos++ // consume 'Q'
                val start = pos
                val endIdx = pattern.indexOf("\\E", pos)
                val literalLen = if (endIdx >= 0) {
                    pos = endIdx + 2
                    endIdx - start
                } else {
                    pos = len
                    len - start
                }
                return if (literalLen == 0) NodeStats.EMPTY_SEQUENCE else NodeStats.SIMPLE_ATOM
            }
            // Zero-width boundary / anchor escapes
            if (next == 'b' || next == 'B' || next == 'A' || next == 'G' || next == 'Z' || next == 'z') {
                pos++
                return NodeStats.ZERO_WIDTH_ATOM
            }
            // Unicode property classes \p{...} or \P{...}
            if ((next == 'p' || next == 'P') && pos + 1 < len && pattern[pos + 1] == '{') {
                val close = pattern.indexOf('}', pos + 2)
                if (close < 0) return NodeStats.UNSAFE
                pos = close + 1
                return NodeStats.SIMPLE_ATOM
            }
            // Hex escape \x{HHHH} or \xHH
            if (next == 'x') {
                pos++
                if (pos < len && pattern[pos] == '{') {
                    val close = pattern.indexOf('}', pos + 1)
                    if (close < 0) return NodeStats.UNSAFE
                    pos = close + 1
                } else {
                    pos = (pos + 2).coerceAtMost(len)
                }
                return NodeStats.SIMPLE_ATOM
            }
            // Unicode escape \uHHHH
            if (next == 'u') {
                pos = (pos + 5).coerceAtMost(len)
                return NodeStats.SIMPLE_ATOM
            }
            // Control char \cX
            if (next == 'c') {
                pos = (pos + 2).coerceAtMost(len)
                return NodeStats.SIMPLE_ATOM
            }

            // Standard escaped literal or shorthand (\?, \+, \*, \d, \s, \w, etc.)
            pos++
            return NodeStats.SIMPLE_ATOM
        }

        private fun parseCharClass(nestDepth: Int): NodeStats {
            if (nestDepth > MAX_GROUP_DEPTH) return NodeStats.UNSAFE
            pos++ // consume '['
            if (pos >= len) return NodeStats.UNSAFE

            if (pattern[pos] == '^') {
                pos++
            }
            // A ']' immediately after '[' or '[^' is a literal character inside the class
            if (pos < len && pattern[pos] == ']') {
                pos++
            }

            while (pos < len) {
                val ch = pattern[pos]
                when (ch) {
                    '\\' -> {
                        pos++
                        if (pos >= len) return NodeStats.UNSAFE
                        if (pattern[pos] == 'Q') {
                            pos++
                            val endIdx = pattern.indexOf("\\E", pos)
                            pos = if (endIdx >= 0) endIdx + 2 else len
                        } else {
                            pos++
                        }
                    }
                    '[' -> {
                        // Java regex supports nested character classes / intersections e.g. [a-z&&[^bc]]
                        val nested = parseCharClass(nestDepth + 1)
                        if (nested.isUnsafe) return NodeStats.UNSAFE
                    }
                    ']' -> {
                        pos++ // consume closing ']'
                        return NodeStats.SIMPLE_ATOM
                    }
                    else -> pos++
                }
            }
            // Unclosed character class
            return NodeStats.UNSAFE
        }

        private fun parseGroup(depth: Int): NodeStats {
            if (depth + 1 > MAX_GROUP_DEPTH) return NodeStats.UNSAFE
            pos++ // consume '('
            if (pos >= len) return NodeStats.UNSAFE

            var isLookaround = false

            if (pattern[pos] == '?') {
                pos++ // consume '?'
                if (pos >= len) return NodeStats.UNSAFE

                when (pattern[pos]) {
                    ':' -> pos++ // non-capturing (?:...)
                    '>' -> pos++ // atomic (?>...)
                    '=', '!' -> {
                        isLookaround = true
                        pos++
                    }
                    '<' -> {
                        pos++
                        if (pos >= len) return NodeStats.UNSAFE
                        when (pattern[pos]) {
                            '=', '!' -> {
                                isLookaround = true
                                pos++
                            }
                            else -> {
                                // Named capturing group (?<name>...)
                                val closeName = pattern.indexOf('>', pos)
                                if (closeName <= pos) return NodeStats.UNSAFE
                                pos = closeName + 1
                            }
                        }
                    }
                    else -> {
                        // Inline flags: (?idmsuxU-idmsuxU) or (?idmsuxU-idmsuxU:...)
                        val flagStart = pos
                        while (pos < len && pattern[pos] in "idmsuxU-") {
                            pos++
                        }
                        if (pos == flagStart || pos >= len) return NodeStats.UNSAFE
                        when (pattern[pos]) {
                            ')' -> {
                                pos++ // standalone inline flag toggle (?i)
                                return NodeStats.ZERO_WIDTH_ATOM
                            }
                            ':' -> pos++ // scoped inline flag group (?i:...)
                            else -> return NodeStats.UNSAFE
                        }
                    }
                }
            }

            val inner = parseAlternation(depth + 1)
            if (inner.isUnsafe) return NodeStats.UNSAFE
            if (pos >= len || pattern[pos] != ')') return NodeStats.UNSAFE
            pos++ // consume ')'

            return if (isLookaround) {
                inner.copy(canMatchEmpty = true, isZeroWidth = true)
            } else {
                inner
            }
        }

        private fun parseOptionalQuantifier(atom: NodeStats): NodeStats {
            if (pos >= len) return atom

            val q = parseSingleQuantifier() ?: return atom
            if (q.isExcessive) return NodeStats.UNSAFE

            // Chained quantifier without grouping (e.g. a++* or a?+) after lazy/possessive is invalid/unsafe
            if (pos < len && (pattern[pos] == '*' || pattern[pos] == '+' || pattern[pos] == '?')) {
                return NodeStats.UNSAFE
            }
            if (pos < len && pattern[pos] == '{' && tryParseBraceQuantifier(pos) != null) {
                return NodeStats.UNSAFE
            }

            // Repeating zero-width anchors or lookarounds is meaningless and potentially hazardous
            if (atom.isZeroWidth && q.canRepeat) {
                return NodeStats.UNSAFE
            }

            // Core ReDoS check: a repeatable quantifier around any sub-expression that already
            // contains a variable quantifier (?, *, +, {n,}, {n,m} with n!=m), an alternation,
            // or can match the empty string causes super-linear / exponential backtracking.
            if (q.canRepeat) {
                if (atom.hasVariableQuantifier || atom.hasAlternation || atom.canMatchEmpty) {
                    return NodeStats.UNSAFE
                }
            }

            // Guard against multiplicative fixed-repetition blowup like (a{10}){10}
            val factor = (q.max ?: q.min.coerceAtLeast(1)).coerceAtLeast(1)
            val combinedFixedLong = atom.maxFixedRepeatProduct.toLong() * factor.toLong()
            if (combinedFixedLong > MAX_QUANTIFIER_REPEAT.toLong()) {
                return NodeStats.UNSAFE
            }

            return NodeStats(
                hasVariableQuantifier = atom.hasVariableQuantifier || q.isVariable,
                hasAlternation = atom.hasAlternation,
                canMatchEmpty = atom.canMatchEmpty || q.canBeZero,
                isZeroWidth = atom.isZeroWidth,
                isWildcardAtom = false,
                isUnboundedWildcard = atom.isWildcardAtom && q.isUnbounded,
                maxFixedRepeatProduct = combinedFixedLong.toInt(),
                isUnsafe = false
            )
        }

        private fun parseSingleQuantifier(): QuantifierSpec? {
            if (pos >= len) return null
            val spec = when (pattern[pos]) {
                '*' -> {
                    pos++
                    QuantifierSpec(min = 0, max = null)
                }
                '+' -> {
                    pos++
                    QuantifierSpec(min = 1, max = null)
                }
                '?' -> {
                    pos++
                    QuantifierSpec(min = 0, max = 1)
                }
                '{' -> {
                    val braceResult = tryParseBraceQuantifier(pos) ?: return null
                    pos = braceResult.second
                    braceResult.first
                }
                else -> return null
            }

            // Consume optional lazy ('?') or possessive ('+') quantifier modifier
            if (pos < len && (pattern[pos] == '?' || pattern[pos] == '+')) {
                pos++
            }
            return spec
        }

        /**
         * Parses `{n}`, `{n,}`, or `{n,m}` starting at [startIndex].
         * Returns `(QuantifierSpec, nextIndex)` if it is a brace quantifier, or null if not.
         */
        private fun tryParseBraceQuantifier(startIndex: Int): Pair<QuantifierSpec, Int>? {
            if (startIndex >= len || pattern[startIndex] != '{') return null
            val closeIdx = pattern.indexOf('}', startIndex + 1)
            if (closeIdx <= startIndex + 1) return null

            val body = pattern.substring(startIndex + 1, closeIdx)
            val commaIdx = body.indexOf(',')
            val nextIdx = closeIdx + 1

            return if (commaIdx < 0) {
                if (body.isEmpty() || !body.all { it in '0'..'9' }) return null
                val n = body.toIntOrNull()
                if (n == null || n > MAX_QUANTIFIER_REPEAT) {
                    QuantifierSpec(min = MAX_QUANTIFIER_REPEAT + 1, max = null, isExcessive = true) to nextIdx
                } else {
                    QuantifierSpec(min = n, max = n) to nextIdx
                }
            } else {
                // Reject multiple commas
                if (body.indexOf(',', commaIdx + 1) >= 0) return null
                val minPart = body.substring(0, commaIdx)
                val maxPart = body.substring(commaIdx + 1)
                if (minPart.isEmpty() || !minPart.all { it in '0'..'9' }) return null
                if (maxPart.isNotEmpty() && !maxPart.all { it in '0'..'9' }) return null

                val minVal = minPart.toIntOrNull()
                val maxVal = if (maxPart.isEmpty()) null else maxPart.toIntOrNull()

                val excessive = minVal == null ||
                    minVal > MAX_QUANTIFIER_REPEAT ||
                    (maxPart.isNotEmpty() && (maxVal == null || maxVal > MAX_QUANTIFIER_REPEAT || maxVal < minVal))

                if (excessive) {
                    QuantifierSpec(min = MAX_QUANTIFIER_REPEAT + 1, max = null, isExcessive = true) to nextIdx
                } else {
                    QuantifierSpec(min = minVal!!, max = maxVal) to nextIdx
                }
            }
        }
    }
}
