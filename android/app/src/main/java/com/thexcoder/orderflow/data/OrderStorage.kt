package com.thexcoder.orderflow.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.EventCodec
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.validateOrderNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

internal class PhotoNameCollision : IOException("A photo already uses this filename.")

/** SAF is used only for production order artifacts. Private developer data never enters that tree. */
class OrderStorage(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val developerRoot = File(appContext.filesDir, "developer/orders")
    private val mutex = Mutex()
    private val photoPublication = Mutex()
    private data class FolderKey(val treeUri: String, val number: String)
    // SAF IDs are opaque. Cache discovered handles, and verify them before reuse.
    private val orderFolders = android.util.LruCache<FolderKey, SafNode>(6_000)
    private val problems = CopyOnWriteArrayList<String>()
    private val sharedTypes = setOf(EventType.ORDER_CREATED.name, EventType.ORDER_OPENED.name,
        EventType.ORDER_SESSION_CLOSED.name, EventType.ORDER_SESSION_CANCELLED.name,
        EventType.PHOTO_ADDED.name, EventType.NOTE_ADDED.name)

    private data class PhotoLocation(val treeUri: String?, val order: String, val developer: Boolean, val device: String)
    private data class PhotoDirectory(val node: Node, var highestSequence: Long? = null)
    // Accessed only under the storage mutex. A failed operation invalidates the provider handle.
    private val photoFolders = android.util.LruCache<PhotoLocation, PhotoDirectory>(8)

    private fun photoFolder(location: PhotoLocation, requireOrder: Boolean): PhotoDirectory {
        photoFolders.get(location)?.let { return it }
        val root = root(location.treeUri, location.developer, true)!!
        val order = if (requireOrder) {
            root.find(location.order)?.takeIf { it.isDirectory }
                ?: throw IOException("Order folder is missing. Restore the selected order folder before retrying.")
        } else root.directory(location.order)
        return PhotoDirectory(order.directory("photos").directory(segment(location.device)))
            .also { photoFolders.put(location, it) }
    }

    fun diagnostics(): List<String> = problems.toList()

    private fun problem(message: String) {
        // Diagnostics are bounded; the activity history itself is never truncated.
        if (problems.size >= 100) problems.removeAt(0)
        problems.add(message)
        Log.w("OrderFlowStorage", "Invalid or unavailable shared order data")
    }

    suspend fun appendEvent(treeUri: String?, event: ActivityEvent, beforeFinalize: () -> Unit = {}) = appendEvent(treeUri, event, {}, beforeFinalize)

    internal suspend fun appendEvent(treeUri: String?, event: ActivityEvent, onPublished: () -> Unit,
        beforeFinalize: () -> Unit, requireOrderFolder: Boolean = false, creatingOrder: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(event.eventType in sharedTypes) { "Only order events belong in shared storage" }
            val order = validateOrderNumber(requireNotNull(event.orderNumber))
            val serialization = PhotoTiming.now()
            val json = OrderPerformance.measure("event_encode_validate") {
                EventCodec.encode(event).also(EventCodec::decode)
            }
            if (event.eventType == EventType.PHOTO_ADDED.name) PhotoTiming.log("event_json_encode_validate", serialization)
            val root = root(treeUri, event.isDeveloperEvent, true)!!
            val orderFolder = OrderPerformance.measure("order_folder_lookup_create") {
                orderFolder(root, treeUri, event.isDeveloperEvent, order, requireOrderFolder, creatingOrder)
            }
            val events = orderFolder.directory("events").directory(segment(event.deviceId))
            OrderPerformance.measure("event_write_verify") {
                immutableBytes(events, "${event.eventId}.json", json.toByteArray(Charsets.UTF_8),
                    "application/json", "${event.eventId}.pending", onPublished, beforeFinalize)
            }
        }
    }

    suspend fun readEvents(treeUri: String?, developer: Boolean): List<ActivityEvent> =
        withContext(Dispatchers.IO) {
            // Immutable final JSON can be read without holding the writer mutex.
            val root = root(treeUri, developer, false) ?: return@withContext emptyList()
            val result = LinkedHashMap<String, ActivityEvent>()
            for (order in root.children().filter { it.isDirectory }) {
                currentCoroutineContext().ensureActive()
                if (treeUri != null && !developer && order is SafNode) orderFolders.put(FolderKey(treeUri, order.name), order)
                val orderNumber = runCatching { validateOrderNumber(order.name) }.getOrNull() ?: continue
                val devices = try {
                    order.find("events")?.children().orEmpty().filter { it.isDirectory }
                } catch (failure: IOException) {
                    problem("Skipped order directory ${order.name}: ${failure.message}")
                    continue
                }
                for (device in devices) {
                    val files = try { device.children() } catch (failure: IOException) {
                        problem("Skipped event directory ${order.name}/${device.name}: ${failure.message}")
                        continue
                    }
                    for (file in files.filter { !it.isDirectory && it.name.endsWith(".json") }) {
                        try {
                            val raw = file.readLimited(MAX_EVENT_BYTES).toString(Charsets.UTF_8)
                            val event = EventCodec.decode(raw)
                            require(event.eventType in sharedTypes) { "Unexpected shared event type" }
                            require(event.orderNumber == orderNumber) { "Order directory does not match event" }
                            require(event.isDeveloperEvent == developer) { "Test/production history mismatch" }
                            require(event.deviceId == device.name) { "Device directory does not match event" }
                            require(file.name == "${event.eventId}.json") { "UUID filename does not match event" }
                            val previous = result[event.eventId]
                            require(previous == null || previous == event) { "Conflicting duplicate event UUID" }
                            result[event.eventId] = event
                        } catch (error: Exception) {
                            problem("Skipped ${order.name}/events/${device.name}/${file.name}: ${error.message}")
                        }
                    }
                }
            }
            result.values.sortedWith(compareBy<ActivityEvent> { it.timestampUtc }.thenBy { it.eventId })
        }

    /** Reserve and publish under one lock shared by camera jobs and imported photos. */
    internal suspend fun publishPhoto(
        treeUri: String?, event: ActivityEvent, source: File, reservedName: String?, requireOrder: Boolean,
        persistName: suspend (ActivityEvent, String) -> Unit
    ): ActivityEvent = photoPublication.withLock {
        var audit = event
        val order = requireNotNull(event.orderNumber)
        suspend fun assign(name: String) {
            audit = event.copy(details = "Photo: $name", photoFilename = "photos/${event.deviceId}/$name")
            persistName(audit, name)
        }
        val name = reservedName ?: nextPhotoName(treeUri, order, event.deviceId, event.isDeveloperEvent, requireOrder)
            .also { assign(it) }
        val writing = PhotoTiming.now()
        val relative = try {
            savePhoto(treeUri, audit, source, name, requireOrder)
        } catch (collision: PhotoNameCollision) {
            val suffix = event.eventId.replace("-", "")
            if (name.endsWith("-$suffix.jpg")) throw collision
            val base = name.removeSuffix(".jpg").replace(Regex("-[a-f0-9]{32}$"), "")
            val replacement = "$base-$suffix.jpg"
            assign(replacement)
            savePhoto(treeUri, audit, source, replacement, requireOrder)
        }
        PhotoTiming.log("destination_photo", writing)
        check(relative == audit.photoFilename) { "Photo path changed unexpectedly" }
        audit
    }

    suspend fun nextPhotoName(treeUri: String?, orderNumber: String, deviceId: String,
        developer: Boolean, requireOrder: Boolean = false): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            val order = validateOrderNumber(orderNumber)
            val location = PhotoLocation(treeUri, order, developer, deviceId)
            try {
                val folder = photoFolder(location, requireOrder)
                val max = folder.highestSequence ?: run {
                    val pattern = Regex("${Regex.escape(order)}-(\\d+)(?:-[a-f0-9]{32})?\\.jpg(?:\\..*)?")
                    val highest = folder.node.children().mapNotNull {
                        pattern.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull()
                    }.maxOrNull() ?: 0L
                    folder.highestSequence = highest
                    highest
                }
                if (max == Long.MAX_VALUE) "$order-$max-${java.util.UUID.randomUUID().toString().replace("-", "")}.jpg"
                else "$order-${max + 1}.jpg"
            } catch (failure: Exception) {
                photoFolders.remove(location)
                throw failure
            }
        }
    }

    /** Returns the path relative to the order folder; the name is unique within this device namespace. */
    suspend fun savePhoto(treeUri: String?, event: ActivityEvent, source: File, filename: String, requireOrder: Boolean = false, beforeFinalize: () -> Unit = {}): String =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val order = validateOrderNumber(requireNotNull(event.orderNumber))
                require(Regex("${Regex.escape(order)}-[1-9][0-9]*(?:-[a-f0-9]{32})?\\.jpg").matches(filename)) { "Invalid photo name" }
                require(source.isFile && source.length() > 0L) { "Photo capture is missing or empty" }
                val location = PhotoLocation(treeUri, order, event.isDeveloperEvent, event.deviceId)
                try {
                    val folder = photoFolder(location, requireOrder)
                    val photos = folder.node
                    val desiredDigest = digest(source.inputStream())
                    val entries = photos.children().associateBy { it.name }
                    val existing = entries[filename]
                    if (existing != null) {
                        if (existing.isDirectory || digest(existing.openInput()) != desiredDigest) throw PhotoNameCollision()
                    } else {
                        val pendingName = "$filename.${event.eventId}.pending"
                        entries[pendingName]?.let { check(it.delete()) { "Cannot remove incomplete photo" } }
                        val pending = photos.create("application/octet-stream", pendingName)
                        var finalized = false
                        try {
                            pending.openOutput().use { output -> source.inputStream().use { it.copyTo(output) } }
                            check(digest(pending.openInput()) == desiredDigest) { "Photo verification failed" }
                            if (photos.find(filename) != null) throw PhotoNameCollision()
                            beforeFinalize()
                            check(pending.rename(filename)) { "Storage provider cannot finalize photos; choose a local folder" }
                            finalized = true
                            if (digest(pending.openInput()) != desiredDigest) {
                                check(pending.delete()) { "The destination photo is corrupt and could not be removed." }
                                error("Saved photo verification failed")
                            }
                        } catch (failure: Exception) {
                            // Only remove this operation's private write, never an unrelated final file.
                            if (!finalized && pending.name == pendingName) runCatching { pending.delete() }
                            throw failure
                        }
                    }
                    val sequence = filename.removePrefix("$order-").substringBefore('-').substringBefore('.').toLong()
                    folder.highestSequence?.let { folder.highestSequence = maxOf(it, sequence) }
                    "photos/${segment(event.deviceId)}/$filename"
                } catch (failure: Exception) {
                    photoFolders.remove(location)
                    throw failure
                }
            }
        }

    suspend fun writeOrderMarkdown(treeUri: String?, orderNumber: String, developer: Boolean,
        deviceId: String, markdown: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val order = validateOrderNumber(orderNumber)
            val directory = orderFolder(root(treeUri, developer, true)!!, treeUri, developer, order, requireExisting = true)
            // Each device owns its report, so simultaneous synchronization cannot lose the immutable history.
            replaceReport(directory.directory("reports"), "${segment(deviceId)}.md", markdown)
            // This is a convenient derived view. It may be regenerated by any device after importing all events.
            replaceReport(directory, "$order.md", markdown)
        }
    }

    suspend fun readPhoto(treeUri: String?, event: ActivityEvent, maxEdge: Int = 1_600): Bitmap = withContext(Dispatchers.IO) {
        require(maxEdge in 1..1_600)
        mutex.withLock {
            val order = requireNotNull(event.orderNumber)
            val filename = requireNotNull(event.photoFilename).substringAfterLast('/')
            val file = root(treeUri, event.isDeveloperEvent, false)?.find(order)
                ?.find("photos")?.find(segment(event.deviceId))?.find(filename)
                ?: throw IOException("Photo is unavailable. Refresh after the shared folder finishes syncing.")
            decodePhoto(file.imageSource(), maxEdge)
        }
    }

    /** Validate that a selected production tree really supports the local-folder protocol. */
    suspend fun validateTree(treeUri: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val directory = root(treeUri, false, true)!!
            val name = ".orderflow-check-${java.util.UUID.randomUUID()}"
            val probe = directory.create("application/octet-stream", name)
            try {
                probe.openOutput().use { it.write(byteArrayOf(79, 70)) }
                check(probe.readLimited(16).contentEquals(byteArrayOf(79, 70))) { "Cannot read selected folder" }
                check(probe.rename("$name.done")) { "Select a local folder that supports renaming files" }
            } finally {
                probe.delete()
                directory.find(name)?.delete()
                directory.find("$name.done")?.delete()
            }
        }
    }

    internal suspend fun requireOrderFolder(treeUri: String?, number: String, developer: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock { orderFolder(root(treeUri, developer, true)!!, treeUri, developer, number, requireExisting = true) }
            Unit
        }

    private fun orderFolder(root: Node, treeUri: String?, developer: Boolean, number: String,
        requireExisting: Boolean = false, creatingOrder: Boolean = false): Node {
        val key = if (treeUri != null && !developer) FolderKey(treeUri, number) else null
        val cached = key?.let { orderFolders.get(it) }
        val existing = cached?.revalidate(number) ?: if (creatingOrder) {
            // Let the provider create the exact name without enumerating all sibling orders.
            try { OrderPerformance.measure("order_folder_create") { root.createDirectory(number) } }
            catch (failure: Exception) { root.find(number) ?: throw failure }
        } else root.find(number)
        if (existing != null) {
            check(existing.isDirectory) { "A file already uses the folder name $number." }
            if (creatingOrder && existing.find("events")?.children().orEmpty().any { device ->
                    device.isDirectory && device.children().any { !it.isDirectory && it.name.endsWith(".json") }
                }) throw OrderAlreadyExists(number)
            if (key != null && existing is SafNode) orderFolders.put(key, existing)
            return existing
        }
        if (key != null) orderFolders.remove(key)
        if (requireExisting) throw IOException("Order folder is unavailable. Check the selected orders folder and refresh.")
        val created = root.createDirectory(number)
        if (key != null && created is SafNode) orderFolders.put(key, created)
        return created
    }

    suspend fun requireWritable(treeUri: String?, developer: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock { root(treeUri, developer, true) }
        Unit
    }

    private fun root(treeUri: String?, developer: Boolean, create: Boolean): Node? {
        if (developer) {
            if (create) check(developerRoot.isDirectory || developerRoot.mkdirs()) { "Cannot create private test folder" }
            return if (developerRoot.isDirectory) LocalNode(developerRoot) else null
        }
        if (treeUri.isNullOrBlank()) throw IOException("Storage folder is not configured. Ask an administrator to select it.")
        val document = try { DocumentFile.fromTreeUri(appContext, Uri.parse(treeUri)) }
        catch (failure: IllegalArgumentException) { throw unavailable(failure) }
        if (document == null || !document.isDirectory || !document.canRead()) throw unavailable()
        if (create && (!document.canWrite() || !supportsCreate(document.uri))) {
            throw IOException("Storage folder is not writable. Ask an administrator to select a writable folder.")
        }
        return SafNode(document.uri, document.name.orEmpty(), true)
    }

    private fun supportsCreate(uri: Uri): Boolean = try {
        resolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) and Document.FLAG_DIR_SUPPORTS_CREATE != 0
        } ?: false
    } catch (failure: Exception) {
        throw unavailable(failure)
    }

    private fun unavailable(cause: Throwable? = null) =
        IOException("Unable to access the selected storage folder. Ask an administrator to select it again.", cause)

    private fun segment(value: String): String {
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(value)) { "Invalid device identifier" }
        return value
    }

    private fun immutableBytes(directory: Node, name: String, bytes: ByteArray, mime: String, pendingName: String, onPublished: () -> Unit, beforeFinalize: () -> Unit) {
        val existing = directory.find(name)
        if (existing != null) {
            require(!existing.isDirectory && existing.readLimited(MAX_EVENT_BYTES).contentEquals(bytes)) {
                "Conflicting event $name was not overwritten"
            }
            onPublished()
            return
        }
        directory.find(pendingName)?.let { check(it.delete()) { "Cannot remove incomplete event" } }
        val pending = directory.create("application/octet-stream", pendingName)
        try {
            pending.openOutput().use { it.write(bytes) }
            check(pending.readLimited(MAX_EVENT_BYTES).contentEquals(bytes)) { "Event verification failed" }
            // Never replace a final event. UUIDs plus a device namespace make accidental collisions unlikely.
            check(directory.find(name) == null) { "Event already exists" }
            beforeFinalize()
            check(pending.rename(name)) { "Storage provider cannot finalize $mime files; select a local folder" }
            onPublished()
            check(pending.readLimited(MAX_EVENT_BYTES).contentEquals(bytes)) { "Saved event verification failed" }
        } catch (error: Exception) {
            directory.find(pendingName)?.delete()
            throw error
        }
    }

    private fun replaceReport(directory: Node, name: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val pendingName = "$name.pending"
        directory.find(pendingName)?.let { check(it.delete()) { "Cannot remove old temporary report" } }
        val pending = directory.create("application/octet-stream", pendingName)
        pending.openOutput().use { it.write(bytes) }
        check(pending.readLimited(MAX_REPORT_BYTES).contentEquals(bytes)) { "Report verification failed" }
        // SAF has no atomic replace. Preserve the old copy until a full new report exists.
        val backupName = "$name.previous"
        val old = directory.find(name)
        directory.find(backupName)?.delete()
        if (old != null) check(old.rename(backupName)) { "Cannot preserve previous report" }
        try {
            check(pending.rename(name)) { "Cannot finalize order report" }
            directory.find(backupName)?.delete()
        } catch (error: Exception) {
            directory.find(backupName)?.rename(name)
            throw error
        }
    }

    private fun digest(input: InputStream): String = input.use {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val read = it.read(buffer)
            if (read < 0) break
            hash.update(buffer, 0, read)
        }
        hash.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private interface Node {
        val name: String
        val isDirectory: Boolean
        fun children(): List<Node>
        fun find(name: String): Node? = children().firstOrNull { it.name == name }
        fun directory(name: String): Node
        fun createDirectory(name: String): Node = directory(name)
        fun create(mime: String, name: String): Node
        fun imageSource(): ImageDecoder.Source
        fun openInput(): InputStream
        fun openOutput(): OutputStream
        fun delete(): Boolean
        fun rename(name: String): Boolean
        fun readLimited(max: Int): ByteArray = openInput().use {
            val buffer = ByteArray(16 * 1024)
            val output = ByteArrayOutputStream()
            var count = 0
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                count += read
                require(count <= max) { "File exceeds size limit" }
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
    }

    private val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)

    private fun documentNode(uri: Uri): SafNode =
        resolver.query(uri, documentColumns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) SafNode(uri, cursor.getString(1), cursor.getString(2) == Document.MIME_TYPE_DIR)
            else null
        } ?: throw unavailable()

    private inner class SafNode(private var uri: Uri, override var name: String, override val isDirectory: Boolean) : Node {
        override fun children(): List<Node> = try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(uri))
            resolver.query(childrenUri, documentColumns, null, null, null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(0))
                        add(SafNode(childUri, cursor.getString(1), cursor.getString(2) == Document.MIME_TYPE_DIR))
                    }
                }
            } ?: throw unavailable()
        } catch (failure: RuntimeException) {
            throw unavailable(failure)
        }
        fun revalidate(expectedName: String): SafNode? = try {
            documentNode(uri).takeIf { it.isDirectory && it.name == expectedName }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        override fun directory(name: String): Node {
            val found = find(name)
            if (found != null) {
                check(found.isDirectory) { "A file already uses the folder name $name." }
                return found
            }
            return createDirectory(name)
        }
        override fun createDirectory(name: String): Node {
            val dir = createDocument(Document.MIME_TYPE_DIR, name)
            if (!dir.isDirectory || dir.name != name) {
                // The provider may pick another name if this directory arrived during synchronization.
                dir.delete()
                find(name)?.takeIf { it.isDirectory }?.let { return it }
                throw IOException("Unable to create folder $name with the requested name.")
            }
            return dir
        }
        override fun create(mime: String, name: String): Node {
            check(find(name) == null) { "File already exists: $name" }
            val child = createDocument(mime, name)
            if (child.name != name) {
                child.delete()
                error("Storage provider changed filename $name; nothing was overwritten")
            }
            return child
        }
        private fun createDocument(mime: String, name: String): SafNode {
            val created = try { DocumentsContract.createDocument(resolver, uri, mime, name) }
            catch (failure: Exception) { throw IOException("Unable to create $name. Check storage access.", failure) }
            return documentNode(created ?: throw IOException("Unable to create $name. Check storage access."))
        }
        override fun imageSource() = ImageDecoder.createSource(resolver, uri)
        override fun openInput(): InputStream = resolver.openInputStream(uri) ?: error("Cannot read $name")
        override fun openOutput(): OutputStream = resolver.openOutputStream(uri, "wt") ?: error("Cannot write $name")
        override fun delete(): Boolean = DocumentsContract.deleteDocument(resolver, uri)
        override fun rename(name: String): Boolean {
            uri = DocumentsContract.renameDocument(resolver, uri, name) ?: return false
            this.name = documentNode(uri).name
            return this.name == name
        }
    }

    private class LocalNode(private var file: File) : Node {
        override val name: String get() = file.name
        override val isDirectory: Boolean get() = file.isDirectory
        override fun children(): List<Node> = file.listFiles()?.map { LocalNode(it) } ?: emptyList()
        override fun find(name: String): Node? = File(file, name).takeIf(File::exists)?.let(::LocalNode)
        override fun directory(name: String): Node {
            val child = File(file, name)
            check(child.isDirectory || child.mkdirs()) { "Cannot create private directory" }
            return LocalNode(child)
        }
        override fun create(mime: String, name: String): Node {
            val child = File(file, name)
            check(child.createNewFile()) { "Private file already exists" }
            return LocalNode(child)
        }
        override fun imageSource() = ImageDecoder.createSource(file)
        override fun openInput(): InputStream = file.inputStream()
        override fun openOutput(): OutputStream = file.outputStream()
        override fun delete(): Boolean = file.delete()
        override fun rename(name: String): Boolean {
            val target = File(file.parentFile, name)
            if (target.exists()) return false
            if (!file.renameTo(target)) return false
            file = target
            return true
        }
    }

    private companion object {
        const val MAX_EVENT_BYTES = 1024 * 1024
        const val MAX_REPORT_BYTES = 128 * 1024 * 1024
    }
}
