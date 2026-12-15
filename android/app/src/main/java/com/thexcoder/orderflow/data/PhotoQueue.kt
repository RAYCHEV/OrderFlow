package com.thexcoder.orderflow.data

import android.content.Context
import android.graphics.ImageDecoder
import android.system.Os
import android.system.OsConstants
import androidx.room.withTransaction
import com.thexcoder.orderflow.core.EventCodec
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.SessionPolicy
import com.thexcoder.orderflow.core.newEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock

/** Private capture spool. The repository lock is only needed when publishing to the order index. */
class PhotoQueue internal constructor(
    context: Context,
    private val repository: AppRepository,
    private val clockProvider: () -> Clock
) {
    private val database = repository.database
    private val dao = database.dao()
    private val storage = repository.storage
    private val directory = File(context.filesDir, "camera-spool")
    private val reservations = Mutex()
    private val drainLock = Mutex()
    private val thumbnailLock = Mutex()
    private val activeCaptures = mutableSetOf<String>()
    private var cleanedCameraScratch = false

    fun observe(orderKey: String) = dao.observePhotos(orderKey)
    fun observeQueueSize() = dao.observePhotoQueueSize()
    fun observeFailedOrders() = dao.observeFailedPhotoOrders()
    internal suspend fun <T> withReservationsPaused(action: suspend () -> T): T =
        reservations.withLock { action() }

    suspend fun reserve(expectedOrder: String, expectedOrderSession: String): PhotoJob = withContext(Dispatchers.IO) {
        reservations.withLock {
            check(directory.isDirectory || directory.mkdirs()) { "Cannot open private photo storage." }
            check(directory.usableSpace > MAX_PHOTO_BYTES * 2) { "Storage is low. Free at least 80 MB to take photos." }
            val settings = repository.photoSettings()
            database.withTransaction {
                val session = dao.activeSession() ?: error("Scan your employee barcode before taking photos.")
                val clock = clockProvider()
                check(!SessionPolicy.evaluate(session.toDomain(), clock).expired) {
                    "Your session expired. Scan your employee barcode before taking photos."
                }
                val employee = dao.employeeById(session.employeeId)
                check(employee?.active == true && (!session.isDeveloper || settings.developerMode)) {
                    "Your employee session is inactive."
                }
                val order = session.activeOrderKey?.let { dao.order(it) }
                check(order?.orderNumber == expectedOrder && session.activeOrderSessionId == expectedOrderSession) {
                    "The working order changed. Reopen its camera to take photos."
                }
                check(session.isDeveloper || settings.storageUri != null) {
                    "Ask an administrator to configure the orders folder."
                }
                check(activeCaptures.isEmpty()) { "Wait for the camera to finish the current capture." }
                check(dao.unfinishedPhotoCount() < PHOTO_QUEUE_LIMIT) {
                    "Photo queue full. Wait for photos to save or retry failed photos."
                }
                val event = newEvent(EventType.PHOTO_ADDED, clock, settings.deviceId, repository.deviceModel,
                    session.toDomain().copy(username = employee.username), order.orderNumber, expectedOrderSession)
                PhotoJob(event.eventId, order.key, EventCodec.encode(event), session.id, settings.storageUri,
                    File(directory, "${event.eventId}.jpg").absolutePath, event.timestampUtc, PhotoStatus.CAPTURING)
                    .also { dao.insertPhoto(it) }
            }.also { activeCaptures.add(it.id) }
        }
    }

    suspend fun accept(job: PhotoJob) = withContext(Dispatchers.IO) {
        val start = PhotoTiming.now()
        reservations.withLock {
            try {
                check(job.id in activeCaptures) { "The camera capture is no longer active." }
                promoteCapture(job)
                dao.updatePhoto(job.copy(status = PhotoStatus.QUEUED))
            } finally {
                activeCaptures.remove(job.id)
            }
        }
        PhotoTiming.log("private_staging", start)
    }

    private fun promoteCapture(job: PhotoJob) {
        val source = job.captureFile
        check(source.length() in 4..MAX_PHOTO_BYTES) { "The captured JPEG is missing or too large." }
        RandomAccessFile(source, "rw").use {
            check(it.readUnsignedShort() == 0xffd8) { "The camera did not produce a JPEG." }
            it.fd.sync()
        }
        // The finalized private name is the recovery marker if the process dies before the Room update.
        Os.rename(source.path, job.stagedPath)
        val directoryFd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(directoryFd) } finally { Os.close(directoryFd) }
    }

    private fun completeCameraOutput(job: PhotoJob): Boolean {
        val file = job.captureFile
        if (file.length() !in 4..MAX_PHOTO_BYTES) return false
        return RandomAccessFile(file, "r").use {
            if (it.readUnsignedShort() != 0xffd8) return@use false
            it.seek(it.length() - 2)
            it.readUnsignedShort() == 0xffd9
        }
    }

    suspend fun abandon(job: PhotoJob, error: String) = withContext(Dispatchers.IO) {
        reservations.withLock {
            activeCaptures.remove(job.id)
            if (dao.photo(job.id)?.status == PhotoStatus.CAPTURING && !job.stagedFile.isFile) {
                job.captureFile.delete()
                dao.updatePhoto(job.copy(status = PhotoStatus.CAPTURE_FAILED, error = error))
            }
        }
    }

    internal suspend fun retry(key: String) = withContext(Dispatchers.IO) {
        dao.dismissInterruptedCaptures(key)
        dao.retryPhotos(key)
    }

    internal suspend fun hasActiveCapture() = reservations.withLock { activeCaptures.isNotEmpty() }

    internal suspend fun drain(): Unit = withContext(Dispatchers.IO) {
        drainLock.withLock {
            reservations.withLock {
                if (!cleanedCameraScratch && activeCaptures.isEmpty()) {
                    directory.listFiles { _, name -> name.startsWith("CameraX") && name.endsWith(".part") }
                        ?.forEach { it.delete() }
                    cleanedCameraScratch = true
                }
                for (job in dao.capturingPhotos().filter { it.id !in activeCaptures }) {
                    // CameraX writes a scratch file before publishing its complete output file.
                    if (!job.stagedFile.isFile && completeCameraOutput(job)) promoteCapture(job)
                    if (job.stagedFile.isFile) dao.updatePhoto(job.copy(status = PhotoStatus.QUEUED))
                    else {
                        job.captureFile.delete()
                        dao.updatePhoto(job.copy(status = PhotoStatus.CAPTURE_FAILED,
                            error = "Capture interrupted before the photo reached private storage. Retake it."))
                    }
                }
            }
            for (pending in dao.processingPhotos()) {
                try {
                    save(pending)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val job = dao.photo(pending.id) ?: continue
                    if (job.status != PhotoStatus.SAVED) {
                        dao.updatePhoto(job.copy(status = PhotoStatus.FAILED, error =
                            "Check folder access and available space, then retry. ${failure.localizedMessage.orEmpty()}"))
                    }
                    android.util.Log.w("OrderFlowPhotoQueue", "Photo processing failed for ${pending.id}", failure)
                }
            }
            for (job in dao.photosToClean()) {
                if (!job.stagedFile.exists() || job.stagedFile.delete()) dao.photoCleaned(job.id)
            }
        }
    }

    private suspend fun save(pending: PhotoJob) {
        val start = PhotoTiming.now()
        var job = pending.copy(status = PhotoStatus.SAVING, error = null)
        dao.updatePhoto(job)
        val source = job.stagedFile
        check(source.isFile) { "The private photo file is missing." }
        val audit = storage.publishPhoto(job.treeUri, EventCodec.decode(job.eventJson), source, job.targetName,
            requireOrder = true) { event, name ->
            job = job.copy(eventJson = EventCodec.encode(event), targetName = name)
            dao.updatePhoto(job)
        }
        val json = PhotoTiming.now()
        storage.appendEvent(job.treeUri, audit)
        PhotoTiming.log("event_json_write", json)
        repository.indexSavedPhoto(job, audit)
        PhotoTiming.log("background_photo_save", start)
    }

    internal suspend fun flushReports(): Boolean = withContext(Dispatchers.IO) {
        drainLock.withLock {
            var allWritten = true
            val batches = dao.photoReports().groupBy { it.orderKey to it.treeUri }
            for (batch in batches.values) {
                if (repository.regeneratePhotoReports(batch)) {
                    batch.chunked(500).forEach { dao.photoReportsWritten(it.map(PhotoJob::id)) }
                } else allWritten = false
            }
            allWritten
        }
    }

    suspend fun thumbnail(job: PhotoJob, maxEdge: Int = 128) = withContext(Dispatchers.IO) {
        thumbnailLock.withLock {
            val file = job.stagedFile
            if (file.isFile) {
                try { return@withLock decodePhoto(ImageDecoder.createSource(file), maxEdge) }
                catch (failure: java.io.IOException) { if (file.exists()) throw failure }
            }
            repository.viewPhoto(job.id, maxEdge)
        }
    }
}

internal fun decodePhoto(source: ImageDecoder.Source, maxEdge: Int) =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val edge = maxOf(info.size.width, info.size.height)
        if (edge > maxEdge) {
            decoder.setTargetSize(maxOf(1, (info.size.width * maxEdge.toLong() / edge).toInt()),
                maxOf(1, (info.size.height * maxEdge.toLong() / edge).toInt()))
        }
    }
