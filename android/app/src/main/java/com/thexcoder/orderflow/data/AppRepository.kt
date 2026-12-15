package com.thexcoder.orderflow.data

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.room.withTransaction
import com.thexcoder.orderflow.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

internal const val DUPLICATE_BARCODE_ERROR = "This barcode is already registered"

class OrderAlreadyExists(val orderNumber: String) : IllegalArgumentException("Order already exists.")

/** All mutations enter here: screens never write events, sessions, employees, or files themselves. */
class AppRepository(
    private val context: Context,
    val database: OrderDatabase = OrderDatabase.open(context),
    private val settingsStore: SettingsStore = SettingsStore(context),
    val storage: OrderStorage = OrderStorage(context),
    private val clockProvider: () -> Clock = { LocalSystemClock }
) {
    private val dao = database.dao()
    val adminAccess = AdminAccess()
    val activity = DeviceActivityRepository(context, dao, adminAccess)
    private val mutex = Mutex()
    private val refreshMutex = Mutex()
    private var ready = false
    val photos = PhotoQueue(context, this, clockProvider)
    private lateinit var settings: Settings
    private val recentOrderSummaries = mutableMapOf<Boolean, List<RecentOrder>>()
    private val problems = mutableListOf<String>()
    val deviceModel: String = listOf(Build.MANUFACTURER, Build.MODEL).distinct().joinToString(" ")
    val deviceId: String get() = if (::settings.isInitialized) settings.deviceId else ""

    data class Snapshot(val settings: Settings, val session: SessionEntity?, val employees: List<EmployeeEntity>,
        val orders: List<RecentOrder>, val order: OrderEntity?, val orderEvents: List<ActivityEvent>,
        val diagnostics: List<String>)

    suspend fun initialize(rebuildPrivateReports: Boolean = true) = OrderPerformance.measure("repository_initialize") {
        mutex.withLock {
            if (ready) return@withLock
            ensureInitialized()
            recoverSettingsEventsLocked()
            retryPendingLocked()
            validateSessionLocked()
            if (rebuildPrivateReports) {
                regeneratePrivateLocked(false)
                regeneratePrivateLocked(true)
            }
            ready = true
        }
    }

    suspend fun snapshot(includeOrders: Boolean = true, includeHistory: Boolean = true): Snapshot = mutex.withLock {
        ensureInitialized()
        val session = validateSessionLocked()
        val activeOrder = session?.activeOrderKey?.let { dao.order(it) }
        Snapshot(settings, session,
            if (adminAccess.authenticated) dao.employees() else emptyList(),
            if (session != null && includeOrders) recentOrdersLocked(session.isDeveloper) else emptyList(),
            activeOrder, activeOrder?.takeIf { includeHistory }?.let { eventsLocked(it.key) } ?: emptyList(),
            if (adminAccess.authenticated) problems.toList() + storage.diagnostics() +
                listOf("Pending operations: ${dao.pendingOperations().size}",
                    "Production device events: ${dao.activityCount(false)}", "Test device events: ${dao.activityCount(true)}",
                    "Private database: ${context.getDatabasePath("orderflow.db").name}",
                    "Storage: ${settings.storageUri ?: "Not configured"}") else emptyList())
    }

    private suspend fun recentOrdersLocked(developer: Boolean): List<RecentOrder> =
        recentOrderSummaries.getOrPut(developer) {
            OrderPerformance.measure("orders_list_room") {
                // Existing installations backfill their persisted projection once.
                while (true) {
                    val batch = dao.ordersWithoutSummary(developer)
                    if (batch.isEmpty()) break
                    database.withTransaction { rebuildSummariesLocked(batch.map(OrderEntity::key)) }
                }
                dao.allOrders(developer).map(OrderEntity::toRecentOrder)
            }
        }

    private suspend fun rebuildSummariesLocked(keys: List<String>) {
        for (batch in keys.chunked(250)) {
            val events = dao.eventsForOrders(batch).groupBy(OrderEventEntity::orderKey)
            val summaries = dao.ordersByKeys(batch).map { order ->
                val summary = summarizeOrderHistory(events[order.key].orEmpty().map { EventCodec.decode(it.eventJson) })
                order.copy(latestAction = summary.latestActivity?.eventType,
                    latestTimezoneId = summary.latestActivity?.timezoneId,
                    lastEmployee = summary.lastEmployee, status = summary.status, summaryReady = true)
            }
            dao.saveOrderSummaries(summaries)
            summaries.forEach { recentOrderSummaries.remove(it.isDeveloper) }
        }
    }

    suspend fun authenticateAdmin(pin: String) = mutex.withLock {
        ensureInitialized()
        val now = clockProvider().millis()
        require(now >= settings.lockedUntil) { "Too many PIN attempts. Try again in ${((settings.lockedUntil - now) / 1000) + 1} seconds." }
        val existing = settings.pinHash
        if (existing == null) {
            val verifier = withContext(Dispatchers.Default) { PinHasher.create(pin) }
            settingsStore.setPin(verifier)
        } else if (!withContext(Dispatchers.Default) { PinHasher.verify(pin, existing) }) {
            val failures = settings.failedPins + 1
            settingsStore.setFailures(failures, if (failures % 5L == 0L) now + 60_000L else 0L)
            settings = settingsStore.read()
            error("Incorrect administrator PIN")
        }
        settingsStore.setFailures(0, 0)
        settings = settingsStore.read()
        // Authentication is successful only after the corresponding durable audit record exists.
        activity.record(event(EventType.ADMIN_LOGIN, details = if (existing == null) "Initial administrator PIN configured" else "Administrator PIN accepted"))
        adminAccess.unlock()
        regeneratePrivateLocked(false)
    }

    fun revokeAdminAccess(): Boolean = adminAccess.revoke()

    suspend fun logoutAdmin(alreadyRevoked: Boolean = false) = mutex.withLock {
        if (alreadyRevoked || adminAccess.revoke()) {
            // Closing the capability is immediate, even if a disk error prevents the audit write.
            try { activity.record(event(EventType.ADMIN_LOGOUT)); regeneratePrivateLocked(false) }
            catch (error: Exception) { diagnostic("Administrator logout audit", error) }
        }
    }

    suspend fun saveEmployee(id: String?, username: String, barcode: String, active: Boolean) = mutex.withLock {
        adminAccess.requireAdmin()
        val name = username.trim()
        val code = barcode.trim()
        require(name.isNotEmpty() && name.length <= 100 && name.none { it.isISOControl() }) { "Username must contain 1–100 characters" }
        require(code.isNotEmpty() && code.length <= 256 && code.none { it.isISOControl() }) { "Barcode must contain 1–256 printable characters" }
        require(code != TEST_BARCODE) { "The Test User barcode is reserved for Developer Mode" }
        val old = id?.let { dao.employeeById(it) ?: error("Employee not found") }
        require(old?.isDeveloper != true) { "Test User is managed by Developer Mode" }
        val duplicate = dao.employeeByBarcode(code)
        require(duplicate == null || duplicate.id == old?.id) { DUPLICATE_BARCODE_ERROR }
        val employee = EmployeeEntity(id = old?.id ?: UUID.randomUUID().toString(), username = name, barcode = code, active = active)
        val type = when { old == null -> EventType.EMPLOYEE_REGISTERED; old.active && !active -> EventType.EMPLOYEE_DEACTIVATED; else -> EventType.EMPLOYEE_UPDATED }
        val details = "Employee: $name; ID: ${employee.id}; active: $active" +
            if (old != null && old.barcode != code) "; Barcode changed" else ""
        database.withTransaction {
            adminAccess.requireAdmin()
            dao.saveEmployee(employee)
            activity.record(event(type, details = details).copy(employeeId = employee.id))
        }
        validateSessionLocked()
        regeneratePrivateLocked(false)
    }

    suspend fun setSoundEffectsEnabled(enabled: Boolean) = mutex.withLock {
        adminAccess.requireAdmin()
        settingsStore.setSoundEffectsEnabled(enabled)
        settings = settingsStore.read()
    }

    suspend fun setDeveloperMode(enabled: Boolean) = mutex.withLock {
        adminAccess.requireAdmin()
        val audit = event(EventType.DEVELOPER_MODE_CHANGED, details = enabled.toString())
        // Settings changes have a small durable intent as Room and DataStore cannot share a transaction.
        dao.queueOperation(PendingOperationEntity(audit.eventId, EventCodec.encode(audit)))
        try { settingsStore.setDeveloper(enabled) }
        catch (error: Exception) { dao.deletePending(audit.eventId); throw error }
        settings = settingsStore.read()
        database.withTransaction {
            val existing = dao.employeeByBarcode(TEST_BARCODE)
            dao.saveEmployee(EmployeeEntity(existing?.id ?: TEST_EMPLOYEE_ID, "Test User", TEST_BARCODE, enabled, true))
            activity.record(audit)
            dao.deletePending(audit.eventId)
        }
        validateSessionLocked()
        regeneratePrivateLocked(false)
    }

    suspend fun setStorage(uri: Uri) = mutex.withLock {
        adminAccess.requireAdmin()
        require(uri.scheme == "content") { "Choose a folder with the Android storage picker" }
        val changed = settings.storageUri != uri.toString()
        if (changed) {
            require(dao.activeSession()?.activeOrderKey == null) { "Close the current order before changing storage" }
            require(dao.unfinishedProductionPhotoCount() == 0) { "Finish saving photos and reports before changing storage" }
            require(dao.pendingOperations().none { !EventCodec.decode(it.eventJson).isDeveloperEvent }) { "Retry pending operations before changing storage" }
        }
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (failure: SecurityException) {
            throw java.io.IOException("Unable to keep access to the selected storage folder. Choose a writable local folder.", failure)
        }
        storage.validateTree(uri.toString())
        val audit = event(EventType.STORAGE_CONFIGURED, details = uri.toString())
        dao.queueOperation(PendingOperationEntity(audit.eventId, EventCodec.encode(audit)))
        try { settingsStore.setStorage(uri.toString()) }
        catch (error: Exception) { dao.deletePending(audit.eventId); throw error }
        settings = settingsStore.read()
        database.withTransaction {
            if (changed) clearProductionIndexLocked()
            activity.record(audit); dao.deletePending(audit.eventId)
        }
        regeneratePrivateLocked(false)
    }

    suspend fun loginBarcode(raw: String, simulated: Boolean = false): String = mutex.withLock {
        ensureInitialized()
        require(validateSessionLocked() == null) { "Log out before scanning another employee" }
        val code = raw.trim()
        require(code.isNotBlank() && code.length <= 256) { "Invalid employee barcode" }
        if (simulated) require(settings.developerMode && code == TEST_BARCODE) { "Developer Mode must be enabled by an administrator" }
        val employee = dao.employeeByBarcode(code) ?: error("Unregistered employee barcode. Ask an administrator to register it.")
        require(employee.active) { "This employee is inactive" }
        require(!employee.isDeveloper || settings.developerMode) { "Developer Mode is disabled" }
        val session = SessionPolicy.start(employee.id, employee.username, employee.isDeveloper, clockProvider())
        database.withTransaction {
            dao.saveSession(SessionEntity.from(session))
            activity.record(event(EventType.EMPLOYEE_LOGIN, session, details = "Employee session ${session.sessionId}; valid until ${Instant.ofEpochMilli(session.expiresAtUtc)}"))
        }
        regeneratePrivateLocked(session.isDeveloper)
        employee.username
    }

    suspend fun logout() = mutex.withLock {
        val session = validateSessionLocked() ?: return@withLock
        endSessionLocked(session, false, clockProvider().millis(), clockProvider().zone.id, "Manual employee logout")
        retryPendingLocked()
    }

    /** Also called on launch/resume/time-change and by every protected employee operation. */
    suspend fun validateSession() = mutex.withLock { ensureInitialized(); validateSessionLocked() }

    private suspend fun validateSessionLocked(): SessionEntity? {
        val session = dao.activeSession() ?: return null
        val clock = clockProvider()
        val expiration = SessionPolicy.evaluate(session.toDomain(), clock)
        if (expiration.expired) {
            endSessionLocked(session, true, expiration.effectiveAtUtc, expiration.timezoneId, "Daily login expired; detected ${clock.instant()} (${clock.zone.id})")
            return null
        }
        val employee = dao.employeeById(session.employeeId)
        if (employee == null || !employee.active || (session.isDeveloper && !settings.developerMode)) {
            endSessionLocked(session, false, clock.millis(), clock.zone.id, "Employee deactivated or Developer Mode disabled")
            return null
        }
        val updated = session.copy(username = employee.username, expiresAtUtc = minOf(session.expiresAtUtc, expiration.effectiveAtUtc),
            expiresTimezoneId = expiration.timezoneId, lastSeenUtc = clock.millis())
        dao.saveSession(updated)
        return updated
    }

    private suspend fun endSessionLocked(session: SessionEntity, expired: Boolean, effectiveAt: Long, zone: String, reason: String) {
        val detected = clockProvider().millis()
        val audit = event(if (expired) EventType.SESSION_EXPIRED_MIDNIGHT else EventType.EMPLOYEE_LOGOUT,
            session.toDomain(), details = reason).copy(
            eventId = stableId("${session.id}:${if (expired) "expired" else "logout"}"),
            timestampUtc = effectiveAt, timezoneId = zone,
            detectedAtUtc = if (detected != effectiveAt) detected else null)
        val order = session.activeOrderKey?.let { dao.order(it) }
        val cancelled = order?.let {
            event(EventType.ORDER_SESSION_CANCELLED, session.toDomain(), it.orderNumber,
                session.activeOrderSessionId, if (expired) "Interrupted: employee login expired at midnight. Saved work preserved." else "Interrupted: $reason")
                .copy(eventId = stableId("${session.activeOrderSessionId}:cancelled"), timestampUtc = effectiveAt,
                    timezoneId = zone, detectedAtUtc = if (detected != effectiveAt) detected else null)
        }
        database.withTransaction {
            dao.saveSession(session.copy(endedAtUtc = effectiveAt, endReason = reason, activeOrderKey = null, activeOrderSessionId = null))
            activity.record(audit)
            if (cancelled != null) {
                // Ending the private working session succeeded; queue only its shared-file projection.
                indexEventLocked(cancelled, true)
                dao.queueOperation(PendingOperationEntity(cancelled.eventId, EventCodec.encode(cancelled), treeUri = settings.storageUri))
            }
        }
        regeneratePrivateLocked(session.isDeveloper)
    }

    private suspend fun requireEmployeeLocked(checkWritable: Boolean = false): SessionEntity {
        val session = validateSessionLocked() ?: error("Scan your employee barcode. Daily sessions expire at local midnight.")
        if (checkWritable) storage.requireWritable(settings.storageUri, session.isDeveloper)
        retryPendingLocked()
        require(dao.pendingOperations().none { EventCodec.decode(it.eventJson).isDeveloperEvent == session.isDeveloper }) {
            "An earlier action is pending. Restore the selected folder and refresh before making more changes."
        }
        return validateSessionLocked() ?: error("Session expired while retrying saved work. Scan your barcode again.")
    }

    /** Returns whether the derived Markdown was written. The JSON event is the commit point. */
    suspend fun createOrder(number: String, initialNote: String): Boolean = OrderPerformance.measure("create") {
        mutex.withLock {
            val orderNumber = validateOrderNumber(number)
            require(initialNote.length <= MAX_NOTE && '\u0000' !in initialNote) { "Enter a valid note of up to $MAX_NOTE characters." }
            val session = requireEmployeeLocked(checkWritable = true)
            require(session.activeOrderKey == null) { "Close the current order first" }
            if (dao.order(orderKey(orderNumber, session.isDeveloper)) != null) {
                throw OrderAlreadyExists(orderNumber)
            }
            // Persist the optional initial note in the immutable creation event so both commit together.
            val details = initialNote.trim().takeIf { it.isNotEmpty() }?.let { "Initial note:\n$it" } ?: "Order created"
            performLocked(event(EventType.ORDER_CREATED, session.toDomain(), orderNumber, UUID.randomUUID().toString(), details),
                creatingOrder = true)
        }
    }

    suspend fun openOrder(number: String) = OrderPerformance.measure("open") {
        mutex.withLock {
            val session = requireEmployeeLocked()
            require(session.activeOrderKey == null) { "Close the current order first" }
            val orderNumber = validateOrderNumber(number)
            openOrderLocked(session, orderNumber)
        }
    }

    /** Resolve from the local index. Background refresh discovers externally synchronized orders. */
    suspend fun openOrderFromSearch(value: String): Boolean = OrderPerformance.measure("exact_submit") {
        mutex.withLock {
            val session = validateSessionLocked() ?: error("Scan your employee barcode. Daily sessions expire at local midnight.")
            if (session.activeOrderKey != null) return@withLock false
            val number = try { validateOrderNumber(value) }
                catch (_: IllegalArgumentException) { return@withLock false }
            // Existing order keys preserve case. Use that identity when an exact spelling exists.
            val match = OrderPerformance.measure("exact_room") {
                dao.order(orderKey(number, session.isDeveloper))
                    ?: dao.ordersMatchingNumber(number.lowercase(), session.isDeveloper).singleOrNull()
            } ?: return@withLock false
            val current = requireEmployeeLocked()
            if (current.activeOrderKey != null) return@withLock false
            openOrderLocked(current, match.orderNumber)
            true
        }
    }

    private suspend fun openOrderLocked(session: SessionEntity, orderNumber: String): Boolean {
        require(dao.order(orderKey(orderNumber, session.isDeveloper)) != null) { "Order not found in the selected folder" }
        storage.requireOrderFolder(settings.storageUri, orderNumber, session.isDeveloper)
        return performLocked(event(EventType.ORDER_OPENED, session.toDomain(), orderNumber,
            UUID.randomUUID().toString(), "Order working session opened"))
    }

    suspend fun addNote(note: String) = mutex.withLock {
        val (session, order) = workingOrderLocked()
        require(note.isNotBlank() && note.length <= MAX_NOTE) { "Enter a note of 1–$MAX_NOTE characters" }
        performLocked(event(EventType.NOTE_ADDED, session.toDomain(), order.orderNumber, session.activeOrderSessionId, note.trim()))
    }

    suspend fun importPhoto(uri: Uri, orderNumber: String) = withContext(Dispatchers.IO) {
        val source = File.createTempFile("orderflow-import-", ".jpg", context.cacheDir)
        try {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val edge = maxOf(info.size.width, info.size.height)
                if (edge > 4_096) {
                    decoder.setTargetSize(maxOf(1, info.size.width * 4_096L / edge).toInt(),
                        maxOf(1, info.size.height * 4_096L / edge).toInt())
                }
            }
            try {
                source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) { "Unable to convert the selected image." } }
            } finally { bitmap.recycle() }
            addPhoto(source, orderNumber)
        } finally { source.delete() }
    }

    suspend fun viewPhoto(eventId: String, maxEdge: Int = 1_600): Bitmap = mutex.withLock {
        val session = validateSessionLocked() ?: error("Scan your employee barcode to view order photos.")
        val entry = dao.orderEvent(eventId)
        require(entry != null && entry.orderKey == session.activeOrderKey) { "Photo is unavailable for this order." }
        val event = EventCodec.decode(entry.eventJson)
        require(event.eventType == EventType.PHOTO_ADDED.name && event.photoFilename != null) { "Photo is unavailable for this order." }
        storage.readPhoto(settings.storageUri, event, maxEdge)
    }

    suspend fun addPhoto(source: File, expectedOrderNumber: String? = null) = mutex.withLock {
        val (session, order) = workingOrderLocked(bufferPhoto = true)
        require(expectedOrderNumber == null || expectedOrderNumber == order.orderNumber) { "The selected photo belongs to a different order." }
        require(source.isFile && source.length() in 4..MAX_PHOTO_BYTES) { "Captured photo is missing or too large" }
        source.inputStream().use {
            require(it.read() == 0xff && it.read() == 0xd8) { "Captured image must be JPEG" }
        }
        val audit = event(EventType.PHOTO_ADDED, session.toDomain(), order.orderNumber, session.activeOrderSessionId)
        val directory = File(context.filesDir, "pending-photos")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot preserve pending photo" }
        val staging = PhotoTiming.now()
        val retained = File(directory, "${audit.eventId}.jpg")
        // Keep captured JPEG in private durable storage until the shared event and Room commit both succeed.
        try {
            withContext(Dispatchers.IO) {
                source.inputStream().use { input ->
                    java.io.FileOutputStream(retained).use { output -> input.copyTo(output); output.fd.sync() }
                }
            }
            PhotoTiming.log("private_staging", staging)
            performLocked(audit, retained)
        }
        finally {
            if (dao.pendingOperations().none { it.eventId == audit.eventId }) withContext(Dispatchers.IO) { retained.delete() }
            withContext(Dispatchers.IO) { source.delete() }
        }
    }

    suspend fun closeOrder(cancel: Boolean) = OrderPerformance.measure("close") {
        photos.withReservationsPaused {
            mutex.withLock {
                val active = validateSessionLocked() ?: error("Scan your employee barcode.")
                val key = active.activeOrderKey ?: error("Open an order before making changes")
                check(dao.unfinishedPhotoCount(key) == 0) {
                    "Photos are still saving or need retry. Check the photo status before closing this order."
                }
                closeOrderLocked(cancel)
            }
        }
    }

    private suspend fun closeOrderLocked(cancel: Boolean) {
        val (session, order) = workingOrderLocked()
        performLocked(event(if (cancel) EventType.ORDER_SESSION_CANCELLED else EventType.ORDER_SESSION_CLOSED,
            session.toDomain(), order.orderNumber, session.activeOrderSessionId,
            if (cancel) "Working session cancelled; previously saved work preserved" else "Order working session closed"))
    }

    internal suspend fun photoSettings() = settingsStore.read()

    internal suspend fun indexSavedPhoto(job: PhotoJob, audit: ActivityEvent) = mutex.withLock {
        val start = PhotoTiming.now()
        database.withTransaction {
            indexEventLocked(audit, true)
            dao.updatePhoto(job.copy(status = PhotoStatus.SAVED, reportPending = true, stagedCleanupPending = true))
        }
        PhotoTiming.log("room_commit", start)
    }

    internal suspend fun regeneratePhotoReports(batch: List<PhotoJob>): Boolean = mutex.withLock {
        ensureInitialized()
        val event = EventCodec.decode(batch.first().eventJson)
        val developer = event.isDeveloperEvent
        val reportWritten = regenerateOrderLocked(requireNotNull(event.orderNumber), developer, batch.first().treeUri)
        val adminWritten = regeneratePrivateLocked(developer)
        reportWritten && adminWritten
    }

    private suspend fun workingOrderLocked(bufferPhoto: Boolean = false): Pair<SessionEntity, OrderEntity> {
        // A photo must reach the private queue even if earlier shared writes are still failing.
        val session = if (bufferPhoto) validateSessionLocked() ?: error("Scan your employee barcode.") else requireEmployeeLocked()
        val order = session.activeOrderKey?.let { dao.order(it) } ?: error("Open an order before making changes")
        require(session.activeOrderSessionId != null) { "No active order working session" }
        return session to order
    }

    private suspend fun performLocked(audit: ActivityEvent, photo: File? = null, creatingOrder: Boolean = false): Boolean {
        val current = validateSessionLocked() ?: error("Session expired before saving. Previously saved work is preserved; scan your barcode again.")
        require(current.employeeId == audit.employeeId && current.isDeveloper == audit.isDeveloperEvent) { "Employee session changed" }
        val operation = PendingOperationEntity(audit.eventId, EventCodec.encode(audit), photo?.absolutePath,
            treeUri = settings.storageUri, employeeSessionId = current.id)
        require(audit.isDeveloperEvent || settings.storageUri != null) { "An administrator must configure the orders folder first" }
        OrderPerformance.measure("queue_order_intent") { dao.queueOperation(operation) }
        var published = false
        try {
            if (photo != null) {
                retryPendingLocked(exceptEventId = audit.eventId)
                check(dao.pendingOperations().none {
                    it.eventId != audit.eventId && EventCodec.decode(it.eventJson).isDeveloperEvent == audit.isDeveloperEvent
                }) { "An earlier action is still pending." }
            }
            return completeOperationLocked(operation, creatingOrder = creatingOrder) { published = true }
        }
        catch (duplicate: OrderAlreadyExists) {
            dao.deletePending(operation.eventId)
            throw duplicate
        }
        catch (expired: ExpiredActionException) {
            abandonExpiredOperationLocked(operation)
            error("The action was not saved because the employee session ended. Saved work is preserved; scan your barcode again.")
        }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (audit.eventType == EventType.ORDER_SESSION_CLOSED.name && !published) {
                dao.deletePending(audit.eventId)
                throw IllegalStateException("Order remains open. Check folder access and try closing again. ${error.message}", error)
            }
            diagnostic("Pending ${audit.eventType} ${audit.eventId}", error)
            throw IllegalStateException("Action retained for retry. Restore folder access and tap Refresh; do not repeat the action. ${error.message}", error)
        }
    }

    private suspend fun completeOperationLocked(operation: PendingOperationEntity, creatingOrder: Boolean = false,
        onPublished: () -> Unit = {}): Boolean {
        var audit = EventCodec.decode(operation.eventJson)
        if (audit.eventType !in ORDER_TYPES) return false
        val originalSession = operation.employeeSessionId?.let { dao.sessionById(it) }
        val guard: () -> Unit = {
            if (operation.employeeSessionId != null && (originalSession == null || originalSession.endedAtUtc != null ||
                    SessionPolicy.evaluate(originalSession.toDomain(), clockProvider()).expired)) throw ExpiredActionException()
        }
        operation.photoPath?.let { path ->
            audit = storage.publishPhoto(operation.treeUri, audit, File(path), operation.targetPhotoName, requireOrder = false) { event, name ->
                dao.updateOperation(operation.copy(eventJson = EventCodec.encode(event), targetPhotoName = name))
            }
        }
        // A saved photo is already a completed operation; finish its audit even if midnight passed meanwhile.
        // Other operations become successful only when their immutable event is finalized before the deadline.
        val json = PhotoTiming.now()
        OrderPerformance.measure("event_publish") {
            storage.appendEvent(operation.treeUri, audit, onPublished,
                beforeFinalize = if (operation.photoPath != null) ({}) else guard,
                requireOrderFolder = audit.eventType == EventType.ORDER_OPENED.name, creatingOrder = creatingOrder)
        }
        PhotoTiming.log("event_json_write", json)
        val indexing = PhotoTiming.now()
        OrderPerformance.measure("action_room") {
            database.withTransaction {
                indexEventLocked(audit, true)
                val session = dao.activeSession()
                if (session != null && session.employeeId == audit.employeeId && audit.timestampUtc >= session.loginAtUtc &&
                    (operation.employeeSessionId == null || operation.employeeSessionId == session.id)) {
                    when (audit.eventType) {
                        EventType.ORDER_CREATED.name, EventType.ORDER_OPENED.name -> dao.saveSession(session.copy(
                            activeOrderKey = orderKey(requireNotNull(audit.orderNumber), audit.isDeveloperEvent), activeOrderSessionId = audit.orderSessionId))
                        EventType.ORDER_SESSION_CLOSED.name, EventType.ORDER_SESSION_CANCELLED.name ->
                            if (session.activeOrderSessionId == audit.orderSessionId) dao.saveSession(session.copy(activeOrderKey = null, activeOrderSessionId = null))
                    }
                }
                dao.deletePending(operation.eventId)
            }
        }
        PhotoTiming.log("room_commit", indexing)
        operation.photoPath?.let { withContext(Dispatchers.IO) { File(it).delete() } }
        return regenerateOrderLocked(requireNotNull(audit.orderNumber), audit.isDeveloperEvent, operation.treeUri)
    }

    private suspend fun indexEventLocked(
        audit: ActivityEvent, local: Boolean, existing: OrderEventEntity? = null,
        rebuildSummary: Boolean = true
    ): String? {
        val key = orderKey(requireNotNull(audit.orderNumber), audit.isDeveloperEvent)
        val prior = if (rebuildSummary) dao.orderEvent(audit.eventId) else existing
        require(prior == null || EventCodec.decode(prior.eventJson) == audit) { "Conflicting event UUID ${audit.eventId}" }
        if (local) activity.record(audit)
        if (prior != null) return null
        val order = dao.order(key) ?: OrderEntity(key, audit.orderNumber, audit.isDeveloperEvent, audit.timestampUtc)
        dao.saveOrder(order.copy(updatedAtUtc = maxOf(order.updatedAtUtc, audit.timestampUtc), reportPending = true))
        dao.insertOrderEvent(OrderEventEntity(audit.eventId, key, EventCodec.encode(audit), audit.timestampUtc))
        if (rebuildSummary) rebuildSummariesLocked(listOf(key))
        return key
    }

    private suspend fun retryPendingLocked(exceptEventId: String? = null) {
        for (operation in dao.pendingOperations()) {
            if (operation.eventId == exceptEventId) continue
            val audit = try { EventCodec.decode(operation.eventJson) }
                catch (error: Exception) { diagnostic("Invalid pending operation", error); continue }
            if (audit.eventType !in ORDER_TYPES) continue
            try { completeOperationLocked(operation) }
            catch (expired: ExpiredActionException) { abandonExpiredOperationLocked(operation) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { diagnostic("Retry ${audit.eventId}", error) }
        }
    }

    private class ExpiredActionException : IllegalStateException("Employee authorization expired before file finalization")
    private suspend fun abandonExpiredOperationLocked(operation: PendingOperationEntity) {
        val audit = EventCodec.decode(operation.eventJson)
        diagnostic("Uncommitted ${audit.eventType} for ${audit.orderNumber}, ${audit.eventId}", ExpiredActionException())
        dao.deletePending(operation.eventId)
        operation.photoPath?.let { withContext(Dispatchers.IO) { File(it).delete() } }
        validateSessionLocked()
    }

    private suspend fun recoverSettingsEventsLocked() {
        for (operation in dao.pendingOperations()) {
            val audit = EventCodec.decode(operation.eventJson)
            val completed = when (audit.eventType) {
                EventType.STORAGE_CONFIGURED.name -> settings.storageUri == audit.details
                EventType.DEVELOPER_MODE_CHANGED.name -> settings.developerMode.toString() == audit.details
                else -> continue
            }
            database.withTransaction {
                if (completed) {
                    if (audit.eventType == EventType.STORAGE_CONFIGURED.name) clearProductionIndexLocked()
                    if (audit.eventType == EventType.DEVELOPER_MODE_CHANGED.name) {
                        val old = dao.employeeByBarcode(TEST_BARCODE)
                        dao.saveEmployee(EmployeeEntity(old?.id ?: TEST_EMPLOYEE_ID, "Test User", TEST_BARCODE, settings.developerMode, true))
                    }
                    activity.record(audit)
                }
                dao.deletePending(operation.eventId)
            }
        }
    }

    private suspend fun clearProductionIndexLocked() {
        dao.deleteProductionOrderEvents()
        dao.deleteProductionOrders()
        recentOrderSummaries.remove(false)
    }

    private data class RefreshTarget(val developer: Boolean, val treeUri: String?)

    suspend fun refreshOrders(rebuildReports: Boolean = true): Unit = refreshMutex.withLock {
        OrderPerformance.measure("refresh_total") {
            val target = mutex.withLock {
                ensureInitialized()
                recoverSettingsEventsLocked()
                validateSessionLocked()
                retryPendingLocked()
                validateSessionLocked()?.let { RefreshTarget(it.isDeveloper, settings.storageUri) }
            }
            if (target != null && (target.developer || !target.treeUri.isNullOrBlank())) {
                val events = OrderPerformance.measure("import_scan_decode") { storage.readEvents(target.treeUri, target.developer) }
                OrderPerformance.measure("import_index") {
                    for (batch in events.groupBy { it.orderNumber }.values.chunked(100)) {
                        mutex.withLock {
                            if (target.developer || target.treeUri == settings.storageUri) {
                                database.withTransaction {
                                    val audits = batch.flatten()
                                    val existing = audits.chunked(500).flatMap { group ->
                                        dao.orderEventsByIds(group.map(ActivityEvent::eventId))
                                    }.associateBy(OrderEventEntity::eventId)
                                    val changed = audits.mapNotNull { audit ->
                                        try { indexEventLocked(audit, false, existing[audit.eventId], rebuildSummary = false) }
                                        catch (error: IllegalArgumentException) { diagnostic("Conflicting imported event", error); null }
                                    }.distinct()
                                    if (changed.isNotEmpty()) rebuildSummariesLocked(changed)
                                }
                            }
                        }
                    }
                }
                if (rebuildReports) {
                    for (order in dao.ordersWithPendingReports(target.developer)) {
                        mutex.withLock {
                            if (target.developer || target.treeUri == settings.storageUri) {
                                regenerateOrderLocked(order.orderNumber, target.developer, target.treeUri)
                            }
                        }
                    }
                }
            }
            if (rebuildReports) mutex.withLock {
                regeneratePrivateLocked(false)
                regeneratePrivateLocked(true)
            }
        }
    }

    private suspend fun eventsLocked(key: String) = OrderPerformance.measure("order_details_room") {
        dao.eventsForOrder(key).map { EventCodec.decode(it.eventJson) }
    }

    private suspend fun regenerateOrderLocked(number: String, developer: Boolean, treeUri: String?): Boolean {
        try {
            OrderPerformance.measure("order_markdown") {
                val key = orderKey(number, developer)
                val markdown = OrderMarkdownExporter.render(number, eventsLocked(key))
                storage.writeOrderMarkdown(treeUri, number, developer, deviceId, markdown)
                dao.setOrderReportPending(key, false)
            }
            return true
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            diagnostic("Order Markdown $number (regenerate with Refresh)", error)
            return false
        }
    }
    private suspend fun regeneratePrivateLocked(developer: Boolean): Boolean {
        val start = PhotoTiming.now()
        try {
            OrderPerformance.measure("private_markdown") { activity.regenerate(deviceId, deviceModel, developer) }
            PhotoTiming.log("private_markdown_total", start)
            return true
        }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { diagnostic("Private Markdown (regenerate with Refresh or Export)", error); return false }
    }
    private suspend fun ensureInitialized() { if (!::settings.isInitialized) settings = settingsStore.read() }
    private fun diagnostic(operation: String, error: Throwable) {
        Log.w("OrderFlowRepository", "Order operation failed (${error.javaClass.simpleName})")
        if (problems.size >= 100) problems.removeAt(0)
        problems.add("${Instant.now()}: $operation: ${error.message}")
    }
    private fun event(type: EventType, session: DailySession? = null, order: String? = null, workingSession: String? = null,
        details: String? = null, photo: String? = null) = newEvent(type, clockProvider(), deviceId, deviceModel, session, order, workingSession, details, photoFilename = photo)
    private fun stableId(value: String) = UUID.nameUUIDFromBytes(value.toByteArray(Charsets.UTF_8)).toString()

    /** Test-only clock path, available only to the admin-created Test User. No real device clock changes. */
    suspend fun simulateMidnight() = mutex.withLock {
        val session = validateSessionLocked() ?: error("Log in as Test User first")
        require(settings.developerMode && session.isDeveloper) { "Midnight simulation is available only for Test User" }
        val injected = Clock.fixed(Instant.ofEpochMilli(session.expiresAtUtc + 1), ZoneId.of(session.expiresTimezoneId))
        val expiration = SessionPolicy.evaluate(session.toDomain(), injected)
        endSessionLocked(session, true, expiration.effectiveAtUtc, expiration.timezoneId, "TEST: expiration simulated with an injected Clock; actual device time unchanged")
        retryPendingLocked()
    }

    companion object {
        const val TEST_BARCODE = "TEST-USER-001"
        const val TEST_EMPLOYEE_ID = "a0e2d856-ad6e-4d53-97a6-08f8f1ea3e18"
        private const val MAX_NOTE = 20_000
        private val ORDER_TYPES = setOf(EventType.ORDER_CREATED.name, EventType.ORDER_OPENED.name,
            EventType.ORDER_SESSION_CLOSED.name, EventType.ORDER_SESSION_CANCELLED.name, EventType.PHOTO_ADDED.name, EventType.NOTE_ADDED.name)
    }
}
