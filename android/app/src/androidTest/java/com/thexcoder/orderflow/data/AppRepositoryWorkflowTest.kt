package com.thexcoder.orderflow.data

import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.core.EventCodec
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.OrderStatus
import com.thexcoder.orderflow.core.PinHasher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Exercises real repository, Room, private files and SAF; no mocked success screens. */
@RunWith(AndroidJUnit4::class)
class AppRepositoryWorkflowTest {
    private class MutableClock(var time: Instant, var timeZone: ZoneId = ZoneId.of("Europe/London")) : Clock() {
        override fun instant(): Instant = time
        override fun getZone(): ZoneId = timeZone
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(time, zone)
    }

    private class Harness(val context: Context, val clock: MutableClock, val tree: String) {
        private val databaseName = "workflow-${UUID.randomUUID()}.db"
        val testOrders = mutableListOf<String>()
        var db: OrderDatabase = openDatabase()
        var repo = repository()
        private fun openDatabase(): OrderDatabase = Room.databaseBuilder(context, OrderDatabase::class.java, databaseName).build()
        private fun repository() = AppRepository(context, database = db, clockProvider = { clock })
        suspend fun restart() {
            db.close()
            db = openDatabase()
            repo = repository()
            repo.initialize()
        }
        fun newOrder(): String = "workflow-${UUID.randomUUID()}".also { testOrders += it }
        suspend fun enableAndLoginTestUser() {
            repo.authenticateAdmin(PIN)
            repo.setDeveloperMode(true)
            assertEquals("Test User", repo.loginBarcode(AppRepository.TEST_BARCODE, simulated = true))
        }
        suspend fun events(developer: Boolean = true) = db.dao().allActivity(developer).map { it.toDomain() }
        fun cleanup() {
            db.close()
            context.deleteDatabase(databaseName)
            testOrders.forEach { File(context.filesDir, "developer/orders/$it").deleteRecursively() }
            DocumentFile.fromTreeUri(context, android.net.Uri.parse(tree))?.delete()
        }
    }

