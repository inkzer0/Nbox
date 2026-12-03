package info.nbox

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object SubscriptionSchedule {
    private fun key(id: String) = "subscription-$id"

    fun apply(context: Context, source: SubscriptionSource) {
        val wm = WorkManager.getInstance(context)
        if (source.autoHours <= 0) {
            wgCancel(wm, source.id)
            return
        }
        val request = PeriodicWorkRequestBuilder<SubscriptionWorker>(source.autoHours, TimeUnit.HOURS)
            .setInitialDelay(source.autoHours, TimeUnit.HOURS)
            .setInputData(workDataOf("source" to source.id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(key(source.id), ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context, id: String) = wgCancel(WorkManager.getInstance(context), id)
    private fun wgCancel(work: WorkManager, id: String) { work.cancelUniqueWork(key(id)) }
}

class SubscriptionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("source") ?: return@withContext Result.success()
        val dao = ProfilesDatabase.get(applicationContext).profiles()
        val source = dao.source(id) ?: return@withContext Result.success()
        if (source.autoHours <= 0) return@withContext Result.success()
        val snapshot = applicationContext.settingsFlow.first()
        try {
            val refreshed = SubscriptionRefresh(applicationContext, dao)
                .refresh(source, null, snapshot, existing = true)
            if (snapshot.profile == refreshed.profile.id && snapshot.node != refreshed.selected) {
                applicationContext.settings.edit { p ->
                    if (p[profileKey] == snapshot.profile && p[nodeKey] == snapshot.node) p[nodeKey] = refreshed.selected
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            if (runAttemptCount < 2 && !source.connectedOnly) Result.retry() else Result.success()
        } catch (_: Exception) {
            // Subscription content errors, missing confirmed VPN, or concurrent edits are not a
            // reason to erase the cache or switch to a direct request. Try at the next scheduled run.
            Result.success()
        }
    }
}
