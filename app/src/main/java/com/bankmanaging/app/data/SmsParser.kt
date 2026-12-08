package com.bankmanaging.app.data

import com.bankmanaging.app.model.BankTransaction
import com.bankmanaging.app.model.CurrencyUnit
import com.bankmanaging.app.model.DefaultSmsPatterns
import com.bankmanaging.app.model.ExtractionMode
import com.bankmanaging.app.model.PersianDate
import com.bankmanaging.app.model.SmsPattern
import com.bankmanaging.app.model.TransactionKind

object SmsParser {

    const val MAX_SMS_LENGTH = 4_000
    const val MAX_SMS_LINES = 60
    const val MAX_SENDER_LENGTH = 64

    // 10 quadrillion Rials (= 1 quadrillion Tomans) — far above any realistic transaction
    // while rejecting 18+ digit reference/tracking numbers and preventing Long sum overflows.
    private const val MAX_VALID_RAW_AMOUNT = 10_000_000_000_000_000L

    // Precompiled built-in regexes (compiled once, never recompiled per SMS)
    private val SIGN_INCOME_REGEX = Regex("""[\d,]+\s*\+|\+\s*[\d,]{4,}""")
    private val SIGN_OUTCOME_REGEX = Regex("""[\d,]+\s*-|-\s*[\d,]{4,}""")
    private val DIGITS_TOKEN_REGEX = Regex("""[\d,]{2,}""")
    private val CURRENCY_MATCH_REGEX = Regex("""([\d,]{2,})\s*[-+]?\s*(?:ریال|تومان)""")
    private val COMMA_NUMBER_REGEX = Regex("""\d{1,3}(?:,\d{3})+""")
    private val STANDALONE_NUMBER_REGEX = Regex("""(?<![/.\-:])\b\d{3,15}\b(?![/.\-:])""")
    private val TIME_REGEX = Regex("""(?<!\d)([01]?\d|2[0-3]):([0-5]\d)(?::[0-5]\d)?(?!\d)""")

    fun safeAdd(a: Long, b: Long): Long {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
        return a + b
    }

