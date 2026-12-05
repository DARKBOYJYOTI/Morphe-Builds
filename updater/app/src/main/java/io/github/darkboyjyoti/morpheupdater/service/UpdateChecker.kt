package io.github.darkboyjyoti.morpheupdater.service

import android.content.Context
import io.github.darkboyjyoti.morpheupdater.data.DownloadFiles
import io.github.darkboyjyoti.morpheupdater.data.Prefs
import io.github.darkboyjyoti.morpheupdater.data.SupportResult
import io.github.darkboyjyoti.morpheupdater.data.UpdateRepository

object UpdateChecker {

    suspend fun check(context: Context): Int {
        val prefs = Prefs(context.applicationContext)
        val release = UpdateRepository.loadRelease(context.applicationContext, force = true)
        prefs.lastCheckMillis = System.currentTimeMillis()

        val rows = UpdateRepository.buildRows(context.applicationContext, release)
        val pending = rows.filter { row ->
            !row.upToDate &&
                row.support is SupportResult.Supported &&
                !row.signatureConflict &&
                (row.downloadedFile == null || !row.downloadedFile.isFile)
        }

        if (pending.isEmpty()) {
            Notifications.cancelSummary(context.applicationContext)
            prefs.lastNotifiedKey = null
            return 0
        }

        val notifyKey = pending.joinToString(",") { "${it.packageName}@${it.releaseTag}" }
        if (prefs.notifications && prefs.lastNotifiedKey != notifyKey) {
            Notifications.summary(context.applicationContext, pending.size, release.tag)
            prefs.lastNotifiedKey = notifyKey
        }

        return pending.size
    }

    fun downloadedCount(context: Context): Int =
        DownloadFiles.list(context).size
}
