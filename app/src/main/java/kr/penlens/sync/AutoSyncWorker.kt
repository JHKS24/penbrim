package kr.penlens.sync

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

class AutoSyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    @Volatile private var executing: Thread? = null
    override fun doWork(): Result {
        AutoSync.init(applicationContext)
        executing = Thread.currentThread()
        return try {
            if (isStopped) return Result.retry()
            when (AutoSync.perform(inputData.getBoolean("manual", false), inputData.getBoolean("urgent", false),
                inputData.getBoolean("periodic", false), runAttemptCount, inputData.getString("event"))) {
                AutoSync.Outcome.DONE, AutoSync.Outcome.YIELDED -> Result.success()
                AutoSync.Outcome.RETRY -> Result.retry()
                AutoSync.Outcome.BLOCKED -> Result.failure()
            }
        } catch (_: InterruptedException) { Result.retry() }
        finally { executing = null }
    }
    override fun onStopped() { executing?.interrupt() }
}
