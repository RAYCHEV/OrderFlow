package com.thexcoder.orderflow

import android.graphics.BitmapFactory
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.thexcoder.orderflow.core.ActivityFilter
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.PinHasher
import com.thexcoder.orderflow.data.AppRepository
import com.thexcoder.orderflow.data.OrderDatabase
import com.thexcoder.orderflow.data.SettingsStore
import com.thexcoder.orderflow.ui.AppViewModel
import com.thexcoder.orderflow.ui.OrderFlowApp
import com.thexcoder.orderflow.ui.OrdersScreen
import com.thexcoder.orderflow.ui.Screen
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

class EmployeeScannerWorkflowTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var database: OrderDatabase
    private lateinit var repository: AppRepository
    private lateinit var viewModel: AppViewModel
    private var scannedOrder by mutableStateOf<String?>(null)

    @Before fun setUp() {
        val application = ApplicationProvider.getApplicationContext<OrderFlowApplication>()
        runBlocking {
            SettingsStore(application).apply {
                setPin(PinHasher.create(PIN))
                setFailures(0, 0)
            }
        }
        database = Room.inMemoryDatabaseBuilder(application, OrderDatabase::class.java).build()
        repository = AppRepository(application, database = database)
        compose.runOnUiThread {
            viewModel = AppViewModel(application, repository)
            viewModel.onResume()
        }
        compose.setContent {
            val state by viewModel.state.collectAsState()
            val barcode = scannedOrder
            if (state.screen == Screen.ORDERS && barcode != null) {
                OrdersScreen(state, viewModel) { _, onBarcode, _ ->
                    Button(onClick = { repeat(2) { onBarcode(barcode) } }) { Text("Deliver order barcode") }
                }
            } else {
                OrderFlowApp(state, viewModel)
            }
        }
        awaitScreen(Screen.LOGIN)
        compose.onNodeWithText("Admin").performClick()
        awaitScreen(Screen.ADMIN_PIN)
        compose.onNodeWithText("Admin PIN").performTextInput(PIN)
        compose.onNodeWithText("Unlock admin panel").performClick()
        awaitScreen(Screen.ADMIN)
        compose.onNodeWithText("Manage Employees").performClick()
        awaitScreen(Screen.EMPLOYEES)
    }

    @After fun tearDown() {
        if (::viewModel.isInitialized) runBlocking {
            val scope = viewModel.viewModelScope
            scope.cancel()
            scope.coroutineContext[kotlinx.coroutines.Job]?.join()
        }
        if (::database.isInitialized) database.close()
    }

    @Test fun scanFillsBarcodeBeforeSavingAndRegistrationIsAudited() {
        addEmployee("Alice")
        openScanner()
        deliverBarcode("ALICE-001")
        compose.onNodeWithText("Employee barcode").assertTextContains("ALICE-001")
        compose.onNodeWithText("Username").assertTextContains("Alice")
        assertNull(runBlocking { database.dao().employeeByBarcode("ALICE-001") })

        saveEmployee()
        runBlocking {
            val employee = requireNotNull(database.dao().employeeByBarcode("ALICE-001"))
            assertEquals("Alice", employee.username)
            val events = repository.activity.page(ActivityFilter(), 0)
            assertTrue(events.any { it.eventType == EventType.EMPLOYEE_REGISTERED.name && it.employeeId == employee.id })
        }
    }

    @Test fun cancelScannerPreservesUsernameAndManualBarcode() {
        addEmployee("Bob")
        compose.onNodeWithText("Employee barcode").performTextInput("BOB-MANUAL")
        openScanner()
        compose.onNodeWithText("Cancel").performClick()
        awaitScreen(Screen.EMPLOYEE_EDITOR)
        compose.onNodeWithText("Username").assertTextContains("Bob")
        compose.onNodeWithText("Employee barcode").assertTextContains("BOB-MANUAL")
        saveEmployee()
        assertEquals("Bob", runBlocking { database.dao().employeeByBarcode("BOB-MANUAL")?.username })
    }

    @Test fun assignedBarcodeBlocksSavingUntilCorrected() {
        addEmployee("Alice")
        compose.onNodeWithText("Employee barcode").performTextInput("ALICE-001")
        saveEmployee()
        addEmployee("Bob")
        openScanner()
        deliverBarcode(" ALICE-001 ")
        compose.onNodeWithText("Employee barcode").assertTextContains("ALICE-001")
        compose.onNodeWithText("This barcode is already registered").assertExists()
        compose.onNodeWithText("Save employee").assertIsNotEnabled()
        runBlocking {
            val failure = runCatching { repository.saveEmployee(null, "Bob", " ALICE-001 ", true) }.exceptionOrNull()
            assertEquals("This barcode is already registered", failure?.message)
            assertEquals(listOf("Alice"), database.dao().employees().map { it.username })
        }
        compose.onNodeWithText("Employee barcode").performTextReplacement("BOB-002")
        compose.onNodeWithText("This barcode is already registered").assertDoesNotExist()
        compose.onNodeWithText("Save employee").assertIsEnabled()
    }

    @Test fun rescanningOwnBarcodeIsAllowedAndReplacementIsAudited() {
        addEmployee("Alice")
        compose.onNodeWithText("Employee barcode").performTextInput("ALICE-001")
        saveEmployee()
        val id = runBlocking { requireNotNull(database.dao().employeeByBarcode("ALICE-001")).id }

        compose.onNodeWithText("Edit").performClick()
        openScanner()
        deliverBarcode("ALICE-001")
        compose.onNodeWithText("Save employee").assertIsEnabled()
        openScanner()
        deliverBarcode("ALICE-002")
        saveEmployee()

        runBlocking {
            assertEquals(id, database.dao().employeeByBarcode("ALICE-002")?.id)
            assertNull(database.dao().employeeByBarcode("ALICE-001"))
            val update = repository.activity.page(ActivityFilter(), 0).single { it.eventType == EventType.EMPLOYEE_UPDATED.name }
            assertEquals(id, update.employeeId)
            assertTrue(update.details.orEmpty().contains("Barcode changed"))
        }
    }

    @Test fun backgroundingDuringScanRevokesAdminAndDiscardsDraft() {
        addEmployee("Alice")
        openScanner()
        compose.runOnIdle {
            viewModel.onBackground()
            viewModel.acceptEmployeeBarcode("ALICE-001")
            viewModel.saveEmployee()
        }
        awaitScreen(Screen.ADMIN_PIN)
        compose.onNodeWithText("Unlock admin panel").assertExists()
        assertNull(viewModel.state.value.employeeDraft)
        assertNull(runBlocking { database.dao().employeeByBarcode("ALICE-001") })
    }

    @Test fun developerCreateNavigatesToOrderAndDuplicateOffersToOpenIt() {
        val number = "ui-${java.util.UUID.randomUUID()}"
        try {
            runBlocking { repository.setDeveloperMode(true) }
            compose.runOnIdle { viewModel.logoutAdmin() }
            awaitScreen(Screen.LOGIN)
            compose.onNodeWithText("Simulate Test Barcode").performClick()
            awaitScreen(Screen.ORDERS)
            createOrderFromForm(number)
            awaitScreen(Screen.ORDER)
            assertEquals(number, viewModel.state.value.orderNumber)
            assertTrue(viewModel.state.value.orders.any { it.orderNumber == number })

            compose.runOnIdle { viewModel.closeOrder() }
            awaitScreen(Screen.ORDERS)
            createOrderFromForm(number)
            compose.waitUntil(timeoutMillis = 10_000) { viewModel.state.value.existingOrderNumber == number }
            compose.onNodeWithText("Order already exists.").assertExists()
            compose.onNodeWithText("Open $number").performClick()
            awaitScreen(Screen.ORDER)
            assertEquals(number, viewModel.state.value.orderNumber)
            assertEquals("Test User", viewModel.state.value.username)
        } finally {
            val application = ApplicationProvider.getApplicationContext<OrderFlowApplication>()
            java.io.File(application.filesDir, "developer/orders/$number").deleteRecursively()
            runBlocking { SettingsStore(application).setDeveloper(false) }
        }
    }

    @Test fun exactOrderNumberOpensClosedOrderOnlyAfterKeyboardSubmission() {
        val number = "ui-search-${java.util.UUID.randomUUID()}"
        try {
            runBlocking { repository.setDeveloperMode(true) }
            compose.runOnIdle { viewModel.logoutAdmin() }
            awaitScreen(Screen.LOGIN)
            compose.onNodeWithText("Simulate Test Barcode").performClick()
            awaitScreen(Screen.ORDERS)
            createOrderFromForm(number)
            awaitScreen(Screen.ORDER)
            compose.runOnIdle { viewModel.closeOrder() }
            awaitScreen(Screen.ORDERS)

            val search = compose.onNodeWithText("Search order number")
            search.performTextInput("  ${number.uppercase()}  ")
            compose.runOnIdle { assertEquals(Screen.ORDERS, viewModel.state.value.screen) }
            search.performImeAction()
            awaitScreen(Screen.ORDER)
            assertEquals(number, viewModel.state.value.orderNumber)
            assertEquals("Test User", viewModel.state.value.username)
            val history = runBlocking { database.dao().allActivity(true) }
            assertEquals(1, history.count { it.eventType == EventType.ORDER_OPENED.name && it.orderNumber == number })
        } finally {
            val application = ApplicationProvider.getApplicationContext<OrderFlowApplication>()
            java.io.File(application.filesDir, "developer/orders/$number").deleteRecursively()
            runBlocking { SettingsStore(application).setDeveloper(false) }
        }
    }

    @Test fun exactDecodedOrderBarcodeOpensOnceWhenTheScannerRepeatsTheResult() {
        val bitmap = InstrumentationRegistry.getInstrumentation().context.assets.open("employee-code-128.png").use {
            requireNotNull(BitmapFactory.decodeStream(it))
        }
        val scanner = BarcodeScanning.getClient()
        val barcode = try {
            val results = Tasks.await(scanner.process(InputImage.fromBitmap(bitmap, 0)), 30, TimeUnit.SECONDS)
            requireNotNull(results.single().rawValue)
        } finally {
            scanner.close()
            bitmap.recycle()
        }
        val number = barcode.lowercase()
        try {
            runBlocking { repository.setDeveloperMode(true) }
            compose.runOnIdle { viewModel.logoutAdmin() }
            awaitScreen(Screen.LOGIN)
            compose.onNodeWithText("Simulate Test Barcode").performClick()
            awaitScreen(Screen.ORDERS)
            createOrderFromForm(number)
            awaitScreen(Screen.ORDER)
            compose.runOnIdle { viewModel.closeOrder() }
            awaitScreen(Screen.ORDERS)

            compose.runOnIdle { scannedOrder = barcode }
            compose.onNodeWithText("SCAN").performClick()
            compose.onNodeWithText("Deliver order barcode").performClick()
            awaitScreen(Screen.ORDER)
            assertEquals(number, viewModel.state.value.orderNumber)
            assertEquals("Test User", viewModel.state.value.username)
            val history = runBlocking { database.dao().allActivity(true) }
            assertEquals(1, history.count { it.eventType == EventType.ORDER_OPENED.name && it.orderNumber == number })
        } finally {
            val application = ApplicationProvider.getApplicationContext<OrderFlowApplication>()
            java.io.File(application.filesDir, "developer/orders/$number").deleteRecursively()
            runBlocking { SettingsStore(application).setDeveloper(false) }
        }
    }

    private fun createOrderFromForm(number: String) {
        compose.onNodeWithText("New order").performClick()
        compose.onNodeWithText("Order number").performTextInput(number)
        compose.onNodeWithText("Create order").performClick()
    }

    private fun addEmployee(username: String) {
        compose.onNodeWithText("Add employee").performClick()
        awaitScreen(Screen.EMPLOYEE_EDITOR)
        compose.onNodeWithText("Username").performTextInput(username)
    }

    private fun openScanner() {
        compose.onNodeWithText("Scan Barcode").performClick()
        awaitScreen(Screen.EMPLOYEE_SCANNER)
        compose.onNodeWithText("Scan barcode for employee").assertExists()
    }

    private fun deliverBarcode(barcode: String) {
        // Deliver the same result callback used by the shared camera. OfflineBarcodeTest exercises ML Kit.
        compose.runOnIdle { viewModel.acceptEmployeeBarcode(barcode) }
        awaitScreen(Screen.EMPLOYEE_EDITOR)
    }

    private fun saveEmployee() {
        compose.onNodeWithText("Save employee").performClick()
        awaitScreen(Screen.EMPLOYEES)
    }

    private fun awaitScreen(screen: Screen) {
        compose.waitUntil(timeoutMillis = 10_000) {
            val state = viewModel.state.value
            state.screen == screen && !state.loading && !state.busy
        }
    }

    private companion object {
        const val PIN = "482615"
    }
}
