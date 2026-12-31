package com.example.integration

import com.example.data.local.entity.Voucher
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Wire format shared with the SABA api (v192) phone sync.
 *
 * Local voucher status: 0 available, 1 sent, 2 review/unknown,
 * 3 reserved (sending), 4 disabled by a batch-replacement command.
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
