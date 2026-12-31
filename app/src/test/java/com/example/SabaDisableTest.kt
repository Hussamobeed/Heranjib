package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.data.local.AppDatabase
import com.example.data.local.entity.Voucher
import com.example.data.local.entity.VoucherCategory
import com.example.integration.SabaSyncProtocol
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SabaDisableTest {
    private val batchId = "22222222-2222-2222-2222-222222222222"

    @Test fun disableOnlyStillAvailableAndNeverSoldAgain() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.appDao()
            val category = dao.insertCategory(VoucherCategory(name = "100", createdDate = 1))
            fun voucher(number: String, status: Int, remote: String) = Voucher(
                categoryId = category, voucherNumber = number, status = status,
                remoteId = remote, batchId = batchId, syncedStatus = status)
            val ids = dao.insertVouchers(listOf(
                voucher("available", 0, "11111111-1111-1111-1111-111111111111"),
                voucher("sent", 1, "33333333-3333-3333-3333-333333333333"),
                voucher("review", 2, "44444444-4444-4444-4444-444444444444"),
                voucher("reserved", 3, "55555555-5555-5555-5555-555555555555")
            ))
            // Only the still-available voucher is disabled.
            assertEquals(1, dao.disableVoucher(ids[0]))
            assertEquals(0, dao.disableVoucher(ids[1]))
            assertEquals(0, dao.disableVoucher(ids[2]))
            assertEquals(0, dao.disableVoucher(ids[3]))
            assertEquals(4, dao.findVoucherByUsername("available")!!.status)
            assertEquals(1, dao.findVoucherByUsername("sent")!!.status)
            assertEquals(2, dao.findVoucherByUsername("review")!!.status)
            assertEquals(3, dao.findVoucherByUsername("reserved")!!.status)
            assertEquals(batchId, dao.findVoucherByRemoteId("11111111-1111-1111-1111-111111111111")!!.batchId)
            // Disabled stock is excluded from sale selection and reservation.
            assertNull(dao.getFirstAvailableVoucher(category))
            assertEquals(0, dao.reserveVoucher(ids[0]))
            // The status change is queued for upload as 'disabled'.
            val pending = dao.getVouchersForSync(500)
            assertEquals(listOf("available"), pending.map { it.voucherNumber })
            assertEquals("disabled", SabaSyncProtocol.statusName(pending.single().status))
        } finally { db.close() }
    }

    @Test fun manualBatchDisableAvailableOnlyAndReenableBeforeSyncOnly() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.appDao()
            val category = dao.insertCategory(VoucherCategory(name = "100", createdDate = 1))
            fun voucher(number: String, status: Int, synced: Int = status) = Voucher(
                categoryId = category, voucherNumber = number, status = status,
                batchId = batchId, syncedStatus = synced)
            val ids = dao.insertVouchers(listOf(
                voucher("a1", 0), voucher("a2", 0), voucher("sold", 1),
                voucher("review", 2), voucher("reserved", 3),
                Voucher(categoryId = category, voucherNumber = "other", status = 0, syncedStatus = 0)
            ))
            // Whole-batch manual disable touches available of this batch only.
            assertEquals(2, dao.disableAvailableInBatch(batchId))
            assertEquals(4, dao.findVoucherByUsername("a1")!!.status)
            assertEquals(4, dao.findVoucherByUsername("a2")!!.status)
            assertEquals(1, dao.findVoucherByUsername("sold")!!.status)
            assertEquals(2, dao.findVoucherByUsername("review")!!.status)
            assertEquals(3, dao.findVoucherByUsername("reserved")!!.status)
            assertEquals(0, dao.findVoucherByUsername("other")!!.status)
            // Both disables queue for upload so the SABA mirror matches.
            assertEquals(listOf("a1", "a2"), dao.getVouchersForSync(500).map { it.voucherNumber })
            // Undo works before sync (syncedStatus still 0)...
            assertEquals(1, dao.reenableVoucher(ids[0]))
            assertEquals(0, dao.findVoucherByUsername("a1")!!.status)
            // ...but not after the disable was uploaded (syncedStatus = 4).
            dao.ackVoucher(ids[1], 4)
            assertEquals(0, dao.reenableVoucher(ids[1]))
            assertEquals(4, dao.findVoucherByUsername("a2")!!.status)
            assertEquals(5, dao.getVouchersByBatchId(batchId).size)
        } finally { db.close() }
    }

    @Test fun statusNamesMatchServerProtocol() {
        assertEquals("available", SabaSyncProtocol.statusName(0))
        assertEquals("sent", SabaSyncProtocol.statusName(1))
        assertEquals("unknown", SabaSyncProtocol.statusName(2))
        assertEquals("reserved", SabaSyncProtocol.statusName(3))
        assertEquals("disabled", SabaSyncProtocol.statusName(4))
    }

    @Test fun disableAckCarriesResultAndDropsNonUuidIds() {
        val ack = SabaSyncProtocol.disableAck(
            "66666666-6666-6666-6666-666666666666",
            listOf("11111111-1111-1111-1111-111111111111", "not-a-uuid"),
            listOf("33333333-3333-3333-3333-333333333333"))
        assertEquals("66666666-6666-6666-6666-666666666666", ack.getString("id"))
        val result = ack.getJSONObject("result")
        assertEquals(1, result.getJSONArray("disabled").length())
        assertEquals("11111111-1111-1111-1111-111111111111", result.getJSONArray("disabled").getString(0))
        assertEquals("33333333-3333-3333-3333-333333333333", result.getJSONArray("skipped").getString(0))
    }

    @Test fun inventorySnapshotGroupsByCategoryBatchAndStatus() {
        fun voucher(number: String, categoryId: Long, status: Int, batch: String?) = Voucher(
            categoryId = categoryId, voucherNumber = number, status = status, batchId = batch)
        val snapshot = SabaSyncProtocol.inventorySnapshot(
            listOf(
                voucher("a", 1, 0, batchId),
                voucher("b", 1, 0, batchId),
                voucher("c", 1, 4, batchId),
                voucher("d", 1, 1, null),
                voucher("e", 2, 0, null),
                voucher("f", 3, 0, null) // non-numeric category: omitted
            ),
            mapOf(1L to "100", 2L to "200", 3L to "gift"),
            "2027-01-01T00:00:00Z")
        assertEquals("2027-01-01T00:00:00Z", snapshot.getString("generatedAt"))
        val counts = snapshot.getJSONArray("counts")
        assertEquals(4, counts.length())
        val rows = (0 until counts.length()).map { counts.getJSONObject(it) }
            .associateBy { Triple(it.getString("category"), if (it.isNull("batchId")) null else it.getString("batchId"), it.getString("status")) }
        assertEquals(2, rows.getValue(Triple("100", batchId, "available")).getInt("count"))
        assertEquals(1, rows.getValue(Triple("100", batchId, "disabled")).getInt("count"))
        assertEquals(1, rows.getValue(Triple("100", null, "sent")).getInt("count"))
        assertEquals(1, rows.getValue(Triple("200", null, "available")).getInt("count"))
        // Legacy rows serialize batchId as JSON null, not the string "null".
        assertTrue(rows.getValue(Triple("100", null, "sent")).get("batchId") === JSONObject.NULL)
    }

    @Test fun versionNineMigrationAddsBatchIdAndPreservesStock() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext())
            .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE vouchers(id INTEGER PRIMARY KEY,categoryId INTEGER,voucherNumber TEXT,status INTEGER,remoteId TEXT)")
                    db.execSQL("INSERT INTO vouchers VALUES(1,1,'00123',0,'11111111-1111-1111-1111-111111111111')")
                    db.execSQL("INSERT INTO vouchers VALUES(2,1,'00456',1,NULL)")
                }
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build())
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_9_10.migrate(db)
            db.query("SELECT voucherNumber,status,batchId FROM vouchers ORDER BY id").use {
                assertTrue(it.moveToFirst()); assertEquals("00123", it.getString(0)); assertEquals(0, it.getInt(1)); assertTrue(it.isNull(2))
                assertTrue(it.moveToNext()); assertEquals("00456", it.getString(0)); assertEquals(1, it.getInt(1)); assertTrue(it.isNull(2))
            }
        } finally { helper.close() }
    }
}
