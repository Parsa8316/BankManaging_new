package com.bankmanaging.app.data

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Defensive regular expression validator, bounded-cache compiler, and time/step-budgeted
 * matcher to prevent crashes from malformed user regexes and CPU exhaustion (ReDoS).
 */
object SafeRegex {

    const val MAX_PATTERN_LENGTH = 256
    private const val MAX_QUANTIFIER_REPEAT = 64
    private const val DEFAULT_TIMEOUT_MS = 45L
    private const val DEFAULT_MAX_CHAR_READS = 200_000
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

    private class RegexBudgetExceededException : RuntimeException("Regex evaluation budget exceeded")

    /**
     * Interruptible [CharSequence] wrapper that aborts [java.util.regex.Matcher] execution
     * deterministically if backtracking exceeds either the step budget or time budget.
     */
    private class BoundedCharSequence(
        private val delegate: CharSequence,
        private val deadlineNanos: Long,
        private val maxReads: Int
    ) : CharSequence {
        private var reads = 0

        override val length: Int get() = delegate.length

        override fun get(index: Int): Char {
            reads++
            if (reads > maxReads || ((reads and 0x3FF) == 0 && System.nanoTime() > deadlineNanos)) {
                throw RegexBudgetExceededException()
            }
            return delegate[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
            return BoundedCharSequence(
                delegate = delegate.subSequence(startIndex, endIndex),
                deadlineNanos = deadlineNanos,
                maxReads = maxReads
            )
        }

        override fun toString(): String = delegate.toString()
    }

    /**
     * Validates a user-supplied custom regex for length, syntax, and catastrophic backtracking
     * patterns (nested quantifiers, extreme bounded quantifiers, and backreferences).
     */
    fun validateCustomPattern(rawPattern: String): ValidationResult {
        val pattern = rawPattern.trim()
        if (pattern.isEmpty()) return ValidationResult.Valid
        if (pattern.length > MAX_PATTERN_LENGTH) {
            return ValidationResult.Invalid("Pattern exceeds maximum allowed length ($MAX_PATTERN_LENGTH)")
        }
        if (containsUnsafeReDoSConstructs(pattern)) {
            return ValidationResult.Invalid("Pattern contains unsafe nested or excessive quantifiers")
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
     * with a strict step and time budget. Returns group 1 if present, otherwise the full match,
     * or null on mismatch, invalid syntax, or budget exhaustion.
     */
    fun findFirstGroupOrMatch(
        rawPattern: String,
        input: CharSequence,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxCharReads: Int = DEFAULT_MAX_CHAR_READS
    ): String? {
        val patternStr = rawPattern.trim()
        if (patternStr.isEmpty()) return null
        if (validateCustomPattern(patternStr) !is ValidationResult.Valid) return null

        val compiled = getOrCompile(patternStr) ?: return null
        val boundedInput = BoundedCharSequence(
            delegate = input,
            deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L,
            maxReads = maxCharReads
        )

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
     * Static heuristic detector for common catastrophic backtracking (ReDoS) patterns:
     * 1. Backreferences (\1..\9) which can cause exponential matching.
     * 2. Quantified groups containing inner quantifiers (e.g., (a+)+, (\d*)*, (a|aa)+, (.*x){10}).
     * 3. Excessive bounded quantifiers (e.g., {1000} or {1,500}).
     */
    internal fun containsUnsafeReDoSConstructs(pattern: String): Boolean {
        val groupHasQuantifierOrAlt = ArrayDeque<Boolean>()
        var inCharClass = false
        var i = 0
        val len = pattern.length

        while (i < len) {
            val ch = pattern[i]
            if (ch == '\\') {
                // Reject numbered backreferences (\1 through \9) outside character classes
                if (!inCharClass && i + 1 < len && pattern[i + 1] in '1'..'9') {
                    return true
                }
                i += 2
                continue
            }

            if (inCharClass) {
                if (ch == ']') inCharClass = false
                i++
                continue
            }

            when (ch) {
                '[' -> {
                    inCharClass = true
                    i++
                }
                '(' -> {
                    groupHasQuantifierOrAlt.addLast(false)
                    i++
                }
                ')' -> {
                    val innerHadRisk = if (groupHasQuantifierOrAlt.isNotEmpty()) {
                        groupHasQuantifierOrAlt.removeLast()
                    } else {
                        false
                    }
                    val nextChar = pattern.getOrNull(i + 1)
                    val groupIsQuantified = nextChar == '+' || nextChar == '*' || nextChar == '{'
                    if (groupIsQuantified && innerHadRisk) {
                        return true
                    }
                    if ((groupIsQuantified || innerHadRisk) && groupHasQuantifierOrAlt.isNotEmpty()) {
                        groupHasQuantifierOrAlt.removeLast()
                        groupHasQuantifierOrAlt.addLast(true)
                    }
                    i++
                }
                '|', '+', '*' -> {
                    if (groupHasQuantifierOrAlt.isNotEmpty()) {
                        groupHasQuantifierOrAlt.removeLast()
                        groupHasQuantifierOrAlt.addLast(true)
                    }
                    i++
                }
                '{' -> {
                    val closeIdx = pattern.indexOf('}', i + 1)
                    if (closeIdx > i + 1) {
                        val content = pattern.substring(i + 1, closeIdx)
                        val parts = content.split(',')
                        val validNums = parts.all { it.isEmpty() || it.all { d -> d in '0'..'9' } }
                        if (validNums && parts.size <= 2) {
                            val firstNum = parts.getOrNull(0)?.toIntOrNull() ?: 0
                            val secondNum = parts.getOrNull(1)?.toIntOrNull()
                            if (firstNum > MAX_QUANTIFIER_REPEAT || (secondNum != null && secondNum > MAX_QUANTIFIER_REPEAT)) {
                                return true
                            }
                            if (groupHasQuantifierOrAlt.isNotEmpty()) {
                                groupHasQuantifierOrAlt.removeLast()
                                groupHasQuantifierOrAlt.addLast(true)
                            }
                        }
                        i = closeIdx + 1
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        return false
    }
}
