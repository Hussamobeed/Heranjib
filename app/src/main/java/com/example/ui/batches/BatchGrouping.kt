package com.example.ui.batches

import com.example.data.local.entity.BatchMeta
import com.example.data.local.entity.Voucher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure grouping/labelling logic for the Settings «إدارة الدفعات» screen.
 * Kept free of Android views so it is unit-testable: the worker must be
 * able to recognise a batch (name, short number, profile, price, import
 * date, how many cards remain) before stopping it.
 */
object BatchGrouping {

    const val SAMPLE_SIZE = 10
    const val UNKNOWN = "غير معروف"

    data class Counts(
        val available: Int,
        val sent: Int,
        val reviewOrReserved: Int,
        val disabled: Int,
        /** Disabled locally but the disable has not reached SABA yet. */
        val disabledNotSynced: Int,
        val total: Int
    )

    data class Summary(
        /** Stable key: the batchId, or "legacy:<categoryId>" for no-batch cards. */
        val key: String,
        /** Null for legacy cards that predate batch assignment. */
        val batchId: String?,
        val categoryId: Long?,
        val name: String,
        val shortNumber: String,
        val profile: String,
        /** Price/category label, e.g. "100". */
        val price: String,
        val importedAt: Long?,
        val importedAtLabel: String,
        val quantity: Int?,
        val counts: Counts
    ) {
        val isLegacy: Boolean get() = batchId == null
    }

    fun countsOf(cards: List<Voucher>): Counts = Counts(
        available = cards.count { it.status == 0 },
        sent = cards.count { it.status == 1 },
        reviewOrReserved = cards.count { it.status == 2 || it.status == 3 },
        disabled = cards.count { it.status == 4 },
        disabledNotSynced = cards.count { it.status == 4 && it.syncedStatus != 4 },
        total = cards.size
    )

    /** Short human number for a batch id: first UUID segment, upper-cased. */
    fun shortNumber(batchId: String?): String =
        batchId?.takeIf { it.isNotBlank() }?.substringBefore('-')?.uppercase(Locale.ROOT)
            ?.takeIf { it.isNotBlank() } ?: "بدون رقم"

    fun formatImportDate(importedAt: Long?): String =
        if (importedAt == null || importedAt <= 0) UNKNOWN
        else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(importedAt))

    /**
     * Group every voucher into its batch. Cards without a batchId are
     * grouped per category as clearly-labelled legacy groups (their price
     * stays recognisable and stopping one legacy group never touches
     * another price). Real batches sort newest import first (unknown date
     * last among them); legacy groups always come after real batches.
     */
    fun group(
        vouchers: List<Voucher>,
        metas: List<BatchMeta>,
        categoryNames: Map<Long, String>
    ): List<Summary> {
        val metaById = metas.associateBy { it.batchId }
        val summaries = mutableListOf<Summary>()

        val byBatch = vouchers.filter { !it.batchId.isNullOrBlank() }.groupBy { it.batchId!! }
        for ((batchId, cards) in byBatch) {
            val meta = metaById[batchId]
            val categoryName = cards.firstNotNullOfOrNull { categoryNames[it.categoryId] }
            val price = meta?.price?.toString() ?: categoryName ?: UNKNOWN
            val profile = meta?.profile?.takeIf { it.isNotBlank() }
                ?: cards.firstNotNullOfOrNull { it.profile.takeIf { p -> p.isNotBlank() } }
                ?: price
            val name = meta?.name?.takeIf { it.isNotBlank() }
                ?: "دفعة فئة $price"
            summaries += Summary(
                key = batchId,
                batchId = batchId,
                categoryId = cards.firstOrNull()?.categoryId,
                name = name,
                shortNumber = shortNumber(batchId),
                profile = profile,
                price = price,
                importedAt = meta?.importedAt,
                importedAtLabel = formatImportDate(meta?.importedAt),
                quantity = meta?.quantity,
                counts = countsOf(cards)
            )
        }

        val legacyByCategory = vouchers.filter { it.batchId.isNullOrBlank() }.groupBy { it.categoryId }
        for ((categoryId, cards) in legacyByCategory) {
            val price = categoryNames[categoryId] ?: UNKNOWN
            val profile = cards.firstNotNullOfOrNull { it.profile.takeIf { p -> p.isNotBlank() } } ?: price
            summaries += Summary(
                key = "legacy:$categoryId",
                batchId = null,
                categoryId = categoryId,
                name = "كروت قديمة بدون دفعة — فئة $price",
                shortNumber = shortNumber(null),
                profile = profile,
                price = price,
                importedAt = null,
                importedAtLabel = UNKNOWN,
                quantity = null,
                counts = countsOf(cards)
            )
        }

        return summaries.sortedWith(
            compareBy<Summary> { it.isLegacy }
                .thenByDescending { it.importedAt ?: Long.MIN_VALUE }
                .thenBy { it.name }
        )
    }

    /** Cards shown in the batch detail: a sample of the first [SAMPLE_SIZE], or all. */
    fun visibleCards(cards: List<Voucher>, showAll: Boolean): List<Voucher> =
        if (showAll) cards else cards.take(SAMPLE_SIZE)

    fun statusLabel(status: Int, reenablePending: Boolean = false): String = when (status) {
        0 -> "متاح"
        1 -> "مباع"
        2 -> "قيد المراجعة"
        3 -> "محجوز (قيد الإرسال)"
        4 -> if (reenablePending) "معطّل — طلب إعادة التفعيل قيد الانتظار" else "معطّل"
        else -> "غير معروف"
    }

    /**
     * The red stop/re-enable warning may only be approved after the worker
     * ticks «قرأت وفهمت». The approve button stays grey/disabled until then.
     */
    fun confirmEnabled(readAndUnderstoodChecked: Boolean): Boolean = readAndUnderstoodChecked
}
