package com.example.core.parser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SmsParserEngine {

    // Matches exactly 9 digits starting with 7
    // Using negative lookbehind and lookahead to ensure it's not part of a larger number
    private val phoneRegex = Regex("(?<!\\d)7\\d{8}(?!\\d)")

    // Matches numbers in the text
    private val amountRegex = Regex("(?<!\\d)\\d+(?!\\d)")

    private val digitsRegex = Regex("\\d+")
    private val whitespaceRegex = Regex("\\s+")

    suspend fun parse(
        rawMessage: String,
        timestamp: Long,
        validCategories: List<Int>,
        sampleRules: List<SmsSampleRule> = emptyList()
    ): SmsParsedResult = withContext(Dispatchers.Default) {
        val normalizedMessage = normalizeDigits(rawMessage)

        // Layer 1: Extract phone number
        val phoneMatches = phoneRegex.findAll(normalizedMessage).map { it.value }.toList()
        var matchedBySample = false

        val phoneNumber: String = when {
            phoneMatches.isEmpty() -> {
                val sampleMatches = findMatchingSampleRules(normalizedMessage, sampleRules)
                val distinctPhones = sampleMatches.map { it.linkedPhone }.distinct()
                when {
                    distinctPhones.isEmpty() -> {
                        return@withContext SmsParsedResult(
                            phoneNumber = null,
                            amount = null,
                            rawMessage = rawMessage,
                            timestamp = timestamp,
                            isValid = false,
                            reason = "No valid phone number found"
                        )
                    }
                    distinctPhones.size > 1 -> {
                        return@withContext SmsParsedResult(
                            phoneNumber = null,
                            amount = null,
                            rawMessage = rawMessage,
                            timestamp = timestamp,
                            isValid = false,
                            reason = "Multiple sample rules matched different phone numbers"
                        )
                    }
                    else -> {
                        matchedBySample = true
                        distinctPhones.first()
                    }
                }
            }
            phoneMatches.size > 1 -> {
                val uniquePhones = phoneMatches.distinct()
                if (uniquePhones.size > 1) {
                    return@withContext SmsParsedResult(
                        phoneNumber = null,
                        amount = null,
                        rawMessage = rawMessage,
                        timestamp = timestamp,
                        isValid = false,
                        reason = "Multiple different phone numbers found"
                    )
                }
                phoneMatches.first()
            }
            else -> phoneMatches.first()
        }

        // Layer 2 & 3: Extract amount (unchanged rule: amount must equal a valid stored category price)
        val numericMatches = amountRegex.findAll(normalizedMessage).mapNotNull { it.value.toIntOrNull() }.toList()
        val possibleAmounts = numericMatches.filter { it.toString() != phoneNumber }

        if (possibleAmounts.isEmpty()) {
            return@withContext SmsParsedResult(
                phoneNumber = phoneNumber,
                amount = null,
                rawMessage = rawMessage,
                timestamp = timestamp,
                isValid = false,
                reason = "No valid amount found",
                matchedBySample = matchedBySample
            )
        }

        val matchedAmounts = possibleAmounts.filter { validCategories.contains(it) }

        if (matchedAmounts.isEmpty()) {
            return@withContext SmsParsedResult(
                phoneNumber = phoneNumber,
                amount = null,
                rawMessage = rawMessage,
                timestamp = timestamp,
                isValid = false,
                reason = "No amount matching any existing voucher category found",
                matchedBySample = matchedBySample
            )
        }

        val amount = matchedAmounts.maxOrNull() ?: 0

        if (amount <= 0) {
            return@withContext SmsParsedResult(
                phoneNumber = phoneNumber,
                amount = null,
                rawMessage = rawMessage,
                timestamp = timestamp,
                isValid = false,
                reason = "Amount must be greater than 0",
                matchedBySample = matchedBySample
            )
        }

        return@withContext SmsParsedResult(
            phoneNumber = phoneNumber,
            amount = amount,
            rawMessage = rawMessage,
            timestamp = timestamp,
            isValid = true,
            reason = if (matchedBySample) "Success (matched sample rule)" else "Success",
            matchedBySample = matchedBySample
        )
    }

    internal fun findMatchingSampleRules(
        normalizedMessage: String,
        sampleRules: List<SmsSampleRule>
    ): List<SmsSampleRule> {
        if (sampleRules.isEmpty()) return emptyList()
        val smsSkeleton = skeletonize(normalizedMessage)
        if (smsSkeleton.isEmpty()) return emptyList()

        return sampleRules.filter { rule ->
            val sampleSkeleton = skeletonize(rule.sampleText)
            val meaningfulChars = sampleSkeleton.replace("#", "").replace(" ", "")
            if (meaningfulChars.length < 4) return@filter false

            if (smsSkeleton == sampleSkeleton) {
                true
            } else if (!sampleSkeleton.contains('#') && meaningfulChars.length >= 6) {
                smsSkeleton.contains(sampleSkeleton)
            } else {
                false
            }
        }
    }

    internal fun skeletonize(text: String): String {
        val ascii = normalizeDigits(text)
        return digitsRegex.replace(ascii, "#")
            .replace(whitespaceRegex, " ")
            .trim()
            .trimEnd('-', '#', ' ')
            .trim()
    }

    internal fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '٠'..'٩' -> sb.append(('0'.code + (ch.code - '٠'.code)).toChar())
                in '۰'..'۹' -> sb.append(('0'.code + (ch.code - '۰'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
