package com.example.integration

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * In-app re-enable requests for batches whose disable already reached SABA.
 *
 * The phone never re-enables such a batch by itself: it queues the batch id
 * here, the next sync sends it as `reenableRequests: [batchId]`, and SABA
 * answers in `reenableResults` with an Arabic reason. Only when SABA accepts
 * (no replacement issued, nothing sold meanwhile) does an `enable` command
 * come back through poll and flip still-disabled vouchers to available.
 *
 * Pending requests survive process death and failed syncs; a request leaves
 * the pending set only when the server returns a result for its batch.
 * Results are kept until the UI has shown the reason once.
 */
class ReenableRequestStore(context: Context) {
    private val prefs = context.getSharedPreferences("heranjib_reenable", Context.MODE_PRIVATE)

    data class StoredResult(val batchId: String, val accepted: Boolean, val reason: String, val at: Long)

    /** Queue a request. Returns false when one is already pending. */
    @Synchronized
    fun queue(batchId: String): Boolean {
        if (!SabaSyncProtocol.isUuid(batchId)) return false
        val pending = pending().toMutableSet()
        if (!pending.add(batchId)) return false
        prefs.edit().putStringSet(KEY_PENDING, pending).commit()
        return true
    }

    @Synchronized
    fun pending(): Set<String> =
        prefs.getStringSet(KEY_PENDING, emptySet())?.filter { SabaSyncProtocol.isUuid(it) }?.toSet() ?: emptySet()

    fun isPending(batchId: String?): Boolean = batchId != null && batchId in pending()

    /**
     * Record a server result: the batch leaves the pending set, the reason
     * becomes the batch's last result and is queued for one UI display.
     */
    @Synchronized
    fun recordResult(result: SabaSyncProtocol.ReenableResult) {
        val stored = StoredResult(result.batchId, result.accepted, result.reason, System.currentTimeMillis())
        val pending = pending().toMutableSet().apply { remove(result.batchId) }
        val last = JSONObject(prefs.getString(KEY_LAST, "{}") ?: "{}")
        last.put(result.batchId, stored.toJson())
        val unseen = JSONArray(prefs.getString(KEY_UNSEEN, "[]") ?: "[]").put(stored.toJson())
        prefs.edit()
            .putStringSet(KEY_PENDING, pending)
            .putString(KEY_LAST, last.toString())
            .putString(KEY_UNSEEN, unseen.toString())
            .commit()
    }

    @Synchronized
    fun lastResult(batchId: String?): StoredResult? {
        if (batchId == null) return null
        val entry = JSONObject(prefs.getString(KEY_LAST, "{}") ?: "{}").optJSONObject(batchId) ?: return null
        return entry.toStoredResult()
    }

    /** Results not yet shown in the UI; taking them marks them shown. */
    @Synchronized
    fun takeUnseen(): List<StoredResult> {
        val array = JSONArray(prefs.getString(KEY_UNSEEN, "[]") ?: "[]")
        if (array.length() == 0) return emptyList()
        prefs.edit().putString(KEY_UNSEEN, "[]").commit()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.toStoredResult() }
    }

    private fun StoredResult.toJson(): JSONObject = JSONObject()
        .put("batchId", batchId).put("accepted", accepted).put("reason", reason).put("at", at)

    private fun JSONObject.toStoredResult(): StoredResult? {
        val batchId = optString("batchId")
        if (!SabaSyncProtocol.isUuid(batchId)) return null
        return StoredResult(batchId, optBoolean("accepted"), optString("reason"), optLong("at"))
    }

    private companion object {
        const val KEY_PENDING = "pending"
        const val KEY_LAST = "last"
        const val KEY_UNSEEN = "unseen"
    }
}
