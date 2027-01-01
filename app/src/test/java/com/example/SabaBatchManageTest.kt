package com.example

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.entity.BatchMeta
import com.example.data.local.entity.Voucher
import com.example.data.local.entity.VoucherCategory
import com.example.integration.SabaSyncProtocol
import com.example.ui.batches.BatchGrouping
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class SabaBatchManageTest {
    private val batchA = "aaaaaaaa-1111-2222-3333-444444444444"
    private val batchB = "bbbbbbbb-1111-2222-3333-444444444444"

    private fun voucher(
        number: String, categoryId: Long, status: Int,
        batchId: String? = null, profile: String = "", synced: Int = status
    ) = Voucher(
        categoryId = categoryId, voucherNumber = number, status = status,
        batchId = batchId, profile = profile, syncedStatus = synced
    )

    @Test fun groupingShowsRecognisableBatchAndLegacyPerCategory() {
        val vouchers = listOf(
            voucher("a1", 1, 0, batchA, profile = "100"),
            voucher("a2", 1, 0, batchA),
            voucher("a3", 1, 1, batchA),
            voucher("a4", 1, 4, batchA, synced = 0),
            voucher("b1", 2, 0, batchB),
            voucher("old1", 1, 0),
            voucher("old2", 1, 1),
            voucher("old3", 2, 0)
        )
        val metas = listOf(BatchMeta(
            batchId = batchA, name = "دفعة الصباح", profile = "ali", price = 100,
            importedAt = 1_767_268_800_000L, quantity = 50))
        val summaries = BatchGrouping.group(vouchers, metas, mapOf(1L to "100", 2L to "200"))

        // Real batches first (known import date before unknown), legacy last.
        assertEquals(listOf(batchA, batchB, "legacy:1", "legacy:2"), summaries.map { it.key })

        val a = summaries[0]
        assertEquals("دفعة الصباح", a.name)
        assertEquals("AAAAAAAA", a.shortNumber)
        assertEquals("ali", a.profile)
        assertEquals("100", a.price)
        assertEquals(50, a.quantity)
        assertTrue(a.importedAtLabel.startsWith("2026-01-01"))
        assertEquals(2, a.counts.available)
        assertEquals(1, a.counts.sent)
        assertEquals(1, a.counts.disabled)
        assertEquals(1, a.counts.disabledNotSynced)
        assertEquals(4, a.counts.total)

        // No metadata yet: fall back to category/profile, date unknown.
        val b = summaries[1]
        assertEquals("دفعة فئة 200", b.name)
        assertEquals("BBBBBBBB", b.shortNumber)
        assertEquals("200", b.profile)
        assertEquals("200", b.price)
        assertEquals(BatchGrouping.UNKNOWN, b.importedAtLabel)
        assertEquals(1, b.counts.available)

        val legacy = summaries[2]
        assertTrue(legacy.isLegacy)
        assertEquals("كروت قديمة بدون دفعة — فئة 100", legacy.name)
        assertEquals("بدون رقم", legacy.shortNumber)
        assertEquals(1, legacy.counts.available)
        assertEquals(1, legacy.counts.sent)
    }

    @Test fun confirmStaysDisabledUntilReadAndUnderstoodTicked() {
        assertFalse(BatchGrouping.confirmEnabled(false))
        assertTrue(BatchGrouping.confirmEnabled(true))
    }

    @Test fun sampleShowsFirstTenAndAllShowsEverything() {
        val cards = (1..25).map { voucher("c$it", 1, 0, batchA) }
        assertEquals(10, BatchGrouping.visibleCards(cards, showAll = false).size)
        assertEquals("c1", BatchGrouping.visibleCards(cards, showAll = false).first().voucherNumber)
        assertEquals(25, BatchGrouping.visibleCards(cards, showAll = true).size)
        assertEquals("متاح", BatchGrouping.statusLabel(0))
        assertEquals("مباع", BatchGrouping.statusLabel(1))
        assertEquals("معطّل", BatchGrouping.statusLabel(4))
        assertEquals("معطّل — طلب إعادة التفعيل قيد الانتظار", BatchGrouping.statusLabel(4, true))
    }

    @Test fun parseBatchesMetaToleratesNullsAndFormats() {
        val response = JSONObject(
            """{"batchesMeta":[
              {"batchId":"$batchA","name":"دفعة الصباح","profile":"ali","price":100,
               "importedAt":"2026-01-01T08:00:00Z","quantity":50},
              {"batchId":"$batchB","name":null,"profile":null,"price":"200",
               "importedAt":1767225600,"quantity":null},
              {"batchId":"not-a-uuid","name":"x"},
              {"name":"no id"}
            ]}""")
        val metas = SabaSyncProtocol.parseBatchesMeta(response)
        assertEquals(2, metas.size)
        assertEquals("دفعة الصباح", metas[0].name)
        assertEquals("ali", metas[0].profile)
        assertEquals(100, metas[0].price)
        assertEquals(50, metas[0].quantity)
        assertEquals(1_767_254_400_000L, metas[0].importedAt)
        assertNull(metas[1].name)
        assertNull(metas[1].profile)
        assertEquals(200, metas[1].price)
        assertEquals(1_767_225_600_000L, metas[1].importedAt) // seconds -> millis
        assertNull(metas[1].quantity)
        // Older server without the field: empty, sync unaffected.
        assertTrue(SabaSyncProtocol.parseBatchesMeta(JSONObject()).isEmpty())
    }

    @Test fun assignMetaFallsBackAndMergeNeverErasesKnownFields() {
        val command = JSONObject(
            """{"kind":"assign","category":"100","price":100,
                "meta":{"name":"دفعة المساء"}}""")
        val meta = SabaSyncProtocol.parseAssignBatchMeta(
            command, batchA, "100", 100, userCount = 30,
            firstProfile = "100", arrivedAtMillis = 1_767_225_600_000L)!!
        assertEquals("دفعة المساء", meta.name)
        assertEquals("100", meta.profile)
        assertEquals(100, meta.price)
        assertEquals(30, meta.quantity)
        assertEquals(1_767_225_600_000L, meta.importedAt)
        assertNull(SabaSyncProtocol.parseAssignBatchMeta(
            command, null, "100", 100, 30, "100", 0L))

        val merged = SabaSyncProtocol.mergeBatchMeta(
            meta, BatchMeta(batchId = batchA, importedAt = 1_767_300_000_000L))
        assertEquals("دفعة المساء", merged.name) // partial update keeps known name
        assertEquals(1_767_300_000_000L, merged.importedAt)
    }

    @Test fun legacyStopAndBatchUndoBeforeSyncOnly() = runTest {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AppDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val dao = db.appDao()
            val cat100 = dao.insertCategory(VoucherCategory(name = "100", createdDate = 1))
            val cat200 = dao.insertCategory(VoucherCategory(name = "200", createdDate = 1))
            dao.insertVouchers(listOf(
                voucher("old-a", cat100, 0, synced = 0),
                voucher("old-sold", cat100, 1, synced = 1),
                voucher("old-other-price", cat200, 0, synced = 0),
                voucher("batch-a", cat100, 0, batchA, synced = 0),
                voucher("batch-b", cat100, 0, batchA, synced = 0)
            ))
            // Stopping a legacy group touches only its own price's available cards.
            assertEquals(1, dao.disableAvailableWithoutBatch(cat100))
            assertEquals(4, dao.findVoucherByUsername("old-a")!!.status)
            assertEquals(1, dao.findVoucherByUsername("old-sold")!!.status)
            assertEquals(0, dao.findVoucherByUsername("old-other-price")!!.status)
            assertEquals(0, dao.findVoucherByUsername("batch-a")!!.status)
            // Undo before sync works for the legacy group...
            assertEquals(1, dao.reenableLegacyBeforeSync(cat100))
            assertEquals(0, dao.findVoucherByUsername("old-a")!!.status)

            // ...and for a whole batch, but not after the disable was uploaded.
            assertEquals(2, dao.disableAvailableInBatch(batchA))
            assertEquals(2, dao.reenableBatchBeforeSync(batchA))
            assertEquals(2, dao.disableAvailableInBatch(batchA))
            dao.getVouchersByBatchId(batchA).forEach { dao.ackVoucher(it.id, 4) }
            assertEquals(0, dao.reenableBatchBeforeSync(batchA))

            // Batch metadata round-trips.
            dao.upsertBatchMeta(BatchMeta(batchA, "دفعة الصباح", "ali", 100, 123L, 50))
            assertEquals("دفعة الصباح", dao.getBatchMeta(batchA)!!.name)
            assertEquals(1, dao.getAllBatchMeta().size)
        } finally { db.close() }
    }

    @Test fun versionTenMigrationAddsBatchMetaAndPreservesStock() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(
                ApplicationProvider.getApplicationContext())
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE vouchers (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "categoryId INTEGER NOT NULL, voucherNumber TEXT NOT NULL, " +
                                "status INTEGER NOT NULL, batchId TEXT)")
                        db.execSQL(
                            "INSERT INTO vouchers (categoryId, voucherNumber, status, batchId) " +
                                "VALUES (1, 'keep-me', 0, '$batchA')")
                    }
                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase, old: Int, new: Int) {}
                }).build())
        val db = helper.writableDatabase
        AppDatabase.MIGRATION_10_11.migrate(db)
        db.query("SELECT voucherNumber, batchId FROM vouchers").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("keep-me", cursor.getString(0))
            assertEquals(batchA, cursor.getString(1))
        }
        db.execSQL(
            "INSERT INTO batch_meta (batchId, name, profile, price, importedAt, quantity) " +
                "VALUES ('$batchA', 'دفعة', 'ali', 100, 123, 50)")
        db.query("SELECT name, price FROM batch_meta").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("دفعة", cursor.getString(0))
            assertEquals(100, cursor.getInt(1))
        }
        helper.close()
    }
}
