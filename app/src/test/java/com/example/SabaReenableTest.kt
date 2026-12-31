package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.entity.Voucher
import com.example.data.local.entity.VoucherCategory
import com.example.integration.ReenableRequestStore
import com.example.integration.SabaSyncProtocol
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SabaReenableTest {
    private val batchId = "22222222-2222-2222-2222-222222222222"

    @Test fun enableOnlyStillDisabledAndUploadsAvailable() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.appDao()
            val category = dao.insertCategory(VoucherCategory(name = "100", createdDate = 1))
            fun voucher(number: String, status: Int, remote: String) = Voucher(
                categoryId = category, voucherNumber = number, status = status,
                remoteId = remote, batchId = batchId, syncedStatus = status)
            val ids = dao.insertVouchers(listOf(
                voucher("disabled", 4, "11111111-1111-1111-1111-111111111111"),
                voucher("sent", 1, "33333333-3333-3333-3333-333333333333"),
                voucher("review", 2, "44444444-4444-4444-4444-444444444444"),
                voucher("reserved", 3, "55555555-5555-5555-5555-555555555555"),
                voucher("available", 0, "66666666-6666-6666-6666-666666666666")
            ))
            // Only the still-disabled voucher comes back; nothing else moves.
            assertEquals(1, dao.enableVoucher(ids[0]))
            assertEquals(0, dao.enableVoucher(ids[1]))
            assertEquals(0, dao.enableVoucher(ids[2]))
            assertEquals(0, dao.enableVoucher(ids[3]))
            assertEquals(0, dao.enableVoucher(ids[4]))
            assertEquals(0, dao.findVoucherByUsername("disabled")!!.status)
            assertEquals(1, dao.findVoucherByUsername("sent")!!.status)
            assertEquals(2, dao.findVoucherByUsername("review")!!.status)
            assertEquals(3, dao.findVoucherByUsername("reserved")!!.status)
            // Replay of the same enable command changes nothing further.
            assertEquals(0, dao.enableVoucher(ids[0]))
            // The re-enabled voucher queues for upload as 'available'
            // (syncedStatus is still 4) and shows available in the snapshot.
            val pending = dao.getVouchersForSync(500)
            assertEquals(listOf("disabled"), pending.map { it.voucherNumber })
            assertEquals("available", SabaSyncProtocol.statusName(pending.single().status))
            val snapshot = SabaSyncProtocol.inventorySnapshot(
                dao.getAllVouchersForBackup(), mapOf(category to "100"), "2027-01-01T00:00:00Z")
            val counts = snapshot.getJSONArray("counts")
            val rows = (0 until counts.length()).map { counts.getJSONObject(it) }
                .associateBy { it.getString("status") }
            assertEquals(2, rows.getValue("available").getInt("count"))
            assertFalse(rows.containsKey("disabled"))
            // And it is sellable again through the normal selection.
            assertNotNull(dao.getFirstAvailableVoucher(category))
        } finally { db.close() }
    }

    @Test fun enableAckCarriesResultAndDropsNonUuidIds() {
        val ack = SabaSyncProtocol.enableAck(
            "77777777-7777-7777-7777-777777777777",
            listOf("11111111-1111-1111-1111-111111111111", "not-a-uuid"),
            listOf("33333333-3333-3333-3333-333333333333"))
        assertEquals("77777777-7777-7777-7777-777777777777", ack.getString("id"))
        val result = ack.getJSONObject("result")
        assertEquals(1, result.getJSONArray("enabled").length())
        assertEquals("11111111-1111-1111-1111-111111111111", result.getJSONArray("enabled").getString(0))
        assertEquals("33333333-3333-3333-3333-333333333333", result.getJSONArray("skipped").getString(0))
    }

    @Test fun parseReenableResultsTolerantAndDropsBadEntries() {
        val response = JSONObject().put("reenableResults", JSONArray()
            .put(JSONObject().put("batchId", batchId).put("accepted", false)
                .put("reason", "صدرت دفعة بديلة عن هذه الكروت"))
            .put(JSONObject().put("id", "88888888-8888-8888-8888-888888888888").put("ok", true)
                .put("message", "قُبل الطلب"))
            .put(JSONObject().put("batchId", "not-a-uuid").put("accepted", true))
            .put(JSONObject().put("accepted", true)))
        val results = SabaSyncProtocol.parseReenableResults(response)
        assertEquals(2, results.size)
        assertEquals(batchId, results[0].batchId)
        assertFalse(results[0].accepted)
        assertEquals("صدرت دفعة بديلة عن هذه الكروت", results[0].reason)
        assertTrue(results[1].accepted)
        assertEquals("قُبل الطلب", results[1].reason)
        // No results field (older server) parses as empty, request stays pending.
        assertTrue(SabaSyncProtocol.parseReenableResults(JSONObject()).isEmpty())
    }

    @Test fun requestStoreQueuesOnceAndResultEndsPending() {
        val store = ReenableRequestStore(ApplicationProvider.getApplicationContext())
        assertTrue(store.queue(batchId))
        assertFalse(store.queue(batchId)) // already pending
        assertFalse(store.queue("not-a-uuid"))
        assertTrue(store.isPending(batchId))
        assertEquals(setOf(batchId), store.pending())

        store.recordResult(SabaSyncProtocol.ReenableResult(batchId, false, "صدرت دفعة بديلة"))
        assertFalse(store.isPending(batchId))
        assertTrue(store.pending().isEmpty())
        val last = store.lastResult(batchId)!!
        assertFalse(last.accepted)
        assertEquals("صدرت دفعة بديلة", last.reason)
        // The reason is delivered to the UI exactly once.
        val unseen = store.takeUnseen()
        assertEquals(1, unseen.size)
        assertEquals(batchId, unseen.single().batchId)
        assertTrue(store.takeUnseen().isEmpty())
        // After a result the batch can be requested again.
        assertTrue(store.queue(batchId))
    }
}
