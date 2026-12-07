package com.bankmanaging.app.data

import com.bankmanaging.app.model.CurrencyUnit
import com.bankmanaging.app.model.ExtractionMode
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SafeRegex] static validation and [SmsParser] custom regex extraction.
 */
class SafeRegexValidationTest {

    @Test
    fun rejectsRequiredDangerousNestedQuantifierAndAlternationPatterns() {
        val dangerousPatterns = listOf(
            "(a?)+",
            "(a*)+",
            "(a+)+",
            "([a-z]+)*",
            "((ab)?)+",
            """(?:\d{1,4})+""",
            "(a|aa)+",
            "(.*)+",
            """(\d*)+"""
        )

        for (pattern in dangerousPatterns) {
            val result = SafeRegex.validateCustomPattern(pattern)
            assertTrue(
                "Expected dangerous pattern '$pattern' to be rejected, but got $result",
                result is SafeRegex.ValidationResult.Invalid
            )
        }
    }

    @Test
    fun rejectsAdditionalNestedLazyPossessiveAndAlternationVariants() {
        val dangerousVariants = listOf(
            // Nested groups with optional/variable quantifiers
            "(((a?)))+",
            "(?:(a?))+",
            "((a|b)?)+",
            "([0-9]?){1,10}",
            "(a+){2,5}",
            "(a?){2}",
            "(a*){2,}",
            // Lazy and possessive outer quantifiers wrapping variable inner quantifiers
            "(a+)+?",
            "(a?)*?",
            "(a+)*+",
            "(a?)+?",
            "(a?){1,5}?",
            "(a+){2,5}+",
            "(a*?)+",
            "(a+?)*",
            "(a??)+",
            "(a?+)+",
            "(a++)+",
            // Alternations inside repeated groups
            "(a|ab)*",
            "(?:a|aa){2,5}",
            """(?:\d|\d\d)+""",
            "(?:|a)+",
            // Adjacent unbounded wildcards
            ".*.*x",
            ".+.+x",
            // Backreferences
            """(a)\1+""",
            """(?<num>\d+)\k<num>""",
            // Excessive bounded quantifiers and multiplicative blowups
            "a{65}",
            "a{1,100}",
            "a{65,}",
            "(a{10}){10}",
            "a{5,2}", // invalid inverted bounds
            // Unclosed or invalid syntax
            "([a-z]+",
            "[a-z",
            "(a+))",
            "*abc",
            "a".repeat(SafeRegex.MAX_PATTERN_LENGTH + 1)
        )

        for (pattern in dangerousVariants) {
            val result = SafeRegex.validateCustomPattern(pattern)
            assertTrue(
                "Expected unsafe/invalid pattern '$pattern' to be rejected, but got $result",
                result is SafeRegex.ValidationResult.Invalid
            )
        }
    }

    @Test
    fun allowsEscapedLiteralsCharacterClassesQuotedRegionsAndSafeModifiers() {
        val safePatterns = listOf(
            """\?""",
            """\+""",
            """\*""",
            """[a-z?+*]""",
            """[\d+]""",
            """[]a]""",
            """[^]a]""",
            """[a-z&&[^bc]]""",
            """\Q(a+)+\E""",
            """\Q(a?)*[0-9]\E""",
            """[\Q(a+)+\E]+""",
            """(?<!\d)([\d,]+)(?!\d)""",
            """(?i)مبلغ[:\s]+([\d,]+)""",
            """(?i:مبلغ)[:\s]+([\d,]+)""",
            """\d+?""",
            """\d++""",
            """a??""",
            """a?+""",
            """\d{1,5}?""",
            """\d{1,5}+""",
            """مبلغ\s*\?\s*([\d,]+)""",
            """(a+){1}""",
            """(?:ریال|تومان)?""",
            ""
        )

        for (pattern in safePatterns) {
            val result = SafeRegex.validateCustomPattern(pattern)
            assertEquals(
                "Expected safe pattern '$pattern' to be valid, but got $result",
                SafeRegex.ValidationResult.Valid,
                result
            )
        }
    }

    @Test
    fun preservesLegitimateIranianBankSmsPatternsAndExtractsAmountsCorrectly() {
        val bankPatterns = listOf(
            """مبلغ[:\s]+([\d,]+)""",
            """مانده[:\s]+([\d,]+)""",
            """([\d,]+)\s*(?:ریال|تومان)""",
            """([\d,]+)\s*(?:ریال|تومان)?""",
            """مبلغ[:\s]*(\d{1,3}(?:,\d{3})+)""",
            """مبلغ.*?([\d,]+)"""
        )

        for (pattern in bankPatterns) {
            assertEquals(
                "Legitimate bank pattern '$pattern' must remain valid",
                SafeRegex.ValidationResult.Valid,
                SafeRegex.validateCustomPattern(pattern)
            )
        }

        val sms = """
            بانک پاسارگاد
            برداشت از حساب
            مبلغ: 12,500,000 ریال
            مانده: 84,300,000 ریال
            1404/08/15 10:30
        """.trimIndent()

        val customPattern = SmsPattern(
            id = "test_pasargad",
            name = "بانک پاسارگاد",
            bankDisplayName = "بانک پاسارگاد",
            currencyUnit = CurrencyUnit.RIAL,
            incomeKeywords = listOf("واریز"),
            outcomeKeywords = listOf("برداشت"),
            amountMode = ExtractionMode.REGEX,
            amountRegex = """مبلغ[:\s]+([\d,]+)""",
            balanceMode = ExtractionMode.REGEX,
            balanceRegex = """مانده[:\s]+([\d,]+)"""
        )

        val tx = SmsParser.parseWithPattern(
            id = 1L,
            rawMessage = sms,
            senderAddress = "Pasargad",
            timestampMillis = 1_760_000_000_000L,
            pattern = customPattern
        )

        assertEquals(TransactionKind.OUTCOME, tx.kind)
        // Rial -> Toman conversion preserved: 12,500,000 Rials = 1,250,000 Tomans
        assertEquals(1_250_000L, tx.amountToman)
        assertEquals(8_430_000L, tx.balanceToman)
    }
}
