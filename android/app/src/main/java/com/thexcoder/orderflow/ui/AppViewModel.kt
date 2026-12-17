package com.thexcoder.orderflow.ui

import android.app.Application
import android.app.Activity
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.thexcoder.orderflow.OrderFlowApplication
import com.thexcoder.orderflow.audio.SoundCue
import com.thexcoder.orderflow.audio.SoundEffects
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.data.AppRepository
import com.thexcoder.orderflow.data.OrderAlreadyExists
import com.thexcoder.orderflow.data.OrderPerformance
import com.thexcoder.orderflow.data.PhotoJob
import com.thexcoder.orderflow.data.PhotoProcessing
import com.thexcoder.orderflow.data.PhotoTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

class AppViewModel internal constructor(
    application: Application,
    private val repository: AppRepository
) : AndroidViewModel(application), AppActions, DataverseActions {
    constructor(application: Application) : this(application, (application as OrderFlowApplication).repository)
    private val sounds = SoundEffects(application)
    private val mutableState = MutableStateFlow(AppUiState())
    val state = mutableState.asStateFlow()
    private val dataverse by lazy { (application as OrderFlowApplication).dataverseSettings }
    override val dataverseState get() = dataverse.state
    @Volatile private var foreground = false
    @Volatile private var awaitingAdminPicker = false
    private var exportDeveloper = false
    private var pickerDeadline = 0L
    private val actionMutex = Mutex()
    private var pendingActions = 0
    private var initialized = false
    private var operationRunning = false
    private var refreshCounter = 0
    private var refreshJob: Job? = null
    private var manualRefreshRequested = false
    private var lastRefreshAt = -AUTOMATIC_REFRESH_MS
    private val photoProcessing by lazy {
        val app = application as OrderFlowApplication
        if (repository === app.repository) app.photoProcessing else PhotoProcessing(app, repository.photos)
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try { sounds.preload() }
            catch (error: RuntimeException) { Log.w("OrderFlowSounds", "Could not preload audio cues", error) }
        }
        execute {
            repository.initialize(rebuildPrivateReports = false)
            photoProcessing.wake()
            initialized = true
            synchronize(initial = true)
            withContext(Dispatchers.Main.immediate) { refreshInBackground(force = true) }
        }
        viewModelScope.launch {
            state.map { it.currentOrderKey }.distinctUntilChanged().collectLatest { key ->
                if (key != null) repository.photos.observe(key).collect { photos ->
                    mutableState.update { if (it.currentOrderKey == key) it.copy(photos = photos) else it }
                }
            }
        }
        viewModelScope.launch {
            repository.photos.observeQueueSize().collect { count ->
                mutableState.update { it.copy(photoQueueSize = count) }
            }
        }
        viewModelScope.launch {
            repository.photos.observeFailedOrders().collect { keys ->
                mutableState.update { it.copy(failedPhotoOrders = keys) }
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                if (foreground && initialized && !mutableState.value.busy) {
                    refreshCounter++
                    if (refreshCounter >= AUTOMATIC_REFRESH_MS / 1_000 && mutableState.value.screen != Screen.CAMERA) {
                        refreshCounter = 0
                        refreshInBackground()
                    } else {
                        // Foreground expiry does not depend on Android background scheduling.
                        execute(quiet = true) { synchronize(includeOrders = false, includeHistory = false) }
                    }
                }
            }
        }
    }

    private fun execute(quiet: Boolean = false, playFailure: Boolean = false, block: suspend () -> Unit) {
        // Quiet lifecycle checks may be skipped; user/camera/SAF results are always serialized and retained.
        if (quiet && (operationRunning || pendingActions > 0)) return
        if (!quiet) {
            pendingActions++
            mutableState.update {
                it.copy(busy = true)
            }
        }
        viewModelScope.launch {
            actionMutex.withLock {
                operationRunning = true
                try {
                    withContext(Dispatchers.IO) { block() }
                    if (!foreground && !validPicker() && repository.adminAccess.authenticated) {
                        withContext(Dispatchers.IO) { repository.logoutAdmin(); synchronize() }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("OrderFlowViewModel", "Unable to complete app action", error)
                    if (playFailure) playSound(SoundCue.FAILURE)
                    mutableState.update { it.copy(message = error.message ?: "Operation failed. See administrator diagnostics.") }
                    if (initialized) {
                        try { withContext(Dispatchers.IO) { synchronize() } }
                        catch (_: Exception) { /* Preserve the last usable UI on storage/database failures. */ }
                    }
                } finally {
                    operationRunning = false
                    if (!quiet) {
                        pendingActions--
                        mutableState.update {
                            it.copy(busy = pendingActions > 0, loading = false)
                        }
                    }
                }
            }
        }
    }

    private fun validPicker() = awaitingAdminPicker && SystemClock.elapsedRealtime() <= pickerDeadline
    private fun startPicker() { awaitingAdminPicker = true; pickerDeadline = SystemClock.elapsedRealtime() + 120_000L }
    private fun finishPicker(): Boolean {
        val valid = validPicker() && repository.adminAccess.authenticated
        awaitingAdminPicker = false
        if (!valid) {
            val revoked = repository.revokeAdminAccess()
            execute { repository.logoutAdmin(alreadyRevoked = revoked); synchronize(Screen.ADMIN_PIN); message("Administrator picker session expired. Enter your PIN and try again.") }
        }
        return valid
    }

    private suspend fun synchronize(preferred: Screen? = null, initial: Boolean = false, includeOrders: Boolean = true,
        includeHistory: Boolean = true) = OrderPerformance.measure(
            if (preferred == Screen.ORDERS || initial) "orders_screen_state" else "screen_state"
        ) {
        val loadHistory = includeHistory && (preferred ?: mutableState.value.screen) != Screen.CAMERA
        val snapshot = repository.snapshot(includeOrders, includeHistory = loadHistory)
        val session = snapshot.session
        withContext(Dispatchers.Main.immediate) {
        val admin = repository.adminAccess.authenticated
        mutableState.update { old ->
            var screen = preferred ?: old.screen
            if (initial) screen = if (snapshot.order != null) Screen.ORDER else if (session != null) Screen.ORDERS else Screen.LOGIN
            if (screen.requiresAdmin && !admin) screen = Screen.ADMIN_PIN
            if (screen in EMPLOYEE_SCREENS && session == null) screen = Screen.LOGIN
            if (screen in setOf(Screen.ORDER, Screen.CAMERA) && snapshot.order == null) screen = if (session == null) Screen.LOGIN else Screen.ORDERS
            if (screen == Screen.ORDERS && snapshot.order != null) screen = Screen.ORDER
            if (screen == Screen.LOGIN && session != null) screen = if (snapshot.order != null) Screen.ORDER else Screen.ORDERS
            old.copy(loading = false, screen = screen, username = session?.username,
                developerSession = session?.isDeveloper ?: false, developerMode = snapshot.settings.developerMode,
                soundEffectsEnabled = snapshot.settings.soundEffectsEnabled,
                adminConfigured = snapshot.settings.pinHash != null, adminAuthenticated = admin,
                deviceId = snapshot.settings.deviceId, deviceModel = repository.deviceModel,
                storageUri = snapshot.settings.storageUri, employees = if (admin) snapshot.employees else emptyList(),
                employeeDraft = old.employeeDraft.takeIf { admin && screen in EMPLOYEE_EDIT_SCREENS },
                orders = if (session != null && !includeOrders) old.orders else snapshot.orders,
                orderNumber = snapshot.order?.orderNumber,
                orderSessionId = session?.activeOrderSessionId, currentOrderKey = snapshot.order?.key,
                photos = old.photos.takeIf { old.currentOrderKey == snapshot.order?.key }.orEmpty(),
                photoPreview = old.photoPreview.takeIf { screen == Screen.ORDER },
                orderEvents = if (!loadHistory && old.currentOrderKey == snapshot.order?.key) old.orderEvents else snapshot.orderEvents, diagnostics = if (admin) snapshot.diagnostics else emptyList(),
                activity = if (admin) old.activity else emptyList(), moreActivity = admin && old.moreActivity,
                message = if (old.username != null && session == null && old.message == null) "Employee session ended. Scan your barcode to continue; saved work is preserved." else old.message)
        }
        }
    }

    fun onResume() {
        foreground = true
        // Activity-result callbacks are dispatched before RESUMED. Cancellation also releases this exemption.
        if (awaitingAdminPicker && !validPicker()) { finishPicker() }
        awaitingAdminPicker = false
        if (initialized) {
            if (mutableState.value.screen == Screen.CAMERA) execute(quiet = true) { synchronize(includeOrders = false, includeHistory = false) }
            else {
                photoProcessing.wake()
                execute(quiet = true) { synchronize(includeOrders = false, includeHistory = false) }
                refreshInBackground()
            }
        }
    }

    fun onBackground() {
        foreground = false
        viewModelScope.launch(Dispatchers.IO) { if (!foreground) sounds.stop() }
        if (!validPicker()) {
            val revoked = repository.revokeAdminAccess()
            mutableState.update { it.copy(adminAuthenticated = false, activity = emptyList(), employees = emptyList(), employeeDraft = null, diagnostics = emptyList(), moreActivity = false) }
            if (revoked) viewModelScope.launch {
                actionMutex.withLock { withContext(Dispatchers.IO) { repository.logoutAdmin(alreadyRevoked = true); synchronize() } }
            }
        }
    }

    override fun onCleared() {
        sounds.close()
        super.onCleared()
    }

    private fun playSound(cue: SoundCue) {
        viewModelScope.launch(Dispatchers.IO) {
            try { sounds.play(cue) { foreground && state.value.soundEffectsEnabled } }
            catch (error: RuntimeException) { Log.w("OrderFlowSounds", "Could not play audio cue", error) }
        }
    }

    fun timeChanged() { if (initialized) execute { repository.validateSession(); synchronize() } }
    override fun dismissMessage() { mutableState.update { it.copy(message = null) } }
    override fun navigate(screen: Screen) = execute {
        if (screen in EMPLOYEE_EDIT_SCREENS) return@execute
        val destination = if (screen == Screen.ADMIN_PIN && repository.adminAccess.authenticated) Screen.ADMIN else screen
        synchronize(destination)
        if (destination == Screen.ACTIVITY && repository.adminAccess.authenticated) loadActivity(false)
    }

    override fun back() {
        when (mutableState.value.screen) {
            Screen.ORDER -> closeOrder(true)
            Screen.CAMERA -> navigate(Screen.ORDER)
            Screen.SCANNER -> navigate(Screen.LOGIN)
            Screen.EMPLOYEE_SCANNER -> updateEmployeeFlow(Screen.EMPLOYEE_SCANNER) { it.copy(screen = Screen.EMPLOYEE_EDITOR) }
            Screen.EMPLOYEE_EDITOR -> updateEmployeeFlow(Screen.EMPLOYEE_EDITOR) { it.copy(screen = Screen.EMPLOYEES, employeeDraft = null) }
            Screen.EMPLOYEES, Screen.ACTIVITY, Screen.DIAGNOSTICS, Screen.DATAVERSE -> navigate(Screen.ADMIN)
            Screen.ADMIN, Screen.ADMIN_PIN -> logoutAdmin()
            else -> Unit
        }
    }
    override fun authenticateAdmin(pin: String) = execute { repository.authenticateAdmin(pin); synchronize(Screen.ADMIN) }
    override fun canUseDataverse() = foreground && repository.adminAccess.authenticated &&
        state.value.screen == Screen.DATAVERSE

    override fun refreshDataverse() { if (canUseDataverse()) dataverse.refresh() }
    override fun saveDataverse(tenant: String, client: String, environment: String) {
        if (canUseDataverse()) dataverse.save(tenant, client, environment)
    }
    override fun signInMicrosoft(activity: Activity) {
        if (canUseDataverse()) dataverse.signIn(activity, ::canUseDataverse)
    }
    override fun signOutMicrosoft() { if (canUseDataverse()) dataverse.signOut() }
    override fun testDataverseConnection() { if (canUseDataverse()) dataverse.testConnection() }
    override fun testDataverseEmployee(number: String) { if (canUseDataverse()) dataverse.testEmployee(number) }
    override fun clearDataverseDiagnostics() { if (canUseDataverse()) dataverse.clearDiagnostics() }

    override fun logoutAdmin() = execute { repository.logoutAdmin(); synchronize(if (mutableState.value.username == null) Screen.LOGIN else Screen.ORDERS) }
    override fun editEmployee(id: String?) = updateEmployeeFlow(Screen.EMPLOYEES) { state ->
        val draft = if (id == null) EmployeeDraft() else {
            val employee = state.employees.firstOrNull { it.id == id && !it.isDeveloper }
                ?: return@updateEmployeeFlow state
            EmployeeDraft(employee.id, employee.username, employee.barcode, employee.active)
        }
        state.copy(screen = Screen.EMPLOYEE_EDITOR, employeeDraft = draft)
    }
    override fun updateEmployeeDraft(transform: (EmployeeDraft) -> EmployeeDraft) =
        updateEmployeeFlow(Screen.EMPLOYEE_EDITOR) { state ->
            state.copy(employeeDraft = state.employeeDraft?.let(transform))
        }
    override fun scanEmployeeBarcode() = updateEmployeeFlow(Screen.EMPLOYEE_EDITOR) { state ->
        state.copy(screen = Screen.EMPLOYEE_SCANNER)
    }
    override fun acceptEmployeeBarcode(barcode: String) {
        if (!canUpdateEmployeeFlow(state.value, Screen.EMPLOYEE_SCANNER)) return
        updateEmployeeFlow(Screen.EMPLOYEE_SCANNER) { state ->
            state.copy(screen = Screen.EMPLOYEE_EDITOR, employeeDraft = state.employeeDraft?.copy(barcode = barcode.trim()))
        }
        if (state.value.screen == Screen.EMPLOYEE_EDITOR) playSound(SoundCue.BARCODE)
    }
    private fun updateEmployeeFlow(screen: Screen, transform: (AppUiState) -> AppUiState) {
        mutableState.update { state ->
            if (canUpdateEmployeeFlow(state, screen)) transform(state) else state
        }
    }
    private fun canUpdateEmployeeFlow(state: AppUiState, screen: Screen) =
        state.screen == screen && state.adminAuthenticated && repository.adminAccess.authenticated

    override fun saveEmployee() {
        val state = mutableState.value
        if (state.busy || !canUpdateEmployeeFlow(state, Screen.EMPLOYEE_EDITOR) || state.employeeBarcodeError != null) return
        val draft = state.employeeDraft ?: return
        execute {
            repository.saveEmployee(draft.id, draft.username, draft.barcode, draft.active)
            synchronize(Screen.EMPLOYEES)
            message("Employee saved")
        }
    }
    override fun setSoundEffectsEnabled(enabled: Boolean) = execute {
        repository.setSoundEffectsEnabled(enabled)
        mutableState.update { it.copy(soundEffectsEnabled = enabled) }
        if (!enabled) sounds.stop()
    }

    override fun setDeveloperMode(enabled: Boolean) = execute { repository.setDeveloperMode(enabled); synchronize(); message(if (enabled) "Developer Mode enabled. Test data stays private." else "Developer Mode disabled") }
    override fun beginStorageSelection() { repository.adminAccess.requireAdmin(); startPicker() }
    override fun setStorage(uri: Uri) {
        if (!finishPicker()) return
        execute { repository.setStorage(uri); synchronize(); message("Orders folder configured") }
    }
    override fun loginBarcode(barcode: String) {
        val current = state.value
        if (current.screen != Screen.SCANNER || current.busy) return
        execute {
            val username = try {
                repository.loginBarcode(barcode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                playSound(SoundCue.FAILURE)
                throw error
            }
            playSound(SoundCue.BARCODE)
            synchronize(Screen.ORDERS)
            withContext(Dispatchers.Main.immediate) { refreshInBackground(force = true) }
            message("Welcome, $username")
        }
    }
    override fun simulateTestBarcode() = execute {
        val username = repository.loginBarcode(AppRepository.TEST_BARCODE, true)
        synchronize(Screen.ORDERS)
        withContext(Dispatchers.Main.immediate) { refreshInBackground(force = true) }
        message("Welcome, $username")
    }
    override fun logout() = execute { repository.logout(); synchronize(Screen.LOGIN); message("Employee logged out") }
    override fun clearCreateOrderError() {
        mutableState.update { it.copy(createOrderError = null, existingOrderNumber = null) }
    }
    override fun createOrder(number: String, initialNote: String) {
        val state = mutableState.value
        if (state.busy || state.screen != Screen.ORDERS || state.username == null) return
        clearCreateOrderError()
        execute {
            try {
                val reportSaved = repository.createOrder(number, initialNote)
                playSound(SoundCue.ORDER_READY)
                synchronize(Screen.ORDER)
                if (!reportSaved) message("Order created. The Markdown report could not be saved. Use Refresh to retry.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("OrderFlowViewModel", "Order creation failed", failure)
                playSound(SoundCue.FAILURE)
                synchronize()
                mutableState.update {
                    it.copy(
                        createOrderError = failure.message ?: "Unable to create order. Please try again.",
                        existingOrderNumber = (failure as? OrderAlreadyExists)?.orderNumber
                    )
                }
            }
        }
    }
    override fun openOrder(number: String) {
        if (!canOpenOrder()) return
        execute(playFailure = true) {
            repository.openOrder(number)
            playSound(SoundCue.ORDER_READY)
            synchronize(Screen.ORDER)
        }
    }

    override fun submitOrderSearch(query: String, scanned: Boolean) {
        if (query.isBlank() || !canOpenOrder()) return
        execute(playFailure = true) {
            val opened = repository.openOrderFromSearch(query)
            if (opened) playSound(SoundCue.ORDER_READY)
            else if (scanned) playSound(SoundCue.BARCODE)
            synchronize(if (opened) Screen.ORDER else Screen.ORDERS)
        }
    }

    override fun orderNumberScanned() = playSound(SoundCue.BARCODE)

    private fun canOpenOrder(): Boolean = mutableState.value.let {
        it.screen == Screen.ORDERS && !it.busy && it.username != null
    }
    override fun closeOrder(cancel: Boolean) {
        val state = mutableState.value
        if (state.busy || state.screen != Screen.ORDER) return
        execute(playFailure = true) {
            repository.closeOrder(cancel)
            playSound(SoundCue.ORDER_ENDED)
            synchronize(Screen.ORDERS)
            message(if (cancel) "Working session cancelled. Saved work preserved." else "Order session closed. You remain logged in.")
        }
    }
    override fun addNote(note: String) = execute { repository.addNote(note); synchronize(Screen.ORDER); message("Note saved") }
    override fun capturePhoto(take: (File, (Exception?) -> Unit) -> Unit, result: (String?) -> Unit) {
        val state = mutableState.value
        val number = state.orderNumber
        val sessionId = state.orderSessionId
        if (state.screen != Screen.CAMERA || number == null || sessionId == null) {
            result("Open an order before taking photos.")
            return
        }
        // Camera completion belongs to the application even if this screen or Activity goes away.
        photoProcessing.scope.launch {
            val start = PhotoTiming.now()
            var job: PhotoJob? = null
            val failure = try {
                photoProcessing.armRecovery()
                val reserved = repository.photos.reserve(number, sessionId)
                job = reserved
                withContext(Dispatchers.Main.immediate) {
                    suspendCoroutine { continuation ->
                        take(reserved.captureFile) { error -> continuation.resume(error) }
                    }
                }?.let { throw it }
                repository.photos.accept(reserved)
                PhotoTiming.log("shutter_to_queue", start)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = error.localizedMessage ?: "Unable to capture a photo. Please try again."
                try { job?.let { repository.photos.abandon(it, reason) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (cleanup: Exception) { Log.w("OrderFlowPhotoQueue", "Deferred capture cleanup", cleanup) }
                reason
            }
            withContext(Dispatchers.Main.immediate) { result(failure) }
            if (mutableState.value.orderSessionId == sessionId && mutableState.value.screen == Screen.CAMERA) {
                playSound(if (failure == null) SoundCue.PHOTO else SoundCue.FAILURE)
            }
            if (job != null) photoProcessing.wake()
        }
    }

    override fun retryPhotos(orderKey: String?) {
        val state = mutableState.value
        val key = orderKey ?: state.currentOrderKey ?: return
        val prefix = if (state.developerSession) "dev:" else "prod:"
        if (state.username == null || !key.startsWith(prefix)) return
        photoProcessing.scope.launch {
            try {
                repository.photos.retry(key)
                photoProcessing.wake()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message(error.localizedMessage ?: "Unable to retry photos.")
            }
        }
    }

    override suspend fun loadStagedThumbnail(job: PhotoJob) = repository.photos.thumbnail(job)
    override fun importPhoto(uri: Uri) {
        val state = mutableState.value
        val number = state.orderNumber?.takeIf { state.screen == Screen.ORDER } ?: return
        execute(playFailure = true) {
            repository.importPhoto(uri, number)
            playSound(SoundCue.PHOTO)
            synchronize(Screen.ORDER)
            message("Photo saved")
        }
    }
    override suspend fun loadPhotoThumbnail(eventId: String, maxEdge: Int) =
        repository.viewPhoto(eventId, maxEdge)

    override fun viewPhoto(eventId: String) = execute {
        val bitmap = repository.viewPhoto(eventId)
        synchronize(Screen.ORDER)
        mutableState.update { state ->
            if (state.screen == Screen.ORDER) state.copy(photoPreview = bitmap) else state
        }
    }
    override fun dismissPhoto() { mutableState.update { it.copy(photoPreview = null) } }
    override fun refreshOrders() = refreshInBackground(manual = true)

    private fun refreshInBackground(manual: Boolean = false, force: Boolean = false) {
        if (manual) manualRefreshRequested = true
        if (refreshJob?.isActive == true) return
        if (!manual && !force && SystemClock.elapsedRealtime() - lastRefreshAt < AUTOMATIC_REFRESH_MS) return
        refreshJob = viewModelScope.launch {
            do {
                val requested = manualRefreshRequested
                manualRefreshRequested = false
                lastRefreshAt = SystemClock.elapsedRealtime()
                try {
                    withContext(Dispatchers.IO) { repository.refreshOrders(rebuildReports = requested) }
                    actionMutex.withLock { withContext(Dispatchers.IO) { synchronize() } }
                    if (requested) message("Order history refreshed")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (requested) message(failure.message ?: "Unable to refresh orders.")
                    else Log.w("OrderFlowViewModel", "Background order refresh failed")
                }
            } while (manualRefreshRequested)
        }
    }
    override fun filterActivity(filter: ActivityFilter) = execute {
        repository.adminAccess.requireAdmin()
        val events = repository.activity.page(filter, 0, 100)
        withContext(Dispatchers.Main.immediate) {
            repository.adminAccess.requireAdmin()
            mutableState.update { it.copy(activityFilter = filter, activity = events, moreActivity = events.size == 100) }
        }
    }
    override fun loadMoreActivity() = execute { loadActivity(true) }
    private suspend fun loadActivity(append: Boolean) {
        val old = mutableState.value
        val events = repository.activity.page(old.activityFilter, if (append) old.activity.size else 0, 100)
        withContext(Dispatchers.Main.immediate) {
            repository.adminAccess.requireAdmin()
            mutableState.update { it.copy(activity = if (append) (it.activity + events).distinctBy { e -> e.eventId } else events, moreActivity = events.size == 100) }
        }
    }
    override fun beginExport(): String? {
        if (!repository.adminAccess.authenticated || mutableState.value.screen != Screen.ACTIVITY) return null
        exportDeveloper = mutableState.value.activityFilter.developer
        startPicker()
        return "OrderFlow-${if (exportDeveloper) "Test-" else ""}DeviceActivity-${repository.deviceId}-${LocalDate.now()}.md"
    }
    override fun exportActivity(uri: Uri?) {
        if (uri == null) { awaitingAdminPicker = false; return }
        if (!finishPicker()) return
        execute {
            repository.activity.export(uri, repository.deviceId, repository.deviceModel, exportDeveloper)
            message("Exported. This copy is outside the app's protected storage and may be accessible to other applications or sync services.")
        }
    }
    override fun simulateMidnight() = execute { repository.simulateMidnight(); synchronize(Screen.LOGIN); message("Test session expired at simulated midnight. Saved work preserved.") }
    private fun message(text: String) { mutableState.update { it.copy(message = text) } }

    companion object {
        private const val AUTOMATIC_REFRESH_MS = 5 * 60_000L
        private val EMPLOYEE_EDIT_SCREENS = setOf(Screen.EMPLOYEE_EDITOR, Screen.EMPLOYEE_SCANNER)
        private val EMPLOYEE_SCREENS = setOf(Screen.ORDERS, Screen.ORDER, Screen.CAMERA)
    }
}
