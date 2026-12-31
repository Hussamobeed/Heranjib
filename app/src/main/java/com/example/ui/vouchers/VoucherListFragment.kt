package com.example.ui.vouchers

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.R
import com.example.data.local.entity.Voucher
import com.example.databinding.FragmentVoucherListBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VoucherListFragment : Fragment() {

    private var _binding: FragmentVoucherListBinding? = null
    private val binding get() = _binding!!
    private val viewModel: VoucherListViewModel by viewModels()

    private val importLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                importFile(uri)
            }
        }
    }

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                exportFile(uri)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVoucherListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val categoryId = arguments?.getLong("categoryId") ?: -1L
        val categoryName = arguments?.getString("categoryName") ?: ""
        
        binding.toolbar.title = "قسائم $categoryName"
        binding.toolbar.setNavigationOnClickListener {
            findNavController().navigateUp()
        }

        viewModel.loadVouchers(categoryId)

        val adapter = VouchersAdapter { voucher, anchorView ->
            showVoucherMenu(voucher, anchorView)
        }

        binding.recyclerVouchers.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerVouchers.adapter = adapter

        // Filter Spinner setup
        val filterOptions = arrayOf("الكل", "متاح", "مرسل", "معطّل")
        val spinnerAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, filterOptions)
        binding.spinnerFilter.adapter = spinnerAdapter
        binding.spinnerFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                when (position) {
                    0 -> viewModel.filterVouchers(-1)
                    1 -> viewModel.filterVouchers(0)
                    2 -> viewModel.filterVouchers(1)
                    3 -> viewModel.filterVouchers(4)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Search logic
        binding.etSearch.doAfterTextChanged {
            viewModel.searchVouchers(it.toString())
        }

        binding.fabImport.setOnClickListener {
            showAddVoucherOptionsDialog(categoryName)
        }

        binding.fabExport.setOnClickListener {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "vouchers_${categoryName}.txt")
            }
            exportLauncher.launch(intent)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.vouchers.collect { list ->
                    adapter.pendingReenableBatches = viewModel.pendingReenableBatches()
                    adapter.submitList(list)
                }
            }
        }

        // Server answers to re-enable requests arrive through background
        // sync; surface the Arabic reason once and refresh the pending
        // state while this screen is open.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    adapter.pendingReenableBatches = viewModel.pendingReenableBatches()
                    val results = viewModel.takeUnseenReenableResults()
                    if (results.isNotEmpty() && _binding != null) {
                        val message = results.joinToString("\n\n") { result ->
                            (if (result.accepted) "قُبل طلب إعادة تفعيل الدفعة." else "رُفض طلب إعادة تفعيل الدفعة.") +
                                if (result.reason.isBlank()) "" else "\n${result.reason}"
                        }
                        AlertDialog.Builder(requireContext())
                            .setTitle("طلب إعادة التفعيل")
                            .setMessage(message)
                            .setPositiveButton("موافق", null)
                            .show()
                    }
                    delay(4000)
                }
            }
        }
    }

    private fun showVoucherMenu(voucher: Voucher, anchorView: View) {
        val popup = PopupMenu(requireContext(), anchorView)
        val linked = com.example.integration.SabaLink(requireContext()).configured
        if (voucher.status != 1 && voucher.status != 4) {
            popup.menu.add(0, 1, 0, "تحديد كمرسل")
        } else if (!linked) {
            popup.menu.add(0, 2, 0, "إلغاء الإرسال (تحديد كمتاح)")
        }
        if (!linked) popup.menu.add(0, 3, 0, "حذف القسيمة")
        popup.menu.add(0, 4, 0, "نسخ")
        popup.menu.add(0, 5, 0, "إرسال إلى")
        // Manual disable inside the app (same feature as from SABA).
        if (voucher.status == 0) {
            popup.menu.add(0, 6, 0, "تعطيل هذا الكرت")
            if (voucher.batchId != null) {
                popup.menu.add(0, 7, 0, "تعطيل كروت دفعته غير المباعة")
            }
        }
        if (voucher.status == 4 && voucher.syncedStatus != 4) {
            popup.menu.add(0, 8, 0, "إلغاء التعطيل (قبل المزامنة)")
        }
        // After the disable reached SABA, re-enabling is a request to the
        // server for the whole batch, never an immediate local change.
        if (voucher.status == 4 && voucher.syncedStatus == 4 && linked) {
            if (voucher.batchId != null && voucher.batchId in viewModel.pendingReenableBatches()) {
                popup.menu.add(0, 9, 0, "طلب إعادة التفعيل قيد الانتظار…").isEnabled = false
            } else {
                popup.menu.add(0, 9, 0, "طلب إعادة تفعيل")
            }
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    showMarkAsSentDialog(voucher)
                    true
                }
                2 -> {
                    viewModel.updateVoucherStatus(voucher, 0, null, null, null)
                    true
                }
                3 -> {
                    showDeleteConfirmation(voucher)
                    true
                }
                4 -> {
                    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("رقم القسيمة", voucher.voucherNumber))
                    Toast.makeText(requireContext(), "تم نسخ القسيمة", Toast.LENGTH_SHORT).show()
                    true
                }
                5 -> {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, voucherShareText(voucher))
                    }
                    startActivity(Intent.createChooser(intent, "إرسال القسيمة إلى"))
                    true
                }
                6 -> {
                    showDisableVoucherConfirmation(voucher)
                    true
                }
                7 -> {
                    voucher.batchId?.let { showDisableBatchConfirmation(it) }
                    true
                }
                8 -> {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val changed = withContext(Dispatchers.IO) { viewModel.reenableVoucher(voucher) }
                        Toast.makeText(requireContext(),
                            if (changed == 1) "أُلغي تعطيل الكرت" else "وصل التعطيل إلى SABA، استخدم طلب إعادة التفعيل",
                            Toast.LENGTH_LONG).show()
                    }
                    true
                }
                9 -> {
                    val batchId = voucher.batchId
                    if (batchId == null) {
                        Toast.makeText(requireContext(),
                            "هذا الكرت بلا دفعة SABA، فلا يمكن طلب إعادة تفعيله من التطبيق",
                            Toast.LENGTH_LONG).show()
                    } else {
                        showReenableRequestConfirmation(batchId)
                    }
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    // Copying or sharing is deliberately independent of the sent-status and sales workflows.
    private fun voucherShareText(voucher: Voucher): String =
        "رقم كرت شبكة هران نت هو : ${voucher.voucherNumber}"

    private fun showMarkAsSentDialog(voucher: Voucher) {
        val layout = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(50, 40, 50, 10)
        }
        
        val phoneInput = EditText(requireContext()).apply {
            hint = "رقم هاتف العميل"
        }
        layout.addView(phoneInput)
        
        AlertDialog.Builder(requireContext())
            .setTitle("تحديد القسيمة كمرسلة")
            .setView(layout)
            .setPositiveButton("حفظ") { _, _ ->
                val phone = phoneInput.text.toString().trim()
                if (phone.isNotEmpty()) {
                    val date = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                    val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    viewModel.updateVoucherStatus(voucher, 1, phone, date, time)
                } else {
                    Toast.makeText(requireContext(), "يجب إدخال رقم الهاتف", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showDisableVoucherConfirmation(voucher: Voucher) {
        AlertDialog.Builder(requireContext())
            .setTitle("تعطيل الكرت")
            .setMessage("سيُعطَّل الكرت ${voucher.voucherNumber} ولن يُباع من التطبيق، وستصل حالته إلى SABA في المزامنة التالية. يمكن إلغاء التعطيل مباشرة قبل المزامنة، وبعدها بطلب إعادة تفعيل يوافق عليه SABA.")
            .setPositiveButton("تعطيل") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val changed = withContext(Dispatchers.IO) { viewModel.disableVoucher(voucher) }
                    Toast.makeText(requireContext(),
                        if (changed == 1) "عُطِّل الكرت" else "لم يُعطَّل: لم يعد متاحاً",
                        Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showDisableBatchConfirmation(batchId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) { viewModel.batchCounts(batchId) }
            if (_binding == null) return@launch
            val message = buildString {
                append("سيُعطَّل ${counts.available} كرتاً متاحاً من هذه الدفعة ولن تُباع من التطبيق.")
                append("\nالمباع ${counts.sent} لن يُمس.")
                if (counts.reviewOrReserved > 0) append("\n${counts.reviewOrReserved} محجوز/قيد المراجعة سيُتخطى.")
                if (counts.alreadyDisabled > 0) append("\n${counts.alreadyDisabled} معطّل من قبل.")
                append("\nستصل الحالة إلى SABA في المزامنة التالية، ويمكن إلغاء تعطيل كرت مباشرة قبل المزامنة، وبعدها بطلب إعادة تفعيل يوافق عليه SABA.")
            }
            AlertDialog.Builder(requireContext())
                .setTitle("تعطيل كروت الدفعة غير المباعة")
                .setMessage(message)
                .setPositiveButton("تعطيل") { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        val changed = withContext(Dispatchers.IO) { viewModel.disableBatch(batchId) }
                        Toast.makeText(requireContext(), "عُطِّل $changed كرتاً", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    private fun showReenableRequestConfirmation(batchId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) { viewModel.batchCounts(batchId) }
            if (_binding == null) return@launch
            val last = viewModel.lastReenableResult(batchId)
            val message = buildString {
                append("التعطيل وصل إلى SABA، فلا تُعاد الكروت من التطبيق مباشرة. سيُرسَل طلب إعادة تفعيل الدفعة كلها (${counts.alreadyDisabled} كرتاً معطّلاً) مع المزامنة التالية.")
                append("\nيتحقق SABA أولاً: إن كانت صدرت دفعة بديلة عن هذه الكروت أو بيع منها شيء بعد التعطيل، يُرفض الطلب ويصلك السبب هنا.")
                append("\nإن قُبل الطلب يصل أمر إعادة تفعيل من SABA، فتعود الكروت التي ما تزال معطّلة وغير مباعة فقط إلى متاحة، والمباع ${counts.sent} لن يُمس.")
                append("\nحتى يصل الرد تبقى الكروت معطّلة وتظهر بحالة «طلب إعادة التفعيل قيد الانتظار».")
                if (last != null && last.reason.isNotBlank()) {
                    append("\n\nآخر رد من SABA: ${last.reason}")
                }
            }
            AlertDialog.Builder(requireContext())
                .setTitle("طلب إعادة تفعيل الدفعة")
                .setMessage(message)
                .setPositiveButton("إرسال الطلب") { _, _ ->
                    val queued = viewModel.requestReenable(batchId)
                    Toast.makeText(requireContext(),
                        if (queued) "أُرسل طلب إعادة التفعيل، بانتظار رد SABA" else "يوجد طلب إعادة تفعيل قيد الانتظار لهذه الدفعة",
                        Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    private fun showDeleteConfirmation(voucher: Voucher) {
        AlertDialog.Builder(requireContext())
            .setTitle("تأكيد الحذف")
            .setMessage("هل أنت متأكد من حذف هذه القسيمة؟")
            .setPositiveButton("حذف") { _, _ ->
                viewModel.deleteVoucher(voucher)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showAddVoucherOptionsDialog(categoryName: String) {
        if (com.example.integration.SabaLink(requireContext()).configured) {
            Toast.makeText(requireContext(), "إضافة المخزون تتم من SABA", Toast.LENGTH_LONG).show()
            return
        }
        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_add_voucher, null)
        val tvCategory = dialogView.findViewById<android.widget.TextView>(R.id.tv_selected_category)
        val btnSwitchCategory = dialogView.findViewById<View>(R.id.btn_switch_category)
        val btnImportTxt = dialogView.findViewById<View>(R.id.btn_import_txt)
        val btnManualAdd = dialogView.findViewById<View>(R.id.btn_manual_add)

        tvCategory.text = "الفئة المحددة: $categoryName"

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .create()

        btnSwitchCategory.setOnClickListener {
            dialog.dismiss()
            findNavController().navigateUp()
        }

        btnImportTxt.setOnClickListener {
            dialog.dismiss()
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "text/plain"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            importLauncher.launch(intent)
        }

        btnManualAdd.setOnClickListener {
            dialog.dismiss()
            showManualAddDialog()
        }

        dialog.show()
    }

    private fun showManualAddDialog() {
        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_manual_add, null)
        val etManualVouchers = dialogView.findViewById<EditText>(R.id.et_manual_vouchers)
        val btnCancel = dialogView.findViewById<View>(R.id.btn_cancel)
        val btnAdd = dialogView.findViewById<View>(R.id.btn_add)

        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogView)
            .setCancelable(false)
            .create()

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        btnAdd.setOnClickListener {
            val text = etManualVouchers.text.toString()
            if (text.isNotBlank()) {
                dialog.dismiss()
                val lines = text.split("\n")
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        viewModel.importVouchersFromList(lines)
                    }
                    showImportResultDialog(result)
                }
            } else {
                Toast.makeText(requireContext(), "الرجاء إدخال قسيمة واحدة على الأقل", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }

    private fun showImportResultDialog(result: com.example.ui.vouchers.ImportResult) {
        val msg = """
            تمت الإضافة بنجاح
            إجمالي المدخل: ${result.total}
            تمت الإضافة: ${result.added}
            مكررة: ${result.duplicates}
            غير صالحة: ${result.invalid}
        """.trimIndent()
        AlertDialog.Builder(requireContext())
            .setMessage(msg)
            .setPositiveButton("موافق", null)
            .show()
    }

    private fun importFile(uri: Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val inputStream = requireContext().contentResolver.openInputStream(uri)
                if (inputStream != null) {
                    val result = withContext(Dispatchers.IO) {
                        viewModel.importVouchers(inputStream)
                    }
                    showImportResultDialog(result)
                }
            } catch (e: Exception) {
                Toast.makeText(requireContext(), "خطأ أثناء الاستيراد", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun exportFile(uri: Uri) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val vouchers = withContext(Dispatchers.IO) { viewModel.getVouchersList() }
                withContext(Dispatchers.IO) {
                    requireContext().contentResolver.openOutputStream(uri)?.use { outputStream ->
                        val writer = outputStream.bufferedWriter()
                        vouchers.forEach { voucher ->
                            writer.write(voucher.voucherNumber)
                            writer.newLine()
                        }
                        writer.flush()
                    }
                }
                Toast.makeText(requireContext(), "تم التصدير بنجاح", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(requireContext(), "خطأ أثناء التصدير", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

