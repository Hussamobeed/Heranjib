package com.example.core.parser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SmsSampleRule(
    val id: String,
    val sampleText: String,
    val linkedPhone: String,
    val createdAt: Long = System.currentTimeMillis()
)

class SmsSampleRuleStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getAll(): List<SmsSampleRule> {
        val raw = prefs.getString(KEY_RULES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").ifBlank { continue }
                    val sampleText = obj.optString("sampleText", "").ifBlank { continue }
                    val linkedPhone = obj.optString("linkedPhone", "").ifBlank { continue }
                    val createdAt = obj.optLong("createdAt", 0L)
                    add(SmsSampleRule(id = id, sampleText = sampleText, linkedPhone = linkedPhone, createdAt = createdAt))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(sampleText: String, linkedPhone: String): SmsSampleRule {
        val cleanSample = sampleText.trim()
        val cleanPhone = SmsParserEngine.normalizeDigits(linkedPhone).trim()
        require(cleanSample.isNotEmpty()) { "أدخل نص الرسالة النموذجية" }
        require(SmsParserEngine.skeletonize(cleanSample).replace("#", "").replace(" ", "").length >= 4) {
            "النموذج قصير جداً؛ أدخل نصاً واضحاً يميز العميل"
        }
        require(PHONE_PATTERN.matches(cleanPhone)) {
            "رقم الهاتف يجب أن يكون 9 أرقام ويبدأ بـ 7"
        }

        val existing = getAll().toMutableList()
        val newSkeleton = SmsParserEngine.skeletonize(cleanSample)
        // Replace if an identical skeleton already exists
        existing.removeAll { SmsParserEngine.skeletonize(it.sampleText) == newSkeleton }

        val rule = SmsSampleRule(
            id = UUID.randomUUID().toString(),
            sampleText = cleanSample,
            linkedPhone = cleanPhone,
            createdAt = System.currentTimeMillis()
        )
        existing.add(0, rule)
        saveAll(existing)
        return rule
    }

    fun delete(id: String) {
        val remaining = getAll().filterNot { it.id == id }
        saveAll(remaining)
    }

    private fun saveAll(rules: List<SmsSampleRule>) {
        val arr = JSONArray()
        for (rule in rules) {
            arr.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("sampleText", rule.sampleText)
                    .put("linkedPhone", rule.linkedPhone)
                    .put("createdAt", rule.createdAt)
            )
        }
        prefs.edit().putString(KEY_RULES, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "sms_sample_rules_prefs"
        private const val KEY_RULES = "rules_json"
        private val PHONE_PATTERN = Regex("^7\\d{8}$")
    }
}
