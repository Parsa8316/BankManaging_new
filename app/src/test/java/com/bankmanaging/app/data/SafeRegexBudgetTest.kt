package com.bankmanaging.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.regex.Pattern

/**
 * Deterministic unit tests for [SafeRegex] shared runtime execution budgets,
 * subsequence budget sharing, parameter validation, and bounded LRU caching.
 */
class SafeRegexBudgetTest {

    @Test
    fun boundedCharSequence_sharesCharacterReadBudgetAcrossSubSequences() {
        val budget = SafeRegex.ExecutionBudget(
            timeoutMs = 100L,
            maxReads = 10,
            nanoTimeProvider = { 0L }
        )
        val root = SafeRegex.BoundedCharSequence("abcdefghijklmnopqrstuvwxyz", budget)

        // Read 4 chars from root
        for (i in 0 until 4) {
            root[i]
        }
        assertEquals(4, budget.totalReads)

        // Create a subsequence and read 4 more chars -> total must be 8 (NOT reset to 4)
        val slice1 = root.subSequence(2, 20)
        for (i in 0 until 4) {
            slice1[i]
        }
        assertEquals(8, budget.totalReads)

        // Create a nested subsequence from slice1 -> only 2 reads remain before exceeding 10
        val slice2 = slice1.subSequence(1, 10)
        slice2[0]
        slice2[1]
        assertEquals(10, budget.totalReads)

        try {
            slice2[2]
            fail("Expected RegexBudgetExceededException when shared budget across subsequences is exceeded")
        } catch (_: SafeRegex.RegexBudgetExceededException) {
            // Expected
        }
    }

    @Test
    fun runtimeMatching_stopsDeterministicallyWhenCharReadBudgetIsExceededOnPathologicalPattern() {
        // Bypass static validator intentionally to verify runtime defense-in-depth directly.
        // Works deterministically on both OpenJDK 21 (O(n^2) backtracking) and Android ART (O(2^n)).
        val pathological = Pattern.compile("^(a+)+c")
        val adversarialInput = "a".repeat(80) + "b"

        val budget = SafeRegex.ExecutionBudget(
            timeoutMs = 250L,
            maxReads = 1_000,
            nanoTimeProvider = { 0L }
        )

        val result = SafeRegex.findFirstGroupOrMatchCompiled(pathological, adversarialInput, budget)
        assertNull("Pathological pattern must abort safely once shared read budget is exhausted", result)
        assertTrue(
            "Expected execution budget to be exceeded (totalReads=${budget.totalReads})",
            budget.isExceeded
        )
        assertEquals(1_001, budget.totalReads)
    }

    @Test
    fun runtimeMatching_stopsDeterministicallyWhenExecutionDeadlineIsExceeded() {
        var fakeClockNanos = 1_000_000_000L
        val budget = SafeRegex.ExecutionBudget(
            timeoutMs = 10L, // deadline = 1_010_000_000
            maxReads = 100_000,
            nanoTimeProvider = {
                // Advance clock by 20ms on every check after construction
                fakeClockNanos += 20_000_000L
                fakeClockNanos
            }
        )

        val compiled = Pattern.compile("""مبلغ[:\s]+([\d,]+)""")
        val result = SafeRegex.findFirstGroupOrMatchCompiled(compiled, "مبلغ: 5,000,000 ریال", budget)
        assertNull("Matching must abort safely when execution deadline is exceeded", result)
        assertTrue("Expected deadline budget to be exceeded", budget.isExceeded)
    }

    @Test
    fun parameterValidation_rejectsZeroNegativeAndUnreasonableLimits() {
        val validPattern = """مبلغ[:\s]+([\d,]+)"""
        val input = "مبلغ: 100,000 ریال"

        assertThrowsIllegalArgument { SafeRegex.findFirstGroupOrMatch(validPattern, input, timeoutMs = 0L) }
        assertThrowsIllegalArgument { SafeRegex.findFirstGroupOrMatch(validPattern, input, timeoutMs = -5L) }
        assertThrowsIllegalArgument {
            SafeRegex.findFirstGroupOrMatch(validPattern, input, timeoutMs = SafeRegex.MAX_TIMEOUT_MS + 1L)
        }

        assertThrowsIllegalArgument { SafeRegex.findFirstGroupOrMatch(validPattern, input, maxCharReads = 0) }
        assertThrowsIllegalArgument { SafeRegex.findFirstGroupOrMatch(validPattern, input, maxCharReads = -100) }
        assertThrowsIllegalArgument {
            SafeRegex.findFirstGroupOrMatch(validPattern, input, maxCharReads = SafeRegex.MAX_CHAR_READS_CAP + 1)
        }
    }

    @Test
    fun normalBankPatterns_matchAccuratelyAndLruCacheRemainsBounded() {
        SafeRegex.clearCacheForTesting()

        val sms = "بانک ملت\nبرداشت\nمبلغ: 4,250,000 ریال\nمانده: 19,800,000 ریال"
        assertEquals("4,250,000", SafeRegex.findFirstGroupOrMatch("""مبلغ[:\s]+([\d,]+)""", sms))
        assertEquals("19,800,000", SafeRegex.findFirstGroupOrMatch("""مانده[:\s]+([\d,]+)""", sms))
        assertEquals("4,250,000", SafeRegex.findFirstGroupOrMatch("""([\d,]+)\s*(?:ریال|تومان)""", sms))

        // Insert 100 unique valid patterns and confirm bounded LRU cache caps at 64
        for (i in 0 until 100) {
            SafeRegex.findFirstGroupOrMatch("""key_$i[:\s]+([\d,]+)""", "key_$i: 123")
        }
        assertTrue(
            "Pattern cache must remain bounded at <= 64 entries",
            SafeRegex.cachedPatternCountForTesting() <= 64
        )
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
