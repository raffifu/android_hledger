package app.hledgerapp.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** S3 sync in the background, about every 15 minutes while it's on (WorkManager, no Google services). */
object JournalSyncWork {
    private const val PERIODIC = "journal-sync"

    fun schedule(context: Context, on: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!on) { wm.cancelUniqueWork(PERIODIC); return }
        val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = PeriodicWorkRequestBuilder<JournalSyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

class JournalSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LedgerApplication
        if (app.ledger.s3() == null) return Result.success()
        // A sync, then rledger reads the journal again, so the widgets show what came in.
        app.ledger.refresh()
        return Result.success()
    }
}