    fun sanitizeInput(raw: String, maxLength: Int = MAX_SMS_LENGTH): String {
        val bounded = if (raw.length > maxLength) raw.substring(0, maxLength) else raw
        val sb = StringBuilder(bounded.length)
        for (ch in bounded) {
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch.code >= 0x20) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun normalizePersianText(input: String): String {
        val sanitized = sanitizeInput(input)
        val latin = PersianDate.toLatinDigits(sanitized)
        return latin
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('ة', 'ه')
            .replace('٬', ',')
            .replace('،', ',')
            .replace('\u200E', ' ')
            .replace('\u200F', ' ')
            .replace('\u00A0', ' ')
    }

    fun normalizeSender(sender: String): String {
        val cleaned = normalizePersianText(sanitizeInput(sender, MAX_SENDER_LENGTH))
            .replace(" ", "")
            .replace("-", "")
            .replace("\n", "")
            .replace("\r", "")
            .trim()
        return when {
            cleaned.startsWith("+98") -> cleaned
            cleaned.startsWith("0098") -> "+98" + cleaned.drop(4)
            cleaned.startsWith("98") && cleaned.length >= 9 -> "+$cleaned"
            cleaned.startsWith("0") && cleaned.length >= 10 -> "+98" + cleaned.drop(1)
            else -> cleaned
        }
    }

    fun isValidSender(sender: String): Boolean {
        val normalized = normalizeSender(sender)
        if (normalized.length < 2 || normalized.length > MAX_SENDER_LENGTH) return false
        val stripped = normalized.removePrefix("+98").removePrefix("+").removePrefix("0")
        return stripped.count { it.isLetterOrDigit() } >= 2
    }

    fun senderMatches(address: String, configuredSender: String): Boolean {
        if (address.isBlank() || configuredSender.isBlank()) return false
        val normAddress = normalizeSender(address).lowercase()
        val normConfig = normalizeSender(configuredSender).lowercase()
        if (normAddress.isEmpty() || normConfig.isEmpty()) return false
        if (normAddress == normConfig) return true

        val strippedAddress = normAddress.removePrefix("+98").removePrefix("+").removePrefix("0")
        val strippedConfig = normConfig.removePrefix("+98").removePrefix("+").removePrefix("0")
        if (strippedConfig.length < 2 || strippedAddress.length < 2) return false
        if (strippedAddress == strippedConfig) return true

        // Address contains configured sender (e.g. "+98200033301" matches "2000333",
        // "BankMellat" matches "Mellat", "+98980017" matches "980017")
        if (normAddress.contains(normConfig) || strippedAddress.contains(strippedConfig)) return true

        // Allow reverse substring match only for meaningful alphabetic bank aliases
        // (e.g. "Mellat" against "BankMellat"), never allowing short numeric prefixes like
        // "2000" to match a specific bank short code like "+982000400".
        val addressHasLetters = strippedAddress.any { it.isLetter() }
        val configHasLetters = strippedConfig.any { it.isLetter() }
        if (addressHasLetters && configHasLetters && strippedAddress.length >= 3) {
            return normConfig.contains(normAddress) || strippedConfig.contains(strippedAddress)
        }
        return false
    }

    /**
     * Builds the deduplicated, sanitized bank sender allowlist shared by foreground inbox
     * scanning ([SmsRepository]) and background SMS alert processing ([BackgroundAlertProcessor]).
     *
     * Includes:
     * 1. Explicit user-configured bank senders from Settings, AND
     * 2. [SmsPattern.senderKeywords] from ALL enabled SMS patterns (both built-in and custom).
     *
     * Disabled patterns (built-in or custom) do not contribute sender keywords; their senders are
     * only permitted if explicitly configured by the user or present in another enabled pattern.
     */
    fun buildEffectiveSenders(
        userSenders: List<String>,
        patterns: List<SmsPattern>
    ): List<String> {
        val enabledPatternSenders = patterns
            .asSequence()
            .filter { it.isEnabled }
            .flatMap { it.senderKeywords.asSequence() }

        val seenNormalized = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (raw in userSenders.asSequence() + enabledPatternSenders) {
            val sanitized = sanitizeInput(raw, MAX_SENDER_LENGTH).trim()
            if (!isValidSender(sanitized)) continue
            val normKey = normalizeSender(sanitized).lowercase()
            if (seenNormalized.add(normKey)) {
                result.add(sanitized)
            }
        }
        return result
    }

    fun isSenderAllowed(
        address: String,
        effectiveSenders: List<String>
    ): Boolean {
        if (effectiveSenders.isEmpty()) return false
        val sanitizedAddress = sanitizeInput(address, MAX_SENDER_LENGTH).trim()
        if (!isValidSender(sanitizedAddress)) return false
        return effectiveSenders.any { sender -> senderMatches(sanitizedAddress, sender) }
    }

    fun parseMessage(
        id: Long,
        rawMessage: String,
        senderAddress: String,
        timestampMillis: Long,
        patterns: List<SmsPattern>
    ): BankTransaction {
        val boundedMessage = sanitizeInput(rawMessage, MAX_SMS_LENGTH)
        val boundedSender = sanitizeInput(senderAddress, MAX_SENDER_LENGTH).trim()
        val enabledPatterns = patterns.filter { it.isEnabled }
        val pattern = selectBestPattern(boundedMessage, boundedSender, enabledPatterns)
            ?: DefaultSmsPatterns.generalIranBank
        return parseWithPattern(id, boundedMessage, boundedSender, timestampMillis, pattern)
    }

    fun selectBestPattern(
        rawMessage: String,
        senderAddress: String,
        patterns: List<SmsPattern>
    ): SmsPattern? {
        if (patterns.isEmpty()) return null
        val normBody = normalizePersianText(rawMessage).lowercase()

        // Priority 1: Custom (non-built-in) patterns matching sender or body identifier
        val customPatterns = patterns.filter { !it.isBuiltIn }
        val builtInSpecific = patterns.filter { it.isBuiltIn && it.id != DefaultSmsPatterns.generalIranBank.id }
        val generalFallback = patterns.firstOrNull { it.id == DefaultSmsPatterns.generalIranBank.id }

        fun findMatch(candidates: List<SmsPattern>): SmsPattern? {
            // Exact sender match first
            candidates.firstOrNull { pattern ->
                pattern.senderKeywords.any { kw -> senderMatches(senderAddress, kw) }
            }?.let { return it }

            // Body identifier match second
            candidates.firstOrNull { pattern ->
                pattern.bodyIdentifierKeywords.any { kw ->
                    val normKw = normalizePersianText(kw).trim().lowercase()
                    normKw.isNotEmpty() && normBody.contains(normKw)
                }
            }?.let { return it }

            return null
        }

        findMatch(customPatterns)?.let { return it }
        findMatch(builtInSpecific)?.let { return it }

        // Priority 3: Custom pattern with no sender/body identifiers acts as user-defined fallback
        customPatterns.firstOrNull {
            it.senderKeywords.isEmpty() && it.bodyIdentifierKeywords.isEmpty()
        }?.let { return it }

        return generalFallback ?: patterns.firstOrNull()
    }

    fun parseWithPattern(
        id: Long,
        rawMessage: String,
        senderAddress: String,
        timestampMillis: Long,
        pattern: SmsPattern
    ): BankTransaction {
        val boundedMessage = sanitizeInput(rawMessage, MAX_SMS_LENGTH)
        val boundedSender = sanitizeInput(senderAddress, MAX_SENDER_LENGTH).trim()
        val normMessage = normalizePersianText(boundedMessage)
        val rows = normMessage
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_SMS_LINES)

        val kind = classifyKind(normMessage, rows, pattern)
        val typeLabel = extractType(rows, normMessage, kind, pattern)
        val bankName = extractBankName(rows, boundedSender, pattern)

        val rawAmount = extractMoney(
            rows = rows,
            fullText = normMessage,
            mode = pattern.amountMode,
            lineIndex = pattern.amountLineIndex,
            keywords = pattern.amountKeywords,
            regexStr = pattern.amountRegex,
            excludeKeywords = pattern.balanceKeywords,
            isBalance = false
        )
        val rawBalance = extractMoney(
            rows = rows,
            fullText = normMessage,
            mode = pattern.balanceMode,
            lineIndex = pattern.balanceLineIndex,
            keywords = pattern.balanceKeywords,
            regexStr = pattern.balanceRegex,
            excludeKeywords = emptyList(),
            isBalance = true
        )

        val unitInText = detectCurrencyOverride(normMessage, pattern.currencyUnit)
        val amountToman = convertToToman(rawAmount ?: 0L, unitInText)
        val balanceToman = rawBalance?.let { convertToToman(it, unitInText) }

        val safeTimestamp = if (timestampMillis > 0L) timestampMillis else System.currentTimeMillis()
        val fallbackDate = PersianDate.fromTimestamp(safeTimestamp)
        val (fallbackHour, fallbackMinute) = PersianDate.timeFromTimestamp(safeTimestamp)

        val extractedDate = extractDate(rows, normMessage, pattern.dateLineIndex) ?: fallbackDate
        val (hour, minute) = extractTime(rows, normMessage, pattern.timeLineIndex)
            ?: (fallbackHour to fallbackMinute)

        return BankTransaction(
            id = id,
            kind = kind,
            type = typeLabel,
            amountToman = amountToman,
            balanceToman = balanceToman,
            persianDate = extractedDate,
            hour = hour.coerceIn(0, 23),
            minute = minute.coerceIn(0, 59),
            timestampMillis = safeTimestamp,
            bankName = bankName,
            senderAddress = boundedSender,
            rawMessage = boundedMessage.trim(),
            matchedPatternName = pattern.name
        )
    }

