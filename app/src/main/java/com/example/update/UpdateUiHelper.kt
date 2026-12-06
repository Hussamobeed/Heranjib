package com.example.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

object UpdateUiHelper {

    fun showUpdateAvailableDialog(
        context: Context,
        scope: CoroutineScope,
        release: GitHubReleaseInfo,
        onNeedInstallPermission: (() -> Unit)? = null
    ) {
        val notes = if (release.releaseNotes.isNotBlank()) {
            "\n\nما الجديد:\n${release.releaseNotes}"
        } else {
            ""
        }
        val sizeMb = if (release.apkSizeBytes > 0) {
            String.format(java.util.Locale.US, " (%.1f MB)", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            ""
        }

        AlertDialog.Builder(context)
            .setTitle("تحديث جديد متاح (${release.versionName})")
            .setMessage("يتوفر إصدار جديد: ${release.releaseName}$sizeMb$notes")
            .setNegativeButton("لاحقاً", null)
            .setPositiveButton(if (release.apkDownloadUrl != null) "تحديث الآن" else "فتح صفحة الإصدار") { _, _ ->
                val apkUrl = release.apkDownloadUrl
                if (apkUrl == null) {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                    return@setPositiveButton
                }
                if (!GitHubUpdateManager.canInstallPackages(context)) {
                    AlertDialog.Builder(context)
                        .setTitle("إذن تثبيت التطبيقات")
                        .setMessage("يرجى السماح لتطبيق Heranjib بتثبيت التحديثات من الإعدادات ثم إعادة المحاولة.")
                        .setNegativeButton("إلغاء", null)
                        .setPositiveButton("فتح الإعدادات") { _, _ ->
                            if (onNeedInstallPermission != null) {
                                onNeedInstallPermission()
                            } else {
                                context.startActivity(GitHubUpdateManager.createUnknownSourcesIntent(context))
                            }
                        }
                        .show()
                    return@setPositiveButton
                }
                startDownloadAndInstall(context, scope, apkUrl, release.apkSizeBytes)
            }
            .show()
    }

    private fun startDownloadAndInstall(
        context: Context,
        scope: CoroutineScope,
        apkUrl: String,
        expectedSize: Long
    ) {
        val pad = (24 * context.resources.displayMetrics.density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val statusText = TextView(context).apply {
            text = "جاري تحميل التحديث... 0%"
        }
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = expectedSize <= 0
            max = 100
            progress = 0
        }
        container.addView(statusText)
        container.addView(progressBar)

        val progressDialog = AlertDialog.Builder(context)
            .setTitle("تنزيل التحديث")
            .setView(container)
            .setCancelable(false)
            .create()
        progressDialog.show()

        scope.launch {
            try {
                val apkFile = GitHubUpdateManager.downloadApk(context, apkUrl, expectedSize) { pct ->
                    progressBar.isIndeterminate = false
                    progressBar.progress = pct
                    statusText.text = "جاري تحميل التحديث... $pct%"
                }
                progressDialog.dismiss()
                GitHubUpdateManager.installApk(context, apkFile)
            } catch (e: Exception) {
                progressDialog.dismiss()
                Toast.makeText(
                    context,
                    "فشل تنزيل التحديث: ${e.message ?: "خطأ غير معروف"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
