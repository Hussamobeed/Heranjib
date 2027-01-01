package com.example.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Display metadata for one SABA batch (um_batches id), shown on the
 * Settings «إدارة الدفعات» screen so the worker can recognise a batch
 * before stopping it. Every field except the id may be missing: batches
 * assigned before 3.5.1 have no row until a sync backfills `batchesMeta`,
 * and the server may send nulls. The UI falls back to the voucher
 * category/profile and «غير معروف» for the import date.
 */
@Entity(tableName = "batch_meta")
data class BatchMeta(
    @PrimaryKey val batchId: String,
    val name: String? = null,
    val profile: String? = null,
    val price: Int? = null,
    /** Epoch millis the batch was imported into SABA/the router, if known. */
    val importedAt: Long? = null,
    val quantity: Int? = null
)