    private fun classifyKind(
        normMessage: String,
        rows: List<String>,
        pattern: SmsPattern
    ): TransactionKind {
        val lowerFull = normMessage.lowercase()

        // Check ignore/OTP keywords first so dynamic passwords aren't misclassified as expenses
        if (pattern.ignoreKeywords.any { kw ->
                val norm = normalizePersianText(kw).trim().lowercase()
                norm.isNotEmpty() && lowerFull.contains(norm)
            }
        ) {
            return TransactionKind.OTHER
        }

        // Prefer checking the type line first if configured, then fall back to entire message
        val primaryLine = if (pattern.typeLineIndex > 0 && pattern.typeLineIndex <= rows.size) {
            rows[pattern.typeLineIndex - 1].lowercase()
        } else {
            lowerFull
        }

        fun matchesAny(target: String, keywords: List<String>): Boolean {
            return keywords.any { kw ->
                val norm = normalizePersianText(kw).trim().lowercase()
                norm.isNotEmpty() && target.contains(norm)
            }
        }

        val lineIncome = matchesAny(primaryLine, pattern.incomeKeywords)
        val lineOutcome = matchesAny(primaryLine, pattern.outcomeKeywords)
        if (lineIncome && !lineOutcome) return TransactionKind.INCOME
        if (lineOutcome && !lineIncome) return TransactionKind.OUTCOME

        val fullIncome = matchesAny(lowerFull, pattern.incomeKeywords)
        val fullOutcome = matchesAny(lowerFull, pattern.outcomeKeywords)
        if (fullIncome && !fullOutcome) return TransactionKind.INCOME
        if (fullOutcome && !fullIncome) return TransactionKind.OUTCOME

        // Sign heuristic for banks like Mellat/Melli using + or - adjacent to amount
        if (SIGN_INCOME_REGEX.containsMatchIn(normMessage)) {
            return TransactionKind.INCOME
        }
        if (SIGN_OUTCOME_REGEX.containsMatchIn(normMessage)) {
            return TransactionKind.OUTCOME
        }

        return TransactionKind.OTHER
    }

