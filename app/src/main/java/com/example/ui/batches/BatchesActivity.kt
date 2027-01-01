package com.example.ui.batches

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.R
import com.example.data.local.AppDatabase
import com.example.data.local.dao.AppDao
import com.example.data.local.entity.Voucher
import com.example.integration.ReenableRequestStore
import com.example.integration.SabaLink
import com.example.worker.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings «إدارة الدفعات»: the one place a worker stops or re-enables a
 * batch. Each batch is recognisable before anything is pressed — name,
 * short number, profile, price, import date and how many cards remain —
 * and opening it lists a sample (or all) of its cards. Stopping shows a
 * red warning whose approve button stays grey/disabled until the worker
 * ticks «قرأت وفهمت». Only still-available cards are disabled; sold cards
 * are never touched and reserved/under-review cards are skipped.
 */
class BatchesActivity : AppCompatActivity() {

    private lateinit var dao: AppDao
    private lateinit var reenableStore: ReenableRequestStore
    private var openKey: String? = null
    private var showAllCards = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dao = AppDatabase.getDatabase(this).appDao()
        reenableStore = ReenableRequestStore(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openKey != null) showList() else finish()
            }
        })
        showList()
        // Server answers to re-enable requests arrive through background
        // sync; surface the Arabic reason once while this screen is open.
        lifecycleScope.launch {
            while (true) {
                val results = reenableStore.takeUnseen()
                if (results.isNotEmpty()) {
                    val message = results.joinToString("\n\n") { result ->
                        (if (result.accepted) "قُبل طلب إعادة تفعيل الدفعة." else "رُفض طلب إعادة تفعيل الدفعة.") +
                            if (result.reason.isBlank()) "" else "\n${result.reason}"
                    }
                    AlertDialog.Builder(this@BatchesActivity)
                        .setTitle("طلب إعادة التفعيل")
                        .setMessage(message)
                        .setPositiveButton("موافق") { _, _ -> refresh() }
                        .show()
                }
                delay(4000)
            }
        }
    }

    // ---------- data ----------

    private suspend fun loadSummaries(): List<BatchGrouping.Summary> = withContext(Dispatchers.IO) {
        BatchGrouping.group(
            dao.getAllVouchersForBackup(),
            dao.getAllBatchMeta(),
            dao.getAllCategoriesList().associate { it.id to it.name }
        )
    }

    private suspend fun loadCards(summary: BatchGrouping.Summary): List<Voucher> =
        withContext(Dispatchers.IO) {
            if (summary.batchId != null) dao.getVouchersByBatchId(summary.batchId)
            else dao.getVouchersWithoutBatch(summary.categoryId ?: -1L)
        }

    private fun refresh() {
        val key = openKey
        if (key == null) showList() else showDetail(key)
    }

    private fun nudgeSync() {
        if (SabaLink(this).configured) SyncWorker.enqueue(this)
    }

    // ---------- list ----------

    private fun showList() {
        openKey = null
        showAllCards = false
        val root = pageRoot()
        root.addView(title("إدارة الدفعات"))
        root.addView(subtitle("اضغط لعرض كروت الدفعة في قائمة منظمة، أو لإيقافها. الإيقاف يعطّل الكروت المتاحة فقط، والمباع لا يُمس."))
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(container)
        setContentView(scroll(root))
        lifecycleScope.launch {
            val summaries = loadSummaries()
            if (openKey != null) return@launch
            if (summaries.isEmpty()) {
                container.addView(subtitle("لا توجد دفعات أو كروت في المخزون حالياً."))
            }
            for (summary in summaries) container.addView(batchCard(summary))
        }
    }

    private fun batchCard(summary: BatchGrouping.Summary): View {
        val counts = summary.counts
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(color(R.color.m3_surface))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener { showDetail(summary.key) }
        }
        card.addView(text(summary.name, 17f, bold = true, colorRes = R.color.m3_primary))
        card.addView(text(
            "رقم الدفعة: ${summary.shortNumber}   •   البروفايل: ${summary.profile}   •   السعر: ${summary.price}",
            14f))
        card.addView(text("تاريخ الاستيراد: ${summary.importedAtLabel}", 14f))
        card.addView(text(
            "المتبقي متاحاً: ${counts.available}" +
                "   •   مباع: ${counts.sent}" +
                "   •   معطّل: ${counts.disabled}" +
                if (counts.reviewOrReserved > 0) "   •   محجوز/مراجعة: ${counts.reviewOrReserved}" else "",
            14f, bold = true))
        if (summary.batchId != null && summary.batchId in reenableStore.pending()) {
            card.addView(text("طلب إعادة التفعيل قيد الانتظار…", 13f, colorRes = R.color.m3_on_surface_variant))
        }
        return card
    }

    // ---------- detail ----------

    private fun showDetail(key: String) {
        openKey = key
        val root = pageRoot()
        root.addView(Button(this).apply {
            text = "‹ رجوع إلى الدفعات"
            setOnClickListener { showList() }
        })
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(container)
        setContentView(scroll(root))
        lifecycleScope.launch {
            val summary = loadSummaries().firstOrNull { it.key == key }
            if (openKey != key) return@launch
            if (summary == null) { showList(); return@launch }
            val cards = loadCards(summary)
            if (openKey != key) return@launch
            renderDetail(container, summary, cards)
        }
    }

    private fun renderDetail(
        container: LinearLayout,
        summary: BatchGrouping.Summary,
        cards: List<Voucher>
    ) {
        val counts = summary.counts
        val pending = summary.batchId != null && summary.batchId in reenableStore.pending()
        container.addView(title(summary.name))
        container.addView(text("رقم الدفعة: ${summary.shortNumber}", 15f))
        container.addView(text("البروفايل: ${summary.profile}   •   السعر/الفئة: ${summary.price}", 15f))
        container.addView(text("تاريخ الاستيراد: ${summary.importedAtLabel}", 15f))
        if (summary.quantity != null) {
            container.addView(text("كمية الدفعة الأصلية: ${summary.quantity}", 15f))
        }
        container.addView(text(
            "المتبقي متاحاً: ${counts.available} من ${counts.total}" +
                "   •   مباع: ${counts.sent}   •   معطّل: ${counts.disabled}" +
                if (counts.reviewOrReserved > 0) "   •   محجوز/مراجعة: ${counts.reviewOrReserved}" else "",
            15f, bold = true))
        if (pending) {
            container.addView(text(
                "طلب إعادة تفعيل هذه الدفعة قيد الانتظار، بانتظار رد SABA.",
                14f, colorRes = R.color.m3_on_surface_variant))
        }
        val last = reenableStore.lastResult(summary.batchId)
        if (last != null && last.reason.isNotBlank()) {
            container.addView(text("آخر رد من SABA: ${last.reason}", 14f,
                colorRes = R.color.m3_on_surface_variant))
        }

        if (counts.available > 0) {
            container.addView(Button(this).apply {
                text = "إيقاف هذه الدفعة"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(183, 28, 28))
                layoutParams = spaced()
                setOnClickListener { confirmStop(summary) }
            })
        }
        // Re-enable, same place: immediate undo only before the disable
        // reached SABA; after upload it is a server request for the batch.
        if (counts.disabledNotSynced > 0) {
            container.addView(Button(this).apply {
                text = "إلغاء الإيقاف (قبل المزامنة)"
                layoutParams = spaced()
                setOnClickListener { confirmReenable(summary, beforeSync = true) }
            })
        }
        if (counts.disabled > counts.disabledNotSynced && !pending) {
            if (summary.batchId != null && SabaLink(this).configured) {
                container.addView(Button(this).apply {
                    text = "طلب إعادة تفعيل"
                    layoutParams = spaced()
                    setOnClickListener { confirmReenable(summary, beforeSync = false) }
                })
            } else if (summary.isLegacy) {
                container.addView(text(
                    "هذه كروت قديمة بلا دفعة SABA، فبعد وصول إيقافها إلى SABA لا يمكن طلب إعادة تفعيلها من التطبيق.",
                    13f, colorRes = R.color.m3_on_surface_variant))
            }
        }

        container.addView(Button(this).apply {
            text = if (showAllCards) "عرض عينة من الكروت (أول ${BatchGrouping.SAMPLE_SIZE})"
                   else "عرض جميع الكروت (${cards.size})"
            layoutParams = spaced()
            setOnClickListener {
                showAllCards = !showAllCards
                refresh()
            }
        })
        container.addView(text(
            if (showAllCards) "جميع الكروت:" else "عينة من الكروت (أول ${BatchGrouping.SAMPLE_SIZE}):",
            15f, bold = true))
        for (card in BatchGrouping.visibleCards(cards, showAllCards)) {
            container.addView(text(
                "${card.voucherNumber}   —   ${BatchGrouping.statusLabel(card.status, pending && card.status == 4)}",
                14f))
        }
    }

    // ---------- red warning dialogs ----------

    /**
     * Red warning with a «قرأت وفهمت» checkbox: the approve button is grey
     * and disabled until the box is ticked.
     */
    private fun redWarning(
        title: String,
        body: String,
        approveText: String,
        onApprove: () -> Unit
    ) {
        val pad = dp(18)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(255, 235, 238))
        }
        layout.addView(TextView(this).apply {
            text = "⚠ $title"
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(183, 28, 28))
        })
        layout.addView(TextView(this).apply {
            text = body
            textSize = 15f
            setTextColor(Color.rgb(127, 0, 0))
            setPadding(0, dp(10), 0, dp(10))
        })
        val check = CheckBox(this).apply {
            text = "قرأت وفهمت"
            textSize = 16f
            setTextColor(Color.rgb(127, 0, 0))
        }
        layout.addView(check)

        val dialog = AlertDialog.Builder(this)
            .setView(layout)
            .setNegativeButton("إلغاء", null)
            .setPositiveButton(approveText, null)
            .create()
        dialog.setOnShowListener {
            val approve = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun renderGate() {
                val enabled = BatchGrouping.confirmEnabled(check.isChecked)
                approve.isEnabled = enabled
                approve.setTextColor(if (enabled) Color.rgb(183, 28, 28) else Color.GRAY)
            }
            renderGate()
            check.setOnCheckedChangeListener { _, _ -> renderGate() }
            approve.setOnClickListener {
                if (!BatchGrouping.confirmEnabled(check.isChecked)) return@setOnClickListener
                dialog.dismiss()
                onApprove()
            }
        }
        dialog.show()
    }

    private fun confirmStop(summary: BatchGrouping.Summary) {
        val counts = summary.counts
        val body = buildString {
            append("أنت على وشك إيقاف دفعة «${summary.name}» (رقم ${summary.shortNumber}، بروفايل ${summary.profile}، سعر ${summary.price}).\n\n")
            append("سيُعطَّل ${counts.available} كرتاً متاحاً ولن تُباع من التطبيق بعد الآن.\n")
            append("المباع ${counts.sent} لن يُمس.\n")
            if (counts.reviewOrReserved > 0) {
                append("${counts.reviewOrReserved} محجوز/قيد المراجعة سيُتخطى ولن يُعطَّل.\n")
            }
            if (counts.disabled > 0) append("${counts.disabled} معطّل من قبل.\n")
            append("\nستصل الحالة إلى SABA في المزامنة التالية. يمكن إلغاء الإيقاف مباشرة قبل المزامنة، وبعدها بطلب إعادة تفعيل يوافق عليه SABA.")
        }
        redWarning("تحذير: إيقاف دفعة", body, "نعم، أوقف الدفعة") {
            lifecycleScope.launch {
                val changed = withContext(Dispatchers.IO) {
                    if (summary.batchId != null) dao.disableAvailableInBatch(summary.batchId)
                    else dao.disableAvailableWithoutBatch(summary.categoryId ?: -1L)
                }
                if (changed > 0) nudgeSync()
                Toast.makeText(this@BatchesActivity,
                    if (changed > 0) "أُوقفت الدفعة: عُطِّل $changed كرتاً متاحاً"
                    else "لم يُعطَّل أي كرت: لم يعد فيها كروت متاحة",
                    Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun confirmReenable(summary: BatchGrouping.Summary, beforeSync: Boolean) {
        val counts = summary.counts
        val body = if (beforeSync) buildString {
            append("إيقاف دفعة «${summary.name}» (رقم ${summary.shortNumber}) لم يصل إلى SABA بعد.\n\n")
            append("سيعود ${counts.disabledNotSynced} كرتاً معطّلاً إلى متاح فوراً ويُباع من جديد.\n")
            append("المباع ${counts.sent} لن يُمس.")
        } else buildString {
            append("إيقاف دفعة «${summary.name}» (رقم ${summary.shortNumber}) وصل إلى SABA، فلا تعود الكروت من التطبيق مباشرة.\n\n")
            append("سيُرسَل طلب إعادة تفعيل الدفعة (${counts.disabled} كرتاً معطّلاً) مع المزامنة التالية.\n")
            append("يتحقق SABA أولاً: إن كانت صدرت دفعة بديلة عن هذه الكروت أو بيع منها شيء بعد الإيقاف، يُرفض الطلب ويصلك السبب هنا.\n")
            append("إن قُبل الطلب تعود الكروت التي ما تزال معطّلة وغير مباعة فقط إلى متاحة، والمباع ${counts.sent} لن يُمس.\n")
            append("حتى يصل الرد تبقى الكروت معطّلة.")
        }
        redWarning("تحذير: إعادة تفعيل دفعة", body,
            if (beforeSync) "نعم، أعد التفعيل" else "نعم، أرسل الطلب") {
            if (beforeSync) {
                lifecycleScope.launch {
                    val changed = withContext(Dispatchers.IO) {
                        if (summary.batchId != null) dao.reenableBatchBeforeSync(summary.batchId)
                        else dao.reenableLegacyBeforeSync(summary.categoryId ?: -1L)
                    }
                    Toast.makeText(this@BatchesActivity,
                        if (changed > 0) "أُلغي إيقاف $changed كرتاً وعادت متاحة"
                        else "وصل الإيقاف إلى SABA، استخدم طلب إعادة التفعيل",
                        Toast.LENGTH_LONG).show()
                    refresh()
                }
            } else {
                val batchId = summary.batchId ?: return@redWarning
                val queued = reenableStore.queue(batchId)
                if (queued) nudgeSync()
                Toast.makeText(this,
                    if (queued) "أُرسل طلب إعادة التفعيل، بانتظار رد SABA"
                    else "يوجد طلب إعادة تفعيل قيد الانتظار لهذه الدفعة",
                    Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    // ---------- small view helpers ----------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun pageRoot(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(dp(16), dp(16), dp(16), dp(40))
    }

    private fun scroll(root: LinearLayout): ScrollView = ScrollView(this).apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        addView(root)
    }

    private fun spaced(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(10); bottomMargin = dp(4) }

    private fun title(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 24f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(R.color.m3_on_surface))
        gravity = Gravity.START
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun subtitle(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 13.5f
        setTextColor(color(R.color.m3_on_surface_variant))
        setPadding(0, 0, 0, dp(14))
    }

    private fun text(
        value: String,
        size: Float,
        bold: Boolean = false,
        colorRes: Int = R.color.m3_on_surface
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(colorRes))
        setPadding(0, dp(2), 0, dp(2))
    }
}
