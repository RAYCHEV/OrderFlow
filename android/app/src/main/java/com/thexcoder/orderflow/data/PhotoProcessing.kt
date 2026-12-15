package com.thexcoder.orderflow.data

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.thexcoder.orderflow.OrderFlowApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** One immediate consumer per application process. WorkManager provides an independent recovery trigger. */
class PhotoProcessing(context: Context, private val queue: PhotoQueue) {
    private val work = WorkManager.getInstance(context)
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val reportSignals = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var recoveryArmed = false

    init {
        scope.launch {
            for (signal in signals) {
                try {
                    queue.drain()
                    reportSignals.trySend(Unit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("OrderFlowPhotoQueue", "Photo processing will resume in recovery work", failure)
                }
            }
        }
        scope.launch {
            for (signal in reportSignals) {
                // Debounce the projection without delaying the photo consumer.
                do {
                    val pulse = withTimeoutOrNull(1_500) { reportSignals.receive() }
                    val active = queue.hasActiveCapture()
                } while (pulse != null || active)
                try {
                    queue.flushReports()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w("OrderFlowPhotoQueue", "Report generation will resume in recovery work", failure)
                }
            }
        }
        signals.trySend(Unit)
    }

    suspend fun armRecovery() = withContext(Dispatchers.IO) {
        if (!recoveryArmed) {
            val request = PeriodicWorkRequestBuilder<PhotoRecoveryWorker>(15, TimeUnit.MINUTES).build()
            work.enqueueUniquePeriodicWork("orderflow-photo-recovery", ExistingPeriodicWorkPolicy.KEEP, request).result.get()
            recoveryArmed = true
        }
    }

    fun wake() {
        signals.trySend(Unit)
        val request = OneTimeWorkRequestBuilder<PhotoRecoveryWorker>()
            .setInitialDelay(10, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        work.enqueueUniqueWork("orderflow-photo-drain", ExistingWorkPolicy.KEEP, request)
    }

    internal suspend fun recover(): Boolean {
        queue.drain()
        return !queue.hasActiveCapture() && queue.flushReports()
    }
}

class PhotoRecoveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val processor = (applicationContext as OrderFlowApplication).photoProcessing
        return try {
            if (processor.recover()) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("OrderFlowPhotoQueue", "Photo recovery will retry", failure)
            Result.retry()
        }
    }
}