    private fun extractType(
        rows: List<String>,
        normMessage: String,
        kind: TransactionKind,
        pattern: SmsPattern
    ): String {
        if (pattern.typeLineIndex > 0 && pattern.typeLineIndex <= rows.size) {
            val candidate = rows[pattern.typeLineIndex - 1].trim()
            if (candidate.isNotEmpty() && candidate.length <= 40) {
                return candidate
            }
        }

        val lowerFull = normMessage.lowercase()
        val keywordsToCheck = when (kind) {
            TransactionKind.INCOME -> pattern.incomeKeywords
            TransactionKind.OUTCOME -> pattern.outcomeKeywords
            TransactionKind.OTHER -> pattern.ignoreKeywords
        }
        val matchedKeyword = keywordsToCheck.firstOrNull { kw ->
            val norm = normalizePersianText(kw).trim().lowercase()
            norm.length >= 2 && lowerFull.contains(norm)
        }
        if (matchedKeyword != null) return matchedKeyword.trim()

        return when (kind) {
            TransactionKind.INCOME -> "واریز"
            TransactionKind.OUTCOME -> "برداشت"
            TransactionKind.OTHER -> "پیام اطلاع‌رسانی"
        }
    }

    private fun extractBankName(
        rows: List<String>,
        senderAddress: String,
        pattern: SmsPattern
    ): String {
        if (pattern.bankNameLineIndex > 0 && pattern.bankNameLineIndex <= rows.size) {
            val candidate = rows[pattern.bankNameLineIndex - 1].trim()
            if (candidate.isNotEmpty() && candidate.length <= 28 && !candidate.any { it.isDigit() }) {
                return candidate
            }
        }
        if (pattern.bankDisplayName.isNotBlank()) {
            return pattern.bankDisplayName.trim()
        }
        if (rows.isNotEmpty()) {
            val firstLine = rows[0].trim()
            if (firstLine.length in 2..24 && !firstLine.any { it.isDigit() }) {
                return firstLine
            }
        }
        return senderAddress.ifBlank { pattern.name }
    }

