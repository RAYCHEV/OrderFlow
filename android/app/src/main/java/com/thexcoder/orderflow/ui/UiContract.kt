package com.thexcoder.orderflow.ui

import android.net.Uri
import android.graphics.Bitmap
import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.data.EmployeeEntity
import com.thexcoder.orderflow.data.DUPLICATE_BARCODE_ERROR
import com.thexcoder.orderflow.data.RecentOrder
import java.io.File
import com.thexcoder.orderflow.data.PhotoJob

enum class Screen {
    LOGIN, ORDERS, ORDER, ADMIN_PIN, ADMIN, EMPLOYEES, EMPLOYEE_EDITOR, EMPLOYEE_SCANNER,
    ACTIVITY, DIAGNOSTICS, DATAVERSE, SCANNER, CAMERA;

    val requiresAdmin: Boolean
        get() = this == ADMIN || this == EMPLOYEES || this == EMPLOYEE_EDITOR ||
            this == EMPLOYEE_SCANNER || this == ACTIVITY || this == DIAGNOSTICS || this == DATAVERSE
}

data class EmployeeDraft(
    val id: String? = null,
    val username: String = "",
    val barcode: String = "",
    val active: Boolean = true
)

data class AppUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val screen: Screen = Screen.LOGIN,
    val username: String? = null,
    val developerSession: Boolean = false,
    val developerMode: Boolean = false,
    val soundEffectsEnabled: Boolean = true,
    val adminConfigured: Boolean = false,
    val adminAuthenticated: Boolean = false,
    val deviceId: String = "",
    val deviceModel: String = "",
    val storageUri: String? = null,
    val employees: List<EmployeeEntity> = emptyList(),
    val employeeDraft: EmployeeDraft? = null,
    val orders: List<RecentOrder> = emptyList(),
    val orderNumber: String? = null,
    val orderEvents: List<ActivityEvent> = emptyList(),
    val photoPreview: Bitmap? = null,
    val createOrderError: String? = null,
    val existingOrderNumber: String? = null,
    val message: String? = null,
    val diagnostics: List<String> = emptyList(),
    val activity: List<ActivityEvent> = emptyList(),
    val activityFilter: ActivityFilter = ActivityFilter(),
    val moreActivity: Boolean = false,
    val orderSessionId: String? = null,
    val currentOrderKey: String? = null,
    val photos: List<PhotoJob> = emptyList(),
    val photoQueueSize: Int = 0,
    val failedPhotoOrders: List<String> = emptyList()
) {
    val employeeBarcodeError: String?
        get() {
            val draft = employeeDraft ?: return null
            val barcode = draft.barcode.trim()
            return DUPLICATE_BARCODE_ERROR.takeIf {
                employees.any { it.id != draft.id && it.barcode == barcode }
            }
        }
}

interface AppActions {
    fun dismissMessage()
    fun navigate(screen: Screen)
    fun back()
    fun authenticateAdmin(pin: String)
    fun logoutAdmin()
    fun editEmployee(id: String? = null)
    fun updateEmployeeDraft(transform: (EmployeeDraft) -> EmployeeDraft)
    fun scanEmployeeBarcode()
    fun acceptEmployeeBarcode(barcode: String)
    fun saveEmployee()
    fun setDeveloperMode(enabled: Boolean)
    fun setSoundEffectsEnabled(enabled: Boolean)
    fun setStorage(uri: Uri)
    fun beginStorageSelection()
    fun loginBarcode(barcode: String)
    fun simulateTestBarcode()
    fun logout()
    fun createOrder(number: String, initialNote: String)
    fun clearCreateOrderError()
    fun openOrder(number: String)
    fun submitOrderSearch(query: String, scanned: Boolean = false)
    fun orderNumberScanned()
    fun closeOrder(cancel: Boolean = false)
    fun addNote(note: String)
    fun capturePhoto(take: (File, (Exception?) -> Unit) -> Unit, result: (String?) -> Unit) {}
    fun retryPhotos(orderKey: String? = null) {}
    suspend fun loadStagedThumbnail(job: PhotoJob): Bitmap? = null
    fun importPhoto(uri: Uri)
    suspend fun loadPhotoThumbnail(eventId: String, maxEdge: Int): Bitmap
    fun viewPhoto(eventId: String)
    fun dismissPhoto()
    fun refreshOrders()
    fun filterActivity(filter: ActivityFilter)
    fun loadMoreActivity()
    fun beginExport(): String?
    fun exportActivity(uri: Uri?)
    fun simulateMidnight()
}
