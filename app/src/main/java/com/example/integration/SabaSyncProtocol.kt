package com.example.integration

import com.example.data.local.entity.Voucher
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Wire format shared with the SABA api phone sync.
 *
 * Local voucher status: 0 available, 1 sent, 2 review/unknown,
 * 3 reserved (sending), 4 disabled (batch replacement or manual disable;
 * back to available only via a server enable command, or in-app before
 * the disable reached SABA).
 */
object SabaSyncProtocol {
    const val STATUS_AVAILABLE = 0
    const val STATUS_SENT = 1
    const val STATUS_REVIEW = 2
    const val STATUS_RESERVED = 3
    const val STATUS_DISABLED = 4

    fun statusName(status: Int): String = when (status) {
        STATUS_AVAILABLE -> "available"
        STATUS_SENT -> "sent"
        STATUS_RESERVED -> "reserved"
        STATUS_DISABLED -> "disabled"
        else -> "unknown"
    }

    /** Server ack validation rejects non-UUID ids, so never report one. */
    fun isUuid(value: String?): Boolean =
        !value.isNullOrBlank() && runCatching { UUID.fromString(value) }.isSuccess

    /**
     * Acknowledgement for a disable command. [disabledIds] are the remote ids
     * now disabled on the phone (including ones already disabled by an earlier
     * delivery of the same command, so a lost ack does not shrink the
     * replacement); [skippedIds] were sold, reserved, under review, or not
     * found locally and were left untouched.
     */
    fun disableAck(commandId: String, disabledIds: Collection<String>, skippedIds: Collection<String>): JSONObject =
        JSONObject()
            .put("id", commandId)
            .put(
                "result", JSONObject()
                    .put("disabled", JSONArray(disabledIds.filter(::isUuid)))
                    .put("skipped", JSONArray(skippedIds.filter(::isUuid)))
            )

    /**
     * Acknowledgement for an enable command (safe re-enable of a disabled
     * batch). [enabledIds] are the remote ids now available on the phone
     * (including ones already re-enabled by an earlier delivery of the same
     * command, so a lost ack does not shrink the result); [skippedIds] were
     * sold, reserved, under review, or not found locally and were left
     * untouched. Only a still-disabled voucher may become available again.
     */
    fun enableAck(commandId: String, enabledIds: Collection<String>, skippedIds: Collection<String>): JSONObject =
        JSONObject()
            .put("id", commandId)
            .put(
                "result", JSONObject()
                    .put("enabled", JSONArray(enabledIds.filter(::isUuid)))
                    .put("skipped", JSONArray(skippedIds.filter(::isUuid)))
            )

    /** One server answer to an in-app re-enable request for a batch. */
    data class ReenableResult(val batchId: String, val accepted: Boolean, val reason: String)

    /**
     * Parse `reenableResults` from a sync (or poll) response. Tolerant about
     * field names so a server wording change does not stall sync: the batch
     * id may be `batchId` or `id`, acceptance `accepted`/`ok`/`success`
     * (absent means accepted only when no reason is present), and the Arabic
     * explanation `reason`/`message`/`error`. Entries without a UUID batch
     * id are dropped.
     */
    fun parseReenableResults(response: JSONObject): List<ReenableResult> {
        val array = response.optJSONArray("reenableResults") ?: return emptyList()
        val results = mutableListOf<ReenableResult>()
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val batchId = entry.optString("batchId").ifBlank { entry.optString("id") }
            if (!isUuid(batchId)) continue
            val reason = entry.optString("reason")
                .ifBlank { entry.optString("message") }
                .ifBlank { entry.optString("error") }
            val accepted = when {
                entry.has("accepted") -> entry.optBoolean("accepted")
                entry.has("ok") -> entry.optBoolean("ok")
                entry.has("success") -> entry.optBoolean("success")
                else -> reason.isBlank()
            }
            results.add(ReenableResult(batchId, accepted, reason))
        }
        return results
    }

    /**
     * Full local inventory grouped by category, SABA batch and status.
     * Legacy vouchers without a batch report a null batchId. Rows whose
     * category is not a numeric amount are omitted because the server rejects
     * the whole snapshot for them; such stock cannot sync as vouchers either.
     */
    fun inventorySnapshot(vouchers: List<Voucher>, categoryNames: Map<Long, String>, generatedAt: String): JSONObject {
        fun grouped(withBatch: Boolean): Map<Triple<String, String?, String>, Int> =
            vouchers.mapNotNull { voucher ->
                val category = categoryNames[voucher.categoryId] ?: return@mapNotNull null
                if (!category.matches(Regex("\\d{1,6}"))) return@mapNotNull null
                val batchId = if (withBatch) voucher.batchId?.takeIf(::isUuid) else null
                Triple(category, batchId, statusName(voucher.status))
            }.groupingBy { it }.eachCount()

        // The server accepts at most 1000 count rows; fall back to
        // category/status totals (batchId null) rather than failing sync.
        var counts = grouped(withBatch = true)
        if (counts.size > 1000) counts = grouped(withBatch = false)

        val rows = JSONArray()
        for ((key, count) in counts.entries.sortedWith(
            compareBy({ it.key.first.toInt() }, { it.key.second ?: "" }, { it.key.third })
        )) {
            rows.put(
                JSONObject()
                    .put("category", key.first)
                    .put("batchId", key.second ?: JSONObject.NULL)
                    .put("status", key.third)
                    .put("count", count)
            )
        }
        return JSONObject().put("generatedAt", generatedAt).put("counts", rows)
    }
}