    private fun extractMoney(
        rows: List<String>,
        fullText: String,
        mode: ExtractionMode,
        lineIndex: Int,
        keywords: List<String>,
        regexStr: String,
        excludeKeywords: List<String>,
        isBalance: Boolean
    ): Long? {
        // Mode 1: Explicit Regex (validated and step/time-budgeted against ReDoS)
        if (mode == ExtractionMode.REGEX && regexStr.isNotBlank()) {
            val normalizedRegex = normalizePersianText(regexStr)
            val matchedToken = SafeRegex.findFirstGroupOrMatch(normalizedRegex, fullText)
            if (matchedToken != null) {
                parseLongFromNumberToken(matchedToken)?.let { return it }
            }
        }

        // Mode 2: Explicit Line Index (1-based)
        if (mode == ExtractionMode.LINE_INDEX && lineIndex > 0 && lineIndex <= rows.size) {
            val line = rows[lineIndex - 1]
            extractBestMoneyFromLine(line)?.let { return it }
        }

        // Mode 3: Smart Keyword Line Search (also serves as safe fallback for Line Index if SMS format shifted slightly)
        val normKeywords = keywords.map { normalizePersianText(it).trim().lowercase() }.filter { it.isNotEmpty() }
        val normExcludes = excludeKeywords.map { normalizePersianText(it).trim().lowercase() }.filter { it.isNotEmpty() }

        for (line in rows) {
            val lowerLine = line.lowercase()
            val excluded = normExcludes.any { ex -> lowerLine.contains(ex) }
            if (excluded) continue

            val matchedKw = normKeywords.firstOrNull { kw -> lowerLine.contains(kw) }
            if (matchedKw != null) {
                extractNumberNearKeyword(line, matchedKw)?.let { return it }
                extractBestMoneyFromLine(line)?.let { return it }
            }
        }

        // For non-balance amounts, fallback to any line with ریال/تومان not containing balance keywords
        if (!isBalance) {
            for (line in rows) {
                val lowerLine = line.lowercase()
                if (normExcludes.any { lowerLine.contains(it) }) continue
                if (lowerLine.contains("ریال") || lowerLine.contains("تومان")) {
                    extractBestMoneyFromLine(line)?.let { return it }
                }
            }
        }

        return null
    }

    private fun extractNumberNearKeyword(line: String, keywordLower: String): Long? {
        val lower = line.lowercase()
        val kwIdx = lower.indexOf(keywordLower)
        if (kwIdx < 0) return null

        // Look right after keyword first (e.g., "موجودی: 12,500,000 ریال")
        val after = line.substring((kwIdx + keywordLower.length).coerceAtMost(line.length))
        val afterMatch = DIGITS_TOKEN_REGEX.find(after)
        if (afterMatch != null) {
            val value = parseLongFromNumberToken(afterMatch.value)
            if (value != null && !looksLikeDateOrAccount(afterMatch.value, after, afterMatch.range)) {
                return value
            }
        }

        // Otherwise look right before keyword (e.g., "12,500,000 ریال")
        val before = line.substring(0, kwIdx)
        val beforeMatch = DIGITS_TOKEN_REGEX.findAll(before).lastOrNull()
        if (beforeMatch != null) {
            val value = parseLongFromNumberToken(beforeMatch.value)
            if (value != null && !looksLikeDateOrAccount(beforeMatch.value, before, beforeMatch.range)) {
                return value
            }
        }
        return null
    }

