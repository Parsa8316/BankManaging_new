package com.bankmanaging.app.ui.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import com.bankmanaging.app.model.PersianDate
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

object Formatters {
    private val groupingSymbols = DecimalFormatSymbols(Locale.US).apply {
        groupingSeparator = ','
    }

    fun formatNumber(value: Long, persianDigits: Boolean = true): String {
        val formatted = DecimalFormat("#,###", groupingSymbols).format(value)
        return if (persianDigits) PersianDate.toPersianDigits(formatted) else formatted
    }

    fun formatToman(
        amount: Long,
        persianDigits: Boolean = true,
        showSign: Boolean = false,
        includeUnit: Boolean = true
    ): String {
        val sign = when {
            !showSign -> if (amount < 0) "-" else ""
            amount > 0 -> "+"
            amount < 0 -> "-"
            else -> ""
        }
        val num = formatNumber(abs(amount), persianDigits)
        val unit = if (includeUnit) " تومان" else ""
        return "$sign$num$unit"
    }

    fun formatDigits(text: String, persianDigits: Boolean): String {
        return if (persianDigits) PersianDate.toPersianDigits(text) else PersianDate.toLatinDigits(text)
    }

    fun extractDigitsOnly(raw: String, maxLength: Int = 15): String {
        val latin = PersianDate.toLatinDigits(raw)
        val digits = buildString(latin.length) {
            for (ch in latin) {
                if (ch in '0'..'9') append(ch)
            }
        }
        return if (digits.length > maxLength) digits.substring(0, maxLength) else digits
    }

    fun parseOptionalLong(raw: String): Long? {
        val cleaned = PersianDate.toLatinDigits(raw)
            .replace(",", "")
            .replace("٬", "")
            .replace(" ", "")
            .trim()
        if (cleaned.isEmpty()) return null
        return cleaned.toLongOrNull()
    }
}

/**
 * Displays a raw digit string (e.g. "1500000") with thousands comma separators
 * ("1,500,000" or "۱,۵۰۰,۰۰۰") while preserving exact cursor offset mapping.
 */
class ThousandsSeparatorVisualTransformation(
    private val persianDigits: Boolean = true
) : VisualTransformation {

    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        if (raw.isEmpty()) {
            return TransformedText(AnnotatedString(""), OffsetMapping.Identity)
        }

        val length = raw.length
        val origToTrans = IntArray(length + 1)
        val sb = StringBuilder(length + length / 3)
        val transToOrigList = ArrayList<Int>(length + length / 3 + 1)

        for (i in 0 until length) {
            val remaining = length - i
            if (i > 0 && remaining % 3 == 0) {
                sb.append(',')
                transToOrigList.add(i)
            }
            origToTrans[i] = sb.length
            val ch = raw[i]
            val displayChar = if (persianDigits && ch in '0'..'9') {
                ('۰'.code + (ch - '0')).toChar()
            } else {
                ch
            }
            sb.append(displayChar)
            transToOrigList.add(i)
        }
        origToTrans[length] = sb.length
        transToOrigList.add(length)

        val formatted = sb.toString()
        val transToOrig = transToOrigList.toIntArray()

        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val safe = offset.coerceIn(0, length)
                return origToTrans[safe]
            }

            override fun transformedToOriginal(offset: Int): Int {
                val safe = offset.coerceIn(0, formatted.length)
                return transToOrig[safe]
            }
        }

        return TransformedText(AnnotatedString(formatted), mapping)
    }
}