    /** DataStore intentionally remains a singleton. Seed test settings via its public store API. */
    private suspend fun withHarness(folderPrefix: String = "workflow", block: suspend (Harness) -> Unit) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // DocumentsProvider lives in the separate test APK. This capability is test-only.
        automation.adoptShellPermissionIdentity(android.Manifest.permission.MANAGE_DOCUMENTS)
        try {
            val context: Context = ApplicationProvider.getApplicationContext()
            val providerRoot = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "root")
            TestStorageGrants.grant(context, providerRoot.toString())
            val parent = requireNotNull(DocumentFile.fromTreeUri(context, providerRoot))
            val directory = requireNotNull(parent.createDirectory("$folderPrefix-${UUID.randomUUID()}"))
            val tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                DocumentsContract.getDocumentId(directory.uri)).toString()
            TestStorageGrants.grant(context, tree)
            val settings = SettingsStore(context)
            settings.setPin(PIN_VERIFIER)
            settings.setFailures(0, 0)
            settings.setDeveloper(false)
            settings.setStorage(tree)
            val harness = Harness(context, MutableClock(Instant.parse("2026-11-19T08:00:00Z")), tree)
            try {
                harness.repo.initialize()
                block(harness)
            } finally {
                try { harness.cleanup() } finally { settings.setDeveloper(false) }
            }
        } finally {
            automation.dropShellPermissionIdentity()
        }
    }

    @Test fun normalEmployeeCreatesOrderWithOneDurableEventAndCanOpenDuplicate() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.setStorage(Uri.parse(h.tree))
            h.repo.saveEmployee(null, "Alice", "ALICE-CREATE", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("ALICE-CREATE")
            assertFalse(h.repo.adminAccess.authenticated)
            assertTrue(runCatching { h.repo.createOrder("../invalid", "") }.exceptionOrNull()?.message.orEmpty().contains("invalid"))
            val invalidNoteOrder = h.newOrder()
            assertTrue(runCatching { h.repo.createOrder(invalidNoteOrder, "Invalid\u0000note") }.isFailure)
            assertTrue(h.repo.storage.readEvents(h.tree, false).isEmpty())
            assertNull(h.repo.snapshot().order)
            val number = h.newOrder()
            val submissions = coroutineScope {
                List(2) { async { runCatching { h.repo.createOrder(" $number ", "First production note") } } }.awaitAll()
            }
            assertEquals(listOf(true), submissions.mapNotNull { it.getOrNull() })
            val snapshot = h.repo.snapshot()
            assertEquals(number, snapshot.order?.orderNumber)
            assertEquals(number, snapshot.orders.single().orderNumber)
            assertEquals(OrderStatus.IN_PROGRESS, snapshot.orders.single().status)
            assertEquals("Alice", snapshot.orders.single().lastEmployee)
            val creation = snapshot.orderEvents.single()
            assertEquals("Alice", creation.username)
            assertEquals("Initial note:\nFirst production note", creation.details)
            assertEquals(creation, h.repo.storage.readEvents(h.tree, false).single())
            assertEquals(creation, h.events(false).single { it.eventId == creation.eventId })
            val folder = requireNotNull(DocumentFile.fromTreeUri(h.context, Uri.parse(h.tree))?.findFile(number))
            val report = requireNotNull(folder.findFile("$number.md"))
            assertTrue(h.context.contentResolver.openInputStream(report.uri)!!.bufferedReader().use { it.readText() }.contains("First production note"))
            h.repo.closeOrder(false)
            assertEquals(OrderStatus.CLOSED, h.repo.snapshot().orders.single().status)
            val duplicate = runCatching { h.repo.createOrder(number, "") }.exceptionOrNull()
            assertEquals(number, (duplicate as? OrderAlreadyExists)?.orderNumber)
            assertNull(h.repo.snapshot().order)
            h.repo.openOrder(number)
            assertEquals(OrderStatus.IN_PROGRESS, h.repo.snapshot().orders.single().status)
            assertEquals("Alice", h.repo.snapshot().session?.username)
            assertEquals(1, h.events(false).count { it.eventType == EventType.ORDER_CREATED.name })
        }
    }

    @Test fun privateActivityReportRegeneratesAndRemainsPinProtected() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-AUDIT", true)
            h.repo.logoutAdmin()
            val log = File(h.context.filesDir, "admin/activity/device-activity.md")
            val registration = h.events(false).single { it.eventType == EventType.EMPLOYEE_REGISTERED.name }
            assertTrue(log.readText().contains(registration.eventId))
            log.writeText("corrupted projection")
            h.restart()
            assertTrue(log.readText().contains(registration.eventId))
            assertFalse(log.readText().contains("corrupted projection"))
            assertTrue(runCatching { h.repo.activity.page(ActivityFilter(), 0) }.isFailure)
            assertTrue(h.repo.storage.readEvents(h.tree, false).isEmpty())
            h.repo.authenticateAdmin(PIN)
            assertTrue(h.repo.activity.page(ActivityFilter(), 0).any { it.eventId == registration.eventId })
        }
    }

    @Test fun readOnlyProductionFolderCannotQueueCreation() = runBlocking {
        withHarness(folderPrefix = "readonly") { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-READONLY", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("ALICE-READONLY")
            val failure = runCatching { h.repo.createOrder(h.newOrder(), "") }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("not writable"))
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            assertTrue(h.repo.snapshot().orders.isEmpty())
        }
    }

    @Test fun unavailableAndUnconfiguredStorageKeepEmployeeLoggedInWithoutCreatingAnOrder() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-NOSTORE", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("ALICE-NOSTORE")
            assertTrue(requireNotNull(DocumentFile.fromTreeUri(h.context, Uri.parse(h.tree))).delete())
            val unavailable = runCatching { h.repo.createOrder(h.newOrder(), "") }.exceptionOrNull()
            assertTrue(unavailable?.message.orEmpty().contains("Unable to access"))
            SettingsStore(h.context).setStorage("")
            h.restart()
            val missing = runCatching { h.repo.createOrder(h.newOrder(), "") }.exceptionOrNull()
            assertTrue(missing?.message.orEmpty().contains("not configured"))
            assertEquals("Alice", h.repo.snapshot().session?.username)
            assertNull(h.repo.snapshot().order)
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            assertFalse(h.events(false).any { it.eventType == EventType.ORDER_CREATED.name })
        }
    }

    @Test fun recentOrdersShowClosedAndImportedActivityAndReopeningChangesTheOrder() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val older = h.newOrder()
            val newer = h.newOrder()
            h.repo.createOrder(older, "")
            h.clock.time = h.clock.time.plusSeconds(1)
            h.repo.closeOrder(false)
            h.clock.time = h.clock.time.plusSeconds(1)
            h.repo.createOrder(newer, "")
            h.repo.closeOrder(false)
            assertEquals(listOf(newer, older), h.repo.snapshot().orders.map { it.orderNumber })
            assertTrue(h.repo.snapshot().orders.all { it.latestAction == EventType.ORDER_SESSION_CLOSED.name })
            h.clock.time = h.clock.time.plusSeconds(1)
            h.repo.openOrder(older)
            assertEquals(older, h.repo.snapshot().orders.first().orderNumber)
            assertEquals(EventType.ORDER_OPENED.name, h.repo.snapshot().orders.first().latestAction)
            h.repo.closeOrder(false)

            val remote = ActivityEvent(eventType = EventType.NOTE_ADDED.name, timestampUtc = h.clock.millis() + 10_000,
                timezoneId = "Europe/London", username = "Remote test", employeeId = "employee-remote",
                deviceId = "remote", deviceModel = "Pixel 4a", orderNumber = newer, orderSessionId = "remote-session",
                details = "Synchronized note", isDeveloperEvent = true)
            h.repo.storage.appendEvent(null, remote)
            repeat(2) { h.repo.refreshOrders() }
            val recent = h.repo.snapshot().orders
            assertEquals(listOf(newer, older), recent.map { it.orderNumber })
            assertEquals(EventType.NOTE_ADDED.name, recent.first().latestAction)
            assertEquals(remote.timestampUtc, recent.first().updatedAtUtc)
            assertEquals("Remote test", recent.first().lastEmployee)
            assertEquals(OrderStatus.UNAVAILABLE, recent.first().status)
            assertEquals(1, h.db.dao().eventsForOrder(orderKey(newer, true)).count { it.eventId == remote.eventId })
        }
    }

    @Test fun galleryPhotosCanBeViewedAndNameCollisionsKeepBothFiles() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val number = h.newOrder()
            h.repo.createOrder(number, "")
            val chosen = File.createTempFile("orderflow-chosen", ".png", h.context.cacheDir)
            val retained = File.createTempFile("orderflow-retained", ".jpg", h.context.cacheDir)
            val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.BLUE)
                chosen.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                h.repo.importPhoto(Uri.fromFile(chosen), number)
                val first = h.repo.snapshot().orderEvents.single { it.eventType == EventType.PHOTO_ADDED.name }
                assertTrue(first.photoFilename.orEmpty().endsWith("$number-1.jpg"))
                val original = File(h.context.filesDir, "developer/orders/$number/${first.photoFilename}")
                val originalBytes = original.readBytes()
                h.repo.viewPhoto(first.eventId).also { preview ->
                    assertEquals(64, preview.width)
                    assertEquals(32, preview.height)
                    preview.recycle()
                }
                h.repo.viewPhoto(first.eventId, maxEdge = 16).also { thumbnail ->
                    assertEquals(16, thumbnail.width)
                    assertEquals(8, thumbnail.height)
                    thumbnail.recycle()
                }

                bitmap.eraseColor(Color.RED)
                retained.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                val session = requireNotNull(h.repo.snapshot().session)
                val collision = first.copy(eventId = UUID.randomUUID().toString())
                h.db.dao().queueOperation(PendingOperationEntity(collision.eventId, EventCodec.encode(collision),
                    retained.absolutePath, "$number-1.jpg", h.tree, session.id))
                h.repo.refreshOrders()
                val saved = h.repo.snapshot().orderEvents.single { it.eventId == collision.eventId }
                assertNotEquals(first.photoFilename, saved.photoFilename)
                assertTrue(saved.photoFilename.orEmpty().endsWith("$number-1-${collision.eventId.replace("-", "")}.jpg"))
                assertArrayEquals(originalBytes, original.readBytes())
                assertTrue(File(h.context.filesDir, "developer/orders/$number/${saved.photoFilename}").isFile)
                h.repo.closeOrder(false)
                assertTrue(runCatching { h.repo.viewPhoto(first.eventId) }.isFailure)
            } finally {
                bitmap.recycle()
                chosen.delete()
                retained.delete()
            }
        }
    }

    @Test fun registeredBarcodeValidationAndAdminProtection() = runBlocking {
        withHarness { h ->
            assertTrue(runCatching { h.repo.saveEmployee(null, "Alice", "ALICE-001", true) }.isFailure)
            assertTrue(runCatching { h.repo.activity.page(ActivityFilter(), 0) }.isFailure)
            assertTrue(runCatching { h.repo.loginBarcode("UNKNOWN") }.isFailure)
            assertTrue(runCatching { h.repo.loginBarcode(AppRepository.TEST_BARCODE, true) }.isFailure)
            assertTrue(h.events(false).isEmpty())
            assertTrue(runCatching { h.repo.authenticateAdmin("999999") }.isFailure)
            assertFalse(h.repo.adminAccess.authenticated)
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-001", true)
            val employee = h.db.dao().employeeByBarcode("ALICE-001")!!
            h.repo.saveEmployee(employee.id, "Alice", "ALICE-001", false)
            assertTrue(runCatching { h.repo.loginBarcode("ALICE-001") }.isFailure)
            assertEquals(0, h.events(false).count { it.eventType == EventType.EMPLOYEE_LOGIN.name })
            h.repo.saveEmployee(employee.id, "Alice Updated", "ALICE-001", true)
            assertEquals("Alice Updated", h.repo.loginBarcode(" ALICE-001 "))
            assertEquals(employee.id, h.repo.snapshot().session?.employeeId)
            assertEquals(1, h.events(false).count { it.eventType == EventType.EMPLOYEE_LOGIN.name })
            assertTrue(h.events(false).any { it.eventType == EventType.EMPLOYEE_REGISTERED.name })
            assertTrue(h.events(false).any { it.eventType == EventType.EMPLOYEE_DEACTIVATED.name })
            assertTrue(h.events(false).any { it.eventType == EventType.EMPLOYEE_UPDATED.name })
        }
    }

    @Test fun pinLockoutSurvivesRestartAndUsesInjectedClock() = runBlocking {
        withHarness { h ->
            repeat(5) { assertTrue(runCatching { h.repo.authenticateAdmin("999999") }.isFailure) }
            assertTrue(runCatching { h.repo.authenticateAdmin(PIN) }.isFailure)
            assertFalse(h.repo.adminAccess.authenticated)
            h.restart()
            assertTrue(runCatching { h.repo.authenticateAdmin(PIN) }.isFailure)
            h.clock.time = h.clock.time.plusSeconds(61)
            h.repo.authenticateAdmin(PIN)
            assertTrue(h.repo.adminAccess.authenticated)
            assertEquals(1, h.events(false).count { it.eventType == EventType.ADMIN_LOGIN.name })
        }
    }

    @Test fun employeeDeactivationInterruptsOpenOrderWithoutLosingSavedNotes() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-ACTIVE", true)
            val employee = requireNotNull(h.db.dao().employeeByBarcode("ALICE-ACTIVE"))
            h.repo.loginBarcode("ALICE-ACTIVE")
            val order = h.newOrder()
            h.repo.createOrder(order, "Saved before deactivation")
            h.repo.saveEmployee(employee.id, "Alice", "ALICE-ACTIVE", false)
            assertNull(h.repo.snapshot().session)
            assertTrue(runCatching { h.repo.addNote("Rejected after deactivation") }.isFailure)
            val history = h.db.dao().eventsForOrder(orderKey(order, false)).map { EventCodec.decode(it.eventJson) }
            assertTrue(history.any { it.details == "Initial note:\nSaved before deactivation" })
            assertEquals(1, history.count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertEquals(0, history.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            assertTrue(runCatching { h.repo.loginBarcode("ALICE-ACTIVE") }.isFailure)
        }
    }

    @Test fun sessionsRestoreSameDayAndExpireExactlyOnceAfterRestart() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Saved before midnight")
            val original = requireNotNull(h.repo.snapshot().session)
            h.clock.time = Instant.parse("2026-11-19T18:00:00Z")
            h.restart()
            assertEquals(original.id, h.repo.snapshot().session?.id)
            assertEquals(order, h.repo.snapshot().order?.orderNumber)
            assertEquals(OrderStatus.IN_PROGRESS, h.repo.snapshot().orders.single().status)
            assertFalse(h.repo.adminAccess.authenticated)
            h.clock.time = Instant.parse("2026-11-20T09:15:00Z")
            h.restart()
            assertNull(h.repo.snapshot().session)
            assertTrue(runCatching { h.repo.addNote("Must be rejected") }.isFailure)
            repeat(3) { h.repo.validateSession(); h.repo.snapshot() }
            val events = h.events()
            val expiration = events.single { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name }
            assertEquals(Instant.parse("2026-11-20T00:00:00Z").toEpochMilli(), expiration.timestampUtc)
            assertEquals(h.clock.millis(), expiration.detectedAtUtc)
            assertEquals(1, events.count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertEquals(0, events.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            val saved = h.db.dao().eventsForOrder(orderKey(order, true)).map { EventCodec.decode(it.eventJson) }
            assertTrue(saved.any { it.details == "Initial note:\nSaved before midnight" })
            assertEquals("Test User", h.repo.loginBarcode(AppRepository.TEST_BARCODE, true))
            assertNotEquals(original.id, h.repo.snapshot().session?.id)
            assertEquals(OrderStatus.INTERRUPTED, h.repo.snapshot().orders.single().status)
            h.repo.openOrder(order)
            assertEquals(OrderStatus.IN_PROGRESS, h.repo.snapshot().orders.single().status)
            h.repo.addNote("Saved after new scan")
            assertTrue(h.repo.snapshot().orderEvents.any { it.details == "Saved after new scan" })
        }
    }

    @Test fun createNotesPhotoCloseReopenAndLogoutKeepCompleteHistory() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Initial note")
            h.repo.addNote("Second note")
            val photograph = File.createTempFile("workflow-photo", ".jpg", h.context.cacheDir)
            try {
                photograph.writeBytes(byteArrayOf(-1, -40, 1, 2, 3, -1, -39))
                h.repo.addPhoto(photograph)
            } finally { photograph.delete() }
            h.repo.closeOrder(false)
            assertNotNull(h.repo.snapshot().session)
            assertNull(h.repo.snapshot().order)
            h.repo.openOrder(order)
            h.repo.addNote("Reopened note")
            h.repo.closeOrder(false)
            val orderEvents = h.events().filter { it.orderNumber == order }
            assertEquals(1, orderEvents.count { it.eventType == EventType.ORDER_CREATED.name })
            assertEquals(1, orderEvents.count { it.eventType == EventType.ORDER_OPENED.name })
            assertEquals(2, orderEvents.count { it.eventType == EventType.NOTE_ADDED.name })
            assertEquals("Initial note:\nInitial note", orderEvents.single { it.eventType == EventType.ORDER_CREATED.name }.details)
            assertEquals(1, orderEvents.count { it.eventType == EventType.PHOTO_ADDED.name })
            assertEquals(2, orderEvents.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            val photo = orderEvents.single { it.eventType == EventType.PHOTO_ADDED.name }
            assertEquals("photos/${h.repo.deviceId}/$order-1.jpg", photo.photoFilename)
            assertTrue(File(h.context.filesDir, "developer/orders/$order/${photo.photoFilename}").isFile)
            val report = File(h.context.filesDir, "developer/orders/$order/$order.md").readText()
            orderEvents.forEach { assertTrue(report.contains(it.eventId)) }
            assertEquals(0, h.events().count { it.eventType == EventType.EMPLOYEE_LOGOUT.name })
            h.repo.logout()
            h.repo.logout()
            assertNull(h.repo.snapshot().session)
            assertEquals(1, h.events().count { it.eventType == EventType.EMPLOYEE_LOGOUT.name })
            h.restart()
            assertEquals(orderEvents.size, h.db.dao().eventsForOrder(orderKey(order, true)).size)
        }
    }

    @Test fun bufferedPhotosAreRecoveredAfterStorageFailsForConsecutiveCaptures() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val orderDirectory = File(h.context.filesDir, "developer/orders/$order")
            val blockedPhotos = File(orderDirectory, "photos").apply { writeText("Simulated storage failure") }
            val images = List(2) { index -> byteArrayOf(-1, -40, index.toByte(), -1, -39) }

            for (image in images) {
                val capture = File.createTempFile("workflow-photo", ".jpg", h.context.cacheDir)
                try {
                    capture.writeBytes(image)
                    val failure = runCatching { h.repo.addPhoto(capture, order) }.exceptionOrNull()
                    assertTrue(failure?.message.orEmpty().contains("Action retained for retry"))
                } finally {
                    capture.delete()
                }
            }
            val queued = h.db.dao().pendingOperations()
            assertEquals(2, queued.size)
            assertTrue(queued.all { File(requireNotNull(it.photoPath)).isFile })
            assertTrue(h.events().none { it.eventType == EventType.PHOTO_ADDED.name })

            assertTrue(blockedPhotos.delete())
            h.restart()
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            assertEquals(2, h.events().count { it.eventType == EventType.PHOTO_ADDED.name })
            images.forEachIndexed { index, image ->
                assertArrayEquals(image, File(orderDirectory, "photos/${h.repo.deviceId}/$order-${index + 1}.jpg").readBytes())
            }
            assertTrue(queued.none { File(requireNotNull(it.photoPath)).exists() })
        }
    }

    private suspend fun Harness.reservePhoto(order: String): PhotoJob {
        val session = requireNotNull(db.dao().activeSession())
        return repo.photos.reserve(order, requireNotNull(session.activeOrderSessionId))
    }

    private fun writeCameraJpeg(job: PhotoJob, color: Int = Color.BLUE) {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            job.captureFile.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun cameraCaptureRequiresDurableJpegAndQueuesSeveralPhotosBeforeSaving() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val interrupted = h.reservePhoto(order)
            assertEquals(PhotoStatus.CAPTURING, h.db.dao().photo(interrupted.id)?.status)
            assertTrue(runCatching { h.repo.photos.accept(interrupted) }.isFailure)
            h.repo.photos.abandon(interrupted, "No camera output")
            assertEquals(PhotoStatus.CAPTURE_FAILED, h.db.dao().photo(interrupted.id)?.status)

            val jobs = List(5) { index ->
                h.reservePhoto(order).also { job ->
                    writeCameraJpeg(job, Color.BLUE + index)
                    h.repo.photos.accept(job)
                    assertEquals(PhotoStatus.QUEUED, h.db.dao().photo(job.id)?.status)
                    assertTrue(job.stagedFile.isFile)
                    assertFalse(job.captureFile.exists())
                }
            }
            val thumbnail = h.repo.photos.thumbnail(jobs.first(), 40)
            assertEquals(40, thumbnail.width)
            thumbnail.recycle()
            assertTrue(h.events().none { it.eventType == EventType.PHOTO_ADDED.name })
            assertTrue(runCatching { h.repo.closeOrder(false) }.isFailure)
            assertTrue(h.events().none { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            h.restart()
            h.repo.photos.drain()
            h.repo.photos.drain()
            val photos = h.events().filter { it.eventType == EventType.PHOTO_ADDED.name }.associateBy { it.eventId }
            assertEquals(jobs.map { it.id }.toSet(), photos.keys)
            jobs.forEachIndexed { index, job ->
                assertTrue(requireNotNull(photos[job.id]?.photoFilename).endsWith("$order-${index + 1}.jpg"))
                assertEquals(PhotoStatus.SAVED, h.db.dao().photo(job.id)?.status)
                assertTrue(h.db.dao().photo(job.id)?.reportPending == true)
                assertFalse(job.stagedFile.exists())
            }
            assertTrue(h.repo.photos.flushReports())
            assertTrue(h.db.dao().photoReports().isEmpty())
            val report = File(h.context.filesDir, "developer/orders/$order/$order.md").readText()
            assertTrue(photos.values.all { requireNotNull(it.photoFilename) in report })
            h.repo.closeOrder(false)
            assertEquals(1, h.events().count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
        }
    }

    @Test fun cameraPhotoSurvivesSafFailureAndMidnightWithOriginalAttribution() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Original", "CAMERA-ORIGINAL", true)
            h.repo.saveEmployee(null, "Next", "CAMERA-NEXT", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("CAMERA-ORIGINAL")
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val original = requireNotNull(h.db.dao().activeSession())
            val root = requireNotNull(DocumentFile.fromTreeUri(h.context, Uri.parse(h.tree)))
            val orderFolder = requireNotNull(root.findFile(order))
            val block = requireNotNull(orderFolder.createFile("application/octet-stream", "photos"))
            val photo = h.reservePhoto(order)
            writeCameraJpeg(photo)
            h.repo.photos.accept(photo)
            h.repo.photos.drain()
            assertEquals(PhotoStatus.FAILED, h.db.dao().photo(photo.id)?.status)
            assertTrue(photo.stagedFile.isFile)
            assertTrue(runCatching { h.repo.closeOrder(false) }.isFailure)

            h.clock.time = Instant.parse("2026-11-20T00:01:00Z")
            assertTrue(runCatching { h.reservePhoto(order) }.isFailure)
            h.restart()
            assertNull(h.repo.validateSession())
            h.repo.loginBarcode("CAMERA-NEXT")
            assertTrue(block.delete())
            h.repo.photos.retry(photo.orderKey)
            h.repo.photos.drain()
            h.repo.photos.drain()
            val saved = h.events(false).single { it.eventId == photo.id }
            assertEquals("Original", saved.username)
            assertEquals(original.employeeId, saved.employeeId)
            assertEquals(original.activeOrderSessionId, saved.orderSessionId)
            assertEquals(original.id, h.db.dao().photo(photo.id)?.employeeSessionId)
            assertEquals(1, h.repo.storage.readEvents(h.tree, false).count { it.eventId == photo.id })
            assertFalse(photo.stagedFile.exists())
        }
    }

    @Test fun completedCameraFileIsRecoveredIfTheProcessDiesBeforeQueueing() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val photo = h.reservePhoto(order)
            writeCameraJpeg(photo)
            assertEquals(PhotoStatus.CAPTURING, h.db.dao().photo(photo.id)?.status)
            h.restart()
            h.repo.photos.drain()
            assertEquals(PhotoStatus.SAVED, h.db.dao().photo(photo.id)?.status)
            assertEquals(1, h.events().count { it.eventId == photo.id })
        }
    }

    @Test fun cameraQueueLimitRejectsMoreCapturesWithoutDroppingAcceptedFiles() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val jobs = List(PHOTO_QUEUE_LIMIT) {
                h.reservePhoto(order).also {
                    writeCameraJpeg(it)
                    h.repo.photos.accept(it)
                }
            }
            assertTrue(runCatching { h.reservePhoto(order) }.exceptionOrNull()?.message.orEmpty().contains("queue full"))
            assertTrue(jobs.all { it.stagedFile.isFile })
            h.repo.photos.drain()
            assertTrue(jobs.all { h.db.dao().photo(it.id)?.status == PhotoStatus.SAVED })
            assertEquals(PHOTO_QUEUE_LIMIT, h.events().count { it.eventType == EventType.PHOTO_ADDED.name })
        }
    }

    @Test fun cameraRecoveryReusesFinalizedDestinationAndCleansAnInterruptedCapture() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val published = h.reservePhoto(order)
            writeCameraJpeg(published)
            h.repo.photos.accept(published)
            val name = "$order-1.jpg"
            val audit = EventCodec.decode(published.eventJson).copy(details = "Photo: $name",
                photoFilename = "photos/${h.repo.deviceId}/$name")
            h.db.dao().updatePhoto(published.copy(status = PhotoStatus.SAVING, targetName = name, eventJson = EventCodec.encode(audit)))
            h.repo.storage.savePhoto(null, audit, published.stagedFile, name)
            h.repo.storage.appendEvent(null, audit)

            val interrupted = h.reservePhoto(order)
            interrupted.captureFile.writeBytes(byteArrayOf(-1, -40, 1))
            h.restart()
            h.repo.photos.drain()
            assertEquals(PhotoStatus.CAPTURE_FAILED, h.db.dao().photo(interrupted.id)?.status)
            assertFalse(interrupted.captureFile.exists())
            assertEquals(PhotoStatus.SAVED, h.db.dao().photo(published.id)?.status)
            assertEquals(1, h.events().count { it.eventType == EventType.PHOTO_ADDED.name })
            val destination = File(h.context.filesDir, "developer/orders/$order/photos/${h.repo.deviceId}")
            assertEquals(listOf(name), destination.list()?.toList())
        }
    }

    @Test fun failedCloseDoesNotPublishLaterWithoutAnotherCloseRequest() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val directory = File(h.context.filesDir, "developer/orders/$order")
            val events = File(directory, "events")
            val backup = File(directory, "events-backup")
            assertTrue(events.renameTo(backup))
            events.writeText("Simulated storage failure")
            assertTrue(runCatching { h.repo.closeOrder(false) }.isFailure)
            assertTrue(events.delete())
            assertTrue(backup.renameTo(events))
            h.restart()
            assertEquals(order, h.repo.snapshot().order?.orderNumber)
            assertTrue(h.events().none { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            h.repo.closeOrder(false)
            assertEquals(1, h.events().count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
        }
    }

    @Test fun manualLogoutInterruptsOpenOrderAndAllowsFreshSameDayLogin() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Saved before manual logout")
            val originalSession = h.repo.snapshot().session!!.id
            h.repo.logout()
            h.repo.logout()
            assertNull(h.repo.snapshot().session)
            val history = h.events()
            assertEquals(1, history.count { it.eventType == EventType.EMPLOYEE_LOGOUT.name })
            assertEquals(1, history.count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertEquals(0, history.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            assertEquals("Test User", history.single { it.eventType == EventType.EMPLOYEE_LOGOUT.name }.username)
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            h.repo.loginBarcode(AppRepository.TEST_BARCODE, true)
            assertNotEquals(originalSession, h.repo.snapshot().session!!.id)
            h.repo.openOrder(order)
            assertTrue(h.repo.snapshot().orderEvents.any { it.details == "Initial note:\nSaved before manual logout" })
        }
    }

    @Test fun failedActionsNeverCreateSuccessEvents() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "")
            val before = h.events().map { it.eventId }
            assertTrue(runCatching { h.repo.addNote(" ") }.isFailure)
            assertTrue(runCatching { h.repo.createOrder("../escape", "") }.isFailure)
            val notJpeg = File.createTempFile("not-a-photo", ".jpg", h.context.cacheDir)
            try {
                notJpeg.writeText("This is not a JPEG")
                assertTrue(runCatching { h.repo.addPhoto(notJpeg) }.isFailure)
            } finally { notJpeg.delete() }
            assertEquals(before, h.events().map { it.eventId })
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            h.repo.closeOrder(false)
            val afterClose = h.events().map { it.eventId }
            assertTrue(runCatching { h.repo.closeOrder(false) }.isFailure)
            assertTrue(runCatching { h.repo.createOrder(order, "") }.isFailure)
            assertEquals(afterClose, h.events().map { it.eventId })
        }
    }

    @Test fun successfulSharedWriteRecoversAfterLocalIndexFailureWithoutRepeatingAction() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val session = requireNotNull(h.repo.snapshot().session)
            val order = h.newOrder()
            val event = ActivityEvent(eventType = EventType.ORDER_CREATED.name, timestampUtc = h.clock.millis(),
                timezoneId = h.clock.zone.id, username = session.username, employeeId = session.employeeId,
                deviceId = h.repo.deviceId, deviceModel = h.repo.deviceModel, orderNumber = order,
                orderSessionId = UUID.randomUUID().toString(), details = "Saved before local index interruption", isDeveloperEvent = true)
            h.db.dao().queueOperation(PendingOperationEntity(event.eventId, EventCodec.encode(event), treeUri = h.tree, employeeSessionId = session.id))
            h.repo.storage.appendEvent(h.tree, event) // Simulate crash after successful shared write, before Room commit.
            assertNull(h.db.dao().orderEvent(event.eventId))
            h.restart()
            h.repo.refreshOrders()
            h.repo.refreshOrders()
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            assertEquals(1, h.events().count { it.eventId == event.eventId })
            assertEquals(1, h.db.dao().eventsForOrder(orderKey(order, true)).count { it.eventId == event.eventId })
            assertEquals(1, h.repo.storage.readEvents(h.tree, true).count { it.eventId == event.eventId })
            assertEquals(order, h.repo.snapshot().order?.orderNumber)
        }
    }

    @Test fun expiredUncommittedNoteAndCloseNeverBecomeSuccessfulActions() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Previously saved work")
            val session = requireNotNull(h.repo.snapshot().session)
            val unsaved = listOf(EventType.NOTE_ADDED, EventType.ORDER_SESSION_CLOSED).map { type ->
                ActivityEvent(eventType = type.name, timestampUtc = h.clock.millis(), timezoneId = h.clock.zone.id,
                    username = session.username, employeeId = session.employeeId, deviceId = h.repo.deviceId,
                    deviceModel = h.repo.deviceModel, orderNumber = order, orderSessionId = session.activeOrderSessionId,
                    details = "Uncommitted action must not become success after expiry", isDeveloperEvent = true)
            }
            for (event in unsaved) h.db.dao().queueOperation(PendingOperationEntity(event.eventId,
                EventCodec.encode(event), treeUri = h.tree, employeeSessionId = session.id))
            h.clock.time = Instant.parse("2026-11-20T09:00:00Z")
            h.restart()
            h.repo.refreshOrders()
            assertNull(h.repo.snapshot().session)
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            val deviceHistory = h.events()
            val orderHistory = h.db.dao().eventsForOrder(orderKey(order, true)).map { EventCodec.decode(it.eventJson) }
            val sharedHistory = h.repo.storage.readEvents(h.tree, true)
            unsaved.forEach { event ->
                assertFalse(deviceHistory.any { it.eventId == event.eventId })
                assertFalse(orderHistory.any { it.eventId == event.eventId })
                assertFalse(sharedHistory.any { it.eventId == event.eventId })
            }
            assertEquals(0, orderHistory.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            assertEquals(1, orderHistory.count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertEquals(1, deviceHistory.count { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name })
            assertTrue(orderHistory.any { it.details == "Initial note:\nPreviously saved work" })
        }
    }

    @Test fun finalizedCloseBeforeMidnightStillRecoversItsAuditAfterExpiry() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Saved before successful close")
            val session = requireNotNull(h.repo.snapshot().session)
            h.clock.time = Instant.parse("2026-11-19T23:59:59Z")
            val completed = ActivityEvent(eventType = EventType.ORDER_SESSION_CLOSED.name,
                timestampUtc = h.clock.millis(), timezoneId = h.clock.zone.id, username = session.username,
                employeeId = session.employeeId, deviceId = h.repo.deviceId, deviceModel = h.repo.deviceModel,
                orderNumber = order, orderSessionId = session.activeOrderSessionId,
                details = "Close completed before midnight; local indexing interrupted", isDeveloperEvent = true)
            h.db.dao().queueOperation(PendingOperationEntity(completed.eventId, EventCodec.encode(completed),
                treeUri = h.tree, employeeSessionId = session.id))
            h.repo.storage.appendEvent(h.tree, completed)
            assertNull(h.db.dao().orderEvent(completed.eventId))
            h.clock.time = Instant.parse("2026-11-20T09:00:00Z")
            h.restart()
            h.repo.refreshOrders()
            assertNull(h.repo.snapshot().session)
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            val history = h.events()
            assertEquals(1, history.count { it.eventId == completed.eventId })
            assertEquals(1, history.count { it.eventType == EventType.ORDER_SESSION_CLOSED.name })
            assertEquals(0, history.count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertEquals(1, history.count { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name })
            assertEquals(1, h.repo.storage.readEvents(h.tree, true).count { it.eventId == completed.eventId })
        }
    }

    @Test fun timezoneDeadlineShorteningPersistsAcrossRestart() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            h.clock.timeZone = ZoneId.of("Europe/Helsinki")
            h.clock.time = Instant.parse("2026-11-19T10:00:00Z")
            val session = requireNotNull(h.repo.snapshot().session)
            assertEquals(Instant.parse("2026-11-19T22:00:00Z").toEpochMilli(), session.expiresAtUtc)
            assertEquals("Europe/Helsinki", session.expiresTimezoneId)
            h.clock.timeZone = ZoneId.of("Europe/London")
            h.clock.time = Instant.parse("2026-11-19T22:15:00Z")
            h.restart()
            assertNull(h.repo.snapshot().session)
            val expiration = h.events().single { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name }
            assertEquals(session.expiresAtUtc, expiration.timestampUtc)
            assertEquals("Europe/Helsinki", expiration.timezoneId)
        }
    }

    @Test fun developerEventsAndExportsStaySeparateAndRequireAdmin() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Private test note")
            val testCreation = h.events().single { it.eventType == EventType.ORDER_CREATED.name }
            assertFalse(h.repo.activity.page(ActivityFilter(), 0).any { it.eventId == testCreation.eventId })
            assertTrue(h.repo.activity.page(ActivityFilter(developer = true), 0).any { it.eventId == testCreation.eventId })
            assertTrue(h.repo.storage.readEvents(h.tree, false).isEmpty())
            val destinationRoot = requireNotNull(DocumentFile.fromTreeUri(h.context, android.net.Uri.parse(h.tree)))
            val destination = requireNotNull(destinationRoot.createFile("text/markdown", "test-activity.md"))
            h.repo.logoutAdmin()
            assertTrue(runCatching { h.repo.activity.page(ActivityFilter(developer = true), 0) }.isFailure)
            assertTrue(runCatching { h.repo.activity.export(destination.uri, h.repo.deviceId, h.repo.deviceModel, true) }.isFailure)
            assertTrue(runCatching { h.repo.setDeveloperMode(false) }.isFailure)
            h.repo.authenticateAdmin(PIN)
            h.repo.activity.export(destination.uri, h.repo.deviceId, h.repo.deviceModel, true)
            val exported = h.context.contentResolver.openInputStream(destination.uri)!!.bufferedReader().use { it.readText() }
            assertTrue(exported.contains("TEST ACTIVITY"))
            assertTrue(exported.contains(testCreation.eventId))
            assertFalse(exported.contains("ADMIN_LOGIN"))
            assertTrue(File(h.context.filesDir, "admin/activity/device-activity.md").isFile)
            assertTrue(File(h.context.filesDir, "developer/activity/device-activity.md").isFile)
        }
    }

    @Test fun adminControlledMidnightSimulationPreservesWorkAndDoesNotChangeRealClock() = runBlocking {
        withHarness { h ->
            assertTrue(runCatching { h.repo.simulateMidnight() }.isFailure)
            h.enableAndLoginTestUser()
            val order = h.newOrder()
            h.repo.createOrder(order, "Keep this note")
            val before = h.clock.instant()
            h.repo.simulateMidnight()
            assertEquals(before, h.clock.instant())
            assertNull(h.repo.snapshot().session)
            assertEquals(1, h.events().count { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name })
            assertEquals(1, h.events().count { it.eventType == EventType.ORDER_SESSION_CANCELLED.name })
            assertTrue(h.events(false).none { it.eventType == EventType.SESSION_EXPIRED_MIDNIGHT.name })
            assertTrue(h.db.dao().eventsForOrder(orderKey(order, true)).map { EventCodec.decode(it.eventJson) }
                .any { it.details == "Initial note:\nKeep this note" })
        }
    }

    @Test fun sharedFolderEventsPopulateOrderCacheWithoutPollutingPrivateDeviceAudit() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "ALICE-PRODUCTION", true)
            val order = h.newOrder()
            val remote = ActivityEvent(eventType = EventType.ORDER_CREATED.name,
                timestampUtc = Instant.parse("2026-11-18T12:00:00Z").toEpochMilli(), timezoneId = "Europe/London",
                username = "Bob", employeeId = UUID.randomUUID().toString(), deviceId = "remote-phone",
                deviceModel = "Google Pixel 4a", orderNumber = order, orderSessionId = UUID.randomUUID().toString(),
                details = "Created on another phone")
            h.repo.storage.appendEvent(h.tree, remote)
            h.repo.loginBarcode("ALICE-PRODUCTION")
            h.repo.refreshOrders()
            assertTrue(h.repo.snapshot().orders.any { it.orderNumber == order })
            assertNotNull(h.db.dao().orderEvent(remote.eventId))
            assertFalse(h.events(false).any { it.eventId == remote.eventId })

            val remoteClose = remote.copy(eventId = UUID.randomUUID().toString(),
                eventType = EventType.ORDER_SESSION_CLOSED.name, timestampUtc = remote.timestampUtc + 10_000)
            assertEquals(OrderStatus.IN_PROGRESS, h.repo.snapshot().orders.single().status)
            h.repo.storage.appendEvent(h.tree, remoteClose)
            repeat(2) { h.repo.refreshOrders(rebuildReports = false) }
            assertEquals(OrderStatus.CLOSED, h.repo.snapshot().orders.single().status)
            assertEquals("Bob", h.repo.snapshot().orders.single().lastEmployee)
            assertEquals(1, h.db.dao().eventsForOrder(orderKey(order, false)).count { it.eventId == remoteClose.eventId })
            h.restart()
            assertEquals(OrderStatus.CLOSED, h.repo.snapshot().orders.single().status)
            h.repo.openOrder(order)
            assertEquals(OrderStatus.IN_PROGRESS, h.repo.snapshot().orders.single().status)
            assertTrue(h.repo.snapshot().orderEvents.any { it.eventId == remote.eventId })
            val localOpen = h.events(false).single { it.eventType == EventType.ORDER_OPENED.name }
            assertEquals("Alice", localOpen.username)
            assertEquals(h.repo.deviceId, localOpen.deviceId)
        }
    }

    @Test fun exactSearchReopensBackgroundImportedClosedOrderOnceWithOriginalEmployee() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "SEARCH-ALICE", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("SEARCH-ALICE")
            val originalSession = requireNotNull(h.repo.snapshot().session)
            val number = h.newOrder()
            val remote = ActivityEvent(eventType = EventType.ORDER_CREATED.name,
                timestampUtc = h.clock.millis() - 2000, timezoneId = "UTC", username = "Remote",
                employeeId = UUID.randomUUID().toString(), deviceId = "other-device", deviceModel = "Pixel",
                orderNumber = number, orderSessionId = UUID.randomUUID().toString())
            h.repo.storage.appendEvent(h.tree, remote)
            h.repo.storage.appendEvent(h.tree, remote.copy(eventId = UUID.randomUUID().toString(),
                eventType = EventType.ORDER_SESSION_CLOSED.name, timestampUtc = h.clock.millis() - 1000))

            assertNull(h.db.dao().order(orderKey(number, false)))
            assertFalse(h.repo.openOrderFromSearch(number))
            h.repo.refreshOrders(rebuildReports = false)
            val results = coroutineScope {
                List(2) { async { h.repo.openOrderFromSearch("  ${number.uppercase()}  ") } }.awaitAll()
            }
            assertEquals(1, results.count { it })
            val snapshot = h.repo.snapshot()
            assertEquals(number, snapshot.order?.orderNumber)
            assertEquals(originalSession.id, snapshot.session?.id)
            assertEquals(h.clock.millis(), snapshot.order?.updatedAtUtc)
            assertEquals(OrderStatus.IN_PROGRESS, snapshot.orders.single().status)
            val opened = h.events(false).single { it.eventType == EventType.ORDER_OPENED.name }
            assertEquals("Alice", opened.username)
            assertEquals(originalSession.employeeId, opened.employeeId)
            assertEquals(1, h.repo.storage.readEvents(h.tree, false).count { it.eventType == EventType.ORDER_OPENED.name })
        }
    }

    @Test fun createRejectsAnOrderThatHasNotYetBeenImported() = runBlocking {
        withHarness { h ->
            h.repo.authenticateAdmin(PIN)
            h.repo.saveEmployee(null, "Alice", "CREATE-NOT-INDEXED", true)
            h.repo.logoutAdmin()
            h.repo.loginBarcode("CREATE-NOT-INDEXED")
            val number = h.newOrder()
            val remote = ActivityEvent(eventType = EventType.ORDER_CREATED.name,
                timestampUtc = h.clock.millis() - 1, timezoneId = "UTC", username = "Remote",
                employeeId = "remote", deviceId = "other-device", deviceModel = "Fixture",
                orderNumber = number, orderSessionId = UUID.randomUUID().toString())
            h.repo.storage.appendEvent(h.tree, remote)
            assertNull(h.db.dao().order(orderKey(number, false)))
            assertTrue(runCatching { h.repo.createOrder(number, "") }.exceptionOrNull() is OrderAlreadyExists)
            assertTrue(h.db.dao().pendingOperations().isEmpty())
            assertNull(h.repo.snapshot().order)
            assertEquals(listOf(remote), h.repo.storage.readEvents(h.tree, false))
        }
    }

    @Test fun partialMissingAndAmbiguousSearchesNeverOpenOrCreateOrders() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val prefix = h.newOrder()
            val first = "${prefix}12345"
            val second = "${prefix}99123"
            h.testOrders += listOf(first, second, prefix.uppercase())
            for (order in listOf(first, second, prefix, prefix.uppercase())) {
                h.repo.createOrder(order, "")
                h.repo.closeOrder(false)
            }
            assertFalse(h.repo.openOrderFromSearch("123"))
            assertFalse(h.repo.openOrderFromSearch("no-such-order"))
            assertFalse(h.repo.openOrderFromSearch(prefix.replaceFirstChar { it.uppercaseChar() }))
            assertNull(h.repo.snapshot().session?.activeOrderKey)
            assertEquals(4, h.events().count { it.eventType == EventType.ORDER_CREATED.name })
            assertTrue(h.events().none { it.eventType == EventType.ORDER_OPENED.name })
            assertTrue(h.repo.openOrderFromSearch(prefix))
            assertEquals(prefix, h.repo.snapshot().order?.orderNumber)
        }
    }

    @Test fun exactSearchStaysClosedWhenFolderIsMissingOrEmployeeHasExpired() = runBlocking {
        withHarness { h ->
            h.enableAndLoginTestUser()
            val missing = h.newOrder()
            val existing = h.newOrder()
            for (order in listOf(missing, existing)) {
                h.repo.createOrder(order, "")
                h.repo.closeOrder(false)
            }
            val folder = File(h.context.filesDir, "developer/orders/$missing")
            assertTrue(folder.deleteRecursively())
            assertTrue(runCatching { h.repo.openOrderFromSearch(missing) }.exceptionOrNull()
                ?.message.orEmpty().contains("Order folder is unavailable"))
            assertFalse(folder.exists())
            assertNull(h.repo.snapshot().order)
            assertEquals("Test User", h.repo.snapshot().session?.username)
            h.clock.time = Instant.parse("2026-11-20T00:00:00Z")
            assertTrue(runCatching { h.repo.openOrderFromSearch(existing) }.isFailure)
            assertNull(h.repo.snapshot().session)
            assertTrue(h.events().none { it.eventType == EventType.ORDER_OPENED.name })
        }
    }

    @Test fun soundEffectsPreferencePersistsAcrossRepositoryRestart() = runBlocking {
        withHarness { h ->
            val original = h.repo.snapshot().settings.soundEffectsEnabled
            try {
                assertTrue(runCatching { h.repo.setSoundEffectsEnabled(false) }.isFailure)
                h.repo.authenticateAdmin(PIN)
                h.repo.setSoundEffectsEnabled(false)
                h.restart()
                assertFalse(h.repo.snapshot().settings.soundEffectsEnabled)
                h.repo.authenticateAdmin(PIN)
                h.repo.setSoundEffectsEnabled(true)
                h.restart()
                assertTrue(h.repo.snapshot().settings.soundEffectsEnabled)
            } finally {
                SettingsStore(h.context).setSoundEffectsEnabled(original)
            }
        }
    }

    companion object {
        private const val PIN = "482615"
        private val PIN_VERIFIER = PinHasher.create(PIN)
    }
}