    private fun extractBestMoneyFromLine(line: String): Long? {
        // Prefer number directly before ریال or تومان
        val currencyMatch = CURRENCY_MATCH_REGEX.find(line)
        if (currencyMatch != null) {
            parseLongFromNumberToken(currencyMatch.groupValues[1])?.let { return it }
        }
        // Prefer comma-formatted numbers (very characteristic of currency in Iranian SMS)
        val commaMatch = COMMA_NUMBER_REGEX.find(line)
        if (commaMatch != null) {
            parseLongFromNumberToken(commaMatch.value)?.let { return it }
        }
        // Fallback: first standalone number that is not part of a date/time
        val candidates = STANDALONE_NUMBER_REGEX.findAll(line)
        for (c in candidates) {
            parseLongFromNumberToken(c.value)?.let { return it }
        }
        return null
    }

    private fun looksLikeDateOrAccount(token: String, context: String, range: IntRange): Boolean {
        val nextChar = context.getOrNull(range.last + 1)
        val prevChar = context.getOrNull(range.first - 1)
        if (nextChar == '/' || nextChar == ':' || prevChar == '/' || prevChar == ':') return true
        // Very long unformatted numbers (> 12 digits without commas) are usually card/IBAN/account numbers
        if (!token.contains(',') && token.length >= 12) return true
        return false
    }

    private fun parseLongFromNumberToken(token: String): Long? {
        val digitsOnly = token.replace(",", "").replace(" ", "").trim()
        if (digitsOnly.isEmpty() || digitsOnly.length > 17) return null
        val parsed = digitsOnly.toLongOrNull() ?: return null
        if (parsed < 0L || parsed > MAX_VALID_RAW_AMOUNT) return null
        return parsed
    }

    private fun detectCurrencyOverride(normMessage: String, defaultUnit: CurrencyUnit): CurrencyUnit {
        return when {
            normMessage.contains("تومان") && !normMessage.contains("ریال") -> CurrencyUnit.TOMAN
            normMessage.contains("ریال") && !normMessage.contains("تومان") -> CurrencyUnit.RIAL
            else -> defaultUnit
        }
    }

    private fun convertToToman(rawAmount: Long, unit: CurrencyUnit): Long {
        if (rawAmount <= 0L) return 0L
        return when (unit) {
            CurrencyUnit.RIAL -> rawAmount / 10L
            CurrencyUnit.TOMAN -> rawAmount
        }
    }

    private fun extractDate(rows: List<String>, normMessage: String, dateLineIndex: Int): PersianDate? {
        if (dateLineIndex > 0 && dateLineIndex <= rows.size) {
            PersianDate.parse(rows[dateLineIndex - 1])?.let { return it }
        }
        // Scan from bottom up (banks almost always place date near the end of the SMS)
        for (i in rows.indices.reversed()) {
            PersianDate.parse(rows[i])?.let { return it }
        }
        return PersianDate.parse(normMessage)
    }

    private fun extractTime(rows: List<String>, normMessage: String, timeLineIndex: Int): Pair<Int, Int>? {
        if (timeLineIndex > 0 && timeLineIndex <= rows.size) {
            TIME_REGEX.find(rows[timeLineIndex - 1])?.let { m ->
                val h = m.groupValues[1].toIntOrNull()
                val min = m.groupValues[2].toIntOrNull()
                if (h != null && min != null) return h to min
            }
        }
        for (i in rows.indices.reversed()) {
            TIME_REGEX.find(rows[i])?.let { m ->
                val h = m.groupValues[1].toIntOrNull()
                val min = m.groupValues[2].toIntOrNull()
                if (h != null && min != null) return h to min
            }
        }
        return TIME_REGEX.find(normMessage)?.let { m ->
            val h = m.groupValues[1].toIntOrNull()
            val min = m.groupValues[2].toIntOrNull()
            if (h != null && min != null) h to min else null
        }
    }
}
