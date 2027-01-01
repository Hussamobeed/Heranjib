package com.example.worker

import android.content.Context
import androidx.room.withTransaction
import androidx.work.*
import com.example.BuildConfig
import com.example.data.local.AppDatabase
import com.example.data.local.entity.*
import com.example.integration.ReenableRequestStore
import com.example.integration.SabaLink
import com.example.integration.SabaSyncProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit

class SyncWorker(private val context: Context, params: WorkerParameters): CoroutineWorker(context,params) {
    companion object {
        private val lock=com.example.core.LedgerGate.sync
        private fun asciiDigits(text: String) = text.map { ch -> if (ch.isDigit()) Character.getNumericValue(ch).toString() else ch.toString() }.joinToString("")
        fun enqueue(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("SabaImmediateSync",ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build())
        }
    }
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        lock.withLock {
            val link=SabaLink(context)
            if(!link.configured)return@withLock Result.success()
            val db=AppDatabase.getDatabase(context); val dao=db.appDao()
            fun id(kind:String,value:Long)=UUID.nameUUIDFromBytes("${link.installationId}:$kind:$value".toByteArray(Charsets.UTF_8)).toString()
            val sampleRulesJson=JSONArray().apply{
                com.example.core.parser.SmsSampleRuleStore(context).getAll().forEach{r->
                    put(JSONObject().put("id",r.id).put("sampleText",r.sampleText).put("linkedPhone",r.linkedPhone).put("createdAt",r.createdAt))
                }
            }
            fun empty()=JSONObject().put("vouchers",JSONArray()).put("transactions",JSONArray()).put("logs",JSONArray()).put("sampleRules",sampleRulesJson).put("appVersion",BuildConfig.VERSION_NAME)
            var logsEnabled=false
            val reenableStore=ReenableRequestStore(context)
            // Server answers to in-app re-enable requests: a result ends the
            // pending state for its batch and its Arabic reason is stored for
            // the UI. No result (older server, request not processed yet)
            // leaves the request pending for the next sync.
            suspend fun handleReenableResults(response:JSONObject) {
                for(result in SabaSyncProtocol.parseReenableResults(response)) {
                    reenableStore.recordResult(result)
                    dao.insertLog(AppLog(type=if(result.accepted)"INFO" else "WARNING",
                        message=("طلب إعادة تفعيل دفعة: "+(if(result.accepted)"قُبل" else "رُفض")+
                            if(result.reason.isBlank())"" else " — ${result.reason}").take(2000)))
                }
            }
            // Batch display metadata (name/profile/price/import date) for
            // the Settings batch screen. Backfills batches assigned before
            // 3.5.1; a partial update never erases a known field.
            suspend fun handleBatchesMeta(response:JSONObject) {
                for(meta in SabaSyncProtocol.parseBatchesMeta(response)) {
                    dao.upsertBatchMeta(SabaSyncProtocol.mergeBatchMeta(dao.getBatchMeta(meta.batchId),meta))
                }
            }
            try {
                // Queued in-app re-enable requests ride the first sync; the
                // phone never re-enables a synced disable by itself. If SABA
                // accepts, its enable command arrives in the poll below and
                // is applied in this same run.
                val firstSync=empty()
                val pendingReenable=reenableStore.pending()
                if(pendingReenable.isNotEmpty())
                    firstSync.put("reenableRequests",JSONArray(pendingReenable.sorted()))
                val firstResult=link.request("sync",firstSync)
                check(firstResult.optBoolean("accepted"))
                handleReenableResults(firstResult)
                handleBatchesMeta(firstResult)
                // Server requests remain pending until every credential is committed locally.
                val poll=link.request("poll",JSONObject())
                handleReenableResults(poll)
                handleBatchesMeta(poll)
                logsEnabled=poll.optBoolean("logsEnabled")
                val commands=poll.getJSONArray("commands")
                for(i in 0 until commands.length()) {
                    val command=commands.getJSONObject(i)
                    when(val kind=command.optString("kind","assign").ifBlank{"assign"}) {
                        "assign" -> {
                            val users=command.getJSONArray("users")
                            db.withTransaction {
                                val name=command.getString("category")
                                require(name.toIntOrNull()==command.getInt("price")) { "فئة الدفعة غير صالحة" }
                                var category=dao.getCategoryByName(name)
                                if(category==null){val categoryId=dao.insertCategory(VoucherCategory(name=name,createdDate=System.currentTimeMillis()));category=dao.getCategoryByName(name)?:throw IllegalStateException("تعذر إنشاء الفئة $categoryId")}
                                for(j in 0 until users.length()) {
                                    val user=users.getJSONObject(j); val remoteId=user.getString("id"); val username=user.getString("username")
                                    val batchId=user.optString("batchId").ifBlank{command.optString("batchId")}.takeIf{SabaSyncProtocol.isUuid(it)}
                                    val previous=dao.findVoucherByUsername(username)
                                    if(previous!=null) {
                                        // Replay never resets status; only adopt the
                                        // remote/batch identity for legacy local stock.
                                        require(previous.remoteId==null||previous.remoteId==remoteId) { "الكرت $username موجود مسبقاً. لم نؤكد استلام الدفعة" }
                                        if(previous.remoteId==null||(batchId!=null&&previous.batchId!=batchId))
                                            dao.updateVoucher(previous.copy(remoteId=remoteId,batchId=batchId?:previous.batchId,
                                                password=previous.password.ifEmpty{user.optString("password")},
                                                profile=previous.profile.ifEmpty{user.optString("profile")},syncedStatus=-1))
                                    } else {
                                        val result=dao.insertVouchers(listOf(Voucher(categoryId=category!!.id,voucherNumber=username,remoteId=remoteId,
                                            password=user.optString("password"),profile=user.optString("profile"),syncedStatus=-1,batchId=batchId)))
                                        check(result.single()!=-1L) { "تعذر حفظ كرت من الدفعة" }
                                    }
                                }
                                // Remember how this batch is recognised on the
                                // Settings batch screen (name/profile/price/date).
                                val metaBatchId=(0 until users.length()).firstNotNullOfOrNull{j->
                                    users.getJSONObject(j).optString("batchId").takeIf{SabaSyncProtocol.isUuid(it)}}
                                    ?:command.optString("batchId").takeIf{SabaSyncProtocol.isUuid(it)}
                                val firstProfile=(0 until users.length()).firstNotNullOfOrNull{j->
                                    users.getJSONObject(j).optString("profile").takeIf{it.isNotBlank()}}
                                SabaSyncProtocol.parseAssignBatchMeta(command,metaBatchId,name,
                                    command.optInt("price"),users.length(),firstProfile,
                                    System.currentTimeMillis())?.let{meta->
                                    dao.upsertBatchMeta(SabaSyncProtocol.mergeBatchMeta(dao.getBatchMeta(meta.batchId),meta))}
                            }
                            check(link.request("sync",empty().put("ack",command.getString("id"))).optBoolean("accepted")) { "لم يؤكد الخادم الاستلام" }
                        }
                        "disable" -> {
                            // Batch replacement: disable only vouchers that are
                            // still available locally. Sold stays sold; reserved
                            // or under-review vouchers are skipped and reported.
                            val targets=command.optJSONArray("vouchers")
                                ?:command.optJSONObject("payload")?.optJSONArray("vouchers")?:JSONArray()
                            val disabled=linkedSetOf<String>();val skipped=linkedSetOf<String>()
                            // Lock order is sync (held) then sales, as in LedgerGate.
                            com.example.core.LedgerGate.sales.withLock {
                                db.withTransaction {
                                    for(j in 0 until targets.length()) {
                                        val target=targets.getJSONObject(j)
                                        val remoteId=target.optString("id");val username=target.optString("username")
                                        if(!SabaSyncProtocol.isUuid(remoteId)||username.isBlank())continue
                                        val local=dao.findVoucherByRemoteId(remoteId)
                                            ?:dao.findVoucherByUsername(username)?.takeIf{it.remoteId==null}
                                        when {
                                            local==null||local.voucherNumber!=username -> skipped.add(remoteId)
                                            local.status==SabaSyncProtocol.STATUS_DISABLED -> disabled.add(remoteId)
                                            dao.disableVoucher(local.id)==1 -> disabled.add(remoteId)
                                            else -> skipped.add(remoteId)
                                        }
                                    }
                                }
                            }
                            val ack=SabaSyncProtocol.disableAck(command.getString("id"),disabled,skipped)
                            check(link.request("sync",empty().put("ack",ack)).optBoolean("accepted")) { "لم يؤكد الخادم التعطيل" }
                        }
                        "enable" -> {
                            // Safe re-enable: SABA verified no replacement was
                            // issued for this batch. Only vouchers still
                            // disabled locally become available again; sold,
                            // reserved or under-review vouchers are skipped
                            // and reported. The available status (syncedStatus
                            // still 4) and the final snapshot upload later in
                            // this same sync run.
                            val targets=command.optJSONArray("vouchers")
                                ?:command.optJSONObject("payload")?.optJSONArray("vouchers")?:JSONArray()
                            val enabled=linkedSetOf<String>();val skipped=linkedSetOf<String>()
                            // Lock order is sync (held) then sales, as in LedgerGate.
                            com.example.core.LedgerGate.sales.withLock {
                                db.withTransaction {
                                    for(j in 0 until targets.length()) {
                                        val target=targets.getJSONObject(j)
                                        val remoteId=target.optString("id");val username=target.optString("username")
                                        if(!SabaSyncProtocol.isUuid(remoteId)||username.isBlank())continue
                                        val local=dao.findVoucherByRemoteId(remoteId)
                                            ?:dao.findVoucherByUsername(username)?.takeIf{it.remoteId==null}
                                        when {
                                            local==null||local.voucherNumber!=username -> skipped.add(remoteId)
                                            local.status==SabaSyncProtocol.STATUS_AVAILABLE -> enabled.add(remoteId)
                                            dao.enableVoucher(local.id)==1 -> enabled.add(remoteId)
                                            else -> skipped.add(remoteId)
                                        }
                                    }
                                }
                            }
                            val ack=SabaSyncProtocol.enableAck(command.getString("id"),enabled,skipped)
                            check(link.request("sync",empty().put("ack",ack)).optBoolean("accepted")) { "لم يؤكد الخادم إعادة التفعيل" }
                        }
                        // Unknown future command kinds stay pending on the server
                        // instead of stalling every other sync step.
                        else -> dao.insertLog(AppLog(type="WARNING",message="أمر SABA غير معروف ($kind) تُرك بانتظار تحديث التطبيق"))
                    }
                }
                // Upgrade stock in-place. Sent flags are never reset by a download or migration.
                val legacy=dao.getAllVouchersForBackup().filter{it.remoteId==null}
                for(chunk in legacy.chunked(500)) {
                    val remote=link.request("reconcile",JSONObject().put("usernames",JSONArray(chunk.map{it.voucherNumber}))).getJSONArray("vouchers")
                    val known=(0 until remote.length()).map{remote.getJSONObject(it)}.associateBy{it.getString("username")}
                    db.withTransaction {
                        for(v in chunk) {
                            val found=known[v.voucherNumber]
                            if(found!=null) {
                                require(dao.getAllCategoriesList().firstOrNull{it.id==v.categoryId}?.name==found.getString("category")) { "فئة الكرت ${v.voucherNumber} تختلف عن سجل SABA" }
                                val current=dao.findVoucherByUsername(v.voucherNumber)?:continue
                                val state=when(found.getString("status")){"sent"->1;"unknown","reserved"->2;"disabled"->4;else->current.status}
                                // Sent wins; a local reservation/review is never
                                // overridden; disabled is monotonic after that.
                                val merged=if(current.status==1||state==1)1 else if(current.status in listOf(2,3))2 else if(current.status==4||state==4)4 else state
                                dao.updateVoucher(current.copy(remoteId=found.getString("id"),status=merged,syncedStatus=-1))
                            } else dao.setRemoteId(v.id,id("voucher",v.id))
                        }
                    }
                }
                val categories=dao.getAllCategoriesList().associateBy{it.id}
                while(true) {
                    val vouchers=dao.getVouchersForSync(500);if(vouchers.isEmpty())break
                    val payload=JSONArray()
                    for(v in vouchers) {
                        val category=categories[v.categoryId]?.name ?: throw IllegalStateException("فئة الكرت غير موجودة")
                        val price=category.toIntOrNull() ?: throw IllegalStateException("فئة $category يجب أن تكون مبلغاً رقمياً")
                        payload.put(JSONObject().put("id",v.remoteId).put("username",v.voucherNumber).put("category",category).put("price",price)
                            .put("status",SabaSyncProtocol.statusName(v.status)))
                    }
                    check(link.request("sync",empty().put("vouchers",payload)).optBoolean("accepted")) { "لم يؤكد الخادم المخزون" }
                    for(v in vouchers)dao.ackVoucher(v.id,v.status)
                }
                while(true) {
                    val transactions=dao.getTransactionsForSync(200);if(transactions.isEmpty())break
                    val payload=JSONArray()
                    for(tx in transactions) {
                        val voucher=dao.findVoucherByUsername(tx.voucherNumber)
                        val date=LocalDate.parse(asciiDigits(tx.transactionDate),DateTimeFormatter.ISO_LOCAL_DATE)
                        val time=LocalTime.parse(asciiDigits(tx.transactionTime))
                        payload.put(JSONObject().put("id",id("transaction",tx.id)).put("voucherId",voucher?.remoteId?:"").put("username",tx.voucherNumber)
                            .put("originalSms",tx.originalSms.take(4000)).put("category",tx.categoryName).put("phone",tx.customerPhone).put("amount",tx.amount).put("status",tx.smsStatus)
                            .put("saleDate",date.toString()).put("soldAt",date.atTime(time).atZone(ZoneId.of("Asia/Aden")).toInstant().toString()))
                    }
                    check(link.request("sync",empty().put("transactions",payload)).optBoolean("accepted")) { "لم يؤكد الخادم المعاملات" }
                    transactions.forEach{dao.ackTransaction(it.id)}
                }
                if(poll.optBoolean("logsEnabled")) {
                    while(true) {
                        val logs=dao.getLogsForSaba(200);if(logs.isEmpty())break
                        val payload=JSONArray()
                        logs.forEach{payload.put(JSONObject().put("id",id("log",it.id)).put("level",it.type).put("message",it.message.take(2000)).put("loggedAt",Instant.ofEpochMilli(it.timestamp).toString()))}
                        val result=link.request("sync",empty().put("logs",payload))
                        check(result.optBoolean("accepted")) { "لم يؤكد الخادم السجل" }
                        if(!result.optBoolean("logsEnabled"))break
                        logs.forEach{dao.ackSabaLog(it.id)}
                    }
                }
                // Final sync carries a fresh full-inventory snapshot grouped by
                // category/batch/status so SABA can verify stock before a
                // batch replacement and show per-batch counts.
                val snapshot=SabaSyncProtocol.inventorySnapshot(
                    dao.getAllVouchersForBackup(),
                    dao.getAllCategoriesList().associate{it.id to it.name},
                    Instant.now().toString())
                val finalResult=link.request("sync",empty().put("inventoryReady",true).put("inventorySnapshot",snapshot))
                check(finalResult.optBoolean("accepted"))
                handleBatchesMeta(finalResult)
                dao.getSettingsSync()?.let{dao.updateSettings(it.copy(lastSyncTime=Instant.now().toString()))}
                Result.success()
            } catch(e:Exception) {
                dao.insertLog(AppLog(type="ERROR",message="مزامنة SABA: ${e.message}".take(2000)))
                if(logsEnabled)try {
                    val diagnostic=JSONObject().put("id",UUID.randomUUID().toString()).put("level","ERROR").put("message","مزامنة SABA: ${e.message}".take(2000)).put("loggedAt",Instant.now().toString())
                    link.request("sync",empty().put("logs",JSONArray().put(diagnostic)))
                } catch(_:Exception) {}
                Result.retry()
            }
        }
    }
}
